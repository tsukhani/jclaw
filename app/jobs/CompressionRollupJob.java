package jobs;

import play.Play;
import play.db.jpa.NoTransaction;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import services.CompressionMetrics;
import services.EventLogger;

/**
 * Builds the compression rollup from the raw rows at boot when the two disagree (JF-659): on the first boot after
 * the rollup was added, the rows recorded before it, and later, any a release without it wrote. Async, as the
 * rebuild took 2.3 s over 723,400 rows and writers need not wait for it.
 */
@OnApplicationStart(async = true)
@NoTransaction
public class CompressionRollupJob extends Job<Void> {

    @Override
    public void doJob() {
        if (Play.runningInTestMode()) return;
        long events = CompressionMetrics.reconcileRollup();
        if (events >= 0) {
            EventLogger.info("metrics", "Rebuilt the compression rollup from %d recorded event(s)".formatted(events));
        }
    }
}
