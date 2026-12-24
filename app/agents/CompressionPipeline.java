package agents;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ToolDef;
import llm.TokenUsageEstimator;
import models.Agent;
import models.Conversation;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import play.Logger;
import services.CompressionMetrics;
import services.ConfigService;
import services.compression.CodeCompressor;
import services.compression.ContentCompressor;
import services.compression.ContentHash;
import services.compression.ContentType;
import services.compression.ContentTypeDetector;
import services.compression.JsonCompressor;
import services.compression.TextCompressor;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

/**
 * Content-aware compression pipeline (JCLAW-465 core). Sits between
 * {@code MessageHydrator.buildMessages()} and {@code CompactionGate} in the
 * agent run loop: it shrinks individual TOOL-role message bodies (structured
 * tool outputs) BEFORE the existing compaction/trim stages, so the budget
 * check sees the smaller payload and compaction fires less often.
 *
 * <p><b>Routing (JCLAW-460):</b> each eligible body is classified by
 * {@link ContentTypeDetector} and sent to the matching {@link ContentCompressor}:
 * JSON (JCLAW-461), CODE (JCLAW-463), and TEXT/LOG (JCLAW-464, statistical).
 *
 * <p><b>Per-agent gating (JCLAW-463/464/465):</b> the master enable
 * ({@link Agent#compressionEffective()}) gates everything; under it, per-type
 * sub-toggles ({@code compression{Json,Code,Text}Effective()}) decide which
 * content types are compressed, and {@code compressionTargetRatio} tunes the
 * text compressor's aggressiveness. {@link #enabledTypesFor} and the agent's
 * ratio fold into the {@link CompressionSettings} passed to the router.
 *
 * <p><b>First view:</b> a tool result the model has not read yet (it follows the
 * last assistant message) stays whole up to {@code chat.compression.firstViewMaxTokens}
 * and is compressed from the next round on. A call whose tool declares
 * {@link ToolRegistry.Tool#verbatimResult} is never compressed.
 *
 * <p><b>Safety:</b> only TOOL-role messages with plain String content are
 * touched — USER / ASSISTANT / SYSTEM turns (intent, instructions) are never
 * compressed. Token measurement is authoritative (jtokkit via
 * {@link TokenUsageEstimator}); a per-message token-level inflation guard keeps
 * the original whenever compression doesn't actually save tokens.
 */
public final class CompressionPipeline {

    private CompressionPipeline() {}

    private static final JsonCompressor JSON = new JsonCompressor();
    private static final CodeCompressor CODE = new CodeCompressor();

    // ccr_retrieve exists to UN-compress; its output must never be recompressed.
    // Literal rather than tools.CcrRetrieveTool.TOOL_NAME to avoid an
    // agents <-> tools package cycle.
    private static final String CCR_RETRIEVE_TOOL = "ccr_retrieve";

    /**
     * Whether a request carrying {@code tools} lets the model call {@code ccr_retrieve}. Only then does a shortened
     * text name the tool; otherwise it says the full text cannot be fetched, since a call would only be refused.
     */
    public static boolean retrievable(@Nullable List<ToolDef> tools) {
        if (tools == null) return false;
        for (var tool : tools) {
            var fn = tool.function();
            if (fn != null && CCR_RETRIEVE_TOOL.equals(fn.name())) return true;
        }
        return false;
    }

    // What compression wrote, by String instance, with the original's handle. A tool result is outside text
    // and can end in a copy of the marker, so the text cannot say what it is. Weak keys compare by identity
    // and leave with the message list that holds them; compressed text is never stored.
    private static final Cache<String, String> OWN_OUTPUT = Caffeine.newBuilder().weakKeys().build();

    static final String FIRST_VIEW_MAX_TOKENS_KEY = "chat.compression.firstViewMaxTokens";
    static final int DEFAULT_FIRST_VIEW_MAX_TOKENS = 6_000;

    /**
     * Enabled content types, the text compressor's aggressiveness, the metrics agent id + channel, and whether the
     * request offers {@code ccr_retrieve} ({@link #retrievable}).
     */
    private record CompressionSettings(Set<ContentType> types, double targetRatio,
                                       @Nullable String agentId, @Nullable String channel, boolean retrievable) {}

