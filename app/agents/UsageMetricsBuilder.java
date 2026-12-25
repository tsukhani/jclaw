package agents;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import llm.LlmProvider;
import llm.LlmTypes.ModelInfo;
import llm.ProviderRegistry;
import llm.TokenUsageEstimator;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import services.OpenRouterHosts;
import services.OpenRouterHosts.Host;
import services.SessionCompactor;

import java.time.Duration;
import java.util.List;

import static utils.GsonHolder.GSON;

/**
 * Token-counting, reasoning-duration, and pricing-JSON assembly for one
 * agent turn. Extracted from {@link AgentRunner} as part of JCLAW-299;
 * pure functions on {@link LlmProvider.TurnUsage} plus a thin terminal
 * callback emit, no behavior change.
 *
 * <p>The JCLAW-76 invariant is owned here: token counts are turn-level
 * cumulative — every LLM round's per-round usage folds into the same
 * {@code TurnUsage} object during the run, and the usage JSON emitted
 * at terminal time reflects the whole turn (not just round 1). The
 * reasoning-duration measurement spans first-reasoning-chunk through
 * first-content-chunk across the turn (including any tool-execution
 * gap between rounds) so the stat matches the frontend's live
 * {@code _thinkingDurationMs} measurement.
 *
 * <p>Cost-attribution (JCLAW-107 / JCLAW-108) is also recorded here:
 * the usage JSON carries the resolved {@code modelProvider} and
 * {@code modelId} the turn ran on — the conversation-scoped
 * override when present, otherwise the agent's default — and the calls a
 * fallback answered in its place under the fallback's own provider and model,
 * in a {@code failover} part (JF-1251). The aggregator
 * (JCLAW-28 dashboard) reads those without needing live provider
 * lookups, so the values must remain accurate across this extraction.
 */
public final class UsageMetricsBuilder {

    private static final Gson gson = GSON;

    /**
     * The usage record's field holding what the turn's calls' images cost in {@code jtokkitPrompt}
     * ({@link llm.ImageTokens}); absent when they cost nothing.
     */
    public static final String IMAGE_TOKENS_FIELD = "jtokkitImages";

    private UsageMetricsBuilder() {}

    /**
     * Resolve the reasoning-token count to surface in usage metrics.
     * Prefers the summed provider-reported {@code reasoning_tokens}
     * across the part's calls when available; falls back to
     * jtokkit's count, then to ~4 chars per token of the streamed reasoning, when
     * every call reported zero despite reasoning having been detected
     * on at least one. Returning an estimate — clearly non-zero
     * when reasoning ran — is better than showing no count at all,
     * since the UI's reasoning-count badge is gated on this value being
     * truthy.
     */
    static int effectiveReasoningTokens(LlmProvider.TurnUsage.Sums sums) {
        return reasoningTokens(sums.reasoningTokens(), sums.jtokkitReasoningTokens(), sums.reasoningDetected(),
                sums.reasoningChars());
    }

    /** {@link #effectiveReasoningTokens} for the turn's final round alone, which the context meter reads. */
    static int lastReasoningTokens(LlmProvider.TurnUsage turnUsage) {
        return reasoningTokens(turnUsage.lastReasoningTokens(), turnUsage.lastJtokkitReasoningTokens(),
                turnUsage.anyReasoningDetected(), turnUsage.lastReasoningChars());
    }

    private static int reasoningTokens(int reported, int jtokkit, boolean detected, int chars) {
        if (reported > 0) return reported;
        if (jtokkit > 0) return jtokkit;
        if (!detected || chars <= 0) return 0;
        // Round up: a small amount of text still represents at least one
        // reasoning token on the wire, and rounding down would silently
        // swallow short traces.
        return Math.max(1, (chars + 3) / 4);
    }

