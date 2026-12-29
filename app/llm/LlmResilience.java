package llm;

import llm.LlmProvider.LlmException;
import org.jspecify.annotations.Nullable;
import play.Logger;
import services.BreakerAlarms;
import services.ConfigService;
import utils.AppClock;
import utils.CircuitBreaker;
import utils.CircuitBreakers;
import utils.LlmErrorTemplates;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Per-provider circuit breaker for both chat paths: {@link #guard} for the synchronous
 * one (JCLAW-1167) and {@link #beginStream} for the streaming one (JCLAW-1169).
 *
 * <p>{@link #guard} wraps a whole {@link LlmProvider#chat} call — the retry loop
 * inside it included — so an exhausted chat records exactly one failure. Recording
 * per attempt instead would multiply every failure by four and silently move the
 * configured threshold.
 *
 * <p>An open breaker throws before the wire call, in microseconds rather than after
 * four attempts and their backoff, which is what leaves
 * {@link LlmProvider#chatWithFailover} enough of the turn to reach the secondary.
 * The failure is an {@link LlmException.ServerError}: the breaker only opens because
 * the provider was failing, and failover triggers on any {@code LlmException}.
 *
 * <p>Breakers are shared by provider name through {@link CircuitBreakers}, so one
 * provider's outage cannot reach another's.
 */
public final class LlmResilience {

    private LlmResilience() {}

    /** How often {@link #sweep} looks for a stream that has gone quiet. */
    private static final long SWEEP_MILLIS = 5_000L;

    /** Streams being watched for a stall. Empty — and the sweeper unstarted — when the budget is off. */
    private static final Set<StreamGuard> LIVE = ConcurrentHashMap.newKeySet();

    private static final AtomicBoolean SWEEPING = new AtomicBoolean();
    private static volatile @Nullable ScheduledFuture<?> sweepTask;

    // A stalled stream parks its own virtual thread inside an untimed await, so the sweep cannot
    // run there; a platform thread also keeps the timed wait off the VT scheduler (JDK-8373224).
    // newSingleThreadScheduledExecutor creates the thread on first submit, so an install with the
    // stall budget off never starts one.
    private static final ScheduledExecutorService STALL_SWEEPER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                var t = new Thread(r, "llm-stream-stall-sweeper");
                t.setDaemon(true);
                return t;
            });

    /** Settings &gt; LLM Providers &gt; Circuit breaker tuning. */
    public static final String BREAKER_KEY_PREFIX = "llm.breaker.";

    private static final String WINDOW_KEY = "llm.breaker.window";
    private static final String FAILURE_RATE_KEY = "llm.breaker.failure-rate";
    private static final String MIN_CALLS_KEY = "llm.breaker.min-calls";
    private static final String CONSECUTIVE_FAILURES_KEY = "llm.breaker.consecutive-failures";
    private static final String WAIT_SECONDS_KEY = "llm.breaker.wait-seconds";
    private static final String HALF_OPEN_PROBES_KEY = "llm.breaker.half-open-probes";
    private static final String STALL_SECONDS_KEY = "llm.breaker.stall-seconds";
    private static final String SLOW_RATE_KEY = "llm.breaker.slow-rate";
    private static final String STALL_ABORT_SECONDS_KEY = "llm.breaker.stall-abort-seconds";
    private static final String FIRST_CHUNK_SECONDS_KEY = "llm.breaker.first-chunk-seconds";

    /** Each provider's breaker allocates a byte per call in its window, up front. */
    private static final int MAX_WINDOW = 10_000;

    /** A key's value while unset, and the inclusive bounds a written one must fall within. */
    private record BreakerSetting(int fallback, int min, int max) {}

    private static final Map<String, BreakerSetting> SETTINGS = Map.of(
            WINDOW_KEY, new BreakerSetting(10, 1, MAX_WINDOW),
            FAILURE_RATE_KEY, new BreakerSetting(50, 1, 100),
            MIN_CALLS_KEY, new BreakerSetting(3, 1, Integer.MAX_VALUE),
            CONSECUTIVE_FAILURES_KEY, new BreakerSetting(3, 0, Integer.MAX_VALUE),
            WAIT_SECONDS_KEY, new BreakerSetting(60, 0, Integer.MAX_VALUE),
            HALF_OPEN_PROBES_KEY, new BreakerSetting(3, 1, Integer.MAX_VALUE),
            STALL_SECONDS_KEY, new BreakerSetting(30, 0, Integer.MAX_VALUE),
            SLOW_RATE_KEY, new BreakerSetting(50, 0, 100),
            STALL_ABORT_SECONDS_KEY, new BreakerSetting(300, 0, Integer.MAX_VALUE),
            FIRST_CHUNK_SECONDS_KEY, new BreakerSetting(600, 0, Integer.MAX_VALUE));

    /** Fails for a key {@link #SETTINGS} lacks, whose written values {@link #rejectionFor} would let through unchecked. */
    private static int fallback(String key) {
        return Objects.requireNonNull(SETTINGS.get(key), key).fallback();
    }

    /** Registry name for a provider's chat breaker; prefixed so it cannot collide with an MCP server's. */
    public static String breakerName(String providerName) {
        return "llm:" + providerName;
    }

    /** A message naming what {@code value} must be, or null when {@code key} accepts it. */
    public static @Nullable String rejectionFor(String key, @Nullable String value) {
        var setting = SETTINGS.get(key);
        if (setting == null) {
            return null;
        }
        try {
            long n = Long.parseLong(value == null ? "" : value.trim());
            if (n >= setting.min() && n <= setting.max()) {
                return pairRejection(key, n);
            }
        } catch (NumberFormatException _) {
            // rejected below
        }
        return setting.max() == Integer.MAX_VALUE
                ? "%s must be a whole number of at least %d.".formatted(key, setting.min())
                : "%s must be a whole number from %d to %d.".formatted(key, setting.min(), setting.max());
    }

    /** The window holds the latest calls alone, so with a higher min-calls neither rate would ever be judged. */
    private static @Nullable String pairRejection(String key, long n) {
        if (key.equals(MIN_CALLS_KEY) && n > window()) {
            return "%s must be at most %s, which is %d.".formatted(MIN_CALLS_KEY, WINDOW_KEY, window());
        }
        if (key.equals(WINDOW_KEY) && n < minCalls()) {
            return "%s must be at least %s, which is %d. Lower that first."
                    .formatted(WINDOW_KEY, MIN_CALLS_KEY, minCalls());
        }
        return null;
    }

    private static int window() {
        return Math.clamp(ConfigService.getInt(WINDOW_KEY, fallback(WINDOW_KEY)), 1, MAX_WINDOW);
    }

    private static int minCalls() {
        return ConfigService.getInt(MIN_CALLS_KEY, fallback(MIN_CALLS_KEY));
    }

    /**
     * Re-tunes each closed provider breaker after an {@code llm.breaker.*} write. An open or half-open
     * one keeps its state and its old tuning: closing it would call a provider that is failing, or one
     * isolated by hand. Only configured providers are touched, so a breaker minted under any other name
     * is left alone.
     */
    public static void applyConfig() {
        var config = config();
        for (var provider : ProviderRegistry.listAll()) {
            CircuitBreakers.find(breakerName(provider.config().name())).ifPresent(b -> b.retune(config));
        }
    }

    /**
     * Breaker tuning from {@code llm.breaker.*}, read where a provider's breaker is first
     * minted ({@link CircuitBreakers#get}) and by {@link #applyConfig} after a settings change.
     * A window outside its bounds, which an install may still hold from a release that accepted
     * it, counts as the nearer one, since one too large to allocate would fail every call, and a
     * min-calls above the window counts as the window.
     *
     * <p>The slow-call rule reaches only the streaming path: {@link #guard} reports through
     * {@link CircuitBreaker#recordSuccess()}, which carries no duration and is never slow.
     *
     * <p>Sized for a single-operator install, where one exhausted chat can be a twelve-minute
     * retry loop and a day's traffic is a few dozen calls: a small window, a low minimum, and a
     * streak rule that opens on the present rather than on the window's history.
     */
    public static CircuitBreaker.Config config() {
        return CircuitBreaker.Config.of(
                        window(),
                        ConfigService.getInt(FAILURE_RATE_KEY, fallback(FAILURE_RATE_KEY)) / 100.0,
                        Math.min(minCalls(), window()),
                        ConfigService.getInt(WAIT_SECONDS_KEY, fallback(WAIT_SECONDS_KEY)) * 1000L)
                .withHalfOpenPermits(ConfigService.getInt(HALF_OPEN_PROBES_KEY, fallback(HALF_OPEN_PROBES_KEY)))
                .withSlowCalls(ConfigService.getInt(STALL_SECONDS_KEY, fallback(STALL_SECONDS_KEY)) * 1000L,
                        ConfigService.getInt(SLOW_RATE_KEY, fallback(SLOW_RATE_KEY)) / 100.0)
                .withConsecutiveFailures(ConfigService.getInt(CONSECUTIVE_FAILURES_KEY, fallback(CONSECUTIVE_FAILURES_KEY)));
    }

    public static CircuitBreaker breakerFor(String providerName) {
        return CircuitBreakers.find(breakerName(providerName))
                .orElseGet(() -> registerBreaker(providerName));
    }

    private static CircuitBreaker registerBreaker(String providerName) {
        var name = breakerName(providerName);
        return BreakerAlarms.watch(CircuitBreakers.get(name, config()), name, "LLM provider '" + providerName + "'");
    }

    /**
     * How long a stream may produce nothing at all before the sweep abandons it; 0 disables.
     *
     * <p>Generous, and separate from the inter-chunk budget: a cold local model loading weights
     * legitimately takes minutes before its first token, while OkHttp's read timeout is no
     * backstop at all here, because SSE keepalive comments are reads and reset it (JCLAW-1181).
     */
    private static long firstChunkBudgetNanos() {
        return firstChunkBudget().toNanos();
    }

    /**
     * The first-chunk budget as configured. Public because the web chat stream's own ceiling is
     * derived from it (JCLAW-1192): a client cut before this budget elapses reads "client
     * disconnect" instead of the abandonment the sweep was about to deliver.
     */
    public static Duration firstChunkBudget() {
        return Duration.ofSeconds(ConfigService.getInt(FIRST_CHUNK_SECONDS_KEY, fallback(FIRST_CHUNK_SECONDS_KEY)));
    }

    /**
     * How long a stream that has produced chunks may go quiet before the sweep abandons it;
     * 0 disables. Separate from {@code llm.breaker.stall-seconds}, which only decides what the
     * breaker counts as a slow call: a 30 s gap is evidence about the provider, but a local model
     * re-evaluating its context mid-answer pauses that long legitimately, and ending the turn on
     * it would retract nothing and lose the rest of the answer.
     */
    private static long stallAbortBudgetNanos() {
        return ConfigService.getInt(STALL_ABORT_SECONDS_KEY, fallback(STALL_ABORT_SECONDS_KEY)) * 1_000_000_000L;
    }

    /**
     * The fail-fast an open breaker raises, in the one class {@code chatWithFailover} triggers on.
     *
     * <p>An operator's isolation and an autonomous trip are different classes (JCLAW-1170), so a
     * turn that failed because somebody pulled the handle never reads as the provider breaking.
     * The distinction lasts only as long as the manual trip does: once the cooldown elapses and a
     * probe fails, the breaker is open on evidence and reports the ordinary failure.
     *
     * <p>Either carries when the breaker admits calls again, the end of its cooldown: now when no
     * cooldown is running, as for a HALF_OPEN breaker whose probes are all out.
     */
    public static LlmException.BreakerOpen openBreakerFailure(String providerName) {
        var breaker = breakerFor(providerName);
        // Up to the millisecond: the task row and the scheduler's row keep microseconds, and H2 rounds a finer value,
        // which could store a retry a moment before the breaker admits it.
        var reopensAt = AppClock.now().plus(breaker.cooldownRemaining())
                .plusNanos(999_999).truncatedTo(ChronoUnit.MILLIS);
        if (breaker.stats().reason() == CircuitBreaker.Reason.MANUAL_TRIP) {
            return new LlmException.ManuallyIsolated("Circuit breaker for " + providerName
                    + " was opened by the operator: not calling it until it is restored",
                    new LlmErrorTemplates.Failure(LlmErrorTemplates.Remedy.PROVIDER_ISOLATED, providerName, null,
                            null, null), reopensAt);
        }
        return new LlmException.BreakerOpen(
                "Circuit breaker open for " + providerName + ": not calling it until it recovers",
                new LlmErrorTemplates.Failure(LlmErrorTemplates.Remedy.PROVIDER_PAUSED, providerName, null, null,
                        null), reopensAt);
    }

    /**
     * When a call that every provider it asked refused at an open breaker can next get through: the earliest
     * {@link LlmException.BreakerOpen#reopensAt} among those refusals. A failed failover is the fallback's failure
     * carrying the primary's as a suppressed exception, as {@link LlmProvider} throws it. Empty when {@code failure} is
     * no refusal, when a provider it asked failed otherwise, since that one may answer at once, or when a refusal does
     * not say.
     */
    public static Optional<Instant> refusedUntil(@Nullable Throwable failure) {
        if (!(failure instanceof LlmException.BreakerOpen refusal)) return Optional.empty();
        var earliest = refusal.reopensAt();
        if (earliest == null) return Optional.empty();
        for (var other : failure.getSuppressed()) {
            var otherReopens = refusedUntil(other);
            if (otherReopens.isEmpty()) return Optional.empty();
            if (otherReopens.orElseThrow().isBefore(earliest)) earliest = otherReopens.orElseThrow();
        }
        return Optional.of(earliest);
    }

    /**
     * The failure an abandoned stream is ended with, whether it went quiet before its first
     * chunk or after one (JCLAW-1181, JCLAW-1183). {@code quietMillis} is how long it had
     * produced nothing, which is also what separates the two budgets in the message.
     *
     * <p>Deliberately not a {@link LlmException.ServerError}: {@code StreamingAgentRunner}
     * re-streams once on that class, which would buy the caller a second full budget of silence.
     */
    public static LlmException abandonedStreamFailure(String providerName, long quietMillis) {
        return new LlmException("No response from %s for %d s: abandoning the stream"
                .formatted(providerName, quietMillis / 1000L));
    }

    /**
     * Run one whole chat call under {@code providerName}'s breaker, recording a single
     * outcome for it.
     *
     * @throws LlmException.ServerError immediately, without running {@code call}, when the
     *                                  breaker is open
     */
    public static <T> T guard(String providerName, Supplier<T> call) {
        var breaker = breakerFor(providerName);
        var admission = breaker.admit();
        if (!admission.allowed()) throw openBreakerFailure(providerName);
        var reported = false;
        try {
            var result = call.get();
            breaker.recordSuccess(0L, admission.probeWindow());
            reported = true;
            return result;
        } catch (LlmException e) {
            // JCLAW-1166: a ClientError is a request this codebase got wrong, so charging it to
            // the provider would trip the breaker on our own bug rather than on an outage.
            if (!(e instanceof LlmException.ClientError)) {
                breaker.recordFailure(admission.probeWindow());
                reported = true;
            }
            throw e;
        } finally {
            // A HALF_OPEN probe holds a permit until it reports an outcome; stranding one
            // wedges the breaker shut for good, since nothing re-enters HALF_OPEN from
            // HALF_OPEN. A provider that answered 4xx is answering, so report success.
            if (!reported && admission.probe()) breaker.recordSuccess(0L, admission.probeWindow());
        }
    }

    /**
     * Admit one streaming chat under {@code providerName}'s breaker.
     *
     * @return the guard the stream reports its chunks and its outcome to, or {@code null}
     *         when the breaker is open and the caller must fail without reaching the wire
     */
    public static @Nullable StreamGuard beginStream(String providerName) {
        var breaker = breakerFor(providerName);
        var admission = breaker.admit();
        if (!admission.allowed()) return null;
        var guard = new StreamGuard(breaker, System::nanoTime, firstChunkBudgetNanos(), stallAbortBudgetNanos(),
                admission.probeWindow());
        if (guard.stallBudgetNanos > 0L || guard.firstChunkBudgetNanos > 0L || guard.stallAbortNanos > 0L) {
            watch(guard);
        }
        return guard;
    }

    /**
     * The guard for one attempt of a call {@link #guard} charges as a whole: the stream keeps the deadlines
     * that end it, but its outcome is charged to no breaker, so a retry is not a second failure.
     */
    public static StreamGuard beginAttemptStream() {
        var guard = new StreamGuard(null, System::nanoTime, firstChunkBudgetNanos(),
                stallAbortBudgetNanos(), CircuitBreaker.Admission.NOT_A_PROBE);
        if (guard.stallBudgetNanos > 0L || guard.firstChunkBudgetNanos > 0L || guard.stallAbortNanos > 0L) {
            watch(guard);
        }
        return guard;
    }

    /**
     * Test seam: the same guard on a caller-supplied monotonic source, so a stall test needs no
     * sleep. It reports token-less, against whichever HALF_OPEN window is current, so a test can
     * take the permit with {@code allowRequest()} itself.
     */
    public static StreamGuard streamGuardForTest(CircuitBreaker breaker, LongSupplier nanoTime,
                                                 long firstChunkBudgetMillis, long stallAbortMillis) {
        return new StreamGuard(breaker, nanoTime, firstChunkBudgetMillis * 1_000_000L,
                stallAbortMillis * 1_000_000L, CircuitBreaker.ANY_WINDOW);
    }

    private static void watch(StreamGuard guard) {
        LIVE.add(guard);
        if (SWEEPING.compareAndSet(false, true)) {
            sweepTask = STALL_SWEEPER.scheduleWithFixedDelay(
                    LlmResilience::sweep, SWEEP_MILLIS, SWEEP_MILLIS, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * Test seam: the sweep runs every {@code period} from now on, or every five seconds again given null, so a test of a
     * stream abandoned under a one-second stall budget waits that budget, not up to a sweep more. Process-wide, since the
     * sweep runs on a thread of its own: a test that sets it puts it back in a {@code finally}. {@code CapabilityRulesTest}
     * fails the build if anything in {@code app/} calls it.
     */
    public static synchronized void setSweepPeriodForTest(@Nullable Duration period) {
        var millis = period == null ? SWEEP_MILLIS : period.toMillis();
        SWEEPING.set(true);
        var previous = sweepTask;
        if (previous != null) previous.cancel(false);
        sweepTask = STALL_SWEEPER.scheduleWithFixedDelay(LlmResilience::sweep, millis, millis, TimeUnit.MILLISECONDS);
    }

    // scheduleWithFixedDelay drops the task for good on the first throw, so nothing may escape.
    private static void sweep() {
        try {
            LIVE.forEach(StreamGuard::checkDeadlines);
        } catch (RuntimeException e) {
            Logger.warn(e, "Stalled-stream sweep failed");
        }
    }

    /**
     * One streaming chat's breaker outcome, reported exactly once (JCLAW-1169).
     *
     * <p>End-to-end duration cannot separate a healthy long generation from a dead
     * stream — a 90-second answer and a 90-second gap measure the same. What separates
     * them is the gap between chunks, so that is what is folded into the slow-call
     * duration the breaker sees.
     *
     * <p>Two budgets, because a stream that has not started and a stream that has stopped are
     * different facts. Before the first chunk the deadline runs from the dispatch and is generous,
     * since a cold local model loading weights legitimately takes minutes; after it, the gap
     * between chunks is what is measured. JCLAW-1181: the pre-stream case needs its own budget
     * because OkHttp's read timeout does not cover it — SSE keepalive comments are reads, so a
     * provider emitting nothing else resets it for ever.
     *
     * <p>The two are charged differently — a stall mid-answer is a slow call, not a failure, since
     * the stream did deliver content, while silence throughout is a failure — and both can end
     * the stream. A stream past its budget is holding a socket and a parked thread nothing will
     * reclaim, so {@link #onAbandoned} runs on both paths (JCLAW-1183): recording an outcome does
     * not unpark a thread waiting on the stream's own completion. The mid-answer case keeps the
     * charge and the abort on separate budgets, though: the stall budget only decides what the
     * breaker counts as slow, and the stream is ended at the larger abort budget, because a gap
     * that is evidence about the provider is not yet a reason to lose the rest of the answer.
     *
     * <p>A stream that never terminates reports nothing on its own, which would both hide
     * the outage and strand a HALF_OPEN permit for good. {@link #checkDeadlines} is the way
     * out, called from the sweep rather than from the stream's own thread: that thread is
     * parked inside the transport's untimed await for the whole stall.
     */
    public static final class StreamGuard {

        /** Null for one attempt of a call that {@link #guard} charges. */
        private final @Nullable CircuitBreaker breaker;
        private final LongSupplier nanoTime;
        private final long stallBudgetNanos;
        private final long stallAbortNanos;
        private final long firstChunkBudgetNanos;
        private final long dispatchNanos;
        private final int probeWindow;

        private final AtomicBoolean reported = new AtomicBoolean();   // one breaker outcome
        private final AtomicBoolean retired = new AtomicBoolean();    // off the sweep, one release at most
        // armed rather than a sentinel stamp: nanoTime's origin is arbitrary and may be 0.
        private volatile boolean armed;
        private volatile long lastChunkNanos;
        private volatile long worstGapNanos;
        private volatile @Nullable LongConsumer abandon;

        private StreamGuard(@Nullable CircuitBreaker breaker, LongSupplier nanoTime, long firstChunkBudgetNanos,
                            long stallAbortNanos, int probeWindow) {
            this.breaker = breaker;
            this.nanoTime = nanoTime;
            this.firstChunkBudgetNanos = firstChunkBudgetNanos;
            this.stallAbortNanos = stallAbortNanos;
            this.probeWindow = probeWindow;
            this.dispatchNanos = nanoTime.getAsLong();
            var tuning = breaker == null ? null : breaker.config();
            this.stallBudgetNanos = tuning != null && tuning.slowCallsEnabled()
                    ? tuning.slowCallDurationMillis() * 1_000_000L
                    : 0L;
        }

        /**
         * Install what ends the caller's turn and aborts the transport when the sweep abandons
         * this stream, given the milliseconds it had been quiet. Until the dispatch installs it a
         * stream that has produced nothing is left alone: an outcome recorded with nobody to
         * release trades a hang for a quieter hang.
         */
        public void onAbandoned(LongConsumer abandon) {
            this.abandon = abandon;
        }

        /** A chunk reached the caller. */
        public void chunk() {
            var now = nanoTime.getAsLong();
            fold(now);
            lastChunkNanos = now;
            armed = true;
        }

        /** The stream closed cleanly: one success, slow when its worst gap blew the stall budget. */
        public void succeeded() {
            fold(nanoTime.getAsLong());
            retire();
            if (claim()) chargeSuccess(worstGapNanos / 1_000_000L);
        }

        /** The stream failed: one failure, unless it failed on a request this codebase got wrong. */
        public void failed(Throwable error) {
            retire();
            if (!claim()) return;
            if (error instanceof LlmException.ClientError) {
                // The 4xx rule from guard(), with the same HALF_OPEN caveat: a provider that
                // answered is answering, and its probe must hand the permit back either way.
                if (holdsPermit()) chargeSuccess(0L);
                return;
            }
            chargeFailure();
        }

        /**
         * The caller canceled the stream (JF-377), which says nothing about the provider, so no outcome is charged.
         * A HALF_OPEN probe still hands its permit back, by the success the 4xx rule above reports.
         */
        public void cancelled() {
            retire();
            if (claim() && holdsPermit()) chargeSuccess(0L);
        }

        private void chargeSuccess(long worstGapMillis) {
            if (breaker != null) breaker.recordSuccess(worstGapMillis, probeWindow);
        }

        private void chargeFailure() {
            if (breaker != null) breaker.recordFailure(probeWindow);
        }

        private boolean holdsPermit() {
            return probeWindow == CircuitBreaker.ANY_WINDOW
                    ? breaker != null && breaker.state() == CircuitBreaker.State.HALF_OPEN
                    : probeWindow != CircuitBreaker.Admission.NOT_A_PROBE;
        }

        /**
         * Charge a stream that is past one of its budgets while it is still in flight, so an
         * outage of streams that never end still opens the breaker.
         *
         * @return {@code true} when this call is what recorded the outcome
         */
        public boolean checkDeadlines() {
            if (retired.get()) return false;
            return armed ? checkStall() : chargeSilence();
        }

        /**
         * The charge lands at the stall budget and the stream stays watched; the abort lands at
         * its own budget. A stream that resumes between the two keeps its turn, charged as slow.
         */
        private boolean checkStall() {
            var gap = nanoTime.getAsLong() - lastChunkNanos;
            // Unlike the silent case this charges whether or not anyone installed a release: the
            // stream did deliver content, so the breaker learns something either way.
            var charged = stallBudgetNanos > 0L && gap >= stallBudgetNanos && claim();
            if (charged) chargeSuccess(gap / 1_000_000L);
            var release = abandon;
            if (stallAbortNanos > 0L && gap >= stallAbortNanos && release != null && retire()) {
                // An abort budget set under the stall budget still owes the stream its one outcome.
                if (claim()) {
                    chargeSuccess(gap / 1_000_000L);
                    charged = true;
                }
                release.accept(gap / 1_000_000L);
            }
            return charged;
        }

        private boolean chargeSilence() {
            var release = abandon;
            if (firstChunkBudgetNanos == 0L || release == null) return false;
            var silent = nanoTime.getAsLong() - dispatchNanos;
            if (silent < firstChunkBudgetNanos || !claim()) return false;
            // A failure rather than a slow success: nothing succeeded, and pinning it to the
            // slow-call rate would put the unbounded hang back behind llm.breaker.stall-seconds.
            chargeFailure();
            retire();
            release.accept(silent / 1_000_000L);
            return true;
        }

        private void fold(long now) {
            if (!armed) return;
            var gap = now - lastChunkNanos;
            if (gap > worstGapNanos) worstGapNanos = gap;
        }

        private boolean claim() {
            return reported.compareAndSet(false, true);
        }

        /** @return {@code true} when this call took the stream off the sweep, so a release runs at most once. */
        private boolean retire() {
            if (!retired.compareAndSet(false, true)) return false;
            LIVE.remove(this);
            return true;
        }
    }
}
