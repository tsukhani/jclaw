package agents;

import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ToolDef;
import llm.TokenUsageEstimator;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.ConfigService;
import services.SessionCompactor;

import java.util.List;
import java.util.function.ToIntFunction;

/**
 * How large a turn's request may grow before {@link CompressionPipeline} shortens the tool results the model has read
 * (JF-1745). When each was shortened the round after its first reading, 58% of the fetches that brought one back came
 * in the very next round, each costing a round and a second full copy. All of them are now shortened in one request,
 * once it passes {@code limit}, so the provider's cached prompt changes once and not every round; the next ones are when
 * the request has grown by {@code step} since.
 *
 * @param toolTokens what the request's tool definitions cost
 * @param limit      the request size, in the compaction trigger's tokens, past which results already read are shortened
 * @param step       how much a request grows after that before the next ones are
 * @param tokens     what one message costs, in the same tokens
 */
public record ResultRoom(int toolTokens, int limit, int step, ToIntFunction<ChatMessage> tokens) {

    /**
     * The limit's share, in percent, of the room between the system prompt and tools and the size at which a summary
     * fires; 0 or less shortens each result in the round after its first reading.
     */
    public static final String PERCENT_KEY = "chat.compression.wholeResultsPercent";
    static final int DEFAULT_PERCENT = 50;
    /** {@link #step}'s share of the same room. */
    static final int STEP_PERCENT = 15;

    /**
     * The room of a request of {@code messages} and {@code tools} on {@code modelId}. Null, which shortens each result
     * once read, when the share is off, the model's window is unknown or the fixed part leaves none.
     */
    public static @Nullable ResultRoom of(List<ChatMessage> messages, @Nullable List<ToolDef> tools, Agent agent,
                                          Conversation conversation, LlmProvider provider, String modelId) {
        int percent = Math.min(100, ConfigService.getInt(PERCENT_KEY, DEFAULT_PERCENT));
        var modelInfo = ModelResolver.resolveModelInfo(agent, conversation, provider).orElse(null);
        if (percent <= 0 || modelInfo == null || modelInfo.contextWindow() <= 0) return null;
        var providerName = ContextWindowManager.providerNameFor(provider);
        var estimate = TokenUsageEstimator.estimateChatRequest(modelId, messages, tools);
        int fixed = ContextWindowManager.adjustedMessageTokens(estimate.fixedTokens(), estimate.modelMatched(),
                providerName, modelId);
        int summaryAt = SessionCompactor.compactionPoint(modelInfo, fixed);
        if (summaryAt == Integer.MAX_VALUE || summaryAt <= fixed) return null;
        long room = (long) summaryAt - fixed;
        boolean pictures = ContextWindowManager.picturesSent(modelInfo);
        return new ResultRoom(ContextWindowManager.adjustedMessageTokens(estimate.toolTokens(), estimate.modelMatched(),
                providerName, modelId),
                (int) (fixed + room * percent / 100), (int) (room * STEP_PERCENT / 100),
                message -> ContextWindowManager.messageTokens(message, pictures, providerName, modelId));
    }
}
