import com.google.errorprone.annotations.MustBeClosed;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.management.HotSpotDiagnosticMXBean;
import mcp.McpClient;
import mcp.McpException;
import mcp.jsonrpc.JsonRpc;
import mcp.transport.McpStdioTransport;
import mcp.transport.McpTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * Stdio transport contract: spawn a Node-based fixture MCP server, exchange
 * JSON-RPC over its stdin/stdout, and verify both directions plus clean
 * shutdown. Skipped when {@code node} is not on PATH so backend-only CI
 * environments don't fail.
 */
class McpStdioTransportTest extends UnitTest {

    private static final String FIXTURE_SCRIPT = """
            // Minimal MCP-shaped echo server: reads line-delimited JSON-RPC
            // from stdin, replies with the matching JSON-RPC shape per method.
            const readline = require('readline');
            process.stderr.write('fixture starting\\n');
            const cancelled = [];
            const rl = readline.createInterface({ input: process.stdin, terminal: false });
            rl.on('line', (line) => {
              if (!line.trim()) return;
              let msg;
              try { msg = JSON.parse(line); }
              catch (e) { process.stderr.write('bad json: ' + line + '\\n'); return; }
              if (msg.method === 'initialize') {
                send({ jsonrpc: '2.0', id: msg.id,
                  result: { protocolVersion: '2025-06-18', capabilities: { tools: {} },
                            serverInfo: { name: 'fixture', version: '0.0.1' } } });
              } else if (msg.method === 'tools/list') {
                send({ jsonrpc: '2.0', id: msg.id,
                  result: { tools: [{ name: 'echo', description: 'Echo input',
                                       inputSchema: { type: 'object',
                                         properties: { text: { type: 'string' } } } }] } });
              } else if (msg.method === 'notifications/cancelled') {
                cancelled.push(msg.params);
              } else if (msg.method === 'tools/call' && msg.params.name === 'hang') {
                // never answered
              } else if (msg.method === 'tools/call' && msg.params.name === 'cancelled') {
                send({ jsonrpc: '2.0', id: msg.id,
                  result: { content: [{ type: 'text', text: JSON.stringify(cancelled) }] } });
              } else if (msg.method === 'tools/call' && msg.params.name.startsWith('sized')) {
                // Pads the reply so its serialized line, before the line ending, is exactly arguments.bytes long.
                const reply = { jsonrpc: '2.0', id: msg.id, result: { content: [{ type: 'text', text: '' }] } };
                reply.result.content[0].text = 'x'.repeat(msg.params.arguments.bytes - JSON.stringify(reply).length);
                process.stdout.write(JSON.stringify(reply) + (msg.params.name === 'sized-crlf' ? '\\r\\n' : '\\n'));
              } else if (msg.method === 'tools/call') {
                const text = (msg.params && msg.params.arguments && msg.params.arguments.text) || '';
                send({ jsonrpc: '2.0', id: msg.id,
                  result: { content: [{ type: 'text', text: 'echo:' + text }] } });
              } else if (msg.method === 'ping') {
                send({ jsonrpc: '2.0', id: msg.id, result: {} });
              } else if (msg.method && msg.id !== undefined) {
                send({ jsonrpc: '2.0', id: msg.id,
                  error: { code: -32601, message: 'Method not found: ' + msg.method } });
              }
              // notifications (no id): silent
            });
            function send(obj) { process.stdout.write(JSON.stringify(obj) + '\\n'); }
            """;

