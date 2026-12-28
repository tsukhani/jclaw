package mcp.transport;

import com.google.errorprone.annotations.MustBeClosed;
import mcp.jsonrpc.JsonRpc;
import models.McpServer;
import org.jspecify.annotations.Nullable;
import play.Logger;
import services.CredentialMask;
import services.EventLogger;
import utils.SecretRedactor;
import utils.SubprocessEnv;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * MCP stdio transport: spawn a subprocess and exchange line-delimited JSON-RPC
 * over its stdin/stdout (JCLAW-31).
 *
 * <p>Per the MCP stdio spec each message is a single UTF-8 JSON line terminated
 * by {@code \n}. Servers may write logs to stderr; we forward those to SLF4J
 * at DEBUG so they're visible on demand without drowning the application log
 * (many servers print multi-line boot banners on every connect).
 *
 * <p><b>Threading.</b> Two platform threads per connection: one reads stdout
 * and dispatches every received line as a {@link JsonRpc.Message}; one drains
 * stderr to the log and keeps its last lines, masked, for the error a closed
 * stdout or a failed write to an exited server reports. {@link #send} is guarded
 * by a {@link ReentrantLock} (not {@code synchronized}) so a virtual-thread writer
 * blocked on the subprocess pipe releases its carrier instead of pinning it; a
 * failed write waits for the exit after releasing it.
 */
public final class McpStdioTransport implements McpTransport {

    /** A stderr line is cut here, so a server writing without newlines cannot grow the drain's buffer. */
    private static final int STDERR_LINE_MAX_BYTES = 16 * 1024;
    /** Stderr lines kept for the EOF report; more than {@link McpServer#LAST_ERROR_MAX_CHARS} can show. */
    private static final int STDERR_TAIL_LINES = 64;
    /** How long a closed stdout or a failed write waits for the rest of stderr and the exit status to report them. */
    private static final long EOF_SETTLE_MILLIS = 2_000;
    /** How long a close lets the server, and what it started, exit on the signal to stop before it kills them. */
    private static final Duration STOP_GRACE = Duration.ofSeconds(2);
    private static final Duration STOP_POLL = Duration.ofMillis(2);
    private static final String EOF = "stdio EOF";
    private static final String CATEGORY_PROTOCOL = "MCP_PROTOCOL";

    private final List<String> command;
    private final Map<String, String> env;
    private final String name;
    /** Longest first, so a secret that holds a shorter one is masked whole. */
    private final List<String> maskedValues;

    private @Nullable Process process;
    private @Nullable BufferedWriter stdin;
    private @Nullable InputStream stdout;
    private Consumer<JsonRpc.Message> onMessage = _ -> {};
    private Consumer<Throwable> onError = _ -> {};
    private volatile boolean closed;
    private final ReentrantLock sendLock = new ReentrantLock();
    private final ArrayDeque<String> stderrTail = new ArrayDeque<>();
    private final CompletableFuture<Void> stderrDrained = new CompletableFuture<>();
    /**
     * What the read loop reported, kept for the sends after it: a client closes the transport on that report, and
     * {@code transport closed} would then replace why the server stopped as the connection's error.
     */
    private volatile @Nullable String reported;

    @MustBeClosed
    public McpStdioTransport(String name, List<String> command, Map<String, String> env) {
        this(name, command, env, List.of());
    }

    /**
     * @param maskedValues values masked wherever stderr is logged or reported, such as the server's configured
     *        {@code env}, URL-encoded and JSON-escaped too; one shorter than {@link CredentialMask#MIN_CHARS} is left
     *        alone, as it is there
     */
    @MustBeClosed
    public McpStdioTransport(String name, List<String> command, Map<String, String> env,
                             Collection<String> maskedValues) {
        if (command == null || command.isEmpty()) {
            throw new IllegalArgumentException("command required");
        }
        this.name = name;
        this.command = List.copyOf(command);
        this.env = env == null ? Map.of() : Map.copyOf(env);
        this.maskedValues = maskedValues.stream()
                .filter(v -> v != null && v.length() >= CredentialMask.MIN_CHARS)
                // A server can print a value as it sent it, inside a URL or a JSON string.
                .flatMap(v -> Stream.of(v, URLEncoder.encode(v, StandardCharsets.UTF_8),
                        v.replace("\\", "\\\\").replace("\"", "\\\"")))
                .distinct()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
    }

    @Override
    public void start(Consumer<JsonRpc.Message> onMessage, Consumer<Throwable> onError) throws IOException {
        this.onMessage = onMessage;
        this.onError = onError;
        var pb = new ProcessBuilder(command);
        // JCLAW-779: strip inherited host secrets (PLAY_SECRET, AWS_/ANTHROPIC_/…
        // keys) — the child gets the secret-filtered host env with the
        // operator-supplied MCP config env layered on top (config wins).
        SubprocessEnv.apply(pb, env);
        process = pb.start();
        stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        var out = process.getInputStream();
        stdout = out;
        var reader = new MessageReader(out);
        var stderr = process.getErrorStream();
        // Platform threads: a blocking pipe read cannot unmount a virtual thread, so each reader would pin a
        // carrier and spend the scheduler's bounded compensation; 18 servers held 36 of 45 carriers (JF-1513).
        Thread.ofPlatform().daemon(true).name("mcp-stdio-" + name).start(() -> readLoop(reader));
        Thread.ofPlatform().daemon(true).name("mcp-stderr-" + name).start(() -> drainStderr(stderr));
    }

    @Override
    public void send(JsonRpc.Message msg) throws IOException {
        // Also ahead of the lock: a write under way when the transport closed can keep it for good, if a process that
        // left the server's tree holds the pipe.
        refuseIfClosed();
        IOException failed;
        sendLock.lock();
        try {
            var out = stdin;
            refuseIfClosed();
            if (out == null) throw new IOException("transport not started");
            failed = write(out, msg);
        } finally {
            sendLock.unlock();
        }
        // Out of sendLock: the wait for the exit can take the whole settle window.
        if (failed != null) throw exitReportOr(failed);
    }

    private void refuseIfClosed() throws IOException {
        if (closed) throw new IOException(Objects.requireNonNullElse(reported, "transport closed"));
    }

    private static @Nullable IOException write(BufferedWriter out, JsonRpc.Message msg) {
        try {
            out.write(JsonRpc.encode(msg));
            out.write('\n');
            out.flush();
            return null;
        } catch (IOException e) {
            return e;
        }
    }

    /**
     * The JDK's {@code Stream closed} or {@code Broken pipe} says nothing of why the server exited, so a write to one
     * that has exited throws the read loop's report, with the JDK's failure as its cause.
     */
    private IOException exitReportOr(IOException failed) {
        var p = process;
        if (p == null) return failed;
        settle(p);
        // closed after the wait: a close by JClaw during it kills the server, and that exit is not why the write failed.
        // reported after closed: the read loop keeps it before the onError whose handler closes the transport.
        if (closed) {
            var kept = reported;
            return kept == null ? failed : new IOException(kept, failed);
        }
        if (p.isAlive()) return failed;
        var kept = reported;
        return new IOException(kept == null ? report(p) : kept, failed);
    }

    @Override
    public void cancel(Object requestId, String reason) {
        try {
            send(new JsonRpc.Notification("notifications/cancelled", Map.of("requestId", requestId, "reason", reason)));
        } catch (IOException e) {
            EventLogger.warn(CATEGORY_PROTOCOL, "MCP server '%s': failed to cancel request %s: %s"
                    .formatted(name, requestId, McpTransport.oneLine(e.getMessage())));
        }
    }

    @Override
    public void close() {
        closed = true;
        var p = process;
        // Listed before the input closes: what a server started is out of its handle's reach once it exits. An exited
        // server is not asked, since its pid may by now be another process's.
        var doomed = p != null && p.isAlive()
                ? Stream.concat(Stream.of(p.toHandle()), p.descendants()).toList() : List.<ProcessHandle>of();
        // Close stdin first so the subprocess sees EOF on its input and a
        // well-behaved server can exit cleanly. Then destroy the process BEFORE
        // closing stdout (JCLAW-439): the readLoop is blocked in a
        // non-interruptible read that only the subprocess's end of the pipe
        // closing returns; closing stdout first stalled ShutdownJob's full 15s
        // on any MCP server that doesn't exit on stdin EOF.
        closeInput();
        stop(doomed);
        try { if (stdout != null) stdout.close(); } catch (IOException _) { /* best effort */ }
    }

    /** Leaves the input open while a message is being written: closing waits for that, for good if the server stopped reading. */
    private void closeInput() {
        if (!sendLock.tryLock()) return;
        try {
            if (stdin != null) stdin.close();
        } catch (IOException _) {
            /* best effort */
        } finally {
            sendLock.unlock();
        }
    }

    /** Stops a server's whole tree: behind a launcher, such as npx or the Linux sandbox's bwrap, the server is a child of it. */
    private static void stop(List<ProcessHandle> tree) {
        // Through the handles: Process.destroy closes stdin as well, and so waits for a write under way (JF-1625).
        tree.forEach(ProcessHandle::destroy);
        long deadline = System.nanoTime() + STOP_GRACE.toNanos();
        try {
            // Looked at, not awaited through onExit, which reports a process the JVM did not start itself 0.3 s late.
            while (tree.stream().anyMatch(ProcessHandle::isAlive) && System.nanoTime() < deadline) {
                Thread.sleep(STOP_POLL);
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        tree.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
    }

    // S1141: outer try catches IOException (terminates the loop); inner try
    // catches RuntimeException (per-line parse failure, loop continues). They
    // are not collapsible — one bad line shouldn't kill the stdio reader.
    @SuppressWarnings("java:S1141")
    private void readLoop(MessageReader in) {
        try {
            String line;
            while (!closed && (line = in.next(McpTransport.MAX_MESSAGE_BYTES, McpTransport.oversizeMessage(name))) != null) {
                if (line.isBlank()) continue;
                try {
                    onMessage.accept(JsonRpc.decode(line));
                } catch (RuntimeException e) {
                    Logger.warn("[mcp:%s] discarding unparseable stdio line: %s", name, e.getMessage());
                }
            }
            if (closed) return;
            var report = eofReport();
            if (!closed) {
                reported = report;
                onError.accept(new IOException(report));
            }
        } catch (IOException e) {
            if (!closed) {
                reported = e.getMessage();
                onError.accept(e);
            }
        }
    }

    private String eofReport() {
        var p = process;
        settle(p);
        return report(p);
    }

    /**
     * Waits up to {@link #EOF_SETTLE_MILLIS} for the rest of stderr and for {@code p} to exit. McpStdioEofReportTest
     * finds a send's wait by this method's name.
     */
    private void settle(@Nullable Process p) {
        // allOf builds a new future, so the timeout below never completes p.onExit() itself.
        var settled = p == null ? CompletableFuture.allOf(stderrDrained)
                : CompletableFuture.allOf(stderrDrained, p.onExit());
        // The delay runs on CompletableFuture's platform-thread delayer, so a virtual-thread sender parks untimed
        // (JDK-8373224).
        settled.completeOnTimeout(null, EOF_SETTLE_MILLIS, TimeUnit.MILLISECONDS).exceptionally(_ -> null).join();
    }

    /**
     * {@value #EOF}, the exit code once the process has exited, and the end of what it wrote to stderr: a server that
     * dies before it answers prints why there (mcp-remote names the host it could not resolve), and nowhere else.
     */
    private String report(@Nullable Process p) {
        var head = p != null && !p.isAlive() ? "%s (exit %d)".formatted(EOF, p.exitValue()) : EOF;
        List<String> lines;
        synchronized (stderrTail) {
            lines = List.copyOf(stderrTail);
        }
        return withTail(head, lines, McpServer.LAST_ERROR_MAX_CHARS);
    }

    /**
     * {@code head}, then as many of the last {@code lines} as fit {@code max} characters, one per line. When not even
     * the last one fits, its end is kept behind an ellipsis.
     */
    private static String withTail(String head, List<String> lines, int max) {
        var kept = new ArrayDeque<String>();
        int room = max - head.length();
        for (int i = lines.size() - 1; i >= 0; i--) {
            var line = lines.get(i);
            if (line.length() + 1 <= room) {
                kept.addFirst(line);
                room -= line.length() + 1;
                continue;
            }
            if (kept.isEmpty() && room > 2) kept.addFirst("…" + line.substring(line.length() - (room - 2)));
            break;
        }
        return kept.isEmpty() ? head : head + "\n" + String.join("\n", kept);
    }

    private void drainStderr(InputStream stderr) {
        try (stderr) {
            var reader = new MessageReader(stderr);
            String line;
            while ((line = reader.next(STDERR_LINE_MAX_BYTES, null)) != null) {
                var shown = masked(line);
                // DEBUG (not INFO): MCP servers commonly use stderr for boot
                // banners, framework copy, and operational chatter (FastMCP
                // prints a 16-line ASCII art on every connect). Default
                // visibility would drown the application log; flip on DEBUG
                // when diagnosing a misbehaving server.
                Logger.debug("[mcp:%s:stderr] %s", name, shown);
                remember(shown);
            }
        } catch (IOException _) {
            /* process closed */
        } finally {
            stderrDrained.complete(null);
        }
    }

    private String masked(String line) {
        var out = line;
        for (var value : maskedValues) out = out.replace(value, SecretRedactor.MASK);
        return SecretRedactor.redact(out);
    }

    private void remember(String line) {
        if (line.isBlank()) return;
        var kept = line.length() > McpServer.LAST_ERROR_MAX_CHARS
                ? line.substring(line.length() - McpServer.LAST_ERROR_MAX_CHARS) : line;
        synchronized (stderrTail) {
            stderrTail.addLast(kept);
            if (stderrTail.size() > STDERR_TAIL_LINES) stderrTail.removeFirst();
        }
    }

    /**
     * Splits a stream into {@code \n}-framed lines over its bytes, so a line past a limit is found
     * before the rest of it is read. A {@code \r} before the {@code \n} is dropped and not counted.
     */
    private static final class MessageReader {
        private final InputStream in;
        private final byte[] buf = new byte[64 * 1024];
        private int pos;
        private int end;

        MessageReader(InputStream in) {
            this.in = in;
        }

        /**
         * The next line, or null at end of stream. A line over {@code max} bytes throws
         * {@code refusal} as an {@link IOException}, or, when {@code refusal} is null, is cut at {@code max}.
         */
        @Nullable String next(int max, @Nullable String refusal) throws IOException {
            var line = new LineBuffer();
            while (true) {
                if (pos == end) {
                    int n = in.read(buf);
                    if (n < 0) return line.size() == 0 ? null : line.text(max, refusal);
                    pos = 0;
                    end = n;
                }
                int newline = pos;
                while (newline < end && buf[newline] != '\n') newline++;
                int take = newline - pos;
                int room = max + 1 - line.size();
                if (take > room) {
                    if (refusal != null) throw new IOException(refusal);
                    take = Math.max(room, 0);
                }
                line.write(buf, pos, take);
                if (newline < end) {
                    pos = newline + 1;
                    return line.text(max, refusal);
                }
                pos = end;
            }
        }
    }

    /** Holds one line's bytes; reads them in place rather than copying a line of up to 16 MiB. */
    private static final class LineBuffer extends ByteArrayOutputStream {
        String text(int max, @Nullable String refusal) throws IOException {
            int length = count > 0 && buf[count - 1] == '\r' ? count - 1 : count;
            if (length > max) {
                if (refusal != null) throw new IOException(refusal);
                length = max;
            }
            return new String(buf, 0, length, StandardCharsets.UTF_8);
        }
    }
}
