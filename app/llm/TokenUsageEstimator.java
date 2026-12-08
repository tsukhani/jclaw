package llm;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.gson.Gson;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingRegistry;
import com.knuddels.jtokkit.api.EncodingType;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ToolCall;
import llm.LlmTypes.ToolDef;
import models.MessageRole;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import static utils.GsonHolder.GSON;

/**
 * Provider-facing token measurement backed by JTokkit.
 *
 * <p>Provider {@code usage} blocks remain authoritative whenever they are
 * returned. This class gives JClaw a local tokenizer measurement for two
 * gaps: preflight context-window arithmetic, and fallback usage accounting
 * for providers/routes that omit final usage metadata. It intentionally uses
 * {@link Encoding#countTokensOrdinary(String)} so prompt text that happens to
 * contain tiktoken special-token sentinels is counted as literal user text
 * instead of throwing. An {@code image_url} part is counted from its size in
 * pixels by {@link ImageTokens}.
 */
public final class TokenUsageEstimator {

    private static final Gson gson = GSON;
    private static final EncodingRegistry REGISTRY = Encodings.newLazyEncodingRegistry();

    /**
     * Memoized token counts keyed by {@code (encoding, text)}. A chat request
     * re-includes the full conversation history every turn, so without this the
     * same immutable historical message is re-tokenized on every subsequent turn
     * — O(N²) BPE work over a conversation, and the #1 CPU hotspot under load
     * profiling. {@link Encoding#countTokensOrdinary(String)} is a pure function
     * of {@code (encoding, text)}, so caching is behavior-preserving. Bounded by
     * total cached characters with W-TinyLFU eviction, so the memo can never
     * itself leak; {@code recordStats} backs {@link #tokenCacheHitCount()}.
     */
    private static final Cache<TokenKey, Integer> COUNT_CACHE = Caffeine.newBuilder()
            .maximumWeight(16_000_000)
            .weigher((TokenKey k, Integer _) -> k.text().length())
            .recordStats()
            .build();

    /** Memo key. {@code encoding} instances are lazy-registry singletons, so
     *  identity equality is the correct — and cheapest — match. */
    private record TokenKey(Encoding encoding, String text) {}

    private static final int TOKENS_PER_MESSAGE = 3;
    private static final int TOKENS_PER_NAME = 1;
    private static final int ASSISTANT_REPLY_PRIMER = 3;

    /**
     * @param imageTokens the part of {@code tokens} its images cost ({@link ImageTokens}), which no tokenizer counts
     */
    public record TokenCount(int tokens, String encodingName, boolean modelMatched, int imageTokens) {
        /** A count of text alone. */
        public TokenCount(int tokens, String encodingName, boolean modelMatched) {
            this(tokens, encodingName, modelMatched, 0);
        }

        public static TokenCount zero(String encodingName, boolean modelMatched) {
            return new TokenCount(0, encodingName, modelMatched);
        }

        /** This count less what its images cost. */
        public TokenCount withoutImages() {
            return imageTokens == 0 ? this : new TokenCount(tokens - imageTokens, encodingName, modelMatched);
        }
    }

    /**
     * @param fixedTokens the reply primer, the leading system messages and the tools: the part of the request no
     *                    summary shrinks, measured as {@code CompactionGate} measures it
     * @param imageTokens the part of {@code promptTokens} the request's images cost ({@link ImageTokens}), which no
     *                    tokenizer counts
     */
    public record ChatRequestTokens(int messageTokens, int toolTokens, int promptTokens,
                                    String encodingName, boolean modelMatched, int fixedTokens, int imageTokens) {
        /** An estimate of a request with no images. */
        public ChatRequestTokens(int messageTokens, int toolTokens, int promptTokens, String encodingName,
                                 boolean modelMatched, int fixedTokens) {
            this(messageTokens, toolTokens, promptTokens, encodingName, modelMatched, fixedTokens, 0);
        }

        /** An estimate given no messages to split counts only its tools as fixed. */
        public ChatRequestTokens(int messageTokens, int toolTokens, int promptTokens, String encodingName,
                                 boolean modelMatched) {
            this(messageTokens, toolTokens, promptTokens, encodingName, modelMatched, toolTokens);
        }

        /** This estimate less what its images cost. */
        public ChatRequestTokens withoutImages() {
            return imageTokens == 0 ? this : new ChatRequestTokens(messageTokens - imageTokens, toolTokens,
                    promptTokens - imageTokens, encodingName, modelMatched, fixedTokens);
        }
    }

    /** One message's tokens, and the part of them its images cost. */
    private record Counted(int tokens, int imageTokens) {
        static final Counted NONE = new Counted(0, 0);
    }

    private record ResolvedEncoding(Encoding encoding, String name, boolean modelMatched) {}

    private TokenUsageEstimator() {}

    /**
     * Estimate the prompt tokens a chat-completions request will consume:
     * messages plus separately shipped tool schemas plus the assistant reply
     * primer. This mirrors OpenAI's chat-token counting formula closely enough
     * for provider-facing headroom math, while keeping provider usage as the
     * persisted source of truth when available.
     */
    public static ChatRequestTokens estimateChatRequest(@Nullable String model,
                                                         List<ChatMessage> messages,
                                                         @Nullable List<ToolDef> tools) {
        var resolved = resolveEncoding(model);
        int messageTokens = ASSISTANT_REPLY_PRIMER;
        int leadingSystemTokens = 0;
        int imageTokens = 0;
        boolean leading = true;
        if (messages != null) {
            for (var message : messages) {
                var counted = estimateMessage(resolved.encoding(), message);
                messageTokens += counted.tokens();
                imageTokens += counted.imageTokens();
                leading = leading && MessageRole.SYSTEM.value.equals(message.role());
                if (leading) leadingSystemTokens += counted.tokens();
            }
        }
        int toolTokens = estimateTools(resolved.encoding(), tools);
        return new ChatRequestTokens(
                messageTokens,
                toolTokens,
                messageTokens + toolTokens,
                resolved.name(),
                resolved.modelMatched(),
                ASSISTANT_REPLY_PRIMER + leadingSystemTokens + toolTokens,
                imageTokens);
    }

