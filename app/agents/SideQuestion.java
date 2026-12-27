package agents;

import llm.FallbackTurn;
import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ChatResponse;
import llm.ProviderRegistry;
import llm.TurnUsage;
import llm.routing.ModelRouter;
import llm.routing.ReasoningEffort;
import llm.routing.TaskClass;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.SideAnswerUsage;
import org.jspecify.annotations.Nullable;
import services.ConversationService;
import services.EventLogger;
import services.ModelOverrideResolver;
import services.NotificationBus;
import services.SessionCompactor;
import services.SideThreads;
import services.Tx;
import utils.AppClock;
import utils.ChannelErrorTemplates;
import utils.ErrorRendering;
import utils.ErrorTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Answers a {@code /btw} side question (JF-213) with one model call that offers no tools: on the conversation's model,
 * over the request its next turn would send (the Standing Orders and the saved rows, their uploads as that model takes
 * them and their tool rounds as text), then the thread's earlier exchanges, then the question. It writes no message
 * row, never takes or touches the conversation's queue, and a turn running meanwhile goes on unchanged; only the call's
 * token usage is saved, for the cost panel and the conversation's cost on the chat and conversation pages.
 */
public final class SideQuestion {

    private SideQuestion() {}

    /** Ahead of each question in the call, so the model answers it aside from the task. */
    public static final String QUESTION_PREFIX = """
            [A side question. Answer it from what you can see above. No tool can run \
            for this answer, and it does not change your task.]

            """;

    /** Ends an answer in which the model wrote a tool call, since no call it writes here runs. */
    public static final String NOTHING_RAN_NOTE = "*[No tool ran: a side answer cannot use tools.]*";

    public static final String NO_PROVIDER = "No LLM provider is configured for this agent, so the side question was not "
            + "answered. Add one in Settings.";
    public static final String GONE = "This conversation was deleted, so the side question was not answered.";
    public static final String EMPTY = "The model returned no answer to the side question. Try asking again.";
    public static final String RESET = "The conversation was reset before the side answer came, so the answer was "
            + "dropped. Ask again to get one from what is left.";

    private static final String LOG_CATEGORY = "llm";

