package mcp;

import agents.ToolAction;
import agents.ToolImages;
import agents.ToolRegistry;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.EventLog;
import models.McpServer;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import services.Tx;
import utils.ApiResponses;
import utils.AppClock;
import utils.ToolErrorTemplates;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Wraps one MCP tool as a {@link ToolRegistry.Tool} so the agent loop sees
 * it as a normal tool (JCLAW-31).
 *
 * <p>Naming convention: {@code mcp_<server>_<tool>}. The flat-namespace
 * underscore form keeps the result a valid identifier across LLM tool-call
 * schemas (some OpenAI-style schemas reject {@code .}); the {@code mcp_}
 * prefix makes MCP origins visible in logs and the admin UI without a
 * separate column.
 *
 * <p>{@link #parallelSafe()} returns {@code false} — we don't know what
 * an arbitrary MCP server's tools do under concurrent invocation, and the
 * AgentRunner default already serializes calls to one tool within a single
 * round per the JCLAW-80 scheduler. Conservative is correct.
 */
public final class McpToolAdapter implements ToolRegistry.Tool {

    private final String serverName;
    private final McpToolDef def;
    private final ToolInvoker invoker;
    private final BooleanSupplier webChatTurn;

    /** Functional indirection so the adapter doesn't need a back-pointer to
     *  the connection manager — the manager supplies a Lambda at registration. */
    @FunctionalInterface
    public interface ToolInvoker {
        CallToolResult invoke(String serverName, String toolName, JsonObject arguments)
                throws IOException, McpException;
    }

    public McpToolAdapter(String serverName, McpToolDef def, ToolInvoker invoker) {
        this(serverName, def, invoker, McpViewTools::webChatDispatch);
    }

    /** {@code webChatTurn} says whether the dispatching turn draws views: a top-level web-chat turn. */
    public McpToolAdapter(String serverName, McpToolDef def, ToolInvoker invoker, BooleanSupplier webChatTurn) {
        this.serverName = serverName;
        this.def = def;
        this.invoker = invoker;
        this.webChatTurn = webChatTurn;
    }

    @Override
    public String name() {
        return McpServer.toolName(serverName, def.name());
    }

    @Override
    public String description() {
        return def.description();
    }

    @Override
    public Map<String, Object> parameters() {
        return def.parametersAsMap();
    }

    @Override
    public String execute(String argsJson, Agent agent) {
        return executeRich(argsJson, agent).text();
    }

    /** A tool with a {@code ui://} page also returns the call for the web chat's view to draw. */
    @Override
    public ToolRegistry.ToolResult executeRich(String argsJson, Agent agent) {
        return executeRich(argsJson, agent, this::webChatTurn);
    }

    /** {@link #executeRich(String, Agent)} with the turn already judged by the caller, asked only for a view tool. */
    public ToolRegistry.ToolResult executeRich(String argsJson, Agent agent, BooleanSupplier webChatTurn) {
        JsonObject args;
        try {
            var parsed = JsonParser.parseString(argsJson);
            args = parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
        } catch (RuntimeException e) {
            return ToolRegistry.ToolResult.text(ToolErrorTemplates.render(
                    ToolErrorTemplates.mcpBadArguments(serverName, def.name(), ApiResponses.messageOf(e))));
        }
        boolean allowed;
        try {
            allowed = allowedAndAudited(agent, argsJson, false);
        } catch (RuntimeException e) {
            return ToolRegistry.ToolResult.text(ToolErrorTemplates.render(ToolErrorTemplates.mcpProtocolFailed(
                    serverName, def.name(), "allowlist check failed: " + ApiResponses.messageOf(e))));
        }
        if (!allowed) {
            return ToolRegistry.ToolResult.text(ToolErrorTemplates.render(ToolErrorTemplates.mcpNotAllowed(
                    serverName, def.name(), agent != null ? agent.name : "<unknown>")));
        }
        CallToolResult result;
        try {
            result = invoker.invoke(serverName, def.name(), args);
        } catch (IOException e) {
            // Transport: the server never answered. Kept apart from McpException, which the
            // RuntimeException catch below takes, because the remedies differ — reconnect the
            // server versus read what it replied.
            return ToolRegistry.ToolResult.text(ToolErrorTemplates.render(ToolErrorTemplates.mcpConnectionFailed(
                    serverName, def.name(), ApiResponses.messageOf(e))));
        } catch (RuntimeException e) {
            return ToolRegistry.ToolResult.text(ToolErrorTemplates.render(ToolErrorTemplates.mcpProtocolFailed(
                    serverName, def.name(), ApiResponses.messageOf(e))));
        }
        var resourceUri = def.resourceUri();
        var images = savedImages(result, agent);
        var body = result.noted(images.appendTo(resourceUri != null ? result.contentWithViewData() : result.content()));
        var text = result.isError()
                ? ToolErrorTemplates.render(ToolErrorTemplates.mcpToolReportedError(serverName, def.name(), body))
                : body;
        return new ToolRegistry.ToolResult(text, resourceUri != null && webChatTurn.getAsBoolean()
                ? viewPayload(resourceUri, args, result) : null).withModelImages(images.images());
    }

    /** Each image part saved in the agent's workspace, its file named in the text and the image kept for the model. */
    private ToolImages.Received savedImages(CallToolResult result, Agent agent) {
        var received = ToolImages.Received.NONE;
        for (var part : result.imageParts()) {
            received = received.plus(ToolImages.save(agent, serverName + "-" + def.name(), part.decoded(),
                    part.mimeType()));
        }
        return received;
    }

    /**
     * A call from this tool's view in web chat, behind the grant check and audit a model's call gets.
     *
     * @return the server's result, or null when {@code agent} holds no grant for this tool or has its server switched off
     */
    public @Nullable CallToolResult callFromView(JsonObject args, Agent agent) throws IOException, McpException {
        if (!allowedAndAudited(agent, args.toString(), true)) return null;
        return McpElicitations.callFromView(() -> invoker.invoke(serverName, def.name(), args));
    }

    /**
     * JCLAW-32: the grant check (isAllowed) and its MCP_TOOL_INVOKE row commit together, so an attacker
     * who somehow bypasses the in-memory ToolRegistry can't fabricate a grant the audit trail wouldn't
     * show. The caller makes the MCP call after the commit — no DB tx is held across the network.
     */
    private boolean allowedAndAudited(Agent agent, String argsJson, boolean fromView) {
        return Tx.run(() -> {
            var managed = (Agent) (agent == null || agent.id == null ? null
                    : Agent.findById(agent.id));
            boolean grant = managed != null
                    && McpAllowlist.isAllowed(managed, serverName, def.name())
                    // A turn is offered only the servers switched on for its agent; a view's call is held to that too.
                    && (!fromView || !ToolRegistry.loadDisabledTools(managed).contains(McpServer.toolName(serverName, "")));
            writeInvokeAudit(agent, argsJson, grant, fromView);
            return grant;
        });
    }

    /** The call already ran, so a failure to tell where it ran costs the view, never the result. */
    private boolean webChatTurn() {
        try {
            return webChatTurn.getAsBoolean();
        } catch (RuntimeException e) {
            EventLogger.warn("MCP_APPS", "MCP server '%s' tool '%s' returned no view: %s"
                    .formatted(serverName, def.name(), ApiResponses.messageOf(e)));
            return false;
        }
    }

    /** The tool this adapter calls. */
    public McpToolDef def() {
        return def;
    }

    /**
     * {@code {"mcpApp": {server, tool, resourceUri, arguments, result}}}, persisted so a reloaded chat draws it again;
     * built on a top-level web-chat turn only, the one place a view draws.
     */
    private String viewPayload(String resourceUri, JsonObject args, CallToolResult result) {
        var app = new JsonObject();
        app.addProperty("server", serverName);
        app.addProperty("tool", def.name());
        app.addProperty("resourceUri", resourceUri);
        app.add("arguments", args);
        app.add("result", result.forView());
        var payload = new JsonObject();
        payload.add("mcpApp", app);
        return payload.toString();
    }

    /** Inline audit-log row save (bypasses {@link services.EventLogger}'s
     *  async queue) so the row commits in the same Tx as the allowlist check.
     *  The AC requires both to land atomically. */
    private void writeInvokeAudit(Agent agent, String argsJson, boolean allowed, boolean fromView) {
        var ev = new EventLog();
        ev.timestamp = AppClock.now();
        ev.level = allowed ? "INFO" : "WARN";
        ev.category = "MCP_TOOL_INVOKE";
        var agentName = agent != null && agent.name != null ? agent.name : "<unknown>";
        ev.agentId = agent != null && agent.id != null ? String.valueOf(agent.id) : null;
        ev.message = "%s/%s by '%s'%s [%s]".formatted(
                serverName, def.name(), agentName, fromView ? " from its view" : "", allowed ? "allowed" : "denied");
        ev.details = argsJson;
        ev.save();
    }

    @Override
    public String summary() {
        return def.description();
    }

    @Override
    public String category() {
        return "MCP";
    }

    @Override
    public String icon() {
        return "plug";
    }

    @Override
    public String shortDescription() {
        return def.description();
    }

    @Override
    public List<ToolAction> actions() {
        return List.of(new ToolAction(def.name(), def.description()));
    }

    /** Group all tools from one MCP server under a single /tools-page card
     *  (JCLAW-33 follow-up). Card title becomes the server name; each
     *  MCP-discovered tool's inner name + description folds into the
     *  Functions disclosure. The LLM sees only {@link McpServerTool}. */
    @Override
    public String group() { return serverName; }

    /** JCLAW-388: inherit the server's {@code requiresApproval} flag, same as
     *  {@link McpServerTool#dangerous()}. Defense-in-depth: the LLM normally
     *  invokes the server-level handle ({@code mcp_<server>}), so the gate
     *  resolves the flag through {@link McpServerTool}; but if any path ever
     *  dispatches a per-action adapter ({@code mcp_<server>_<tool>}) directly
     *  through {@link agents.DangerousActionGate}, it must gate identically rather
     *  than slip past as a non-dangerous tool. The lookup is the same cheap
     *  in-memory connection-entry read. */
    @Override
    public boolean dangerous() {
        return McpConnectionManager.requiresApproval(serverName);
    }
}
