package agents;

/**
 * How a turn whose conversation does not exist ends, whether its lookup found none or the conversation was deleted
 * before the turn saved its request: the request never runs. Its own type lets a caller tell this end from a failed
 * turn: {@code /api/chat/send} and the app invoke answer it 404, and {@link TurnFrames#error} renders it as the
 * conversation-gone frame.
 */
public final class ConversationNotFoundException extends RuntimeException {

    ConversationNotFoundException() {
        super("Conversation not found");
    }
}
