import channels.SlackChannel;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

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
    private final Map<String, String> answers = new ConcurrentHashMap<>();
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
                var form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                for (var field : form.split("&")) {
                    if (field.startsWith("text=") || field.startsWith("markdown_text=")) {
                        texts.add(URLDecoder.decode(field.substring(field.indexOf('=') + 1), StandardCharsets.UTF_8));
                    }
                }
                beforeAnswer.accept(method);
                var body = answers.getOrDefault(method, "{\"ok\":true,\"ts\":\"1700.000300\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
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
        answers.put(method, json);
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
