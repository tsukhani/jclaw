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
 * ({@link LlmProvider#chatStreamAccumulateUnread}), and its failures end in the reply the sync engine saves.
 */
final class StreamedCall {

    /** A turn's calls: whether no reader is attached, and the flag whose cancel stops them. */
    private record Mode(boolean unread, AtomicBoolean cancel) {}

    private static final ScopedValue<Mode> MODE = ScopedValue.newInstance();

    private StreamedCall() {}

    /** Runs {@code turn}, stopped by {@code cancel}, with its calls unread when {@code reader} is false; a nested turn binds its own. */
    static void run(boolean reader, AtomicBoolean cancel, Runnable turn) {
        ScopedValue.where(MODE, new Mode(!reader, cancel)).run(turn);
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
        var stop = new LlmProvider.CallStop();
        try (var _ = TurnCancellation.register(MODE.get().cancel(), stop::stop)) {
            return LlmProvider.chatStreamAccumulateUnread(primary, fallback, model, messages, tools, onToken,
                    onReasoning, maxTokens, thinkingMode, channel, stop);
        }
    }
}
