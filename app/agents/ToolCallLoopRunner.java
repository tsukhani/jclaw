package agents;

import com.google.errorprone.annotations.MustBeClosed;
import com.google.gson.JsonParser;
import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ChatResponse;
import llm.LlmTypes.ProviderContent;
import llm.LlmTypes.ToolCall;
import llm.LlmTypes.ToolDef;
import llm.routing.SubscriptionUsage;
import models.Agent;
import models.Conversation;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import services.CompactionProgress;
import services.EventLogger;
import services.SubagentRegistry;
import tools.CheckListTool;
import tools.SubagentSpawnTool;
import tools.SubagentYieldTool;
import utils.ChannelOriginTrust;
import utils.ErrorRendering;
import utils.LatencyTrace;
import utils.LlmErrorTemplates;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * Per-LLM-round tool-call orchestrators. Two sibling entry points:
 * {@link #callWithToolLoop} drives the synchronous (non-streaming)
 * path; {@link #handleToolCallsStreaming} drives the streaming path's
 * tool-call recursion. Both detect a JCLAW-273 yield in the round's
 * {@code subagent_yield} results ({@link #yieldedRunIds},
 * {@link #yieldRequestedInLastRound}).
 *
 * <h2>Why two methods, not one</h2>
 * The sync loop consumes a single {@link ChatResponse} per round and
 * inspects {@code response.choices()} to pull out the assistant
 * message; the streaming loop consumes an SSE accumulator and walks
 * its incremental token stream + finish_reason. Bridging the two
 * shapes inside one method would either funnel both through a
 * pseudo-stream wrapper (adding indirection for the sync caller) or
 * fork on every step (adding branching to a hot path). Keeping the
 * two paths as siblings preserves clarity at the cost of a small
 * amount of duplication around max-rounds, truncation, and yield
 * detection — both of which delegate the heavy lifting to the
 * already-extracted helper classes.
 *
 * <h2>What the loop owns vs delegates</h2>
 * <ul>
 *   <li><b>Owned</b>: round dispatch, JCLAW-291 cooperative-cancel
 *   checkpoints, JCLAW-165 audio-format retry in the sync path, the
 *   empty-continuation synthesis-nudge retry, the once-per-turn resend of a
 *   tool call cut off at the output limit,
 *   JCLAW-273 yield-on-success detection.</li>
 *   <li><b>Delegated</b>: token estimation
 *   ({@link ContextWindowManager}), model resolution
 *   ({@link ModelResolver}), tool batch dispatch
 *   ({@link ParallelToolExecutor}), audio-rejection detection
 *   ({@link AudioRetryStrategy}), the note asking for a stale checklist's
 *   update ({@link CheckListTool#staleNote}), client cancellation
 *   ({@link CancellationManager}), and message hydration
 *   ({@link MessageHydrator}).</li>
 * </ul>
 *
 * <h2>The yield handshake (JCLAW-273)</h2>
 * Both loops scan the just-appended round's results from {@code subagent_yield}
 * itself for {@link tools.SubagentYieldTool#YIELD_SENTINEL_PREFIX}. When
 * the marker appears, the loop returns {@link AgentRunner#YIELDED_RESPONSE}
 * so the caller skips the final-assistant-message persist; the
 * parent's logical turn resumes later via
 * {@code SubagentSpawnTool.runAsyncAndAnnounce} once the child
 * terminates. The sync loop also carries out the run ids the sentinels
 * name, on {@link LoopOutcome#yieldedRunIds}, so a route can answer which
 * runs the turn waits on (JF-166).
 */
public final class ToolCallLoopRunner {

    private ToolCallLoopRunner() {}

    /** Passthrough-outcome tag for the audio/image structured logs (AudioRetryStrategy / ImageRetryStrategy). */
    private static final String OUTCOME_ERROR = "error";
    private static final String PROVIDER_ERROR_REPLY =
            "I'm sorry, I encountered an error communicating with the AI provider. Please try again.";
    private static final String NO_RESPONSE_REPLY = "No response received from the AI provider.";
    /** Worded so {@code TransientErrorClassifier} retries it: the provider answered 200 and sent nothing to read. */
    private static final String NO_CHOICES_FAILURE = "The AI provider answered with no choices";
    /** Why a routed turn leaves a model whose synthesis retry answered nothing. */
    private static final String NO_SYNTHESIS = "its synthesis retry gave no answer";
    /** The reply of a turn that used every tool round when the closing call failed or answered nothing. */
    private static final String ROUND_CAP_REPLY =
            "I reached the maximum number of tool execution rounds. Please try a simpler request.";

    /**
     * The tool names this turn actually put in front of the model, for the dispatch
     * guard in {@link ToolRegistry#executeRich(String, String, Agent, Set)}
     * (JCLAW-883).
     *
     * <p>Derived from the same {@code tools} list the request carried, so "what the
     * model was told it could call" and "what it is allowed to call" cannot drift.
     * Computed here rather than in the executor because the tool-dispatch threads
     * hold no JPA transaction, and recomputing per-agent config there throws.
     */
    private static Set<String> offeredToolNames(@Nullable List<ToolDef> tools) {
        if (tools == null) return Set.of();
        return tools.stream().map(t -> t.function().name()).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * JCLAW-291: result wrapper for {@link #callWithToolLoop}. Caller
     * plumbs {@code truncated} into the persist site and (for subagents)
     * into the {@link AgentRunner.RunResult} so the announce card can
     * surface a truncation marker without the chat UI having to
     * introspect raw provider responses.
     *
     * @param content   the model's final reply text
     * @param truncated true when the final assistant turn
     *                  came back with {@code finish_reason = length /
     *                  max_tokens}
     * @param yieldedRunIds the runs a {@code subagent_yield} suspended the
     *                  loop on, in call order; empty otherwise
     * @param failure   the exception of a model call that failed with nothing left to try, whether the provider
     *                  refused it outright, failed through whatever retries and fallback it had, or answered with no
     *                  choices, when {@code content} is the reply standing in for an answer; a task fire throws it
     *                  so the run fails and the task's failure policy decides. Null on every other outcome.
     */
    public record LoopOutcome(String content, boolean truncated, List<Long> yieldedRunIds,
                              @Nullable Exception failure) {
        public LoopOutcome(String content) { this(content, false); }

        public LoopOutcome(String content, boolean truncated) { this(content, truncated, List.of()); }

        public LoopOutcome(String content, boolean truncated, List<Long> yieldedRunIds) {
            this(content, truncated, yieldedRunIds, null);
        }

        static LoopOutcome failed(String content, Exception failure) {
            return new LoopOutcome(content, false, List.of(), failure);
        }
    }

    @SuppressWarnings("java:S107") // internal tool-loop dispatcher
    static LoopOutcome callWithToolLoop(Agent agent, Conversation conversation,
                                         @Nullable Long conversationId,
                                         List<ChatMessage> messages, List<ToolDef> tools,
                                         LlmProvider primary, LlmProvider.@Nullable Fallback fallback,
                                         List<VisionAudioAssembler.AudioBearer> audioBearers,
                                         List<VisionAudioAssembler.ImageBearer> imageBearers,
                                         AgentExecutionSink sink, @Nullable Long taskRunId) {
        return callWithToolLoop(agent, conversation, conversationId, messages, tools, primary, fallback,
                audioBearers, imageBearers, sink, taskRunId, AgentRunner.maxToolRounds());
    }

    /** {@link #callWithToolLoop} with the round cap passed in, so a test need not change the shared config key. */
    @SuppressWarnings("java:S107") // internal tool-loop dispatcher
    static LoopOutcome callWithToolLoop(Agent agent, Conversation conversation,
                                         @Nullable Long conversationId,
                                         List<ChatMessage> messages, List<ToolDef> tools,
                                         LlmProvider primary, LlmProvider.@Nullable Fallback fallback,
                                         List<VisionAudioAssembler.AudioBearer> audioBearers,
                                         List<VisionAudioAssembler.ImageBearer> imageBearers,
                                         AgentExecutionSink sink, @Nullable Long taskRunId, int maxRounds) {
        return callWithToolLoop(agent, conversation, conversationId, messages, tools, primary, fallback,
                audioBearers, imageBearers, sink, taskRunId, maxRounds, null, null);
    }

    /**
     * Where a sync loop's per-round frames go (JF-200): each tool's "Using tool" status, and its start and end, as it
     * starts and ends, and each call once its round commits. A turn's watchers see its tool rounds this way until the turn streams (JF-203).
     */
    record RoundFrames(Consumer<String> onStatus, Consumer<AgentRunner.ToolCallEvent> onToolCall) {}

    /**
     * {@link #callWithToolLoop} that also hands each round's tool frames to {@code frames}, when there are any, and
     * {@code turnCancel}, the turn's own flag when it took its conversation, to its checkpoints and its tools (JF-197).
     */
    @SuppressWarnings("java:S107") // internal tool-loop dispatcher
    static LoopOutcome callWithToolLoop(Agent agent, Conversation conversation,
                                         @Nullable Long conversationId,
                                         List<ChatMessage> messages, List<ToolDef> tools,
                                         LlmProvider primary, LlmProvider.@Nullable Fallback fallback,
                                         List<VisionAudioAssembler.AudioBearer> audioBearers,
                                         List<VisionAudioAssembler.ImageBearer> imageBearers,
                                         AgentExecutionSink sink, @Nullable Long taskRunId, int maxRounds,
                                         @Nullable RoundFrames frames, @Nullable AtomicBoolean turnCancel) {
        return callWithToolLoop(agent, conversation, conversationId, messages, tools, primary, fallback, audioBearers,
                imageBearers, sink, taskRunId, maxRounds, frames, turnCancel, conversationId, null);
    }

    /**
     * {@link #callWithToolLoop} whose model boundaries take the requests steered in {@code steerInto}'s queue on
     * {@code turnCancel} (JF-205): a chat turn's own conversation, or, for an eval capture's turn, whose tools see no
     * conversation as a task fire's do, the one its harness steers in (JF-912). {@code source} is what {@code messages}
     * were built from, for the model that takes a call over: the agent's {@code fallback}, or a routed turn's next.
     */
    @SuppressWarnings({"java:S107", "java:S127"}) // S107: internal tool-loop dispatcher; S127: round-- in body is the single-use audio-format (JCLAW-165) / image-format (JCLAW-216) retry and the single cut-off resend
    static LoopOutcome callWithToolLoop(Agent agent, Conversation conversation,
                                         @Nullable Long conversationId,
                                         List<ChatMessage> messages, List<ToolDef> tools,
                                         LlmProvider primary, LlmProvider.@Nullable Fallback fallback,
                                         List<VisionAudioAssembler.AudioBearer> audioBearers,
                                         List<VisionAudioAssembler.ImageBearer> imageBearers,
                                         AgentExecutionSink sink, @Nullable Long taskRunId, int maxRounds,
                                         @Nullable RoundFrames frames, @Nullable AtomicBoolean turnCancel,
                                         @Nullable Long steerInto, @Nullable RequestSource source) {
        // Sibling helpers accept a null conversation, but this loop dereferences
        // conversation.channelType for the provider call — fail here rather than
        // with an opaque NPE deeper in the stack.
        Objects.requireNonNull(conversation, "conversation");
        Objects.requireNonNull(ModelResolver.effectiveModelId(agent, conversation), "agent has no model configured");
        var currentMessages = new ArrayList<>(messages);
        var modelInfo = ModelResolver.resolveModelInfo(agent, conversation, primary).orElse(null);
        var model = new TurnModel(agent, conversation, primary,
                ModelResolver.resolveThinkingMode(agent, conversation, primary), fallback,
                new ContextWindowManager.OverflowBudget(),
                new StreamedMediaRetry(audioBearers, imageBearers, modelInfo != null && modelInfo.supportsAudio(),
                        modelInfo != null && modelInfo.supportsVision(), MediaAccess.forTurn(agent, tools)),
                source, messages.size(), LlmProvider.countedRounds());
        Runnable checkpoint = () -> {
            AgentRunner.checkSubagentCancel(conversation);
            AgentRunner.checkTaskRunCancel(taskRunId);  // JCLAW-414: task-fire cancel
            AgentRunner.checkTurnCancel(turnCancel);
        };
        boolean cutOffResent = false;
        String note = null;

        for (int round = 0; round < maxRounds; round++) {
            // JCLAW-291: cooperative-cancel checkpoint at the top of each
            // LLM round. Between-rounds is the natural safe point — we
            // never check inside a streaming chunk handler (too chatty)
            // or mid-tool-call (would orphan partial side effects).
            checkpoint.run();
            var attempt = invokeOneRound(agent, conversation, model, currentMessages, tools,
                    note != null ? note : CheckListTool.staleNote(currentMessages), checkpoint);
            if (attempt.retry()) {
                currentMessages = attempt.retryMessages();
                round--;  // re-issue this round with the rewritten messages (bounded by the downgrades and models left)
                continue;
            }
            note = null;
            if (attempt.terminal() != null) return attempt.terminal();
            if (!cutOffResent && isCutOffToolCall(attempt.okResponse())) {
                cutOffResent = true;
                logCutOffResend(agent, conversation.channelType,
                        attempt.okResponse().choices().getFirst().finishReason(), round);
                note = CUT_OFF_NUDGE;
                round--;  // the cut-off call ran no tools, so sending again does not use a tool round
                continue;
            }

            logRoundZeroPassthroughOutcomes(round, agent, conversation, model);

            var roundOutcome = handleSyncRoundResponse(attempt.okResponse(), agent, conversation, conversationId, model,
                    currentMessages, tools, sink, round, checkpoint, frames, turnCancel);
            if (roundOutcome != null) return roundOutcome;
            SteerJoin.join(steerInto, turnCancel, sink, currentMessages, frames == null ? null : frames.onStatus());
        }

        return closeAtRoundCap(agent, conversation, model, currentMessages, maxRounds, checkpoint);
    }

    /**
     * The reply of a sync turn that used every tool round: the model's closing answer from one more
     * call offered no tools, else {@link #ROUND_CAP_REPLY}.
     */
    private static LoopOutcome closeAtRoundCap(Agent agent, Conversation conversation, TurnModel model,
                                               List<ChatMessage> currentMessages, int maxRounds,
                                               Runnable checkpoint) {
        logRoundCap(agent, conversation.channelType, maxRounds);
        var closing = retrySyncSynthesis(agent, conversation, model, currentMessages,
                messages -> closingView(messages, agent, conversation, model), null, CLOSING_NUDGE, checkpoint);
        return closing != null
                ? new LoopOutcome(closing.content() + ROUND_CAP_NOTE, closing.truncated())
                : new LoopOutcome(ROUND_CAP_REPLY);
    }

    /** What the closing call at the round cap sends of {@code messages}: a round's view for a call offered no tools. */
    private static List<ChatMessage> closingView(List<ChatMessage> messages, Agent agent, Conversation conversation,
                                                 TurnModel model) {
        var images = model.images();
        return images.apply(sendView(messages, agent, conversation, model.provider(), null, model.overflow(), images));
    }

    /**
     * {@code messages} trimmed to the turn's overflow budget once a refusal set one, so a retry is not refused again,
     * with the turn's tool images.
     */
    private static List<ChatMessage> withinBudget(List<ChatMessage> messages, Agent agent, Conversation conversation,
                                                  TurnModel model, @Nullable List<ToolDef> tools) {
        var images = model.images();
        return images.apply(model.overflow().apply(messages, agent, conversation, model.provider(), tools, images));
    }

    /** True when the round's response stopped at the output limit while writing a tool call. */
    private static boolean isCutOffToolCall(ChatResponse response) {
        var choice = response.choices().getFirst();
        var calls = choice.message().toolCalls();
        return TruncationDiagnostics.isTruncationFinish(choice.finishReason()) && calls != null && !calls.isEmpty();
    }

    /** True when the streamed response stopped at the output limit while writing a tool call. */
    static boolean isCutOffToolCall(LlmProvider.StreamAccumulator acc) {
        return TruncationDiagnostics.isTruncationFinish(acc.finishReason()) && !acc.toolCalls().isEmpty();
    }

    /**
     * Logs the turn's one resend of a cut-off call. The call itself is never added to the history: its
     * arguments are an incomplete JSON fragment, which a provider may refuse.
     */
    private static void logCutOffResend(Agent agent, @Nullable String channel, @Nullable String finishReason,
                                        int round) {
        EventLogger.warn("llm", agent.name, channel,
                "Response stopped at the output limit (finish_reason=%s) while writing a tool call in round %d — not running it; asking the model to split it"
                        .formatted(finishReason, round + 1));
    }

    static List<ChatMessage> withNote(List<ChatMessage> messages, @Nullable String note) {
        if (note == null) return messages;
        var out = new ArrayList<>(messages);
        out.add(ChatMessage.user(note));
        return out;
    }

    private static void logRoundCap(Agent agent, @Nullable String channel, int maxRounds) {
        EventLogger.warn("llm", agent.name, channel,
                "Reached the tool-round limit (%d) — asking the model for a closing answer with no tools offered"
                        .formatted(maxRounds));
    }

    /**
     * What a round sends before {@code images} are woven in: tool results pruned and compressed (JCLAW-465), naming
     * {@code ccr_retrieve} only when {@code tools} offer it, then fitted, with the images counted, to the turn's
     * overflow budget once a refusal set one. The caller's list is left as it was for retries, yield detection and the
     * next round's appends; earlier turns' results in it are already the prepare step's compressed copies, which
     * {@link CompressionPipeline} passes through.
     */
    static List<ChatMessage> sendView(List<ChatMessage> messages, Agent agent, Conversation conversation,
                                              LlmProvider provider, @Nullable List<ToolDef> tools,
                                              ContextWindowManager.OverflowBudget overflow,
                                              ContextWindowManager.Additions images) {
        var retrievable = CompressionPipeline.retrievable(tools);
        return overflow.apply(CompressionPipeline.compress(
                ToolResultPruner.prune(messages, agent, conversation, retrievable), agent, conversation, retrievable),
                agent, conversation, provider, tools, images);
    }

    /**
     * Fire the audio / image passthrough-outcome structured logs (JCLAW-165 / JCLAW-216) on the
     * first round, so the field-data matrix covers accepted-vs-downgraded per provider. No-op past
     * round 0 or when the turn carried no media. Extracted to keep {@link #callWithToolLoop} under
     * the cognitive-complexity bound (Sonar S3776).
     */
    private static void logRoundZeroPassthroughOutcomes(int round, Agent agent, Conversation conversation,
                                                        TurnModel model) {
        if (round != 0) return;
        var media = model.media();
        if (!media.audioBearers().isEmpty()) {
            AudioRetryStrategy.logAudioPassthroughOutcome(agent, conversation, model.provider(),
                    AudioRetryStrategy.passthroughOutcome(false, media.audioDowngraded(), media.audioNative()),
                    null, !media.sendsTranscripts(), media.sendsTranscripts());
        }
        if (!media.imageBearers().isEmpty()) {
            ImageRetryStrategy.logImagePassthroughOutcome(agent, conversation, model.provider(),
                    ImageRetryStrategy.passthroughOutcome(false, media.imagesDowngraded(), media.imagesNative()),
                    null, !media.sendsCaptions());
        }
    }

    /**
     * Outcome of a single LLM-round attempt. Exactly one of {@code response},
     * {@code terminal}, or {@code retry} is meaningful:
     * <ul>
     *   <li>{@code response != null} — round completed; caller processes the response.</li>
     *   <li>{@code terminal != null} — terminal failure (or empty-choices guard); caller returns it.</li>
     *   <li>{@code retry == true} — JCLAW-165 audio-format retry; caller rewrites messages and re-issues the round.</li>
     * </ul>
     */
    private record RoundAttempt(@Nullable ChatResponse response, @Nullable LoopOutcome terminal,
                                 boolean retry,
                                 @Nullable ArrayList<ChatMessage> rewrittenMessages) {
        static RoundAttempt ok(ChatResponse r) { return new RoundAttempt(r, null, false, null); }
        static RoundAttempt terminal(LoopOutcome o) { return new RoundAttempt(null, o, false, null); }
        static RoundAttempt retry(ArrayList<ChatMessage> rewritten) { return new RoundAttempt(null, null, true, rewritten); }

        /** The response of an attempt that is neither a retry nor terminal — the only state that has one. */
        ChatResponse okResponse() { return Objects.requireNonNull(response); }

        /** The rewritten history of a retry attempt — the only state that carries one. */
        ArrayList<ChatMessage> retryMessages() { return Objects.requireNonNull(rewrittenMessages); }
    }

    /**
     * Issue one LLM round, failover included, translating a failure into a retry on rewritten messages, once per refused
     * medium or on a routed turn's next model, or into a terminal {@link LoopOutcome}. Also enforces the empty-choices
     * guard. A {@code note} is sent after the round's view and the turn's tool images within it; neither enters
     * {@code currentMessages}.
     */
    private static RoundAttempt invokeOneRound(Agent agent, Conversation conversation, TurnModel model,
                                                ArrayList<ChatMessage> currentMessages, List<ToolDef> tools,
                                                @Nullable String note, Runnable checkpoint) {
        var images = model.images();
        var view = sendView(currentMessages, agent, conversation, model.provider(), tools, model.overflow(), images);
        RoundAttempt attempt;
        try {
            attempt = sendRound(agent, conversation, model, model.fallbackFor(currentMessages, note, tools, true),
                    currentMessages, view, tools, images, note, checkpoint);
        } catch (RunCancelledException ended) {
            // The hand-over's or the failover's checkpoint: a stop or a kill is not a failed call to answer.
            throw ended;
        } catch (Exception e) {
            var retryOutcome = handleLlmCallException(e, agent, conversation, model, currentMessages);
            return retryOutcome.retry()
                    ? RoundAttempt.retry(retryOutcome.retryMessages())
                    : RoundAttempt.terminal(retryOutcome.terminalOutcome());
        }
        var response = attempt.response();
        if (response != null && (response.choices() == null || response.choices().isEmpty())) {
            return RoundAttempt.terminal(LoopOutcome.failed(NO_RESPONSE_REPLY,
                    new LlmProvider.LlmException(NO_CHOICES_FAILURE)));
        }
        return attempt;
    }

    /**
     * One round's call on {@code view} with the turn's tool images woven in by {@code images}, followed by {@code note},
     * failover included. A context-length refusal that still surfaces after the failover, or the primary's carried
     * behind the fallback's failure ({@link #overflowed(LlmProvider, Throwable)}), hands a routed turn on
     * {@code messages} to its next model, whose window is tried before anything is trimmed. Without one, or when its
     * request cannot be built, the call is resent once per turn with {@code view} fitted, its tool images counted, to the
     * turn's overflow budget, which sends them as captions only when the pictures do not fit. A second failure
     * propagates, as does every other one. {@code checkpoint} runs once a fallback's request is built, which can wait a
     * minute on a transcript, so a turn stopped meanwhile sends it nothing.
     */
    @SuppressWarnings("java:S107") // the round's call surface plus its tool images and the turn's checkpoint
    private static RoundAttempt sendRound(Agent agent, Conversation conversation, TurnModel model,
                                          LlmProvider.@Nullable Fallback fallback, List<ChatMessage> messages,
                                          List<ChatMessage> view, List<ToolDef> tools, ToolImages.Weave images,
                                          @Nullable String note, Runnable checkpoint) {
        var primary = model.provider();
        var sendMessages = withNote(images.apply(view), note);
        try {
            return RoundAttempt.ok(callRound(agent, conversation, model, fallback, sendMessages, tools, checkpoint));
        } catch (LlmProvider.LlmException e) {
            if (!overflowed(primary, e)) throw e;
            var rebuilt = model.promote(messages, e, null);
            if (rebuilt != null) return RoundAttempt.retry(new ArrayList<>(rebuilt));
            // The failover notes only the primary's failure and handleLlmCallException none, so a fallback's 402
            // benches it only here, resend or not; noteFailure ignores a refusal for length, the primary's included.
            SubscriptionUsage.noteFailure(e);
            // Trimmed without the note or the images' messages, which the trim would keep as the turn's question in
            // place of the real one; the images are counted with the results they follow. The resend goes to the
            // primary, so the primary's refusal sizes it, also when a fallback refused or failed after it.
            var trimmed = model.overflow().trimForRetry(view, agent, conversation, primary, tools, images,
                    ContextWindowManager.refusalBy(primary, e));
            if (trimmed == null) throw e;
            model.noteFallbackRefusal(e);
            logFallbackFailure(agent, conversation.channelType, primary, fallback, e);
            var resend = withNote(images.apply(trimmed), note);
            logOverflowRetry(agent, conversation.channelType, sendMessages, resend);
            return RoundAttempt.ok(callRound(agent, conversation, model, fallback, resend, tools, checkpoint));
        }
    }

    private static ChatResponse callRound(Agent agent, Conversation conversation, TurnModel model,
                                          LlmProvider.@Nullable Fallback fallback, List<ChatMessage> request,
                                          List<ToolDef> tools, Runnable checkpoint) {
        // Recompute per-round so the clamp tracks the growing history.
        var maxTokens = ContextWindowManager.effectiveMaxTokens(agent, conversation, model.provider(), request, tools);
        if (fallback != null) {
            return LlmProvider.chatStreamedWithFailover(model.provider(), fallback, model.modelId(), request, tools,
                    maxTokens, model.thinkingMode(), conversation.channelType, checkpoint);
        }
        try {
            return model.provider().chatStreamed(model.modelId(), request, tools, maxTokens, model.thinkingMode(),
                    conversation.channelType, model.canPromote());
        } catch (LlmProvider.LlmException e) {
            SubscriptionUsage.noteFailure(e);
            throw e;
        }
    }

    /**
     * Logs {@code failure}, the fallback's after {@code primary} refused for length, which the smaller resend to the
     * primary answers in its place, unless it is a refusal for length too: the turn no longer ends on it, so nothing else
     * would show a fallback that is down or whose key was revoked.
     */
    private static void logFallbackFailure(Agent agent, @Nullable String channel, LlmProvider primary,
                                           LlmProvider.@Nullable Fallback fallback, @Nullable Throwable failure) {
        if (failure == null || fallback == null || ContextWindowManager.contextWindowRefusal(failure) != null) return;
        EventLogger.warn("llm", agent.name, channel,
                "%s / %s failed after %s refused the request as longer than the context window: %s".formatted(
                        fallback.provider().config().name(), fallback.modelId(), primary.config().name(),
                        failure.getMessage()));
    }

    private static void logOverflowRetry(Agent agent, @Nullable String channel, List<ChatMessage> refused,
                                         List<ChatMessage> trimmed) {
        EventLogger.warn("llm", agent.name, channel,
                "The provider refused the request as longer than the context window; resending it once with %d of %d messages"
                        .formatted(trimmed.size(), refused.size()));
    }

    /**
     * The reply that ends a turn whose call failed. A context-window refusal shows the operator its
     * template in web chat; a channel reader keeps the generic reply, since the template names the provider and
     * the model (see {@link utils.ChannelErrorTemplates}), and so does voice, which reads its markdown aloud.
     */
    static String providerErrorReply(Exception e, Conversation conversation) {
        var refusal = ContextWindowManager.contextWindowRefusal(e);
        var channel = conversation.channelType;
        if (refusal == null || (channel != null && !ChannelOriginTrust.WEB.equals(channel))) {
            return PROVIDER_ERROR_REPLY;
        }
        return ErrorRendering.RICH.render(LlmErrorTemplates.forFailure(refusal.failure()));
    }

    /**
     * Result of {@link #handleLlmCallException}: either a terminal
     * {@link LoopOutcome} or an instruction to retry the current round
     * with rewritten messages (JCLAW-165 transcript-as-text fallback).
     */
    private record LlmCallExceptionOutcome(@Nullable LoopOutcome outcome, boolean retry,
                                           @Nullable ArrayList<ChatMessage> rewrittenMessages) {
        static LlmCallExceptionOutcome terminal(LoopOutcome outcome) {
            return new LlmCallExceptionOutcome(outcome, false, null);
        }

        static LlmCallExceptionOutcome retry(ArrayList<ChatMessage> rewritten) {
            return new LlmCallExceptionOutcome(null, true, rewritten);
        }

        /** The rewritten history of a retry outcome — the only state that carries one. */
        ArrayList<ChatMessage> retryMessages() { return Objects.requireNonNull(rewrittenMessages); }

        /** The outcome of a non-retry result — the only state that carries one. */
        LoopOutcome terminalOutcome() { return Objects.requireNonNull(outcome); }
    }

    /**
     * Map an exception thrown by the LLM call to a retry on rewritten messages, once per medium the provider refused
     * (JCLAW-165 transcript-as-text, JCLAW-216 captions) and then on a routed turn's next model, or to a terminal
     * failure {@link LoopOutcome}. An image refusal downgrades the uploaded images and the turn's tool images alike, as
     * either may be the one refused.
     */
    private static LlmCallExceptionOutcome handleLlmCallException(Exception e, Agent agent, Conversation conversation,
                                                                   TurnModel model,
                                                                   ArrayList<ChatMessage> currentMessages) {
        var primary = model.provider();
        var media = model.media();
        // JCLAW-165: provider-side audio-format rejection — fall back
        // to transcript-as-text and retry once. Only kicks in when the
        // request actually carried audio (audioBearers non-empty) and
        // we haven't already retried this turn.
        if (!media.audioDowngraded() && !media.audioBearers().isEmpty() && AudioRetryStrategy.isAudioFormatRejection(e)) {
            return afterAudioRefusal(e, agent, conversation, model, currentMessages);
        }
        // JCLAW-216: provider-side image-format rejection on a vision-capable
        // model — downgrade the image to a caption and retry once. The caption
        // is computed on demand (or a "description unavailable" note), so unlike
        // audio there's no "nothing to fall back to" failure branch.
        var toolPixels = !media.toolImages().downgraded() && media.toolImages().pixelsSent();
        if (!media.imagesDowngraded() && (!media.imageBearers().isEmpty() || toolPixels)
                && ImageRetryStrategy.isImageFormatRejection(e)) {
            media.imagesRefused();
            media.toolImages().downgrade();
            EventLogger.warn("llm", agent.name, null,
                    "Provider %s rejected image; retrying with caption-as-text".formatted(primary.config().name()));
            if (media.imageBearers().isEmpty()) return LlmCallExceptionOutcome.retry(new ArrayList<>(currentMessages));
            // Preserve the current audio state so a co-attached voice note that was
            // already downgraded isn't re-inflated to native input_audio by the rebuild.
            var rewritten = new ArrayList<>(VisionAudioAssembler.applyCaptionsForCapability(
                    currentMessages, media.imageBearers(), false, !media.sendsTranscripts(), media.access()));
            return LlmCallExceptionOutcome.retry(rewritten);
        }
        var handedOn = onNextModel(e, model, currentMessages);
        if (handedOn != null) return handedOn;
        EventLogger.error("llm", agent.name, null, "LLM call failed: %s".formatted(e.getMessage()));
        if (!media.audioBearers().isEmpty()) {
            AudioRetryStrategy.logAudioPassthroughOutcome(agent, conversation, primary, OUTCOME_ERROR,
                    AudioRetryStrategy.shortErrorTag(e), !media.sendsTranscripts(), media.sendsTranscripts());
        }
        if (!media.imageBearers().isEmpty()) {
            ImageRetryStrategy.logImagePassthroughOutcome(agent, conversation, primary, OUTCOME_ERROR,
                    AudioRetryStrategy.shortErrorTag(e), !media.sendsCaptions());
        }
        return LlmCallExceptionOutcome.terminal(LoopOutcome.failed(providerErrorReply(e, conversation),
                model.carryingEarlier(e)));
    }

    /**
     * {@link #handleLlmCallException} for a refused audio format: a retry with the transcripts or, with none to send, on a
     * routed turn's next model, which may take the audio itself, as a streamed turn's refusal goes to it.
     */
    private static LlmCallExceptionOutcome afterAudioRefusal(Exception e, Agent agent, Conversation conversation,
                                                             TurnModel model, ArrayList<ChatMessage> currentMessages) {
        var provider = model.provider();
        var media = model.media();
        var access = media.access();
        media.audioRefused();
        // Rewritten before the check: the rewrite waits for the Whisper job the upload started, which a quick
        // refusal usually comes back ahead of.
        var rewritten = VisionAudioAssembler.applyTranscriptsForCapability(currentMessages, media.audioBearers(),
                false, access);
        // With transcription off the agent's audio goes as a note, which nothing is missing for.
        if (!media.onlyFallbackHeard() && access.switches().transcription()
                && !AudioRetryStrategy.anyTranscriptAvailable(media.audioBearers())) {
            AudioRetryStrategy.logAudioPassthroughOutcome(agent, conversation, provider, OUTCOME_ERROR,
                    "no_transcript_after_rejection", true, true);
            var handedOn = onNextModel(e, model, currentMessages);
            if (handedOn != null) return handedOn;
            // No usable transcript means we'd just send fallback
            // notes — better to fail with a clear error than
            // ship a degraded prompt the user can't tell came
            // from a transcription failure.
            EventLogger.warn("llm", agent.name, null,
                    "Audio format rejected and no transcript available — failing turn");
            return LlmCallExceptionOutcome.terminal(new LoopOutcome(
                    "I'm sorry — the audio attachment couldn't be transcribed and the model rejected the audio format directly. Please try again."));
        }
        EventLogger.warn("llm", agent.name, null,
                "Provider %s rejected audio format; retrying with transcript-as-text"
                        .formatted(provider.config().name()));
        // The transcript rebuild puts each image part back, so a picture the turn sends as its caption goes back
        // to its caption.
        if (media.sendsCaptions()) {
            rewritten = VisionAudioAssembler.applyCaptionsForCapability(rewritten, media.imageBearers(), false, false,
                    access);
        }
        return LlmCallExceptionOutcome.retry(new ArrayList<>(rewritten));
    }

    /**
     * The retry of a call that failed by {@code e} on a routed turn's next model, or null when none takes it.
     * {@link #sendRound} has offered a refusal for length to that model already.
     */
    private static @Nullable LlmCallExceptionOutcome onNextModel(Exception e, TurnModel model,
                                                                 List<ChatMessage> messages) {
        if (!(e instanceof LlmProvider.LlmException) || overflowed(model.provider(), e)) return null;
        var rebuilt = model.promote(messages, e, null);
        return rebuilt == null ? null : LlmCallExceptionOutcome.retry(new ArrayList<>(rebuilt));
    }

    /**
     * Sync twin of {@link #recoverEmptyReply} (JCLAW-1203): a first reply that hit the output
     * cap with no content spent the budget reasoning, so retry with reasoning off, then on
     * the fallback model, before reporting the cut. A failing retry call is logged and
     * treated as empty rather than aborting the turn.
     */
    private static LoopOutcome recoverEmptySyncReply(Agent agent, Conversation conversation, TurnModel model,
                                                     List<ChatMessage> messages,
                                                     @Nullable List<ToolDef> tools, @Nullable String finishReason,
                                                     Runnable checkpoint) {
        EventLogger.warn("llm", agent.name, conversation.channelType,
                "Reply stopped with no content on the first call (finish_reason=%s) — retrying with reasoning off"
                        .formatted(finishReason));
        var answered = retrySyncSynthesis(agent, conversation, model, messages,
                sent -> withinBudget(sent, agent, conversation, model, tools), tools, ANSWER_NUDGE, checkpoint);
        return answered != null ? answered : new LoopOutcome("*[The model stopped before writing an answer. "
                + "Try again with thinking off or a larger output budget.]*", true);
    }

    /**
     * Sync twin of {@link #retryEmptyContinuation} (JCLAW-1199): a subagent runs on this path, and an
     * empty reply after tool calls would otherwise end its run COMPLETED with no answer.
     */
    @SuppressWarnings("java:S107") // the retry's request, what the log says of the empty reply, and the checkpoint
    private static LoopOutcome recoverEmptySyncContinuation(Agent agent, Conversation conversation, TurnModel model,
                                                            List<ChatMessage> messages,
                                                            @Nullable List<ToolDef> tools, int round,
                                                            @Nullable String finishReason, Runnable checkpoint) {
        EventLogger.warn("llm", agent.name, conversation.channelType,
                "Empty continuation after tool calls in round %d (finish_reason=%s) — retrying with synthesis nudge, reasoning off"
                        .formatted(round + 1, finishReason));
        var answered = retrySyncSynthesis(agent, conversation, model, messages,
                sent -> withinBudget(sent, agent, conversation, model, tools), tools, SYNTHESIS_NUDGE, checkpoint);
        return answered != null ? answered : new LoopOutcome("*[The model returned no synthesis after tool calls. "
                + "Tool results are in the conversation history above — try rephrasing your request or switching to a larger model.]*");
    }

    /**
     * The nudge with reasoning off on the turn's model, then on the fallback, or on a routed turn's next model; null when
     * every retry came back empty. {@code base} is what the retry sends of {@code messages} ahead of the nudge.
     * {@code checkpoint}, which throws once the turn was stopped, runs before each model's request is built and again once
     * the second model's is, as that build can wait a minute on a transcript.
     */
    @SuppressWarnings("java:S107") // the retry's request plus the checkpoint
    private static @Nullable LoopOutcome retrySyncSynthesis(Agent agent, Conversation conversation, TurnModel model,
                                                            List<ChatMessage> messages,
                                                            UnaryOperator<List<ChatMessage>> base,
                                                            @Nullable List<ToolDef> tools, String nudge,
                                                            Runnable checkpoint) {
        checkpoint.run();
        var primary = model.provider();
        var fallback = model.fallbackFor(messages, nudge, tools, false);
        // A timeout ends the primary's call at once when the model asked below can take it.
        var asked = synthesisRequest(agent, conversation, model, base.apply(messages), tools, nudge);
        var retry = syncRetry(agent, primary, model.modelId(), asked, tools, conversation.channelType,
                fallback != null && fallback.coversFor(primary) || model.canPromote());
        if (retry != null) return retry;
        checkpoint.run();
        LoopOutcome second = null;
        if (fallback != null) {
            EventLogger.warn("llm", agent.name, conversation.channelType,
                    "Synthesis retry also empty — retrying on fallback %s / %s"
                            .formatted(fallback.provider().config().name(), fallback.modelId()));
            var request = fallback.requestInPlaceOf(asked);
            checkpoint.run();
            if (request != null) {
                second = syncRetry(agent, fallback.provider(), fallback.modelId(), request, tools,
                        conversation.channelType, false);
            }
        } else {
            var rebuilt = model.promote(messages, NO_SYNTHESIS, null);
            checkpoint.run();
            if (rebuilt != null) {
                second = syncRetry(agent, model.provider(), model.modelId(),
                        synthesisRequest(agent, conversation, model, base.apply(rebuilt), tools, nudge), tools,
                        conversation.channelType, false);
            }
        }
        if (second != null) return second;
        EventLogger.warn("llm", agent.name, conversation.channelType,
                "Every synthesis retry returned empty content — emitting diagnostic fallback");
        return null;
    }

    /** {@code base} followed by {@code nudge}, for the turn's model with reasoning off. */
    private static LlmProvider.Fallback.Request synthesisRequest(Agent agent, Conversation conversation, TurnModel model,
                                                                 List<ChatMessage> base, @Nullable List<ToolDef> tools,
                                                                 String nudge) {
        var messages = withNote(base, nudge);
        return new LlmProvider.Fallback.Request(messages,
                ContextWindowManager.effectiveMaxTokens(agent, conversation, model.provider(), messages, tools), null);
    }

    /**
     * One reasoning-off retry on {@code provider}, {@code timeoutEndsCall} as {@link LlmProvider#chatStreamed} takes it;
     * null when it answered nothing or failed.
     */
    private static @Nullable LoopOutcome syncRetry(Agent agent, LlmProvider provider, String modelId,
                                                   LlmProvider.Fallback.Request request, @Nullable List<ToolDef> tools,
                                                   @Nullable String channel, boolean timeoutEndsCall) {
        try {
            var response = provider.chatStreamed(modelId, request.messages(), tools, request.maxTokens(),
                    request.thinkingMode(), channel, timeoutEndsCall);
            if (response == null || response.choices() == null || response.choices().isEmpty()) return null;
            var choice = response.choices().getFirst();
            var text = MessageHydrator.contentAsString(choice.message().content());
            if (text == null || text.isBlank()) return null;
            return new LoopOutcome(text, TruncationDiagnostics.isTruncationFinish(choice.finishReason()));
        } catch (Exception e) {
            EventLogger.warn("llm", agent.name, channel,
                    "Synthesis retry on %s failed: %s".formatted(provider.config().name(), e.getMessage()));
            return null;
        }
    }

    /**
     * Process a successful per-round {@link ChatResponse}: either return
     * a terminal {@link LoopOutcome} (no tool calls, truncation, or
     * yield) or execute the tool calls and return {@code null} so the
     * caller continues to the next round.
     */
    @SuppressWarnings("java:S107") // round-response dispatcher mirrors the loop's per-round state, its cancel checkpoint, the round frames and the turn flag
    private static @Nullable LoopOutcome handleSyncRoundResponse(
                                                       ChatResponse response, Agent agent,
                                                       Conversation conversation,
                                                       @Nullable Long conversationId, TurnModel model,
                                                       ArrayList<ChatMessage> currentMessages,
                                                       @Nullable List<ToolDef> tools,
                                                       AgentExecutionSink sink, int round,
                                                       Runnable checkpoint,
                                                       @Nullable RoundFrames frames,
                                                       @Nullable AtomicBoolean turnCancel) {
        var choice = response.choices().getFirst();
        var assistantMsg = choice.message();
        var assistantToolCalls = assistantMsg.toolCalls();

        // No tool calls — return the content. JCLAW-291: when finish_reason
        // signals truncation on this branch, the model ran out of output
        // budget mid-reply (the prompt-fills-window scenario). Carry the
        // flag up to the persist site so the chat UI can mark the row.
        if (assistantToolCalls == null || assistantToolCalls.isEmpty()) {
            if (TruncationDiagnostics.isTruncationFinish(choice.finishReason())) {
                TruncationDiagnostics.logEmptyToolCallsTruncation("callWithToolLoop", agent, conversation, model.provider(),
                        conversation.channelType, choice.finishReason(), currentMessages, tools);
                var text = MessageHydrator.contentAsString(assistantMsg.content());
                if (text == null || text.isBlank()) {
                    return recoverEmptySyncReply(agent, conversation, model, currentMessages, tools,
                            choice.finishReason(), checkpoint);
                }
                return new LoopOutcome(text, true);
            }
            var text = MessageHydrator.contentAsString(assistantMsg.content());
            if (round > 0 && text.isBlank()) {
                return recoverEmptySyncContinuation(agent, conversation, model, currentMessages, tools, round,
                        choice.finishReason(), checkpoint);
            }
            return new LoopOutcome(text);
        }

        // A second cut-off in the turn (max tokens hit mid-tool-call): its arguments are incomplete, so it is not run.
        if (TruncationDiagnostics.isTruncationFinish(choice.finishReason())) {
            EventLogger.warn("llm", agent.name, null,
                    "Response truncated (finish_reason=length) with pending tool calls — skipping execution of incomplete tool arguments");
            var content = assistantMsg.content() != null ? (String) assistantMsg.content()
                    : "I tried to use a tool but my response was too long and got cut off, so the tool call was not run.";
            return new LoopOutcome(content, true);
        }

        // Tool calls — execute (in parallel when multiple) and continue
        currentMessages.add(assistantMsg);
        int toolResultsAnchor = currentMessages.size();
        EventLogger.info("tool", agent.name, null,
                "Round %d: executing %d tool call(s)".formatted(round + 1, assistantToolCalls.size()));

        var yieldedOn = ParallelToolExecutor.executeToolsParallel(assistantToolCalls, agent, conversationId,
                currentMessages, frames == null ? null : frames.onStatus(), frames == null ? null : frames.onToolCall(),
                null, turnCancel, sink, offeredToolNames(tools), model.media().toolImages());
        try (var _ = killOnCancel(turnCancel, yieldedOn)) {
            // JCLAW-291: cooperative-cancel checkpoint between tool calls
            // and the next LLM round. If /subagent kill landed during the
            // tool-call batch, abort here rather than spending another
            // round on the now-stale plan.
            checkpoint.run();

            // JCLAW-273: detect a successful subagent_yield call and bail out of the
            // tool-call loop without continuing to the next LLM round. The runner
            // returns YIELDED_RESPONSE so the caller skips its final-assistant-message
            // persist; the parent's logical turn resumes later from
            // tools.SubagentSpawnTool#runAsyncAndAnnounce once the child terminates.
            // JCLAW-497: in a task fire subagent_yield block-awaits and returns the
            // child result inline (no sentinel), so this never triggers there.
            var yieldedRunIds = yieldedRunIds(currentMessages, toolResultsAnchor);
            if (!yieldedRunIds.isEmpty()) {
                EventLogger.info("tool", agent.name, null,
                        "Round %d: subagent_yield invoked — suspending parent turn".formatted(round + 1));
                return new LoopOutcome(AgentRunner.YIELDED_RESPONSE, false, yieldedRunIds);
            }
            return null;
        }
    }

    /**
     * JCLAW-273: whether this round's results (those at index {@code >= fromIndex})
     * include the {@link tools.SubagentYieldTool#YIELD_SENTINEL_PREFIX} marker that
     * {@code subagent_yield} returns on success, meaning the loop should exit without
     * emitting a final assistant reply. Only a result from {@code subagent_yield}
     * itself counts: a fetched page or a file read can begin with the same text (JF-166).
     *
     * @param currentMessages the per-turn message list, with tool-result
     *                        rows freshly appended
     * @param fromIndex       index into {@code currentMessages} marking the
     *                        start of this round's appended tool-result rows
     * @return true when a {@code subagent_yield} result of this round carries
     *         the yield sentinel prefix
     */
    // Visible (public) for ToolCallLoopRunnerEdgeCasesTest in the default package
    public static boolean yieldRequestedInLastRound(List<ChatMessage> currentMessages, int fromIndex) {
        return !yieldSentinels(currentMessages, fromIndex).isEmpty();
    }

    /**
     * The run each of this round's yield sentinels names, read from its
     * {@link SubagentYieldTool#PARAM_RUN_ID}, in call order; empty when the round did not yield.
     */
    public static List<Long> yieldedRunIds(List<ChatMessage> currentMessages, int fromIndex) {
        return yieldSentinels(currentMessages, fromIndex).stream().map(ToolCallLoopRunner::sentinelRunId).toList();
    }

    /** The run a {@code subagent_yield} result suspended the turn on, read from its sentinel; null for any other result. */
    static @Nullable Long yieldedRunId(@Nullable String toolName, @Nullable String result) {
        return isYieldSentinel(toolName, result) ? sentinelRunId(Objects.requireNonNull(result)) : null;
    }

    private static boolean isYieldSentinel(@Nullable String toolName, @Nullable Object content) {
        return SubagentYieldTool.TOOL_NAME.equals(toolName) && content instanceof String s
                && s.startsWith(SubagentYieldTool.YIELD_SENTINEL_PREFIX);
    }

    private static long sentinelRunId(String sentinel) {
        return JsonParser.parseString(sentinel).getAsJsonObject().get(SubagentYieldTool.PARAM_RUN_ID).getAsLong();
    }

    private static List<String> yieldSentinels(List<ChatMessage> currentMessages, int fromIndex) {
        var sentinels = new ArrayList<String>();
        for (int i = fromIndex; i < currentMessages.size(); i++) {
            var m = currentMessages.get(i);
            if (m != null && MessageRole.TOOL.value.equals(m.role()) && isYieldSentinel(m.toolName(), m.content())) {
                sentinels.add((String) m.content());
            }
        }
        return sentinels;
    }

    /**
     * JF-219: from the round whose {@code subagent_yield} calls suspended the turn on {@code yieldedOn} until the turn
     * lets go of its conversation, a cancel of the turn's flag, by a stop or any other cancel, kills those runs, at once
     * when the flag is already set: each one's end would otherwise wake the stopped conversation and reply into it.
     * Killed as a sync spawn's child is when its parent turn stops, a run announces nothing and resumes nothing.
     */
    @MustBeClosed
    static TurnCancellation.Registration killOnCancel(@Nullable AtomicBoolean cancelled, List<Long> yieldedOn) {
        if (cancelled == null || yieldedOn.isEmpty()) return TurnCancellation.Registration.none();
        return TurnCancellation.register(cancelled, () -> {
            for (var runId : yieldedOn) SubagentRegistry.kill(runId, SubagentSpawnTool.PARENT_STOPPED_REASON);
        });
    }

    /**
     * Stable per-turn state for the streaming tool-call recursion
     * ({@link #handleToolCallsStreaming} and its {@link #retryEmptyContinuation}
     * helper). Every field is invariant across the recursion; only the
     * genuinely-varying {@code messages}, {@code toolCalls}, {@code priorContent},
     * and {@code round} stay as method parameters. Mirrors the
     * {@code ParallelToolExecutor.DispatchContext} record pattern.
     *
     * <p>{@code collectedImages} is the JCLAW-104 turn-scope image accumulator —
     * the SAME list threads through every recursion level so images captured in an
     * early round still reach the final {@code buildImagePrefix} call. {@code cutOffResent}
     * (set once the turn has sent a cut-off tool call again) and {@code model} (which serves the
     * turn, with its overflow budget, its one audio and one image downgrade, and the images the
     * turn's tools returned) are turn-scoped the same way, shared with round 1.
     */
    // Visible (public) for ToolCallLoopRunnerStreamingTest in the default package
    public record StreamingTurnContext(Agent agent, Conversation conversation,
                                       @Nullable Long conversationId,
                                       @Nullable List<ToolDef> tools, TurnModel model,
                                       AgentRunner.StreamingCallbacks cb,
                                       AtomicBoolean isCancelled, LatencyTrace trace,
                                       LlmProvider.TurnUsage turnUsage, List<String> collectedImages,
                                       @Nullable String channelType, AgentExecutionSink sink,
                                       AtomicBoolean cutOffResent) {

        /** A context for a turn that has not yet sent a cut-off tool call again, and has no media to downgrade. */
        @SuppressWarnings("java:S107") // the record's components, the model as its parts
        public StreamingTurnContext(Agent agent, Conversation conversation, @Nullable Long conversationId,
                                    @Nullable List<ToolDef> tools, LlmProvider provider,
                                    LlmProvider.@Nullable Fallback fallback,
                                    AgentRunner.StreamingCallbacks cb, @Nullable String thinkingMode,
                                    AtomicBoolean isCancelled, LatencyTrace trace,
                                    LlmProvider.TurnUsage turnUsage, List<String> collectedImages,
                                    @Nullable String channelType, AgentExecutionSink sink,
                                    ContextWindowManager.OverflowBudget overflow) {
            this(agent, conversation, conversationId, tools,
                    new TurnModel(agent, conversation, provider, thinkingMode, fallback, overflow,
                            StreamedMediaRetry.none(MediaAccess.forTurn(agent, tools)), null, 0, turnUsage),
                    cb, isCancelled, trace, turnUsage, collectedImages, channelType, sink, new AtomicBoolean());
        }

        /** A context for a turn with no overflow budget yet. */
        @SuppressWarnings("java:S107") // the other constructor's, less the budget
        public StreamingTurnContext(Agent agent, Conversation conversation, @Nullable Long conversationId,
                                    @Nullable List<ToolDef> tools, LlmProvider provider,
                                    LlmProvider.@Nullable Fallback fallback,
                                    AgentRunner.StreamingCallbacks cb, @Nullable String thinkingMode,
                                    AtomicBoolean isCancelled, LatencyTrace trace,
                                    LlmProvider.TurnUsage turnUsage, List<String> collectedImages,
                                    @Nullable String channelType, AgentExecutionSink sink) {
            this(agent, conversation, conversationId, tools, provider, fallback, cb, thinkingMode, isCancelled,
                    trace, turnUsage, collectedImages, channelType, sink, new ContextWindowManager.OverflowBudget());
        }

        LlmProvider provider() {
            return model.provider();
        }

        StreamedMediaRetry media() {
            return model.media();
        }
    }

    static LoopOutcome handleToolCallsStreaming(StreamingTurnContext ctx, List<ChatMessage> messages,
                                                List<ToolCall> toolCalls, String priorContent, int round) {
        return handleToolCallsStreaming(ctx, messages, toolCalls, priorContent, null, round, AgentRunner.maxToolRounds());
    }

    /** {@link #handleToolCallsStreaming} with the round cap passed in, so a test need not change the shared config key. */
    static LoopOutcome handleToolCallsStreaming(StreamingTurnContext ctx, List<ChatMessage> messages,
                                                List<ToolCall> toolCalls, String priorContent, int round, int maxRounds) {
        return handleToolCallsStreaming(ctx, messages, toolCalls, priorContent, null, round, maxRounds);
    }

    /**
     * {@link #handleToolCallsStreaming} for a reply its provider also returned as {@code providerContent}, which rides on
     * the round's assistant message so that provider is sent its reply back unchanged (JF-1464).
     */
    static LoopOutcome handleToolCallsStreaming(StreamingTurnContext ctx, List<ChatMessage> messages,
                                                List<ToolCall> toolCalls, String priorContent,
                                                @Nullable ProviderContent providerContent, int round, int maxRounds) {
        if (ctx.isCancelled().get()) return cancelled(ctx, priorContent, round);
        if (round >= maxRounds) return closeStreamAtRoundCap(ctx, messages, priorContent, round);
        EventLogger.info("tool", ctx.agent().name, null,
                "Streaming round %d: executing %d tool call(s)".formatted(round + 1, toolCalls.size()));

        var currentMessages = new ArrayList<>(messages);
        currentMessages.add(ChatMessage.assistant(priorContent, toolCalls, providerContent));

        int streamingToolResultsAnchor = currentMessages.size();
        var toolRoundStartNs = System.nanoTime();
        var yieldedOn = ParallelToolExecutor.executeToolsParallel(toolCalls, ctx.agent(), ctx.conversationId(),
                currentMessages, ctx.cb().onStatus(), ctx.cb().onToolCall(), ctx.collectedImages(), ctx.isCancelled(),
                ctx.sink(), offeredToolNames(ctx.tools()), ctx.media().toolImages());
        ctx.trace().addToolRound((System.nanoTime() - toolRoundStartNs) / 1_000_000L);

        try (var _ = killOnCancel(ctx.isCancelled(), yieldedOn)) {
            // JCLAW-291: the next round's cooperative-cancel checkpoint and heartbeat, as the sync loop's. Ahead of the
            // turn's flag, which a kill during the tools also sets (ParallelToolExecutor.forwardKill): the turn ends
            // killed, not as an operator's stop.
            AgentRunner.checkSubagentCancel(ctx.conversation());
            if (ctx.isCancelled().get()) return cancelled(ctx, priorContent, round);

            // JCLAW-273: subagent_yield detected in this round — exit the
            // streaming loop without continuing to the next LLM round and
            // without emitting a final assistant payload. Returning the
            // YIELDED_RESPONSE sentinel lets streamLlmLoop short-circuit its
            // persistence + terminal-callback path; the parent's logical turn
            // resumes later from tools.SubagentSpawnTool#runAsyncAndAnnounce.
            if (yieldRequestedInLastRound(currentMessages, streamingToolResultsAnchor)) {
                EventLogger.info("tool", ctx.agent().name, null,
                        "Streaming round %d: subagent_yield invoked — suspending parent turn"
                                .formatted(round + 1));
                return new LoopOutcome(AgentRunner.YIELDED_RESPONSE, false, yieldedOn);
            }
        }

        SteerJoin.join(ctx.conversationId(), ctx.isCancelled(), ctx.sink(), currentMessages, ctx.cb().onStatus());
        ctx.cb().onStatus().accept("Processing results (round %d)...".formatted(round + 1));
        EventLogger.info("llm", ctx.agent().name, null,
                "Streaming round %d: continuing LLM call after tool results".formatted(round + 1));

        LlmProvider.StreamAccumulator accumulator = null;
        try {
            var sent = streamContinuationSettled(ctx, currentMessages, CheckListTool::staleNote);
            if (sent != null) sent = resendCutOffStream(ctx, sent, round);
            if (sent != null) {
                currentMessages = new ArrayList<>(sent.messages());
                accumulator = sent.accumulator();
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        if (accumulator == null) return cancelled(ctx, priorContent, round);
        if (accumulator.error() != null) throw ctx.model().carryingEarlier(continuationFailure(accumulator.error()));

        // A second cut-off in the turn: the tool arguments are an incomplete JSON fragment, so the call is
        // not run and the reader is told why.
        if (isCutOffToolCall(accumulator)) {
            return new LoopOutcome(handleTruncatedToolCallAccumulator(accumulator, ctx.agent(), ctx.cb(), round), true);
        }

        // Recursively handle if more tool calls. JCLAW-104: pass the SAME
        // collectedImages through so images from this round accumulate into
        // the deeper round's final buildImagePrefix call. channelType threads
        // through too so buildDownloadSuffix can stay channel-aware.
        if (!accumulator.toolCalls().isEmpty()) {
            return handleToolCallsStreaming(ctx, currentMessages, accumulator.toolCalls(), accumulator.content(),
                    accumulator.providerContent(), round + 1, maxRounds);
        }

        // Some models (especially smaller/distilled ones) occasionally return zero tokens
        // on the continue-after-tool-results turn, treating the tool output as self-explanatory
        // even when the user clearly wants synthesis. Retry once with an explicit synthesis
        // nudge before giving up and emitting a diagnostic fallback.
        if (accumulator.content() == null || accumulator.content().isBlank()) {
            return retryEmptyContinuation(ctx, round, currentMessages, priorContent, accumulator);
        }

        boolean truncated = TruncationDiagnostics.isTruncationFinish(accumulator.finishReason());
        if (truncated) {
            TruncationDiagnostics.logEmptyToolCallsTruncation("handleToolCallsStreaming", ctx.agent(), ctx.conversation(),
                    ctx.provider(), ctx.channelType(), accumulator.finishReason(), currentMessages, ctx.tools());
        }
        return new LoopOutcome(withImages(ctx, accumulator.content()), truncated);
    }

    /**
     * A continuation call that failed ends the turn through onError, as a failed round 1 does, rather than reaching the
     * empty-reply nudge: that retry resends the request the provider just refused. The sync loop likewise ends the turn
     * there, on its saved error reply.
     */
    private static RuntimeException continuationFailure(Exception error) {
        SubscriptionUsage.noteFailure(error);
        return error instanceof RuntimeException failure ? failure
                : new LlmProvider.LlmException("Streamed continuation failed: " + error.getMessage(), error);
    }

    /**
     * The continuation on {@code messages}, each call followed by {@code note} of what it sends: sent again with captions
     * or transcripts when the provider refused its media ({@link StreamedMediaRetry}), and in a routed turn on the next
     * model when this one failed before any output ({@link TurnModel#promote}). A refusal for length whose next model
     * could not be sent the request gets the turn's overflow recovery instead. Returns the last call with the messages it
     * sent, or null when the turn was canceled while waiting.
     */
    private static StreamedMediaRetry.@Nullable Sent streamContinuationSettled(
            StreamingTurnContext ctx, List<ChatMessage> messages,
            Function<List<ChatMessage>, @Nullable String> note) throws InterruptedException {
        var model = ctx.model();
        var sending = messages;
        while (true) {
            var first = streamContinuation(ctx, sending, note.apply(sending));
            if (first == null) return null;
            var sent = ctx.media().settle(ctx.agent(), ctx.conversation(), ctx.provider(), false, sending, first,
                    rewritten -> streamContinuation(ctx, rewritten, note.apply(rewritten)));
            if (sent == null) return null;
            var failure = sent.accumulator().error();
            if (failure == null || !model.handsOver(sent.accumulator())) return sent;
            SubscriptionUsage.noteFailure(failure);
            var rebuilt = model.promote(sent.messages(), failure, ctx.cb().onStatus());
            // The build can wait a minute on a transcript, and a stop since sends nothing more.
            if (CancellationManager.checkCancelled(ctx.isCancelled(), ctx.agent(), null, ctx.cb())) return null;
            if (rebuilt == null) return resentShorter(ctx, sent, note.apply(sent.messages()));
            sending = rebuilt;
        }
    }

    /**
     * {@code failed}, a routed turn's call whose next model could not be sent its request, after the turn's overflow
     * recovery when it was refused for length; any other failure stands. Null when the turn was canceled while waiting.
     */
    private static StreamedMediaRetry.@Nullable Sent resentShorter(StreamingTurnContext ctx, StreamedMediaRetry.Sent failed,
                                                                   @Nullable String note) throws InterruptedException {
        if (!overflowed(ctx.provider(), failed.accumulator())) return failed;
        var model = ctx.model();
        var view = sendView(failed.messages(), ctx.agent(), ctx.conversation(), ctx.provider(), ctx.tools(),
                model.overflow(), model.images());
        var settled = settledOnTurnsModel(ctx, view, note, null, failed.accumulator());
        return settled == null ? null : new StreamedMediaRetry.Sent(settled, failed.messages());
    }

    private static LoopOutcome cancelled(StreamingTurnContext ctx, String priorContent, int round) {
        return new LoopOutcome(CancellationManager.cancelledReturn(priorContent, ctx.collectedImages(),
                ctx.channelType(), ctx.cb(), ctx.agent(), round));
    }

    /**
     * One streamed call on {@code messages} after tool results or a cut-off, followed by {@code note} when
     * there is one: the round's view with the turn's tool images, the turn's failover and overflow recovery, and
     * its usage folded into the turn's whatever it resolves to (JCLAW-76). Null when the turn was canceled while
     * waiting. A context-window refusal the recovery cannot clear is thrown, so the turn ends through onError and
     * each transport renders it for its own reader; any other failed call is returned to the caller, as is, neither
     * recovered nor counted, one that hands a routed turn to its next model.
     */
    private static LlmProvider.@Nullable StreamAccumulator streamContinuation(StreamingTurnContext ctx,
                                                                               List<ChatMessage> messages,
                                                                               @Nullable String note)
            throws InterruptedException {
        var model = ctx.model();
        var images = model.images();
        var view = sendView(messages, ctx.agent(), ctx.conversation(), ctx.provider(), ctx.tools(), model.overflow(),
                images);
        // JCLAW-1184: secondary-aware like round 1, so a breaker that opened between rounds
        // routes the continuation instead of erroring the turn.
        var fallback = model.fallbackFor(messages, note, ctx.tools(), true);
        var accumulator = streamOnTurnsModel(ctx, withNote(images.apply(view), note), fallback);
        if (!CancellationManager.awaitAccumulatorOrCancel(accumulator, ctx.isCancelled(), ctx.agent(), null, ctx.cb())) {
            return null;
        }
        return model.handsOver(accumulator) ? accumulator : settledOnTurnsModel(ctx, view, note, fallback, accumulator);
    }

    /**
     * What {@code call}, a continuation that sent {@code view} and stays on the turn's model, came to: itself, or the
     * last call of its overflow recovery, counted into the turn's usage. Null when the turn was canceled while waiting.
     */
    private static LlmProvider.@Nullable StreamAccumulator settledOnTurnsModel(StreamingTurnContext ctx,
                                                                               List<ChatMessage> view,
                                                                               @Nullable String note,
                                                                               LlmProvider.@Nullable Fallback fallback,
                                                                               LlmProvider.StreamAccumulator call)
            throws InterruptedException {
        var settled = call;
        if (overflowed(ctx.provider(), call)) {
            settled = recoverOverflowedStream(ctx, view, note, fallback, call);
            if (settled == null) return null;
            // A later call took the place of this failure, which continuationFailure would otherwise note, as round 1
            // notes its own before its recovery.
            var superseded = call.error();
            if (settled != call && superseded != null) SubscriptionUsage.noteFailure(superseded);
            var refusal = refusedForLength(settled);
            if (refusal != null) throw ctx.model().carryingEarlier(refusal);
        }
        UsageMetricsBuilder.addRoundAndReport(ctx.turnUsage(), settled, ctx.cb());
        return settled;
    }

    /** {@code request} on the turn's model, its max_tokens sized to it, as the tool loop's growing history tightens it. */
    private static LlmProvider.StreamAccumulator streamOnTurnsModel(StreamingTurnContext ctx, List<ChatMessage> request,
                                                                    LlmProvider.@Nullable Fallback fallback) {
        var maxTokens = ContextWindowManager.effectiveMaxTokens(ctx.agent(), ctx.conversation(), ctx.provider(), request,
                ctx.tools());
        return ctx.model().stream(request, ctx.tools(), maxTokens, fallback, ctx.cb(), ctx.channelType());
    }

    /**
     * The turn's one resend of a streamed call that {@link #isCutOffToolCall(LlmProvider.StreamAccumulator)
     * stopped at the output limit while writing a tool call}: its messages followed by
     * {@link #CUT_OFF_NUDGE}, leaving them as they were. Returns {@code sent} unchanged when its call was
     * not cut off or the turn already resent once, else the resend, or null when the turn was canceled while
     * waiting.
     */
    static StreamedMediaRetry.@Nullable Sent resendCutOffStream(StreamingTurnContext ctx, StreamedMediaRetry.Sent sent,
                                                                int round) throws InterruptedException {
        var acc = sent.accumulator();
        if (!isCutOffToolCall(acc) || !ctx.cutOffResent().compareAndSet(false, true)) return sent;
        // The sync loop resends from the top of the round, through its checkpoint.
        AgentRunner.checkSubagentCancel(ctx.conversation());
        logCutOffResend(ctx.agent(), ctx.channelType(), acc.finishReason(), round);
        ctx.cb().onStatus().accept(CUT_OFF_STATUS);
        return streamContinuationSettled(ctx, sent.messages(), _ -> CUT_OFF_NUDGE);
    }

    /**
     * The context-length refusal that ended {@code acc} before it produced any output, else null.
     * Once output has reached the reader, a resend would repeat it.
     */
    static LlmProvider.@Nullable LlmException refusedForLength(LlmProvider.StreamAccumulator acc) {
        return acc.deltaSent() ? null : ContextWindowManager.contextWindowRefusal(acc.error());
    }

    /**
     * Whether {@code acc} ended, before any output reached the reader, in a failure the turn's one smaller resend to
     * {@code primary} answers ({@link #overflowed(LlmProvider, Throwable)}).
     */
    static boolean overflowed(LlmProvider primary, LlmProvider.StreamAccumulator acc) {
        return !acc.deltaSent() && overflowed(primary, acc.error());
    }

    /**
     * Whether {@code failure} is a refusal for length, or a fallback's failure for another reason that carries
     * {@code primary}'s refusal for length: the fallback being down, out of credit or refusing the request leaves the
     * primary's window the one to fit, and the smaller resend to it the likeliest answer.
     */
    private static boolean overflowed(LlmProvider primary, @Nullable Throwable failure) {
        return ContextWindowManager.contextWindowRefusal(failure) != null
                || ContextWindowManager.refusalBy(primary, failure) != null;
    }

    /**
     * Recovery for a stream that {@link #overflowed(LlmProvider, LlmProvider.StreamAccumulator) overflowed}, whose call
     * has already taken the primary's refusal to the fallback, when there is one. If that failover sent nothing, the
     * untrimmed list goes to the fallback first; then, while still refused, or when the fallback failed for another
     * reason before any output, the list trimmed to the turn's overflow budget, once per turn, goes to the primary and,
     * when it refuses that too, {@code fallback} is asked again, as the sync path does. Returns the last attempt, which
     * may be refused or failed still, {@code refused} itself when no call was made, as when the trim found nothing to
     * drop, or null when the turn was canceled while waiting.
     */
    static LlmProvider.@Nullable StreamAccumulator recoverOverflowedStream(StreamingTurnContext ctx,
                                                                         List<ChatMessage> sent,
                                                                         LlmProvider.@Nullable Fallback fallback,
                                                                         LlmProvider.StreamAccumulator refused)
            throws InterruptedException {
        return recoverOverflowedStream(ctx, sent, null, fallback, refused);
    }

    /**
     * {@link #recoverOverflowedStream} for a call that sent {@code view} with the turn's tool images, followed by
     * {@code note}. Only {@code view} is trimmed: the trim would keep the note, or an image's message, as the turn's
     * question in place of the real one. The trim counts the tool images, and the resend carries them as captions only
     * when the pictures do not fit.
     */
    private static LlmProvider.@Nullable StreamAccumulator recoverOverflowedStream(StreamingTurnContext ctx,
                                                                                  List<ChatMessage> view,
                                                                                  @Nullable String note,
                                                                                  LlmProvider.@Nullable Fallback fallback,
                                                                                  LlmProvider.StreamAccumulator refused)
            throws InterruptedException {
        if (!overflowed(ctx.provider(), refused)) return refused;
        var overflow = ctx.model().overflow();
        var images = ctx.model().images();
        var sent = withNote(images.apply(view), note);
        var attempt = onFallbackIfPrimaryRefused(ctx, fallback, sent, refused);
        if (attempt == null) return null;
        // The fallback asked alone carries no refusal of the primary's, which refused holds, so its failure before any
        // output leaves the resend to the primary as well.
        if (attempt != refused && (attempt.error() == null || attempt.deltaSent())) return attempt;
        // The resend goes to the primary, so the primary's refusal sizes it. That refusal is on refused, behind the
        // fallback's failure when the call failed over itself; the attempt above ran on the fallback alone.
        var sizedBy = ContextWindowManager.refusalBy(ctx.provider(), refused.error());
        // The prologue's sink binding has ended, so the trim's count reaches the chat through this turn's status frames.
        var trimmed = ScopedValue.where(CompactionProgress.SINK, ctx.cb().onStatus()).call(() ->
                overflow.trimForRetry(view, ctx.agent(), ctx.conversation(), ctx.provider(), ctx.tools(), images,
                        sizedBy));
        if (trimmed == null) return attempt;
        // Its caller notes refused's failure; the fallback asked alone failed here, where only the resend sees it.
        var failed = attempt.error();
        if (attempt != refused && failed != null) SubscriptionUsage.noteFailure(failed);
        ctx.model().noteFallbackRefusal(failed);
        logFallbackFailure(ctx.agent(), ctx.channelType(), ctx.provider(), fallback, failed);
        var resend = withNote(images.apply(trimmed), note);
        logOverflowRetry(ctx.agent(), ctx.channelType(), sent, resend);
        var retry = streamOnTurnsModel(ctx, resend, fallback);
        if (!CancellationManager.awaitAccumulatorOrCancel(retry, ctx.isCancelled(), ctx.agent(),
                ctx.channelType(), ctx.cb())) return null;
        return onFallbackIfPrimaryRefused(ctx, fallback, resend, retry);
    }

    /**
     * {@code acc}, unless it ended in the primary's refusal for length while the agent's fallback is on another
     * provider: then the fallback's own request in place of {@code messages}, or null when the turn was canceled while
     * waiting, or {@code acc} when that request cannot be built. The call takes that refusal to the fallback itself and
     * ends in the fallback's failure, so it ends in the primary's only when that failover sent nothing, as when the
     * fallback's request could not be built ({@link LlmProvider.Fallback#requestInPlaceOf}). The request is built once
     * more here, so the fallback is asked only when the first build failed for a passing cause, such as a database error.
     */
    private static LlmProvider.@Nullable StreamAccumulator onFallbackIfPrimaryRefused(StreamingTurnContext ctx,
                                                                                     LlmProvider.@Nullable Fallback fallback,
                                                                                     List<ChatMessage> messages,
                                                                                     LlmProvider.StreamAccumulator acc)
            throws InterruptedException {
        var refusal = refusedForLength(acc);
        var failure = refusal != null ? refusal.failure() : null;
        if (failure == null || fallback == null || !fallback.coversFor(ctx.provider())
                || !failure.provider().equals(ctx.provider().config().name())) {
            return acc;
        }
        EventLogger.warn("llm", ctx.agent().name, ctx.channelType(),
                "Failing over from %s to %s / %s: the request is longer than the context window"
                        .formatted(failure.provider(), fallback.provider().config().name(), fallback.modelId()));
        var request = fallback.requestInPlaceOf(new LlmProvider.Fallback.Request(messages, null, null));
        if (request == null) return acc;
        var attempt = streamOnFallback(ctx, fallback, request, ctx.tools());
        if (!CancellationManager.awaitAccumulatorOrCancel(attempt, ctx.isCancelled(), ctx.agent(),
                ctx.channelType(), ctx.cb())) return null;
        return attempt;
    }

    private static LlmProvider.StreamAccumulator streamOnFallback(StreamingTurnContext ctx, LlmProvider.Fallback fallback,
                                                                  LlmProvider.Fallback.Request request,
                                                                  @Nullable List<ToolDef> tools) {
        return StreamedCall.start(fallback.provider(), null, fallback.modelId(), request.messages(), tools,
                ctx.cb().onToken(), ctx.cb().onReasoning(), request.maxTokens(), request.thinkingMode(),
                ctx.channelType());
    }

    /**
     * Streaming-side counterpart to the sync truncation guard: report the
     * incomplete tool-call to the user via {@code cb.onToken} and return
     * the LoopOutcome content. Used when {@code finish_reason=length}
     * with non-empty {@code toolCalls} (the model ran out of output
     * budget mid-arguments-JSON) and the turn has already resent once.
     */
    private static String handleTruncatedToolCallAccumulator(LlmProvider.StreamAccumulator accumulator,
                                                              Agent agent,
                                                              AgentRunner.StreamingCallbacks cb,
                                                              int round) {
        EventLogger.warn("tool", agent.name, null,
                "Response truncated (finish_reason=%s) with pending tool calls in round %d — skipping execution of incomplete tool arguments"
                        .formatted(accumulator.finishReason(), round + 1));
        var truncMsg = accumulator.content() != null && !accumulator.content().isEmpty()
                ? accumulator.content() + "\n\n*[Response was truncated before the next tool call could complete. Try breaking the task into smaller steps.]*"
                : "I tried to use a tool but the response exceeded the token limit before the tool arguments finished. Try breaking the task into smaller steps — for example, write large files in multiple append operations instead of one big write.";
        cb.onToken().accept(accumulator.content() != null && !accumulator.content().isEmpty()
                ? "\n\n*[Response was truncated before the next tool call could complete.]*"
                : truncMsg);
        return truncMsg;
    }

    private static final String SYNTHESIS_NUDGE =
            "Synthesize the final response for me now using the tool results above. "
                    + "Do not call any more tools. Write the full answer as markdown.";
    /** Chars of reasoning quoted when the model reasoned but never answered. */
    private static final int REASONING_TAIL_CHARS = 240;

    /** Nudge for a first call that stopped with no content: there are no tool results to point at. */
    private static final String ANSWER_NUDGE = "Write the full answer now as markdown. Keep any reasoning brief.";

    /** Nudge for the closing call of a turn that used every tool round; the call is offered no tools. */
    private static final String CLOSING_NUDGE = "You have used every tool round this turn allows, so no more tools can run. "
            + "Tell me what you did, what is left to do, and anything I need to decide. Write it as markdown.";

    /** Follows a closing answer, so the reader knows the work stopped short. */
    private static final String ROUND_CAP_NOTE = "\n\n*[This turn stopped at the tool-round limit.]*";

    /**
     * Sent once per turn after a response stopped at the output limit mid tool call. Raising the limit is no
     * remedy: {@link ContextWindowManager#effectiveMaxTokens} already asks for the model's own maximum. It goes
     * with the resend only: in the turn's history, the overflow trim and {@link ToolResultPruner} would take it
     * for the turn's question.
     */
    private static final String CUT_OFF_NUDGE = "Your last response stopped at the output limit while it was "
            + "writing a tool call, so the call was not run. Split its content across smaller calls: for example, "
            + "writeFile with the first part, then appendFile for each further part.";

    private static final String CUT_OFF_STATUS = "Asking the model to split a tool call cut off at the output limit...";

    private static final String SYNTHESIS_STATUS = "Synthesizing response (retry)...";
    private static final String FALLBACK_SYNTHESIS_STATUS = "Synthesizing response (fallback model)...";

    /** Outcome of the synthesis retries: the content that answered, the canceled-turn reply, or neither. */
    record SynthesisRecovery(@Nullable String content, boolean truncated, @Nullable String cancelled) {
        static final SynthesisRecovery EMPTY = new SynthesisRecovery(null, false, null);
        static SynthesisRecovery answered(String content, @Nullable String finishReason) {
            return new SynthesisRecovery(content, TruncationDiagnostics.isTruncationFinish(finishReason), null);
        }
        static SynthesisRecovery cancelledWith(String reply) { return new SynthesisRecovery(null, false, reply); }
    }

    /**
     * Recover from an empty continuation (JCLAW-1199) through {@link #retrySynthesis}, then
     * emit a labeled diagnostic. The usual shape is a reasoning-capable model spending its
     * whole output budget thinking and stopping mid-thought before any content.
     */
    private static LoopOutcome retryEmptyContinuation(StreamingTurnContext ctx, int round,
                                                      ArrayList<ChatMessage> currentMessages, String priorContent,
                                                      LlmProvider.StreamAccumulator empty) {
        EventLogger.warn("llm", ctx.agent().name, null,
                "Empty continuation after tool calls in round %d (%s) — retrying with synthesis nudge, reasoning off"
                        .formatted(round + 1, describeEmpty(empty)));
        var recovery = retrySynthesis(ctx, currentMessages, sent -> withinBudget(ctx, sent), ctx.tools(), SYNTHESIS_NUDGE,
                SYNTHESIS_STATUS, priorContent, round);
        if (recovery.cancelled() != null) return new LoopOutcome(recovery.cancelled());
        if (recovery.content() != null) return new LoopOutcome(withImages(ctx, recovery.content()), recovery.truncated());

        // No LLM content to dedupe against — prepend every collected image unchanged.
        var fallbackPrefix = ctx.collectedImages().isEmpty() ? ""
                : String.join("\n\n", ctx.collectedImages()) + "\n\n";
        var fallbackSuffix = MessageDeduplicator.buildDownloadSuffix(ctx.collectedImages(), "", ctx.channelType());
        var tail = reasoningTail(ctx.turnUsage().reasoningText());
        var fallbackText = fallbackPrefix
                + "*[The model returned no synthesis after tool calls"
                + (tail.isEmpty() ? "" : " — its reasoning ended with: \u201c" + tail + "\u201d")
                + ". Tool results are in the conversation history above — try rephrasing your request or switching to a larger model.]*"
                + fallbackSuffix;
        ctx.cb().onToken().accept(fallbackText);
        return new LoopOutcome(fallbackText);
    }

    /**
     * The reply of a streamed turn that used every tool round: the model's closing answer from one
     * more call offered no tools, else {@link #ROUND_CAP_REPLY}. {@code messages} ends with the last
     * results; the tool calls that reached the cap are neither run nor sent. A request steered during
     * the call that reached the cap joins the closing call, as the sync loop's does.
     */
    private static LoopOutcome closeStreamAtRoundCap(StreamingTurnContext ctx, List<ChatMessage> messages,
                                                     String priorContent, int round) {
        logRoundCap(ctx.agent(), ctx.channelType(), round);
        var closing = new ArrayList<>(messages);
        SteerJoin.join(ctx.conversationId(), ctx.isCancelled(), ctx.sink(), closing, ctx.cb().onStatus());
        var recovery = retrySynthesis(ctx, closing,
                sent -> closingView(sent, ctx.agent(), ctx.conversation(), ctx.model()), null, CLOSING_NUDGE,
                "Writing a closing answer (tool-round limit reached)...", priorContent, round);
        if (recovery.cancelled() != null) return new LoopOutcome(recovery.cancelled());
        if (recovery.content() == null) return new LoopOutcome(ROUND_CAP_REPLY);
        ctx.cb().onToken().accept(ROUND_CAP_NOTE);
        return new LoopOutcome(withImages(ctx, recovery.content() + ROUND_CAP_NOTE), recovery.truncated());
    }

    /**
     * A first call that stopped with no content (JCLAW-1203): the same retries as an empty
     * continuation, with a nudge that does not point at tool results.
     */
    static SynthesisRecovery recoverEmptyReply(StreamingTurnContext ctx, List<ChatMessage> messages,
                                               LlmProvider.StreamAccumulator empty) {
        EventLogger.warn("llm", ctx.agent().name, ctx.channelType(),
                "Reply stopped with no content on the first call (%s) — retrying with reasoning off"
                        .formatted(describeEmpty(empty)));
        return retrySynthesis(ctx, messages, sent -> withinBudget(ctx, sent), ctx.tools(), ANSWER_NUDGE, SYNTHESIS_STATUS,
                "", 0);
    }

    private static List<ChatMessage> withinBudget(StreamingTurnContext ctx, List<ChatMessage> messages) {
        return withinBudget(messages, ctx.agent(), ctx.conversation(), ctx.model(), ctx.tools());
    }

    /** What the reader sees when every retry of a first call came back empty. */
    static String emptyReplyDiagnostic(StreamingTurnContext ctx) {
        var tail = reasoningTail(ctx.turnUsage().reasoningText());
        return "*[The model stopped before writing an answer"
                + (tail.isEmpty() ? "" : " — its reasoning ended with: \u201c" + tail + "\u201d")
                + ". Try again with thinking off or a larger output budget.]*";
    }

    /**
     * The retries shared by both empty shapes and the round-cap closing call: the nudge with
     * reasoning off on the turn's model (an always-thinking model gets its lowest rung), then on the
     * agent's fallback model when configured, or on a routed turn's next model, unless the first
     * retry failed once its visible text had gone out, after which the other would answer again.
     * Thinking alone does not count, as a retry that finished having only thought still goes on to
     * the other. Each attempt counts in the turn's usage. {@code base} is what a retry sends of
     * {@code messages} ahead of the nudge.
     */
    @SuppressWarnings("java:S107") // the retry's request plus what the reader is told
    private static SynthesisRecovery retrySynthesis(StreamingTurnContext ctx, List<ChatMessage> messages,
                                                    UnaryOperator<List<ChatMessage>> base,
                                                    @Nullable List<ToolDef> tools, String nudge, String status,
                                                    String priorContent, int round) {
        ctx.cb().onStatus().accept(status);
        var model = ctx.model();
        var asked = synthesisRequest(ctx.agent(), ctx.conversation(), model, base.apply(messages), tools, nudge);

        // On the turn's model alone, as the sync twin asks it: had this call failed over, the fallback asked below would
        // be asked a second time. A timeout still ends it at once when another model can take it.
        var fallback = model.fallbackFor(messages, nudge, tools, false);
        var retry = streamSynthesis(ctx, asked, tools,
                fallback != null && fallback.coversFor(ctx.provider()) || model.canPromote());
        var cancelled = awaitOrCancel(ctx, retry, priorContent, round);
        if (cancelled != null) return SynthesisRecovery.cancelledWith(cancelled);
        UsageMetricsBuilder.addRoundAndReport(ctx.turnUsage(), retry, ctx.cb());
        if (hasContent(retry)) return SynthesisRecovery.answered(retry.content(), retry.finishReason());
        logUnanswered(ctx, ctx.provider(), retry);

        if (retry.error() != null && retry.textSent()) {
            var unasked = fallback != null ? fallback : model.next();
            if (unasked != null) {
                EventLogger.warn("llm", ctx.agent().name, null,
                        ("Not asking fallback %s / %s: the synthesis retry failed after its answer began to stream, so the "
                                + "fallback would answer again from the top")
                                .formatted(unasked.provider().config().name(), unasked.modelId()));
            }
        } else {
            var answered = fallback != null
                    ? retrySynthesisOnFallback(ctx, fallback, asked, tools, priorContent, round)
                    : retrySynthesisOnNextModel(ctx, messages, base, tools, nudge, priorContent, round);
            if (answered != null) return answered;
        }
        EventLogger.warn("llm", ctx.agent().name, null, "No synthesis retry answered — emitting diagnostic fallback");
        return SynthesisRecovery.EMPTY;
    }

    private static LlmProvider.StreamAccumulator streamSynthesis(StreamingTurnContext ctx,
                                                                 LlmProvider.Fallback.Request request,
                                                                 @Nullable List<ToolDef> tools,
                                                                 boolean timeoutEndsCall) {
        return StreamedCall.startAlone(ctx.provider(), timeoutEndsCall, ctx.model().modelId(), request.messages(), tools,
                ctx.cb().onToken(), ctx.cb().onReasoning(), request.maxTokens(), request.thinkingMode(),
                ctx.channelType());
    }

    /**
     * {@link #retrySynthesis}'s ask of {@code fallback}, its request built in place of {@code asked}; null when it did
     * not answer.
     */
    private static @Nullable SynthesisRecovery retrySynthesisOnFallback(StreamingTurnContext ctx,
                                                                        LlmProvider.Fallback fallback,
                                                                        LlmProvider.Fallback.Request asked,
                                                                        @Nullable List<ToolDef> tools,
                                                                        String priorContent, int round) {
        EventLogger.warn("llm", ctx.agent().name, null, "Retrying the synthesis on fallback %s / %s"
                .formatted(fallback.provider().config().name(), fallback.modelId()));
        ctx.cb().onStatus().accept(FALLBACK_SYNTHESIS_STATUS);
        var request = fallback.requestInPlaceOf(asked);
        AgentRunner.checkSubagentCancel(ctx.conversation());
        var stopped = stoppedDuringTheBuild(ctx, priorContent, round);
        if (stopped != null) return stopped;
        return request == null ? null : settleSynthesis(ctx, streamOnFallback(ctx, fallback, request, tools),
                fallback.provider(), priorContent, round);
    }

    /**
     * {@link #retrySynthesis}'s ask of a routed turn's next model, which the turn then stays on; null when there is none
     * or it did not answer.
     */
    @SuppressWarnings("java:S107") // the retry's request plus what the reader is told
    private static @Nullable SynthesisRecovery retrySynthesisOnNextModel(StreamingTurnContext ctx,
                                                                         List<ChatMessage> messages,
                                                                         UnaryOperator<List<ChatMessage>> base,
                                                                         @Nullable List<ToolDef> tools, String nudge,
                                                                         String priorContent, int round) {
        var rebuilt = ctx.model().promote(messages, NO_SYNTHESIS, ctx.cb().onStatus());
        var stopped = stoppedDuringTheBuild(ctx, priorContent, round);
        if (stopped != null) return stopped;
        if (rebuilt == null) return null;
        ctx.cb().onStatus().accept(FALLBACK_SYNTHESIS_STATUS);
        var request = synthesisRequest(ctx.agent(), ctx.conversation(), ctx.model(), base.apply(rebuilt), tools, nudge);
        return settleSynthesis(ctx, streamSynthesis(ctx, request, tools, false), ctx.provider(), priorContent, round);
    }

    /** How the turn ends when the operator stopped it while the second model's request was built; null when not. */
    private static @Nullable SynthesisRecovery stoppedDuringTheBuild(StreamingTurnContext ctx, String priorContent,
                                                                     int round) {
        if (!CancellationManager.checkCancelled(ctx.isCancelled(), ctx.agent(), null, ctx.cb())) return null;
        return SynthesisRecovery.cancelledWith(CancellationManager.cancelledReturn(priorContent, ctx.collectedImages(),
                ctx.channelType(), ctx.cb(), ctx.agent(), round));
    }

    /** What {@code call}, the second model's synthesis, came to, its usage counted; null when it did not answer. */
    private static @Nullable SynthesisRecovery settleSynthesis(StreamingTurnContext ctx,
                                                               LlmProvider.StreamAccumulator call, LlmProvider on,
                                                               String priorContent, int round) {
        var cancelled = awaitOrCancel(ctx, call, priorContent, round);
        if (cancelled != null) return SynthesisRecovery.cancelledWith(cancelled);
        UsageMetricsBuilder.addRoundAndReport(ctx.turnUsage(), call, ctx.cb());
        if (hasContent(call)) return SynthesisRecovery.answered(call.content(), call.finishReason());
        logUnanswered(ctx, on, call);
        return null;
    }

    private static void logUnanswered(StreamingTurnContext ctx, LlmProvider provider, LlmProvider.StreamAccumulator retry) {
        var error = retry.error();
        EventLogger.warn("llm", ctx.agent().name, null, error != null
                ? "Synthesis retry on %s failed: %s".formatted(provider.config().name(), error.getMessage())
                : "Synthesis retry on %s returned empty content (%s)".formatted(provider.config().name(),
                        describeEmpty(retry)));
    }

    /** Waits for {@code acc}; returns the canceled-turn reply when the operator stopped the turn, else null. */
    private static @Nullable String awaitOrCancel(StreamingTurnContext ctx, LlmProvider.StreamAccumulator acc,
                                                  String priorContent, int round) {
        try {
            if (CancellationManager.awaitAccumulatorOrCancel(acc, ctx.isCancelled(), ctx.agent(), null, ctx.cb())) return null;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        return CancellationManager.cancelledReturn(priorContent, ctx.collectedImages(), ctx.channelType(), ctx.cb(), ctx.agent(), round);
    }

    private static boolean hasContent(LlmProvider.StreamAccumulator acc) {
        return acc.content() != null && !acc.content().isBlank();
    }

    private static String withImages(StreamingTurnContext ctx, String content) {
        return MessageDeduplicator.buildImagePrefix(ctx.collectedImages(), content)
                + content
                + MessageDeduplicator.buildDownloadSuffix(ctx.collectedImages(), content, ctx.channelType());
    }

    /** What the log needs to tell a reasoning-only stop from a parse failure from a silent model. */
    private static String describeEmpty(LlmProvider.StreamAccumulator acc) {
        var calls = acc.toolCalls();
        return "finish_reason=%s, reasoning_chars=%d, tool_call_fragments=%d".formatted(
                acc.finishReason(), acc.reasoningChars(), calls == null ? 0 : calls.size());
    }

    private static String reasoningTail(@Nullable String reasoning) {
        if (reasoning == null) return "";
        var trimmed = reasoning.strip();
        if (trimmed.length() <= REASONING_TAIL_CHARS) return trimmed;
        return "\u2026" + trimmed.substring(trimmed.length() - REASONING_TAIL_CHARS);
    }
}