    /** Estimate one chat message without the assistant reply primer. */
    public static TokenCount estimateMessage(@Nullable String model, ChatMessage message) {
        var resolved = resolveEncoding(model);
        var counted = estimateMessage(resolved.encoding(), message);
        return new TokenCount(counted.tokens(), resolved.name(), resolved.modelMatched(), counted.imageTokens());
    }

    /**
     * Estimate output-side tokens for a streamed assistant round. Reasoning
     * text is included in completion tokens because OpenAI-compatible provider
     * usage generally treats reasoning tokens as a subset of completion tokens.
     */
    public static TokenCount estimateCompletion(String model, String content,
                                                 List<ToolCall> toolCalls,
                                                 String reasoningText) {
        var resolved = resolveEncoding(model);
        int tokens = count(resolved.encoding(), content) + count(resolved.encoding(), reasoningText);
        if (toolCalls != null && !toolCalls.isEmpty()) {
            tokens += count(resolved.encoding(), gson.toJson(toolCalls));
        }
        return new TokenCount(tokens, resolved.name(), resolved.modelMatched());
    }

    /**
     * Token cost of a bare string, with no chat-message framing added.
     *
     * <p>{@code model} may be null, resolving to the {@code cl100k_base} fallback — which
     * is what memory recall reports its block cost with, having no model in scope.
     */
    public static TokenCount estimateText(@Nullable String model, String text) {
        var resolved = resolveEncoding(model);
        return new TokenCount(count(resolved.encoding(), text),
                resolved.name(), resolved.modelMatched());
    }

    /** Estimate streamed reasoning text by itself for UI/reporting fallback fields. */
    public static TokenCount estimateReasoning(@Nullable String model, String reasoningText) {
        return estimateText(model, reasoningText);
    }

    private static Counted estimateMessage(Encoding encoding, ChatMessage message) {
        if (message == null) return Counted.NONE;
        int tokens = TOKENS_PER_MESSAGE;
        tokens += count(encoding, message.role());
        var content = countContent(encoding, message.content());
        tokens += content.tokens();
        tokens += countToolCalls(encoding, message.toolCalls());
        if (message.toolCallId() != null) tokens += count(encoding, message.toolCallId());
        if (message.toolName() != null) {
            tokens += TOKENS_PER_NAME;
            tokens += count(encoding, message.toolName());
        }
        return new Counted(tokens, content.imageTokens());
    }

    private static int estimateTools(Encoding encoding, @Nullable List<ToolDef> tools) {
        if (tools == null || tools.isEmpty()) return 0;
        return count(encoding, gson.toJson(tools));
    }

    private static Counted countContent(Encoding encoding, @Nullable Object content) {
        if (content instanceof String s) return new Counted(count(encoding, s), 0);
        if (!(content instanceof List<?> parts)) return Counted.NONE;
        int tokens = 0;
        int imageTokens = 0;
        for (var part : parts) {
            if (!(part instanceof Map<?, ?> m)) continue;
            if (m.get("text") instanceof String t) {
                tokens += count(encoding, t);
            } else if ("image_url".equals(m.get("type"))) {
                imageTokens += ImageTokens.ofImageUrl(m.get("image_url"));
            }
        }
        return new Counted(tokens + imageTokens, imageTokens);
    }

    private static int countToolCalls(Encoding encoding, @Nullable List<ToolCall> toolCalls) {
        if (toolCalls == null || toolCalls.isEmpty()) return 0;
        return count(encoding, gson.toJson(toolCalls));
    }

    private static int count(Encoding encoding, @Nullable String text) {
        if (text == null || text.isEmpty()) return 0;
        return COUNT_CACHE.get(new TokenKey(encoding, text),
                k -> k.encoding().countTokensOrdinary(k.text()));
    }

    /**
     * Cache-hit count for the token-count memo — diagnostics and tests only.
     * Monotonic across the JVM lifetime.
     */
    public static long tokenCacheHitCount() {
        return COUNT_CACHE.stats().hitCount();
    }

    private static ResolvedEncoding resolveEncoding(@Nullable String model) {
        var modelKey = canonicalModelName(model);
        if (!modelKey.isEmpty()) {
            var direct = REGISTRY.getEncodingForModel(modelKey);
            if (direct.isPresent()) {
                return new ResolvedEncoding(direct.get(), direct.get().getName(), true);
            }
        }

        var encodingName = fallbackEncodingName(modelKey);
        var encoding = REGISTRY.getEncoding(encodingName)
                .orElseGet(() -> REGISTRY.getEncoding(EncodingType.CL100K_BASE));
        return new ResolvedEncoding(encoding, encodingName, false);
    }

    private static String canonicalModelName(@Nullable String model) {
        if (model == null) return "";
        var trimmed = model.strip();
        var slash = trimmed.lastIndexOf('/');
        return slash >= 0 && slash < trimmed.length() - 1
                ? trimmed.substring(slash + 1)
                : trimmed;
    }

    private static String fallbackEncodingName(String model) {
        var lower = model == null ? "" : model.toLowerCase(Locale.ROOT);
        if (lower.startsWith("gpt-4o")
                || lower.startsWith("gpt-4.1")
                || lower.startsWith("gpt-5")
                || lower.startsWith("o1")
                || lower.startsWith("o3")
                || lower.startsWith("o4")) {
            return "o200k_base";
        }
        return "cl100k_base";
    }
}
