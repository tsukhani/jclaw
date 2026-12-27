import mcp.CallToolResult;
import mcp.McpConnectionManager;
import mcp.McpException;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.CircuitBreaker;
import utils.CircuitBreakers;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.stream.IntStream;

/**
 * JCLAW-1168: the per-server tool-call breaker in {@link McpConnectionManager}.
 *
 * <p>Drives {@link McpConnectionManager#guardedCall} directly rather than through a
 * live fixture server: the production tuning waits 30 s before probing, which no test
 * can afford, and the interesting outcomes — a request that times out, a tool that
 * reports its own error — are the ones a fixture server makes hardest to stage.
 */
class McpCircuitBreakerTest extends UnitTest {

    /** Monotonic source under the test's control, so the cooldown needs no sleep. */
    private static final class FakeNanos implements LongSupplier {
        private long nanos;

        @Override
        public long getAsLong() {
            return nanos;
        }

        void advanceMillis(long millis) {
            nanos += millis * 1_000_000L;
        }
    }

    private static final CallToolResult OK = new CallToolResult("ok", false);

    @Test
    void timedOutCallsOpenTheBreakerAndLaterCallsNeverReachTheServer() {
        var breaker = freshBreaker(new FakeNanos());
        driveFailures(breaker, 2, () -> {
            throw new McpException("Request tools/call timed out after PT30S");
        });
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state(), "two timeouts is a minute of a turn");
        driveFailures(breaker, 1, () -> {
            throw new McpException("Request tools/call timed out after PT30S");
        });
        assertEquals(CircuitBreaker.State.OPEN, breaker.state(),
                "the third opens it: a turn rarely makes ten calls to one server, so ten was never reached");

