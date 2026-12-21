package agents;

/**
 * How a turn whose conversation does not exist ends, whether its lookup found none or the conversation was deleted
 * before the turn saved its request: the request never runs, and a caller answers it not found, never as a failure to
 * send again.
 */
public final class ConversationNotFoundException extends RuntimeException {

    ConversationNotFoundException() {
        super("Conversation not found");
    }
}
