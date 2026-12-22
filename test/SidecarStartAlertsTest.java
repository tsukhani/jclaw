import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.ConfigService;
import services.LocalSidecarDaemon;
import services.OperatorAlerts;
import utils.TestJvm;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JF-1054: the operator is told once when a sidecar fails to start and once when it starts again. Each test runs a
 * daemon of its own name, so the outage state {@link OperatorAlerts} keeps per name is the test's alone, and a
 * stand-in process in place of {@code uv run serve.py}.
 */
class SidecarStartAlertsTest extends UnitTest {

    private static final String FEATURE = "speech-to-text";
    private static final String UNTIL_IT_STARTS = ". Speech-to-text will fail until it starts.";
    private static final String MISSING_DIR = "sidecar/none-jf1054";
    private static final List<String> STAYS_UP = List.of("/bin/sh", "-c", "sleep 30");

    private final String standInDir = "tmp/test-sidecar-alerts-" + TestJvm.number();
    private String name;

    @BeforeEach
    void setup() throws IOException {
        name = "test sidecar " + System.nanoTime();
        var dir = new File(Play.applicationPath, standInDir);
        Files.createDirectories(dir.toPath());
        Files.writeString(new File(dir, "serve.py").toPath(), "");
    }

    @Test
    void aLaunchThatFailsSendsOneAlertNamingTheReasonAndTheFeature() throws Exception {
        var daemon = daemon(MISSING_DIR, freePort(), 5);
        var thrown = new AtomicReference<RuntimeException>();

        var sent = sentNaming(() -> thrown.set(startFailing(daemon, STAYS_UP)));

        assertEquals(scriptMissing(), thrown.get().getMessage(), "the caller still gets the failure");
        assertEquals(List.of(scriptMissingAlert()), sent);
    }

    @Test
    void aChildThatExitsWhileStartingIsAlertedWithTheLastLineItWroteToStderr() throws Exception {
        var daemon = daemon(standInDir, freePort(), 30);
        var thrown = new AtomicReference<RuntimeException>();

        var sent = sentNaming(() -> thrown.set(startFailing(daemon, exitsWithTorchMissing())));

        var exit = name + " exited during startup (exit 1) — check the logs";
        assertEquals(exit, thrown.get().getMessage(), "the caller's message is unchanged");
        assertEquals(List.of(new OperatorAlerts.Sent("JClaw alert: the " + name + " failed to start: " + exit
                + "; its last stderr line: ModuleNotFoundError: No module named 'torch'" + UNTIL_IT_STARTS, true)), sent);
    }

    @Test
    void aStartThatTimesOutIsAlertedWithTheTimeoutMessage() throws Exception {
        var daemon = daemon(standInDir, freePort(), 1);
        var thrown = new AtomicReference<RuntimeException>();
        try {
            var sent = sentNaming(() -> thrown.set(startFailing(daemon, STAYS_UP)));

            var timedOut = name + " did not become healthy within 1s — hint";
            assertEquals(timedOut, thrown.get().getMessage());
            assertEquals(List.of(new OperatorAlerts.Sent(
                    "JClaw alert: the " + name + " failed to start: " + timedOut + UNTIL_IT_STARTS, true)), sent);
        } finally {
            daemon.stop();
        }
    }

    @Test
    void retriesWithinOneOutageSendNothingMore() throws Exception {
        var missing = daemon(MISSING_DIR, freePort(), 5);
        var exits = daemon(standInDir, freePort(), 30);
        var cooldown = new AtomicReference<RuntimeException>();

        var sent = sentNaming(() -> {
            startFailing(missing, STAYS_UP);
            cooldown.set(startFailing(missing, STAYS_UP));
            startFailing(exits, exitsWithTorchMissing());
        });

        assertEquals(name + " recently failed to start (" + scriptMissing()
                + ") — retrying automatically in under a minute", cooldown.get().getMessage());
        assertEquals(List.of(scriptMissingAlert()), sent, "only the outage's first failure is announced");
    }

