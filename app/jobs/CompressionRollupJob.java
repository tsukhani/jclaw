package jobs;

import play.Play;
import play.db.jpa.NoTransaction;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import services.CompressionMetrics;
import services.EventLogger;

/**
 * Sets the compression rollup right at boot in the hours where it and the raw rows disagree (JF-659, JF-907): on the
 * first boot after the rollup was added, the rows recorded before it, and later, any a release without it wrote.
 * Async, as writers need not wait for it, and with no transaction, so each day it sets right commits on its own.
 */
@OnApplicationStart(async = true)
@NoTransaction
public class CompressionRollupJob extends Job<Void> {

    @Override
    public void doJob() {
        if (Play.runningInTestMode()) return;
        var rebuilt = CompressionMetrics.reconcileRollup();
        if (rebuilt.hours() > 0) {
            EventLogger.info("metrics", "Rebuilt %d hour(s) of the compression rollup from %d recorded event(s)"
                    .formatted(rebuilt.hours(), rebuilt.events()));
        }
    }
}
