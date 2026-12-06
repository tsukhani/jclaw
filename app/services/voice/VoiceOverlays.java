package services.voice;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The voice overlays open, each on the conversation its session made (JCLAW-862), so that a reply none of an overlay's
 * utterances asked for, such as the agent's once a subagent it yielded on ends, is spoken there (JF-704): no channel
 * carries a voice reply.
 */
public final class VoiceOverlays {

    /** How an open overlay speaks such a reply. */
    @FunctionalInterface
    public interface Speaker {
        /** Speak {@code reply} on {@code turnCancel}, the flag of the turn that wrote it; returns once it is spoken or cut. */
        void speak(String reply, AtomicBoolean turnCancel);
    }

    private static final ConcurrentHashMap<Long, Speaker> OPEN = new ConcurrentHashMap<>();

    private VoiceOverlays() {}

    public static void open(Long conversationId, Speaker speaker) {
        OPEN.put(conversationId, speaker);
    }

    /** Withdraw {@code speaker}; another one opened on the conversation since stays. */
    public static void close(Long conversationId, Speaker speaker) {
        OPEN.remove(conversationId, speaker);
    }

    /** Speak {@code reply} on the overlay open on {@code conversationId}; with none open, nobody hears it. */
    public static void speak(Long conversationId, String reply, AtomicBoolean turnCancel) {
        var speaker = OPEN.get(conversationId);
        if (speaker != null) speaker.speak(reply, turnCancel);
    }
}
