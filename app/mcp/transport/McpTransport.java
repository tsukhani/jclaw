package mcp.transport;

import mcp.McpException;
import mcp.jsonrpc.JsonRpc;
import org.jspecify.annotations.Nullable;
import utils.SecretRedactor;
import utils.Strings;

import java.io.IOException;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bidirectional MCP transport channel (JCLAW-31).
 *
 * <p>Two implementations exist: {@link McpStdioTransport} (subprocess
 * stdin/stdout), {@code McpStreamableHttpTransport} (HTTP POST with optional
 * SSE upgrade per the MCP 2025-06-18 spec). The shared contract:
 *
 * <ol>
 *   <li>{@link #start} begins the read loop and registers callbacks for
 *       inbound messages and unrecoverable errors. Must be called before
 *       any {@link #send}.</li>
 *   <li>{@link #send} writes a single JSON-RPC message to the wire. May
 *       block on I/O, and a failed send may wait for its peer to exit so it
 *       can report why. Implementations MUST be safe to call concurrently.</li>
 *   <li>{@link #close} stops the read loop and releases resources. Idempotent.</li>
 * </ol>
 *
 * <p>Implementations deliver every inbound message — responses, notifications,
 * AND server-initiated requests — through {@code onMessage}. The
 * {@link mcp.McpClient} above does the request/response correlation and
 * notification dispatch.
 */
public interface McpTransport extends AutoCloseable {

    /**
     * The most of one inbound message a transport holds, fixed by the operator's choice (JF-29) with no
     * override. A larger one is refused before the rest is read: stdio, which cannot tell which call a
     * line answers before parsing it, drops the connection; HTTP fails the one request it answers.
     */
    int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;

    /** The refusal for a message over {@link #MAX_MESSAGE_BYTES}; never quotes the message. */
    static String oversizeMessage(String server) {
        return "MCP server '%s' sent a message over the %d MiB limit".formatted(server, MAX_MESSAGE_BYTES / (1024 * 1024));
    }

    /** What {@link #oneLine} escapes: any of {@link Strings#LINE_BREAK_CHARS} but a tab, which breaks no line. */
    Pattern ONE_LINE_ESCAPED = Pattern.compile("[" + Strings.LINE_BREAK_CHARS + "&&[^\\t]]");

    /**
     * {@code text} a server supplied, such as a method name or an error ending in a STDIO server's stderr, with its
     * credentials masked by {@link SecretRedactor#redact} and then every character that breaks a line escaped, so none
     * of it can start a log line of its own, or rewrite an earlier one in a terminal, and pass for an entry JClaw
     * wrote: {@code \r} and {@code \n} as those escapes, any other control or line or paragraph separator as
     * <code>&#92;u</code> and four lowercase hex digits. A tab stays a tab. Masking comes first because an escape ends
     * in a word character, which hides a key written right after it from the redactor. A backslash the server sent is
     * left as it is, so {@code \n} or <code>&#92;u001b</code> in the log may be the server's own text.
     */
    static @Nullable String oneLine(@Nullable String text) {
        return text == null ? null : ONE_LINE_ESCAPED.matcher(SecretRedactor.redact(text))
                .replaceAll(m -> Matcher.quoteReplacement(escaped(m.group().charAt(0))));
    }

    private static String escaped(char c) {
        return switch (c) {
            case '\r' -> "\\r";
            case '\n' -> "\\n";
            default -> "\\u" + HexFormat.of().toHexDigits(c);
        };
    }

    void start(Consumer<JsonRpc.Message> onMessage, Consumer<Throwable> onError) throws IOException;

    /**
     * As {@link #start(Consumer, Consumer)}, plus {@code onRequestFailed}, called with a request's
     * id when that request alone failed and the connection did not. A transport with no such
     * failure mode keeps this default, which never calls it.
     */
    default void start(Consumer<JsonRpc.Message> onMessage,
                       BiConsumer<Object, McpException> onRequestFailed,
                       Consumer<Throwable> onError) throws IOException {
        start(onMessage, onError);
    }

    void send(JsonRpc.Message msg) throws IOException;

    /**
     * As {@link #send(JsonRpc.Message)}, with headers for this one message. Only Streamable HTTP
     * has anywhere to put them (JCLAW-1443); every other transport keeps this default.
     */
    default void send(JsonRpc.Message msg, Map<String, String> requestHeaders) throws IOException {
        send(msg);
    }

    /** Whether {@link #send(JsonRpc.Message, Map)} puts its headers on the wire. */
    default boolean carriesHeaders() {
        return false;
    }

    /**
     * Give up on request {@code requestId}, which its caller stopped waiting for (JCLAW-1444):
     * stdio tells the server with {@code notifications/cancelled}, HTTP cancels the request's
     * call. Never fails the connection; the default does nothing.
     */
    default void cancel(Object requestId, String reason) {}

    @Override
    void close();
}