    /**
     * Build the usage JSON string from the turn-level cumulative token
     * counts. Token fields are summed across every round the recorded model
     * answered (JCLAW-76), and the rounds a fallback answered are written
     * apart as its {@code failover} part (JF-1251), each priced at its own
     * model's rates; {@code reasoningDurationMs} is turn-level — it
     * spans from the first reasoning chunk of the turn to the first
     * content chunk of the turn, including any tool-execution gap
     * between rounds. This matches the frontend's live
     * {@code _thinkingDurationMs} measurement so a turn shows the same
     * "Thought for X seconds" value while streaming and after reload.
     * Returns a compact JSON with just duration fields when no round
     * reported provider usage.
     */
    public static String buildUsageJson(LlmProvider.TurnUsage turnUsage,
                                        @Nullable ModelInfo modelInfo, long streamStartMs, Agent agent,
                                        Conversation conversation) {
        return buildUsageJson(turnUsage, modelInfo, streamStartMs, agent, conversation, 0L);
    }

    /**
     * Six-arg overload that also records the time the LLM spent emitting
     * tokens ({@code STREAM_BODY_END} minus {@code FIRST_TOKEN}, in ms)
     * as {@code streamBodyMs} on the usage payload, when
     * {@code streamBodyMs > 0}. The loadtest analyzer uses this to
     * compute pure generation rate (tokens per second of emit time,
     * excluding TTFT). 0 is treated as "unavailable" by readers and the
     * field is simply omitted.
     */
    public static String buildUsageJson(LlmProvider.TurnUsage turnUsage,
                                        @Nullable ModelInfo modelInfo, long streamStartMs, Agent agent,
                                        Conversation conversation, long streamBodyMs) {
        return composeUsageJson(turnUsage, modelInfo, System.currentTimeMillis() - streamStartMs, agent, conversation,
                streamBodyMs);
    }

    /** The usage JSON for a turn that timed itself as {@code elapsed}: the sync turn, which has no stream to time. */
    public static String buildUsageJson(LlmProvider.TurnUsage turnUsage, @Nullable ModelInfo modelInfo,
                                        Duration elapsed, Agent agent, Conversation conversation) {
        return composeUsageJson(turnUsage, modelInfo, elapsed.toMillis(), agent, conversation, 0L);
    }

    private static String composeUsageJson(LlmProvider.TurnUsage turnUsage, @Nullable ModelInfo modelInfo,
                                           long durationMs, Agent agent, Conversation conversation,
                                           long streamBodyMs) {
        var reasoningMs = turnUsage.reasoningDurationMs(System.nanoTime());
        if (!turnUsage.hasProviderUsage() && !turnUsage.hasJtokkitUsage()) {
            return buildNoProviderUsageJson(durationMs, reasoningMs, streamBodyMs);
        }

        var provider = ModelResolver.effectiveModelProvider(agent, conversation);
        var modelId = ModelResolver.effectiveModelId(agent, conversation);
        var info = modelInfo;
        var recordedProvider = turnUsage.recordedProvider();
        var recordedModel = turnUsage.recordedModel();
        // A routed turn promoted after its first model answered a call keeps that model's name on the record, whose counts
        // are that model's (JF-1251), so its prices and window are too.
        if (recordedProvider != null && recordedModel != null
                && !(recordedProvider.equals(provider) && recordedModel.equals(modelId))) {
            provider = recordedProvider;
            modelId = recordedModel;
            var recordedOn = ProviderRegistry.get(recordedProvider);
            info = recordedOn == null ? null : ModelResolver.modelInfo(agent, recordedOn, recordedModel);
        }
        var usageMap = tokenUsage(turnUsage, info, durationMs, reasoningMs, streamBodyMs);
        int compactAt = compactAt(turnUsage, info, provider, modelId);
        if (compactAt < Integer.MAX_VALUE) usageMap.addProperty("compactAt", compactAt);
        addListedWindow(usageMap, info, provider, modelId);
        addModelIdentity(usageMap, provider, modelId, agent, conversation);
        addServingHost(usageMap, provider, modelId, turnUsage.own());
        addDiscardedCall(usageMap, turnUsage.discarded());
        addFailover(usageMap, turnUsage.failover(), agent);
        return gson.toJson(usageMap);
    }

