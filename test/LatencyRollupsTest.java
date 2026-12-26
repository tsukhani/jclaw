import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jobs.LatencyMetricCleanupJob;
import models.LatencyMetric;
import models.LatencyRollup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.LatencyMetricRecorder;
import services.LatencyRollups;
import services.LatencyRowsCache;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Chat Performance dashboard's hourly latency rollup (JF-1520): the endpoint reads ended hours from it and gives the
 * answer the samples gave, each ended hour is rolled up once, a sample saved into one already rolled up is added at the
 * next run, and retention and the operator's reset clear both alike.
 */
class LatencyRollupsTest extends FunctionalTest {

    /** The start of the hour the tests call the current one; samples are placed around it. */
    private final Instant hour = Instant.now().truncatedTo(ChronoUnit.HOURS);

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        ConfigService.delete(LatencyRollups.SEEN_KEY);
        LatencyRowsCache.clear();
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    /** Later classes in this JVM read the raw samples again, as they expect. */
    @AfterEach
    void dropTheRollup() {
        Tx.run(() -> LatencyRollup.deleteAll());
        ConfigService.delete(LatencyRollups.SEEN_KEY);
        LatencyRowsCache.clear();
    }

    @Test
    void theAnswerReadThroughTheRollupIsTheOneTheSamplesGave() {
        var since = hour.minus(6, ChronoUnit.HOURS).plus(20, ChronoUnit.MINUTES);
        seed("7", "verifyweb", "total", since.minus(10, ChronoUnit.MINUTES), 99_999);        // before the window
        seed("7", "verifyweb", "total", since.plus(5, ChronoUnit.MINUTES), 40, 41, 2_049);  // its partial first hour
        for (int h = 5; h >= 1; h--) {
            var at = hour.minus(h, ChronoUnit.HOURS).plus(7, ChronoUnit.MINUTES);
            seed("7", "verifyweb", "total", at, 0, 1, 1_500, 2_048, 2_049, 5_000 + h, 3_700_000);
            seed("7", "verifyweb", "ttft", at, 300 + h, 300 + h, 900);
            seed("9", "verifytel", "total", at, 800, 801, 64_000 + h);
            seed(null, "browser", "inp", at, 120, 480);
        }
        seed("9", "verifytel", "total", hour.plus(10, ChronoUnit.MINUTES), 777);           // the hour not yet ended
        var views = List.of("", "&agentId=7", "&agentId=9", "&channel=verifytel", "&channel=browser");
        var fromSamples = answers(since, views);

        assertEquals(6, rollUpAt(hour.plus(30, ChronoUnit.MINUTES)), "the six ended hours with samples in them");
        // Without these rows, an answer that matches can only have come from the rollup.
        Tx.run(() -> LatencyMetric.delete("createdAt >= ?1 AND createdAt < ?2", since.plus(40, ChronoUnit.MINUTES), hour));

        assertEquals(fromSamples, answers(since, views));
    }

    @Test
    void eachEndedHourIsRolledUpOnceAndTheCurrentHourWaitsUntilFiveMinutesPastItsEnd() {
        seed("7", "verifyweb", "total", hour.minus(2, ChronoUnit.HOURS), 10);
        seed("7", "verifyweb", "total", hour.minus(1, ChronoUnit.HOURS), 20);
        seed("7", "verifyweb", "total", hour.plus(1, ChronoUnit.MINUTES), 30);

        assertEquals(2, rollUpAt(hour.plus(30, ChronoUnit.MINUTES)));
        var ended = List.of(hour.minus(2, ChronoUnit.HOURS), hour.minus(1, ChronoUnit.HOURS));
        rollUpAt(hour.plus(40, ChronoUnit.MINUTES));
        assertEquals(ended, rolledHours());
        assertEquals(List.of("10", "20"), buckets(), "a later run counts no sample twice");
        rollUpAt(hour.plus(64, ChronoUnit.MINUTES));
        assertEquals(ended, rolledHours(), "an hour waits five minutes past its end");
        rollUpAt(hour.plus(65, ChronoUnit.MINUTES));
        assertEquals(List.of(hour.minus(2, ChronoUnit.HOURS), hour.minus(1, ChronoUnit.HOURS), hour), rolledHours());
        assertEquals(List.of("10", "20", "30"), buckets());
    }

