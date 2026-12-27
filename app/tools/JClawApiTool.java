package tools;

import agents.AgentRunner;
import agents.DangerousActionGate;
import agents.ToolAction;
import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.AgentAccess;
import controllers.AgentAccessGate;
import controllers.RequestPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import models.Agent;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.jspecify.annotations.Nullable;
import play.Play;
import play.mvc.ActionInvoker;
import play.mvc.Router;
import services.EventLogger;
import services.InternalApiTokenService;
import utils.HttpFactories;
import utils.HttpKeys;
import utils.JsonArgs;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Call JClaw's own HTTP API from an agent (JCLAW-282).
 *
 * <p>Pairs with the {@code jclaw-api} skill: the SKILL.md documents how to drive
 * the API in prose; the model picks paths, verbs, and bodies and calls this tool
 * to perform the request. One generic tool keeps the agent surface narrow while
 * the skill's text steers the model toward useful operations.
 *
 * <p><b>Path-only input.</b> The model supplies a path like
 * {@code /api/mcp-servers}; this tool prepends the loopback URL
 * {@code http://127.0.0.1:<http.port>} so the host portion can never
 * be redirected by the LLM. Skipping {@link utils.SsrfGuard} is safe
 * because the model never controls the host -- the only network destination
 * is the same JVM's HTTP listener.
 *
 * <p><b>Bearer auth.</b> Every request carries the auto-managed internal
 * token from {@link InternalApiTokenService}, whose owner is {@code "system"}, plus
 * {@link RequestPrincipal#AGENT_ID_HEADER} naming the calling agent -- one token serves every
 * agent, so the credential alone cannot say which one is calling (JCLAW-1270).
 *
 * <p><b>Default-deny.</b> A route is callable only where its action declares
 * {@link controllers.AgentAccess} {@code OPEN} or {@code OWN_ONLY}; an action that declares
 * nothing is refused, so a newly-added endpoint is unreachable until someone opts it in. This
 * check is not the security boundary -- {@link controllers.AgentAccessGate} enforces the same
 * annotation at the request layer, so an agent that reached the route by some other means is
 * refused there too.
 *
 * <p>The gate runs on {@link HttpUrl#encodedPath()} rather than on the model's string, so a
 * path cannot resolve past it on its way out -- {@code /api/skills/x/files/../../../logs} left
 * as {@code /api/logs} when checked raw, and normalizing also keeps a path from escaping
 * {@code /api/} into the routes file's {@code {controller}/{action}} catch-all (JCLAW-1227).
 * Catalog text comes from the Swagger {@code @Operation} summary and {@code @RequestBody}
 * schema, synthesized from the action name and request DTO when those are absent.
 */
public class JClawApiTool implements ToolRegistry.Tool {

    public static final String TOOL_NAME = "jclaw_api";

    /** The Logs page category of the line every call writes ({@link #logCall}). */
    public static final String LOG_CATEGORY = TOOL_NAME;
    private static final int MAX_LOGGED_PATH = 200;
    private static final int MAX_LOGGED_FIELDS = 12;

    /** JF-148: what a call gets on a turn the tool is not offered on. */
    private static final String NOT_AN_OWNER_TURN = "jclaw_api is not available in a conversation the owner didn't start.";

    private static final String KEY_ACTION = "action";
    private static final String ACTION_CALL = "call";
    private static final String ACTION_DISCOVER = "discover";

    private static final String KEY_FILTER = "filter";
    private static final String KEY_METHOD = "method";
    private static final String KEY_PATH = "path";
    private static final String KEY_BODY = "body";
    private static final String KEY_QUERY = "query";
    private static final String KEY_CHAR_OFFSET = "charOffset";

    /** Every callable path must start with this prefix (the three gate checks share it). */
    private static final String API_PREFIX = "/api/";

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    public static final int MAX_RESPONSE_CHARS = 50_000;

    /**
     * Appended to a write's response cut at {@link #MAX_RESPONSE_CHARS}: shown, full length, dropped. The stored tool
     * message is the cut copy, so {@code ccr_retrieve} has nothing more to return, which a model expected it to (JF-145).
     */
    private static final String TRUNCATED = """


            [Truncated: %d of %d characters shown, %d dropped. The dropped part was not kept, so ccr_retrieve cannot \
            return it. Narrow the request instead: read one item through its own route, or pass a limit or a \
            filter.]""";
    /**
     * Appended to a GET cut at {@link #MAX_RESPONSE_CHARS}: the range shown, the full length and the
     * {@code charOffset} that reads on. One item can be longer than the cap, and its own read is then the
     * narrowest request there is (JF-282).
     */
    private static final String READ_ON = """


            [Truncated: characters %d to %d of %d shown. ccr_retrieve cannot return the rest; read on with \
            charOffset=%d. For a list, narrow the request first: pass a limit or a filter, or read one item through \
            its own route.]""";
    /** Appended to the part a {@code charOffset} read that reaches the end of the response. */
    private static final String LAST_PART = "\n\n[Characters %d to %d of %d shown: the end of the response.]";
    private static final List<String> ALLOWED_METHODS =
            List.of("GET", "POST", "PUT", "PATCH", "DELETE");

    /** JCLAW-844: the mutating subset of {@link #ALLOWED_METHODS}. A jclaw_api call
     *  with one of these verbs can create/alter server-side state (create an MCP
     *  server = arbitrary local exec, set a provider baseUrl = SSRF, promote a
     *  skill), so it routes through {@link agents.DangerousActionGate}; GET and
     *  discovery are reads. */
    private static final Set<String> MUTATING_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    @Override public String name() { return TOOL_NAME; }
    @Override public String category() { return "System"; }
    @Override public String icon() { return "cog"; }

    @Override
    public List<ToolAction> actions() {
        return List.of(
                new ToolAction(ACTION_CALL, "Invoke a JClaw API endpoint via method and path"),
                new ToolAction(ACTION_DISCOVER, "List the callable API endpoints, optionally filtered")
        );
    }

    @Override
    public String shortDescription() {
        return "Call JClaw's own HTTP API (loopback only, bearer-auth handled internally).";
    }

    @Override
    public String description() {
        return """
                Invoke JClaw's own API by HTTP method + path, or discover what is callable. \
                Set action="discover" to list the callable endpoints (verb, path, summary, body hint); \
                pass an optional `filter` substring to narrow the list. \
                To invoke one, omit action (or action="call") and pass `method` and `path` like "/api/agents" -- never a full URL; \
                for mutating verbs (POST/PUT/PATCH/DELETE), pass `body` as a JSON object. \
                A GET response over 50,000 characters is cut, and its marker names the `charOffset` that reads the next part. \
                Prefer discover over guessing paths; never call an endpoint that discover does not list.""";
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                SchemaKeys.PROPERTIES, Map.of(
                        KEY_ACTION, Map.of(
                                SchemaKeys.TYPE, SchemaKeys.STRING,
                                SchemaKeys.ENUM, List.of(ACTION_CALL, ACTION_DISCOVER),
                                SchemaKeys.DESCRIPTION, "\"discover\" lists the callable endpoints; \"call\" (default) invokes one via method+path"),
                        KEY_FILTER, Map.of(
                                SchemaKeys.TYPE, SchemaKeys.STRING,
                                SchemaKeys.DESCRIPTION, "Optional substring for action=discover; narrows results by path or summary"),
                        KEY_METHOD, Map.of(
                                SchemaKeys.TYPE, SchemaKeys.STRING,
                                SchemaKeys.ENUM, ALLOWED_METHODS,
                                SchemaKeys.DESCRIPTION, "HTTP method (required when action=call)"),
                        KEY_PATH, Map.of(
                                SchemaKeys.TYPE, SchemaKeys.STRING,
                                SchemaKeys.DESCRIPTION, "JClaw API path starting with /api/ (required when action=call), e.g. /api/agents"),
                        KEY_BODY, Map.of(
                                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                                SchemaKeys.DESCRIPTION, "JSON request body for POST/PUT/PATCH; omit for GET/DELETE",
                                SchemaKeys.ADDITIONAL_PROPERTIES, true),
                        KEY_QUERY, Map.of(
                                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                                SchemaKeys.DESCRIPTION, "Query parameters as key->string-value pairs",
                                SchemaKeys.ADDITIONAL_PROPERTIES, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING)),
                        KEY_CHAR_OFFSET, Map.of(
                                SchemaKeys.TYPE, SchemaKeys.INTEGER,
                                SchemaKeys.DESCRIPTION, "GET only: the character to read the response from, as a cut "
                                        + "response's marker names. Each part fetches the route again. Not a list's row "
                                        + "offset, which goes in query.")
                )
        );
    }

    /** Stateless HTTP call over loopback -- safe to invoke in parallel
     *  for the GET case. The mutating branches funnel through Play's
     *  per-request JPA tx, so backend-side concurrency is governed by
     *  the controllers, not this tool. */
    @Override public boolean parallelSafe() { return true; }

    /**
     * JCLAW-844: {@code jclaw_api} is a universal proxy to every JClaw controller,
     * so its danger depends on the specific call rather than on the tool. A mutating
     * verb (POST/PUT/PATCH/DELETE) can create an MCP server (arbitrary local command
     * execution via a STDIO transport), point a provider {@code baseUrl} at an
     * internal host (SSRF), or promote a skill outside its root -- all actions the
     * native {@code exec} tool gates -- so it must route through
     * {@link agents.DangerousActionGate} with the agent's real conversation origin.
     * Reads ({@code GET}) and {@code action="discover"} are not dangerous (read
     * secret-exposure is handled at the serialization seam, JCLAW-780). A malformed,
     * action-only, or method-less call is a no-op in {@link #execute}, so it is
     * classified non-dangerous rather than raising a spurious approval prompt.
     */
    @Override
    public boolean dangerous(String argsJson) {
        if (argsJson == null) return false;
        JsonObject args;
        try {
            args = JsonParser.parseString(argsJson).getAsJsonObject();
        } catch (RuntimeException _) {
            return false;   // execute() rejects malformed args before any request
        }
        var action = stringField(args, KEY_ACTION);
        if (action != null && ACTION_DISCOVER.equalsIgnoreCase(action)) {
            return false;   // discovery only lists endpoints
        }
        var method = stringField(args, KEY_METHOD);
        return method != null && MUTATING_METHODS.contains(method.toUpperCase(Locale.ROOT));
    }

    /** The endpoint list is what the model builds its calls from. */
    @Override
    public boolean verbatimResult(String argsJson) {
        try {
            return ACTION_DISCOVER.equalsIgnoreCase(stringField(JsonParser.parseString(argsJson).getAsJsonObject(), KEY_ACTION));
        } catch (RuntimeException _) {
            return false;
        }
    }

    @Override
    public String execute(String argsJson, Agent agent) {
        // Not offered on such a turn either; this is the net for a site that offers it anyway. A fire has no
        // conversation, so its task decides.
        var turnConversationId = ToolContext.conversationId();
        var ownerReadsAlone = turnConversationId != null && DangerousActionGate.ownerReadsAlone(turnConversationId);
        var offered = turnConversationId != null ? ownerReadsAlone
                : AgentRunner.fireOffersOwnerTools(ToolContext.taskRunId());
        if (!offered) {
            return NOT_AN_OWNER_TURN;
        }
        JsonObject args;
        try {
            args = JsonParser.parseString(argsJson).getAsJsonObject();
        } catch (RuntimeException e) {
            return "Error: arguments are not valid JSON: " + e.getMessage();
        }

        var action = stringField(args, KEY_ACTION);
        if (action != null && ACTION_DISCOVER.equalsIgnoreCase(action)) {
            return discover(stringField(args, KEY_FILTER));
        }

        var methodRaw = stringField(args, KEY_METHOD);
        var path = stringField(args, KEY_PATH);
        if (methodRaw == null || path == null) {
            return "Error: both 'method' and 'path' are required";
        }
        var method = methodRaw.toUpperCase(Locale.ROOT);
        if (!ALLOWED_METHODS.contains(method)) {
            return "Error: method must be one of " + ALLOWED_METHODS + " -- got: " + methodRaw;
        }
        var offset = charOffset(args);
        if (offset == null) {
            return "Error: charOffset must be a whole number of characters, 0 or more -- got: " + args.get(KEY_CHAR_OFFSET);
        }
        if (offset > 0 && !"GET".equals(method)) {
            return "Error: charOffset reads on through a GET response only -- sending a " + method
                    + " again could act twice.";
        }
        var origin = DangerousActionGate.effectiveOrigin(ToolContext.conversationId());
        var plan = plan(method, path, args);
        var call = plan.label() + bodyFields(method, args) + (offset > 0 ? " from character " + offset : "");
        HttpUrl url;
        switch (plan) {
            case Refuse refused -> {
                logCall(agent, origin, call + ": refused, " + refused.reason(), false);
                return refused.error();
            }
            case Send send -> url = send.url();
        }

        var requestBuilder = stampedRequest(url, agent, origin, ownerReadsAlone);
        RequestBody body = requestBodyFor(method, args);
        requestBuilder.method(method, body);

        try (var response = HttpFactories.general().newCall(requestBuilder.build()).execute()) {
            var status = response.code();
            var text = response.body().string();
            logCall(agent, origin, call + ": HTTP " + status + (status >= 400 ? errorCode(text) : ""), status < 400);
            // An error is read from its start: it is short, and it is what the model has to act on.
            var from = status >= 400 ? 0 : offset;
            if (from > 0 && from >= text.length()) {
                return "Error: charOffset %d is at or past the end of the response, which is %d characters long."
                        .formatted(from, text.length());
            }
            text = part(method, text, from);
            var note = response.header(RequestPrincipal.AGENT_NOTE_HEADER);
            return note == null || note.isBlank()
                    ? "HTTP %s\n%s".formatted(status, text)
                    : "HTTP %s\nNote: %s\n%s".formatted(status, note.strip(), text);
        } catch (IOException e) {
            logCall(agent, origin, call + ": failed, " + e.getMessage(), false);
            return "Error: HTTP request failed: " + e.getMessage();
        }
    }

    /** A request to {@code url} that carries who is calling: the agent, and the turn it is calling from. */
    private static Request.Builder stampedRequest(HttpUrl url, @Nullable Agent agent, @Nullable String origin,
            boolean ownerReadsAlone) {
        var requestBuilder = new Request.Builder()
                .url(url)
                .header("Authorization", "Bearer " + InternalApiTokenService.token())
                .header(HttpKeys.ACCEPT, HttpKeys.APPLICATION_JSON);

        // JCLAW-1270: stamped from the Agent the registry hands us, never from the model's
        // arguments. A null agent is a test driving the tool; the unstamped request reads as an
        // unidentified agent, which agent-scoped routes refuse.
        if (agent != null && agent.id != null) {
            requestBuilder.header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(agent.id));
        }
        // JCLAW-1021: a task this call creates or edits is judged by the turn that asked for it,
        // exactly as task_manager records it; no origin means no header, which reads as UNKNOWN.
        if (origin != null) {
            requestBuilder.header(RequestPrincipal.CALLER_ORIGIN_HEADER, origin);
        }
        var conversationId = ToolContext.conversationId();
        if (conversationId != null) {
            requestBuilder.header(RequestPrincipal.CALLER_CONVERSATION_HEADER, String.valueOf(conversationId));
        }
        // JF-148: a task this call creates keeps jclaw_api on its fires only when it was asked for where the owner reads alone.
        if (ownerReadsAlone) {
            requestBuilder.header(RequestPrincipal.CALLER_OWNER_READS_ALONE_HEADER, "true");
        }
        return requestBuilder;
    }

    /** The {@code charOffset} argument: 0 when absent, null when it is not a whole number of 0 or more. */
    private static @Nullable Integer charOffset(JsonObject args) {
        var raw = args.get(KEY_CHAR_OFFSET);
        if (raw == null || raw.isJsonNull()) return 0;
        if (!raw.isJsonPrimitive() || raw.getAsJsonPrimitive().isBoolean()) return null;
        try {
            var n = new BigDecimal(raw.getAsString().strip());
            return n.signum() < 0 ? null : n.intValueExact();
        } catch (NumberFormatException | ArithmeticException _) {
            return null;
        }
    }

    /**
     * What a call shows of {@code text} from character {@code from}: at most {@link #MAX_RESPONSE_CHARS}, with a
     * marker when more follows or when a read-on reaches the end. Only a GET reads on, since a repeated write could
     * act twice, so a cut write keeps JF-145's marker. {@code from} is below the length whenever it is above 0.
     */
    private static String part(String method, String text, int from) {
        var length = text.length();
        var end = from + Math.min(MAX_RESPONSE_CHARS, length - from);
        var shown = text.substring(from, end);
        if (end < length) {
            return shown + ("GET".equals(method)
                    ? READ_ON.formatted(from, end - 1, length, end)
                    : TRUNCATED.formatted(MAX_RESPONSE_CHARS, length, length - MAX_RESPONSE_CHARS));
        }
        return from == 0 ? shown : shown + LAST_PART.formatted(from, end - 1, length);
    }

    /** The endpoint the request reaches, or the one asked for and why it is refused, as {@link #plan} decides. */
    @Override
    public @Nullable String describeCall(String argsJson) {
        JsonObject args;
        try {
            args = JsonParser.parseString(argsJson).getAsJsonObject();
        } catch (RuntimeException _) {
            return null;
        }
        var action = stringField(args, KEY_ACTION);
        var method = stringField(args, KEY_METHOD);
        var path = stringField(args, KEY_PATH);
        if ((action != null && ACTION_DISCOVER.equalsIgnoreCase(action)) || method == null || path == null) return null;
        return switch (plan(method.toUpperCase(Locale.ROOT), path, args)) {
            case Send send -> send.label();
            case Refuse refused -> refused.label() + " (refused: " + refused.reason() + ")";
        };
    }

    /**
     * Where a call goes: the request it sends, or why it is refused before anything is sent. {@link #execute}, its
     * log line and {@link #describeCall} read the same plan, so the approval prompt names the endpoint the request
     * reaches: the path {@link HttpUrl} resolved, which the gate reads too, never the string the model wrote, where
     * {@code /api/agents/7/%2e%2e/%2e%2e/mcp-servers} would read as an agent edit.
     */
    private sealed interface Plan permits Send, Refuse {
        String label();
    }

    private record Send(String label, HttpUrl url) implements Plan {}

    /** {@code reason} is for the log and the prompt, {@code error} for the model. */
    private record Refuse(String label, String reason, String error) implements Plan {}

    private static Plan plan(String method, String path, JsonObject args) {
        var asked = callLabel(method, withoutQuery(path));
        if (!path.startsWith(API_PREFIX)) {
            return new Refuse(asked, "not an /api/ path", "Error: path must start with /api/ -- got: " + path);
        }
        var unnormalized = unnormalizedReason(path);
        if (unnormalized != null) {
            return new Refuse(asked, "the path contains " + unnormalized,
                    "Error: path contains %s and cannot be invoked through jclaw_api -- pass the resolved path. Got: %s"
                            .formatted(unnormalized, path));
        }
        var url = buildUrl(path, args);
        if (url == null) {
            return new Refuse(asked, "not a valid URL", "Error: could not construct URL for path: " + path);
        }
        // Gate the path that will actually be sent, not the one the model typed: HttpUrl
        // resolves dot-segments while parsing (JCLAW-1227).
        var gatedPath = url.encodedPath();
        var call = callLabel(method, gatedPath);
        // Default-deny, the same set `discover` advertises; AgentAccessGate re-checks it.
        if (!isCallable(method, gatedPath)) {
            return new Refuse(call, "not callable through jclaw_api",
                    "Error: %s %s is not callable through jclaw_api (no such endpoint, or it is operator-only). "
                            .formatted(method, gatedPath)
                            + "Use action=\"discover\" to list the callable endpoints.");
        }
        return new Send(call, url);
    }

    /**
     * One line per call, reads and refusals included: a standing grant covers every jclaw_api write, so this is
     * where the operator sees which actions an agent took. The body's values stay out of it, since an MCP
     * server's env or a provider's key would land in the log; the field names say what the call set.
     */
    private static void logCall(@Nullable Agent agent, @Nullable String origin, String message, boolean ok) {
        var agentName = agent == null ? null : agent.name;
        if (ok) {
            EventLogger.info(LOG_CATEGORY, agentName, origin, message);
        } else {
            EventLogger.warn(LOG_CATEGORY, agentName, origin, message);
        }
    }

    /** A long path keeps both ends: the start names the route, the end the row or file it reaches. */
    private static String callLabel(String method, String path) {
        if (path.length() <= MAX_LOGGED_PATH) return method + " " + path;
        var half = MAX_LOGGED_PATH / 2;
        return method + " " + path.substring(0, half) + "…" + path.substring(path.length() - half);
    }

    private static String withoutQuery(String path) {
        int q = path.indexOf('?');
        return q >= 0 ? path.substring(0, q) : path;
    }

    /** {@code " (body: a, b)"} for what a call sends, or "" for none: a GET sends no body ({@link #requestBodyFor}). */
    private static String bodyFields(String method, JsonObject args) {
        if ("GET".equals(method) || !args.has(KEY_BODY) || !args.get(KEY_BODY).isJsonObject()) return "";
        var keys = List.copyOf(args.getAsJsonObject(KEY_BODY).keySet());
        if (keys.isEmpty()) return "";
        var shown = String.join(", ", keys.subList(0, Math.min(keys.size(), MAX_LOGGED_FIELDS)));
        return " (body: " + shown + (keys.size() > MAX_LOGGED_FIELDS ? ", +" + (keys.size() - MAX_LOGGED_FIELDS) + " more" : "")
                + ")";
    }

    /** The {@code code} a JClaw error body carries ({@code agent_scope}, {@code invalid_request}), or "". */
    private static String errorCode(String text) {
        try {
            var code = JsonParser.parseString(text).getAsJsonObject().get("code");
            return code != null && code.isJsonPrimitive() ? " " + code.getAsString() : "";
        } catch (RuntimeException _) {
            return "";
        }
    }

    /**
     * Why {@code path} must be refused before it is parsed, or {@code null} when it is clean.
     * Each form makes the string the model wrote disagree with the URL that leaves: a
     * dot-segment or a backslash resolves elsewhere (measured on OkHttp 5.5.0 --
     * {@code /api/foo\bar} parses as {@code /api/foo/bar}), a {@code #} truncates the rest
     * including the query, and an empty segment is a path the router and the gate can read
     * differently. Refusing is safe because none of them can be part of a real JClaw route.
     */
    private static @Nullable String unnormalizedReason(String path) {
        if (path.indexOf('#') >= 0) return "a '#'";
        var pathPart = withoutQuery(path);
        if (pathPart.indexOf('\\') >= 0) return "a backslash";
        if (pathPart.contains("//")) return "an empty path segment ('//')";
        for (var segment : pathPart.split("/", -1)) {
            if (".".equals(segment) || "..".equals(segment)) return "a dot-segment";
        }
        return null;
    }

    private static @Nullable HttpUrl buildUrl(String path, JsonObject args) {
        var port = Play.configuration.getProperty("http.port", "9000");
        var base = "http://127.0.0.1:" + port + path;
        var parsed = HttpUrl.parse(base);
        if (parsed == null) return null;
        var builder = parsed.newBuilder();
        if (args.has(KEY_QUERY) && args.get(KEY_QUERY).isJsonObject()) {
            for (var entry : args.getAsJsonObject(KEY_QUERY).entrySet()) {
                var v = entry.getValue();
                if (v == null || v.isJsonNull()) continue;
                builder.addQueryParameter(entry.getKey(),
                        v.isJsonPrimitive() ? v.getAsString() : v.toString());
            }
        }
        return builder.build();
    }

    /** OkHttp requires a (possibly-empty) body on POST/PUT/PATCH/DELETE
     *  but rejects one on GET. When the model declared a body for a
     *  body-less verb, we accept silently rather than fail -- the
     *  alternative would force the model to coordinate verb + body
     *  shape perfectly, which it sometimes doesn't. */
    private static @Nullable RequestBody requestBodyFor(String method, JsonObject args) {
        var bodyJson = args.has(KEY_BODY) && args.get(KEY_BODY).isJsonObject()
                ? args.getAsJsonObject(KEY_BODY) : null;
        if ("GET".equals(method)) return null;
        var serialized = bodyJson == null ? "{}" : bodyJson.toString();
        return RequestBody.create(serialized, JSON);
    }

    private static @Nullable String stringField(JsonObject obj, String key) {
        // Guard before delegating: optNonBlankString calls getAsString, which throws on
        // an object/array value (a JsonNull is also non-primitive).
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return null;
        return JsonArgs.optNonBlankString(obj, key);
    }

    // ---------------------------------------------------------------- discover

    /**
     * List the callable JClaw API endpoints. Scans the live route table and keeps
     * every {@code /api/} route whose action declares {@link controllers.AgentAccess}
     * {@code OPEN} or {@code OWN_ONLY}. The route table is the source of truth for
     * verb + path, so a newly-added endpoint shows up here at runtime as soon as it
     * declares a level -- and stays hidden until it does. Catalog text comes from the Swagger
     * {@code @Operation} summary and {@code @RequestBody} schema, synthesized from
     * the action name and request DTO when those are absent.
     */
    private static String discover(@Nullable String filter) {
        var needle = (filter == null || filter.isBlank()) ? null : filter.toLowerCase(Locale.ROOT);
        var entries = new ArrayList<String>();
        var seen = new HashSet<String>();
        for (var route : Router.routes) {
            Method m = resolveMethod(route.action);
            if (m == null) continue;                       // not a controller action
            var path = route.path;
            if (path == null || !path.startsWith(API_PREFIX)) continue;
            if (!agentMayCall(m)) continue;                // declared OPERATOR_ONLY, or undeclared
            var verb = (route.method == null || route.method.isBlank() || "*".equals(route.method))
                    ? "ANY" : route.method.toUpperCase(Locale.ROOT);
            if (!seen.add(verb + " " + path)) continue;
            var summary = summaryFor(m);
            if (needle != null
                    && !path.toLowerCase(Locale.ROOT).contains(needle)
                    && !summary.toLowerCase(Locale.ROOT).contains(needle)) {
                continue;
            }
            var line = "- " + verb + " " + path + " - " + summary;
            var bodyHint = bodyHintFor(m);
            if (!bodyHint.isBlank()) {
                line += "  [body: " + bodyHint + "]";
            }
            entries.add(line);
        }
        entries.sort(null);
        if (entries.isEmpty()) {
            return "No callable JClaw API endpoints found"
                    + (needle != null ? " matching \"" + filter + "\"." : ".");
        }
        return "Callable JClaw API endpoints (" + entries.size() + ")"
                + (needle != null ? " matching \"" + filter + "\"" : "")
                + ". Invoke one by calling this tool with method + path (and body for mutating verbs); "
                + "endpoints not listed here are operator-only and will be refused.\n\n"
                + String.join("\n", entries);
    }

    /**
     * Default-deny gate for {@code action="call"}: a concrete {@code (method, path)} is callable
     * only where its action declares {@link controllers.AgentAccess} {@code OPEN} or
     * {@code OWN_ONLY} -- mirroring exactly what {@link #discover} advertises. An endpoint that
     * exists but declares nothing is refused, which is also what keeps a nonexistent path
     * (matched only by the 404 catch-all) from granting.
     *
     * <p>{@code discover} compares route <em>patterns</em>; {@code call} receives a
     * <em>concrete</em> path, so the pattern match is delegated to the router's own
     * compiled regex via {@link Router.Route#matches(String, String)}.
     */
    public static boolean isCallable(String method, String path) {
        var matchPath = path;
        int q = matchPath.indexOf('?');
        if (q >= 0) matchPath = matchPath.substring(0, q);
        if (!matchPath.startsWith(API_PREFIX)) return false;
        for (var route : Router.routes) {
            Method m = resolveMethod(route.action);
            if (m == null) continue;                       // not a controller action
            if (!agentMayCall(m)) continue;                // declared OPERATOR_ONLY, or undeclared
            try {
                if (route.matches(method, matchPath) != null) return true;
            } catch (RuntimeException _) {
                // Defensive: a static/404 route whose matches() throws -- treat as a
                // non-match and keep scanning.
            }
        }
        return false;
    }

    /** An action the agent principal may invoke: anything the request layer would not refuse
     *  outright. {@code OWN_ONLY} counts — the row check happens inside the action. */
    private static boolean agentMayCall(Method m) {
        return AgentAccessGate.levelFor(m) != AgentAccess.Level.OPERATOR_ONLY;
    }

    /** Catalog summary for a discovered action: the Swagger {@code @Operation}
     *  summary if the action carries one (curated prose), else a humanized
     *  method name. */
    private static String summaryFor(Method m) {
        var op = m.getAnnotation(Operation.class);
        if (op != null && !op.summary().isBlank()) return op.summary();
        return humanize(m.getName());
    }

    /** Body-field hint for a discovered action: the request DTO's record-component
     *  names mined from the Swagger {@code @RequestBody} schema, else empty. */
    private static String bodyHintFor(Method m) {
        var rb = m.getAnnotation(io.swagger.v3.oas.annotations.parameters.RequestBody.class);
        if (rb == null) return "";
        for (var content : rb.content()) {
            Class<?> impl = content.schema().implementation();
            if (impl != null && impl != Void.class && impl.isRecord()) {
                var names = new ArrayList<String>();
                for (RecordComponent rc : impl.getRecordComponents()) {
                    names.add(rc.getName());
                }
                if (!names.isEmpty()) return String.join(", ", names);
            }
        }
        return "";
    }

    /** "deleteConversation" -> "delete conversation". Best-effort summary for
     *  actions that carry no {@code @Operation} summary. */
    private static String humanize(String methodName) {
        return methodName.replaceAll("([a-z0-9])([A-Z])", "$1 $2").toLowerCase(Locale.ROOT);
    }

    /**
     * Resolve a route's action string to its {@link Method}, or {@code null} if it
     * can't be resolved to a controller method. Defensive: many routes (static
     * dirs, 404, non-controller actions) don't map to a controller Method -- those
     * are simply skipped by callers, which is what makes the default-deny gate
     * still refuse non-controller routes.
     */
    private static @Nullable Method resolveMethod(String action) {
        if (action == null || action.isBlank()) return null;
        // Preferred: Play's own action resolver.
        try {
            Object[] resolved = ActionInvoker.getActionMethod(action);
            if (resolved != null && resolved.length >= 2 && resolved[1] instanceof Method m) {
                return m;
            }
        } catch (Exception _) {
            // fall through to manual resolution
        }
        // Fallback: resolve "Controller.method" by name off Play's classloader.
        // Context-free, so it works outside an HTTP request (e.g. unit tests).
        try {
            int dot = action.lastIndexOf('.');
            if (dot <= 0) return null;
            var className = action.substring(0, dot);
            var methodName = action.substring(dot + 1);
            if (!className.contains(".")) className = "controllers." + className;
            Class<?> cls = Play.classloader.loadClass(className);
            for (var candidate : cls.getDeclaredMethods()) {
                if (candidate.getName().equals(methodName)) {
                    return candidate;
                }
            }
        } catch (Exception _) {
            // not a resolvable controller action -- skip
        }
        return null;
    }
}
