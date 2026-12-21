import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ProviderConfig;
import llm.LlmTypes.Usage;
import llm.OpenRouterProvider;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.CircuitBreakers;

import java.util.List;
import java.util.UUID;

/**
 * JF-1297: the provider OpenRouter names at the top of a response, as having served the call, reaches the call's
 * usage, on the streamed call and the sync one alike.
 */
class OpenRouterServingProviderTest extends UnitTest {

    private static final List<ChatMessage> ASK = List.of(ChatMessage.user("What is 2 + 2?"));
    private static final String USAGE = """
            {"prompt_tokens":17,"completion_tokens":1,"total_tokens":18,"cost":0.0000027,\
            "cost_details":{"upstream_inference_prompt_cost":0.0000017,"upstream_inference_completions_cost":0.000001}}""";

    private MockWebServer server;
    /** This test's own provider name, so its breaker is its own. */
    private String name;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        name = "jf1297-" + UUID.randomUUID();
    }

    @AfterEach
    void tearDown() {
        server.close();
        CircuitBreakers.remove(LlmResilience.breakerName(name));
    }

    @Test
    void aStreamedCallsUsageCarriesTheProviderItsFrameNames() throws Exception {
        var usage = stream("\"provider\":\"DeepInfra\",");

        assertEquals("DeepInfra", usage.servingProvider());
        assertEquals(0.000001, usage.providerMetrics().values().get("cost_details.upstream_inference_completions_cost"),
                1e-15);
    }

    @Test
    void aStreamedFrameNamingNoProviderLeavesItNull() throws Exception {
        assertNull(stream("").servingProvider());
    }

    @Test
    void aProviderThatIsNotAStringIsNotTakenForAName() throws Exception {
        assertNull(stream("\"provider\":{\"name\":\"DeepInfra\"},").servingProvider());
    }

    @Test
    void aBlankProviderIsNotTakenForAName() throws Exception {
        assertNull(stream("\"provider\":\"  \",").servingProvider());
    }

    @Test
    void aUsageFrameWithNothingButTokenCountsStillCarriesTheProvider() throws Exception {
        var usage = stream("\"provider\":\"DeepInfra\",",
                "{\"prompt_tokens\":17,\"completion_tokens\":1,\"total_tokens\":18}");

        assertEquals("DeepInfra", usage.servingProvider());
        assertEquals(17, usage.promptTokens());
    }

    @Test
    void aSyncCallsUsageCarriesTheProviderItsResponseNames() {
        server.enqueue(new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""
                {"id":"c1","model":"x","provider":"Cohere","choices":[{"index":0,\
                "message":{"role":"assistant","content":"4"},"finish_reason":"stop"}],"usage":%s}""".formatted(USAGE))
                .build());

        var reply = provider().chat("vendor/model", ASK, null, null, null, null);

        assertEquals("Cohere", reply.usage().servingProvider());
        assertEquals(17, reply.usage().promptTokens());
    }

    /**
     * Stream one answer whose every frame carries {@code providerField}, with its usage on a frame of its own, as
     * OpenRouter sends it.
     */
    private Usage stream(String providerField, String usage) throws Exception {
        server.enqueue(new MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream").body("""
                data: {"id":"c1","object":"chat.completion.chunk","model":"x",%1$s"choices":[{"index":0,"delta":{"content":"4"},"finish_reason":null}]}

                data: {"id":"c1","object":"chat.completion.chunk","model":"x",%1$s"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                data: {"id":"c1","object":"chat.completion.chunk","model":"x",%1$s"choices":[],"usage":%2$s}

                data: [DONE]

                """.formatted(providerField, usage)).build());
        var accumulator = provider().chatStreamAccumulate("vendor/model", ASK, null, _ -> { }, _ -> { }, null, null,
                null);
        assertTrue(accumulator.awaitCompletion(10_000), "the stream should settle well inside 10s");
        assertNull(accumulator.error());
        assertEquals("4", accumulator.content());
        assertNotNull(accumulator.usage(), "the usage frame should reach the call");
        return accumulator.usage();
    }

    private Usage stream(String providerField) throws Exception {
        return stream(providerField, USAGE);
    }

    private OpenRouterProvider provider() {
        return new OpenRouterProvider(new ProviderConfig(name, server.url("/v1").toString(), "sk-test", List.of()));
    }
}
