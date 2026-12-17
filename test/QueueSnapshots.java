import services.ConversationQueue;
import services.ConversationQueue.PendingView;
import services.ConversationQueue.QueuedMessage;
import services.ConversationQueue.Restored;
import services.ConversationQueue.Snapshot;
import services.ConversationQueue.WaitingRequest;
import utils.AppClock;

import java.util.List;

/**
 * A queue read and restored as the tests that predate Chat's Queue panel pin it: busy, sizes, Stop, the waiting texts,
 * places and pauses, and clears. Each request's id and queued time and the running request are
 * ConversationQueueLineTest's (JF-228), its batch and whether it came from Chat ConversationQueueBatchTest's (JF-690),
 * and the answered requests ApiConversationQueueInterruptTest's (JF-689), so here they read as zero, empty, none, null
 * and false, and no restored message is paused.
 */
public final class QueueSnapshots {

    private QueueSnapshots() {}

    public static Snapshot snapshot(boolean busy, int queueSize, boolean stoppable, boolean stopDropsQueue,
                                    List<PendingView> pending, int clears) {
        return new Snapshot(busy, queueSize, stoppable, stopDropsQueue, pending, clears, null,
                ConversationQueue.MAX_QUEUE_SIZE, List.of(), null);
    }

    public static PendingView view(String text, List<String> attachmentNames, int position) {
        return new PendingView(0, text, attachmentNames, position, false, "", null, false, null, null, null, null,
                null);
    }

    /** Every sender's waiting messages, in the order they run, as Chat's {@code /queue} lists them. */
    public static List<QueuedMessage> waiting(Long conversationId) {
        return ConversationQueue.waitingLine(conversationId, null, null, null).stream()
                .map(WaitingRequest::message).toList();
    }

    /**
     * A restart's restore of {@code messages}, none of them paused, on a conversation of {@code channel}.
     *
     * @return the generation the first runs under when it took the conversation, else {@link ConversationQueue#NOT_ACQUIRED}
     */
    public static long restore(Long conversationId, String channel, List<QueuedMessage> messages) {
        var now = AppClock.now();
        var started = ConversationQueue.tryAcquireRestoredLine(conversationId, channel,
                messages.stream().map(m -> new Restored(m, false, now)).toList());
        return started != null ? started.generation() : ConversationQueue.NOT_ACQUIRED;
    }

    /** The conversation's queue read, less the ids, times and running request. */
    public static Snapshot read(Long conversationId, String channelType) {
        var s = ConversationQueue.snapshot(conversationId, channelType);
        return new Snapshot(s.busy(), s.queueSize(), s.stoppable(), s.stopDropsQueue(),
                s.pending().stream()
                        .map(p -> new PendingView(0, p.text(), p.attachmentNames(), p.position(), p.paused(), "",
                                null, false, null, null, null, null, null))
                        .toList(),
                s.clears(), null, s.limit(), List.of(), null);
    }
}