    @Test
    void aStartAfterAnAnnouncedOutageSendsOneUnmarkedRecovery() throws Exception {
        var missing = daemon(MISSING_DIR, freePort(), 5);
        var health = healthServer(new AtomicBoolean(true));
        var healthy = daemon(standInDir, health.getAddress().getPort(), 30);
        try {
            var sent = sentNaming(() -> {
                startFailing(missing, STAYS_UP);
                start(healthy, STAYS_UP);
                healthy.awaitHealthy();
            });

            assertEquals(List.of(scriptMissingAlert(), recovery()), sent, "a second healthy start ends no outage");
        } finally {
            healthy.stop();
            health.stop(0);
        }
    }

    @Test
    void aStartThatTimedOutAndCameUpLaterIsRecoveredByAManagersFastPath() throws Exception {
        var up = new AtomicBoolean(false);
        var health = healthServer(up);
        var slow = daemon(standInDir, health.getAddress().getPort(), 1);
        var missing = daemon(MISSING_DIR, freePort(), 5);
        try {
            var timedOut = sentNaming(() -> startFailing(slow, STAYS_UP));
            up.set(true);
            var fastPath = sentNaming(() -> assertTrue(slow.isHealthy("test-model"), "the fast path finds it up"));
            var after = sentNaming(() -> {
                assertTrue(slow.isHealthy(), "a second check ends no outage");
                startFailing(missing, STAYS_UP);
            });

            assertEquals(List.of(new OperatorAlerts.Sent("JClaw alert: the " + name + " failed to start: " + name
                    + " did not become healthy within 1s — hint" + UNTIL_IT_STARTS, true)), timedOut);
            assertEquals(List.of(recovery()), fastPath);
            assertEquals(List.of(scriptMissingAlert()), after, "the outage ended, so the next failure is a new one");
        } finally {
            slow.stop();
            health.stop(0);
        }
    }

    @Test
    void aStartAfterTheSidecarExitedOnItsOwnSendsNothing() throws Exception {
        var up = new AtomicBoolean(true);
        var health = healthServer(up);
        var daemon = daemon(standInDir, health.getAddress().getPort(), 30);
        var exited = new File(new File(Play.applicationPath, standInDir), "exited-" + System.nanoTime());
        try {
            var sent = sentNaming(() -> {
                start(daemon, List.of("/bin/sh", "-c", "sleep 1; exec touch \"$0\"", exited.getAbsolutePath()));
                awaitFile(exited);
                up.set(false);
                assertFalse(daemon.isHealthy(), "gone, as an idle exit leaves it");
                up.set(true);
                start(daemon, STAYS_UP);
            });

            assertEquals(List.of(), sent);
        } finally {
            daemon.stop();
            health.stop(0);
            Files.deleteIfExists(exited.toPath());
        }
    }

    @Test
    void aStartAStopCancelsSendsNothing() throws Exception {
        var daemon = daemon(standInDir, freePort(), 30);
        var thrown = new AtomicReference<RuntimeException>();

        var sent = sentNaming(() -> stopWhileStarting(daemon, thrown, false));

        assertEquals(name + " startup was canceled by a concurrent stop", thrown.get().getMessage());
        assertEquals(List.of(), sent);
    }

    /** The stop lands in the poll's last sleep, so only the check after the loop stands between it and a timeout alert. */
    @Test
    void aStopDuringTheLastPollIsACancellationNotATimeout() throws Exception {
        var daemon = daemon(standInDir, freePort(), 1);
        var thrown = new AtomicReference<RuntimeException>();

        var sent = sentNaming(() -> stopWhileStarting(daemon, thrown, true));

        assertEquals(name + " startup was canceled by a concurrent stop", thrown.get().getMessage());
        assertEquals(List.of(), sent);
    }

