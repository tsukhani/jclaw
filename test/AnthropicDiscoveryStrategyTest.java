import com.sun.net.httpserver.HttpServer;
import llm.AnthropicProvider;
import llm.ProviderType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.EventLogger;
import services.discovery.DiscoveryResult;
import services.discovery.DiscoveryStrategy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * The Anthropic Models API as discovery reads it (JF-1464): every page of the catalog, each model's window, output
 * limit and capabilities as the API states them, and no prices, which it does not publish.
 */
class AnthropicDiscoveryStrategyTest extends UnitTest {

    private static final String KEY = "jf1464-test-key";

    private HttpServer server;
    private final List<String> queries = new CopyOnWriteArrayList<>();
    private final List<String> versions = new CopyOnWriteArrayList<>();
    private volatile int status = 200;

    private static final String PAGE_ONE = """
            {"data":[
              {"type":"model","id":"claude-opus-test","display_name":"Claude Opus Test","max_input_tokens":1000000,
               "max_tokens":128000,
               "capabilities":{"image_input":{"supported":true},
                 "thinking":{"supported":true,"types":{"adaptive":{"supported":true},"disabled":{"supported":false},
                             "enabled":{"supported":false}}},
                 "effort":{"supported":true,"low":{"supported":true},"medium":{"supported":true},
                           "high":{"supported":true},"xhigh":{"supported":true},"max":{"supported":true}}}},
              {"type":"model","id":"claude-haiku-test","display_name":"Claude Haiku Test","max_input_tokens":200000,
               "max_tokens":64000,
               "capabilities":{"image_input":{"supported":true},
                 "thinking":{"supported":true,"types":{"adaptive":{"supported":false},"disabled":{"supported":true},
                             "enabled":{"supported":true}}},
                 "effort":{"supported":false,"low":{"supported":false},"medium":{"supported":false},
                           "high":{"supported":false},"max":{"supported":false}}}}],
             "first_id":"claude-opus-test","has_more":true,"last_id":"claude-haiku-test"}""";
    private static final String PAGE_TWO = """
            {"data":[{"type":"model","id":"plain-host-model","display_name":"Plain","max_input_tokens":32000,
                      "max_tokens":4096,"capabilities":null}],
             "first_id":"plain-host-model","has_more":false,"last_id":"plain-host-model"}""";

    @BeforeEach
    void startEndpoint() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1/models", exchange -> {
            var query = exchange.getRequestURI().getQuery();
            queries.add(query);
            versions.add(exchange.getRequestHeaders().getFirst("anthropic-version"));
            var page = query.contains("after_id") ? PAGE_TWO : PAGE_ONE;
            var body = (status == 200 ? page : "{\"error\":\"" + KEY + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            try (var os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
    }

    @AfterEach
    void stopEndpoint() {
        server.stop(0);
    }

    private DiscoveryResult discover() {
        return discover("jf1464-" + UUID.randomUUID().toString().substring(0, 8));
    }

    private DiscoveryResult discover(String name) {
        return DiscoveryStrategy.forProvider(name, ProviderType.ANTHROPIC_COMPATIBLE)
                .discover(name, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", KEY);
    }

    @Test
    void everyPageIsReadAndEachModelKeepsWhatTheApiSaysOfIt() {
        var result = discover();

        assertEquals(List.of("limit=1000", "limit=1000&after_id=claude-haiku-test"), queries);
        assertEquals(List.of(AnthropicProvider.API_VERSION, AnthropicProvider.API_VERSION), versions);
        var models = ((DiscoveryResult.Ok) result).models().stream()
                .collect(Collectors.toUnmodifiableMap(m -> (String) m.get("id"), m -> m));
        assertEquals(3, models.size());

        var opus = models.get("claude-opus-test");
        assertEquals(List.of("Claude Opus Test", 1_000_000, 128_000, true, true, true, -1.0),
                List.of(opus.get("name"), opus.get("contextWindow"), opus.get("maxTokens"), opus.get("supportsThinking"),
                        opus.get("alwaysThinks"), opus.get("supportsVision"), opus.get("promptPrice")));
        assertEquals(List.of("low", "medium", "high", "xhigh", "max"), opus.get("thinkingLevels"));

        // It can stop thinking, and it names no effort levels: it takes a thinking budget instead.
        var haiku = models.get("claude-haiku-test");
        assertEquals(List.of(true, false, true), List.of(haiku.get("supportsThinking"), haiku.get("alwaysThinks"),
                haiku.get("supportsVision")));
        assertFalse(haiku.containsKey("thinkingLevels"));

        // A host that states no capabilities leaves them unknown rather than claiming them absent.
        var plain = models.get("plain-host-model");
        assertEquals(List.of(32_000, 4_096, false, false, false, false),
                List.of(plain.get("contextWindow"), plain.get("maxTokens"), plain.get("supportsThinking"),
                        plain.get("thinkingDetectedFromProvider"), plain.get("supportsVision"),
                        plain.get("visionDetectedFromProvider")));
    }

    @Test
    void aRefusedPageAnswersItsStatusAndLogsItsBodyWithoutTheKey() {
        status = 401;
        var name = "jf1464-" + UUID.randomUUID().toString().substring(0, 8);
        var result = new DiscoveryResult[1];
        var events = EventLogger.captureForTest(() -> result[0] = discover(name));

        assertEquals(new DiscoveryResult.Error(502, "Provider returned HTTP 401"), result[0]);
        assertEquals(List.of("[discover/" + name + "] upstream returned HTTP 401: {\"error\":\"<redacted>\"}"),
                events.stream().filter(e -> "WARN".equals(e.level())).map(EventLogger.Captured::message).toList());
    }
}
