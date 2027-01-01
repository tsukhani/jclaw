import channels.SlackChannel;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Slack's Web API on 127.0.0.1, where {@link SlackChannel#installForTest} points every call made with a token it
 * {@link #install}s: it answers each call {@code ok}, or with what {@link #answering} set for its method, and records
 * the method and the {@code text} or {@code markdown_text} it carried. {@code close} puts each token back and stops
 * the server.
 */
public final class SlackWebApiStandIn implements AutoCloseable {

    private final HttpServer server;
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final List<String> tokens = new CopyOnWriteArrayList<>();
    private final List<String> methods = new CopyOnWriteArrayList<>();
    private final List<String> texts = new CopyOnWriteArrayList<>();
    private final Map<String, Function<Map<String, String>, String>> answers = new ConcurrentHashMap<>();
    private final Map<String, Integer> waits = new ConcurrentHashMap<>();
    private volatile Consumer<String> beforeAnswer = _ -> { };

    public SlackWebApiStandIn() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(threads);
        server.createContext("/", exchange -> {
            try {
                var path = exchange.getRequestURI().getPath();
                var method = path.substring(path.lastIndexOf('/') + 1);
                methods.add(method);
                var form = new HashMap<String, String>();
                for (var field : new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&")) {
                    int eq = field.indexOf('=');
                    if (eq < 0) continue;
                    var value = URLDecoder.decode(field.substring(eq + 1), StandardCharsets.UTF_8);
                    form.put(field.substring(0, eq), value);
                    if (field.startsWith("text=") || field.startsWith("markdown_text=")) texts.add(value);
                }
                beforeAnswer.accept(method);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                var seconds = waits.remove(method);
                if (seconds != null) exchange.getResponseHeaders().set("Retry-After", seconds.toString());
                var body = (seconds != null ? "{\"ok\":false,\"error\":\"ratelimited\"}"
                        : answers.getOrDefault(method, _ -> "{\"ok\":true,\"ts\":\"1700.000300\"}").apply(form))
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(seconds != null ? 429 : 200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    /** Sends every Web API call made with {@code token} here until {@link #close}, and returns the token. */
    public String install(String token) {
        SlackChannel.installForTest(token, "http://127.0.0.1:" + server.getAddress().getPort() + "/api/");
        tokens.add(token);
        return token;
    }

    /** Answers each call of {@code method}, as {@code files.getUploadURLExternal}, with {@code json}; returns this. */
    public SlackWebApiStandIn answering(String method, String json) {
        return answering(method, _ -> json);
    }

    /** Answers each call of {@code method} with the JSON {@code answer} makes of its form fields; returns this. */
    public SlackWebApiStandIn answering(String method, Function<Map<String, String>, String> answer) {
        answers.put(method, answer);
        return this;
    }

    /** Refuses the next call of {@code method} as Slack does one over its rate, asking for {@code seconds}; returns this. */
    public SlackWebApiStandIn rateLimitingNext(String method, int seconds) {
        waits.put(method, seconds);
        return this;
    }

    /** Runs {@code hook} with each call's method, once the call is recorded and before it is answered; returns this. */
    public SlackWebApiStandIn beforeAnswer(Consumer<String> hook) {
        beforeAnswer = hook;
        return this;
    }

    /** The Web API methods called, as {@code chat.postMessage}, in the order they arrived. */
    public List<String> methods() {
        return List.copyOf(methods);
    }

    public List<String> texts() {
        return List.copyOf(texts);
    }

    @Override
    public void close() throws Exception {
        try {
            for (var token : tokens) SlackChannel.clearForTest(token);
        } finally {
            server.stop(0);
            threads.shutdownNow();
        }
    }
}
