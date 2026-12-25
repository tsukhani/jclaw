import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.LatencyRowsCache;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The latency dashboard's per-window answer (JF-1512): reused within its TTL, built once however many callers arrive
 * while it is being built, never kept when its build fails, and dropped by a clear.
 */
class LatencyRowsCacheTest extends UnitTest {

    private static final Instant T = Instant.parse("2026-12-26T00:00:00Z");
    private static final Instant SINCE = T.minusSeconds(86_400);

    private final AtomicInteger builds = new AtomicInteger();

    @BeforeEach
    void setup() {
        LatencyRowsCache.clear();
    }

    /** The answer a read at {@code now} gets, where a build answers "build N" for the Nth build. */
    private String readAt(Instant now, String agentId, String channel) {
        var answer = new AtomicReference<String>();
        AppClock.runWith(Clock.fixed(now, ZoneOffset.UTC), () -> answer.set(
                LatencyRowsCache.answer(SINCE, agentId, channel, () -> "build " + builds.incrementAndGet())));
        return answer.get();
    }

    @Test
    void aReadWithinTheTtlReusesTheAnswer() {
        assertEquals("build 1", readAt(T, null, null));
        assertEquals("build 1", readAt(T.plus(LatencyRowsCache.TTL).minusMillis(1), null, null));
        assertEquals(1, builds.get());
    }

    @Test
    void aReadOnceTheTtlHasPassedBuildsAgain() {
        readAt(T, null, null);
        assertEquals("build 2", readAt(T.plus(LatencyRowsCache.TTL), null, null));
    }

    @Test
    void eachAgentAndChannelHasItsOwnAnswer() {
        assertEquals("build 1", readAt(T, null, null));
        assertEquals("build 2", readAt(T, "7", null));
        assertEquals("build 3", readAt(T, null, "web"));
        assertEquals("build 4", readAt(T, "7", "web"));
        assertEquals("build 1", readAt(T, null, null));
    }

    @Test
    void aBuildThatFailsIsNotKept() {
        var thrown = new AtomicReference<RuntimeException>();
        AppClock.runWith(Clock.fixed(T, ZoneOffset.UTC), () -> thrown.set(assertThrows(IllegalStateException.class,
                () -> LatencyRowsCache.answer(SINCE, null, null, () -> {
                    throw new IllegalStateException("the database went away");
                }))));
        assertEquals("the database went away", thrown.get().getMessage());
        assertEquals("build 1", readAt(T, null, null));
    }

    @Test
    void aClearDropsEveryAnswer() {
        readAt(T, null, null);
        readAt(T, "7", null);
        LatencyRowsCache.clear();
        assertEquals("build 3", readAt(T, null, null));
        assertEquals("build 4", readAt(T, "7", null));
    }

    @Test
    void aCallerArrivingWhileTheAnswerIsBuiltWaitsForItInsteadOfBuildingAgain() throws Exception {
        var building = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new AtomicReference<String>();
        var builder = Thread.ofPlatform().start(() -> AppClock.runWith(Clock.fixed(T, ZoneOffset.UTC), () -> first.set(
                LatencyRowsCache.answer(SINCE, null, null, () -> {
                    building.countDown();
                    try {
                        assertTrue(release.await(30, TimeUnit.SECONDS), "never released");
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    return "build " + builds.incrementAndGet();
                }))));
        assertTrue(building.await(30, TimeUnit.SECONDS), "the first build never started");

        var second = new AtomicReference<String>();
        var waiter = Thread.ofPlatform().start(() -> second.set(readAt(T.plusSeconds(1), null, null)));
        AwaitFixture.await().untilAsserted(() -> assertEquals(Thread.State.WAITING, waiter.getState()));

        release.countDown();
        builder.join();
        waiter.join();
        assertEquals("build 1", first.get());
        assertEquals("build 1", second.get());
        assertEquals(1, builds.get());
    }
}
