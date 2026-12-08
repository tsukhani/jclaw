import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jobs.CompressionMetricCleanupJob;
import models.CompressionMetric;
import models.CompressionMetric.Kind;
import models.CompressionRollup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.jobs.Every;
import play.jobs.OnApplicationStart;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.CompressionMetrics;
import services.CompressionMetrics.RebuildProbe;
import services.CompressionMetrics.Rebuilt;
import services.CompressionMetrics.RollupRead;
import services.ConfigService;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The raw compression metrics' retention window (JF-908): which rows a delete takes, and that the rollup, the Chat
 * Compression panel and the next start's reconcile see no change from it. A functional test, as the panel is a route.
 */
class CompressionMetricCleanupJobTest extends FunctionalTest {

    private static final Instant NOW = Instant.parse("2100-03-10T10:30:00Z");
    /** The hour the default 30-day window starts in. */
    private static final Instant CUTOFF = Instant.parse("2100-02-08T10:00:00Z");

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
    }

    private static CompressionMetric compression(String agentId, Instant at) {
        var m = new CompressionMetric();
        m.kind = Kind.COMPRESSION;
        m.agentId = agentId;
        m.channel = "web";
        m.contentType = "JSON";
        m.algorithm = "json-smartcrush";
        m.toolName = "exec";
        m.resultHash = "h1";
        m.tokensBefore = 100;
        m.tokensAfter = 10;
        m.createdAt = at;
        return m;
    }

    private static CompressionMetric retrieval(String agentId, Instant at) {
        var m = new CompressionMetric();
        m.kind = Kind.CCR_RETRIEVAL;
        m.agentId = agentId;
        m.algorithm = "ccr";
        m.ccrHit = true;
        m.toolName = "exec";
        m.resultHash = "h1";
        m.createdAt = at;
        return m;
    }

    private static CompressionMetric guard(String agentId, Instant at) {
        var m = new CompressionMetric();
        m.kind = Kind.INFLATION_GUARD;
        m.agentId = agentId;
        m.channel = "web";
        m.contentType = "TEXT";
        m.tokensBefore = 40;
        m.tokensAfter = 40;
        m.createdAt = at;
        return m;
    }

    /** {@code m} saved alone, as a release without the rollup saved it. */
    private static void saveRawOnly(CompressionMetric m) {
        Tx.run(() -> {
            m.save();
        });
    }

    private static int deleteExpiredAt(Instant now) {
        return AppClock.callWith(Clock.fixed(now, ZoneOffset.UTC), CompressionMetricCleanupJob::deleteExpired);
    }

    private static List<Instant> rawTimes() {
        return Tx.run(() -> CompressionMetric.<CompressionMetric>findAll().stream()
                .map(m -> m.createdAt)
                .sorted()
                .toList());
    }

    /** Every rollup group as {@code hour kind agent channel events tokensBefore tokensAfter}, sorted. */
    private static List<String> rollup() {
        return Tx.run(() -> CompressionRollup.<CompressionRollup>findAll().stream()
                .map(r -> r.hourStart + " " + r.kind + " " + r.agentId + " " + r.channel + " " + r.events + " "
                        + r.tokensBefore + " " + r.tokensAfter)
                .sorted()
                .toList());
    }

    private static void withWindow(String days, Runnable body) {
        ConfigService.set(CompressionMetricCleanupJob.CONFIG_KEY, days);
        try {
            body.run();
        } finally {
            // A Config row with a 60 s cache, which the classes after this one in the JVM would read.
            ConfigService.delete(CompressionMetricCleanupJob.CONFIG_KEY);
        }
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    private static JsonObject read(String pathAndQuery) {
        var response = GET(pathAndQuery);
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private static List<String> strings(JsonArray array) {
        var out = new ArrayList<String>();
        array.forEach(e -> out.add(e.getAsString()));
        return out;
    }

    // ─── which rows go ───

    @Test
    void theDefaultWindowKeepsARowThirtyDaysOldAndDeletesOneThirtyOneDaysOld() {
        CompressionMetrics.record(compression("jf908-n", NOW.minus(30, ChronoUnit.DAYS)));
        CompressionMetrics.record(compression("jf908-n", NOW.minus(31, ChronoUnit.DAYS)));

        assertEquals(1, deleteExpiredAt(NOW));
        assertEquals(List.of(NOW.minus(30, ChronoUnit.DAYS)), rawTimes());
    }

    @Test
    void aConfiguredWindowKeepsItsLastDayAndDeletesTheDayBeyondIt() {
        CompressionMetrics.record(compression("jf908-7", NOW.minus(7, ChronoUnit.DAYS)));
        CompressionMetrics.record(compression("jf908-7", NOW.minus(8, ChronoUnit.DAYS)));
        CompressionMetrics.record(retrieval("jf908-7", NOW.minus(30, ChronoUnit.DAYS)));

        withWindow("7", () -> assertEquals(2, deleteExpiredAt(NOW)));
        assertEquals(List.of(NOW.minus(7, ChronoUnit.DAYS)), rawTimes());
    }

    @Test
    void theWindowTakesWholeHoursSoTheHourItStartsInIsKeptWhole() {
        var lastMicroBefore = CUTOFF.minusNanos(1_000);
        CompressionMetrics.record(guard("jf908-h", lastMicroBefore));
        CompressionMetrics.record(compression("jf908-h", CUTOFF));
        CompressionMetrics.record(compression("jf908-h", NOW.minus(30, ChronoUnit.DAYS)));

        assertEquals(1, deleteExpiredAt(NOW));
        assertEquals(List.of(CUTOFF, NOW.minus(30, ChronoUnit.DAYS)), rawTimes());
    }

    @Test
    void aWindowOfZeroOrLessDeletesNothing() {
        var old = NOW.minus(400, ChronoUnit.DAYS);
        CompressionMetrics.record(compression("jf908-off", old));
        var built = rollup();

        for (var days : List.of("0", "-1")) {
            withWindow(days, () -> {
                assertEquals(0, CompressionMetricCleanupJob.resolveRetentionDays(), days);
                assertEquals(0, deleteExpiredAt(NOW), days);
            });
            assertEquals(List.of(old), rawTimes(), days);
            assertEquals(built, rollup(), days);
        }
    }

    @Test
    void anUnsetUnreadableOrOutOfRangeWindowIsTheThirtyDayDefault() {
        assertEquals(30, CompressionMetricCleanupJob.resolveRetentionDays());
        for (var days : List.of("thirty", "3651")) {
            withWindow(days, () -> assertEquals(30, CompressionMetricCleanupJob.resolveRetentionDays(), days));
        }
        withWindow("3650", () -> assertEquals(3650, CompressionMetricCleanupJob.resolveRetentionDays()));
    }

    // ─── what the delete leaves unchanged ───

    @Test
    void afterADeleteTheRollupAndThePanelAreUnchangedAndTheNextStartReadsNothing() {
        login();
        var thirtyDaysAgo = NOW.minus(30, ChronoUnit.DAYS);
        CompressionMetrics.record(compression("jf908-a", NOW.minus(31, ChronoUnit.DAYS)));
        CompressionMetrics.record(retrieval("jf908-a", NOW.minus(31, ChronoUnit.DAYS)));
        CompressionMetrics.record(guard("jf908-a", CUTOFF.minusNanos(1_000)));
        CompressionMetrics.record(compression("jf908-a", CUTOFF));
        // In the 30-day panel's partial first hour, which it reads from the raw rows.
        CompressionMetrics.record(compression("jf908-b", thirtyDaysAgo.plus(10, ChronoUnit.MINUTES)));
        CompressionMetrics.record(retrieval("jf908-b", NOW.minus(1, ChronoUnit.DAYS)));
        var thirtyDays = "/api/metrics/compression?since=" + thirtyDaysAgo;
        var all = "/api/metrics/compression?since=" + Instant.EPOCH;
        var panel30 = read(thirtyDays);
        var panelAll = read(all);
        var built = rollup();
        assertEquals(List.of("jf908-b"), strings(panel30.getAsJsonArray("agents")));
        assertEquals(List.of(1L, 1L, 0L), List.of(panel30.get("compressions").getAsLong(),
                panel30.get("ccrRetrievals").getAsLong(), panel30.get("inflationGuards").getAsLong()));
        assertEquals(List.of("jf908-a", "jf908-b"), strings(panelAll.getAsJsonArray("agents")));
        assertEquals(List.of(3L, 2L, 1L), List.of(panelAll.get("compressions").getAsLong(),
                panelAll.get("ccrRetrievals").getAsLong(), panelAll.get("inflationGuards").getAsLong()));

        assertEquals(3, deleteExpiredAt(NOW));

        assertEquals(panel30, read(thirtyDays));
        assertEquals(panelAll, read(all));
        assertEquals(built, rollup());
        var rows = new ArrayList<String>();
        read("/api/metrics/compression/rows?limit=50&since=" + Instant.EPOCH).getAsJsonArray("rows")
                .forEach(r -> rows.add(r.getAsJsonObject().get("timestamp").getAsString()));
        assertEquals(List.of(NOW.minus(1, ChronoUnit.DAYS).toString(),
                thirtyDaysAgo.plus(10, ChronoUnit.MINUTES).toString(), CUTOFF.toString()), rows);

        var reads = new ArrayList<RollupRead>();
        assertEquals(Rebuilt.NONE, CompressionMetrics.callWithRebuildProbeForTest(reads::add,
                CompressionMetrics::reconcileRollup));
        assertEquals(List.of(), reads);
        assertEquals(built, rollup());
    }

    @Test
    void rawRowsTheRollupLacksAreCountedBeforeTheyAreDeleted() {
        var old = NOW.minus(40, ChronoUnit.DAYS);
        var recent = NOW.minus(1, ChronoUnit.DAYS);
        saveRawOnly(compression("jf908-lag", old));
        saveRawOnly(compression("jf908-lag", recent));

        assertEquals(1, deleteExpiredAt(NOW));

        assertEquals(List.of(recent), rawTimes());
        assertEquals(List.of(
                old.truncatedTo(ChronoUnit.HOURS) + " COMPRESSION jf908-lag web 1 100 10",
                recent.truncatedTo(ChronoUnit.HOURS) + " COMPRESSION jf908-lag web 1 100 10"), rollup());
        assertEquals(Rebuilt.NONE, CompressionMetrics.reconcileRollup());
    }

    @Test
    void aDeleteBesideTheStartReconcileWaitsForItAndEachEventIsCountedOnce() throws Exception {
        // The rollup lacks both, as at the first start after an upgrade from a release without it.
        var before = CUTOFF.minus(1, ChronoUnit.HOURS);
        var after = CUTOFF.plus(1, ChronoUnit.HOURS);
        saveRawOnly(compression("jf908-race", before));
        saveRawOnly(compression("jf908-race", after));

        var startHoldsItsRead = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var start = pool.submit(() -> CompressionMetrics.callWithRebuildProbeForTest(new RebuildProbe() {
                @Override
                public void opened(Kind kind, Instant from, Instant to) {
                    startHoldsItsRead.countDown();
                    try {
                        assertTrue(release.await(30, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }

                @Override
                public void applied(RollupRead read) {}
            }, CompressionMetrics::reconcileRollup));
            assertTrue(startHoldsItsRead.await(30, TimeUnit.SECONDS));

            var delete = pool.submit(() -> CompressionMetrics.deleteRawBefore(CUTOFF));
            assertThrows(TimeoutException.class, () -> delete.get(500, TimeUnit.MILLISECONDS),
                    "the delete must wait for the reconcile under way");
            release.countDown();

            assertEquals(new Rebuilt(2, 2), start.get(30, TimeUnit.SECONDS));
            assertEquals(1, delete.get(30, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        }

        assertEquals(List.of(after), rawTimes());
        assertEquals(List.of(
                before + " COMPRESSION jf908-race web 1 100 10",
                after + " COMPRESSION jf908-race web 1 100 10"), rollup());
    }

    // ─── when it runs ───

    @Test
    void theCleanupRunsAtStartAndDailyWithNoTransactionOpen() throws Exception {
        // JCLAW-1067: @Every alone first fires a day after boot, which an instance restarted daily never reaches.
        var atStart = CompressionMetricCleanupJob.class.getAnnotation(OnApplicationStart.class);
        assertNotNull(atStart);
        assertTrue(atStart.async(), "a start that waited on the reconcile and the delete would hold up boot");
        assertEquals("24h", CompressionMetricCleanupJob.class.getAnnotation(Every.class).value());
        assertFalse(JobInvocation.findsATransaction(new CompressionMetricCleanupJob().getInvocationContext()),
                "the reconcile before the delete refuses to run inside a transaction");
    }
}