    // Tool-call syntaxes models write as text: Hermes and Qwen, Anthropic's XML, Llama, Mistral and harmony.
    private static final Pattern TOOL_CALL_MARKUP = Pattern.compile(
            "<tool_call>|<tool_use>|<function_calls>|<invoke\\s+name=|<function=|\\[TOOL_CALLS]|<\\|tool_call"
                    + "|<\\|python_tag\\|>|to=functions\\.",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern JSON_ARGUMENTS = Pattern.compile("\"(arguments|parameters|input)\"\\s*:");

    public sealed interface Outcome permits Answered, Unanswered {}

    /** The question and its answer, which {@link SideThreads} now holds. */
    public record Answered(SideThreads.Exchange exchange) implements Outcome {}

    /**
     * Nothing was kept; {@code reply} says why, in place of an answer. {@code failure} is the template a failed model
     * call rendered {@code reply} from, for the chat page to lay out in its parts; null for a reason with none.
     */
    public record Unanswered(String reply, @Nullable ErrorTemplate failure) implements Outcome {
        public Unanswered(String reply) {
            this(reply, null);
        }
    }

    /**
     * @param routedEffort the effort a router's pick, and a fallback that takes over from it, reasons at, fitted to the
     *                     levels each offers; null when the model is no router's pick
     */
    private record Target(LlmProvider provider, String modelId, @Nullable ReasoningEffort routedEffort,
                          LlmProvider.@Nullable Fallback fallback) {

        /** {@code body} sized for this model, not the configured one, as a router agent or a gone provider needs. */
        <R extends @Nullable Object> R sized(Conversation conversation, Supplier<R> body) {
            return FallbackTurn.callOn(conversation, provider, modelId, body::get);
        }
    }

    /** Answer {@code question} about the conversation {@code conversationId}; the caller has checked the sender. */
    public static Outcome ask(Agent agent, Long conversationId, String question, String channelType) {
        // Before the thread and the saved rows are read, so a reset or a delete after the read drops the answer.
        var asking = SideThreads.asking(conversationId);
        try {
            return ask(agent, conversationId, question, channelType, asking);
        } finally {
            SideThreads.end(asking);
        }
    }

    private static Outcome ask(Agent agent, Long conversationId, String question, String channelType,
                               SideThreads.Asking asking) {
        var askedAt = AppClock.now();
        var conversation = Tx.run(() -> ConversationService.findById(conversationId));
        if (conversation == null) return new Unanswered(GONE);
        var target = target(agent, conversation);
        if (target == null) return new Unanswered(NO_PROVIDER);
        var turn = target.sized(conversation, () -> CompactionGate.nextTurn(agent, conversationId));
        if (turn == null) return new Unanswered(GONE);

        var history = turn.hydration();
        var messages = new ArrayList<>(history.messages());
        for (var earlier : SideThreads.of(conversationId)) {
            messages.add(ChatMessage.user(QUESTION_PREFIX + earlier.question()));
            messages.add(ChatMessage.assistant(earlier.answer()));
        }
        messages.add(ChatMessage.user(QUESTION_PREFIX + question));
        // Trimmed while the tool rounds are still rounds, which the trim shortens by their results.
        var trimmed = target.sized(conversation, () -> ContextWindowManager.trimToContextWindow(
                new MessageHydrator.Hydration(messages, history.audioBearers(), history.imageBearers(),
                        history.videoBearers()), agent, conversation, target.provider(), null, 0));
        var model = ModelResolver.modelInfo(agent, target.provider(), target.modelId());
        boolean audio = model != null && model.supportsAudio();
        boolean vision = model != null && model.supportsVision();
        // The next turn's, not this toolless answer's: the prefix already says no tool runs here, and the note would have
        // the agent tell the operator it cannot open a file its next turn can (the operator's ruling, JF-1167).
        var access = MediaAccess.forTurn(agent, turn.tools());
        var fitted = AgentPromptPreparer.withUploadsFor(trimmed, agent, model, access);
        var refusals = new StreamedMediaRetry(trimmed.audioBearers(), trimmed.imageBearers(), audio, vision, access);

        var usage = new TurnUsage();
        var failedOver = new AtomicBoolean();
        long startNs = System.nanoTime();
        ChatResponse response;
        try {
            response = LlmProvider.callCountingRounds(usage,
                    () -> send(agent, conversation, target, fitted, refusals, channelType, failedOver));
        } catch (RuntimeException e) {
            EventLogger.record("WARN", LOG_CATEGORY, agent.name, channelType,
                    "Side question on conversation %d failed: %s".formatted(conversationId, e.getMessage()),
                    ChannelErrorTemplates.operatorDetail(e));
            var failure = failureFor(e, channelType);
            return new Unanswered(failureReply(failure, channelType), failure);
        }
        var fallback = target.fallback();
        var answeredOn = failedOver.get() && fallback != null ? fallback.provider() : target.provider();
        var answeredBy = failedOver.get() && fallback != null ? fallback.modelId() : target.modelId();
        var usageJson = UsageMetricsBuilder.buildCallUsageJson(usage, ModelResolver.modelInfo(agent, answeredOn, answeredBy),
                Duration.ofNanos(System.nanoTime() - startNs), answeredOn.config().name(), answeredBy);
        if (!recordUsage(conversationId, usageJson)) return new Unanswered(GONE);

        var answer = answerText(response, turn.tools().stream().map(t -> t.function().name()).toList());
        if (answer == null) return paidFor(conversationId, EMPTY);
        var exchange = SideThreads.add(asking, question, answer, askedAt);
        if (exchange != null) return new Answered(exchange);
        if (Tx.run(() -> ConversationService.findById(conversationId)) == null) return new Unanswered(GONE);
        return paidFor(conversationId, RESET);
    }

    /**
     * {@code fitted}, the request with its uploads fitted to the target's model, sent to it and, as a turn's call is,
     * failed over to its fallback, then sent again once for each medium a refusal of its format allows to go as text
     * ({@link StreamedMediaRetry#downgrade}); {@code failedOver} says whether the fallback gave the answer returned.
     */
    private static ChatResponse send(Agent agent, Conversation conversation, Target target, List<ChatMessage> fitted,
                                     StreamedMediaRetry refusals, String channelType, AtomicBoolean failedOver) {
        var model = ModelResolver.modelInfo(agent, target.provider(), target.modelId());
        var thinking = target.sized(conversation, () -> ModelResolver.resolveThinkingMode(agent, conversation,
                target.provider(), target.routedEffort()));
        var request = fitted;
        while (true) {
            // A clip too large to send whole goes as frames, which a model listed with video but no vision cannot take.
            var refitted = VisionAudioAssembler.forModel(request, model, refusals.access());
            // Trimmed again: captions, transcripts and video can outgrow what the first trim measured.
            var sent = target.sized(conversation, () -> SessionCompactor.withToolRoundsAsText(
                    ContextWindowManager.trimToContextWindow(refitted, agent, conversation, target.provider())));
            var maxTokens = target.sized(conversation,
                    () -> ContextWindowManager.effectiveMaxTokens(agent, conversation, target.provider(), sent, null));
            // The refused call's failover sets it too, and says nothing of who answers this one.
            failedOver.set(false);
            try {
                return LlmProvider.chatStreamedWithFailover(target.provider(),
                        fallbackFor(agent, conversation, target, sent, maxTokens), target.modelId(), sent, null,
                        maxTokens, thinking, channelType, () -> failedOver.set(true));
            } catch (LlmProvider.LlmException e) {
                var downgraded = refusals.downgrade(agent, conversation, target.provider(), request, e);
                if (downgraded == null) throw e;
                request = downgraded;
            }
        }
    }

    /**
     * The target's fallback for one call: sent {@code sent} with the media its model takes, at an effort that model
     * offers, since a model that does not think can refuse one. The trim and {@code maxTokens} stay the target's (JF-948).
     */
    private static LlmProvider.@Nullable Fallback fallbackFor(Agent agent, Conversation conversation, Target target,
                                                              List<ChatMessage> sent, @Nullable Integer maxTokens) {
        var to = target.fallback();
        if (to == null) return null;
        var reshape = to.reshape();
        return to.building(() -> FallbackTurn.callOn(conversation, to.provider(), to.modelId(),
                () -> new LlmProvider.Fallback.Request(reshape == null ? sent : reshape.apply(sent), maxTokens,
                        ModelResolver.resolveThinkingMode(agent, conversation, to.provider(), target.routedEffort()))));
    }

    /**
     * {@code reply} for a call whose tokens were saved and whose answer was not kept. {@link SideThreads#add} tells the
     * open chat pages of an answer it keeps; with none kept, this tells them, so their cost meters count the call too.
     */
    private static Unanswered paidFor(Long conversationId, String reply) {
        NotificationBus.publishDetached(NotificationBus.BUS_CONVERSATION_BTW, Map.of("conversationId", conversationId));
        return new Unanswered(reply);
    }

    /**
     * The template a failed turn shows the same reader: the provider's message can carry its error body and request
     * details, so it goes only to the event log, and a channel's reader, who cannot act on the provider, is told only
     * that the question went unanswered.
     */
    private static ErrorTemplate failureFor(RuntimeException e, String channelType) {
        return isWeb(channelType) ? ChannelErrorTemplates.forTurnFailure(e) : ChannelErrorTemplates.forChannelReader();
    }

    private static String failureReply(ErrorTemplate failure, String channelType) {
        return (isWeb(channelType) ? ErrorRendering.RICH : ErrorRendering.PLAIN).render(failure);
    }

    private static boolean isWeb(String channelType) {
        return ChannelType.WEB.value.equals(channelType);
    }

    /**
     * The conversation's model as a turn resolves it, a router's pick for a router agent, else the agent's fallback;
     * its own fallback is the agent's, which {@link #fallbackFor} makes each request for.
     */
    private static @Nullable Target target(Agent agent, Conversation conversation) {
        var configured = ModelOverrideResolver.configured(conversation, agent);
        var concrete = ModelRouter.concrete(configured.provider(), configured.modelId());
        var fallback = ModelResolver.fallbackFor(agent, conversation);
        var provider = concrete != null ? ProviderRegistry.get(concrete.provider()) : null;
        if (concrete == null || provider == null) {
            return fallback != null ? new Target(fallback.provider(), fallback.modelId(), null, null) : null;
        }
        // ModelRouter.concrete picks from the chat class and hands back no effort with its pick.
        var routedEffort = ModelRouter.isRouter(configured.provider(), configured.modelId())
                ? TaskClass.CHAT.defaultEffort() : null;
        return new Target(provider, concrete.modelId(), routedEffort, fallback);
    }

    /** Saved while the conversation is still there, so its deletion takes the usage with it; false once it is gone. */
    private static boolean recordUsage(Long conversationId, String usageJson) {
        return Tx.run(() -> {
            Conversation conversation = ConversationService.findById(conversationId);
            if (conversation == null) return false;
            var row = new SideAnswerUsage();
            row.conversation = conversation;
            row.usageJson = usageJson;
            row.save();
            return true;
        });
    }

    /** The answer to keep, ending in {@link #NOTHING_RAN_NOTE} when it calls a tool; null when the model wrote nothing. */
    static @Nullable String answerText(ChatResponse response, Collection<String> toolNames) {
        var text = SessionCompactor.firstChoiceText(response);
        var content = text == null ? "" : text.strip();
        var calls = response.choices().isEmpty() ? null : response.choices().getFirst().message().toolCalls();
        boolean called = (calls != null && !calls.isEmpty()) || writesToolCall(content, toolNames);
        if (!called) return content.isEmpty() ? null : content;
        return content.isEmpty() ? NOTHING_RAN_NOTE : content + "\n\n" + NOTHING_RAN_NOTE;
    }

    /**
     * Whether {@code text} holds a tool call written out: a known tool-call markup, a JSON call naming one of
     * {@code toolNames}, or such a name with an underscore followed by its argument list. A name without one, such as
     * {@code exec}, reads as prose too often to count.
     */
    static boolean writesToolCall(String text, Collection<String> toolNames) {
        if (TOOL_CALL_MARKUP.matcher(text).find()) return true;
        boolean jsonArguments = JSON_ARGUMENTS.matcher(text).find();
        for (var name : toolNames) {
            var quoted = Pattern.quote(name);
            if (jsonArguments && Pattern.compile("\"name\"\\s*:\\s*\"" + quoted + "\"").matcher(text).find()) {
                return true;
            }
            if (name.contains("_") && Pattern.compile("(?<![\\w.])" + quoted + "\\s*\\(").matcher(text).find()) {
                return true;
            }
        }
        return false;
    }
}