    @Test
    void aSampleSavedIntoAnHourAlreadyRolledUpIsAddedAtTheNextRun() {
        var since = hour.minus(3, ChronoUnit.HOURS);
        seed("7", "verifyweb", "total", hour.minus(2, ChronoUnit.HOURS), 100, 200);
        seed("7", "verifyweb", "total", hour.minus(1, ChronoUnit.HOURS), 300);
        assertEquals(2, rollUpAt(hour.plus(30, ChronoUnit.MINUTES)));

        // As a clock set back would save it: into an hour the rollup has already written.
        seed("7", "verifyweb", "total", hour.minus(2, ChronoUnit.HOURS).plus(30, ChronoUnit.MINUTES), 2_000);
        assertEquals(3L, total(since).get("count").getAsLong(), "until the next run, the rollup still holds three");

        rollUpAt(hour.plus(40, ChronoUnit.MINUTES));
        var total = total(since);
        assertEquals(4L, total.get("count").getAsLong());
        assertEquals(2_600L, total.get("sum_ms").getAsLong());
        assertEquals(2_000L, total.get("max_ms").getAsLong());
        rollUpAt(hour.plus(50, ChronoUnit.MINUTES));
        assertEquals(4L, total(since).get("count").getAsLong(), "a later run counts it once");
    }

    /** As after a run that committed its hours and stopped before it recorded the ids it read. */
    @Test
    void aRunCutShortBeforeItRecordedWhatItReadCountsNoSampleTwice() {
        var since = hour.minus(4, ChronoUnit.HOURS);
        for (int h = 3; h >= 1; h--) seed("7", "verifyweb", "total", hour.minus(h, ChronoUnit.HOURS), 10L * h, 20L * h);
        rollUpAt(hour.plus(30, ChronoUnit.MINUTES));
        var before = total(since);

        ConfigService.set(LatencyRollups.SEEN_KEY, "0,0");
        rollUpAt(hour.plus(40, ChronoUnit.MINUTES));

        assertEquals(before, total(since));
        assertEquals(6L, before.get("count").getAsLong());
    }

    /** A sample whose save was still open while the last run read the ids, so its id is below the newest that run read. */
    @Test
    void aSaveStillOpenWhileARunReadTheIdsIsCaughtByTheNextRun() {
        var since = hour.minus(3, ChronoUnit.HOURS);
        seed("7", "verifyweb", "total", hour.minus(2, ChronoUnit.HOURS), 100, 200);
        rollUpAt(hour.plus(30, ChronoUnit.MINUTES));
        var read = Long.parseLong(ConfigService.get(LatencyRollups.SEEN_KEY).split(",")[1]);
        seed("7", "verifyweb", "total", hour.minus(2, ChronoUnit.HOURS).plus(30, ChronoUnit.MINUTES), 300);
        ConfigService.set(LatencyRollups.SEEN_KEY, read + "," + (read + 5));

        rollUpAt(hour.plus(40, ChronoUnit.MINUTES));

        assertEquals(3L, total(since).get("count").getAsLong());
    }