        var invocations = new AtomicInteger();
        assertThrows(McpException.class, () ->
                McpConnectionManager.guardedCall(breaker, "hung", () -> {
                    invocations.incrementAndGet();
                    return OK;
                }));
        assertEquals(0, invocations.get());
    }

    @Test
    void aTransportIoFailureIsServerEvidenceToo() {
        var breaker = freshBreaker(new FakeNanos());
        assertThrows(IOException.class, () -> McpConnectionManager.guardedCall(
                breaker, "hung", () -> { throw new IOException("broken pipe"); }));
        driveFailures(breaker, 9, () -> { throw new IOException("broken pipe"); });
        assertEquals(CircuitBreaker.State.OPEN, breaker.state());
    }

    @Test
    void aToolThatReportsItsOwnErrorIsNotAServerFailure() throws Exception {
        var breaker = freshBreaker(new FakeNanos());
        var errored = new CallToolResult("file not found", true);
        for (int i = 0; i < 20; i++) {
            assertSame(errored, McpConnectionManager.guardedCall(breaker, "healthy", () -> errored));
        }
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
    }

    @Test
    void theBreakerClosesOnceBothHalfOpenProbesSucceed() throws Exception {
        var nanos = new FakeNanos();
        var breaker = freshBreaker(nanos);
        driveFailures(breaker, 10, () -> { throw new McpException("hung"); });
        assertEquals(CircuitBreaker.State.OPEN, breaker.state());

        nanos.advanceMillis(29_999);
        assertThrows(McpException.class,
                () -> McpConnectionManager.guardedCall(breaker, "hung", () -> OK));

        nanos.advanceMillis(1);
        McpConnectionManager.guardedCall(breaker, "hung", () -> OK);
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.state());  // two probes are configured
        McpConnectionManager.guardedCall(breaker, "hung", () -> OK);
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
    }

    @Test
    void anUnclassifiedProbeFailureHandsItsPermitBack() throws Exception {
        var nanos = new FakeNanos();
        var breaker = freshBreaker(nanos);
        driveFailures(breaker, 3, () -> { throw new McpException("hung"); });
        nanos.advanceMillis(30_000);

        // JCLAW-1185: a reply that arrived but did not parse is neither of the two exceptions
        // the gate classifies. Before the fix its permit stayed out, and with two permits the
        // breaker could gather at most one success — never the two it needs to close.
        assertThrows(IllegalStateException.class, () -> McpConnectionManager.guardedCall(
                breaker, "hung", () -> { throw new IllegalStateException("unparseable result"); }));
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.state());

        McpConnectionManager.guardedCall(breaker, "hung", () -> OK);
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state(),
                "the server answered the first probe, so it counted as one; the second closes it");
    }

    @Test
    void failedListingsLeaveAHalfOpenBreakerHalfOpenAndTakeNoProbePermit() throws Exception {
        var nanos = new FakeNanos();
        var breaker = freshBreaker(nanos);
        driveFailures(breaker, 3, () -> { throw new McpException("hung"); });
        nanos.advanceMillis(30_000);
        McpConnectionManager.guardedCall(breaker, "hung", () -> OK);
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.state());
        var before = breaker.stats();

        IntStream.range(0, 2).forEach(_ -> assertThrows(McpException.class,
                () -> McpConnectionManager.listingCall(breaker, "hung", () -> {
                    throw new McpException("resources/list failed");
                })));
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.state());
        assertEquals(before, breaker.stats(), "a listing records nothing");

        McpConnectionManager.guardedCall(breaker, "hung", () -> OK);
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state(), "the second probe permit was still there");
    }

    @Test
    void successfulListingsBetweenFailedCallsDoNotResetTheStreak() throws Exception {
        var breaker = freshBreaker(new FakeNanos());
        for (int i = 0; i < 3; i++) {
            driveFailures(breaker, 1, () -> { throw new McpException("hung"); });
            if (i < 2) assertSame(OK, McpConnectionManager.listingCall(breaker, "hung", () -> OK));
        }
        assertEquals(CircuitBreaker.State.OPEN, breaker.state());

        var invocations = new AtomicInteger();
        var refused = assertThrows(McpException.class, () -> McpConnectionManager.listingCall(breaker, "hung", () -> {
            invocations.incrementAndGet();
            return OK;
        }));
        assertEquals("MCP server 'hung' is failing fast: too many recent tool-call failures", refused.getMessage());
        assertEquals(0, invocations.get(), "an open breaker refuses the listing before it is sent");
    }

    @Test
    void aListingAfterTheCooldownRunsAndLeavesTheBreakerAsItWas() throws Exception {
        var nanos = new FakeNanos();
        var breaker = freshBreaker(nanos);
        driveFailures(breaker, 3, () -> { throw new McpException("hung"); });
        nanos.advanceMillis(29_999);
        assertThrows(McpException.class, () -> McpConnectionManager.listingCall(breaker, "hung", () -> OK));

        nanos.advanceMillis(1);
        var before = breaker.stats();
        assertSame(OK, McpConnectionManager.listingCall(breaker, "hung", () -> OK));
        assertEquals(CircuitBreaker.State.OPEN, breaker.state(), "a listing moves no state, so a call still probes");
        assertEquals(before, breaker.stats());
    }

    private static McpConnectionManager.McpCall<CallToolResult> notFound() {
        return () -> { throw new McpException.ResourceNotFound(-32602, "x://nope"); };
    }

    @Test
    void aNotFoundReadRecordsASuccessBetweenFailures() {
        var breaker = freshBreaker(new FakeNanos());
        driveFailures(breaker, 2, () -> { throw new McpException("hung"); });
        // Four, not one: three failures in four calls would open it on the 50% failure rate alone.
        IntStream.range(0, 4).forEach(_ -> assertThrows(McpException.ResourceNotFound.class,
                () -> McpConnectionManager.guardedCall(breaker, "srv", notFound())));
        driveFailures(breaker, 1, () -> { throw new McpException("hung"); });
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 7, 3, 0, null), breaker.stats(),
                "each not-found is a sample, and none is a failure, so no streak of three formed");
    }

    @Test
    void aNotFoundReadAsAHalfOpenProbeCountsTowardClosingTheBreaker() throws Exception {
        var nanos = new FakeNanos();
        var breaker = freshBreaker(nanos);
        driveFailures(breaker, 3, () -> { throw new McpException("hung"); });
        nanos.advanceMillis(30_000);
        assertThrows(McpException.ResourceNotFound.class, () -> McpConnectionManager.guardedCall(breaker, "srv", notFound()));
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.state());
        McpConnectionManager.guardedCall(breaker, "srv", () -> OK);
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
    }

    @Test
    void aManualTripIsReportedAsTheOperatorsDecision() {
        var breaker = freshBreaker(new FakeNanos());
        breaker.trip();

        var isolated = assertThrows(McpException.ManuallyIsolated.class,
                () -> McpConnectionManager.guardedCall(breaker, "github", () -> OK));
        assertEquals("MCP server 'github' was isolated by the operator: not calling it until it is restored",
                isolated.getMessage());

        // The distinction lasts as long as the trip does: opened on evidence, it says so.
        breaker.reset();
        driveFailures(breaker, 3, () -> { throw new McpException("hung"); });
        var tripped = assertThrows(McpException.class,
                () -> McpConnectionManager.guardedCall(breaker, "github", () -> OK));
        assertFalse(tripped instanceof McpException.ManuallyIsolated);
        assertEquals("MCP server 'github' is failing fast: too many recent tool-call failures", tripped.getMessage());
    }

    @Test
    void aReconnectClearsAnAutonomousOpenButNotAnOperatorsTrip() {
        var breaker = freshBreaker(new FakeNanos());
        driveFailures(breaker, 3, () -> { throw new McpException("hung"); });
        assertEquals(CircuitBreaker.State.OPEN, breaker.state());
        McpConnectionManager.clearUnlessIsolated(breaker);
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state(),
                "the dead client's failures are no evidence about the fresh one");
        assertEquals(CircuitBreaker.Reason.RECONNECTED, breaker.stats().reason(),
                "a reconnect is the server's doing, not the operator's restore");
        assertEquals(0, breaker.stats().samples());

        breaker.trip();
        McpConnectionManager.clearUnlessIsolated(breaker);
        assertEquals(CircuitBreaker.State.OPEN, breaker.state(), "the operator's trip is the operator's to lift");
        assertEquals(CircuitBreaker.Reason.MANUAL_TRIP, breaker.stats().reason());
    }

    @Test
    void aReconnectClosesABreakerThatIsProbingAsReconnected() {
        var nanos = new FakeNanos();
        var breaker = freshBreaker(nanos);
        driveFailures(breaker, 3, () -> { throw new McpException("hung"); });
        nanos.advanceMillis(McpConnectionManager.BREAKER_CONFIG.cooldownMillis());
        assertTrue(breaker.allowRequest());
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.state());

        McpConnectionManager.clearUnlessIsolated(breaker);

        assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
        assertEquals(CircuitBreaker.Reason.RECONNECTED, breaker.stats().reason());
    }

    @Test
    void anIsolationOutlastsAReconnectForItsCooldownAndOnceProbingIsClosedByOne() {
        var nanos = new FakeNanos();
        var breaker = freshBreaker(nanos);
        breaker.trip();
        var cooldown = McpConnectionManager.BREAKER_CONFIG.cooldownMillis();

        nanos.advanceMillis(cooldown - 1);
        McpConnectionManager.clearUnlessIsolated(breaker);
        assertEquals(CircuitBreaker.State.OPEN, breaker.state(), "a millisecond before the cooldown ends");
        assertEquals(CircuitBreaker.Reason.MANUAL_TRIP, breaker.stats().reason());

        nanos.advanceMillis(1);
        McpConnectionManager.clearUnlessIsolated(breaker);
        assertEquals(CircuitBreaker.Reason.MANUAL_TRIP, breaker.stats().reason(),
                "the cooldown is over, but no call has moved the breaker to probing yet");

        assertTrue(breaker.allowRequest());
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.state());
        assertEquals(CircuitBreaker.Reason.COOLDOWN_ELAPSED, breaker.stats().reason());
        McpConnectionManager.clearUnlessIsolated(breaker);
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
        assertEquals(CircuitBreaker.Reason.RECONNECTED, breaker.stats().reason());
    }

    @Test
    void callsToTheReplacedClientThatFailAfterAReconnectLeaveTheFreshBreakerClosedAndEmpty() throws Exception {
        var breaker = freshBreaker(new FakeNanos());
        var seen = new ArrayList<CircuitBreaker.Transition>();
        breaker.setTransitionListener(seen::add);
        // As many as the streak that would reopen it, were they counted.
        var inFlight = McpConnectionManager.BREAKER_CONFIG.consecutiveFailures();
        var calls = new ArrayList<HeldCall>();
        for (int i = 0; i < inFlight; i++) {
            calls.add(hold(breaker, () -> { throw new McpException("Request tools/call timed out after PT30S"); }));
        }
        driveFailures(breaker, inFlight, () -> { throw new McpException("hung"); });
        assertEquals(CircuitBreaker.State.OPEN, breaker.state());

        McpConnectionManager.clearUnlessIsolated(breaker);
        for (var call : calls) {
            assertInstanceOf(McpException.class, call.finish(), "each late call failed back to its caller");
        }

        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 0, 0, 0, CircuitBreaker.Reason.RECONNECTED),
                breaker.stats(), "the replaced client's failures say nothing about the fresh one");
        assertEquals(List.of(CircuitBreaker.Reason.CONSECUTIVE_FAILURES, CircuitBreaker.Reason.RECONNECTED),
                seen.stream().map(CircuitBreaker.Transition::reason).toList(), "nothing reopened it, so no alert");
    }

    @Test
    void callsToTheReplacedClientThatAnswerAfterAReconnectAreNeitherSamplesNorHeard() throws Exception {
        var nanos = new FakeNanos();
        var breaker = freshBreaker(nanos);
        var heard = new AtomicInteger();
        breaker.setSuccessListener(heard::incrementAndGet);
        var answers = List.of(hold(breaker, () -> OK), hold(breaker, () -> OK));
        var notFound = hold(breaker, notFound());
        driveFailures(breaker, McpConnectionManager.BREAKER_CONFIG.consecutiveFailures(),
                () -> { throw new McpException("hung"); });
        nanos.advanceMillis(McpConnectionManager.BREAKER_CONFIG.cooldownMillis());
        var probe = hold(breaker, () -> { throw new IllegalStateException("unparseable result"); });
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.state());

        McpConnectionManager.clearUnlessIsolated(breaker);

        for (var answer : answers) assertSame(OK, answer.finish());
        assertNothingCounted(breaker, heard, "a success on the replaced client");
        assertInstanceOf(McpException.ResourceNotFound.class, notFound.finish());
        assertNothingCounted(breaker, heard, "a not-found on the replaced client");
        assertInstanceOf(IllegalStateException.class, probe.finish());
        assertNothingCounted(breaker, heard, "the permit hand-back of a probe the reconnect ended");
    }

    @Test
    void aReconnectMovesNoBreakerThatIsAlreadyClosed() {
        var breaker = freshBreaker(new FakeNanos());
        var seen = new ArrayList<CircuitBreaker.Transition>();
        breaker.setTransitionListener(seen::add);

        McpConnectionManager.clearUnlessIsolated(breaker);

        assertEquals(List.of(), seen);
        assertNull(breaker.stats().reason(), "a breaker that never moved has no reason");
    }

    @Test
    void oneServersBreakerLeavesEveryOtherServerAlone() throws Exception {
        // The registry outlives the class — own these names, then drop them.
        var broken = "McpCircuitBreakerTest-broken";
        var healthy = "McpCircuitBreakerTest-healthy";
        try {
            var brokenBreaker = McpConnectionManager.breaker(broken);
            var healthyBreaker = McpConnectionManager.breaker(healthy);
            assertNotSame(brokenBreaker, healthyBreaker);
            assertSame(brokenBreaker, McpConnectionManager.breaker(broken));

            brokenBreaker.trip();
            assertEquals(CircuitBreaker.State.OPEN, brokenBreaker.state());
            assertEquals(CircuitBreaker.State.CLOSED, healthyBreaker.state());

            assertThrows(McpException.class,
                    () -> McpConnectionManager.guardedCall(brokenBreaker, broken, () -> OK));
            assertSame(OK, McpConnectionManager.guardedCall(healthyBreaker, healthy, () -> OK));
        } finally {
            CircuitBreakers.remove("mcp:" + broken);
            CircuitBreakers.remove("mcp:" + healthy);
        }
    }

    @Test
    void theBreakerIsRegisteredUnderTheServerNameWithTheTicketsTuning() {
        var name = "McpCircuitBreakerTest-lifecycle";
        try {
            var config = McpConnectionManager.breaker(name).config();
            assertTrue(CircuitBreakers.find("mcp:" + name).isPresent());
            assertEquals(10, config.windowSize());
            assertEquals(3, config.minVolume());
            assertEquals(30_000L, config.cooldownMillis());
            assertEquals(2, config.halfOpenPermits());
            assertEquals(3, config.consecutiveFailures());
        } finally {
            // What McpConnectionManager.stop() does when a server is deleted or reconfigured.
            assertTrue(CircuitBreakers.remove("mcp:" + name));
        }
        assertTrue(CircuitBreakers.find("mcp:" + name).isEmpty());
    }

    /** A call through the gate on a thread of its own, held between its admission and its reply. */
    private record HeldCall(Thread thread, CountDownLatch release, AtomicReference<Object> outcome) {

        /** Lets the call reply and returns what the gate returned or threw. */
        Object finish() throws InterruptedException {
            release.countDown();
            thread.join(10_000);
            return outcome.get();
        }
    }

    private static HeldCall hold(CircuitBreaker breaker, McpConnectionManager.McpCall<CallToolResult> reply)
            throws InterruptedException {
        var admitted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var outcome = new AtomicReference<Object>();
        var thread = Thread.ofPlatform().start(() -> {
            try {
                outcome.set(McpConnectionManager.guardedCall(breaker, "srv", () -> {
                    admitted.countDown();
                    awaitRelease(release);
                    return reply.invoke();
                }));
            } catch (IOException | RuntimeException e) {
                outcome.set(e);
            }
        });
        assertTrue(admitted.await(10, TimeUnit.SECONDS), "the breaker admitted the call");
        return new HeldCall(thread, release, outcome);
    }

    private static void awaitRelease(CountDownLatch release) throws McpException {
        try {
            if (!release.await(10, TimeUnit.SECONDS)) throw new McpException("the test never released the call");
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static void assertNothingCounted(CircuitBreaker breaker, AtomicInteger heard, String report) {
        assertAll(report,
                () -> assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 0, 0, 0,
                        CircuitBreaker.Reason.RECONNECTED), breaker.stats(), "no sample"),
                () -> assertEquals(0, heard.get(), "no success heard"));
    }

    private static CircuitBreaker freshBreaker(FakeNanos nanos) {
        return new CircuitBreaker(McpConnectionManager.BREAKER_CONFIG, nanos);
    }

    private static void driveFailures(CircuitBreaker breaker, int times, McpConnectionManager.McpCall<?> failing) {
        IntStream.range(0, times).forEach(_ -> assertThrows(Exception.class,
                () -> McpConnectionManager.guardedCall(breaker, "hung", failing)));
    }
}
