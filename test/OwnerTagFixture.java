import agents.DangerousActionGate;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.Tx;

import java.util.function.Supplier;

/**
 * Binds the owner's tag for the chat a test's turn runs on, read off its stored conversation, as each inbound turn binds
 * it for the chat it was proven in: the tag counts only for a chat with that channel and peer (JF-1166).
 */
public final class OwnerTagFixture {

    private OwnerTagFixture() {}

    /** {@code body} under {@code ownerInitiated} for the chat of {@code conversationId}, which must be stored. */
    public static <T> T inChat(boolean ownerInitiated, Long conversationId, Supplier<T> body) {
        var chat = Tx.run(() -> {
            Conversation c = Conversation.findById(conversationId);
            if (c == null) throw new IllegalStateException("no conversation " + conversationId + " to bind the tag for");
            return new String[] {c.channelType, c.peerId};
        });
        return DangerousActionGate.withOwnerInitiated(ownerInitiated, chat[0], chat[1], body);
    }

    /**
     * {@link #inChat} for a turn in {@code conversationId}; with none, a task fire, whose trust comes from its task
     * alone since the tag counts for no turn without a chat (JF-148): the owner's is a fire of a task the operator made
     * in web chat, and anyone else's binds a guest's tag, so no tag an outer scope bound carries in.
     */
    public static <T> T onTurn(boolean ownerInitiated, @Nullable Long conversationId, Supplier<T> body) {
        if (conversationId != null) return inChat(ownerInitiated, conversationId, body);
        return ownerInitiated ? DangerousActionGate.withFireOrigin("web", body)
                : DangerousActionGate.withOwnerInitiated(false, "web", null, body);
    }
}
