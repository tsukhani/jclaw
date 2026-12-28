import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.EventLogger;
import utils.CircuitBreaker;
import utils.CircuitBreakers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.stream.IntStream;

class CircuitBreakerTest extends UnitTest {

    /** Monotonic source under the test's control, so a cooldown needs no {@code Thread.sleep}. */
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

    @Test
    void startsClosedAndAllows() {
        var cb = new CircuitBreaker(10, 0.5, 4, 1000);
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
        assertTrue(cb.allowRequest());
    }

    @Test
    void staysClosedBelowMinVolume() {
        var cb = new CircuitBreaker(10, 0.5, 4, 1000);
        cb.recordFailure();
        cb.recordFailure();
        cb.recordFailure();  // 3 failures, minVolume 4 → rate not yet evaluated
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
    }

    @Test
    void tripsOpenWhenFailureRateExceedsThreshold() {
        var cb = new CircuitBreaker(10, 0.5, 4, 60_000);
        cb.recordFailure();
        cb.recordFailure();
        cb.recordSuccess();
        cb.recordFailure();  // 3 fail / 4 total = 0.75 >= 0.5, minVolume met → OPEN
        assertEquals(CircuitBreaker.State.OPEN, cb.state());
        assertFalse(cb.allowRequest());  // cooldown not elapsed
    }

