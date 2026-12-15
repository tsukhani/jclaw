package jobs;

import play.db.jpa.NoTransaction;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import services.OperatorAlerts;

/**
 * Takes back the breaker outages announced before the restart (JF-1074), so a call that works checks for one in memory
 * alone. Should a breaker event or an MCP server's connect come first, or this read fail, that event restores them
 * instead.
 * {@code @NoTransaction}: each record's check and delete commits on its own, so one that fails costs only itself.
 */
@OnApplicationStart
@NoTransaction
public class BreakerOutageRestoreJob extends Job<Void> {

    @Override
    public void doJob() {
        OperatorAlerts.restoreBreakerOutages();
    }
}
