import llm.LlmProvider.LlmException;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ProviderConfig;
import llm.OpenAiProvider;
import llm.StreamAccumulator;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.CircuitBreakers;
import utils.LlmErrorTemplates.Remedy;
import utils.Strings;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * JF-75: an error an OpenAI-compatible server reports inside a 200 SSE stream ({@code data: {"error": …}}) ends
 * the stream through onError, built as the non-200 path builds one, instead of completing as a reply.
 */
class StreamErrorFrameTest extends UnitTest {

    private static final String KEY = "jf75-provider-key";

    private final List<String> providerNames = new ArrayList<>();
    private final List<String> tokens = new CopyOnWriteArrayList<>();

    @AfterEach
    void forgetBreakers() {
        for (var name : providerNames) CircuitBreakers.remove(LlmResilience.breakerName(name));
    }

    @Test
    void anErrorFrameAfterContentFailsTheStreamInsteadOfCompletingIt() throws Exception {
        var acc = streamed(frame(contentChunk("Hel")) + frame("{\"error\":{\"message\":\"overloaded\"}}"));

        assertEquals(List.of("Hel"), tokens, "the text before the error still reached the caller");
        var e = assertInstanceOf(LlmException.ServerError.class, acc.error());
        assertEquals("Stream error: {\"error\":{\"message\":\"overloaded\"}}", e.getMessage());
        assertEquals("", acc.content(), "a failed round is not a completed reply");
        assertNull(acc.finishReason());
    }

    @Test
    void llamaCppsSharedMemoryRunningOutMidStreamIsAServerError() throws Exception {
        var poolExhausted = "{\"error\":{\"code\":500,\"message\":\"Context size has been exceeded.\",\"type\":\"server_error\"}}";
        var acc = streamed(frame(poolExhausted));

        assertEquals("", acc.content());
        var e = assertInstanceOf(LlmException.ServerError.class, acc.error(),
                "the shared KV pool ran out, not the request's window: a 5xx the turn retries unchanged");
        assertEquals(Remedy.UNCLASSIFIED, e.failure().remedy());
        assertEquals("Stream error: " + poolExhausted, e.getMessage());
    }

    @Test
    void anInBandErrorCarriesTheRemedyItsBodyNames() throws Exception {
        var badKey = assertInstanceOf(LlmException.ClientError.class,
                errorFrom("{\"error\":{\"code\":401,\"message\":\"invalid api key\"}}"));
        assertEquals(Remedy.INVALID_KEY, badKey.failure().remedy());

        var quota = assertInstanceOf(LlmException.RateLimited.class,
                errorFrom("{\"error\":{\"code\":429,\"type\":\"insufficient_quota\",\"message\":\"out of credit\"}}"));
        assertEquals(Remedy.QUOTA_EXHAUSTED, quota.failure().remedy());

        var busy = assertInstanceOf(LlmException.RateLimited.class,
                errorFrom("{\"error\":{\"code\":429,\"message\":\"slow down\"}}"));
        assertEquals(Remedy.RATE_LIMITED, busy.failure().remedy());

        var inFlight = assertInstanceOf(LlmException.RateLimited.class, errorFrom(OpenRouterRefusals.IN_FLIGHT));
        assertEquals(Remedy.IN_FLIGHT_BUDGET, inFlight.failure().remedy());
        var outOfCredit = assertInstanceOf(LlmException.ClientError.class, errorFrom(OpenRouterRefusals.OUT_OF_CREDIT));
        assertEquals(Remedy.QUOTA_EXHAUSTED, outOfCredit.failure().remedy());
    }

    @Test
    void theErrorsOwnCodeSaysWhoseFaultItIs() throws Exception {
        var client = assertInstanceOf(LlmException.ClientError.class, errorWithCode(400));
        assertEquals(400, client.status());
        assertEquals(499, assertInstanceOf(LlmException.ClientError.class, errorWithCode(499)).status());
        assertInstanceOf(LlmException.RateLimited.class, errorWithCode(429));
        assertInstanceOf(LlmException.ServerError.class, errorWithCode(503));
        assertInstanceOf(LlmException.ServerError.class, errorWithCode(599));
        assertEquals(LlmException.ServerError.class, errorWithCode(399).getClass(), "a code below 400 is not an HTTP error");
        assertEquals(LlmException.ServerError.class, errorWithCode(600).getClass(), "nor is one above 599");
    }

    @Test
    void anErrorEchoingTheKeyIsRedactedAndAnOversizedOneIsCapped() throws Exception {
        var error = "{\"error\":{\"message\":\"rejected " + KEY + " " + "x".repeat(600) + "\"}}";
        var acc = streamed(frame(error));

        var scrubbed = error.replace(KEY, "<redacted>");
        assertEquals("Stream error: " + scrubbed.substring(0, Strings.ERROR_SNIPPET_MAX_CHARS) + "…",
                acc.error().getMessage());
    }

    @Test
    void aFrameThatIsNotJsonIsStillSkippedAndTheStreamCompletes() throws Exception {
        var acc = streamed("data: not json, \"error\"\n\n" + frame(contentChunk("Hi")) + "data: [DONE]\n\n");

        assertNull(acc.error());
        assertEquals("Hi", acc.content());
    }

    @Test
    void aNullErrorMemberIsNotAnError() throws Exception {
        var chunk = "{\"id\":\"c1\",\"model\":\"m\",\"error\":null,"
                + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hi\"}}]}";
        var acc = streamed(frame(chunk) + "data: [DONE]\n\n");

        assertNull(acc.error());
        assertEquals("Hi", acc.content());
    }

    private Exception errorWithCode(int code) throws Exception {
        return errorFrom("{\"error\":{\"code\":" + code + ",\"message\":\"refused\"}}");
    }

    private Exception errorFrom(String errorJson) throws Exception {
        var acc = streamed(frame(errorJson));
        assertEquals("", acc.content());
        return acc.error();
    }

    private static String contentChunk(String text) {
        return "{\"id\":\"c1\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\""
                + text + "\"}}]}";
    }

    private static String frame(String json) {
        return "data: " + json + "\n\n";
    }

    /** One streamed call to a provider of its own, so no test shares a breaker with another. */
    private StreamAccumulator streamed(String sse) throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "text/event-stream")
                    .body(sse)
                    .build());
            var name = "jf75-" + UUID.randomUUID().toString().substring(0, 8);
            providerNames.add(name);
            var provider = new OpenAiProvider(new ProviderConfig(name, server.url("/v1").toString(), KEY, List.of()));
            tokens.clear();
            var acc = provider.chatStreamAccumulate("m", List.of(ChatMessage.user("hi")), null,
                    tokens::add, _ -> { }, null, null, "web");
            assertTrue(acc.awaitCompletion(10_000), "the stream settled");
            return acc;
        }
    }
}
