package agents;

import llm.FallbackTurn;
import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ToolDef;
import llm.ProviderRegistry;
import llm.ReportedWindows;
import llm.StreamAccumulator;
import llm.TurnUsage;
import llm.routing.RouteDecision.Target;
import llm.routing.RoutedTurn;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.CompactionProgress;
import services.EventLogger;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * The model serving a turn, what the turn has learned of it, and the way to another when it fails (JF-946). A turn
 * without a router asks the agent's fallback for the call that failed ({@link #fallbackFor}); a routed turn is handed to
 * its next model for the rest of the turn ({@link #promote}). Either is sent a request built from the turn's
 * {@link RequestSource}, never the one built for the model that failed.
 *
 * <p>Changes only on the turn's thread and only between calls, so a failover may read it from its own thread.
 */
public final class TurnModel {

    /** What a call last sent the agent's fallback, less its note and woven images, for the refusal that sizes the next. */
    private record Asked(List<ChatMessage> view, @Nullable List<ToolDef> tools, ContextWindowManager.Additions images) {}

    private final Agent agent;
    private final Conversation conversation;
    private final LlmProvider.@Nullable Fallback fallback;
    private final @Nullable RequestSource source;
    private final @Nullable TurnUsage usage;
    private final ContextWindowManager.OverflowBudget fallbackOverflow = new ContextWindowManager.OverflowBudget();
    @SuppressWarnings("java:S3077") // a record replaced whole at each call, whose lists nothing changes
    private volatile @Nullable Asked asked;
    private LlmProvider provider;
    /** As the provider listed it when the turn moved to it, so its price and capabilities hold for the whole turn. */
    private @Nullable ModelInfo listed;
    private @Nullable String thinkingMode;
    private ContextWindowManager.OverflowBudget overflow;
    private StreamedMediaRetry media;
    /** How many of the turn's messages came of its {@link RequestSource}; the rest the turn added since. */
    private int opening;
    /** The failure the turn left its last model for, carrying those before it; null before one. */
    private @Nullable Exception left;
    private boolean ownResolved;
    private LlmProvider.@Nullable Fallback own;

    /**
     * @param fallback the agent's ({@link #agentsFallback}), null in a routed turn
     * @param source   null when no other model can take a call over
     * @param opening  how many messages {@code source} built the turn's list with
     * @param usage    the turn's record, null when nothing records it
     */
    // Visible (public) for ContextOverflowRecoveryTest in the default package
    @SuppressWarnings("java:S107") // one turn's state, given once
    public TurnModel(Agent agent, Conversation conversation, LlmProvider provider, @Nullable String thinkingMode,
                     LlmProvider.@Nullable Fallback fallback, ContextWindowManager.OverflowBudget overflow,
                     StreamedMediaRetry media, @Nullable RequestSource source, int opening,
                     @Nullable TurnUsage usage) {
        this.agent = agent;
        this.conversation = conversation;
        this.provider = provider;
        this.listed = ModelResolver.resolveModelInfo(agent, conversation, provider).orElse(null);
        this.thinkingMode = thinkingMode;
        this.fallback = fallback;
        this.overflow = overflow;
        this.media = media;
        this.source = source;
        this.opening = opening;
        this.usage = usage;
    }

    /** The operator's fallback for a turn of {@code agent}'s on its own model; null in a routed turn, which is promoted. */
    static LlmProvider.@Nullable Fallback agentsFallback(Agent agent, Conversation conversation) {
        return RoutedTurn.current(conversation) != null ? null : LlmProvider.Fallback.forAgent(agent);
    }

    LlmProvider provider() {
        return provider;
    }

    String modelId() {
        return Objects.requireNonNull(ModelResolver.effectiveModelId(agent, conversation), "agent has no model configured");
    }

    /** The model as its provider lists it, with the window a refusal of this turn's may have taught (JF-1275). */
    @Nullable ModelInfo info() {
        return ReportedWindows.applyTo(provider.config().name(), listed);
    }

    @Nullable String thinkingMode() {
        return thinkingMode;
    }

    ContextWindowManager.OverflowBudget overflow() {
        return overflow;
    }

    StreamedMediaRetry media() {
        return media;
    }

    /** The turn's tool images, as pixels when this model has vision (JF-828). */
    ToolImages.Weave images() {
        return media.toolImages().forModel(ContextWindowManager.picturesSent(info()));
    }

    /**
     * The agent's fallback for one call on {@code messages}, sent what a turn on it would send there; null in a routed
     * turn, and without one.
     *
     * @param note      what follows the call's view and no later one's; null for none
     * @param offered   the tools the call offers
     * @param reasoning false for a retry made with reasoning off
     */
    LlmProvider.@Nullable Fallback fallbackFor(List<ChatMessage> messages, @Nullable String note,
                                               @Nullable List<ToolDef> offered, boolean reasoning) {
        var to = fallback;
        return to == null ? null : to.building(() -> FallbackTurn.callOn(conversation, to.provider(), to.modelId(),
                () -> requestOn(to.provider(), messages, note, offered, reasoning)));
    }

    private LlmProvider.Fallback.Request requestOn(LlmProvider to, List<ChatMessage> messages, @Nullable String note,
                                                   @Nullable List<ToolDef> offered, boolean reasoning) {
        var model = ModelResolver.resolveModelInfo(agent, conversation, to).orElse(null);
        var images = media.toolImages().forOneCall(ContextWindowManager.picturesSent(model));
        var turns = messages;
        if (source != null) {
            var tail = messages.subList(opening, messages.size());
            turns = followedBy(source.openingFor(to, media.refused(), tail, note, images), tail);
            media.fallbackTakes(model);
        }
        var view = ToolCallLoopRunner.sendView(turns, agent, conversation, to, offered, fallbackOverflow, images);
        asked = new Asked(view, offered, images);
        var sent = ToolCallLoopRunner.withNote(images.apply(view), note);
        return new LlmProvider.Fallback.Request(sent,
                ContextWindowManager.effectiveMaxTokens(agent, conversation, to, sent, offered),
                reasoning ? ModelResolver.resolveThinkingMode(agent, conversation, to) : null);
    }

    /**
     * Fits the fallback's next requests to its window when {@code failure} is, or carries, its own refusal for length:
     * the turn's budget is its model's, and says nothing of the fallback's.
     */
    void noteFallbackRefusal(@Nullable Throwable failure) {
        var to = fallback;
        var last = asked;
        if (to == null || last == null) return;
        var refusal = ContextWindowManager.refusalBy(to.provider(), failure);
        if (refusal == null) return;
        FallbackTurn.callOn(conversation, to.provider(), to.modelId(), () -> {
            fallbackOverflow.refused(last.view(), agent, conversation, to.provider(), last.tools(), last.images(), refusal);
            return null;
        });
    }

    /**
     * One streamed call of {@code request} on this model, failing over to {@code failover} when there is one. A routed
     * turn's ends at its first timeout while another model can take the turn, as a call with a fallback does.
     */
    @SuppressWarnings("java:S107") // StreamedCall.start's surface, less the model
    StreamAccumulator stream(List<ChatMessage> request, @Nullable List<ToolDef> offered,
                                         @Nullable Integer maxTokens, LlmProvider.@Nullable Fallback failover,
                                         AgentRunner.StreamingCallbacks cb, @Nullable String channel) {
        return failover != null
                ? StreamedCall.start(provider, failover, modelId(), request, offered, cb.onToken(), cb.onReasoning(),
                        maxTokens, thinkingMode, channel)
                : StreamedCall.startAlone(provider, canPromote(), modelId(), request, offered, cb.onToken(),
                        cb.onReasoning(), maxTokens, thinkingMode, channel);
    }

    /** Whether a failure of this model's would hand the turn to another. */
    boolean canPromote() {
        return next() != null;
    }

    /**
     * Whether {@code call} failed with nothing shown and another model can take the turn. Any failure counts but a
     * cancel's, a timeout or a stalled stream included, as for a call that fails over by itself (JF-801).
     */
    boolean handsOver(StreamAccumulator call) {
        return call.error() != null && !call.canceled() && !call.deltaSent() && canPromote();
    }

    /**
     * {@code failure}, which ends the turn, carrying what it left its earlier models for, as a failed failover carries
     * its primary's: a task fire reads from them whether, and how soon, to run again.
     */
    <E extends Exception> E carryingEarlier(E failure) {
        if (left != null && left != failure) failure.addSuppressed(left);
        return failure;
    }

    /**
     * Hands a routed turn on {@code messages} to its next model for the rest of the turn: the router's fallback, then
     * the agent's own. Returns those messages rebuilt for it, or null when there is no such model or its request could
     * not be built, which leaves the turn on this one and {@code failure} standing.
     *
     * @param failure  why this model is left: its exception, whose quota the caller has noted, or what its answer lacked
     * @param onStatus where the chat hears of the switch and of what the new model's window leaves out; null for a turn
     *                 that sends no route
     */
    @Nullable List<ChatMessage> promote(List<ChatMessage> messages, Object failure, @Nullable Consumer<String> onStatus) {
        var routed = RoutedTurn.current(conversation);
        var next = next();
        if (routed == null || source == null || next == null) return null;
        AgentRunner.checkSubagentCancel(conversation);
        var from = routed.active();
        var to = targetOf(next);
        EventLogger.warn("router", agent.name, conversation.channelType, "Failing over from %s to %s: %s"
                .formatted(from.describe(), to.describe(), failure instanceof Exception e ? e.getMessage() : failure));
        routed.promoteTo(to);
        var tail = messages.subList(opening, messages.size());
        var toolImages = media.toolImages().forNextModel();
        var model = ModelResolver.resolveModelInfo(agent, conversation, next.provider()).orElse(null);
        RequestSource.Opening opened;
        try {
            next.announceBuild();
            var images = toolImages.forModel(ContextWindowManager.picturesSent(model));
            opened = reportingTo(onStatus, () -> source.openingFor(next.provider(), RequestSource.Refused.NONE, tail,
                    null, images));
        } catch (RuntimeException e) {
            routed.promoteTo(from);
            EventLogger.warn("router", agent.name, conversation.channelType,
                    "The request for %s could not be built, so it is not asked: %s".formatted(to.describe(), e.getMessage()));
            return null;
        }
        if (failure instanceof Exception e) left = carryingEarlier(e);
        provider = next.provider();
        listed = model;
        opening = opened.hydration().messages().size();
        media = StreamedMediaRetry.forNextModel(opened, media.access(), toolImages);
        overflow = new ContextWindowManager.OverflowBudget();
        thinkingMode = ModelResolver.resolveThinkingMode(agent, conversation, provider);
        if (usage != null) usage.handedTo(to.provider(), to.modelId());
        if (onStatus != null) onStatus.accept(StreamingAgentRunner.routeFrame(agent, conversation));
        // The rebuild can wait a minute on a transcript, and a kill since sends nothing more.
        AgentRunner.checkSubagentCancel(conversation);
        return followedBy(opened, tail);
    }

    private static List<ChatMessage> followedBy(RequestSource.Opening opened, List<ChatMessage> tail) {
        var messages = new ArrayList<>(opened.hydration().messages());
        messages.addAll(tail);
        return messages;
    }

    private static RequestSource.Opening reportingTo(@Nullable Consumer<String> onStatus,
                                                     ScopedValue.CallableOp<RequestSource.Opening, RuntimeException> build) {
        return onStatus == null ? build.call() : ScopedValue.where(CompactionProgress.SINK, onStatus).call(build);
    }

    /**
     * Where a routed turn goes when this model fails it: null outside one, when no other model is left, and when the
     * turn's usage record already holds two others' calls, which leave none of its parts for a third.
     */
    LlmProvider.@Nullable Fallback next() {
        var routed = RoutedTurn.current(conversation);
        if (routed == null || source == null) return null;
        var routers = routed.fallback();
        var routersProvider = routers != null ? ProviderRegistry.get(routers.provider()) : null;
        var next = routers != null && routersProvider != null
                ? new LlmProvider.Fallback(routersProvider, routers.modelId()) : ownFallback(routed);
        if (next == null) return null;
        var to = targetOf(next);
        return usage == null || usage.canHold(to.provider(), to.modelId()) ? next : null;
    }

    /** The agent's own fallback, unless it is on the provider that is failing or is the model the turn began on. */
    private LlmProvider.@Nullable Fallback ownFallback(RoutedTurn.Binding routed) {
        if (!ownResolved) {
            own = LlmProvider.Fallback.forAgent(agent);
            ownResolved = true;
        }
        return own == null || !own.coversFor(provider) || targetOf(own).equals(routed.decision().primary()) ? null : own;
    }

    private static Target targetOf(LlmProvider.Fallback model) {
        return new Target(model.provider().config().name(), model.modelId());
    }
}
