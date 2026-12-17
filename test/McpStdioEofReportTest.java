import com.google.gson.JsonObject;
import mcp.McpClient;
import mcp.jsonrpc.JsonRpc;
import mcp.transport.McpStdioTransport;
import mcp.transport.McpTransport;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.CredentialMask;
import services.EventLogger;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * What a STDIO MCP server that closes stdout before it answers is reported as (JF-1061): {@code stdio EOF}, its exit
 * code, and the end of what it wrote to stderr, masked and fitted to the 500 characters {@code last_error} holds. A
 * write to a server that has exited throws the same report, not the JDK's {@code Stream closed} (JF-1079).
 */
class McpStdioEofReportTest extends UnitTest {

    private static final String HEAD = "stdio EOF (exit 1)";
    private static final String ENOTFOUND = "getaddrinfo ENOTFOUND mcp.example.invalid";
    private static final String FAILS = "echo '" + ENOTFOUND + "' >&2; exit 1";
    /** Closes stdin, so a write fails, and then says it is ready. */
    private static final String CLOSES_STDIN =
            "exec 0<&-; echo '{\"jsonrpc\":\"2.0\",\"method\":\"notifications/ready\"}'; ";
    private static final JsonRpc.Request INITIALIZE = new JsonRpc.Request(1L, "initialize", new JsonObject());

    private static String reportOf(String script) throws Exception {
        return reportOf(script, Map.of(), List.of());
    }

    private static String reportOf(String script, Map<String, String> env, Collection<String> masked) throws Exception {
        var error = new CompletableFuture<Throwable>();
        try (var transport = new McpStdioTransport("eof-report", List.of("/bin/sh", "-c", script), env, masked)) {
            transport.start(_ -> {}, error::complete);
            return error.get(10, TimeUnit.SECONDS).getMessage();
        }
    }

    @Test
    void anExitWithNothingOnStderrReportsTheExitCodeAlone() throws Exception {
        assertEquals("stdio EOF (exit 3)", reportOf("exit 3"));
    }

    @Test
    void theLastStderrLineFollowsTheExitCode() throws Exception {
        assertEquals(HEAD + "\ngetaddrinfo ENOTFOUND mcp.example.invalid",
                reportOf("echo 'getaddrinfo ENOTFOUND mcp.example.invalid' >&2; exit 1"));
    }

    @Test
    void blankStderrLinesAreLeftOut() throws Exception {
        assertEquals("stdio EOF (exit 2)\nfirst\nlast", reportOf("printf 'first\\n\\n   \\nlast\\n' >&2; exit 2"));
    }

    @Test
    void aTailThatJustFitsFiveHundredCharactersIsKeptWhole() throws Exception {
        var first = "a".repeat(239);
        var last = "b".repeat(241);
        var report = reportOf("printf '%s\\n%s\\n' \"$FIRST\" \"$LAST\" >&2; exit 1",
                Map.of("FIRST", first, "LAST", last), List.of());
        assertEquals(HEAD + "\n" + first + "\n" + last, report);
        assertEquals(500, report.length());
    }

    @Test
    void aTailOneCharacterOverDropsItsOldestLine() throws Exception {
        var first = "a".repeat(240);
        var last = "b".repeat(241);
        assertEquals(HEAD + "\n" + last, reportOf("printf '%s\\n%s\\n' \"$FIRST\" \"$LAST\" >&2; exit 1",
                Map.of("FIRST", first, "LAST", last), List.of()));
    }

    @Test
    void aLastLineLongerThanTheRoomKeepsItsEndBehindAnEllipsis() throws Exception {
        var line = "0123456789".repeat(60);
        var report = reportOf("printf '%s\\n' \"$LINE\" >&2; exit 1", Map.of("LINE", line), List.of());
        assertEquals(HEAD + "\n…" + line.substring(600 - 480), report);
        assertEquals(500, report.length());
    }

