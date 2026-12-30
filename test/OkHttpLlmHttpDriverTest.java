import llm.LlmFailureClassifier.CallSite;
import llm.LlmProvider.LlmException;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import okhttp3.Dispatcher;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.HttpFactories;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Branch coverage for OkHttpLlmHttpDriver's private helpers, parseRetryAfter and
 * inBandError, and for streamSse's error-frame path. The class isn't directly
 * importable from the default test package, so we look it up via Class.forName
 * and invoke via reflection. The rest of the streamSse / send paths are
 * exercised by ChatStreamSseTest.
 */
class OkHttpLlmHttpDriverTest extends UnitTest {

    @SuppressWarnings("unchecked")
    private Optional<Long> parseRetryAfter(String value) throws Exception {
        var cls = Class.forName("llm.OkHttpLlmHttpDriver");
        var m = cls.getDeclaredMethod("parseRetryAfter", String.class);
        m.setAccessible(true);
        return (Optional<Long>) m.invoke(null, value);
    }

    @Test
    void parseRetryAfterAcceptsValidLong() throws Exception {
        var result = parseRetryAfter("42");
        assertTrue(result.isPresent());
        assertEquals(42L, result.orElseThrow());
    }

    @Test
    void parseRetryAfterReturnsEmptyOnNonNumeric() throws Exception {
        // The catch path — NumberFormatException → Optional.empty().
        // RFC 7231 also allows HTTP-date format for Retry-After, which this
        // driver doesn't support; that maps to "give up parsing".
        var result = parseRetryAfter("Wed, 21 Oct 2026 07:28:00 GMT");
        assertTrue(result.isEmpty());
    }

    @Test
    void parseRetryAfterReturnsEmptyOnEmptyString() throws Exception {
        var result = parseRetryAfter("");
        assertTrue(result.isEmpty());
    }

    @Test
    void parseRetryAfterTakesZeroAndNothingBelowIt() throws Exception {
        assertEquals(Optional.of(0L), parseRetryAfter("0"));
        assertEquals(Optional.empty(), parseRetryAfter("-1"));
    }

    @Test
    void parseRetryAfterAcceptsLargeNumber() throws Exception {
        var result = parseRetryAfter("999999999");
        assertTrue(result.isPresent());
        assertEquals(999999999L, result.orElseThrow());
    }

    // ─── An error inside a 200 stream (JF-75) ────────────────────────────

    @Test
    void onlyAnObjectOrStringErrorMemberAtTheTopIsAnInBandError() throws Exception {
        assertNull(inBandError("{\"error\":42}"));
        assertNull(inBandError("{\"error\":true}"));
        assertNull(inBandError("{\"error\":[\"x\"]}"));
        assertNull(inBandError("{\"error\":null}"));
        assertNull(inBandError("[{\"error\":\"x\"}]"), "a top-level array");
        assertNull(inBandError("{\"choices\":[],\"meta\":{\"error\":\"x\"}}"), "an error member below the top");
        assertNull(inBandError("{\"choices\":[{\"delta\":{\"content\":\"the \\\"error\\\" word\"}}]}"), "the word in content");
        assertNull(inBandError("not json, \"error\""));
        assertEquals("Stream error: {\"error\":\"x\"}", inBandError("{\"error\":\"x\"}").getMessage());
    }

    @Test
    void anErrorCodeThatIsNotANumberFallsBackTo500() throws Exception {
        assertEquals(LlmException.ServerError.class,
                inBandError("{\"error\":{\"code\":\"server_error\",\"message\":\"m\"}}").getClass());
        assertEquals(LlmException.ServerError.class,
                inBandError("{\"error\":{\"code\":null,\"message\":\"m\"}}").getClass());
    }

