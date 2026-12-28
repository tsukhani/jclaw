import llm.LlmProvider;
import llm.LlmProvider.LlmException;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ProviderConfig;
import llm.ProviderRegistry;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import utils.AppClock;
import utils.CircuitBreaker;
import utils.CircuitBreakers;
import utils.HttpFactories;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * JCLAW-1167: the per-provider circuit breaker on the synchronous chat path.
 *
 * <p>Every test mints its own provider name, so its breaker is its own registry entry, which no
 * earlier test's outcomes reach; each removes it afterwards. The transport is substituted through {@link HttpFactories#runWith}, and the base
 * URL points at {@code .invalid} so a leak in that seam fails rather than reaching a network.
 */
class LlmBreakerTest extends UnitTest {

    private static final String UNROUTABLE = "http://llm-breaker.invalid/v1";

    /** MAX_RETRIES (3) plus the initial attempt — what one exhausted chat spends on the wire. */
    private static final int FULL_RETRY_ATTEMPTS = 4;

    private static final String GOOD_BODY = """
            {"id":"r1","model":"m","choices":[{"index":0,\
            "message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}""";

    /** A 200 whose body is not a chat completion: a provider fault chat() reports without retrying. */
    private static final String GARBAGE_BODY = "<html>upstream ate the response</html>";

    /** Answers every request with one canned status/body, counting what actually reached the wire. */
    private static final class Canned implements Interceptor {
        private final int status;
        private final String body;
        private final AtomicInteger attempts = new AtomicInteger();

        Canned(int status, String body) {
            this.status = status;
            this.body = body;
        }

        @Override public Response intercept(Chain chain) {
            attempts.incrementAndGet();
            return new Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message("canned")
                    .body(ResponseBody.create(body, null))
                    .build();
        }
    }

    private static void chat(String providerName, Canned transport) {
        var client = new OkHttpClient.Builder().addInterceptor(transport).build();
        HttpFactories.runWith(client, () -> LlmProvider
                .forConfig(new ProviderConfig(providerName, UNROUTABLE, "test-key", List.of()))
                .chat("m", List.of(ChatMessage.user("hi")), List.of(), 16, null, "test"));
    }

    private static LlmException failingChat(String providerName, Canned transport) {
        return assertThrows(LlmException.class, () -> chat(providerName, transport));
    }

    private static void forget(String providerName) {
        CircuitBreakers.remove(LlmResilience.breakerName(providerName));
    }

    @Test
    void anExhaustedChatIsOneFailureNotOnePerAttempt() {
        var name = "jclaw1167-exhausted";
        try {
            var transport = new Canned(500, "upstream is unwell");
            assertInstanceOf(LlmException.ServerError.class, failingChat(name, transport));

            assertEquals(FULL_RETRY_ATTEMPTS, transport.attempts.get(), "the retry loop is unchanged");
            var stats = LlmResilience.breakerFor(name).stats();
            assertEquals(1, stats.samples(),
                    "the breaker wraps the whole retry loop; one per attempt would quarter the threshold");
            assertEquals(1, stats.failures());
        } finally {
            forget(name);
        }
    }

    @Test
    void aClientErrorIsNeitherSuccessNorFailure() {
        var name = "jclaw1167-clienterror";
        try {
            assertInstanceOf(LlmException.ClientError.class,
                    failingChat(name, new Canned(400, "{\"error\":{\"message\":\"nope\"}}")));

            var stats = LlmResilience.breakerFor(name).stats();
            assertEquals(0, stats.samples(),
                    "a request this codebase got wrong says nothing about the provider's health");
            assertEquals(0, stats.failures());
        } finally {
            forget(name);
        }
    }

    @Test
    void aServedChatRecordsASuccess() {
        var name = "jclaw1167-success";
        try {
            chat(name, new Canned(200, GOOD_BODY));

            var stats = LlmResilience.breakerFor(name).stats();
            assertEquals(1, stats.samples());
            assertEquals(0, stats.failures());
        } finally {
            forget(name);
        }
    }

