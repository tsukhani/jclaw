import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;
import services.factory.FactoryProcess;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** {@link FactoryProcess}'s real process path, with no runner installed (JCLAW-1392). */
class FactoryProcessTest extends UnitTest {

    @BeforeEach
    void realRunner() {
        FactoryProcess.setRunnerForTest(null);
    }

    @Test
    void capturesExitCodeAndBothStreams() {
        var res = FactoryProcess.run(List.of("sh", "-c", "echo out; echo err >&2; exit 3"), Duration.ofSeconds(10));
        assertEquals(3, res.exitCode(), res::toString);
        assertFalse(res.timedOut());
        assertTrue(res.output().contains("out"), res::toString);
        assertTrue(res.output().contains("err"), res::toString);
    }

    @Test
    void aTimeoutKillsTheProcessAndKeepsWhatItPrinted() {
        long start = System.nanoTime();
        // Room for the shell to start on a loaded machine: what survives the timeout is the point.
        var res = FactoryProcess.run(List.of("sh", "-c", "echo started; sleep 30"), Duration.ofSeconds(2));
        var elapsed = Duration.ofNanos(System.nanoTime() - start);
        assertTrue(res.timedOut(), res::toString);
        assertEquals(-1, res.exitCode());
        assertTrue(res.output().contains("started"), res::toString);
        assertTrue(elapsed.compareTo(Duration.ofSeconds(10)) < 0, () -> "took " + elapsed);
    }

    @Test
    void outputSurvivesAnOrphanHoldingThePipeOpen() {
        // The subshell exits at once, so its sleep is reparented out of descendants() and keeps stdout past the join.
        var res = FactoryProcess.run(List.of("sh", "-c", "echo started; (sleep 5 &); sleep 30"), Duration.ofSeconds(2));
        assertTrue(res.timedOut(), res::toString);
        assertTrue(res.output().contains("started"), res::toString);
    }

    @Test
    void aTimeoutKeepsWhatWasStillInThePipe(@TempDir Path dir) {
        // A sink that is slow, like a drainer scheduled late under load, leaves "second" in the pipe when the timeout fires.
        var written = dir.resolve("second-written");
        var command = List.of("sh", "-c",
                "echo first; sleep 0.2; echo second; touch '" + written + "'; sleep 30");
        var budget = Duration.ofMillis(800);
        var res = runWithLateDrainer(command, budget);
        // The marker, not the output, says sh got that far: missing output is what this test exists to catch.
        while (!Files.exists(written) && budget.compareTo(Duration.ofMillis(6400)) < 0) {
            budget = budget.multipliedBy(2);
            res = runWithLateDrainer(command, budget);
        }
        assertTrue(Files.exists(written), "sh wrote no \"second\" within 6.4 s, so nothing was left in the pipe to check");
        assertTrue(res.timedOut(), res::toString);
        assertTrue(res.output().contains("second"), res::toString);
    }

