import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.SingleFlightCache;
import utils.AppClock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The cache's keys come from request parameters, so it keeps a bounded number of answers, and a newer version of an
 * answer's data replaces it rather than sitting beside it (JF-1512). Its time to live and single flight are pinned by
 * {@code LatencyRowsCacheTest}.
 */
class SingleFlightCacheTest extends UnitTest {

    private static final Instant T = Instant.parse("2026-12-20T10:00:00Z");

    private final AtomicInteger builds = new AtomicInteger();

    @Test
    void aReadUnderTheSameVersionReusesTheAnswer() {
        var cache = new SingleFlightCache<String, String>(Duration.ofSeconds(60), 4);

        assertEquals("build 1", readAt(cache, T, "window", "v1"));
        assertEquals("build 1", readAt(cache, T.plusSeconds(1), "window", "v1"));
    }

    @Test
    void aNewVersionRebuildsAndReplacesTheAnswer() {
        var cache = new SingleFlightCache<String, String>(Duration.ofSeconds(60), 4);
        assertEquals("build 1", readAt(cache, T, "window", "v1"));

        assertEquals("build 2", readAt(cache, T.plusSeconds(1), "window", "v2"));
        assertEquals("build 2", readAt(cache, T.plusSeconds(2), "window", "v2"));
        // The v1 answer was replaced, not kept: asking for it again builds it anew.
        assertEquals("build 3", readAt(cache, T.plusSeconds(3), "window", "v1"));
    }

    @Test
    void beyondTheMaximumTheOldestAnswerIsDroppedAndTheNewerOnesKept() {
        var cache = new SingleFlightCache<String, String>(Duration.ofSeconds(60), 2);
        assertEquals("build 1", readAt(cache, T, "oldest", null));
        assertEquals("build 2", readAt(cache, T.plusSeconds(1), "middle", null));

        assertEquals("build 3", readAt(cache, T.plusSeconds(2), "newest", null));

        assertEquals("build 2", readAt(cache, T.plusSeconds(3), "middle", null));
        assertEquals("build 3", readAt(cache, T.plusSeconds(3), "newest", null));
        assertEquals("build 4", readAt(cache, T.plusSeconds(3), "oldest", null));
    }

    @Test
    void atTheMaximumNothingIsDropped() {
        var cache = new SingleFlightCache<String, String>(Duration.ofSeconds(60), 2);
        assertEquals("build 1", readAt(cache, T, "first", null));
        assertEquals("build 2", readAt(cache, T.plusSeconds(1), "second", null));

        assertEquals("build 1", readAt(cache, T.plusSeconds(2), "first", null));
        assertEquals("build 2", readAt(cache, T.plusSeconds(2), "second", null));
    }

    private String readAt(SingleFlightCache<String, String> cache, Instant now, String key, String version) {
        var answer = new AtomicReference<String>();
        AppClock.runWith(Clock.fixed(now, ZoneOffset.UTC),
                () -> answer.set(cache.get(key, version, () -> "build " + builds.incrementAndGet())));
        return answer.get();
    }
}