    @Test
    void aLowTrafficProviderReachesTheMinimumAndTrips() {
        var name = "jclaw1167-lowtraffic";
        try {
            // A garbage 200 is a provider fault chat() raises after a single attempt, so this
            // drives exactly one outcome per chat without spending the retry loop each time.
            IntStream.range(0, 2)
                    .forEach(_ -> assertInstanceOf(LlmException.class, failingChat(name, new Canned(200, GARBAGE_BODY))));
            assertEquals(CircuitBreaker.State.CLOSED, LlmResilience.breakerFor(name).state(),
                    "two outcomes is under both the 3-call minimum and the 3-failure streak");

            failingChat(name, new Canned(200, GARBAGE_BODY));
            assertEquals(CircuitBreaker.State.OPEN, LlmResilience.breakerFor(name).state(),
                    "a provider nobody calls often must still be able to trip");
        } finally {
            forget(name);
        }
    }

    @Test
    void anOpenBreakerFailsBeforeTheWire() {
        var name = "jclaw1167-open";
        try {
            LlmResilience.breakerFor(name).trip();

            // The transport would have answered 200: what fails the call is the breaker, and
            // the untouched attempt counter is the evidence it failed before the retry loop.
            var transport = new Canned(200, GOOD_BODY);
            var failure = failingChat(name, transport);

            assertEquals(0, transport.attempts.get());
            assertInstanceOf(LlmException.BreakerOpen.class, failure,
                    "a ServerError, so chatWithFailover triggers; its own class, so a retry rule can skip it");
        } finally {
            forget(name);
        }
    }

    @Test
    void oneProviderTrippingLeavesAnotherServing() {
        var slow = "jclaw1167-isolated-slow";
        var healthy = "jclaw1167-isolated-healthy";
        try {
            LlmResilience.breakerFor(slow).trip();

            var transport = new Canned(200, GOOD_BODY);
            chat(healthy, transport);

            assertEquals(1, transport.attempts.get());
            assertEquals(CircuitBreaker.State.CLOSED, LlmResilience.breakerFor(healthy).state());
        } finally {
            forget(slow);
            forget(healthy);
        }
    }

    @Test
    void aClientErrorProbeDoesNotStrandItsHalfOpenPermit() {
        var name = "jclaw1167-halfopen";
        var breaker = breakerWith(name, Map.of("llm.breaker.wait-seconds", "0"));
        try {
            breaker.trip();

            // Each 4xx is admitted as a probe. Recording nothing for it — the rule in CLOSED —
            // would hold its permit for good, and a HALF_OPEN breaker that admits nothing never
            // leaves HALF_OPEN.
            IntStream.range(0, 3).forEach(_ -> assertInstanceOf(LlmException.ClientError.class,
                    failingChat(name, new Canned(400, "{}"))));

            assertEquals(CircuitBreaker.State.CLOSED, breaker.state(),
                    "three answered probes close it; a stranded permit would leave it HALF_OPEN for good");
        } finally {
            forget(name);
        }
    }

    // === JF-1448: when a refusal says its breaker admits calls again ===

    private static final Clock FIXED = Clock.fixed(Instant.parse("2026-12-24T03:00:00Z"), ZoneOffset.UTC);

    @Test
    void aRefusalCarriesTheEndOfItsBreakersCooldown() {
        var name = "jf1448-open";
        try {
            var breaker = breakerWith(name, Map.of("llm.breaker.wait-seconds", "600"));
            IntStream.range(0, 3).forEach(_ -> breaker.recordFailure());
            assertEquals(CircuitBreaker.State.OPEN, breaker.state(), "test precondition: three failures open it");

            var refusal = AppClock.callWith(FIXED, () -> LlmResilience.openBreakerFailure(name));

            assertFalse(refusal instanceof LlmException.ManuallyIsolated, refusal::toString);
            assertReopensAtTheEndOfTheCooldown(refusal, breaker, 600);
        } finally {
            forget(name);
        }
    }

    @Test
    void anIsolationsRefusalCarriesTheEndOfTheCooldownItsTripStarted() {
        var name = "jf1448-isolated";
        try {
            var breaker = breakerWith(name, Map.of("llm.breaker.wait-seconds", "600"));
            breaker.trip();

            var refusal = AppClock.callWith(FIXED, () -> LlmResilience.openBreakerFailure(name));

            assertInstanceOf(LlmException.ManuallyIsolated.class, refusal);
            assertReopensAtTheEndOfTheCooldown(refusal, breaker, 600);
        } finally {
            forget(name);
        }
    }

