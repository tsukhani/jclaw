package jobs;

import play.Play;
import play.db.jpa.NoTransaction;
import play.jobs.Every;
import services.EventLogger;
import services.LatencyRollups;

/**
 * Rolls up the latency samples of each ended hour (JF-1520), so the Chat Performance dashboard reads an hour's rollup
 * rather than its samples. With no transaction, so each day it writes commits on its own: the first run after the
 * rollup arrived writes every hour retention has kept.
 */
@Every("10min")
@NoTransaction
public class LatencyRollupJob extends PeriodicJob {

    @Override
    public void doJob() {
        if (Play.runningInTestMode()) return;
        int hours = LatencyRollups.rollUpEndedHours();
        // One hour is a routine tick; more is a catch-up after a stop, or the first run.
        if (hours > 1) EventLogger.info("metrics", "Rolled up %d hour(s) of latency samples".formatted(hours));
    }
}
