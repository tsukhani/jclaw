package agents;

import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ChatResponse;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ToolDef;
import llm.ProviderRegistry;
import llm.ReportedWindows;
import llm.TokenUsageEstimator;
import llm.routing.ModelRouter;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import services.ModelOverrideResolver;
import services.SessionCompactor;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * The models that write a conversation's compaction summary, and the call that tries them in order (JF-160): the one
 * resolver {@link CompactionGate} and {@code /compact} share. An agent whose configured model, the conversation's
 * override else its own, is the router summarizes with the router's summarize class, its choice and then that choice's
 * fallback; any other agent, or a router with nothing to offer, summarizes with the caller's own model, so a
 * conversation never reaches a provider its agent was not set up to use. An agent's own compaction model (JF-239) goes
 * first, an operator's explicit choice for that agent, with the caller's own model behind it; the router entry there
 * means the router's summarize class, so a fixed-model agent can ask for it.
 */
public final class SummaryModels implements SessionCompactor.ModelCall {

    /** One model a summary may be written by. */
    public record Choice(LlmProvider provider, String modelId) {
        public String label() {
            return provider.config().name() + "/" + modelId;
        }

        /** The model as its provider lists it, with the smaller window the provider reported for it in its place. */
        public @Nullable ModelInfo info() {
            return ReportedWindows.applyTo(provider.config().name(),
                    provider.config().models().stream().filter(m -> m.id().equals(modelId)).findFirst().orElse(null));
        }
    }

    /** Where the models came from, so a caller can say which one failed: an agent's compaction model, the router, or its own. */
    public enum Source { COMPACTION, ROUTER, OWN }

    /** What a call writes, so a failover is logged as its caller's: compaction's summary, or the outline's headings. */
    public enum Writes {
        SUMMARY("compaction", "the summary"),
        OUTLINE("outline", "the outline's headings");

        private final String category;
        private final String what;

        Writes(String category, String what) {
            this.category = category;
            this.what = what;
        }
    }

    private final List<Choice> choices;
    private final boolean routed;
    private final boolean overridden;
    private final int maxOutput;
    private final @Nullable String channel;
    private final Writes writes;
    private volatile @Nullable Choice answered;

    private SummaryModels(List<Choice> choices, boolean routed, boolean overridden, @Nullable String channel,
                          Writes writes) {
        this.choices = choices;
        this.routed = routed;
        this.overridden = overridden;
        this.maxOutput = SessionCompactor.summaryMaxTokens();
        this.channel = channel;
        this.writes = writes;
    }

    /**
     * @param conversation the conversation whose model override puts it on the router, or null to go by the agent's own
     *                     model alone
     * @param own          the caller's own model, asked for only when the router does not decide; null when there is none
     * @param channel      the chat channel the summary call is recorded under, or null outside one
     */
    public static SummaryModels resolve(Agent agent, @Nullable Conversation conversation, Supplier<@Nullable Choice> own,
                                        @Nullable String channel) {
        return resolve(agent, conversation, own, channel, Writes.SUMMARY);
    }

    /** As {@link #resolve(Agent, Conversation, Supplier, String)}, for a call that writes {@code writes}. */
    public static SummaryModels resolve(Agent agent, @Nullable Conversation conversation, Supplier<@Nullable Choice> own,
                                        @Nullable String channel, Writes writes) {
        var chosen = compactionModelOf(agent);
        if (chosen != null) {
            var fallback = own.get();
            var list = fallback != null && !fallback.label().equals(chosen.label())
                    ? List.of(chosen, fallback) : List.of(chosen);
            return new SummaryModels(list, false, true, channel, writes);
        }
        var configured = ModelOverrideResolver.configured(conversation, agent);
        var choices = new ArrayList<Choice>(2);
        if (ModelRouter.isRouter(configured.provider(), configured.modelId()) || choosesTheRouter(agent)) {
            for (var target : ModelRouter.summarizers()) {
                var provider = ProviderRegistry.get(target.provider());
                if (provider != null) choices.add(new Choice(provider, target.modelId()));
            }
        }
        if (!choices.isEmpty()) return new SummaryModels(List.copyOf(choices), true, false, channel, writes);
        var fallback = own.get();
        return new SummaryModels(fallback != null ? List.of(fallback) : List.of(), false, false, channel, writes);
    }

    /** True when the agent's compaction model is the router entry: summaries go to the router's summarize class. */
    private static boolean choosesTheRouter(Agent agent) {
        return agent.compactionModelOverridden()
                && ModelRouter.isRouter(agent.compactionProvider, agent.compactionModel);
    }

    /** The agent's own compaction model, or null when it sets none or that provider or model is no longer configured. */
    private static @Nullable Choice compactionModelOf(Agent agent) {
        if (!agent.compactionModelOverridden() || choosesTheRouter(agent)) return null;
        var provider = ProviderRegistry.get(agent.compactionProvider);
        if (provider == null) return null;
        var choice = new Choice(provider, agent.compactionModel);
        return choice.info() != null ? choice : null;
    }

    public boolean isEmpty() {
        return choices.isEmpty();
    }

    public Source source() {
        if (overridden) return Source.COMPACTION;
        if (routed) return Source.ROUTER;
        return Source.OWN;
    }

