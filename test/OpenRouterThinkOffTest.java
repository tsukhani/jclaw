import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmProvider.LlmException;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ChatResponse;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ProviderConfig;
import llm.OpenRouterProvider;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.CircuitBreakers;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * JF-1172: a chat turn to OpenRouter with Think off asks for {@code reasoning: {enabled: false}}, and a model that
 * refuses that ("Reasoning is mandatory") is asked once more at {@code effort: minimal}, then at {@code minimal} from
 * the start, on the sync and the streamed call alike.
 */
class OpenRouterThinkOffTest extends UnitTest {

    private static final String MANDATORY = """
            {"error":{"message":"Reasoning is mandatory for this endpoint and cannot be disabled.","code":400}}""";
    private static final JsonElement OFF = JsonParser.parseString("{\"enabled\":false}");
    private static final JsonElement MINIMAL = JsonParser.parseString("{\"effort\":\"minimal\"}");
    private static final List<ChatMessage> ASK = List.of(ChatMessage.user("What is 2 + 2?"));

    private MockWebServer server;
    /** This test's own provider name, so its breaker is its own. */
    private String name;
    /** This test's own model id: which models refused {@code enabled: false} is remembered for the run. */
    private String model;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        name = "jf1172-" + UUID.randomUUID();
        model = "vendor/model-" + UUID.randomUUID();
    }

    @AfterEach
    void tearDown() {
        server.close();
        CircuitBreakers.remove(LlmResilience.breakerName(name));
    }

    @Test
    void aThinkOffTurnAsksOpenRouterToTurnReasoningOff() throws Exception {
        server.enqueue(completion("4"));

        var reply = provider().chat(model, ASK, null, null, null, null);

        assertEquals("4", text(reply));
        var sent = sent();
        assertEquals(OFF, sent.get("reasoning"));
        assertFalse(sent.has("reasoning_effort"), sent.toString());
    }

    @Test
    void aModelThatCannotStopReasoningIsAskedOnceMoreAtMinimalAndAtMinimalFromTheStartOnItsNextTurn()
            throws Exception {
        server.enqueue(refusal(MANDATORY));
        server.enqueue(completion("4"));
        server.enqueue(completion("5"));
        var provider = provider();

        var first = provider.chat(model, ASK, null, null, null, null);
        var second = provider.chat(model, ASK, null, null, null, null);

        assertEquals(List.of("4", "5"), List.of(text(first), text(second)));
        assertEquals(List.of(OFF, MINIMAL, MINIMAL), reasoningSent(3));
    }

    @Test
    void anyOtherRefusalOfAThinkOffTurnIsNotAskedAgain() throws Exception {
        var body = "{\"error\":{\"message\":\"max_tokens must be at least 1\",\"code\":400}}";
        server.enqueue(refusal(body));

        var e = assertThrows(LlmException.ClientError.class,
                () -> provider().chat(model, ASK, null, null, null, null));

        assertEquals("HTTP 400 from " + name + ": " + body, e.getMessage());
        assertEquals(List.of(OFF), reasoningSent(1));
    }

    @Test
    void aStreamedThinkOffTurnToAModelThatCannotStopReasoningIsAskedOnceMoreAtMinimal() throws Exception {
        server.enqueue(refusal(MANDATORY));
        server.enqueue(new MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream")
                .body(sse("4")).build());

        var accumulator = provider().chatStreamAccumulate(model, ASK, null, _ -> { }, _ -> { }, null, null, null);

        assertTrue(accumulator.awaitCompletion(10_000), "the stream should settle well inside 10s");
        assertNull(accumulator.error());
        assertEquals("4", accumulator.content());
        assertEquals(List.of(OFF, MINIMAL), reasoningSent(2));
    }

    @Test
    void aStreamedRefusalOtherThanMandatoryReasoningEndsTheTurnInItsError() throws Exception {
        var body = "{\"error\":{\"message\":\"max_tokens must be at least 1\",\"code\":400}}";
        server.enqueue(refusal(body));

        var accumulator = provider().chatStreamAccumulate(model, ASK, null, _ -> { }, _ -> { }, null, null, null);

        assertTrue(accumulator.awaitCompletion(10_000), "the stream should settle well inside 10s");
        var error = assertInstanceOf(LlmException.ClientError.class, accumulator.error());
        assertEquals("HTTP 400: " + body, error.getMessage());
        assertEquals(List.of(OFF), reasoningSent(1));
    }

    @Test
    void aModelListedAsAlwaysThinkingStillGetsItsLowestLevelWithThinkOff() throws Exception {
        server.enqueue(completion("4"));
        var listed = new ModelInfo(model, model, 100_000, 4096, true, false, false, false, true,
                -1, -1, -1, -1, List.of("low", "medium", "high"), true);

        provider(listed).chat(model, ASK, null, null, null, null);

        var sent = sent();
        assertEquals(JsonParser.parseString("{\"effort\":\"low\"}"), sent.get("reasoning"));
        assertEquals("low", sent.get("reasoning_effort").getAsString());
    }

    @Test
    void aThinkOnTurnSendsItsEffort() throws Exception {
        server.enqueue(completion("4"));

        provider().chat(model, ASK, null, null, "high", null);

        var sent = sent();
        assertEquals(JsonParser.parseString("{\"effort\":\"high\"}"), sent.get("reasoning"));
        assertEquals("high", sent.get("reasoning_effort").getAsString());
    }

    private OpenRouterProvider provider(ModelInfo... listed) {
        return new OpenRouterProvider(new ProviderConfig(name, server.url("/v1").toString(), "sk-test",
                List.of(listed)));
    }

    private JsonObject sent() throws InterruptedException {
        return JsonParser.parseString(server.takeRequest().getBody().utf8()).getAsJsonObject();
    }

    /** The {@code reasoning} object of each of the {@code count} requests the server took, in order. */
    private List<JsonElement> reasoningSent(int count) throws InterruptedException {
        assertEquals(count, server.getRequestCount());
        var out = new ArrayList<JsonElement>();
        for (var i = 0; i < count; i++) out.add(sent().get("reasoning"));
        return out;
    }

    private static String text(ChatResponse reply) {
        return (String) reply.choices().getFirst().message().content();
    }

    private static MockResponse refusal(String body) {
        return new MockResponse.Builder().code(400).addHeader("Content-Type", "application/json").body(body).build();
    }

    private static MockResponse completion(String content) {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""
                {"id":"c1","model":"x","choices":[{"index":0,"message":{"role":"assistant","content":"%s"},\
                "finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}"""
                .formatted(content)).build();
    }

    private static String sse(String content) {
        return """
                data: {"id":"c1","object":"chat.completion.chunk","model":"x","choices":[{"index":0,"delta":{"content":"%s"},"finish_reason":"stop"}]}

                data: [DONE]

                """.formatted(content);
    }
}
