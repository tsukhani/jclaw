import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.ProcessTree;

import java.time.Duration;
import java.util.List;

class ProcessTreeTest extends UnitTest {

    private static final int ROUNDS = 25;
    /** Starts a child about every millisecond, so a stop always lands while one is being started. */
    private static final String KEEPS_STARTING = "echo ready; i=0; while [ $i -lt 200 ]; do sleep %s & i=$((i+1)); done; wait";

    @AfterEach
    void killWhatATestLeft() {
        for (var sleep : List.of("4791", "4792", "4793")) running(sleep).forEach(ProcessHandle::destroyForcibly);
    }

    @Test
    void killLeavesNothingAProgramWasStartingAsItWasKilled() throws Exception {
        for (int i = 0; i < ROUNDS; i++) {
            var program = started(KEEPS_STARTING.formatted("4791"));
            ProcessTree.kill(program.toHandle());
            assertEquals(128 + 9, program.waitFor(), "ended by SIGKILL");
        }
        assertNoneLeft("4791");
    }

    @Test
    void terminateLeavesNothingAProgramWasStartingAsItWasAskedToEnd() throws Exception {
        for (int i = 0; i < ROUNDS; i++) {
            var program = started(KEEPS_STARTING.formatted("4792"));
            ProcessTree.terminate(program.toHandle(), Duration.ofSeconds(10));
            assertEquals(128 + 15, program.waitFor(), "ended by SIGTERM, within its grace");
        }
        assertNoneLeft("4792");
    }

    @Test
    void aProgramThatEndsByItselfOnSigtermRunsItsOwnLastSteps() throws Exception {
        var program = started("trap 'echo bye; exit 3' TERM; echo ready; while :; do sleep 0.05; done");
        ProcessTree.terminate(program.toHandle(), Duration.ofSeconds(10));
        assertEquals("bye", program.inputReader().readLine());
        assertEquals(3, program.waitFor());
    }

    @Test
    void whatAProgramThatIgnoresSigtermStartsDuringItsGraceIsKilledWithIt() throws Exception {
        var program = started("trap '' TERM; echo ready; i=0; while [ $i -lt 200 ]; do sleep 4793 & sleep 0.01; i=$((i+1)); done; wait");
        ProcessTree.terminate(program.toHandle(), Duration.ofMillis(200));
        assertEquals(128 + 9, program.waitFor(), "ended by SIGKILL");
        assertNoneLeft("4793");
    }

    @Test
    void aProgramThatHasEndedIsLeftAlone() throws Exception {
        var program = new ProcessBuilder("/bin/sh", "-c", "exit 0").start();
        assertEquals(0, program.waitFor());
        assertEquals(List.of(), ProcessTree.askToEnd(program.toHandle()));
        ProcessTree.kill(program.toHandle());
    }

    private static Process started(String script) throws Exception {
        var program = new ProcessBuilder("/bin/sh", "-c", script).start();
        assertEquals("ready", program.inputReader().readLine());
        return program;
    }

    /** Waits, since a killed child is still listed until its new parent has collected it; one that was missed sleeps on. */
    private static void assertNoneLeft(String seconds) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(), running(seconds), "children still running"));
    }

    private static List<ProcessHandle> running(String seconds) {
        return ProcessHandle.allProcesses()
                .filter(p -> p.info().commandLine().orElse("").endsWith("sleep " + seconds))
                .toList();
    }
}