    @Test
    void theServersOwnEnvValuesAreMaskedAndOtherTextIsNot() throws Exception {
        var report = reportOf("echo \"server refused $SERVER_SECRET in $MODE from $WORKDIR\" >&2; exit 1",
                Map.of("SERVER_SECRET", "s3cr3t-value-123", "MODE", "prod", "WORKDIR", "/tmp/eof-report-dir"),
                List.of("s3cr3t-value-123", "prod"));
        assertEquals(HEAD + "\nserver refused [redacted] in prod from /tmp/eof-report-dir", report);
    }

    @Test
    void aValueOfExactlyEightCharactersIsMaskedAndOneOfSevenIsNot() throws Exception {
        assertEquals(8, CredentialMask.MIN_CHARS, "the fixtures sit either side of the masking threshold");
        assertEquals(HEAD + "\na [redacted] b pw7char", reportOf("echo \"a $A b $B\" >&2; exit 1",
                Map.of("A", "pw8chars", "B", "pw7char"), List.of("pw8chars", "pw7char")));
    }

    @Test
    void aSecretHoldingAShorterMaskedValueIsMaskedWhole() throws Exception {
        assertEquals(HEAD + "\nlogin [redacted] as [redacted]", reportOf("echo \"login $FULL as $SHORT\" >&2; exit 1",
                Map.of("FULL", "acct-4821-77.k9Rv2xQ", "SHORT", "acct-4821-77"),
                List.of("acct-4821-77", "acct-4821-77.k9Rv2xQ")));
    }

    @Test
    void anEnvValueTheServerPrintsUrlEncodedIsMasked() throws Exception {
        assertEquals(HEAD + "\nGET https://h.example/[redacted]/items failed",
                reportOf("echo 'GET https://h.example/abc%2Bdef%2Fghi%3Djkl/items failed' >&2; exit 1",
                        Map.of(), List.of("abc+def/ghi=jkl")));
    }

    @Test
    void anEnvValueTheServerPrintsJsonEscapedIsMasked() throws Exception {
        assertEquals(HEAD + "\n{\"auth\":\"[redacted]\"}",
                reportOf("printf '%s\\n' '{\"auth\":\"pa\\\"ss\\\\word12\"}' >&2; exit 1",
                        Map.of(), List.of("pa\"ss\\word12")));
    }

    @Test
    void aKeyShapeInStderrIsMaskedThoughNoEnvValueNamesIt() throws Exception {
        var key = "ghp_" + "abcdefghijklmnopqrstuvwxyz0123456789";
        assertEquals(HEAD + "\npushed with [redacted]",
                reportOf("echo \"pushed with $KEY\" >&2; exit 1", Map.of("KEY", key), List.of()));
    }

    @Test
    void aProcessThatClosesStdoutButKeepsRunningIsReportedWithoutAnExitCode() throws Exception {
        assertEquals("stdio EOF\nclosed stdout",
                reportOf("exec 1>&-; echo 'closed stdout' >&2; exec 2>&-; sleep 5"));
    }

    /** The read loop's report for a server that has exited, and what a send to it threw after that report. */
    private record AfterExit(String report, IOException sent) {}

    private static AfterExit sendAfterExit(String script, Map<String, String> env, Collection<String> masked)
            throws Exception {
        var error = new CompletableFuture<Throwable>();
        try (var transport = new McpStdioTransport("eof-report", List.of("/bin/sh", "-c", script), env, masked)) {
            transport.start(_ -> {}, error::complete);
            var report = error.get(10, TimeUnit.SECONDS).getMessage();
            return new AfterExit(report, assertThrows(IOException.class, () -> transport.send(INITIALIZE)));
        }
    }

    /** The JDK says "Stream closed" once it has reaped the child and "Broken pipe" before. */
    private static void assertTheJdksFailureIsTheCause(IOException sent) {
        var cause = assertInstanceOf(IOException.class, sent.getCause());
        var message = cause.getMessage();
        assertTrue(message != null && Set.of("Stream closed", "Broken pipe").contains(message), message);
    }

