package services;

import org.jspecify.annotations.Nullable;
import utils.AppClock;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Answers built by an expensive read, each reused for a time to live under its key. A caller that arrives while the
 * answer for its key is being built waits for that build instead of reading again. The dashboard's latency and cost
 * reads both go through it, since a page load sends several of each at once (JF-1512).
 *
 * <p>Keys come from request parameters, so the cache keeps at most {@code maxEntries}, dropping the oldest finished
 * answer beyond that, and an answer built under an older version of its data is replaced under the same key, not
 * kept beside the new one.
 */
public final class SingleFlightCache<K, V> {

    private record Answer<V>(Instant builtAt, @Nullable Object version, CompletableFuture<V> value) {}

    private final Duration ttl;
    private final int maxEntries;
    private final ConcurrentHashMap<K, Answer<V>> answers = new ConcurrentHashMap<>();

    public SingleFlightCache(Duration ttl, int maxEntries) {
        this.ttl = ttl;
        this.maxEntries = maxEntries;
    }

    /** {@link #get(Object, Object, Supplier)} for data with no version: only the time to live retires an answer. */
    public V get(K key, Supplier<V> build) {
        return get(key, null, build);
    }

    /**
     * The answer under {@code key} built for {@code version} of its data, from {@code build} when none is fresh.
     * {@code build} runs on the calling thread, inside its transaction. One that throws leaves nothing behind, and the
     * callers waiting on it get the same failure.
     */
    public V get(K key, @Nullable Object version, Supplier<V> build) {
        var now = AppClock.now();
        answers.values().removeIf(a -> a.value().isDone() && !freshAt(a, now));
        var mine = new CompletableFuture<V>();
        var answer = answers.compute(key, (_, old) -> old != null && freshAt(old, now)
                && Objects.equals(old.version(), version) ? old : new Answer<>(now, version, mine));
        if (answer.value() == mine) {
            evictBeyondMax(key);
            try {
                mine.complete(build.get());
            } catch (RuntimeException e) {
                answers.remove(key, answer);
                mine.completeExceptionally(e);
                throw e;
            }
        }
        return answer.value().join();
    }

    /** Drops every answer, as when the rows behind them are deleted. */
    public void clear() {
        answers.clear();
    }

    // Answers still being built are kept: a caller is waiting on each, and there are no more of them than callers.
    private void evictBeyondMax(K newest) {
        while (answers.size() > maxEntries) {
            var oldest = answers.entrySet().stream()
                    .filter(e -> !e.getKey().equals(newest) && e.getValue().value().isDone())
                    .min(Comparator.comparing(e -> e.getValue().builtAt()));
            if (oldest.isEmpty()) return;
            answers.remove(oldest.orElseThrow().getKey(), oldest.orElseThrow().getValue());
        }
    }

    private boolean freshAt(Answer<V> answer, Instant now) {
        return answer.builtAt().plus(ttl).isAfter(now) && !answer.value().isCompletedExceptionally();
    }
}
