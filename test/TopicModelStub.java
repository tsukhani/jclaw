import agents.ContextWindowManager;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import services.ConfigService;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Two providers of the test's own on a loopback server, for the outline's summary model (JF-691): {@link #own}, an
 * agent's model, and {@link #compaction}, its Compaction model. Each records the requests it got and answers with the
 * next of the answers queued for it, else with {@link #DEFAULT_ANSWER}; a status set for it answers with that error
 * instead. {@link #hold} keeps every answer back until {@link #release}.
 */
public final class TopicModelStub implements AutoCloseable {

    public static final String DEFAULT_ANSWER = "{\"continues\": false, \"heading\": \"A topic\"}";

    public final String own;
    public final String compaction;
    private final HttpServer server;
    private final Map<String, List<JsonObject>> requests = new ConcurrentHashMap<>();
    private final Map<String, Deque<String>> answers = new ConcurrentHashMap<>();
    private final Map<String, Integer> statuses = new ConcurrentHashMap<>();
    private volatile CountDownLatch gate = new CountDownLatch(0);

    public TopicModelStub() throws IOException {
        var id = UUID.randomUUID().toString().substring(0, 8);
        own = "jf691-own-" + id;
        compaction = "jf691-cmp-" + id;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        for (var provider : List.of(own, compaction)) {
            requests.put(provider, new CopyOnWriteArrayList<>());
            answers.put(provider, new ArrayDeque<>());
            server.createContext("/" + provider + "/chat/completions", exchange -> {
                var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                requests.get(provider).add(JsonParser.parseString(body).getAsJsonObject());
                try {
                    if (!gate.await(30, TimeUnit.SECONDS)) throw new IOException("the stub's gate never opened");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                int status = statuses.getOrDefault(provider, 200);
                if (status != 200) {
                    var error = "{\"error\":{\"message\":\"model not available\"}}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(status, error.length);
                    exchange.getResponseBody().write(error);
                    exchange.close();
                    return;
                }
                String answer;
                synchronized (answers) {
                    answer = answers.get(provider).isEmpty() ? DEFAULT_ANSWER : answers.get(provider).pollFirst();
                }
                var content = new JsonObject();
                content.addProperty("content", answer);
                LlmReplyFixture.send(exchange, """
                        {"choices":[{"index":0,"message":{"role":"assistant","content":%s},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":412,"completion_tokens":17}}""".formatted(content.get("content")));
            });
        }
        server.start();
        var port = server.getAddress().getPort();
        for (var provider : List.of(own, compaction)) {
            ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + port + "/" + provider);
            ConfigService.set("provider." + provider + ".apiKey", "sk-test");
            ConfigService.set("provider." + provider + ".models", ("[{\"id\":\"%s-model\",\"name\":\"%s\","
                    + "\"contextWindow\":200000,\"maxTokens\":4096}]").formatted(provider, provider));
            ConfigService.set(ContextWindowManager.SAFETY_MULTIPLIER_PREFIX + provider, "1.0");
        }
        for (var i = 0; i < 50 && (ProviderRegistry.get(own) == null || ProviderRegistry.get(compaction) == null); i++) {
            ProviderRegistry.refresh();
        }
        if (ProviderRegistry.get(own) == null || ProviderRegistry.get(compaction) == null) {
            throw new IllegalStateException("the stub's providers did not register");
        }
    }

    public String model(String provider) {
        return provider + "-model";
    }

    public void answer(String provider, String... next) {
        synchronized (answers) {
            answers.get(provider).addAll(List.of(next));
        }
    }

    public void fail(String provider, int status) {
        statuses.put(provider, status);
    }

    public void recover(String provider) {
        statuses.remove(provider);
    }

    public void hold() {
        gate = new CountDownLatch(1);
    }

    public void release() {
        gate.countDown();
    }

    public List<JsonObject> requests(String provider) {
        return List.copyOf(requests.get(provider));
    }

    /** The text of each request's message at {@code index}, in the order they came. */
    public List<String> contents(String provider, int index) {
        return requests(provider).stream()
                .map(r -> r.getAsJsonArray("messages").get(index).getAsJsonObject().get("content").getAsString())
                .toList();
    }

    @Override
    public void close() {
        release();
        server.stop(0);
        for (var provider : List.of(own, compaction)) {
            for (var key : List.of("baseUrl", "apiKey", "models")) ConfigService.delete("provider." + provider + "." + key);
            ConfigService.delete(ContextWindowManager.SAFETY_MULTIPLIER_PREFIX + provider);
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        }
        ProviderRegistry.refresh();
    }
}
