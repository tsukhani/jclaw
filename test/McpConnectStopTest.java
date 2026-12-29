import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import mcp.McpConnectionManager;
import models.Agent;
import models.McpServer;
import models.Message;
import models.TelegramBinding;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.McpServerService;
import services.OperatorAlerts;
import services.Tx;
import utils.AppClock;
import utils.CircuitBreakers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * An MCP server that keeps failing to connect is retried less and less often, and once it has failed
 * {@code mcp.stopAfterFailedConnects} connects in a row it is turned off, after an alert the operator has received
 * (JF-1063).
 */
class McpConnectStopTest extends UnitTest {

    private static final String ENOTFOUND = "getaddrinfo ENOTFOUND mcp.example.invalid";
    private static final String FAILS = "echo '" + ENOTFOUND + "' >&2; exit 1";
    private static final String ERROR = "stdio EOF (exit 1)\n" + ENOTFOUND;
    private static final String LOGGED_ERROR = "stdio EOF (exit 1)\\n" + ENOTFOUND;

    private @Nullable String priorLimit;
    private @Nullable String priorDestination;
    private final List<String> servers = new ArrayList<>();
    private final List<Path> files = new ArrayList<>();

    @BeforeEach
    void setUp() {
        // Real stdio servers, fenced on a host with a sandbox and refused on one without (JF-396).
        ShellSandboxDefaults.resetUnconfined();
        priorLimit = ConfigService.get(McpConnectionManager.STOP_AFTER_KEY);
        priorDestination = ConfigService.get(OperatorAlerts.KEY);
        ConfigService.delete(OperatorAlerts.KEY);
        McpConnectionManager.setBackoff(new McpConnectionManager.Backoff(20, 50, List.of(50L)));
    }

    @AfterEach
    void tearDown() throws IOException {
        for (var name : servers) McpConnectionManager.stop(name);
        McpConnectionManager.setBackoff(McpConnectionManager.Backoff.DEFAULT);
        restore(McpConnectionManager.STOP_AFTER_KEY, priorLimit);
        restore(OperatorAlerts.KEY, priorDestination);
        ShellSandboxDefaults.reset();
        for (var file : files) Files.deleteIfExists(file);
    }

    @Test
    void reconnectsWaitASecondDoublingToThirtyForTenAttemptsThenFiveFifteenAndSixtyMinutes() {
        var schedule = McpConnectionManager.Backoff.DEFAULT;
        assertEquals(List.of(0L, 1_000L, 16_000L, 30_000L, 30_000L, 300_000L, 900_000L, 3_600_000L, 3_600_000L),
                Stream.of(0, 1, 5, 6, 9, 10, 11, 12, 13).map(schedule::delayMillis).toList());
    }

    @Test
    void aServerFailingTheLimitInARowIsTurnedOffWithOneAlertAndNotStartedAgain() {
        ConfigService.set(McpConnectionManager.STOP_AFTER_KEY, "3");
        var server = seed(FAILS);
        var alerts = new ArrayList<String>();

        var lines = connectLines(server.name, _ -> alerts.addAll(alertsNaming(server.name, () -> {
            McpConnectionManager.connect(server);
            await(() -> !enabled(server), "the server is turned off");
            pause(500);  // ten backoffs: a fourth attempt would have been logged by now
        })));

        assertEquals(List.of(
                "MCP server '" + server.name + "' connect attempt 1 failed: " + LOGGED_ERROR,
                "MCP server '" + server.name + "' connect attempt 2 failed: " + LOGGED_ERROR,
                "MCP server '" + server.name + "' connect attempt 3 failed: " + LOGGED_ERROR,
                "MCP server '" + server.name + "' failed 3 connects in a row, so JClaw turned it off"), lines);
        assertEquals(List.of("JClaw alert: MCP server '" + server.name + "' failed 3 connects in a row (last error: "
                + ERROR + "), so it is turned off until it is turned back on on the MCP Servers page."), alerts);
        var row = reload(server);
        assertFalse(row.enabled);
        assertEquals(McpServer.Status.ERROR, row.status);
        assertEquals("JClaw turned this server off after it failed 3 connects in a row. The last one failed:\n"
                + ERROR, row.lastError);
        assertFalse(McpConnectionManager.connectedServerNames().contains(server.name));
    }

