import jobs.OutOfTurnCallCleanupJob;
import llm.LlmProvider;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ProviderConfig;
import llm.LlmTypes.Usage;
import models.OutOfTurnCall;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.OutOfTurnCalls;
import services.Tx;
import utils.AppClock;
import utils.CircuitBreakers;
import utils.HttpFactories;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * JF-1437: the provider calls no turn's usage record counts are recorded, so Chat Cost's account share can count them as
 * this instance's: a plain chat call with its tokens, and one row per search, but never a turn's own streamed round.
 */
class OutOfTurnCallsTest extends UnitTest {

    private static final String REPLY = """
            {"id":"c1","object":"chat.completion","model":"kimi-k3.1-pro","choices":[{"index":0,"message":{"role":"assistant",\
            "content":"Done."},"finish_reason":"stop"}],"usage":{"prompt_tokens":1200,"completion_tokens":80,\
            "total_tokens":1280,"prompt_tokens_details":{"cached_tokens":1000}}}""";

    private static final String STREAM = """
            data: {"id":"c2","object":"chat.completion.chunk","model":"kimi-k3.1-pro","choices":[{"index":0,"delta":{"role":"assistant","content":"Done."}}]}

            data: {"id":"c2","object":"chat.completion.chunk","model":"kimi-k3.1-pro","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":1200,"completion_tokens":80,"total_tokens":1280}}

            data: [DONE]

            """;

    private static final List<ChatMessage> HI = List.of(ChatMessage.user("Summarize."));

    private final List<String> providers = new ArrayList<>();

    @AfterEach
    void forget() {
        for (var name : providers) {
            CircuitBreakers.remove(LlmResilience.breakerName(name));
            Tx.run(() -> OutOfTurnCall.delete("provider = ?1", name));
        }
        ConfigService.delete(OutOfTurnCallCleanupJob.CONFIG_KEY);
        ConfigService.clearCache();
    }

    /** A provider name no other test class shares, so its rows and its breaker are its own. */
    private String name() {
        var name = "oot-" + UUID.randomUUID().toString().substring(0, 8);
        providers.add(name);
        return name;
    }

    private static LlmProvider provider(String name) {
        return LlmProvider.forConfig(new ProviderConfig(name, "http://127.0.0.1:1/v1", "k", List.of()));
    }

    private static OkHttpClient answering(int code, String body, String mediaType) {
        Interceptor interceptor = chain -> new Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("canned")
                .body(ResponseBody.create(body, MediaType.get(mediaType)))
                .build();
        return new OkHttpClient.Builder().addInterceptor(interceptor).build();
    }

    private static List<OutOfTurnCalls.Call> recorded(String provider) {
        return Tx.run(() -> OutOfTurnCalls.since(Instant.EPOCH).stream().filter(c -> c.provider().equals(provider))
                .toList());
    }

    @Test
    void aPlainChatCallIsRecordedWithItsModelAndTokens() {
        var name = name();
        var before = AppClock.now();

        HttpFactories.callWith(answering(200, REPLY, "application/json"),
                () -> provider(name).chat("kimi-k3.1-pro", HI, null, null, null, null));

        var calls = recorded(name);
        assertEquals(1, calls.size());
        var call = calls.getFirst();
        assertEquals(List.of("kimi-k3.1-pro", "1200", "1000", "80"),
                List.of(call.modelId(), String.valueOf(call.promptTokens()), String.valueOf(call.cachedTokens()),
                        String.valueOf(call.completionTokens())));
        assertFalse(call.at().isBefore(before.minusSeconds(1)), "recorded when the call ran: " + call.at());
        assertFalse(call.search());
    }

    @Test
    void aChatCallTheProviderRefusesRecordsNothing() {
        var name = name();

        var refusing = answering(400, "{\"error\":{\"message\":\"bad request\"}}", "application/json");

        assertThrows(RuntimeException.class, () -> HttpFactories.callWith(refusing,
                () -> provider(name).chat("kimi-k3.1-pro", HI, null, null, null, null)));

        assertEquals(List.of(), recorded(name));
    }

    @Test
    void aTurnsStreamedRoundIsNotRecordedHereSinceTheTurnsRecordCountsIt() {
        var name = name();

        var response = HttpFactories.callWith(answering(200, STREAM, "text/event-stream"),
                () -> provider(name).chatStreamed("kimi-k3.1-pro", HI, null, null, null, null, false));

        assertEquals("Done.", response.choices().getFirst().message().content());
        assertEquals(List.of(), recorded(name));
    }

