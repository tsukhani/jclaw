package agents;

import com.google.gson.JsonObject;
import llm.LlmProvider;
import llm.LlmTypes.ModelInfo;
import llm.ProviderRegistry;
import llm.ReportedWindows;
import llm.routing.ReasoningEffort;
import llm.routing.RoutedTurn;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.ModelOverrideResolver;

import java.util.Optional;

/**
 * Conversation-override-aware lookups for the model identity and
 * configuration that should drive a turn. Extracted from
 * {@link AgentRunner} as part of JCLAW-299; its helpers center on
 * a single question — "for this {agent, conversation, provider}
 * triple, what model are we actually running?" — and the JCLAW-108 /
 * JCLAW-269 override resolution that answers it.
 *
 * <h2>Resolution chain</h2>
 * <ul>
 *   <li>{@link #effectiveModelId} and {@link #effectiveModelProvider}
 *   are thin wrappers over {@link ModelOverrideResolver}. They surface
 *   the per-conversation override (set by {@code /model} or JCLAW-269
 *   per-spawn) when present, otherwise return the agent's default. The
 *   wrappers exist so call sites in {@link AgentRunner} and its sibling
 *   classes read naturally next to the rest of the runner's helpers
 *   rather than reaching into {@code services} directly.</li>
 *   <li>{@link #resolveModelInfo} layers on top: it composes
 *   {@code effectiveModelId} with the provider's configured model list
 *   to return the full {@link ModelInfo} record (context window,
 *   pricing, capabilities), with the smaller window the provider
 *   reported in place of the listed one ({@link ReportedWindows}), or
 *   {@link Optional#empty()} when the resolved id isn't on the provider.</li>
 *   <li>{@link #resolveThinkingMode} composes again: agent's persisted
 *   {@code thinkingMode} ∩ resolved model's advertised levels. Returns
 *   {@code null} when reasoning should be disabled — either because
 *   the agent isn't configured for it or because the active model no
 *   longer advertises the level the agent stored.</li>
 * </ul>
 *
 * <p>The {@code null} path on {@link #resolveThinkingMode} is not
 * redundant with {@link services.AgentService#normalizeThinkingMode}:
 * agents can persist a valid level today and see their model's levels
 * change tomorrow (operator edits the provider config), so we prefer
 * to silently disable reasoning rather than send a level the model no
 * longer understands.
 */
public final class ModelResolver {

    private ModelResolver() {}

    /**
     * Effective model id for this turn — honors the conversation-scoped
     * override (JCLAW-108 per-conversation, JCLAW-269 per-spawn) when
     * present, otherwise returns the agent's default. Thin wrapper over
     * {@link ModelOverrideResolver#modelId}.
     */
    public static @Nullable String effectiveModelId(@Nullable Agent agent, Conversation conv) {
        return ModelOverrideResolver.modelId(conv, agent);
    }

    /** Companion to {@link #effectiveModelId} — returns the effective provider name. */
    public static @Nullable String effectiveModelProvider(@Nullable Agent agent, Conversation conv) {
        return ModelOverrideResolver.provider(conv, agent);
    }

    /**
     * Where a side question or the checklist closeout goes when its primary fails it; a turn's own calls go where
     * {@link TurnModel} sends them. In a routed turn (JCLAW-1222) that is the router's next-best model on another
     * provider; otherwise, or when the router found none, the operator's fallback for {@code agent} (JCLAW-1190). Null
     * when neither exists, or when the chosen provider has since lost its configuration, which
     * {@link LlmProvider.Fallback#forAgent} logs, so a fallback that silently stopped existing is visible. Not subject to
     * the conversation override: the fallback is the agent's, and a per-turn provider override that lands on it is
     * handled by the failover entry points. One whose model lacks vision, audio or video is sent each request with the
     * uploads it does not take rebuilt by {@link VisionAudioAssembler#forModel} and, without vision, its tools' images by
     * {@link ToolImages#withCaptions} (JF-838, JF-852).
     */
    public static LlmProvider.@Nullable Fallback fallbackFor(@Nullable Agent agent, @Nullable Conversation conv) {
        var routed = RoutedTurn.current(conv);
        var target = routed != null ? routed.fallback() : null;
        var provider = target != null ? ProviderRegistry.get(target.provider()) : null;
        var fallback = target != null && provider != null
                ? new LlmProvider.Fallback(provider, target.modelId())
                : LlmProvider.Fallback.forAgent(agent);
        if (fallback == null) return null;
        var access = MediaAccess.of(agent);
        var model = access.switches().applyTo(fallback.model());
        if (model != null && model.supportsVision() && model.supportsAudio() && model.supportsVideo()) return fallback;
        var vision = model != null && model.supportsVision();
        return fallback.sending(request -> {
            var sent = VisionAudioAssembler.forModel(request, model, access);
            return vision ? sent : ToolImages.withCaptions(sent);
        });
    }

