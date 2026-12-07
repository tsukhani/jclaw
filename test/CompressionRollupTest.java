import models.Agent;
import models.CompressionMetric;
import models.CompressionMetric.Kind;
import models.CompressionRollup;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.UnitTest;
import services.AgentService;
import services.CompressionMetrics;
import services.Tx;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The hourly rollup {@code CompressionMetrics} keeps beside the raw compression rows (JF-659): which group an
 * event joins, that racing writers and a rebuild beside them lose nothing, and that a rebuild from the raw rows
 * reproduces what the writes built. A plain {@code UnitTest}, so each writer thread commits on its own.
 */
class CompressionRollupTest extends UnitTest {

    private static final Instant HOUR = Instant.parse("2100-03-01T10:00:00Z");
    private static final long EPOCH_HOUR = HOUR.getEpochSecond();

    @BeforeEach
    void clearMetrics() {
        CompressionMetrics.reset();
    }

    private static CompressionMetric compression(String agentId, @Nullable String channel, @Nullable String toolName,
                                                 @Nullable String resultHash, int tokensBefore, int tokensAfter,
                                                 Instant at) {
        var m = new CompressionMetric();
        m.kind = Kind.COMPRESSION;
        m.agentId = agentId;
        m.channel = channel;
        m.contentType = "JSON";
        m.algorithm = "json-smartcrush";
        m.toolName = toolName;
        m.resultHash = resultHash;
        m.tokensBefore = tokensBefore;
        m.tokensAfter = tokensAfter;
        m.createdAt = at;
        return m;
    }

    private static CompressionMetric retrieval(String agentId, boolean hit, Instant at) {
        var m = new CompressionMetric();
        m.kind = Kind.CCR_RETRIEVAL;
        m.agentId = agentId;
        m.algorithm = "ccr";
        m.ccrHit = hit;
        m.toolName = hit ? "exec" : null;
        m.resultHash = hit ? "h1" : null;
        m.createdAt = at;
        return m;
    }

    private static CompressionMetric guard(String agentId, String channel, int tokens, Instant at) {
        var m = new CompressionMetric();
        m.kind = Kind.INFLATION_GUARD;
        m.agentId = agentId;
        m.channel = channel;
        m.contentType = "TEXT";
        m.tokensBefore = tokens;
        m.tokensAfter = tokens;
        m.createdAt = at;
        return m;
    }

    /** Every rollup row as {@code key events tokensBefore tokensAfter}, in key order. */
    private static List<String> rollup() {
        return Tx.run(() -> CompressionRollup.<CompressionRollup>findAll().stream()
                .map(r -> r.rollupKey + " " + r.events + " " + r.tokensBefore + " " + r.tokensAfter)
                .sorted()
                .toList());
    }

    private static long rawCount() {
        return Tx.run(() -> CompressionMetric.count());
    }

    private static void deleteRollupOnly() {
        Tx.run(() -> {
            CompressionRollup.deleteAll();
        });
    }

    @Test
    void eachEventJoinsTheGroupOfItsHourAndFields() {
        CompressionMetrics.record(compression("jf659-a", "web", "exec", "h1", 1_000, 100, HOUR.plus(5, ChronoUnit.MINUTES)));
        CompressionMetrics.record(compression("jf659-a", "web", "exec", "h1", 500, 50, HOUR.plusSeconds(3599)));
        CompressionMetrics.record(compression("jf659-a", "web", "exec", "h1", 200, 20, HOUR.plus(1, ChronoUnit.HOURS)));
        CompressionMetrics.record(compression("jf659-a", null, "exec", "h1", 300, 30, HOUR));

        assertEquals(List.of(
                EPOCH_HOUR + "|11:COMPRESSION|7:jf659-a|3:web|4:JSON|15:json-smartcrush|4:exec|2:h1|~ 2 1500 150",
                EPOCH_HOUR + "|11:COMPRESSION|7:jf659-a|~|4:JSON|15:json-smartcrush|4:exec|2:h1|~ 1 300 30",
                (EPOCH_HOUR + 3600) + "|11:COMPRESSION|7:jf659-a|3:web|4:JSON|15:json-smartcrush|4:exec|2:h1|~ 1 200 20"),
                rollup());
    }

