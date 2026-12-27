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
 * cannot be taken back, so a read turn's call fails over only before its first delta and its loop retries only where
 * nothing streamed ({@link LlmProvider#chatStreamAccumulateWithFailover}). A turn no reader is attached to keeps the sync
 * engine's retries and failover until a view of its conversation may have seen one of its deltas
 * ({@link LlmProvider#chatStreamAccumulateUnread}): one that went out with no view subscribed is taken back from the
 * conversation's stream instead (JF-678), and a turn that publishes none, as an inline child's, never has one seen. Its
 * failures end in the reply the sync engine saves.
 */
final class StreamedCall {

    /**
     * A turn's calls: whether no reader is attached, the broadcast their deltas go out on, if any, the flag that
     * stops them, and whether the turn has logged its stop.
     */
    private record Mode(boolean unread, @Nullable TurnBroadcast publishes, AtomicBoolean cancel,
                        AtomicBoolean stopLogged) {}

    private static final ScopedValue<Mode> MODE = ScopedValue.newInstance();

    private StreamedCall() {}

    /**
     * Runs {@code turn}, stopped by {@code cancel}, with its calls unread when {@code reader} is false and their deltas
     * published on {@code publishes}, when given; a nested turn binds its own.
     */
    static void run(boolean reader, @Nullable TurnBroadcast publishes, AtomicBoolean cancel, Runnable turn) {
        ScopedValue.where(MODE, new Mode(!reader, publishes, cancel, new AtomicBoolean())).run(turn);
    }

    /**
     * Whether the cancel of {@code stopped} is still to be logged, which claims it: once a turn for the turn's own flag,
     * whose stop an early return out of a later round meets at several checkpoints; every time for any other flag.
     */
    static boolean claimStopLine(AtomicBoolean stopped) {
        if (!MODE.isBound() || MODE.get().cancel() != stopped) return true;
        return MODE.get().stopLogged().compareAndSet(false, true);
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
        return stoppable((watchers, stop) -> LlmProvider.chatStreamAccumulateUnread(primary, fallback, model, messages,
                tools, onToken, onReasoning, maxTokens, thinkingMode, channel, watchers, stop));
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
        return stoppable((watchers, stop) -> LlmProvider.chatStreamAccumulateUnreadAlone(primary, model, messages,
                tools, onToken, onReasoning, maxTokens, thinkingMode, channel, timeoutEndsCall, watchers, stop));
    }

    /**
     * An unread call, given who may see its deltas, none for a turn that publishes them nowhere, and the stop the turn's
     * flag ends it through.
     */
    private interface UnreadCall {
        LlmProvider.StreamAccumulator start(LlmProvider.@Nullable Watchers watchers, LlmProvider.CallStop stop);
    }

    private static LlmProvider.StreamAccumulator stoppable(UnreadCall call) {
        var mode = MODE.get();
        var publishes = mode.publishes();
        var watchers = publishes == null ? null : publishes.watchCall();
        var stop = new LlmProvider.CallStop(mode.cancel()::get);
        try (var _ = TurnCancellation.register(mode.cancel(), stop::stop)) {
            return call.start(watchers, stop);
        }
    }
}