    /**
     * The usage JSON of a call made outside a turn ({@code /btw}, JF-213), attributed to {@code provider}/{@code modelId},
     * the model that answered it, and priced on {@code modelInfo}: a turn's fields, less the conversation's own.
     */
    public static String buildCallUsageJson(LlmProvider.TurnUsage turnUsage, @Nullable ModelInfo modelInfo,
                                            Duration elapsed, String provider, String modelId) {
        var reasoningMs = turnUsage.reasoningDurationMs(System.nanoTime());
        if (!turnUsage.hasProviderUsage() && !turnUsage.hasJtokkitUsage()) {
            return buildNoProviderUsageJson(elapsed.toMillis(), reasoningMs, 0L);
        }
        var usageMap = tokenUsage(turnUsage, modelInfo, elapsed.toMillis(), reasoningMs, 0L);
        usageMap.addProperty("modelProvider", provider);
        usageMap.addProperty("modelId", modelId);
        addServingHost(usageMap, provider, modelId, turnUsage.own());
        return gson.toJson(usageMap);
    }

    private static JsonObject tokenUsage(LlmProvider.TurnUsage turnUsage, @Nullable ModelInfo modelInfo,
                                         long durationMs, long reasoningMs, long streamBodyMs) {
        var own = turnUsage.own();
        // The final call is the context the turn ran on, whoever answered it, so its source is any round's.
        var providerUsage = turnUsage.hasProviderUsage();
        var usageMap = new JsonObject();
        addCounts(usageMap, own);
        // JCLAW-1201: the context meter reads the final call, not the per-round sums above.
        usageMap.addProperty("lastPrompt", providerUsage ? turnUsage.lastPromptTokens() : turnUsage.lastJtokkitPromptTokens());
        usageMap.addProperty("lastCompletion", providerUsage ? turnUsage.lastCompletionTokens() : turnUsage.lastJtokkitCompletionTokens());
        usageMap.addProperty("lastReasoning", lastReasoningTokens(turnUsage));
        usageMap.addProperty("lastCached", providerUsage ? turnUsage.lastCachedTokens() : 0);
        addLastPromptEstimate(usageMap, turnUsage.lastPromptEstimate());
        // JF-151: only the recorded model's first call can read what its previous turn left in the provider's cache.
        usageMap.addProperty("firstPrompt", own.fromProvider() ? own.firstPromptTokens() : own.firstJtokkitPromptTokens());
        usageMap.addProperty("firstCached", own.fromProvider() ? own.firstCachedTokens() : 0);
        if (turnUsage.lastWriteMs() > 0L) usageMap.addProperty("lastWriteMs", turnUsage.lastWriteMs());
        usageMap.addProperty("durationMs", durationMs);
        if (reasoningMs > 0L) usageMap.addProperty("reasoningDurationMs", reasoningMs);
        if (streamBodyMs > 0L) usageMap.addProperty("streamBodyMs", streamBodyMs);
        addJtokkitFields(usageMap, own);

        addModelInfoFields(usageMap, modelInfo);
        return usageMap;
    }

    /**
     * One model's part of a turn as its counts and cost: the reply's own at the top of the record, and a failover
     * part's inside it (JF-1251), so both are priced and matched to hosts alike.
     */
    private static void addCounts(JsonObject json, LlmProvider.TurnUsage.Sums sums) {
        var fromProvider = sums.fromProvider();
        json.addProperty("prompt", fromProvider ? sums.promptTokens() : sums.jtokkitPromptTokens());
        json.addProperty("completion", fromProvider ? sums.completionTokens() : sums.jtokkitCompletionTokens());
        json.addProperty("total", fromProvider ? sums.totalTokens() : sums.jtokkitTotalTokens());
        json.addProperty("reasoning", effectiveReasoningTokens(sums));
        json.addProperty("cached", fromProvider ? sums.cachedTokens() : 0);
        json.addProperty("cacheCreation", fromProvider ? sums.cacheCreationTokens() : 0);
        json.addProperty("calls", sums.calls());
        // JCLAW-901: only emitted when the provider actually reported a cost. Absent
        // rather than 0 on purpose — a hard 0 cannot be told apart from "this call was
        // free", and that ambiguity is exactly what made cacheCreation misread as a
        // provider gap when it was really a key-name mismatch.
        if (fromProvider && sums.costUsd() > 0d) json.addProperty("costUsd", sums.costUsd());
        json.addProperty("usageSource", fromProvider ? "provider" : "jtokkit");
        if (!fromProvider) json.addProperty("estimated", true);
        addProviderMetrics(json, sums);
    }

