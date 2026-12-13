package agents;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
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
public final class SteerJoin {

    /** The status frame that tells the turn's viewers a steered request was saved, so they read its row. */
    static final String STEERED_STATUS = "{\"steered\":%d}";

    // By instance: a steered message is the newest user message of the calls after it joins, and the steps that find the
    // turn's own request as the newest one (ToolResultPruner, ContextWindowManager, ToolImages, CheckListTool.staleNote)
    // skip it, or they would treat the request and the turn's earlier rounds as an earlier turn's. A later turn loads the
    // row as an ordinary message, which is what it is by then.
    private static final Cache<ChatMessage, Boolean> STEERED = Caffeine.newBuilder().weakKeys().build();

    private SteerJoin() {}

    /**
     * Where the requests steered into a turn wait: {@code conversationId}'s queue, which the turn owns on
     * {@code turnFlag}. A chat turn's is its own conversation; an eval capture's turn runs in none, so its harness hands
     * the turn the one it steers in (JF-912).
     */
    public record Source(Long conversationId, AtomicBoolean turnFlag) {}

    /** A user message steered into the running turn, which {@link #isSteered} knows. */
    static ChatMessage userMessage(String content) {
        var message = ChatMessage.user(content);
        STEERED.put(message, Boolean.TRUE);
        return message;
    }

    /** Whether {@code message} joined the running turn as a steer, after the turn's own request. */
    public static boolean isSteered(ChatMessage message) {
        return STEERED.getIfPresent(message) != null;
    }

    /**
     * Save the requests steered into the turn whose cancel flag is {@code turnFlag} and add them to {@code messages},
     * the next call's request, as user messages in line order.
     *
     * @param onStatus the frames the turn's watchers get, the streaming tab's and a sync turn's alike; null for a turn
     *                 no one watches, such as a task's
     */
    static void join(@Nullable Long conversationId, @Nullable AtomicBoolean turnFlag, AgentExecutionSink sink,
                     List<ChatMessage> messages, @Nullable Consumer<String> onStatus) {
        if (conversationId == null || turnFlag == null) return;
        var steered = ConversationQueue.takeSteered(conversationId, turnFlag,
                taken -> sink.commit(() -> taken.forEach(sink::appendSteeredMessage)));
        if (steered.isEmpty()) return;
        for (var request : steered) messages.add(userMessage(request.form().content(request.text())));
        EventLogger.info("queue", "%d steered request(s) joined the turn in conversation %d"
                .formatted(steered.size(), conversationId));
        if (onStatus != null) onStatus.accept(STEERED_STATUS.formatted(steered.size()));
    }
}
