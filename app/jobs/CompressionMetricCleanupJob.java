package jobs;

import play.Play;
import play.db.jpa.NoTransaction;
import play.jobs.Every;
import play.jobs.OnApplicationStart;
import services.CompressionMetrics;
import services.EventLogger;
import utils.AppClock;

import java.time.temporal.ChronoUnit;

/**
 * JF-908: deletes the raw compression metrics past {@code compression.metrics.retentionDays}. The Chat Compression
 * panel reads the hourly rollup, which keeps every deleted hour, so only {@code /api/metrics/compression/rows} and
 * the panel's partial first hour read the raw rows.
 *
 * <p>With no transaction, as {@link CompressionMetrics#deleteRawBefore} reconciles the rollup a day per transaction
 * before it deletes.
 */
// JCLAW-1067: @Every alone first fires a full interval after boot, so a 24h period
// never elapses on an instance restarted more often than daily.
@OnApplicationStart(async = true)
@Every("24h")
@NoTransaction
public class CompressionMetricCleanupJob extends PeriodicJob {

    private static final String EVENT_CATEGORY = "COMPRESSION_CLEANUP";
    public static final String CONFIG_KEY = "compression.metrics.retentionDays";

    /** The panel's longest window is 30 days, and its partial first hour is read from the raw rows. */
    public static final int DEFAULT_RETENTION_DAYS = 30;

    /** The shortest window Settings accepts, for the reason the default is 30 (JF-910); 0 turns the cleanup off. */
    public static final int MIN_RETENTION_DAYS = 30;

    public static final int MAX_RETENTION_DAYS = 3650;

    @Override
    public void doJob() {
        // As CompressionRollupJob: a reconcile at the test server's start would set right the raw-only rows a test seeds.
        if (Play.runningInTestMode()) return;
        deleteExpired();
    }

    /** Deletes the raw rows older than the window, from the hour it starts in, and returns how many went. */
    public static int deleteExpired() {
        var retentionDays = resolveRetentionDays();
        if (retentionDays == RetentionDays.DISABLED) return 0;

        var cutoff = AppClock.now().minus(retentionDays, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
        int deleted = CompressionMetrics.deleteRawBefore(cutoff);
        if (deleted > 0) {
            EventLogger.info(EVENT_CATEGORY, null, null,
                    "Deleted %d compression metric(s) older than %d day(s) (cutoff=%s)"
                            .formatted(deleted, retentionDays, cutoff));
        }
        return deleted;
    }

    /** Read {@code compression.metrics.retentionDays} through the resolver the cleanup jobs share. */
    public static int resolveRetentionDays() {
        return RetentionDays.fromConfig(CONFIG_KEY, DEFAULT_RETENTION_DAYS, MAX_RETENTION_DAYS, EVENT_CATEGORY);
    }
}