    /** The compressor for a content type. TEXT/LOG share the statistical compressor, tuned per agent. */
    private static ContentCompressor compressorFor(ContentType type, double targetRatio) {
        return switch (type) {
            case JSON -> JSON;
            case CODE -> CODE;
            case LOG, TEXT -> new TextCompressor(targetRatio);
        };
    }

    /**
     * Compress eligible messages for the agent's effective model. No-op (returns
     * the input list) when the master is off, no content type is enabled, the
     * model can't be resolved, or nothing changed. {@code retrievable} is whether the
     * request offers {@code ccr_retrieve}, which a compressed result's marker names only then.
     */
    public static List<ChatMessage> compress(List<ChatMessage> messages, Agent agent, Conversation conversation,
                                             boolean retrievable) {
        if (messages == null || messages.isEmpty() || agent == null || !agent.compressionEffective()) {
            return messages;
        }
        var types = enabledTypesFor(agent);
        if (types.isEmpty()) return messages;
        var modelId = ModelResolver.effectiveModelId(agent, conversation);
        if (modelId == null || modelId.isBlank()) return messages;
        var ratio = agent.compressionTargetRatio != null
                ? agent.compressionTargetRatio : TextCompressor.DEFAULT_TARGET_RATIO;
        var agentId = agent.id != null ? String.valueOf(agent.id) : null;
        var channel = conversation != null ? conversation.channelType : null;
        return compressMessages(messages, modelId,
                ConfigService.getInt("chat.compression.minTokens", 250),
                ConfigService.getInt(FIRST_VIEW_MAX_TOKENS_KEY, DEFAULT_FIRST_VIEW_MAX_TOKENS),
                new CompressionSettings(types, ratio, agentId, channel, retrievable));
    }

    /** Content types compressed for this agent: master on, per-type sub-toggle not opted out. */
    private static Set<ContentType> enabledTypesFor(Agent agent) {
        var set = EnumSet.noneOf(ContentType.class);
        if (agent.compressionJsonEffective()) set.add(ContentType.JSON);
        if (agent.compressionCodeEffective()) set.add(ContentType.CODE);
        if (agent.compressionTextEffective()) {
            set.add(ContentType.TEXT);
            set.add(ContentType.LOG);
        }
        return set;
    }

    /**
     * Pure compression core — a test seam that enables every content type at the
     * default target ratio, so routing and the token-level inflation guard can be
     * exercised without an {@link Agent} / {@link Conversation} or per-agent
     * config. Returns the same list instance when nothing was compressed, so
     * callers can cheaply detect a no-op. The first-view rule is off here, so a
     * lone tool message is compressed.
     */
    public static List<ChatMessage> compressMessages(List<ChatMessage> messages, String modelId, int minTokens) {
        return compressMessages(messages, modelId, minTokens, 0);
    }

    /** The same seam with the first-view rule on: an unread result of at most {@code firstViewMaxTokens} stays whole. */
    public static List<ChatMessage> compressMessages(List<ChatMessage> messages, String modelId, int minTokens,
                                                     int firstViewMaxTokens) {
        return compressMessages(messages, modelId, minTokens, firstViewMaxTokens,
                new CompressionSettings(EnumSet.allOf(ContentType.class), TextCompressor.DEFAULT_TARGET_RATIO, null, null,
                        true));
    }

    private static List<ChatMessage> compressMessages(List<ChatMessage> messages, String modelId, int minTokens,
                                                      int firstViewMaxTokens, CompressionSettings settings) {
        // Tool results after the last assistant message have not reached the model yet.
        int lastAssistant = lastAssistantIndex(messages);
        var argsByCallId = new HashMap<String, String>();
        var out = new ArrayList<ChatMessage>(messages.size());
        var anyChanged = false;
        for (int i = 0; i < messages.size(); i++) {
            var msg = messages.get(i);
            if (msg.toolCalls() != null) {
                for (var call : msg.toolCalls()) {
                    if (call.id() != null) argsByCallId.put(call.id(), call.function().arguments());
                }
            }
            var callArgs = msg.toolCallId() == null ? null : argsByCallId.get(msg.toolCallId());
            var compressed = maybeCompress(msg, modelId, minTokens, i > lastAssistant ? firstViewMaxTokens : 0,
                    callArgs, settings);
            anyChanged |= compressed != msg;
            out.add(compressed);
        }
        return anyChanged ? out : messages;
    }

