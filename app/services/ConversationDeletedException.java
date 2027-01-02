package services;

/** A row was to be saved in a conversation that was deleted, or was being deleted as the save waited for it. */
public final class ConversationDeletedException extends RuntimeException {

    ConversationDeletedException(long conversationId) {
        super("Conversation %d was deleted".formatted(conversationId));
    }
}
