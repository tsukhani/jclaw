package controllers;

import agents.ToolRegistry;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import mcp.CallToolResult;
import mcp.LoosenedServerPrograms;
import mcp.McpAppPage;
import mcp.McpConnectionManager;
import mcp.McpElicitations;
import mcp.McpServerFence;
import mcp.McpToolAdapter;
import mcp.McpViewTools;
import models.Agent;
import models.Conversation;
import models.McpServer;
import org.jspecify.annotations.Nullable;
import play.db.jpa.NoTransaction;
import play.mvc.Controller;
import play.mvc.Http;
import play.mvc.With;
import services.EventLogger;
import services.McpServerService;
import services.Tx;
import services.secrets.SecretGrants;
import utils.ApiResponses;
import utils.JsonArgs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static controllers.AgentAccess.Level.OPEN;
import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static utils.GsonHolder.GSON;

/**
 * Admin CRUD over the {@code mcp_server} table (JCLAW-33).
 *
 * <p>Ten endpoints:
 *
 * <ul>
 *   <li>{@code GET /api/mcp-servers} — list with merged DB + runtime state, without each server's tools</li>
 *   <li>{@code POST /api/mcp-servers} — create + connect-if-enabled</li>
 *   <li>{@code GET /api/mcp-servers/{id}} — single row, with its tools</li>
 *   <li>{@code PUT /api/mcp-servers/{id}} — partial update; reconnect if needed</li>
 *   <li>{@code DELETE /api/mcp-servers/{id}} — disconnect + delete row
 *       (allowlist + tool registry teardown is handled by
 *       {@link McpConnectionManager#stop} which already audits
 *       {@code MCP_TOOL_UNREGISTER})</li>
 *   <li>{@code POST /api/mcp-servers/{id}/test} — synchronous test:
 *       throwaway client tries initialize + tools/list, returns
 *       success+tool count or error message; a body tests changed
 *       transport fields over the saved config and saves nothing</li>
 *   <li>{@code GET /api/mcp-servers/view} — an MCP Apps view page, for the web chat's frame</li>
 *   <li>{@code POST /api/mcp-servers/view/call} — a tool call from that view, on its own server</li>
 *   <li>{@code GET /api/mcp-servers/elicitations} — the servers' forms waiting in a web-chat conversation</li>
 *   <li>{@code POST /api/mcp-servers/elicitations/{id}} — the operator's answer to one of them</li>
 * </ul>
 *
 * <p>The {@code mcp_server} table is operator-wide — JClaw is
 * single-operator, so there is no per-user scoping.
 */
@With(AuthCheck.class)
public class ApiMcpServersController extends Controller {

    private static final Gson gson = GSON;

    public record McpServerRequest(String name, Boolean enabled, Boolean requiresApproval,
                                   Boolean offerViewToolsEverywhere,
                                   String transport, String command, List<String> args,
                                   Map<String, String> env, String url,
                                   Map<String, String> headers, String protocol,
                                   /** JF-396, operator-only: start this STDIO server without the Main Agent's fence. */
                                   Boolean runUnfenced,
                                   /** JF-396, operator-only: files in JClaw's own folders this STDIO server may read. */
                                   List<String> fenceReadable,
                                   /** JF-718, operator-only: on macOS this STDIO server may open apps, files and links. */
                                   Boolean mayOpenApps,
                                   /**
                                    * JF-797, operator-only: on Linux, the project files new where a loosened STDIO server
                                    * starts that this save accepts, as the refused save listed them in its {@code paths}.
                                    */
                                   List<String> acceptProjectFiles) {}

    public record ViewCallRequest(Long conversationId, String server, String tool, Map<String, Object> arguments) {}

    public record ElicitationAnswer(String action, Map<String, Object> content) {}

    // A view's tool call is refused with JClaw's own words; a server's error text never reaches the view.
    private static final String VIEW_NOT_CONNECTED = "The server is not connected.";
    private static final String VIEW_NEEDS_APPROVAL = "This server needs approval for each call, which a view cannot give.";
    private static final String VIEW_NOT_FOR_APP = "This tool cannot be called from its view.";
    private static final String VIEW_NOT_ALLOWED = "The conversation's agent is not allowed to call this tool.";
    private static final String VIEW_CALL_FAILED = "The tool call failed.";
    private static final String VIEW_NOT_WEB_CHAT = "Views act only in web chat.";

