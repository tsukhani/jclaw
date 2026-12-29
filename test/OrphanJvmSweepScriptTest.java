import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Runs jclaw.sh's {@code kill_orphan_jvms}, the sweep at the end of every prod stop, against real processes whose
 * command lines take the shapes the play1 fork gives its JVMs. Each test names a checkout path no real JVM carries,
 * so the sweep can reach only the processes the test started.
 */
class OrphanJvmSweepScriptTest extends UnitTest {

    private static final String EXITS_ON_SIGTERM = "trap 'exit 0' TERM; while :; do sleep 0.1; done";
    private static final String IGNORES_SIGTERM = "trap '' TERM; while :; do sleep 0.1; done";
    private static final String LOGGED_SLEEP = "sleep() { echo \"$1\" >> \"$SLEEPS\"; command sleep \"$1\"; }\n";

    /** What a server gets to stop before kill -9. */
    private static final BigDecimal GRACE = new BigDecimal("3");

    private final String checkout = "/nonexistent/jf620-" + UUID.randomUUID();
    private final List<Process> started = new ArrayList<>();
    /** Seconds the last sweep slept in all. */
    private BigDecimal slept = BigDecimal.ZERO;

    @AfterEach
    void stopWhatTheTestStarted() {
        started.forEach(Process::destroyForcibly);
    }

    @Test
    void aProdServerOfThisCheckoutIsTerminated() throws Exception {
        var server = start(EXITS_ON_SIGTERM, "-Dplay.id=prod", "-Dapplication.path=" + checkout,
                "play.server.Server", "--http.port=9000");

        assertEquals(terminating(server), sweep());
        assertTrue(server.waitFor(Duration.ofSeconds(5)), "the server outlived the sweep");
        assertTrue(slept.compareTo(GRACE) < 0, "the sweep slept " + slept + " s for a server that ends at once");
    }

    @Test
    void theTestRunnerAndThePlayToolJvmsOfThisCheckoutAreSpared() throws Exception {
        var firephoque = start(EXITS_ON_SIGTERM, "-Dapplication.url=http://localhost:9460",
                "-Dapplication.path=" + checkout, "-DheadlessBrowser=true", "play.modules.testrunner.FirePhoque");
        var evolutions = start(EXITS_ON_SIGTERM, "-Dapplication.path=" + checkout, "play.db.Evolutions");

        assertEquals("", sweep());
        assertTrue(firephoque.isAlive(), "the sweep ended FirePhoque");
        assertTrue(evolutions.isAlive(), "the sweep ended playEvolutions");
    }

    @Test
    void theTestServerAndAnotherCheckoutsServerAreSpared() throws Exception {
        var testServer = start(EXITS_ON_SIGTERM, "-Dplay.id=test", "-Dapplication.path=" + checkout,
                "play.server.Server", "--http.port=9460");
        var otherCheckout = start(EXITS_ON_SIGTERM, "-Dapplication.path=" + checkout + "-old", "play.server.Server");

        assertEquals("", sweep());
        assertTrue(testServer.isAlive(), "the sweep ended the test server");
        assertTrue(otherCheckout.isAlive(), "the sweep ended another checkout's server");
    }

    @Test
    void aDevServerThatIgnoresSigtermIsKilled() throws Exception {
        var server = start(IGNORES_SIGTERM, "-Dapplication.path=" + checkout, "play.server.Server");

        assertEquals(terminating(server) + "         pid " + server.pid()
                + " ignored SIGTERM — escalating to kill -9.\n", sweep());
        assertTrue(server.waitFor(Duration.ofSeconds(5)), "the server outlived kill -9");
        assertEquals(GRACE, slept.stripTrailingZeros(), "seconds the server had to stop by itself");
    }

    @Test
    void theServerNamedByItsRealFolderAloneIsTerminatedByAStopThroughALink() throws Exception {
        var server = start(EXITS_ON_SIGTERM, "-Dapplication.path=" + checkout, "play.server.Server");

        assertEquals(terminating(server), sweep(checkout, checkout + "/link"));
        assertTrue(server.waitFor(Duration.ofSeconds(5)), "the server outlived the sweep");
    }

    @Test
    void theServerStartedThroughALinkIsTerminatedOnceTheLinkLeadsToAnotherInstall() throws Exception {
        var link = checkout + "/link";
        var other = checkout + "/next";
        var server = start(EXITS_ON_SIGTERM, "-Dapplication.path=" + checkout, "-Djclaw.install.path=" + link,
                "play.server.Server");
        assertEquals(terminating(server), sweep(other, link));
        assertTrue(server.waitFor(Duration.ofSeconds(5)), "the server started by the link's name outlived the sweep");

        var byAnEarlierRelease = start(EXITS_ON_SIGTERM, "-Dapplication.path=" + link, "play.server.Server");
        assertEquals(terminating(byAnEarlierRelease), sweep(other, link));
        assertTrue(byAnEarlierRelease.waitFor(Duration.ofSeconds(5)), "an earlier release's server outlived the sweep");

        var ofAnotherLink = start(EXITS_ON_SIGTERM, "-Dapplication.path=" + checkout, "-Djclaw.install.path=" + link + "-old",
                "play.server.Server");
        assertEquals("", sweep(other, link));
        assertTrue(ofAnotherLink.isAlive(), "the sweep ended the server of an install named by another link");
    }

    // --- helpers ---

    /** A process whose command line reads {@code /bin/bash -c <loop> jvm <words…>}, as ps shows a JVM's. */
    private Process start(String loop, String... words) throws Exception {
        var command = new ArrayList<>(List.of("/bin/bash", "-c", loop, "jvm"));
        command.addAll(List.of(words));
        var p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        started.add(p);
        return p;
    }

    private static String terminating(Process p) {
        return "Warning: orphan JClaw JVM (pid " + p.pid() + ") found by process signature — terminating.\n";
    }

    private String sweep() throws Exception {
        return sweep(checkout, checkout);
    }

    private String sweep(String realDir, String installPath) throws Exception {
        var script = Files.readString(Path.of(Play.applicationPath.getAbsolutePath(), "jclaw.sh"));
        var m = Pattern.compile("(?ms)^kill_orphan_jvms\\(\\) \\{\\n.*?^\\}\\n").matcher(script);
        assertTrue(m.find(), "jclaw.sh no longer defines kill_orphan_jvms");
        var sleeps = Files.createTempFile("jf1687-sleeps", ".txt");
        var pb = new ProcessBuilder("/bin/bash", "-c", "set -euo pipefail\n" + LOGGED_SLEEP + m.group() + "kill_orphan_jvms\n")
                .redirectErrorStream(true);
        pb.environment().put("SLEEPS", sleeps.toString());
        pb.environment().put("REAL_DIR", realDir);
        pb.environment().put("INSTALL_PATH", installPath);
        var p = pb.start();
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(Duration.ofSeconds(30)), "the sweep hung");
        assertEquals(0, p.exitValue(), out);
        slept = Files.readAllLines(sleeps).stream().map(BigDecimal::new).reduce(BigDecimal.ZERO, BigDecimal::add);
        Files.delete(sleeps);
        return out;
    }
}