    @Test
    void aLastErrorTooLongForTheColumnKeepsItsEnd() {
        ConfigService.set(McpConnectionManager.STOP_AFTER_KEY, "1");
        var line = "0123456789".repeat(45);
        var server = seed("echo '" + line + "' >&2; exit 1");

        McpConnectionManager.connect(server);
        await(() -> !enabled(server), "the server is turned off");

        var head = "JClaw turned this server off after it failed 1 connect. The last one failed:";
        var expected = head + "\n…" + line.substring(line.length() - (McpServer.LAST_ERROR_MAX_CHARS - head.length() - 2));
        assertEquals(expected, reload(server).lastError);
        assertEquals(McpServer.LAST_ERROR_MAX_CHARS, expected.length());
    }

    @Test
    void theAlertKeepsTheEndOfALongError() {
        var error = "x".repeat(100) + "y".repeat(300);
        assertEquals("JClaw alert: MCP server 'big' failed 1 connect (last error: …" + "y".repeat(300)
                        + "), so it is turned off until it is turned back on on the MCP Servers page.",
                OperatorAlerts.mcpServerTurnedOffAlert("big", 1, error));
    }

    @Test
    void anUndeliveredAlertLeavesTheServerRetryingAndTheFirstDeliveredOneTurnsItOff() {
        ConfigService.set(McpConnectionManager.STOP_AFTER_KEY, "2");
        // Room between attempts to point the alerts elsewhere once the first one has failed.
        McpConnectionManager.setBackoff(new McpConnectionManager.Backoff(1_500, 1_500, List.of(1_500L)));
        var main = Tx.run(() -> {
            var found = Agent.findByName(Agent.MAIN_AGENT_NAME);
            return found != null ? found : AgentService.create(Agent.MAIN_AGENT_NAME, "openrouter", "gpt-4.1");
        });
        // With no bot the alert cannot be sent; a class before this one in the JVM may have bound main to one.
        Tx.run(() -> TelegramBinding.delete("agent = ?1", main));
        var conversation = Tx.run(() -> ConversationService.create(main, "web", "admin"));
        var unbound = "telegram:" + System.nanoTime();
        ConfigService.set(OperatorAlerts.KEY, unbound);
        var server = seed(FAILS);
        var alerts = new ArrayList<String>();

        var events = EventLogger.captureMatchingForTest(
                e -> e.message().contains("'" + server.name + "'") || e.message().contains(unbound),
                live -> alerts.addAll(alertsNaming(server.name, () -> {
                    McpConnectionManager.connect(server);
                    await(() -> live.stream().anyMatch(e -> e.category().equals(OperatorAlerts.CATEGORY)),
                            "the first alert fails to deliver");
                    assertTrue(enabled(server), "an alert no one received turns nothing off");
                    ConfigService.set(OperatorAlerts.KEY, "web:" + conversation.id);
                    await(() -> !enabled(server), "the server is turned off");
                    awaitTurnOffsLogged(live, 1);
                })));

        var turnedOff = "JClaw alert: MCP server '" + server.name + "' failed 3 connects in a row (last error: "
                + ERROR + "), so it is turned off until it is turned back on on the MCP Servers page.";
        assertEquals(List.of(turnedOff), contents(conversation.id));
        assertEquals(List.of(turnedOff.replace("failed 3 connects", "failed 2 connects"), turnedOff), alerts);
        assertEquals(List.of(
                "MCP server '" + server.name + "' connect attempt 1 failed: " + LOGGED_ERROR,
                "MCP server '" + server.name + "' connect attempt 2 failed: " + LOGGED_ERROR,
                "MCP server '" + server.name + "' connect attempt 3 failed: " + LOGGED_ERROR,
                "MCP server '" + server.name + "' failed 3 connects in a row, so JClaw turned it off"),
                events.stream().filter(e -> e.category().equals("MCP_CONNECT")).map(EventLogger.Captured::message)
                        .toList());
        assertEquals(1, events.stream().filter(e -> e.category().equals(OperatorAlerts.CATEGORY)).count());
        assertEquals("JClaw turned this server off after it failed 3 connects in a row. The last one failed:\n"
                + ERROR, reload(server).lastError);
    }

