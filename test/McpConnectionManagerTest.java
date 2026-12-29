import agents.McpServerCatalog;
import agents.SystemPromptAssembler;
import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import jakarta.persistence.PersistenceException;
import mcp.McpAllowlist;
import mcp.McpClient;
import mcp.McpConnectionManager;
import mcp.McpGrants;
import mcp.McpServerTool;
import mcp.McpToolAdapter;
import mcp.jsonrpc.JsonRpc;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import mockwebserver3.SocketEffect;
import models.Agent;
import models.AgentSkillAllowedTool;
import models.Conversation;
import models.EventLog;
import models.McpServer;
import org.awaitility.core.ThrowingRunnable;
import org.hibernate.Session;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.service.spi.EventListenerGroup;
import org.hibernate.event.spi.PostInsertEventListener;
import org.hibernate.event.spi.PostUpdateEventListener;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.BreakerAlarms;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.McpServerService;
import services.OperatorAlerts;
import services.SubagentRegistry;
import services.Tx;
import utils.AppClock;
import utils.CircuitBreaker;
import utils.CircuitBreakers;
import utils.HttpFactories;
import utils.ToolErrorTemplates;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * End-to-end test for {@link McpConnectionManager} with a real Node-based
 * MCP fixture server. Exercises the full chain: seed an mcp_server row →
 * manager spawns transport → initialize handshake completes → tools are
 * registered with {@link ToolRegistry} → admin tears down → entry is gone
 * and tools are unregistered. The "kill the process and verify backoff"
 * branch is covered by aggressively shrinking the backoff schedule via
 * {@link McpConnectionManager#setBackoff}, then asserting the disconnect
 * event is recorded.
 *
 * <p>Skipped when {@code node} is not on PATH (same gate as
 * {@link McpStdioTransportTest}).
 */
class McpConnectionManagerTest extends UnitTest {

    private static final String FIXTURE_SCRIPT = """
            const readline = require('readline');
            const rl = readline.createInterface({ input: process.stdin, terminal: false });
            rl.on('line', (line) => {
              if (!line.trim()) return;
              let m;
              try { m = JSON.parse(line); } catch (e) { return; }
              if (m.method === 'initialize') {
                send({ jsonrpc: '2.0', id: m.id,
                  result: { protocolVersion: '2025-06-18', capabilities: { tools: {} },
                            serverInfo: { name: 'fixture', version: '0.0.1' } } });
              } else if (m.method === 'tools/list') {
                send({ jsonrpc: '2.0', id: m.id,
                  result: { tools: [{ name: 'echo', description: 'Echo input',
                                       inputSchema: { type: 'object',
                                         properties: { text: { type: 'string' } } } }] } });
              } else if (m.method === 'tools/call') {
                const text = (m.params && m.params.arguments && m.params.arguments.text) || '';
                send({ jsonrpc: '2.0', id: m.id,
                  result: { content: [{ type: 'text', text: 'echo:' + text }] } });
              } else if (m.id !== undefined) {
                send({ jsonrpc: '2.0', id: m.id, error: { code: -32601, message: 'Method not found' } });
              }
            });
            function send(obj) { process.stdout.write(JSON.stringify(obj) + '\\n'); }
            """;

    /** Handshakes normally, then exits — a server that dies after connecting,
     *  which is what drives the watchdog's teardown-and-reconnect path. The
     *  300 ms is measured from spawn and the handshake takes tens of ms, so
     *  tools/list always lands first. */
    private static final String DIES_AFTER_HANDSHAKE_SCRIPT =
            FIXTURE_SCRIPT + "setTimeout(() => process.exit(0), 300);\n";

    /** Handshakes normally, then exits the instant a {@code die} tool call arrives.
     *  Lets a test time disconnect detection from a known instant rather than
     *  guessing when the subprocess died. */
    private static final String DIES_ON_TOOL_CALL_SCRIPT = FIXTURE_SCRIPT.replace(
            "if (m.method === 'tools/call') {",
            "if (m.method === 'tools/call' && m.params.name === 'die') { process.exit(0); }"
                    + " else if (m.method === 'tools/call') {");

    /** Exits 300 ms after SIGTERM rather than at once, like a server finishing its own teardown. The
     *  interval keeps it alive once the close has shut its stdin. */
    private static final String SLOW_TO_EXIT_SCRIPT = FIXTURE_SCRIPT
            + "setInterval(() => {}, 1000);\n"
            + "process.on('SIGTERM', () => setTimeout(() => process.exit(0), 300));\n";

    private Path fixturePath;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH; skipping");
        // Real stdio servers, fenced on a host with a sandbox and refused on one without (JF-396): the fence is
        // McpServerFenceTest's to test, these the MCP machinery's.
        ShellSandboxDefaults.resetUnconfined();
        Fixtures.deleteDatabase();
        EventLogger.clear();
        // Clear out any tools other tests may have registered.
        ToolRegistryFixture.publishForTest(List.of());
        // Aggressively shrink the backoff window so this test stays under a few seconds.
        McpConnectionManager.setBackoff(50, 200);
        fixturePath = Files.createTempFile("mcp-cm-fixture-", ".js");
        Files.writeString(fixturePath, FIXTURE_SCRIPT);
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            McpConnectionManager.shutdown();
            EventLogger.clear();
            // Restore the production backoff + first-attempt-timeout numbers so
            // any later test isn't perturbed (JCLAW-288 added the timeout knob).
            McpConnectionManager.setBackoff(1_000, 30_000);
            McpConnectionManager.setFirstAttemptRequestTimeout(Duration.ofMinutes(2));
            if (fixturePath != null) Files.deleteIfExists(fixturePath);
            // Re-run native tool registration so the next test sees the canonical set.
            ToolRegistryFixture.release();
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    // ==================== shutdown ====================

    @Test
    void shutdownClosesSlowServersAtOnceRatherThanOneAfterAnother() throws Exception {
        var names = List.of("slowone", "slowtwo", "slowthree");
        for (var name : names) McpConnectionManager.connect(seedStdioServer(name, SLOW_TO_EXIT_SCRIPT));
        for (var name : names) {
            awaitState(name, McpServer.Status.CONNECTED, 10);
            assertTrue(toolRegistered("mcp_" + name + "_echo"), name + " should have published its tool");
        }

        long started = System.nanoTime();
        McpConnectionManager.shutdown();
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        // At least one 300 ms exit was waited out, so this timed the closes; one after another is 900 ms.
        assertTrue(elapsedMillis >= 300 && elapsedMillis < 600, "shutdown took " + elapsedMillis + " ms");
        for (var name : names) {
            assertEquals(McpServer.Status.DISCONNECTED, McpConnectionManager.status(name));
            assertFalse(toolRegistered("mcp_" + name + "_echo"), name + "'s tool should be gone");
        }
    }

    @Test
    void aCloseThatThrowsIsReportedAndTheOthersStillFinish() {
        var finished = new CopyOnWriteArrayList<String>();
        var closers = new LinkedHashMap<String, Runnable>();
        // First, so a wait that stopped at the failure would return before the others finished.
        closers.put("broken", () -> { throw new IllegalStateException("transport wedged"); });
        closers.put("slowone", () -> { pause(300); finished.add("slowone"); });
        closers.put("slowtwo", () -> { pause(300); finished.add("slowtwo"); });

        var events = EventLogger.captureForTest(() -> McpConnectionManager.closeAll(closers));

        assertEquals(Set.of("slowone", "slowtwo"), Set.copyOf(finished));
        assertEquals(List.of("WARN MCP_DISCONNECT MCP server 'broken' failed to close: "
                        + "java.lang.IllegalStateException: transport wedged"),
                events.stream().map(e -> e.level() + " " + e.category() + " " + e.message()).toList());
    }

    @Test
    void moreClosersThanThreadsAllFinish() {
        var finished = new CopyOnWriteArrayList<String>();
        var closers = new LinkedHashMap<String, Runnable>();
        // One more than the pool's eight threads.
        IntStream.rangeClosed(1, 9).forEach(i -> {
            var name = "server" + i;
            closers.put(name, () -> { pause(50); finished.add(name); });
        });

        var events = EventLogger.captureForTest(() -> McpConnectionManager.closeAll(closers));

        assertEquals(closers.keySet(), Set.copyOf(finished));
        assertEquals(List.of(), events);
    }

    @Test
    void nothingToCloseLogsNothing() {
        assertEquals(List.of(), EventLogger.captureForTest(() -> McpConnectionManager.closeAll(Map.of())));
    }

    // ==================== JF-1074: an announced outage across a restart ====================

    @Test
    void anOutageAnnouncedBeforeAShutdownOutlivesItAndEndsWithOneMessageWhenTheBootConnectSucceeds()
            throws Exception {
        var name = "restored-" + System.nanoTime();
        var breaker = "mcp:" + name;
        var subject = "MCP server '" + name + "'";
        var server = seedStdioServer(name, FIXTURE_SCRIPT);
        McpConnectionManager.connect(server);
        awaitState(name, McpServer.Status.CONNECTED, 10);
        var args = new JsonObject();
        args.addProperty("text", "hi");

        var sent = alertsNaming(name, () -> {
            IntStream.range(0, 3).forEach(_ -> McpConnectionManager.breaker(name).recordFailure());
            McpConnectionManager.shutdown();
            assertEquals(subject, outageRecord(breaker), "a shutdown ends no outage");
            OperatorAlerts.restartForTest();
            McpConnectionManager.connectAndAwait(server).get(10, TimeUnit.SECONDS);
            assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(name));
            assertNull(outageRecord(breaker), "the boot's connect ended the outage");
            assertEquals("echo:hi", McpConnectionManager.callTool(name, "echo", args).content());
        });

        assertEquals(List.of(
                new OperatorAlerts.Sent("JClaw alert: " + BreakerAlarms.describe(subject, tripped()), true),
                new OperatorAlerts.Sent("JClaw: MCP server '" + name
                        + "' reconnected after JClaw restarted: calls to it are allowed again", true)), sent);
    }

    @Test
    void aBootConnectWhoseServerDiesBeforeTheReadyCheckKeepsTheOutageAndSendsNothing() throws Exception {
        var name = "dies-at-publish-" + System.nanoTime();
        var breaker = "mcp:" + name;
        var subject = "MCP server '" + name + "'";
        var held = seedHeldServer(name);
        Files.createFile(held.release());
        // With no agent the connect writes no grant, and killAtItsGrant's insert listener never fires.
        Tx.run(() -> seedAgent("grantee"));
        // No reconnect within the test: one that worked would end the outage.
        McpConnectionManager.setBackoff(60_000, 60_000);
        var grantKill = killAtItsGrant(held);

        try {
            var sent = alertsNaming(name, () -> {
                IntStream.range(0, 3).forEach(_ -> McpConnectionManager.breaker(name).recordFailure());
                CircuitBreakers.remove(breaker);
                OperatorAlerts.restartForTest();
                assertEquals(subject, outageRecord(breaker), "control: the outage outlived the restart");
                awaitFirstConnect(held.server());
                grantKill.assertTheServerDiedAtItsGrant();
                assertEquals(McpServer.Status.DISCONNECTED, McpConnectionManager.status(name));
                assertEquals(subject, outageRecord(breaker));
                assertTrue(OperatorAlerts.outageAnnounced(breaker));
            });

            assertEquals(List.of(new OperatorAlerts.Sent(
                    "JClaw alert: " + BreakerAlarms.describe(subject, tripped()), true)), sent);
        } finally {
            onInsert.set(null);
            McpConnectionManager.stop(name);
        }
    }

    private record OutageKept(CircuitBreaker.State breaker, boolean announced, @Nullable String record,
                              List<OperatorAlerts.Sent> sent) {}

    @Test
    void aReconnectWhoseServerDiesBeforeTheReadyCheckKeepsTheBreakerOpenAndTheOutageAnnouncedAndSendsNothing()
            throws Exception {
        var name = "reconnect-dies-" + System.nanoTime();
        var breaker = "mcp:" + name;
        var subject = "MCP server '" + name + "'";
        var held = seedHeldServer(name);
        var grantKill = new AtomicReference<GrantKill>();
        var breakerAfter = new AtomicReference<CircuitBreaker.State>();
        var announcedAfter = new AtomicReference<Boolean>();
        var recordAfter = new AtomicReference<@Nullable String>();

        try {
            var sent = alertsNaming(name, () -> {
                connectTripAndKill(held, () -> {
                    // With no agent the reconnect writes no grant, and killAtItsGrant's insert listener never fires.
                    Tx.run(() -> seedAgent("grantee"));
                    grantKill.set(killAtItsGrant(held));
                });
                // No later reconnect within the test: one that worked would end the outage.
                McpConnectionManager.setBackoff(60_000, 60_000);
                Files.createFile(held.release());
                awaitState(name, McpServer.Status.DISCONNECTED, 10);
                grantKill.get().assertTheServerDiedAtItsGrant();
                breakerAfter.set(McpConnectionManager.breaker(name).state());
                announcedAfter.set(OperatorAlerts.outageAnnounced(breaker));
                recordAfter.set(outageRecord(breaker));
            });

            assertEquals(new OutageKept(CircuitBreaker.State.OPEN, true, subject, List.of(new OperatorAlerts.Sent(
                            "JClaw alert: " + BreakerAlarms.describe(subject, tripped()), true))),
                    new OutageKept(breakerAfter.get(), announcedAfter.get(), recordAfter.get(), sent),
                    "a reconnect whose client is not READY at publish ends no outage: only the trip alert went out");
        } finally {
            onInsert.set(null);
            McpConnectionManager.stop(name);
            CircuitBreakers.remove(breaker);
        }
    }

    /** What {@link #killAtItsGrant} saw: the client's state once its server died, or why the kill failed. */
    private record GrantKill(AtomicReference<McpClient.State> seen, AtomicReference<Throwable> failure) {
        void assertTheServerDiedAtItsGrant() {
            if (failure.get() != null) throw new AssertionError("killing the server at its grant failed", failure.get());
            assertEquals(McpClient.State.DISCONNECTED, seen.get(), "control: the server died at its grant");
        }
    }

    /**
     * Has {@link #hookInserts}'s listener kill {@code held}'s newest process at the next grant of its server's tools, the
     * one write between attaching the client and the READY check, and wait until the client sees it die. Nothing is
     * thrown into the connect: a failure is kept for {@link GrantKill#assertTheServerDiedAtItsGrant}.
     */
    @SuppressWarnings("java:S2142") // the listener runs inside the grant's open H2 transaction, which an interrupt kills
    private static GrantKill killAtItsGrant(HeldServer held) {
        var name = held.server().name;
        var grantKill = new GrantKill(new AtomicReference<>(), new AtomicReference<>());
        hookInserts();
        onInsert.set(event -> {
            if (!(event.getEntity() instanceof AgentSkillAllowedTool grant)
                    || !grant.skillName.equals(McpAllowlist.SKILL_PREFIX + name)) return;
            onInsert.set(null);
            try {
                kill(held.started().getLast());
                awaitTrue("the client to see its server die", 5_000,
                        () -> clientState(name) != McpClient.State.READY);
                grantKill.seen().set(clientState(name));
            } catch (Throwable e) {
                grantKill.failure().set(e);
            }
        });
        return grantKill;
    }

    /** What {@link #hookInserts}'s listener runs for each insert, while a test sets it. */
    private static final AtomicReference<@Nullable PostInsertEventListener> onInsert = new AtomicReference<>();
    private static final AtomicReference<@Nullable EventListenerGroup<PostInsertEventListener>> hookedInserts =
            new AtomicReference<>();

    /**
     * Appends, once per session factory, the listener that runs {@link #onInsert}, and never takes it out: a group is put
     * back only by clearing it and appending its listeners again, and an insert made in between runs none of them.
     */
    private static void hookInserts() {
        var inserts = Tx.run(() -> JPA.em().getEntityManagerFactory().unwrap(SessionFactoryImplementor.class))
                .getEventListenerGroups().eventListenerGroup_POST_INSERT;
        if (hookedInserts.getAndSet(inserts) == inserts) return;
        inserts.appendListener(event -> {
            var hook = onInsert.get();
            if (hook != null) hook.onPostInsert(event);
        });
    }

    /** What {@link #hookUpdates}'s listener runs for each update, while a test sets it. */
    private static final AtomicReference<@Nullable PostUpdateEventListener> onUpdate = new AtomicReference<>();
    private static final AtomicReference<@Nullable EventListenerGroup<PostUpdateEventListener>> hookedUpdates =
            new AtomicReference<>();

    /** {@link #hookInserts} for updates. */
    private static void hookUpdates() {
        var updates = Tx.run(() -> JPA.em().getEntityManagerFactory().unwrap(SessionFactoryImplementor.class))
                .getEventListenerGroups().eventListenerGroup_POST_UPDATE;
        if (hookedUpdates.getAndSet(updates) == updates) return;
        updates.appendListener(event -> {
            var hook = onUpdate.get();
            if (hook != null) hook.onPostUpdate(event);
        });
    }

    private static void awaitFirstConnect(McpServer server) {
        try {
            McpConnectionManager.connectAndAwait(server).get(20, TimeUnit.SECONDS);
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
    }

    @Test
    void aBootConnectWhoseOutageRecordCannotBeDeletedStaysConnectedAndLogsWhy() throws Exception {
        var name = "undeletable-" + System.nanoTime();
        var breaker = "mcp:" + name;
        var subject = "MCP server '" + name + "'";
        var server = seedStdioServer(name, FIXTURE_SCRIPT);
        var args = new JsonObject();
        args.addProperty("text", "hi");
        // A connect torn down by the failure retries later than the test looks, so it cannot pass by reconnecting.
        McpConnectionManager.setBackoff(60_000, 60_000);

        try {
            var sent = alertsNaming(name, () -> {
                IntStream.range(0, 3).forEach(_ -> McpConnectionManager.breaker(name).recordFailure());
                CircuitBreakers.remove(breaker);
                OperatorAlerts.restartForTest();
                OperatorAlerts.failRecordWritesForTest(true);
                List<EventLogger.Captured> events;
                try {
                    events = EventLogger.captureMatchingForTest(
                            e -> e.message().startsWith("The outage record of " + breaker + " ")
                                    || e.message().startsWith("MCP server '" + name + "' connected, but"),
                            _ -> awaitFirstConnect(server));
                } finally {
                    OperatorAlerts.failRecordWritesForTest(false);
                }

                assertEquals(List.of("WARN OPERATOR_ALERT The outage record of " + breaker + " was not deleted, so its"
                                + " recovery waits for the next sign that it works: java.lang.IllegalStateException:"
                                + " the record was not deleted (test)"),
                        events.stream().map(e -> e.level() + " " + e.category() + " " + e.message()).toList());
                assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(name));
                assertNull(McpConnectionManager.lastError(name));
                assertEquals(subject, outageRecord(breaker));
                assertEquals("echo:hi", McpConnectionManager.callTool(name, "echo", args).content());
                assertNull(outageRecord(breaker), "the call that worked ended the outage the connect could not");
            });

            assertEquals(List.of(
                    new OperatorAlerts.Sent("JClaw alert: " + BreakerAlarms.describe(subject, tripped()), true),
                    new OperatorAlerts.Sent(OperatorAlerts.restartRecoveryAlert(subject), true)), sent);
        } finally {
            McpConnectionManager.stop(name);
        }
    }

    @Test
    void aBootConnectWhoseRecoveryAlertCannotBeSentStaysConnectedAndLogsWhy() throws Exception {
        var name = "unsendable-" + System.nanoTime();
        var breaker = "mcp:" + name;
        var server = seedStdioServer(name, FIXTURE_SCRIPT);
        // A connect torn down by the failure retries later than the test looks, so it cannot pass by reconnecting.
        McpConnectionManager.setBackoff(60_000, 60_000);

        try {
            alertsNaming(name, () -> {
                IntStream.range(0, 3).forEach(_ -> McpConnectionManager.breaker(name).recordFailure());
                CircuitBreakers.remove(breaker);
                OperatorAlerts.restartForTest();
                PersistenceException unreadable;
                List<EventLogger.Captured> events;
                OperatorAlerts.failDestinationReadsForTest(true);
                try {
                    unreadable = assertThrows(PersistenceException.class,
                            () -> OperatorAlerts.onUnreadableCredentials(1), "control: the destination cannot be read");
                    events = EventLogger.captureMatchingForTest(
                            e -> e.message().startsWith("MCP server '" + name + "' connected, but"),
                            _ -> awaitFirstConnect(server));
                } finally {
                    OperatorAlerts.failDestinationReadsForTest(false);
                }

                assertEquals(List.of("WARN MCP_CONNECT MCP server '" + name + "' connected, but clearing its breaker"
                                + " or ending its outage failed: " + unreadable),
                        events.stream().map(e -> e.level() + " " + e.category() + " " + e.message()).toList());
                assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(name));
                assertNull(McpConnectionManager.lastError(name));
            });
        } finally {
            McpConnectionManager.stop(name);
        }
    }

    @Test
    void aServerEditedDuringItsOutageEndsItSilentlyAndSendsNothingAfterARestart() throws Exception {
        var name = "edited-" + System.nanoTime();
        var breaker = "mcp:" + name;
        var subject = "MCP server '" + name + "'";
        var server = seedStdioServer(name, FIXTURE_SCRIPT);
        McpConnectionManager.connect(server);
        awaitState(name, McpServer.Status.CONNECTED, 10);

        var sent = alertsNaming(name, () -> {
            IntStream.range(0, 3).forEach(_ -> McpConnectionManager.breaker(name).recordFailure());
            McpConnectionManager.connect(server);
            assertNull(outageRecord(breaker), "an edit reconnects the server, which ends its outage");
            awaitState(name, McpServer.Status.CONNECTED, 10);
            McpConnectionManager.shutdown();
            OperatorAlerts.restartForTest();
            McpConnectionManager.connect(server);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            assertFalse(McpConnectionManager.callTool(name, "echo", new JsonObject()).isError());
        });

        assertEquals(List.of(new OperatorAlerts.Sent("JClaw alert: " + BreakerAlarms.describe(subject, tripped()),
                true)), sent);
    }

    // ==================== JF-1203: CONNECTED once the connect is done ====================

    private record BreakerSeen(McpServer.Status status, CircuitBreaker.State breaker) {}

    @Test
    void aReconnectReadsConnectedOnlyOnceItsRowSaysSoAndItsBreakerIsClosed() throws Exception {
        var name = "held-" + System.nanoTime();
        var held = seedHeldServer(name);
        var args = new JsonObject();
        args.addProperty("text", "hi");

        var whileHeld = new AtomicReference<BreakerSeen>();

        try {
            var atConnected = readAsEachConnectLogs(name, 2, () -> McpConnectionManager.breaker(name).state(),
                    () -> whileHeld.set(reconnectWithTheBreakerOpen(held, () -> new BreakerSeen(
                            McpConnectionManager.status(name), McpConnectionManager.breaker(name).state()))));

            assertEquals(new BreakerSeen(McpServer.Status.CONNECTING, CircuitBreaker.State.OPEN), whileHeld.get(),
                    "while the reconnect's CONNECTED write waits on the row");
            assertEquals(CircuitBreaker.State.CLOSED, atConnected.getLast(), "as the reconnect logs it connected");
            assertEquals(McpServer.Status.CONNECTED,
                    Tx.run(() -> ((McpServer) McpServer.findById(held.server().id)).status));
            assertEquals("echo:hi", McpConnectionManager.callTool(name, "echo", args).content());
        } finally {
            McpConnectionManager.stop(name);
        }
    }

    private record OutageSeen(McpServer.Status status, boolean announced, @Nullable String stored) {}

    @Test
    void anOutageOpenBeforeAReconnectHasEndedByTheTimeItReadsConnected() throws Exception {
        var name = "held-outage-" + System.nanoTime();
        var breaker = "mcp:" + name;
        var subject = "MCP server '" + name + "'";
        var held = seedHeldServer(name);
        var whileHeld = new AtomicReference<OutageSeen>();
        var announcedAtConnected = new AtomicReference<List<Boolean>>();

        try {
            var sent = alertsNaming(name, () -> announcedAtConnected.set(readAsEachConnectLogs(name, 2,
                    () -> OperatorAlerts.outageAnnounced(breaker),
                    () -> whileHeld.set(reconnectWithTheBreakerOpen(held, () -> new OutageSeen(
                            McpConnectionManager.status(name), OperatorAlerts.outageAnnounced(breaker),
                            outageRecord(breaker)))))));

            assertEquals(new OutageSeen(McpServer.Status.CONNECTING, true, subject), whileHeld.get(),
                    "while the reconnect's CONNECTED write waits on the row");
            assertFalse(announcedAtConnected.get().getLast(), "as the reconnect logs it connected");
            assertNull(outageRecord(breaker));
            assertEquals(List.of(
                    new OperatorAlerts.Sent("JClaw alert: " + BreakerAlarms.describe(subject, tripped()), true),
                    new OperatorAlerts.Sent("JClaw: " + subject + " reconnected: calls to it are allowed again", true)),
                    sent);
        } finally {
            McpConnectionManager.stop(name);
        }
    }

    @Test
    void aConnectWhoseConnectingWriteAnEditRetiredStartsNoProcess() throws Exception {
        var name = "retired-first-" + System.nanoTime();
        var held = seedHeldServer(name);
        Files.createFile(held.release());
        var notSaved = "Did not save status CONNECTING for MCP server '" + name + "': its connection was replaced or"
                + " stopped after JClaw decided it";
        var connecting = new AtomicReference<@Nullable Thread>();

        try {
            EventLogger.captureMatchingForTest(e -> {
                if (!e.message().equals(notSaved)) return false;
                connecting.set(Thread.currentThread());
                return true;
            }, logged -> {
                Tx.run(() -> {
                    var row = Objects.requireNonNull(McpServerService.findByIdForUpdate(held.server().id));
                    McpConnectionManager.connect(held.server());
                    RaceFixture.awaitASessionWaitingOnThisTransaction();
                    row.enabled = false;
                    McpServerService.syncRuntime(row);
                    return null;
                });
                awaitTrue("the connect's CONNECTING write to be skipped", 10_000, () -> !logged.isEmpty());
            });

            assertTrue(Objects.requireNonNull(connecting.get()).join(Duration.ofSeconds(20)), "the connect ended");
            assertEquals(List.of(), held.started(), "no process started");
        } finally {
            McpConnectionManager.stop(name);
        }
    }

    @Test
    void aConnectAnEditRetiresAfterItsLastWriteClosesItsProcessAndPublishesNothing() throws Exception {
        var name = "retired-last-" + System.nanoTime();
        var held = seedHeldServer(name);
        Files.createFile(held.release());
        hookUpdates();
        // The protocol version is the connect's last write of a new row, and the only one that sets it.
        onUpdate.set(event -> {
            if (!(event.getEntity() instanceof McpServer row) || !name.equals(row.name) || row.protocolVersion == null) {
                return;
            }
            onUpdate.set(null);
            try {
                Thread.ofPlatform().start(() -> McpConnectionManager.stop(name)).join();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });

        try {
            var connected = readAsEachConnectLogs(name, 0, () -> name, () -> {
                McpConnectionManager.connect(held.server());
                awaitStarted(held, 1);
                var pid = held.started().getFirst();
                awaitTrue("the connect to close process " + pid, 20_000,
                        () -> ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isEmpty());
            });

            assertEquals(List.of(), connected, "no connected line");
            assertFalse(toolRegistered(McpServer.toolName(name, "echo")), "no tool published");
            assertEquals(Optional.empty(), CircuitBreakers.find(McpConnectionManager.BREAKER_PREFIX + name),
                    "the connect cleared no breaker");
            assertEquals(McpServer.Status.DISCONNECTED, McpConnectionManager.status(name));
        } finally {
            onUpdate.set(null);
            McpConnectionManager.stop(name);
        }
    }

    @Test
    void aConnectWriteThatGivesUpOnARowHeldPastH2sLockWaitDoesNotEndTheConnect() throws Exception {
        var name = "held-long-" + System.nanoTime();
        var held = seedHeldServer(name);
        // Skips the probe, so the first write after the handshake is status CONNECTED.
        held.server().protocol = McpServer.Protocol.HANDSHAKE;
        var args = new JsonObject();
        args.addProperty("text", "hi");

        try {
            McpConnectionManager.connect(held.server());
            awaitStarted(held, 1);
            answerTheHandshakeWithTheRowHeld(held, () -> {
                // H2 gives the CONNECTED write's lock wait up after 2 s; the row is held until the next write waits.
                var connectedWrite = waitingStatementStart();
                AwaitFixture.await().atMost(Duration.ofSeconds(10)).until(() -> {
                    var waiting = waitingStatementStart();
                    return waiting != null && !waiting.equals(connectedWrite);
                });
                return null;
            });

            awaitState(name, McpServer.Status.CONNECTED, 10);
            assertEquals(McpServer.Status.CONNECTING,
                    Tx.run(() -> ((McpServer) McpServer.findById(held.server().id)).status),
                    "control: the CONNECTED write gave up on the held row");
            assertEquals("echo:hi", McpConnectionManager.callTool(name, "echo", args).content());
        } finally {
            McpConnectionManager.stop(name);
        }
    }

    /** A row the connect's thread cannot see, as one not yet committed, is no edit retiring the connect. */
    @Test
    void aConnectThatFindsNoRowForItsServerStillConnects() throws Exception {
        var name = "no-row-" + System.nanoTime();
        var server = seedStdioServer(name, FIXTURE_SCRIPT);
        Tx.run(() -> {
            McpServer row = McpServer.findById(server.id);
            row.delete();
        });
        assertNull(Tx.run(() -> McpServer.findById(server.id)), "control: the row is gone");
        var args = new JsonObject();
        args.addProperty("text", "hi");

        try {
            McpConnectionManager.connect(server);

            awaitState(name, McpServer.Status.CONNECTED, 10);
            assertEquals("echo:hi", McpConnectionManager.callTool(name, "echo", args).content());
        } finally {
            McpConnectionManager.stop(name);
        }
    }

    /**
     * What {@code read} returns on the connect's own thread as each connect of server {@code name} logs it connected,
     * just after its status flips to CONNECTED, while {@code body} runs and until {@code connects} have logged.
     */
    private static <T> List<T> readAsEachConnectLogs(String name, int connects, Supplier<T> read, ThrowingAction body) {
        var line = "MCP server '" + name + "' connected over ";
        var seen = new CopyOnWriteArrayList<T>();
        EventLogger.captureMatchingForTest(e -> {
            if (!e.message().startsWith(line)) return false;
            seen.add(read.get());
            return true;
        }, logged -> {
            try {
                body.run();
                awaitTrue(connects + " connected line(s)", 10_000, () -> logged.size() >= connects);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        return List.copyOf(seen);
    }

    /**
     * A server whose processes list their pids in {@code pids} and answer initialize only once {@code release} exists,
     * so a test can take the server's row before the connect writes it.
     */
    private record HeldServer(McpServer server, Path pids, Path release) {
        List<Long> started() throws IOException {
            return Files.readAllLines(pids).stream().map(Long::parseLong).toList();
        }
    }

    private HeldServer seedHeldServer(String name) throws IOException {
        var pids = Files.createTempFile("mcp-cm-pids-", ".txt");
        pids.toFile().deleteOnExit();
        var release = pids.resolveSibling(pids.getFileName() + ".released");
        release.toFile().deleteOnExit();
        var holding = FIXTURE_SCRIPT.replace("if (m.method === 'initialize') {",
                "if (m.method === 'initialize' && !fs.existsSync(" + new JsonPrimitive(release.toString())
                        + ")) {\n                setTimeout(() => rl.emit('line', line), 20);\n"
                        + "              } else if (m.method === 'initialize') {");
        assertNotEquals(FIXTURE_SCRIPT, holding, "the fixture's initialize branch, which the hold goes in front of");
        var script = "const fs = require('fs');\n"
                + "fs.appendFileSync(" + new JsonPrimitive(pids.toString()) + ", process.pid + '\\n');\n" + holding;
        return new HeldServer(seedStdioServer(name, script), pids, release);
    }

    /**
     * Connects {@code held}, opens its breaker with three failures and kills its process, so the watchdog reconnects it
     * with the breaker still open, and returns, once the reconnect reads CONNECTED, what {@code whileHeld} saw while the
     * reconnect's CONNECTED write waited on the row.
     */
    private <T> T reconnectWithTheBreakerOpen(HeldServer held, Callable<T> whileHeld) throws Exception {
        connectTripAndKill(held, () -> { });
        var seen = answerTheHandshakeWithTheRowHeld(held, whileHeld);
        awaitState(held.server().name, McpServer.Status.CONNECTED, 10);
        return seen;
    }

    /**
     * Connects {@code held}, runs {@code afterConnect}, opens the breaker with three failures and kills the process, and
     * returns once the watchdog's reconnect has started process 2, whose handshake waits for {@code held}'s release.
     */
    private void connectTripAndKill(HeldServer held, ThrowingAction afterConnect) throws Exception {
        var name = held.server().name;
        Files.createFile(held.release());
        McpConnectionManager.connect(held.server());
        awaitState(name, McpServer.Status.CONNECTED, 10);
        Files.delete(held.release());
        afterConnect.run();
        IntStream.range(0, 3).forEach(_ -> McpConnectionManager.breaker(name).recordFailure());
        kill(held.started().getFirst());
        awaitStarted(held, 2);
    }

    /**
     * Locks {@code held}'s row, as an operator's update holds it, and lets its handshake be answered; once the connect's
     * next write of the row waits on the lock, returns what {@code whileHeld} sees, and the write goes on. H2 gives that
     * write up after 2 s, so {@code whileHeld} returns well within that.
     */
    private static <T> T answerTheHandshakeWithTheRowHeld(HeldServer held, Callable<T> whileHeld) {
        return Tx.run(() -> {
            Objects.requireNonNull(McpServerService.findByIdForUpdate(held.server().id));
            Files.createFile(held.release());
            RaceFixture.awaitASessionWaitingOnThisTransaction();
            return whileHeld.call();
        });
    }

    /** When the statement of the session waiting on a row this transaction holds started, or null if none waits. */
    private static @Nullable Object waitingStatementStart() {
        // Over the connection itself, as RaceFixture reads the waiting sessions: a query would flush first.
        return JPA.em().unwrap(Session.class).doReturningWork(connection -> {
            try (var waiting = connection.prepareStatement("SELECT EXECUTING_STATEMENT_START"
                    + " FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID = SESSION_ID()");
                 var result = waiting.executeQuery()) {
                return result.next() ? result.getObject(1) : null;
            }
        });
    }

    private static void awaitStarted(HeldServer held, int processes) {
        awaitTrue(processes + " process(es) to start", 10_000, () -> {
            try {
                return held.started().size() >= processes;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    /** Kills process {@code pid}, which must be this JVM's own child, as a fixture server's process is. */
    private static void kill(long pid) {
        ProcessHandle.current().descendants().filter(p -> p.pid() == pid).findFirst()
                .orElseThrow(() -> new IllegalStateException(pid + " is not this JVM's child"))
                .destroyForcibly();
    }

    /** The state of the client server {@code name}'s connection holds; no public read shows it before CONNECTED. */
    private static McpClient.State clientState(String name) {
        try {
            var connections = McpConnectionManager.class.getDeclaredField("connections");
            connections.setAccessible(true);
            var entry = Objects.requireNonNull(((Map<?, ?>) connections.get(null)).get(name));
            var client = entry.getClass().getDeclaredField("client");
            client.setAccessible(true);
            return ((McpClient) Objects.requireNonNull(client.get(entry))).state();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** The alerts naming {@code marker} that {@code body} sends with a destination no conversation has. */
    private static List<OperatorAlerts.Sent> alertsNaming(String marker, ThrowingAction body) {
        ConfigService.set(OperatorAlerts.KEY, "web:" + Long.MAX_VALUE);
        try {
            return OperatorAlerts.captureSentForTest(() -> {
                try {
                    body.run();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }).stream().filter(s -> s.text().contains(marker)).toList();
        } finally {
            ConfigService.delete(OperatorAlerts.KEY);
            OperatorAlerts.restartForTest();
        }
    }

    private static @Nullable String outageRecord(String breaker) {
        var entry = ConfigService.entry(OperatorAlerts.BREAKER_KEY_PREFIX + breaker);
        return entry == null ? null : entry.value();
    }

    private interface ThrowingAction {
        void run() throws Exception;
    }

    /** The transition three failures in a row make, as the alert describes it. */
    private static CircuitBreaker.Transition tripped() {
        return new CircuitBreaker.Transition(CircuitBreaker.State.CLOSED, CircuitBreaker.State.OPEN,
                CircuitBreaker.Reason.CONSECUTIVE_FAILURES, new CircuitBreaker.Stats(CircuitBreaker.State.OPEN, 3, 3, 0,
                CircuitBreaker.Reason.CONSECUTIVE_FAILURES));
    }

    // ==================== happy path ====================

    @Test
    void connectsAndRegistersToolsWithRegistry() throws Exception {
        var server = seedStdioServer("fixture", FIXTURE_SCRIPT);
        McpConnectionManager.connect(server);

        awaitState("fixture", McpServer.Status.CONNECTED, 10);
        assertTrue(ToolRegistry.listTools().stream()
                .anyMatch(t -> t.name().equals("mcp_fixture_echo")),
                "MCP-discovered tool should appear in the registry as mcp_fixture_echo");
    }

    @Test
    void callToolDispatchesThroughAdapter() throws Exception {
        var server = seedStdioServer("fixture", FIXTURE_SCRIPT);
        McpConnectionManager.connect(server);
        awaitState("fixture", McpServer.Status.CONNECTED, 10);

        var args = new JsonObject();
        args.addProperty("text", "hi");
        var result = McpConnectionManager.callTool("fixture", "echo", args);
        assertEquals("echo:hi", result.content());
        assertFalse(result.isError());
    }

    @Test
    void connectEmitsMcpConnectEventLog() throws Exception {
        var server = seedStdioServer("fixture", FIXTURE_SCRIPT);

        // Polled, not read once: the connect path flips status to CONNECTED and only
        // then writes the event, so awaitState returning does not mean the event is
        // queued, and a single read races that window. The guarantee the flip does
        // carry is the row, tools + allowlist and the breaker, not this.
        var connectEvents = captureServerEvents("MCP_CONNECT", "fixture", 10, () -> {
            McpConnectionManager.connect(server);
            awaitState("fixture", McpServer.Status.CONNECTED, 10);
        });
        // The version and tool count are what the fixture's initialize and tools/list answer.
        assertEquals(List.of("MCP server 'fixture' connected over 2025-06-18 (1 tools)"),
                connectEvents.stream().map(EventLogger.Captured::message).toList());
    }

    // ==================== unhappy paths ====================

    @Test
    void anUnreachableHttpServerReportsWhyItsConnectFailed() {
        // No retry inside the test, so one attempt is logged.
        McpConnectionManager.setBackoff(60_000, 60_000);
        // Point at a port that is almost certainly not listening.
        var cfg = new JsonObject();
        cfg.addProperty("url", "http://127.0.0.1:1/mcp");
        var server = seedServer("dead-http", McpServer.Transport.HTTP, cfg.toString());

        var attemptLogs = captureServerEvents("MCP_CONNECT", "dead-http", 5, () -> {
            McpConnectionManager.connect(server);
            awaitState("dead-http", McpServer.Status.ERROR, 5);
        });
        assertEquals("Failed to connect to /127.0.0.1:1", McpConnectionManager.lastError("dead-http"));
        assertEquals(List.of("MCP server 'dead-http' connect attempt 1 failed: Failed to connect to /127.0.0.1:1"),
                attemptLogs.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void stopUnpublishesTheServersTools() throws Exception {
        var server = seedStdioServer("fixture", FIXTURE_SCRIPT);
        McpConnectionManager.connect(server);
        awaitState("fixture", McpServer.Status.CONNECTED, 10);
        assertTrue(toolRegistered("mcp_fixture_echo"));

        McpConnectionManager.stop("fixture");
        // After stop, the registry must no longer carry our adapter and the
        // manager must have no entry for this name.
        assertFalse(toolRegistered("mcp_fixture_echo"),
                "stop() must unregister the server's tools");
        assertEquals(McpServer.Status.DISCONNECTED, McpConnectionManager.status("fixture"));
    }

    @Test
    void toolListNeverOutlivesConnectedStatus() throws Exception {
        // The watchdog teardown leaves entry.client attached while dropping the entry
        // out of CONNECTED, so a null-check-only read serves the dead client's list.
        McpConnectionManager.setBackoff(400, 800);  // widen the window setUp shrinks
        var server = seedStdioServer("flaps", DIES_AFTER_HANDSHAKE_SCRIPT);
        McpConnectionManager.connect(server);
        awaitState("flaps", McpServer.Status.CONNECTED, 10);
        assertFalse(McpConnectionManager.tools("flaps").isEmpty(),
                "a CONNECTED server must advertise its tools");

        // Sample every 10 ms for 3 s, across several death/reconnect cycles. Asserts
        // no timing of its own — only that the two reads never disagree, whenever we look.
        var sawNotConnected = new AtomicBoolean();
        var disagreeing = new AtomicInteger();
        AwaitFixture.await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(10))
                .failFast("tools() must report nothing while the entry is not CONNECTED",
                        () -> sustainedDisagreement(sawNotConnected, disagreeing))
                .until(() -> true);
        // Known-zero guard: without a single non-CONNECTED sample the window above
        // asserted nothing, and a vacuous pass would read as coverage.
        assertTrue(sawNotConnected.get(), "fixture should have died at least once");
    }

    @Test
    void disconnectDetectionIsEventDrivenNotPolled() throws Exception {
        // JCLAW-752: the watchdog used to be a VT per server parked in
        // Thread.sleep(250) polling client.state(), so detection landed a uniform
        // 0-250 ms after the server died — under 60 ms roughly one death in four.
        // The transport-error callback lands in single-digit ms every time, so a
        // 6-of-8 quorum discriminates the two sharply while still absorbing a
        // couple of scheduling hiccups on a loaded box.
        var server = seedStdioServer("dies", DIES_ON_TOOL_CALL_SCRIPT);
        McpConnectionManager.connect(server);

        var prompt = 0;
        var latencies = new ArrayList<Long>();
        for (var cycle = 0; cycle < 8; cycle++) {
            awaitState("dies", McpServer.Status.CONNECTED, 10);
            var killedAt = System.nanoTime();
            // The fixture exits without answering, so the in-flight call fails as
            // the transport dies — that failure is our zero point.
            assertThrows(Exception.class,
                    () -> McpConnectionManager.callTool("dies", "die", new JsonObject()));
            var c = cycle;
            AwaitFixture.await().pollInterval(Duration.ofMillis(1)).atMost(Duration.ofSeconds(3))
                    .untilAsserted(() -> assertNotEquals(McpServer.Status.CONNECTED, McpConnectionManager.status("dies"),
                            "cycle " + c + ": the manager never noticed the dead server"));
            var millis = (System.nanoTime() - killedAt) / 1_000_000L;
            latencies.add(millis);
            if (millis < 60) prompt++;
        }

        assertTrue(prompt >= 6,
                "disconnect must land on the transport-error callback, not a poll tick; "
                        + "only " + prompt + "/8 deaths were noticed within 60 ms " + latencies);
    }

    /**
     * The server answers the last tools/list of a reconnect and cuts the connection, and the loss is handled before
     * connect() ends. The attempt runs on this thread, where the clock it reads last can wait for that.
     */
    @Test
    void aConnectionLostAsItsHandshakeEndsIsReconnectedOnceAndNeverReadsConnected() throws Exception {
        var seen = new CopyOnWriteArrayList<Arrival>();
        try (var http = modernHttp(false, seen, (id, n) -> n == 2 ? cutAfterToolsListing(id)
                : toolsListing(id, null, "echo"), (_, _) -> new MockResponse.Builder().code(500).build())) {
            var name = "cut-" + UUID.randomUUID().toString().substring(0, 8);
            var cfg = new JsonObject();
            cfg.addProperty("url", http.url("/mcp").toString());
            // Its connected line is logged by the time this returns, so the capture below does not catch it.
            McpConnectionManager.connectAndAwait(seedServer(name, McpServer.Transport.HTTP, cfg.toString()))
                    .get(10, TimeUnit.SECONDS);
            assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(name));

            var statusAfterTheCut = new AtomicReference<McpServer.Status>();
            var events = EventLogger.captureMatchingForTest(
                    e -> e.category().startsWith("MCP_") && e.message().contains("MCP server '" + name + "'"),
                    _ -> {
                        // Long enough to read the failed attempt's status before the next one starts.
                        McpConnectionManager.setBackoff(1_000, 1_000);
                        AppClock.runWith(clockThatWaitsForCallsTo(http.getPort()), () -> attemptConnectHere(name));
                        statusAfterTheCut.set(McpConnectionManager.status(name));
                        awaitTrue("the reconnect", 10_000, () -> count(seen, "server/discover") == 3
                                && McpConnectionManager.status(name) == McpServer.Status.CONNECTED);
                        nothingMoreWithin(Duration.ofMillis(1_500),
                                () -> assertEquals(3, count(seen, "server/discover"), "one reconnect"));
                    });

            assertEquals(McpServer.Status.ERROR, statusAfterTheCut.get());
            assertEquals(List.of("MCP server '" + name + "' disconnected: connection lost during the handshake:"
                            + " unexpected end of stream", "MCP server '" + name + "' connected over 2026-07-28 (1 tools)"),
                    events.stream().map(EventLogger.Captured::message).toList());
            assertFalse(McpConnectionManager.callTool(name, "echo", new JsonObject()).isError());
        }
    }

    /** A whole tools/list answer on a stream that then ends short of its declared length. */
    private static MockResponse cutAfterToolsListing(Object id) {
        return sse(sseEvent("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"tools\":[{\"name\":\"echo\","
                + "\"inputSchema\":{\"type\":\"object\"}}]}}"))
                .setHeader("Content-Length", "100000")
                .onResponseEnd(new SocketEffect.CloseSocket())
                .build();
    }

    /** Reads the system clock once every HTTP call to {@code port}, its callbacks included, has ended. */
    private static Clock clockThatWaitsForCallsTo(int port) {
        return new Clock() {
            @Override
            public Instant instant() {
                AwaitFixture.await().until(() -> HttpFactories.llmStreamingGuarded().dispatcher().runningCalls().stream()
                        .noneMatch(call -> call.request().url().port() == port));
                return Clock.systemUTC().instant();
            }

            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }
        };
    }

    /** Runs the connect attempt a backoff timer starts for server {@code name}, on this thread. */
    private static void attemptConnectHere(String name) {
        try {
            var connections = McpConnectionManager.class.getDeclaredField("connections");
            connections.setAccessible(true);
            var entry = Objects.requireNonNull(((Map<?, ?>) connections.get(null)).get(name));
            var server = entry.getClass().getDeclaredField("server");
            server.setAccessible(true);
            var doConnect = McpConnectionManager.class.getDeclaredMethod("doConnect", entry.getClass(), McpServer.class,
                    int.class);
            doConnect.setAccessible(true);
            doConnect.invoke(null, entry, server.get(entry), 1);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    // ==================== JCLAW-1442: a lost HTTP session reconnects ====================

    @Test
    void aNotFoundOnASessionBearingCallReconnectsWithoutTheOldSessionId() throws Exception {
        assertSessionLossReconnectsFresh(404);
    }

    @Test
    void aBadRequestOnASessionBearingCallReconnectsWithoutTheOldSessionId() throws Exception {
        assertSessionLossReconnectsFresh(400);
    }

    /** Hands out {@code sess-1}, answers its first tool call with {@code status}, then
     *  hands the next initialize {@code sess-2}; records each initialize's session header. */
    private void assertSessionLossReconnectsFresh(int status) throws Exception {
        var name = "http-sess-" + status + "-" + UUID.randomUUID().toString().substring(0, 8);
        var initSessions = new CopyOnWriteArrayList<Optional<String>>();
        try (var http = new MockWebServer()) {
            http.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    var msg = JsonRpc.decode(request.getBody().utf8());
                    if (!(msg instanceof JsonRpc.Request r)) return new MockResponse.Builder().code(202).build();
                    var sent = Optional.ofNullable(request.getHeaders().get("Mcp-Session-Id"));
                    return switch (r.method()) {
                        case "initialize" -> {
                            initSessions.add(sent);
                            yield rpc(200, r.id(), "{}")
                                    .addHeader("Mcp-Session-Id", "sess-" + initSessions.size()).build();
                        }
                        case "tools/list" -> rpc(200, r.id(), "{\"tools\":[]}").build();
                        default -> sent.equals(Optional.of("sess-1"))
                                ? rpc(status, r.id(), null).build()
                                : rpc(200, r.id(), "{\"content\":[]}").build();
                    };
                }
            });
            http.start();
            var cfg = new JsonObject();
            cfg.addProperty("url", http.url("/mcp").toString());
            McpConnectionManager.connect(seedServer(name, McpServer.Transport.HTTP, cfg.toString()));
            awaitState(name, McpServer.Status.CONNECTED, 10);

            assertThrows(Exception.class, () -> McpConnectionManager.callTool(name, "t", new JsonObject()));

            AwaitFixture.await().atMost(Duration.ofSeconds(10)).until(() -> initSessions.size() >= 2
                    && McpConnectionManager.status(name) == McpServer.Status.CONNECTED);
            assertEquals(2, initSessions.size(), "the session loss must reconnect: " + initSessions);
            assertEquals(Optional.empty(), initSessions.getFirst());
            assertEquals(Optional.empty(), initSessions.get(1), "the reconnect must not resend the old session id");
            awaitState(name, McpServer.Status.CONNECTED, 10);
            assertFalse(McpConnectionManager.callTool(name, "t", new JsonObject()).isError());
        } finally {
            McpConnectionManager.stop(name);
            CircuitBreakers.remove("mcp:" + name);
        }
    }

    private static MockResponse.Builder rpc(int code, Object id, @Nullable String result) {
        var body = result != null
                ? "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}"
                : "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":-32001,\"message\":\"gone\"}}";
        return new MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body);
    }

    /** Status and tools are two reads, so one disagreeing sample can be an
     *  artifact of a legitimate transition landing between them. Require it to
     *  persist for 3 samples in a row — under the bug it lasts the whole reconnect, not 30 ms. */
    private static boolean sustainedDisagreement(AtomicBoolean sawNotConnected, AtomicInteger disagreeing) {
        if (McpConnectionManager.status("flaps") == McpServer.Status.CONNECTED) {
            disagreeing.set(0);
            return false;
        }
        sawNotConnected.set(true);
        if (McpConnectionManager.tools("flaps").isEmpty()) {
            disagreeing.set(0);
            return false;
        }
        return disagreeing.incrementAndGet() >= 3;
    }

    // ==================== JCLAW-32: allowlist + MCP_TOOL_UNREGISTER ====================

    @Test
    void connectWritesAllowlistRowsForExistingAgents() throws Exception {
        var agentId = Tx.run(() -> seedAgent("alpha").id);
        var server = seedStdioServer("fixture", FIXTURE_SCRIPT);

        McpConnectionManager.connect(server);
        awaitState("fixture", McpServer.Status.CONNECTED, 10);

        Tx.run(() -> {
            var agent = (Agent) Agent.findById(agentId);
            assertTrue(McpAllowlist.isAllowed(agent, "fixture", "echo"),
                    "alpha must be granted the fixture's 'echo' tool after connect");
            var rows = AgentSkillAllowedTool.find(
                    "skillName = ?1", "mcp:fixture").<AgentSkillAllowedTool>fetch();
            assertEquals(1, rows.size(), "exactly one row: 1 agent x 1 tool");
        });
    }

    @Test
    void stopClearsAllowlistAndEmitsMcpToolUnregisterEvent() throws Exception {
        Tx.run(() -> { seedAgent("alpha"); return null; });
        var server = seedStdioServer("fixture", FIXTURE_SCRIPT);
        McpConnectionManager.connect(server);
        awaitState("fixture", McpServer.Status.CONNECTED, 10);

        // Sanity: rows exist before stop.
        Tx.run(() -> assertEquals(1L, AgentSkillAllowedTool.count(
                "skillName = ?1", "mcp:fixture")));

        McpConnectionManager.stop("fixture");

        Tx.run(() -> {
            assertEquals(0L, AgentSkillAllowedTool.count(
                    "skillName = ?1", "mcp:fixture"),
                    "allowlist rows must be cleared on stop");
            // stop() saves this audit row directly, bypassing EventLogger, so only the table holds it.
            var unregEvents = EventLog.find(
                    "category = ?1 AND message LIKE ?2 ORDER BY timestamp DESC", "MCP_TOOL_UNREGISTER", "%'fixture'")
                    .<EventLog>fetch();
            assertFalse(unregEvents.isEmpty(),
                    "MCP_TOOL_UNREGISTER event must be persisted on stop");
            assertEquals("Removed 1 MCP allowlist row(s) for server 'fixture'", unregEvents.getFirst().message);
        });
    }

    // ==================== JCLAW-32: agent-creation backfill ====================

    @Test
    void agentCreatedAfterConnectGetsBackfilledGrants() throws Exception {
        // 1. Connect with NO agents in the DB.
        var server = seedStdioServer("fixture", FIXTURE_SCRIPT);
        McpConnectionManager.connect(server);
        awaitState("fixture", McpServer.Status.CONNECTED, 10);

        Tx.run(() -> assertEquals(0L, AgentSkillAllowedTool.count(
                "skillName = ?1", "mcp:fixture"),
                "with zero agents at connect time, no rows are written"));

        // 2. Now create a new agent the canonical way (AgentService.create).
        var agentId = Tx.run(() -> AgentService.create(
                "fresh", "openrouter", "gpt-4.1").id);

        // 3. Backfill should have written one row for this agent.
        Tx.run(() -> {
            var agent = (Agent) Agent.findById(agentId);
            assertTrue(McpAllowlist.isAllowed(agent, "fixture", "echo"),
                    "newly-created agent must be backfilled with MCP grants");
            assertEquals(1L, AgentSkillAllowedTool.count(
                    "agent.id = ?1 AND skillName = ?2", agentId, "mcp:fixture"));
        });
    }

    // ==================== JCLAW-32: gated invocation + MCP_TOOL_INVOKE ====================

    @Test
    void invokeViaToolRegistrySucceedsWhenAgentIsAllowed() throws Exception {
        var agentId = Tx.run(() -> seedAgent("alpha").id);
        var server = seedStdioServer("fixture", FIXTURE_SCRIPT);
        McpConnectionManager.connect(server);
        awaitState("fixture", McpServer.Status.CONNECTED, 10);

        var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
        var result = ToolRegistry.execute(
                "mcp_fixture_echo", "{\"text\":\"world\"}", agent);
        assertEquals("echo:world", result);

        Tx.run(() -> {
            // McpToolAdapter saves this audit row directly, bypassing EventLogger, so only the table holds it.
            var events = EventLog.find(
                    "category = ?1 AND level = ?2 AND agentId = ?3", "MCP_TOOL_INVOKE", "INFO",
                    String.valueOf(agentId))
                    .<EventLog>fetch();
            assertFalse(events.isEmpty(),
                    "successful invoke must log an MCP_TOOL_INVOKE row at INFO");
            var ev = events.getLast();
            assertEquals("fixture/echo by 'alpha' [allowed]", ev.message);
            assertTrue(ev.details.contains("world"), "details must carry args JSON");
        });
    }

    @Test
    void invokeViaToolRegistryDeniesWhenAllowlistRowMissing() throws Exception {
        // Seed agent BEFORE connect so connect's broadcast grants it,
        // then DELETE the row to simulate an admin-denied scenario.
        var agentId = Tx.run(() -> seedAgent("alpha").id);
        var server = seedStdioServer("fixture", FIXTURE_SCRIPT);
        McpConnectionManager.connect(server);
        awaitState("fixture", McpServer.Status.CONNECTED, 10);

        // Strip the broadcast grant for THIS agent (mimics what JCLAW-33
        // admin UI would do for per-agent revocation).
        Tx.run(() -> {
            AgentSkillAllowedTool.delete(
                    "agent.id = ?1 AND skillName = ?2", agentId, "mcp:fixture");
            return null;
        });

        var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
        var result = ToolRegistry.execute(
                "mcp_fixture_echo", "{\"text\":\"world\"}", agent);
        // The model reads which grant to ask for, so the server, tool and agent must each be the right one.
        assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.mcpNotAllowed("fixture", "echo", "alpha")), result);

        Tx.run(() -> {
            // McpToolAdapter saves this audit row directly, bypassing EventLogger, so only the table holds it.
            var denied = EventLog.find(
                    "category = ?1 AND level = ?2 AND agentId = ?3", "MCP_TOOL_INVOKE", "WARN",
                    String.valueOf(agentId))
                    .<EventLog>fetch().stream().map(e -> e.message).toList();
            assertEquals(List.of("fixture/echo by 'alpha' [denied]"), denied);
        });
    }

    @Test
    void shutdownTearsDownAllConnections() throws Exception {
        var s1 = seedStdioServer("fix1", FIXTURE_SCRIPT);
        var s2 = seedStdioServer("fix2", FIXTURE_SCRIPT);
        McpConnectionManager.connect(s1);
        McpConnectionManager.connect(s2);
        awaitState("fix1", McpServer.Status.CONNECTED, 10);
        awaitState("fix2", McpServer.Status.CONNECTED, 10);
        assertEquals(2, McpConnectionManager.connectionCount());

        McpConnectionManager.shutdown();
        assertEquals(0, McpConnectionManager.connectionCount(),
                "shutdown() must remove every entry");
        assertFalse(toolRegistered("mcp_fix1_echo"));
        assertFalse(toolRegistered("mcp_fix2_echo"));
    }

    // ==================== JCLAW-388: per-server approval flag → isDangerous ====================

    @Test
    void approvalFlaggedServerMakesHandleAndAdapterDangerous() throws Exception {
        // Seed a server opted into the approval gate, connect it, and confirm
        // the wire-format name the LLM emits (the server-level handle
        // mcp_<server>) resolves dangerous=true via ToolRegistry.isDangerous —
        // which is exactly what DangerousActionGate reads. The per-action
        // adapter (mcp_<server>_<tool>) must gate identically as defense-in-depth.
        var server = seedStdioServer("flagged", FIXTURE_SCRIPT, true);
        McpConnectionManager.connect(server);
        awaitState("flagged", McpServer.Status.CONNECTED, 10);

        assertTrue(McpConnectionManager.requiresApproval("flagged"),
                "manager must report the captured approval flag for the live entry");
        assertTrue(ToolRegistry.isDangerous("mcp_flagged"),
                "server-level handle of an approval-flagged server must be dangerous "
                        + "(this is the name the LLM emits, so the gate fires)");
        assertTrue(ToolRegistry.isDangerous("mcp_flagged_echo"),
                "per-action adapter of an approval-flagged server must be dangerous too");
        // DangerousActionGate.guard asks this, with the call's own arguments, before the tool runs.
        assertTrue(ToolRegistry.isDangerous("mcp_flagged", "{\"read\":\"fixture://doc\"}"),
                "a read is gated like any call to a whole approval-flagged server");
    }

    @Test
    void unflaggedServerLeavesHandleAndAdapterNonDangerous() throws Exception {
        // Default requiresApproval=false ⇒ behavior unchanged from before the
        // flag existed: the MCP handle and adapters bypass the gate entirely.
        var server = seedStdioServer("plain", FIXTURE_SCRIPT, false);
        McpConnectionManager.connect(server);
        awaitState("plain", McpServer.Status.CONNECTED, 10);

        assertFalse(McpConnectionManager.requiresApproval("plain"),
                "default-off server must not require approval");
        assertFalse(ToolRegistry.isDangerous("mcp_plain"),
                "unflagged server's handle must stay non-dangerous (no prompt)");
        assertFalse(ToolRegistry.isDangerous("mcp_plain_echo"),
                "unflagged server's adapter must stay non-dangerous (no prompt)");
        assertFalse(ToolRegistry.isDangerous("mcp_plain", "{\"read\":\"fixture://doc\"}"));
    }

    @Test
    void requiresApprovalIsFalseForUnknownServer() {
        // No live entry ⇒ false. A disconnected server has no tools to gate,
        // and the dispatch-path lookup must never NPE on a missing entry.
        assertFalse(McpConnectionManager.requiresApproval("never-connected"),
                "a server with no in-memory entry must resolve to no-approval");
    }

    // ==================== JCLAW-288: synchronous first-attempt connect ====================

    /** Variant of {@link #FIXTURE_SCRIPT} that sleeps {@code DELAY_MS} ms
     *  before responding to {@code initialize}. Stands in for a cold-cache
     *  uvx/npx subprocess whose package install is still running when the
     *  client sends initialize. */
    private static final String SLOW_HANDSHAKE_FIXTURE = """
            const readline = require('readline');
            const DELAY_MS = parseInt(process.env.SLOW_HANDSHAKE_MS || '0', 10);
            const rl = readline.createInterface({ input: process.stdin, terminal: false });
            rl.on('line', (line) => {
              if (!line.trim()) return;
              let m;
              try { m = JSON.parse(line); } catch (e) { return; }
              if (m.method === 'initialize') {
                setTimeout(() => send({ jsonrpc: '2.0', id: m.id,
                  result: { protocolVersion: '2025-06-18', capabilities: { tools: {} },
                            serverInfo: { name: 'slow', version: '0.0.1' } } }), DELAY_MS);
              } else if (m.method === 'tools/list') {
                send({ jsonrpc: '2.0', id: m.id, result: { tools: [] } });
              } else if (m.id !== undefined) {
                send({ jsonrpc: '2.0', id: m.id, error: { code: -32601, message: 'Method not found' } });
              }
            });
            function send(obj) { process.stdout.write(JSON.stringify(obj) + '\\n'); }
            """;

    /** Subprocess that exits with code 0 immediately after spawn, without
     *  writing anything to stdout. Triggers the "stdio EOF" failure mode
     *  observed for cold-cache uvx subprocesses whose package install
     *  failed before initialize could be answered. */
    private static final String EXIT_IMMEDIATELY_FIXTURE = """
            process.exit(0);
            """;

    @Test
    void connectAndAwaitCompletesOnSuccessfulHandshake() throws Exception {
        var server = seedStdioServer("await-ok", FIXTURE_SCRIPT);
        var future = McpConnectionManager.connectAndAwait(server);
        // Should complete in well under 5 s on a warm Node fixture.
        future.get(5, TimeUnit.SECONDS);
        assertEquals(McpServer.Status.CONNECTED,
                McpConnectionManager.status("await-ok"),
                "future must complete only after first attempt resolves to CONNECTED");
    }

    @Test
    void theFirstConnectAttemptsHandshakeTimesOutAtTheFirstAttemptTimeout() throws Exception {
        // A 1.5 s handshake fails only under this 0.5 s knob: the steady-state 30 s timeout would let it connect.
        McpConnectionManager.setFirstAttemptRequestTimeout(Duration.ofMillis(500));
        // No retry inside the test: the second attempt runs under the steady-state timeout.
        McpConnectionManager.setBackoff(60_000, 60_000);
        var name = "slow-first-" + UUID.randomUUID().toString().substring(0, 8);
        var path = writeFixture("slow-handshake", SLOW_HANDSHAKE_FIXTURE);
        var cfg = new JsonObject();
        cfg.addProperty("command", "node");
        var args = new JsonArray();
        args.add(path.toString());
        cfg.add("args", args);
        var env = new JsonObject();
        env.addProperty("SLOW_HANDSHAKE_MS", "1500");
        cfg.add("env", env);
        var server = seedServer(name, McpServer.Transport.STDIO, cfg.toString());

        McpConnectionManager.connectAndAwait(server).get(10, TimeUnit.SECONDS);

        assertEquals(McpServer.Status.ERROR, McpConnectionManager.status(name));
        assertEquals("Request initialize timed out after PT0.5S", McpConnectionManager.lastError(name));
    }

    @Test
    void connectAndAwaitCompletesOnSubprocessExitedBeforeInitialize() throws Exception {
        var server = seedStdioServer("await-eof", EXIT_IMMEDIATELY_FIXTURE);
        var future = McpConnectionManager.connectAndAwait(server);
        // Subprocess exit should surface within a second or so; the future
        // completes (successfully — it's a signal, not a status) and the
        // entry's live state reports ERROR with the stdio EOF message that
        // matches what production logs.
        future.get(5, TimeUnit.SECONDS);
        assertEquals(McpServer.Status.ERROR,
                McpConnectionManager.status("await-eof"),
                "subprocess exit must surface as ERROR");
        assertEquals("stdio EOF (exit 0)", McpConnectionManager.lastError("await-eof"));
    }

    @Test
    void aServerThatExitsBeforeAnsweringRecordsTheEndOfItsStderr() {
        // No retry inside the test, so the row keeps the first attempt's error.
        McpConnectionManager.setBackoff(60_000, 60_000);
        var cfg = new JsonObject();
        cfg.addProperty("command", "/bin/sh");
        var args = new JsonArray();
        args.add("-c");
        args.add("echo 'getaddrinfo ENOTFOUND mcp.example.invalid' >&2; exit 1");
        cfg.add("args", args);
        var server = seedServer("stderr-tail", McpServer.Transport.STDIO, cfg.toString());
        var expected = "stdio EOF (exit 1)\ngetaddrinfo ENOTFOUND mcp.example.invalid";

        var events = EventLogger.captureMatchingForTest(
                e -> e.category().equals("MCP_CONNECT") && e.message().contains("'stderr-tail' connect attempt"),
                live -> {
                    try {
                        McpConnectionManager.connectAndAwait(server).get(10, TimeUnit.SECONDS);
                        AwaitFixture.await().atMost(Duration.ofSeconds(5)).until(() -> !live.isEmpty());
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });

        assertEquals(List.of("MCP server 'stderr-tail' connect attempt 1 failed: stdio EOF (exit 1)"
                        + "\\ngetaddrinfo ENOTFOUND mcp.example.invalid"),
                events.stream().map(EventLogger.Captured::message).toList());
        assertEquals(expected, McpConnectionManager.lastError("stderr-tail"));
        assertEquals(expected, Tx.run(() -> ((McpServer) McpServer.findById(server.id)).lastError));
    }

    @Test
    void stopCancelsPendingFirstAttemptFuture() throws Exception {
        // Slow fixture that won't respond within our shrunken window —
        // we just need the future to be pending when stop() runs.
        McpConnectionManager.setFirstAttemptRequestTimeout(Duration.ofSeconds(30));
        var path = writeFixture("slow-cancel", SLOW_HANDSHAKE_FIXTURE);
        var cfg = new JsonObject();
        cfg.addProperty("command", "node");
        var args = new JsonArray();
        args.add(path.toString());
        cfg.add("args", args);
        var env = new JsonObject();
        env.addProperty("SLOW_HANDSHAKE_MS", "20000");
        cfg.add("env", env);
        var server = seedServer("await-cancel", McpServer.Transport.STDIO, cfg.toString());

        var future = McpConnectionManager.connectAndAwait(server);
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).until(() -> ProcessHandle.current().descendants()
                .anyMatch(p -> p.info().commandLine().orElse("").contains(path.toString())));
        McpConnectionManager.stop("await-cancel");
        assertThrows(CancellationException.class, () -> future.get(2, TimeUnit.SECONDS),
                "future must complete with cancellation, not normally");
    }

    @Test
    void plainConnectStaysFireAndForget() throws Exception {
        // The server answers its handshake only once the test, after connect() returns, lets it. A connect() that
        // waited for the first attempt would return only once that attempt timed out, and log the failure.
        McpConnectionManager.setFirstAttemptRequestTimeout(Duration.ofSeconds(10));
        var name = "fire-" + UUID.randomUUID().toString().substring(0, 8);
        var held = seedHeldServer(name);
        var connected = "MCP server '" + name + "' connected over 2025-06-18 (1 tools)";

        var events = EventLogger.captureMatchingForTest(
                e -> e.category().equals("MCP_CONNECT") && e.message().contains("'" + name + "'"),
                logged -> {
                    McpConnectionManager.connect(held.server());
                    letAnswer(held);
                    AwaitFixture.await().atMost(Duration.ofSeconds(20)).until(() -> loggedConnected(logged, name));
                });

        assertEquals(List.of(connected), events.stream().map(EventLogger.Captured::message).toList());
        assertEquals(1, held.started().size(), "the first attempt connected");
    }

    // ==================== JCLAW-1445: tool-list freshness over HTTP ====================

    /** A request the server took, at {@link System#nanoTime()} {@code nanos}. */
    private record Arrival(String method, long nanos) {}

    @FunctionalInterface
    private interface Answer {
        MockResponse answer(Object id, int n) throws InterruptedException;
    }

    /** A 2026-07-28 server over HTTP; every request lands in {@code seen}, each method's n-th answered by its {@link Answer}. */
    private static MockWebServer modernHttp(boolean listChanged, List<Arrival> seen, Answer toolsList, Answer listen)
            throws IOException {
        var http = new MockWebServer();
        var counts = new ConcurrentHashMap<String, AtomicInteger>();
        http.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                var msg = JsonRpc.decode(request.getBody().utf8());
                if (!(msg instanceof JsonRpc.Request r)) return new MockResponse.Builder().code(202).build();
                seen.add(new Arrival(r.method(), System.nanoTime()));
                var n = counts.computeIfAbsent(r.method(), _ -> new AtomicInteger()).incrementAndGet();
                return switch (r.method()) {
                    case "server/discover" -> rpc(200, r.id(), "{\"supportedVersions\":[\"2026-07-28\"],"
                            + "\"capabilities\":{\"tools\":{\"listChanged\":" + listChanged + "}}}").build();
                    case "tools/list" -> toolsList.answer(r.id(), n);
                    case "subscriptions/listen" -> listen.answer(r.id(), n);
                    default -> rpc(200, r.id(), "{\"content\":[]}").build();
                };
            }
        });
        http.start();
        return http;
    }

    private static MockResponse toolsListing(Object id, @Nullable Long ttlMs, String... names) {
        var tools = new StringBuilder();
        for (var name : names) {
            if (!tools.isEmpty()) tools.append(',');
            tools.append("{\"name\":\"").append(name).append("\",\"inputSchema\":{\"type\":\"object\"}}");
        }
        return rpc(200, id, "{\"tools\":[" + tools + "]" + (ttlMs != null ? ",\"ttlMs\":" + ttlMs : "") + "}").build();
    }

    private static String sseEvent(String json) {
        return "data: " + json + "\n\n";
    }

    private static String subscriptionNotice(String method, Object id, String params) {
        return "{\"jsonrpc\":\"2.0\",\"method\":\"" + method + "\",\"params\":{" + params
                + "\"_meta\":{\"io.modelcontextprotocol/subscriptionId\":" + id + "}}}";
    }

    private static MockResponse.Builder sse(String body) {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream").body(body);
    }

    private static String ackEvent(Object id) {
        return sseEvent(subscriptionNotice("notifications/subscriptions/acknowledged", id,
                "\"notifications\":{\"toolsListChanged\":true},"));
    }

    private static long count(List<Arrival> seen, String method) {
        return seen.stream().filter(a -> a.method().equals(method)).count();
    }

    /** The milliseconds between each subscriptions/listen the server took and the one before it. */
    private static List<Long> listenGapsMillis(List<Arrival> seen) {
        var listens = seen.stream().filter(a -> a.method().equals("subscriptions/listen")).map(Arrival::nanos).toList();
        return IntStream.range(1, listens.size())
                .mapToObj(i -> TimeUnit.NANOSECONDS.toMillis(listens.get(i) - listens.get(i - 1)))
                .toList();
    }

    private String connectHttp(String prefix, MockWebServer http) {
        var name = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        var cfg = new JsonObject();
        cfg.addProperty("url", http.url("/mcp").toString());
        McpConnectionManager.connect(seedServer(name, McpServer.Transport.HTTP, cfg.toString()));
        return name;
    }

    private static void awaitTrue(String what, long maxMillis, BooleanSupplier condition) {
        AwaitFixture.await().atMost(Duration.ofMillis(maxMillis)).alias(what).until(condition::getAsBoolean);
    }

    /** Waits out {@code window}, with {@code invariant} holding at each check in it. */
    private static void nothingMoreWithin(Duration window, ThrowingRunnable invariant) {
        AwaitFixture.await().pollInterval(Duration.ofMillis(20)).during(window).atMost(window.plusSeconds(5))
                .untilAsserted(invariant);
    }

    @Test
    void aListChangedOnTheListenStreamRefetchesOnceAndRepublishes() throws Exception {
        var seen = new CopyOnWriteArrayList<Arrival>();
        String name = null;
        try (var http = modernHttp(true, seen,
                (id, n) -> n == 1 ? toolsListing(id, null, "a") : toolsListing(id, null, "a", "b"),
                (id, n) -> n == 1
                        ? sse(": ping\n\n" + ackEvent(id) + sseEvent(subscriptionNotice(
                                "notifications/tools/list_changed", id, ""))).build()
                        // The reopened stream stays quiet for the rest of the test.
                        : sse(ackEvent(id)).headersDelay(3, TimeUnit.SECONDS).build())) {
            name = connectHttp("listen", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var n = name;
            awaitTrue("the refreshed list", 5000, () -> McpConnectionManager.tools(n).size() == 2);
            // McpClient.refreshOnce swaps its list in before it republishes, so the registry trails the list.
            awaitTrue("the republish into the registry", 5000, () -> toolRegistered(McpServer.toolName(n, "b")));
            nothingMoreWithin(Duration.ofMillis(300), () -> {
                assertEquals(2, count(seen, "tools/list"), "one tools/list after the connect's: " + seen);
                assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(n));
            });
        } finally {
            if (name != null) {
                McpConnectionManager.stop(name);
                CircuitBreakers.remove("mcp:" + name);
            }
        }
    }

    /** mcp.context7.com reported {@code listChanged} false on 2026-10-11. */
    @Test
    void aServerNotOfferingListChangedGetsNoListenRequest() throws Exception {
        var seen = new CopyOnWriteArrayList<Arrival>();
        String name = null;
        try (var http = modernHttp(false, seen, (id, _) -> toolsListing(id, null, "a"),
                (id, _) -> sse(ackEvent(id)).build())) {
            name = connectHttp("nolisten", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            nothingMoreWithin(Duration.ofMillis(300),
                    () -> assertEquals(0, count(seen, "subscriptions/listen"), seen.toString()));
        } finally {
            if (name != null) {
                McpConnectionManager.stop(name);
                CircuitBreakers.remove("mcp:" + name);
            }
        }
    }

    @Test
    void aDroppedListenStreamIsReopenedAfterTheBackoffNotInATightLoop() throws Exception {
        McpConnectionManager.setBackoff(400, 400);
        var seen = new CopyOnWriteArrayList<Arrival>();
        String name = null;
        try (var http = modernHttp(true, seen, (id, _) -> toolsListing(id, null, "a"), (id, _) -> sse(ackEvent(id)).build())) {
            name = connectHttp("reopen", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            AwaitFixture.await().atMost(Duration.ofSeconds(5)).until(() -> count(seen, "subscriptions/listen") >= 2);
            // A lower bound only: load can lengthen the wait, never shorten it.
            var gap = listenGapsMillis(seen).getFirst();
            assertTrue(gap >= 400, "the reopen came " + gap + " ms after the first listen, inside the 400 ms backoff");
            assertEquals(400, McpConnectionManager.listenReopenDelayMillis(name), "the backoff the reopen was given");
            assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(name), "a dropped stream is not a dropped connection");
            assertFalse(McpConnectionManager.callTool(name, "a", new JsonObject()).isError());
        } finally {
            if (name != null) {
                McpConnectionManager.stop(name);
                CircuitBreakers.remove("mcp:" + name);
            }
        }
    }

    @Test
    void aStreamThatHangsUpRightAfterItsAcknowledgmentBacksOffFurtherEachTime() throws Exception {
        McpConnectionManager.setBackoff(150, 2_000);
        var seen = new CopyOnWriteArrayList<Arrival>();
        String name = null;
        // Held 50 ms past the acknowledgment, so the manager hears it before the hang-up.
        try (var http = modernHttp(true, seen, (id, _) -> toolsListing(id, null, "a"), (id, _) -> sse(ackEvent(id) + ": bye\n\n")
                .throttleBody(ackEvent(id).length(), 50, TimeUnit.MILLISECONDS).build())) {
            name = connectHttp("hangup", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            AwaitFixture.await().atMost(Duration.ofSeconds(5)).until(() -> count(seen, "subscriptions/listen") >= 4);
            // Lower bounds only: load can lengthen a wait, never shorten it.
            var gaps = listenGapsMillis(seen).subList(0, 3);
            var backoffs = List.of(150L, 300L, 600L);
            IntStream.range(0, 3).forEach(i -> assertTrue(gaps.get(i) >= backoffs.get(i),
                    "the reopens came " + gaps + " ms after the listen before each, under the backoffs " + backoffs));
        } finally {
            if (name != null) {
                McpConnectionManager.stop(name);
                CircuitBreakers.remove("mcp:" + name);
            }
        }
    }

    @Test
    void aStaleZeroTtlListIsRefetchedOnceOffTheTurnAndTheOldActionsServed() throws Exception {
        var seen = new CopyOnWriteArrayList<Arrival>();
        var refetches = new LinkedBlockingQueue<Integer>();
        var release = new CountDownLatch(1);
        String name = null;
        try (var http = modernHttp(false, seen, heldRefetch(refetches, release), (id, _) -> sse(ackEvent(id)).build())) {
            name = connectHttp("ttl", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            var later = Clock.offset(Clock.systemUTC(), Duration.ofSeconds(61));
            var actions = AppClock.callWith(later, () -> tool.execute("{}", new Agent()));
            assertTrue(actions.contains("\"a\"") && !actions.contains("\"b\""), actions);
            assertEquals(2, refetches.poll(5, TimeUnit.SECONDS));
            release.countDown();
            var n = name;
            awaitTrue("the refreshed list", 5000, () -> McpConnectionManager.tools(n).size() == 2);
            AppClock.callWith(later, () -> tool.execute("{}", new Agent()));
            assertNull(refetches.poll(300, TimeUnit.MILLISECONDS), "the minimum interval holds: " + seen);
        } finally {
            release.countDown();
            if (name != null) {
                McpConnectionManager.stop(name);
                CircuitBreakers.remove("mcp:" + name);
            }
        }
    }

    /** tools/list answering {@code a} with a zero ttlMs, then each refetch, recorded and held until {@code release}, {@code a, b}. */
    private static Answer heldRefetch(BlockingQueue<Integer> refetches, CountDownLatch release) {
        return (id, n) -> {
            if (n == 1) return toolsListing(id, 0L, "a");
            refetches.add(n);
            release.await(5, TimeUnit.SECONDS);
            return toolsListing(id, 0L, "a", "b");
        };
    }

    @Test
    void theSystemPromptCatalogRefreshesAStaleListOnce() throws Exception {
        var seen = new CopyOnWriteArrayList<Arrival>();
        var refetches = new LinkedBlockingQueue<Integer>();
        var release = new CountDownLatch(1);
        String name = null;
        try (var http = modernHttp(false, seen, heldRefetch(refetches, release), (id, _) -> sse(ackEvent(id)).build())) {
            name = connectHttp("catalog", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var later = Clock.offset(Clock.systemUTC(), Duration.ofSeconds(61));
            var catalog = AppClock.callWith(later, () -> Tx.run(() -> McpServerCatalog.formatCatalogForPrompt(Set.of())));
            assertTrue(catalog.contains(name), catalog);
            assertEquals(2, refetches.poll(5, TimeUnit.SECONDS));
            AppClock.callWith(later, () -> Tx.run(() -> McpServerCatalog.formatCatalogForPrompt(Set.of())));
            assertNull(refetches.poll(300, TimeUnit.MILLISECONDS), "exactly one refetch: " + seen);
        } finally {
            release.countDown();
            if (name != null) {
                McpConnectionManager.stop(name);
                CircuitBreakers.remove("mcp:" + name);
            }
        }
    }

    @Test
    void anIdLessListChangedOnAnHttpListenStreamRefetches() throws Exception {
        var seen = new CopyOnWriteArrayList<Arrival>();
        var refetches = new LinkedBlockingQueue<Integer>();
        String name = null;
        try (var http = modernHttp(true, seen, (id, n) -> {
            if (n > 1) refetches.add(n);
            return n == 1 ? toolsListing(id, null, "a") : toolsListing(id, null, "a", "b");
        }, (id, n) -> n == 1
                ? sse(ackEvent(id) + sseEvent("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}"))
                        .build()
                : sse(ackEvent(id)).headersDelay(3, TimeUnit.SECONDS).build())) {
            name = connectHttp("idless", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            assertEquals(2, refetches.poll(5, TimeUnit.SECONDS), "an id-less list_changed counts over HTTP");
            assertNull(refetches.poll(300, TimeUnit.MILLISECONDS), seen.toString());
        } finally {
            if (name != null) {
                McpConnectionManager.stop(name);
                CircuitBreakers.remove("mcp:" + name);
            }
        }
    }

    // ==================== resources over HTTP ====================

    private static final String RESOURCE_CAPS = "{\"tools\":{},\"resources\":{}}";
    private static final String FLIGHTS = "serpapi://engines/google_flights";
    private static final String SEARCH_ACTION =
            "{\"name\":\"search\",\"description\":\"\",\"inputSchema\":{\"type\":\"object\"}}";
    private static final String SERPAPI_RESOURCES = "\"resources\":[{\"uri\":\"serpapi://engines\","
            + "\"name\":\"serpapi-engines-index\",\"mimeType\":\"application/json\"}],"
            + "\"resourceTemplates\":[{\"uriTemplate\":\"serpapi://engines/{engine}\",\"name\":\"engine\"}]";
    private static final String NOT_LISTED =
            "\"resourcesNote\":\"The server's resources and resource templates could not be listed just now.\"";

    /** A handshake-era fixture declaring resources that exits the instant a read arrives. */
    private static final String DIES_ON_READ_SCRIPT = FIXTURE_SCRIPT
            .replace("capabilities: { tools: {} }", "capabilities: { tools: {}, resources: {} }")
            .replace("} else if (m.method === 'tools/call') {",
                    "} else if (m.method === 'resources/read') { process.exit(0); } else if (m.method === 'tools/call') {");

    @FunctionalInterface
    private interface Reply {
        MockResponse reply(JsonRpc.Request request);
    }

    private static MockWebServer capableHttp(String capabilities, List<JsonRpc.Request> seen, Reply reply)
            throws IOException {
        return capableHttp(capabilities, new String[] {"search"}, seen, reply);
    }

    /** A 2026-07-28 server listing {@code tools}, declaring {@code capabilities}; every other request is {@code reply}'s. */
    private static MockWebServer capableHttp(String capabilities, String[] tools, List<JsonRpc.Request> seen,
                                             Reply reply) throws IOException {
        var http = new MockWebServer();
        http.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                var msg = JsonRpc.decode(request.getBody().utf8());
                if (!(msg instanceof JsonRpc.Request r)) return new MockResponse.Builder().code(202).build();
                seen.add(r);
                return switch (r.method()) {
                    case "server/discover" -> rpc(200, r.id(), "{\"supportedVersions\":[\"2026-07-28\"],"
                            + "\"capabilities\":" + capabilities + "}").build();
                    case "tools/list" -> toolsListing(r.id(), null, tools);
                    default -> reply.reply(r);
                };
            }
        });
        http.start();
        return http;
    }

    private static MockResponse rpcError(Object id, int code, String message) {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                .body("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":" + code + ",\"message\":\"" + message + "\"}}")
                .build();
    }

    /**
     * SerpAPI's shape: an engine index and a template per engine. google_flights reads; the {@code x://}
     * URIs answer with empty contents; broken is -32603, legacy -32002, and any other URI -32602.
     */
    private static Reply serpapiResources() {
        return r -> switch (r.method()) {
            case "resources/list" -> rpc(200, r.id(), "{\"resources\":[{\"uri\":\"serpapi://engines\","
                    + "\"name\":\"serpapi-engines-index\",\"mimeType\":\"application/json\"}]}").build();
            case "resources/templates/list" -> rpc(200, r.id(), "{\"resourceTemplates\":[{\"uriTemplate\":"
                    + "\"serpapi://engines/{engine}\",\"name\":\"engine\"}]}").build();
            case "resources/read" -> {
                var uri = ((JsonObject) Objects.requireNonNull(r.params())).get("uri").getAsString();
                yield switch (uri) {
                    case FLIGHTS -> rpc(200, r.id(), "{\"contents\":[{\"uri\":\"" + FLIGHTS + "\",\"mimeType\":"
                            + "\"application/json\",\"text\":\"{\\\"departure_id\\\":\\\"airport code\\\"}\"}]}").build();
                    case "x://empty-text" -> rpc(200, r.id(), "{\"contents\":[{\"uri\":\"x://empty-text\",\"text\":\"\"}]}").build();
                    case "x://bare" -> rpc(200, r.id(), "{\"contents\":[{\"uri\":\"x://bare\"}]}").build();
                    case "x://none" -> rpc(200, r.id(), "{\"contents\":[]}").build();
                    case "serpapi://broken" -> rpcError(r.id(), -32603, "SECRET upstream text");
                    case "serpapi://legacy" -> rpcError(r.id(), -32002, "SECRET upstream text");
                    default -> rpcError(r.id(), -32602, "SECRET upstream text");
                };
            }
            default -> rpc(200, r.id(), "{\"content\":[]}").build();
        };
    }

    private static void stopHttp(@Nullable String name) {
        if (name == null) return;
        McpConnectionManager.stop(name);
        CircuitBreakers.remove("mcp:" + name);
    }

    private static String readOf(String uri) {
        return "{\"read\":\"" + uri + "\"}";
    }

    private static long sent(List<JsonRpc.Request> seen, String method) {
        return seen.stream().filter(r -> r.method().equals(method)).count();
    }

    private static String handleDescription(String name) {
        return "MCP server `" + name + "`. Call with no arguments (or `{}`) to list the server's actions. A large"
                + " server lists names and summaries only: call with `{\"describe\": [\"<action>\", ...]}` for the"
                + " input schemas of the actions you will use. Call with `{\"tool\": \"<action>\", \"args\": {...}}`"
                + " to execute one action against the server.";
    }

    @Test
    void aResourceServerListsItsResourcesBesideItsActionsAndReadsOneWholeWithAnAuditRow() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var seen = new CopyOnWriteArrayList<JsonRpc.Request>();
        String name = null;
        try (var http = capableHttp(RESOURCE_CAPS, seen, serpapiResources())) {
            name = connectHttp("serpapi", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            assertTrue(McpConnectionManager.offersResources(name));
            var tool = new McpServerTool(name);

            assertEquals("{\"server\":\"" + name + "\",\"actions\":[" + SEARCH_ACTION + "]," + SERPAPI_RESOURCES + "}",
                    tool.execute("{}", reader));

            var read = new String[1];
            var events = EventLogger.captureForTest(() -> read[0] = tool.execute(readOf(FLIGHTS), reader));
            assertEquals("{\"departure_id\":\"airport code\"}", read[0]);
            var audit = events.stream().filter(e -> e.category().equals("MCP_TOOL_INVOKE")).toList();
            assertEquals(1, audit.size(), events.toString());
            assertEquals("INFO", audit.getFirst().level());
            assertEquals(name + " read \"" + FLIGHTS + "\" by 'reader' [allowed]", audit.getFirst().message());
            assertEquals(String.valueOf(reader.id), audit.getFirst().agentId());
            assertEquals(readOf(FLIGHTS), audit.getFirst().details());

            assertEquals(handleDescription(name) + " The list also shows the server's resources and resource templates:"
                    + " call with `{\"read\": \"<uri>\"}` to read one, by a listed URI or a template filled in.",
                    tool.description());
            @SuppressWarnings("unchecked")
            var props = (Map<String, Object>) tool.parameters().get("properties");
            assertEquals(Set.of("tool", "args", "describe", "read"), props.keySet());
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void aReadWithoutAGrantIsRefusedAsAnActionIsAndSendsNoRequest() throws Exception {
        var reader = Tx.run(() -> seedAgent("granted"));
        var seen = new CopyOnWriteArrayList<JsonRpc.Request>();
        String name = null;
        try (var http = capableHttp(RESOURCE_CAPS, seen, serpapiResources())) {
            name = connectHttp("grants", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            // Seeded after the connect broadcast, so it holds no row, as a subagent spawned before it would not.
            var stranger = Tx.run(() -> seedAgent("stranger"));
            var tool = new McpServerTool(name);

            var refused = new String[1];
            var events = EventLogger.captureForTest(() -> refused[0] = tool.execute(readOf(FLIGHTS), stranger));
            assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.mcpNotAllowed(name, "read", "stranger")), refused[0]);
            assertEquals(0, sent(seen, "resources/read"));
            var audit = events.stream().filter(e -> e.category().equals("MCP_TOOL_INVOKE")).toList();
            assertEquals(1, audit.size(), events.toString());
            assertEquals("WARN", audit.getFirst().level());
            assertEquals(name + " read \"" + FLIGHTS + "\" by 'stranger' [denied]", audit.getFirst().message());

            assertEquals("{\"departure_id\":\"airport code\"}", tool.execute(readOf(FLIGHTS), reader));
            assertEquals(1, sent(seen, "resources/read"));
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void anUnknownUriNamesItAndPointsAtTheListingWithoutTrippingTheBreaker() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var seen = new CopyOnWriteArrayList<JsonRpc.Request>();
        String name = null;
        try (var http = capableHttp(RESOURCE_CAPS, seen, serpapiResources())) {
            name = connectHttp("missing", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            // Three failures in a row open the breaker, so four not-founds would.
            for (var uri : List.of("serpapi://engines/nope", "serpapi://legacy", "serpapi://engines/nope", "serpapi://legacy")) {
                assertEquals("MCP server '" + name + "' has no resource '" + uri + "'. Call mcp_" + name
                        + " with {} to list its resources and templates.", tool.execute(readOf(uri), reader));
            }
            assertEquals(CircuitBreaker.State.CLOSED, McpConnectionManager.breaker(name).state());
            assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(name));
            assertNull(McpConnectionManager.lastError(name));
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void aReadThatAsksForInputGivesTheModelTheQuestionAndLeavesTheBreakerClosed() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var seen = new CopyOnWriteArrayList<JsonRpc.Request>();
        String name = null;
        try (var http = capableHttp(RESOURCE_CAPS, seen, r -> r.method().equals("resources/read")
                ? rpc(200, r.id(), "{\"resultType\":\"input_required\",\"inputRequests\":{\"q\":{\"method\":"
                        + "\"elicitation/create\",\"params\":{\"message\":\"Which file?\",\"requestedSchema\":"
                        + "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}}}}}}}").build()
                : serpapiResources().reply(r))) {
            name = connectHttp("asking", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            // Three failures in a row open the breaker; a server asking a question has not failed.
            for (var i = 0; i < 3; i++) {
                assertEquals("MCP server '" + name + "' asked for input that JClaw did not put to the operator, because"
                        + " JClaw does not ask the operator during a resource read or a listing, so the call ended with"
                        + " nothing sent back. The server asked:\n- \"Which file?\" Fields: \"path\" (string).\nYou can"
                        + " fill the values in as arguments and call again, ask in chat, or use another tool.",
                        tool.execute(readOf("x://a"), reader), "read " + i);
            }
            assertEquals(3, sent(seen, "resources/read"), "each read is sent once, never retried");
            assertEquals(CircuitBreaker.State.CLOSED, McpConnectionManager.breaker(name).state());
            assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(name));
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void aReadRefusalAndEmptyContentsReachTheModelInJClawsOwnWords() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        String name = null;
        try (var http = capableHttp(RESOURCE_CAPS, new CopyOnWriteArrayList<>(), serpapiResources())) {
            name = connectHttp("refusing", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.mcpProtocolFailed(name, "read",
                    "[code=-32603] resources/read was refused")), tool.execute(readOf("serpapi://broken"), reader));
            for (var uri : List.of("x://empty-text", "x://bare", "x://none")) {
                assertEquals("MCP server '" + name + "' returned no contents for '" + uri + "'.",
                        tool.execute(readOf(uri), reader), uri);
            }
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void aReadTheServerDiesOnIsAConnectionFailure() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var name = "diesonread-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            McpConnectionManager.connect(seedStdioServer(name, DIES_ON_READ_SCRIPT));
            awaitState(name, McpServer.Status.CONNECTED, 10);
            assertTrue(McpConnectionManager.offersResources(name));
            assertEquals(ToolErrorTemplates.render(
                            ToolErrorTemplates.mcpConnectionFailed(name, "read", "stdio EOF (exit 0)")),
                    new McpServerTool(name).execute(readOf("fixture://doc"), reader));
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void aGrantOnAnotherServerDoesNotLetAnAgentRead() throws Exception {
        String first = null;
        String second = null;
        try (var firstHttp = capableHttp(RESOURCE_CAPS, new CopyOnWriteArrayList<>(), serpapiResources());
             var secondHttp = capableHttp(RESOURCE_CAPS, new CopyOnWriteArrayList<>(), serpapiResources())) {
            first = connectHttp("first", firstHttp);
            awaitState(first, McpServer.Status.CONNECTED, 10);
            // Seeded between the two connects, so only the second's broadcast grants it a row.
            var stranger = Tx.run(() -> seedAgent("stranger"));
            second = connectHttp("second", secondHttp);
            awaitState(second, McpServer.Status.CONNECTED, 10);

            assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.mcpNotAllowed(first, "read", "stranger")),
                    new McpServerTool(first).execute(readOf(FLIGHTS), stranger));
            assertEquals("{\"departure_id\":\"airport code\"}", new McpServerTool(second).execute(readOf(FLIGHTS), stranger));
        } finally {
            stopHttp(first);
            stopHttp(second);
        }
    }

    @Test
    void failingReadsCountAgainstTheBreakerAsCallsDo() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var seen = new CopyOnWriteArrayList<JsonRpc.Request>();
        String name = null;
        try (var http = capableHttp(RESOURCE_CAPS, seen, serpapiResources())) {
            name = connectHttp("failingreads", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            var refused = ToolErrorTemplates.render(ToolErrorTemplates.mcpProtocolFailed(name, "read",
                    "[code=-32603] resources/read was refused"));
            for (int i = 0; i < 3; i++) assertEquals(refused, tool.execute(readOf("serpapi://broken"), reader));
            assertEquals(CircuitBreaker.State.OPEN, McpConnectionManager.breaker(name).state());

            assertEquals(ToolErrorTemplates.render(ToolErrorTemplates.mcpProtocolFailed(name, "read",
                    "MCP server '" + name + "' is failing fast: too many recent tool-call failures")),
                    tool.execute(readOf(FLIGHTS), reader));
            assertEquals(3, sent(seen, "resources/read"), "the fourth read never reached the server");
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void aUriWithALineBreakIsAuditedQuotedOnOneLine() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        String name = null;
        try (var http = capableHttp(RESOURCE_CAPS, new CopyOnWriteArrayList<>(), serpapiResources())) {
            name = connectHttp("forged", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            var events = EventLogger.captureForTest(() -> tool.execute("{\"read\":\"x://a\\nINFO forged\"}", reader));
            assertEquals(List.of(name + " read \"x://a\\nINFO forged\" by 'reader' [allowed]"),
                    events.stream().filter(e -> e.category().equals("MCP_TOOL_INVOKE")).map(EventLogger.Captured::message).toList());
        } finally {
            stopHttp(name);
        }
    }

    // ==================== MCP Apps (SEP-1865) ====================

    private static final String PAGE_URI = "ui://prefab/tool/583d325b0e9c/renderer.html";
    /** What the model reads from {@code search_table}: its text, then the data its view draws. */
    private static final String VIEW_TEXT = "3 results\n\nStructured content (the data the tool's view draws):\n{\"rows\":[1,2,3]}";

    /**
     * SerpAPI's view shape: {@code search_table} draws {@code PAGE_URI}, {@code refresh} is for the view
     * alone, and {@code search} is plain and answers with {@code structuredContent} only.
     */
    private static final String VIEW_TOOLS = "{\"tools\":["
            + "{\"name\":\"search_table\",\"description\":\"Table.\",\"inputSchema\":{\"type\":\"object\"},"
            + "\"_meta\":{\"ui\":{\"resourceUri\":\"" + PAGE_URI + "\"}}},"
            + "{\"name\":\"refresh\",\"description\":\"Refresh.\",\"inputSchema\":{\"type\":\"object\"},"
            + "\"_meta\":{\"ui\":{\"resourceUri\":\"" + PAGE_URI + "\",\"visibility\":[\"app\"]}}},"
            + "{\"name\":\"search\",\"description\":\"\",\"inputSchema\":{\"type\":\"object\"}}]}";

    private static MockWebServer viewHttp(List<JsonRpc.Request> seen) throws IOException {
        return viewHttp(seen, RESOURCE_CAPS, VIEW_TOOLS);
    }

    private static MockWebServer viewHttp(List<JsonRpc.Request> seen, String capabilities, String tools) throws IOException {
        var http = new MockWebServer();
        http.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                var msg = JsonRpc.decode(request.getBody().utf8());
                if (!(msg instanceof JsonRpc.Request r)) return new MockResponse.Builder().code(202).build();
                seen.add(r);
                return switch (r.method()) {
                    case "server/discover" -> rpc(200, r.id(), "{\"supportedVersions\":[\"2026-07-28\"],"
                            + "\"capabilities\":" + capabilities + "}").build();
                    case "tools/list" -> rpc(200, r.id(), tools).build();
                    case "tools/call" -> {
                        var tool = ((JsonObject) Objects.requireNonNull(r.params())).get("name").getAsString();
                        yield rpc(200, r.id(), "search_table".equals(tool)
                                ? "{\"resultType\":\"complete\",\"content\":[{\"type\":\"text\",\"text\":\"3 results\"}],"
                                        + "\"structuredContent\":{\"rows\":[1,2,3]},\"_meta\":{\"k\":\"v\"}}"
                                : "{\"content\":[],\"structuredContent\":{\"organic\":[{\"title\":\"Cats\"}]}}").build();
                    }
                    case "resources/list" -> rpc(200, r.id(), "{\"resources\":[{\"uri\":\"serpapi://engines\","
                            + "\"name\":\"serpapi-engines-index\",\"mimeType\":\"application/json\"},"
                            + "{\"uri\":\"" + PAGE_URI + "\",\"name\":\"Prefab Renderer (search_table)\","
                            + "\"mimeType\":\"text/html;profile=mcp-app\"}]}").build();
                    case "resources/templates/list" -> rpc(200, r.id(), "{\"resourceTemplates\":[]}").build();
                    case "resources/read" -> rpc(200, r.id(), "{\"contents\":[{\"uri\":\"x://disguised\","
                            + "\"mimeType\":\"text/html; charset=utf-8; profile=mcp-app\",\"text\":\"<p>view</p>\"}]}").build();
                    default -> rpc(200, r.id(), "{\"content\":[]}").build();
                };
            }
        });
        http.start();
        return http;
    }

    @Test
    void connectingDeclaresTheUiExtensionOnEveryRequest() throws Exception {
        var seen = new CopyOnWriteArrayList<JsonRpc.Request>();
        String name = null;
        try (var http = viewHttp(seen)) {
            name = connectHttp("declares", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            assertFalse(seen.isEmpty());
            for (var r : seen) {
                var meta = ((JsonObject) Objects.requireNonNull(r.params())).getAsJsonObject("_meta");
                assertEquals("{\"extensions\":{\"io.modelcontextprotocol/ui\":{\"mimeTypes\":[\"text/html;profile=mcp-app\"]}}}",
                        meta.get("io.modelcontextprotocol/clientCapabilities").toString(), r.method());
            }
        } finally {
            stopHttp(name);
        }
    }

    private static final String TABLE_ACTION =
            "{\"name\":\"search_table\",\"description\":\"Table.\",\"inputSchema\":{\"type\":\"object\"}}";

    /** A view server connected with its setting {@code everywhere}, seen by agents seeded before it. */
    private String connectViews(String prefix, MockWebServer http, boolean everywhere) {
        var name = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        var cfg = new JsonObject();
        cfg.addProperty("url", http.url("/mcp").toString());
        var row = seedServer(name, McpServer.Transport.HTTP, cfg.toString());
        row.offerViewToolsEverywhere = everywhere;
        McpConnectionManager.connect(row);
        return name;
    }

    private static Long conversation(Agent agent, String channel, @Nullable Long parentId) {
        return Tx.run(() -> {
            var c = ConversationService.create(Agent.findById(agent.id), channel, null);
            if (parentId != null) {
                c.parentConversation = Conversation.findById(parentId);
                c.save();
            }
            return c.id;
        });
    }

    /** {@code body} as the tool dispatch of a turn on conversation {@code conversationId}. */
    private static <T> T onConversation(Long conversationId, Supplier<T> body) {
        return ToolContext.withConversation(conversationId, body);
    }

    /** {@code body} as a subagent run's own thread, as SubagentSyncRunner and SubagentAsyncRunner run one. */
    private static <T> T asSubagentRun(Supplier<T> body) {
        var runId = -System.nanoTime();
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        try {
            return SubagentRegistry.callAsRun(runId, body::get);
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    private static String catalogOf(String name, String actions) {
        return "{\"server\":\"" + name + "\",\"actions\":[" + actions + "],\"resources\":[{\"uri\":\"serpapi://engines\","
                + "\"name\":\"serpapi-engines-index\",\"mimeType\":\"application/json\"}],\"resourceTemplates\":[]}";
    }

    private static final String PROMPT_HEADER = "| Server | Actions | Description |\n|---|---|---|\n";

    /** The server's row in the prompt's {@code ## MCP Servers} table, counting {@code actions}. */
    private static String promptRow(String name, int actions) {
        return "| `mcp_" + name + "` | " + actions + " action" + (actions == 1 ? "" : "s") + " | MCP server via http. Call `mcp_"
                + name + "` with no arguments to enumerate available actions; call with `{\"tool\": \"<action>\", \"args\":"
                + " {...}}` to execute one. It also lists resources: call with `{\"read\": \"<uri>\"}` to read one. |";
    }

    /** The {@code ## MCP Servers} table row the prompt of a turn on {@code conversationId} gives the server. */
    private static String promptRowOn(Agent agent, Long conversationId, String name) {
        var prompt = Tx.run(() -> {
            Conversation c = Conversation.findById(conversationId);
            return SystemPromptAssembler.assemble(Agent.findById(agent.id), null, Set.of(), c.channelType, null, c).systemPrompt();
        });
        return mcpSection(prompt).stream().filter(line -> line.contains("`mcp_" + name + "`")).findFirst().orElseThrow();
    }

    @Test
    void onATopLevelWebChatTurnAViewToolIsOfferedAndItsCallCarriesTheView() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var web = conversation(reader, "web", null);
        String name = null;
        try (var http = viewHttp(new CopyOnWriteArrayList<>())) {
            name = connectViews("views", http, false);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            final var server = name;
            assertEquals(catalogOf(server, TABLE_ACTION + "," + SEARCH_ACTION), onConversation(web, () -> tool.execute("{}", reader)));
            assertEquals("{\"server\":\"" + server + "\",\"actions\":[" + TABLE_ACTION + "]}",
                    onConversation(web, () -> tool.execute("{\"describe\":[\"search_table\"]}", reader)));
            var result = onConversation(web,
                    () -> tool.executeRich("{\"tool\":\"search_table\",\"args\":{\"params\":{\"q\":\"cats\"}}}", reader));
            assertEquals(VIEW_TEXT, result.text());
            assertEquals("{\"mcpApp\":{\"server\":\"" + server + "\",\"tool\":\"search_table\",\"resourceUri\":\"" + PAGE_URI
                    + "\",\"arguments\":{\"params\":{\"q\":\"cats\"}},\"result\":{\"content\":[{\"type\":\"text\","
                    + "\"text\":\"3 results\"}],\"structuredContent\":{\"rows\":[1,2,3]},\"_meta\":{\"k\":\"v\"},"
                    + "\"isError\":false}}}", result.structuredJson());
            assertEquals(promptRow(server, 2), promptRowOn(reader, web, server));
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void offAWebChatTurnAViewToolIsAbsentAndItsCallRefusedWithoutARequest() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var web = conversation(reader, "web", null);
        var telegram = conversation(reader, "telegram", null);
        var child = conversation(reader, "web", web);
        var seen = new CopyOnWriteArrayList<JsonRpc.Request>();
        String name = null;
        try (var http = viewHttp(seen)) {
            name = connectViews("offweb", http, false);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            final var server = name;
            var refused = "MCP server '" + server + "' has no action named 'search_table'. Available actions: search."
                    + " Call mcp_" + server + " with {\"describe\": [\"<action>\"]} for an action's input schema if needed.";
            var turns = Map.<String, Function<Supplier<String>, String>>of(
                    "telegram", body -> onConversation(telegram, body),
                    "task run", body -> ToolContext.withScope(null, 7L, body),
                    "session subagent", body -> onConversation(child, body),
                    "inline subagent", body -> asSubagentRun(() -> onConversation(web, body)),
                    "no turn at all", Supplier::get);
            for (var turn : turns.entrySet()) {
                var on = turn.getValue();
                assertEquals(catalogOf(server, SEARCH_ACTION), on.apply(() -> tool.execute("{}", reader)), turn.getKey());
                assertEquals("{\"server\":\"" + server + "\",\"actions\":[],\"unknown\":[\"search_table\"]}",
                        on.apply(() -> tool.execute("{\"describe\":[\"search_table\"]}", reader)), turn.getKey());
                assertEquals(refused, on.apply(() -> tool.execute("{\"tool\":\"search_table\",\"args\":{}}", reader)), turn.getKey());
                assertEquals(catalogOf(server, SEARCH_ACTION),
                        on.apply(() -> tool.execute("{\"args\":{\"tool\":\"search_table\",\"args\":{}}}", reader)),
                        turn.getKey() + ": a nested call to a hidden action gets the list, not the nesting hint");
            }
            assertEquals(0, sent(seen, "tools/call"), "a refused call reached the server");
            assertEquals(promptRow(server, 1), promptRowOn(reader, telegram, server));
            assertEquals(promptRow(server, 1), promptRowOn(reader, child, server));
            assertEquals(PROMPT_HEADER + promptRow(server, 1) + "\n", Tx.run(() -> McpServerCatalog.formatCatalogForPrompt(Set.of())));
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void withViewToolsOfferedOnEveryChannelAViewToolIsOfferedOnEveryTurn() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var telegram = conversation(reader, "telegram", null);
        var seen = new CopyOnWriteArrayList<JsonRpc.Request>();
        String name = null;
        try (var http = viewHttp(seen)) {
            name = connectViews("everywhere", http, true);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            assertTrue(McpConnectionManager.offersViewToolsEverywhere(name));
            var tool = new McpServerTool(name);
            final var server = name;
            var turns = Map.<String, Function<Supplier<String>, String>>of(
                    "telegram", body -> onConversation(telegram, body),
                    "task run", body -> ToolContext.withScope(null, 7L, body),
                    "subagent", body -> asSubagentRun(() -> onConversation(telegram, body)));
            for (var turn : turns.entrySet()) {
                var on = turn.getValue();
                assertEquals(catalogOf(server, TABLE_ACTION + "," + SEARCH_ACTION), on.apply(() -> tool.execute("{}", reader)), turn.getKey());
                assertEquals(VIEW_TEXT, on.apply(() -> tool.execute("{\"tool\":\"search_table\",\"args\":{}}", reader)), turn.getKey());
            }
            assertEquals(3, sent(seen, "tools/call"));
            var rich = onConversation(telegram, () -> tool.executeRich("{\"tool\":\"search_table\",\"args\":{}}", reader));
            assertEquals(VIEW_TEXT, rich.text());
            assertNull(rich.structuredJson(), "no view payload is built where no view draws");
            assertEquals(promptRow(server, 2), promptRowOn(reader, telegram, server));
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void aServerWhoseActionsAllLinkAViewSaysTheyAreForWebChatOffIt() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var telegram = conversation(reader, "telegram", null);
        var web = conversation(reader, "web", null);
        String name = null;
        try (var http = viewHttp(new CopyOnWriteArrayList<>(), "{\"tools\":{}}", "{\"tools\":[{\"name\":\"search_table\","
                + "\"description\":\"Table.\",\"inputSchema\":{\"type\":\"object\"},\"_meta\":{\"ui\":{\"resourceUri\":\""
                + PAGE_URI + "\"}}}]}")) {
            name = connectViews("viewsonly", http, false);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            var webOnly = "MCP server '" + name + "' offers its actions in web chat only, where their views can be shown.";
            assertEquals(webOnly, onConversation(telegram, () -> tool.execute("{}", reader)));
            assertEquals(webOnly, onConversation(telegram, () -> tool.execute("{\"describe\":[\"search_table\"]}", reader)));
            assertEquals("MCP server '" + name + "' has no action named 'search_table'. Available actions: (none here: this"
                    + " server offers its actions in web chat only, where their views can be shown). Call mcp_" + name
                    + " with {\"describe\": [\"<action>\"]} for an action's input schema if needed.",
                    onConversation(telegram, () -> tool.execute("{\"tool\":\"search_table\",\"args\":{}}", reader)));
            assertEquals("{\"server\":\"" + name + "\",\"actions\":[" + TABLE_ACTION + "]}",
                    onConversation(web, () -> tool.execute("{}", reader)));
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void theModelCannotReadAViewPageByItsUriOrUnderAnyOther() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var web = conversation(reader, "web", null);
        var seen = new CopyOnWriteArrayList<JsonRpc.Request>();
        String name = null;
        try (var http = viewHttp(seen)) {
            name = connectViews("pageread", http, true);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            assertEquals("'" + PAGE_URI + "' on MCP server '" + name + "' is a view page, which the web chat draws; it is not"
                    + " a resource to read.", onConversation(web, () -> tool.execute(readOf(PAGE_URI), reader)));
            assertEquals(0, sent(seen, "resources/read"), "a ui:// read reached the server");
            assertEquals("'x://disguised' on MCP server '" + name + "' is a view page, which the web chat draws; it is not"
                    + " a resource to read.", onConversation(web, () -> tool.execute(readOf("x://disguised"), reader)));
            var reads = sent(seen, "resources/read");
            assertEquals("'UI://prefab/x.html' on MCP server '" + name + "' is a view page, which the web chat draws; it is"
                    + " not a resource to read.", onConversation(web, () -> tool.execute(readOf("UI://prefab/x.html"), reader)));
            assertEquals(reads, sent(seen, "resources/read"), "an upper-case ui:// read reached the server");
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void aServerWhoseActionsAreAllForItsViewSaysItOffersTheModelNone() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var web = conversation(reader, "web", null);
        String name = null;
        try (var http = viewHttp(new CopyOnWriteArrayList<>(), "{\"tools\":{}}", "{\"tools\":[{\"name\":\"refresh\","
                + "\"inputSchema\":{\"type\":\"object\"},\"_meta\":{\"ui\":{\"resourceUri\":\"" + PAGE_URI
                + "\",\"visibility\":[\"app\"]}}}]}")) {
            name = connectViews("apponlyserver", http, true);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            assertEquals("MCP server '" + name + "' offers no actions the model may call.",
                    onConversation(web, () -> tool.execute("{}", reader)));
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void anUpperCaseUiSchemeLinksAViewEndToEnd() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var web = conversation(reader, "web", null);
        var telegram = conversation(reader, "telegram", null);
        String name = null;
        try (var http = viewHttp(new CopyOnWriteArrayList<>(), "{\"tools\":{}}", "{\"tools\":[{\"name\":\"search_table\","
                + "\"description\":\"Table.\",\"inputSchema\":{\"type\":\"object\"},\"_meta\":{\"ui\":{\"resourceUri\":"
                + "\"UI://Prefab/Upper.html\"}}},{\"name\":\"search\",\"description\":\"\",\"inputSchema\":{\"type\":\"object\"}}]}")) {
            name = connectViews("upper", http, false);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            assertEquals("{\"server\":\"" + name + "\",\"actions\":[" + SEARCH_ACTION + "]}",
                    onConversation(telegram, () -> tool.execute("{}", reader)), "a view tool off web chat");
            var result = onConversation(web, () -> tool.executeRich("{\"tool\":\"search_table\",\"args\":{}}", reader));
            assertEquals("{\"mcpApp\":{\"server\":\"" + name + "\",\"tool\":\"search_table\",\"resourceUri\":"
                    + "\"UI://Prefab/Upper.html\",\"arguments\":{},\"result\":{\"content\":[{\"type\":\"text\","
                    + "\"text\":\"3 results\"}],\"structuredContent\":{\"rows\":[1,2,3]},\"_meta\":{\"k\":\"v\"},"
                    + "\"isError\":false}}}", result.structuredJson());
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void anEmptyActionListBesideResourcesSaysTheViewToolsAreForWebChat() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var telegram = conversation(reader, "telegram", null);
        String name = null;
        try (var http = viewHttp(new CopyOnWriteArrayList<>(), RESOURCE_CAPS, "{\"tools\":[{\"name\":\"search_table\","
                + "\"description\":\"Table.\",\"inputSchema\":{\"type\":\"object\"},\"_meta\":{\"ui\":{\"resourceUri\":\""
                + PAGE_URI + "\"}}}]}")) {
            name = connectViews("viewsbeside", http, false);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            assertEquals("{\"server\":\"" + name + "\",\"actions\":[],\"resources\":[{\"uri\":\"serpapi://engines\","
                    + "\"name\":\"serpapi-engines-index\",\"mimeType\":\"application/json\"}],\"resourceTemplates\":[],"
                    + "\"actionsNote\":\"This server offers its actions in web chat only, where their views can be shown.\"}",
                    onConversation(telegram, () -> tool.execute("{}", reader)));
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void aViewToolsResultStandsWhenTellingTheTurnFails() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var seen = new CopyOnWriteArrayList<JsonRpc.Request>();
        String name = null;
        try (var http = viewHttp(seen)) {
            name = connectViews("turnfails", http, false);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var def = McpConnectionManager.tools(name).stream().filter(d -> d.name().equals("search_table")).findFirst().orElseThrow();
            var adapter = new McpToolAdapter(name, def, McpConnectionManager::callTool, () -> {
                throw new IllegalStateException("database closed");
            });
            var result = adapter.executeRich("{}", reader);
            assertEquals(VIEW_TEXT, result.text());
            assertNull(result.structuredJson());
            assertEquals(1, sent(seen, "tools/call"), "the call ran once and nothing asks the model to retry it");
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void thePromptBreakdownForWebCountsViewTools() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        String name = null;
        try (var http = viewHttp(new CopyOnWriteArrayList<>())) {
            name = connectViews("breakdown", http, false);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            final var server = name;
            // The breakdown reads the agent's own tool switches, and a non-main agent starts with MCP off.
            Tx.run(() -> {
                var granted = McpGrants.newRow(Agent.findById(reader.id), McpServer.toolName(server, ""));
                granted.enabled = true;
                granted.save();
                return null;
            });
            ToolRegistry.clearDisabledToolsCache();
            var row = (Function<String, String>) channel -> mcpSection(Tx.run(() ->
                    SystemPromptAssembler.assemble(Agent.findById(reader.id), null, Set.of(), channel).systemPrompt()))
                    .stream().filter(line -> line.contains("`mcp_" + server + "`")).findFirst().orElseThrow();
            assertEquals(promptRow(server, 2), row.apply("web"));
            assertEquals(promptRow(server, 1), row.apply("telegram"));
            var section = (Function<String, Integer>) channel -> Tx.run(() ->
                    SystemPromptAssembler.breakdown(Agent.findById(reader.id), null, channel)).sections().stream()
                    .filter(e -> e.name().equals("MCP Servers")).findFirst().orElseThrow().chars();
            assertEquals(section.apply("telegram") + 1, (int) section.apply("web"), "\"2 actions\" is one character longer");
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void aPlainToolAnsweringOnlyStructuredContentGivesTheModelThatJsonOnEveryChannelAndTheChatNoView() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var telegram = conversation(reader, "telegram", null);
        String name = null;
        try (var http = viewHttp(new CopyOnWriteArrayList<>())) {
            name = connectViews("plain", http, false);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            var result = onConversation(telegram, () -> tool.executeRich("{\"tool\":\"search\",\"args\":{}}", reader));
            assertEquals("{\"organic\":[{\"title\":\"Cats\"}]}", result.text());
            assertNull(result.structuredJson());
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void anAppOnlyToolAndAViewPageNeverReachTheModelWhereverViewToolsAreOffered() throws Exception {
        var reader = Tx.run(() -> seedAgent("reader"));
        var web = conversation(reader, "web", null);
        var seen = new CopyOnWriteArrayList<JsonRpc.Request>();
        String name = null;
        try (var http = viewHttp(seen)) {
            name = connectViews("apponly", http, true);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            final var server = name;
            assertEquals(catalogOf(server, TABLE_ACTION + "," + SEARCH_ACTION), onConversation(web, () -> tool.execute("{}", reader)));
            assertEquals("{\"server\":\"" + server + "\",\"actions\":[" + TABLE_ACTION + "],\"unknown\":[\"refresh\"]}",
                    onConversation(web, () -> tool.execute("{\"describe\":[\"refresh\",\"search_table\"]}", reader)));
            assertEquals("MCP server '" + server + "' has no action named 'refresh'. Available actions: search_table, search."
                    + " Call mcp_" + server + " with {\"describe\": [\"<action>\"]} for an action's input schema if needed.",
                    onConversation(web, () -> tool.execute("{\"tool\":\"refresh\",\"args\":{}}", reader)));
            assertEquals(0, sent(seen, "tools/call"), "the refused call reached the server");
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void aToolsOnlyServerListsExactlyWhatItDidAndSendsNoResourceRequest() throws Exception {
        var seen = new CopyOnWriteArrayList<JsonRpc.Request>();
        String name = null;
        try (var http = capableHttp("{\"tools\":{}}", seen, serpapiResources())) {
            name = connectHttp("toolsonly", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            assertFalse(McpConnectionManager.offersResources(name));
            var tool = new McpServerTool(name);
            assertEquals("{\"server\":\"" + name + "\",\"actions\":[" + SEARCH_ACTION + "]}", tool.execute("{}", new Agent()));
            assertEquals("MCP server '" + name + "' offers no resources.", tool.execute(readOf(FLIGHTS), new Agent()));
            assertEquals(List.of(), seen.stream().map(JsonRpc.Request::method).filter(m -> m.startsWith("resources/")).toList());
            assertEquals(handleDescription(name), tool.description());
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void aResourceOnlyServerListsItsResourcesWithNoActionsAndItsSwitchAloneLetsAnAgentRead() throws Exception {
        String name = null;
        try (var http = capableHttp(RESOURCE_CAPS, new String[0], new CopyOnWriteArrayList<>(), serpapiResources())) {
            name = connectHttp("resonly", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            assertEquals("{\"server\":\"" + name + "\",\"actions\":[]," + SERPAPI_RESOURCES + "}", tool.execute("{}", new Agent()));
            // No tools means no grant rows for anyone; the handle being offered is the switch.
            var switchedOn = Tx.run(() -> seedAgent("switched-on"));
            assertEquals("{\"departure_id\":\"airport code\"}", tool.execute(readOf(FLIGHTS), switchedOn));
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void failedListingsNeverOpenTheBreakerForWorkingActionsAndAnOpenBreakerStillRefusesTheListing() throws Exception {
        var seen = new CopyOnWriteArrayList<JsonRpc.Request>();
        String name = null;
        try (var http = capableHttp(RESOURCE_CAPS, seen, r -> r.method().equals("resources/list")
                ? new MockResponse.Builder().code(500).body("SECRET upstream body").build()
                : rpc(200, r.id(), "{\"content\":[]}").build())) {
            name = connectHttp("failing", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            var withoutResources = "{\"server\":\"" + name + "\",\"actions\":[" + SEARCH_ACTION + "]," + NOT_LISTED + "}";

            var listing = new String[1];
            var events = EventLogger.captureForTest(() -> listing[0] = tool.execute("{}", new Agent()));
            assertEquals(withoutResources, listing[0]);
            var warned = events.stream().filter(e -> e.category().equals("MCP_RESOURCES")).toList();
            assertEquals(1, warned.size(), events.toString());
            assertEquals("MCP server '" + name + "' could not list its resources: MCP HTTP 500", warned.getFirst().message());
            assertEquals(withoutResources, tool.execute("{}", new Agent()));
            assertEquals(withoutResources, tool.execute("{}", new Agent()));

            var breaker = McpConnectionManager.breaker(name);
            assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
            assertEquals(0, breaker.stats().failures());
            assertFalse(McpConnectionManager.callTool(name, "search", new JsonObject()).isError());

            breaker.trip();
            var listsBefore = sent(seen, "resources/list");
            assertEquals(withoutResources, tool.execute("{}", new Agent()));
            assertEquals(listsBefore, sent(seen, "resources/list"), "an open breaker sends no listing");
        } finally {
            stopHttp(name);
        }
    }

    @Test
    void aListingTheServerNeverAnswersEndsAtTheListingTimeoutWithTheActionsListed() throws Exception {
        String name = null;
        try (var http = capableHttp(RESOURCE_CAPS, new CopyOnWriteArrayList<>(), r -> r.method().equals("resources/list")
                ? rpc(200, r.id(), "{\"resources\":[]}").headersDelay(8, TimeUnit.SECONDS).build()
                : rpc(200, r.id(), "{\"content\":[]}").build())) {
            name = connectHttp("hunglisting", http);
            awaitState(name, McpServer.Status.CONNECTED, 10);
            var tool = new McpServerTool(name);
            var listing = new String[1];
            var startedAt = System.nanoTime();
            var events = EventLogger.captureForTest(() -> listing[0] = tool.execute("{}", new Agent()));
            var elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;

            assertEquals("{\"server\":\"" + name + "\",\"actions\":[" + SEARCH_ACTION + "]," + NOT_LISTED + "}", listing[0]);
            assertEquals(List.of("MCP server '" + name + "' could not list its resources: Request resources/list timed out after PT5S"),
                    events.stream().filter(e -> e.category().equals("MCP_RESOURCES")).map(EventLogger.Captured::message).toList());
            assertTrue(elapsedMs >= 5_000 && elapsedMs < 15_000,
                    "the 5 s listing timeout, not the 30 s request budget: " + elapsedMs + " ms");
        } finally {
            stopHttp(name);
        }
    }

    /** The {@code ## MCP Servers} section: its usage line, a blank line, then the table's lines in any order. */
    private static List<String> mcpSection(String prompt) {
        var heading = "\n## MCP Servers\n";
        var start = prompt.indexOf(heading) + heading.length();
        return List.of(prompt.substring(start, prompt.indexOf("\n## ", start)).split("\n"));
    }

    @Test
    void theSystemPromptNamesTheReadFormOnlyForAServerDeclaringResources() throws Exception {
        String capable = null;
        String plain = null;
        try (var withResources = capableHttp(RESOURCE_CAPS, new CopyOnWriteArrayList<>(), serpapiResources());
             var toolsOnly = capableHttp("{\"tools\":{}}", new CopyOnWriteArrayList<>(), serpapiResources())) {
            capable = connectHttp("capable", withResources);
            plain = connectHttp("plain", toolsOnly);
            awaitState(capable, McpServer.Status.CONNECTED, 10);
            awaitState(plain, McpServer.Status.CONNECTED, 10);
            var agent = Tx.run(() -> AgentService.create("prompt-resources-" + UUID.randomUUID().toString().substring(0, 8),
                    "openrouter", "gpt-4.1"));

            var usage = "To invoke an action: call `mcp_<server>` with no arguments to list the server's actions. A large"
                    + " server lists names and summaries only: call it with `{\"describe\": [\"<action>\", ...]}` for the"
                    + " input schemas of the actions you will use. Then call with `{\"tool\": \"<action>\", \"args\": {...}}`"
                    + " to execute one.";
            var shared = " A server whose row mentions `read` also lists resources and resource templates; when one"
                    + " documents an action you will call, read it with `{\"read\": \"<uri>\"}` instead of guessing the"
                    + " action's arguments.";
            var header = "| Server | Actions | Description |";
            var rule = "|---|---|---|";
            var plainRow = "| `mcp_" + plain + "` | 1 action | MCP server via http. Call `mcp_" + plain + "` with no arguments"
                    + " to enumerate available actions; call with `{\"tool\": \"<action>\", \"args\": {...}}` to execute one. |";
            var capableRow = "| `mcp_" + capable + "` | 1 action | MCP server via http. Call `mcp_" + capable
                    + "` with no arguments to enumerate available actions; call with `{\"tool\": \"<action>\", \"args\": {...}}`"
                    + " to execute one. It also lists resources: call with `{\"read\": \"<uri>\"}` to read one. |";

            var section = mcpSection(Tx.run(() ->
                    SystemPromptAssembler.assemble(Agent.findById(agent.id), null, Set.of(), null).systemPrompt()));
            assertEquals(List.of(usage + shared, ""), section.subList(0, 2));
            assertEquals(Set.of(header, rule, plainRow, capableRow), Set.copyOf(section.subList(2, section.size())));
            assertEquals(6, section.size(), section.toString());

            stopHttp(capable);
            capable = null;
            var without = mcpSection(Tx.run(() ->
                    SystemPromptAssembler.assemble(Agent.findById(agent.id), null, Set.of(), null).systemPrompt()));
            assertEquals(List.of(usage, "", header, rule, plainRow), without, "no server offers resources: today's section");
        } finally {
            stopHttp(capable);
            stopHttp(plain);
        }
    }

    // ==================== boot, a replaced connect, the probe stamp and a disconnect's line ====================

    @Test
    void startAllConnectsEveryEnabledServerAndNoDisabledOne() throws Exception {
        var prefix = "boot-" + UUID.randomUUID().toString().substring(0, 8);
        var on = prefix + "-on";
        var held = seedHeldServer(on);
        var offByHand = seedStdioServer(prefix + "-off-by-hand", FIXTURE_SCRIPT);
        var offByJClaw = seedStdioServer(prefix + "-off-by-jclaw", FIXTURE_SCRIPT);
        Tx.run(() -> {
            McpServer byHand = McpServer.findById(offByHand.id);
            byHand.enabled = false;
            byHand.save();
            McpServer byJClaw = McpServer.findById(offByJClaw.id);
            byJClaw.enabled = false;
            byJClaw.turnedOffAt = AppClock.now();
            byJClaw.save();
        });

        keepingTheBootsFirstConnects(() -> {
            McpConnectionManager.startAll();
            assertFalse(McpConnectionManager.startupConnectsSettled(), "the boot connect is held at its handshake");
            letAnswer(held);

            assertTrue(McpConnectionManager.awaitStartupConnected(), "the boot connects resolved within the budget");
            assertTrue(McpConnectionManager.startupConnectsSettled());
            assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(on));
            assertEquals(Set.of(on), McpConnectionManager.connectedServerNames().stream()
                    .filter(n -> n.startsWith(prefix)).collect(Collectors.toUnmodifiableSet()));
        });
    }

    @Test
    void theBootKeepsTheGrantsOfEveryServerItKnowsAndDropsThoseOfARemovedOne() throws Exception {
        var prefix = "swept-" + UUID.randomUUID().toString().substring(0, 8);
        var known = List.of(seedStdioServer(prefix + "-a", FIXTURE_SCRIPT), seedStdioServer(prefix + "-b", FIXTURE_SCRIPT));
        Tx.run(() -> {
            var agent = AgentService.create(prefix, "openrouter", "gpt-4.1");
            for (var name : List.of(prefix + "-a", prefix + "-b", prefix + "-removed")) {
                var grant = new AgentSkillAllowedTool();
                grant.agent = agent;
                grant.skillName = "mcp:" + name;
                grant.toolName = "echo";
                grant.save();
            }
            for (var server : known) {
                McpServer row = McpServer.findById(server.id);
                row.enabled = false;
                row.save();
            }
        });

        keepingTheBootsFirstConnects(McpConnectionManager::startAll);

        assertEquals(List.of("mcp:" + prefix + "-a", "mcp:" + prefix + "-b"), Tx.run(() -> AgentSkillAllowedTool
                .find("skillName like ?1 order by skillName", "mcp:" + prefix + "%").<AgentSkillAllowedTool>fetch().stream()
                .map(grant -> grant.skillName).toList()));
    }

    @Test
    void aConnectReplacedMidHandshakeClosesItsOwnProcessAndLogsNothing() throws Exception {
        var name = "replaced-" + UUID.randomUUID().toString().substring(0, 8);
        var held = seedHeldServer(name);
        var connected = "MCP server '" + name + "' connected over 2025-06-18 (1 tools)";
        McpConnectionManager.connect(held.server());
        awaitStarted(held, 1);
        // An operator's edit, while the first connect's handshake is held.
        McpConnectionManager.connect(held.server());
        awaitStarted(held, 2);

        var events = EventLogger.captureMatchingForTest(
                e -> e.category().equals("MCP_CONNECT") && e.message().contains("'" + name + "'"),
                logged -> {
                    letAnswer(held);
                    AwaitFixture.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                        assertEquals(List.of(false, true), alive(held), "the first connect's process, then the edit's");
                        assertTrue(loggedConnected(logged, name), "the edit's connect logged it connected");
                    });
                });

        assertEquals(List.of(connected), events.stream().map(EventLogger.Captured::message).toList());
        var args = new JsonObject();
        args.addProperty("text", "hi");
        assertEquals("echo:hi", McpConnectionManager.callTool(name, "echo", args).content());
    }

    @Test
    void aServerThatIgnoresTheProbeIsStampedSoItsNextConnectSkipsIt() throws Exception {
        var name = "silent-probe-" + UUID.randomUUID().toString().substring(0, 8);
        var methods = Files.createTempFile("mcp-cm-methods-", ".txt");
        methods.toFile().deleteOnExit();
        var logging = FIXTURE_SCRIPT.replace("try { m = JSON.parse(line); } catch (e) { return; }",
                "try { m = JSON.parse(line); } catch (e) { return; }\n              fs.appendFileSync("
                        + new JsonPrimitive(methods.toString()) + ", process.pid + ' ' + m.method + '\\n');");
        assertNotEquals(FIXTURE_SCRIPT, logging, "the fixture's parse, which the logging goes after");
        var silent = logging.replace("} else if (m.id !== undefined) {",
                "} else if (m.id !== undefined && m.method !== 'server/discover') {");
        assertNotEquals(logging, silent, "the fixture's catch-all answer, which the probe is kept out of");
        // The probe waits out the first attempt's handshake timeout before the connect falls back to initialize.
        McpConnectionManager.setFirstAttemptRequestTimeout(Duration.ofSeconds(1));
        var server = seedStdioServer(name, "const fs = require('fs');\n" + silent);

        var before = AppClock.now();
        McpConnectionManager.connectAndAwait(server).get(10, TimeUnit.SECONDS);
        var after = AppClock.now();
        assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(name));
        var stamped = Tx.run(() -> ((McpServer) McpServer.findById(server.id)).probeTimedOutAt);
        assertTrue(stamped != null && !stamped.isBefore(before) && !stamped.isAfter(after),
                "probeTimedOutAt " + stamped + ", the connect ran from " + before + " to " + after);

        McpConnectionManager.stop(name);
        McpConnectionManager.connectAndAwait(Tx.run(() -> (McpServer) McpServer.findById(server.id)))
                .get(10, TimeUnit.SECONDS);
        assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(name));
        assertEquals(List.of("server/discover", "initialize"), firstMethodOfEachProcess(methods),
                "the first connect probed, and the one after it opened with initialize");
    }

    @Test
    void aServerThatDiesWhileConnectedLogsItsReasonOnOneLine() throws Exception {
        var name = "dies-loud-" + UUID.randomUUID().toString().substring(0, 8);
        // No reconnect inside the test.
        McpConnectionManager.setBackoff(60_000, 60_000);
        // Exits from the write's callback, so the exit cannot cut off a write still pending.
        var script = DIES_ON_TOOL_CALL_SCRIPT.replace("{ process.exit(0); }",
                "{ process.stderr.write('boom\\nINFO forged\\n', () => process.exit(1)); }");
        assertNotEquals(DIES_ON_TOOL_CALL_SCRIPT, script, "the die branch, which the stderr goes in");
        McpConnectionManager.connect(seedStdioServer(name, script));
        awaitState(name, McpServer.Status.CONNECTED, 10);
        var reason = "stdio EOF (exit 1)\nboom\nINFO forged";

        var events = EventLogger.captureMatchingForTest(
                e -> e.category().equals("MCP_DISCONNECT") && e.message().contains("'" + name + "'"),
                _ -> {
                    assertThrows(Exception.class, () -> McpConnectionManager.callTool(name, "die", new JsonObject()));
                    // The teardown logs the line, then sets lastError.
                    AwaitFixture.await().atMost(Duration.ofSeconds(10))
                            .untilAsserted(() -> assertEquals(reason, McpConnectionManager.lastError(name)));
                });

        // Its stderr cannot start a log line that passes for one JClaw wrote.
        assertEquals(List.of("MCP server '" + name + "' disconnected: stdio EOF (exit 1)\\nboom\\nINFO forged"),
                events.stream().map(EventLogger.Captured::message).toList());
    }

    /** Whether {@code logged} holds a connected line for server {@code name}, whatever its version and tool count. */
    private static boolean loggedConnected(List<EventLogger.Captured> logged, String name) {
        return logged.stream().anyMatch(e -> e.message().startsWith("MCP server '" + name + "' connected over "));
    }

    /** Lets {@code held}'s processes answer initialize. */
    private static void letAnswer(HeldServer held) {
        try {
            Files.createFile(held.release());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Whether each of {@code held}'s processes is still running, in the order they started. */
    private static List<Boolean> alive(HeldServer held) throws IOException {
        return held.started().stream().map(pid -> ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isPresent())
                .toList();
    }

    /** The first method each process logged to {@code methods}, its lines {@code <pid> <method>}, in start order. */
    private static List<String> firstMethodOfEachProcess(Path methods) throws IOException {
        return List.copyOf(Files.readAllLines(methods).stream().map(line -> line.split(" ", 2))
                .collect(Collectors.toMap(p -> p[0], p -> p[1], (first, _) -> first, LinkedHashMap::new))
                .values());
    }

    /** Runs {@code body}, then puts back the boot's first-connect futures, a process-global {@code startAll} replaces. */
    private static void keepingTheBootsFirstConnects(ThrowingAction body) throws Exception {
        var field = McpConnectionManager.class.getDeclaredField("startupConnectFutures");
        field.setAccessible(true);
        var boots = field.get(null);
        try {
            body.run();
        } finally {
            field.set(null, boots);
        }
    }

    // ==================== fixtures ====================

    /** JCLAW-288: shared fixture-file writer used by the synchronous-first-attempt
     *  tests so the body of each test only carries the env vars + script. */
    private Path writeFixture(String name, String script) throws IOException {
        var path = Files.createTempFile("mcp-cm-" + name + "-", ".js");
        Files.writeString(path, script);
        path.toFile().deleteOnExit();
        return path;
    }

    private McpServer seedStdioServer(String name, String script) throws IOException {
        return seedStdioServer(name, script, false);
    }

    private McpServer seedStdioServer(String name, String script, boolean requiresApproval) throws IOException {
        var path = Files.createTempFile("mcp-srv-" + name + "-", ".js");
        Files.writeString(path, script);
        path.toFile().deleteOnExit();
        var cfg = new JsonObject();
        cfg.addProperty("command", "node");
        var args = new JsonArray();
        args.add(path.toString());
        cfg.add("args", args);
        return seedServer(name, McpServer.Transport.STDIO, cfg.toString(), requiresApproval);
    }

    private McpServer seedServer(String name, McpServer.Transport transport, String cfgJson) {
        return seedServer(name, transport, cfgJson, false);
    }

    private McpServer seedServer(String name, McpServer.Transport transport, String cfgJson,
                                 boolean requiresApproval) {
        return Tx.run(() -> {
            var srv = new McpServer();
            srv.name = name;
            srv.enabled = true;
            srv.transport = transport;
            srv.configJson = cfgJson;
            srv.requiresApproval = requiresApproval;
            srv.save();
            return srv;
        });
    }

    private static Agent seedAgent(String name) {
        var a = new Agent();
        a.name = name;
        a.modelProvider = "openrouter";
        a.modelId = "gpt-4.1";
        a.enabled = true;
        a.save();
        return a;
    }

    private void awaitState(String name, McpServer.Status target, long maxSeconds) {
        AwaitFixture.await().atMost(Duration.ofSeconds(maxSeconds)).untilAsserted(() -> assertEquals(target,
                McpConnectionManager.status(name), () -> name + "'s state (lastError="
                        + McpConnectionManager.lastError(name) + ")"));
    }

    /** {@code category} events naming server {@code name} that any thread logs while {@code action} runs,
     *  in record order, polled until one exists — empty if none arrive in time. */
    private static List<EventLogger.Captured> captureServerEvents(String category, String name, long maxSeconds,
            InterruptibleAction action) {
        return EventLogger.captureMatchingForTest(
                e -> e.category().equals(category) && e.message().contains("'" + name + "'"),
                live -> {
                    try {
                        action.run();
                        AwaitFixture.await().atMost(Duration.ofSeconds(maxSeconds)).until(() -> !live.isEmpty());
                    } catch (InterruptedException e) {
                        throw new RuntimeException(e);
                    }
                });
    }

    private interface InterruptibleAction {
        void run() throws InterruptedException;
    }

    private static boolean toolRegistered(String name) {
        return ToolRegistry.listTools().stream().anyMatch(t -> t.name().equals(name));
    }

    private static boolean nodeAvailable() {
        try {
            var p = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            return p.waitFor(Duration.ofSeconds(2)) && p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }
}
