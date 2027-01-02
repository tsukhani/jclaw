package jobs;

import play.Play;
import play.db.jpa.NoTransaction;
import play.jobs.Every;
import services.scrape.ScrapeJobService;

/**
 * JCLAW-1272: every 5s, marks a scrape job an earlier process left running as interrupted and
 * starts waiting jobs into free slots.
 *
 * <p>A submitted job starts at once when a slot is free, and a finishing job starts the next, so
 * this is the backstop: it catches the first pass after a restart and anything a failed hand-off
 * left waiting. Inert in test mode so tests drive {@link ScrapeJobService#tickOnce} themselves.
 *
 * <p>{@code @NoTransaction}: each step of the tick commits on its own, so its second look at a job reads the row the
 * job's own thread has just finished, not the RUNNING copy the first look loaded (JF-65).
 */
@Every("5s")
@NoTransaction
public class ScrapeJobRunner extends PeriodicJob {

    @Override
    public void doJob() {
        if (Play.runningInTestMode()) return;
        ScrapeJobService.tickOnce();
    }
}