    @Test
    void aSendToAServerThatHasExitedThrowsTheReadLoopsReport() throws Exception {
        var after = sendAfterExit(FAILS, Map.of(), List.of());
        assertEquals(HEAD + "\n" + ENOTFOUND, after.report());
        assertEquals(after.report(), after.sent().getMessage());
        assertTheJdksFailureIsTheCause(after.sent());
    }

    @Test
    void aSendToAServerThatExitedSilentlyThrowsItsExitCodeAlone() throws Exception {
        var after = sendAfterExit("exit 3", Map.of(), List.of());
        assertEquals("stdio EOF (exit 3)", after.report());
        assertEquals(after.report(), after.sent().getMessage());
        assertTheJdksFailureIsTheCause(after.sent());
    }

    @Test
    void aSendToAServerThatExitedMasksItsEnvValuesAsTheReadLoopDoes() throws Exception {
        var after = sendAfterExit("echo \"server refused $SERVER_SECRET\" >&2; exit 1",
                Map.of("SERVER_SECRET", "s3cr3t-value-123"), List.of("s3cr3t-value-123"));
        assertEquals(HEAD + "\nserver refused [redacted]", after.report());
        assertEquals(after.report(), after.sent().getMessage());
        assertTheJdksFailureIsTheCause(after.sent());
    }

    @Test
    void aWriteThatFailsWhileTheServerIsStillRunningWaitsForItsExitAndReport() throws Exception {
        var go = Files.createTempDirectory("mcp-eof-report-").resolve("go");
        var ready = new CompletableFuture<JsonRpc.Message>();
        var script = CLOSES_STDIN + "while [ ! -e \"$GO\" ]; do sleep 0.05; done; " + FAILS;
        try (var transport = new McpStdioTransport("eof-report", List.of("/bin/sh", "-c", script),
                Map.of("GO", go.toString()), List.of())) {
            transport.start(ready::complete, _ -> {});
            ready.get(10, TimeUnit.SECONDS);
            var sending = sendOnItsOwnThread(transport);
            awaitTheWaitForTheExit(sending.thread());
            Files.createFile(go);

            var sent = sending.sent().get(10, TimeUnit.SECONDS);

            assertEquals(HEAD + "\n" + ENOTFOUND, sent.getMessage());
            // The write failed while the server ran: the JDK says "Stream closed" only once it has exited.
            assertEquals("Broken pipe", assertInstanceOf(IOException.class, sent.getCause()).getMessage());
        } finally {
            Files.deleteIfExists(go);
            Files.deleteIfExists(go.getParent());
        }
    }

    @Test
    void aSendToAServerThatClosedStdinButKeepsRunningThrowsTheJdksFailureWithinTheSettleWindow() throws Exception {
        var ready = new CompletableFuture<JsonRpc.Message>();
        var error = new CompletableFuture<Throwable>();
        var script = CLOSES_STDIN + "exec sleep 30";
        try (var transport = new McpStdioTransport("eof-report", List.of("/bin/sh", "-c", script), Map.of(), List.of())) {
            transport.start(ready::complete, error::complete);
            ready.get(10, TimeUnit.SECONDS);

            long started = System.nanoTime();
            var sent = assertThrows(IOException.class, () -> transport.send(INITIALIZE));
            long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertEquals("Broken pipe", sent.getMessage());
            assertNull(sent.getCause());
            // The 2 s settle window plus slack for a loaded host; a wait for the exit itself would last the 30 s sleep.
            assertTrue(waitedMillis < 4_000, "waited " + waitedMillis + " ms");
            assertFalse(error.isDone());
        }
    }