    @Test
    void aHalfOpenBreakerWithEveryProbeOutRefusesWithNoCooldownToWaitFor() {
        var name = "jf1448-probing";
        try {
            var breaker = breakerWith(name, Map.of("llm.breaker.wait-seconds", "0"));
            breaker.trip();
            IntStream.range(0, 3)
                    .forEach(_ -> assertTrue(breaker.allowRequest(), "test precondition: a probe is admitted"));
            assertFalse(breaker.allowRequest(), "test precondition: every probe is out");

            var refusal = AppClock.callWith(FIXED, () -> LlmResilience.openBreakerFailure(name));

            assertEquals(FIXED.instant(), refusal.reopensAt());
        } finally {
            forget(name);
        }
    }

    /**
     * The breaker opened on the monotonic clock just before the refusal, so the refusal waits {@code waitSeconds} from
     * {@link #FIXED} less the moments since, and no less than what the breaker has left now.
     */
    private static void assertReopensAtTheEndOfTheCooldown(LlmException.BreakerOpen refusal, CircuitBreaker breaker,
                                                           int waitSeconds) {
        var leftNow = FIXED.instant().plus(breaker.cooldownRemaining());
        var reopensAt = refusal.reopensAt();
        assertNotNull(reopensAt);
        assertFalse(reopensAt.isAfter(FIXED.instant().plusSeconds(waitSeconds)), reopensAt::toString);
        assertFalse(reopensAt.isBefore(leftNow), () -> reopensAt + " is before " + leftNow);
        assertEquals(reopensAt.truncatedTo(ChronoUnit.MILLIS), reopensAt, "a whole millisecond");
    }

    @Test
    void theDefaultsAreTheOnesSettingsShows() {
        var config = LlmResilience.config();

        assertEquals(10, config.windowSize());
        assertEquals(0.5, config.failureRateThreshold(), 1e-9);
        assertEquals(3, config.minVolume());
        assertEquals(60_000L, config.cooldownMillis());
        assertEquals(3, config.halfOpenPermits());
        assertEquals(30_000L, config.slowCallDurationMillis());
        assertEquals(0.5, config.slowCallRateThreshold(), 1e-9);
        assertEquals(3, config.consecutiveFailures());
    }

    @Test
    void aWarmWindowDoesNotHideAnOutageFromTheStreakRule() {
        var name = "jclaw1167-warm";
        try {
            // A day of successes, then the provider dies. The rate rule alone would need as
            // many failures as there are successes; the streak opens on the present.
            IntStream.range(0, 10).forEach(_ -> chat(name, new Canned(200, GOOD_BODY)));
            IntStream.range(0, 2).forEach(_ -> failingChat(name, new Canned(200, GARBAGE_BODY)));
            assertEquals(CircuitBreaker.State.CLOSED, LlmResilience.breakerFor(name).state());

            failingChat(name, new Canned(200, GARBAGE_BODY));
            var stats = LlmResilience.breakerFor(name).stats();
            assertEquals(CircuitBreaker.State.OPEN, stats.state());
            assertEquals(CircuitBreaker.Reason.CONSECUTIVE_FAILURES, stats.reason());
            assertTrue(stats.failureRate() < 0.5, "the rate rule had not moved: " + stats);
        } finally {
            forget(name);
        }
    }

    @Test
    void configuredValuesOverrideThoseDefaults() {
        var config = withKeys(Map.of(
                "llm.breaker.window", "13",
                "llm.breaker.failure-rate", "97",
                "llm.breaker.min-calls", "12",
                "llm.breaker.wait-seconds", "7",
                "llm.breaker.half-open-probes", "5",
                "llm.breaker.stall-seconds", "11",
                "llm.breaker.slow-rate", "80",
                "llm.breaker.consecutive-failures", "0"), LlmResilience::config);

        assertEquals(13, config.windowSize());
        assertEquals(0.97, config.failureRateThreshold(), 1e-9);
        assertEquals(12, config.minVolume());
        assertEquals(7_000L, config.cooldownMillis());
        assertEquals(5, config.halfOpenPermits());
        assertEquals(11_000L, config.slowCallDurationMillis());
        assertEquals(0.8, config.slowCallRateThreshold(), 1e-9);
        assertEquals(0, config.consecutiveFailures(), "zero switches the streak rule off");
    }

