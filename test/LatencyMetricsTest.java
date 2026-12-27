import com.google.gson.JsonObject;
import jobs.LatencyMetricCleanupJob;
import models.Config;
import models.LatencyMetric;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConfigService;
import services.LatencyMetricRecorder;
import services.Tx;
import utils.AppClock;
import utils.LatencyStats;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

/**
 * JCLAW-515 coverage for the time-series latency layer: the async recorder persists
 * samples off the turn path, {@code LatencyStats.aggregate} recomputes percentiles per
 * segment from raw samples (the dashboard's server-side aggregation), and the cleanup
 * job prunes rows past the retention TTL. Assertions key on unique channel markers so
 * they're robust against the process-global recorder queue every other test in the JVM fills.
 */
class LatencyMetricsTest extends UnitTest {

    private static final String RETENTION_KEY = "latency.metrics.retentionDays";

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        LatencyMetricRecorder.clear();
    }

    @AfterEach
    void tearDown() {
        LatencyMetricRecorder.clear();
    }

    @Test
    void recorderEnqueueAndFlushPersistsSamples() {
        var ch = "lm-test-enqueue";
        LatencyMetricRecorder.enqueue("7", ch, "total", 120);
        LatencyMetricRecorder.enqueue("7", ch, "ttft", 30);
        LatencyMetricRecorder.enqueue(null, ch, "queue_wait", 5);
        LatencyMetricRecorder.flush();

        List<LatencyMetric> rows = Tx.run(() ->
                LatencyMetric.find("channel = ?1", ch).fetch());
        assertEquals(3, rows.size());
        var total = rows.stream().filter(r -> "total".equals(r.segment)).findFirst().orElseThrow();
        assertEquals("7", total.agentId);
        assertEquals(120L, total.latencyMs);
        assertNotNull(total.createdAt);
        var queue = rows.stream().filter(r -> "queue_wait".equals(r.segment)).findFirst().orElseThrow();
        assertNull(queue.agentId, "an agent-less sample persists with a null agentId");
    }

    @Test
    void aFullBatchEnqueuedInsideATransactionWaitsForAFlushOutsideIt() {
        var ch = "lm-tx-" + System.nanoTime();
        var callersKey = "jf1084.latency-batch." + System.nanoTime();

        var seenInside = Tx.run(() -> {
            ConfigService.set(callersKey, "kept");
            IntStream.range(0, 105).forEach(i -> LatencyMetricRecorder.enqueue(null, ch, "total", i));
            return LatencyMetric.count("channel = ?1", ch);
        });

        assertEquals(0L, seenInside, "the batch was flushed inline on a thread holding a transaction");
        assertEquals("kept", Tx.run(() -> {
            var config = Config.findByKey(callersKey);
            return config == null ? null : config.value;
        }));
        assertEquals(0L, (long) Tx.run(() -> LatencyMetric.count("channel = ?1", ch)),
                "the batch waits for a flush outside a transaction");
        LatencyMetricRecorder.flush();
        assertEquals(105L, (long) Tx.run(() -> LatencyMetric.count("channel = ?1", ch)));
    }

    @Test
    void samplesFlushedInsideATransactionSurviveThatTransactionRollingBack() {
        var ch = "lm-rb-" + System.nanoTime();

        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            IntStream.range(0, 3).forEach(i -> LatencyMetricRecorder.enqueue(null, ch, "total", i));
            LatencyMetricRecorder.flush();
            throw new IllegalStateException("the caller fails after its flush");
        }));

        assertEquals("the caller fails after its flush", thrown.getMessage());
        assertEquals(3L, (long) Tx.run(() -> LatencyMetric.count("channel = ?1", ch)));
    }

    @Test
    void aFailedSampleSaveLeavesTheCallersWriteCommitted() {
        var batchmate = "lm-fs-" + System.nanoTime();
        var callersKey = "jf1115.latency-flush." + System.nanoTime();

        Tx.run(() -> {
            ConfigService.set(callersKey, "kept");
            LatencyMetricRecorder.enqueue(null, batchmate, "total", 1);
            // latency_metric.channel is 32 characters wide, so this save fails.
            LatencyMetricRecorder.enqueue(null, "c".repeat(33), "total", 2);
            LatencyMetricRecorder.flush();
        });

        assertEquals("kept", Tx.run(() -> {
            var config = Config.findByKey(callersKey);
            return config == null ? null : config.value;
        }));
        assertEquals(0L, (long) Tx.run(() -> LatencyMetric.count("channel = ?1", batchmate)),
                "the batch rolls back as one");
    }

    @Test
    void recordPersistsTheSampleUnderItsAgentId() {
        // The histogram leg of LatencyStats.record is LatencyStatsTest's.
        var ch = "lm-test-funnel";
        LatencyStats.record(ch, "total", 200, "42");
        LatencyMetricRecorder.flush();

        List<LatencyMetric> rows = Tx.run(() ->
                LatencyMetric.find("channel = ?1", ch).fetch());
        assertEquals(1, rows.size());
        assertEquals("42", rows.getFirst().agentId);
        assertEquals(200L, rows.getFirst().latencyMs);
    }

    @Test
    void anExcludedAgentsSamplesAreNotSavedAndTheOthersAre() {
        var ch = "lm-test-excluded";
        LatencyMetricRecorder.excludeAgents(List.of("7"));
        LatencyMetricRecorder.enqueue("7", ch, "total", 1);
        LatencyMetricRecorder.enqueue("8", ch, "total", 2);
        LatencyMetricRecorder.enqueue(null, ch, "total", 3);
        LatencyMetricRecorder.flush();

        assertEquals(List.of(2L, 3L), latenciesLeft(ch));
    }

    @Test
    void clearForgetsTheAgentsALoadTestExcluded() {
        var ch = "lm-test-cleared";
        LatencyMetricRecorder.excludeAgents(List.of("7"));
        LatencyMetricRecorder.clear();
        LatencyMetricRecorder.enqueue("7", ch, "total", 1);
        LatencyMetricRecorder.flush();

        assertEquals(List.of(1L), latenciesLeft(ch));
    }

    @Test
    void aggregateRecomputesPercentilesPerSegment() {
        var totals = LongStream.rangeClosed(1, 100).boxed().toList();
        var bySegment = Map.of("total", totals, "ttft", List.of(50L));

        JsonObject json = LatencyStats.aggregate(bySegment);

        var total = json.getAsJsonObject("total");
        assertEquals(100L, total.get("count").getAsLong());
        assertEquals(1L, total.get("min_ms").getAsLong());
        assertEquals(100L, total.get("max_ms").getAsLong());
        long p50 = total.get("p50_ms").getAsLong();
        assertTrue(p50 >= 49 && p50 <= 51, "p50 of 1..100 should be ~50, was " + p50);
        long p99 = total.get("p99_ms").getAsLong();
        assertTrue(p99 >= 98 && p99 <= 100, "p99 of 1..100 should be ~99, was " + p99);
        assertEquals(1L, json.getAsJsonObject("ttft").get("count").getAsLong());
    }

    @Test
    void cleanupDeletesRowsOlderThanRetention() {
        var ch = "lm-cleanup-" + System.nanoTime();
        ConfigService.delete(RETENTION_KEY);
        persist(ch, AppClock.now().minus(40, ChronoUnit.DAYS), 40);
        persist(ch, AppClock.now().minus(1, ChronoUnit.DAYS), 1);

        new LatencyMetricCleanupJob().doJob();

        assertEquals(List.of(1L), latenciesLeft(ch), "the default 14-day window keeps only the 1-day-old row");
    }

    @Test
    void aDisabledRetentionDeletesNothing() {
        var ch = "lm-disabled-" + System.nanoTime();
        ConfigService.set(RETENTION_KEY, "0");
        try {
            persist(ch, AppClock.now().minus(40, ChronoUnit.DAYS), 40);
            persist(ch, AppClock.now().minus(1, ChronoUnit.DAYS), 1);

            new LatencyMetricCleanupJob().doJob();

            assertEquals(List.of(1L, 40L), latenciesLeft(ch));
        } finally {
            ConfigService.delete(RETENTION_KEY);
        }
    }

    @Test
    void resolveRetentionDaysParsing() {
        ConfigService.set("latency.metrics.retentionDays", "7");
        assertEquals(7, LatencyMetricCleanupJob.resolveRetentionDays());
        ConfigService.set("latency.metrics.retentionDays", "0");
        assertEquals(LatencyMetricCleanupJob.RETENTION_DISABLED, LatencyMetricCleanupJob.resolveRetentionDays());
        ConfigService.set("latency.metrics.retentionDays", "garbage");
        assertEquals(LatencyMetricCleanupJob.DEFAULT_RETENTION_DAYS, LatencyMetricCleanupJob.resolveRetentionDays());
        ConfigService.delete("latency.metrics.retentionDays");
        assertEquals(LatencyMetricCleanupJob.DEFAULT_RETENTION_DAYS, LatencyMetricCleanupJob.resolveRetentionDays());
    }

    private static void persist(String channel, Instant createdAt, long latencyMs) {
        Tx.run((Runnable) () -> {
            var m = new LatencyMetric();
            m.channel = channel;
            m.segment = "total";
            m.latencyMs = latencyMs;
            m.createdAt = createdAt;
            m.save();
        });
    }

    private static List<Long> latenciesLeft(String channel) {
        return Tx.run(() -> LatencyMetric.find("channel = ?1", channel).fetch().stream()
                .map(m -> ((LatencyMetric) m).latencyMs).sorted().toList());
    }
}
