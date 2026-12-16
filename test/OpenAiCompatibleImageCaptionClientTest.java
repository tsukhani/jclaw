import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ProviderConfig;
import llm.OpenRouterProvider;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import okhttp3.OkHttpClient;
import okio.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConfigService;
import services.EventLogger;
import services.caption.CaptionException;
import services.caption.OpenAiCompatibleImageCaptionClient;
import services.caption.OpenRouterImageCaptionClient;
import utils.CircuitBreakers;

import java.util.List;
import java.util.UUID;

/**
 * JCLAW-212 coverage for the cloud image-caption clients. A compatible provider and OpenRouter share the
 * OpenAI-compat base (same /chat/completions multimodal shape, different provider config
 * namespace), so this exercises the HTTP core ({@code captionDataUrl}) against a mocked transport —
 * happy path (parse {@code choices[0].message.content}) and one failure (HTTP error → exception).
 */
class OpenAiCompatibleImageCaptionClientTest extends UnitTest {

    private MockWebServer server;
    private OkHttpClient testClient;

    @BeforeEach
    void setUp() throws Exception {
        Fixtures.deleteDatabase();
        server = new MockWebServer();
        server.start();
        // Plain default client — sidesteps the shared LLM dispatcher pool.
        testClient = new OkHttpClient.Builder().build();
        ConfigService.set("provider." + COMPAT + ".baseUrl", server.url("/").toString());
        ConfigService.set("provider." + COMPAT + ".apiKey", "test-key");
        ConfigService.set("provider.openrouter.baseUrl", server.url("/").toString());
        ConfigService.set("provider.openrouter.apiKey", "test-key");
        // A model of this test's own: OpenRouter's client remembers, per model, one that cannot stop reasoning.
        model = "vendor/caption-" + UUID.randomUUID();
        ConfigService.set("caption.model", model);
    }

    @AfterEach
    void tearDown() {
        server.close();
        ConfigService.delete("caption.model");
    }

    private String model;

    @Test
    void parsesCaptionFromChatCompletionsResponse() {
        var body = "{\"choices\":[{\"message\":{\"role\":\"assistant\","
                + "\"content\":\"a dog standing next to a red bicycle\"}}]}";
        server.enqueue(new MockResponse.Builder()
                .code(200).addHeader("Content-Type", "application/json").body(jsonBuf(body)).build());

        var caption = new OpenAiCompatibleImageCaptionClient(COMPAT, null, testClient)
                .captionDataUrl("data:image/png;base64,iVBORw0KGgo=");
        assertEquals("a dog standing next to a red bicycle", caption);
    }

    @Test
    void throwsCaptionExceptionOnHttpError() {
        server.enqueue(new MockResponse.Builder().code(500).body(jsonBuf("upstream boom")).build());

        var client = new OpenAiCompatibleImageCaptionClient(COMPAT, null, testClient);
        var ex = assertThrows(CaptionException.class,
                () -> client.captionDataUrl("data:image/png;base64,AAAA"),
                "an HTTP error must surface as a CaptionException");
        assertTrue(ex.getMessage().contains("HTTP 500"), ex.getMessage());
    }

    @Test
    void noModelConfiguredFailsFastWithoutHttpCall() {
        // ollama-local passes a null default; a blank caption.model means "no model" → CaptionException
        // BEFORE any request, so a misconfigured local backend is a clean no-op, not a doomed POST.
        ConfigService.delete("caption.model");
        var client = new OpenAiCompatibleImageCaptionClient(COMPAT, null, testClient);
        var ex = assertThrows(CaptionException.class,
                () -> client.captionDataUrl("data:image/png;base64,AAAA"),
                "a blank model with no default must fail fast");
        assertTrue(ex.getMessage().contains("no model"), ex.getMessage());
        assertEquals(0, server.getRequestCount(), "no HTTP call should be made when there's no model");
    }

