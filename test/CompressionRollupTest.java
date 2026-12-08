import jobs.CompressionRollupJob;
import models.Agent;
import models.CompressionMetric;
import models.CompressionMetric.Kind;
import models.CompressionRollup;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Invoker;
import play.db.jpa.JPA;
import play.jobs.Job;
import play.test.UnitTest;
import services.AgentService;
import services.CompressionMetrics;
import services.CompressionMetrics.RebuildProbe;
import services.CompressionMetrics.Rebuilt;
import services.CompressionMetrics.RollupRead;
import services.Tx;

import java.time.Duration;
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
 * event joins, that racing writers and a rebuild beside them lose nothing, that a rebuild from the raw rows
 * reproduces what the writes built, and that it sets right only the hours that differ, a day per transaction, keeping
 * the hours older than the raw rows (JF-907). A plain {@code UnitTest}, so each writer thread commits on its own.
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
        assertEquals(new Rebuilt(1, 1), CompressionMetrics.reconcileRollup());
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
        assertEquals(new Rebuilt(3, 6), CompressionMetrics.reconcileRollup());
        assertEquals(built, rollup());

        assertEquals(Rebuilt.NONE, CompressionMetrics.reconcileRollup());
        assertEquals(built, rollup());
    }

    @Test
    void emptyTablesNeedNoRebuild() {
        assertEquals(Rebuilt.NONE, CompressionMetrics.reconcileRollup());
        assertEquals(List.of(), rollup());
    }

    @Test
    void aRebuildCountsTheRowsAReleaseWithoutTheRollupSaved() {
        CompressionMetrics.record(compression("jf659-old", "web", null, null, 100, 10, HOUR));
        Tx.run(() -> {
            for (int i = 0; i < 3; i++) compression("jf659-old", "web", null, null, 100, 10, HOUR.plusSeconds(i)).save();
        });

        assertEquals(new Rebuilt(1, 4), CompressionMetrics.reconcileRollup());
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
                    if (CompressionMetrics.reconcileRollup().hours() > 0) rebuilt++;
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

    // ─── JF-907: a reconcile rebuilds only the hours whose counts differ, a day per transaction ───

    /** {@code m} saved alone, as a release without the rollup saved it. */
    private static void saveRawOnly(CompressionMetric m) {
        Tx.run(() -> {
            m.save();
        });
    }

    private static void deleteRawBefore(Instant cutoff) {
        Tx.run(() -> {
            CompressionMetric.delete("createdAt < ?1", cutoff);
        });
    }

    private static void deleteRaw(String agentId) {
        Tx.run(() -> {
            CompressionMetric.delete("agentId = ?1", agentId);
        });
    }

    private static Rebuilt reconcile(List<RollupRead> reads) {
        return CompressionMetrics.callWithRebuildProbeForTest(reads::add, CompressionMetrics::reconcileRollup);
    }

    private static RollupRead read(Kind kind, Instant from, int hours, int groups) {
        return new RollupRead(kind, from, from.plus(hours, ChronoUnit.HOURS), groups);
    }

    private static String line(Instant hour, String kind, String agentId, String channel, String rest, long events,
                               long tokensBefore, long tokensAfter) {
        return hour.getEpochSecond() + "|" + kind.length() + ":" + kind + "|" + agentId.length() + ":" + agentId + "|"
                + channel.length() + ":" + channel + "|" + rest + " " + events + " " + tokensBefore + " " + tokensAfter;
    }

    private static final String JSON_EXEC = "4:JSON|15:json-smartcrush|4:exec|2:h1|~";
    private static final String JSON_BARE = "4:JSON|15:json-smartcrush|~|~|~";

    @Test
    void equalCountsRebuildNothingAndReadNoHour() {
        CompressionMetrics.record(compression("jf907-eq", "web", "exec", "h1", 100, 10, HOUR));
        CompressionMetrics.record(guard("jf907-eq", "web", 50, HOUR.plus(1, ChronoUnit.HOURS)));
        var built = rollup();

        var reads = new ArrayList<RollupRead>();
        assertEquals(Rebuilt.NONE, reconcile(reads));
        assertEquals(List.of(), reads);
        assertEquals(built, rollup());
    }

    @Test
    void anHourShortIsTheOnlyHourRebuiltAndTheOtherHoursAreUntouched() {
        for (int h = 0; h < 3; h++) {
            CompressionMetrics.record(compression("jf907-a", "web", "exec", "h1", 100, 10, HOUR.plus(h, ChronoUnit.HOURS)));
        }
        var middle = HOUR.plus(1, ChronoUnit.HOURS);
        saveRawOnly(compression("jf907-a", "web", "exec", "h1", 200, 20, middle.plusSeconds(5)));
        saveRawOnly(compression("jf907-a", "tg", "exec", "h1", 300, 30, middle.plusSeconds(6)));

        var reads = new ArrayList<RollupRead>();
        assertEquals(new Rebuilt(1, 3), reconcile(reads));
        assertEquals(List.of(read(Kind.COMPRESSION, middle, 1, 2)), reads);
        assertEquals(List.of(
                line(HOUR, "COMPRESSION", "jf907-a", "web", JSON_EXEC, 1, 100, 10),
                line(middle, "COMPRESSION", "jf907-a", "tg", JSON_EXEC, 1, 300, 30),
                line(middle, "COMPRESSION", "jf907-a", "web", JSON_EXEC, 2, 300, 30),
                line(HOUR.plus(2, ChronoUnit.HOURS), "COMPRESSION", "jf907-a", "web", JSON_EXEC, 1, 100, 10)),
                rollup());
    }

    @Test
    void rawRowsDeletedBeforeAnHourKeepTheRollupHoursBeforeItAndTheNextStartRebuildsNothing() {
        CompressionMetrics.record(compression("jf907-cut", "web", "exec", "h1", 100, 10, HOUR));
        CompressionMetrics.record(guard("jf907-cut", "web", 40, HOUR.plusSeconds(30)));
        CompressionMetrics.record(compression("jf907-cut", "web", "exec", "h1", 100, 10, HOUR.plus(1, ChronoUnit.HOURS)));
        CompressionMetrics.record(compression("jf907-cut", "web", "exec", "h1", 100, 10, HOUR.plus(2, ChronoUnit.HOURS)));
        var built = rollup();
        deleteRawBefore(HOUR.plus(1, ChronoUnit.HOURS));
        assertEquals(2L, rawCount());

        var reads = new ArrayList<RollupRead>();
        assertEquals(Rebuilt.NONE, reconcile(reads));
        assertEquals(List.of(), reads);
        assertEquals(built, rollup());
        assertEquals(Rebuilt.NONE, CompressionMetrics.reconcileRollup());
        assertEquals(built, rollup());
    }

    @Test
    void withEveryRawRowDeletedTheWholeRollupIsKept() {
        CompressionMetrics.record(compression("jf907-all", "web", "exec", "h1", 100, 10, HOUR));
        CompressionMetrics.record(retrieval("jf907-all", true, HOUR.plus(1, ChronoUnit.HOURS)));
        var built = rollup();
        deleteRaw("jf907-all");

        var reads = new ArrayList<RollupRead>();
        assertEquals(Rebuilt.NONE, reconcile(reads));
        assertEquals(List.of(), reads);
        assertEquals(built, rollup());
    }

    @Test
    void anHourShortAfterACutoffIsRebuiltAndTheHoursBeforeTheCutoffAreKept() {
        for (int h = 0; h < 3; h++) {
            CompressionMetrics.record(compression("jf907-b", "web", "exec", "h1", 100, 10, HOUR.plus(h, ChronoUnit.HOURS)));
        }
        deleteRawBefore(HOUR.plus(1, ChronoUnit.HOURS));
        var last = HOUR.plus(2, ChronoUnit.HOURS);
        saveRawOnly(compression("jf907-b", "web", "exec", "h1", 100, 10, last.plusSeconds(1)));

        var reads = new ArrayList<RollupRead>();
        assertEquals(new Rebuilt(1, 2), reconcile(reads));
        assertEquals(List.of(read(Kind.COMPRESSION, last, 1, 1)), reads);
        assertEquals(List.of(
                line(HOUR, "COMPRESSION", "jf907-b", "web", JSON_EXEC, 1, 100, 10),
                line(HOUR.plus(1, ChronoUnit.HOURS), "COMPRESSION", "jf907-b", "web", JSON_EXEC, 1, 100, 10),
                line(last, "COMPRESSION", "jf907-b", "web", JSON_EXEC, 2, 200, 20)),
                rollup());
    }

    @Test
    void aGroupWhoseRawRowsAreAllGoneIsRemovedNotLeftAtZero() {
        var next = HOUR.plus(1, ChronoUnit.HOURS);
        CompressionMetrics.record(compression("jf907-c", "web", "exec", "h1", 100, 10, HOUR));
        CompressionMetrics.record(compression("jf907-c", "web", "exec", "h1", 100, 10, next));
        CompressionMetrics.record(compression("jf907-gone", "web", "exec", "h1", 100, 10, next));
        deleteRaw("jf907-gone");

        var reads = new ArrayList<RollupRead>();
        assertEquals(new Rebuilt(1, 0), reconcile(reads));
        assertEquals(List.of(read(Kind.COMPRESSION, next, 1, 1)), reads);
        assertEquals(List.of(
                line(HOUR, "COMPRESSION", "jf907-c", "web", JSON_EXEC, 1, 100, 10),
                line(next, "COMPRESSION", "jf907-c", "web", JSON_EXEC, 1, 100, 10)),
                rollup());
    }

    private static long committedRollupEvents() {
        return SeparateTx.run(() -> ((Number) JPA.em()
                .createNativeQuery("SELECT COALESCE(SUM(events), 0) FROM compression_rollups").getSingleResult())
                .longValue());
    }

    @Test
    void aRebuildReadsOneKindOfOneDayAtATimeAndCommitsEachDayBeforeReadingTheNext() {
        var day2 = HOUR.plus(1, ChronoUnit.DAYS);
        var day3 = HOUR.plus(2, ChronoUnit.DAYS);
        var events = List.of(
                compression("jf907-d", "web", "exec", "h1", 100, 10, HOUR),
                compression("jf907-d", "web", "exec", "h1", 100, 10, HOUR.plusSeconds(1)),
                compression("jf907-d", "web", "exec", "h1", 100, 10, HOUR.plus(3, ChronoUnit.HOURS)),
                retrieval("jf907-d", true, HOUR.plus(1, ChronoUnit.HOURS)),
                guard("jf907-d", "tg", 70, day2),
                compression("jf907-d", "web", null, null, 50, 5, day3.plus(13, ChronoUnit.HOURS)));
        for (var m : events) CompressionMetrics.record(m);
        var written = rollup();
        deleteRollupOnly();

        var reads = new ArrayList<RollupRead>();
        var committedAtEachRead = new ArrayList<Long>();
        var rebuilt = CompressionMetrics.callWithRebuildProbeForTest(new RebuildProbe() {
            @Override
            public void opened(Kind kind, Instant from, Instant to) {
                committedAtEachRead.add(committedRollupEvents());
            }

            @Override
            public void applied(RollupRead read) {
                reads.add(read);
            }
        }, CompressionMetrics::reconcileRollup);

        assertEquals(new Rebuilt(5, 6), rebuilt);
        assertEquals(List.of(
                read(Kind.COMPRESSION, HOUR, 4, 2),
                read(Kind.CCR_RETRIEVAL, HOUR.plus(1, ChronoUnit.HOURS), 1, 1),
                read(Kind.INFLATION_GUARD, day2, 1, 1),
                read(Kind.COMPRESSION, day3.plus(13, ChronoUnit.HOURS), 1, 1)), reads);
        assertEquals(List.of(0L, 0L, 4L, 5L), committedAtEachRead,
                "each day's groups reach another connection once its day ends, and not before");
        assertEquals(written, rollup());
    }

    @Test
    void aMetricWrittenWhileTheRebuildHoldsItsReadIsCountedOnceAndWaitsOnNothing() throws Exception {
        // K's rollup is two short and J's one over, so the hour differs by one and both groups are set right.
        CompressionMetrics.record(compression("jf907-k", "web", null, null, 10, 1, HOUR));
        saveRawOnly(compression("jf907-k", "web", null, null, 10, 1, HOUR.plusSeconds(1)));
        saveRawOnly(compression("jf907-k", "web", null, null, 10, 1, HOUR.plusSeconds(2)));
        CompressionMetrics.record(compression("jf907-j", "web", null, null, 10, 1, HOUR));
        deleteRaw("jf907-j");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        var writes = new ArrayList<Future<?>>();
        Rebuilt rebuilt;
        try {
            rebuilt = CompressionMetrics.callWithRebuildProbeForTest(new RebuildProbe() {
                @Override
                public void opened(Kind kind, Instant from, Instant to) {
                    var write = pool.submit(() -> {
                        for (var agent : List.of("jf907-k", "jf907-j", "jf907-n")) {
                            CompressionMetrics.record(compression(agent, "web", null, null, 10, 1, HOUR.plusSeconds(3)));
                        }
                    });
                    writes.add(write);
                    try {
                        write.get(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new AssertionError("the writer could not commit while the rebuild held its read", e);
                    }
                }

                @Override
                public void applied(RollupRead read) {}
            }, CompressionMetrics::reconcileRollup);
        } finally {
            for (var w : writes) w.get(30, TimeUnit.SECONDS);
            pool.shutdown();
        }

        assertEquals(new Rebuilt(1, 3), rebuilt);
        assertEquals(1, writes.size());
        assertEquals(6L, rawCount());
        assertEquals(List.of(
                line(HOUR, "COMPRESSION", "jf907-j", "web", JSON_BARE, 1, 10, 1),
                line(HOUR, "COMPRESSION", "jf907-k", "web", JSON_BARE, 4, 40, 4),
                line(HOUR, "COMPRESSION", "jf907-n", "web", JSON_BARE, 1, 10, 1)),
                rollup());
    }

    @Test
    void theOldestRawRowOfEveryKindCountsAsRawHistory() {
        for (var kind : Kind.values()) {
            CompressionMetrics.reset();
            var m = new CompressionMetric();
            m.kind = kind;
            m.agentId = "jf907-kind";
            m.createdAt = HOUR;
            CompressionMetrics.record(m);
            CompressionMetrics.record(compression("jf907-kind", "web", null, null, 10, 1, HOUR.plus(1, ChronoUnit.HOURS)));
            var built = rollup();

            assertEquals(Rebuilt.NONE, CompressionMetrics.reconcileRollup(), kind.name());
            assertEquals(built, rollup(), kind.name());
        }
    }

    @Test
    void insideATransactionTheRebuildRefusesSinceNoDayWouldCommitOnItsOwn() {
        var refused = assertThrows(IllegalStateException.class, () -> Tx.run(CompressionMetrics::reconcileRollup));
        assertEquals("The compression rollup reconcile commits a day at a time, so it must run with no transaction open",
                refused.getMessage());
    }

    /** Whether a job's body, run as Play runs it with {@code context}, finds a transaction open. */
    private static boolean findsATransaction(Invoker.InvocationContext context) throws Exception {
        var inside = new AtomicReference<Boolean>();
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofPlatform().start(() -> {
            Invoker.InvocationContext.current.set(context);
            try {
                inside.set(JPA.withinFilter(JPA::isInsideTransaction));
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                Invoker.InvocationContext.current.remove();
            }
        });
        assertTrue(thread.join(Duration.ofSeconds(30)));
        if (failure.get() != null) throw new IllegalStateException(failure.get());
        return inside.get();
    }

    @Test
    void theStartJobRunsWithNoTransactionOpenSoEachDayCommitsOnItsOwn() throws Exception {
        assertTrue(findsATransaction(new Job<Void>() {}.getInvocationContext()),
                "a job without @NoTransaction must find one, or this measures nothing");
        assertFalse(findsATransaction(new CompressionRollupJob().getInvocationContext()));
    }
}