    @Test
    void savingRetunesAClosedBreakerAndLeavesAnOpenOneAlone() {
        var closed = "zz-breaker-retune-closed";
        var open = "zz-breaker-retune-open";
        configure(closed, open);
        try {
            var retuned = LlmResilience.breakerFor(closed);
            retuned.recordFailure();
            LlmResilience.breakerFor(open).trip();

            withKeys(Map.of("llm.breaker.window", "13"), () -> {
                LlmResilience.applyConfig();
                return null;
            });

            assertSame(retuned, LlmResilience.breakerFor(closed), "a call in flight reports to this instance");
            assertEquals(13, retuned.config().windowSize());
            assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 0, 0, 0, null), retuned.stats());
            var kept = LlmResilience.breakerFor(open);
            assertEquals(CircuitBreaker.State.OPEN, kept.state(), "a settings save must not silently close an open breaker");
            assertEquals(10, kept.config().windowSize());
        } finally {
            unconfigure(closed, open);
        }
    }

    @Test
    void aCallInFlightWhileTheTuningIsSavedStillCountsAgainstItsProvider() {
        var name = "jf1120-in-flight";
        configure(name);
        try {
            assertThrows(LlmException.ServerError.class, () -> LlmResilience.guard(name, () -> {
                withKeys(Map.of("llm.breaker.window", "13"), () -> {
                    LlmResilience.applyConfig();
                    return null;
                });
                throw new LlmException.ServerError("down");
            }));
            assertEquals(1, LlmResilience.breakerFor(name).stats().failures());

            IntStream.range(0, 2).forEach(_ -> failingChat(name, new Canned(200, GARBAGE_BODY)));
            assertEquals(CircuitBreaker.State.OPEN, LlmResilience.breakerFor(name).state(),
                    "three failures in a row open it, the one the save overlapped included");
        } finally {
            unconfigure(name);
        }
    }

    @Test
    void aWindowOverTenThousandCallsIsRefusedOnWrite() {
        var refusal = "llm.breaker.window must be a whole number from 1 to 10000.";

        assertNull(LlmResilience.rejectionFor("llm.breaker.window", "10000"));
        assertEquals(refusal, LlmResilience.rejectionFor("llm.breaker.window", "10001"));
        assertEquals(refusal, LlmResilience.rejectionFor("llm.breaker.window", "0"));

        assertEquals(refusal, ConfigService.setWithSideEffects("llm.breaker.window", "10001"));
        assertNull(ConfigService.get("llm.breaker.window"), "a refused value is not stored");
    }

    @Test
    void aStoredWindowOutsideItsBoundsIsReadAsTheNearerBound() {
        assertEquals(10_000, windowReadFrom("2147483647"));
        assertEquals(10_000, windowReadFrom("10001"));
        assertEquals(10_000, windowReadFrom("10000"));
        assertEquals(1, windowReadFrom("0"));
    }

    @Test
    void aProviderAnswersUnderAStoredWindowTooLargeToAllocate() {
        var name = "jf1120-huge-window";
        try {
            withKeys(Map.of("llm.breaker.window", "2147483647"), () -> {
                chat(name, new Canned(200, GOOD_BODY));
                return null;
            });

            var breaker = LlmResilience.breakerFor(name);
            assertEquals(10_000, breaker.config().windowSize());
            assertEquals(1, breaker.stats().samples());
        } finally {
            forget(name);
        }
    }

    @Test
    void minCallsAboveTheWindowAreRefusedOnWrite() {
        assertNull(LlmResilience.rejectionFor("llm.breaker.min-calls", "10"), "the window's default");
        assertEquals("llm.breaker.min-calls must be at most llm.breaker.window, which is 10.",
                ConfigService.setWithSideEffects("llm.breaker.min-calls", "11"));
        assertNull(ConfigService.get("llm.breaker.min-calls"), "a refused value is not stored");

        withKeys(Map.of("llm.breaker.window", "20"), () -> {
            assertNull(LlmResilience.rejectionFor("llm.breaker.min-calls", "20"));
            assertEquals("llm.breaker.min-calls must be at most llm.breaker.window, which is 20.",
                    LlmResilience.rejectionFor("llm.breaker.min-calls", "21"));
            return null;
        });
    }

    @Test
    void aWindowBelowMinCallsIsRefusedOnWrite() {
        assertNull(LlmResilience.rejectionFor("llm.breaker.window", "3"), "the default of min-calls");
        assertEquals("llm.breaker.window must be at least llm.breaker.min-calls, which is 3. Lower that first.",
                ConfigService.setWithSideEffects("llm.breaker.window", "2"));
        assertNull(ConfigService.get("llm.breaker.window"), "a refused value is not stored");

        withKeys(Map.of("llm.breaker.min-calls", "7"), () -> {
            assertNull(LlmResilience.rejectionFor("llm.breaker.window", "7"));
            assertEquals("llm.breaker.window must be at least llm.breaker.min-calls, which is 7. Lower that first.",
                    LlmResilience.rejectionFor("llm.breaker.window", "6"));
            return null;
        });
    }

    @Test
    void aStoredMinCallsAboveTheWindowStillLetsTheFailureRateOpenTheBreaker() {
        var name = "jf1661-min-above-window";
        try {
            withKeys(Map.of("llm.breaker.window", "4", "llm.breaker.min-calls", "999",
                    "llm.breaker.consecutive-failures", "0"), () -> LlmResilience.breakerFor(name));
            var breaker = LlmResilience.breakerFor(name);

            IntStream.range(0, 3).forEach(_ -> breaker.recordFailure());
            assertEquals(CircuitBreaker.State.CLOSED, breaker.state(), "the window is not full yet");
            breaker.recordFailure();
            assertEquals(CircuitBreaker.State.OPEN, breaker.state());
            assertEquals(CircuitBreaker.Reason.FAILURE_RATE, breaker.stats().reason());
        } finally {
            forget(name);
        }
    }

    @Test
    void breakerSettingsAreBoundedOnWrite() {
        assertNotNull(LlmResilience.rejectionFor("llm.breaker.failure-rate", "0"));
        assertNull(LlmResilience.rejectionFor("llm.breaker.failure-rate", "100"));
        assertNotNull(LlmResilience.rejectionFor("llm.breaker.failure-rate", "101"));
        assertNull(LlmResilience.rejectionFor("llm.breaker.slow-rate", "0"), "0 turns slow-call detection off");
        assertNotNull(LlmResilience.rejectionFor("llm.breaker.window", "0"));
        assertNull(LlmResilience.rejectionFor("llm.breaker.first-chunk-seconds", "0"), "0 never abandons a stream");
        assertNotNull(LlmResilience.rejectionFor("llm.breaker.wait-seconds", "soon"));
    }

    private static int windowReadFrom(String stored) {
        return withKeys(Map.of("llm.breaker.window", stored), LlmResilience::config).windowSize();
    }

    /** The registry lists a provider, and so a save re-tunes it, only once both its baseUrl and apiKey are set. */
    private static void configure(String... names) {
        for (var name : names) {
            ConfigService.set("provider." + name + ".baseUrl", UNROUTABLE);
            ConfigService.set("provider." + name + ".apiKey", "k");
        }
        ProviderRegistry.refresh();
    }

    private static void unconfigure(String... names) {
        for (var name : names) {
            forget(name);
            ConfigService.delete("provider." + name + ".baseUrl");
            ConfigService.delete("provider." + name + ".apiKey");
        }
        ProviderRegistry.refresh();
    }

    private static CircuitBreaker breakerWith(String providerName, Map<String, String> keys) {
        return withKeys(keys, () -> LlmResilience.breakerFor(providerName));
    }

    /**
     * Run {@code body} with {@code keys} set in the config table, which outlives the class, so the
     * window is one read and the values are chosen to be harmless: a breaker some other thread
     * happened to mint inside it would only be tuned never to open.
     */
    private static <T> T withKeys(Map<String, String> keys, Supplier<T> body) {
        keys.forEach(ConfigService::set);
        try {
            return body.get();
        } finally {
            keys.keySet().forEach(ConfigService::delete);
        }
    }
}
