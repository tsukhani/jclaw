package utils;

import org.jspecify.annotations.Nullable;
import services.BreakerAlarms;
import services.EventLogger;

import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Minimal thread-safe circuit breaker for guarding a failure-prone subsystem
 * (e.g. a background LLM extraction call, a provider chat call, an MCP server).
 * Trips OPEN when the failure rate — or, when configured, the slow-call rate —
 * over a rolling window of recent outcomes exceeds a threshold, or when a run of
 * consecutive failures reaches {@link Config#consecutiveFailures()}; after a
 * cooldown it admits a bounded number of probes (HALF_OPEN) and closes once they
 * all succeed, or re-opens on the first one that does not.
 *
 * <p>The consecutive-failure rule exists for low-traffic callers. A rate over a
 * window measures history: from a window full of successes a 50% threshold needs
 * as many failures as there are successes before it moves, and when one failure
 * is a twelve-minute retry loop that is hours of a dead dependency. A streak
 * trips on the present instead.
 *
 * <p>Built for fire-and-forget callers: {@link #allowRequest()} is cheap and
 * never blocks, so an open breaker degrades the protected work to a no-op rather
 * than queueing or throwing. Callers report the outcome back via
 * {@link #recordSuccess()} / {@link #recordSuccess(long)} / {@link #recordFailure()}.
 * A caller that can hold state across the call should use {@link #admit()} and the
 * stamped reports instead, so a probe whose outcome lands after the breaker has
 * re-opened and re-entered HALF_OPEN is not counted against the new window. The stamp
 * also carries a generation that only a {@link #reconnected()} which closes the breaker
 * advances, and a report from an older generation is dropped: it is about the client
 * the reconnect replaced.
 *
 * <p>The window is a fixed-size ring of outcomes (ok / slow / fail). A rate is
 * only evaluated once at least {@code minVolume} samples have accrued, so a
 * single early failure can't trip the breaker, and only when a non-ok outcome
 * arrives — an ok sample can never push a rate up.
 *
 * <p>A slow call is not a failure: it does not count toward the failure rate,
 * only toward its own. Slow-call detection is off unless both
 * {@link Config#slowCallDurationMillis()} and {@link Config#slowCallRateThreshold()}
 * are positive.
 *
 * <p>Instances are independent and carry no global state — construct one per
 * guarded subsystem, or share by name through {@link CircuitBreakers}. Tests
 * construct their own so they never perturb a shared one, which outlives a test.
 */
public final class CircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    /** Why the breaker moved. Carried on a {@link Transition} so a listener can log it. */
    public enum Reason {
        FAILURE_RATE, SLOW_CALL_RATE, CONSECUTIVE_FAILURES, COOLDOWN_ELAPSED,
        PROBE_SUCCEEDED, PROBE_FAILED, PROBE_SLOW, RECONNECTED,
        MANUAL_TRIP, MANUAL_RESET;

        /** The two an operator causes, which must never read back as the breaker moving by itself. */
        public boolean manual() {
            return this == MANUAL_TRIP || this == MANUAL_RESET;
        }
    }

    private static final byte OK = 0;
    private static final byte SLOW = 1;
    private static final byte FAIL = 2;

    /**
     * Tuning for one breaker. Build the common shape with {@link #of} and widen it
     * with the {@code with*} methods rather than counting positional arguments.
     *
     * @param windowSize             number of recent outcomes a rate is computed over
     * @param failureRateThreshold   trip OPEN when failures/samples reaches this (0.0–1.0)
     * @param minVolume              minimum samples before a rate is evaluated
     * @param cooldownMillis         time OPEN before HALF_OPEN probes are admitted
     * @param halfOpenPermits        probes admitted per HALF_OPEN window; all must succeed to close
     * @param slowCallDurationMillis a recorded duration at or above this is slow; 0 disables
     * @param slowCallRateThreshold  trip OPEN when slow/samples reaches this; 0 disables
     * @param consecutiveFailures    trip OPEN on this many failures in a row, whatever the rate; 0 disables
     */
    public record Config(int windowSize, double failureRateThreshold, int minVolume, long cooldownMillis,
                         int halfOpenPermits, long slowCallDurationMillis, double slowCallRateThreshold,
                         int consecutiveFailures) {

        public Config {
            if (windowSize < 1) throw new IllegalArgumentException("windowSize must be >= 1");
            minVolume = Math.max(1, minVolume);
            cooldownMillis = Math.max(0L, cooldownMillis);
            halfOpenPermits = Math.max(1, halfOpenPermits);
            slowCallDurationMillis = Math.max(0L, slowCallDurationMillis);
            consecutiveFailures = Math.max(0, consecutiveFailures);
        }

        /** The pre-JCLAW-1171 shape: one half-open probe, no slow-call detection, no streak rule. */
        public static Config of(int windowSize, double failureRateThreshold, int minVolume, long cooldownMillis) {
            return new Config(windowSize, failureRateThreshold, minVolume, cooldownMillis, 1, 0L, 0.0, 0);
        }

        public Config withHalfOpenPermits(int permits) {
            return new Config(windowSize, failureRateThreshold, minVolume, cooldownMillis,
                    permits, slowCallDurationMillis, slowCallRateThreshold, consecutiveFailures);
        }

        public Config withSlowCalls(long durationMillis, double rateThreshold) {
            return new Config(windowSize, failureRateThreshold, minVolume, cooldownMillis,
                    halfOpenPermits, durationMillis, rateThreshold, consecutiveFailures);
        }

        public Config withConsecutiveFailures(int failures) {
            return new Config(windowSize, failureRateThreshold, minVolume, cooldownMillis,
                    halfOpenPermits, slowCallDurationMillis, slowCallRateThreshold, failures);
        }

        public boolean slowCallsEnabled() {
            return slowCallDurationMillis > 0L && slowCallRateThreshold > 0.0;
        }
    }

    /**
     * Point-in-time view of the window, for an ops endpoint or a transition log line.
     *
     * @param reason what moved the breaker into {@code state}; null before it has ever moved
     */
    public record Stats(State state, int samples, int failures, int slowCalls, @Nullable Reason reason) {

        public double failureRate() {
            return samples == 0 ? 0.0 : (double) failures / samples;
        }

        public double slowCallRate() {
            return samples == 0 ? 0.0 : (double) slowCalls / samples;
        }
    }

    public record Transition(State from, State to, Reason reason, Stats stats) {}

    /**
     * The answer to {@link #admit()}, to be carried back whole on the report.
     *
     * @param allowed     whether the call may proceed
     * @param probeWindow the HALF_OPEN window that admitted it; {@link #NOT_A_PROBE} for a
     *                    call admitted while CLOSED or refused
     * @param generation  the closing reconnects the breaker had seen when it admitted the call
     */
    public record Admission(boolean allowed, int probeWindow, long generation) {

        public static final int NOT_A_PROBE = 0;

        static final Admission REFUSED = new Admission(false, NOT_A_PROBE, 0L);

        /** Whether this admission holds a HALF_OPEN permit that an outcome must hand back. */
        public boolean probe() {
            return probeWindow != NOT_A_PROBE;
        }
    }

    /** The stamp a token-less report carries: it counts against whatever HALF_OPEN window is current. */
    public static final int ANY_WINDOW = -1;

    /** The generation an {@code int}-stamped or token-less report carries: it counts as the current one. */
    private static final long ANY_GENERATION = -1L;

    private Config config;
    private final LongSupplier nanoTime;
    private long cooldownNanos;

    private byte[] window;            // ring buffer of OK / SLOW / FAIL
    private int count;                // samples in the window (caps at windowSize)
    private int cursor;               // next write index
    private int failures;             // FAIL samples currently in the window
    private int slowCalls;            // SLOW samples currently in the window
    private int streak;               // FAIL samples in a row, ending at the newest

    private State state = State.CLOSED;
    private @Nullable Reason lastReason;
    private long openedAtNanos;
    private int halfOpenInFlight;     // probes admitted and not yet reported
    private int halfOpenSuccesses;    // probes that came back ok this HALF_OPEN window
    private int probeWindow;          // HALF_OPEN entries so far; the stamp on a probe's admission
    private long generation;          // closing reconnects so far
    private Admission closedAdmission = new Admission(true, Admission.NOT_A_PROBE, 0L);

    private volatile @Nullable Consumer<Transition> listener;
    @SuppressWarnings("java:S3077") // a Runnable swapped whole, never changed in place
    private volatile @Nullable Runnable successListener;

    public CircuitBreaker(int windowSize, double failureRateThreshold, int minVolume, long cooldownMillis) {
        this(Config.of(windowSize, failureRateThreshold, minVolume, cooldownMillis));
    }

    public CircuitBreaker(Config config) {
        this(config, System::nanoTime);
    }

    /** {@code nanoTime} is a test seam — it is a monotonic source, never a wall clock, so AppClock does not apply. */
    public CircuitBreaker(Config config, LongSupplier nanoTime) {
        this.config = config;
        this.nanoTime = nanoTime;
        this.cooldownNanos = config.cooldownMillis() * 1_000_000L;
        this.window = new byte[config.windowSize()];
    }

    /**
     * Register (or clear, with {@code null}) the state-transition listener. It is
     * dispatched after the monitor is released, so it may write to the database.
     */
    public void setTransitionListener(@Nullable Consumer<Transition> listener) {
        this.listener = listener;
    }

    /**
     * Register (or clear, with {@code null}) the listener told of each success recorded while the
     * breaker is CLOSED. A slow call is not one: it is a degraded subsystem, as a slow
     * probe that reopens the breaker is, and a probe's success is reported only as the transition it
     * causes. Dispatched after the monitor is released, as the transition listener is.
     */
    public void setSuccessListener(@Nullable Runnable listener) {
        this.successListener = listener;
    }

    /**
     * @return {@code true} if the caller may proceed. CLOSED always proceeds;
     *         OPEN moves to HALF_OPEN once the cooldown has elapsed; HALF_OPEN
     *         proceeds while unreported probes remain within
     *         {@link Config#halfOpenPermits()}.
     */
    public boolean allowRequest() {
        return admit().allowed();
    }

    /**
     * {@link #allowRequest()} with the stamp a HALF_OPEN permit needs (JCLAW-1186): report the
     * outcome through {@link #recordSuccess(long, Admission)} or {@link #recordFailure(Admission)},
     * and a probe that reports after the breaker has re-opened and re-entered HALF_OPEN is pushed
     * as an ordinary sample rather than counted as one of the new window's probes, while a call
     * that reports after a {@link #reconnected()} closed the breaker is not counted at all. Every
     * call admitted while CLOSED in one generation gets the same instance.
     */
    public Admission admit() {
        Transition transition = null;
        Admission admission;
        synchronized (this) {
            if (state == State.OPEN && nanoTime.getAsLong() - openedAtNanos >= cooldownNanos) {
                transition = toHalfOpen();
            }
            admission = switch (state) {
                case CLOSED -> closedAdmission;
                case HALF_OPEN -> takePermit() ? new Admission(true, probeWindow, generation) : Admission.REFUSED;
                case OPEN -> Admission.REFUSED;
            };
        }
        dispatch(transition);
        return admission;
    }

    public void recordSuccess() {
        recordSuccess(0L);
    }

    /** @param durationMillis how long the call took; at or above the threshold it is a slow call, not a failure. */
    public void recordSuccess(long durationMillis) {
        recordSuccess(durationMillis, ANY_WINDOW);
    }

    /**
     * Records the call's success, or its slow call, ignoring the generation: a caller whose breaker is
     * reconnected reports through {@link #recordSuccess(long, Admission)} instead.
     *
     * @param probeWindow the {@link Admission#probeWindow()} the call was admitted with
     */
    public void recordSuccess(long durationMillis, int probeWindow) {
        reportSuccess(durationMillis, probeWindow, ANY_GENERATION);
    }

    /**
     * Dropped, with no sample and no success heard, when a {@link #reconnected()} has closed the
     * breaker since {@code admission} was taken.
     *
     * @param durationMillis how long the call took; at or above the threshold it is a slow call, not a failure
     * @param admission      what {@link #admit()} returned for the call
     */
    public void recordSuccess(long durationMillis, Admission admission) {
        reportSuccess(durationMillis, admission.probeWindow(), admission.generation());
    }

    public void recordFailure() {
        recordFailure(ANY_WINDOW);
    }

    /**
     * Records the call's failure, ignoring the generation: a caller whose breaker is reconnected reports
     * through {@link #recordFailure(Admission)} instead.
     *
     * @param probeWindow the {@link Admission#probeWindow()} the call was admitted with
     */
    public void recordFailure(int probeWindow) {
        reportFailure(probeWindow, ANY_GENERATION);
    }

    /**
     * Dropped when a {@link #reconnected()} has closed the breaker since {@code admission} was taken.
     *
     * @param admission what {@link #admit()} returned for the call
     */
    public void recordFailure(Admission admission) {
        reportFailure(admission.probeWindow(), admission.generation());
    }

    private void reportSuccess(long durationMillis, int probeWindow, long stamp) {
        Transition transition;
        boolean heard;
        synchronized (this) {
            if (stale(stamp)) return;
            var slow = config.slowCallsEnabled() && durationMillis >= config.slowCallDurationMillis();
            heard = !slow && state == State.CLOSED;
            transition = recordOutcome(slow ? SLOW : OK, probeWindow);
        }
        dispatch(transition);
        if (heard) dispatchSuccess();
    }

    private void reportFailure(int probeWindow, long stamp) {
        Transition transition;
        synchronized (this) {
            if (stale(stamp)) return;
            transition = recordOutcome(FAIL, probeWindow);
        }
        dispatch(transition);
    }

    /** Force OPEN and restart the cooldown — the operator's kill switch. */
    public void trip() {
        Transition transition;
        synchronized (this) {
            transition = toOpen(Reason.MANUAL_TRIP);
        }
        dispatch(transition);
    }

    /** Force CLOSED and clear the outcome window — the operator's all-clear. */
    public void reset() {
        Transition transition;
        synchronized (this) {
            transition = toClosed(Reason.MANUAL_RESET);
        }
        dispatch(transition);
    }

    /**
     * Close and clear the outcome window because the guarded client was replaced by a fresh one,
     * whose health the old client's failures say nothing about. Not the operator's restore: it
     * closes with {@link Reason#RECONNECTED}, so it never reads back as their decision. Closing
     * advances the generation, so a call admitted before it that reports afterwards is dropped.
     *
     * <p>Does nothing, keeping the window and the generation, to a breaker that is CLOSED or that
     * the operator isolated ({@link Reason#MANUAL_TRIP}), the operator's to lift. An isolation lasts
     * its cooldown: once a call after it has moved the breaker to HALF_OPEN, a reconnect closes it
     * as any probing one. The guard is judged under the monitor, so a trip or a close landing just
     * before is never overwritten.
     */
    public void reconnected() {
        Transition transition = null;
        synchronized (this) {
            if (state != State.CLOSED && lastReason != Reason.MANUAL_TRIP) {
                generation++;
                closedAdmission = new Admission(true, Admission.NOT_A_PROBE, generation);
                transition = toClosed(Reason.RECONNECTED);
            }
        }
        dispatch(transition);
    }

    /**
     * Give a CLOSED breaker new tuning and an empty outcome window; an OPEN or HALF_OPEN one keeps its state and the
     * tuning it has. In place rather than by registering a new breaker: a call in flight, or an operator's trip, holds
     * this instance, and what it reports to a replaced one is lost.
     */
    public void retune(Config next) {
        var emptied = new byte[next.windowSize()];
        synchronized (this) {
            if (state != State.CLOSED) return;
            config = next;
            cooldownNanos = next.cooldownMillis() * 1_000_000L;
            window = emptied;
            clearWindow();
        }
    }

    public synchronized State state() {
        return state;
    }

    /**
     * True while OPEN and still inside its cooldown, when {@link #admit()} would refuse. Unlike
     * {@link #state()} it turns false once the cooldown elapses, and unlike {@code admit()} it moves
     * no state and takes no permit — so a caller choosing between providers can skip one without
     * starving it of the probe that would close it.
     */
    public synchronized boolean isCoolingDown() {
        return state == State.OPEN && nanoTime.getAsLong() - openedAtNanos < cooldownNanos;
    }

    /**
     * How long until {@link #admit()} would let a call through an OPEN breaker; zero once its cooldown has elapsed, and
     * in every other state. A HALF_OPEN breaker with no permit left also refuses, but its probes' outcomes, not the
     * clock, decide when it admits again.
     */
    public synchronized Duration cooldownRemaining() {
        if (state != State.OPEN) return Duration.ZERO;
        long left = cooldownNanos - (nanoTime.getAsLong() - openedAtNanos);
        return left > 0L ? Duration.ofNanos(left) : Duration.ZERO;
    }

    public synchronized Stats stats() {
        return new Stats(state, count, failures, slowCalls, lastReason);
    }

    public synchronized Config config() {
        return config;
    }

    private boolean stale(long stamp) {
        return stamp != ANY_GENERATION && stamp != generation;
    }

    private @Nullable Transition recordOutcome(byte outcome, int window) {
        if (state == State.HALF_OPEN && (window == ANY_WINDOW || window == probeWindow)) {
            return probeReported(outcome);
        }
        // Stamped with another window, or with none from a call admitted while CLOSED: evidence
        // about the subsystem, but not about this window's probes.
        push(outcome);
        streak = outcome == FAIL ? streak + 1 : 0;
        if (outcome == OK || state != State.CLOSED) {
            return null;
        }
        if (config.consecutiveFailures() > 0 && streak >= config.consecutiveFailures()) {
            return toOpen(Reason.CONSECUTIVE_FAILURES);
        }
        if (count < config.minVolume()) {
            return null;
        }
        if ((double) failures / count >= config.failureRateThreshold()) {
            return toOpen(Reason.FAILURE_RATE);
        }
        if (config.slowCallsEnabled() && (double) slowCalls / count >= config.slowCallRateThreshold()) {
            return toOpen(Reason.SLOW_CALL_RATE);
        }
        return null;
    }

    /** A probe that came back slow is still a degraded subsystem, so it re-opens rather than counting toward closing. */
    private @Nullable Transition probeReported(byte outcome) {
        halfOpenInFlight = Math.max(0, halfOpenInFlight - 1);
        if (outcome == FAIL) return toOpen(Reason.PROBE_FAILED);
        if (outcome == SLOW) return toOpen(Reason.PROBE_SLOW);
        halfOpenSuccesses++;
        return halfOpenSuccesses >= config.halfOpenPermits() ? toClosed(Reason.PROBE_SUCCEEDED) : null;
    }

    private boolean takePermit() {
        if (halfOpenSuccesses + halfOpenInFlight >= config.halfOpenPermits()) return false;
        halfOpenInFlight++;
        return true;
    }

    private void push(byte outcome) {
        if (count == window.length) {
            var evicted = window[cursor];
            if (evicted == FAIL) failures--;
            else if (evicted == SLOW) slowCalls--;
        }
        window[cursor] = outcome;
        if (outcome == FAIL) failures++;
        else if (outcome == SLOW) slowCalls++;
        cursor = (cursor + 1) % window.length;
        if (count < window.length) count++;
    }

    private Transition toOpen(Reason reason) {
        var from = state;
        state = State.OPEN;
        lastReason = reason;
        openedAtNanos = nanoTime.getAsLong();
        streak = 0;
        halfOpenInFlight = 0;
        halfOpenSuccesses = 0;
        return new Transition(from, state, reason, stats());
    }

    private Transition toClosed(Reason reason) {
        var from = state;
        state = State.CLOSED;
        lastReason = reason;
        clearWindow();
        halfOpenInFlight = 0;
        halfOpenSuccesses = 0;
        return new Transition(from, state, reason, stats());
    }

    private void clearWindow() {
        count = 0;
        cursor = 0;
        failures = 0;
        slowCalls = 0;
        streak = 0;
    }

    private Transition toHalfOpen() {
        var from = state;
        state = State.HALF_OPEN;
        lastReason = Reason.COOLDOWN_ELAPSED;
        probeWindow++;
        halfOpenInFlight = 0;
        halfOpenSuccesses = 0;
        return new Transition(from, state, Reason.COOLDOWN_ELAPSED, stats());
    }

    private void dispatch(@Nullable Transition transition) {
        var target = listener;
        if (transition == null || target == null) return;
        try {
            target.accept(transition);
        } catch (RuntimeException e) {
            EventLogger.warn(BreakerAlarms.CATEGORY, "Circuit breaker transition listener failed (%s -> %s): %s"
                    .formatted(transition.from(), transition.to(), e), EventLogger.stackTrace(e));
        }
    }

    private void dispatchSuccess() {
        var target = successListener;
        if (target == null) return;
        try {
            target.run();
        } catch (RuntimeException e) {
            EventLogger.warn(BreakerAlarms.CATEGORY, "Circuit breaker success listener failed: " + e,
                    EventLogger.stackTrace(e));
        }
    }
}