    /**
     * JF-377: the call the turn started on the previous turn's model and then discarded, beside the reply's own counts
     * rather than in them, since those are priced at the answering model's rates.
     */
    private static void addDiscardedCall(JsonObject usageMap, LlmProvider.TurnUsage.@Nullable DiscardedCall call) {
        if (call == null) return;
        var json = new JsonObject();
        json.addProperty("provider", call.provider());
        json.addProperty("model", call.modelId());
        json.addProperty("prompt", call.promptTokens());
        json.addProperty("completion", call.completionTokens());
        json.addProperty("usageSource", call.providerUsage() ? "provider" : "jtokkit");
        if (call.costUsd() > 0d) json.addProperty("costUsd", call.costUsd());
        if (call.promptPrice() >= 0) json.addProperty("promptPrice", call.promptPrice());
        if (call.completionPrice() >= 0) json.addProperty("completionPrice", call.completionPrice());
        usageMap.add("discarded", json);
    }

    /**
     * JF-1251: the rounds a fallback answered, beside the reply's own counts rather than in them, with what the
     * fallback's provider billed and reported, its model's list prices and the hosts its costs match, so that bill is
     * counted and priced under the provider that sent it.
     */
    private static void addFailover(JsonObject usageMap, LlmProvider.TurnUsage.@Nullable FailoverPart part,
                                    @Nullable Agent agent) {
        if (part == null) return;
        var json = new JsonObject();
        json.addProperty("provider", part.provider());
        json.addProperty("model", part.modelId());
        addCounts(json, part.sums());
        var provider = ProviderRegistry.get(part.provider());
        addPriceFields(json, provider == null ? null : ModelResolver.modelInfo(agent, provider, part.modelId()));
        addServingHost(json, part.provider(), part.modelId(), part.sums());
        usageMap.add("failover", json);
    }

    /**
     * Preserve the local tokenizer measurement alongside provider-reported
     * usage so operators can compare the two. When the provider omits usage,
     * these fields also document where the primary token counts came from.
     */
    private static void addJtokkitFields(JsonObject usageMap, LlmProvider.TurnUsage.Sums sums) {
        if (!sums.jtokkitUsage()) return;
        usageMap.addProperty("jtokkitPrompt", sums.jtokkitPromptTokens());
        if (sums.jtokkitImageTokens() > 0) {
            usageMap.addProperty(IMAGE_TOKENS_FIELD, sums.jtokkitImageTokens());
        }
        usageMap.addProperty("jtokkitCompletion", sums.jtokkitCompletionTokens());
        usageMap.addProperty("jtokkitTotal", sums.jtokkitTotalTokens());
        usageMap.addProperty("jtokkitReasoning", sums.jtokkitReasoningTokens());
        if (sums.jtokkitEncoding() != null) {
            usageMap.addProperty("jtokkitEncoding", sums.jtokkitEncoding());
        }
        usageMap.addProperty("jtokkitModelMatched", sums.jtokkitModelMatched());
        if (sums.fromProvider()) {
            usageMap.addProperty("jtokkitPromptDelta", sums.promptTokens() - sums.jtokkitPromptTokens());
            usageMap.addProperty("jtokkitCompletionDelta", sums.completionTokens() - sums.jtokkitCompletionTokens());
            usageMap.addProperty("jtokkitTotalDelta", sums.totalTokens() - sums.jtokkitTotalTokens());
        }
    }