    @Test
    void theFirstRecordedCallMarksWhenRecordingBeganAndALaterOneLeavesIt() {
        ConfigService.delete(OutOfTurnCalls.SINCE_KEY);
        ConfigService.clearCache();
        var name = name();
        try {
            OutOfTurnCalls.recordWebSearch(name);
            var first = recorded(name).getFirst().at();
            OutOfTurnCalls.recordWebSearch(name);

            assertEquals(first.truncatedTo(ChronoUnit.MILLIS),
                    OutOfTurnCalls.recordingSince().truncatedTo(ChronoUnit.MILLIS));
        } finally {
            ConfigService.delete(OutOfTurnCalls.SINCE_KEY);
            ConfigService.clearCache();
        }
    }

    @Test
    void aWebSearchIsOneRowWithNoTokens() {
        var name = name();

        OutOfTurnCalls.recordWebSearch(name);
        OutOfTurnCalls.recordWebSearch(name);

        var calls = recorded(name);
        assertEquals(List.of(true, true), calls.stream().map(OutOfTurnCalls.Call::search).toList());
        assertEquals(List.of(0L, 0L), calls.stream().map(c -> c.promptTokens() + c.completionTokens()).toList());
    }

    @Test
    void aCallWithNoUsageRecordsNothingAndACachedCountAbovePromptIsCappedAtIt() {
        var name = name();

        OutOfTurnCalls.recordChat(name, "glm-5.4", null);
        OutOfTurnCalls.recordChat(name, "glm-5.4",
                new Usage(100, 10, 110, 0, 150, 0, 0, null, null));

        var calls = recorded(name);
        assertEquals(1, calls.size());
        assertEquals(100, calls.getFirst().cachedTokens());
    }

    @Test
    void aBilledCostIsKeptAndNoBillIsNone() {
        var name = name();

        OutOfTurnCalls.recordChat(name, "cheap-1", new Usage(100, 10, 110, 0, 0, 0, 0.0042, null, null));
        OutOfTurnCalls.recordChat(name, "cheap-1", new Usage(100, 10, 110, 0, 0, 0, 0, null, null));

        assertEquals(Arrays.asList(0.0042, null),
                recorded(name).stream().map(OutOfTurnCalls.Call::costUsd).toList());
    }

    private static void seed(String provider, Instant at) {
        Tx.run(() -> {
            var call = new OutOfTurnCall();
            call.provider = provider;
            call.modelId = "glm-5.4";
            call.createdAt = at;
            call.save();
        });
    }

    @Test
    void sinceReadsFromItsInstantOnOldestFirst() {
        var name = name();
        var now = AppClock.now().truncatedTo(ChronoUnit.SECONDS);
        seed(name, now.minus(Duration.ofHours(3)));
        seed(name, now.minus(Duration.ofHours(1)));
        seed(name, now.minus(Duration.ofHours(2)));

        var at = Tx.run(() -> OutOfTurnCalls.since(now.minus(Duration.ofHours(2))).stream()
                .filter(c -> c.provider().equals(name)).map(OutOfTurnCalls.Call::at).toList());

        assertEquals(List.of(now.minus(Duration.ofHours(2)), now.minus(Duration.ofHours(1))), at);
    }

    @Test
    void theCleanupDeletesWhatIsOlderThanItsWindowAndKeepsTheRest() {
        var name = name();
        var now = AppClock.now().truncatedTo(ChronoUnit.SECONDS);
        seed(name, now.minus(Duration.ofDays(11)));
        seed(name, now.minus(Duration.ofDays(9)));
        ConfigService.set(OutOfTurnCallCleanupJob.CONFIG_KEY, "10");
        ConfigService.clearCache();

        OutOfTurnCallCleanupJob.deleteExpired();

        assertEquals(List.of(now.minus(Duration.ofDays(9))), recorded(name).stream().map(OutOfTurnCalls.Call::at).toList());
    }

    @Test
    void aWindowOfZeroTurnsTheCleanupOff() {
        var name = name();
        seed(name, AppClock.now().minus(Duration.ofDays(400)));
        ConfigService.set(OutOfTurnCallCleanupJob.CONFIG_KEY, "0");
        ConfigService.clearCache();

        assertEquals(0, OutOfTurnCallCleanupJob.deleteExpired());
        assertEquals(1, recorded(name).size());
    }
}