    @Test
    void fieldsThatReadAlikeWhenJoinedStayInGroupsOfTheirOwn() {
        CompressionMetrics.record(compression("x|y", "z", null, null, 10, 1, HOUR));
        CompressionMetrics.record(compression("x", "y|z", null, null, 20, 2, HOUR));
        CompressionMetrics.record(compression("jf659-b", null, null, null, 30, 3, HOUR));
        CompressionMetrics.record(compression("jf659-b", "~", null, null, 40, 4, HOUR));

        assertEquals(List.of(
                EPOCH_HOUR + "|11:COMPRESSION|1:x|3:y|z|4:JSON|15:json-smartcrush|~|~|~ 1 20 2",
                EPOCH_HOUR + "|11:COMPRESSION|3:x|y|1:z|4:JSON|15:json-smartcrush|~|~|~ 1 10 1",
                EPOCH_HOUR + "|11:COMPRESSION|7:jf659-b|1:~|4:JSON|15:json-smartcrush|~|~|~ 1 40 4",
                EPOCH_HOUR + "|11:COMPRESSION|7:jf659-b|~|4:JSON|15:json-smartcrush|~|~|~ 1 30 3"),
                rollup());
    }

    @Test
    void anEventInTheLastMicrosecondOfAnHourIsStoredAndCountedInThatHour() {
        var lastMicro = HOUR.plusSeconds(3599).plusNanos(999_999_500L);
        CompressionMetrics.record(compression("jf659-edge", "web", null, null, 10, 1, lastMicro));

        assertEquals(HOUR.plusSeconds(3599).plusNanos(999_999_000L),
                Tx.run(() -> CompressionMetric.<CompressionMetric>findAll().getFirst().createdAt));
        assertEquals(List.of(EPOCH_HOUR + "|11:COMPRESSION|10:jf659-edge|3:web|4:JSON|15:json-smartcrush|~|~|~ 1 10 1"),
                rollup());
        deleteRollupOnly();
        assertEquals(1L, CompressionMetrics.reconcileRollup());
        assertEquals(List.of(EPOCH_HOUR + "|11:COMPRESSION|10:jf659-edge|3:web|4:JSON|15:json-smartcrush|~|~|~ 1 10 1"),
                rollup());
    }

    @Test
    void writersRacingOnANewGroupLoseNoEvent() throws Exception {
        int writers = 8;
        int each = 25;
        var start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        try {
            var done = new ArrayList<Future<?>>();
            for (int w = 0; w < writers; w++) {
                done.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < each; i++) {
                        CompressionMetrics.record(guard("jf659-race", "web", 7, HOUR.plusSeconds(i)));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var f : done) f.get();
        } finally {
            pool.shutdown();
        }

        assertEquals(200L, rawCount());
        assertEquals(List.of(EPOCH_HOUR + "|15:INFLATION_GUARD|10:jf659-race|3:web|4:TEXT|~|~|~|~ 200 1400 1400"),
                rollup());
    }

    @Test
    void aRebuildReproducesTheRollupTheWritesBuiltAndThenLeavesItAlone() {
        CompressionMetrics.record(compression("jf659-r", "web", "exec", "h1", 1_000, 100, HOUR.plusSeconds(10)));
        CompressionMetrics.record(compression("jf659-r", "web", "exec", "h1", 1_000, 100, HOUR.plusSeconds(20)));
        CompressionMetrics.record(compression("jf659-r", null, null, null, 400, 40, HOUR.plus(2, ChronoUnit.HOURS)));
        CompressionMetrics.record(guard("jf659-r", "tg", 300, HOUR.plus(3, ChronoUnit.HOURS)));
        CompressionMetrics.record(retrieval("jf659-r", true, HOUR.plusSeconds(30)));
        CompressionMetrics.record(retrieval("jf659-r", false, HOUR.plusSeconds(40)));
        var built = rollup();
        assertEquals(5, built.size(), "the two first compressions share a group");

        deleteRollupOnly();
        assertEquals(6L, CompressionMetrics.reconcileRollup());
        assertEquals(built, rollup());

        assertEquals(-1L, CompressionMetrics.reconcileRollup());
        assertEquals(built, rollup());
    }