    @Test
    void aModelThatReasonsByDefaultStillCaptionsThroughOpenRouter() {
        // As deepseek-v4.1-flash answered on 2026-12-16: reasoning spends the whole reply unless it is turned off.
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                var reasoning = body(request).getAsJsonObject("reasoning");
                var off = reasoning != null && reasoning.has("enabled") && !reasoning.get("enabled").getAsBoolean();
                return off ? reply("{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\","
                                + "\"content\":\"A green lobster waves beside the word JClaw.\"}}")
                        : reply(REASONED_AWAY);
            }
        });

        var caption = new OpenRouterImageCaptionClient(testClient).captionDataUrl(PICTURE);

        assertEquals("A green lobster waves beside the word JClaw.", caption);
    }

    @Test
    void openRouterIsAskedForNoReasoningWithRoomForAModelThatReasonsAnyway() throws Exception {
        server.enqueue(reply(CAPTIONED));

        new OpenRouterImageCaptionClient(testClient).captionDataUrl(PICTURE);

        var sent = body(server.takeRequest());
        assertEquals(JsonParser.parseString("{\"enabled\":false}"), sent.get("reasoning"));
        assertEquals(2048, sent.get("max_tokens").getAsInt());
    }

    @Test
    void aModelThatCannotStopReasoningIsAskedAgainAtMinimalEffortAndRememberedForTheNextPicture() throws Exception {
        server.enqueue(new MockResponse.Builder().code(400).addHeader("Content-Type", "application/json")
                .body(jsonBuf("{\"error\":{\"message\":\"Reasoning is mandatory for this endpoint and cannot be "
                        + "disabled.\",\"code\":400,\"metadata\":{\"provider_name\":null}}}"))
                .build());
        server.enqueue(reply(CAPTIONED));
        server.enqueue(reply(CAPTIONED));
        var client = new OpenRouterImageCaptionClient(testClient);

        var first = client.captionDataUrl(PICTURE);
        var second = client.captionDataUrl(PICTURE);

        assertEquals("a dog standing next to a red bicycle", first);
        assertEquals("a dog standing next to a red bicycle", second);
        assertEquals(3, server.getRequestCount(), "one refusal, then one request per picture");
        var minimal = JsonParser.parseString("{\"effort\":\"minimal\"}");
        assertEquals(JsonParser.parseString("{\"enabled\":false}"), body(server.takeRequest()).get("reasoning"));
        assertEquals(minimal, body(server.takeRequest()).get("reasoning"));
        assertEquals(minimal, body(server.takeRequest()).get("reasoning"));
    }

    @Test
    void aModelThatRefusedToStopReasoningOnAChatTurnIsCaptionedAtMinimalEffortFromTheStart() throws Exception {
        server.enqueue(new MockResponse.Builder().code(400).addHeader("Content-Type", "application/json")
                .body(jsonBuf("{\"error\":{\"message\":\"Reasoning is mandatory for this endpoint and cannot be "
                        + "disabled.\",\"code\":400}}"))
                .build());
        server.enqueue(reply("{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\","
                + "\"content\":\"hello\"}}"));
        server.enqueue(reply(CAPTIONED));
        var providerName = "jf1172-shared-" + UUID.randomUUID();
        var chat = new OpenRouterProvider(new ProviderConfig(providerName, server.url("/v1").toString(), "sk-test",
                List.of()));
        try {
            var reply = chat.chat(model, List.of(ChatMessage.user("hi")), null, null, null, null);

            assertEquals("hello", reply.choices().getFirst().message().content());

            assertEquals("a dog standing next to a red bicycle",
                    new OpenRouterImageCaptionClient(testClient).captionDataUrl(PICTURE));
        } finally {
            CircuitBreakers.remove(LlmResilience.breakerName(providerName));
        }

        var minimal = JsonParser.parseString("{\"effort\":\"minimal\"}");
        assertEquals(3, server.getRequestCount(), "the chat turn's refusal and its second ask, then one caption");
        assertEquals(JsonParser.parseString("{\"enabled\":false}"), body(server.takeRequest()).get("reasoning"));
        assertEquals(minimal, body(server.takeRequest()).get("reasoning"));
        assertEquals(minimal, body(server.takeRequest()).get("reasoning"));
    }

    @Test
    void anyOtherRefusalIsNotAskedAgain() {
        server.enqueue(new MockResponse.Builder().code(400)
                .body(jsonBuf("{\"error\":{\"message\":\"image format not supported\"}}")).build());

        var client = new OpenRouterImageCaptionClient(testClient);
        var ex = assertThrows(CaptionException.class, () -> client.captionDataUrl(PICTURE));

        assertTrue(ex.getMessage().contains("HTTP 400"), ex.getMessage());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void aReplyWhoseReasoningUsedEveryTokenLogsOneWarningNamingTheProviderModelAndFinishReason() {
        server.enqueue(reply(REASONED_AWAY));
        var caption = new String[1];

        var events = EventLogger.captureForTest(
                () -> caption[0] = new OpenRouterImageCaptionClient(testClient).captionDataUrl(PICTURE));

        assertEquals("", caption[0]);
        assertEquals(List.of("openrouter captioning with " + model + " returned no text (finish reason length)"),
                captionWarnings(events));
    }

    @Test
    void anEmptyReplyLogsTheSameWarning() {
        server.enqueue(reply("{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"  \"}}"));
        var caption = new String[1];

        var events = EventLogger.captureForTest(
                () -> caption[0] = new OpenAiCompatibleImageCaptionClient(COMPAT, null, testClient).captionDataUrl(PICTURE));

        assertEquals("", caption[0]);
        assertEquals(List.of(COMPAT + " captioning with " + model + " returned no text (finish reason stop)"),
                captionWarnings(events));
    }

    @Test
    void aReplyWithTextLogsNothing() {
        server.enqueue(reply(CAPTIONED));

        var events = EventLogger.captureForTest(
                () -> new OpenRouterImageCaptionClient(testClient).captionDataUrl(PICTURE));

        assertEquals(List.of(), captionWarnings(events));
    }

    @Test
    void aCaptionOffOpenRouterCarriesNoReasoningSetting() throws Exception {
        server.enqueue(reply(CAPTIONED));

        new OpenAiCompatibleImageCaptionClient(COMPAT, null, testClient).captionDataUrl(PICTURE);

        assertFalse(body(server.takeRequest()).has("reasoning"));
    }

    /** Any OpenAI-compatible provider but OpenRouter, whose client adds a reasoning setting of its own. */
    private static final String COMPAT = "caption-compat";
    private static final String PICTURE = "data:image/png;base64,iVBORw0KGgo=";
    private static final String CAPTIONED = "{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\","
            + "\"content\":\"a dog standing next to a red bicycle\"}}";
    private static final String REASONED_AWAY = "{\"finish_reason\":\"length\",\"message\":{\"role\":\"assistant\","
            + "\"content\":null,\"reasoning\":\"The user wants one sentence. I see a lobster...\"}}";

    private static MockResponse reply(String choice) {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                .body(jsonBuf("{\"choices\":[" + choice + "]}")).build();
    }

    private static JsonObject body(RecordedRequest request) {
        return JsonParser.parseString(request.getBody().utf8()).getAsJsonObject();
    }

    private static List<String> captionWarnings(List<EventLogger.Captured> events) {
        return events.stream()
                .filter(e -> "caption".equals(e.category()) && "WARN".equals(e.level()))
                .map(EventLogger.Captured::message)
                .toList();
    }

    private static Buffer jsonBuf(String s) {
        var b = new Buffer();
        b.writeUtf8(s);
        return b;
    }
}