    /**
     * Emit the provider's own telemetry (JCLAW-1147) under a nested object, so a field
     * the provider adds later can never collide with a first-class usage key.
     *
     * <p>Omitted when the provider reported none — the same rule {@code costUsd}
     * follows, and for the same reason: an emitted 0 cannot be told apart from a
     * measurement that really was zero.
     */
    private static void addProviderMetrics(JsonObject usageMap, LlmProvider.TurnUsage.Sums sums) {
        var metrics = sums.providerMetrics();
        if (metrics == null || metrics.isEmpty()) return;
        var obj = new JsonObject();
        metrics.values().forEach(obj::addProperty);
        usageMap.add("providerMetrics", obj);
    }

    /**
     * Build the compact no-provider-usage JSON. Tail fragment optionally
     * carries reasoning + streamBody durations when known. Hand-formatted
     * (rather than via JsonObject) because this path historically returns
     * a hand-formatted string for the smaller payload size.
     */
    private static String buildNoProviderUsageJson(long durationMs, long reasoningMs, long streamBodyMs) {
        var tail = new StringBuilder();
        if (reasoningMs > 0L) tail.append(",\"reasoningDurationMs\":").append(reasoningMs);
        if (streamBodyMs > 0L) tail.append(",\"streamBodyMs\":").append(streamBodyMs);
        return "{\"durationMs\":%s%s}".formatted(durationMs, tail);
    }

    /**
     * The window Settings lists for the model, when the {@code contextWindow} recorded is a smaller one its provider
     * reported (JF-1275): the chat's meter fills toward the reported one only while Settings still lists this one, so a
     * Settings window changed since is not read as reported.
     */
    private static void addListedWindow(JsonObject usageMap, @Nullable ModelInfo modelInfo, @Nullable String provider,
                                        @Nullable String modelId) {
        var llm = provider != null ? ProviderRegistry.get(provider) : null;
        if (modelInfo == null || llm == null || modelId == null) return;
        llm.config().models().stream()
                .filter(m -> modelId.equals(m.id()) && m.contextWindow() != modelInfo.contextWindow())
                .findFirst()
                .ifPresent(listed -> usageMap.addProperty("listedWindow", listed.contextWindow()));
    }

    /** Append non-negative pricing fields and the context window when {@code modelInfo} is present. */
    private static void addModelInfoFields(JsonObject usageMap, @Nullable ModelInfo modelInfo) {
        if (modelInfo == null) return;
        addPriceFields(usageMap, modelInfo);
        if (modelInfo.contextWindow() > 0) usageMap.addProperty("contextWindow", modelInfo.contextWindow());
    }

    /** The model's non-negative list prices; a negative one is unknown. */
    private static void addPriceFields(JsonObject json, @Nullable ModelInfo modelInfo) {
        if (modelInfo == null) return;
        if (modelInfo.promptPrice() >= 0) json.addProperty("promptPrice", modelInfo.promptPrice());
        if (modelInfo.completionPrice() >= 0) json.addProperty("completionPrice", modelInfo.completionPrice());
        if (modelInfo.cachedReadPrice() >= 0) json.addProperty("cachedReadPrice", modelInfo.cachedReadPrice());
        if (modelInfo.cacheWritePrice() >= 0) json.addProperty("cacheWritePrice", modelInfo.cacheWritePrice());
    }

