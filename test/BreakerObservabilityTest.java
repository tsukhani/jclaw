import io.opentelemetry.sdk.metrics.data.MetricData;
import llm.LlmProvider;
import llm.LlmProvider.LlmException;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ProviderConfig;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.BreakerAlarms;
import services.EventLogger;
import services.telemetry.BreakerMetrics;
import services.telemetry.OtelRuntime;
import utils.CircuitBreaker;
import utils.CircuitBreakers;
import utils.HttpFactories;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

/**
 * JCLAW-1170: a breaker's state change is the thing worth alarming on, and an operator's
 * decision must never read back as the subsystem failing by itself.
 *
 * <p>Every test mints its own breaker name and removes it afterwards — the registry is
 * process-global and outlives the test.
 */
class BreakerObservabilityTest extends UnitTest {

    private static final String PRIMARY_URL = "http://primary.invalid/v1";
    private static final String SECONDARY_URL = "http://secondary.invalid/v1";

    private static final String GOOD_BODY = """
            {"id":"r1","model":"m","choices":[{"index":0,\
            "message":{"role":"assistant","content":"secondary answered"},"finish_reason":"stop"}]}""";

    /** Answers every request with one canned 200, recording the host of each request that reached the wire. */
    private static final class Canned implements Interceptor {
        private final List<String> hosts = new CopyOnWriteArrayList<>();

        @Override public Response intercept(Chain chain) {
            hosts.add(chain.request().url().host());
            return new Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("canned")
                    .body(ResponseBody.create(GOOD_BODY, null))
                    .build();
        }
    }

    private static CircuitBreaker.Transition transition(CircuitBreaker.State to, CircuitBreaker.Reason reason,
                                                        int samples, int failures, int slowCalls) {
        return new CircuitBreaker.Transition(CircuitBreaker.State.CLOSED, to,
                reason, new CircuitBreaker.Stats(to, samples, failures, slowCalls, reason));
    }

    private static void forget(String providerName) {
        CircuitBreakers.remove(LlmResilience.breakerName(providerName));
    }

    private static List<String> transitionAttributes(Collection<MetricData> metrics, String breaker) {
        return metrics.stream()
                .filter(m -> m.getName().equals(BreakerMetrics.TRANSITIONS))
                .flatMap(m -> m.getLongSumData().getPoints().stream())
                .filter(p -> breaker.equals(p.getAttributes().get(BreakerMetrics.BREAKER)))
                .map(p -> p.getAttributes().get(BreakerMetrics.STATE)
                        + "/" + p.getAttributes().get(BreakerMetrics.REASON))
                .sorted()
                .toList();
    }

    @Test
    void anOperatorsTripReadsAsADecisionAndAnAutonomousOneAsEvidence() {
        var forced = BreakerAlarms.describe("LLM provider 'acme'",
                transition(CircuitBreaker.State.OPEN, CircuitBreaker.Reason.MANUAL_TRIP, 0, 0, 0));
        assertTrue(forced.contains("isolated by the operator"), forced);
        assertFalse(forced.contains("failed"),
                () -> "an operator's isolation must not report a failure count: " + forced);

        var autonomous = BreakerAlarms.describe("LLM provider 'acme'",
                transition(CircuitBreaker.State.OPEN, CircuitBreaker.Reason.FAILURE_RATE, 20, 12, 0));
        assertTrue(autonomous.contains("tripped on FAILURE_RATE"), autonomous);
        assertTrue(autonomous.contains("12 of the last 20"), autonomous);
        assertFalse(autonomous.contains("operator"), autonomous);
    }

    @Test
    void anOperatorsResetReadsAsADecisionAndARecoveryAsEvidence() {
        assertTrue(BreakerAlarms.describe("MCP server 'files'",
                        transition(CircuitBreaker.State.CLOSED, CircuitBreaker.Reason.MANUAL_RESET, 0, 0, 0))
                .contains("restored by the operator"));
        assertTrue(BreakerAlarms.describe("MCP server 'files'",
                        transition(CircuitBreaker.State.CLOSED, CircuitBreaker.Reason.PROBE_SUCCEEDED, 0, 0, 0))
                .contains("its probes succeeded"));
    }

    @Test
    void aReconnectReadsAsTheServerReconnectingNotAsTheOperatorsRestore() {
        assertEquals("MCP server 'files' reconnected: calls to it are allowed again",
                BreakerAlarms.describe("MCP server 'files'",
                        transition(CircuitBreaker.State.CLOSED, CircuitBreaker.Reason.RECONNECTED, 0, 0, 0)));
    }

    @Test
    void aCloseForAnyOtherReasonClaimsNeitherProbesNorAReconnect() {
        assertEquals("MCP server 'files' closed: calls to it are allowed again",
                BreakerAlarms.describe("MCP server 'files'",
                        transition(CircuitBreaker.State.CLOSED, CircuitBreaker.Reason.COOLDOWN_ELAPSED, 0, 0, 0)));
    }

