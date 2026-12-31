package agents;

import llm.LlmProvider;
import llm.LlmTypes;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ToolDef;
import llm.ReportedWindows;
import llm.TokenUsageEstimator;
import models.Agent;
import models.Conversation;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import services.CompactionProgress;
import services.ConfigService;
import services.EventLogger;
import tools.ConversationSearchTool;
import utils.LlmErrorTemplates;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Token-estimation and context-window arithmetic for the agent loop. The
 * cluster here is provider-facing token measurement plus the JCLAW-291
 * reservation policy that keeps the assistant reply from collapsing into
 * {@code finish_reason=length}.
 *
 * <h2>Token measurement</h2>
 * Runtime context-window arithmetic ({@link #effectiveMaxTokens},
 * {@link #trimToContextWindow}, {@link CompactionGate}, and
 * {@link TruncationDiagnostics}) routes through
 * {@link llm.TokenUsageEstimator} so prompt headroom is measured with
 * the same tokenizer family as the provider request.
 *
 * <h2>Reply-budget reservation (JCLAW-291)</h2>
 * {@link #trimToContextWindow} drops oldest non-system history until
 * the prompt fits in {@code contextWindow - RESERVED_OUTPUT_TOKENS}.
 * Without this, headroom in {@link #effectiveMaxTokens} collapses to
 * {@link #MIN_OUTPUT_TOKENS} for prompts that nearly fill the window
 * and the reply silently truncates — repro: chat-page run 1602. The
 * reservation is capped at half the window so tiny-context models
 * don't get trimmed to nothing.
 */
public final class ContextWindowManager {

    /**
     * Absorbs slack between the jtokkit estimate and the provider's
     * real tokenizer, plus the overhead of role tags, JSON punctuation,
     * and streaming framing that promptTokens accounting doesn't cover.
     */
    static final int OUTPUT_SAFETY_MARGIN_TOKENS = 512;

    /**
     * Floor on the clamped max_tokens. If the prompt nearly fills the
     * window, we'd rather the provider truncate a too-long prompt than
     * ship a max_tokens so small the reply is useless.
     */
    static final int MIN_OUTPUT_TOKENS = 256;

    /**
     * JCLAW-291: minimum output budget the runner reserves for the
     * assistant reply. {@link #trimToContextWindow} drops oldest history
     * until the prompt fits in {@code contextWindow - RESERVED_OUTPUT_TOKENS},
     * so {@link #effectiveMaxTokens} headroom stays at least
     * {@code RESERVED_OUTPUT_TOKENS - OUTPUT_SAFETY_MARGIN_TOKENS} (~3584)
     * tokens after trimming.
     */
    static final int RESERVED_OUTPUT_TOKENS = 4096;

    /**
     * Global fallback safety-multiplier config key. Empirical Kimi-on-
     * Ollama-Cloud measurement showed cl100k_base under-counting plain-English
     * prompts by up to 25%, which let JClaw ship over-window payloads the
     * provider rejected with HTTP 400. Bumping the estimate before comparing
     * to trim/compact thresholds keeps JClaw on the safe side of that gap.
     * Override via {@code ConfigService.set("jtokkit.safetyMultiplier.unmatched", "1.5")}.
     *
     * <p>Per-provider and per-model overrides win over this global value;
     * see {@link #resolveSafetyMultiplier(String, String)}. The
     * {@code TokenizerCalibrationJob} writes per-(provider, model) entries
     * automatically from observed provider-vs-jtokkit deltas, so this global
     * acts as the cold-start default rather than the day-to-day setting.
     */
    public static final String SAFETY_MULTIPLIER_KEY = "jtokkit.safetyMultiplier.unmatched";
    public static final String SAFETY_MULTIPLIER_PREFIX = "jtokkit.safetyMultiplier.";
    public static final double DEFAULT_SAFETY_MULTIPLIER = 1.4;
    /**
     * Clamp range so a misbehaving calibration can't starve the conversation entirely.
     */
    public static final double MIN_SAFETY_MULTIPLIER = 1.0;
    public static final double MAX_SAFETY_MULTIPLIER = 2.5;

    private ContextWindowManager() {
    }

    /**
     * Return the prompt-token estimate adjusted for known tokenizer-mismatch
     * bias. When jtokkit's encoding matches the model family
     * ({@link TokenUsageEstimator.ChatRequestTokens#modelMatched()} = true,
     * OpenAI-family models on the o200k_base / cl100k_base shipping encodings),
     * returns the raw estimate. When it does not (cl100k_base fallback for
     * other model families), multiplies by the resolved per-provider /
     * per-model safety multiplier — see {@link #resolveSafetyMultiplier}.
     * The request's images are left out of the multiplication: their cost
     * comes from their size, not from a tokenizer.
     */
    public static int adjustedPromptTokens(@Nullable String providerName, @Nullable String modelId,
                                           TokenUsageEstimator.ChatRequestTokens estimate) {
        if (estimate.modelMatched()) return estimate.promptTokens();
        int images = estimate.imageTokens();
        return (int) Math.ceil((estimate.promptTokens() - images) * resolveSafetyMultiplier(providerName, modelId))
                + images;
    }

    /**
     * Backwards-compatible overload for callers that don't have provider /
     * model identity handy. Resolves the global multiplier only, missing the
     * per-(provider, model) and per-provider tiers. Prefer the 3-arg form for
     * the hot path; this overload exists for diagnostic-only call sites.
     */
    public static int adjustedPromptTokens(TokenUsageEstimator.ChatRequestTokens estimate) {
        return adjustedPromptTokens(null, null, estimate);
    }

    /**
     * Apply the same per-call safety multiplier to a per-message estimate so
     * the trim loop's accumulator stays consistent with the budget check
     * produced by {@link #adjustedPromptTokens}.
     */
    public static int adjustedMessageTokens(int rawTokens, boolean modelMatched,
                                            @Nullable String providerName, @Nullable String modelId) {
        if (modelMatched) return rawTokens;
        return (int) Math.ceil(rawTokens * resolveSafetyMultiplier(providerName, modelId));
    }

    /**
     * Whether a model of {@code modelInfo} is sent a request's images as pictures. One without vision, or one missing
     * from its provider's list, gets their captions in their place once compaction and the trim have run
     * ({@link VisionAudioAssembler#applyCaptionsForCapability}), so a list measured before then counts no picture,
     * and no caption either.
     */
    static boolean picturesSent(LlmTypes.@Nullable ModelInfo modelInfo) {
        return modelInfo != null && modelInfo.supportsVision();
    }

    /**
     * {@code estimate} of a request as a model of {@code modelInfo} is sent it: without its images unless
     * {@link #picturesSent}.
     */
    public static TokenUsageEstimator.ChatRequestTokens asSent(TokenUsageEstimator.ChatRequestTokens estimate,
                                                               LlmTypes.@Nullable ModelInfo modelInfo) {
        return picturesSent(modelInfo) ? estimate : estimate.withoutImages();
    }

    /**
     * {@code message} counted as {@link #asSent} counts a request, and scaled as {@link #adjustedPromptTokens} scales
     * one.
     */
    static int messageTokens(ChatMessage message, boolean pictures, @Nullable String providerName,
                             @Nullable String modelId) {
        var count = TokenUsageEstimator.estimateMessage(modelId, message);
        if (!pictures) count = count.withoutImages();
        return adjustedMessageTokens(count.tokens() - count.imageTokens(), count.modelMatched(), providerName, modelId)
                + count.imageTokens();
    }

    /**
     * Three-tier safety-multiplier lookup. First match wins, all reads go
     * through ConfigService's Caffeine cache so the hot path stays O(1) after
     * warmup. Each value parsed defensively and clamped to
     * [{@link #MIN_SAFETY_MULTIPLIER}, {@link #MAX_SAFETY_MULTIPLIER}].
     *
     * <ol>
     *   <li>{@code jtokkit.safetyMultiplier.<provider>.<modelId>} — written by
     *       {@code TokenizerCalibrationJob} from observed provider-vs-jtokkit
     *       deltas; updated only when the change crosses a small threshold so
     *       Config writes are infrequent.</li>
     *   <li>{@code jtokkit.safetyMultiplier.<provider>} — operator-supplied
     *       per-provider override for fleets where every model in a provider
     *       shares the same tokenizer family (e.g. all of Anthropic on the
     *       Claude tokenizer).</li>
     *   <li>{@code jtokkit.safetyMultiplier.unmatched} — global default; falls
     *       back to {@value #DEFAULT_SAFETY_MULTIPLIER} when unset.</li>
     * </ol>
     */
    public static double resolveSafetyMultiplier(@Nullable String providerName,
                                                 @Nullable String modelId) {
        String[] tiers;
        if (providerName == null) {
            tiers = new String[] {SAFETY_MULTIPLIER_KEY};
        } else if (modelId == null) {
            tiers = new String[] {SAFETY_MULTIPLIER_PREFIX + providerName, SAFETY_MULTIPLIER_KEY};
        } else {
            tiers = new String[] {SAFETY_MULTIPLIER_PREFIX + providerName + "." + modelId,
                    SAFETY_MULTIPLIER_PREFIX + providerName, SAFETY_MULTIPLIER_KEY};
        }
        // A rejected tier falls through like an unset one, but is reported once the value that
        // took its place is known, so the message can name it.
        String rejectedKey = null;
        String rejectedRaw = null;
        for (var key : tiers) {
            var raw = ConfigService.get(key);
            if (raw == null || raw.isBlank()) continue;
            var parsed = parseMultiplier(raw);
            if (parsed != null) {
                reportRejectedMultiplier(rejectedKey, rejectedRaw, parsed, key);
                return parsed;
            }
            if (rejectedKey == null) {
                rejectedKey = key;
                rejectedRaw = raw;
            }
        }
        reportRejectedMultiplier(rejectedKey, rejectedRaw, DEFAULT_SAFETY_MULTIPLIER, null);
        return DEFAULT_SAFETY_MULTIPLIER;
    }

    /** Null for a value that is not a finite number: {@code Math.clamp} passes NaN through. */
    private static @Nullable Double parseMultiplier(String raw) {
        try {
            var value = Double.parseDouble(raw);
            return Double.isFinite(value)
                    ? Math.clamp(value, MIN_SAFETY_MULTIPLIER, MAX_SAFETY_MULTIPLIER)
                    : null;
        } catch (NumberFormatException _) {
            return null;
        }
    }

    /** Why {@code value} may not be stored as the multiplier {@code key}, or null: the reader would clamp or skip it. */
    public static @Nullable String multiplierRejection(String key, @Nullable String value) {
        if (value == null || value.isBlank()) return null;
        try {
            var multiplier = Double.parseDouble(value);
            if (multiplier >= MIN_SAFETY_MULTIPLIER && multiplier <= MAX_SAFETY_MULTIPLIER) return null;
        } catch (NumberFormatException _) {
            // Refused below, as a number outside the range is.
        }
        return key + " must be a number from " + MIN_SAFETY_MULTIPLIER + " to " + MAX_SAFETY_MULTIPLIER
                + ", or empty for the default.";
    }

    private static void reportRejectedMultiplier(@Nullable String key, @Nullable String raw,
                                                 double inUse, @Nullable String inUseKey) {
        if (key == null || raw == null) return;
        ConfigService.reportParseFailure(key, raw, "a finite number", String.valueOf(inUse), inUseKey);
    }

    /**
     * Derive the effective {@code max_tokens} for a specific LLM call,
     * clamped so that {@code promptTokens + returnedValue + safetyMargin}
     * fits inside the model's context window.
     *
     * <p>Two bounds at play:
     * <ul>
     *   <li><b>Upper</b>: the operator-configured
     *   {@code ModelInfo.maxTokens} (policy cap on reply size).</li>
     *   <li><b>Context-fit</b>: {@code contextWindow - promptTokens
     *   - OUTPUT_SAFETY_MARGIN_TOKENS} (so providers don't reject with
     *   HTTP 400 "requested N tokens but context is M"). Returned value
     *   is {@code min(upper, contextFit)} and never below
     *   {@link #MIN_OUTPUT_TOKENS}.</li>
     * </ul>
     *
     * <p>Returns {@code null} when the model has no configured cap, in
     * which case we omit {@code max_tokens} from the request and let
     * the provider apply its own default.
     *
     * <p>A window the provider reported ({@link ReportedWindows}) bounds the cap only while it leaves the request at
     * least {@link #MIN_OUTPUT_TOKENS}. Past that, the trim could not fit the request, as when the newest message is
     * larger than the window or a tool round in the turn outgrew it, and whatever the cap says the provider refuses it
     * or has little room left to answer, so it is sized within the window Settings lists, as it was before the provider
     * reported its own (JF-1275).
     */
    static @Nullable Integer effectiveMaxTokens(Agent agent, Conversation conv,
                                                LlmProvider provider,
                                                List<ChatMessage> messages,
                                                @Nullable List<ToolDef> tools) {
        var modelInfo = ModelResolver.resolveModelInfo(agent, conv, provider).orElse(null);
        if (modelInfo == null || modelInfo.maxTokens() <= 0) return null;
        if (modelInfo.contextWindow() <= 0) return modelInfo.maxTokens();

        int promptTokens = promptTokensForCap(agent, conv, provider, messages, tools);
        if (headroom(modelInfo, promptTokens) < MIN_OUTPUT_TOKENS) {
            var listed = ModelResolver.listedModelInfo(agent, conv, provider).orElse(null);
            if (listed != null && listed.contextWindow() != modelInfo.contextWindow()) {
                return capWithin(listed, promptTokens);
            }
        }
        return capWithin(modelInfo, promptTokens);
    }

    /**
     * The request in the provider's tokens: a window is in those, and a request sized from a refusal's count can hold
     * more of the estimate's than the window does (JF-1275), so that count converts the estimate.
     */
    private static int promptTokensForCap(Agent agent, Conversation conv, LlmProvider provider,
                                          List<ChatMessage> messages, @Nullable List<ToolDef> tools) {
        return providerTokens(providerNameFor(provider), modelIdFor(agent, conv, provider),
                estimateProviderPromptTokens(agent, conv, provider, messages, tools));
    }

    private static int headroom(LlmTypes.ModelInfo modelInfo, int promptTokens) {
        return modelInfo.contextWindow() - promptTokens - OUTPUT_SAFETY_MARGIN_TOKENS;
    }

    /** The model's reply cap, lowered to the {@link #headroom} its window leaves, never below the floor. */
    private static int capWithin(LlmTypes.ModelInfo modelInfo, int promptTokens) {
        if (modelInfo.contextWindow() <= 0) return modelInfo.maxTokens();
        // NB: not Math.clamp — when configured < MIN_OUTPUT_TOKENS (small / mis-configured model) we still want MIN_OUTPUT_TOKENS, which clamp would reject as min>max.
        @SuppressWarnings("java:S6885")
        var result = Math.max(MIN_OUTPUT_TOKENS, Math.min(modelInfo.maxTokens(), headroom(modelInfo, promptTokens)));
        return result;
    }

    /**
     * Drop the oldest non-system messages until the prompt's estimated
     * token count fits inside {@code contextWindow - RESERVED_OUTPUT_TOKENS}
     * (JCLAW-291). Always preserves the system message (index 0) and the
     * latest message (last index), with its call and the call's other results
     * when it is a tool result, since those are required for any
     * meaningful continuation; a dropped call takes its results with it, even
     * past the target (JF-41). Once any are dropped, the system message ends
     * on {@link #trimNotice} and a bound {@link CompactionProgress#SINK} gets
     * the count. Returns the input list unchanged when the
     * model has no context window, neither listed nor reported
     * ({@link ReportedWindows}), or when the prompt already fits.
     */
    static List<ChatMessage> trimToContextWindow(List<ChatMessage> messages, Agent agent, Conversation conv, LlmProvider provider) {
        return trimToContextWindow(messages, agent, conv, provider, null);
    }

    static List<ChatMessage> trimToContextWindow(List<ChatMessage> messages, Agent agent, Conversation conv,
                                                 LlmProvider provider, @Nullable List<ToolDef> tools) {
        return trim(messages, agent, conv, provider, tools, 0).messages();
    }

    /**
     * Bearer-aware overload: drop-oldest shifts every surviving position down, so the media
     * bearers that address the list have to move with it or they rewrite the wrong slot
     * (JCLAW-1232).
     *
     * @param reservedTokens tokens sent after the trim, which the target leaves room for: the
     *                       turn's recalled memories and withheld skills ({@link #reservedTokens})
     */
    static MessageHydrator.Hydration trimToContextWindow(MessageHydrator.Hydration hydration, Agent agent,
                                                         Conversation conv, LlmProvider provider,
                                                         @Nullable List<ToolDef> tools, int reservedTokens) {
        var trimmed = trim(hydration.messages(), agent, conv, provider, tools, reservedTokens);
        return hydration.afterDroppingOldest(trimmed.messages(), trimmed.droppedOldest());
    }

    /**
     * What {@code text} costs the prompt, scaled as the trim scales a message. The turn's recalled
     * memories and withheld skills join the list after compaction and the trim, so both reserve this for them
     * (JF-152, JF-327).
     */
    static int reservedTokens(String text, Agent agent, Conversation conv, LlmProvider provider) {
        if (text.isEmpty()) return 0;
        var modelId = modelIdFor(agent, conv, provider);
        var count = TokenUsageEstimator.estimateText(modelId, text);
        return adjustedMessageTokens(count.tokens(), count.modelMatched(), providerNameFor(provider), modelId);
    }

    /** What {@code messages} cost the prompt of the model {@code conv} resolves to, each scaled as the trim scales one. */
    static int reservedTokens(List<ChatMessage> messages, Agent agent, Conversation conv, LlmProvider provider) {
        var pictures = picturesSent(ModelResolver.resolveModelInfo(agent, conv, provider).orElse(null));
        var providerName = providerNameFor(provider);
        var modelId = modelIdFor(agent, conv, provider);
        return messages.stream().mapToInt(m -> messageTokens(m, pictures, providerName, modelId)).sum();
    }

    /** The trimmed list plus how many oldest messages went, which is what a position re-base needs. */
    private record Trimmed(List<ChatMessage> messages, int droppedOldest) {
    }

    private static Trimmed trim(List<ChatMessage> messages, Agent agent, Conversation conv,
                                LlmProvider provider, @Nullable List<ToolDef> tools, int reservedTokens) {
        var modelInfo = ModelResolver.resolveModelInfo(agent, conv, provider).orElse(null);
        var modelId = modelIdFor(agent, conv, provider);
        var providerName = providerNameFor(provider);
        int contextWindow = modelInfo != null ? modelInfo.contextWindow() : unlistedWindow(providerName, modelId);
        if (contextWindow <= 0) return new Trimmed(messages, 0);

        var rawEstimate = estimateProviderPromptTokens(agent, conv, provider, messages, tools);
        int estimatedTokens = adjustedPromptTokens(providerName, modelId, rawEstimate);
        boolean modelMatched = rawEstimate.modelMatched();
        // JCLAW-291: trim target reserves RESERVED_OUTPUT_TOKENS so the reply has
        // a real budget — without this, headroom in effectiveMaxTokens collapses
        // and the model truncates with finish_reason=length on plain replies.
        // Reservation is capped at half the window so tiny-context models don't
        // get trimmed to nothing.
        int reservation = reservationFor(contextWindow);
        // A provider that counted more tokens than the estimate in a request it refused holds fewer of the estimate's;
        // one that counted fewer is held to its window unconverted, as a catalog window is, which the safety
        // multiplier leaves room under (JF-1275).
        int trimTarget = (int) ((contextWindow - reservation)
                * Math.min(1.0, estimatePerToken(providerName, modelId, rawEstimate))) - reservedTokens;

        if (estimatedTokens <= trimTarget) return new Trimmed(messages, 0);

        // Stage 1 (ported from OpenClaw's preemptive-compaction route
        // "truncate_tool_results_only"): when a single oversized tool result is
        // doing most of the bloat, head/tail-truncate just that message
        // instead of dropping entire history turns. Cheaper and preserves
        // conversational structure — drop-oldest is the fallback below.
        var truncationResult = truncateOversizedToolResults(messages, providerName, modelId, modelMatched,
                trimTarget, estimatedTokens,
                ConfigService.getInt(TOOL_TRUNCATE_PRESERVE_RECENT_KEY, DEFAULT_TOOL_TRUNCATE_PRESERVE_RECENT));
        if (truncationResult != null) {
            truncationResult.report(agent);
            if (truncationResult.adjustedEstimate() <= trimTarget) {
                // Truncating tool results alone got us under the budget.
                return new Trimmed(truncationResult.messages(), 0);
            }
            // Truncation reduced the deficit but didn't close it — proceed to
            // drop-oldest with the already-truncated list as the new baseline.
            messages = truncationResult.messages();
            estimatedTokens = truncationResult.adjustedEstimate();
        }

        // Stage 2: find how many oldest non-system messages to drop. Scan
        // forward from index 1 (first after system prompt) and accumulate
        // tokens to remove until we fit. Per-message tokens scaled by the
        // same safety multiplier so the running accumulator stays consistent
        // with the budget check above. Results left at the head go with the call
        // dropped before them: by their documented contracts providers refuse a
        // result whose call the request does not hold (JF-41).
        int total = estimatedTokens;
        int dropCount = 0;
        int notice = noticeTokens(messages, tools, providerName, modelId);
        boolean pictures = picturesSent(modelInfo);
        int finalGroup = finalGroupStart(messages);
        for (int i = 1; i < finalGroup && (total + notice > trimTarget
                || dropCount > 0 && MessageRole.TOOL.value.equals(messages.get(i).role())); i++) {
            total -= messageTokens(messages.get(i), pictures, providerName, modelId);
            dropCount++;
        }
        if (dropCount > 0) {
            EventLogger.warn("llm", agent.name, null,
                    "Left the %d oldest %s out of the request to fit the model's context window of %d tokens: it came to about %d tokens, over the %d it may use after %d kept for the reply and %d for recalled memories and skills, and to about %d without them. They are still stored."
                            .formatted(dropCount, messagesWord(dropCount), contextWindow, estimatedTokens, trimTarget,
                                    reservation, reservedTokens, total + notice));
            var trimmed = new ArrayList<ChatMessage>(messages.size() - dropCount);
            trimmed.add(withTrimNotice(messages.getFirst(), dropCount, tools));
            trimmed.addAll(messages.subList(1 + dropCount, messages.size()));
            CompactionProgress.trimmed(leftOutAfter(messages.getFirst(), dropCount));
            return new Trimmed(trimmed, dropCount);
        }
        return new Trimmed(messages, 0);
    }

    // ─── What the agent is told when the trim drops messages ────────────────

    private static final String NOTICE_SEPARATOR = "\n\n";
    private static final Pattern TRIM_NOTICE = Pattern.compile(
            "\\[(\\d{1,9}) earlier messages? of this conversation (?:is|are) left out of this request[^\\]]*]");

    /**
     * What the system message tells the agent of the {@code dropped} earlier messages a trim left out of the request,
     * naming {@code conversation_search} only when the request offers it.
     */
    static String trimNotice(int dropped, boolean searchable) {
        boolean one = dropped == 1;
        var them = one ? "it" : "them";
        return "[%d earlier message%s of this conversation %s left out of this request to fit the model's context window. %s still stored%s.]"
                .formatted(dropped, one ? "" : "s", one ? "is" : "are", one ? "It is" : "They are",
                        searchable ? ", and " + ConversationSearchTool.TOOL_NAME + " with includeCurrent set to true can find " + them : "");
    }

    /**
     * {@code system} followed by the notice of {@code dropped} more messages left out, or, when it ends on such a
     * notice already, by one counting both, as a resend trims a request the prologue trimmed; unchanged when it is not
     * a system message of text. Index-preserving, so the media bearers stay where they are.
     */
    static ChatMessage withTrimNotice(ChatMessage system, int dropped, @Nullable List<ToolDef> tools) {
        if (!MessageRole.SYSTEM.value.equals(system.role()) || !(system.content() instanceof String text)) return system;
        var prior = priorNotice(text);
        var base = prior != null ? text.substring(0, text.lastIndexOf(NOTICE_SEPARATOR)) : text;
        int total = dropped + (prior != null ? Integer.parseInt(prior.group(1)) : 0);
        return new ChatMessage(system.role(), base + NOTICE_SEPARATOR + trimNotice(total, offersSearch(tools)),
                system.toolCalls(), system.toolCallId(), system.toolName());
    }

    /** How many messages {@code system} says are left out once {@code dropped} more are, as {@link #withTrimNotice} counts them. */
    private static int leftOutAfter(ChatMessage system, int dropped) {
        var prior = system.content() instanceof String text ? priorNotice(text) : null;
        return dropped + (prior != null ? Integer.parseInt(prior.group(1)) : 0);
    }

    /** The match of the notice {@code text} ends on, or null when it ends on none. */
    private static @Nullable Matcher priorNotice(String text) {
        int at = text.lastIndexOf(NOTICE_SEPARATOR);
        if (at < 0) return null;
        var prior = TRIM_NOTICE.matcher(text.substring(at + NOTICE_SEPARATOR.length()));
        return prior.matches() ? prior : null;
    }

    private static boolean offersSearch(@Nullable List<ToolDef> tools) {
        return tools != null && tools.stream().map(ToolDef::function)
                .anyMatch(fn -> fn != null && ConversationSearchTool.TOOL_NAME.equals(fn.name()));
    }

    /** What the notice adds once anything of {@code messages} is dropped, scaled as the trim scales a message. */
    private static int noticeTokens(List<ChatMessage> messages, @Nullable List<ToolDef> tools,
                                    @Nullable String providerName, @Nullable String modelId) {
        if (messages.isEmpty() || !MessageRole.SYSTEM.value.equals(messages.getFirst().role())
                || !(messages.getFirst().content() instanceof String)) return 0;
        var count = TokenUsageEstimator.estimateText(modelId,
                NOTICE_SEPARATOR + trimNotice(messages.size(), offersSearch(tools)));
        return adjustedMessageTokens(count.tokens(), count.modelMatched(), providerName, modelId);
    }

    private static String messagesWord(int count) {
        return count == 1 ? "message" : "messages";
    }

    private static int reservationFor(int contextWindow) {
        return Math.min(RESERVED_OUTPUT_TOKENS, contextWindow / 2);
    }

    /**
     * The window the provider reported for a model it does not list, which no {@link LlmTypes.ModelInfo} carries; 0,
     * no window, when it reported none (JF-1275).
     */
    private static int unlistedWindow(@Nullable String providerName, @Nullable String modelId) {
        var reported = providerName != null && modelId != null ? ReportedWindows.of(providerName, modelId) : null;
        return reported != null ? reported : 0;
    }

    /**
     * {@code estimate}, as {@link #adjustedPromptTokens} scales it, in the tokens of the provider whose refusal counted a
     * request ({@link ReportedWindows#counted}); the scaled estimate itself when none did.
     */
    static int providerTokens(@Nullable String providerName, @Nullable String modelId,
                              TokenUsageEstimator.ChatRequestTokens estimate) {
        return (int) Math.ceil(adjustedPromptTokens(providerName, modelId, estimate)
                / estimatePerToken(providerName, modelId, estimate));
    }

    /**
     * {@link ReportedWindows#estimatePerToken} for {@code estimate} as {@link #adjustedPromptTokens} scales it: 1 when the
     * provider or the model is unknown.
     */
    private static double estimatePerToken(@Nullable String providerName, @Nullable String modelId,
                                           TokenUsageEstimator.ChatRequestTokens estimate) {
        return providerName != null && modelId != null
                ? ReportedWindows.estimatePerToken(providerName, modelId, appliedMultiplier(providerName, modelId, estimate))
                : 1.0;
    }

    /** The safety multiplier {@link #adjustedPromptTokens} scales {@code estimate}'s text by: 1 when its tokenizer matched. */
    private static double appliedMultiplier(@Nullable String providerName, @Nullable String modelId,
                                            TokenUsageEstimator.ChatRequestTokens estimate) {
        return estimate.modelMatched() ? 1.0 : resolveSafetyMultiplier(providerName, modelId);
    }

    // ─── Recovery from a context-length refusal ─────────────────────────────

    /**
     * Share of the refused request's estimate, capped at the trim target, that the retry aims at.
     * The prologue already trimmed to that estimate and it said the list fit, so aiming at it
     * again would drop nothing. A window the provider reported takes the share too: converting it
     * into the estimate's tokens by one ratio for the whole request is only an approximation.
     */
    static final double OVERFLOW_RETRY_SHARE = 0.75;

    /**
     * What a request adds to the history it is built from just before it is sent: the images the turn's tools
     * returned ({@link ToolImages#forModel}). The overflow trim counts them with the history, each with the message it
     * follows, so dropping a round's results drops its images too.
     */
    public interface Additions {

        /** A request that adds nothing. */
        Additions NONE = new Additions() {
            @Override
            public List<ChatMessage> to(List<ChatMessage> view) {
                return view;
            }

            @Override
            public Additions asText() {
                return this;
            }

            @Override
            public void toText() {
                // Nothing is added, so nothing changes.
            }
        };

        /** {@code view} with the additions in place, as the request would carry them. */
        List<ChatMessage> to(List<ChatMessage> view);

        /** These additions with their pictures as captions; this instance when they hold no picture. */
        Additions asText();

        /** Makes {@link #to} add what {@link #asText} does, for the rest of the turn. */
        void toText();
    }

    /**
     * One turn's answer to a provider refusing a request as longer than its context window: unset
     * until a refusal's trim changes the request, then the prompt-token budget the resend and every
     * later round of the turn are fitted to. Set once, by the resend, so a turn resends a refused
     * request at most once.
     */
    public static final class OverflowBudget {
        private @Nullable Integer tokens;

        /**
         * {@code messages} fitted to the budget with {@code additions}, by {@link #fitToBudget}, once a refusal set
         * one.
         */
        List<ChatMessage> apply(List<ChatMessage> messages, Agent agent, Conversation conv,
                                LlmProvider provider, @Nullable List<ToolDef> tools, Additions additions) {
            var budget = tokens;
            if (budget == null) return messages;
            var fitted = fitToBudget(messages, agent, conv, provider, tools, budget, additions);
            return fitted != null ? fitted : messages;
        }

        /**
         * {@code refused} as it was sent, with {@code additions}, fitted by {@link #fitToBudget} to the budget that list
         * and the window {@code refusal} reports give ({@link #overflowBudget}); that budget becomes the turn's. Null
         * when this turn already spent its retry, or when nothing changed, which sets no budget: the turn can go on
         * without a resend, as when a media downgrade sends the round again, and its later rounds stay unfitted then.
         */
        @Nullable List<ChatMessage> trimForRetry(List<ChatMessage> refused, Agent agent, Conversation conv,
                                                 LlmProvider provider, @Nullable List<ToolDef> tools,
                                                 Additions additions, LlmErrorTemplates.@Nullable Failure refusal) {
            if (tokens != null) return null;
            int budget = learned(refused, agent, conv, provider, tools, additions, refusal);
            var fitted = fitToBudget(refused, agent, conv, provider, tools, budget, additions);
            if (fitted != null) tokens = budget;
            return fitted;
        }

        /**
         * Sets the budget {@link #trimForRetry} would, for a model this call does not resend to: the agent's fallback,
         * whose next request, on the resend to the turn's model or in a later round, is then fitted to it.
         */
        void refused(List<ChatMessage> refused, Agent agent, Conversation conv, LlmProvider provider,
                     @Nullable List<ToolDef> tools, Additions additions, LlmErrorTemplates.Failure refusal) {
            if (tokens == null) tokens = learned(refused, agent, conv, provider, tools, additions, refusal);
        }

        /** The budget {@code refusal} of {@code refused} gives, its count kept beside the window it reported. */
        private static int learned(List<ChatMessage> refused, Agent agent, Conversation conv, LlmProvider provider,
                                   @Nullable List<ToolDef> tools, Additions additions,
                                   LlmErrorTemplates.@Nullable Failure refusal) {
            var raw = estimateProviderPromptTokens(agent, conv, provider, additions.to(refused), tools);
            var providerName = providerNameFor(provider);
            var modelId = modelIdFor(agent, conv, provider);
            int estimate = adjustedPromptTokens(providerName, modelId, raw);
            noteCount(refusal, provider, estimate, appliedMultiplier(providerName, modelId, raw));
            return overflowBudget(estimate, agent, conv, provider, refusal);
        }

        /**
         * Whether {@link #trimForRetry} with these arguments would return a list to resend. Sets no budget and changes
         * neither {@code additions} nor the chat, so a caller can weigh the resend before the turn spends its one.
         */
        boolean wouldTrim(List<ChatMessage> refused, Agent agent, Conversation conv, LlmProvider provider,
                          @Nullable List<ToolDef> tools, Additions additions,
                          LlmErrorTemplates.@Nullable Failure refusal) {
            if (tokens != null) return false;
            int budget = overflowBudget(additions.to(refused), agent, conv, provider, tools, refusal);
            return fit(refused, agent, conv, provider, tools, budget, additions).changes();
        }

        /**
         * Keeps {@code refusal}'s count of a request the estimate scaled by {@code multiplier} puts at {@code estimate}
         * beside the window it reported, so later turns convert that window as {@link #reportedCeiling} converts it here;
         * nothing when {@code provider} did not refuse it or gave no count.
         */
        private static void noteCount(LlmErrorTemplates.@Nullable Failure refusal, LlmProvider provider, int estimate,
                                      double multiplier) {
            if (refusal == null || refusal.model() == null || refusal.promptTokens() == null
                    || !refusal.provider().equals(providerNameFor(provider))) {
                return;
            }
            ReportedWindows.counted(refusal.provider(), refusal.model(), estimate, refusal.promptTokens(), multiplier);
        }
    }

    /**
     * {@code messages} cut to {@code budget} with {@code additions} counted, as {@link #trimToBudget} cuts them. When
     * the request is still over the budget, the additions turn to text for the rest of the turn, and the cut is made
     * for them instead, if the request with them as text is within the budget or, when neither is, the smaller: the
     * budget is a share of an estimate the provider already refused, so the smaller is the likelier to be taken. Null
     * when nothing changed.
     */
    static @Nullable List<ChatMessage> fitToBudget(List<ChatMessage> messages, Agent agent, Conversation conv,
                                                   LlmProvider provider, @Nullable List<ToolDef> tools, int budget,
                                                   Additions additions) {
        var fit = fit(messages, agent, conv, provider, tools, budget, additions);
        if (!fit.asText()) return fit.cut().reported();
        additions.toText();
        var kept = fit.cut().reported();
        return kept != null ? kept : messages;
    }

    /** The cut {@link #fitToBudget} makes and whether it sends the additions as text, neither applied nor reported. */
    private static Fit fit(List<ChatMessage> messages, Agent agent, Conversation conv, LlmProvider provider,
                           @Nullable List<ToolDef> tools, int budget, Additions additions) {
        var cut = cut(messages, agent, conv, provider, tools, budget, additions);
        var text = additions.asText();
        if (cut.tokens() <= budget || text == additions) return new Fit(cut, false);
        var asText = cut(messages, agent, conv, provider, tools, budget, text);
        if (asText.tokens() > budget && asText.tokens() >= cut.tokens()) return new Fit(cut, false);
        return new Fit(asText, true);
    }

    private record Fit(Cut cut, boolean asText) {
        /** Whether the request changes: a message is cut or dropped, or the additions go as text. */
        boolean changes() {
            return asText || cut.kept() != null;
        }
    }

    /** {@code t} when it is a provider's refusal of a request longer than the model's context window, else null. */
    static LlmProvider.@Nullable LlmException contextWindowRefusal(@Nullable Throwable t) {
        if (t instanceof LlmProvider.LlmException e && e.failure() instanceof LlmErrorTemplates.Failure f
                && f.remedy() == LlmErrorTemplates.Remedy.CONTEXT_WINDOW_EXCEEDED) {
            return e;
        }
        return null;
    }

    /**
     * The failure of {@code provider}'s context-window refusal among {@code t} and the failures {@code t} suppressed,
     * where a failover keeps the primary's refusal behind the fallback's failure; else null.
     */
    static LlmErrorTemplates.@Nullable Failure refusalBy(LlmProvider provider, @Nullable Throwable t) {
        if (t == null) return null;
        var name = providerNameFor(provider);
        return Stream.concat(Stream.of(t), Arrays.stream(t.getSuppressed()))
                .map(ContextWindowManager::contextWindowRefusal)
                .filter(Objects::nonNull)
                .map(LlmProvider.LlmException::failure)
                .filter(f -> f != null && f.provider().equals(name))
                .findFirst()
                .orElse(null);
    }

    /**
     * {@link #OVERFLOW_RETRY_SHARE} of the smallest of {@code refused}'s estimate, the model's window's trim target
     * and the trim target of the window {@code refusal} reports ({@link #reportedCeiling}). When {@code refusal} reports
     * one, the model's window is the catalog's: the provider has just learned the reported one from it, raw
     * ({@link ReportedWindows}), and the refusal's own count converts it better.
     */
    static int overflowBudget(List<ChatMessage> refused, Agent agent, Conversation conv, LlmProvider provider,
                              @Nullable List<ToolDef> tools, LlmErrorTemplates.@Nullable Failure refusal) {
        int estimate = adjustedPromptTokens(providerNameFor(provider), modelIdFor(agent, conv, provider),
                estimateProviderPromptTokens(agent, conv, provider, refused, tools));
        return overflowBudget(estimate, agent, conv, provider, refusal);
    }

    private static int overflowBudget(int estimate, Agent agent, Conversation conv, LlmProvider provider,
                                      LlmErrorTemplates.@Nullable Failure refusal) {
        int reported = reportedCeiling(refusal, provider, estimate);
        var modelInfo = (reported == Integer.MAX_VALUE
                ? ModelResolver.resolveModelInfo(agent, conv, provider)
                : ModelResolver.listedModelInfo(agent, conv, provider)).orElse(null);
        int ceiling = modelInfo != null && modelInfo.contextWindow() > 0
                ? modelInfo.contextWindow() - reservationFor(modelInfo.contextWindow())
                : estimate;
        return (int) (Math.min(Math.min(estimate, ceiling), reported) * OVERFLOW_RETRY_SHARE);
    }

    /**
     * The trim target of the window {@code refusal} reports, in the estimator's tokens. That window is in the
     * provider's tokens, so when the provider also counted the refused prompt, {@code estimate} over its count
     * converts it. {@link Integer#MAX_VALUE} when it reports no window, or another provider than {@code provider}
     * refused, as a fallback does: its window is not this one's. The catalog's window it also carries is
     * {@link #overflowBudget}'s own ceiling already.
     */
    private static int reportedCeiling(LlmErrorTemplates.@Nullable Failure refusal, LlmProvider provider,
                                       int estimate) {
        if (refusal == null || !refusal.provider().equals(providerNameFor(provider))) return Integer.MAX_VALUE;
        var window = refusal.reportedWindow();
        if (window == null || window <= 0) return Integer.MAX_VALUE;
        int ceiling = window - reservationFor(window);
        var counted = refusal.promptTokens();
        if (counted == null || counted <= 0) return ceiling;
        return (int) Math.min(Integer.MAX_VALUE, (long) ceiling * estimate / counted);
    }

    /**
     * {@code messages} cut to {@code budget} estimated tokens: oversized tool results truncated
     * first, recent ones included, then the oldest messages after the first dropped, each tool call
     * with its results. The latest user turn — its run of consecutive user messages, the clock block
     * among them — the messages steered into it, and the final message or call-and-results group always stay, and the
     * system message says how many went, as {@link #trimToContextWindow} does. Null when the list
     * already fits or nothing could be removed.
     */
    static @Nullable List<ChatMessage> trimToBudget(List<ChatMessage> messages, Agent agent, Conversation conv,
                                                    LlmProvider provider, @Nullable List<ToolDef> tools,
                                                    int budget) {
        return cut(messages, agent, conv, provider, tools, budget, Additions.NONE).reported();
    }

    /**
     * What {@link #trimToBudget} would leave of {@code messages}, null when it would remove nothing; the estimate of
     * that request with {@code additions}; and the reporting of the cut, run only for the cut that is sent.
     */
    private record Cut(@Nullable List<ChatMessage> kept, int tokens, Runnable report) {
        @Nullable List<ChatMessage> reported() {
            report.run();
            return kept;
        }
    }

    private static Cut cut(List<ChatMessage> messages, Agent agent, Conversation conv, LlmProvider provider,
                           @Nullable List<ToolDef> tools, int budget, Additions additions) {
        var modelId = modelIdFor(agent, conv, provider);
        var providerName = providerNameFor(provider);
        boolean pictures = picturesSent(ModelResolver.resolveModelInfo(agent, conv, provider).orElse(null));
        var rawEstimate = estimateProviderPromptTokens(agent, conv, provider, additions.to(messages), tools);
        int estimate = adjustedPromptTokens(providerName, modelId, rawEstimate);
        if (estimate <= budget) return new Cut(null, estimate, () -> { });
        boolean modelMatched = rawEstimate.modelMatched();

        // The result that overflowed the window is usually the newest, so none is preserved here.
        var truncation = truncateOversizedToolResults(messages, providerName, modelId, modelMatched,
                budget, estimate, 0);
        var working = truncation != null ? truncation.messages() : messages;
        int total = truncation != null ? truncation.adjustedEstimate() : estimate;
        var added = addedTokens(working, additions, pictures, providerName, modelId);

        int n = working.size();
        int finalGroup = finalGroupStart(working);
        int latestUser = latestUserIndex(working);
        int userTurnStart = latestUser;
        while (userTurnStart > 1 && MessageRole.USER.value.equals(working.get(userTurnStart - 1).role())) {
            userTurnStart--;
        }
        var dropped = new boolean[n];
        int dropCount = 0;
        // Counted only when something must go: a list the truncation already fit takes no notice.
        int notice = total > budget ? noticeTokens(working, tools, providerName, modelId) : 0;
        int i = 1;
        while (i < finalGroup && total + notice > budget) {
            int end = groupEnd(working, i);
            if ((i < userTurnStart || i > latestUser) && !SteerJoin.isSteered(working.get(i))) {
                for (int j = i; j < end; j++) {
                    total -= messageTokens(working.get(j), pictures, providerName, modelId) + added[j];
                    dropped[j] = true;
                }
                dropCount += end - i;
            }
            i = end;
        }
        if (truncation == null && dropCount == 0) return new Cut(null, estimate, () -> { });
        var kept = IntStream.range(0, n).filter(j -> !dropped[j]).mapToObj(working::get)
                .collect(Collectors.toCollection(ArrayList::new));
        if (dropCount == 0) return new Cut(kept, total, () -> report(truncation, agent));
        int left = total + notice;
        int leftOut = leftOutAfter(kept.getFirst(), dropCount);
        int count = dropCount;
        kept.set(0, withTrimNotice(kept.getFirst(), dropCount, tools));
        return new Cut(kept, left, () -> {
            report(truncation, agent);
            EventLogger.warn("llm", agent.name, null,
                    "Left %d earlier %s out of the resend of a request the provider refused as longer than its context window: it came to about %d tokens, over the %d the resend aims at, and to about %d without them. They are still stored."
                            .formatted(count, messagesWord(count), estimate, budget, left));
            CompactionProgress.trimmed(leftOut);
        });
    }

    /**
     * What {@code additions} put after each message of {@code view}, by the message's index, scaled as the trim scales a
     * message: a round's images follow its last result, so they go when its results are dropped.
     */
    private static int[] addedTokens(List<ChatMessage> view, Additions additions, boolean pictures,
                                     @Nullable String providerName, @Nullable String modelId) {
        var added = new int[view.size()];
        var woven = additions.to(view);
        if (woven == view) return added;
        int at = -1;
        for (var message : woven) {
            if (at + 1 < view.size() && message == view.get(at + 1)) {
                at++;
            } else if (at >= 0) {
                added[at] += messageTokens(message, pictures, providerName, modelId);
            }
        }
        return added;
    }

    /** Index just past the group starting at {@code start}: an assistant tool-call turn owns the results after it. */
    private static int groupEnd(List<ChatMessage> messages, int start) {
        int end = start + 1;
        if (isToolCallTurn(messages.get(start))) {
            while (end < messages.size() && MessageRole.TOOL.value.equals(messages.get(end).role())) end++;
        }
        return end;
    }

    /**
     * Where the last message's group starts: its tool-call turn when the list ends on tool results, the messages steered
     * into the turn after them aside, since they join just before the next call.
     */
    private static int finalGroupStart(List<ChatMessage> messages) {
        int last = messages.size() - 1;
        while (last > 0 && SteerJoin.isSteered(messages.get(last))) last--;
        int start = last;
        while (start > 0 && MessageRole.TOOL.value.equals(messages.get(start).role())) start--;
        return start == last || isToolCallTurn(messages.get(start)) ? start : start + 1;
    }

    private static int latestUserIndex(List<ChatMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            var message = messages.get(i);
            if (MessageRole.USER.value.equals(message.role()) && !SteerJoin.isSteered(message)) return i;
        }
        return -1;
    }

    private static boolean isToolCallTurn(ChatMessage message) {
        var calls = message.toolCalls();
        return MessageRole.ASSISTANT.value.equals(message.role()) && calls != null && !calls.isEmpty();
    }

    // ─── Tool-result truncation ─────────────────────────────────────────────

    static final String TOOL_TRUNCATE_MIN_CHARS_KEY = "chat.truncateToolResultsMinChars";
    static final String TOOL_TRUNCATE_KEEP_HEAD_CHARS_KEY = "chat.truncateToolResultsKeepHeadChars";
    static final String TOOL_TRUNCATE_KEEP_TAIL_CHARS_KEY = "chat.truncateToolResultsKeepTailChars";
    static final String TOOL_TRUNCATE_PRESERVE_RECENT_KEY = "chat.truncateToolResultsPreserveRecent";

    /**
     * Below this content length, truncating wouldn't save enough to be worth it.
     */
    static final int DEFAULT_TOOL_TRUNCATE_MIN_CHARS = 5000;
    /**
     * Chars kept from the start of an oversized tool result.
     */
    static final int DEFAULT_TOOL_TRUNCATE_KEEP_HEAD_CHARS = 500;
    /**
     * Chars kept from the end of an oversized tool result.
     */
    static final int DEFAULT_TOOL_TRUNCATE_KEEP_TAIL_CHARS = 500;
    /**
     * Don't touch tool results in the last N messages — recent results are most relevant.
     */
    static final int DEFAULT_TOOL_TRUNCATE_PRESERVE_RECENT = 4;

    private record TruncationOutcome(List<ChatMessage> messages, int adjustedEstimate, String summary) {
        void report(Agent agent) {
            EventLogger.warn("llm", agent.name, null, summary);
        }
    }

    private record Candidate(int index, int contentLength) {
    }

    private static void report(@Nullable TruncationOutcome truncation, Agent agent) {
        if (truncation != null) truncation.report(agent);
    }

    /**
     * Head/tail-truncate the largest tool-result messages until the prompt
     * estimate fits in {@code trimTarget}, or no more candidates are
     * available. Returns {@code null} when no truncation was needed or
     * possible; otherwise returns the rebuilt list together with the running
     * adjusted estimate so the caller can decide whether to short-circuit
     * or fall through to drop-oldest.
     *
     * <p>Per-truncation delta accounting: instead of re-tokenizing the full
     * prompt after each truncation, only tokenize the message that changed
     * and subtract {@code (old_msg_tokens - new_msg_tokens) × multiplier}
     * from the running total. Drops the loop from O(n × candidates) full
     * tokenizations to O(n + candidates × avg_message) — meaningful when
     * the prompt is large and there are multiple oversized tool results.
     *
     * <p>Preserves tool results in the last {@code preserveRecent} messages
     * regardless of size — recency wins over size for the model's immediate context.
     */
    private static @Nullable TruncationOutcome truncateOversizedToolResults(
            List<ChatMessage> messages, @Nullable String providerName, @Nullable String modelId,
            boolean modelMatched, int trimTarget, int estimatedTokens, int preserveRecent) {
        int minChars = ConfigService.getInt(TOOL_TRUNCATE_MIN_CHARS_KEY, DEFAULT_TOOL_TRUNCATE_MIN_CHARS);
        int keepHead = ConfigService.getInt(TOOL_TRUNCATE_KEEP_HEAD_CHARS_KEY, DEFAULT_TOOL_TRUNCATE_KEEP_HEAD_CHARS);
        int keepTail = ConfigService.getInt(TOOL_TRUNCATE_KEEP_TAIL_CHARS_KEY, DEFAULT_TOOL_TRUNCATE_KEEP_TAIL_CHARS);

        var candidates = collectCandidates(messages, minChars, preserveRecent);
        if (candidates.isEmpty()) return null;
        // Largest first — biggest savings per truncation, lowest count of
        // messages disturbed.
        candidates.sort((a, b) -> Integer.compare(b.contentLength(), a.contentLength()));

        var working = new ArrayList<>(messages);
        int truncatedCount = 0;
        long charsElided = 0;
        int runningEstimate = estimatedTokens;
        // Stop as soon as the running estimate fits — delta-based accounting
        // means we only tokenize the message that just changed, not the
        // whole prompt, per iteration.
        for (var cand : candidates) {
            var savings = attemptTruncate(working, cand, modelId, modelMatched, providerName,
                    keepHead, keepTail);
            if (savings != null) {
                truncatedCount++;
                charsElided += savings.charsElided();
                runningEstimate -= savings.adjustedDelta();
                if (runningEstimate <= trimTarget) break;
            }
        }

        if (truncatedCount == 0) return null;
        return new TruncationOutcome(working, runningEstimate,
                "Truncated %d oversized tool result(s) (~%d chars elided, head=%d tail=%d, original estimate=%d, post-truncate=%d, target=%d)"
                        .formatted(truncatedCount, charsElided, keepHead, keepTail, estimatedTokens, runningEstimate, trimTarget));
    }

    /**
     * Find tool-result messages eligible for head/tail truncation.
     */
    private static List<Candidate> collectCandidates(List<ChatMessage> messages, int minChars, int preserveRecent) {
        int cutoff = Math.max(0, messages.size() - preserveRecent);
        var candidates = new ArrayList<Candidate>();
        IntStream.range(0, cutoff).forEach(i -> {
            var m = messages.get(i);
            if (MessageRole.TOOL.value.equals(m.role())
                    && m.content() instanceof String s
                    && s.length() >= minChars) {
                candidates.add(new Candidate(i, s.length()));
            }
        });
        return candidates;
    }

    /**
     * Outcome of a per-message truncation attempt.
     */
    private record TruncationSavings(int adjustedDelta, int charsElided) {
    }

    /**
     * Apply head/tail truncation to one candidate message in {@code working}.
     * Returns {@code null} if the truncation wouldn't actually save anything
     * (content already short enough, or tokenizer didn't see savings).
     * Otherwise mutates {@code working} in place and returns the deltas the
     * caller's running totals need.
     */
    private static @Nullable TruncationSavings attemptTruncate(
            List<ChatMessage> working, Candidate cand,
            @Nullable String modelId, boolean modelMatched, @Nullable String providerName,
            int keepHead, int keepTail) {
        var original = working.get(cand.index());
        // collectCandidates only admits String content; asserted rather than suppressed so
        // NullAway still checks the rest of the method (JCLAW-1160).
        var originalText = Objects.requireNonNull((String) original.content(),
                "collectCandidates admitted a candidate whose content is not a String");
        var truncated = truncateToolResultContent(originalText, keepHead, keepTail);
        // Local delta: tokenize only the old and new versions of THIS
        // message. The framing tokens (TOKENS_PER_MESSAGE + role) cancel out
        // across the diff because we're keeping the same message shape and
        // role, so the delta is purely content-driven.
        if (truncated.length() >= originalText.length()) return null;
        int oldMsgTokens = TokenUsageEstimator.estimateMessage(modelId, original).tokens();
        var newMsg = new ChatMessage(original.role(), truncated, original.toolCalls(),
                original.toolCallId(), original.toolName());
        int newMsgTokens = TokenUsageEstimator.estimateMessage(modelId, newMsg).tokens();
        int rawDelta = oldMsgTokens - newMsgTokens;
        if (rawDelta <= 0) return null;
        working.set(cand.index(), newMsg);
        return new TruncationSavings(
                adjustedMessageTokens(rawDelta, modelMatched, providerName, modelId),
                originalText.length() - truncated.length());
    }

    /**
     * Head/tail-truncate a tool-result body. Keeps the first
     * {@code keepHead} chars and the last {@code keepTail} chars, joined by
     * an inline elision marker that tells the model (and operators reading
     * the trace) exactly how much was removed. Returns the original string
     * if it's already short enough that truncation wouldn't save bytes.
     *
     * <p>Required non-null; callers in
     * {@link #truncateOversizedToolResults} already filter via
     * {@code instanceof String} so this never sees a null body.
     */
    public static String truncateToolResultContent(String original, int keepHead, int keepTail) {
        int len = original.length();
        // Don't bother if the elided fragment is shorter than the marker
        // itself — keep the original for readability.
        int markerOverhead = 96; // approximate length of the marker template
        if (len <= keepHead + keepTail + markerOverhead) return original;
        var head = original.substring(0, Math.min(keepHead, len));
        var tail = original.substring(Math.max(0, len - keepTail));
        int elidedChars = len - head.length() - tail.length();
        var truncated = head
                + "\n\n[...JClaw elided " + elidedChars
                + " chars of this tool result to fit the context window. "
                + "The full output is preserved in the conversation history database.]\n\n"
                + tail;
        CompressionPipeline.carryHandle(original, truncated);
        return truncated;
    }

    /** {@code messages} and {@code tools} estimated as the turn's model is sent them ({@link #asSent}). */
    static TokenUsageEstimator.ChatRequestTokens estimateProviderPromptTokens(
            Agent agent, Conversation conv, LlmProvider provider,
            List<ChatMessage> messages, @Nullable List<ToolDef> tools) {
        return asSent(TokenUsageEstimator.estimateChatRequest(modelIdFor(agent, conv, provider), messages, tools),
                ModelResolver.resolveModelInfo(agent, conv, provider).orElse(null));
    }

    private static @Nullable String modelIdFor(Agent agent, Conversation conv,
                                               @Nullable LlmProvider provider) {
        var modelId = ModelResolver.effectiveModelId(agent, conv);
        if (modelId != null) return modelId;
        var models = provider != null && provider.config() != null ? provider.config().models() : null;
        if (models != null && models.size() == 1) return models.getFirst().id();
        return null;
    }

    static @Nullable String providerNameFor(@Nullable LlmProvider provider) {
        return provider != null && provider.config() != null ? provider.config().name() : null;
    }
}
