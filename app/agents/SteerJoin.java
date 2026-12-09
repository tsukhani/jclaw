package agents;

import llm.LlmTypes.ChatMessage;
import org.jspecify.annotations.Nullable;
import services.ConversationQueue;
import services.EventLogger;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * JF-205: the requests the operator steered into a running turn join it at a model boundary, once a tool round's
 * results are in and before the next model call, never inside a call or a tool. Both engines' tool loops call it.
 */
final class SteerJoin {

    /** The status frame that tells the turn's viewers a steered request was saved, so they read its row. */
    static final String STEERED_STATUS = "{\"steered\":%d}";

    private SteerJoin() {}

    /**
     * Save the requests steered into the turn whose cancel flag is {@code turnFlag} and add them to {@code messages},
     * the next call's request, as user messages in line order.
     *
     * @param onStatus the turn's status frames; null for a turn no page streams, whose sink announces its rows
     */
    static void join(@Nullable Long conversationId, @Nullable AtomicBoolean turnFlag, AgentExecutionSink sink,
                     List<ChatMessage> messages, @Nullable Consumer<String> onStatus) {
        if (conversationId == null || turnFlag == null) return;
        var steered = ConversationQueue.takeSteered(conversationId, turnFlag,
                taken -> sink.commit(() -> taken.forEach(sink::appendSteeredMessage)));
        if (steered.isEmpty()) return;
        for (var request : steered) messages.add(ChatMessage.user(request.form().content(request.text())));
        EventLogger.info("queue", "%d steered request(s) joined the turn in conversation %d"
                .formatted(steered.size(), conversationId));
        if (onStatus != null) onStatus.accept(STEERED_STATUS.formatted(steered.size()));
    }
}