    @Test
    void halfOpenProbeSuccessCloses() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(2, 0.5, 1, 1), nanos);  // 1ms cooldown
        cb.recordFailure();   // 1/1 = 1.0 >= 0.5, minVolume 1 → OPEN
        assertEquals(CircuitBreaker.State.OPEN, cb.state());
        nanos.advanceMillis(1);
        assertTrue(cb.allowRequest());  // → HALF_OPEN, admits one probe
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.state());
        cb.recordSuccess();   // probe ok → CLOSED, history cleared
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
        assertTrue(cb.allowRequest());
    }

    @Test
    void halfOpenProbeFailureReopens() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(2, 0.5, 1, 1), nanos);
        cb.recordFailure();
        nanos.advanceMillis(1);
        assertTrue(cb.allowRequest());  // HALF_OPEN
        cb.recordFailure();             // probe failed → OPEN again
        assertEquals(CircuitBreaker.State.OPEN, cb.state());
    }

    @Test
    void theLegacyConstructorKeepsOneProbeAndNoSlowCallDetection() {
        var cb = new CircuitBreaker(20, 0.5, 5, 30_000L);
        assertEquals(1, cb.config().halfOpenPermits());
        assertFalse(cb.config().slowCallsEnabled());
        assertEquals(0, cb.config().consecutiveFailures());
    }

    // --- consecutive failures -----------------------------------------------

    @Test
    void aStreakOpensTheBreakerWhileTheRateIsStillBelowThreshold() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(100, 0.5, 100, 60_000).withConsecutiveFailures(3));
        IntStream.range(0, 50).forEach(_ -> cb.recordSuccess());
        cb.recordFailure();
        cb.recordFailure();
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());

        cb.recordFailure();  // 3 in a row; 3/53 is nowhere near 0.5 and minVolume is unmet
        var stats = cb.stats();
        assertEquals(CircuitBreaker.State.OPEN, stats.state());
        assertEquals(CircuitBreaker.Reason.CONSECUTIVE_FAILURES, stats.reason());
    }

    @Test
    void aSuccessOrASlowCallBreaksTheStreak() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(100, 0.5, 100, 60_000)
                .withConsecutiveFailures(3).withSlowCalls(1_000L, 0.9));
        cb.recordFailure();
        cb.recordFailure();
        cb.recordSuccess();
        cb.recordFailure();
        cb.recordFailure();
        cb.recordSuccess(5_000L);  // slow, but it answered
        cb.recordFailure();
        cb.recordFailure();
        assertEquals(CircuitBreaker.State.CLOSED, cb.state(), "never three failures back to back");
    }

    // --- probe windows (JCLAW-1186) ------------------------------------------

    @Test
    void aProbeFromAnEarlierWindowNeitherClosesNorReopensTheCurrentOne() {
        var nanos = new FakeNanos();
        var cb = openedBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 1_000).withHalfOpenPermits(2), nanos);
        nanos.advanceMillis(1_000);
        var a = cb.admit();
        var b = cb.admit();
        assertTrue(a.probe() && b.probe());
        cb.recordFailure(b.probeWindow());   // re-opens it while A is still out
        assertEquals(CircuitBreaker.State.OPEN, cb.state());

        nanos.advanceMillis(1_000);
        var c = cb.admit();
        assertTrue(c.probe());
        assertNotEquals(a.probeWindow(), c.probeWindow(), "a fresh HALF_OPEN window has a fresh stamp");

        // A's outcome lands now — with the MCP tuning the cooldown equals the request timeout,
        // so this is reachable. It is evidence about the server, not about this window's probes.
        cb.recordSuccess(0L, a.probeWindow());
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.state(), "a stale success does not close it");
        cb.recordFailure(a.probeWindow());
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.state(), "a stale failure does not re-open it");

        cb.recordSuccess(0L, c.probeWindow());
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.state(), "one of two permits has reported");
        var d = cb.admit();
        assertTrue(d.allowed(), "the stale reports consumed none of this window's permits");
        cb.recordSuccess(0L, d.probeWindow());
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
    }

    @Test
    void aCallAdmittedWhileClosedIsNotAProbeWhenItReportsDuringHalfOpen() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 1_000), nanos);
        var early = cb.admit();
        assertFalse(early.probe());
        cb.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, cb.state());

        nanos.advanceMillis(1_000);
        var probe = cb.admit();
        assertTrue(probe.probe());
        cb.recordSuccess(0L, early.probeWindow());
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.state(), "the early call's success is not the probe's");
        cb.recordSuccess(0L, probe.probeWindow());
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
    }

    @Test
    void aTokenLessReportStillCountsAgainstTheCurrentWindow() {
        // MemoryAutoCapture and the older tests: allowRequest() and recordSuccess() with no stamp.
        var nanos = new FakeNanos();
        var cb = openedBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 1_000), nanos);
        nanos.advanceMillis(1_000);
        assertTrue(cb.allowRequest());
        cb.recordSuccess();
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
    }

    // --- half-open permits ---------------------------------------------------

    @Test
    void halfOpenAdmitsExactlyThePermittedNumberOfProbes() {
        var nanos = new FakeNanos();
        var cb = openedBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 1_000).withHalfOpenPermits(3), nanos);

        nanos.advanceMillis(1_000);
        assertTrue(cb.allowRequest());   // probe 1, OPEN → HALF_OPEN
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.state());
        assertTrue(cb.allowRequest());   // probe 2
        assertTrue(cb.allowRequest());   // probe 3
        assertFalse(cb.allowRequest());  // permits exhausted while all three are in flight
    }

    @Test
    void halfOpenClosesOnlyAfterEveryProbeSucceeds() {
        var nanos = new FakeNanos();
        var cb = openedBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 1_000).withHalfOpenPermits(3), nanos);

        nanos.advanceMillis(1_000);
        assertTrue(cb.allowRequest());
        assertTrue(cb.allowRequest());
        assertTrue(cb.allowRequest());
        cb.recordSuccess();
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.state());
        cb.recordSuccess();
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.state());
        cb.recordSuccess();
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
    }

    @Test
    void halfOpenReopensOnTheFirstProbeFailure() {
        var nanos = new FakeNanos();
        var cb = openedBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 1_000).withHalfOpenPermits(3), nanos);

        nanos.advanceMillis(1_000);
        assertTrue(cb.allowRequest());
        assertTrue(cb.allowRequest());
        cb.recordSuccess();
        cb.recordFailure();  // one failure re-opens no matter how many probes already passed
        assertEquals(CircuitBreaker.State.OPEN, cb.state());
        assertFalse(cb.allowRequest());  // the cooldown restarted
    }

    // --- slow calls ----------------------------------------------------------

    @Test
    void slowCallsTripIndependentlyOfFailures() {
        var nanos = new FakeNanos();
        // failureRateThreshold 1.0: only an all-failure window could trip on failures.
        var cb = new CircuitBreaker(
                CircuitBreaker.Config.of(4, 1.0, 4, 60_000).withSlowCalls(2_000L, 0.5), nanos);

        cb.recordSuccess(10L);
        cb.recordSuccess(10L);
        cb.recordSuccess(5_000L);
        cb.recordSuccess(5_000L);  // 2 slow / 4 = 0.5 >= 0.5, minVolume met → OPEN

        assertEquals(CircuitBreaker.State.OPEN, cb.state());
        assertEquals(0.0, cb.stats().failureRate(), 0.0);  // tripped on slowness, not failure
        assertEquals(0.5, cb.stats().slowCallRate(), 0.0);
    }

    @Test
    void aSlowCallDoesNotCountAsAFailure() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(
                CircuitBreaker.Config.of(4, 0.5, 4, 60_000).withSlowCalls(2_000L, 0.9), nanos);

        cb.recordSuccess(10L);
        cb.recordSuccess(5_000L);
        cb.recordSuccess(5_000L);
        cb.recordSuccess(5_000L);  // 3 slow / 4 = 0.75 — over the 0.5 failure bar, under the 0.9 slow bar

        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
        assertEquals(0, cb.stats().failures());
    }

    @Test
    void slowCallDetectionIsOffUnlessConfigured() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(2, 0.5, 1, 60_000));
        cb.recordSuccess(999_999L);
        cb.recordSuccess(999_999L);
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
        assertEquals(0, cb.stats().slowCalls());
    }

    @Test
    void aZeroSlowRateOrAZeroSlowDurationLeavesSlowCallDetectionOff() {
        // llm.breaker.slow-rate=0 is the documented off switch, and minVolume 1 would trip on the first slow call.
        var noRate = new CircuitBreaker(CircuitBreaker.Config.of(4, 1.0, 1, 60_000).withSlowCalls(2_000L, 0.0));
        noRate.recordSuccess(5_000L);
        noRate.recordSuccess(5_000L);
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 2, 0, 0, null), noRate.stats());

        var noDuration = new CircuitBreaker(CircuitBreaker.Config.of(4, 1.0, 1, 60_000).withSlowCalls(0L, 0.5));
        noDuration.recordSuccess(5_000L);
        noDuration.recordSuccess(5_000L);
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 2, 0, 0, null), noDuration.stats());
    }

    @Test
    void aSlowCallPushedOutOfTheWindowNoLongerCounts() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 4, 60_000).withSlowCalls(2_000L, 0.5));
        cb.recordSuccess(5_000L);
        cb.recordSuccess(5_000L);
        IntStream.range(0, 4).forEach(_ -> cb.recordSuccess(10L));
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 4, 0, 0, null), cb.stats());

        cb.recordSuccess(5_000L);  // 1 slow / 4 is under the 0.5 bar only if the two old ones were forgotten
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 4, 0, 1, null), cb.stats());
    }

    @Test
    void aSlowProbeReopensTheBreaker() {
        var nanos = new FakeNanos();
        var cb = openedBreaker(
                CircuitBreaker.Config.of(4, 0.5, 1, 1_000).withSlowCalls(2_000L, 0.5), nanos);

        nanos.advanceMillis(1_000);
        assertTrue(cb.allowRequest());
        cb.recordSuccess(5_000L);
        assertEquals(CircuitBreaker.State.OPEN, cb.state());
    }

    // --- listener ------------------------------------------------------------

    @Test
    void listenerReceivesEveryTransition() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(1, 1.0, 1, 1_000), nanos);
        var seen = new ArrayList<CircuitBreaker.Transition>();
        cb.setTransitionListener(seen::add);

        cb.recordFailure();
        nanos.advanceMillis(1_000);
        assertTrue(cb.allowRequest());
        cb.recordSuccess();

        assertEquals(3, seen.size());
        assertEquals(CircuitBreaker.State.CLOSED, seen.getFirst().from());
        assertEquals(CircuitBreaker.State.OPEN, seen.getFirst().to());
        assertEquals(CircuitBreaker.Reason.FAILURE_RATE, seen.getFirst().reason());
        assertEquals(1.0, seen.getFirst().stats().failureRate(), 0.0);
        assertEquals(CircuitBreaker.Reason.COOLDOWN_ELAPSED, seen.get(1).reason());
        assertEquals(CircuitBreaker.State.HALF_OPEN, seen.get(1).to());
        assertEquals(CircuitBreaker.Reason.PROBE_SUCCEEDED, seen.get(2).reason());
        assertEquals(CircuitBreaker.State.CLOSED, seen.get(2).to());
    }

    @Test
    void listenerIsDispatchedWithoutHoldingTheMonitor() {
        // The listener writes to the database (EventLogger); holding the monitor across
        // that would block every allowRequest() on the protected path.
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(1, 1.0, 1, 60_000));
        var observed = new AtomicReference<CircuitBreaker.State>();
        var probed = new CountDownLatch(1);
        cb.setTransitionListener(_ -> {
            var probe = new Thread(() -> {
                observed.set(cb.state());
                probed.countDown();
            });
            probe.start();
            try {
                probed.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });

        cb.recordFailure();

        assertEquals(0L, probed.getCount());
        assertEquals(CircuitBreaker.State.OPEN, observed.get());
    }

    @Test
    void aThrowingListenerDoesNotBreakTheProtectedPathAndIsLoggedToTheEventLog() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(1, 1.0, 1, 60_000));
        var blewUp = new IllegalStateException("listener blew up");
        cb.setTransitionListener(_ -> {
            throw blewUp;
        });

        var events = EventLogger.captureForTest(cb::recordFailure);

        assertEquals(CircuitBreaker.State.OPEN, cb.state());
        assertEquals(List.of("WARN CIRCUIT_BREAKER Circuit breaker transition listener failed (CLOSED -> OPEN):"
                + " java.lang.IllegalStateException: listener blew up"), lines(events));
        assertEquals(EventLogger.stackTrace(blewUp), events.getFirst().details(), "the failing frame is kept");
    }

    // --- success listener (JF-1074) -----------------------------------------

    @Test
    void theSuccessListenerHearsEachSuccessWhileClosedAndNoneWhileOpenOrProbing() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(1, 1.0, 1, 1_000), nanos);
        var successes = new AtomicInteger();
        cb.setSuccessListener(successes::incrementAndGet);

        cb.recordSuccess();
        assertEquals(1, successes.get());
        cb.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, cb.state());
        cb.recordSuccess();
        assertEquals(1, successes.get(), "a success that lands while open is no sign the outage ended");
        nanos.advanceMillis(1_000);
        var probe = cb.admit();
        cb.recordSuccess(0L, probe.probeWindow());
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
        assertEquals(1, successes.get(), "a probe's success is reported as the transition it causes");
        cb.recordSuccess();
        assertEquals(2, successes.get());
    }

    @Test
    void aSlowSuccessIsNotHeardWhetherTheBreakerStaysClosedOrItTripsIt() {
        var successes = new AtomicInteger();
        var stays = new CircuitBreaker(CircuitBreaker.Config.of(10, 0.5, 5, 1_000).withSlowCalls(100, 0.5));
        stays.setSuccessListener(successes::incrementAndGet);
        var trips = new CircuitBreaker(CircuitBreaker.Config.of(1, 1.0, 1, 1_000).withSlowCalls(100, 0.5));
        trips.setSuccessListener(successes::incrementAndGet);

        stays.recordSuccess(200);
        trips.recordSuccess(200);
        assertEquals(0, successes.get(), "a slow call is a degraded provider, not one that works");
        stays.recordSuccess(99);

        assertEquals(CircuitBreaker.State.CLOSED, stays.state());
        assertEquals(CircuitBreaker.State.OPEN, trips.state());
        assertEquals(1, successes.get(), "control: a call just under the threshold is heard");
    }

    @Test
    void theSuccessListenerIsDispatchedWithoutHoldingTheMonitor() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(1, 1.0, 1, 60_000));
        var observed = new AtomicReference<CircuitBreaker.State>();
        var probed = new CountDownLatch(1);
        cb.setSuccessListener(() -> {
            var probe = new Thread(() -> {
                observed.set(cb.state());
                probed.countDown();
            });
            probe.start();
            try {
                probed.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });

        cb.recordSuccess();

        assertEquals(0L, probed.getCount());
        assertEquals(CircuitBreaker.State.CLOSED, observed.get());
    }

    @Test
    void aThrowingSuccessListenerDoesNotBreakTheProtectedPathAndIsLoggedToTheEventLog() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(1, 1.0, 1, 60_000));
        var blewUp = new IllegalStateException("listener blew up");
        cb.setSuccessListener(() -> {
            throw blewUp;
        });

        var events = EventLogger.captureForTest(cb::recordSuccess);

        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
        assertEquals(1, cb.stats().samples());
        assertEquals(List.of("WARN CIRCUIT_BREAKER Circuit breaker success listener failed:"
                + " java.lang.IllegalStateException: listener blew up"), lines(events));
        assertEquals(EventLogger.stackTrace(blewUp), events.getFirst().details(), "the failing frame is kept");
    }

    /** Each of {@code events} as level, category and message. */
    private static List<String> lines(List<EventLogger.Captured> events) {
        return events.stream().map(e -> e.level() + " " + e.category() + " " + e.message()).toList();
    }

    // --- ops trip / reset ----------------------------------------------------

    @Test
    void tripForcesOpenAndResetForcesClosed() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 4, 1_000), nanos);
        var seen = new ArrayList<CircuitBreaker.Transition>();
        cb.setTransitionListener(seen::add);

        cb.recordFailure();  // below minVolume — would not have tripped on its own
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());

        cb.trip();
        assertEquals(CircuitBreaker.State.OPEN, cb.state());
        assertFalse(cb.allowRequest());

        cb.reset();
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
        assertTrue(cb.allowRequest());
        assertEquals(0, cb.stats().samples());  // reset clears the window

        assertEquals(CircuitBreaker.Reason.MANUAL_TRIP, seen.getFirst().reason());
        assertEquals(CircuitBreaker.Reason.MANUAL_RESET, seen.get(1).reason());
    }

    @Test
    void aReconnectForcesAnOpenBreakerClosedAndClearsItsWindowAsItsOwnReason() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 60_000), new FakeNanos());
        var seen = new ArrayList<CircuitBreaker.Transition>();
        cb.setTransitionListener(seen::add);
        cb.recordSuccess();
        cb.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, cb.state());

        cb.reconnected();

        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
        assertTrue(cb.allowRequest());
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 0, 0, 0, CircuitBreaker.Reason.RECONNECTED),
                cb.stats());
        assertEquals(2, seen.size());
        assertEquals(new CircuitBreaker.Transition(CircuitBreaker.State.OPEN, CircuitBreaker.State.CLOSED,
                CircuitBreaker.Reason.RECONNECTED, cb.stats()), seen.get(1));
    }

    @Test
    void aReconnectClosesAProbingBreakerAndAProbeReportingAfterItIsAnOrdinarySample() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 1_000), nanos);
        var seen = new ArrayList<CircuitBreaker.Transition>();
        cb.setTransitionListener(seen::add);
        cb.recordFailure();
        nanos.advanceMillis(1_000);
        var probe = cb.admit();
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.state());

        cb.reconnected();
        cb.recordSuccess(0L, probe.probeWindow());

        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 1, 0, 0, CircuitBreaker.Reason.RECONNECTED),
                cb.stats());
        assertEquals(List.of(CircuitBreaker.Reason.FAILURE_RATE, CircuitBreaker.Reason.COOLDOWN_ELAPSED,
                CircuitBreaker.Reason.RECONNECTED), seen.stream().map(CircuitBreaker.Transition::reason).toList());
    }

    @Test
    void onlyTheOperatorsTripAndResetAreManualAndAReconnectIsNot() {
        var manual = Arrays.stream(CircuitBreaker.Reason.values()).filter(CircuitBreaker.Reason::manual).toList();

        assertEquals(List.of(CircuitBreaker.Reason.MANUAL_TRIP, CircuitBreaker.Reason.MANUAL_RESET), manual);
    }

    @Test
    void aReconnectsTransitionIsDispatchedWithoutHoldingTheMonitor() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(1, 1.0, 1, 60_000));
        cb.recordFailure();
        var observed = new AtomicReference<CircuitBreaker.State>();
        var probed = new CountDownLatch(1);
        var probedInsideTheListener = new AtomicReference<Boolean>();
        cb.setTransitionListener(_ -> {
            var probe = new Thread(() -> {
                observed.set(cb.state());
                probed.countDown();
            });
            probe.start();
            try {
                probedInsideTheListener.set(probed.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });

        cb.reconnected();

        assertEquals(Boolean.TRUE, probedInsideTheListener.get(),
                "another thread read the state while the listener ran, so the monitor was free");
        assertEquals(CircuitBreaker.State.CLOSED, observed.get());
    }

    @Test
    void aReconnectMovesNoClosedBreakerAndKeepsItsWindow() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 4, 60_000), new FakeNanos());
        var seen = new ArrayList<CircuitBreaker.Transition>();
        cb.setTransitionListener(seen::add);
        cb.recordSuccess();
        cb.recordFailure();

        cb.reconnected();

        assertEquals(List.of(), seen);
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 2, 1, 0, null), cb.stats());
    }

    @Test
    void aReconnectLeavesABreakerTheOperatorIsolatedOpenAndSendsNothing() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 4, 60_000), new FakeNanos());
        cb.recordFailure();
        cb.trip();
        var seen = new ArrayList<CircuitBreaker.Transition>();
        cb.setTransitionListener(seen::add);

        cb.reconnected();

        assertEquals(List.of(), seen);
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.OPEN, 1, 1, 0, CircuitBreaker.Reason.MANUAL_TRIP),
                cb.stats());
        assertFalse(cb.allowRequest(), "still isolated");
    }

    @Test
    void trippingAnOpenBreakerRestartsTheCooldown() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(1, 1.0, 1, 1_000), nanos);
        cb.recordFailure();
        nanos.advanceMillis(900);
        cb.trip();  // the operator isolates a provider that tripped on its own, 100 ms before its cooldown ends
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.OPEN, 1, 1, 0, CircuitBreaker.Reason.MANUAL_TRIP),
                cb.stats());
        nanos.advanceMillis(999);
        assertFalse(cb.allowRequest(), "the isolation gets a full cooldown of its own");
        nanos.advanceMillis(1);
        assertTrue(cb.allowRequest());
    }

    // --- the cooldown left (JF-1448) ------------------------------------------

    @Test
    void theCooldownLeftCountsDownWhileOpenAndIsZeroOnceItElapsesAndInEveryOtherState() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(1, 1.0, 1, 60_000), nanos);
        assertEquals(Duration.ZERO, cb.cooldownRemaining(), "closed");

        cb.recordFailure();
        assertEquals(Duration.ofSeconds(60), cb.cooldownRemaining());
        nanos.advanceMillis(15_000);
        assertEquals(Duration.ofSeconds(45), cb.cooldownRemaining());
        nanos.advanceMillis(44_999);
        assertEquals(Duration.ofMillis(1), cb.cooldownRemaining());
        nanos.advanceMillis(1);
        assertEquals(Duration.ZERO, cb.cooldownRemaining(), "elapsed, though no call has moved it to HALF_OPEN yet");
        assertEquals(CircuitBreaker.State.OPEN, cb.state());

        assertTrue(cb.allowRequest());
        assertFalse(cb.allowRequest(), "test precondition: HALF_OPEN with its one probe out refuses");
        assertEquals(Duration.ZERO, cb.cooldownRemaining(), "half-open");
    }

    @Test
    void theOperatorsTripGivesTheCooldownLeftAFullCooldownFromTheTrip() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(1, 1.0, 1, 60_000), nanos);
        cb.recordFailure();
        nanos.advanceMillis(50_000);

        cb.trip();
        assertEquals(Duration.ofSeconds(60), cb.cooldownRemaining());
        nanos.advanceMillis(20_000);
        assertEquals(Duration.ofSeconds(40), cb.cooldownRemaining());
    }

    // --- generations (JF-1083) -----------------------------------------------

    @Test
    void lateFailuresFromCallsAdmittedBeforeAClosingReconnectAreDropped() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 1_000), nanos);
        var seen = new ArrayList<CircuitBreaker.Transition>();
        cb.setTransitionListener(seen::add);
        var closed = cb.admit();
        cb.recordFailure();
        nanos.advanceMillis(1_000);
        var probe = cb.admit();
        assertTrue(probe.probe());

        cb.reconnected();
        cb.recordFailure(closed);
        cb.recordFailure(probe);

        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 0, 0, 0, CircuitBreaker.Reason.RECONNECTED),
                cb.stats(), "one failure would open it, so neither was counted");
        assertEquals(List.of(CircuitBreaker.Reason.FAILURE_RATE, CircuitBreaker.Reason.COOLDOWN_ELAPSED,
                CircuitBreaker.Reason.RECONNECTED), seen.stream().map(CircuitBreaker.Transition::reason).toList());
    }

    @Test
    void aLateSuccessFromACallAdmittedBeforeAClosingReconnectIsDroppedUnheard() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 60_000), new FakeNanos());
        var successes = new AtomicInteger();
        cb.setSuccessListener(successes::incrementAndGet);
        var early = cb.admit();
        cb.recordFailure();
        cb.reconnected();

        cb.recordSuccess(0L, early);

        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 0, 0, 0, CircuitBreaker.Reason.RECONNECTED),
                cb.stats());
        assertEquals(0, successes.get());
        cb.recordSuccess(0L, cb.admit());
        assertEquals(1, cb.stats().samples(), "control: a call admitted after the reconnect is a sample");
        assertEquals(1, successes.get(), "control: and its success is heard");
    }

    @Test
    void callsAdmittedAfterAClosingReconnectCountAndCanOpenAndCloseTheBreaker() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 1_000), nanos);
        cb.recordFailure();
        cb.reconnected();

        cb.recordFailure(cb.admit());
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.OPEN, 1, 1, 0, CircuitBreaker.Reason.FAILURE_RATE),
                cb.stats());

        nanos.advanceMillis(1_000);
        var probe = cb.admit();
        assertTrue(probe.probe());
        cb.recordSuccess(0L, probe);
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
        assertEquals(CircuitBreaker.Reason.PROBE_SUCCEEDED, cb.stats().reason());
    }

    @Test
    void aReconnectOfAClosedBreakerKeepsTheGenerationSoAnEarlierCallStillCounts() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 4, 60_000), new FakeNanos());
        var early = cb.admit();

        cb.reconnected();

        assertSame(early, cb.admit());
        cb.recordFailure(early);
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 1, 1, 0, null), cb.stats());
    }

    @Test
    void aReconnectOfAnIsolatedBreakerKeepsTheGenerationAndMovesNothing() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 4, 60_000), new FakeNanos());
        var early = cb.admit();
        cb.trip();
        var seen = new ArrayList<CircuitBreaker.Transition>();
        cb.setTransitionListener(seen::add);

        cb.reconnected();
        cb.recordFailure(early);

        assertEquals(List.of(), seen);
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.OPEN, 1, 1, 0, CircuitBreaker.Reason.MANUAL_TRIP),
                cb.stats(), "the earlier call's failure still counts");
    }

    @Test
    void theOperatorsTripAndResetKeepTheGeneration() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 4, 60_000), new FakeNanos());
        var early = cb.admit();

        cb.trip();
        cb.reset();

        assertSame(early, cb.admit());
        cb.recordFailure(early);
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 1, 1, 0, CircuitBreaker.Reason.MANUAL_RESET),
                cb.stats(), "the client was not replaced, so its calls still count");
    }

    @Test
    void callsAdmittedWhileClosedShareOneAdmissionPerGeneration() {
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(4, 0.5, 1, 60_000), new FakeNanos());
        var first = cb.admit();
        assertSame(first, cb.admit());

        cb.recordFailure();
        cb.reconnected();

        var fresh = cb.admit();
        assertNotSame(first, fresh);
        assertSame(fresh, cb.admit());
        assertTrue(fresh.allowed());
        assertFalse(fresh.probe());
    }

    // --- retune --------------------------------------------------------------

    @Test
    void aRetunedClosedBreakerStartsAnEmptyWindowUnderItsNewTuning() {
        var nanos = new FakeNanos();
        var cb = new CircuitBreaker(CircuitBreaker.Config.of(10, 0.5, 10, 60_000), nanos);
        IntStream.range(0, 7).forEach(_ -> cb.recordFailure());
        var tuning = CircuitBreaker.Config.of(3, 1.0, 2, 1_000);

        cb.retune(tuning);

        assertEquals(tuning, cb.config());
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 0, 0, 0, null), cb.stats());
        IntStream.range(0, 4).forEach(_ -> cb.recordSuccess());
        assertEquals(3, cb.stats().samples(), "the window holds three calls, not ten");
        IntStream.range(0, 2).forEach(_ -> cb.recordFailure());
        assertEquals(CircuitBreaker.State.CLOSED, cb.state(), "two of three failed, under the new rate");
        cb.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, cb.state());
        nanos.advanceMillis(999);
        assertFalse(cb.allowRequest());
        nanos.advanceMillis(1);
        assertTrue(cb.allowRequest(), "the new cooldown has elapsed");
    }

    @Test
    void aRetuneLeavesAnOpenOrProbingBreakerItsStateItsWindowAndItsTuning() {
        var nanos = new FakeNanos();
        var tuning = CircuitBreaker.Config.of(1, 1.0, 1, 1_000).withHalfOpenPermits(2);
        var cb = openedBreaker(tuning, nanos);
        var next = CircuitBreaker.Config.of(5, 0.1, 5, 0);

        cb.retune(next);

        assertEquals(tuning, cb.config());
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.OPEN, 1, 1, 0,
                CircuitBreaker.Reason.FAILURE_RATE), cb.stats());
        assertFalse(cb.allowRequest(), "the cooldown it opened with still runs");

        nanos.advanceMillis(1_000);
        assertTrue(cb.allowRequest());
        cb.retune(next);
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.state());
        assertEquals(tuning, cb.config());
        assertTrue(cb.allowRequest());
        assertFalse(cb.allowRequest(), "the permits already out still count");
    }

    @Test
    void retuningWhileCallsReportThrowsNothingAndLosesNoTrip() throws Exception {
        var narrow = CircuitBreaker.Config.of(1, 1.0, 1_000, 60_000);
        var wide = CircuitBreaker.Config.of(50, 1.0, 1_000, 60_000);
        var cb = new CircuitBreaker(wide);
        var thrown = new AtomicReference<Throwable>();
        var started = new CountDownLatch(4);
        var threads = IntStream.range(0, 4).mapToObj(_ -> Thread.ofPlatform()
                .uncaughtExceptionHandler((_, e) -> thrown.set(e)).start(() -> {
                    started.countDown();
                    IntStream.range(0, 20_000).forEach(call -> {
                        if (call % 2 == 0) cb.recordFailure();
                        else cb.recordSuccess();
                    });
                })).toList();
        assertTrue(started.await(10, TimeUnit.SECONDS));
        IntStream.range(0, 2_000).forEach(i -> cb.retune(i % 2 == 0 ? narrow : wide));
        cb.trip();
        IntStream.range(0, 2_000).forEach(i -> cb.retune(i % 2 == 0 ? narrow : wide));
        for (var thread : threads) thread.join();

        assertNull(thrown.get());
        assertEquals(CircuitBreaker.State.OPEN, cb.state());
        assertEquals(CircuitBreaker.Reason.MANUAL_TRIP, cb.stats().reason());
    }

    // --- registry ------------------------------------------------------------

    @Test
    void registryIsolatesBreakersByName() {
        // The registry outlives the class — own these names, then drop them.
        var llm = "CircuitBreakerTest:llm";
        var mcp = "CircuitBreakerTest:mcp";
        var tuning = CircuitBreaker.Config.of(1, 1.0, 1, 60_000);
        try {
            var first = CircuitBreakers.get(llm, tuning);
            assertSame(first, CircuitBreakers.get(llm, CircuitBreaker.Config.of(9, 0.1, 9, 9)));
            assertEquals(1, first.config().windowSize());  // the later config is ignored

            var other = CircuitBreakers.get(mcp, tuning);
            assertNotSame(first, other);

            first.recordFailure();
            assertEquals(CircuitBreaker.State.OPEN, first.state());
            assertEquals(CircuitBreaker.State.CLOSED, other.state());

            var snapshot = CircuitBreakers.snapshot();
            assertEquals(CircuitBreaker.State.OPEN, snapshot.get(llm).state());
            assertEquals(CircuitBreaker.State.CLOSED, snapshot.get(mcp).state());
            assertTrue(CircuitBreakers.find(llm).isPresent());
        } finally {
            assertTrue(CircuitBreakers.remove(llm));
            assertTrue(CircuitBreakers.remove(mcp));
        }
        assertTrue(CircuitBreakers.find(llm).isEmpty());
    }

    /** A breaker tuned by {@code config} and already OPEN, with the cooldown just started. */
    private static CircuitBreaker openedBreaker(CircuitBreaker.Config config, FakeNanos nanos) {
        var cb = new CircuitBreaker(config, nanos);
        cb.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, cb.state());
        return cb;
    }
}