    /**
     * JF-1269: the OpenRouter hosts whose prices reproduce the upstream costs of {@code sums}' calls ({@code servedBy}),
     * and the matched host's prices ({@code hostPrices}), which the estimate uses over the listed ones, written into
     * {@code json} beside those calls' counts: the reply's own, or a failover part's on its own model (JF-1251). A model
     * whose host list is not cached yet starts its fetch, and this turn keeps the listed price.
     *
     * <p>JF-1297: summed costs can fit one host when the calls ran on two that charge alike, so the providers the
     * responses named ({@code servingProviders}) decide first. A call that named none beside one that named a provider
     * records no host. Calls naming one are matched among that provider's hosts only, and record none when none of
     * them fits. In a turn naming one provider, a name no listed host carries is matched against the whole list, as a
     * turn naming none is, since the response's spelling is OpenRouter's.
     *
     * <p>JF-1298: calls naming several providers are priced per provider ({@link #addHostGroups}), never as a whole,
     * since a turn-wide {@code hostPrices} would price every call at one host. Each part is matched only among its own
     * provider's hosts, with no fallback, since the whole list holds the other parts' hosts too.
     */
    private static void addServingHost(JsonObject json, @Nullable String provider, @Nullable String modelId,
                                       LlmProvider.TurnUsage.Sums sums) {
        var parts = sums.providerParts();
        if (!parts.isEmpty()) {
            var names = new JsonArray();
            sums.servingProviders().forEach(names::add);
            json.add("servingProviders", names);
        }
        if (provider == null || modelId == null
                || !(json.get("providerMetrics") instanceof JsonObject metrics)
                || !(metrics.get(LlmProvider.TurnUsage.ProviderPart.UPSTREAM_PROMPT_COST)
                        instanceof JsonPrimitive promptCost)
                || !(metrics.get(LlmProvider.TurnUsage.ProviderPart.UPSTREAM_COMPLETION_COST)
                        instanceof JsonPrimitive replyCost)) {
            return;
        }
        var hosts = OpenRouterHosts.cached(provider, modelId);
        if (hosts == null) {
            if (OpenRouterHosts.listsHosts(provider)) OpenRouterHosts.warm(provider, modelId);
            return;
        }
        if (!parts.isEmpty() && sums.someCallUnnamed()) return;
        if (parts.size() > 1) {
            addHostGroups(json, hosts, parts);
            return;
        }
        if (parts.size() == 1) {
            var theirs = hostsOf(hosts, parts.getFirst());
            if (!theirs.isEmpty()) hosts = theirs;
        }
        long prompt = json.get("prompt").getAsLong();
        long cached = json.get("cached").getAsLong();
        long cacheWrite = json.get("cacheCreation").getAsLong();
        var matched = OpenRouterHosts.match(hosts, Math.max(0, prompt - cached - cacheWrite), cached, cacheWrite,
                json.get("completion").getAsLong(), promptCost.getAsDouble(), replyCost.getAsDouble());
        if (matched.isEmpty()) return;
        json.add("servedBy", labels(matched));
        json.add("hostPrices", prices(matched.getFirst()));
    }

    /**
     * Each provider's part with the hosts its costs fit among that provider's own, as {@code hostGroups}; nothing when
     * any part fits none, or names a provider the list lacks, so the turn keeps the listed price.
     */
    private static void addHostGroups(JsonObject usageMap, List<Host> hosts,
                                      List<LlmProvider.TurnUsage.ProviderPart> parts) {
        var groups = new JsonArray();
        for (LlmProvider.TurnUsage.ProviderPart part : parts) {
            var matched = OpenRouterHosts.match(hostsOf(hosts, part),
                    Math.max(0, part.prompt() - part.cached() - part.cacheCreation()), part.cached(),
                    part.cacheCreation(), part.completion(), part.upstreamPromptCost(), part.upstreamCompletionCost());
            if (matched.isEmpty()) return;
            var group = new JsonObject();
            group.addProperty("provider", part.provider());
            group.add("servedBy", labels(matched));
            group.addProperty("prompt", part.prompt());
            group.addProperty("cached", part.cached());
            group.addProperty("cacheCreation", part.cacheCreation());
            group.addProperty("completion", part.completion());
            group.add("hostPrices", prices(matched.getFirst()));
            groups.add(group);
        }
        usageMap.add("hostGroups", groups);
    }

    private static List<Host> hostsOf(List<Host> hosts, LlmProvider.TurnUsage.ProviderPart part) {
        return hosts.stream().filter(host -> host.name().equalsIgnoreCase(part.provider())).toList();
    }

    private static JsonArray labels(List<Host> hosts) {
        var names = new JsonArray();
        hosts.forEach(host -> names.add(host.label()));
        return names;
    }

    private static JsonObject prices(Host host) {
        var prices = new JsonObject();
        prices.addProperty("promptPrice", host.promptPrice());
        prices.addProperty("completionPrice", host.completionPrice());
        prices.addProperty("cachedReadPrice", host.effectiveCachedReadPrice());
        prices.addProperty("cacheWritePrice", host.effectiveCacheWritePrice());
        return prices;
    }

