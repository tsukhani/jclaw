package jobs;

import play.Play;
import play.db.jpa.NoTransaction;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import services.scrape.ScrapeAddressUpgrade;

// Ahead of the default-priority jobs: the scrapes must be one for each address before anything can start another.
@OnApplicationStart(priority = -50)
@NoTransaction
public class ScrapeAddressUpgradeJob extends Job<Void> {

    @Override
    public void doJob() {
        if (Play.runningInTestMode()) return;
        ScrapeAddressUpgrade.run();
    }
}