    @Test
    void aCloseByJClawDuringTheWaitLeavesTheJdksFailureNotTheExitTheCloseCaused() throws Exception {
        var ready = new CompletableFuture<JsonRpc.Message>();
        var script = CLOSES_STDIN + "exec sleep 30";
        try (var transport = new McpStdioTransport("eof-report", List.of("/bin/sh", "-c", script), Map.of(), List.of())) {
            transport.start(ready::complete, _ -> {});
            ready.get(10, TimeUnit.SECONDS);
            var sending = sendOnItsOwnThread(transport);

            awaitTheWaitForTheExit(sending.thread());
            transport.close();

            var failure = sending.sent().get(10, TimeUnit.SECONDS);
            assertEquals("Broken pipe", failure.getMessage());
            assertNull(failure.getCause());
        }
    }

    @Test
    void aWriteWaitingWhenTheReadLoopsReportClosesTheTransportThrowsThatReport() throws Exception {
        var sending = new CompletableFuture<Sending>();
        var handled = new CompletableFuture<String>();
        // Closes stdin and stdout, says why and keeps running: the read loop reports stdio EOF after its settle window.
        var script = "exec 0<&-; echo '" + ENOTFOUND + "' >&2; exec 1>&- 2>&-; exec sleep 30";
        try (var transport = new McpStdioTransport("eof-report", List.of("/bin/sh", "-c", script), Map.of(), List.of())) {
            // As McpClient does, the report closes the transport: here while a send waits on its failed write.
            transport.start(_ -> {}, t -> {
                try {
                    var started = sendOnItsOwnThread(transport);
                    sending.complete(started);
                    awaitTheWaitForTheExit(started.thread());
                    transport.close();
                    handled.complete(t.getMessage());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    handled.completeExceptionally(e);
                } catch (RuntimeException | AssertionError e) {
                    handled.completeExceptionally(e);
                }
            });
            var report = handled.get(10, TimeUnit.SECONDS);

            var sent = sending.get(10, TimeUnit.SECONDS).sent().get(10, TimeUnit.SECONDS);

            assertEquals("stdio EOF\n" + ENOTFOUND, report);
            assertEquals(report, sent.getMessage());
            assertEquals("Broken pipe", assertInstanceOf(IOException.class, sent.getCause()).getMessage());
        }
    }

    /** A send on a thread of its own, and the failure it threw. */
    private record Sending(Thread thread, CompletableFuture<IOException> sent) {}

    private static Sending sendOnItsOwnThread(McpStdioTransport transport) {
        var sent = new CompletableFuture<IOException>();
        var thread = Thread.ofPlatform().start(() -> {
            try {
                transport.send(INITIALIZE);
                sent.completeExceptionally(new AssertionError("the write to a closed stdin succeeded"));
            } catch (IOException e) {
                sent.complete(e);
            }
        });
        return new Sending(thread, sent);
    }