    /**
     * JCLAW-107 / JCLAW-108: capture per-turn model identity so the
     * cost aggregator can attribute each turn without needing live
     * provider lookup. Writes the RESOLVED values (the routed model in
     * a routed turn, else the conversation override when present, else
     * the agent's default) — the identity of the model whose calls the
     * record's own counts are; the calls of a fallback, or of the model a
     * routed turn was promoted to after that one had answered, name their
     * model in the {@code failover} part.
     */
    private static void addModelIdentity(JsonObject usageMap, @Nullable String provider, @Nullable String modelId,
                                         Agent agent, Conversation conversation) {
        if (provider != null) usageMap.addProperty("modelProvider", provider);
        if (modelId != null) usageMap.addProperty("modelId", modelId);
        // JCLAW-1222: a routed turn also records why this model answered; the next turn reads it back.
        var route = ModelResolver.routeJson(agent, conversation);
        if (route != null) usageMap.add("route", route);
    }

    /** The final call's request as the local tokenizer counted it, unadjusted: what {@link PromptAnchor} counts on from. */
    private static void addLastPromptEstimate(JsonObject usageMap, TokenUsageEstimator.@Nullable ChatRequestTokens estimate) {
        if (estimate == null) return;
        var json = new JsonObject();
        json.addProperty("prompt", estimate.promptTokens());
        json.addProperty("fixed", estimate.fixedTokens());
        json.addProperty("modelMatched", estimate.modelMatched());
        if (estimate.imageTokens() > 0) json.addProperty(PromptAnchor.IMAGES_FIELD, estimate.imageTokens());
        usageMap.add(PromptAnchor.ESTIMATE_FIELD, json);
    }

    /**
     * The size, in the reply's own counts, at which the conversation is due a summary: {@link CompactionGate} measures
     * the next request from this reply's provider counts ({@link PromptAnchor}), so the point is
     * {@link SessionCompactor#compactionPoint} on the fixed part as the gate counts it. A reply the provider did not count
     * leaves the gate the adjusted estimate of the whole request, so the point is moved into the meter's raw estimate by
     * the safety multiplier. {@link Integer#MAX_VALUE} when no summary can fire.
     */
    static int compactAt(LlmProvider.TurnUsage turnUsage, @Nullable ModelInfo modelInfo,
                         @Nullable String providerName, @Nullable String modelId) {
        int point = SessionCompactor.compactionPoint(modelInfo, fixedTokens(turnUsage, providerName, modelId));
        var estimate = turnUsage.lastPromptEstimate();
        if (turnUsage.hasProviderUsage() || estimate == null || estimate.modelMatched() || point == Integer.MAX_VALUE) {
            return point;
        }
        return (int) Math.round(point / ContextWindowManager.resolveSafetyMultiplier(providerName, modelId));
    }

    /** The final call's system prompt, tools and reply primer as the compaction trigger counts them; 0 when unmeasured. */
    static int fixedTokens(LlmProvider.TurnUsage turnUsage, @Nullable String providerName, @Nullable String modelId) {
        var estimate = turnUsage.lastPromptEstimate();
        return estimate == null ? 0 : ContextWindowManager.adjustedMessageTokens(estimate.fixedTokens(),
                estimate.modelMatched(), providerName, modelId);
    }

    /** The turn's last call, prompt and completion: about the size of the request the next turn starts from. */
    static int lastRequestTokens(LlmProvider.TurnUsage turnUsage) {
        return turnUsage.hasProviderUsage() ? turnUsage.lastPromptTokens() + turnUsage.lastCompletionTokens()
                : turnUsage.lastJtokkitPromptTokens() + turnUsage.lastJtokkitCompletionTokens();
    }

