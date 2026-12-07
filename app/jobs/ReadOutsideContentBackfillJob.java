package jobs;

import play.Play;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;

/**
 * JF-717: once per install, mark each conversation holding outside text written before such text marked the
 * conversation it landed in ({@link ConversationService#markThoseHoldingOutsideText}).
 */
// Run inline ahead of the default-priority jobs, which start the channels' turns (ChannelRunnerJob), and before the
// web serves one: a turn let through first could apply a persona edit in a conversation not yet marked.
@OnApplicationStart(priority = -1)
public class ReadOutsideContentBackfillJob extends Job<Void> {

    /**
     * Written once the backfill has run: every row written since marks its conversation as it is written. Once
     * released, a broader scan needs a key of its own, running only its new clauses, so it neither repeats this one nor
     * marks what writes since have left unmarked.
     */
    public static final String APPLIED_KEY = "conversation.outsideTextBackfillApplied";

    @Override
    public void doJob() {
        if (Play.runningInTestMode()) {
            return;
        }
        try {
            int marked = runOnce();
            if (marked > 0) {
                EventLogger.info("system",
                        "Marked %d conversation(s) holding outside text as having read outside content"
                                .formatted(marked));
            }
        } catch (Exception e) {
            // They stay unmarked, as the earlier release left them, and the next boot tries again.
            EventLogger.warn("system", "Outside-text mark backfill failed: %s".formatted(e.getMessage()));
        }
    }

    /**
     * The backfill, unless an earlier boot ran it. Once run, a boot no longer scans every message, and a row whose
     * write left its conversation unmarked on purpose is never marked later by the scan.
     *
     * @return how many conversations it marked
     */
    public static int runOnce() {
        if (ConfigService.get(APPLIED_KEY) != null) return 0;
        int marked = Tx.run(ConversationService::markThoseHoldingOutsideText);
        ConfigService.set(APPLIED_KEY, "true");
        return marked;
    }
}