    /**
     * The model a conversation's own turns run on, the conversation's override else its agent's, or the agent's
     * fallback when that provider is not configured; null when there is neither.
     */
    public static @Nullable Choice ownModel(Agent agent, ModelOverrideResolver.Resolved configured) {
        var provider = ProviderRegistry.get(configured.provider());
        var modelId = configured.modelId();
        if (provider != null && modelId != null) return new Choice(provider, modelId);
        var fallback = LlmProvider.Fallback.forAgent(agent);
        return fallback != null ? new Choice(fallback.provider(), fallback.modelId()) : null;
    }

    /** The model expected to write the summary; call only when not {@link #isEmpty}. */
    public Choice first() {
        return choices.getFirst();
    }

    /**
     * The most tokens one summary call's rows may carry: the first choice's, never past the size {@code turnModel}
     * fires its own trigger at. The kept tail is a share of this ({@link SessionCompactor#tailBudget}) and stays in
     * the turn's prompt, so a router's summarizer with the larger window would leave that prompt near its next
     * trigger, or past a small model's window.
     */
    public int callTokens(@Nullable ModelInfo turnModel) {
        return Math.min(SessionCompactor.summaryCallTokens(first().info()), SessionCompactor.summaryCallTokens(turnModel));
    }

    @Override
    public ChatResponse call(List<ChatMessage> messages, List<ToolDef> tools) {
        var primary = first();
        answered = primary;
        if (overridden) return callOverride(primary, messages, tools);
        // The caller's own model gets no fallback, and no router bench on its provider.
        if (!routed) {
            return primary.provider().chat(primary.modelId(), messages, tools, outputCap(messages, tools), null,
                    channel);
        }
        var next = choices.size() > 1 ? choices.get(1) : null;
        var fallback = next != null ? new LlmProvider.Fallback(next.provider(), next.modelId()) : null;
        return LlmProvider.chatWithFailover(primary.provider(), fallback, primary.modelId(), messages, tools,
                maxOutput, null, channel, () -> answered = next);
    }

    /** The agent's compaction model, then the caller's own model when it fails; neither is benched by the router. */
    private ChatResponse callOverride(Choice primary, List<ChatMessage> messages, List<ToolDef> tools) {
        try {
            return primary.provider().chat(primary.modelId(), messages, tools, maxOutput, null, channel);
        } catch (RuntimeException e) {
            if (choices.size() < 2) throw e;
            var next = choices.get(1);
            EventLogger.warn(writes.category, null, channel, "Compaction model %s failed (%s); %s writes %s"
                    .formatted(primary.label(), e.getMessage(), next.label(), writes.what));
            answered = next;
            return next.provider().chat(next.modelId(), messages, tools, maxOutput, null, channel);
        }
    }

    @Override
    public boolean fits(List<ChatMessage> messages, List<ToolDef> tools) {
        // The caller's own model is the one the turn sends its whole prompt to, so a prefix of it needs no check, but for
        // a window its provider reported since the conversation grew past it.
        if (!routed && !overridden) return !refuses(messages, tools);
        var primary = first();
        return tokens(primary, messages, tools) <= SessionCompactor.windowBudget(primary.info());
    }

    /**
     * True when the caller's own model, the one choice, which no other model backs, has reported a window
     * ({@link ReportedWindows}) that leaves this request, in the provider's tokens, less room than the smallest reply
     * a turn is sent: the provider would refuse it, or cut the summary to nothing (JF-1275).
     */
    @Override
    public boolean refuses(List<ChatMessage> messages, List<ToolDef> tools) {
        var room = ownRoom(messages, tools);
        return room != null && room < Math.min(maxOutput, ContextWindowManager.MIN_OUTPUT_TOKENS);
    }

    /**
     * The summary's {@code max_tokens}, lowered for the caller's own model to the room its reported window leaves
     * beside the request, as {@link ContextWindowManager#effectiveMaxTokens} lowers a turn's: a slot of 8,192 tokens,
     * a common share of a pool, would otherwise have no room for the prompt beside the default 8,192 of the summary.
     */
    private int outputCap(List<ChatMessage> messages, List<ToolDef> tools) {
        var room = ownRoom(messages, tools);
        if (room == null) return maxOutput;
        // The floor yields to a configured cap below it, where Math.clamp would throw.
        return Math.clamp((long) room - ContextWindowManager.OUTPUT_SAFETY_MARGIN_TOKENS,
                Math.min(ContextWindowManager.MIN_OUTPUT_TOKENS, maxOutput), maxOutput);
    }

    /**
     * The window the caller's own model reported less this request in the provider's tokens; null when the summary
     * is another model's, or the provider reported no window for it.
     */
    private @Nullable Integer ownRoom(List<ChatMessage> messages, List<ToolDef> tools) {
        if (routed || overridden || choices.isEmpty()) return null;
        var own = first();
        var name = own.provider().config().name();
        var info = own.info();
        if (info == null || ReportedWindows.of(name, own.modelId()) == null) return null;
        return info.contextWindow() - ContextWindowManager.providerTokens(name, own.modelId(),
                TokenUsageEstimator.estimateChatRequest(own.modelId(), messages, tools));
    }

    private static int tokens(Choice choice, List<ChatMessage> messages, List<ToolDef> tools) {
        return ContextWindowManager.adjustedPromptTokens(choice.provider().config().name(), choice.modelId(),
                TokenUsageEstimator.estimateChatRequest(choice.modelId(), messages, tools));
    }

    @Override
    public @Nullable String answeredBy() {
        var choice = answered;
        return choice != null ? choice.label() : null;
    }
}