    @Test
    void aClockSetForwardAndBackNeitherServesNorRebuildsTheHourUnderWay() {
        var since = hour.minus(1, ChronoUnit.HOURS);
        seed("7", "verifyweb", "total", hour.plus(10, ChronoUnit.MINUTES), 10);
        seed("7", "verifyweb", "total", hour.plus(70, ChronoUnit.MINUTES), 20);
        assertEquals(2, rollUpAt(hour.plus(3, ChronoUnit.HOURS).plus(30, ChronoUnit.MINUTES)), "rolled up hours ahead of time");

        // The clock is back in this hour: a sample saved now falls in an hour the rollup already holds.
        seed("7", "verifyweb", "total", hour.plus(20, ChronoUnit.MINUTES), 30);
        assertEquals(3L, total(since).get("count").getAsLong(), "this hour is read from its samples");
        assertEquals(0, rollUpAt(hour.plus(30, ChronoUnit.MINUTES)), "nor is it rebuilt before it ends");
        assertEquals(List.of(), rolledHours(), "the hours rolled up early are taken back");
        assertEquals(3L, total(since).get("count").getAsLong());

        rollUpAt(hour.plus(65, ChronoUnit.MINUTES));
        assertEquals(List.of(hour), rolledHours());
        assertEquals(List.of("10,30"), buckets(), "once it ends, the hour is rolled up whole");
    }

    /** A save that committed below the newest id the first run read, as one still open while it read would. */
    @Test
    void theFirstRunLeavesNoSaveStillOpenWhileItReadTheIdsBehind() {
        var since = hour.minus(3, ChronoUnit.HOURS);
        seed("7", "verifyweb", "total", hour.minus(2, ChronoUnit.HOURS), 100);
        long open = Tx.run(() -> JPA.em().createQuery("SELECT MAX(m.id) FROM LatencyMetric m", Long.class).getSingleResult());
        Tx.run(() -> LatencyMetric.delete("id = ?1", open));
        seed("7", "verifyweb", "total", hour.minus(2, ChronoUnit.HOURS), 200);
        rollUpAt(hour.plus(30, ChronoUnit.MINUTES));
        Tx.run(() -> JPA.em().createNativeQuery("INSERT INTO latency_metrics (id, agent_id, channel, segment, latency_ms,"
                        + " created_at) VALUES (?1, '7', 'verifyweb', 'total', 300, ?2)")
                .setParameter(1, open).setParameter(2, hour.minus(2, ChronoUnit.HOURS).plus(5, ChronoUnit.MINUTES))
                .executeUpdate());

        rollUpAt(hour.plus(40, ChronoUnit.MINUTES));

        assertEquals(2L, total(since).get("count").getAsLong());
        assertEquals(500L, total(since).get("sum_ms").getAsLong());
    }

    @Test
    void aLoadTestsAgentsAreLeftOutOfTheRollup() {
        seed("7", "verifyweb", "total", hour.minus(1, ChronoUnit.HOURS), 10);
        seed("8", "verifyweb", "total", hour.minus(1, ChronoUnit.HOURS), 20);
        LatencyMetricRecorder.excludeAgents(List.of("8"));
        try {
            rollUpAt(hour.plus(30, ChronoUnit.MINUTES));
        } finally {
            LatencyMetricRecorder.excludeAgents(List.of());
        }

        assertEquals(List.of("7"), Tx.run(() -> JPA.em().createQuery("SELECT r.agentId FROM LatencyRollup r", String.class)
                .getResultList()));
    }

    /** A run that read the agent's samples before the teardown deleted them, and wrote their rows before it committed. */
    @Test
    void aLoadTestsTeardownRemovesRowsARunWroteWhileItWasOpen() {
        seed("8", "verifyweb", "total", hour.minus(1, ChronoUnit.HOURS), 20);
        Tx.run(() -> {
            LatencyRollups.deleteAgent("8");
            Tx.inOwnTransaction(() -> {
                var row = new LatencyRollup();
                row.rollupKey = LatencyRollup.keyOf(hour.minus(1, ChronoUnit.HOURS), "8", "verifyweb", "total");
                row.hourStart = hour.minus(1, ChronoUnit.HOURS);
                row.agentId = "8";
                row.channel = "verifyweb";
                row.segment = "total";
                row.sumMs = 20;
                row.buckets = "20";
                row.save();
            });
        });

        assertEquals(List.of(), rolledHours());
    }