    /**
     * Fold one round into the turn and send the context that call ran on as a {@code contextTokens}
     * status frame, so the chat's context meter moves each round instead of only when the turn ends.
     */
    public static void addRoundAndReport(LlmProvider.TurnUsage turnUsage, LlmProvider.StreamAccumulator round,
                                         AgentRunner.StreamingCallbacks cb) {
        turnUsage.addRound(round);
        int tokens = turnUsage.hasProviderUsage() ? turnUsage.lastPromptTokens() : turnUsage.lastJtokkitPromptTokens();
        if (tokens > 0) cb.onStatus().accept("{\"contextTokens\":%d}".formatted(tokens));
    }

    /**
     * Log usage, build the usage JSON payload (including pricing), and
     * invoke the status + complete callbacks. Caller is responsible for
     * having computed {@code usageJson} via {@link #buildUsageJson}
     * first — passing it in (rather than re-computing) preserves the
     * existing call-site sequencing where the JSON is built once and
     * also persisted to the assistant message in the same code path.
     */
    static void emitUsageAndComplete(Agent agent, String channelType, String content,
                                      LlmProvider.TurnUsage turnUsage,
                                      long streamStartMs, String usageJson,
                                      AgentRunner.StreamingCallbacks cb) {
        var durationMs = System.currentTimeMillis() - streamStartMs;
        var logMessage = (turnUsage.hasProviderUsage() || turnUsage.hasJtokkitUsage())
                ? buildUsageLogLine(content, turnUsage, durationMs)
                : "Streaming complete (%d chars, %.1fs)".formatted(content.length(), durationMs / 1000.0);
        EventLogger.info("llm", agent.name, channelType, logMessage);
        cb.onStatus().accept("{\"usage\":%s}".formatted(usageJson));
        cb.onComplete().accept(content);
    }

    /**
     * Render the "Streaming complete" log line carrying the per-token usage breakdown.
     * Pulled out of {@link #emitUsageAndComplete} so the conditional appends to
     * {@code extras} live in their own method (S3776).
     */
    private static String buildUsageLogLine(String content, LlmProvider.TurnUsage turnUsage, long durationMs) {
        var own = turnUsage.own();
        var prompt = own.fromProvider() ? own.promptTokens() : own.jtokkitPromptTokens();
        var completion = own.fromProvider() ? own.completionTokens() : own.jtokkitCompletionTokens();
        var total = own.fromProvider() ? own.totalTokens() : own.jtokkitTotalTokens();
        var extras = buildUsageLogExtras(turnUsage);
        var usageSummary = " [%d prompt, %d completion, %d total tokens%s, %.1fs]".formatted(
                prompt, completion, total, extras, durationMs / 1000.0);
        return "Streaming complete (%d chars)%s".formatted(content.length(), usageSummary);
    }

    /**
     * Build the comma-prefixed addendum string ({@code ", N reasoning, N cached, ..."})
     * that follows the prompt/completion/total triple in the usage log line, the
     * rounds a fallback answered last (JF-1251). Returns the empty string when no
     * extras apply.
     */
    private static String buildUsageLogExtras(LlmProvider.TurnUsage turnUsage) {
        var own = turnUsage.own();
        var reasoningCount = effectiveReasoningTokens(own);
        var extras = new StringBuilder();
        if (reasoningCount > 0) extras.append(", %s reasoning".formatted(reasoningCount));
        if (own.cachedTokens() > 0) extras.append(", %d cached".formatted(own.cachedTokens()));
        if (own.cacheCreationTokens() > 0) extras.append(", %d cache-write".formatted(own.cacheCreationTokens()));
        if (!own.fromProvider()) extras.append(", estimated by jtokkit");
        var failover = turnUsage.failover();
        if (failover != null) {
            var sums = failover.sums();
            var fromProvider = sums.fromProvider();
            extras.append(", failover %s / %s: %d calls, %d prompt, %d completion".formatted(failover.provider(),
                    failover.modelId(), sums.calls(), fromProvider ? sums.promptTokens() : sums.jtokkitPromptTokens(),
                    fromProvider ? sums.completionTokens() : sums.jtokkitCompletionTokens()));
            if (fromProvider && sums.costUsd() > 0d) extras.append(", $%.4f".formatted(sums.costUsd()));
            if (!fromProvider) extras.append(" estimated by jtokkit");
        }
        return extras.toString();
    }
}
