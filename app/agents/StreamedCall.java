package agents;

import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ToolDef;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.Consumer;

/**
 * A streamed turn's model calls, by whether a reader watches the turn live (JF-203). Output a reader may have seen
 * cannot be taken back, so a read turn's call fails over only before it starts and its loop retries only where nothing
 * streamed ({@link LlmProvider#chatStreamAccumulateWithFailover}). A turn no reader is attached to keeps the sync
 * engine's retries and failover instead ({@link LlmProvider#chatStreamAccumulateUnread}), and its failures end in the
 * reply the sync engine saves.
 */
final class StreamedCall {

    private static final ScopedValue<Boolean> UNREAD = ScopedValue.newInstance();

    private StreamedCall() {}

    /** Runs {@code turn} with its calls unread when {@code reader} is false; a nested turn binds its own. */
    static void run(boolean reader, Runnable turn) {
        ScopedValue.where(UNREAD, !reader).run(turn);
    }

    /** Whether the turn on this thread has no reader attached; false outside a turn. */
    static boolean unread() {
        return UNREAD.isBound() && UNREAD.get();
    }

    /** The turn's call on {@code primary}, failing over to {@code fallback} as its mode allows. */
    @SuppressWarnings("java:S107") // chatStreamAccumulateWithFailover's call surface
    static LlmProvider.StreamAccumulator start(LlmProvider primary, LlmProvider.@Nullable Fallback fallback,
                                               String model, List<ChatMessage> messages,
                                               @Nullable List<ToolDef> tools, Consumer<String> onToken,
                                               Consumer<String> onReasoning, @Nullable Integer maxTokens,
                                               @Nullable String thinkingMode, @Nullable String channel) {
        return unread()
                ? LlmProvider.chatStreamAccumulateUnread(primary, fallback, model, messages, tools, onToken,
                        onReasoning, maxTokens, thinkingMode, channel)
                : LlmProvider.chatStreamAccumulateWithFailover(primary, fallback, model, messages, tools, onToken,
                        onReasoning, maxTokens, thinkingMode, channel);
    }
}
