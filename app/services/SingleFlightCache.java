package services;

import utils.AppClock;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Answers built by an expensive read, each reused for a time to live under its key. A caller that arrives while the
 * answer for its key is being built waits for that build instead of reading again. The dashboard's latency and cost
 * reads both go through it, since a page load sends several of each at once (JF-1512).
 */
public final class SingleFlightCache<K, V> {

    private record Answer<V>(Instant builtAt, CompletableFuture<V> value) {}

    private final Duration ttl;
    private final ConcurrentHashMap<K, Answer<V>> answers = new ConcurrentHashMap<>();

    public SingleFlightCache(Duration ttl) {
        this.ttl = ttl;
    }

    /**
     * The answer under {@code key}, from {@code build} when none is fresh. {@code build} runs on the calling thread, inside
     * its transaction. One that throws leaves nothing behind, and the callers waiting on it get the same failure.
     */
    public V get(K key, Supplier<V> build) {
        var now = AppClock.now();
        answers.values().removeIf(a -> a.value().isDone() && !freshAt(a, now));
        var mine = new CompletableFuture<V>();
        var answer = answers.compute(key, (_, old) -> old != null && freshAt(old, now) ? old : new Answer<>(now, mine));
        if (answer.value() == mine) {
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

    private boolean freshAt(Answer<V> answer, Instant now) {
        return answer.builtAt().plus(ttl).isAfter(now) && !answer.value().isCompletedExceptionally();
    }
}
