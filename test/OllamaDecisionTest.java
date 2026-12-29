import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.routing.JevRouterClassifier;
import llm.routing.ReasoningEffort;
import llm.routing.RouterClassifier;
import llm.routing.RouterPolicy;
import llm.routing.RouterPolicy.Candidate;
import llm.routing.TaskClass;
import okhttp3.Call;
import okhttp3.EventListener;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.decision.DecisionSettings;
import services.decision.JevApi;
import services.decision.OllamaDecision;
import utils.CircuitBreaker;
import utils.HttpFactories;

import java.io.IOException;
import java.net.ConnectException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * JCLAW-1336: an Ollama System One model as the router's classifier. The JEV request goes to the
 * operator's server with no key, under the {@code decision:ollama} breaker, and every failure leaves
 * the keyword rules to answer.
 */
class OllamaDecisionTest extends UnitTest {

    private static final MediaType JSON = MediaType.get("application/json");
    private static final String BASE = "http://192.168.1.20:11434";
    private static final String PROMPT = "Run daily briefing skill";
    private static final List<String> CLASS_IDS = List.of("chat", "summarize", "agentic", "reasoning", "coding");
    private static final List<String> EFFORT_IDS = List.of("low", "medium", "high");

    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    /** Each call's latch, opened once the client gives that call up, as the call's timeout does. */
    private final Map<Call, CountDownLatch> callsGivenUp = new ConcurrentHashMap<>();
    private OkHttpClient client;

    @BeforeEach
    void reset() {
        DecisionBreakers.reset();
        requests.clear();
        bodies.clear();
    }

    @AfterEach
    void releaseBreaker() {
        DecisionBreakers.reset();
    }

    @FunctionalInterface
    private interface Answer {
        Response reply(Interceptor.Chain chain) throws IOException;
    }

    private <T> T withOllama(Answer answer, Supplier<T> body) {
        Interceptor ollama = chain -> {
            requests.add(chain.request());
            var requestBody = chain.request().body();
            if (requestBody != null) {
                var buffer = new Buffer();
                requestBody.writeTo(buffer);
                bodies.add(buffer.readUtf8());
            }
            return answer.reply(chain);
        };
        var gaveUp = new EventListener() {
            @Override
            public void canceled(Call call) {
                givenUp(call).countDown();
            }
        };
        client = new OkHttpClient.Builder().addInterceptor(ollama).eventListener(gaveUp).build();
        return HttpFactories.callWith(client, body);
    }

    private CountDownLatch givenUp(Call call) {
        return callsGivenUp.computeIfAbsent(call, _ -> new CountDownLatch(1));
    }

    private long requestsTo(String path) {
        return requests.stream().filter(r -> r.url().encodedPath().equals(path)).count();
    }

    /** Calls the last {@link #withOllama} client still holds: an enqueued load stays counted until it answers. */
    private int callsInFlight() {
        return client.dispatcher().queuedCallsCount() + client.dispatcher().runningCallsCount();
    }

    /** A server whose {@code /api/ps} lists {@code loaded}, which loads at once, and which sends the rest to {@code otherwise}. */
    private static Answer serverWith(List<String> loaded, Answer otherwise) {
        return chain -> {
            var path = chain.request().url().encodedPath();
            if (path.equals("/api/generate")) return reply(chain, 200, "{\"done\":true}");
            if (!path.equals("/api/ps")) return otherwise.reply(chain);
            var models = new JsonArray();
            for (var name : loaded) {
                var model = new JsonObject();
                model.addProperty("name", name);
                models.add(model);
            }
            var ps = new JsonObject();
            ps.add("models", models);
            return reply(chain, 200, ps.toString());
        };
    }

    /** Answers a load only once {@code release} opens, so a test can see it in flight. */
    private static Answer loadingUntil(CountDownLatch release, Answer otherwise) {
        return chain -> {
            if (!chain.request().url().encodedPath().equals("/api/generate")) return otherwise.reply(chain);
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return reply(chain, 200, "{\"model\":\"tev1:latest\",\"done\":true,\"done_reason\":\"load\"}");
        };
    }

    private static Response reply(Interceptor.Chain chain, int code, String json) {
        return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("canned").body(ResponseBody.create(json, JSON)).build();
    }

    private static JsonObject head(List<String> ids, String selected, double p) {
        var probabilities = new JsonObject();
        ids.forEach(id -> probabilities.addProperty(id, id.equals(selected) ? p : (1 - p) / (ids.size() - 1)));
        var answer = new JsonObject();
        answer.addProperty("type", "choice");
        answer.addProperty("choice", selected);
        answer.addProperty("confidence", p);
        answer.add("probabilities", probabilities);
        return answer;
    }

    /** The shape Ollama v0.35.0's SystemOneHandler answers with. */
    private static Answer answering(String taskClass, double p, String effort) {
        var answers = new JsonObject();
        answers.add("task_class", head(CLASS_IDS, taskClass, p));
        answers.add("effort", head(EFFORT_IDS, effort, 0.8));
        var result = new JsonObject();
        result.addProperty("model", "tev1");
        result.add("answers", answers);
        return chain -> reply(chain, 200, result.toString());
    }

    /** Answers {@code /api/tags} with {@code tags} and holds every other request as {@link #hang} does. */
    private Answer listingThenHanging(String tags) {
        return chain -> chain.request().url().encodedPath().equals("/api/tags") ? reply(chain, 200, tags)
                : hang().reply(chain);
    }

    private static Answer unreachable() {
        return _ -> {
            throw new ConnectException("Connection refused");
        };
    }