    @Test
    void turningOffAServerWhoseOutageWasAnnouncedBeforeARestartEndsItWithOnlyTheTurnOffAlert() {
        var main = Tx.run(() -> {
            var found = Agent.findByName(Agent.MAIN_AGENT_NAME);
            return found != null ? found : AgentService.create(Agent.MAIN_AGENT_NAME, "openrouter", "gpt-4.1");
        });
        var conversation = Tx.run(() -> ConversationService.create(main, "web", "admin"));
        ConfigService.set(OperatorAlerts.KEY, "web:" + conversation.id);
        var server = seed(FAILS);
        var breaker = McpConnectionManager.BREAKER_PREFIX + server.name;
        var record = OperatorAlerts.BREAKER_KEY_PREFIX + breaker;
        try {
            IntStream.range(0, 3).forEach(_ -> McpConnectionManager.breaker(server.name).recordFailure());
            CircuitBreakers.remove(breaker);
            OperatorAlerts.restartForTest();
            assertNotNull(ConfigService.entry(record), "control: the outage was announced and outlived the restart");
            ConfigService.set(McpConnectionManager.STOP_AFTER_KEY, "1");

            var sent = OperatorAlerts.captureSentForTest(() -> {
                McpConnectionManager.connect(server);
                await(() -> !enabled(server), "the server is turned off");
            }).stream().filter(s -> s.text().contains("'" + server.name + "'")).toList();

            assertEquals(List.of(new OperatorAlerts.Sent(OperatorAlerts.mcpServerTurnedOffAlert(server.name, 1, ERROR),
                    true)), sent);
            assertNull(ConfigService.entry(record));
            assertFalse(OperatorAlerts.outageAnnounced(breaker));
        } finally {
            CircuitBreakers.remove(breaker);
            ConfigService.delete(record);
            OperatorAlerts.restartForTest();
        }
    }

    @Test
    void aConnectThatSucceedsBeforeTheLimitStartsTheCountAgain() throws IOException {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH; skipping");
        ConfigService.set(McpConnectionManager.STOP_AFTER_KEY, "3");
        var count = tempFile("mcp-stop-count-", ".txt");
        var fixture = tempFile("mcp-stop-fixture-", ".js");
        Files.writeString(fixture, FIXTURE_SCRIPT);
        // Attempts 1 and 2 fail, 3 connects and exits, 4 and 5 fail, and 6 connects for good: without the reset
        // at 3, attempt 4 would be the third failure in a row.
        var server = seed("""
                n=$(( $(cat '%1$s' 2>/dev/null || echo 0) + 1 )); echo "$n" > '%1$s'
                case "$n" in
                  3) exec node '%2$s' dies ;;
                  1|2|4|5) echo '%3$s' >&2; exit 1 ;;
                  *) exec node '%2$s' ;;
                esac
                """.formatted(count, fixture, ENOTFOUND));

        var alerts = alertsNaming(server.name, () -> {
            McpConnectionManager.connect(server);
            await(() -> "6".equals(read(count)) && McpConnectionManager.status(server.name) == McpServer.Status.CONNECTED,
                    "the sixth attempt connects");
        });

        assertEquals(List.of(), alerts);
        assertTrue(enabled(server));
    }

    @Test
    void turningAServerBackOnStartsAFreshCount() {
        ConfigService.set(McpConnectionManager.STOP_AFTER_KEY, "2");
        var server = seed(FAILS);
        var alerts = new ArrayList<String>();

        var lines = connectLines(server.name, live -> alerts.addAll(alertsNaming(server.name, () -> {
            McpConnectionManager.connect(server);
            await(() -> !enabled(server), "the server is turned off");
            awaitTurnOffsLogged(live, 1);
            var row = Tx.run(() -> {
                McpServer found = McpServer.findById(server.id);
                found.enabled = true;
                found.save();
                return found;
            });
            McpServerService.syncRuntime(row);
            await(() -> !enabled(server), "the server is turned off again");
            awaitTurnOffsLogged(live, 2);
        })));

        var off = "MCP server '" + server.name + "' failed 2 connects in a row, so JClaw turned it off";
        var attempt = "MCP server '" + server.name + "' connect attempt %d failed: " + LOGGED_ERROR;
        assertEquals(List.of(attempt.formatted(1), attempt.formatted(2), off, attempt.formatted(1), attempt.formatted(2),
                off), lines);
        assertEquals(2, alerts.size());
    }

