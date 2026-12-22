import llm.LlmProvider;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ProviderConfig;
import llm.OpenAiProvider;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.EventLogger;
import services.EventLogger.Captured;
import utils.CircuitBreakers;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * JF-1273: the OpenAI wire still skips a frame it cannot read, but the first one of a stream logs a warning naming the
 * provider and quoting the frame, masked, cut short and on one line, so a provider whose frames JClaw cannot read no
 * longer leaves replies incomplete without a trace.
 */
class UnreadableStreamFrameTest extends UnitTest {

    private static final String KEY = "jf1273-provider-key";

    /** {@code tool_calls} as an object where the OpenAI shape has an array: it parses, but cannot be bound. */
    private static final String TOOL_CALLS_AS_OBJECT = "{\"id\":\"c1\",\"model\":\"m\",\"choices\":[{\"index\":0,"
            + "\"delta\":{\"tool_calls\":{\"index\":0,\"id\":\"call_1\",\"type\":\"function\","
            + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{}\"}}}}]}";

    private static final String DONE = "data: [DONE]\n\n";

    private static final String WARNING = "Skipped a frame of a stream from %s that JClaw could not read, so the reply "
            + "may be missing what it carried; later ones in this stream are skipped without a warning: %s";

    private final List<String> providerNames = new ArrayList<>();

    @AfterEach
    void forgetBreakers() {
        for (var name : providerNames) CircuitBreakers.remove(LlmResilience.breakerName(name));
    }

    @Test
    void twoUnreadableFramesLogOneWarningNamingTheProviderAndTheReplyKeepsTheReadableText() {
        var name = providerName();
        var warnings = warningsFor(name, () -> {
            var acc = streamed(name, frame(contentChunk("One")) + frame(TOOL_CALLS_AS_OBJECT)
                    + frame(contentChunk(" two")) + "data: not json\n\n" + frame(contentChunk(" three")) + DONE);
            assertNull(acc.error(), () -> "stream failed: " + acc.error());
            assertEquals("One two three", acc.content());
        });

        assertEquals(List.of(warning(name, TOOL_CALLS_AS_OBJECT, "com.google.gson.JsonSyntaxException: "
                + "java.lang.IllegalStateException: Expected BEGIN_ARRAY but was BEGIN_OBJECT at path "
                + "$.choices[0].delta.tool_calls")), warnings);
    }

    @Test
    void aCleanStreamLogsNothing() {
        var name = providerName();
        var warnings = warningsFor(name, () -> {
            var acc = streamed(name, frame(contentChunk("One")) + frame(contentChunk(" two"))
                    + frame("{\"id\":\"c1\",\"model\":\"m\",\"choices\":[{\"index\":0,\"finish_reason\":\"stop\"}]}")
                    + DONE);
            assertNull(acc.error(), () -> "stream failed: " + acc.error());
            assertEquals("One two", acc.content());
        });

        assertEquals(List.of(), warnings);
    }

    @Test
    void aSingleFrameThatIsNotJsonIsWarnedOfWithWhyItCouldNotBeRead() {
        var name = providerName();
        var warnings = warningsFor(name, () -> {
            var acc = streamed(name, "data: not json\n\n" + frame(contentChunk("Hi")) + DONE);
            assertNull(acc.error(), () -> "stream failed: " + acc.error());
            assertEquals("Hi", acc.content());
        });

        assertEquals(List.of(warning(name, "not json", "com.google.gson.JsonSyntaxException: "
                + "com.google.gson.stream.MalformedJsonException: Use JsonReader.setStrictness(Strictness.LENIENT) "
                + "to accept malformed JSON at line 1 column 6 path $ See "
                + "https://github.com/google/gson/blob/main/Troubleshooting.md#malformed-json")), warnings);
    }

    @Test
    void eachStreamWarnsOfItsOwnFirstUnreadableFrame() {
        var name = providerName();
        var warnings = warningsFor(name, () -> {
            try (var server = sseServer("data: first stream\n\n" + frame(contentChunk("A")) + DONE,
                    "data: second stream\n\n" + frame(contentChunk("B")) + DONE)) {
                var provider = provider(name, server);
                assertEquals("A", awaited(provider.chatStreamAccumulate("m", List.of(ChatMessage.user("hi")), null,
                        _ -> { }, _ -> { }, null, null, "web")).content());
                assertEquals("B", awaited(provider.chatStreamAccumulate("m", List.of(ChatMessage.user("hi")), null,
                        _ -> { }, _ -> { }, null, null, "web")).content());
            }
        });

        assertEquals(List.of(WARNING.formatted(name, "first stream"), WARNING.formatted(name, "second stream")),
                messages(warnings));
    }

    @Test
    void theWarningQuotesAFrameOfTwoHundredCharactersWholeAndCutsALongerOneThere() {
        var fits = "not json " + "x".repeat(191);
        var over = fits + "y";
        assertEquals(200, fits.length());

        var fitsName = providerName();
        var fitsWarnings = warningsFor(fitsName, () -> streamed(fitsName, "data: " + fits + "\n\n" + DONE));
        var overName = providerName();
        var overWarnings = warningsFor(overName, () -> streamed(overName, "data: " + over + "\n\n" + DONE));

        assertEquals(List.of(WARNING.formatted(fitsName, fits)), messages(fitsWarnings));
        assertEquals(List.of(WARNING.formatted(overName, fits + "…")), messages(overWarnings));
    }

