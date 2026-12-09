import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import mockwebserver3.SocketEffect;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ModelDiscoveryService;
import services.discovery.DiscoveryResult;
import services.discovery.DiscoveryStrategy;
import services.discovery.LlamaCppDiscoveryStrategy;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * JF-746: a llama-server publishes the reasoning-effort levels its chat template accepts in
 * {@code GET /props}, and discovery from a {@code llama-cpp} provider records them as the model's
 * {@code thinkingLevels}, so JClaw offers only levels the server takes. The server is a
 * {@link MockWebServer} answering {@code /v1/models} and {@code /props} as llama-server does.
 */
class LlamaCppDiscoveryTest extends UnitTest {

    private static final String KEY = "sk-llama";
    private static final String ONE_MODEL = """
            {"object":"list","data":[{"id":"qwen4-35b-a3b","object":"model","owned_by":"llamacpp"}]}
            """;
    private static final String TWO_MODELS = """
            {"object":"list","data":[{"id":"qwen4-35b-a3b","object":"model"},{"id":"gemma-4-12b","object":"model"}]}
            """;
    private static final String QWEN4_PROPS = """
            {"model_alias":"qwen4-35b-a3b","chat_template_caps":{
              "supports_reasoning_effort":true,
              "reasoning_effort_levels":["low","high","xhigh"],
              "reasoning_effort_rejected":["minimal","medium","max"]}}
            """;

    /** One request the server saw: its path and the Authorization header it carried. */
    record Seen(String path, String authorization) {}

