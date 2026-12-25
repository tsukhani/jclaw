package services;

import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * The Chat Performance dashboard's latency answer for one window, reused for {@link #TTL}. The dashboard reads it every
 * 5 s and on every page load, and on a live install each read of the 30-day window scanned 205,000 rows and allocated
 * 110 to 270 MB; the e2e suite's opening page loads took the heap from 842 MB to its 2 GB ceiling (JF-1512).
 */
public final class LatencyRowsCache {

    public static final Duration TTL = Duration.ofSeconds(60);

    private record Key(Instant since, @Nullable String agentId, @Nullable String channel) {}

    // An answer is about 45 KB; the dashboard asks for a handful of windows and filters.
    private static final SingleFlightCache<Key, String> ANSWERS = new SingleFlightCache<>(TTL, 32);

    private LatencyRowsCache() {}

    /** The answer for one window, from {@code build} when none is fresh, as {@link SingleFlightCache#get} describes. */
    public static String answer(Instant since, @Nullable String agentId, @Nullable String channel, Supplier<String> build) {
        return ANSWERS.get(new Key(since, agentId, channel), build);
    }

    /** Drops every answer, as when the rows behind them are deleted. */
    public static void clear() {
        ANSWERS.clear();
    }
}