    /**
     * Starts {@code daemon} on a thread of its own and stops it once its child is published, or, given
     * {@code inThePollsSleep}, once the start sleeps between health polls.
     */
    private static void stopWhileStarting(LocalSidecarDaemon daemon, AtomicReference<RuntimeException> thrown,
                                          boolean inThePollsSleep) {
        var starter = Thread.ofPlatform().start(() -> thrown.set(startFailing(daemon, STAYS_UP)));
        AwaitFixture.await().untilAsserted(() -> assertTrue(daemon.hasProcess(), "the stand-in never started"));
        if (inThePollsSleep) {
            AwaitFixture.await().untilAsserted(() -> assertTrue(sleepingBetweenPolls(starter),
                    "the start never slept between health polls"));
        }
        daemon.stop();
        try {
            starter.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        assertFalse(starter.isAlive(), "the start must end once stopped");
    }

    /** Whether {@code starter} is in {@code awaitHealthy}'s own sleep, not in a call it makes, such as the health check. */
    private static boolean sleepingBetweenPolls(Thread starter) {
        if (starter.getState() != Thread.State.TIMED_WAITING) return false;
        return Arrays.stream(starter.getStackTrace())
                .filter(frame -> !frame.getClassName().startsWith("java.") && !frame.getClassName().startsWith("jdk."))
                .findFirst()
                .map(frame -> frame.getClassName().equals(LocalSidecarDaemon.class.getName())
                        && frame.getMethodName().equals("awaitHealthy"))
                .orElse(false);
    }

    private String scriptMissing() {
        return name + " script not found at "
                + new File(new File(Play.applicationPath, MISSING_DIR), "serve.py").getAbsolutePath();
    }

    private OperatorAlerts.Sent scriptMissingAlert() {
        return new OperatorAlerts.Sent(
                "JClaw alert: the " + name + " failed to start: " + scriptMissing() + UNTIL_IT_STARTS, true);
    }

    private OperatorAlerts.Sent recovery() {
        return new OperatorAlerts.Sent("JClaw: the " + name + " started again; speech-to-text will no longer fail.", false);
    }

    private static void awaitFile(File file) {
        AwaitFixture.await().untilAsserted(() -> assertTrue(file.exists(), "the stand-in never exited on its own"));
    }

    private LocalSidecarDaemon daemon(String sidecarDir, int port, int startupTimeoutS) {
        return new LocalSidecarDaemon(new LocalSidecarDaemon.Config(
                sidecarDir, "data/none", "test.sidecar.jf1054", port, startupTimeoutS,
                "test", "test-sidecar", name, FEATURE, "hint", RuntimeException::new));
    }

    /** A spawn and health wait as a manager runs them, with {@code command} standing in for the sidecar. */
    private static void start(LocalSidecarDaemon daemon, List<String> command) {
        LocalSidecarDaemon.callWithLaunchCommandForTest(command, () -> daemon.singleFlight(() -> {
            daemon.spawn("test-model", null);
            daemon.awaitHealthy();
            return null;
        }));
    }

    private static RuntimeException startFailing(LocalSidecarDaemon daemon, List<String> command) {
        try {
            start(daemon, command);
        } catch (RuntimeException e) {
            return e;
        }
        throw new AssertionError("the start was expected to fail");
    }

    /** Exits 1 as a sidecar missing a dependency does, its error followed by blank lines. */
    private static List<String> exitsWithTorchMissing() {
        return List.of("/bin/sh", "-c", "printf 'Traceback (most recent call last):\\n' >&2;"
                + " printf \"ModuleNotFoundError: No module named 'torch'\\n\\n   \\n\" >&2; exit 1");
    }

    /** The alerts naming this test's sidecar that {@code body} sends with a web destination set, put back after. */
    private List<OperatorAlerts.Sent> sentNaming(Runnable body) {
        var before = ConfigService.get(OperatorAlerts.KEY);
        ConfigService.set(OperatorAlerts.KEY, "web:" + Long.MAX_VALUE);
        try {
            return OperatorAlerts.captureSentForTest(body).stream().filter(s -> s.text().contains(name)).toList();
        } finally {
            if (before == null) ConfigService.delete(OperatorAlerts.KEY);
            else ConfigService.set(OperatorAlerts.KEY, before);
        }
    }

    private static int freePort() throws IOException {
        try (var s = new ServerSocket()) {
            s.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1);
            return s.getLocalPort();
        }
    }

    /** Answers {@code /health} with 200 while {@code up}, else 503, as a sidecar still loading does. */
    private static HttpServer healthServer(AtomicBoolean up) throws IOException {
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/health", exchange -> {
            var body = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(up.get() ? 200 : 503, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return server;
    }
}
