package jobs;

import play.Play;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import services.ConversationService;
import services.EventLogger;
import services.Tx;

/**
 * JF-717: mark, once per boot, each conversation holding text another agent or a task delivered before such text
 * marked the conversation it landed in ({@link ConversationService#markThoseHoldingDeliveredText}).
 */
// Run inline ahead of the default-priority jobs, which start the channels' turns (ChannelRunnerJob), and before the
// web serves one: a turn let through first could apply a persona edit in a conversation not yet marked.
@OnApplicationStart(priority = -1)
public class ReadOutsideContentBackfillJob extends Job<Void> {

    @Override
    public void doJob() {
        if (Play.runningInTestMode()) {
            return;
        }
        try {
            int marked = Tx.run(ConversationService::markThoseHoldingDeliveredText);
            if (marked > 0) {
                EventLogger.info("system",
                        "Marked %d conversation(s) holding delivered text as having read outside content"
                                .formatted(marked));
            }
        } catch (Exception e) {
            // They stay unmarked, as the earlier release left them: no reason to stop the boot.
            EventLogger.warn("system", "Delivered-text mark backfill failed: %s".formatted(e.getMessage()));
        }
    }
}
