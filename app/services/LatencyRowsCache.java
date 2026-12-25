package services;

import org.jspecify.annotations.Nullable;
import utils.AppClock;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The Chat Performance dashboard's latency answer for one window, reused for {@link #TTL}. The dashboard reads it every
 * 5 s and on every page load, and on a live install each read of the 30-day window scanned 205,000 rows and allocated
 * 110 to 270 MB; the e2e suite's opening page loads took the heap from 842 MB to its 2 GB ceiling (JF-1512). A caller
 * that arrives while an answer is being built waits for it instead of scanning again.
 */
public final class LatencyRowsCache {

    public static final Duration TTL = Duration.ofSeconds(60);

    private record Key(Instant since, @Nullable String agentId, @Nullable String channel) {}

    private record Answer(Instant builtAt, CompletableFuture<String> body) {
        boolean freshAt(Instant now) {
            return builtAt.plus(TTL).isAfter(now) && !body.isCompletedExceptionally();
        }
    }

    private static final ConcurrentHashMap<Key, Answer> ANSWERS = new ConcurrentHashMap<>();

    private LatencyRowsCache() {}

    /**
     * The answer for one window, from {@code build} when none is fresh. {@code build} runs on the calling thread, inside
     * its transaction. One that throws leaves nothing behind, and the callers waiting on it get the same failure.
     */
    public static String answer(Instant since, @Nullable String agentId, @Nullable String channel, Supplier<String> build) {
        var now = AppClock.now();
        ANSWERS.values().removeIf(a -> a.body().isDone() && !a.freshAt(now));
        var key = new Key(since, agentId, channel);
        var mine = new CompletableFuture<String>();
        var answer = ANSWERS.compute(key, (_, old) -> old != null && old.freshAt(now) ? old : new Answer(now, mine));
        if (answer.body() == mine) {
            try {
                mine.complete(build.get());
            } catch (RuntimeException e) {
                ANSWERS.remove(key, answer);
                mine.completeExceptionally(e);
                throw e;
            }
        }
        return answer.body().join();
    }

    /** Drops every answer, as when the rows behind them are deleted. */
    public static void clear() {
        ANSWERS.clear();
    }
}
