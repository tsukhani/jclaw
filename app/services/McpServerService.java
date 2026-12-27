package services;

import com.google.errorprone.annotations.MustBeClosed;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.persistence.LockModeType;
import mcp.McpClient;
import mcp.McpConnectionManager;
import mcp.McpEraDetection;
import mcp.McpServerFence;
import mcp.McpToolDef;
import mcp.transport.McpStdioTransport;
import mcp.transport.McpStreamableHttpTransport;
import mcp.transport.McpTransport;
import models.JsonCredential;
import models.McpServer;
import okhttp3.HttpUrl;
import org.jspecify.annotations.Nullable;
import play.Play;
import play.db.jpa.JPA;
import utils.AppClock;
import utils.SsrfGuard;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Service helpers for the MCP server admin surface (JCLAW-33).
 *
 * <p>Splits responsibilities into three concerns the controller would
 * otherwise mix together:
 *
 * <ul>
 *   <li>{@link #composeConfigJson} / {@link #explodeConfigJson} —
 *       symmetric translation between the form-friendly flat shape
 *       (transport, command/args/env OR url/headers) the API exchanges
 *       and the {@code McpServer.configJson} TEXT column the runtime
 *       reads.</li>
 *   <li>{@link #syncRuntime} — orchestrate the in-memory connection
 *       state (connect / restart / disconnect) when a row is created,
 *       updated, or deleted.</li>
 *   <li>{@link #testConnection} — synchronous "Test connection"
 *       handler: spin a throwaway {@link McpClient} with the candidate
 *       config, detect its protocol era and list its tools, return
 *       success+tool count or error. Doesn't disturb any active connection for the row.</li>
 * </ul>
 */
public final class McpServerService {

    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(10);

    private McpServerService() {}

    // ==================== view / list ====================

    /**
     * Snapshot of a single advertised tool on an MCP server. Exposed
     * inside {@link View#tools}, which {@code GET /api/mcp-servers/{id}} returns
     * and the list leaves out; the MCP Servers page reads it when a server's tool
     * list is expanded.
     *
     * @param name        tool name from the MCP server's {@code tools/list}
     * @param description tool description from the MCP server
     */
    public record ToolInfo(String name, String description) {}

    /**
     * Snapshot of one MCP server row as the admin UI sees it: persisted
     * fields plus current runtime state. The flat transport-specific
     * fields are exploded out of {@code configJson} so forms can bind
     * directly without re-parsing.
     *
     * @param offerViewToolsEverywhere offer the server's view tools on every turn, not only a top-level web-chat one
     * @param duplicateOf              JCLAW-982: name of the older server this one duplicates, else null
     * @param protocol                 JCLAW-1443: AUTOMATIC or HANDSHAKE
     * @param protocolVersion          the protocol version JClaw last connected with, else null
     * @param protocolGeneration       {@link McpClient#generation} of {@code protocolVersion}: shown as MCP v1 or v2
     * @param protocolSwitchedAt       when JClaw itself moved the server to HANDSHAKE; null once the operator sets it
     * @param protocolSwitchReason     why JClaw moved it; null once the operator sets it
     * @param runUnfenced              JF-396: the operator lets this stdio server start without the Main Agent's fence
     * @param fenceReadable            JF-396: the files in JClaw's own folders this stdio server may read
     *                                 through the fence
     * @param mayOpenApps              JF-718: on macOS the operator lets this stdio server open apps, files and links
     *                                 through the fence
     */
    public record View(Long id, String name, boolean enabled, boolean requiresApproval,
                       boolean offerViewToolsEverywhere, String transport,
                       @Nullable String command, List<String> args, Map<String, String> env,
                       @Nullable String url, Map<String, String> headers,
                       String status, String lastError,
                       @Nullable String lastConnectedAt, @Nullable String lastDisconnectedAt,
                       int toolCount,
                       List<ToolInfo> tools,
                       @Nullable String createdAt, @Nullable String updatedAt,
                       @Nullable String duplicateOf,
                       String protocol,
                       @Nullable String protocolVersion,
                       @Nullable Integer protocolGeneration,
                       @Nullable String protocolSwitchedAt,
                       @Nullable String protocolSwitchReason,
                       boolean runUnfenced,
                       List<String> fenceReadable,
                       boolean mayOpenApps) {

        public static View of(McpServer row) {
            // Live status preferred over the persisted column, which a connect writes CONNECTED before the
            // in-memory status flips and every other status after it. For rows with no in-memory entry
            // (disabled or never connected), the manager returns DISCONNECTED naturally, except a server
            // JClaw turned off, which stays red until turned back on.
            return of(row, !row.enabled && row.turnedOffAt != null
                    ? McpServer.Status.ERROR
                    : McpConnectionManager.status(row.name));
        }

        /** {@link #of(McpServer)} answering {@code status}: a new server's connection starts only once its row commits. */
        public static View of(McpServer row, McpServer.Status status) {
            var cfg = explodeConfigJson(row.transport, row.configJson);
            // JCLAW-780: mask secret values at this serialization seam — the
            // View is an agent-reachable read. env values are token-like, masked
            // key-driven via ConfigService.maskValue; header values (Authorization,
            // …) are all secret-bearing and the key-driven check misses names like
            // "Authorization", so every header value is masked unconditionally.
            var maskedEnv = maskEnvValues(cfg.env);
            var maskedHeaders = maskHeaderValues(cfg.headers);
            var liveTools = McpConnectionManager.tools(row.name);
            int tools = liveTools.size();
            // Description falls back to "" when the server supplies none — keeps the JSON shape stable.
            var toolInfo = liveTools.stream()
                    .map(t -> new ToolInfo(t.name(), t.description() == null ? "" : t.description()))
                    .toList();
            // JCLAW-288: same live-preferred read for lastError. Fall back to
            // the persisted column when the manager has no entry (e.g.
            // disabled rows after restart).
            var liveLastError = McpConnectionManager.lastError(row.name);
            var effectiveLastError = liveLastError != null ? liveLastError : row.lastError;
            return new View(
                    row.id, row.name, row.enabled, row.requiresApproval, row.offerViewToolsEverywhere,
                    row.transport.name(),
                    cfg.command, cfg.args, maskedEnv,
                    cfg.url, maskedHeaders,
                    status.name(),
                    effectiveLastError,
                    row.lastConnectedAt != null ? row.lastConnectedAt.toString() : null,
                    row.lastDisconnectedAt != null ? row.lastDisconnectedAt.toString() : null,
                    tools,
                    toolInfo,
                    row.createdAt != null ? row.createdAt.toString() : null,
                    row.updatedAt != null ? row.updatedAt.toString() : null,
                    null,
                    row.protocolSetting().name(),
                    row.protocolVersion,
                    row.protocolVersion != null ? McpClient.generation(row.protocolVersion) : null,
                    row.protocolSwitchedAt != null ? row.protocolSwitchedAt.toString() : null,
                    row.protocolSwitchReason,
                    row.runUnfenced,
                    row.fenceReadableFiles(),
                    row.mayOpenApps);
        }

        /** {@link #of} sees one row; only the caller holding the whole list can spot a twin. */
        public View withDuplicateOf(@Nullable String original) {
            return new View(id, name, enabled, requiresApproval, offerViewToolsEverywhere, transport, command, args, env,
                    url, headers, status, lastError, lastConnectedAt, lastDisconnectedAt,
                    toolCount, tools, createdAt, updatedAt, original, protocol, protocolVersion,
                    protocolGeneration, protocolSwitchedAt, protocolSwitchReason, runUnfenced, fenceReadable, mayOpenApps);
        }
    }

    /**
     * One row of the server list: a {@link View} without its {@code tools}, which {@code GET /api/mcp-servers/{id}}
     * returns. With them the list of 26 servers came to 250,938 characters, past what {@code jclaw_api} hands an agent.
     */
    public record Summary(Long id, String name, boolean enabled, boolean requiresApproval,
                          boolean offerViewToolsEverywhere, String transport,
                          @Nullable String command, List<String> args, Map<String, String> env,
                          @Nullable String url, Map<String, String> headers,
                          String status, String lastError,
                          @Nullable String lastConnectedAt, @Nullable String lastDisconnectedAt,
                          int toolCount,
                          @Nullable String createdAt, @Nullable String updatedAt,
                          @Nullable String duplicateOf, String protocol,
                          @Nullable String protocolVersion, @Nullable Integer protocolGeneration,
                          @Nullable String protocolSwitchedAt, @Nullable String protocolSwitchReason,
                          boolean runUnfenced, List<String> fenceReadable, boolean mayOpenApps) {

        static Summary of(View v) {
            return new Summary(v.id(), v.name(), v.enabled(), v.requiresApproval(), v.offerViewToolsEverywhere(),
                    v.transport(), v.command(), v.args(), v.env(), v.url(), v.headers(), v.status(), v.lastError(),
                    v.lastConnectedAt(), v.lastDisconnectedAt(), v.toolCount(), v.createdAt(), v.updatedAt(),
                    v.duplicateOf(), v.protocol(), v.protocolVersion(), v.protocolGeneration(), v.protocolSwitchedAt(),
                    v.protocolSwitchReason(), v.runUnfenced(), v.fenceReadable(), v.mayOpenApps());
        }
    }

    public static List<Summary> listAll() {
        var rows = McpServer.find("ORDER BY name ASC").<McpServer>fetch();
        return rows.stream().map(row -> Summary.of(View.of(row).withDuplicateOf(originalFor(row, rows)))).toList();
    }

    /**
     * The older server this one duplicates, or null (JCLAW-982).
     *
     * <p>Two byte-identical registrations sat side by side for two days before anyone
     * noticed, because telling them apart meant reading two long endpoint strings and
     * finding them equal. Same transport and same config is the whole test — a duplicate
     * spawns a second process and puts every one of its tools into the catalog twice.
     *
     * <p>Compares against the earliest-created match so exactly one of a pair is flagged:
     * the newer one, which is the one to remove.
     */
    private static @Nullable String originalFor(McpServer row, List<McpServer> all) {
        return all.stream()
                .filter(other -> !other.id.equals(row.id))
                .filter(other -> other.transport == row.transport)
                .filter(other -> Objects.equals(other.configJson, row.configJson))
                .filter(other -> other.createdAt != null && row.createdAt != null
                        && other.createdAt.isBefore(row.createdAt))
                .min(Comparator.comparing(other -> other.createdAt))
                .map(other -> other.name)
                .orElse(null);
    }

    /**
     * JCLAW-153: entity-lookup accessor so controllers route through the
     * service layer instead of calling {@code McpServer.findById(...)} raw.
     * Thin passthrough relying on the caller's ambient JPA transaction.
     */
    public static @Nullable McpServer findById(Long id) {
        return McpServer.findById(id);
    }

    /**
     * {@link #findById} under a write lock held until the transaction ends, for a caller about to change the row; why
     * every change reads it this way is on {@link McpServer}. It reads the stored row only when this is the transaction's
     * first load of it: with the row already loaded, it takes the lock and keeps the in-memory copy. Null for a null id,
     * which a path segment that is not a number binds.
     */
    public static @Nullable McpServer findByIdForUpdate(@Nullable Long id) {
        return id == null ? null : JPA.em().find(McpServer.class, id, LockModeType.PESSIMISTIC_WRITE);
    }

    // ==================== translation ====================

    /**
     * Parsed form fields ready for a controller's response or for
     * rebuilding the {@code McpServer.configJson} on a save.
     *
     * @param command stdio-transport executable to launch (null for HTTP
     *                transport)
     * @param args    command-line arguments
     * @param env     environment variables to set on the spawned process
     * @param url     HTTP-transport endpoint URL (null for stdio)
     * @param headers HTTP-transport request headers
     */
    public record TransportConfig(@Nullable String command, List<String> args, Map<String, String> env,
                                  @Nullable String url, Map<String, String> headers) {

        public static TransportConfig empty() {
            return new TransportConfig(null, List.of(), Map.of(), null, Map.of());
        }
    }

    /**
     * Puts a stored secret back wherever {@code body} carries its mask (JCLAW-1331): the read masks env values
     * with sensitive names and every header value, so a form or an agent that saves what it read sends masks.
     * A header's mask is not swapped when {@code body} moves the server to another origin: see {@link #sameOrigin}.
     *
     * @return why the body cannot be saved (a mask that matches nothing stored under its name, or a header's
     *         mask sent with a URL on another origin), or null
     */
    public static @Nullable String restoreMaskedSecrets(JsonObject body, TransportConfig stored) {
        var env = restoreMasked(body, "env", stored.env(), false, false);
        if (env != null) return env;
        boolean moved = body.has("url") && !sameOrigin(stored.url(), optionalString(body, "url"));
        return restoreMasked(body, "headers", stored.headers(), true, moved);
    }

    private static @Nullable String restoreMasked(JsonObject body, String field, Map<String, String> stored,
                                                  boolean everyValueSecret, boolean moved) {
        if (!body.has(field) || !body.get(field).isJsonObject()) return null;
        var submitted = body.getAsJsonObject(field);
        var restored = new LinkedHashMap<String, String>();
        for (var name : submitted.keySet()) {
            var element = submitted.get(name);
            var value = element.isJsonPrimitive() ? element.getAsString() : "";
            if (!value.endsWith(ConfigService.SECRET_MASK) || !(everyValueSecret || ConfigService.isSensitive(name))) continue;
            var prior = stored.get(name);
            if (prior == null || !value.equals(everyValueSecret ? maskSecret(prior) : ConfigService.maskValue(name, prior))) {
                return name + " holds a saved secret's mask rather than a value: enter the value again.";
            }
            if (moved) {
                return name + " was saved for the server's previous address and is not sent to a new one: "
                        + "enter the value again.";
            }
            restored.put(name, prior);
        }
        restored.forEach(submitted::addProperty);
        return null;
    }

    /**
     * Build a {@code configJson} string from the form-shape JSON the API
     * received. Discards fields that don't apply to the chosen transport
     * so the stored row is canonical.
     */
    public static String composeConfigJson(McpServer.Transport transport, JsonObject body) {
        var cfg = new JsonObject();
        switch (transport) {
            case STDIO -> composeStdioConfig(body, cfg);
            case HTTP -> composeHttpConfig(body, cfg);
        }
        return cfg.toString();
    }

    /**
     * The {@code configJson} after an update, applied as a JSON Merge Patch (RFC 7386) over the stored one: a field
     * the body omits keeps its value and a null clears it, and env and headers change only the keys the body names,
     * a null value removing that key. A secret the caller never sends is therefore never lost, with one exception:
     * the saved headers do not follow the server to another origin (see {@link #sameOrigin}), which gets only the
     * headers the body itself carries. A transport switch keeps nothing either way, since {@link #composeConfigJson}
     * discards the other transport's fields.
     */
    public static String mergeConfigJson(McpServer.Transport transport, String storedConfigJson, JsonObject body) {
        var merged = Objects.requireNonNullElseGet(parseConfig(storedConfigJson), JsonObject::new);
        var storedUrl = optionalString(merged, "url");
        for (var field : List.of("command", "args", "url")) {
            if (body.has(field)) merged.add(field, body.get(field));
        }
        if (!sameOrigin(storedUrl, optionalString(merged, "url"))) merged.remove("headers");
        for (var field : List.of("env", "headers")) {
            if (!body.has(field)) continue;
            if (!(body.get(field) instanceof JsonObject patch)) {
                merged.remove(field);
                continue;
            }
            var values = merged.get(field) instanceof JsonObject stored ? stored : new JsonObject();
            for (var entry : patch.entrySet()) {
                if (entry.getValue().isJsonNull()) values.remove(entry.getKey());
                else values.add(entry.getKey(), entry.getValue());
            }
            merged.add(field, values);
        }
        return composeConfigJson(transport, merged);
    }

    /**
     * Whether two server URLs reach one origin: the same scheme, host and port, parsed as the HTTP transport's
     * client parses them, so the host compared is the host the headers would be sent to. Saved headers stay with
     * their origin because a change of URL is approved without them in view, and another port of the same host
     * can be another process. An unchanged URL is its own origin; any other URL the client cannot parse is on none.
     */
    private static boolean sameOrigin(@Nullable String url, @Nullable String other) {
        if (url == null || other == null) return false;
        if (url.equals(other)) return true;
        var a = HttpUrl.parse(url);
        var b = HttpUrl.parse(other);
        return a != null && b != null && a.scheme().equals(b.scheme()) && a.host().equals(b.host()) && a.port() == b.port();
    }

    private static void composeStdioConfig(JsonObject body, JsonObject cfg) {
        copyStringProperty(body, cfg, "command");
        copyJsonArray(body, cfg, "args");
        copyJsonObject(body, cfg, "env");
    }

    private static void composeHttpConfig(JsonObject body, JsonObject cfg) {
        copyStringProperty(body, cfg, "url");
        copyJsonObject(body, cfg, "headers");
    }

    private static void copyStringProperty(JsonObject src, JsonObject dst, String key) {
        if (src.has(key) && !src.get(key).isJsonNull()) {
            dst.addProperty(key, src.get(key).getAsString());
        }
    }

    private static void copyJsonArray(JsonObject src, JsonObject dst, String key) {
        if (src.has(key) && src.get(key).isJsonArray()) {
            dst.add(key, src.get(key).getAsJsonArray());
        }
    }

    private static void copyJsonObject(JsonObject src, JsonObject dst, String key) {
        if (src.has(key) && src.get(key).isJsonObject()) {
            dst.add(key, src.get(key).getAsJsonObject());
        }
    }

    /** Inverse of {@link #composeConfigJson}: parse the row's stored JSON
     *  into form-ready fields so the admin UI can pre-populate inputs. */
    public static TransportConfig explodeConfigJson(McpServer.Transport transport, String configJson) {
        var cfg = parseConfig(configJson);
        if (cfg == null) return TransportConfig.empty();
        return switch (transport) {
            case STDIO -> new TransportConfig(
                    optionalString(cfg, "command"),
                    optionalStringList(cfg, "args"),
                    optionalStringMap(cfg, "env"),
                    null, Map.of());
            case HTTP -> new TransportConfig(
                    null, List.of(), Map.of(),
                    optionalString(cfg, "url"),
                    optionalStringMap(cfg, "headers"));
        };
    }

    private static @Nullable JsonObject parseConfig(String configJson) {
        if (configJson == null || configJson.isBlank()) return null;
        try {
            return JsonParser.parseString(configJson).getAsJsonObject();
        } catch (RuntimeException _) {
            return null;
        }
    }

    // ==================== runtime sync ====================

    /**
     * Reconcile in-memory connection state with the row's persisted
     * config + enabled flag. Caller invokes after every save (create or
     * update). Idempotent: {@link McpConnectionManager#connect} replaces
     * any prior entry, and we call {@link McpConnectionManager#stop} for
     * disabled rows so a recently-flipped-off server actually disconnects.
     *
     * <p><b>The enable path is fire-and-forget.</b> We kick the connect off on
     * its own virtual thread and return at once — we must <em>not</em> block
     * the caller on the handshake. The caller is an admin HTTP action whose
     * request runs inside a single JPA transaction, which holds a write lock
     * on the {@code mcp_server} row until it commits (on action return).
     * Blocking on the connect (a Docker spawn / HTTP {@code
     * initialize}, up to tens of seconds) would pin that row lock — and a
     * pooled DB connection — for the whole handshake, so the connector's own
     * {@link McpConnectionManager#status status} writes (and any concurrent
     * toggle) collide with it and time out against H2's 2 s lock timeout
     * ({@code LockTimeoutException}). Returning now lets the request
     * transaction commit in milliseconds. The admin UI polls the list while
     * any row is {@code CONNECTING} ({@code useMcpStatusWatcher} in
     * {@code mcp-servers.vue}), so the badge still ticks over to {@code
     * CONNECTED}/{@code ERROR} with no synchronous wait. (This reverts
     * JCLAW-288's synchronous-await contract, which was the cause of the lock
     * storm; boot-time readiness gating still awaits via
     * {@link McpConnectionManager#startAll}, where no request tx is in play.)
     *
     * <p>For the disable path we also reset the row's persisted status to
     * {@code DISCONNECTED}. {@link McpConnectionManager#stop} only mutates the in-memory map —
     * without this explicit reset, a server toggled off would keep
     * surfacing whatever status its last connect persisted.
     */
    public static void syncRuntime(McpServer row) {
        if (row.enabled) {
            McpConnectionManager.connect(row);
        } else {
            McpConnectionManager.stop(row.name);
            row.status = McpServer.Status.DISCONNECTED;
            row.lastError = null;
            row.lastDisconnectedAt = AppClock.now();
            row.save();
        }
    }

    // ==================== test connection ====================

    /**
     * Result of a {@link #testConnection} run.
     *
     * @param success   true when the throwaway client successfully connected
     *                  and listed tools
     * @param toolCount number of tools the server advertised
     * @param message   human-readable message — on failure this is the
     *                  reason surfaced near the Test button
     * @param toolNames names of the tools the server advertised
     * @param protocolVersion the protocol version the test connected with, else null
     * @param offersModern    whether the server offers protocol 2026-07-28
     */
    public record TestResult(boolean success, int toolCount, String message,
                             List<String> toolNames, @Nullable String protocolVersion, boolean offersModern) {}

    /**
     * Spin a throwaway {@link McpClient} with the row's config, detect its protocol era and list
     * its tools, then close. Always probes, whatever the row's protocol setting (JCLAW-1443), so
     * the result says whether the server offers 2026-07-28. Bounded by {@link #TEST_TIMEOUT};
     * does not interact with the live {@link McpConnectionManager} entry for this server, so
     * it's safe to test while a connection is active.
     */
    public static TestResult testConnection(McpServer row) {
        var clientVersion = Play.configuration.getProperty("application.version", "0.0.0-dev");
        McpEraDetection.Opened opened;
        try {
            opened = McpEraDetection.open(row.name, McpServer.Protocol.AUTOMATIC, false,
                    opening -> testClient(row, clientVersion, opening));
        } catch (Exception e) {
            return new TestResult(false, 0, e.getMessage() != null ? e.getMessage() : e.toString(), List.of(),
                    null, false);
        }
        try (var client = opened.client()) {
            var names = client.tools().stream().map(McpToolDef::name).sorted().toList();
            var version = Objects.requireNonNull(client.protocolVersion(), "a connected client has a version");
            var offer = opened.offersModern() ? "The server offers MCP v2." : "The server does not offer MCP v2.";
            return new TestResult(true, names.size(), "Connected over %s. %d tool(s) advertised. %s"
                    .formatted(McpClient.label(version), names.size(), offer), names,
                    version, opened.offersModern());
        }
    }

    /**
     * A copy of {@code row} that is never saved, for testing a change before it is: it keeps the row's id, so a loosened
     * server's start finds its own record and runner files as the saved row's does, and its fence and project files.
     */
    public static McpServer unsavedCopy(McpServer row) {
        var copy = new McpServer();
        copy.id = row.id;
        copy.name = row.name;
        copy.enabled = row.enabled;
        copy.requiresApproval = row.requiresApproval;
        copy.offerViewToolsEverywhere = row.offerViewToolsEverywhere;
        copy.runUnfenced = row.runUnfenced;
        copy.mayOpenApps = row.mayOpenApps;
        copy.fenceReadable = row.fenceReadable;
        copy.savedProjectFiles = row.savedProjectFiles;
        copy.transport = row.transport;
        copy.configJson = row.configJson;
        copy.protocol = row.protocol;
        return copy;
    }

    // MustBeClosed: the client owns the transport, and McpEraDetection or the caller closes the client.
    @SuppressWarnings("MustBeClosed")
    private static McpClient testClient(McpServer row, String clientVersion, McpClient.Opening opening) {
        McpTransport transport;
        try {
            transport = buildTransport(row);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Bad transport config: " + e.getMessage(), e);
        }
        return new McpClient("test:" + row.name, transport, clientVersion, TEST_TIMEOUT, TEST_TIMEOUT, opening);
    }

    // ==================== validation ====================

    /** Lower bound on what a sane {@code mcp_server.name} can hold so the
     *  prefixed allowlist {@code skill_name} ("mcp:&lt;name&gt;") fits into
     *  the existing column and stays readable in event-log messages. */
    public static final Pattern NAME_RE =
            Pattern.compile("^\\w[\\w-]{0,63}$");

    /** Throws {@link IllegalArgumentException} on any structural problem
     *  the form ought to have caught client-side. Server-side defense so
     *  an API client (or a future admin UI bug) can't insert garbage rows. */
    @SuppressWarnings("java:S6916") // Enum switch (not pattern switch): replacing `if` inside an arm with `when` would change exhaustiveness semantics
    public static void validate(McpServer row) {
        if (row.name == null || !NAME_RE.matcher(row.name).matches()) {
            throw new IllegalArgumentException("name must match " + NAME_RE.pattern());
        }
        if (row.transport == null) throw new IllegalArgumentException("transport required");
        if (row.configJson == null || row.configJson.isBlank()) {
            throw new IllegalArgumentException("configJson required");
        }
        var cfg = explodeConfigJson(row.transport, row.configJson);
        switch (row.transport) {
            case STDIO -> validateStdioConfig(cfg);
            case HTTP -> validateHttpConfig(cfg);
        }
    }

    /** STDIO transport requires a command. */
    private static void validateStdioConfig(TransportConfig cfg) {
        if (cfg.command() == null || cfg.command().isBlank()) {
            throw new IllegalArgumentException("STDIO transport requires command");
        }
    }

    /** HTTP transport requires a syntactically valid, SSRF-safe url. */
    private static void validateHttpConfig(TransportConfig cfg) {
        if (cfg.url() == null || cfg.url().isBlank()) {
            throw new IllegalArgumentException("HTTP transport requires url");
        }
        try { URI.create(cfg.url()); }
        catch (IllegalArgumentException _) {
            throw new IllegalArgumentException("HTTP transport url is not a valid URI");
        }
        // JCLAW-778: the url is agent-settable. Reject a metadata / link-local
        // literal at validate time; loopback/LAN stay allowed for local MCP
        // servers, and hostname rebinding is screened at connect by
        // PROVIDER_SAFE_DNS on the guarded transport client.
        try { SsrfGuard.assertProviderUrlSafe(cfg.url()); }
        catch (SecurityException e) {
            throw new IllegalArgumentException("HTTP transport url rejected: " + e.getMessage());
        }
    }

    // ==================== internals ====================

    /** JCLAW-780: mask env values key-driven — env keys (GITHUB_TOKEN, *_KEY, …)
     *  drive {@link ConfigService#isSensitive}, so token-like vars mask while a
     *  benign {@code NODE_ENV} passes through. */
    private static Map<String, String> maskEnvValues(Map<String, String> env) {
        return env.entrySet().stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        e -> ConfigService.maskValue(e.getKey(), e.getValue()),
                        (a, _) -> a, LinkedHashMap::new));
    }

    /** JCLAW-780: mask every header value unconditionally — MCP config headers
     *  (Authorization, X-Api-Key, …) are all secret-bearing and their names
     *  don't reliably trip the key-driven {@link ConfigService#isSensitive}
     *  check, so the local {@link #maskSecret} is used instead of maskValue. */
    private static Map<String, String> maskHeaderValues(Map<String, String> headers) {
        return headers.entrySet().stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        e -> maskSecret(e.getValue()),
                        (a, _) -> a, LinkedHashMap::new));
    }

    /** Mask an all-secret value as {@link ConfigService#maskValue} masks a sensitive one: none of its characters. */
    private static String maskSecret(String value) {
        return value == null || value.isEmpty() ? value : ConfigService.SECRET_MASK;
    }

    // Suppressed in the body only: MustBeClosed does not treat a `yield` from a switch
    // block arm as a return position (a plain `->` arm it does). Callers stay checked —
    // the @MustBeClosed contract on this method is what the suppression does not touch.
    @MustBeClosed
    @SuppressWarnings("MustBeClosed")
    private static McpTransport buildTransport(McpServer row) {
        var unreadable = JsonCredential.MCP_SERVER.unreadableReason(row.configJson);
        if (unreadable != null) throw new IllegalStateException(unreadable);
        var cfg = explodeConfigJson(row.transport, row.configJson);
        return switch (row.transport) {
            case STDIO -> {
                var argv = new ArrayList<String>();
                argv.add(cfg.command());
                argv.addAll(cfg.args());
                var start = McpServerFence.start(row, argv, cfg.env());
                yield new McpStdioTransport(row.name, start.argv(), start.environment(), cfg.env().values());
            }
            case HTTP -> new McpStreamableHttpTransport(row.name, URI.create(cfg.url()), cfg.headers());
        };
    }

    private static @Nullable String optionalString(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        return obj.get(key).getAsString();
    }

    private static List<String> optionalStringList(JsonObject obj, String key) {
        if (!obj.has(key) || !obj.get(key).isJsonArray()) return List.of();
        var list = new ArrayList<String>();
        for (JsonElement el : obj.getAsJsonArray(key)) list.add(el.getAsString());
        return List.copyOf(list);
    }

    private static Map<String, String> optionalStringMap(JsonObject obj, String key) {
        if (!obj.has(key) || !obj.get(key).isJsonObject()) return Map.of();
        var out = new HashMap<String, String>();
        for (var entry : obj.getAsJsonObject(key).entrySet()) {
            if (!entry.getValue().isJsonNull()) {
                out.put(entry.getKey(), entry.getValue().getAsString());
            }
        }
        return out.entrySet().stream()
                .sorted(Comparator.comparing(Map.Entry::getKey))
                .collect(Collectors.toMap(
                        Map.Entry::getKey, Map.Entry::getValue,
                        (a, _) -> a, LinkedHashMap::new));
    }
}