    @Test
    void aServerJClawTurnedOffReadsAsAnErrorWithItsReason() {
        ConfigService.set(McpConnectionManager.STOP_AFTER_KEY, "1");
        var server = seed(FAILS);

        McpConnectionManager.connect(server);
        await(() -> !enabled(server), "the server is turned off");

        var view = McpServerService.View.of(reload(server));
        assertEquals("ERROR", view.status());
        assertEquals("JClaw turned this server off after it failed 1 connect. The last one failed:\n" + ERROR,
                view.lastError());
    }

    @Test
    void aFailingServerTurnedOffByHandReadsAsDisconnected() {
        ConfigService.set(McpConnectionManager.STOP_AFTER_KEY, "0");
        var server = seed(FAILS);
        McpConnectionManager.connect(server);
        await(() -> reload(server).status == McpServer.Status.ERROR, "the connect fails");

        turnOffByHand(server);

        assertEquals("DISCONNECTED", McpServerService.View.of(reload(server)).status());
    }

    @Test
    void turningAServerBackOnClearsTheMarkSoALaterTurnOffByHandReadsAsDisconnected() {
        ConfigService.set(McpConnectionManager.STOP_AFTER_KEY, "1");
        var server = seed(FAILS);
        McpConnectionManager.connect(server);
        await(() -> !enabled(server), "the server is turned off");
        assertNotNull(reload(server).turnedOffAt);
        ConfigService.set(McpConnectionManager.STOP_AFTER_KEY, "0");

        var row = Tx.run(() -> {
            McpServer found = McpServer.findById(server.id);
            found.enabled = true;
            found.save();
            return found;
        });
        McpServerService.syncRuntime(row);
        assertNull(reload(server).turnedOffAt);
        turnOffByHand(server);

        assertEquals("DISCONNECTED", McpServerService.View.of(reload(server)).status());
    }

    @Test
    void aTurnedOffServerWithNoLiveEntryReadsAsAnErrorAsAfterARestart() {
        var marked = seedOff(AppClock.now());
        var byHand = seedOff(null);

        assertEquals(List.of("ERROR", "DISCONNECTED"),
                Stream.of(marked, byHand).map(s -> McpServerService.View.of(reload(s)).status()).toList());
        assertEquals("JClaw turned this server off.", McpServerService.View.of(reload(marked)).lastError());
    }

    @Test
    void aLimitOfZeroNeverTurnsAServerOff() {
        ConfigService.set(McpConnectionManager.STOP_AFTER_KEY, "0");
        var server = seed(FAILS);

        var alerts = alertsNaming(server.name, () -> EventLogger.captureMatchingForTest(
                e -> e.category().equals("MCP_CONNECT") && e.message().contains("'" + server.name + "' connect attempt"),
                live -> {
                    McpConnectionManager.connect(server);
                    await(() -> live.size() >= 12, "twelve attempts, two past the slow steps' start");
                }));

        assertEquals(List.of(), alerts);
        assertTrue(enabled(server));
    }

    @Test
    void aLimitThatIsNotAWholeNumberOfZeroOrMoreIsRefused() {
        var key = McpConnectionManager.STOP_AFTER_KEY;
        var refusal = key + " must be a whole number of failed connects; 0 never turns a server off.";
        ConfigService.set(key, "5");

        assertEquals(refusal, ConfigService.setWithSideEffects(key, "-1"));
        assertEquals(refusal, ConfigService.setWithSideEffects(key, "2.5"));
        assertEquals(refusal, ConfigService.setWithSideEffects(key, "twenty"));
        assertEquals("5", ConfigService.get(key));
        assertNull(ConfigService.setWithSideEffects(key, "0"));
        assertEquals("0", ConfigService.get(key));
        assertNull(ConfigService.setWithSideEffects(key, "1"));
        assertEquals("1", ConfigService.get(key));
    }

