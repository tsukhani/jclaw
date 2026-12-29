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

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * JF-746: a llama-server publishes the reasoning-effort levels its chat template accepts in
 * {@code GET /props}, and discovery from a {@code llama-cpp} provider records them as the model's
 * {@code thinkingLevels}, so JClaw offers only levels the server takes. The server is a
 * {@link MockWebServer} answering {@code /v1/models} and {@code /props} as llama-server does, and, for
 * router mode (JF-931), as build b11960 answered with two models installed.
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
            assertTrue((Boolean) model.get("supportsThinking"));
            assertTrue((Boolean) model.get("thinkingDetectedFromProvider"),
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
    void aServerListingSeveralModelsWithNoStatusIsNotAskedForProps() throws Exception {
        // No status on the entries, so nothing says which of them is loaded.
        var seen = new CopyOnWriteArrayList<Seen>();
        try (var server = llamaServer(TWO_MODELS, json(200, QWEN4_PROPS), seen)) {
            var models = discoveredModels("llama-cpp", v1BaseUrl(server));

            assertEquals(List.of(new Seen("/v1/models", "Bearer " + KEY)), seen);
            assertEquals(List.of("gemma-4-12b", "qwen4-35b-a3b"), models.stream().map(m -> m.get("id")).toList());
            assertTrue(models.stream().noneMatch(m -> m.containsKey("thinkingLevels")));
        }
    }

    /** A model a router lists: its {@code status.value}, and the levels its template takes. */
    record Routed(String id, String status, List<String> levels) {

        String entry() {
            return """
                    {"id":"%s","object":"model","owned_by":"llamacpp","status":{"value":"%s"}}""".formatted(id, status);
        }

        MockResponse props() {
            var quoted = levels.stream().map(l -> '"' + l + '"').collect(Collectors.joining(","));
            return json(200, """
                    {"model_alias":"%s","chat_template_caps":{"supports_reasoning_effort":%s,"reasoning_effort_levels":[%s]}}
                    """.formatted(id, !levels.isEmpty(), quoted));
        }

        boolean isRunning() {
            return List.of("loaded", "sleeping", "loading").contains(status);
        }
    }

    /** What a router was asked for and which models that made it load. */
    record RouterLog(List<String> props, List<String> loads) {
        RouterLog() {
            this(new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
        }
    }

    private static MockWebServer router(RouterLog log, Routed... models) throws Exception {
        var server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return switch (request.getUrl().encodedPath()) {
                    case "/v1/models" -> json(200, Arrays.stream(models).map(Routed::entry)
                            .collect(Collectors.joining(",", "{\"object\":\"list\",\"data\":[", "]}")));
                    case "/props" -> routerProps(log, request, models);
                    default -> json(404, "{\"error\":{\"code\":404,\"message\":\"File Not Found\"}}");
                };
            }
        });
        server.start();
        return server;
    }

    /** A router describes itself on a plain {@code /props}, and loads the named model unless {@code autoload=false}. */
    private static MockResponse routerProps(RouterLog log, RecordedRequest request, Routed... models) {
        var name = request.getUrl().queryParameter("model");
        log.props().add(Objects.toString(name));
        if (name == null) return json(200, "{\"role\":\"router\",\"models_autoload\":true,\"model_alias\":\"llama-server\"}");
        var model = Arrays.stream(models).filter(m -> m.id().equals(name)).findFirst();
        if (model.isEmpty()) return json(400, "{\"error\":{\"code\":400,\"message\":\"model '%s' not found\"}}".formatted(name));
        if (!model.orElseThrow().isRunning()) {
            if ("false".equals(request.getUrl().queryParameter("autoload"))) {
                return json(400, "{\"error\":{\"code\":400,\"message\":\"model is not loaded\"}}");
            }
            log.loads().add(name);
        }
        return model.orElseThrow().props();
    }

    /** Each discovered model's {@code thinkingLevels}, {@code "none"} for a model stored without any. */
    private static Map<Object, Object> levelsById(List<Map<String, Object>> models) {
        return models.stream()
                .collect(Collectors.toUnmodifiableMap(m -> m.get("id"), m -> m.getOrDefault("thinkingLevels", "none")));
    }

    @Test
    void eachLoadedModelOfARouterGetsTheLevelsItsOwnPropsReports() throws Exception {
        var log = new RouterLog();
        try (var server = router(log, new Routed("qwen4-35b-a3b", "loaded", List.of("low", "high", "xhigh")),
                new Routed("gpt-oss-120b", "loaded", List.of("low", "medium", "high")),
                new Routed("smollm2", "loaded", List.of()))) {
            var before = withoutProps(server);
            var models = discoveredModels("llama-cpp", v1BaseUrl(server));

            assertEquals(Map.of("qwen4-35b-a3b", List.of("low", "high", "xhigh"),
                    "gpt-oss-120b", List.of("low", "medium", "high"), "smollm2", "none"), levelsById(models));
            for (var model : models) {
                if ("smollm2".equals(model.get("id"))) {
                    assertTrue(before.contains(model), "a model whose /props names no levels is stored as before: " + model);
                } else {
                    assertTrue((Boolean) model.get("supportsThinking"));
                    assertTrue((Boolean) model.get("thinkingDetectedFromProvider"));
                }
            }
            assertEquals(List.of(), log.loads());
        }
    }

    @Test
    void aModelTheRouterHasNotLoadedIsNeitherAskedNorLoaded() throws Exception {
        for (var status : List.of("unloaded", "loading", "downloading", "downloaded", "incomplete", "a-later-status")) {
            var log = new RouterLog();
            try (var server = router(log, new Routed("qwen4-35b-a3b", status, List.of("low", "high")),
                    new Routed("gpt-oss-120b", "loaded", List.of("low", "medium", "high")))) {
                var models = discoveredModels("llama-cpp", v1BaseUrl(server));

                assertEquals(Map.of("qwen4-35b-a3b", "none", "gpt-oss-120b", List.of("low", "medium", "high")),
                        levelsById(models), status);
                assertEquals(new RouterLog(List.of("gpt-oss-120b"), List.of()), log, status);
            }
        }
    }

    @Test
    void aSleepingModelIsAskedSinceItAnswersPropsWithoutWaking() throws Exception {
        var log = new RouterLog();
        try (var server = router(log, new Routed("qwen4-35b-a3b", "sleeping", List.of("low", "high")),
                new Routed("smollm2", "unloaded", List.of()))) {
            assertEquals(Map.of("qwen4-35b-a3b", List.of("low", "high"), "smollm2", "none"),
                    levelsById(discoveredModels("llama-cpp", v1BaseUrl(server))));
            assertEquals(new RouterLog(List.of("qwen4-35b-a3b"), List.of()), log);
        }
    }

    @Test
    void aModelTheRouterListsTwiceIsAskedOnceAndBothEntriesGetItsLevels() throws Exception {
        var log = new RouterLog();
        var qwen = new Routed("qwen4-35b-a3b", "loaded", List.of("low", "high"));
        try (var server = router(log, qwen, qwen)) {
            var models = discoveredModels("llama-cpp", v1BaseUrl(server));

            assertEquals(List.of("qwen4-35b-a3b", "qwen4-35b-a3b"), models.stream().map(m -> m.get("id")).toList());
            assertEquals(List.of(List.of("low", "high"), List.of("low", "high")),
                    models.stream().map(m -> m.get("thinkingLevels")).toList());
            assertEquals(new RouterLog(List.of("qwen4-35b-a3b"), List.of()), log);
        }
    }

    @Test
    void aRouterListingOneModelIsAskedForThatModelByName() throws Exception {
        var log = new RouterLog();
        try (var server = router(log, new Routed("qwen4-35b-a3b", "loaded", List.of("low", "high")))) {
            assertEquals(Map.of("qwen4-35b-a3b", List.of("low", "high")),
                    levelsById(discoveredModels("llama-cpp", v1BaseUrl(server))));
            assertEquals(new RouterLog(List.of("qwen4-35b-a3b"), List.of()), log);
        }
    }

    @Test
    void aRoutersOneModelIsNotLoadedToReadItsLevels() throws Exception {
        var log = new RouterLog();
        try (var server = router(log, new Routed("qwen4-35b-a3b", "unloaded", List.of("low", "high")))) {
            assertEquals(withoutProps(server), discoveredModels("llama-cpp", v1BaseUrl(server)));
            assertEquals(new RouterLog(List.of(), List.of()), log);
        }
    }

    @Test
    void theChatModelBesideAnEmbeddingModelIsAskedByNameAndTheEmbeddingModelIsNot() throws Exception {
        var log = new RouterLog();
        try (var server = router(log, new Routed("nomic-embed-text", "loaded", List.of("max")),
                new Routed("qwen4-35b-a3b", "loaded", List.of("low", "high")))) {
            assertEquals(Map.of("qwen4-35b-a3b", List.of("low", "high")),
                    levelsById(discoveredModels("llama-cpp", v1BaseUrl(server))));
            assertEquals(new RouterLog(List.of("qwen4-35b-a3b"), List.of()), log);
        }
    }

    @Test
    void aServerThatListsAnEmbeddingModelAndGivesNoStatusIsNotAskedForProps() throws Exception {
        var seen = new CopyOnWriteArrayList<Seen>();
        var chatAndEmbedding = """
                {"object":"list","data":[{"id":"nomic-embed-text","object":"model"},{"id":"qwen4-35b-a3b","object":"model"}]}
                """;
        try (var server = llamaServer(chatAndEmbedding, json(200, QWEN4_PROPS), seen)) {
            assertEquals(Map.of("qwen4-35b-a3b", "none"), levelsById(discoveredModels("llama-cpp", v1BaseUrl(server))));
            assertEquals(List.of(new Seen("/v1/models", "Bearer " + KEY)), seen);
        }
    }

    @Test
    void aStatusOfAnUnknownShapeIsNotTakenForLoaded() throws Exception {
        for (var status : List.of("\"loaded\"", "null", "{}", "{\"value\":true}", "[\"loaded\"]")) {
            var seen = new CopyOnWriteArrayList<Seen>();
            var models = "{\"data\":[{\"id\":\"qwen4-35b-a3b\",\"status\":%s}]}".formatted(status);
            try (var server = llamaServer(models, json(200, QWEN4_PROPS), seen)) {
                assertEquals(Map.of("qwen4-35b-a3b", "none"),
                        levelsById(discoveredModels("llama-cpp", v1BaseUrl(server))), status);
                assertEquals(List.of(new Seen("/v1/models", "Bearer " + KEY)), seen, status);
            }
        }
    }

    @Test
    void aModelEvictedOrUnreachableStoresNoLevelsAndLeavesTheOthersTheirs() throws Exception {
        var catalog = """
                {"data":[{"id":"evicted","status":{"value":"loaded"}},{"id":"dropped","status":{"value":"loaded"}},
                         {"id":"qwen4-35b-a3b","status":{"value":"loaded"}}]}
                """;
        try (var server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    var name = request.getUrl().queryParameter("model");
                    if (name == null) return json(200, catalog);
                    return switch (name) {
                        // Unloaded since the list was read, so a request that does not forbid it would load it again.
                        case "evicted" -> "false".equals(request.getUrl().queryParameter("autoload"))
                                ? json(400, "{\"error\":{\"code\":400,\"message\":\"model is not loaded\"}}")
                                : json(200, QWEN4_PROPS);
                        case "dropped" -> new MockResponse.Builder().onResponseStart(new SocketEffect.CloseSocket()).build();
                        default -> json(200, QWEN4_PROPS);
                    };
                }
            });
            server.start();

            assertEquals(Map.of("evicted", "none", "dropped", "none", "qwen4-35b-a3b", List.of("low", "high", "xhigh")),
                    levelsById(discoveredModels("llama-cpp", v1BaseUrl(server))));
        }
    }

    @Test
    void aModelIdReachesTheRouterWhole() throws Exception {
        var id = "ggml-org/gemma-4+12b&it GGUF:Q4_K_M#1";
        var log = new RouterLog();
        try (var server = router(log, new Routed(id, "loaded", List.of("low", "high")))) {
            assertEquals(Map.of(id, List.of("low", "high")), levelsById(discoveredModels("llama-cpp", v1BaseUrl(server))));
            assertEquals(List.of(id), log.props());
        }
    }

    @Test
    void aRouterIsAskedForItsModelsAtOnceSoOneSlowModelDoesNotDelayTheRest() throws Exception {
        var bothAsked = new CountDownLatch(2);
        var catalog = "{\"data\":[{\"id\":\"a\",\"status\":{\"value\":\"loaded\"}},{\"id\":\"b\",\"status\":{\"value\":\"loaded\"}}]}";
        try (var server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if (request.getUrl().queryParameter("model") == null) return json(200, catalog);
                    bothAsked.countDown();
                    return bothAsked.await(5, TimeUnit.SECONDS) ? json(200, QWEN4_PROPS) : json(500, "{}");
                }
            });
            server.start();

            var levels = List.of("low", "high", "xhigh");
            assertEquals(Map.of("a", levels, "b", levels), levelsById(discoveredModels("llama-cpp", v1BaseUrl(server))));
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
