import agents.ToolRegistry;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import mcp.McpClient;
import mcp.McpConnectionManager;
import mcp.McpException;
import mcp.jsonrpc.JsonRpc;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import models.Config;
import models.McpServer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConfigService;
import services.EventLogger;
import services.McpServerService;
import services.OperatorAlerts;
import services.Tx;
import utils.AppClock;
import utils.CircuitBreakers;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * JCLAW-1443 through {@link McpConnectionManager}: the per-server protocol setting, the automatic
 * fallback to the handshake, and a modern HTTP server that stops answering 2026-07-28.
 *
 * <p>The stdio fixture behaves like the two dual-era servers the JCLAW-1441 spike measured: the
 * first request a process answers fixes its era, so a process that answered discovery refuses
 * {@code initialize} with -32022, and a fresh one opened with {@code initialize} accepts it. Each
 * process logs {@code <pid> <method>} to {@code MCP_LOG}, so a test reads which process was sent what.
 * Skipped when {@code node} is not on PATH.
 */
class McpProtocolFallbackTest extends UnitTest {

    private static final String DUAL_ERA_FIXTURE = """
            const fs = require('fs');
            const readline = require('readline');
            const SCENARIO = process.env.SCENARIO || '';
            let era = null;
            let held = null;
            const rl = readline.createInterface({ input: process.stdin, terminal: false });
            rl.on('line', (line) => {
              if (!line.trim()) return;
              let m;
              try { m = JSON.parse(line); } catch (e) { return; }
              fs.appendFileSync(process.env.MCP_LOG, process.pid + ' ' + (m.method || 'reply') + '\\n');
              if (m.id === undefined || !m.method) return;
              const modern = !!(m.params && m.params._meta
                  && m.params._meta['io.modelcontextprotocol/protocolVersion'] === '2026-07-28');
              if (m.method === 'server/discover') {
                if (SCENARIO.includes('silent-probe')) return;
                era = era || 'modern';
                const discovered = () => ok(m, { supportedVersions: ['2026-07-28'], capabilities: { tools: {} },
                                                 serverInfo: { name: 'dual', version: '1' } });
                // A reconnect's: answered once the refused call has opened its handshake.
                return SCENARIO.includes('reconnect-held') && logged('server/discover') > 1
                    ? when(() => logged('initialize') > 0, discovered) : discovered();
              }
              if (m.method === 'initialize') {
                if (era === 'modern') return err(m, -32022, 'Unsupported protocol version', { supported: ['2026-07-28'] });
                if (SCENARIO.includes('handshake-broken')) return err(m, -32603, 'handshake broken');
                if (SCENARIO.includes('handshake-dies')) {
                  const die = () => process.stderr.write('no handshake here\\n', () => process.exit(3));
                  return SCENARIO.includes('handshake-held') ? whenReleased(die) : die();
                }
                era = 'handshake';
                const reply = () => ok(m, { protocolVersion: '2025-06-18', capabilities: { tools: {} },
                                            serverInfo: { name: 'dual', version: '1' } });
                return SCENARIO.includes('handshake-held') ? whenReleased(reply) : reply();
              }
              if (era === 'modern' && !modern) return err(m, -32020, 'header mismatch');
              if (m.method === 'tools/list') {
                if (era === 'modern' && SCENARIO.includes('modern-tools-fail')) return err(m, -32603, 'tools broke');
                return ok(m, { tools: [{ name: 'echo', inputSchema: { type: 'object' } }] });
              }
              if (m.method === 'tools/call') {
                const name = m.params.name;
                if (era === 'modern' && name === 'mismatch') {
                  err(m, -32020, 'header mismatch');
                  // An empty write's callback runs once the refusal ahead of it has gone out.
                  if (SCENARIO.includes('refuser-dies')) process.stdout.write('', () => process.exit(0));
                  return;
                }
                if (era === 'modern' && name === 'mismatch-pair') {
                  // Held until a second arrives, so both refusals land before either fallback runs.
                  if (!held) { held = m; return; }
                  err(held, -32020, 'header mismatch');
                  return err(m, -32020, 'header mismatch');
                }
                if (name === 'needs') return err(m, -32021, 'missing capability', { requiredCapabilities: { elicitation: {} } });
                return ok(m, { content: [{ type: 'text', text: era + ':' + name }] });
              }
              return err(m, -32601, 'Method not found');
            });
            if (SCENARIO.includes('slow-exit')) {
              // Outlives its closed input, and by no more than this when a failing test never stops it.
              setTimeout(() => process.exit(0), 30000);
              process.on('SIGTERM', () => setTimeout(() => process.exit(0), 700));
            }
            function ok(m, result) { send({ jsonrpc: '2.0', id: m.id, result }); }
            function err(m, code, message, data) {
              send({ jsonrpc: '2.0', id: m.id, error: data ? { code, message, data } : { code, message } });
            }
            function send(obj) { process.stdout.write(JSON.stringify(obj) + '\\n'); }
            function whenReleased(f) { when(() => fs.existsSync(process.env.RELEASE), f); }
            function when(ready, f) {
              if (ready()) return f();
              setTimeout(() => when(ready, f), 20);
            }
            function logged(method) {
              return fs.readFileSync(process.env.MCP_LOG, 'utf8').split('\\n').filter((l) => l.endsWith(' ' + method)).length;
            }
            """;