    @Test
    void anUnsetLimitTurnsAServerOffAtItsTwentiethFailedConnectInARow() {
        // The MCP Servers page, the user guide and application.conf all say 20 when the key is unset.
        ConfigService.delete(McpConnectionManager.STOP_AFTER_KEY);
        McpConnectionManager.setBackoff(new McpConnectionManager.Backoff(1, 1, List.of(1L)));
        var server = seed(FAILS);

        // Twenty-one lines: the twenty attempts and the turn-off, or, at any other limit, a line in their place.
        var lines = connectLines(server.name, live -> {
            McpConnectionManager.connect(server);
            AwaitFixture.await().atMost(Duration.ofSeconds(30)).until(() -> live.size() >= 21);
        });

        var attempt = "MCP server '" + server.name + "' connect attempt %d failed: " + LOGGED_ERROR;
        assertEquals(Stream.concat(IntStream.rangeClosed(1, 20).mapToObj(attempt::formatted),
                        Stream.of("MCP server '" + server.name + "' failed 20 connects in a row, so JClaw turned it off"))
                .toList(), lines);
        var row = reload(server);
        assertFalse(row.enabled);
        assertEquals("JClaw turned this server off after it failed 20 connects in a row. The last one failed:\n"
                + ERROR, row.lastError);
        assertFalse(McpConnectionManager.connectedServerNames().contains(server.name), "no entry is left to retry");
    }

    @Test
    void aConfiguredEnvValueTheServerPrintsIsMaskedInItsLastErrorEventAndAlert() {
        ConfigService.set(McpConnectionManager.STOP_AFTER_KEY, "1");
        var env = new JsonObject();
        env.addProperty("SERVER_SECRET", "s3cr3t-value-123");
        var server = seed("echo \"refused $SERVER_SECRET\" >&2; exit 1", env);
        var alerts = new ArrayList<String>();

        var lines = connectLines(server.name, live -> alerts.addAll(alertsNaming(server.name, () -> {
            McpConnectionManager.connect(server);
            AwaitFixture.await().atMost(Duration.ofSeconds(20)).until(() -> turnedOffLogged(live));
        })));

        var masked = "stdio EOF (exit 1)\nrefused [redacted]";
        assertEquals(List.of(
                "MCP server '" + server.name + "' connect attempt 1 failed: stdio EOF (exit 1)\\nrefused [redacted]",
                "MCP server '" + server.name + "' failed 1 connect, so JClaw turned it off"), lines);
        assertEquals(List.of("JClaw alert: MCP server '" + server.name + "' failed 1 connect (last error: " + masked
                + "), so it is turned off until it is turned back on on the MCP Servers page."), alerts);
        assertEquals("JClaw turned this server off after it failed 1 connect. The last one failed:\n" + masked,
                reload(server).lastError);
    }