    /** Holds the drainer in its sink until 400 ms after {@code timeout} fires, inside the 2 s the kill waits for it. */
    private static FactoryProcess.ExecResult runWithLateDrainer(List<String> command, Duration timeout) {
        long wakeAt = System.nanoTime() + timeout.plusMillis(400).toNanos();
        return FactoryProcess.runStreaming(command, timeout, (_, _, _) -> {
            try {
                // Late on the wall clock FactoryProcess times out on: the sink has no handle on the process to await its kill.
                SimulatedDelay.of(Math.max(0, TimeUnit.NANOSECONDS.toMillis(wakeAt - System.nanoTime())));
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
    }

    @Test
    void aTimeoutKillsTheChildrenToo() throws Exception {
        var command = List.of("sh", "-c", "sleep 30 & echo $!; wait");
        var budget = Duration.ofMillis(500);
        var res = FactoryProcess.run(command, budget);
        // The timeout runs from spawn, so a host too loaded to start sh and print the pid in time gets a longer one.
        while (res.output().isBlank() && budget.compareTo(Duration.ofSeconds(8)) < 0) {
            budget = budget.multipliedBy(2);
            res = FactoryProcess.run(command, budget);
        }
        assertTrue(res.timedOut(), res::toString);
        assertFalse(res.output().isBlank(), "sh printed no child pid within 8 s, so there is no child to check");
        var child = ProcessHandle.of(Long.parseLong(res.output().trim()));
        if (child.isPresent()) child.orElseThrow().onExit().get(5, TimeUnit.SECONDS);
        assertFalse(child.filter(ProcessHandle::isAlive).isPresent(), res::toString);
    }

    @Test
    void multibyteCharactersSurviveTheChunkBoundary() {
        // tr writes one ASCII byte then "é" in even-sized blocks, so every block ends inside a character.
        var res = FactoryProcess.run(List.of("sh", "-c",
                "{ printf a; yes \"$(printf '\\303\\251')\" | head -n 10000; } | tr -d '\\n'"), Duration.ofSeconds(10));
        assertEquals(0, res.exitCode(), res::toString);
        assertEquals("a" + "\u00e9".repeat(10_000), res.output());
    }

    @Test
    void aMissingExecutableIsMinusOneWithoutATimeout() {
        var res = FactoryProcess.run(List.of("/nonexistent/jclaw-factory-no-such-binary"), Duration.ofSeconds(5));
        assertEquals(-1, res.exitCode(), res::toString);
        assertFalse(res.timedOut());
    }

    @Test
    void aHarnessCommandWhileAnotherRunsIsRefused(@TempDir Path dir) throws Exception {
        var started = dir.resolve("started");
        var go = dir.resolve("go");
        var script = "touch '" + started + "'; while [ ! -f '" + go + "' ]; do sleep 0.05; done; echo done";
        var first = new CompletableFuture<FactoryProcess.@Nullable ExecResult>();
        var starter = Thread.ofPlatform().start(() ->
                first.complete(FactoryProcess.runHarnessCommand(List.of("sh", "-c", script), Duration.ofSeconds(30))));
        try {
            AwaitFixture.await().atMost(Duration.ofSeconds(10))
                    .untilAsserted(() -> assertTrue(Files.exists(started), "the first command never started"));
            assertNull(FactoryProcess.runHarnessCommand(List.of("true"), Duration.ofSeconds(5)),
                    "a second harness command ran beside the first");
        } finally {
            Files.writeString(go, "");
            starter.join(30_000);
        }
        var res = first.get(5, TimeUnit.SECONDS);
        assertNotNull(res, "the first command was refused");
        assertTrue(res.ok(), res::toString);
        assertNotNull(FactoryProcess.runHarnessCommand(List.of("true"), Duration.ofSeconds(5)), "the lock was not released");
    }

    @Test
    void inTestModeTheFactoryCommandsAreRefusedWithoutARunner() {
        var timeout = Duration.ofSeconds(5);
        for (var command : List.of(List.of("docker", "ps"), List.of("/checkout/.sandcastle/install-agent.sh", "--remove"))) {
            var e = assertThrows(IllegalStateException.class, () -> FactoryProcess.run(command, timeout), command::toString);
            assertTrue(e.getMessage().contains("refused in test mode"), e.getMessage());
        }
        assertEquals(0, FactoryProcess.run(List.of("true"), timeout).exitCode());
    }

    @Test
    void runStreamingDeliversOutputBeforeTheProcessExits(@TempDir Path dir) throws Exception {
        var go = dir.resolve("go");
        var seen = new ByteArrayOutputStream();
        var firstChunk = new CompletableFuture<String>();
        var script = "echo first; while [ ! -f '" + go + "' ]; do sleep 0.05; done; echo second";
        var run = new CompletableFuture<FactoryProcess.ExecResult>();
        var starter = Thread.ofPlatform().start(() -> run.complete(FactoryProcess.runStreaming(
                List.of("sh", "-c", script), Duration.ofSeconds(30), (b, off, n) -> {
                    synchronized (seen) {
                        seen.write(b, off, n);
                        firstChunk.complete(seen.toString(StandardCharsets.UTF_8));
                    }
                })));
        try {
            assertTrue(firstChunk.get(10, TimeUnit.SECONDS).contains("first"));
            assertFalse(run.isDone(), "the process finished before its first chunk arrived");
        } finally {
            Files.writeString(go, "");
            starter.join(30_000);
        }
        var res = run.get(5, TimeUnit.SECONDS);
        assertTrue(res.ok(), res::toString);
        assertEquals("first\nsecond\n", res.output());
        synchronized (seen) {
            assertEquals("first\nsecond\n", seen.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void aThreeArgumentRunnerStillFeedsTheSink() {
        FactoryProcess.setRunnerForTest((List<String> _, File _, Duration _) ->
                new FactoryProcess.ExecResult(0, "canned\n", false));
        try {
            var seen = new StringBuilder();
            var res = FactoryProcess.runStreaming(List.of("anything"), Duration.ofSeconds(5),
                    (b, off, n) -> seen.append(new String(b, off, n, StandardCharsets.UTF_8)));
            assertEquals("canned\n", res.output());
            assertEquals("canned\n", seen.toString());
        } finally {
            FactoryProcess.setRunnerForTest(null);
        }
    }

    @Test
    void inTestModeStreamingTheInstallerIsRefusedWithoutARunner() {
        var command = List.of("/checkout/.sandcastle/install-agent.sh");
        var timeout = Duration.ofSeconds(5);
        var e = assertThrows(IllegalStateException.class,
                () -> FactoryProcess.runStreaming(command, timeout, (_, _, _) -> { }));
        assertTrue(e.getMessage().contains("refused in test mode"), e.getMessage());
    }

    @Test
    void theHarnessPermitRefusesASecondHolderUntilReleased() throws Exception {
        // Release only a permit this test holds: a spare release would leave the global semaphore at 2.
        var held = FactoryProcess.tryAcquireHarness();
        assertTrue(held);
        try {
            assertFalse(FactoryProcess.tryAcquireHarness());
            assertNull(FactoryProcess.runHarnessCommand(List.of("true"), Duration.ofSeconds(5)));
            // Released from another thread, as an install job does.
            var other = Thread.ofPlatform().start(FactoryProcess::releaseHarness);
            other.join(5_000);
            held = false;
            held = FactoryProcess.tryAcquireHarness();
            assertTrue(held, "the permit was not freed by the other thread");
        } finally {
            if (held) FactoryProcess.releaseHarness();
        }
        assertNotNull(FactoryProcess.runHarnessCommand(List.of("true"), Duration.ofSeconds(5)));
    }
}
