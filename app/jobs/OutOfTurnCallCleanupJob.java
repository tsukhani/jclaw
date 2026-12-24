package jobs;

import play.Play;
import play.db.jpa.NoTransaction;
import play.jobs.Every;
import play.jobs.OnApplicationStart;
import services.EventLogger;
import services.OutOfTurnCalls;
import utils.AppClock;

import java.time.temporal.ChronoUnit;

/** JF-1437: deletes the {@code OutOfTurnCall} rows past {@code usage.outOfTurn.retentionDays}. */
// JCLAW-1067: @Every alone first fires a full interval after boot, so a 24h period
// never elapses on an instance restarted more often than daily.
@OnApplicationStart(async = true)
@Every("24h")
@NoTransaction
public class OutOfTurnCallCleanupJob extends PeriodicJob {

    private static final String EVENT_CATEGORY = "USAGE_CLEANUP";
    public static final String CONFIG_KEY = "usage.outOfTurn.retentionDays";

    /** Kept by default: Chat Cost's All window totals them as it totals turns, so a window would shrink it (JF-1439). */
    public static final int DEFAULT_RETENTION_DAYS = RetentionDays.DISABLED;

    public static final int MAX_RETENTION_DAYS = 3650;

    @Override
    public void doJob() {
        // A test seeds its own rows; a sweep at the test server's start would race them.
        if (Play.runningInTestMode()) return;
        deleteExpired();
    }

    /** Deletes the rows older than the window and returns how many went. */
    public static int deleteExpired() {
        var retentionDays = RetentionDays.fromConfig(CONFIG_KEY, DEFAULT_RETENTION_DAYS, MAX_RETENTION_DAYS,
                EVENT_CATEGORY);
        if (retentionDays == RetentionDays.DISABLED) return 0;
        var cutoff = AppClock.now().minus(retentionDays, ChronoUnit.DAYS);
        int deleted = OutOfTurnCalls.deleteBefore(cutoff);
        if (deleted > 0) {
            EventLogger.info(EVENT_CATEGORY, null, null, "Deleted %d out-of-turn call record(s) older than %d day(s)"
                    .formatted(deleted, retentionDays));
        }
        return deleted;
    }
}