    @Test
    void aServerTurnedOffAtItsFirstAttemptResolvesItsAwaiter() throws Exception {
        // At a limit of 1 the turn-off meets the first attempt's future still pending.
        ConfigService.set(McpConnectionManager.STOP_AFTER_KEY, "1");
        var server = seed(FAILS);

        var future = McpConnectionManager.connectAndAwait(server);

        // A cancelled future would end boot's wait for the other servers early.
        assertNull(future.get(10, TimeUnit.SECONDS), "resolved by the failure, not cancelled by the turn-off");
        assertTrue(McpConnectionManager.awaitFirstConnects(List.of(future), Duration.ofSeconds(1)));
        AwaitFixture.await().atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertFalse(enabled(server), "control: JClaw turned the server off"));
    }

    /** Whether the turn-off line, which is logged once its row write commits, is among {@code live}. */
    private static boolean turnedOffLogged(List<EventLogger.Captured> live) {
        return live.stream().anyMatch(e -> e.message().endsWith(", so JClaw turned it off"));
    }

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
                send({ jsonrpc: '2.0', id: m.id, result: { tools: [{ name: 'echo', description: 'Echo input',
                  inputSchema: { type: 'object', properties: { text: { type: 'string' } } } }] } });
              } else if (m.id !== undefined) {
                send({ jsonrpc: '2.0', id: m.id, error: { code: -32601, message: 'Method not found' } });
              }
            });
            function send(obj) { process.stdout.write(JSON.stringify(obj) + '\\n'); }
            if (process.argv[2] === 'dies') setTimeout(() => process.exit(0), 300);
            """;

    private McpServer seed(String script) {
        return seed(script, new JsonObject());
    }

    /** A server running {@code script}, with {@code env} as its configured environment. */
    private McpServer seed(String script, JsonObject env) {
        var name = "stop-" + UUID.randomUUID().toString().substring(0, 8);
        servers.add(name);
        var args = new JsonArray();
        args.add("-c");
        args.add(script);
        var cfg = new JsonObject();
        cfg.addProperty("command", "/bin/sh");
        cfg.add("args", args);
        if (!env.isEmpty()) cfg.add("env", env);
        return Tx.run(() -> {
            var srv = new McpServer();
            srv.name = name;
            srv.enabled = true;
            srv.transport = McpServer.Transport.STDIO;
            srv.configJson = cfg.toString();
            srv.save();
            return srv;
        });
    }

    /** A disabled row with no in-memory entry, holding ERROR as a failing server's row does. */
    private McpServer seedOff(@Nullable Instant turnedOffAt) {
        var server = seed(FAILS);
        return Tx.run(() -> {
            McpServer found = McpServer.findById(server.id);
            found.enabled = false;
            found.status = McpServer.Status.ERROR;
            found.lastError = "JClaw turned this server off.";
            found.turnedOffAt = turnedOffAt;
            found.save();
            return found;
        });
    }

    /** As the API does, in one transaction: save the row off, then stop its connection. */
    private static void turnOffByHand(McpServer server) {
        Tx.run(() -> {
            McpServer found = McpServer.findById(server.id);
            found.enabled = false;
            found.save();
            McpServerService.syncRuntime(found);
        });
    }

    private static McpServer reload(McpServer server) {
        return Tx.run(() -> (McpServer) McpServer.findById(server.id));
    }

    private static boolean enabled(McpServer server) {
        return reload(server).enabled;
    }

    /** The MCP_CONNECT lines naming {@code name} that any thread logs while {@code body} runs, given those so far. */
    private static List<String> connectLines(String name, Consumer<List<EventLogger.Captured>> body) {
        return EventLogger.captureMatchingForTest(
                        e -> e.category().equals("MCP_CONNECT") && e.message().contains("'" + name + "'"),
                        body)
                .stream().map(EventLogger.Captured::message).toList();
    }

    /** The turn-off logs its line after its row write commits, so a server reading off may not have logged it yet. */
    private void awaitTurnOffsLogged(List<EventLogger.Captured> live, long count) {
        await(() -> live.stream().filter(e -> e.message().endsWith(", so JClaw turned it off")).count() >= count,
                count + " turn-off line(s) are logged");
    }

    /** The MCP alerts naming {@code name} that any thread decides while {@code body} runs. */
    private static List<String> alertsNaming(String name, Runnable body) {
        return OperatorAlerts.captureMcpAlertsForTest(body).stream()
                .filter(a -> a.contains("MCP server '" + name + "'")).toList();
    }

    private static List<String> contents(long conversationId) {
        return Tx.run(() -> Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch()).stream()
                .map(m -> ((Message) m).content).toList();
    }

    private Path tempFile(String prefix, String suffix) throws IOException {
        var file = Files.createTempFile(prefix, suffix);
        files.add(file);
        return file;
    }

    private static @Nullable String read(Path file) {
        try {
            return Files.readString(file).strip();
        } catch (IOException _) {
            return null;
        }
    }

    private static void restore(String key, @Nullable String value) {
        if (value == null) ConfigService.delete(key);
        else ConfigService.set(key, value);
    }

    private void await(BooleanSupplier condition, String what) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("timed out waiting until " + what);
            pause(25);
        }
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