    /** Until {@code sender}, its write failed, is parked in the transport's wait for the server's exit. */
    private static void awaitTheWaitForTheExit(Thread sender) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (sender.getState() != Thread.State.WAITING || Arrays.stream(sender.getStackTrace()).noneMatch(
                f -> f.getClassName().equals(McpStdioTransport.class.getName()) && f.getMethodName().equals("settle"))) {
            assertTrue(System.nanoTime() < deadline, "the failed send never waited for the server's exit");
            Thread.sleep(10);
        }
    }

    @Test
    void aSendAfterCloseThrowsTransportClosed() throws Exception {
        try (var transport = new McpStdioTransport("eof-report", List.of("/bin/sh", "-c", "exec sleep 30"), Map.of(),
                List.of())) {
            transport.start(_ -> {}, _ -> {});
            transport.close();
            var sent = assertThrows(IOException.class, () -> transport.send(INITIALIZE));
            assertEquals("transport closed", sent.getMessage());
            assertNull(sent.getCause());
        }
    }

    @Test
    void aSendThroughATransportClosedOnTheReadLoopsReportThrowsThatReport() throws Exception {
        var error = new CompletableFuture<Throwable>();
        try (var transport = new McpStdioTransport("eof-report", List.of("/bin/sh", "-c", FAILS), Map.of(), List.of())) {
            // As McpClient does: its handler for the report closes the transport.
            transport.start(_ -> {}, t -> {
                transport.close();
                error.complete(t);
            });
            var report = error.get(10, TimeUnit.SECONDS).getMessage();

            var sent = assertThrows(IOException.class, () -> transport.send(INITIALIZE));

            assertEquals(HEAD + "\n" + ENOTFOUND, report);
            assertEquals(report, sent.getMessage());
        }
    }

    @Test
    void aConnectWhoseServerExitedBeforeInitializeWasWrittenFailsWithTheReadLoopsReport() {
        try (var stdio = new McpStdioTransport("eof-report", List.of("/bin/sh", "-c", FAILS), Map.of(), List.of());
             var client = new McpClient("eof-report", new StartedAfterTheExit(stdio, false), "0",
                     Duration.ofSeconds(10), Duration.ofSeconds(10))) {
            var failed = assertThrows(IOException.class, client::connect);
            assertEquals(HEAD + "\n" + ENOTFOUND, failed.getMessage());
            assertEquals(failed.getMessage(), client.lastError());
        }
    }

    @Test
    void aConnectWhoseClientClosedTheTransportOnTheReadLoopsReportFailsWithThatReport() {
        try (var stdio = new McpStdioTransport("eof-report", List.of("/bin/sh", "-c", FAILS), Map.of(), List.of());
             var client = new McpClient("eof-report", new StartedAfterTheExit(stdio, true), "0",
                     Duration.ofSeconds(10), Duration.ofSeconds(10))) {
            var failed = assertThrows(IOException.class, client::connect);
            assertEquals(HEAD + "\n" + ENOTFOUND, failed.getMessage());
            assertEquals(failed.getMessage(), client.lastError());
        }
    }

    @Test
    void aCancelThatCannotBeSentIsLoggedWithTheReportOnOneLine() throws Exception {
        var error = new CompletableFuture<Throwable>();
        try (var transport = new McpStdioTransport("eof-report", List.of("/bin/sh", "-c", FAILS), Map.of(), List.of())) {
            transport.start(_ -> {}, error::complete);
            error.get(10, TimeUnit.SECONDS);

            var events = EventLogger.captureForTest(() -> transport.cancel(7L, "timed out"));

            assertEquals(List.of(new EventLogger.Captured("WARN", "MCP_PROTOCOL", null, null,
                    "MCP server 'eof-report': failed to cancel request 7: " + HEAD + "\\n" + ENOTFOUND, null)), events);
        }
    }

    /**
     * Returns from {@code start} only once the server has exited and the read loop has reported it, so the client's
     * first write meets a server already gone. With {@code tellClient} the client has handled that report, and so
     * closed the transport, by then; without it the report is kept from the client and nothing else has told it.
     */
    private static final class StartedAfterTheExit implements McpTransport {
        private final McpStdioTransport stdio;
        private final boolean tellClient;

        StartedAfterTheExit(McpStdioTransport stdio, boolean tellClient) {
            this.stdio = stdio;
            this.tellClient = tellClient;
        }

        @Override
        public void start(Consumer<JsonRpc.Message> onMessage, Consumer<Throwable> onError) throws IOException {
            var handled = new CompletableFuture<Throwable>();
            stdio.start(onMessage, t -> {
                try {
                    if (tellClient) onError.accept(t);
                } finally {
                    handled.complete(t);
                }
            });
            try {
                handled.get(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            } catch (ExecutionException | TimeoutException e) {
                throw new IOException(e);
            }
        }

        @Override
        public void send(JsonRpc.Message msg) throws IOException {
            stdio.send(msg);
        }

        @Override
        public void close() {
            stdio.close();
        }
    }
}