    @Test
    void credentialsInTheFrameAreMaskedBeforeItIsCutSoNoPartOfOneShows() {
        // Cut before masking, the excerpt would end in the first part of the sk- key, too little for the redactor to know.
        var frame = "not json " + KEY + " " + "x".repeat(160) + " sk-" + "a".repeat(30) + " end";
        assertEquals(190, frame.indexOf("sk-"));
        var masked = "not json <redacted> " + "x".repeat(160) + " [redacted] end";

        var name = providerName();
        var warnings = warningsFor(name, () -> streamed(name, "data: " + frame + "\n\n" + DONE));

        assertEquals(List.of(WARNING.formatted(name, masked)), messages(warnings));
    }

    @Test
    void aProviderKeyWhoseShapeTheRedactorKnowsOnlyInPartIsMaskedWhole() {
        // The sk- shape stops at the '+', so masking shapes first would mask only the head and leave the key's tail.
        var key = "sk-" + "a".repeat(24) + "+jf1273.tail";
        var name = providerName();
        var warnings = warningsFor(name, () -> streamed(name, key, "data: [\"" + key + "\"]\n\n" + DONE));

        assertEquals(List.of(warning(name, "[\"<redacted>\"]",
                "java.lang.IllegalStateException: Not a JSON Object: [\"<redacted>\"]")), warnings);
    }

    @Test
    void theReasonOfAFrameThatIsJsonButNotAnObjectQuotesItMaskedAndCutToFiveHundredCharacters() {
        // Gson's reason quotes the whole element, so the details carry the frame as the excerpt does.
        var tail = "x".repeat(600);
        var name = providerName();
        var warnings = warningsFor(name,
                () -> streamed(name, "data: [\"" + KEY + "\", \"" + tail + "\"]\n\n" + DONE));

        assertEquals(List.of(warning(name, ("[\"<redacted>\", \"" + tail).substring(0, 200) + "…",
                ("java.lang.IllegalStateException: Not a JSON Object: [\"<redacted>\",\"" + tail).substring(0, 500)
                        + "…")), warnings);
    }

    @Test
    void masksOnlyAsFarAsItsReachPastTheCutAndMarksAFrameCutThereEvenWhenMaskingShortensIt() {
        // 4,296 characters: the 200 the warning quotes and the 4,096 past them that masking reads.
        var reach = "not json sk-" + "a".repeat(4284);
        assertEquals(4296, reach.length());

        var withinName = providerName();
        var within = warningsFor(withinName, () -> streamed(withinName, "data: " + reach + "\n\n" + DONE));
        var pastName = providerName();
        var past = warningsFor(pastName, () -> streamed(pastName, "data: " + reach + "a\n\n" + DONE));

        assertEquals(List.of(WARNING.formatted(withinName, "not json [redacted]")), messages(within));
        assertEquals(List.of(WARNING.formatted(pastName, "not json [redacted]…")), messages(past));
    }

    @Test
    void aFrameSpanningSeveralLinesIsQuotedOnOne() {
        var name = providerName();
        var warnings = warningsFor(name, () -> streamed(name, "data: not json\ndata: second line\n\n" + DONE));

        assertEquals(List.of(WARNING.formatted(name, "not json second line")), messages(warnings));
    }

    @Test
    void anEmptyFrameCarriesNothingToLoseSoItIsSkippedWithoutAWarning() {
        var name = providerName();
        var warnings = warningsFor(name, () -> {
            var acc = streamed(name, frame(contentChunk("One")) + "data:\n\n" + frame(contentChunk(" two")) + DONE);
            assertNull(acc.error(), () -> "stream failed: " + acc.error());
            assertEquals("One two", acc.content());
        });

        assertEquals(List.of(), warnings);
    }

    private static Captured warning(String provider, String excerpt, String reason) {
        return new Captured("WARN", "llm", null, null, WARNING.formatted(provider, excerpt), reason);
    }

    private static List<String> messages(List<Captured> warnings) {
        return warnings.stream().map(Captured::message).toList();
    }

    /** The stream's callbacks run on OkHttp's thread, which {@link EventLogger#captureForTest} cannot see. */
    private static List<Captured> warningsFor(String provider, ThrowingRunnable body) {
        return EventLogger.captureMatchingForTest(c -> "llm".equals(c.category()) && c.message().contains(provider),
                _ -> {
                    try {
                        body.run();
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                });
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static String contentChunk(String text) {
        return "{\"id\":\"c1\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\""
                + text + "\"}}]}";
    }

    private static String frame(String json) {
        return "data: " + json + "\n\n";
    }

    private String providerName() {
        return "jf1273-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** One streamed call to a provider of its own, so no test shares a breaker with another. */
    private LlmProvider.StreamAccumulator streamed(String name, String sse) throws Exception {
        return streamed(name, KEY, sse);
    }

    private LlmProvider.StreamAccumulator streamed(String name, String key, String sse) throws Exception {
        try (var server = sseServer(sse)) {
            return awaited(provider(name, key, server).chatStreamAccumulate("m", List.of(ChatMessage.user("hi")),
                    null, _ -> { }, _ -> { }, null, null, "web"));
        }
    }

    private static LlmProvider.StreamAccumulator awaited(LlmProvider.StreamAccumulator acc)
            throws InterruptedException {
        assertTrue(acc.awaitCompletion(10_000), "the stream settled");
        return acc;
    }

    private static MockWebServer sseServer(String... streams) throws Exception {
        var server = new MockWebServer();
        server.start();
        for (var sse : streams) {
            server.enqueue(new MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "text/event-stream")
                    .body(sse)
                    .build());
        }
        return server;
    }

    private OpenAiProvider provider(String name, MockWebServer server) {
        return provider(name, KEY, server);
    }

    private OpenAiProvider provider(String name, String key, MockWebServer server) {
        providerNames.add(name);
        return new OpenAiProvider(new ProviderConfig(name, server.url("/v1").toString(), key, List.of()));
    }
}