    @Test
    void emptyTablesNeedNoRebuild() {
        assertEquals(-1L, CompressionMetrics.reconcileRollup());
        assertEquals(List.of(), rollup());
    }

    @Test
    void aRebuildCountsTheRowsAReleaseWithoutTheRollupSaved() {
        CompressionMetrics.record(compression("jf659-old", "web", null, null, 100, 10, HOUR));
        Tx.run(() -> {
            for (int i = 0; i < 3; i++) compression("jf659-old", "web", null, null, 100, 10, HOUR.plusSeconds(i)).save();
        });

        assertEquals(4L, CompressionMetrics.reconcileRollup());
        assertEquals(List.of(EPOCH_HOUR + "|11:COMPRESSION|9:jf659-old|3:web|4:JSON|15:json-smartcrush|~|~|~ 4 400 40"),
                rollup());
    }

    /** Adds {@code group} through the upsert {@code reconcileRollup} re-adds each group with. */
    private static void addAsTheRebuildDoes(CompressionRollup group) {
        try {
            var add = CompressionMetrics.class.getDeclaredMethod("add", CompressionRollup.class);
            add.setAccessible(true);
            add.invoke(null, group);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static CompressionRollup group(CompressionMetric m, long events) {
        var g = new CompressionRollup();
        g.hourStart = m.createdAt.truncatedTo(ChronoUnit.HOURS);
        g.kind = m.kind;
        g.agentId = m.agentId;
        g.channel = m.channel;
        g.contentType = m.contentType;
        g.algorithm = m.algorithm;
        g.toolName = m.toolName;
        g.resultHash = m.resultHash;
        g.ccrHit = m.ccrHit;
        g.events = events;
        g.tokensBefore = events * m.tokensBefore;
        g.tokensAfter = events * m.tokensAfter;
        return g;
    }

    private static boolean waitingInsideH2(Thread t) {
        var state = t.getState();
        return (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING)
                && Arrays.stream(t.getStackTrace()).anyMatch(f -> f.getClassName().startsWith("org.h2."));
    }

    /**
     * A writer meets a rebuild's open transaction, which has deleted the rollup and re-added the writer's group
     * (from the raw rows it could see, which exclude the writer's own) either before the writer reaches it or while
     * the writer waits; the rebuild commits only once the writer waits on it.
     */
    private void aWriterWaitsOnARebuildReplacingItsGroup(boolean readdBeforeTheWriter) throws Exception {
        CompressionMetrics.record(compression("jf745", "web", "exec", "h0", 10, 1, HOUR));
        var before = rollup();
        assertEquals(1, before.size());
        var key = before.getFirst().split(" ")[0];

        var deleted = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        var writerThread = new AtomicReference<Thread>();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var rebuild = pool.submit(() -> Tx.run(() -> {
                CompressionRollup.deleteAll();
                if (readdBeforeTheWriter) addAsTheRebuildDoes(group(compression("jf745", "web", "exec", "h0", 10, 1, HOUR), 1));
                deleted.countDown();
                try {
                    if (!commit.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("never told to commit");
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                if (!readdBeforeTheWriter) addAsTheRebuildDoes(group(compression("jf745", "web", "exec", "h0", 10, 1, HOUR), 1));
            }));
            assertTrue(deleted.await(30, TimeUnit.SECONDS), "the rebuild deleted the rollup");
            var writer = pool.submit(() -> {
                writerThread.set(Thread.currentThread());
                CompressionMetrics.record(compression("jf745", "web", "exec", "h0", 10, 1, HOUR));
                return null;
            });
            try {
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (writerThread.get() == null || !waitingInsideH2(writerThread.get())) {
                    assertFalse(writer.isDone(), "the writer finished without waiting on the rebuild, so this measured nothing");
                    assertTrue(System.nanoTime() < until, "the writer never waited on the rebuild");
                    Thread.sleep(2);
                }
            } finally {
                commit.countDown();
            }
            rebuild.get(30, TimeUnit.SECONDS);
            writer.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdown();
        }

        assertEquals(2L, rawCount());
        assertEquals(List.of(key + " 2 20 2"), rollup());
    }

    @Test
    void aWriterThatWaitedOnARebuildThatHadReaddedItsGroupStillCountsItsEvent() throws Exception {
        aWriterWaitsOnARebuildReplacingItsGroup(true);
    }

    @Test
    void aWriterThatWaitedOnARebuildThatReaddsItsGroupAfterwardsStillCountsItsEvent() throws Exception {
        aWriterWaitsOnARebuildReplacingItsGroup(false);
    }

    @Test
    void aRebuildBesideLiveWritersLeavesTheRollupEqualToTheRawRows() throws Exception {
        var writing = new AtomicBoolean(true);
        var start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            var writers = new ArrayList<Future<?>>();
            for (int w = 0; w < 4; w++) {
                var agent = "jf659-live-" + (w % 2);
                writers.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 60; i++) {
                        CompressionMetrics.record(compression(agent, "web", "exec", "h" + (i % 3), 10, 1,
                                HOUR.plus(i % 4, ChronoUnit.HOURS)));
                    }
                    return null;
                }));
            }
            var rebuilds = pool.submit(() -> {
                start.await();
                int rebuilt = 0;
                while (writing.get()) {
                    // A row saved past the rollup forces each pass to rebuild while the writers run.
                    Tx.run(() -> {
                        compression("jf659-live-0", "web", "exec", "h0", 10, 1, HOUR).save();
                    });
                    if (CompressionMetrics.reconcileRollup() >= 0) rebuilt++;
                }
                return rebuilt;
            });
            start.countDown();
            for (var f : writers) f.get();
            writing.set(false);
            assertTrue(rebuilds.get() > 0, "no rebuild ran beside the writers, so this test measured nothing");
        } finally {
            pool.shutdown();
        }

        var live = rollup();
        long events = live.stream().mapToLong(line -> Long.parseLong(line.split(" ")[1])).sum();
        assertEquals(rawCount(), events);
        deleteRollupOnly();
        CompressionMetrics.reconcileRollup();
        assertEquals(rollup(), live, "each group holds exactly the raw rows of its hour and fields");
    }

    @Test
    void resetClearsTheRollupWithTheRows() {
        CompressionMetrics.record(compression("jf659-reset", "web", null, null, 100, 10, HOUR));
        CompressionMetrics.record(retrieval("jf659-reset", true, HOUR));

        assertEquals(2L, CompressionMetrics.reset());
        assertEquals(0L, rawCount());
        assertEquals(List.of(), rollup());
    }

    @Test
    void recordingAnEventLeavesTheEntityCacheAlone() {
        var agent = Tx.run(() -> AgentService.create("jf659-cache-" + System.nanoTime(), "test-provider", "test-model"));
        try {
            var cache = Tx.run(() -> JPA.em().getEntityManagerFactory().getCache());
            Tx.run(() -> Agent.findById(agent.id));
            assertTrue(cache.contains(Agent.class, agent.id), "the agent must be cached first, or this measures nothing");

            CompressionMetrics.record(compression("jf659-cache", "web", null, null, 100, 10, HOUR));

            assertTrue(cache.contains(Agent.class, agent.id));
        } finally {
            Tx.run(() -> AgentService.delete(Agent.findById(agent.id)));
        }
    }
}