    /** The handle {@code ccr_retrieve} finds {@code body}'s original under: the one compression recorded, else its own hash. */
    static String retrievalHandle(String body) {
        var original = OWN_OUTPUT.getIfPresent(body);
        return original != null ? original : ContentHash.handle(body);
    }

    /** {@code shortened} is {@code text} cut down, so a stub of it must name the same original. */
    static void carryHandle(String text, String shortened) {
        var original = OWN_OUTPUT.getIfPresent(text);
        if (original != null) OWN_OUTPUT.put(shortened, original);
    }

    private static int lastAssistantIndex(List<ChatMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (MessageRole.ASSISTANT.value.equals(messages.get(i).role())) return i;
        }
        return -1;
    }

    private static boolean declaredWhole(@Nullable String toolName, String argsJson) {
        var tool = ToolRegistry.lookupTool(toolName);
        return tool != null && (tool.verbatimResult(argsJson) || tool.keepsResultInContext(argsJson));
    }

    private static ChatMessage maybeCompress(ChatMessage msg, String modelId, int minTokens, int wholeUpToTokens,
                                             @Nullable String callArgs, CompressionSettings settings) {
        // Only TOOL-role messages with plain String content are eligible:
        // structured tool outputs are where the redundancy lives, and leaving
        // user/assistant/system turns untouched preserves intent + instructions.
        if (!MessageRole.TOOL.value.equals(msg.role())) return msg;
        // Recompressing ccr_retrieve's output would hand the LLM the same elided
        // view it called the tool to escape — a retrieval loop. Pass it through.
        if (CCR_RETRIEVE_TOOL.equals(msg.toolName())) return msg;
        if (!(msg.content() instanceof String content) || content.isBlank()) return msg;
        // The prepare step's compressed copy seeds the tool loop, so later rounds meet it here. Compressed
        // again it loses its marker, and a handle hashed from compressed text matches no Message row.
        if (OWN_OUTPUT.getIfPresent(content) != null) return msg;
        // A catalog compressed to its first entries is fetched back whole, and then sent twice;
        // a skill's instructions compressed lose the rules the model has not used yet.
        if (callArgs != null && declaredWhole(msg.toolName(), callArgs)) return msg;

        var before = TokenUsageEstimator.estimateMessage(modelId, msg).tokens();
        if (before < minTokens) return msg; // below the floor — not worth the work
        // Compressed unread, most results were fetched back through ccr_retrieve in the next round.
        if (before <= wholeUpToTokens) return msg;

        var type = ContentTypeDetector.detect(content);
        if (!settings.types().contains(type)) return msg; // type disabled for this agent

        var result = compressorFor(type, settings.targetRatio()).compress(content);
        if (!result.changed()) return msg;

        // JCLAW-462 (CCR): leave a retrieval handle so the LLM can pull the
        // full original via ccr_retrieve. The handle is the hash of the ORIGINAL
        // content, which ccr_retrieve recomputes over the durable Message row.
        var handle = ContentHash.handle(content);
        var hinted = result.content() + (settings.retrievable()
                ? "\n[compressed — call ccr_retrieve(\"" + handle + "\") for the full original]"
                : "\n[compressed — the full original cannot be fetched in this conversation]");
        var candidate = new ChatMessage(msg.role(), hinted, msg.toolCalls(),
                msg.toolCallId(), msg.toolName());
        var after = TokenUsageEstimator.estimateMessage(modelId, candidate).tokens();
        if (after >= before) {
            // Char savings didn't translate to token savings — keep the original.
            Logger.debug("[compress] inflation guard %s/%s %d->%d tokens, kept original",
                    type, result.algorithm(), before, after);
            CompressionMetrics.recordInflationGuard(settings.agentId(), settings.channel(), modelId, type.name(), before, after);
            return msg;
        }
        Logger.debug("[compress] %s/%s%s %d->%d tokens (-%d)",
                type, result.algorithm(), result.degraded() ? " (degraded)" : "",
                before, after, before - after);
        CompressionMetrics.recordCompression(settings.agentId(), settings.channel(), msg.toolName(), handle, modelId,
                type.name(), result.algorithm(), before, after);
        OWN_OUTPUT.put(hinted, handle);
        return candidate;
    }
}
