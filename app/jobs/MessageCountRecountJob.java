package jobs;

import play.Play;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import play.libs.F;
import services.ConversationService;
import services.EventLogger;
import services.Tx;

/**
 * JF-1075: set each conversation's stored message count to its rows, once per boot. Counts saved before every append,
 * delete and rewind moved the count in the database had drifted, and a row {@link ConversationService#countLater} had
 * not yet counted when JClaw stopped is counted here. Idempotent: a count that is right is left alone.
 */
// Before priority 0, where async start jobs such as ChannelRunnerJob begin taking messages that append rows.
@OnApplicationStart(priority = -1)
public class MessageCountRecountJob extends Job<Void> {

    @Override
    public void doJob() {
        if (Play.runningInTestMode()) {
            return;
        }
        recount(ConversationService::recountMessages);
    }

    /**
     * Runs {@code recount} in a transaction and logs how many counts it corrected. A failure is logged and not thrown:
     * a wrong count misleads only the Conversations list, so it must not stop the boot.
     */
    public static void recount(F.Function0<Integer> recount) {
        try {
            int corrected = Tx.run(recount);
            if (corrected > 0) {
                EventLogger.info("system", "Corrected the message count of %d conversation(s)".formatted(corrected));
            }
        } catch (RuntimeException e) {
            EventLogger.warn("system", "Message count recount failed: %s".formatted(e.getMessage()));
        }
    }
}
