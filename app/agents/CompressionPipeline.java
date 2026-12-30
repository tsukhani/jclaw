package agents;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import llm.LlmProvider;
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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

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
 * <p><b>Whole results:</b> a tool result the model has not read yet (it follows the
 * last assistant message) stays whole up to {@code chat.compression.firstViewMaxTokens}.
 * Within a turn it then stays whole while the request is under the {@link ResultRoom};
 * an earlier turn's result is compressed when the turn starts. A call whose tool declares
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

    /**
     * Compress eligible messages for the agent's effective model. No-op (returns
     * the input list) when the master is off, no content type is enabled, the
     * model can't be resolved, or nothing changed. {@code retrievable} is whether the
     * request offers {@code ccr_retrieve}, which a compressed result's marker names only then.
     */
    public static List<ChatMessage> compress(List<ChatMessage> messages, Agent agent, Conversation conversation,
                                             boolean retrievable) {
        return compress(messages, agent, conversation, retrievable, _ -> null);
    }

    /**
     * {@link #compress} for a round of a turn on {@code provider} offering {@code tools}: results the model has read stay
     * whole while the request is under its {@link ResultRoom}.
     */
    static List<ChatMessage> compressRound(List<ChatMessage> messages, Agent agent, Conversation conversation,
                                           LlmProvider provider, @Nullable List<ToolDef> tools, boolean retrievable) {
        return compress(messages, agent, conversation, retrievable,
                modelId -> ResultRoom.of(messages, tools, agent, conversation, provider, modelId));
    }

    private static List<ChatMessage> compress(List<ChatMessage> messages, Agent agent, Conversation conversation,
                                              boolean retrievable, Function<String, @Nullable ResultRoom> roomOn) {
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
                ConfigService.getInt(FIRST_VIEW_MAX_TOKENS_KEY, DEFAULT_FIRST_VIEW_MAX_TOKENS), roomOn.apply(modelId),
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
        return compressMessages(messages, modelId, minTokens, firstViewMaxTokens, null);
    }

    /** The same seam for a round of a turn, whose read results stay whole while {@code room} lasts. */
    public static List<ChatMessage> compressMessages(List<ChatMessage> messages, String modelId, int minTokens,
                                                     int firstViewMaxTokens, @Nullable ResultRoom room) {
        return compressMessages(messages, modelId, minTokens, firstViewMaxTokens, room,
                new CompressionSettings(EnumSet.allOf(ContentType.class), TextCompressor.DEFAULT_TARGET_RATIO, null, null,
                        true));
    }

    private static List<ChatMessage> compressMessages(List<ChatMessage> messages, String modelId, int minTokens,
                                                      int firstViewMaxTokens, @Nullable ResultRoom room,
                                                      CompressionSettings settings) {
        var argsByCallId = new HashMap<String, String>();
        var view = new View(modelId, firstViewMaxTokens, room, settings);
        for (var msg : messages) {
            if (msg.toolCalls() != null) {
                for (var call : msg.toolCalls()) {
                    if (call.id() != null) argsByCallId.put(call.id(), call.function().arguments());
                }
            }
            var callArgs = msg.toolCallId() == null ? null : argsByCallId.get(msg.toolCallId());
            view.add(msg, compressibleTokens(msg, modelId, minTokens, callArgs));
        }
        view.end();
        return view.changed ? view.out : messages;
    }

    /**
     * One request, built message by message. Each assistant message in it answered an earlier request that held what
     * precedes it, so sizing the request at each one repeats what those requests shortened, and the prompt they left in
     * the provider's cache is sent again unchanged.
     */
    private static final class View {
        private final List<ChatMessage> out = new ArrayList<>();
        /** Where the results still whole that may be shortened are, oldest first. */
        private final ArrayDeque<Integer> whole = new ArrayDeque<>();
        private final String modelId;
        private final int firstViewMaxTokens;
        private final @Nullable ResultRoom room;
        private final CompressionSettings settings;
        private int lastAssistant = -1;
        private long size;
        private long limit;
        private boolean changed;

        View(String modelId, int firstViewMaxTokens, @Nullable ResultRoom room, CompressionSettings settings) {
            this.modelId = modelId;
            this.firstViewMaxTokens = firstViewMaxTokens;
            this.room = room;
            this.settings = settings;
            size = room != null ? room.toolTokens() : 0;
            limit = room != null ? room.limit() : 0;
        }

        /** {@code tokens} is what a result that may be shortened costs, 0 for any other message. */
        void add(ChatMessage msg, int tokens) {
            if (MessageRole.ASSISTANT.value.equals(msg.role())) {
                fit();
                lastAssistant = out.size();
            }
            var sent = tokens > firstViewMaxTokens ? shortened(msg, tokens) : msg;
            if (tokens > 0 && tokens <= firstViewMaxTokens) whole.add(out.size());
            changed |= sent != msg;
            out.add(sent);
            if (room != null) size += room.tokens().applyAsInt(sent);
        }

        void end() {
            if (room == null) shortenRead();
            else fit();
        }

        private void fit() {
            if (room == null || size <= limit || !shortenRead()) return;
            limit = Math.max(limit, size + room.step());
        }

        /** Shortens the whole results the model has read, those before its last message; false when none got shorter. */
        private boolean shortenRead() {
            boolean any = false;
            while (!whole.isEmpty() && whole.getFirst() < lastAssistant) {
                int at = whole.removeFirst();
                var msg = out.get(at);
                var sent = shortened(msg, TokenUsageEstimator.estimateMessage(modelId, msg).tokens());
                if (sent == msg) continue;
                out.set(at, sent);
                if (room != null) size += (long) room.tokens().applyAsInt(sent) - room.tokens().applyAsInt(msg);
                any = true;
            }
            changed |= any;
            return any;
        }

        /** {@code msg}, a compressible result of {@code before} tokens, compressed; itself when that saves nothing. */
        private ChatMessage shortened(ChatMessage msg, int before) {
            if (!(msg.content() instanceof String content)) return msg;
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
                CompressionMetrics.recordInflationGuard(settings.agentId(), settings.channel(), modelId, type.name(),
                        before, after);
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

        /** The compressor for a content type. TEXT/LOG share the statistical compressor, tuned per agent. */
        private static ContentCompressor compressorFor(ContentType type, double targetRatio) {
            return switch (type) {
                case JSON -> JSON;
                case CODE -> CODE;
                case LOG, TEXT -> new TextCompressor(targetRatio);
            };
        }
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

    private static boolean declaredWhole(@Nullable String toolName, String argsJson) {
        var tool = ToolRegistry.lookupTool(toolName);
        return tool != null && (tool.verbatimResult(argsJson) || tool.keepsResultInContext(argsJson));
    }

    /** What {@code msg} costs when it is a tool result that may be compressed, else 0. */
    private static int compressibleTokens(ChatMessage msg, String modelId, int minTokens, @Nullable String callArgs) {
        // Only TOOL-role messages with plain String content are eligible:
        // structured tool outputs are where the redundancy lives, and leaving
        // user/assistant/system turns untouched preserves intent + instructions.
        if (!MessageRole.TOOL.value.equals(msg.role())) return 0;
        // Recompressing ccr_retrieve's output would hand the LLM the same elided
        // view it called the tool to escape — a retrieval loop. Pass it through.
        if (CCR_RETRIEVE_TOOL.equals(msg.toolName())) return 0;
        if (!(msg.content() instanceof String content) || content.isBlank()) return 0;
        // The prepare step's compressed copy seeds the tool loop, so later rounds meet it here. Compressed
        // again it loses its marker, and a handle hashed from compressed text matches no Message row.
        if (OWN_OUTPUT.getIfPresent(content) != null) return 0;
        // A catalog compressed to its first entries is fetched back whole, and then sent twice;
        // a skill's instructions compressed lose the rules the model has not used yet.
        if (callArgs != null && declaredWhole(msg.toolName(), callArgs)) return 0;

        var tokens = TokenUsageEstimator.estimateMessage(modelId, msg).tokens();
        return tokens < minTokens ? 0 : tokens; // below the floor — not worth the work
    }
}
