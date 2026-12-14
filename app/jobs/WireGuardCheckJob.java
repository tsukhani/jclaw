package jobs;

import play.Play;
import play.db.jpa.NoTransaction;
import play.jobs.Every;
import services.WireGuardAccess;

/**
 * Rechecks the WireGuard card's public address once a minute while WireGuard is on (JF-800), so the card reports an
 * address that stops answering and one that answers again, reconnects a macOS tunnel whose server moved (JF-1071), and
 * keeps the marker jclaw.sh reads in step with the switch.
 *
 * <p>Skipped in test mode: the check dials the operator's public address. Tests drive {@link WireGuardAccess#recheck},
 * the only path that reconnects a tunnel, or {@link WireGuardAccess#checkNow} for the check alone.
 */
@Every("1min")
@NoTransaction
public class WireGuardCheckJob extends PeriodicJob {

    @Override
    public void doJob() {
        if (Play.runningInTestMode()) return;
        WireGuardAccess.recheck();
    }
}