    @Test
    void aReconnectIsLoggedAsALineOfItsOwn() {
        var name = "jf1077-log-" + System.nanoTime();
        var breaker = new CircuitBreaker(CircuitBreaker.Config.of(1, 1.0, 1, 60_000L));
        breaker.recordFailure();
        breaker.setTransitionListener(BreakerAlarms.listener(name, "MCP server '" + name + "'"));

        var events = EventLogger.captureForTest(breaker::reconnected);

        assertEquals(List.of("INFO MCP server '" + name + "' reconnected: calls to it are allowed again"),
                events.stream().filter(e -> e.category().equals(BreakerAlarms.CATEGORY))
                        .map(e -> e.level() + " " + e.message()).toList());
    }

    @Test
    void aProbeWindowIsAlarmedToo() {
        // The half-open window is the one an operator most needs to see: the breaker is about
        // to decide, on three calls, whether the outage continues for another cooldown.
        assertTrue(BreakerAlarms.describe("LLM provider 'acme'",
                        transition(CircuitBreaker.State.HALF_OPEN, CircuitBreaker.Reason.COOLDOWN_ELAPSED, 0, 0, 0))
                .contains("being probed"));
    }

    @Test
    void everyStateChangeReachesTheMetricExporter() {
        var name = "jclaw1170-metric-" + System.nanoTime();
        var breaker = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 0L));
        breaker.setTransitionListener(BreakerAlarms.listener(name, "LLM provider 'acme'"));
        TelemetryDefaults.reset();
        try {
            OtelRuntime.init();
            var metrics = OtelRuntime.captureMetricsForTest(() -> {
                breaker.trip();
                breaker.allowRequest();   // the cooldown is zero, so this is the half-open move
                breaker.recordSuccess();
                breaker.recordFailure();
            });
            assertEquals(
                    List.of("CLOSED/PROBE_SUCCEEDED", "HALF_OPEN/COOLDOWN_ELAPSED",
                            "OPEN/FAILURE_RATE", "OPEN/MANUAL_TRIP"),
                    transitionAttributes(metrics, name),
                    "each state change is its own series, so an alarm can key on OPEN alone");
        } finally {
            TelemetryDefaults.reset();
        }
    }

    @Test
    void withExportOffAStateChangeRecordsNoPoint() {
        var name = "jclaw1170-metric-off-" + System.nanoTime();
        var breaker = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 60_000L));
        breaker.setTransitionListener(BreakerAlarms.listener(name, "LLM provider 'acme'"));
        TelemetryDefaults.reset();
        try {
            OtelRuntime.init();
            breaker.trip();
            assertTrue(transitionAttributes(OtelRuntime.captureMetricsForTest(() -> { }), name).isEmpty(),
                    "the disabled cost must stay one volatile read");
        } finally {
            TelemetryDefaults.reset();
        }
    }

    @Test
    void anIsolatedProviderFailsWithADistinctExceptionFromOneThatBroke() {
        var isolated = "jclaw1170-isolated";
        var broken = "jclaw1170-broken";
        try {
            LlmResilience.breakerFor(isolated).trip();
            assertInstanceOf(LlmException.ManuallyIsolated.class,
                    LlmResilience.openBreakerFailure(isolated),
                    "an operator's decision must not surface as the provider having failed");

            var breaker = LlmResilience.breakerFor(broken);
            IntStream.range(0, 20).forEach(_ -> breaker.recordFailure());
            assertEquals(CircuitBreaker.State.OPEN, breaker.state());
            var failure = LlmResilience.openBreakerFailure(broken);
            assertInstanceOf(LlmException.ServerError.class, failure);
            assertFalse(failure instanceof LlmException.ManuallyIsolated,
                    "the breaker tripped on its own evidence, so nothing may blame the operator");
        } finally {
            forget(isolated);
            forget(broken);
        }
    }

    @Test
    void anIsolatedPrimaryStillReachesTheSecondary() {
        // The drill this story asked for as a scheduled job, run as a test instead: the
        // failover path is what an isolated primary must exercise, and asserting it here costs
        // nothing where a synthetic model call would cost tokens on every scheduled tick.
        var primaryName = "jclaw1170-failover-primary";
        var secondaryName = "jclaw1170-failover-secondary";
        try {
            LlmResilience.breakerFor(primaryName).trip();

            var transport = new Canned();
            var client = new OkHttpClient.Builder().addInterceptor(transport).build();
            var response = HttpFactories.callWith(client, () -> LlmProvider.chatWithFailover(
                    LlmProvider.forConfig(new ProviderConfig(primaryName, PRIMARY_URL, "k", List.of())),
                    new LlmProvider.Fallback(
                            LlmProvider.forConfig(new ProviderConfig(secondaryName, SECONDARY_URL, "k", List.of())), "m"),
                    "m", List.of(ChatMessage.user("hi")), List.of(), 16, null, "test"));

            assertEquals(List.of("secondary.invalid"), transport.hosts,
                    "exactly one wire call: the isolated primary never reached it, the secondary did");
            assertEquals("secondary answered", response.choices().getFirst().message().content());
            assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.OPEN, 0, 0, 0, CircuitBreaker.Reason.MANUAL_TRIP),
                    LlmResilience.breakerFor(primaryName).stats(), "the primary stays isolated");
            assertEquals(CircuitBreaker.State.CLOSED, LlmResilience.breakerFor(secondaryName).state(),
                    "the primary's isolation must not be charged to the provider that covered for it");
        } finally {
            forget(primaryName);
            forget(secondaryName);
        }
    }
}
