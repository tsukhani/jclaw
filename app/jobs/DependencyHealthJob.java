package jobs;

import play.Play;
import play.db.jpa.NoTransaction;
import play.jobs.Every;
import services.DependencyHealth;

/**
 * Rechecks every host dependency of a feature that is on, every 15 minutes (JF-1053), so the operator hears of one that
 * broke while JClaw sat idle.
 *
 * <p>Skipped in test mode: the checks run the host's own programs and dial its local providers. Tests drive
 * {@link DependencyHealth#run} and {@link DependencyHealth#checkAll}.
 */
@Every("15min")
@NoTransaction
public class DependencyHealthJob extends PeriodicJob {

    @Override
    public void doJob() {
        if (Play.runningInTestMode()) return;
        DependencyHealth.checkAll();
    }
}
