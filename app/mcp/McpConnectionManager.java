package mcp;

import agents.ToolRegistry;
import com.google.errorprone.annotations.MustBeClosed;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mcp.jsonrpc.JsonRpc;
import mcp.transport.McpStdioTransport;
import mcp.transport.McpStreamableHttpTransport;
import mcp.transport.McpTransport;
import models.EventLog;
import models.JsonCredential;
import models.McpServer;
import org.jspecify.annotations.Nullable;
import play.Play;
import play.db.jpa.JPA;
import services.BreakerAlarms;
import services.ConfigService;
import services.EventLogger;
import services.McpServerService;
import services.OperatorAlerts;
import services.Tx;
import utils.AppClock;
import utils.CircuitBreaker;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Owner of all live MCP server connections (JCLAW-31).
 *
 * <p>Loads {@link McpServer} rows at startup, drives each through the
 * connect → read → reconnect lifecycle on virtual threads, and exposes
 * the discovered tools via {@link ToolRegistry#publishExternal} so the
 * agent loop can invoke them.
 *
 * <p><b>Threading model.</b> Connect/disconnect attempts run on virtual
 * threads (blocking I/O is fine — they unmount cleanly). Backoff timers
 * run on a small {@link ScheduledExecutorService} of <em>platform</em>
 * threads. The platform-thread choice is deliberate: per JDK-8373224,
 * many concurrent VTs sleeping inside {@code Thread.sleep} starve the
 * ForkJoinPool work queue and produce multi-second tail latency. Our
 * memory note (jdk25 vt_thread_sleep) calls this out — the timer pool
 * stays platform-only and only schedules work onto the VT pool.
 *
 * <p><b>Backoff schedule.</b> {@link Backoff}: 1 s doubling to 30 s for the
 * first ten attempts in a row, then 5, 15 and 60 minutes, reset on a
 * successful connect. A server that fails {@value #STOP_AFTER_KEY} connects
 * in a row is turned off once the operator has been alerted (JF-1063).
 *
 * <p><b>Two independent guards.</b> The backoff/watchdog loop above is
 * per-connection and reacts to a transport that died. The JCLAW-1168
 * circuit breaker in {@link #callTool} is per-call and reacts to a server
 * that is still connected but not answering — the case the watchdog cannot
 * see. They compose rather than overlap: a successful reconnect clears the
 * breaker, and an open breaker never touches the connection.
 *
 * <p>All status mutations on {@link McpServer} rows go through this
 * class; the admin UI (JCLAW-33) reads them but doesn't write them.
 */
public final class McpConnectionManager {

    private static final String CLIENT_VERSION_FALLBACK = "0.0.0-dev";
    private static final String CATEGORY_CONNECT = "MCP_CONNECT";
    private static final String CATEGORY_DISCONNECT = "MCP_DISCONNECT";
    private static final String CATEGORY_PROTOCOL = "MCP_PROTOCOL";
    /** What a server's breaker name starts with; the rest is the server's name. */
    public static final String BREAKER_PREFIX = "mcp:";
    private static final String TIMESTAMP_LAST_DISCONNECTED = "lastDisconnectedAt";

    /** Failed connects in a row after which a server is turned off; 0 never turns one off. Unseeded. */
    public static final String STOP_AFTER_KEY = "mcp.stopAfterFailedConnects";
    public static final int STOP_AFTER_DEFAULT = 20;

    @SuppressWarnings("java:S3077") // an immutable record replaced whole
    private static volatile Backoff backoff = Backoff.DEFAULT;

    /** JCLAW-288: per-request timeout used on the very first connect attempt
     *  for an entry. Cold-cache uvx / npx / pipx subprocesses typically need
     *  30–60 s to install + bootstrap before they can respond to
     *  {@code initialize}; the steady-state 30 s {@link McpClient} default
     *  is too tight and races the install. After the first attempt resolves
     *  (success or failure), subsequent retries fall back to
     *  {@link #DEFAULT_REQUEST_TIMEOUT}. Volatile + setter so tests can
     *  shrink it without waiting two minutes per failure case. */
    @SuppressWarnings("java:S3008") // mutable test hook deliberately not final
    private static volatile Duration firstAttemptRequestTimeout = Duration.ofMinutes(2);
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private static volatile boolean protocolSwitchWritesFailForTest;
    private static volatile boolean turnOffWritesFailForTest;
    private static volatile boolean allowlistClearsFailForTest;
    private static volatile boolean allowlistSyncsFailForTest;

    /** JCLAW-1168: every failing call here costs the full {@link #DEFAULT_REQUEST_TIMEOUT}, and a
     *  turn rarely makes ten calls to one server, so three timeouts in a row is what opens it. */
    public static final CircuitBreaker.Config BREAKER_CONFIG =
            CircuitBreaker.Config.of(10, 0.5, 3, 30_000L).withHalfOpenPermits(2).withConsecutiveFailures(3);

    private static final ConcurrentHashMap<String, Entry> connections = new ConcurrentHashMap<>();
    // Reference is reassigned under synchronized ensureScheduler(); the held
    // executor is itself thread-safe, so volatile-on-reference is sufficient.
    @SuppressWarnings("java:S3077")
    private static volatile @Nullable ScheduledExecutorService scheduler;

    private McpConnectionManager() {}

    // ==================== lifecycle ====================

    /** JCLAW-496: max time the deferred scheduler start waits for all enabled
     *  servers' first-connect attempts to resolve before it begins firing tasks.
     *  Slower servers keep retrying via the watchdog after it elapses. */
    private static final Duration STARTUP_CONNECT_BUDGET = Duration.ofSeconds(20);

    /** JCLAW-496: the most recent {@link #startAll}'s first-connect futures, for
     *  the deferred scheduler start ({@link #awaitStartupConnected}) to join. */
    private static volatile List<CompletableFuture<Void>> startupConnectFutures = List.of();

    /** Load every enabled MCP server row, start a connector for each, then record
     *  the first-connect futures for the scheduler to join. Does NOT block boot
     *  (JCLAW-496): the web UI comes up immediately; only task-firing waits for
     *  MCP readiness, via {@link #awaitStartupConnected} on the scheduler's
     *  deferred-start thread. Connects run concurrently. */
    public static void startAll() {
        ensureScheduler();
        var configs = Tx.run(McpServer::findEnabled);
        sweepStaleGrants();
        var futures = new ArrayList<CompletableFuture<Void>>();
        for (var server : configs) futures.add(connectAndAwait(server));
        startupConnectFutures = futures;
    }

    /**
     * Reclaim MCP grant rows no live agent or server can use. Boot is the whole
     * window: no subagent survives a restart (their virtual threads don't), so
     * every subagent grant present now belongs to a finished run, bar one whose
     * row still reads RUNNING, which keeps its grants until
     * {@code SubagentOrphanRecoveryJob} settles it.
     *
     * <p>Best-effort — a failure here costs disk, not correctness, and must not
     * stop servers from connecting.
     */
    private static void sweepStaleGrants() {
        try {
            var removed = Tx.run(() -> {
                var live = McpServer.<McpServer>findAll().stream().map(s -> s.name)
                        .collect(Collectors.toUnmodifiableSet());
                return McpAllowlist.sweepStaleGrants(live);
            });
            if (removed > 0) {
                EventLogger.info(CATEGORY_CONNECT,
                        "Reclaimed %d stale MCP grant row(s) from finished subagents and removed servers"
                                .formatted(removed));
            }
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY_CONNECT, "MCP allowlist sweep failed: " + e.getMessage());
        }
    }

    /** JCLAW-496: block (bounded) until every enabled server's first-connect
     *  attempt from boot has resolved. Called off the boot thread (the scheduler's
     *  deferred start) so the web UI stays up while task-firing waits for MCP
     *  readiness. Returns true if all resolved within the budget. */
    public static boolean awaitStartupConnected() {
        return awaitFirstConnects(startupConnectFutures, STARTUP_CONNECT_BUDGET);
    }

    /** True once every first-connect attempt from boot has resolved, connected or not; the Restart panel waits on it. */
    public static boolean startupConnectsSettled() {
        return firstConnectsSettled(startupConnectFutures);
    }

    /** True when every one of {@code futures} has resolved, whatever its outcome; true for none. */
    public static boolean firstConnectsSettled(List<CompletableFuture<Void>> futures) {
        return futures.stream().allMatch(CompletableFuture::isDone);
    }

    /**
     * JCLAW-496: await every first-connect future, bounded by {@code budget}.
     * Each resolves on success OR failure (see {@link #signalFirstAttemptResolved}),
     * so only genuinely slow / still-in-flight connects consume the budget —
     * failed servers resolve immediately and keep retrying via the watchdog.
     * Never throws: a slow or unreachable server must not block boot indefinitely.
     *
     * @return true if every future resolved within the budget.
     */
    public static boolean awaitFirstConnects(List<CompletableFuture<Void>> futures, Duration budget) {
        if (futures.isEmpty()) return true;
        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                    .get(budget.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException _) {
            EventLogger.warn("system", "MCP startup: %d/%d servers connected within the %ds budget; proceeding (slow servers keep retrying)"
                    .formatted(connectedCount(), futures.size(), budget.toSeconds()));
            return false;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | CancellationException e) {
            EventLogger.warn("system", "MCP startup await ended early: " + e.getMessage());
            return false;
        }
    }

    /** Connect (or restart) one configured server. Idempotent: replaces
     *  any prior entry for the same name. Fire-and-forget: returns once the
     *  first attempt has been scheduled, not when it resolves. Used by
     *  {@code McpServerService.syncRuntime}; {@link #startAll()} awaits
     *  through {@link #connectAndAwait}. */
    public static void connect(McpServer server) {
        connectInternal(server, null);
    }

    /** JCLAW-288: variant that returns a future completing when the first
     *  attempt resolves (success OR failure). The returned future is
     *  signal-only — callers read live state via {@link #status} and
     *  {@link #lastError} after it completes. Cancellation completes with
     *  {@link java.util.concurrent.CancellationException} (e.g. when a
     *  concurrent {@link #stop} or {@link #connect} replaces the entry
     *  while the first attempt is still in flight). Subsequent retries
     *  after this future completes are unaffected: the watchdog and the
     *  exponential backoff schedule continue to drive reconnects with the
     *  steady-state {@link #DEFAULT_REQUEST_TIMEOUT}. */
    public static CompletableFuture<Void> connectAndAwait(McpServer server) {
        var future = new CompletableFuture<Void>();
        connectInternal(server, future);
        return future;
    }

    private static void connectInternal(McpServer server, @Nullable CompletableFuture<Void> firstAttemptFuture) {
        ensureScheduler();
        stop(server.name);
        var entry = new Entry();
        entry.firstAttemptFuture = firstAttemptFuture;
        // JCLAW-388: capture the approval flag from the row now so the
        // dispatch-path lookup (McpServerTool.dangerous → requiresApproval)
        // never touches the DB. A subsequent toggle re-runs connectInternal
        // (McpServerService.syncRuntime → connect replaces the entry), so the
        // captured value tracks the persisted flag across edits.
        entry.requiresApproval = server.requiresApproval;
        entry.offerViewToolsEverywhere = server.offerViewToolsEverywhere;
        entry.protocol = server.protocolSetting();
        entry.skipProbe = server.probeTimedOutAt != null;
        entry.server = server;
        connections.put(server.name, entry);
        scheduleConnect(entry, server, 0);
    }

    /** Disconnect a single server and remove its tools.
     *
     *  <p>Idempotent against missing entries: even when no in-memory connection
     *  exists for {@code serverName}, the allowlist sweep + audit still run.
     *  This matters for the admin {@code DELETE /api/mcp-servers/{id}} path
     *  (JCLAW-33) which must clean up any orphaned {@code agent_skill_allowed_tool}
     *  rows from prior crashes or pre-restart state. */
    public static void stop(String serverName) {
        var entry = connections.remove(serverName);
        if (entry != null) retire(serverName, entry);
        // Neither held, the server is at a boot's first connect, and its outage announced before the restart goes on.
        if (entry != null || CircuitBreakers.find(BREAKER_PREFIX + serverName).isPresent()) {
            OperatorAlerts.onBreakerForgotten(BREAKER_PREFIX + serverName);
        }
        forget(serverName);
    }

    /** Closes a removed entry's client and lets go of its retry, its first-attempt waiter and its tools. */
    private static void retire(String serverName, Entry entry) {
        var client = detach(entry);
        if (client != null) {
            try { client.close(); } catch (RuntimeException _) { /* best effort */ }
        }
        release(serverName, entry);
    }

    /** Cancels a removed entry's retry, so nothing reconnects it, and hands back its client to close. */
    private static @Nullable McpClient detach(Entry entry) {
        if (entry.scheduledRetry != null) entry.scheduledRetry.cancel(false);
        return entry.client;
    }

    private static void release(String serverName, Entry entry) {
        // JCLAW-288: unblock any caller awaiting the first-attempt future
        // for this entry. Replacing the entry (via a subsequent connect)
        // or explicitly stopping mid-handshake counts as "first attempt
        // resolved" for the awaiter — they'll read DISCONNECTED status
        // and decide what to do.
        var pending = entry.firstAttemptFuture;
        if (pending != null && !pending.isDone()) pending.cancel(false);
        ToolRegistry.unpublishExternal(serverName);
    }

    /**
     * Drops the server's breaker and grants. An outage announced for the server goes on: a shutdown's must outlive the
     * restart (JF-1074), so the callers done with the server end it themselves.
     */
    private static void forget(String serverName) {
        // A deleted or reconfigured server keeps no breaker: the registry is what an ops
        // view enumerates, and a re-add must not inherit the old one's open state.
        CircuitBreakers.remove(BREAKER_PREFIX + serverName);
        clearAllowlistAndAudit(serverName);
    }

    /** Stop all connections. Called from {@code ShutdownJob}. Each server goes through {@link #stop}'s
     *  steps in its order, but the clients close in parallel: a stdio server is given up to 2 s to exit, and
     *  24 closed one after another took 1.1 to 3.1 s of a shutdown (JF-268). */
    public static void shutdown() {
        var names = new ArrayList<>(connections.keySet());
        var removed = new LinkedHashMap<String, Entry>();
        var closers = new LinkedHashMap<String, Runnable>();
        for (var name : names) {
            var entry = connections.remove(name);
            if (entry == null) continue;
            removed.put(name, entry);
            var client = detach(entry);
            if (client != null) closers.put(name, client::close);
        }
        closeAll(closers);
        for (var name : names) {
            var entry = removed.get(name);
            if (entry != null) release(name, entry);
            forget(name);
        }
        var sched = scheduler;
        if (sched != null) {
            sched.shutdownNow();
            try { sched.awaitTermination(5, TimeUnit.SECONDS); }
            catch (InterruptedException _) { Thread.currentThread().interrupt(); }
            scheduler = null;
        }
    }

    /** Each close mostly waits for a child process to exit, so a few threads go a long way. */
    private static final int MAX_CLOSE_THREADS = 8;

    /**
     * Runs the closers in parallel, at most {@link #MAX_CLOSE_THREADS} at a time, and returns when all of them have
     * finished. A closer that throws is logged with its server's name and does not stop the others. Platform
     * threads: a stdio close parks in a timed {@code waitFor}, the wait that starves virtual threads (JDK-8373224).
     * The pool's {@code close()} waits for every closer, and an interrupt meanwhile interrupts them: they touch no
     * database.
     */
    public static void closeAll(Map<String, Runnable> closers) {
        if (closers.isEmpty()) return;
        var running = new LinkedHashMap<String, Future<?>>();
        try (var pool = Executors.newFixedThreadPool(Math.min(closers.size(), MAX_CLOSE_THREADS),
                Thread.ofPlatform().name("mcp-close-", 0).daemon(true).factory())) {
            closers.forEach((name, closer) -> running.put(name, pool.submit(closer)));
        }
        running.forEach((name, close) -> {
            if (close.state() == Future.State.FAILED) {
                EventLogger.warn(CATEGORY_DISCONNECT,
                        "MCP server '%s' failed to close: %s".formatted(name, close.exceptionNow()));
            }
        });
    }

    // ==================== queries ====================

    public static McpServer.Status status(String serverName) {
        var e = connections.get(serverName);
        return e != null ? e.status : McpServer.Status.DISCONNECTED;
    }

    public static @Nullable String lastError(String serverName) {
        var e = connections.get(serverName);
        return e != null ? e.lastError : null;
    }

    /**
     * JCLAW-388: does this server require an interactive approve/deny prompt
     * before each of its tool calls? Resolved from the in-memory connection
     * {@link Entry} (captured from the {@link McpServer} row at connect time),
     * so the dispatch-path lookup in {@link McpServerTool#dangerous()} costs a
     * single {@link ConcurrentHashMap} read with no DB round-trip. Returns
     * {@code false} for any server without a live entry — a disconnected
     * server has no tools to gate, and the default is opt-out anyway.
     */
    public static boolean requiresApproval(String serverName) {
        var e = connections.get(serverName);
        return e != null && e.requiresApproval;
    }

    /** Whether the operator offers this server's view tools on every turn, read like {@link #requiresApproval}. */
    public static boolean offersViewToolsEverywhere(String serverName) {
        var e = connections.get(serverName);
        return e != null && e.offerViewToolsEverywhere;
    }

    /**
     * Advertised tools, but only while the entry is CONNECTED. The status gate is
     * load-bearing: {@code entry.client} is attached before {@link #doConnect} flips
     * the status, and the watchdog leaves it attached while tearing a dead connection
     * down, so a bare null check reports a full list through both windows.
     */
    public static List<McpToolDef> tools(String serverName) {
        var e = connections.get(serverName);
        if (e == null) return List.of();
        var client = e.client;
        if (client == null || e.status != McpServer.Status.CONNECTED) return List.of();
        return client.tools();
    }

    /**
     * The action names the server behind the handle {@code handle} lists now, or null when that is not known:
     * no such handle, the server not connected, or no actions listed yet.
     */
    public static @Nullable Set<String> listedActions(String handle) {
        var tool = ToolRegistry.lookupTool(handle);
        var server = tool == null || !tool.isServerLevel() ? null : tool.group();
        if (server == null) return null;
        var defs = tools(server);
        if (defs.isEmpty()) return null;
        var names = new HashSet<String>();
        for (var def : defs) names.add(def.name());
        return names;
    }

    /**
     * {@link #tools(String)} for an agent turn: a stale list starts one refresh off this thread
     * and the previous list is returned at once. The admin UI, the allowlist and the service view
     * read {@link #tools(String)} instead, which never refreshes.
     */
    public static List<McpToolDef> toolsForTurn(String serverName) {
        var e = connections.get(serverName);
        if (e != null && e.status == McpServer.Status.CONNECTED && e.client instanceof McpClient client) {
            client.refreshToolsIfStale();
        }
        return tools(serverName);
    }

    /**
     * Invoke an MCP tool on a connected server. Used by {@link McpToolAdapter}.
     *
     * <p>Guarded by this server's {@link #breaker(String) circuit breaker}, so a
     * hung server costs the {@link #DEFAULT_REQUEST_TIMEOUT} on the calls that
     * open the breaker and microseconds on the rest of the turn.
     */
    public static CallToolResult callTool(String serverName, String toolName, JsonObject arguments)
            throws IOException, McpException {
        return call(serverName, client -> client.callTool(toolName, arguments), false);
    }

    /**
     * Whether this server declared the {@code resources} capability, read only while it is CONNECTED,
     * for the same reason {@link #tools(String)} gates on the status.
     */
    public static boolean offersResources(String serverName) {
        var e = connections.get(serverName);
        return e != null && e.status == McpServer.Status.CONNECTED && e.client instanceof McpClient client
                && client.offersResources();
    }

    /** The server's resources and templates, fetched live, beside the breaker as {@link #listingCall} runs it. */
    public static McpResources.Listing listResources(String serverName) throws IOException, McpException {
        return call(serverName, McpClient::listResources, true);
    }

    /**
     * The contents of one resource, read through the server. Guarded like {@link #callTool}.
     *
     * @throws McpException.ResourceNotFound when the server answers that {@code uri} names nothing
     */
    public static List<McpResources.Content> readResource(String serverName, String uri)
            throws IOException, McpException {
        return call(serverName, client -> client.readResource(uri), false);
    }

    /** One request on a connected server's client. */
    @FunctionalInterface
    private interface ClientCall<T> {
        T on(McpClient client) throws IOException, McpException;
    }

    private static <T> T call(String serverName, ClientCall<T> request, boolean listing)
            throws IOException, McpException {
        var entry = connections.get(serverName);
        var client = entry == null ? null : entry.client;
        if (entry == null || client == null || client.state() != McpClient.State.READY) {
            throw new McpException("MCP server '" + serverName + "' not ready");
        }
        try {
            McpCall<T> invocation = () -> request.on(client);
            return listing ? listingCall(breaker(serverName), serverName, invocation)
                    : guardedCall(breaker(serverName), serverName, invocation);
        } catch (McpException.NeedsHandshake e) {
            throw fallBackToHandshake(entry, client, e);
        } catch (McpException e) {
            // The client drops a modern HTTP connection whose server stopped answering 2026-07-28;
            // no transport error fired, so the disconnect hook did not either.
            if (client.state() != McpClient.State.READY) {
                var server = entry.server;
                if (server != null) {
                    Thread.ofVirtual().name("mcp-disconnect-" + serverName).start(() -> handleDisconnect(entry, server));
                }
            }
            throw e;
        }
    }

    /**
     * A modern server refused a call in a way the handshake may not (JCLAW-1443): reach it over
     * the handshake on a fresh connection, and only if that works move it to Handshake. The
     * refused call is not replayed. A handshake that fails too leaves the setting alone and runs
     * the ordinary failure and backoff.
     */
    private static McpException fallBackToHandshake(Entry entry, McpClient refused, McpException.NeedsHandshake e) {
        var server = entry.server;
        if (server == null) return e;
        synchronized (entry.fallbackLock) {
            if (connections.get(server.name) != entry) return e;
            if (entry.client != refused) {
                return entry.protocol == McpServer.Protocol.HANDSHAKE ? switchedFailure(server.name, e)
                        : replacedFailure(server.name, e);
            }
            McpClient handshake;
            try {
                handshake = newClient(entry, server, McpClient.Opening.INITIALIZE, DEFAULT_REQUEST_TIMEOUT);
                handshake.connect();
            } catch (Exception he) {
                if (claimTeardown(entry, refused)) handleFailure(entry, server, entry.attempts, he.getMessage());
                return new McpException(("MCP server '%s' refused this call over MCP v2 (%s), and"
                        + " the handshake failed too: %s").formatted(server.name, e.reason(), he.getMessage()), e);
            }
            entry.client = handshake;
            bestEffortClose(refused);
            if (server.id != null) {
                // Its own transaction: a tool call can run inside the caller's, whose rollback must not undo the
                // switch.
                var skipped = false;
                try {
                    skipped = Tx.inOwnTransaction(() -> {
                        if (protocolSwitchWritesFailForTest) {
                            JPA.em().createNativeQuery("SELECT * FROM mcp_protocol_switch_unwritable_in_test")
                                    .getResultList();
                        }
                        if (saveProtocolSwitch(entry, server, e.reason())) return true;
                        saveProtocolVersion(entry, server, handshake.protocolVersion());
                        return false;
                    });
                } catch (RuntimeException we) {
                    EventLogger.warn(CATEGORY_CONNECT, ("MCP server '%s' moved to the Handshake protocol, but saving"
                            + " the move failed, so it holds only until JClaw restarts and the server then starts on"
                            + " Automatic again: %s").formatted(server.name, EventLogger.rootCause(we)));
                }
                if (skipped) {
                    // An edit retired this connection meanwhile, perhaps before it held the handshake, which then
                    // nothing else closes.
                    bestEffortClose(handshake);
                    return connections.containsKey(server.name) ? replacedFailure(server.name, e) : e;
                }
            }
            announceProtocolSwitch(entry, server, e.reason());
            republishTools(server.name, handshake.tools());
            if (handshake.state() != McpClient.State.READY) handleDisconnect(entry, server);
            return switchedFailure(server.name, e);
        }
    }

    /**
     * Whether a failed fallback is to tear down {@code refused}'s connection and reconnect the server. Not when that
     * connection died meanwhile: {@link #handleDisconnect} has scheduled the reconnect, which may be up by now. Off
     * CONNECTED before {@link #handleFailure} closes {@code refused}, the entry gives the handshake's own transport error
     * no second one to schedule.
     */
    private static boolean claimTeardown(Entry entry, McpClient refused) {
        synchronized (entry.teardownLock) {
            if (entry.status != McpServer.Status.CONNECTED || entry.client != refused) return false;
            entry.status = McpServer.Status.ERROR;
            return true;
        }
    }

    private static McpException switchedFailure(String serverName, McpException.NeedsHandshake e) {
        return new McpException(("MCP server '%s' refused this call over MCP v2 (%s), so JClaw"
                + " switched it to the Handshake protocol. The call was not retried: try it again.")
                .formatted(serverName, e.reason()), e);
    }

    /** The refused connection was already replaced by a reconnect, which detects the server's protocol afresh. */
    private static McpException replacedFailure(String serverName, McpException.NeedsHandshake e) {
        return new McpException(("MCP server '%s' refused this call over MCP v2 (%s) on a connection"
                + " JClaw has since replaced. The call was not retried: try it again.")
                .formatted(serverName, e.reason()), e);
    }

    /**
     * Persist the move to Handshake and tell the operator: the event log, and an alert like an opened breaker's. A move
     * skipped because an edit retired {@code entry} is not told; one whose save failed or found no row is, as it holds
     * in memory until a restart.
     *
     * @return whether the move was skipped because an edit retired {@code entry}
     */
    private static boolean recordProtocolSwitch(Entry entry, McpServer server, String reason) {
        if (server.id != null) {
            try {
                if (Boolean.TRUE.equals(Tx.inOwnTransaction(() -> saveProtocolSwitch(entry, server, reason)))
                        && retired(entry, server)) {
                    return true;
                }
            } catch (RuntimeException _) { /* best effort persistence */ }
        }
        announceProtocolSwitch(entry, server, reason);
        return false;
    }

    /** @return whether the move was skipped, the server having changed or gone since {@code entry} decided it */
    private static boolean saveProtocolSwitch(Entry entry, McpServer server, String reason) {
        var truncated = reason.length() > 500 ? reason.substring(0, 500) : reason;
        return !updateRow(entry, server, "the move to Handshake", row -> {
            row.protocol = McpServer.Protocol.HANDSHAKE;
            row.protocolSwitchedAt = AppClock.now();
            row.protocolSwitchReason = truncated;
        });
    }

    private static void announceProtocolSwitch(Entry entry, McpServer server, String reason) {
        entry.protocol = McpServer.Protocol.HANDSHAKE;
        EventLogger.warn(CATEGORY_PROTOCOL, ("MCP server '%s' moved to the Handshake protocol: %s. It stays there"
                + " until its Protocol is set back to Automatic.").formatted(server.name, reason));
        OperatorAlerts.onMcpProtocolSwitched(server.name, reason);
    }

    /** One MCP request, as {@link #guardedCall} sees it. */
    @FunctionalInterface
    public interface McpCall<T> {
        T invoke() throws IOException, McpException;
    }

    /**
     * Run {@code call} under {@code breaker}, recording only what is evidence about
     * the <em>server</em>: an {@link McpException} (JSON-RPC error, protocol violation
     * or request timeout) and an {@link IOException} record a failure. A returned
     * {@link CallToolResult#isError()} does not — the tool ran, and its own failure is
     * tool-level semantics — nor {@link McpException.ResourceNotFound} or {@link McpException.InputRequired}.
     *
     * <p>Public so a test can drive the gate against a fake clock without a live server.
     *
     * @throws McpException immediately, without invoking {@code call}, while the breaker is open;
     *                      {@link McpException.ManuallyIsolated} when the operator opened it
     */
    public static <T> T guardedCall(CircuitBreaker breaker, String serverName, McpCall<T> call)
            throws IOException, McpException {
        var admission = breaker.admit();
        if (!admission.allowed()) throw openBreakerFailure(breaker, serverName);
        var reported = false;
        try {
            var result = call.invoke();
            breaker.recordSuccess(0L, admission);
            reported = true;
            return result;
        } catch (McpException.ResourceNotFound | McpException.InputRequired e) {
            breaker.recordSuccess(0L, admission);
            reported = true;
            throw e;
        } catch (IOException | McpException e) {
            breaker.recordFailure(admission);
            reported = true;
            throw e;
        } finally {
            // JCLAW-1185: a HALF_OPEN probe holds a permit until it reports. A throwable this
            // method does not classify — a parse failure on a reply that did arrive — must still
            // hand it back, or the breaker can never gather the successes it needs to close.
            if (!reported && admission.probe()) breaker.recordSuccess(0L, admission);
        }
    }

    /**
     * Run a resource listing beside {@code breaker} without touching it: refused while it is OPEN within
     * its cooldown, and otherwise run with nothing recorded and no probe permit taken, so an optional listing can neither
     * open, close nor mask the breaker of a server whose actions are failing. Public so a test can drive
     * it against a fake clock.
     */
    public static <T> T listingCall(CircuitBreaker breaker, String serverName, McpCall<T> call)
            throws IOException, McpException {
        if (breaker.isCoolingDown()) throw openBreakerFailure(breaker, serverName);
        return call.invoke();
    }

    /** JCLAW-1187: an operator's isolation is a different fact from the server failing, and says so. */
    private static McpException openBreakerFailure(CircuitBreaker breaker, String serverName) {
        if (breaker.stats().reason() == CircuitBreaker.Reason.MANUAL_TRIP) {
            return new McpException.ManuallyIsolated("MCP server '" + serverName
                    + "' was isolated by the operator: not calling it until it is restored");
        }
        return new McpException("MCP server '" + serverName
                + "' is failing fast: too many recent tool-call failures");
    }

    /**
     * What a successful (re)connect does to the server's breaker: the dead client's failures
     * are no evidence about the fresh one, so a breaker that is open on its own or probing is
     * closed through {@link CircuitBreaker#reconnected()}, not {@code reset()}: the operator's
     * restore ends an announced outage silently, and a reconnect must say so (JF-1077); the close
     * also drops the reports of calls admitted before it. An
     * operator's trip is the operator's to lift (JCLAW-1187), for its cooldown: once a call
     * after the cooldown has moved the breaker to probing, a reconnect closes it too. Public so
     * a test can drive it without a live server.
     */
    public static void clearUnlessIsolated(CircuitBreaker breaker) {
        breaker.reconnected();
    }

    /**
     * What a connect whose client is READY does about the server's outage: clears its breaker, then ends an outage
     * restored after a restart, which the clearing cannot reach since that breaker starts closed (JF-1082). Public so a
     * test can drive it without a live server.
     */
    public static void onConnected(String serverName) {
        clearUnlessIsolated(breaker(serverName));
        OperatorAlerts.onMcpServerConnected(serverName);
    }

    /**
     * This server's tool-call breaker, created on first use. Per-server by design:
     * one broken server must not fail-fast a healthy one.
     */
    public static CircuitBreaker breaker(String serverName) {
        return CircuitBreakers.find(BREAKER_PREFIX + serverName)
                .orElseGet(() -> registerBreaker(serverName));
    }

    private static CircuitBreaker registerBreaker(String serverName) {
        var name = BREAKER_PREFIX + serverName;
        return BreakerAlarms.watch(CircuitBreakers.get(name, BREAKER_CONFIG), name, "MCP server '" + serverName + "'");
    }

    /** Close an MCP client, swallowing any runtime error — used in race-recovery paths. */
    private static void bestEffortClose(McpClient client) {
        try { client.close(); } catch (RuntimeException _) { /* best effort */ }
    }

    // ==================== test hooks ====================

    public static void setBackoff(long initialMillis, long ceilingMillis) {
        backoff = new Backoff(initialMillis, ceilingMillis, backoff.slowStepsMillis());
    }

    public static void setBackoff(Backoff schedule) {
        backoff = schedule;
    }

    /**
     * How long connect attempt {@code attempt}, counted from 0, waits: doubling from {@code initialMillis} to
     * {@code ceilingMillis} for the first {@link #FAST_ATTEMPTS} attempts, then each of {@code slowStepsMillis} in
     * turn, the last one repeating, so a server that is gone for good is not started every 30 s all day (JF-1063).
     */
    public record Backoff(long initialMillis, long ceilingMillis, List<Long> slowStepsMillis) {
        public static final int FAST_ATTEMPTS = 10;
        public static final Backoff DEFAULT = new Backoff(1_000, 30_000, List.of(
                TimeUnit.MINUTES.toMillis(5), TimeUnit.MINUTES.toMillis(15), TimeUnit.MINUTES.toMillis(60)));

        public Backoff {
            slowStepsMillis = List.copyOf(slowStepsMillis);
        }

        public long delayMillis(int attempt) {
            if (attempt < FAST_ATTEMPTS || slowStepsMillis.isEmpty()) return fastDelayMillis(attempt);
            return slowStepsMillis.get(Math.min(attempt - FAST_ATTEMPTS, slowStepsMillis.size() - 1));
        }

        long fastDelayMillis(int attempt) {
            if (attempt <= 0) return 0;
            return Math.min(initialMillis << Math.min(attempt - 1, 30), ceilingMillis);  // capped shift: no overflow
        }
    }

    /** JCLAW-288: shrink (or restore) the first-attempt handshake timeout
     *  for tests that need to exercise the cold-cache failure path without
     *  waiting the production 120 s. Production code never calls this. */
    public static void setFirstAttemptRequestTimeout(Duration timeout) {
        firstAttemptRequestTimeout = timeout;
    }

    /**
     * Test seam: whether each protocol switch's write fails inside the database ahead of its updates, as when the
     * database cannot be written. Process-wide, so it reaches a write made on a thread of its own.
     */
    public static void failProtocolSwitchWritesForTest(boolean fail) {
        protocolSwitchWritesFailForTest = fail;
    }

    /**
     * Test seam: whether each save of a server JClaw turns off fails inside the database ahead of its update, as when the
     * database cannot be written. Process-wide, so it reaches a turn-off made on a thread of its own.
     */
    public static void failTurnOffWritesForTest(boolean fail) {
        turnOffWritesFailForTest = fail;
    }

    /**
     * Test seam: whether each allowlist clear fails inside the database ahead of its delete, as when the database cannot
     * be written. Process-wide, so it reaches a clear made on a thread of its own.
     */
    public static void failAllowlistClearsForTest(boolean fail) {
        allowlistClearsFailForTest = fail;
    }

    /**
     * Test seam: whether each allowlist sync after a tool-list change fails inside the database ahead of its writes,
     * as when the database cannot be written. Process-wide, so it reaches a sync made on a thread of its own.
     */
    public static void failAllowlistSyncsForTest(boolean fail) {
        allowlistSyncsFailForTest = fail;
    }

    /** The backoff before the last reopen of {@code serverName}'s tools/list_changed stream; 0 before any. */
    public static long listenReopenDelayMillis(String serverName) {
        var e = connections.get(serverName);
        return e == null ? 0 : e.listenReopenDelayMillis;
    }

    public static int connectionCount() { return connections.size(); }

    /** Servers whose handshake has actually completed. Distinct from
     *  {@link #connectionCount()}, which counts entries the moment a connect is
     *  scheduled and so reads "all of them" while every one is still dialing. */
    public static int connectedCount() {
        return (int) connections.values().stream()
                .filter(e -> e.status == McpServer.Status.CONNECTED)
                .count();
    }

    /** Names of every server with an in-memory connection entry, regardless
     *  of state. Used by {@link McpAllowlist#backfillForAgent} to know
     *  which server scopes a new agent should be granted. */
    public static Set<String> connectedServerNames() {
        return Set.copyOf(connections.keySet());
    }

    // ==================== internals ====================

    private static void scheduleConnect(Entry entry, McpServer server, int attempt) {
        var delay = backoff.delayMillis(attempt);
        if (delay == 0) {
            launchConnect(entry, server, attempt);
            return;
        }
        var sched = scheduler;
        if (sched == null) return;  // shutdown raced
        entry.scheduledRetry = sched.schedule(
                () -> launchConnect(entry, server, attempt),
                delay, TimeUnit.MILLISECONDS);
    }

    private static void launchConnect(Entry entry, McpServer server, int attempt) {
        // Identity, not presence: an admin toggle/config edit re-runs connectInternal, which
        // stop()s and re-adds a fresh entry under the same name, so a containsKey check would
        // see the live replacement and let this orphan launch. Mirrors the guard in doConnect.
        if (connections.get(server.name) != entry) return;
        Thread.ofVirtual().name("mcp-connect-" + server.name).start(() -> doConnect(entry, server, attempt));
    }

    /** {@link #onConnected}, logging a failure: thrown inside doConnect's try, it would tear down the connection. */
    private static void onConnectedLoggingFailure(String serverName) {
        try {
            onConnected(serverName);
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY_CONNECT, ("MCP server '%s' connected, but clearing its breaker or ending"
                    + " its outage failed: %s").formatted(serverName, e));
        }
    }

    /**
     * Whether an edit retired {@code entry}, so that a write it skipped ends its connect. A replaced entry never returns,
     * so a skip while it is still the server's means a row the connect cannot see, as one not yet committed, and the
     * connect goes on as it does after a write that failed.
     */
    private static boolean retired(Entry entry, McpServer server) {
        return connections.get(server.name) != entry;
    }

    private static void doConnect(Entry entry, McpServer server, int attempt) {
        entry.status = McpServer.Status.CONNECTING;
        if (persistStatus(entry, server, McpServer.Status.CONNECTING, null) && retired(entry, server)) return;

        // JCLAW-288: the first attempt's handshake gets cold-cache install headroom (see
        // firstAttemptRequestTimeout); by the second the cache is warm or there's a real
        // problem, and a long timeout would only delay the failure signal. JCLAW-1191: the
        // headroom is the handshake's alone — every tool call gets the steady-state budget.
        // JCLAW-1443: the probe shares it, having no timer of its own.
        var handshakeTimeout = (attempt == 0) ? firstAttemptRequestTimeout : DEFAULT_REQUEST_TIMEOUT;
        McpClient client;
        McpEraDetection.Opened opened;
        try {
            opened = McpEraDetection.open(server.name, entry.protocol, entry.skipProbe,
                    opening -> newClient(entry, server, opening, handshakeTimeout));
            client = opened.client();
        } catch (Exception e) {
            handleFailure(entry, server, attempt, e.getMessage());
            signalFirstAttemptResolved(entry, attempt);
            return;
        }
        try {
            // stop() may have removed this entry while connect() was in flight (operator
            // toggled the server off or replaced its config); an orphaned doConnect would
            // re-publish tools, re-write the allowlist and persist CONNECTED for it. That
            // stop() already canceled the orphan's first-attempt future.
            if (connections.get(server.name) != entry) {
                bestEffortClose(client);
                return;
            }
            // A skipped write whose entry an edit retired since the check above ends the connect as that check does.
            var stale = opened.switchReason() != null && recordProtocolSwitch(entry, server, opened.switchReason());
            if (!stale && client.probeTimedOut() && !entry.skipProbe) {
                entry.skipProbe = true;
                stale = persistProbeTimedOut(entry, server);
            }
            if ((stale && retired(entry, server)) || ((persistStatus(entry, server, McpServer.Status.CONNECTED, null)
                    || persistTimestamp(entry, server, "lastConnectedAt")
                    || persistProtocolVersion(entry, server, client.protocolVersion())) && retired(entry, server))) {
                bestEffortClose(client);
                return;
            }
            // A prior client may still be attached (watchdog reconnect after onTransportError);
            // close it before overwriting so a path that reaches scheduleConnect without a
            // transport error cannot leak one.
            var prior = entry.client;
            if (prior != null && prior != client) bestEffortClose(prior);
            entry.client = client;
            // A write that failed rather than skipped, or an edit after the last one, retires this entry unseen: with
            // the client attached, either this check sees the retire or the retire closes the client.
            if (connections.get(server.name) != entry) {
                bestEffortClose(client);
                return;
            }
            // Also syncs the DB-authoritative allowlist (JCLAW-32): a turn that reads CONNECTED finds its grants.
            republishTools(server.name, client.tools());
            // The watchdog reconnect path never goes through stop(), so clear the breaker here too.
            if (client.state() == McpClient.State.READY) onConnectedLoggingFailure(server.name);
            entry.status = McpServer.Status.CONNECTED;
            entry.lastError = null;
            entry.attempts = 0;
            entry.failedConnects = 0;
            entry.listenAttempts.set(0);
            entry.listenAckedAtNanos = null;
            EventLogger.info(CATEGORY_CONNECT,
                    "MCP server '%s' connected over %s (%d tools)".formatted(
                            server.name, client.protocolVersion(), client.tools().size()));
            // An error that beat the CONNECTED publish above found the hook's
            // guard closed, so it skipped the teardown and left a dead
            // connection marked CONNECTED.
            if (client.state() != McpClient.State.READY) {
                handleDisconnect(entry, server);
            } else if (client.isModern() && client.toolsListChangedOffered()) {
                openListen(entry, server, client);
            }
            signalFirstAttemptResolved(entry, attempt);
        } catch (Exception e) {
            try { client.close(); } catch (RuntimeException _) {}
            handleFailure(entry, server, attempt, e.getMessage());
            signalFirstAttemptResolved(entry, attempt);
        }
    }

    private static boolean listenStillWanted(Entry entry, McpServer server, McpClient client) {
        return connections.get(server.name) == entry && entry.client == client
                && client.state() == McpClient.State.READY;
    }

    private static void openListen(Entry entry, McpServer server, McpClient client) {
        if (!listenStillWanted(entry, server, client)) return;
        client.openToolsSubscription(event -> onListenEvent(entry, server, client, event));
    }

    /**
     * A dropped stream is reopened on the fast backoff. Only a stream that stayed up for the backoff
     * ceiling resets the attempt count, so a server that acknowledges and hangs up is not asked every second.
     */
    private static void onListenEvent(Entry entry, McpServer server, McpClient client,
                                      McpClient.SubscriptionEvent event) {
        switch (event) {
            case ACKNOWLEDGED -> entry.listenAckedAtNanos = System.nanoTime();
            case REFUSED -> EventLogger.info(CATEGORY_PROTOCOL, ("MCP server '%s' did not grant tools/list_changed"
                    + " notifications; its tool list refreshes when an agent turn finds it stale")
                    .formatted(server.name));
            case DROPPED -> {
                if (!listenStillWanted(entry, server, client)) return;
                var sched = scheduler;
                if (sched == null) return;
                var ackedAt = entry.listenAckedAtNanos;
                entry.listenAckedAtNanos = null;
                var schedule = backoff;
                if (ackedAt != null && System.nanoTime() - ackedAt
                        >= TimeUnit.MILLISECONDS.toNanos(schedule.ceilingMillis())) {
                    entry.listenAttempts.set(0);
                }
                // The connection is up, so a dropped stream never waits the slow steps a dead server does.
                var delay = schedule.fastDelayMillis(entry.listenAttempts.incrementAndGet());
                entry.listenReopenDelayMillis = delay;
                sched.schedule(() -> Thread.ofVirtual().name("mcp-listen-" + server.name)
                                .start(() -> openListen(entry, server, client)),
                        delay, TimeUnit.MILLISECONDS);
            }
        }
    }

    /**
     * An unconnected client for {@code server} over a fresh transport. MustBeClosed: the transport
     * and the client outlive this method by design — entry.client owns them until
     * stop()/handleDisconnect/onTransportError closes them, and McpEraDetection closes one it discards.
     */
    @SuppressWarnings("MustBeClosed")
    private static McpClient newClient(Entry entry, McpServer server, McpClient.Opening opening,
                                       Duration handshakeTimeout) {
        McpTransport transport;
        try {
            transport = withDisconnectHook(buildTransport(server), server.name,
                    () -> handleDisconnect(entry, server));
        } catch (RuntimeException e) {
            throw new IllegalStateException("transport build failed: " + e.getMessage(), e);
        }
        var client = new McpClient(server.name, transport, clientVersion(), handshakeTimeout,
                DEFAULT_REQUEST_TIMEOUT, opening);
        client.onToolsChanged(tools -> republishTools(server.name, tools));
        return client;
    }

    /** JCLAW-288: complete the awaiter's future on the FIRST attempt's
     *  resolution (success or failure). Subsequent attempts don't touch
     *  the future — the awaiter only ever waits one cycle, and the
     *  watchdog/backoff loop handles long-running reconnects. */
    private static void signalFirstAttemptResolved(Entry entry, int attempt) {
        if (attempt != 0) return;
        var future = entry.firstAttemptFuture;
        if (future != null && !future.isDone()) future.complete(null);
    }

    /**
     * Wrap a transport so {@code hook} runs once the client has finished
     * processing an unrecoverable transport error. That error path and
     * manager-driven {@code close()} are the only two ways a client leaves
     * READY, so this sees every disconnect a state poll would have. The hook
     * gets its own VT: the caller is the transport's reader thread.
     */
    private static McpTransport withDisconnectHook(McpTransport delegate, String serverName, Runnable hook) {
        return new McpTransport() {
            @Override
            public void start(Consumer<JsonRpc.Message> onMessage, Consumer<Throwable> onError) throws IOException {
                delegate.start(onMessage, hooked(onError));
            }

            @Override
            public void start(Consumer<JsonRpc.Message> onMessage,
                              BiConsumer<Object, McpException> onRequestFailed,
                              Consumer<Throwable> onError) throws IOException {
                delegate.start(onMessage, onRequestFailed, hooked(onError));
            }

            private Consumer<Throwable> hooked(Consumer<Throwable> onError) {
                return error -> {
                    onError.accept(error);
                    Thread.ofVirtual().name("mcp-disconnect-" + serverName).start(hook);
                };
            }

            @Override
            public void send(JsonRpc.Message msg) throws IOException {
                delegate.send(msg);
            }

            @Override
            public void send(JsonRpc.Message msg, Map<String, String> requestHeaders) throws IOException {
                delegate.send(msg, requestHeaders);
            }

            @Override
            public boolean carriesHeaders() {
                return delegate.carriesHeaders();
            }

            @Override
            public void cancel(Object requestId, String reason) {
                delegate.cancel(requestId, reason);
            }

            @Override
            public void close() {
                delegate.close();
            }
        };
    }

    /**
     * Tear a dead connection down and re-arm the backoff loop. The CONNECTED
     * guard under the entry monitor admits exactly one teardown per connect
     * cycle, so the transport-error hook and {@link #doConnect}'s post-publish
     * re-check cannot start two competing backoff chains for one entry.
     */
    private static void handleDisconnect(Entry entry, McpServer server) {
        McpClient client;
        synchronized (entry.teardownLock) {
            // Identity, not presence: an admin toggle/delete replaces the entry
            // under the same name, and this orphan must not unpublish the live
            // replacement's tools or clobber its row.
            if (connections.get(server.name) != entry) return;
            if (entry.status != McpServer.Status.CONNECTED) return;  // already torn down, or not yet published
            client = entry.client;
            if (client == null || client.state() == McpClient.State.READY) return;  // false alarm
            entry.status = McpServer.Status.DISCONNECTED;
        }
        ToolRegistry.unpublishExternal(server.name);
        clearAllowlistAndAudit(server.name);
        EventLogger.warn(CATEGORY_DISCONNECT,
                "MCP server '%s' disconnected: %s".formatted(server.name, McpTransport.oneLine(client.lastError())));
        entry.lastError = client.lastError();
        persistStatus(entry, server, McpServer.Status.DISCONNECTED, client.lastError());
        persistTimestamp(entry, server, TIMESTAMP_LAST_DISCONNECTED);
        // Re-check identity: a toggle/delete during the teardown above would leave this
        // orphan racing the live replacement's own backoff loop for the same server name.
        if (connections.get(server.name) != entry) return;
        scheduleConnect(entry, server, entry.attempts + 1);
    }

    private static void handleFailure(Entry entry, McpServer server, int attempt, @Nullable String error) {
        // Identity guard before any mutation — the catch-path counterpart to doConnect's
        // success-path check: an orphaned failure must not unpublish the live replacement's
        // tools, clobber its DB row or delete its allowlist rows. The caller already closed
        // its own client, so nothing leaks by returning here.
        if (connections.get(server.name) != entry) return;
        var hadConnection = entry.client != null;
        if (entry.client != null) {
            try { entry.client.close(); } catch (RuntimeException _) {}
            entry.client = null;
        }
        ToolRegistry.unpublishExternal(server.name);
        if (hadConnection) clearAllowlistAndAudit(server.name);
        entry.status = McpServer.Status.ERROR;
        entry.lastError = error;
        entry.attempts = attempt + 1;
        persistStatus(entry, server, McpServer.Status.ERROR, error);
        if (hadConnection) {
            EventLogger.warn(CATEGORY_DISCONNECT,
                    "MCP server '%s' disconnected: %s".formatted(server.name, McpTransport.oneLine(error)));
            persistTimestamp(entry, server, TIMESTAMP_LAST_DISCONNECTED);
        } else {
            EventLogger.warn(CATEGORY_CONNECT,
                    "MCP server '%s' connect attempt %d failed: %s".formatted(
                            server.name, attempt + 1, McpTransport.oneLine(error)));
        }
        int failures = entry.failedConnects + 1;
        entry.failedConnects = failures;
        if (reachedStopLimit(failures) && turnOff(entry, server, failures, error)) return;
        scheduleConnect(entry, server, attempt + 1);
    }

    private static boolean reachedStopLimit(int failures) {
        int limit = ConfigService.getInt(STOP_AFTER_KEY, STOP_AFTER_DEFAULT);
        return limit > 0 && failures >= limit;
    }

    /**
     * Turns off a server that has failed {@code failures} connects in a row, as the operator would on the MCP Servers
     * page, and keeps why in its lastError. Only a delivered alert, or none to deliver, turns it off: an outage that
     * fails every server needing the network can cut the alert's destination off too, and a server turned off then
     * would stay off with no one told. Until an alert is delivered the server keeps retrying, and each failure sends
     * it again.
     *
     * @return whether the entry is done with, turned off or replaced, so that no retry is scheduled
     */
    private static boolean turnOff(Entry entry, McpServer server, int failures, @Nullable String error) {
        var reason = error == null || error.isBlank() ? "no error was given" : error;
        if (!OperatorAlerts.onMcpServerTurnedOff(server.name, failures, reason)) return false;
        // Turned back on or changed while the alert was out: the replacement counts its own failures.
        if (!connections.remove(server.name, entry)) return true;
        var pending = entry.firstAttemptFuture;
        if (pending != null) pending.complete(null);  // resolved by this failure, not canceled by the turn-off
        retire(server.name, entry);
        OperatorAlerts.onBreakerForgotten(BREAKER_PREFIX + server.name);
        forget(server.name);
        var skipped = persistTurnedOff(server, withEnd(
                "JClaw turned this server off after it failed %s. The last one failed:"
                        .formatted(OperatorAlerts.failedConnects(failures)),
                reason, McpServer.LAST_ERROR_MAX_CHARS));
        if (!skipped) {
            EventLogger.warn(CATEGORY_CONNECT, "MCP server '%s' failed %s, so JClaw turned it off"
                    .formatted(server.name, OperatorAlerts.failedConnects(failures)));
        }
        return true;
    }

    /** {@code head}, a line break and {@code tail}, its start cut to fit {@code max}: a STDIO error ends in why. */
    private static String withEnd(String head, String tail, int max) {
        int room = max - head.length() - 1;
        return tail.length() <= room ? head + "\n" + tail : head + "\n…" + tail.substring(tail.length() - (room - 1));
    }

    private static void republishTools(String serverName, List<McpToolDef> defs) {
        // JCLAW-281: the server-level handle is the one entry per server the LLM sees; the
        // per-action adapters stay registered as McpServerTool's execution path but are hidden
        // from the function-calling defs by Tool.isServerLevel + ToolRegistry.getToolDefsForAgent.
        // Handle first so iteration order keeps the admin UI's per-server card grouping intact.
        var tools = new ArrayList<ToolRegistry.Tool>(defs.size() + 1);
        tools.add(new McpServerTool(serverName));
        tools.addAll(defs.stream().map(def -> new McpToolAdapter(serverName, def, McpConnectionManager::callTool))
                .toList());
        ToolRegistry.publishExternal(serverName, tools);
        // JCLAW-32: keep the DB-authoritative allowlist in sync with the
        // in-memory ToolRegistry on every tool-list change. Idempotent —
        // McpAllowlist.registerForAllAgents clears the prior set first so
        // a shrinking tool list doesn't leave orphaned grants. Its own transaction:
        // a protocol switch runs this inside a tool call's caller's, which a failed
        // sync must not doom (JF-1084).
        try {
            Tx.inOwnTransaction(() -> {
                if (allowlistSyncsFailForTest) {
                    JPA.em().createNativeQuery("SELECT * FROM mcp_allowlist_unsyncable_in_test").getResultList();
                }
                McpAllowlist.registerForAllAgents(serverName, defs);
            });
        } catch (RuntimeException e) {
            EventLogger.warn("MCP_TOOL_REGISTER",
                    "Allowlist sync failed for '%s': %s".formatted(serverName, e.getMessage()));
        }
    }

    /** Atomic delete-and-audit: drop every allowlist row for this server in
     *  the same tx as the {@code MCP_TOOL_UNREGISTER} log entry, so the
     *  audit trail can never disagree with the live row state. Used by
     *  every disconnect path: explicit {@link #stop}, watchdog teardown,
     *  and connect-failure rollback. That tx is its own, so a failure it
     *  logs leaves a caller's, such as a server delete's, to commit. */
    private static void clearAllowlistAndAudit(String serverName) {
        // During graceful shutdown JPA is tearing down, so this DELETE cannot begin a
        // transaction — and it is redundant: the next boot's registerForAllAgents clears the
        // prior set first, and nothing can use the grants while the app is down. Skipping it
        // avoids a spurious "begin transaction failed" WARN; runtime disconnects still revoke.
        if (EventLogger.isShuttingDown()) return;
        try {
            Tx.inOwnTransaction(() -> {
                if (allowlistClearsFailForTest) {
                    JPA.em().createNativeQuery("SELECT * FROM mcp_allowlist_unclearable_in_test").getResultList();
                }
                int removed = McpAllowlist.unregister(serverName);
                if (removed == 0) return;
                var ev = new EventLog();
                ev.timestamp = AppClock.now();
                ev.level = "INFO";
                ev.category = "MCP_TOOL_UNREGISTER";
                ev.message = "Removed %d MCP allowlist row(s) for server '%s'"
                        .formatted(removed, serverName);
                ev.save();
            });
        } catch (RuntimeException e) {
            EventLogger.warn("MCP_TOOL_UNREGISTER",
                    "Failed to clear allowlist for '%s': %s".formatted(serverName, e.getMessage()));
        }
    }

    // Suppressed in the body only: MustBeClosed does not treat a `yield` from a switch
    // block arm as a return position (a plain `->` arm it does). Callers stay checked —
    // the @MustBeClosed contract on this method is what the suppression does not touch.
    @MustBeClosed
    @SuppressWarnings("MustBeClosed")
    private static McpTransport buildTransport(McpServer server) {
        var unreadable = JsonCredential.MCP_SERVER.unreadableReason(server.configJson);
        if (unreadable != null) throw new IllegalStateException(unreadable);
        var cfg = JsonParser.parseString(server.configJson).getAsJsonObject();
        return switch (server.transport) {
            case STDIO -> {
                var env = stringMap(cfg, "env");
                var start = McpServerFence.start(server, stringList(cfg, "command", "args"), env);
                yield new McpStdioTransport(server.name, start.argv(), start.environment(), env.values());
            }
            case HTTP -> {
                var url = cfg.get("url").getAsString();
                var headers = stringMap(cfg, "headers");
                yield new McpStreamableHttpTransport(server.name, URI.create(url), headers);
            }
        };
    }

    private static List<String> stringList(JsonObject cfg, String firstKey, String restKey) {
        var out = new ArrayList<String>();
        if (cfg.has(firstKey)) out.add(cfg.get(firstKey).getAsString());
        if (cfg.has(restKey) && cfg.get(restKey).isJsonArray()) {
            for (JsonElement el : cfg.getAsJsonArray(restKey)) out.add(el.getAsString());
        }
        return out;
    }

    private static Map<String, String> stringMap(JsonObject cfg, String key) {
        if (!cfg.has(key) || !cfg.get(key).isJsonObject()) return Map.of();
        return cfg.getAsJsonObject(key).entrySet().stream().collect(HashMap::new,
                (map, entry) -> map.put(entry.getKey(), entry.getValue().getAsString()), Map::putAll);
    }

    /**
     * Change one server's row as {@link #updateRow(McpServer, String, Predicate, Consumer)} does, if {@code decidedBy},
     * the connection that decided the change, is still the server's.
     */
    private static boolean updateRow(Entry decidedBy, McpServer server, String change, Consumer<McpServer> write) {
        return updateRow(server, change, _ -> connections.get(server.name) == decidedBy, write);
    }

    /**
     * Change one server's row in the caller's transaction, or one of its own, as {@link McpServer}'s comment says, if
     * {@code stillDecided} holds once the row is read under its lock. An operator's update holds that lock from its read
     * until it commits and replaces the server's connection inside that window, so a change that waited behind an update
     * is judged against the connection the update left (JF-1198). A delete takes the lock only at its flush, after it
     * has stopped the server. A skipped change is logged; a missing row is not.
     *
     * @return whether {@code write} was saved
     */
    private static boolean updateRow(McpServer server, String change, Predicate<McpServer> stillDecided,
                                     Consumer<McpServer> write) {
        var serverId = server.id;
        if (serverId == null) return false;
        return Tx.run(() -> {
            var row = McpServerService.findByIdForUpdate(serverId);
            if (row == null) return false;
            if (!stillDecided.test(row)) {
                EventLogger.info(CATEGORY_CONNECT, ("Did not save %s for MCP server '%s': its connection was replaced"
                        + " or stopped after JClaw decided it").formatted(change, server.name));
                return false;
            }
            write.accept(row);
            row.save();
            return true;
        });
    }

    /**
     * @return whether the write was skipped: {@code entry} was replaced or stopped since it decided the write, or the
     *         server's row was deleted. A write that failed was not skipped, nor one for a server never saved (no id).
     */
    private static boolean persistStatus(Entry entry, McpServer server, McpServer.Status status,
                                         @Nullable String error) {
        if (server.id == null) return false;
        var truncated = error != null && error.length() > McpServer.LAST_ERROR_MAX_CHARS
                ? error.substring(0, McpServer.LAST_ERROR_MAX_CHARS) : error;
        try {
            return !Tx.inOwnTransaction(() -> updateRow(entry, server, "status " + status, row -> {
                row.status = status;
                row.lastError = truncated;
            }));
        } catch (RuntimeException _) {
            return false;  // best effort persistence
        }
    }

    /**
     * Saves the server as turned off, unless it changed meanwhile. Its connection is gone already, so one holding its
     * name now is a connection the operator started since, and a row turned off is the operator's turn-off.
     *
     * @return whether the turn-off was skipped, the server having changed or gone; a save that failed was not
     */
    private static boolean persistTurnedOff(McpServer server, String lastError) {
        if (server.id == null) return false;
        try {
            return !Tx.inOwnTransaction(() -> {
                if (turnOffWritesFailForTest) {
                    JPA.em().createNativeQuery("SELECT * FROM mcp_turn_off_unwritable_in_test").getResultList();
                }
                return updateRow(server, "the turn-off", row -> row.enabled && !connections.containsKey(row.name),
                        row -> {
                            var now = AppClock.now();
                            row.enabled = false;
                            row.status = McpServer.Status.ERROR;
                            row.lastError = lastError;
                            row.lastDisconnectedAt = now;
                            row.turnedOffAt = now;
                        });
            });
        } catch (RuntimeException e) {
            // Off in memory but not on disk: the next start connects it again, and its failures count afresh.
            EventLogger.warn(CATEGORY_CONNECT, "Could not save MCP server '%s' as turned off: %s"
                    .formatted(server.name, e.getMessage()));
            return false;
        }
    }

    /** Stamp {@code lastConnectedAt} or {@code lastDisconnectedAt} to now. Best-effort like its siblings: swallows
     *  persistence failures and an unsupported column alike, and reports a skip as {@link #persistStatus} does. */
    private static boolean persistTimestamp(Entry entry, McpServer server, String column) {
        if (server.id == null) return false;
        try {
            BiConsumer<McpServer, Instant> stamp = switch (column) {
                case "lastConnectedAt" -> (row, now) -> row.lastConnectedAt = now;
                case TIMESTAMP_LAST_DISCONNECTED -> (row, now) -> row.lastDisconnectedAt = now;
                default -> throw new IllegalArgumentException("Unsupported timestamp column: " + column);
            };
            var change = TIMESTAMP_LAST_DISCONNECTED.equals(column) ? "the disconnect time" : "the connect time";
            return !Tx.inOwnTransaction(
                    () -> updateRow(entry, server, change, row -> stamp.accept(row, AppClock.now())));
        } catch (RuntimeException _) {
            return false;  // best effort persistence
        }
    }

    /** Reports a skip as {@link #persistStatus} does. */
    private static boolean persistProtocolVersion(Entry entry, McpServer server, @Nullable String version) {
        if (server.id == null) return false;
        try {
            return Tx.inOwnTransaction(() -> saveProtocolVersion(entry, server, version));
        } catch (RuntimeException _) {
            return false;  // best effort persistence
        }
    }

    /** @return whether the write was skipped, the server having changed or gone since {@code entry} decided it */
    private static boolean saveProtocolVersion(Entry entry, McpServer server, @Nullable String version) {
        return !updateRow(entry, server, "the protocol version", row -> row.protocolVersion = version);
    }

    /** Reports a skip as {@link #persistStatus} does. */
    private static boolean persistProbeTimedOut(Entry entry, McpServer server) {
        if (server.id == null) return false;
        try {
            return !Tx.inOwnTransaction(() -> updateRow(entry, server, "the probe timeout",
                    row -> row.probeTimedOutAt = AppClock.now()));
        } catch (RuntimeException _) {
            return false;  // best effort persistence
        }
    }

    private static synchronized void ensureScheduler() {
        if (scheduler == null || scheduler.isShutdown()) {
            // Two platform threads — small, plenty for backoff-timer fan-out;
            // platform deliberately (NOT virtual) to dodge JDK-8373224.
            scheduler = Executors.newScheduledThreadPool(2, r -> {
                var t = new Thread(r);
                t.setName("mcp-backoff-" + t.threadId());
                t.setDaemon(true);
                return t;
            });
        }
    }

    private static String clientVersion() {
        var v = Play.configuration.getProperty("application.version");
        return v != null ? v : CLIENT_VERSION_FALLBACK;
    }

    /** Per-server runtime state. Lives in {@link #connections}. */
    private static final class Entry {
        /** Monitor for the teardown guard in {@link #handleDisconnect} and {@link #claimTeardown}.
         *  Dedicated rather than the Entry itself so the lock cannot be acquired by anything that
         *  merely holds the reference, and so the guarded state is named at the lock site. */
        final Object teardownLock = new Object();
        // McpClient manages its own internal thread-safety (state via AtomicReference,
        // ConcurrentHashMap for pending requests); volatile here just publishes the
        // reference. Likewise ScheduledFuture is thread-safe by JDK contract.
        @SuppressWarnings("java:S3077")
        volatile @Nullable McpClient client;
        volatile McpServer.Status status = McpServer.Status.DISCONNECTED;
        volatile @Nullable String lastError;
        volatile int attempts;
        /** Connects failed in a row, the stop limit's count; a disconnect is not one. Written by one connect at a time. */
        volatile int failedConnects;
        /** Consecutive drops of the tools/list_changed stream since one last stayed up. */
        final AtomicInteger listenAttempts = new AtomicInteger();
        /** The backoff the last reopen of that stream waited. */
        volatile long listenReopenDelayMillis;
        /** {@link System#nanoTime()} of the current stream's acknowledgment; null before one. */
        volatile @Nullable Long listenAckedAtNanos;
        /** JCLAW-388: per-server interactive-approval flag, captured from the
         *  {@link McpServer} row at connect time. Read on the tool-dispatch
         *  path via {@link #requiresApproval(String)}; volatile so a
         *  reconnect that replaces the entry publishes a fresh value. */
        volatile boolean requiresApproval;
        /** The server's view tools are offered on every turn; captured like {@link #requiresApproval}. */
        volatile boolean offerViewToolsEverywhere;
        /** JCLAW-1443: the server's protocol setting, captured at connect; an automatic switch updates it. */
        volatile McpServer.Protocol protocol = McpServer.Protocol.AUTOMATIC;
        /** JCLAW-1443: the last probe ran out its budget, so connects open with initialize. */
        volatile boolean skipProbe;
        /** The row this entry connects, for a call-time fallback that must build a fresh transport.
         *  Never mutated after connect captures it; this volatile only publishes the reference. */
        @SuppressWarnings("java:S3077")
        volatile @Nullable McpServer server;
        /** Serializes call-time fallbacks, so two refused calls open one handshake connection. */
        final Object fallbackLock = new Object();
        @SuppressWarnings("java:S3077")
        volatile @Nullable ScheduledFuture<?> scheduledRetry;
        /** JCLAW-288: when non-null, completed on the FIRST attempt's
         *  resolution (success or failure). Populated by
         *  {@link #connectAndAwait}; left null for fire-and-forget
         *  {@link #connect}. CompletableFuture is itself thread-safe;
         *  this volatile only publishes the reference. */
        @SuppressWarnings("java:S3077")
        volatile @Nullable CompletableFuture<Void> firstAttemptFuture;
    }
}