    @Test
    void anErrorFrameEndsTheStreamOnceAndNothingAfterItIsDelivered() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "text/event-stream")
                    .body("data: {\"n\":1}\n\ndata: {\"error\":{\"message\":\"boom\"}}\n\ndata: {\"n\":2}\n\ndata: [DONE]\n\n")
                    .build());
            var events = new CopyOnWriteArrayList<String>();
            var errors = new CopyOnWriteArrayList<Throwable>();
            var completed = new AtomicBoolean();
            var dispatcher = new Dispatcher();
            try {
                var client = HttpFactories.llmStreamingGuarded().newBuilder().dispatcher(dispatcher).build();
                streamSse(client, server.url("/v1/chat/completions").toString(), events::add,
                        () -> completed.set(true), errors::add);
                // The cancel's own onFailure lands on OkHttp's thread after streamSse returns, and the call leaves
                // its dispatcher only once that has run: a second report would be in by then.
                AwaitFixture.await().untilAsserted(() -> assertEquals(0, dispatcher.runningCallsCount()));
            } finally {
                dispatcher.executorService().shutdown();
            }

            assertEquals(List.of("{\"n\":1}"), events);
            assertEquals(1, errors.size(), () -> "errors: " + errors);
            assertEquals("Stream error: {\"error\":{\"message\":\"boom\"}}", errors.getFirst().getMessage());
            assertFalse(completed.get());
        }
    }

    @Test
    void anEventConsumerThatThrowsEndsTheStreamOnceWithThatFailure() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "text/event-stream")
                    .body("data: {\"n\":1}\n\ndata: {\"n\":2}\n\ndata: {\"n\":3}\n\ndata: [DONE]\n\n")
                    .build());
            var events = new CopyOnWriteArrayList<String>();
            var errors = new CopyOnWriteArrayList<Throwable>();
            var completed = new AtomicBoolean();
            var broken = new IllegalStateException("the consumer broke");

            streamSse(HttpFactories.llmStreamingGuarded(), server.url("/v1/chat/completions").toString(), data -> {
                events.add(data);
                if (data.contains("2")) throw broken;
            }, () -> completed.set(true), errors::add);

            assertEquals(List.of("{\"n\":1}", "{\"n\":2}"), events, "nothing after the failing event is delivered");
            assertEquals(List.of(broken), errors);
            assertFalse(completed.get());
        }
    }

    private static Class<?> authType() throws Exception {
        return Class.forName("llm.OkHttpLlmHttpDriver$Auth");
    }

    /** The driver's {@code Auth} for a Bearer key; the record is the driver's own, so it is built by reflection. */
    private static Object bearer() throws Exception {
        var ctor = authType().getDeclaredConstructor(Map.class, String.class);
        ctor.setAccessible(true);
        return ctor.newInstance(Map.of("Authorization", "Bearer jf75-key"), "jf75-key");
    }

    private static LlmException inBandError(String payload) throws Exception {
        var m = Class.forName("llm.OkHttpLlmHttpDriver")
                .getDeclaredMethod("inBandError", String.class, authType(), CallSite.class);
        m.setAccessible(true);
        return (LlmException) m.invoke(null, payload, bearer(), new CallSite("jf75-driver", "m", null));
    }

    private static void streamSse(OkHttpClient client, String url, Consumer<String> onEvent, Runnable onComplete,
                                  Consumer<Throwable> onError) throws Exception {
        var m = Class.forName("llm.OkHttpLlmHttpDriver").getDeclaredMethod("streamSse", OkHttpClient.class,
                URI.class, authType(), String.class, CallSite.class, Consumer.class, Runnable.class,
                Consumer.class, Consumer.class, String.class);
        m.setAccessible(true);
        Consumer<Runnable> publishCancel = _ -> { };
        m.invoke(null, client, URI.create(url), bearer(), "{}",
                new CallSite("jf75-driver", "m", null), onEvent, onComplete, onError, publishCancel, null);
    }

    // The driver's client tier (JCLAW-1229) is pinned with every other guarded caller in GuardedTierCallersTest.
}
