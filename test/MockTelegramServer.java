import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.telegram.telegrambots.meta.TelegramUrl;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Embedded HTTP mock of the Telegram Bot API for integration tests (JCLAW-96).
 *
 * <p>Listens on {@code 127.0.0.1:0} (ephemeral port) and responds to Bot API
 * requests at the {@code /bot<token>/<method>} path shape. Tests inspect
 * the recorded request list via {@link #requests()} to assert wire-format
 * behavior, and can override responses per method name via
 * {@link #respondWith}. Delays are per-method, configurable via
 * {@link #delay} for the timing tests.
 *
 * <p>Default responses aim to satisfy the telegrambots SDK's deserializer:
 * <ul>
 *   <li>{@code Message}-returning methods ({@code sendMessage},
 *       {@code editMessageText}, {@code sendPhoto}) → minimal valid Message.
 *   <li>{@code Boolean}-returning methods ({@code deleteMessage}, {@code deleteMessages},
 *       {@code sendChatAction}) → {@code {ok:true,result:true}}.
 *   <li>Anything else → {@code {ok:true,result:true}}.
 * </ul>
 *
 * <p>Lifecycle: {@link #start} binds the port and starts the executor;
 * {@link #close} stops both. Tests that override behavior via
 * {@link #respondWith} or {@link #delay} should reset state by recreating
 * the server per-test (cheap; binding is sub-millisecond on localhost).
 */
public final class MockTelegramServer implements AutoCloseable {

    /** Recorded request tuple — method name derived from the path after {@code /bot<token>/}. */
    public record RecordedRequest(String method, String path, String body) {}

    /** Canned response override. */
    private record CannedResponse(int statusCode, String body, long delayMs) {}

    private final HttpServer server;
    private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    private final List<RecordedRequest> answered = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, CannedResponse> overrides = new ConcurrentHashMap<>();
    // JCLAW-359: per-method response sequences — each request to a method pops the
    // next canned response off its queue, so a test can script "fail then succeed".
    // Once a queue is drained, the handler falls back to the static override (if
    // any) and then the default response.
    private final ConcurrentHashMap<String, Queue<CannedResponse>> sequences =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Queue<CountDownLatch>> holds = new ConcurrentHashMap<>();
    private volatile Consumer<RecordedRequest> beforeAnswer = _ -> { };
    private volatile long globalDelayMs = 0;

    public MockTelegramServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // Small thread pool — tests exercise at most ~10 concurrent requests
        // for the parallelism timing assertion. A fixed size keeps the
        // scheduler behavior predictable.
        server.setExecutor(Executors.newFixedThreadPool(16));
        server.createContext("/", new BotApiHandler());
    }

    public void start() {
        server.start();
    }

    @Override
    public void close() {
        server.stop(0);
        if (server.getExecutor() instanceof ExecutorService es) {
            es.shutdownNow();
        }
    }

    /** Port the server bound to. Ephemeral; assigned by the OS. */
    public int port() {
        return server.getAddress().getPort();
    }

    /**
     * TelegramUrl pointing at this mock server. Pass to
     * {@link channels.TelegramChannel#installForTest} so the sink's Bot
     * API calls target the mock instead of api.telegram.org.
     */
    public TelegramUrl telegramUrl() {
        return TelegramUrl.builder()
                .schema("http")
                .host("127.0.0.1")
                .port(port())
                .build();
    }

    /** Snapshot of recorded requests in arrival order. */
    public List<RecordedRequest> requests() {
        return List.copyOf(requests);
    }

    /**
     * Snapshot of the requests answered so far, in the order their responses went out: the order a chat shows the
     * messages in, where a slow upload's arrival order would not.
     */
    public List<RecordedRequest> answered() {
        return List.copyOf(answered);
    }

    /**
     * Count requests whose method (path suffix after /bot&lt;token&gt;/) equals
     * {@code methodName} case-insensitively. The telegrambots SDK sends
     * lowercase method names on the wire (e.g. {@code sendmessage}) even
     * though the public Bot API docs use camelCase, so callers can assert
     * against the documented name and the mock normalizes internally.
     */
    public long countRequests(String methodName) {
        return requests.stream().filter(r -> r.method().equalsIgnoreCase(methodName)).count();
    }

    /**
     * Override the response for a specific Bot API method. Matched
     * case-insensitively against the SDK's lowercased request path.
     * Status codes other than 200 exercise the SDK's error path — the
     * SDK throws {@code TelegramApiRequestException} which the sink's
     * catch blocks route through {@code recordFlushFailure}.
     */
    public void respondWith(String methodName, int statusCode, String body) {
        overrides.put(methodName.toLowerCase(), new CannedResponse(statusCode, body, 0));
    }

    /** Override + inject a per-response delay in milliseconds (for timing tests). */
    public void respondWithDelay(String methodName, int statusCode, String body, long delayMs) {
        overrides.put(methodName.toLowerCase(), new CannedResponse(statusCode, body, delayMs));
    }

    /**
     * JCLAW-359: enqueue one scripted response for {@code methodName}. Successive
     * requests to that method pop responses in FIFO order; after the queue drains,
     * the handler falls back to any static {@link #respondWith} override and then
     * the default. Use to script a "first call 400, second call 200" sequence — the
     * plain-text-fallback path needs the second send to succeed.
     */
    public void enqueueResponse(String methodName, int statusCode, String body) {
        sequences.computeIfAbsent(methodName.toLowerCase(),
                        _ -> new ConcurrentLinkedQueue<>())
                .add(new CannedResponse(statusCode, body, 0));
    }

    /**
     * Hold the next request to {@code methodName}, already recorded, until {@code release} opens, for up to 30 s, then
     * answer it as usual: the caller's send is still in flight meanwhile.
     */
    public void holdNext(String methodName, CountDownLatch release) {
        holds.computeIfAbsent(methodName.toLowerCase(), _ -> new ConcurrentLinkedQueue<>()).add(release);
    }

    /** Run {@code hold} on each recorded request before it is answered: the caller's send is in flight until it returns. */
    public void beforeAnswering(Consumer<RecordedRequest> hold) {
        beforeAnswer = hold;
    }

    /** Global delay injected into every response. Use for the parallelism timing test. */
    public void delay(long delayMs) {
        this.globalDelayMs = delayMs;
    }

    // ── Default response bodies ─────────────────────────────────────────────

    private static final String DEFAULT_MESSAGE_RESPONSE =
            "{\"ok\":true,\"result\":{\"message_id\":1,\"chat\":{\"id\":1,\"type\":\"private\"},\"date\":1,\"text\":\"mock\"}}";
    private static final String DEFAULT_BOOLEAN_RESPONSE =
            "{\"ok\":true,\"result\":true}";
    // JCLAW-365: sendMediaGroup returns a List<Message> — the result must be a JSON array.
    private static final String DEFAULT_MEDIA_GROUP_RESPONSE =
            "{\"ok\":true,\"result\":[{\"message_id\":1,\"chat\":{\"id\":1,\"type\":\"private\"},\"date\":1,\"text\":\"mock\"},"
            + "{\"message_id\":2,\"chat\":{\"id\":1,\"type\":\"private\"},\"date\":1,\"text\":\"mock\"}]}";

    private static String defaultResponseFor(String methodName) {
        // Compare case-insensitively — the SDK lowercases method names in
        // the URL path (sendmessage, etc.) even though the Bot API docs
        // and our test assertions use camelCase.
        String m = methodName.toLowerCase();
        if (m.equals("deletemessage")
                || m.equals("deletemessages")
                || m.equals("sendchataction")
                || m.equals("setwebhook")
                || m.equals("deletewebhook")
                || m.equals("setmycommands")
                // JCLAW-109: answerCallbackQuery returns True per the Bot API.
                // editMessageText can return True or the updated Message — the
                // SDK accepts either, but True is the safer default since the
                // test assertions only care about the request side.
                || m.equals("answercallbackquery")
                || m.equals("editmessagetext")
                // JCLAW-364: dormant reaction/pin primitives all return True.
                || m.equals("setmessagereaction")
                || m.equals("pinchatmessage")
                || m.equals("unpinchatmessage")) {
            return DEFAULT_BOOLEAN_RESPONSE;
        }
        // JCLAW-365: sendMediaGroup returns a List<Message> (JSON array), not a
        // single Message — the default Message/Boolean shapes fail to deserialize.
        if (m.equals("sendmediagroup")) {
            return DEFAULT_MEDIA_GROUP_RESPONSE;
        }
        // Message-returning methods: sendMessage, sendPhoto, sendDocument,
        // sendVoice, sendAudio, sendVideo (all deserialize a Message).
        return DEFAULT_MESSAGE_RESPONSE;
    }

    /**
     * Extract the Bot API method name from a path shaped like
     * {@code /bot<token>/<method>}. Returns the part after the last slash,
     * or the whole path if the shape doesn't match.
     */
    private static String methodNameFromPath(String path) {
        int lastSlash = path.lastIndexOf('/');
        return lastSlash >= 0 ? path.substring(lastSlash + 1) : path;
    }

    // ── Handler ─────────────────────────────────────────────────────────────

    private final class BotApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
            String body = new String(bodyBytes, StandardCharsets.UTF_8);
            String apiMethod = methodNameFromPath(path);

            var request = new RecordedRequest(apiMethod, path, body);
            requests.add(request);
            beforeAnswer.accept(request);

            var held = holds.get(apiMethod.toLowerCase());
            var release = held != null ? held.poll() : null;
            if (release != null) {
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }

            // JCLAW-359: a scripted sequence (if present and non-empty) wins over
            // the static override for this request; once drained, fall back to it.
            var seq = sequences.get(apiMethod.toLowerCase());
            var override = seq != null ? seq.poll() : null;
            if (override == null) override = overrides.get(apiMethod.toLowerCase());
            long delayMs = override != null ? override.delayMs() : globalDelayMs;
            if (delayMs > 0) {
                try {
                    // A slow Bot API: callers time sends against it (parallel flushes, upload order, timeouts).
                    SimulatedDelay.of(delayMs);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }

            int status = override != null ? override.statusCode() : 200;
            String responseBody = override != null ? override.body() : defaultResponseFor(apiMethod);
            byte[] responseBytes = responseBody.getBytes(StandardCharsets.UTF_8);

            // Before the response goes out: once it has, the client may send its next request and have it answered.
            answered.add(request);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, responseBytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(responseBytes);
            }
        }
    }
}
