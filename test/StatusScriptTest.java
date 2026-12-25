import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Runs jclaw.sh's {@code do_status} on a folder of its own, under the script's {@code set -euo pipefail}. A shell
 * function that fails stands in for {@code kill} where Landlock's signal scope refuses a fenced command's (JF-793).
 */
class StatusScriptTest extends UnitTest {

    private static final String REFUSED_KILL = "kill() { return 1; }\n";

    @TempDir Path tmp;

    @Test
    void aRunningBackendAndFrontendAreReportedWithTheirPids() throws Exception {
        var pid = ProcessHandle.current().pid();
        assertEquals(status("running (pid: %d)".formatted(pid), "running (pid: %d)".formatted(pid)),
                run("", String.valueOf(pid)));
    }

    @Test
    void aPidThatHasEndedOrIsMissingIsReportedStopped() throws Exception {
        var ended = new ProcessBuilder("/bin/sh", "-c", "exit 0").start();
        ended.waitFor();
        assertEquals(status("stopped", "stopped"), run("", String.valueOf(ended.pid())));
        assertEquals(status("stopped", "stopped"), run("", ""));
        assertEquals(status("stopped", "stopped"), run(REFUSED_KILL, ""), "an empty pid file names no process");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aRunningBackendWhoseSignalTheKernelRefusesIsStillReported() throws Exception {
        var pid = ProcessHandle.current().pid();
        assertEquals(status("running (pid: %d)".formatted(pid), "running (pid: %d)".formatted(pid)),
                run(REFUSED_KILL, String.valueOf(pid)));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aStalePidThatAnotherUsersProcessNowHasIsReportedStopped() throws Exception {
        assumeFalse(Files.getOwner(Path.of("/proc/1")).equals(Files.getOwner(Path.of("/proc/self"))),
                "init runs as this user here");
        assertEquals(status("stopped", "stopped"), run("", "1"));
    }

    private String status(String backend, String frontend) {
        return "JClaw status (%s, dev):%n%n  Backend:  %s%n  Frontend: %s%n".formatted(tmp, backend, frontend);
    }

    private String run(String kill, String pid) throws Exception {
        Files.writeString(tmp.resolve("server.pid"), pid);
        Files.writeString(tmp.resolve("frontend.pid"), pid);
        var script = Files.readString(Play.applicationPath.toPath().resolve("jclaw.sh"));
        var process = new ProcessBuilder("/bin/bash", "-c", "set -euo pipefail\nSCRIPT_DIR=$1 DEV_MODE=true"
                + " FRONTEND_PID_FILE=frontend.pid INVOKE=./jclaw.sh\n" + function(script, "pid_runs")
                + function(script, "do_status") + kill + "do_status\n", "bash", tmp.toString())
                .redirectErrorStream(true).start();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the script hung");
        assertEquals(0, process.exitValue(), out);
        return out;
    }

    private static String function(String script, String name) {
        var m = Pattern.compile("(?ms)^" + name + "\\(\\) \\{\\n.*?^\\}\\n").matcher(script);
        assertTrue(m.find(), "jclaw.sh no longer defines " + name);
        return m.group();
    }
}