    /** A llama-server answering {@code /v1/models} with {@code models} and {@code /props} with {@code props}. */
    private static MockWebServer llamaServer(String models, MockResponse props, List<Seen> seen) throws Exception {
        var server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                var path = request.getUrl().encodedPath();
                seen.add(new Seen(path, request.getHeaders().get("Authorization")));
                return switch (path) {
                    case "/v1/models" -> json(200, models);
                    case "/props" -> props;
                    default -> json(404, "{\"error\":{\"code\":404,\"message\":\"File Not Found\"}}");
                };
            }
        });
        server.start();
        return server;
    }

    private static MockResponse json(int code, String body) {
        return new MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build();
    }

    private static String v1BaseUrl(MockWebServer server) {
        return server.url("/v1").toString();
    }

    private static List<Map<String, Object>> discoveredModels(String provider, String baseUrl) {
        var result = ModelDiscoveryService.discover(provider, baseUrl, KEY);
        assertInstanceOf(DiscoveryResult.Ok.class, result, "discovery should succeed: " + result);
        return ((DiscoveryResult.Ok) result).models();
    }

    /** What discovery records for the same catalog through the plain OpenAI-compatible path, i.e. before JF-746. */
    private static List<Map<String, Object>> withoutProps(MockWebServer server) {
        return discoveredModels("vllm", v1BaseUrl(server));
    }

    @Test
    void theLevelsPropsReportsBecomeTheModelsThinkingLevels() throws Exception {
        var seen = new CopyOnWriteArrayList<Seen>();
        try (var server = llamaServer(ONE_MODEL, json(200, QWEN4_PROPS), seen)) {
            var models = discoveredModels("llama-cpp", v1BaseUrl(server));

            assertEquals(1, models.size());
            var model = models.getFirst();
            assertEquals("qwen4-35b-a3b", model.get("id"));
            assertEquals(List.of("low", "high", "xhigh"), model.get("thinkingLevels"));
            assertEquals(true, model.get("supportsThinking"));
            assertEquals(true, model.get("thinkingDetectedFromProvider"),
                    "the server said so, so adding the model saves thinking on");
        }
    }

    @Test
    void propsIsReadAtTheServerRootWithTheProvidersKey() throws Exception {
        var seen = new CopyOnWriteArrayList<Seen>();
        try (var server = llamaServer(ONE_MODEL, json(200, QWEN4_PROPS), seen)) {
            discoveredModels("llama-cpp", v1BaseUrl(server) + "/");

            assertEquals(List.of(new Seen("/v1/models", "Bearer " + KEY), new Seen("/props", "Bearer " + KEY)), seen);
        }
    }

    @Test
    void aProviderNamedForLlamaCppResolvesToTheLlamaCppProtocol() {
        assertInstanceOf(LlamaCppDiscoveryStrategy.class, DiscoveryStrategy.forProvider("llama-cpp"));
        assertInstanceOf(LlamaCppDiscoveryStrategy.class, DiscoveryStrategy.forProvider("Llama-CPP-gpu"));
    }

    @Test
    void anUnreachablePropsLeavesTheModelAsTheCatalogAloneDescribesIt() throws Exception {
        var seen = new CopyOnWriteArrayList<Seen>();
        var dropped = new MockResponse.Builder().onResponseStart(new SocketEffect.CloseSocket()).build();
        try (var server = llamaServer(ONE_MODEL, dropped, seen)) {
            var models = discoveredModels("llama-cpp", v1BaseUrl(server));

            assertEquals(withoutProps(server), models);
            assertFalse(models.getFirst().containsKey("thinkingLevels"));
        }
    }

    @Test
    void aPropsAnsweringAnErrorStatusLeavesTheModelAsBefore() throws Exception {
        var seen = new CopyOnWriteArrayList<Seen>();
        try (var server = llamaServer(ONE_MODEL, json(401, "{\"error\":{\"code\":401,\"message\":\"Invalid API Key\"}}"), seen)) {
            assertEquals(withoutProps(server), discoveredModels("llama-cpp", v1BaseUrl(server)));
        }
    }

    @Test
    void aPropsThatIsNotJsonLeavesTheModelAsBefore() throws Exception {
        var seen = new CopyOnWriteArrayList<Seen>();
        try (var server = llamaServer(ONE_MODEL, json(200, "<html>not json"), seen)) {
            assertEquals(withoutProps(server), discoveredModels("llama-cpp", v1BaseUrl(server)));
        }
    }

    @Test
    void aPropsWithoutReasoningLevelsLeavesTheModelAsBefore() throws Exception {
        for (var props : List.of(
                "{\"model_alias\":\"qwen4-35b-a3b\"}",
                "{\"chat_template_caps\":{\"supports_reasoning_effort\":true}}",
                "{\"chat_template_caps\":{\"supports_reasoning_effort\":true,\"reasoning_effort_levels\":[]}}",
                "{\"chat_template_caps\":{\"supports_reasoning_effort\":true,\"reasoning_effort_levels\":[\"\",\" \",3,null,{}]}}",
                "{\"chat_template_caps\":{\"supports_reasoning_effort\":true,\"reasoning_effort_levels\":\"low,high\"}}",
                "{\"chat_template_caps\":\"none\"}")) {
            var seen = new CopyOnWriteArrayList<Seen>();
            try (var server = llamaServer(ONE_MODEL, json(200, props), seen)) {
                assertEquals(withoutProps(server), discoveredModels("llama-cpp", v1BaseUrl(server)), props);
            }
        }
    }

    @Test
    void levelsATemplateDoesNotSayItSupportsAreIgnored() throws Exception {
        for (var supports : List.of("false", "\"true\"")) {
            var props = """
                    {"chat_template_caps":{"supports_reasoning_effort":%s,"reasoning_effort_levels":["low","high"]}}
                    """.formatted(supports);
            var seen = new CopyOnWriteArrayList<Seen>();
            try (var server = llamaServer(ONE_MODEL, json(200, props), seen)) {
                assertEquals(withoutProps(server), discoveredModels("llama-cpp", v1BaseUrl(server)), supports);
            }
        }
    }

    @Test
    void onlyTheStringLevelsOfAMixedListAreKept() throws Exception {
        var props = """
                {"chat_template_caps":{"supports_reasoning_effort":true,"reasoning_effort_levels":[" low ","",7,"max"]}}
                """;
        var seen = new CopyOnWriteArrayList<Seen>();
        try (var server = llamaServer(ONE_MODEL, json(200, props), seen)) {
            assertEquals(List.of("low", "max"), discoveredModels("llama-cpp", v1BaseUrl(server)).getFirst().get("thinkingLevels"));
        }
    }

    @Test
    void aServerListingSeveralModelsIsNotAskedForProps() throws Exception {
        // One /props describes one loaded model; a router serving several would answer for none of them in particular.
        var seen = new CopyOnWriteArrayList<Seen>();
        try (var server = llamaServer(TWO_MODELS, json(200, QWEN4_PROPS), seen)) {
            var models = discoveredModels("llama-cpp", v1BaseUrl(server));

            assertEquals(List.of(new Seen("/v1/models", "Bearer " + KEY)), seen);
            assertEquals(List.of("gemma-4-12b", "qwen4-35b-a3b"), models.stream().map(m -> m.get("id")).toList());
            assertTrue(models.stream().noneMatch(m -> m.containsKey("thinkingLevels")));
        }
    }

    @Test
    void aCatalogTheServerRefusesIsTheSameErrorAsBeforeAndPropsIsNotAsked() throws Exception {
        var seen = new CopyOnWriteArrayList<Seen>();
        try (var server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    seen.add(new Seen(request.getUrl().encodedPath(), request.getHeaders().get("Authorization")));
                    return json(401, "{\"error\":{\"code\":401,\"message\":\"Invalid API Key\"}}");
                }
            });
            server.start();

            var result = ModelDiscoveryService.discover("llama-cpp", v1BaseUrl(server), KEY);

            assertEquals(new DiscoveryResult.Error(502, "Provider returned HTTP 401"), result);
            assertEquals(List.of(new Seen("/v1/models", "Bearer " + KEY)), seen);
        }
    }
}
