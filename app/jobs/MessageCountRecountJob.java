package jobs;

import play.Play;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import play.libs.F;
import services.ConversationService;
import services.ConversationService.MessageRecount;
import services.EventLogger;
import services.Tx;
import utils.AotTraining;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * JF-1075: set each conversation's stored message count to its rows at boot. Counts saved before every append, delete
 * and rewind moved the count in the database had drifted, and a row {@link ConversationService#countLater} had not yet
 * counted when JClaw stopped is counted here. Idempotent: a count that is right is left alone. JF-1087: a boot after a
 * clean stop that owed no count ({@link ConversationService#sealMessageCounts()}) skips it.
 */
// Before priority 0, where async start jobs such as ChannelRunnerJob begin taking messages that append rows.
@OnApplicationStart(priority = -1)
public class MessageCountRecountJob extends Job<Void> {

    @Override
    public void doJob() {
        if (Play.runningInTestMode()) {
            return;
        }
        recountUnlessSettled(ConversationService::recountMessages, AotTraining.thisJvm());
    }

    /**
     * {@link #recount}, unless the last stop marked the counts settled: then it deletes the mark, in the caller's
     * transaction, recounts nothing and logs that it skipped. No mark means a crash, a kill, a stop that left a count
     * owed, the first start of a build that writes it, or a database restored from a backup taken while JClaw ran.
     * {@code trainingRun} marks the line as the AOT cache's training run's, which runs this job on the same database
     * before the real start.
     */
    public static void recountUnlessSettled(F.Function0<MessageRecount> recount, boolean trainingRun) {
        if (settled()) {
            EventLogger.info("system", "The message counts were marked settled at the last stop, so none were recounted"
                    + trainingRunNote(trainingRun));
            return;
        }
        recount(recount, trainingRun);
    }

    private static boolean settled() {
        try {
            return ConversationService.takeSettledMark();
        } catch (RuntimeException e) {
            EventLogger.warn("system", "The mark that the message counts are settled was not read or deleted, so they "
                    + "are recounted: " + EventLogger.rootCause(e));
            return false;
        }
    }

    /**
     * Runs {@code recount} in a transaction and logs how many conversations it checked, how many counts it corrected
     * and how long it took. A failure is logged and not thrown: a wrong count misleads only the Conversations list, so
     * it must not stop the boot.
     */
    public static void recount(F.Function0<MessageRecount> recount, boolean trainingRun) {
        try {
            long start = System.nanoTime();
            var done = Tx.run(recount);
            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            EventLogger.info("system", String.format(Locale.ROOT,
                    "Recounted the message counts of %,d %s in %d ms and corrected %,d%s", done.checked(),
                    done.checked() == 1 ? "conversation" : "conversations", ms, done.corrected(),
                    trainingRunNote(trainingRun)));
        } catch (RuntimeException e) {
            EventLogger.warn("system", "Message count recount failed: %s".formatted(e.getMessage()));
        }
    }

    private static String trainingRunNote(boolean trainingRun) {
        return trainingRun ? " (AOT training run)" : "";
    }
}
