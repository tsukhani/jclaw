package models;

import org.jspecify.annotations.Nullable;

/**
 * Which memories a turn may read (JF-147). A {@link MemoryAuthorType#GUEST_TURN} row is visible
 * only in a chat with the channel and peer it came from; every other row, a null author included,
 * is visible everywhere, unless {@code guestRowsOnly}, where nothing but that chat's guest rows is
 * (JF-1060). The peer is the chat, so a group's guest rows are the group's, and {@code /new} keeps
 * them because it keeps the peer.
 */
public record MemoryScope(@Nullable String channel, @Nullable String peer, boolean guestRowsOnly) {

    /** No chat behind the read — a task fire, an introspection: no guest row is visible. */
    public static final MemoryScope NONE = new MemoryScope(null, null);

    public MemoryScope(@Nullable String channel, @Nullable String peer) {
        this(channel, peer, false);
    }

    public static MemoryScope of(@Nullable Conversation conversation) {
        return forTurn(conversation, false);
    }

    /**
     * What a turn in {@code conversation} may read. A guest's turn of main reads only that chat's
     * guest rows: main's other memories are the operator's ({@link agents.DangerousActionGate#guestTurnOfMain}).
     */
    public static MemoryScope forTurn(@Nullable Conversation conversation, boolean guestTurnOfMain) {
        if (conversation == null) return guestTurnOfMain ? new MemoryScope(null, null, true) : NONE;
        return new MemoryScope(conversation.channelType, conversation.peerId, guestTurnOfMain);
    }

    /**
     * What a new memory of {@code agent} is compared against for dedup and supersession. A guest's
     * write is compared against what its turn reads; anyone else's against no guest row, so the
     * operator's fact is stored as the operator's even where a guest already said it.
     */
    public static MemoryScope forWrite(@Nullable MemoryAuthorType author, @Nullable Conversation source,
                                       @Nullable Agent agent) {
        if (author != MemoryAuthorType.GUEST_TURN) return NONE;
        return forTurn(source, agent != null && agent.isMain());
    }

    /** Whether any guest row can be visible here: only a chat with a known channel and peer admits one. */
    public boolean admitsGuestRows() {
        return channel != null && peer != null;
    }
}