    private final List<Path> temps = new ArrayList<>();
    private Path log;
    /** Once it exists, a handshake the {@code handshake-held} scenario holds is answered. */
    private Path released;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH; skipping");
        // Real stdio servers, fenced on a host with a sandbox and refused on one without (JF-396): the fence is
        // McpServerFenceTest's to test, these the MCP machinery's.
        ShellSandboxDefaults.resetUnconfined();
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ToolRegistryFixture.publishForTest(List.of());
        McpConnectionManager.setBackoff(50, 200);
        McpConnectionManager.setFirstAttemptRequestTimeout(Duration.ofSeconds(10));
        log = temp("mcp-log-", ".txt");
        released = log.resolveSibling(log.getFileName() + ".released");
        temps.add(released);
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            McpConnectionManager.failProtocolSwitchWritesForTest(false);
            McpConnectionManager.failAllowlistSyncsForTest(false);
            McpConnectionManager.shutdown();
            EventLogger.clear();
            McpConnectionManager.setBackoff(1_000, 30_000);
            McpConnectionManager.setFirstAttemptRequestTimeout(Duration.ofMinutes(2));
            for (var p : temps) Files.deleteIfExists(p);
            ToolRegistryFixture.release();
        } finally {
            ShellSandboxDefaults.reset();
        }
    }

    // ==================== the setting ====================

    @Test
    void aServerFromBeforeTheSettingReadsAutomaticAndIsProbed() throws Exception {
        var server = seed("legacy", "", McpServer.Protocol.AUTOMATIC);
        Tx.run(() -> JPA.em().createQuery("UPDATE McpServer s SET s.protocol = NULL WHERE s.id = :id")
                .setParameter("id", server.id).executeUpdate());
        var row = reload(server.id);
        assertNull(row.protocol, "precondition: the column is empty, as on a row from before it existed");
        assertEquals(McpServer.Protocol.AUTOMATIC, row.protocolSetting());
        assertEquals("AUTOMATIC", McpServerService.View.of(row).protocol());

        McpConnectionManager.connect(row);
        awaitState("legacy", McpServer.Status.CONNECTED);
        assertEquals("server/discover", processes().getFirst().methods().getFirst());
        await(() -> "2026-07-28".equals(column(server.id, "protocolVersion")), "the detected version is stored");
        assertEquals(2, McpServerService.View.of(reload(server.id)).protocolGeneration());
    }

    @Test
    void switchingAConnectedServerToHandshakeStartsANewProcessOpenedWithInitialize() throws Exception {
        var server = seed("switch", "", McpServer.Protocol.AUTOMATIC);
        McpConnectionManager.connect(server);
        awaitState("switch", McpServer.Status.CONNECTED);
        assertEquals("modern:echo", McpConnectionManager.callTool("switch", "echo", new JsonObject()).content());

        server.protocol = McpServer.Protocol.HANDSHAKE;
        McpServerService.syncRuntime(server);
        awaitState("switch", McpServer.Status.CONNECTED);

        assertEquals("handshake:echo", McpConnectionManager.callTool("switch", "echo", new JsonObject()).content());
        var procs = processes();
        assertEquals(2, procs.size(), procs.toString());
        assertEquals("initialize", procs.getLast().methods().getFirst());
        assertFalse(procs.getLast().methods().contains("server/discover"));
    }

    @Test
    void testConnectionProbesAServerSetToHandshakeAndLeavesItsConnectionAlone() throws Exception {
        var server = seed("tested", "", McpServer.Protocol.HANDSHAKE);
        McpConnectionManager.connect(server);
        awaitState("tested", McpServer.Status.CONNECTED);

        var result = McpServerService.testConnection(server);

        assertTrue(result.success(), result.message());
        assertTrue(result.offersModern(), result.message());
        assertEquals("2026-07-28", result.protocolVersion());
        assertTrue(result.message().contains("Connected over MCP v2. "), result.message());
        assertTrue(result.message().contains("offers MCP v2"), result.message());
        assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status("tested"));
        assertEquals("handshake:echo", McpConnectionManager.callTool("tested", "echo", new JsonObject()).content());
        assertEquals("HANDSHAKE", column(server.id, "protocol"));
    }

    // ==================== automatic fallback ====================

    @Test
    void aFailedFirstModernToolsListFallsBackToTheHandshakeAndSwitchesTheSetting() throws Exception {
        var server = seed("fallback", "modern-tools-fail", McpServer.Protocol.AUTOMATIC);
        var events = new AtomicReference<List<EventLogger.Captured>>();
        var alerts = OperatorAlerts.captureMcpAlertsForTest(() -> events.set(protocolEvents("fallback", () -> {
            McpConnectionManager.connect(server);
            awaitState("fallback", McpServer.Status.CONNECTED);
        })));

        assertEquals("handshake:echo", McpConnectionManager.callTool("fallback", "echo", new JsonObject()).content());
        assertEquals(1, events.get().size(), events.get().toString());
        assertEquals("WARN", events.get().getFirst().level());
        assertEquals(1, alerts.size(), alerts.toString());
        assertTrue(alerts.getFirst().contains("'fallback'"), alerts.getFirst());
        assertEquals("HANDSHAKE", column(server.id, "protocol"));
        assertNotNull(column(server.id, "protocolSwitchedAt"));
        assertTrue(String.valueOf(column(server.id, "protocolSwitchReason")).contains("tools/list"));
        assertEquals("2025-06-18", column(server.id, "protocolVersion"));
        var procs = processes();
        assertEquals(List.of("server/discover", "tools/list"), procs.getFirst().methods());
        assertEquals("initialize", procs.getLast().methods().getFirst());
    }

    @Test
    void whenTheHandshakeFailsTooTheSettingStaysAutomatic() throws Exception {
        var server = seed("broken", "modern-tools-fail,handshake-broken", McpServer.Protocol.AUTOMATIC);
        var events = new AtomicReference<List<EventLogger.Captured>>();
        var alerts = OperatorAlerts.captureMcpAlertsForTest(() -> events.set(protocolEvents("broken", () -> {
            McpConnectionManager.connect(server);
            awaitState("broken", McpServer.Status.ERROR);
        })));

        assertTrue(Objects.requireNonNull(McpConnectionManager.lastError("broken")).contains("handshake broken"),
                McpConnectionManager.lastError("broken"));
        assertEquals("AUTOMATIC", column(server.id, "protocol"));
        assertNull(column(server.id, "protocolSwitchedAt"));
        assertEquals(List.of(), events.get());
        assertEquals(List.of(), alerts);
        // The ordinary backoff runs, and each retry probes again.
        await(() -> processes().size() >= 4, "the backoff must retry");
        assertEquals("server/discover", processes().get(2).methods().getFirst());
    }

    @Test
    void aCallRefusedWithMinus32020FailsWithTryAgainAndTheNextGoesOverTheHandshake() throws Exception {
        var server = seed("mismatch", "", McpServer.Protocol.AUTOMATIC);
        McpConnectionManager.connect(server);
        awaitState("mismatch", McpServer.Status.CONNECTED);

        var events = new AtomicReference<List<EventLogger.Captured>>();
        var thrown = new AtomicReference<McpException>();
        var noArgs = new JsonObject();
        var alerts = OperatorAlerts.captureMcpAlertsForTest(() -> events.set(protocolEvents("mismatch", () ->
                thrown.set(assertThrows(McpException.class,
                        () -> McpConnectionManager.callTool("mismatch", "mismatch", noArgs))))));

        assertTrue(thrown.get().getMessage().contains("try it again"), thrown.get().getMessage());
        assertTrue(thrown.get().getMessage().contains("switched it to the Handshake protocol"), thrown.get().getMessage());
        assertEquals("handshake:echo", McpConnectionManager.callTool("mismatch", "echo", new JsonObject()).content());
        assertEquals(1, events.get().size(), events.get().toString());
        assertEquals(1, alerts.size());
        assertEquals("HANDSHAKE", column(server.id, "protocol"));
        assertEquals("tools/call", processes().getFirst().methods().getLast(), "the refused call is not replayed");
    }

    @Test
    void aSwitchInACallersTransactionThatRollsBackIsStillSaved() throws Exception {
        var server = seed("rolledback", "", McpServer.Protocol.AUTOMATIC);
        McpConnectionManager.connect(server);
        awaitState("rolledback", McpServer.Status.CONNECTED);
        await(() -> "2026-07-28".equals(column(server.id, "protocolVersion")),
                "precondition: the connect stored its version");

        var noArgs = new JsonObject();
        var before = realNow();
        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            assertThrows(McpException.class, () -> McpConnectionManager.callTool("rolledback", "mismatch", noArgs));
            throw new IllegalStateException("the caller's transaction rolls back");
        }));
        var after = realNow();

        assertEquals("the caller's transaction rolls back", thrown.getMessage());
        assertEquals("HANDSHAKE", column(server.id, "protocol"));
        assertBetween(before, (Instant) column(server.id, "protocolSwitchedAt"), after);
        assertEquals("2025-06-18", column(server.id, "protocolVersion"));
    }

    @Test
    void theSwitchTimeFollowsTheCallersClockWhenItHoldsNoTransaction() throws Exception {
        var plain = seed("plain", "", McpServer.Protocol.AUTOMATIC);
        var held = seed("held", "", McpServer.Protocol.AUTOMATIC);
        McpConnectionManager.connect(plain);
        McpConnectionManager.connect(held);
        awaitState("plain", McpServer.Status.CONNECTED);
        awaitState("held", McpServer.Status.CONNECTED);
        var t0 = Instant.parse("2026-01-02T03:04:05Z");
        var clock = Clock.fixed(t0, ZoneOffset.UTC);

        var noArgs = new JsonObject();
        AppClock.runWith(clock, () -> assertThrows(McpException.class,
                () -> McpConnectionManager.callTool("plain", "mismatch", noArgs)));
        var before = realNow();
        AppClock.runWith(clock, () -> Tx.run(() -> assertThrows(McpException.class,
                () -> McpConnectionManager.callTool("held", "mismatch", noArgs))));
        var after = realNow();

        assertEquals("HANDSHAKE", column(plain.id, "protocol"));
        assertEquals(t0, column(plain.id, "protocolSwitchedAt"));
        assertEquals("HANDSHAKE", column(held.id, "protocol"));
        // A caller's transaction sends the write to a thread of its own, which the clock binding does not reach.
        assertBetween(before, (Instant) column(held.id, "protocolSwitchedAt"), after);
    }

    @Test
    void aSwitchThatCannotBeSavedIsLoggedAndAlertedAndTheCallStillGetsTheSwitchedFailure() throws Exception {
        assertUnsavedSwitch("unsaved", false);
    }

    @Test
    void aSwitchThatCannotBeSavedInACallersTransactionIsLoggedAndAlertedAndTheCallStillGetsTheSwitchedFailure()
            throws Exception {
        assertUnsavedSwitch("unsaved-held", true);
    }

    @Test
    void anAllowlistSyncThatFailsInACallersTransactionIsLoggedAndLeavesTheCallersWritesToCommit() throws Exception {
        var name = "unsynced-held";
        var server = seed(name, "", McpServer.Protocol.AUTOMATIC);
        McpConnectionManager.connect(server);
        awaitState(name, McpServer.Status.CONNECTED);
        var databaseFailure = assertThrows(RuntimeException.class, () -> Tx.run(() -> JPA.em()
                .createNativeQuery("SELECT * FROM mcp_allowlist_unsyncable_in_test").getResultList())).getMessage();
        var callersKey = "jf1084.allowlist-sync." + System.nanoTime();

        List<EventLogger.Captured> logged;
        McpConnectionManager.failAllowlistSyncsForTest(true);
        try {
            // The switch to the handshake republishes the server's tools inside the tool call's caller's transaction.
            logged = EventLogger.captureMatchingForTest(
                    e -> e.category().equals("MCP_TOOL_REGISTER") && e.message().contains("'" + name + "'"),
                    _ -> Tx.run(() -> {
                        var noArgs = new JsonObject();
                        assertThrows(McpException.class, () -> McpConnectionManager.callTool(name, "mismatch", noArgs));
                        ConfigService.set(callersKey, "kept");
                    }));
        } finally {
            McpConnectionManager.failAllowlistSyncsForTest(false);
        }

        assertEquals(List.of("WARN Allowlist sync failed for '" + name + "': " + databaseFailure),
                logged.stream().map(e -> e.level() + " " + e.message()).toList());
        assertEquals("kept", Tx.run(() -> {
            var config = Config.findByKey(callersKey);
            return config == null ? null : config.value;
        }), "the failed sync left the caller's transaction to commit");
    }

    private void assertUnsavedSwitch(String name, boolean inCallersTransaction) throws Exception {
        var server = seed(name, "", McpServer.Protocol.AUTOMATIC);
        // The status reads CONNECTED before the connected line is logged, and the capture below must not catch that line.
        McpConnectionManager.connectAndAwait(server).get(20, TimeUnit.SECONDS);
        awaitState(name, McpServer.Status.CONNECTED);
        await(() -> "2026-07-28".equals(column(server.id, "protocolVersion")),
                "precondition: the connect stored its version");
        var databaseFailure = EventLogger.rootCause(assertThrows(RuntimeException.class, () -> Tx.run(() -> JPA.em()
                .createNativeQuery("SELECT * FROM mcp_protocol_switch_unwritable_in_test").getResultList())));

        var thrown = new AtomicReference<McpException>();
        var logged = new AtomicReference<List<EventLogger.Captured>>();
        List<String> alerts;
        McpConnectionManager.failProtocolSwitchWritesForTest(true);
        try {
            alerts = OperatorAlerts.captureMcpAlertsForTest(() -> logged.set(EventLogger.captureMatchingForTest(
                    e -> e.category().equals("MCP_CONNECT") && e.message().contains("'" + name + "'"),
                    _ -> {
                        var noArgs = new JsonObject();
                        Runnable call = () -> thrown.set(assertThrows(McpException.class,
                                () -> McpConnectionManager.callTool(name, "mismatch", noArgs)));
                        if (inCallersTransaction) Tx.run(call);
                        else call.run();
                    })));
        } finally {
            McpConnectionManager.failProtocolSwitchWritesForTest(false);
        }

        var reason = "a request was refused for a header mismatch (-32020)";
        assertEquals(List.of("WARN MCP server '" + name + "' moved to the Handshake protocol, but saving the move"
                        + " failed, so it holds only until JClaw restarts and the server then starts on Automatic"
                        + " again: " + databaseFailure),
                logged.get().stream().map(e -> e.level() + " " + e.message()).toList());
        assertEquals(List.of("JClaw alert: MCP server '" + name + "' was moved to the Handshake protocol: " + reason
                + ". It stays there until its Protocol is set back to Automatic on the MCP Servers page."), alerts);
        assertEquals("MCP server '" + name + "' refused this call over MCP v2 (" + reason + "), so JClaw switched it"
                + " to the Handshake protocol. The call was not retried: try it again.", thrown.get().getMessage());
        assertEquals("AUTOMATIC", column(server.id, "protocol"), "the failed write saved neither update");
        assertNull(column(server.id, "protocolSwitchedAt"));
        assertEquals("2026-07-28", column(server.id, "protocolVersion"));
        assertEquals("handshake:echo", McpConnectionManager.callTool(name, "echo", new JsonObject()).content(),
                "the move holds in memory: the tools are republished over the handshake");
    }

    /** The first refusal's handshake fails and tears the connection down; the second finds it gone. */
    @Test
    void aRefusedCallWhoseConnectionWasAlreadyReplacedDoesNotClaimASwitch() throws Exception {
        var server = seed("replaced", "handshake-broken", McpServer.Protocol.AUTOMATIC);
        McpConnectionManager.connect(server);
        awaitState("replaced", McpServer.Status.CONNECTED);

        var messages = new CopyOnWriteArrayList<String>();
        var calls = new ArrayList<Thread>();
        IntStream.range(0, 2).forEach(_ -> {
            var noArgs = new JsonObject();
            calls.add(Thread.ofVirtual().start(() -> messages.add(assertThrows(McpException.class,
                    () -> McpConnectionManager.callTool("replaced", "mismatch-pair", noArgs)).getMessage())));
        });
        for (var t : calls) t.join(TimeUnit.SECONDS.toMillis(20));

        assertEquals(2, messages.size(), messages.toString());
        assertEquals(1, messages.stream().filter(m -> m.contains("the handshake failed too")).count(), messages.toString());
        assertEquals(1, messages.stream().filter(m -> m.contains("on a connection JClaw has since replaced")
                && m.contains("try it again")).count(), messages.toString());
        assertTrue(messages.stream().noneMatch(m -> m.contains("switched it to the Handshake")), messages.toString());
        assertEquals("AUTOMATIC", column(server.id, "protocol"));
    }

    /**
     * The dead handshake's own disconnect is handled while the call that opened it is closing the refused connection,
     * which takes that server 0.7 s. The teardown lock, held here, keeps it from being handled sooner.
     */
    @Test
    void aRefusedCallWhoseHandshakeDiesReconnectsTheServerOnce() throws Exception {
        var server = seed("dies-once", "handshake-dies,slow-exit", McpServer.Protocol.AUTOMATIC);
        McpConnectionManager.connect(server);
        awaitState("dies-once", McpServer.Status.CONNECTED);
        var refused = (McpClient) entryField("dies-once", "client");

        var noArgs = new JsonObject();
        var call = new FutureTask<>(() -> assertThrows(McpException.class,
                () -> McpConnectionManager.callTool("dies-once", "mismatch", noArgs)).getMessage());
        var caller = Thread.ofPlatform().daemon(true).unstarted(call);
        var teardownLock = entryField("dies-once", "teardownLock");
        synchronized (teardownLock) {
            caller.start();
            await(() -> refused.state() == McpClient.State.CLOSING || waitsFor(caller, teardownLock),
                    "the call closes the refused connection, or waits for the lock to");
        }

        assertEquals("MCP server 'dies-once' refused this call over MCP v2 (a request was refused for a header mismatch"
                + " (-32020)), and the handshake failed too: stdio EOF (exit 3)\nno handshake here",
                call.get(20, TimeUnit.SECONDS));
        assertReconnectedOnce("dies-once");
    }

    /** Told by the lock, not its owner: a monitor a virtual thread owns, as this test's may, reports no owner. */
    private static boolean waitsFor(Thread waiting, Object lock) {
        var info = ManagementFactory.getThreadMXBean().getThreadInfo(waiting.threadId());
        return info != null && info.getLockInfo() != null
                && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(lock);
    }

    private static Object entryField(String name, String field) throws ReflectiveOperationException {
        var connections = McpConnectionManager.class.getDeclaredField("connections");
        connections.setAccessible(true);
        var entry = Objects.requireNonNull(((Map<?, ?>) connections.get(null)).get(name));
        var value = entry.getClass().getDeclaredField(field);
        value.setAccessible(true);
        return Objects.requireNonNull(value.get(entry));
    }

    /** The refused connection died too, and its reconnect is up before the handshake fails. */
    @Test
    void aHandshakeThatFailsAfterTheServerWasReconnectedLeavesTheNewConnectionAlone() throws Exception {
        var server = seed("both-die", "handshake-dies,handshake-held,refuser-dies,reconnect-held", McpServer.Protocol.AUTOMATIC);
        McpConnectionManager.connect(server);
        awaitState("both-die", McpServer.Status.CONNECTED);

        var noArgs = new JsonObject();
        var call = CompletableFuture.supplyAsync(() -> assertThrows(McpException.class,
                        () -> McpConnectionManager.callTool("both-die", "mismatch", noArgs)).getMessage(),
                task -> Thread.ofVirtual().start(task));
        await(() -> processes().size() == 3 && McpConnectionManager.status("both-die") == McpServer.Status.CONNECTED,
                "the dead connection is replaced while the handshake is held");
        Files.createFile(released);

        var message = call.get(20, TimeUnit.SECONDS);
        assertTrue(message.endsWith("the handshake failed too: stdio EOF (exit 3)\nno handshake here"), message);
        assertReconnectedOnce("both-die");
    }

    /** The first connection, the refused call's handshake and one reconnect are all the processes there are. */
    private void assertReconnectedOnce(String name) throws Exception {
        await(() -> processes().size() >= 3 && McpConnectionManager.status(name) == McpServer.Status.CONNECTED,
                "the server is reconnected");
        // A second reconnect would start its process in this window: its backoff is 50 ms.
        AwaitFixture.await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertEquals(List.of("initialize", "server/discover", "server/discover"),
                        processes().stream().map(p -> p.methods().getFirst()).sorted().toList()));
        assertEquals(McpServer.Status.CONNECTED, McpConnectionManager.status(name));
        assertEquals("modern:echo", McpConnectionManager.callTool(name, "echo", new JsonObject()).content());
    }

    /**
     * The operator turns the server off while the handshake a refused call opened is unanswered, and the switch's save
     * waits on the row until that edit commits.
     */
    @Test
    void aFallbackWhoseConnectionAnEditStoppedClosesItsHandshakeAndClaimsNoSwitch() throws Exception {
        var name = "stopped";
        var server = seed(name, "handshake-held", McpServer.Protocol.AUTOMATIC);
        // The status reads CONNECTED before the connected line is logged, and the capture below must not catch that line.
        McpConnectionManager.connectAndAwait(server).get(20, TimeUnit.SECONDS);
        awaitState(name, McpServer.Status.CONNECTED);
        await(() -> "2026-07-28".equals(column(server.id, "protocolVersion")),
                "precondition: the connect stored its version");

        var answer = new AtomicReference<String>();
        var lines = new AtomicReference<List<String>>();
        var alerts = OperatorAlerts.captureMcpAlertsForTest(() -> lines.set(serverLines(name, () -> {
            var noArgs = new JsonObject();
            var call = CompletableFuture.supplyAsync(() -> assertThrows(McpException.class,
                            () -> McpConnectionManager.callTool(name, "mismatch", noArgs)).getMessage(),
                    task -> Thread.ofVirtual().start(task));
            await(() -> processes().size() == 2 && processes().getLast().methods().getFirst().equals("initialize"),
                    "the refused call opened its handshake");
            Tx.run(() -> {
                var row = Objects.requireNonNull(McpServerService.findByIdForUpdate(server.id));
                row.enabled = false;
                McpServerService.syncRuntime(row);
                Files.createFile(released);
                RaceFixture.awaitASessionWaitingOnThisTransaction();
                return null;
            });
            answer.set(call.get(20, TimeUnit.SECONDS));
        })));

        assertEquals("[code=-32020] a request was refused for a header mismatch (-32020)", answer.get(),
                "the refusal as it came, with no switch and no retry to offer for a server turned off");
        assertEquals(List.of("INFO Did not save the move to Handshake for MCP server 'stopped': its connection was"
                + " replaced or stopped after JClaw decided it"), lines.get());
        assertEquals(List.of(), alerts.stream().filter(a -> a.contains("'" + name + "'")).toList());
        assertNull(ToolRegistry.lookupTool(McpServer.toolName(name, "")), "no tools republished");
        assertEquals("AUTOMATIC", column(server.id, "protocol"));
        assertNull(column(server.id, "protocolSwitchedAt"));
        for (var p : processes()) {
            await(() -> ProcessHandle.of(Long.parseLong(p.pid())).filter(ProcessHandle::isAlive).isEmpty(),
                    "process " + p.pid() + " " + p.methods() + " was left running");
        }
    }

    /**
     * A connect's write an edit retiring the connection makes it skip: the server that leads to it, the request after
     * which the edit takes the row, and the change.
     */
    record Retired(String scenario, McpServer.Protocol protocol, Duration firstAttemptTimeout, String lockedAfter,
                   String change) {}

    static Stream<Named<Retired>> retiredWrites() {
        var ample = Duration.ofSeconds(10);
        return Stream.of(
                Named.of("move to Handshake", new Retired("modern-tools-fail,handshake-held",
                        McpServer.Protocol.AUTOMATIC, ample, "initialize", "the move to Handshake")),
                // The handshake after the probe's timeout has the same 1 s, too short to hold it for the edit.
                Named.of("probe timeout", new Retired("silent-probe", McpServer.Protocol.AUTOMATIC,
                        Duration.ofSeconds(1), "server/discover", "the probe timeout")),
                Named.of("CONNECTED status", new Retired("handshake-held", McpServer.Protocol.HANDSHAKE, ample,
                        "initialize", "status CONNECTED")));
    }

    /** The operator turns the server off while the connect's write waits on the row their edit holds. */
    @ParameterizedTest(name = "a connect whose {0} write an edit retired ends there")
    @MethodSource("retiredWrites")
    void aConnectWhoseWriteAnEditRetiredEndsThereWithItsProcessGoneAndNothingPublished(Retired write)
            throws Exception {
        var name = "retired";
        var server = seed(name, write.scenario(), write.protocol());
        McpConnectionManager.setFirstAttemptRequestTimeout(write.firstAttemptTimeout());

        var lines = serverLines(name, () -> {
            McpConnectionManager.connect(server);
            await(() -> processes().stream().anyMatch(p -> p.methods().contains(write.lockedAfter())),
                    "the connect sent " + write.lockedAfter());
            Tx.run(() -> {
                var row = Objects.requireNonNull(McpServerService.findByIdForUpdate(server.id));
                Files.createFile(released);
                RaceFixture.awaitASessionWaitingOnThisTransaction();
                row.enabled = false;
                McpServerService.syncRuntime(row);
                return null;
            });
            for (var p : processes()) {
                await(() -> ProcessHandle.of(Long.parseLong(p.pid())).filter(ProcessHandle::isAlive).isEmpty(),
                        "process " + p.pid() + " " + p.methods() + " was left running");
            }
        });

        assertEquals(List.of("INFO Did not save " + write.change() + " for MCP server 'retired': its connection was"
                + " replaced or stopped after JClaw decided it"), lines, "no other write and no connected line");
        assertNull(ToolRegistry.lookupTool(McpServer.toolName(name, "")), "no tools published");
        assertEquals(Optional.empty(), CircuitBreakers.find(McpConnectionManager.BREAKER_PREFIX + name),
                "the connect cleared no breaker");
        assertEquals("DISCONNECTED", column(server.id, "status"), "the operator's turn-off");
    }

    /** A row the connect cannot see, as one not yet committed, is no edit: its move to Handshake is still told. */
    @Test
    void aConnectThatFindsNoRowStillAnnouncesItsMoveToHandshakeAndConnects() throws Exception {
        var name = "no-row";
        var server = seed(name, "modern-tools-fail", McpServer.Protocol.AUTOMATIC);
        Tx.run(() -> {
            McpServer row = McpServer.findById(server.id);
            row.delete();
        });

        var lines = serverLines(name, () -> {
            // The status reads CONNECTED a few statements before the connected line is logged; the future completes after.
            McpConnectionManager.connectAndAwait(server).get(20, TimeUnit.SECONDS);
            awaitState(name, McpServer.Status.CONNECTED);
        });

        assertEquals(List.of("WARN MCP server 'no-row' moved to the Handshake protocol: the first tools/list over MCP v2"
                        + " failed: [code=-32603] tools/list failed: tools broke. It stays there until its Protocol is"
                        + " set back to Automatic.",
                "INFO MCP server 'no-row' connected over 2025-06-18 (1 tools)"), lines);
    }

    @Test
    void aCallRefusedForAMissingCapabilityFailsAlone() throws Exception {
        var server = seed("needs", "", McpServer.Protocol.AUTOMATIC);
        McpConnectionManager.connect(server);
        awaitState("needs", McpServer.Status.CONNECTED);

        var noArgs = new JsonObject();
        var ex = assertThrows(McpException.class, () -> McpConnectionManager.callTool("needs", "needs", noArgs));

        assertTrue(ex.getMessage().contains("elicitation"), ex.getMessage());
        assertEquals("modern:echo", McpConnectionManager.callTool("needs", "echo", new JsonObject()).content());
        assertEquals(1, processes().size(), "no reconnect");
        assertEquals("AUTOMATIC", column(server.id, "protocol"));
    }

    @Test
    void afterAFallbackAConnectSkipsTheProbeUntilTheSettingIsAutomaticAgain() throws Exception {
        var server = seed("after", "modern-tools-fail", McpServer.Protocol.AUTOMATIC);
        McpConnectionManager.connect(server);
        awaitState("after", McpServer.Status.CONNECTED);
        await(() -> "HANDSHAKE".equals(column(server.id, "protocol")), "the fallback switches the setting");

        var switched = reload(server.id);
        McpConnectionManager.connect(switched);
        awaitState("after", McpServer.Status.CONNECTED);
        assertEquals("initialize", processes().getLast().methods().getFirst(), "a switched server is not probed");

        var restored = reload(server.id);
        restored.protocol = McpServer.Protocol.AUTOMATIC;
        McpConnectionManager.connect(restored);
        // The fixture fails modern tools/list again, so the probe leads to another fallback.
        await(() -> processes().stream().filter(p -> p.methods().getFirst().equals("server/discover")).count() == 2,
                "setting it back to Automatic probes again");
    }

    // ==================== a modern HTTP server that stops answering 2026-07-28 ====================

    @Test
    void aModernHttpServerThatStartsAnsweringMinus32000IsDetectedAgain() throws Exception {
        var modernOn = new AtomicBoolean(true);
        var methods = new CopyOnWriteArrayList<String>();
        try (var http = new MockWebServer()) {
            http.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    var msg = JsonRpc.decode(request.getBody().utf8());
                    if (!(msg instanceof JsonRpc.Request r)) return new MockResponse.Builder().code(202).build();
                    methods.add(r.method());
                    var modern = "2026-07-28".equals(request.getHeaders().get("MCP-Protocol-Version"));
                    if (modern && !modernOn.get()) return rpc(400, r.id(), null, -32000);
                    return switch (r.method()) {
                        case "server/discover" -> rpc(200, r.id(), "{\"supportedVersions\":[\"2026-07-28\"]}", 0);
                        case "initialize" -> rpc(200, r.id(), "{\"protocolVersion\":\"2025-06-18\"}", 0);
                        case "tools/list" -> rpc(200, r.id(), "{\"tools\":[]}", 0);
                        default -> {
                            var name = ((JsonObject) Objects.requireNonNull(r.params())).get("name").getAsString();
                            yield name.equals("bad") ? rpc(400, r.id(), null, -32602)
                                    : rpc(200, r.id(), "{\"content\":[{\"type\":\"text\",\"text\":\""
                                            + (modern ? "modern" : "handshake") + "\"}]}", 0);
                        }
                    };
                }
            });
            http.start();
            var cfg = new JsonObject();
            cfg.addProperty("url", http.url("/mcp").toString());
            var server = seedRow("rollback", McpServer.Transport.HTTP, cfg.toString(), McpServer.Protocol.AUTOMATIC);
            McpConnectionManager.connect(server);
            awaitState("rollback", McpServer.Status.CONNECTED);
            assertEquals("modern", McpConnectionManager.callTool("rollback", "t", new JsonObject()).content());

            // A 400 carrying a standard code answers that one request.
            var noArgs = new JsonObject();
            var bad = assertThrows(McpException.class, () -> McpConnectionManager.callTool("rollback", "bad", noArgs));
            assertEquals(-32602, bad.code());
            assertEquals("modern", McpConnectionManager.callTool("rollback", "t", new JsonObject()).content());
            assertFalse(methods.contains("initialize"));

            modernOn.set(false);
            assertThrows(McpException.class, () -> McpConnectionManager.callTool("rollback", "t", noArgs));
            await(() -> methods.contains("initialize")
                    && McpConnectionManager.status("rollback") == McpServer.Status.CONNECTED, "the era is detected again");
            assertEquals("handshake", McpConnectionManager.callTool("rollback", "t", new JsonObject()).content());
            assertEquals("AUTOMATIC", column(server.id, "protocol"), "the probe decides; no setting changes");
        } finally {
            McpConnectionManager.stop("rollback");
        }
    }

    // ==================== schema ====================

    @Test
    void theNewColumnsAreNullableSoTheUpgradeSucceedsOnPopulatedRows() {
        var nullable = Tx.run(() -> JPA.em().createNativeQuery(
                "SELECT COLUMN_NAME, IS_NULLABLE FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME = 'MCP_SERVER'"
                        + " AND COLUMN_NAME IN ('PROTOCOL', 'PROTOCOL_VERSION', 'PROTOCOL_SWITCHED_AT',"
                        + " 'PROTOCOL_SWITCH_REASON', 'PROBE_TIMED_OUT_AT')").getResultList());
        assertEquals(5, nullable.size(), "all five columns exist");
        for (var row : nullable) {
            var cols = (Object[]) row;
            assertEquals("YES", cols[1], cols[0] + " must be nullable");
        }
    }

    // ==================== fixtures ====================

    private record Process(String pid, List<String> methods) {}

    /** Each fixture process and the methods it was sent, in spawn order. */
    private List<Process> processes() {
        var out = new ArrayList<Process>();
        try {
            for (var line : Files.readAllLines(log)) {
                var parts = line.split(" ", 2);
                var known = out.stream().filter(p -> p.pid().equals(parts[0])).findFirst();
                if (known.isPresent()) {
                    known.orElseThrow().methods().add(parts[1]);
                } else {
                    out.add(new Process(parts[0], new ArrayList<>(List.of(parts[1]))));
                }
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return out;
    }

    private McpServer seed(String name, String scenario, McpServer.Protocol protocol) throws IOException {
        var script = temp("mcp-dual-", ".js");
        Files.writeString(script, DUAL_ERA_FIXTURE);
        var cfg = new JsonObject();
        cfg.addProperty("command", "node");
        var args = new JsonArray();
        args.add(script.toString());
        cfg.add("args", args);
        var env = new JsonObject();
        env.addProperty("MCP_LOG", log.toString());
        env.addProperty("SCENARIO", scenario);
        env.addProperty("RELEASE", released.toString());
        cfg.add("env", env);
        return seedRow(name, McpServer.Transport.STDIO, cfg.toString(), protocol);
    }

    private static McpServer seedRow(String name, McpServer.Transport transport, String cfgJson,
                                     McpServer.Protocol protocol) {
        return Tx.run(() -> {
            var srv = new McpServer();
            srv.name = name;
            srv.enabled = true;
            srv.transport = transport;
            srv.configJson = cfgJson;
            srv.protocol = protocol;
            srv.save();
            return srv;
        });
    }

    private static McpServer reload(Long id) {
        return Tx.run(() -> McpServer.<McpServer>findById(id));
    }

    /** One column as stored, read with a query rather than through the entity cache. */
    private static Object column(Long id, String field) {
        var value = Tx.run(() -> JPA.em()
                .createQuery("SELECT s." + field + " FROM McpServer s WHERE s.id = :id")
                .setParameter("id", id).getSingleResult());
        return value instanceof Enum<?> e ? e.name() : value;
    }

    /** The system clock, read outside any test binding of {@link AppClock}. */
    private static Instant realNow() {
        return AppClock.now();
    }

    /** {@code actual} lies within {@code from} .. {@code to}, widened to the column's microseconds. */
    private static void assertBetween(Instant from, Instant actual, Instant to) {
        var low = from.truncatedTo(ChronoUnit.MICROS);
        var high = to.truncatedTo(ChronoUnit.MICROS).plus(1, ChronoUnit.MICROS);
        assertTrue(!actual.isBefore(low) && !actual.isAfter(high), actual + " is not within " + low + " .. " + high);
    }

    private Path temp(String prefix, String suffix) throws IOException {
        var p = Files.createTempFile(prefix, suffix);
        temps.add(p);
        return p;
    }

    private interface Body {
        void run() throws Exception;
    }

    private static List<EventLogger.Captured> protocolEvents(String name, Body body) {
        return EventLogger.captureMatchingForTest(
                e -> e.category().equals("MCP_PROTOCOL") && e.message().contains("'" + name + "'"),
                seen -> {
                    try {
                        body.run();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                    // A second switch, were there one, would land in this window.
                    AwaitFixture.await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(5))
                            .failFast("a second protocol switch", () -> seen.size() > 1)
                            .untilAsserted(() -> assertTrue(seen.size() <= 1, seen.toString()));
                });
    }

    /** The MCP_CONNECT and MCP_PROTOCOL lines naming server {@code name}, as {@code LEVEL message}, while body runs. */
    private static List<String> serverLines(String name, Body body) {
        return EventLogger.captureMatchingForTest(
                e -> (e.category().equals("MCP_CONNECT") || e.category().equals("MCP_PROTOCOL"))
                        && e.message().contains("'" + name + "'"),
                _ -> {
                    try {
                        body.run();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }).stream().map(e -> e.level() + " " + e.message()).toList();
    }

    private static void awaitState(String name, McpServer.Status target) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(target, McpConnectionManager.status(name),
                name + "'s lastError=" + McpConnectionManager.lastError(name)));
    }

    private static void await(BooleanSupplier cond, String why) {
        AwaitFixture.await().untilAsserted(() -> assertTrue(cond.getAsBoolean(), why));
    }

    private static MockResponse rpc(int code, Object id, @Nullable String result, int errorCode) {
        var body = result != null
                ? "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}"
                : "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":" + errorCode
                        + ",\"message\":\"Unsupported protocol version\"}}";
        return new MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build();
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
