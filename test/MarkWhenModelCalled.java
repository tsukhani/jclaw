import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.ConversationService;
import services.Tx;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads, when a {@link HeldModel} is called, whether the newest conversation of the watched agent counts as having
 * read outside content (JF-717). A mark set only after the model ran would come too late: that very turn can ask for
 * the persona edit. Hand it to {@link HeldModel#answering(Runnable)}, then {@link #watch} the agent once it exists.
 */
public final class MarkWhenModelCalled implements Runnable {

    private volatile @Nullable Long agentId;
    private final Map<Long, Boolean> marks = new ConcurrentHashMap<>();

    public void watch(long agentId) {
        this.agentId = agentId;
    }

    @Override
    public void run() {
        var watched = agentId;
        if (watched == null) return;
        Long newest = Tx.run(() -> {
            Conversation found = Conversation.find("agent.id = ?1 ORDER BY id DESC", watched).first();
            return found == null ? null : found.id;
        });
        if (newest != null) marks.put(newest, ConversationService.hasReadOutsideContent(newest));
    }

    /** The mark {@code conversationId} had when the model was called in it, or null when it never was. */
    public @Nullable Boolean of(long conversationId) {
        return marks.get(conversationId);
    }
}