    // MCP servers are the instance's setup: a custom agent never reads, adds, changes, removes or tests one (JF-285, JF-292).
    private static final String READ_SERVERS = "read the MCP servers";
    private static final String CHANGE_SERVERS = "add, change or remove an MCP server";

    // JSON body keys reused across create/update parsers.
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_ACCEPT_PROJECT_FILES = "acceptProjectFiles";
    private static final String KEY_TRANSPORT = "transport";
    private static final String KEY_REQUIRES_APPROVAL = "requiresApproval";
    private static final String KEY_VIEW_TOOLS_EVERYWHERE = "offerViewToolsEverywhere";
    private static final String KEY_PROTOCOL = "protocol";
    private static final String KEY_RUN_UNFENCED = "runUnfenced";
    private static final String KEY_FENCE_READABLE = "fenceReadable";
    private static final String KEY_MAY_OPEN_APPS = "mayOpenApps";
    /** The extra key on a 400 that names the form field it is about. */
    private static final String KEY_FIELD = "field";
    private static final String KEY_PATHS = "paths";

    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = McpServerService.Summary.class))))
    @Operation(summary = "List MCP servers with status and tool count; a server's tools come from GET /api/mcp-servers/{id}")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): the servers are the instance's setup")
    public static void list() {
        RequestPrincipal.requireOperatorOrMain(READ_SERVERS);
        renderJSON(gson.toJson(McpServerService.listAll()));
    }

    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = McpServerService.View.class)))
    @Operation(summary = "Get a single MCP server by id")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): the servers are the instance's setup")
    public static void get(Long id) {
        RequestPrincipal.requireOperatorOrMain(READ_SERVERS);
        var row = requireServer(id);
        renderJSON(gson.toJson(McpServerService.View.of(row)));
    }

    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = McpServerService.View.class)))
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = McpServerRequest.class)))
    @Operation(summary = "Add an MCP server (STDIO or HTTP)")
    @AgentAccess(value = OPEN,
            reason = "the operator and main only (JF-285): a custom agent never adds a server to itself; "
                    + "DangerousActionGate bounds the verb; offerViewToolsEverywhere, runUnfenced, fenceReadable and "
                    + "mayOpenApps are operator-only")
    public static void create() {
        RequestPrincipal.requireOperatorOrMain(CHANGE_SERVERS);
        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }

        var name = JsonBodyReader.requiredOr400(body, "name");
        if (McpServer.findByName(name) != null) {
            ApiResponses.error(409, ApiResponses.CONFLICT, "An MCP server named '%s' already exists".formatted(name));
        }
        var transport = readTransport(body);
        requireMainForStdio(transport);
        var row = new McpServer();
        row.name = name;
        // Default true when the key is absent or explicitly null; otherwise
        // honor the user-supplied boolean.
        row.enabled = !body.has(KEY_ENABLED) || body.get(KEY_ENABLED).isJsonNull()
                || body.get(KEY_ENABLED).getAsBoolean();
        // JCLAW-388: per-server approval gate. Defaults false (opt-in) when the
        // key is absent or null; honors the supplied boolean otherwise.
        row.requiresApproval = body.has(KEY_REQUIRES_APPROVAL)
                && !body.get(KEY_REQUIRES_APPROVAL).isJsonNull()
                && body.get(KEY_REQUIRES_APPROVAL).getAsBoolean();
        var viewToolsEverywhere = readViewToolsEverywhere(body);
        requireOperatorForViewToolsChange(false, viewToolsEverywhere);
        row.offerViewToolsEverywhere = Boolean.TRUE.equals(viewToolsEverywhere);
        row.transport = transport;
        applyFence(row, body);
        var protocol = readProtocol(body);
        if (protocol != null) row.protocol = protocol;
        restoreMaskedSecrets(body, McpServerService.TransportConfig.empty());
        row.configJson = McpServerService.composeConfigJson(transport, body);
        try {
            McpServerService.validate(row);
        } catch (IllegalArgumentException e) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, ApiResponses.messageOf(e));
        }
        refuseLooseningUnlocked(row, null);
        recordProjectFiles(row, body);
        row.save();

        if (row.enabled) {
            // Started any sooner, the connect's first status write finds no committed row and is lost (JF-1198).
            Tx.afterCommit(() -> McpServerService.syncRuntime(row));
        } else {
            // No connect to start, and the reset it saves needs this transaction.
            McpServerService.syncRuntime(row);
        }
        renderJSON(gson.toJson(McpServerService.View.of(row,
                row.enabled ? McpServer.Status.CONNECTING : McpServer.Status.DISCONNECTED)));
    }

    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = McpServerService.View.class)))
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = McpServerRequest.class)))
    @Operation(summary = "Update an MCP server by id; omitted fields keep their values, env and headers change "
            + "only the keys sent (a null value removes one), a url on another scheme, host or port drops the "
            + "saved headers unless they are sent again, and it reconnects automatically")
    @AgentAccess(value = OPEN,
            reason = "the operator and main only, as create (JF-285); offerViewToolsEverywhere, runUnfenced, "
                    + "fenceReadable and mayOpenApps are operator-only, and only the operator changes how a server with "
                    + "a loosened fence starts")
    public static void update(Long id) {
        RequestPrincipal.requireOperatorOrMain(CHANGE_SERVERS);
        var row = requireFound(McpServerService.findByIdForUpdate(id));
        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }

        var before = McpServerFence.Looseness.of(row);
        // Renaming is allowed; if it happens we tear down the prior connection
        // (under the OLD name) before re-syncing under the new one. Otherwise
        // McpConnectionManager would carry a stale entry forever.
        var priorName = row.name;
        applyRenameIfPresent(row, body);
        if (body.has(KEY_ENABLED) && !body.get(KEY_ENABLED).isJsonNull()) {
            row.enabled = body.get(KEY_ENABLED).getAsBoolean();
        }
        // JCLAW-388: only mutate the approval flag when the key is present —
        // a partial update that omits it leaves the persisted value intact.
        if (body.has(KEY_REQUIRES_APPROVAL) && !body.get(KEY_REQUIRES_APPROVAL).isJsonNull()) {
            row.requiresApproval = body.get(KEY_REQUIRES_APPROVAL).getAsBoolean();
        }
        var viewToolsEverywhere = readViewToolsEverywhere(body);
        requireOperatorForViewToolsChange(row.offerViewToolsEverywhere, viewToolsEverywhere);
        if (viewToolsEverywhere != null) row.offerViewToolsEverywhere = viewToolsEverywhere;
        // JCLAW-1443: the operator setting the protocol ends the note that JClaw switched it, and
        // any edit to how the server is reached earns its probe another chance.
        var protocol = readProtocol(body);
        if (protocol != null && protocol != row.protocolSetting()) {
            row.protocol = protocol;
            row.protocolSwitchedAt = null;
            row.protocolSwitchReason = null;
            row.probeTimedOutAt = null;
        }
        if (touchesTransportConfig(body)) {
            mergeTransport(row, body);
            row.probeTimedOutAt = null;
        }
        applyFence(row, body);
        try {
            McpServerService.validate(row);
        } catch (IllegalArgumentException e) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, ApiResponses.messageOf(e));
        }
        refuseLooseningUnlocked(row, before);
        recordProjectFiles(row, body);
        row.save();

        if (!priorName.equals(row.name)) {
            McpConnectionManager.stop(priorName);
            // No grant fix-up: JCLAW-983 keys them by this row's id, so the rename cannot
            // strand any. Restoring one here would reintroduce the coupling it removed.
        }
        // Before the commit frees the row's lock, so a runtime write waiting on it finds this connection (JF-1198).
        McpServerService.syncRuntime(row);
        // Disabling or renaming takes the server's tools from every agent; a reconnect replaces them a moment later.
        if (!row.enabled || !priorName.equals(row.name)) reconcileEveryAgent();
        renderJSON(gson.toJson(McpServerService.View.of(row)));
    }

    /** A server's tools are every agent's, so changing them can stop any agent's skill and its secrets. */
    private static void reconcileEveryAgent() {
        List<Agent> agents = Agent.findAll();
        for (var agent : agents) SecretGrants.reconcileAfterCommit(agent);
    }

    @SuppressWarnings("java:S2259")
    private static void applyRenameIfPresent(McpServer row, JsonObject body) {
        var newName = JsonArgs.optString(body, "name");
        if (newName == null || newName.equals(row.name)) return;
        var existing = McpServer.findByName(newName);
        if (existing != null && !existing.id.equals(row.id)) {
            ApiResponses.error(409, ApiResponses.CONFLICT, "An MCP server named '%s' already exists".formatted(newName));
        }
        row.name = newName;
    }

    @Operation(summary = "Disconnect and delete an MCP server by id")
    @AgentAccess(value = OPEN,
            reason = "the operator and main only, as create (JF-285); DangerousActionGate bounds it")
    public static void delete(Long id) {
        RequestPrincipal.requireOperatorOrMain(CHANGE_SERVERS);
        // Locked as update's read is, so an update in flight finishes first and this stop() ends the connection it
        // started; read unlocked, a connection could outlive the row.
        var row = requireFound(McpServerService.findByIdForUpdate(id));
        // stop() handles every teardown concern: closes the McpClient,
        // unpublishes the tools from ToolRegistry, deletes allowlist rows,
        // and emits MCP_TOOL_UNREGISTER. Doing it here means even a failed
        // row.delete() leaves the runtime clean.
        McpConnectionManager.stop(row.name);
        row.delete();
        // The FK cascade takes this server's grant rows out from under Hibernate, which
        // cannot know its per-agent disabled-tool sets are now stale. stop() clears them
        // too, but only when the server was connected — a disabled one never reaches that.
        ToolRegistry.clearDisabledToolsCache();
        reconcileEveryAgent();
        ApiResponses.ok("deleted", true);
    }

    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = McpServerService.TestResult.class)))
    @RequestBody(required = false, content = @Content(schema = @Schema(implementation = McpServerRequest.class)))
    @Operation(summary = "Test an MCP server connection by id (probe); returns success, toolCount, toolNames. A body "
            + "with transport, command, args, env, url or headers tests those over the saved config, merged as PUT "
            + "merges them, and saves nothing: test a change this way before saving it")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): the probe connects to the server, "
            + "and starts a STDIO server's command; a body's changes meet PUT's refusals, and runUnfenced, "
            + "fenceReadable and mayOpenApps are the saved ones")
    public static void test(Long id) {
        RequestPrincipal.requireOperatorOrMain("test an MCP server");
        var row = requireServer(id);
        var body = readOptionalJsonBody();
        var tested = body == null ? row : candidate(row, body);
        renderJSON(gson.toJson(McpServerService.testConnection(tested)));
    }

    /**
     * {@code saved} with the body's transport fields merged on as {@link #update} merges them, never saved, so a change
     * can be tried before it is kept (JF-1062). It starts behind the saved fence, so a body that changes the fence is
     * refused: an agent's as a save refuses it, the operator's because only a save changes it.
     */
    private static McpServer candidate(McpServer saved, JsonObject body) {
        var unfenced = readFenceSwitch(body, KEY_RUN_UNFENCED);
        var readable = readFenceReadable(body);
        var opensApps = readFenceSwitch(body, KEY_MAY_OPEN_APPS);
        var refusal = McpServerFence.changeRefusal(RequestPrincipal.isAgentOriginated(), saved, unfenced, readable, opensApps);
        if (refusal != null) ApiResponses.error(403, ApiResponses.OPERATOR_ONLY, refusal);
        if (McpServerFence.changes(saved, unfenced, readable, opensApps)) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, ("A test runs behind the server's saved fence: save a"
                    + " change to %s, %s or %s before testing with it.").formatted(KEY_RUN_UNFENCED, KEY_FENCE_READABLE,
                    KEY_MAY_OPEN_APPS));
        }
        var candidate = McpServerService.unsavedCopy(saved);
        if (touchesTransportConfig(body)) mergeTransport(candidate, body);
        try {
            McpServerService.validate(candidate);
        } catch (IllegalArgumentException e) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, ApiResponses.messageOf(e));
        }
        refuseLooseningUnlocked(candidate, McpServerFence.Looseness.of(saved));
        return candidate;
    }

    /** The request's JSON object, or null when it has no body; a body that is not one is a 400. */
    private static @Nullable JsonObject readOptionalJsonBody() {
        String text;
        try {
            text = new String(Http.Request.current().body.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException _) {
            text = "";
        }
        if (text.isBlank()) return null;
        try {
            return JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "The body must be a JSON object");
            throw ApiResponses.unreachable();
        }
    }

    /**
     * Merges the body's transport, command, args, env, url and headers onto {@code server} as a save does, refusing what a
     * save refuses. Guarded on the server's transport once the body's is applied: a body that omits {@code transport}
     * but carries a new {@code command} rewrites what an existing STDIO server executes, the same authority as creating
     * one.
     */
    private static void mergeTransport(McpServer server, JsonObject body) {
        var prior = McpServerService.explodeConfigJson(server.transport, server.configJson);
        if (body.has(KEY_TRANSPORT) && !body.get(KEY_TRANSPORT).isJsonNull()) server.transport = readTransport(body);
        requireMainForStdio(server.transport);
        requireOperatorWhileFenceLoosened(server);
        restoreMaskedSecrets(body, prior);
        server.configJson = McpServerService.mergeConfigJson(server.transport, server.configJson, body);
    }

    /**
     * GET /api/mcp-servers/view — an MCP Apps view page, read from its server for the web chat's frame.
     * A page that cannot be served gets a short plain body under a sandbox, which the frame shows as
     * a view that never initializes.
     *
     * @param server the MCP server's name, as a tool call's {@code mcpApp} payload names it
     * @param uri    the page's {@code ui://} URI
     */
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "text/html",
            schema = @Schema(implementation = String.class)))
    @Operation(summary = "Serve an MCP Apps view page (a ui:// resource) for the web chat, under its own sandboxing CSP")
    @AgentAccess(value = OPERATOR_ONLY, reason = "renders server-supplied HTML for the operator's browser")
    public static void view(@Nullable String server, @Nullable String uri) {
        response.setHeader("X-Frame-Options", "SAMEORIGIN");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        // Opened as a tab, the page would sit under JClaw's own address.
        var dest = request.headers.get("sec-fetch-dest");
        if (dest == null || !"iframe".equalsIgnoreCase(dest.value().strip())) {
            renderUnavailable(403, "A view page opens only inside the chat.");
        }
        McpAppPage.Page page;
        try {
            page = McpAppPage.load(server == null ? "" : server, uri == null ? "" : uri,
                    new McpAppPage.Host(request.domain));
        } catch (McpAppPage.Unavailable e) {
            renderUnavailable(e.status(), Objects.requireNonNullElse(e.getMessage(), "The view could not be loaded."));
            throw ApiResponses.unreachable();
        }
        response.setHeader("Content-Security-Policy", page.contentSecurityPolicy());
        response.contentType = "text/html; charset=utf-8";
        renderText(page.html());
    }

    /**
     * POST /api/mcp-servers/view/call — a tool call from an MCP Apps view in web chat, run on the view's own
     * server under the grants of the conversation's agent and audited as that agent's call. Answers
     * {@code {"result": <the CallToolResult for the view>}} or {@code {"error": <message>}}; the agent is not told.
     */
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = ViewCallRequest.class)))
    @Operation(summary = "Run a tool for an MCP Apps view in web chat, on the view's own server, under the conversation agent's grants")
    @AgentAccess(value = OPERATOR_ONLY, reason = "a view acts on the operator's click in their own web chat")
    @NoTransaction
    public static void viewCall() {
        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        var conversationId = JsonArgs.optLong(body, "conversationId");
        if (conversationId == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Field 'conversationId' is required");
            throw ApiResponses.unreachable();
        }
        var server = JsonBodyReader.requiredOr400(body, "server");
        var tool = JsonBodyReader.requiredOr400(body, "tool");
        var arguments = body.get("arguments");
        if (arguments != null && !arguments.isJsonNull() && !arguments.isJsonObject()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Field 'arguments' must be an object");
        }
        // No request transaction: the grant check and its audit row commit before the call goes out, as for a model's call.
        var agent = Tx.run(() -> Conversation.<Conversation>findById(conversationId) instanceof Conversation c ? c.agent : null);
        if (agent == null) {
            notFound();
            throw ApiResponses.unreachable();
        }
        if (!McpViewTools.webChatTurn(conversationId)) {
            renderJSON(gson.toJson(viewError(VIEW_NOT_WEB_CHAT)));
        }
        renderJSON(gson.toJson(callForView(agent, server, tool,
                arguments instanceof JsonObject args ? args : new JsonObject())));
    }

    /**
     * GET /api/mcp-servers/elicitations — the forms MCP servers are waiting on the operator to answer in a web-chat
     * conversation, oldest first.
     */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = McpElicitations.Question.class))))
    @Operation(summary = "List the MCP servers' forms waiting for the operator in a web-chat conversation")
    @AgentAccess(value = OPERATOR_ONLY, reason = "a server's question is the operator's to answer")
    public static void elicitations(@Nullable Long conversationId) {
        if (conversationId == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Field 'conversationId' is required", KEY_FIELD, "conversationId");
            throw ApiResponses.unreachable();
        }
        renderJSON(gson.toJson(McpElicitations.pendingFor(conversationId)));
    }

    /**
     * POST /api/mcp-servers/elicitations/{id} — the operator's answer to a server's form: {@code accept} with its
     * values, {@code decline} or {@code cancel}. An accept that fails the form's schema is a 400 naming the field,
     * and the form stays open; a form no longer waiting is a 404.
     */
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = ElicitationAnswer.class)))
    @Operation(summary = "Answer an MCP server's form: accept with its values, decline or cancel")
    @AgentAccess(value = OPERATOR_ONLY, reason = "only the operator answers a server's question")
    public static void answerElicitation(String id) {
        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        var action = body.get("action") instanceof JsonPrimitive p && p.isString() ? p.getAsString() : null;
        switch (McpElicitations.resolve(id, action, body.get("content"))) {
            case McpElicitations.Outcome.Answered(var taken) -> ApiResponses.ok("action", taken);
            case McpElicitations.Outcome.NotPending _ ->
                    ApiResponses.error(404, ApiResponses.NOT_FOUND, "This question is no longer waiting for an answer.");
            case McpElicitations.Outcome.Refused(var field, var message) ->
                    ApiResponses.error(400, ApiResponses.INVALID_REQUEST, message, KEY_FIELD, field);
        }
    }

    private static JsonObject callForView(Agent agent, String server, String tool, JsonObject arguments) {
        if (McpConnectionManager.status(server) != McpServer.Status.CONNECTED) return viewError(VIEW_NOT_CONNECTED);
        if (McpConnectionManager.requiresApproval(server)) return viewError(VIEW_NEEDS_APPROVAL);
        var def = McpConnectionManager.tools(server).stream()
                .filter(d -> d.name().equals(tool) && d.visibleToApp()).findFirst().orElse(null);
        if (def == null) return viewError(VIEW_NOT_FOR_APP);
        CallToolResult result;
        try {
            result = new McpToolAdapter(server, def, McpConnectionManager::callTool).callFromView(arguments, agent);
        } catch (IOException | RuntimeException e) {
            EventLogger.warn("MCP_APPS", "MCP server '%s' tool '%s' failed for its view: %s"
                    .formatted(server, tool, ApiResponses.messageOf(e)));
            return viewError(VIEW_CALL_FAILED);
        }
        if (result == null) return viewError(VIEW_NOT_ALLOWED);
        var out = new JsonObject();
        out.add("result", result.forView());
        return out;
    }

    private static JsonObject viewError(String message) {
        var out = new JsonObject();
        out.addProperty("error", message);
        return out;
    }

    /** One plain line under a sandbox, which a frame shows as a view that never initializes. */
    private static void renderUnavailable(int status, String message) {
        response.status = status;
        response.setHeader("Content-Security-Policy", "default-src 'none'; sandbox");
        response.contentType = "text/plain; charset=utf-8";
        renderText(message);
    }

    // ==================== helpers ====================

    private static McpServer requireServer(Long id) {
        return requireFound(McpServerService.findById(id));
    }

    @SuppressWarnings("java:S2259")
    private static McpServer requireFound(@Nullable McpServer row) {
        if (row != null) return row;
        notFound();
        throw new AssertionError("notFound() did not throw");
    }

    private static void restoreMaskedSecrets(JsonObject body, McpServerService.TransportConfig stored) {
        var refusal = McpServerService.restoreMaskedSecrets(body, stored);
        if (refusal != null) ApiResponses.error(400, ApiResponses.INVALID_REQUEST, refusal);
    }

    /**
     * A STDIO server is a command this JVM spawns, behind the Main Agent's fence unless the
     * operator runs it without it ({@code McpServerFence}), and outside the shell
     * allowlist. That is the operator's authority to delegate, and {@code main} holds it;
     * a custom agent gets HTTP transports only (JCLAW-1270).
     */
    private static void requireMainForStdio(McpServer.Transport transport) {
        if (transport == McpServer.Transport.STDIO && !RequestPrincipal.isOperatorOrMainAgent()) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE,
                    "A STDIO MCP server runs a local command; only the operator or the main agent "
                            + "may configure one. Use an HTTP transport, or ask the operator.");
        }
    }

    @SuppressWarnings("java:S2259")
    private static McpServer.Transport readTransport(JsonObject body) {
        var raw = JsonBodyReader.requiredOr400(body, KEY_TRANSPORT);
        try {
            return McpServer.Transport.valueOf(raw.toUpperCase());
        } catch (IllegalArgumentException _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Unknown transport '%s' (expected STDIO or HTTP)".formatted(raw));
            throw ApiResponses.unreachable();
        }
    }

    /**
     * JF-396, JF-718: the operator's three loosenings of the fence a stdio server starts behind. Each is the operator's
     * alone to change, an unchanged echo being no change, applies to a stdio server only, and a listed file must be one
     * the fence hides and never the key file.
     */
    private static void applyFence(McpServer row, JsonObject body) {
        var unfenced = readFenceSwitch(body, KEY_RUN_UNFENCED);
        var readable = readFenceReadable(body);
        var opensApps = readFenceSwitch(body, KEY_MAY_OPEN_APPS);
        var refusal = McpServerFence.changeRefusal(RequestPrincipal.isAgentOriginated(), row, unfenced, readable, opensApps);
        if (refusal != null) ApiResponses.error(403, ApiResponses.OPERATOR_ONLY, refusal);
        boolean loosens = Boolean.TRUE.equals(unfenced) || readable != null && !readable.isEmpty()
                || Boolean.TRUE.equals(opensApps);
        if (loosens && row.transport != McpServer.Transport.STDIO) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, ("%s, %s and %s apply to a STDIO server only: JClaw"
                    + " starts no process for an HTTP one.").formatted(KEY_RUN_UNFENCED, KEY_FENCE_READABLE, KEY_MAY_OPEN_APPS));
        }
        if (unfenced != null) row.runUnfenced = unfenced;
        if (readable != null) row.fenceReadable = readable.isEmpty() ? null : String.join("\n", readable);
        if (opensApps != null) row.mayOpenApps = opensApps;
    }

    /**
     * JF-799: a save that loosens a stdio server's fence ({@link McpServerFence#loosens}) is refused while its command, or
     * the {@code #!} line of a script it starts through (JF-859), is a shell given a command line, which the program lock
     * cannot read, or a uv run that leaves its Python to uv, while such a line does not say which program env runs, and
     * while a process an agent's commands left running could still change what the save locks.
     */
    private static void refuseLooseningUnlocked(McpServer row, McpServerFence.@Nullable Looseness before) {
        if (!McpServerFence.loosens(before, row)) return;
        var commandLine = LoosenedServerPrograms.commandLineRefusal(row);
        if (commandLine != null) ApiResponses.error(400, ApiResponses.INVALID_REQUEST, commandLine);
        var shebang = LoosenedServerPrograms.shebangRefusal(row);
        if (shebang != null) ApiResponses.error(400, ApiResponses.INVALID_REQUEST, shebang);
        var uvPython = LoosenedServerPrograms.uvPythonRefusal(row);
        if (uvPython != null) ApiResponses.error(400, ApiResponses.INVALID_REQUEST, uvPython);
        var running = McpServerFence.runningProcessesRefusal(row.name);
        if (running != null) ApiResponses.error(409, ApiResponses.CONFLICT, running);
    }

    /**
     * The operator's save records the project files where a loosened server starts (JF-797), and on Linux the server's
     * start is refused while one has been made since. A save takes in only files the operator confirmed: one that would
     * add a file, or one made in place of a recorded one, is refused, listing them, unless it names each, so a save made
     * for another reason never takes in a file the Main Agent's command made. Switching a server off is never refused,
     * and keeps the record; so does the Main Agent's save, or its command could make a file and its save then let the
     * server start through it.
     */
    private static void recordProjectFiles(McpServer row, JsonObject body) {
        var accepted = acceptedProjectFiles(body);
        if (RequestPrincipal.isAgentOriginated()) return;
        var record = LoosenedServerPrograms.recordFor(row);
        var unconfirmed = LoosenedServerPrograms.unconfirmed(row.savedProjectFiles, record, accepted);
        if (unconfirmed.isEmpty()) {
            row.savedProjectFiles = record;
        } else if (row.enabled) {
            ApiResponses.error(409, ApiResponses.CONFLICT, LoosenedServerPrograms.unconfirmedRefusal(row.name, unconfirmed),
                    KEY_PATHS, unconfirmed);
        }
    }

    private static List<String> acceptedProjectFiles(JsonObject body) {
        var value = body.get(KEY_ACCEPT_PROJECT_FILES);
        if (value == null || value.isJsonNull()) return List.of();
        var paths = new ArrayList<String>();
        if (value.isJsonArray()) {
            for (var path : value.getAsJsonArray()) {
                if (!path.isJsonPrimitive() || !path.getAsJsonPrimitive().isString()) break;
                paths.add(path.getAsString());
            }
            if (paths.size() == value.getAsJsonArray().size()) return paths;
        }
        ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "acceptProjectFiles must be a list of paths");
        throw ApiResponses.unreachable();
    }

    private static void requireOperatorWhileFenceLoosened(McpServer row) {
        var refusal = McpServerFence.startChangeRefusal(RequestPrincipal.isAgentOriginated(), row);
        if (refusal != null) ApiResponses.error(403, ApiResponses.OPERATOR_ONLY, refusal);
    }

    private static @Nullable Boolean readFenceSwitch(JsonObject body, String key) {
        var el = body.get(key);
        if (el == null || el.isJsonNull()) return null;
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, key + " must be true or false");
        }
        return el.getAsBoolean();
    }

    /** The body's read list, stripped and each path once, or null when it carries none; a path the fence cannot list is a 400. */
    private static @Nullable List<String> readFenceReadable(JsonObject body) {
        var el = body.get(KEY_FENCE_READABLE);
        if (el == null || el.isJsonNull()) return null;
        if (!el.isJsonArray()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, KEY_FENCE_READABLE + " must be a list of file paths");
        }
        var paths = new ArrayList<String>();
        for (var item : el.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                ApiResponses.error(400, ApiResponses.INVALID_REQUEST, KEY_FENCE_READABLE + " must be a list of file paths");
            }
            paths.add(item.getAsString());
        }
        var normalized = McpServerFence.normalize(paths);
        for (var path : normalized) {
            var rejection = McpServerFence.readableRejection(path);
            if (rejection != null) ApiResponses.error(400, ApiResponses.INVALID_REQUEST, rejection);
        }
        return normalized;
    }

    /** Which channels see a server's view tools is the operator's to change; an unchanged echo is no change. */
    private static void requireOperatorForViewToolsChange(boolean current, @Nullable Boolean requested) {
        if (requested == null || requested == current) return;
        if (RequestPrincipal.isAgentOriginated()) {
            ApiResponses.error(403, ApiResponses.OPERATOR_ONLY,
                    "offerViewToolsEverywhere is operator-only. A server's view tools are already offered in the operator's "
                            + "web chat; this setting only extends them to other channels, tasks and subagents.");
        }
    }

    /** The body's view-tools setting, or null when it carries none; anything but a JSON boolean is a 400. */
    private static @Nullable Boolean readViewToolsEverywhere(JsonObject body) {
        var el = body.get(KEY_VIEW_TOOLS_EVERYWHERE);
        if (el == null || el.isJsonNull()) return null;
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, KEY_VIEW_TOOLS_EVERYWHERE + " must be true or false");
        }
        return el.getAsBoolean();
    }

    /** The body's protocol setting, or null when it carries none. */
    @SuppressWarnings("java:S2259")
    private static McpServer.@Nullable Protocol readProtocol(JsonObject body) {
        var raw = JsonArgs.optString(body, KEY_PROTOCOL);
        if (raw == null) return null;
        try {
            return McpServer.Protocol.valueOf(raw.toUpperCase());
        } catch (IllegalArgumentException _) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "Unknown protocol '%s' (expected AUTOMATIC or HANDSHAKE)".formatted(raw));
            throw ApiResponses.unreachable();
        }
    }

    private static boolean touchesTransportConfig(JsonObject body) {
        return body.has(KEY_TRANSPORT) || body.has("command") || body.has("args")
                || body.has("env") || body.has("url") || body.has("headers");
    }
}
