package services;

import org.jspecify.annotations.Nullable;
import utils.AppClock;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Thread-safe cached cell for a probe result. Holds an "unrun" sentinel until
 * the first probe lands, exposes the current value, and offers a test seam to
 * force a result without invoking the underlying probe.
 *
 * <p>Extracted from the per-engine probe classes ({@link OllamaLocalProbe},
 * {@link LmStudioProbe}, {@link services.transcription.FfmpegProbe},
 * {@link services.UvProbe}), which all wrapped their own typed
 * result record in this identical holder scaffolding. Each probe keeps its own
 * public {@code ProbeResult} record and static facade; only the caching
 * mechanism is shared here.
 *
 * @param <T> the probe's result type
 */
public final class ProbeCache<T> {

    /**
     * How long {@link #currentOrProbe} keeps a failed result before probing again. A probe waits up to
     * five seconds for a binary that hangs, so a failure is not re-probed on every call.
     */
    public static final Duration RETRY_FAILED_AFTER = Duration.ofSeconds(10);

    private final T unrun;
    private final AtomicReference<T> ref;
    private final AtomicReference<Instant> probedAt = new AtomicReference<>(Instant.EPOCH);
    private volatile boolean pinnedForTest;

    public ProbeCache(T unrun) {
        this.unrun = unrun;
        this.ref = new AtomicReference<>(unrun);
    }

    /** Current cached result; the unrun sentinel until {@link #set} has run. */
    public T get() {
        // Seeded with the unrun sentinel and only ever set() to a non-null result.
        return Objects.requireNonNull(ref.get());
    }

    /** True when {@code value} is still the unrun sentinel (identity compare). */
    public boolean isUnrun(T value) {
        return value == unrun;
    }

    /**
     * The cached result, running {@code probe} on first use and again for a failed result once
     * {@link #RETRY_FAILED_AFTER} has passed since the last probe: a missing or broken binary can be fixed
     * while JClaw runs (JF-1040). A successful result is kept. While one caller re-probes, the others get the
     * cached failure without waiting for it.
     */
    public T currentOrProbe(Supplier<T> probe, Predicate<T> available) {
        var cached = get();
        if (pinnedForTest) return cached;
        if (isUnrun(cached)) return set(probe.get());
        if (available.test(cached)) return cached;
        var last = Objects.requireNonNull(probedAt.get());
        var now = AppClock.now();
        if (now.isBefore(last.plus(RETRY_FAILED_AFTER)) || !probedAt.compareAndSet(last, now)) return cached;
        return set(probe.get());
    }

    /** Cache and return {@code value}. */
    public T set(T value) {
        probedAt.set(AppClock.now());
        ref.set(value);
        return value;
    }

    /**
     * Test seam: force a cached result, which {@link #currentOrProbe} then keeps without probing, or reset to the
     * unrun sentinel when {@code null}. Putting back a saved unrun sentinel resets as {@code null} does, so the
     * next use still probes.
     */
    public void setForTest(@Nullable T forced) {
        pinnedForTest = forced != null && forced != unrun;
        ref.set(forced == null ? unrun : forced);
    }
}