    /** Holds the call until the client gives it up, as a 1 s classifier timeout does, then answers. */
    private Answer hang() {
        return chain -> {
            try {
                if (!givenUp(chain.call()).await(30, TimeUnit.SECONDS)) {
                    throw new AssertionError("the client never gave the call up");
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return answering("chat", 0.95, "low").reply(chain);
        };
    }

    private static JevRouterClassifier.Verdict classify(String model) {
        return JevRouterClassifier.classifyWithOllama(PROMPT, BASE, model, 0.9, 8);
    }

    private static RouterPolicy ollamaPolicy() {
        return new RouterPolicy(Map.of(TaskClass.CHAT, List.of(new Candidate("p", "m"))), 0.75, 0.95,
                new Candidate(OllamaDecision.PROVIDER, "tev1"), 8, true, 0.90);
    }

    // --- the request -----------------------------------------------------------------------

    @Test
    void theRequestGoesToTheServersSystemOneRouteWithTheModelAndNoKey() {
        withOllama(answering("summarize", 0.95, "low"), () -> classify("tev1:0.8b"));

        assertEquals(1, requests.size());
        var request = requests.getFirst();
        assertEquals(BASE + "/v1/systemone", request.url().toString());
        assertNull(request.header("Authorization"), "Ollama takes no key");
        var body = JsonParser.parseString(bodies.getFirst()).getAsJsonObject();
        assertEquals("tev1:0.8b", body.get("model").getAsString());
        assertEquals(List.of("task_class", "effort"), List.copyOf(body.getAsJsonObject("questions").keySet()),
                "the questions JEV answers");
    }

    @Test
    void theRequestKeepsTheModelLoadedUntilOllamaRestartsByDefault() {
        ConfigService.delete(OllamaDecision.KEEP_ALIVE_KEY);
        withOllama(answering("chat", 0.95, "low"), () -> classify("tev1"));
        var keepAlive = JsonParser.parseString(bodies.getFirst()).getAsJsonObject().getAsJsonPrimitive("keep_alive");
        assertNotNull(keepAlive, bodies.getFirst());
        assertTrue(keepAlive.isNumber(), "a bare \"-1\" string is a duration with no unit to Ollama");
        assertEquals(-1, keepAlive.getAsInt());
    }

    @Test
    void theRequestCarriesTheConfiguredKeepAlive() {
        try {
            for (var configured : List.of("30m", "0", "-1", "1.5h", "garbage")) {
                bodies.clear();
                ConfigService.set(OllamaDecision.KEEP_ALIVE_KEY, configured);
                withOllama(answering("chat", 0.95, "low"), () -> classify("tev1"));
                var keepAlive = JsonParser.parseString(bodies.getFirst()).getAsJsonObject().getAsJsonPrimitive("keep_alive");
                switch (configured) {
                    case "0", "-1" -> assertEquals(Integer.parseInt(configured), keepAlive.getAsInt());
                    case "garbage" -> assertEquals(-1, keepAlive.getAsInt(), "a value written around the check");
                    default -> {
                        assertTrue(keepAlive.isString(), configured);
                        assertEquals(configured, keepAlive.getAsString());
                    }
                }
            }
        } finally {
            ConfigService.delete(OllamaDecision.KEEP_ALIVE_KEY);
        }
    }

    @Test
    void aTrailingSlashOnTheAddressIsNotDoubled() {
        withOllama(answering("chat", 0.95, "low"),
                () -> JevRouterClassifier.classifyWithOllama(PROMPT, BASE + "/", "tev1", 0.9, 8));
        assertEquals(BASE + "/v1/systemone", requests.getFirst().url().toString());
    }

    @Test
    void theRouterUsesTheModelsConfidentAnswer() {
        var c = withOllama(answering("reasoning", 0.97, "high"),
                () -> RouterClassifier.classify(PROMPT, null, 0, ollamaPolicy(), () -> null));
        assertEquals(1, requests.size());
        assertTrue(requests.getFirst().url().encodedPath().endsWith("/v1/systemone"));
        assertEquals("tev1", JsonParser.parseString(bodies.getFirst()).getAsJsonObject().get("model").getAsString());
        assertEquals(TaskClass.REASONING, c.taskClass());
        assertEquals(ReasoningEffort.HIGH, c.effort());
        assertEquals(List.of("classified by Ollama tev1 (reasoning 0.97)"), c.signals());
    }

    @Test
    void anUnsureAnswerIsLeftToTheRulesUnderTheSameMinimumConfidence() {
        var c = withOllama(answering("reasoning", 0.62, "high"),
                () -> RouterClassifier.classify(PROMPT, null, 0, ollamaPolicy(), () -> null));
        assertEquals(TaskClass.AGENTIC, c.taskClass(), "the rules' class");
        assertEquals(List.of("asks to run", "Ollama tev1 unsure (0.62 < 0.90)"), c.signals());
    }

    // --- failures --------------------------------------------------------------------------

    @Test
    void aNonDecisionModelsRefusalFallsBackAndIsNotCountedAgainstTheBreaker() {
        var refusal = "{\"error\":\"model \\\"llama3.2\\\" is not supported by System One\"}";
        var verdict = withOllama(chain -> reply(chain, 400, refusal), () -> classify("llama3.2"));
        assertEquals(1, requests.size());
        assertNull(verdict.classification());
        assertFalse(verdict.signal());
        assertEquals("the Ollama llama3.2 classifier failed (Ollama returned HTTP 400)", verdict.reason());
        assertEquals(0, OllamaDecision.breaker().stats().failures(), "a 4xx is this request's fault, not the server's");

        var c = withOllama(chain -> reply(chain, 400, refusal),
                () -> RouterClassifier.classify(PROMPT, null, 0, ollamaPolicy(), () -> null));
        assertEquals(TaskClass.AGENTIC, c.taskClass(), "the rules answer");
    }

    @Test
    void anUnreachableServerFallsBackAndCountsAgainstOllamasBreakerNotJevs() {
        var verdict = withOllama(unreachable(), () -> classify("tev1"));
        assertEquals(1, requests.size(), "never retried on a routed turn");
        assertNull(verdict.classification());
        assertEquals("the Ollama tev1 classifier failed (Ollama unreachable)", verdict.reason());
        assertEquals(1, OllamaDecision.breaker().stats().failures());
        assertEquals(0, JevApi.breaker().stats().failures(), "each provider has its own breaker");

        var c = withOllama(unreachable(), () -> RouterClassifier.classify(PROMPT, null, 0, ollamaPolicy(), () -> null));
        assertEquals(TaskClass.AGENTIC, c.taskClass());
        assertEquals(List.of("asks to run"), c.signals(), "a fault adds nothing to the route; it was logged");
    }

    @Test
    void aTimeoutSaysSoRatherThanUnreachable() throws Exception {
        var loaded = serverWith(List.of("tev1:latest"), hang());
        var verdict = withOllama(loaded,
                () -> JevRouterClassifier.classifyWithOllama(PROMPT, BASE, "tev1:latest", 0.9, 1));
        assertEquals(1, requestsTo("/v1/systemone"));
        assertNull(verdict.classification());
        assertEquals("the Ollama tev1:latest classifier failed (Ollama did not answer within 1 s)", verdict.reason());
        assertEquals(1, OllamaDecision.breaker().stats().failures(), "a loaded model that times out counts against the breaker");
        // The timeout started a load; let it finish so it cannot answer for a later test's pin.
        withOllama(loaded, () -> OllamaDecision.pin(BASE, "tev1:latest")).get(10, TimeUnit.SECONDS);
    }

    @Test
    void timeoutsWhileTheModelIsStillLoadingAreNotCountedAgainstTheBreaker() throws Exception {
        var notYet = serverWith(List.of("snowflake-arctic-embed:latest"), listingThenHanging(TAGS));
        IntStream.range(0, 3).forEach(_ -> {
            var verdict = withOllama(notYet, () -> JevRouterClassifier.classifyWithOllama(PROMPT, BASE, "tev1", 0.9, 1));
            assertTrue(verdict.reason().contains("did not answer within 1 s"), verdict.reason());
        });
        assertEquals(3, requestsTo("/api/ps"), "asked after each timeout");
        assertEquals(0, OllamaDecision.breaker().stats().failures(), "loading is not failing");
        assertEquals(CircuitBreaker.State.CLOSED, OllamaDecision.breaker().state(), "three cold timeouts keep the classifier on");
        withOllama(notYet, () -> OllamaDecision.pin(BASE, "tev1")).get(10, TimeUnit.SECONDS);
    }

    @Test
    void aBareModelNameMatchesItsLatestTagSoALoadedModelsTimeoutCounts() throws Exception {
        var loaded = serverWith(List.of("tev1:latest"), hang());
        withOllama(loaded, () -> JevRouterClassifier.classifyWithOllama(PROMPT, BASE, "tev1", 0.9, 1));
        assertEquals(1, OllamaDecision.breaker().stats().failures());
        withOllama(loaded, () -> OllamaDecision.pin(BASE, "tev1")).get(10, TimeUnit.SECONDS);
    }

    @Test
    void aCloudModelsTimeoutCountsAgainstTheBreakerAndLoadsNothingToWaitFor() {
        var cloud = serverWith(List.of("snowflake-arctic-embed:latest"), listingThenHanging(CLOUD_TAGS));
        var verdict = withOllama(cloud, () -> JevRouterClassifier.classifyWithOllama(PROMPT, BASE, "clef:cloud", 0.9, 1));
        assertEquals("the Ollama clef:cloud classifier failed (Ollama did not answer within 1 s)", verdict.reason());
        assertEquals(1, OllamaDecision.breaker().stats().failures(), "ollama.com timing out is not a model loading here");
        assertEquals(0, requestsTo("/api/generate"), "a cloud model is never loaded here, so nothing is sent to load it");
    }

    @Test
    void aCloudModelIsNeverPinnedAndALocalOneStillIs() throws Exception {
        ConfigService.delete(OllamaDecision.KEEP_ALIVE_KEY);
        var server = serverWith(List.of(), chain -> reply(chain, 200, CLOUD_TAGS));
        assertFalse(withOllama(server, () -> OllamaDecision.pin(BASE, "clef:cloud")).get(5, TimeUnit.SECONDS));
        assertFalse(withOllama(server, () -> OllamaDecision.pinAfresh(BASE, "clef:cloud")));
        assertEquals(0, requestsTo("/api/generate"));

        assertTrue(withOllama(server, () -> OllamaDecision.pin(BASE, "d1")).get(5, TimeUnit.SECONDS));
        var tagsFails = serverWith(List.of(), chain -> reply(chain, 500, "{}"));
        assertTrue(withOllama(tagsFails, () -> OllamaDecision.pin(BASE, "clef:cloud")).get(5, TimeUnit.SECONDS),
                "a model is pinned as before unless the server says it runs elsewhere");
        assertEquals(2, requestsTo("/api/generate"));
    }

    @Test
    void onlyAModelThatRunsOnTheServerIsStillLoading() {
        var server = serverWith(List.of("snowflake-arctic-embed:latest"), chain -> reply(chain, 200, CLOUD_TAGS));
        assertAll(
                () -> assertTrue(withOllama(server, () -> OllamaDecision.stillLoading(BASE, "d1"))),
                () -> assertTrue(withOllama(server, () -> OllamaDecision.stillLoading(BASE, "tev1")), "a blank remote host is none"),
                () -> assertFalse(withOllama(server, () -> OllamaDecision.stillLoading(BASE, "clef:cloud"))));
        var tagsFails = serverWith(List.of(), chain -> reply(chain, 500, "{}"));
        assertTrue(withOllama(tagsFails, () -> OllamaDecision.stillLoading(BASE, "clef:cloud")),
                "a model is treated as local unless the server says it runs elsewhere");
    }

    @Test
    void aTimeoutCountsWhenTheServerCannotSayWhatIsLoaded() throws Exception {
        Answer silent = chain -> switch (chain.request().url().encodedPath()) {
            case "/api/ps" -> reply(chain, 500, "{}");
            case "/api/generate" -> reply(chain, 200, "{\"done\":true}");
            default -> hang().reply(chain);
        };
        withOllama(silent, () -> JevRouterClassifier.classifyWithOllama(PROMPT, BASE, "tev1", 0.9, 1));
        assertEquals(1, OllamaDecision.breaker().stats().failures(), "unable to tell, so the timeout counts");
        withOllama(silent, () -> OllamaDecision.pin(BASE, "tev1")).get(10, TimeUnit.SECONDS);
    }

    // --- loading the model -------------------------------------------------------------------

    @Test
    void aTimedOutClassificationLoadsItsModelOnARequestOfItsOwn() throws Exception {
        ConfigService.delete(OllamaDecision.KEEP_ALIVE_KEY);
        var release = new CountDownLatch(1);
        try {
            var verdict = withOllama(loadingUntil(release, hang()),
                    () -> JevRouterClassifier.classifyWithOllama(PROMPT, BASE, "tev1:latest", 0.9, 1));
            assertTrue(verdict.reason().contains("did not answer within 1 s"), verdict.reason());
            assertEquals(1, callsInFlight(), "the load outlives the classifier's timeout");

            var again = HttpFactories.callWith(client, () -> OllamaDecision.pin(BASE, "tev1:latest"));
            assertFalse(again.isDone(), "a second pin joins the one in flight");
            assertEquals(1, callsInFlight(), "and sends nothing of its own");

            release.countDown();
            assertTrue(again.get(10, TimeUnit.SECONDS));
            assertEquals(1, requestsTo("/api/generate"));
            var load = bodies.stream().filter(b -> !b.contains("questions")).findFirst().orElseThrow();
            var body = JsonParser.parseString(load).getAsJsonObject();
            assertEquals("tev1:latest", body.get("model").getAsString());
            assertEquals(-1, body.get("keep_alive").getAsInt());
            assertEquals(List.of("keep_alive", "model"), body.keySet().stream().sorted().toList(), "no prompt: load only");
        } finally {
            release.countDown();
        }
    }

    @Test
    void aLoadGoesToTheServersNativeGenerateRouteWithNoKey() throws Exception {
        ConfigService.delete(OllamaDecision.KEEP_ALIVE_KEY);
        var loaded = withOllama(chain -> reply(chain, 200, "{\"done\":true}"), () -> OllamaDecision.pin(BASE + "/", "tev1"));
        assertTrue(loaded.get(10, TimeUnit.SECONDS));
        assertEquals(List.of("GET /api/tags", "POST /api/generate"),
                requests.stream().map(r -> r.method() + " " + r.url().encodedPath()).toList(), "where it runs is asked first");
        assertEquals(BASE + "/api/generate", requests.getLast().url().toString());
        assertTrue(requests.stream().allMatch(r -> r.header("Authorization") == null), "Ollama takes no key");
        assertEquals(0, OllamaDecision.breaker().stats().samples(), "a load is no decision, so the breaker never sees it");
    }

    @Test
    void aFailedLoadReportsFalse() throws Exception {
        assertFalse(withOllama(unreachable(), () -> OllamaDecision.pin(BASE, "tev1")).get(10, TimeUnit.SECONDS));
        assertFalse(withOllama(chain -> reply(chain, 500, "{}"), () -> OllamaDecision.pin(BASE, "tev1"))
                .get(10, TimeUnit.SECONDS));
    }

    @Test
    void nothingIsLoadedForAZeroKeepAliveOrARefusedAddress() throws Exception {
        try {
            for (var zero : List.of("0", "0m")) {
                ConfigService.set(OllamaDecision.KEEP_ALIVE_KEY, zero);
                var loaded = withOllama(chain -> reply(chain, 200, "{}"), () -> OllamaDecision.pin(BASE, "tev1"));
                assertFalse(loaded.get(1, TimeUnit.SECONDS), zero + " would unload it at once");
            }
        } finally {
            ConfigService.delete(OllamaDecision.KEEP_ALIVE_KEY);
        }
        var refused = withOllama(chain -> reply(chain, 200, "{}"), () -> OllamaDecision.pin("http://169.254.169.254", "tev1"));
        assertFalse(refused.get(1, TimeUnit.SECONDS));
        assertTrue(requests.isEmpty());
    }

    @Test
    void aRefusalOrAnUnreachableServerLoadsNothing() {
        var release = new CountDownLatch(1);
        try {
            var refusal = "{\"error\":\"model \\\"llama3.2\\\" is not supported by System One\"}";
            withOllama(loadingUntil(release, chain -> reply(chain, 400, refusal)), () -> classify("llama3.2"));
            assertEquals(0, callsInFlight(), "a 4xx is no load in progress, and must not load a chat model");

            withOllama(loadingUntil(release, unreachable()), () -> classify("tev1"));
            assertEquals(0, callsInFlight(), "a server that cannot be reached cannot load either");
            assertEquals(0, requestsTo("/api/generate"));
        } finally {
            release.countDown();
        }
    }

    @Test
    void onlyAnOllamaClassifierIsKeptLoaded() throws Exception {
        var loaded = withOllama(chain -> reply(chain, 200, "{\"done\":true}"),
                () -> RouterClassifier.keepOllamaModelLoaded(ollamaPolicy()));
        assertTrue(loaded.get(10, TimeUnit.SECONDS));
        assertEquals(OllamaDecision.baseUrl() + "/api/generate", requests.getLast().url().toString());
        assertEquals("tev1", JsonParser.parseString(bodies.getFirst()).getAsJsonObject().get("model").getAsString());

        requests.clear();
        var classes = Map.of(TaskClass.CHAT, List.of(new Candidate("p", "m")));
        for (var policy : List.of(new RouterPolicy(classes, 0.75, 0.95, new Candidate(RouterPolicy.JEV, "jev-latest"), 8, true, 0.90),
                new RouterPolicy(classes, 0.75, 0.95, null, 8, true, 0.90))) {
            var other = withOllama(chain -> reply(chain, 200, "{}"), () -> RouterClassifier.keepOllamaModelLoaded(policy));
            assertFalse(other.get(1, TimeUnit.SECONDS));
        }
        assertTrue(requests.isEmpty(), "JEV, or no classifier, has no model to load");
    }

    @Test
    void anOpenBreakerSendsNothingAndNamesTheModel() {
        IntStream.range(0, 3).forEach(_ -> withOllama(unreachable(), () -> classify("tev1")));
        assertEquals(CircuitBreaker.State.OPEN, OllamaDecision.breaker().state());
        assertEquals(CircuitBreaker.State.CLOSED, JevApi.breaker().state(), "JEV is untouched");

        var verdict = withOllama(answering("reasoning", 0.97, "high"), () -> classify("tev1"));
        assertEquals(3, requests.size(), "an open breaker sends nothing");
        assertTrue(verdict.signal());
        assertEquals("Ollama tev1 breaker open", verdict.reason());
    }

    @Test
    void aLinkLocalAddressIsRefusedBeforeAnythingIsSent() {
        var verdict = withOllama(answering("chat", 0.95, "low"),
                () -> JevRouterClassifier.classifyWithOllama(PROMPT, "http://169.254.169.254", "tev1", 0.9, 8));
        assertTrue(requests.isEmpty());
        assertNull(verdict.classification());
        assertTrue(verdict.reason().contains("refused"), verdict.reason());
    }

    // --- unloading the models the router no longer uses (JCLAW-1339) --------------------------

    private static final String INSTALLED = """
            {"models":[
              {"name":"tev1:latest","capabilities":["decision"]},
              {"name":"tev1:0.8b","capabilities":["decision"]},
              {"name":"nimble:latest","capabilities":["completion","decision"]},
              {"name":"snowflake-arctic-embed:latest","capabilities":["embedding"]},
              {"name":"llama3.2:latest","capabilities":["completion","tools"]}
            ]}""";

    /** A server with every model in {@link #INSTALLED} and {@code loaded} in memory. */
    private static Answer installedWith(List<String> loaded) {
        return serverWith(loaded, chain -> chain.request().url().encodedPath().equals("/api/tags")
                ? reply(chain, 200, INSTALLED) : reply(chain, 404, "{}"));
    }

    /** The models sent {@code keep_alive: 0}, in order. */
    private List<String> unloadsSent() {
        return bodies.stream().map(b -> JsonParser.parseString(b).getAsJsonObject())
                .filter(b -> b.has("keep_alive") && b.get("keep_alive").getAsString().equals("0"))
                .map(b -> b.get("model").getAsString()).toList();
    }

    private static RouterPolicy classifiedBy(Candidate classifier) {
        return new RouterPolicy(Map.of(TaskClass.CHAT, List.of(new Candidate("p", "m"))), 0.75, 0.95,
                classifier, 8, true, 0.90);
    }

    @Test
    void onlyTheDecisionModelTheRouterIsNotUsingIsUnloaded() {
        ConfigService.delete(OllamaDecision.KEEP_ALIVE_KEY);
        var loaded = List.of("nimble:latest", "tev1:latest", "snowflake-arctic-embed:latest", "llama3.2:latest");
        withOllama(installedWith(loaded), () -> {
            RouterClassifier.settleOllamaModels(ollamaPolicy(), BASE);
            return null;
        });
        assertEquals(List.of("nimble:latest"), unloadsSent());
        var unload = requests.stream().filter(r -> r.url().encodedPath().equals("/api/generate")).findFirst().orElseThrow();
        assertEquals(BASE + "/api/generate", unload.url().toString());
        var body = JsonParser.parseString(bodies.getFirst()).getAsJsonObject();
        assertEquals(List.of("keep_alive", "model"), body.keySet().stream().sorted().toList(), "what ollama stop sends");
        assertEquals(0, body.get("keep_alive").getAsInt());
        assertEquals("tev1", JsonParser.parseString(bodies.getLast()).getAsJsonObject().get("model").getAsString(),
                "the classifier is loaded, not unloaded");
        assertEquals(0, OllamaDecision.breaker().stats().samples(), "an unload is no decision");
    }

    @Test
    void withJevOrNoClassifierEveryLoadedDecisionModelIsUnloaded() {
        var loaded = List.of("nimble:latest", "tev1:latest", "snowflake-arctic-embed:latest");
        for (var policy : List.of(classifiedBy(new Candidate(RouterPolicy.JEV, "jev-latest")), classifiedBy(null))) {
            bodies.clear();
            requests.clear();
            withOllama(installedWith(loaded), () -> {
                RouterClassifier.settleOllamaModels(policy, BASE);
                return null;
            });
            assertEquals(List.of("nimble:latest", "tev1:latest"), unloadsSent());
            assertEquals(2, requestsTo("/api/generate"), "nothing for the embedding model, and nothing to load");
        }
    }

    @Test
    void theClassifiersOwnTagIsKeptAndItsOtherTagsAreNot() {
        var loaded = List.of("tev1:latest", "tev1:0.8b");
        withOllama(installedWith(loaded), () -> OllamaDecision.unloadUnused(BASE, "tev1"));
        assertEquals(List.of("tev1:0.8b"), unloadsSent(), "a bare name is :latest and nothing else");

        bodies.clear();
        withOllama(installedWith(loaded), () -> OllamaDecision.unloadUnused(BASE, "tev1:0.8b"));
        assertEquals(List.of("tev1:latest"), unloadsSent());

        bodies.clear();
        withOllama(installedWith(loaded), () -> OllamaDecision.unloadUnused(BASE, "tev1:latest"));
        assertEquals(List.of("tev1:0.8b"), unloadsSent());
    }

    @Test
    void aModelWithoutTheDecisionCapabilityIsNeverSentAnything() {
        var unloaded = withOllama(installedWith(List.of("snowflake-arctic-embed:latest", "llama3.2:latest")),
                () -> OllamaDecision.unloadUnused(BASE, null));
        assertEquals(List.of(), unloaded);
        assertEquals(0, requestsTo("/api/generate"));
    }

    @Test
    void anUnreadablePsOrTagsUnloadsNothing() {
        Answer psFails = chain -> switch (chain.request().url().encodedPath()) {
            case "/api/ps" -> reply(chain, 500, "{}");
            case "/api/tags" -> reply(chain, 200, INSTALLED);
            default -> reply(chain, 200, "{}");
        };
        Answer psGarbled = chain -> switch (chain.request().url().encodedPath()) {
            case "/api/ps" -> reply(chain, 200, "<html>router login</html>");
            case "/api/tags" -> reply(chain, 200, INSTALLED);
            default -> reply(chain, 200, "{}");
        };
        var loaded = List.of("nimble:latest");
        Answer tagsFails = serverWith(loaded, chain -> reply(chain, 500, "{}"));
        for (var server : List.of(psFails, psGarbled, tagsFails, unreachable())) {
            assertEquals(List.of(), withOllama(server, () -> OllamaDecision.unloadUnused(BASE, null)));
        }
        assertEquals(0, requestsTo("/api/generate"));
    }

    @Test
    void aRefusedAddressIsNeverDialed() {
        withOllama(installedWith(List.of("nimble:latest")), () -> OllamaDecision.unloadUnused("http://169.254.169.254", null));
        assertTrue(requests.isEmpty());
    }

    @Test
    void reselectingTheSameModelLeavesItLoaded() {
        ConfigService.delete(OllamaDecision.KEEP_ALIVE_KEY);
        // Settings deletes the model, then writes the pair: a settle with no classifier, then one with tev1.
        withOllama(installedWith(List.of("tev1:latest")), () -> {
            RouterClassifier.settleOllamaModels(classifiedBy(null), BASE);
            RouterClassifier.settleOllamaModels(ollamaPolicy(), BASE);
            return null;
        });
        var last = JsonParser.parseString(bodies.getLast()).getAsJsonObject();
        assertEquals("tev1", last.get("model").getAsString());
        assertEquals(-1, last.get("keep_alive").getAsInt(), "the last word on tev1 is a load");
    }

    @Test
    void aFreshPinWaitsForTheOneInFlightAndSendsItsOwn() throws InterruptedException {
        ConfigService.delete(OllamaDecision.KEEP_ALIVE_KEY);
        var release = new CountDownLatch(1);
        try {
            var server = loadingUntil(release, chain -> reply(chain, 404, "{}"));
            var first = withOllama(server, () -> OllamaDecision.pin(BASE, "nimble"));
            var pinning = Thread.currentThread();
            var releaserFailure = new AtomicReference<RuntimeException>();
            var releaser = Thread.ofVirtual().start(() -> {
                try {
                    AwaitFixture.await().untilAsserted(() -> assertTrue(waitingInPinAfresh(pinning),
                            "the fresh pin never waited on the one in flight"));
                } catch (RuntimeException e) {
                    releaserFailure.set(e);
                } finally {
                    release.countDown();
                }
            });
            assertTrue(withOllama(server, () -> OllamaDecision.pinAfresh(BASE, "nimble")));
            assertTrue(first.isDone(), "the fresh pin waited for the earlier one");
            assertEquals(2, requestsTo("/api/generate"), "and did not join it");
            releaser.join(10_000);
            assertNull(releaserFailure.get());
        } finally {
            release.countDown();
        }
    }

    private static boolean waitingInPinAfresh(Thread thread) {
        return thread.getState() == Thread.State.TIMED_WAITING && Arrays.stream(thread.getStackTrace())
                .anyMatch(f -> f.getClassName().equals(OllamaDecision.class.getName())
                        && f.getMethodName().equals("pinAfresh"));
    }

    // --- the server's decision models --------------------------------------------------------

    private static final String TAGS = """
            {"models":[
              {"name":"tev1:latest","capabilities":["decision"]},
              {"name":"llama3.2:latest","capabilities":["completion","tools"]},
              {"name":"nimble:latest","capabilities":["completion","decision"]},
              {"name":"old:latest"},
              {"name":"odd:latest","capabilities":"decision"}
            ]}""";

    @Test
    void statusListsOnlyModelsWithTheDecisionCapability() {
        var status = withOllama(chain -> reply(chain, 200, TAGS), () -> OllamaDecision.status(BASE + "/"));
        assertEquals(BASE + "/api/tags", requests.getFirst().url().toString());
        assertTrue(status.reachable());
        assertNull(status.error());
        assertEquals(List.of("tev1:latest", "nimble:latest"), names(status));
        assertEquals(BASE, status.baseUrl());
    }

    private static List<String> names(OllamaDecision.Status status) {
        return status.models().stream().map(OllamaDecision.DecisionModel::name).toList();
    }

    /**
     * What Ollama 0.40.11's {@code /api/tags} listed for a signed-in server holding a cloud decision model; an MLX
     * model's {@code parameter_size} there is blank, as d1's is here, and {@code /api/show} states it.
     */
    private static final String CLOUD_TAGS = """
            {"models":[
              {"name":"clef:cloud","remote_model":"clef:27b","remote_host":"https://ollama.com","size":286,
               "details":{"parameter_size":"27.4B"},"capabilities":["decision","vision"]},
              {"name":"d1:latest","size":3730544597,"details":{"parameter_size":""},"capabilities":["decision","vision"]},
              {"name":"glm-5.2:cloud","remote_model":"glm-5.2","remote_host":"https://ollama.com:443","capabilities":["completion"]},
              {"name":"tev1:latest","remote_host":"","size":4361568327,"details":{"parameter_size":"4.2B"},
               "capabilities":["decision"]}
            ]}""";

    /** Answers {@code /api/tags} with {@code tags}, and {@code /api/show} with the model's entry in {@code shows}, else 404. */
    private static Answer listingWithShows(String tags, Map<String, String> shows) {
        return chain -> {
            if (!chain.request().url().encodedPath().equals("/api/show")) return reply(chain, 200, tags);
            var buffer = new Buffer();
            chain.request().body().writeTo(buffer);
            var model = JsonParser.parseString(buffer.readUtf8()).getAsJsonObject().get("model").getAsString();
            var show = shows.get(model);
            return show == null ? reply(chain, 404, "{\"error\":\"model not found\"}") : reply(chain, 200, show);
        };
    }

    @Test
    void statusListsTheServersModelsThenItsCloudOnesWithWhatTheServerStatesOfEach() {
        var shows = Map.of(
                "d1:latest", "{\"parameters\":\"num_ctx                        16384\",\"details\":{\"parameter_size\":\"2.7B\"},"
                        + "\"model_info\":{\"lfm2.context_length\":32768}}",
                "clef:cloud", "{\"details\":{\"parameter_size\":\"27.4B\"},\"model_info\":{\"qwen35.context_length\":65536}}");
        var status = withOllama(listingWithShows(CLOUD_TAGS, shows), () -> OllamaDecision.status(BASE));
        assertEquals(new OllamaDecision.Status(BASE, true, null, List.of(
                new OllamaDecision.DecisionModel("d1:latest", 16384, "2.7B", 3730544597L),
                new OllamaDecision.DecisionModel("tev1:latest", null, "4.2B", 4361568327L),
                new OllamaDecision.DecisionModel("clef:cloud", 65536, null, null))), status,
                "tev1's show answered 404, so its parameters come from /api/tags and it has no context; a cloud model's "
                        + "size is only its stub's, so it gets neither");
        var asked = requests.stream().filter(r -> r.url().encodedPath().equals("/api/show")).toList();
        assertEquals(List.of("POST", "POST", "POST"), asked.stream().map(Request::method).toList());
        assertEquals(List.of("{\"model\":\"d1:latest\"}", "{\"model\":\"tev1:latest\"}", "{\"model\":\"clef:cloud\"}"),
                bodies.subList(0, 3));
    }

    @Test
    void aContextTheServerDoesNotStateAsAPositiveWholeNumberIsLeftOut() {
        var tags = """
                {"models":[
                  {"name":"a:latest","size":0,"details":{"parameter_size":" "},"capabilities":["decision"]},
                  {"name":"b:latest","size":"big","capabilities":["decision"]},
                  {"name":"c:latest","size":-5,"details":"9B","capabilities":["decision"]},
                  {"name":"d:latest","size":1,"capabilities":["decision"]}
                ]}""";
        var shows = Map.of(
                "a:latest", "{\"parameters\":\"temperature 0.1\",\"model_info\":{\"x.context_length\":\"big\"}}",
                "b:latest", "{\"parameters\":\"num_ctx 0\",\"model_info\":{\"x.context_length\":8192}}",
                "c:latest", "{\"model_info\":{\"x.context_length\":-1}}",
                "d:latest", "<html>not ollama</html>");
        var status = withOllama(listingWithShows(tags, shows), () -> OllamaDecision.status(BASE));
        assertEquals(List.of(
                new OllamaDecision.DecisionModel("a:latest", null, null, null),
                new OllamaDecision.DecisionModel("b:latest", 8192, null, null),
                new OllamaDecision.DecisionModel("c:latest", null, null, null),
                new OllamaDecision.DecisionModel("d:latest", null, null, 1L)), status.models(),
                "a num_ctx of 0 pins nothing, so b's own context is used; a size or parameter count that is not stated "
                        + "as a positive number or a non-blank string is left out");
    }

    @Test
    void statusOfAServerWithNoModelsIsReachableAndEmpty() {
        var status = withOllama(chain -> reply(chain, 200, "{\"models\":[]}"), () -> OllamaDecision.status(BASE));
        assertTrue(status.reachable());
        assertEquals(List.of(), status.models());
    }

    @Test
    void statusOfAnUnreachableServerNamesOnlyTheFailure() {
        var status = withOllama(unreachable(), () -> OllamaDecision.status(BASE));
        assertFalse(status.reachable());
        assertEquals("not reachable (ConnectException)", status.error());
        assertEquals(List.of(), status.models());
    }

    @Test
    void statusOfSomethingThatIsNotOllamaSaysSoWithoutEchoingIt() {
        var status = withOllama(chain -> reply(chain, 200, "<html>router login</html>"), () -> OllamaDecision.status(BASE));
        assertFalse(status.reachable());
        assertEquals("/api/tags did not answer with Ollama's model list", status.error());

        var denied = withOllama(chain -> reply(chain, 403, "{\"error\":\"secret detail\"}"), () -> OllamaDecision.status(BASE));
        assertEquals("HTTP 403 from /api/tags", denied.error());
    }

    @Test
    void statusRefusesALinkLocalAddressWithoutDialing() {
        var status = withOllama(chain -> reply(chain, 200, TAGS), () -> OllamaDecision.status("http://169.254.169.254"));
        assertTrue(requests.isEmpty());
        assertFalse(status.reachable());
        assertNotNull(status.error());
    }

    @Test
    void statusOfAnAddressTheWriteCheckPassesAndOkHttpCannotBuildIsNotReachable() {
        var address = "http://localhost:99999";
        assertNull(DecisionSettings.rejectionFor(OllamaDecision.BASE_URL_KEY, address), "the write check lets it through");
        var status = withOllama(chain -> reply(chain, 200, TAGS), () -> OllamaDecision.status(address));
        assertTrue(requests.isEmpty());
        assertEquals(new OllamaDecision.Status(address, false, "not a usable address", List.of()), status);
    }

    @Test
    void everyOtherCallOnAnAddressOkHttpCannotBuildAnswersAsIfUnreachable() {
        ConfigService.delete(OllamaDecision.KEEP_ALIVE_KEY);
        var address = "http://localhost:99999";
        Answer any = chain -> reply(chain, 200, INSTALLED);
        assertAll(
                () -> assertFalse(withOllama(any, () -> OllamaDecision.pin(address, "tev1")).get(1, TimeUnit.SECONDS)),
                () -> assertFalse(withOllama(any, () -> OllamaDecision.pin(address, "tev1")).get(1, TimeUnit.SECONDS),
                        "no pin is left in flight"),
                () -> assertNull(withOllama(any, () -> OllamaDecision.digest(address, "tev1"))),
                () -> assertEquals(List.of(), withOllama(any, () -> OllamaDecision.unloadUnused(address, null))),
                () -> assertFalse(withOllama(any, () -> OllamaDecision.stillLoading(address, "tev1"))));
        assertTrue(requests.isEmpty());
    }

    @Test
    void loopbackAndLanAddressesAreDialed() {
        for (var base : List.of("http://localhost:11434", "http://127.0.0.1:11434", "http://10.0.0.5:11434", BASE)) {
            var status = withOllama(chain -> reply(chain, 200, TAGS), () -> OllamaDecision.status(base));
            assertTrue(status.reachable(), () -> base + ": " + status.error());
        }
        assertEquals(4, requestsTo("/api/tags"));
    }

    // --- a model's digest (JCLAW-1368) --------------------------------------------------------

    private static final String DIGESTS = """
            {"models":[
              {"name":"tev1:latest","digest":"a80c4f17acd5"},
              {"name":"tev1:0.8b","digest":"0b0b0b0b0b0b"},
              {"name":"nimble:latest"}
            ]}""";

    @Test
    void theDigestIsTheTaggedEntrysAndAnUnlistedModelHasNone() {
        assertEquals("a80c4f17acd5", withOllama(chain -> reply(chain, 200, DIGESTS),
                () -> OllamaDecision.digest(BASE, "tev1")));
        assertEquals(BASE + "/api/tags", requests.getFirst().url().toString());
        assertEquals("a80c4f17acd5", withOllama(chain -> reply(chain, 200, DIGESTS),
                () -> OllamaDecision.digest(BASE + "/", "tev1:latest")));
        assertEquals("0b0b0b0b0b0b", withOllama(chain -> reply(chain, 200, DIGESTS),
                () -> OllamaDecision.digest(BASE, "tev1:0.8b")));
        assertNull(withOllama(chain -> reply(chain, 200, DIGESTS), () -> OllamaDecision.digest(BASE, "clef-flash")));
        assertNull(withOllama(chain -> reply(chain, 200, DIGESTS), () -> OllamaDecision.digest(BASE, "nimble")),
                "an entry without a digest gives none");
        assertNull(withOllama(unreachable(), () -> OllamaDecision.digest(BASE, "tev1")));
        assertNull(withOllama(chain -> reply(chain, 200, "<html/>"), () -> OllamaDecision.digest(BASE, "tev1")));
    }
}