    /**
     * Resolve the model's {@link ModelInfo} from the provider's
     * configured model list, with the smaller window the provider
     * reported in its place ({@link ReportedWindows}). Honors the conversation-scoped override
     * (JCLAW-108): when {@code conv.modelIdOverride} is set, looks up
     * that id instead of the agent's default.
     */
    public static Optional<ModelInfo> resolveModelInfo(Agent agent, Conversation conv,
                                                       LlmProvider provider) {
        var modelId = effectiveModelId(agent, conv);
        if (modelId == null) return Optional.empty();
        return Optional.ofNullable(modelInfo(agent, provider, modelId));
    }

    /** {@link #resolveModelInfo} with the window the catalog lists, not one the provider reported. */
    static Optional<ModelInfo> listedModelInfo(Agent agent, Conversation conv, LlmProvider provider) {
        var modelId = effectiveModelId(agent, conv);
        if (modelId == null) return Optional.empty();
        return Optional.ofNullable(listed(agent, provider, modelId));
    }

    /**
     * {@code modelId} as {@code provider} lists it, less each input {@code agent}'s media switches turn off
     * ({@link MediaSwitches#applyTo}), with the smaller window the provider reported for it in place of the listed one
     * ({@link ReportedWindows#applyTo}); null when the provider does not list it.
     */
    public static @Nullable ModelInfo modelInfo(@Nullable Agent agent, LlmProvider provider, String modelId) {
        return ReportedWindows.applyTo(provider.config().name(), listed(agent, provider, modelId));
    }

    private static @Nullable ModelInfo listed(@Nullable Agent agent, LlmProvider provider, String modelId) {
        var listed = provider.config().models().stream().filter(m -> modelId.equals(m.id())).findFirst().orElse(null);
        return MediaSwitches.of(agent).applyTo(listed);
    }

    /**
     * Resolve the reasoning-effort level this call should use. Combines
     * the agent's persisted {@code thinkingMode} with the model's
     * capability: the setting only takes effect when the model supports
     * thinking and the stored level is still advertised by the model.
     * Otherwise returns {@code null} (reasoning disabled).
     */
    public static @Nullable String resolveThinkingMode(Agent agent, Conversation conv,
                                                       LlmProvider provider) {
        var routed = RoutedTurn.current(conv);
        return resolveThinkingMode(agent, conv, provider, routed != null ? routed.decision().effort() : null);
    }

    /**
     * {@link #resolveThinkingMode(Agent, Conversation, LlmProvider)} for a call whose model the router may have picked
     * with no {@link RoutedTurn} bound, as a side question's is.
     *
     * @param routedEffort the effort to reason at on a router's pick; null on any other model
     */
    static @Nullable String resolveThinkingMode(Agent agent, Conversation conv, LlmProvider provider,
                                                @Nullable ReasoningEffort routedEffort) {
        // The router agent's own thinkingMode belongs to no real model, so a router's pick reasons at the
        // effort chosen for the prompt unless the conversation chose a level (or off) itself.
        if (routedEffort != null && !ModelOverrideResolver.hasThinkingOverride(conv)) {
            return resolveModelInfo(agent, conv, provider)
                    .filter(ModelInfo::supportsThinking)
                    .map(m -> routedEffort.fit(m.effectiveThinkingLevels()))
                    .orElse(null);
        }
        var mode = ModelOverrideResolver.thinkingMode(conv, agent);
        if (mode == null || mode.isBlank()) return null;
        return resolveModelInfo(agent, conv, provider)
                .filter(ModelInfo::supportsThinking)
                .filter(m -> m.effectiveThinkingLevels().contains(mode))
                .map(_ -> mode)
                .orElse(null);
    }

    /**
     * The routed turn's route record: why this model answered, and the effort it reasons at.
     * Null outside a {@link RoutedTurn}.
     */
    public static @Nullable JsonObject routeJson(Agent agent, Conversation conv) {
        var routed = RoutedTurn.current(conv);
        if (routed == null) return null;
        var json = routed.decision().toJson(routed.active(), routed.failedOver());
        var provider = ProviderRegistry.get(routed.active().provider());
        var thinking = provider != null ? resolveThinkingMode(agent, conv, provider) : null;
        if (thinking != null) json.addProperty("thinkingMode", thinking);
        return json;
    }
}
