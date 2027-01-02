import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.ProcessTree;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

class ProcessTreeTest extends UnitTest {

    private static final int ROUNDS = 25;
    /** Starts a child about every millisecond, so a stop always lands while one is being started. */
    private static final String KEEPS_STARTING = "echo ready; i=0; while [ $i -lt 200 ]; do sleep %s & i=$((i+1)); done; wait";

    @AfterEach
    void killWhatATestLeft() {
        for (var sleep : List.of("4791", "4792", "4793", "4796")) running(sleep).forEach(ProcessHandle::destroyForcibly);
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

    /** A container runs under Docker's service, so one whose client is killed stays (JF-1804). */
    @Test
    void aStopAsksAContainersClientToEndAndKillsTheRest() throws Exception {
        try (var docker = new ContainerClientFixture()) {
            var program = startedWithClient("trap 'echo the program was asked' TERM", docker, 1);

            ProcessTree.stop(program.toHandle()).get(10, TimeUnit.SECONDS);

            assertEquals(128 + 9, program.waitFor(), "ended by SIGKILL");
            assertEquals("", program.inputReader().readAllAsString());
            assertEquals(List.of("started", "asked"), docker.logged());
            assertNoneLeft(docker);
        }
    }

    /** Linux lists a client that has ended for as long as the program that started it is paused. */
    @Test
    void aStopEndsAsSoonAsTheContainersClientHas() throws Exception {
        try (var docker = new ContainerClientFixture()) {
            var program = startedWithClient(":", docker, 1);
            var began = System.nanoTime();

            ProcessTree.stop(program.toHandle()).get(10, TimeUnit.SECONDS);

            var took = Duration.ofNanos(System.nanoTime() - began);
            assertTrue(took.compareTo(Duration.ofSeconds(2)) < 0, "waited its whole limit: " + took);
        }
    }

    /** Docker drops a request that reaches a container between its creation and its start. */
    @Test
    void aContainersClientThatRunsOnIsAskedASecondTime() throws Exception {
        try (var docker = new ContainerClientFixture()) {
            var program = startedWithClient(":", docker, 2);

            ProcessTree.stop(program.toHandle()).get(10, TimeUnit.SECONDS);

            assertEquals(List.of("started", "asked", "asked"), docker.logged());
            assertNoneLeft(docker);
        }
    }

    /** On a third request Docker's client would end without its container. */
    @Test
    void aContainersClientThatNeverEndsIsKilledAfterTwoRequestsAndHoldsNobody() throws Exception {
        try (var docker = new ContainerClientFixture()) {
            var program = startedWithClient(":", docker, 0);

            var stop = ProcessTree.stop(program.toHandle());
            assertFalse(stop.isDone(), "returned ahead of the client's end");
            assertFalse(docker.running().isEmpty(), "the client is given time");

            stop.get(10, TimeUnit.SECONDS);
            assertEquals(List.of("started", "asked", "asked"), docker.logged());
            assertNoneLeft(docker);
            assertEquals(128 + 9, program.waitFor());
        }
    }

    /** A batch run's total limit is watched in two places, which stop it at the same moment. */
    @Test
    void aSecondStopOfAProgramBeingStoppedWaitsForTheFirstAndAsksNobodyAgain() throws Exception {
        try (var docker = new ContainerClientFixture()) {
            var program = startedWithClient(":", docker, 0);
            var first = ProcessTree.stop(program.toHandle());

            ProcessTree.stop(program.toHandle()).get(10, TimeUnit.SECONDS);

            assertTrue(first.isDone(), "returned ahead of the first stop");
            assertEquals(List.of("started", "asked", "asked"), docker.logged());
            assertNoneLeft(docker);
            assertEquals(128 + 9, program.waitFor());
        }
    }

    /** Let go as soon as its own client had ended, a program could start the container again. */
    @Test
    void aProgramWhoseClientHasEndedStaysPausedWhileAnotherClientRunsOn() throws Exception {
        try (var first = new ContainerClientFixture(); var second = new ContainerClientFixture()) {
            var program = new ProcessBuilder("/bin/sh", "-c", String.join(" ", second.command(2)) + " > /dev/null & "
                    + String.join(" ", first.command(1)) + " > /dev/null; echo went on; sleep 4796").start();
            awaitStarted(first);
            awaitStarted(second);

            ProcessTree.stop(program.toHandle()).get(10, TimeUnit.SECONDS);

            assertEquals(128 + 9, program.waitFor());
            assertEquals("", program.inputReader().readAllAsString());
            assertEquals(List.of("started", "asked"), first.logged());
            assertEquals(List.of("started", "asked", "asked"), second.logged());
        }
    }

    @Test
    void nothingAProgramWasStartingIsLeftWhileItsContainerEnds() throws Exception {
        for (int i = 0; i < 10; i++) {
            try (var docker = new ContainerClientFixture()) {
                var program = new ProcessBuilder("/bin/sh", "-c",
                        String.join(" ", docker.command(1)) + " & read go; " + KEEPS_STARTING.formatted("4796")).start();
                awaitStarted(docker);
                program.outputWriter().append("go\n").flush();
                assertEquals("ready", program.inputReader().lines().skip(1).findFirst().orElseThrow());

                ProcessTree.stop(program.toHandle()).get(10, TimeUnit.SECONDS);

                assertEquals(128 + 9, program.waitFor());
                assertEquals(List.of("started", "asked"), docker.logged());
            }
        }
        assertNoneLeft("4796");
    }

    @Test
    void aStopWithNoContainerToEndIsDoneOnReturn() throws Exception {
        var program = started("trap 'echo asked' TERM; echo ready; while :; do sleep 0.05; done");

        assertTrue(ProcessTree.stop(program.toHandle()).isDone());

        assertEquals(128 + 9, program.waitFor(), "ended by SIGKILL");
        assertEquals("", program.inputReader().readAllAsString());
    }

    @Test
    void aStopUnderWayIsAwaited() throws Exception {
        try (var docker = new ContainerClientFixture()) {
            var stop = ProcessTree.stop(startedWithClient(":", docker, 1).toHandle());

            ProcessTree.awaitStops();

            assertTrue(stop.isDone());
            assertNoneLeft(docker);
        }
    }

    @Test
    void aClientWhoseProgramHasEndedIsStillAsked() throws Exception {
        try (var docker = new ContainerClientFixture()) {
            var program = startedWithClient(":", docker, 1);
            var clients = ProcessTree.containerClients(program.toHandle());
            assertEquals(List.of(docker.program.toString()),
                    clients.stream().map(c -> c.info().command().orElseThrow()).distinct().toList());
            program.destroyForcibly().waitFor();
            assertEquals(List.of(), ProcessTree.containerClients(program.toHandle()));

            ProcessTree.endContainers(clients).get(10, TimeUnit.SECONDS);

            assertEquals(List.of("started", "asked"), docker.logged());
            assertNoneLeft(docker);
            assertTrue(ProcessTree.endContainers(clients).isDone(), "nothing left to ask");
        }
    }

    @Test
    void aProgramThatHasEndedIsLeftAlone() throws Exception {
        var program = new ProcessBuilder("/bin/sh", "-c", "exit 0").start();
        assertEquals(0, program.waitFor());
        assertEquals(List.of(), ProcessTree.askToEnd(program.toHandle()));
        ProcessTree.kill(program.toHandle());
        assertTrue(ProcessTree.stop(program.toHandle()).isDone());
    }

    /** A program that runs {@code setup}, and then a container's client that ends on request {@code endsOn}. */
    private static Process startedWithClient(String setup, ContainerClientFixture docker, int endsOn) throws IOException {
        var program = new ProcessBuilder("/bin/sh", "-c",
                setup + "; " + String.join(" ", docker.command(endsOn)) + " > /dev/null; sleep 4796").start();
        awaitStarted(docker);
        return program;
    }

    private static void awaitStarted(ContainerClientFixture docker) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of("started"), docker.logged()));
    }

    private static void assertNoneLeft(ContainerClientFixture docker) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(), docker.running(), "clients still running"));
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
