import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import services.LocalSidecarDaemon;
import utils.HttpFactories;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Plays the sidecar a dead JVM left on a port: it answers {@code /health} as one model, and {@code /shutdown} with a
 * status of the test's choosing. {@link #launchCommand} is the process a manager launches in its place.
 */
final class LeftoverSidecar implements AutoCloseable {

    /** Serves /health for one model, as each serve.py does, and has no other route. */
    private static final String STAND_IN = """
            import json, sys
            from http.server import BaseHTTPRequestHandler, HTTPServer

            class Handler(BaseHTTPRequestHandler):
                def do_GET(self):
                    body = json.dumps({"status": "ok", "model": sys.argv[2]}).encode()
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)

            HTTPServer(("127.0.0.1", int(sys.argv[1])), Handler).serve_forever()
            """;

    private final HttpServer server;
    private final AtomicInteger shutdowns = new AtomicInteger();
    private final AtomicReference<String> shutdownToken = new AtomicReference<>();
    private final AtomicInteger answersSinceShutdown = new AtomicInteger();
    private final AtomicBoolean answeredBesideReplacement = new AtomicBoolean();

    /** @param exitsAfter how many more health checks it answers once asked to shut down; null for ever */
    LeftoverSidecar(int port, String model, int shutdownStatus, @Nullable Integer exitsAfter) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.createContext("/health", exchange -> {
            var asked = shutdowns.get() > 0;
            if (asked && replacementLaunched(port)) answeredBesideReplacement.set(true);
            answer(exchange, 200, "{\"status\":\"ok\",\"model\":\"" + model + "\"}");
            if (asked && exitsAfter != null && answersSinceShutdown.incrementAndGet() == exitsAfter) stopSoon();
        });
        server.createContext("/shutdown", exchange -> {
            shutdowns.incrementAndGet();
            shutdownToken.set(exchange.getRequestHeaders().getFirst(LocalSidecarDaemon.AUTH_HEADER));
            answer(exchange, shutdownStatus, "{}");
            if (exitsAfter != null && exitsAfter == 0) stopSoon();
        });
        server.start();
    }

    /** On a thread of its own: stop waits for the exchange that calls this. */
    private void stopSoon() {
        Thread.ofVirtual().start(() -> server.stop(0));
    }

    private static boolean replacementLaunched(int port) {
        return ProcessHandle.current().children().anyMatch(child -> child.info().arguments()
                .filter(args -> List.of(args).contains(String.valueOf(port))).isPresent());
    }

    /** Whether it answered a health check, once asked to shut down, while a {@link #launchCommand} for its port ran. */
    boolean answeredBesideReplacement() {
        return answeredBesideReplacement.get();
    }

    /** How often it was asked to shut down. */
    int shutdowns() {
        return shutdowns.get();
    }

    /** The token the last request to shut down carried. */
    @Nullable String shutdownToken() {
        return shutdownToken.get();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    static int freePort() throws IOException {
        try (var free = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return free.getLocalPort();
        }
    }

    /** For {@link LocalSidecarDaemon#callWithLaunchCommandForTest}: a sidecar that serves {@code model} on {@code port}. */
    static List<String> launchCommand(int port, String model) {
        return List.of("python3", "-c", STAND_IN, String.valueOf(port), model);
    }

    /** The model whatever answers {@code port} names. */
    static String servedModel(int port) throws IOException {
        var request = new Request.Builder().url("http://127.0.0.1:" + port + "/health").build();
        try (var response = HttpFactories.general().newCall(request).execute()) {
            return JsonParser.parseString(response.body().string()).getAsJsonObject().get("model").getAsString();
        }
    }

    private static void answer(HttpExchange exchange, int status, String json) throws IOException {
        var body = json.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, body.length);
        try (var out = exchange.getResponseBody()) {
            out.write(body);
        }
    }
}