    @Test
    void aLoadTestsTeardownDeletesItsAgentsRollupRowsWithItsSamples() {
        seed("7", "verifyweb", "total", hour.minus(1, ChronoUnit.HOURS), 10);
        seed("8", "verifyweb", "total", hour.minus(1, ChronoUnit.HOURS), 20);
        rollUpAt(hour.plus(30, ChronoUnit.MINUTES));

        Tx.run(() -> LatencyRollups.deleteAgent("8"));

        assertEquals(List.of("7"), Tx.run(() -> JPA.em().createQuery("SELECT r.agentId FROM LatencyRollup r", String.class)
                .getResultList()));
        assertEquals(List.of("7"), Tx.run(() -> JPA.em().createQuery("SELECT m.agentId FROM LatencyMetric m", String.class)
                .getResultList()));
    }

    @Test
    void retentionDeletesTheSamplesAndTheRollupOfTheSameHours() {
        var old = hour.minus(40, ChronoUnit.DAYS);
        var recent = hour.minus(1, ChronoUnit.DAYS);
        seed("7", "verifyweb", "total", old, 1);
        seed("7", "verifyweb", "total", recent, 2);
        rollUpAt(hour.plus(30, ChronoUnit.MINUTES));

        new LatencyMetricCleanupJob().doJob();

        assertEquals(List.of(recent), rolledHours());
        assertEquals(List.of(2L), Tx.run(() -> JPA.em().createQuery("SELECT m.latencyMs FROM LatencyMetric m", Long.class)
                .getResultList()));
    }

    @Test
    void theOperatorsResetEmptiesTheRollupWithTheSamples() {
        seed("7", "verifyweb", "total", hour.minus(1, ChronoUnit.HOURS), 10, 20);
        rollUpAt(hour.plus(30, ChronoUnit.MINUTES));

        assertIsOk(DELETE("/api/metrics/latency/rows"));

        assertEquals(List.of(), rolledHours());
        assertEquals(0L, (long) Tx.run(() -> LatencyMetric.count()));
        assertEquals(new JsonObject(), segments(hour.minus(2, ChronoUnit.HOURS), ""));
    }

    private static int rollUpAt(Instant now) {
        return AppClock.callWith(Clock.fixed(now, ZoneOffset.UTC), LatencyRollups::rollUpEndedHours);
    }

    private static void seed(String agentId, String channel, String segment, Instant createdAt, long... valuesMs) {
        Tx.run(() -> {
            for (long v : valuesMs) {
                var m = new LatencyMetric();
                m.agentId = agentId;
                m.channel = channel;
                m.segment = segment;
                m.latencyMs = v;
                m.createdAt = createdAt;
                m.save();
            }
        });
    }

    /** Every rollup row's buckets, oldest hour first. */
    private static List<String> buckets() {
        return Tx.run(() -> JPA.em().createQuery("SELECT r.buckets FROM LatencyRollup r ORDER BY r.hourStart", String.class)
                .getResultList());
    }

    private static List<Instant> rolledHours() {
        return Tx.run(() -> JPA.em().createQuery("SELECT DISTINCT r.hourStart FROM LatencyRollup r ORDER BY r.hourStart",
                Instant.class).getResultList());
    }

    /** Each view's whole response, read afresh; parsed, as the two reads may list the segments in another order. */
    private Map<String, JsonElement> answers(Instant since, List<String> views) {
        LatencyRowsCache.clear();
        var bodies = new LinkedHashMap<String, JsonElement>();
        for (var view : views) {
            bodies.put(view, JsonParser.parseString(getContent(GET("/api/metrics/latency/rows?since=" + since + view))));
        }
        return bodies;
    }

    private JsonObject segments(Instant since, String view) {
        LatencyRowsCache.clear();
        return JsonParser.parseString(getContent(GET("/api/metrics/latency/rows?since=" + since + view)))
                .getAsJsonObject().getAsJsonObject("segments");
    }

    private JsonObject total(Instant since) {
        return segments(since, "&agentId=7").getAsJsonObject("total");
    }
}