    private Path fixturePath;
    private final List<JsonRpc.Message> received = new CopyOnWriteArrayList<>();
    private final AtomicReference<Throwable> error = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH; skipping stdio transport test");
        fixturePath = Files.createTempFile("mcp-fixture-", ".js");
        Files.writeString(fixturePath, FIXTURE_SCRIPT);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (fixturePath != null) Files.deleteIfExists(fixturePath);
    }

    /** Annotated so the constructor call is legal here; it propagates to every caller. */
    @MustBeClosed
    private McpStdioTransport newTransport() {
        return new McpStdioTransport("fixture", List.of("node", fixturePath.toString()), Map.of());
    }

    @Test
    void initializeAndCallToolRoundTrip() throws Exception {
        try (var transport = newTransport()) {
            var initLatch = new CountDownLatch(1);
            var callLatch = new CountDownLatch(1);
            var tools = new CompletableFuture<JsonRpc.Response>();
            var call = new AtomicReference<JsonRpc.Response>();

            transport.start(msg -> {
                received.add(msg);
                if (msg instanceof JsonRpc.Response r) {
                    if (r.id().equals(1L)) initLatch.countDown();
                    else if (r.id().equals(2L)) tools.complete(r);
                    else if (r.id().equals(3L)) { call.set(r); callLatch.countDown(); }
                }
            }, error::set);

            transport.send(new JsonRpc.Request(1L, "initialize", initParams()));
            assertTrue(initLatch.await(5, TimeUnit.SECONDS), "initialize response");

            transport.send(new JsonRpc.Notification("notifications/initialized", null));
            transport.send(new JsonRpc.Request(2L, "tools/list", new JsonObject()));

            var toolArr = tools.get(5, TimeUnit.SECONDS).result().getAsJsonObject().getAsJsonArray("tools");
            assertEquals(1, toolArr.size());
            assertEquals("echo", toolArr.get(0).getAsJsonObject().get("name").getAsString());

            var callParams = new JsonObject();
            callParams.addProperty("name", "echo");
            var args = new JsonObject();
            args.addProperty("text", "hi");
            callParams.add("arguments", args);
            transport.send(new JsonRpc.Request(3L, "tools/call", callParams));
            assertTrue(callLatch.await(5, TimeUnit.SECONDS), "tools/call response");
            var content = call.get().result().getAsJsonObject().getAsJsonArray("content");
            assertEquals("echo:hi", content.get(0).getAsJsonObject().get("text").getAsString());
            assertNull(error.get(), "no transport error during round-trip");
        }
    }

    @Test
    void closeTerminatesProcessAndStopsReader() throws Exception {
        try (var transport = newTransport()) {
            // onMessage runs on the reader thread, so the ping's answer names it and shows the process alive.
            var reader = new CompletableFuture<Thread>();
            transport.start(msg -> {
                received.add(msg);
                reader.complete(Thread.currentThread());
            }, error::set);
            transport.send(new JsonRpc.Request(1L, "ping", null));
            var readerThread = reader.get(5, TimeUnit.SECONDS);
            transport.close();
            // close() must not throw and must not surface a spurious onError for the EOF, which only the reader reports.
            AwaitFixture.await().untilAsserted(() -> assertFalse(readerThread.isAlive(), "the reader never stopped"));
            assertNull(error.get(), "EOF after explicit close must not surface as error");
        }
    }

    @Test
    void closeDoesNotInterruptTheReaderMidDispatch() throws Exception {
        try (var transport = newTransport()) {
            // JCLAW-752: destroying the process and closing the streams is what
            // unblocks the reader — an interrupt cannot. Interrupting it only lands
            // the flag on whatever the dispatch is doing at the time, and an
            // onMessage handler mid-DB-write takes that as an NIO channel close.
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var returned = new CountDownLatch(1);
            var interrupted = new AtomicBoolean(false);
            transport.start(msg -> {
                received.add(msg);
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                    // An interrupt that lands as the release wakes the thread leaves the flag set instead of throwing.
                    if (Thread.currentThread().isInterrupted()) interrupted.set(true);
                } catch (InterruptedException _) {
                    interrupted.set(true);
                    Thread.currentThread().interrupt();
                } finally {
                    returned.countDown();
                }
            }, error::set);

            transport.send(new JsonRpc.Request(1L, "ping", null));
            assertTrue(entered.await(5, TimeUnit.SECONDS), "ping response must reach the handler");

            // close() runs on this thread, so any interrupt it fires reaches the reader before the release does.
            transport.close();
            release.countDown();
            assertTrue(returned.await(5, TimeUnit.SECONDS), "the released handler must return");
            assertFalse(interrupted.get(), "close() must not interrupt the reader mid-dispatch");
        }
    }

    @Test
    void closeReturnsPromptlyWhenSubprocessIsIdle() throws Exception {
        // JCLAW-439 regression: an idle MCP server (no stdout output, ignores
        // stdin EOF) leaves the readLoop blocked in a non-interruptible
        // read of stdout. close() must destroy the process BEFORE closing
        // stdout, or stdout.close() stalls — which wedged graceful shutdown
        // for ShutdownJob's full 15s. `sleep` is the ideal stand-in: outputs nothing, never exits
        // on stdin EOF, so the old close()-stdout-first order would hang here.
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase().startsWith("windows"),
                "no POSIX 'sleep'; skipping");
        var name = "idle-" + UUID.randomUUID();
        try (var idle = new McpStdioTransport(name, List.of("sleep", "30"), Map.of())) {
            idle.start(received::add, error::set);
            AwaitFixture.await().untilAsserted(() -> {
                var stack = readerStack(name);
                assertTrue(stack.stream().anyMatch(frame -> frame.startsWith("java.base/java.io.FileInputStream.readBytes(")),
                        "the reader never entered its blocking read of stdout: " + stack);
            });
            // close() is the assertion here; the resource block only covers the paths
            // that never reach it. McpStdioTransport.close() is idempotent.
            assertTimeoutPreemptively(Duration.ofSeconds(5), idle::close,
                    "close() must not deadlock on the stdout reader lock");
        }
    }

    /** Its child holds the pipe the message is still being written to, as the server itself does under bwrap. */
    @Test
    void closeStopsAServerThatLeftAMessageHalfRead() throws Exception {
        var sleep = "sleep 300." + System.nanoTime();
        // dd takes one byte of the message, so the line printed after it says the write has begun.
        var script = """
                dd bs=1 count=1 >/dev/null 2>&1
                echo '{"jsonrpc":"2.0","method":"reading"}'
                %s
                true
                """.formatted(sleep);
        try (var stuck = new McpStdioTransport("stuck", List.of("/bin/sh", "-c", script), Map.of())) {
            try {
                var reading = new CountDownLatch(1);
                stuck.start(_ -> reading.countDown(), error::set);
                var message = new JsonRpc.Notification("long", Map.of("text", "x".repeat(1_000_000)));
                var refused = CompletableFuture.supplyAsync(() -> assertThrows(IOException.class, () -> stuck.send(message)),
                        send -> Thread.ofPlatform().daemon(true).start(send));
                assertTrue(reading.await(10, TimeUnit.SECONDS), "the server never got the message's first byte");

                assertTimeoutPreemptively(Duration.ofSeconds(10), stuck::close, "close() must not wait for the write");

                refused.get(10, TimeUnit.SECONDS);
                AwaitFixture.await().untilAsserted(() -> assertEquals(0, running(sleep).count(), "processes left behind"));
            } finally {
                running(sleep).forEach(ProcessHandle::destroyForcibly);
            }
        }
    }

    @Test
    void closeStopsWhatAnIdleServerThatIgnoresTheEndOfItsInputStarted() throws Exception {
        var sleep = "sleep 300." + System.nanoTime();
        try (var idle = new McpStdioTransport("idle-parent", List.of("/bin/sh", "-c", sleep + "\ntrue"), Map.of())) {
            try {
                idle.start(received::add, error::set);
                // The shell's own command line holds the sleep's text, so two processes are the shell and its child.
                AwaitFixture.await().untilAsserted(() -> assertEquals(2, running(sleep).count(), "the shell and its sleep"));

                assertTimeoutPreemptively(Duration.ofSeconds(10), idle::close);

                AwaitFixture.await().untilAsserted(() -> assertEquals(0, running(sleep).count(), "processes left behind"));
            } finally {
                running(sleep).forEach(ProcessHandle::destroyForcibly);
            }
        }
    }

    @Test
    void closeLetsAServerBehindALauncherFinishStopping() throws Exception {
        var stopped = Files.createTempFile("mcp-stopped-", ".txt");
        try {
            closeBehindALauncher("trap 'sleep 0.3; echo stopped >\"" + stopped + "\"; exit' TERM");
            assertEquals("stopped\n", Files.readString(stopped));
        } finally {
            Files.deleteIfExists(stopped);
        }
    }

    @Test
    void closeKillsAServerBehindALauncherThatIgnoresTheSignalToStop() throws Exception {
        closeBehindALauncher("trap '' TERM");
    }

    /** Closes a transport whose server is a shell's child that runs {@code trap}, and asserts that neither is left. */
    private void closeBehindALauncher(String trap) throws Exception {
        var marker = "launched-" + UUID.randomUUID();
        var server = """
                # %s
                %s
                echo '{"jsonrpc":"2.0","method":"ready"}'
                while :; do sleep 0.1; done
                """.formatted(marker, trap);
        var command = List.of("/bin/sh", "-c", "/bin/sh -c \"$0\"\ntrue", server);
        try (var launched = new McpStdioTransport("launched", command, Map.of())) {
            try {
                var ready = new CountDownLatch(1);
                launched.start(_ -> ready.countDown(), error::set);
                assertTrue(ready.await(10, TimeUnit.SECONDS), "the server never started");

                assertTimeoutPreemptively(Duration.ofSeconds(10), launched::close);

                AwaitFixture.await().untilAsserted(() -> assertEquals(0, running(marker).count(), "processes left behind"));
            } finally {
                running(marker).forEach(ProcessHandle::destroyForcibly);
            }
        }
    }

    /** The sleep has left the server's process tree and holds the pipe, so the write under way outlasts the close. */
    @Test
    void aSendAfterCloseIsRefusedWhileAnEarlierMessageIsStillBeingWritten() throws Exception {
        var sleep = "sleep 300." + System.nanoTime();
        var script = """
                exec 3<&0
                (%s &)
                dd bs=1 count=1 >/dev/null 2>&1
                echo '{"jsonrpc":"2.0","method":"reading"}'
                exec %s
                """.formatted(sleep, sleep);
        try (var stuck = new McpStdioTransport("stuck", List.of("/bin/sh", "-c", script), Map.of())) {
            CompletableFuture<IOException> writing = null;
            try {
                var reading = new CountDownLatch(1);
                stuck.start(_ -> reading.countDown(), error::set);
                var message = new JsonRpc.Notification("long", Map.of("text", "x".repeat(1_000_000)));
                writing = CompletableFuture.supplyAsync(() -> assertThrows(IOException.class, () -> stuck.send(message)),
                        send -> Thread.ofPlatform().daemon(true).start(send));
                assertTrue(reading.await(10, TimeUnit.SECONDS), "the server never got the message's first byte");
                assertTimeoutPreemptively(Duration.ofSeconds(10), stuck::close);
                assertFalse(writing.isDone(), "the write must still be under way");

                var refused = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThrows(IOException.class,
                        () -> stuck.send(new JsonRpc.Notification("late", null))), "a late send waited for the write");
                assertEquals("transport closed", refused.getMessage());
            } finally {
                running(sleep).forEach(ProcessHandle::destroyForcibly);
            }
            writing.get(10, TimeUnit.SECONDS);
        }
    }

    private static Stream<ProcessHandle> running(String command) {
        return ProcessHandle.allProcesses().filter(p -> p.info().commandLine().orElse("").contains(command));
    }

    @Test
    void aTimedOutRequestSendsOneCancelledNotification() throws Exception {
        try (var transport = newTransport();
             var client = new McpClient("fixture", transport, "0", Duration.ofSeconds(10), Duration.ofMillis(300))) {
            client.connect();
            var noArgs = new JsonObject();
            var ex = assertThrows(McpException.class, () -> client.callTool("hang", noArgs));
            assertTrue(ex.getMessage().contains("timed out"), ex.getMessage());
            // The fixture reports the cancellations it received; the stdio pipe keeps them in order.
            var seen = JsonParser.parseString(client.callTool("cancelled", new JsonObject()).content()).getAsJsonArray();
            assertEquals(1, seen.size(), seen.toString());
            var cancel = seen.get(0).getAsJsonObject();
            // initialize is 1 and tools/list 2, so the call that hung is 3.
            assertEquals(3, cancel.get("requestId").getAsInt());
            assertTrue(cancel.get("reason").getAsString().contains("timed out"), cancel.toString());
            assertEquals(McpClient.State.READY, client.state());
        }
    }

    private static JsonObject sizedArgs(int bytes) {
        var args = new JsonObject();
        args.addProperty("bytes", bytes);
        return args;
    }

    @Test
    void aMessageOfExactlyTheLimitIsReadWhole() throws Exception {
        try (var transport = newTransport();
             var client = new McpClient("fixture", transport, "0", Duration.ofSeconds(10), Duration.ofSeconds(30))) {
            client.connect();
            var result = client.callTool("sized", sizedArgs(McpTransport.MAX_MESSAGE_BYTES));
            // initialize is 1 and tools/list 2, so this call is 3.
            var overhead = "{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"\"}]}}".length();
            assertEquals("x".repeat(McpTransport.MAX_MESSAGE_BYTES - overhead), result.content());
            assertEquals(McpClient.State.READY, client.state());
        }
    }

    @Test
    void aMessageOfExactlyTheLimitEndedByCrlfIsReadWhole() throws Exception {
        try (var transport = newTransport();
             var client = new McpClient("fixture", transport, "0", Duration.ofSeconds(10), Duration.ofSeconds(30))) {
            client.connect();
            var result = client.callTool("sized-crlf", sizedArgs(McpTransport.MAX_MESSAGE_BYTES));
            var overhead = "{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"\"}]}}".length();
            assertEquals("x".repeat(McpTransport.MAX_MESSAGE_BYTES - overhead), result.content());
        }
    }

    @Test
    void multiByteTextSpanningManyReadsArrivesIntact() throws Exception {
        try (var transport = newTransport();
             var client = new McpClient("fixture", transport, "0", Duration.ofSeconds(10), Duration.ofSeconds(30))) {
            client.connect();
            var text = "é😀".repeat(30_000);
            var args = new JsonObject();
            args.addProperty("text", text);
            assertEquals("echo:" + text, client.callTool("echo", args).content());
        }
    }

    @Test
    void aMessageOneByteOverTheLimitDropsTheConnectionNamingTheServerAndTheLimit() throws Exception {
        try (var transport = newTransport();
             var client = new McpClient("fixture", transport, "0", Duration.ofSeconds(10), Duration.ofSeconds(30))) {
            client.connect();
            var ex = assertThrows(IOException.class,
                    () -> client.callTool("sized", sizedArgs(McpTransport.MAX_MESSAGE_BYTES + 1)));
            assertEquals("MCP server 'fixture' sent a message over the 16 MiB limit", ex.getMessage());
            assertEquals(McpClient.State.DISCONNECTED, client.state());
        }
    }

    private static JsonObject initParams() {
        var params = new JsonObject();
        params.addProperty("protocolVersion", "2025-06-18");
        params.add("capabilities", new JsonObject());
        var info = new JsonObject();
        info.addProperty("name", "test");
        info.addProperty("version", "0.0.1");
        params.add("clientInfo", info);
        return params;
    }

    /**
     * The stack of transport {@code name}'s reader, empty when no such thread runs. The reader is a virtual thread, which
     * {@code Thread.getAllStackTraces} leaves out and a thread dump lists.
     */
    private static List<String> readerStack(String name) throws IOException {
        var dir = Files.createTempDirectory("mcp-threads-");
        var dump = dir.resolve("threads.json");
        try {
            ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
                    .dumpThreads(dump.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.JSON);
            var containers = JsonParser.parseString(Files.readString(dump)).getAsJsonObject()
                    .getAsJsonObject("threadDump").getAsJsonArray("threadContainers");
            for (var container : containers) {
                for (var thread : container.getAsJsonObject().getAsJsonArray("threads")) {
                    var t = thread.getAsJsonObject();
                    if (t.get("name").getAsString().equals("mcp-stdio-" + name)) {
                        var stack = new ArrayList<String>();
                        for (var frame : t.getAsJsonArray("stack")) stack.add(frame.getAsString());
                        return stack;
                    }
                }
            }
            return List.of();
        } finally {
            Files.deleteIfExists(dump);
            Files.delete(dir);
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
