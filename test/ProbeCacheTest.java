import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ProbeCache;
import utils.AppClock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

class ProbeCacheTest extends UnitTest {

    record Result(boolean ok, String reason) {}

    private static final Instant T0 = Instant.parse("2026-12-14T09:00:00Z");
    private static final Result UNRUN = new Result(false, "probe has not run yet");
    private static final Result BROKEN = new Result(false, "ffmpeg -version exited 134");
    private static final Result FIXED = new Result(true, "available");

    /** Stands in for the process a real probe starts: returns its results in turn and counts the runs. */
    private static final class ScriptedProbe implements Supplier<Result> {
        private final ArrayDeque<Result> results;
        final AtomicInteger runs = new AtomicInteger();

        ScriptedProbe(Result... results) {
            this.results = new ArrayDeque<>(List.of(results));
        }

        @Override
        public Result get() {
            runs.incrementAndGet();
            return results.size() > 1 ? results.pollFirst() : results.peekFirst();
        }
    }

    private static Result at(Instant when, ProbeCache<Result> cache, ScriptedProbe probe) {
        return AppClock.callWith(Clock.fixed(when, ZoneOffset.UTC), () -> cache.currentOrProbe(probe, Result::ok));
    }

    private static ProbeCache<Result> cacheHolding(Result result, Instant when) {
        var cache = new ProbeCache<>(UNRUN);
        AppClock.runWith(Clock.fixed(when, ZoneOffset.UTC), () -> cache.set(result));
        return cache;
    }

    @Test
    void aFailedProbeIsRunAgainOnceTheRetryWindowHasPassed() {
        var cache = cacheHolding(BROKEN, T0);
        var probe = new ScriptedProbe(FIXED);

        assertEquals(BROKEN, at(T0.plus(ProbeCache.RETRY_FAILED_AFTER).minusMillis(1), cache, probe));
        assertEquals(0, probe.runs.get());

        assertEquals(FIXED, at(T0.plus(ProbeCache.RETRY_FAILED_AFTER), cache, probe));
        assertEquals(1, probe.runs.get());
        assertEquals(FIXED, cache.get());
    }

    @Test
    void aProbeThatFailsAgainWaitsAnotherWholeWindow() {
        var cache = cacheHolding(BROKEN, T0);
        var probe = new ScriptedProbe(BROKEN, FIXED);
        var firstRetry = T0.plus(ProbeCache.RETRY_FAILED_AFTER);

        assertEquals(BROKEN, at(firstRetry, cache, probe));
        assertEquals(1, probe.runs.get());

        assertEquals(BROKEN, at(firstRetry.plus(ProbeCache.RETRY_FAILED_AFTER).minusMillis(1), cache, probe));
        assertEquals(1, probe.runs.get());

        assertEquals(FIXED, at(firstRetry.plus(ProbeCache.RETRY_FAILED_AFTER), cache, probe));
        assertEquals(2, probe.runs.get());
    }

    @Test
    void aSuccessIsKeptWithoutProbingAgain() {
        var cache = cacheHolding(FIXED, T0);
        var probe = new ScriptedProbe(BROKEN);

        assertEquals(FIXED, at(T0.plus(Duration.ofDays(1)), cache, probe));
        assertEquals(0, probe.runs.get());
    }

    @Test
    void theFirstUseProbesAndAFailureFoundThenIsKeptForTheWindow() {
        var cache = new ProbeCache<>(UNRUN);
        var probe = new ScriptedProbe(BROKEN, FIXED);

        assertEquals(BROKEN, at(T0, cache, probe));
        assertEquals(1, probe.runs.get());

        assertEquals(BROKEN, at(T0.plusSeconds(1), cache, probe));
        assertEquals(1, probe.runs.get());
    }

    @Test
    void whileOneCallerRetriesAFailureTheOthersGetTheFailureWithoutWaiting() throws Exception {
        var cache = cacheHolding(BROKEN, T0);
        var retryAt = T0.plus(ProbeCache.RETRY_FAILED_AFTER);
        var probing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var runs = new AtomicInteger();
        Supplier<Result> slowProbe = () -> {
            runs.incrementAndGet();
            probing.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return FIXED;
        };

        // The binding does not cross into another thread, so the retrying caller binds its own clock.
        var retrying = CompletableFuture.supplyAsync(() -> AppClock.callWith(Clock.fixed(retryAt, ZoneOffset.UTC),
                () -> cache.currentOrProbe(slowProbe, Result::ok)));
        try {
            assertTrue(probing.await(10, TimeUnit.SECONDS), "the first caller started the retry");

            var other = AppClock.callWith(Clock.fixed(retryAt, ZoneOffset.UTC),
                    () -> cache.currentOrProbe(slowProbe, Result::ok));
            assertEquals(BROKEN, other);
            assertEquals(1, runs.get());
        } finally {
            release.countDown();
        }
        assertEquals(FIXED, retrying.get(10, TimeUnit.SECONDS));
    }

    @Test
    void aResultForcedForATestIsNotProbedAgainUntilTheForceIsLifted() {
        var cache = new ProbeCache<>(UNRUN);
        var probe = new ScriptedProbe(FIXED);

        cache.setForTest(BROKEN);
        assertEquals(BROKEN, at(T0.plus(Duration.ofDays(1)), cache, probe));
        assertEquals(0, probe.runs.get());

        cache.setForTest(null);
        assertEquals(FIXED, at(T0.plus(Duration.ofDays(1)), cache, probe));
        assertEquals(1, probe.runs.get());
    }

    @Test
    void puttingBackASavedNotYetRunResultLetsTheNextUseProbe() {
        var cache = new ProbeCache<>(UNRUN);
        var saved = cache.get();
        cache.setForTest(FIXED);
        cache.setForTest(saved);
        var probe = new ScriptedProbe(BROKEN);

        assertEquals(BROKEN, at(T0, cache, probe));
        assertEquals(1, probe.runs.get());
    }
}
