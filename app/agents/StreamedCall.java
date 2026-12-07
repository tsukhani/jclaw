package agents;

import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ToolDef;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * A streamed turn's model calls, by whether a reader watches the turn live (JF-203). Output a reader may have seen
 * cannot be taken back, so a read turn's call fails over only before it starts and its loop retries only where nothing
 * streamed ({@link LlmProvider#chatStreamAccumulateWithFailover}). A turn no reader is attached to keeps the sync
 * engine's retries and failover until its first delta goes out to the turn's watchers
 * ({@link LlmProvider#chatStreamAccumulateUnread}), which never happens for a turn that publishes none, as an inline
 * child's; its failures end in the reply the sync engine saves.
 */
final class StreamedCall {

    /** A turn's calls: whether no reader is attached, whether watchers see their deltas, and the flag that stops them. */
    private record Mode(boolean unread, boolean watched, AtomicBoolean cancel) {}

    private static final ScopedValue<Mode> MODE = ScopedValue.newInstance();

    private StreamedCall() {}

    /**
     * Runs {@code turn}, stopped by {@code cancel}, with its calls unread when {@code reader} is false and watched when
     * it {@code publishesDeltas} to the conversation's watchers; a nested turn binds its own.
     */
    static void run(boolean reader, boolean publishesDeltas, AtomicBoolean cancel, Runnable turn) {
        ScopedValue.where(MODE, new Mode(!reader, publishesDeltas, cancel)).run(turn);
    }

    /** Whether the turn on this thread has no reader attached; false outside a turn. */
    static boolean unread() {
        return MODE.isBound() && MODE.get().unread();
    }

    /**
     * The turn's call on {@code primary}, failing over to {@code fallback} as its mode allows. An unread call blocks
     * until it settles, so the turn's stop ends it through the flag's cancel actions, as a read turn's await does.
     */
    @SuppressWarnings("java:S107") // chatStreamAccumulateWithFailover's call surface
    static LlmProvider.StreamAccumulator start(LlmProvider primary, LlmProvider.@Nullable Fallback fallback,
                                               String model, List<ChatMessage> messages,
                                               @Nullable List<ToolDef> tools, Consumer<String> onToken,
                                               Consumer<String> onReasoning, @Nullable Integer maxTokens,
                                               @Nullable String thinkingMode, @Nullable String channel) {
        if (!unread()) {
            return LlmProvider.chatStreamAccumulateWithFailover(primary, fallback, model, messages, tools, onToken,
                    onReasoning, maxTokens, thinkingMode, channel);
        }
        return stoppable((watched, stop) -> LlmProvider.chatStreamAccumulateUnread(primary, fallback, model, messages,
                tools, onToken, onReasoning, maxTokens, thinkingMode, channel, watched, stop));
    }

    /**
     * {@link #start} on {@code primary} alone, for a caller that asks the agent's fallback itself once this call
     * settles. An unread call ends at its first timed-out attempt when {@code timeoutEndsCall}, as it does when a
     * fallback covers the primary; a read call makes one attempt either way.
     */
    @SuppressWarnings("java:S107") // start's call surface, the timeout rule in place of the fallback
    static LlmProvider.StreamAccumulator startAlone(LlmProvider primary, boolean timeoutEndsCall,
                                                    String model, List<ChatMessage> messages,
                                                    @Nullable List<ToolDef> tools, Consumer<String> onToken,
                                                    Consumer<String> onReasoning, @Nullable Integer maxTokens,
                                                    @Nullable String thinkingMode, @Nullable String channel) {
        if (!unread()) {
            return LlmProvider.chatStreamAccumulateWithFailover(primary, null, model, messages, tools, onToken,
                    onReasoning, maxTokens, thinkingMode, channel);
        }
        return stoppable((watched, stop) -> LlmProvider.chatStreamAccumulateUnreadAlone(primary, model, messages,
                tools, onToken, onReasoning, maxTokens, thinkingMode, channel, timeoutEndsCall, watched, stop));
    }

    /** An unread call, given whether watchers see its deltas and the stop the turn's flag ends it through. */
    private interface UnreadCall {
        LlmProvider.StreamAccumulator start(boolean watched, LlmProvider.CallStop stop);
    }

    private static LlmProvider.StreamAccumulator stoppable(UnreadCall call) {
        var mode = MODE.get();
        var stop = new LlmProvider.CallStop();
        try (var _ = TurnCancellation.register(mode.cancel(), stop::stop)) {
            return call.start(mode.watched(), stop);
        }
    }
}
