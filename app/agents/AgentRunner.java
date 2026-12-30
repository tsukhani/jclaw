package agents;

import channels.ChannelStreamingSink;
import llm.FallbackTurn;
import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ToolDef;
import llm.ProviderRegistry;
import llm.TurnUsage;
import llm.routing.ModelRouter;
import llm.routing.RoutedTurn;
import mcp.McpConnectionManager;
import mcp.McpElicitations;
import memory.MemoryAutoCapture;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.Message;
import models.SubagentRun;
import models.TaskRun;
import org.jspecify.annotations.Nullable;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.SubagentRegistry;
import services.TaskRunRegistry;
import services.TaskToolPolicy;
import services.Tx;
import utils.LatencyTrace;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Core agent pipeline: receive message → load conversation → assemble prompt →
 * call LLM → handle tool calls (loop) → persist response → return.
 */
public class AgentRunner {

    /**
     * Default per-turn tool-round cap. Raised from 10 to 100 ahead of
     * JCLAW-21 Tasks: scheduled task fires have no human in the loop to
     * nudge a continuation, so the budget needs headroom for fan-out work
     * (e.g. "summarize yesterday + email it" runs through fetch → parse →
     * summarize → format → send chains that legitimately consume rounds).
     * Hermes ships with 90 by default for the same reason; OpenClaw
     * inherits per-agent. Override via {@code chat.maxToolRounds} in
     * Settings.
     */
    public static final int DEFAULT_MAX_TOOL_ROUNDS = 100;

    /**
     * EventLogger category for agent-lifecycle events (turn suspend, resume, yield). Also doubles as the NPE message for the {@code agent} parameter.
     * Package-private so {@link StreamingAgentRunner} (JCLAW-678) shares the identical category label.
     */
    static final String EVT_CATEGORY_AGENT = "agent";

    /**
     * Standard error surfaced when no LLM provider is configured for an agent — covers Settings.UI, EventLogger, and runtime exception messages.
     * Package-private so {@link AgentPromptPreparer} (JCLAW-678) shares the identical string on the sync prologue path.
     */
    static final String NO_LLM_PROVIDER_ERROR =
            "No LLM provider configured. Add provider config via Settings.";

    /**
     * What {@link #observeRequestSavesForTest} registered; empty outside a test. Held here, not on
     * {@link StreamingAgentRunner}, so the listed seam is the only way to register one.
     */
    private static final List<Consumer<Long>> REQUEST_SAVE_OBSERVERS = new CopyOnWriteArrayList<>();

    /** What {@link #observeRequestCommitsForTest} registered; empty outside a test. */
    private static final List<Consumer<Long>> REQUEST_COMMIT_OBSERVERS = new CopyOnWriteArrayList<>();

    /** What {@link #observeUnsavedRequestsForTest} registered; empty outside a test. */
    private static final List<Consumer<Long>> UNSAVED_REQUEST_OBSERVERS = new CopyOnWriteArrayList<>();

    /** What a turn nothing can serve says: {@link #NO_LLM_PROVIDER_ERROR}, naming the provider when the turn has one. */
    static String missingProviderError(@Nullable String providerName) {
        if (providerName == null) return NO_LLM_PROVIDER_ERROR;
        return ("No LLM provider configured: '%s' is not set up, and this agent has no configured fallback. "
                + "Add it in Settings, or give the agent another provider or a fallback.").formatted(providerName);
    }

    /**
     * Canned response returned when an inbound message can't acquire the conversation queue.
     * Package-private so {@link StreamingAgentRunner} (JCLAW-678) returns the identical canned text on the streaming queued path.
     */
    static final String QUEUED_MESSAGE_RESPONSE =
            "Your message has been queued and will be processed shortly.";

    /** What a Chat send refused at the queue's limit answers (JF-228 D6). */
    public static final String QUEUE_FULL_RESPONSE = "Not queued: %d messages are waiting. Cancel or run one first."
            .formatted(ConversationQueue.MAX_QUEUE_SIZE);

    /** What the person on a channel is sent in place of a reply the operator stopped (JF-197b). */
    public static final String STOP_NOTICE = "This reply was stopped.";

    // Package-private so ToolCallLoopRunner (JCLAW-299) can read the
    // operator-configurable per-turn round cap.
    static int maxToolRounds() {
        return ConfigService.getInt("chat.maxToolRounds", DEFAULT_MAX_TOOL_ROUNDS);
    }

    /**
     * Carries the model's final reply along with the (possibly-new) conversation reference.
     *
     * @param response     the model's final assistant content
     * @param conversation the resolved conversation (carriers like
     *                     {@code /new} create a fresh one mid-run)
     * @param truncated    true when the final assistant turn
     *                     came back with {@code finish_reason=length}
     * @param yieldedRunIds the runs a {@link #yielded()} turn waits on; empty otherwise
     * @param stopped      true when an operator stop ended the turn (JF-197): {@link #response} is then the stop
     *                     marker, which no channel is sent
     * @param stopNotice   true when that stop owes the person on the turn's channel {@link #STOP_NOTICE} (JF-197b)
     */
    public record RunResult(String response, @Nullable Conversation conversation, boolean truncated,
                            List<Long> yieldedRunIds, boolean stopped, boolean stopNotice) {
        public RunResult(String response, @Nullable Conversation conversation, boolean truncated,
                         List<Long> yieldedRunIds) {
            this(response, conversation, truncated, yieldedRunIds, false, false);
        }

        public RunResult(String response, @Nullable Conversation conversation, boolean truncated) {
            this(response, conversation, truncated, List.of());
        }

        /** 2-arg compatibility: legacy paths that don't track truncation. */
        public RunResult(String response, @Nullable Conversation conversation) {
            this(response, conversation, false);
        }

        /** True when the turn suspended on {@code subagent_yield}: {@link #response} is then
         *  {@link #YIELDED_RESPONSE}, never a reply to show or send. The turn the run's end
         *  resumes replies instead. */
        public boolean yielded() {
            return YIELDED_RESPONSE.equals(response);
        }

        /** True when a Chat send was refused at the queue's limit: {@link #response} is {@link #QUEUE_FULL_RESPONSE}. */
        public boolean queueFull() {
            return QUEUE_FULL_RESPONSE.equals(response);
        }

        /** Whether the turn ended in a reply to send on to its destination: it neither yielded nor was stopped. */
        public boolean sendsReply() {
            return !yielded() && !stopped;
        }

        /** What the turn's channel is sent: its reply, {@link #STOP_NOTICE} in place of a stopped one, or nothing. */
        public @Nullable String channelText() {
            if (sendsReply()) return response;
            return stopped && stopNotice ? STOP_NOTICE : null;
        }

        static RunResult stoppedIn(@Nullable Conversation conversation, boolean stopNotice) {
            return new RunResult(ConversationService.STOP_MARKER_CONTENT, conversation, false, List.of(), true,
                    stopNotice);
        }

        /**
         * How the streaming engine's turn on {@code conversation} ended, as the sync engine's result for it: a kill, and
         * a failure that saved no reply, are thrown, as the sync engine lets them propagate.
         */
        static RunResult of(TurnOutcome outcome, Conversation conversation) {
            var thrown = thrownBy(outcome);
            if (thrown != null) throw thrown;
            return switch (outcome.status()) {
                case QUEUED, REFUSED, WITHDRAWN -> answering(outcome, conversation);
                case REPLIED, YIELDED, STOPPED, FAILED -> answering(outcome, refetched(conversation));
            };
        }

        /**
         * What the turn {@code outcome} ended sends its channel, as {@link #runAfterAcquire} hands its reply on: the
         * {@link #channelText} of the result {@link #of} gives, and nothing for a turn the sync engine throws. A wake
         * that queued, or whose notice was withdrawn, ran no turn, so it sends nothing, where an inbound message's
         * caller sends the queued result's notice.
         */
        static @Nullable String sentOnEnd(TurnOutcome outcome) {
            return switch (outcome.status()) {
                case QUEUED, REFUSED, WITHDRAWN -> null;
                case REPLIED, YIELDED, STOPPED, FAILED ->
                        thrownBy(outcome) != null ? null : answering(outcome, null).channelText();
            };
        }

        /** What the sync engine lets propagate from the turn {@code outcome} ended: a kill, or a failure that saved no reply. */
        private static @Nullable RuntimeException thrownBy(TurnOutcome outcome) {
            return switch (outcome.status()) {
                case STOPPED -> outcome.failure() instanceof RunCancelledException kill ? kill : null;
                case FAILED -> {
                    if (!outcome.reply().isEmpty()) yield null;
                    var failure = Objects.requireNonNull(outcome.failure(), "a failed turn carries its failure");
                    yield failure instanceof RuntimeException unchecked ? unchecked
                            : new IllegalStateException(failure.getMessage(), failure);
                }
                case QUEUED, REFUSED, WITHDRAWN, REPLIED, YIELDED -> null;
            };
        }

        /** {@code outcome} as the sync engine's result on {@code conversation}, for a turn whose end it does not throw. */
        private static RunResult answering(TurnOutcome outcome, @Nullable Conversation conversation) {
            return switch (outcome.status()) {
                case QUEUED -> new RunResult(QUEUED_MESSAGE_RESPONSE, conversation);
                case REFUSED -> new RunResult(QUEUE_FULL_RESPONSE, conversation);
                case WITHDRAWN -> new RunResult("", conversation);
                case REPLIED -> new RunResult(outcome.reply(), conversation, outcome.truncated());
                case YIELDED -> new RunResult(YIELDED_RESPONSE, conversation, false, outcome.yieldedRunIds());
                case STOPPED -> stoppedIn(conversation, outcome.stopNotice());
                case FAILED -> new RunResult(outcome.reply(), conversation);
            };
        }

        private static @Nullable Conversation refetched(Conversation conversation) {
            return Tx.run(() -> ConversationService.findById(conversation.id));
        }
    }

    /**
     * JCLAW-273: sentinel content the tool loop returns when the parent agent has yielded into an async subagent.
     * {@link #runAfterAcquire} checks {@code response.equals(YIELDED_RESPONSE)} to skip the final-assistant-message
     * persist, and {@link RunResult#of} gives it as the response of a streamed turn that ended {@link
     * TurnOutcome.Status#YIELDED}: there is no reply to emit, and the resume comes from {@link
     * tools.SubagentSpawnTool#runAsyncAndAnnounce} once the child terminates.
     */
    public static final String YIELDED_RESPONSE = "__JCLAW_273_YIELDED__";

    /**
     * JCLAW-170: granular tool-invocation event, fired from the agent loop
     * once each tool call completes. Carries enough metadata for the UI to
     * render a per-call row (icon, name, arguments) plus the optional
     * structured result payload used by search-style tools to produce
     * clickable chips with favicons.
     *
     * @param id                   provider-supplied tool-call id (correlates
     *                             the assistant {@code tool_calls} entry with
     *                             the matching tool-role result row)
     * @param name                 tool name (matches {@link ToolRegistry.Tool#name})
     * @param icon                 icon identifier the UI renders next to the
     *                             tool name
     * @param arguments            raw JSON arguments string the model sent
     * @param resultText           plain-text tool output the LLM sees on its
     *                             next turn
     * @param resultStructuredJson optional structured payload the UI renders
     *                             richly; {@code null} for tools that don't
     *                             emit a structured view
     */
    public record ToolCallEvent(
            @Nullable String id,
            @Nullable String name,
            String icon,
            String arguments,
            String resultText,
            @Nullable String resultStructuredJson,
            // JCLAW-228/562: JSON array of tool-produced attachments (generate_image's image,
            // diarize_audio's voice clips) so the live SSE tool_call frame can render them inline;
            // null for every ordinary tool call.
            @Nullable String generatedAttachmentsJson,
            // uuids of this call's persisted generated attachments. The web transport renders them
            // from generatedAttachmentsJson above; external channels (Telegram) that deliver out-of-
            // band resolve the persisted files by uuid and upload them. Empty for ordinary calls.
            List<String> generatedAttachmentUuids
    ) {
    }

    /**
     * Callbacks for streaming mode. Groups the event handlers that
     * {@link #runStreaming} pushes SSE data through.
     *
     * @param onInit      fires once with the resolved {@link Conversation}
     *                    so transports can flush an "init" frame carrying
     *                    the conversation id / channel context
     * @param onToken     fires for every assistant content delta
     * @param onReasoning fires for every reasoning-stream delta (thinking
     *                    models only)
     * @param onStatus    out-of-band status updates the transport can
     *                    surface (e.g. "queued", "tool call in progress")
     * @param onToolCall  fires once per completed tool call with the full
     *                    {@link ToolCallEvent}
     * @param onComplete  fires once with the final assistant content when
     *                    the turn closes normally
     * @param onError     fires once with the failure cause when the turn
     *                    fails mid-stream
     * @param onCancel    fires once when {@link CancellationManager#checkCancelled}
     *                    detects a cancellation flag flip and the streaming
     *                    thread is about to early-return. Unlike
     *                    {@code onComplete} / {@code onError} it carries no
     *                    payload — its job is to let transports quiesce
     *                    side-channel state (the Telegram typing heartbeat
     *                    is the motivating case: JCLAW-181 follow-up). Web's
     *                    per-request cancellation is signaled via SSE
     *                    close, not this hook, so the web caller passes a
     *                    no-op.
     */
    public record StreamingCallbacks(
            Consumer<Conversation> onInit,
            Consumer<String> onToken,
            Consumer<String> onReasoning,
            Consumer<String> onStatus,
            Consumer<ToolCallEvent> onToolCall,
            Consumer<String> onComplete,
            Consumer<Exception> onError,
            Runnable onCancel
    ) {
    }

    /**
     * How a turn {@link #startStreaming} started was taken in, known before the model is called (JF-202): it acquired
     * its conversation and saved the user's message, so its frames now reach the conversation's stream; it queued,
     * {@code position} in line behind the turn running there; Always interrupt put it at the front, the running turn
     * stopped for it, so it runs next (JF-689); it was refused, {@link ConversationQueue#MAX_QUEUE_SIZE}
     * requests already waiting (JF-228 D6); its conversation does not exist; or it failed first.
     */
    public record TurnStart(Outcome outcome, @Nullable Long conversationId, int position) {

        public enum Outcome { STARTED, QUEUED, INTERRUPTING, QUEUE_FULL, NOT_FOUND, FAILED }

        static final TurnStart NOT_FOUND = new TurnStart(Outcome.NOT_FOUND, null, 0);
        static final TurnStart FAILED = new TurnStart(Outcome.FAILED, null, 0);

        static TurnStart started(Long conversationId) {
            return new TurnStart(Outcome.STARTED, conversationId, 0);
        }

        static TurnStart queued(Long conversationId, int position) {
            return new TurnStart(Outcome.QUEUED, conversationId, position);
        }

        static TurnStart interrupting(Long conversationId) {
            return new TurnStart(Outcome.INTERRUPTING, conversationId, 0);
        }

        static TurnStart queueFull(Long conversationId) {
            return new TurnStart(Outcome.QUEUE_FULL, conversationId, 0);
        }
    }

    /**
     * JCLAW-291: cooperative-cancellation checkpoint for subagent runs. Throws
     * {@link RunCancelledException}, so the caller bails cleanly, once the run's
     * cancel flag in {@link services.SubagentRegistry} is set. A run's own thread
     * reads the flag bound to it, whether a kill or a timeout set it. Any other
     * thread finds the run by its child conversation while the row reads RUNNING,
     * so it sees only a timeout's {@code requestStop}, or a kill whose write failed:
     * a kill commits KILLED before it sets the flag. No-op for non-subagent
     * conversations (no SubagentRun row points at them).
     *
     * <p>Replaces the prior {@code Thread.interrupt()} mechanism. The
     * checkpoint is intentionally placed at safe boundaries — between LLM
     * rounds, between tool calls, at the top of queue-drain — never inside
     * a streaming chunk loop or a tool execution. The cost is losing the
     * "instant break a hung HTTP read" property; the
     * {@code runTimeoutSeconds} budget remains the ceiling for that case.
     * See {@link services.SubagentRegistry} for the H2-corruption post-mortem.
     *
     * @param conversation the conversation whose pending SubagentRun should
     *                     be checked for cancellation; null or transient
     *                     conversations are no-ops
     */
    public static void checkSubagentCancel(Conversation conversation) {
        // A child's own thread reads the flag it started with: a timeout or kill unregisters the run and
        // saves its terminal status while the child can still be mid-tool, and the lookup below sees neither.
        var bound = SubagentRegistry.currentRun();
        if (bound != null) {
            SubagentRegistry.touch(bound.runId());
            if (bound.stopRequested()) throw new RunCancelledException(bound.runId());
            return;
        }
        if (conversation == null || conversation.id == null) return;
        // Query both the inline-mode (parentConversation FK == this conv) and
        // session-mode (childConversation FK == this conv) cases. In practice
        // inline-mode reuses the parent conversation as the child target so
        // both columns reference the same row; session mode uses a separate
        // child conv. Either way, the cancel flag is keyed on the SubagentRun
        // id, and a kill against the matching run should bail the runner.
        var runId = Tx.run(() -> {
            var run = (SubagentRun) SubagentRun.find(
                    "childConversation.id = ?1 AND status = ?2",
                    conversation.id, SubagentRun.Status.RUNNING).first();
            return run != null ? run.id : null;
        });
        if (runId != null) {
            // JCLAW-424: heartbeat the idle-timeout clock at this safe boundary
            // (before each LLM round / between tool calls) so an actively-working
            // child never trips the inactivity budget; only genuine silence does.
            SubagentRegistry.touch(runId);
            if (SubagentRegistry.isCancelled(runId)) {
                throw new RunCancelledException(runId);
            }
        }
    }

    /**
     * JCLAW-414: cooperative-cancellation checkpoint for task fires, the task
     * counterpart of {@link #checkSubagentCancel}. If the operator canceled
     * this run via {@code POST /api/task-runs/{id}/cancel} — which flips the
     * {@link services.TaskRunRegistry} flag — throws {@link RunCancelledException}
     * so the tool loop bails at the next safe boundary. No-op when
     * {@code taskRunId} is null (the chat / subagent paths) or no cancel was
     * requested. Like the subagent path, this is cooperative (no
     * {@code Thread.interrupt()}); see {@link services.SubagentRegistry} for the
     * H2-corruption post-mortem.
     */
    public static void checkTaskRunCancel(@Nullable Long taskRunId) {
        // Each checkpoint is a round or a tool batch done: activity, for the fire's idle limit (JCLAW-1567).
        TaskRunRegistry.touch(taskRunId);
        if (TaskRunRegistry.isCancelled(taskRunId)) {
            throw new RunCancelledException(taskRunId, "Task");
        }
    }

    /**
     * JF-197: the operator-stop checkpoint of a sync turn that took its conversation, beside
     * {@link #checkSubagentCancel} and {@link #checkTaskRunCancel}: throws {@link TurnStoppedException} once
     * {@code turnCancel} is set. A no-op without one: an inline child and a task fire take no conversation.
     */
    static void checkTurnCancel(@Nullable AtomicBoolean turnCancel) {
        if (turnCancel != null && turnCancel.get()) throw new TurnStoppedException();
    }

    /**
     * Run the agent synchronously. Returns the final assistant response.
     * JPA transactions are scoped to short Tx.run() blocks — no JDBC connection
     * is held during LLM HTTP calls or tool execution.
     *
     * @param agent        the executing agent
     * @param conversation the conversation to run inside
     * @param userMessage  the user's input text
     * @return the run outcome carrying the final assistant content and the
     * (possibly-new) conversation reference
     */
    public static RunResult run(Agent agent, Conversation conversation, String userMessage) {
        return run(agent, conversation, userMessage, null);
    }

    /**
     * JCLAW-25 vision variant. Image attachments ride into the LLM request
     * as OpenAI {@code image_url} content parts; non-image attachments are
     * referenced by filename inside the text part.
     *
     * @param agent        the executing agent
     * @param conversation the conversation to run inside
     * @param userMessage  the user's input text
     * @param attachments  files the caller already pre-uploaded via
     *                     {@code POST /api/chat/upload}; each staged file
     *                     gets finalized into the conversation-keyed
     *                     directory and gains a
     *                     {@link models.MessageAttachment} row against the
     *                     new user message
     * @return the run outcome
     */
    public static RunResult run(Agent agent, Conversation conversation, String userMessage,
                                @Nullable List<AttachmentService.Input> attachments) {
        return run(agent, conversation, userMessage, attachments, new AtomicBoolean(false), null);
    }

    /**
     * {@link #run(Agent, Conversation, String, List)} on {@code turnCancel}, a fresh flag its caller keeps (JF-197),
     * whose {@link RunResult#channelText}, or the queued notice when the conversation is busy, goes to {@code reply}; a
     * stop of the turn sends its notice there itself (JF-197b).
     */
    static RunResult run(Agent agent, Conversation conversation, String userMessage,
                         @Nullable List<AttachmentService.Input> attachments, AtomicBoolean turnCancel,
                         @Nullable Consumer<String> reply) {
        var queueMsg = new ConversationQueue.QueuedMessage(userMessage, conversation.channelType, conversation.peerId,
                agent, false, attachments == null ? List.of() : attachments, null, conversation);
        long generation = ConversationQueue.tryAcquireOwnership(conversation.id, conversation.channelType, queueMsg,
                turnCancel, reply == null ? null : text -> {
                    reply.accept(text);
                    return true;
                }, conversation.alwaysInterrupt);
        if (generation < 0) {
            var answer = generation == ConversationQueue.QUEUE_FULL ? QUEUE_FULL_RESPONSE : QUEUED_MESSAGE_RESPONSE;
            if (reply != null) reply.accept(answer);
            return new RunResult(answer, conversation);
        }
        return runAfterAcquire(agent, conversation, userMessage, attachments, generation, true, true, turnCancel,
                reply);
    }

    /**
     * The turn of a request that waits on its reply, {@code POST /api/chat/send}'s or an app's invoke (JF-680): the
     * streaming engine's, on the caller's thread with no reader attached, its end as the sync engine's result
     * ({@link RunResult#of}). The conversation's views get its tokens as the model sends them, the operator's Stop ends
     * it unless it is an app's (JF-197), and a conversation busy with another turn queues the message, or refuses it at
     * the line's limit ({@link RunResult#queueFull}).
     */
    public static RunResult runForReply(Agent agent, Conversation conversation, String userMessage,
                                        @Nullable List<AttachmentService.Input> attachments) {
        var turnCancel = new AtomicBoolean(false);
        // The caller waits on the reply, never on a person answering an MCP server's form: the agent gets its questions.
        return McpElicitations.unwatched(turnCancel, () -> runUnread(agent, conversation, userMessage, attachments,
                new TurnOwnership.Acquire(turnCancel, false), null, null, NO_READER));
    }

    /**
     * For tests: {@link #run} on the sync engine for a caller that already holds the conversation's queue (JCLAW-117),
     * at its current generation. It skips {@code tryAcquire}, and the shared body's {@code finally} calls {@link
     * QueueDrainOrchestrator#processQueueDrain}, which hands the conversation to the next waiting message or releases
     * it.
     *
     * @param agent        the executing agent
     * @param conversation the conversation the caller already owns
     * @param userMessage  the user's input text
     * @return the run outcome
     */
    public static RunResult runWithOwnedQueue(Agent agent, Conversation conversation, String userMessage) {
        long generation = ConversationQueue.currentGeneration(conversation.id);
        boolean owned = ConversationQueue.isBusy(conversation.id);
        return runAfterAcquire(agent, conversation, userMessage, null, generation, owned, true,
                owned ? ConversationQueue.ownerCancel(conversation.id, generation) : null, null);
    }

    /**
     * Run an inline subagent child inside its parent's conversation. The parent turn keeps ownership:
     * this run never releases or drains the conversation, so the parent's later rows still land, and
     * the child's rows are fenced on the parent's generation, so they drop once the parent is stopped.
     *
     * @param agent        the child agent
     * @param conversation the parent's conversation
     * @param task         the child's task
     * @return the run outcome
     */
    public static RunResult runInParentConversation(Agent agent, Conversation conversation, String task) {
        // A parent on a conversation nothing owns (a task fire's spawn) has no stop to fence against.
        return runAfterAcquire(agent, conversation, task, null, ConversationQueue.currentGeneration(conversation.id),
                ConversationQueue.isBusy(conversation.id), false, null, null);
    }

    /**
     * Owned-queue variant that can suppress the user-message append, for a drained
     * {@link ConversationQueue.QueuedMessage} carrying {@code skipUserAppend}
     * (JCLAW-273). Package-private: only {@link QueueDrainOrchestrator} has a
     * message whose intent is already known.
     *
     * <p>The turn streams with no reader attached (JF-679), as a yield resume does (JF-678): the conversation's views
     * get its tokens as the model sends them, and the owner's flag at {@code generation} stops it.
     *
     * @param agent          the executing agent
     * @param conversation   the conversation the caller already owns
     * @param userMessage    the user's input text; empty for a pure yield-resume
     * @param attachments    the drained messages' staged files, finalized onto the USER row
     * @param skipUserAppend true to run without persisting {@code userMessage}
     * @param notice         the {@link BackgroundCompletion} notice a drained wake reads, or null
     * @param generation     the queue ownership generation the drain transferred
     * @param pendingIds     the drained messages' stored rows, deleted with the USER-row append (JCLAW-1521)
     * @param kind           the kind the USER row is saved with, the drained request's own (JF-692); null for a
     *                       plain request or a batch
     * @param reply          where what the turn ends on ({@link RunResult#sentOnEnd}) goes, or null when it goes nowhere
     * @return the run outcome
     */
    @SuppressWarnings("java:S107") // the drained turn's inputs, its ownership, its stored rows and where its reply goes
    static RunResult runWithOwnedQueue(Agent agent, Conversation conversation, String userMessage,
                                       List<AttachmentService.Input> attachments, boolean skipUserAppend,
                                       @Nullable Long notice, long generation, List<Long> pendingIds,
                                       Message.@Nullable Kind kind, @Nullable Consumer<String> reply) {
        // No stop-notice target: the drain's hand-over registered the drained message's as the owner's.
        return runUnread(agent, conversation, userMessage, attachments,
                new TurnOwnership.Owned(generation, skipUserAppend, pendingIds, notice, kind), null, reply, NO_READER);
    }

    /**
     * {@link #runWithOwnedQueue(Agent, Conversation, String, List, boolean, Long, long, List, Message.Kind, Consumer)}
     * streaming through {@code cb}, a channel's live reply, which delivers the turn's end itself (JF-1404).
     */
    @SuppressWarnings("java:S107") // the drained turn's inputs, its ownership, its stored rows and its live reply
    static RunResult runWithOwnedQueue(Agent agent, Conversation conversation, String userMessage,
                                       List<AttachmentService.Input> attachments, boolean skipUserAppend,
                                       @Nullable Long notice, long generation, List<Long> pendingIds,
                                       Message.@Nullable Kind kind, StreamingCallbacks cb) {
        return runUnread(agent, conversation, userMessage, attachments,
                new TurnOwnership.Owned(generation, skipUserAppend, pendingIds, notice, kind), null, null, cb);
    }

    /**
     * JCLAW-273: resume entrypoint used by
     * {@link tools.SubagentSpawnTool#runAsyncAndAnnounce} after a yielded
     * async child terminates. The yield-resume announce Message has already
     * been persisted into the parent conversation as a USER-role row (with
     * {@code messageKind=subagent_announce}); this entrypoint acquires the
     * conversation queue (so it serializes against any concurrent inbound
     * turn) and then runs the streaming engine's turn on the caller's thread
     * with {@code skipUserAppend=true} so the announce isn't duplicated.
     * The LLM sees the announce verbatim via
     * {@link ConversationService#loadRecentMessages}.
     *
     * <p>If the queue is busy (a Telegram message or web turn arrived in the
     * gap between the child's terminal state and this call), the resume is
     * queued just like any other inbound turn would be — the queued-canned-
     * response path returns a {@link RunResult} but the actual resume work
     * runs after the current owner finishes.
     *
     * @param agent        the executing agent (typically the parent of the
     *                     just-terminated child)
     * @param conversation the parent conversation carrying the yielded
     *                     subagent_announce row
     * @return the run outcome, or a queued-canned-response result when the
     * conversation queue is currently owned by another turn
     */
    public static RunResult runYieldResume(Agent agent, Conversation conversation) {
        return runYieldResume(agent, conversation, null, false);
    }

    /**
     * {@link #runYieldResume(Agent, Conversation)} that first takes {@code notice}, when not null, and sends what it
     * ends on ({@link RunResult#sentOnEnd}) when {@code delivers}.
     *
     * <p>The turn streams with no reader attached (JF-678): the conversation's views get its tokens as the model sends
     * them, while a provider's failure is retried, failed over or answered as the sync engine's would be, until a view
     * may have seen a delta of the failing call. From then on the failure ends the call, and its error reply is saved and
     * sent, as a read turn's would be (JF-203).
     */
    private static RunResult runYieldResume(Agent agent, Conversation conversation, @Nullable Long notice,
                                            boolean delivers) {
        var turnCancel = new AtomicBoolean(false);
        var reply = delivers ? ConversationQueue.replyTarget(conversation.id, new ConversationQueue.QueuedMessage("",
                conversation.channelType, conversation.peerId, agent, true), turnCancel) : null;
        // Empty text + skipUserAppend: the child's reply is already the persisted announce row. A stop's notice goes to
        // the Telegram, Slack or WhatsApp chat, and nowhere on any other channel.
        return runUnread(agent, conversation, "", null, new TurnOwnership.Acquire(turnCancel, true, notice),
                ConversationQueue.replyTarget(agent, conversation.channelType, conversation.peerId), reply, NO_READER);
    }

    /**
     * The streaming engine's turn in {@code conversation} on the caller's thread with no reader attached, held as
     * {@code ownership} says, its end as the sync engine's result ({@link RunResult#of}). What it ends on
     * ({@link RunResult#sentOnEnd}) goes to {@code reply} before the conversation is released (JF-263); a send that
     * throws still releases, then reaches the caller. {@code stopNotice} is where a stop of a turn that acquires sends
     * its notice itself (JF-197b). {@code cb} streams it: {@link #NO_READER}, or a channel's live reply.
     */
    @SuppressWarnings("java:S107") // the turn's inputs, its ownership, where a stop and its end go, and its stream
    private static RunResult runUnread(Agent agent, Conversation conversation, String userMessage,
                                       @Nullable List<AttachmentService.Input> attachments, TurnOwnership ownership,
                                       @Nullable Predicate<String> stopNotice, @Nullable Consumer<String> reply,
                                       StreamingCallbacks cb) {
        var sendFailure = new AtomicReference<@Nullable RuntimeException>();
        Consumer<TurnOutcome> send = reply == null ? null : outcome -> {
            var text = RunResult.sentOnEnd(outcome);
            if (text == null) return;
            // Kept off the engine, which must release the conversation whatever the send does; thrown once it has.
            try { reply.accept(text); }
            catch (RuntimeException e) { sendFailure.set(e); }
        };
        var outcome = StreamingAgentRunner.runOnCallerThread(new StreamingAgentRunner.TurnRequest(agent,
                conversation.id, conversation.channelType, conversation.peerId, userMessage, attachments, ownership,
                cb, null, null, stopNotice, null, false, null, send));
        var failed = sendFailure.get();
        if (failed != null) throw failed;
        return RunResult.of(outcome, conversation);
    }

    /** The callbacks of a turn no reader watches: its {@link TurnOutcome} says how it ended. */
    private static final StreamingCallbacks NO_READER = new StreamingCallbacks(_ -> { }, _ -> { }, _ -> { },
            _ -> { }, _ -> { }, _ -> { }, _ -> { }, () -> { });

    /**
     * {@link #runYieldResume}, sending the reply out on the conversation's channel (JCLAW-1272), or, on a voice
     * conversation, to the overlay open on it, which speaks it (JF-704). Web chat reads the persisted reply instead; a
     * conversation busy with another turn queues this one, and the queue's drain sends the reply when it runs.
     */
    public static void resumeAndDeliver(Agent agent, Conversation conversation) {
        resumeAndDeliver(agent, conversation, null);
    }

    /**
     * {@link #resumeAndDeliver(Agent, Conversation)} whose turn reads {@code notice}, the one {@link BackgroundCompletion}
     * holds for it, or nothing when it was withdrawn meanwhile.
     */
    static void resumeAndDeliver(Agent agent, Conversation conversation, @Nullable Long notice) {
        runYieldResume(agent, conversation, notice, true);
    }

    /**
     * JCLAW-21: sink-based entry point for scheduled task fires. No
     * {@link Conversation} is manufactured — each fire is a fresh agent
     * invocation with no per-fire history loaded — but the rest of the
     * runner machinery composes the same as it does for chat:
     * {@link SystemPromptAssembler} builds the system prompt,
     * {@link ToolCallLoopRunner#callWithToolLoop} drives the
     * LLM → tools → continuation cycle up to {@code chat.maxToolRounds},
     * and {@link ParallelToolExecutor} writes turns via the supplied
     * sink. The sink is the only persistence target — for the production
     * Tasks path that's a {@code TaskRunSink} writing to
     * {@code task_run_message}.
     *
     * <p><b>Stub Conversation:</b> a transient (not persisted)
     * {@link Conversation} carries the few metadata fields the loop
     * reads — {@code agent} for provider resolution,
     * {@code channelType=null} (the existing convention for non-chat
     * callers, per {@link llm.LlmProvider#chat}). The instance is never
     * passed to {@code ConversationService} or saved; only the loop's
     * helpers see it.
     *
     * <p>What this method skips vs the chat path:
     * <ul>
     *   <li>No {@link services.ConversationQueue} acquire — fires are
     *   scheduled, not queued by inbound traffic; each fire is a
     *   fresh agent run with no concurrent siblings on the same
     *   "conversation".</li>
     *   <li>No history load — every fire starts from a clean
     *   {@code [system, user]} message list.</li>
     *   <li>No compaction or context-window trim — small message list,
     *   no growth between fires.</li>
     *   <li>No audio attachments — Tasks accept only the
     *   {@code userPrompt} string. Image/audio attachment support
     *   ships as a separate Tasks-feature story.</li>
     *   <li>No streaming surface — Tasks run headless; transports
     *   render the final outcome from {@link TaskRunSink#onComplete}.</li>
     * </ul>
     *
     * <p>Reuses the chat per-turn round cap
     * ({@code chat.maxToolRounds}, default 100) — Hermes ships 90 by
     * default for the same reason, OpenClaw inherits per-agent. A
     * single shared cap keeps the loop body identical and the
     * operational dial single-pointed.
     *
     * @param agent      the executing agent
     * @param userPrompt the task's input text (typically {@code task.description})
     * @param sink       persistence target — {@link ConversationSink} for
     *                   tests that want to round-trip via the chat schema,
     *                   {@link TaskRunSink} for production task fires
     * @return outcome carrying the final assistant content and the
     * truncated flag (true when the model hit
     * {@code finish_reason=length} on the final turn), and the failed
     * call's exception when that content is the provider-error reply,
     * which {@code TaskExecutor} throws so the run fails
     */
    public static ToolCallLoopRunner.LoopOutcome runForTask(Agent agent, String userPrompt,
                                                            AgentExecutionSink sink) {
        return runForTask(agent, userPrompt, sink, null, null, null, null, null);
    }

    /**
     * The turn of an eval capture's case: {@link #runForTask(Agent, String, AgentExecutionSink)} inside
     * {@link DangerousActionGate#withEvalCapture}, its model boundaries taking the requests steered in {@code steer}'s
     * conversation (JF-205) while its tools still see no conversation (JF-912).
     *
     * @param steer the conversation whose steered requests join the turn, owned on its flag; null for none
     */
    public static ToolCallLoopRunner.LoopOutcome runForCapture(Agent agent, String userPrompt, AgentExecutionSink sink,
                                                               SteerJoin.@Nullable Source steer) {
        return DangerousActionGate.withEvalCapture(
                () -> runForTask(agent, userPrompt, sink, null, null, null, null, steer));
    }

    /**
     * JCLAW-1068 overload: {@code allowedTools} narrows this fire's toolset to a per-task
     * allow-list ({@code null} = the agent's full toolset). Applied to the {@code ToolDef}
     * list below, which is also what {@code ToolCallLoopRunner} turns into the JCLAW-883
     * dispatch guard — so a withheld tool is neither advertised nor executable.
     *
     * @param allowedTools  parsed {@code Task.enabledToolNames}, or {@code null}
     * @param taskName      names the task in the audit event; may be {@code null}
     * @param pinnedProvider {@code Task.modelProvider}; with {@code pinnedModelId}, the fire runs
     *                       on that model instead of the agent's
     * @param pinnedModelId  {@code Task.modelId}
     */
    public static ToolCallLoopRunner.LoopOutcome runForTask(Agent agent, String userPrompt,
                                                            AgentExecutionSink sink,
                                                            @Nullable Set<String> allowedTools,
                                                            @Nullable String taskName,
                                                            @Nullable String pinnedProvider,
                                                            @Nullable String pinnedModelId) {
        return runForTask(agent, userPrompt, sink, allowedTools, taskName, pinnedProvider, pinnedModelId, null);
    }

    @SuppressWarnings("java:S107") // the task's overrides, plus the conversation a capture steers in
    private static ToolCallLoopRunner.LoopOutcome runForTask(Agent agent, String userPrompt,
                                                             AgentExecutionSink sink,
                                                             @Nullable Set<String> allowedTools,
                                                             @Nullable String taskName,
                                                             @Nullable String pinnedProvider,
                                                             @Nullable String pinnedModelId,
                                                             SteerJoin.@Nullable Source steer) {
        Objects.requireNonNull(agent, EVT_CATEGORY_AGENT);
        Objects.requireNonNull(userPrompt, "userPrompt");
        Objects.requireNonNull(sink, "sink");

        Tx.run(() -> sink.appendUserMessage(userPrompt, null));
        // Here, not in runTaskTurn: a fallback turn runs that again, and the warning is one per fire.
        TaskToolPolicy.warnOfUnofferedActions(TaskToolPolicy.forSubagents(allowedTools), taskName, agent.name,
                McpConnectionManager::listedActions);
        // JF-386: an entry marked for subagents only reaches them through the list they inherit, never this run.
        var ownRunTools = TaskToolPolicy.forOwnRun(allowedTools);

        var stubConv = new Conversation();
        stubConv.agent = agent;
        applyTaskModelPin(stubConv, agent, taskName, pinnedProvider, pinnedModelId);

        var route = TurnRouting.decide(agent, stubConv, userPrompt, null, null);
        if (route == null && TurnRouting.usesRouter(agent, stubConv)) {
            Tx.run(() -> sink.appendAssistantMessage(TurnRouting.ROUTER_UNAVAILABLE_ERROR, null));
            return new ToolCallLoopRunner.LoopOutcome(TurnRouting.ROUTER_UNAVAILABLE_ERROR);
        }
        if (route == null) {
            return FallbackTurn.run(agent, stubConv,
                    () -> runTaskTurn(agent, userPrompt, sink, ownRunTools, taskName, stubConv, steer));
        }
        return RoutedTurn.callWith(route, stubConv,
                () -> runTaskTurn(agent, userPrompt, sink, ownRunTools, taskName, stubConv, steer));
    }

    /**
     * What a subagent inherits from the fire of {@code taskRunId}'s task, on an unsaved
     * conversation so a fire-started child reads it the way a chat-started one reads its parent
     * conversation: the task's model pin as the overrides {@link #runForTask} fires on, and the
     * task's tool allow-list. Null outside a task fire.
     */
    public static @Nullable Conversation taskFireParent(@Nullable Long taskRunId) {
        if (taskRunId == null) return null;
        return Tx.run(() -> {
            TaskRun run = TaskRun.findById(taskRunId);
            if (run == null || run.task == null) return null;
            var carrier = new Conversation();
            carrier.agent = run.task.agent;
            applyTaskModelPin(carrier, run.task.agent, run.task.name, run.task.modelProvider, run.task.modelId);
            carrier.enabledToolNames = run.task.enabledToolNames;
            return carrier;
        });
    }

    // The pin rides the conversation override, so routing, the fire log and the call all see it.
    // A pin naming an unconfigured provider is dropped, so the fire runs on the agent's own model rather than failing.
    private static void applyTaskModelPin(Conversation stubConv, Agent agent, @Nullable String taskName,
                                          @Nullable String provider, @Nullable String modelId) {
        if (provider == null || modelId == null) return;
        if (!ModelRouter.isRouter(provider, modelId) && ProviderRegistry.get(provider) == null) {
            EventLogger.warn("llm", agent.name, null,
                    "Task '%s' pins %s / %s, which is not configured; firing on the agent's model instead"
                            .formatted(taskName, provider, modelId));
            return;
        }
        stubConv.modelProviderOverride = provider;
        stubConv.modelIdOverride = modelId;
    }

    /**
     * A task fire from prologue to persisted reply, against {@code stubConv}; see {@link #runForTask}.
     *
     * <p>JCLAW-1021: the loop runs with no conversation id, so the dangerous-tool gate has nothing to read an
     * origin from. Hand it the channel recorded on the Task at creation; an unrecorded one stays null and the
     * gate fails closed. JF-148: the prompt and the tool list are built inside that binding too, since what
     * {@link #fireOffersOwnerTools} answers depends on it.
     */
    private static ToolCallLoopRunner.LoopOutcome runTaskTurn(Agent agent, String userPrompt, AgentExecutionSink sink,
                                                              @Nullable Set<String> allowedTools,
                                                              @Nullable String taskName, Conversation stubConv,
                                                              SteerJoin.@Nullable Source steer) {
        // JCLAW-414: a task fire is the one path that can be operator-canceled
        // mid-run; hand the TaskRun id to the loop so its checkpoints can poll
        // the cancel flag. null for any non-task sink (no-op checkpoint).
        Long taskRunId = (sink instanceof TaskRunSink trs) ? trs.taskRunId() : null;
        return DangerousActionGate.withFireOrigin(taskFireOrigin(taskRunId), taskRunId, () ->
                runTaskTurnInFire(agent, userPrompt, sink, allowedTools, taskName, stubConv, taskRunId, steer));
    }

    @SuppressWarnings("java:S107") // runTaskTurn's inputs, plus the fire's TaskRun
    private static ToolCallLoopRunner.LoopOutcome runTaskTurnInFire(Agent agent, String userPrompt,
                                                                    AgentExecutionSink sink,
                                                                    @Nullable Set<String> allowedTools,
                                                                    @Nullable String taskName, Conversation stubConv,
                                                                    @Nullable Long taskRunId,
                                                                    SteerJoin.@Nullable Source steer) {
        // The fire path runs on db-scheduler's virtual-thread carrier with
        // no JPA Tx, as a chat turn's thread holds none (its routes are
        // @NoTransaction, JCLAW-199): recallForTurn below relies on that to
        // commit on its own. SystemPromptAssembler reads McpServer via
        // McpServerCatalog, and ToolRegistry.getToolDefsForAgent reads
        // AgentToolConfig — both need a live EntityManager. Bundle them
        // into one short Tx that commits well before the long-running LLM
        // call below, preserving the "no Tx during LLM" design while
        // letting the assembler / tool-registry stay tx-agnostic.
        record Prelude(SystemPromptAssembler.AssembledPrompt assembled, List<ToolDef> tools) {
        }
        var ownerTools = fireOffersOwnerTools(taskRunId);
        var guestOfMain = DangerousActionGate.guestTurnInMainsWorkspace(agent, null);
        // JCLAW-960: embed outside any Tx, so no pooled connection is held across the round-trip; then the
        // memories, in a Tx of their own, so a recall error cannot doom the prelude's (JF-1090).
        var queryEmbedding = QueryEmbedPrefetch.embed(userPrompt);
        var memories = SystemPromptAssembler.recallForTurn(agent, userPrompt, queryEmbedding, null);
        var prelude = Tx.run(() -> new Prelude(
                SystemPromptAssembler.assemble(agent, userPrompt,
                        ToolRegistry.turnDisabled(agent, allowedTools, ownerTools, guestOfMain), null,
                        queryEmbedding, null, memories),
                ToolRegistry.forTurn(TaskToolPolicy.restrict(ToolRegistry.getToolDefsForAgent(agent),
                        allowedTools, taskName, agent.name), ownerTools, guestOfMain,
                        DangerousActionGate.captureOffersShell(agent))));
        var assembled = prelude.assembled();
        var tools = prelude.tools();

        var history = List.of(ChatMessage.system(assembled.systemPrompt()), ChatMessage.user(userPrompt));
        var withheldSkills = AgentPromptPreparer.withheldFor(assembled, ownerTools);
        // Task fires reuse the same clock and recall placement as the streaming path: as
        // a trailing message, not in the system prompt (see CurrentTimeInjector).
        var messages = CurrentTimeInjector.inject(history, assembled.recalledMemories(), withheldSkills);
        // Fires carry no attachments.
        var source = AgentPromptPreparer.sourceOf(new MessageHydrator.Hydration(history, List.of(), List.of(), List.of()),
                agent, stubConv, tools, MediaAccess.forTurn(agent, tools), assembled.recalledMemories() + withheldSkills,
                messages, history.size());

        var providerName = ModelResolver.effectiveModelProvider(agent, stubConv);
        var primary = providerName != null ? ProviderRegistry.get(providerName) : null;
        if (primary == null) {
            var error = missingProviderError(providerName);
            EventLogger.error("llm", agent.name, null, error);
            Tx.run(() -> sink.appendAssistantMessage(error, null));
            return new ToolCallLoopRunner.LoopOutcome(error);
        }
        var fallback = TurnModel.agentsFallback(agent, stubConv);

        EventLogger.info("llm", agent.name, null,
                "Task fire: calling %s / %s".formatted(
                        primary.config().name(),
                        ModelResolver.effectiveModelId(agent, stubConv)));

        long loopStartNs = System.nanoTime();
        var turnUsage = new TurnUsage();
        turnUsage.recordedOn(primary.config().name(), Objects.requireNonNull(
                ModelResolver.effectiveModelId(agent, stubConv), "agent has no model configured"));
        var outcome = LlmProvider.callCountingRounds(turnUsage, () -> ToolCallLoopRunner.callWithToolLoop(
                agent, stubConv, null, messages, tools, primary, fallback, List.of(), List.of(),
                sink, taskRunId, maxToolRounds(), null,
                steer == null ? null : steer.turnFlag(), steer == null ? null : steer.conversationId(), source));

        final var response = outcome.content();
        final var truncated = outcome.truncated();
        // A run whose every call failed ends in an error reply that counted no round, so it has no usage to record.
        final var usageJson = turnUsage.hasProviderUsage() || turnUsage.hasJtokkitUsage()
                ? UsageMetricsBuilder.buildUsageJson(turnUsage,
                        ModelResolver.resolveModelInfo(agent, stubConv, servingProvider(stubConv, primary)).orElse(null),
                        Duration.ofNanos(System.nanoTime() - loopStartNs), agent, stubConv)
                : null;
        Tx.run(() -> sink.appendAssistantMessage(response, null, usageJson, null, truncated));
        return outcome;
    }

    /** The provider {@code conversation}'s turn ended on: {@code primary}, or the one a routed turn was handed to since. */
    private static LlmProvider servingProvider(Conversation conversation, LlmProvider primary) {
        var routed = RoutedTurn.current(conversation);
        var active = routed == null ? null : ProviderRegistry.get(routed.active().provider());
        return active == null ? primary : active;
    }

    /**
     * JCLAW-1021: the origin channel recorded on the Task behind {@code taskRunId}, or
     * {@code null} for a non-task run and for a Task written before the column existed.
     * Null is untrusted, so an unresolvable origin fails closed rather than inheriting
     * the operator's trust. Public so a test in the default package can pin the
     * resolution the fire's trust decision rests on.
     */
    public static @Nullable String taskFireOrigin(@Nullable Long taskRunId) {
        if (taskRunId == null) {
            return null;
        }
        return Tx.run(() -> {
            TaskRun run = TaskRun.findById(taskRunId);
            return run == null || run.task == null ? null : run.task.originChannel;
        });
    }

    /**
     * JF-148: whether a fire of {@code taskRunId}'s task is offered the owner-only tools ({@code jclaw_api}): the
     * fire's origin is the operator's, or the task was made where the owner read the reply alone
     * ({@link models.Task#ownerReadsAlone}). Read inside the fire's {@link DangerousActionGate#withFireOrigin}.
     */
    public static boolean fireOffersOwnerTools(@Nullable Long taskRunId) {
        if (DangerousActionGate.operatorTurn(null)) return true;
        if (taskRunId == null) return false;
        return Tx.run(() -> {
            TaskRun run = TaskRun.findById(taskRunId);
            return run != null && run.task != null && Boolean.TRUE.equals(run.task.ownerReadsAlone);
        });
    }

    /**
     * The sync turn on a conversation it owns at {@code generation}, or, when it does not {@code release} it, inside
     * the turn that does. {@code turnCancel} is the owner's flag, which an operator stop sets (JF-197): the turn then
     * ends at its next checkpoint, or at its refused reply, as a {@link RunResult#stopped} result.
     *
     * <p>{@code reply} is sent the turn's {@link RunResult#channelText} before the conversation is released (JF-263): a
     * channel's send can be several messages, and the reply of a message waiting behind the turn must not land among
     * them. A send that throws still releases, then propagates.
     */
    @SuppressWarnings("java:S107") // the turn's inputs, its ownership, cancel flag and reply
    private static RunResult runAfterAcquire(Agent agent, Conversation conversation, String userMessage,
                                             @Nullable List<AttachmentService.Input> attachments, long generation,
                                             boolean fenced, boolean releases, @Nullable AtomicBoolean turnCancel,
                                             @Nullable Consumer<String> reply) {
        final Long conversationId = conversation.id;
        // JCLAW-21: every persistence write inside the runner routes
        // through this sink. ConversationSink keeps existing chat
        // semantics (re-fetch managed entity, delegate to
        // ConversationService); TaskRunSink overrides the same surface
        // to write into task_run_message. Constructed at the boundary
        // where AgentRunner takes responsibility for the conversation.
        // Fenced on the acquired generation, so an inline child's rows in a stopped parent conversation drop.
        final var sink = releases
                ? ConversationSink.owningTurn(conversation, fenced, generation, turnCancel, List.of())
                : ConversationSink.insideParentTurn(conversation, fenced, generation, turnCancel);
        // Non-streaming callers (background jobs, webhook follow-ups) have
        // no pre-runner queue-accept timestamp, so queue_wait is naturally
        // skipped. Every other segment is captured, which is why
        // scheduled turns now show up in the Chat Performance dashboard
        // (channel-partitioned per JCLAW-102).
        var trace = LatencyTrace.forTurn(conversation.channelType, null);
        trace.conversationId(conversationId);
        trace.mark(LatencyTrace.PROLOGUE_REQUEST_PARSED);
        @Nullable TurnBroadcast broadcast = null;
        @Nullable RunResult result = null;
        @Nullable RuntimeException failure = null;

        // JCLAW-882: bind the turn to this thread so every provider dispatch below
        // — the tool loop's rounds, plus any compaction/summarization call the
        // prologue makes — counts against this turn's llm_call_count. The binding
        // closes before the finally block ends the trace.
        try (var _ = LatencyTrace.bind(trace)) {
            // Until this path streams (JF-203), its watchers get the turn's start, each round's tool frames and its
            // end, never tokens: the sync loop retries after output. An inline child's frames join its parent's turn.
            broadcast = releases
                    ? TurnBroadcast.owning(conversationId, generation, turnCancel)
                    : TurnBroadcast.joining(conversationId);
            var turnBroadcast = broadcast;
            result = unlessStopped(turnCancel, sink, conversationId, () -> runBoundTurn(agent, conversation,
                    userMessage, attachments, sink, trace, turnBroadcast, turnCancel));
            return result;
        } catch (RuntimeException e) {
            failure = e;
            throw e;
        } finally {
            trace.mark(LatencyTrace.TERMINAL_SENT);
            trace.end();
            if (sink.droppedRows() > 0) {
                StreamingAgentRunner.logDroppedRows(agent, conversation.channelType, sink);
            }
            EventLogger.flush();
            if (broadcast != null) broadcast.endWith(result, failure);
            try {
                var text = result == null ? null : result.channelText();
                if (reply != null && text != null) reply.accept(text);
            } finally {
                if (releases) {
                    // JF-219: armed until the release, so a stop any time before it kills the runs the turn yielded on.
                    var yieldedOn = result != null && result.yielded() ? result.yieldedRunIds() : List.<Long>of();
                    try (var _ = ToolCallLoopRunner.killOnCancel(turnCancel, yieldedOn)) {
                        QueueDrainOrchestrator.processQueueDrain(conversationId, generation);
                    }
                }
            }
        }
    }

    /**
     * {@code turn}'s result, or a stopped one when a stop set {@code turnCancel} before the turn's last write, so that
     * {@code sink} refused it. A stop that lands once the reply is saved leaves the reply as the result.
     */
    private static RunResult unlessStopped(@Nullable AtomicBoolean turnCancel, ConversationSink sink,
                                           Long conversationId, Supplier<RunResult> turn) {
        try {
            var result = turn.get();
            if (turnCancel == null || !turnCancel.get() || !sink.refused()) return result;
        } catch (TurnStoppedException _) {
            // Thrown only once turnCancel is set.
        }
        boolean notice = turnCancel != null
                && ConversationQueue.channelStop(turnCancel) == ConversationQueue.ChannelStop.NOTICE;
        return RunResult.stoppedIn(Tx.run(() -> ConversationService.findById(conversationId)), notice);
    }

    /** {@link #runAfterAcquire}'s turn, inside its trace binding. */
    @SuppressWarnings("java:S107") // the turn's inputs, its sink and trace, where its frames go, and its cancel flag
    private static RunResult runBoundTurn(Agent agent, Conversation conversation, String userMessage,
                                          @Nullable List<AttachmentService.Input> attachments,
                                          AgentExecutionSink sink, LatencyTrace trace, TurnBroadcast broadcast,
                                          @Nullable AtomicBoolean turnCancel) {
        final Long conversationId = conversation.id;
        // JCLAW-291: cooperative-cancel checkpoint at the conversation-forward
        // boundary. If a /subagent kill landed between queue acquire and now,
        // bail before we burn any LLM budget or persist any state. Inside
        // runAfterAcquire's try so a RunCancelledException still runs the finally
        // that releases queue ownership (trace end/flush/processQueueDrain).
        checkSubagentCancel(conversation);
        checkTurnCancel(turnCancel);

        // JCLAW-1222: a conversation on the model router gets its model first, bound for the whole turn.
        var embedding = QueryEmbedPrefetch.startForRoutedTurn(agent, conversation, userMessage, trace);
        var route = TurnRouting.decide(agent, conversation, userMessage, attachments, conversation.channelType, trace);
        if (route == null && TurnRouting.usesRouter(agent, conversation)) {
            Tx.run(() -> {
                sink.appendUserMessage(userMessage, attachments);
                sink.appendAssistantMessage(TurnRouting.ROUTER_UNAVAILABLE_ERROR, null);
            });
            broadcast.requestSaved(sink.savedRequestId());
            broadcast.init(agent, conversation);
            return new RunResult(TurnRouting.ROUTER_UNAVAILABLE_ERROR,
                    Tx.run(() -> ConversationService.findById(conversationId)));
        }
        if (route == null) {
            return FallbackTurn.run(agent, conversation,
                    () -> runPreparedTurn(agent, conversation, userMessage, attachments, sink, trace, broadcast,
                            turnCancel));
        }
        return QueryEmbedPrefetch.callWith(embedding, () -> RoutedTurn.callWith(route, conversation,
                () -> runPreparedTurn(agent, conversation, userMessage, attachments, sink, trace, broadcast,
                        turnCancel)));
    }

    /** The sync turn from prologue to persisted reply; {@link #runAfterAcquire} owns the trace and the queue. */
    @SuppressWarnings("java:S107") // runBoundTurn's call surface
    private static RunResult runPreparedTurn(Agent agent, Conversation conversation, String userMessage,
                                             @Nullable List<AttachmentService.Input> attachments,
                                             AgentExecutionSink sink, LatencyTrace trace, TurnBroadcast broadcast,
                                             @Nullable AtomicBoolean turnCancel) {
        final Long conversationId = conversation.id;

        // Short setup transaction: persist user message, assemble prompt, resolve provider.
        // Re-fetch the conversation by ID so it is managed in this persistence context.
        // Callers pass entities that were loaded in a separate, already-committed
        // Tx.run() — those are detached and would throw PersistentObjectException on save().
        var preparedOpt = AgentPromptPreparer.prepareSyncData(agent, userMessage, attachments, conversationId, sink,
                trace);
        // After the user row commits, as a streamed turn's init is, so a watcher that reloads on it sees the row.
        broadcast.requestSaved(sink.savedRequestId());
        broadcast.init(agent, conversation);

        if (preparedOpt.isEmpty()) {
            return new RunResult(missingProviderError(ModelResolver.effectiveModelProvider(agent, conversation)),
                    Tx.run(() -> ConversationService.findById(conversationId)));
        }
        var prepared = preparedOpt.orElseThrow();

        trace.mark(LatencyTrace.PROLOGUE_PROMPT_BUILT);

        // Compression → compaction → context-window trim → audio/vision/video
        // capability rewrite, all outside the prologue Tx (LLM calls inside).
        prepared = AgentPromptPreparer.rewriteSyncMedia(prepared, agent, conversation, conversationId);
        trace.mark(LatencyTrace.PROLOGUE_PROMPT_ASSEMBLED);

        trace.mark(LatencyTrace.PROLOGUE_DONE);
        long loopStartNs = System.nanoTime();
        var turnUsage = new TurnUsage();
        turnUsage.recordedOn(prepared.primary().config().name(), Objects.requireNonNull(
                ModelResolver.effectiveModelId(agent, conversation), "agent has no model configured"));
        var loopInput = prepared;
        var frames = new ToolCallLoopRunner.RoundFrames(broadcast::status, broadcast::toolCall);
        // LLM call loop — no transaction open, JDBC connection back in pool
        var outcome = LlmProvider.callCountingRounds(turnUsage, () -> ToolCallLoopRunner.callWithToolLoop(agent,
                conversation, conversationId, loopInput.messages(), loopInput.tools(), loopInput.primary(),
                loopInput.fallback(), loopInput.audioBearers(), loopInput.imageBearers(), sink,
                null, maxToolRounds(), frames, turnCancel, conversationId,  // JCLAW-414: chat path is not task-cancellable
                loopInput.source()));
        var served = servingProvider(conversation, loopInput.primary());
        var response = outcome.content();
        var truncated = outcome.truncated();
        trace.mark(LatencyTrace.STREAM_BODY_END);

        // JCLAW-273: yielded response — no final assistant message to
        // persist. The parent agent's turn ended cleanly after the
        // subagent_yield tool call; the resume re-invocation will
        // arrive from tools.SubagentSpawnTool#runAsyncAndAnnounce once
        // the child terminates. Return immediately so the caller sees
        // YIELDED_RESPONSE on the RunResult.
        if (YIELDED_RESPONSE.equals(response)) {
            EventLogger.info(EVT_CATEGORY_AGENT, agent.name, conversation.channelType,
                    "Parent turn suspended via subagent_yield");
            var updatedConv = Tx.run(() -> ConversationService.findById(conversationId));
            return new RunResult(response, updatedConv, false, outcome.yieldedRunIds());
        }

        // A turn whose every call failed ends in an error reply that counted no round, so it has no usage to record.
        var usageJson = turnUsage.hasProviderUsage() || turnUsage.hasJtokkitUsage()
                ? UsageMetricsBuilder.buildUsageJson(turnUsage,
                        ModelResolver.resolveModelInfo(agent, conversation, served).orElse(null),
                        Duration.ofNanos(System.nanoTime() - loopStartNs), agent, conversation)
                : null;

        // Short persistence transaction: final assistant message.
        // Conversation may have been deleted between LLM call and persist
        // (loadtest cleanup, manual UI delete, etc.); ConversationSink
        // logs + skips internally rather than inserting a row with a
        // null FK.
        boolean committed = sink.commitReply(() ->
                sink.appendAssistantMessage(response, null, usageJson, null, truncated));
        if (committed) {
            CompactionGate.afterReply(agent, conversation, served, turnUsage);
        }

        EventLogger.info("llm", agent.name, conversation.channelType,
                "Response generated (%d chars%s)".formatted(response.length(),
                        truncated ? ", TRUNCATED" : ""));

        // JCLAW-39: async memory auto-capture for the completed turn. Runs on
        // its own virtual thread after the reply is persisted, so it never
        // blocks the response. No-op in test mode / when disabled.
        if (committed) {
            MemoryAutoCapture.captureAsync(agent, conversationId, sink.requestId(), userMessage, response);
        }
        if (committed) ChecklistCloseout.afterReply(agent, conversationId, response, truncated);

        var updatedConversation = Tx.run(() -> ConversationService.findById(conversationId));
        return new RunResult(response, updatedConversation, truncated);
    }

    /**
     * Run the agent with streaming. Resolves the conversation inside the virtual thread
     * so it commits in its own transaction before inserting messages.
     *
     * @param agent          the executing agent
     * @param conversationId persisted Conversation id, or {@code null} when
     *                       the channel hasn't created one yet (the runner
     *                       creates one inside the virtual thread)
     * @param channelType    {@code "web"}, {@code "telegram"},
     *                       {@code "slack"}, {@code "whatsapp"}
     * @param peerId         channel-specific peer identifier (Telegram chat
     *                       id, Slack channel id, WhatsApp e.164, or
     *                       {@code null} for web)
     * @param userMessage    the user's input text
     * @param isCancelled    flag the transport flips on disconnect or /stop
     * @param cb             event callbacks for SSE / streaming transports
     * @param acceptedAtNs   {@code System.nanoTime()} of when the inbound
     *                       message entered the process. Web controllers
     *                       forward the Netty-set stamp so {@code queue_wait}
     *                       can be measured; Telegram polling, scheduled
     *                       tasks, and other channels without a pre-runner
     *                       timestamp pass {@code null}. A
     *                       {@link LatencyTrace} is always constructed
     *                       inside the virtual thread, so every channel
     *                       contributes to the performance histograms.
     */
    @SuppressWarnings("java:S107") // Streaming entrypoint signature retained for binary compat with channel callers
    public static void runStreaming(Agent agent, @Nullable Long conversationId, String channelType, String peerId,
                                    String userMessage,
                                    AtomicBoolean isCancelled,
                                    StreamingCallbacks cb,
                                    @Nullable Long acceptedAtNs) {
        runStreaming(agent, conversationId, channelType, peerId, userMessage,
                isCancelled, cb, acceptedAtNs, null);
    }

    /**
     * JCLAW-25 vision variant. Each attachment's staged file is moved into
     * the conversation's attachments directory and recorded as a
     * {@link models.MessageAttachment} row on the user message.
     *
     * @param agent          the executing agent
     * @param conversationId persisted Conversation id (see no-attachments
     *                       overload)
     * @param channelType    channel identifier
     * @param peerId         channel-specific peer identifier
     * @param userMessage    the user's input text
     * @param isCancelled    cancellation flag
     * @param cb             event callbacks
     * @param acceptedAtNs   {@code System.nanoTime()} at process entry
     * @param attachments    per-file metadata the frontend roundtripped
     *                       from the prior {@code /api/chat/upload}
     *                       response
     */
    @SuppressWarnings("java:S107") // Streaming entrypoint signature retained for binary compat with channel callers
    public static void runStreaming(Agent agent, @Nullable Long conversationId, String channelType, String peerId,
                                    String userMessage,
                                    AtomicBoolean isCancelled,
                                    StreamingCallbacks cb,
                                    @Nullable Long acceptedAtNs,
                                    @Nullable List<AttachmentService.Input> attachments) {
        StreamingAgentRunner.runStreaming(agent, conversationId, channelType, peerId, userMessage,
                isCancelled, cb, acceptedAtNs, attachments, null);
    }

    /**
     * A web turn {@code tab}, the chat stream that sent it, streams: it gets each frame the conversation's watchers get,
     * the same bytes, built once (JF-209), and its terminal once {@code cb}'s terminal callback sends it
     * ({@link TurnBroadcast.Tab#sendTerminal}). {@code cb} gets every callback, as {@link #runStreaming}'s does.
     */
    @SuppressWarnings("java:S107") // runStreaming's surface plus the request's stream
    public static void runStreamingToTab(Agent agent, @Nullable Long conversationId, String peerId, String userMessage,
                                         AtomicBoolean isCancelled, StreamingCallbacks cb, TurnBroadcast.Tab tab,
                                         @Nullable Long acceptedAtNs,
                                         @Nullable List<AttachmentService.Input> attachments) {
        StreamingAgentRunner.runStreaming(agent, conversationId, ChannelType.WEB.value, peerId, userMessage,
                isCancelled, cb, acceptedAtNs, attachments, null, null, tab, null);
    }

    /**
     * {@link #runStreaming} for a message whose sender waits on its reply, as the voice overlay does (JF-702): the turn
     * runs on {@code waiter}'s flag. When another turn holds the conversation the message queues, {@code cb} completes
     * with the queued notice once {@link ConversationQueue.Waiter#queued} is true, and the reply goes to
     * {@code waiter} once the message runs.
     */
    @SuppressWarnings("java:S107") // runStreaming's surface, with the waiter's flag as the turn's
    public static void runStreamingWithWaiter(Agent agent, Long conversationId, String channelType, String peerId,
                                              String userMessage, StreamingCallbacks cb, @Nullable Long acceptedAtNs,
                                              @Nullable List<AttachmentService.Input> attachments,
                                              ConversationQueue.Waiter waiter) {
        StreamingAgentRunner.runStreaming(agent, conversationId, channelType, peerId, userMessage, waiter.cancel(), cb,
                acceptedAtNs, attachments, null, null, null, waiter);
    }

    /**
     * Start a web chat turn that no request holds (JF-202). It runs as {@link #runStreaming} runs a web turn, and its
     * frames reach its conversation's {@link services.ConversationTurnStream} the same way, but its cancel flag is its
     * own, so only an operator stop ({@link ConversationQueue#stopOperatorTurn}) ends it early. The future completes
     * once the turn has started or queued, before the model is called, or once it has failed to.
     *
     * @param cb the turn's own callbacks, which its frames reach as well
     */
    public static CompletableFuture<TurnStart> startStreaming(
            Agent agent, @Nullable Long conversationId, String peerId, String userMessage, StreamingCallbacks cb,
            @Nullable Long acceptedAtNs, @Nullable List<AttachmentService.Input> attachments) {
        var admission = new CompletableFuture<TurnStart>();
        StreamingAgentRunner.runStreaming(agent, conversationId, ChannelType.WEB.value, peerId, userMessage,
                new AtomicBoolean(false), cb, acceptedAtNs, attachments, admission);
        return admission;
    }

    /**
     * The streaming engine's turn on the calling thread, returning how it ended once {@code cb}'s terminal callback has
     * run (JF-203). The thread's bindings reach the turn, as {@link #runStreaming}'s forked thread drops them: an inline
     * subagent's run marker, the current subagent run, the event-log capture. With no {@code reader}, its calls keep the
     * sync engine's retries and failover until a view of the conversation may have seen a delta, and a failure the sync
     * engine answers ends in that reply, saved. An {@link Error} the turn hits is rethrown once the turn has ended
     * through {@code cb}'s error callback.
     *
     * @param ownership  how the turn holds the conversation's queue, and with it what may stop the turn
     * @param cb         the turn's callbacks; its terminal one runs on this thread
     * @param reader     whether {@code cb} shows the turn's output as it streams
     * @param stopNotice where a stop's notice goes, for a channel turn that acquires the queue; else null
     */
    @SuppressWarnings("java:S107") // a turn's inputs, how it holds its conversation, its callbacks and who reads them
    public static TurnOutcome runStreamingOnCallerThread(Agent agent, Conversation conversation, String userMessage,
                                                         @Nullable List<AttachmentService.Input> attachments,
                                                         TurnOwnership ownership, StreamingCallbacks cb,
                                                         boolean reader, @Nullable Predicate<String> stopNotice) {
        return StreamingAgentRunner.runOnCallerThread(new StreamingAgentRunner.TurnRequest(agent, conversation.id,
                conversation.channelType, conversation.peerId, userMessage, attachments, ownership, cb, null, null,
                stopNotice, null, reader));
    }

    /**
     * Test-only: call {@code observer} with the conversation's id on a streamed turn's thread each time the turn is about
     * to save its request's USER row, once it has found the conversation and holds its queue, so a test can delete the
     * conversation in between (JF-952). Process-global: it hears every turn, so it must keep to the caller's own. Returns
     * the handle that removes it.
     */
    public static Runnable observeRequestSavesForTest(Consumer<Long> observer) {
        REQUEST_SAVE_OBSERVERS.add(observer);
        return () -> REQUEST_SAVE_OBSERVERS.remove(observer);
    }

    /** Tells what {@link #observeRequestSavesForTest} registered that a turn is about to save its request's USER row. */
    static void requestAboutToBeSaved(Long conversationId) {
        REQUEST_SAVE_OBSERVERS.forEach(observer -> observer.accept(conversationId));
    }

    /**
     * Test-only: call {@code observer} with the conversation's id on a streamed turn's thread each time the commit of its
     * request's USER row has ended, saved, refused, skipped or failed, before the turn settles the files staged for it, so
     * a test can stop the turn in between (JF-1047). Process-global: it hears every turn, so it must keep to the caller's
     * own. Returns the handle that removes it.
     */
    public static Runnable observeRequestCommitsForTest(Consumer<Long> observer) {
        REQUEST_COMMIT_OBSERVERS.add(observer);
        return () -> REQUEST_COMMIT_OBSERVERS.remove(observer);
    }

    /** Tells what {@link #observeRequestCommitsForTest} registered that a turn's commit of its request has ended. */
    static void requestCommitted(Long conversationId) {
        REQUEST_COMMIT_OBSERVERS.forEach(observer -> observer.accept(conversationId));
    }

    /**
     * Test-only: call {@code observer} with the conversation's id on a streamed turn's thread each time the turn, its
     * request not saved, has settled the files staged for it, before the turn releases the conversation, so a test can
     * stop the turn in between (JF-951); and on a drain thread whose read of its conversation failed, once it has settled
     * its requests' files, before it releases the conversation (JF-1017). Process-global: it hears every turn, so it must
     * keep to the caller's own. Returns the handle that removes it.
     */
    public static Runnable observeUnsavedRequestsForTest(Consumer<Long> observer) {
        UNSAVED_REQUEST_OBSERVERS.add(observer);
        return () -> UNSAVED_REQUEST_OBSERVERS.remove(observer);
    }

    /**
     * Tells what {@link #observeUnsavedRequestsForTest} registered that a turn, or a drain whose read of its conversation
     * failed, has settled its unsaved request's files.
     */
    static void requestLeftUnsaved(Long conversationId) {
        UNSAVED_REQUEST_OBSERVERS.forEach(observer -> observer.accept(conversationId));
    }

    /**
     * Agent id as a string for latency-metric tagging (JCLAW-515); null for a null/transient agent.
     * Package-private so the extracted {@link AgentPromptPreparer} / {@link StreamingAgentRunner} (JCLAW-678) share it.
     */
    static @Nullable String agentIdOf(@Nullable Agent agent) {
        return agent == null || agent.id == null ? null : agent.id.toString();
    }


    // --- Internal ---


    /**
     * Shared webhook message handler: resolve agent route, find/create conversation,
     * run the agent synchronously, and send the response via the provided sender.
     *
     * @param channelType  channel identifier ("slack", "telegram", "whatsapp")
     * @param peerId       channel-specific peer/chat ID
     * @param text         inbound message text
     * @param sendResponse callback to deliver the response (receives peerId and response text)
     * @param sendNoRoute  callback when no agent is routed (receives peerId); may be null to silently drop
     */
    public static void processWebhookMessage(String channelType, String peerId, String text,
                                             BiConsumer<String, String> sendResponse,
                                             Consumer<String> sendNoRoute) {
        ChannelInboundDispatcher.processWebhookMessage(channelType, peerId, text, sendResponse, sendNoRoute);
    }

    /**
     * Binding-first inbound dispatch used by the Telegram channel. The caller has
     * already resolved (bot token → binding → agent) and verified the sender, so
     * we skip {@link AgentRouter} entirely and hand the message straight to the
     * bound agent. Conversation persistence still keys on (agent, channelType,
     * peerId) so history per end-user is preserved.
     *
     * @param agent        the bound agent the caller already resolved
     * @param channelType  channel identifier
     * @param peerId       channel-specific peer id (per-user conversation key)
     * @param text         inbound message text
     * @param sendResponse callback to deliver the response (receives
     *                     {@code peerId} and response text)
     */
    public static void processInboundForAgent(Agent agent, String channelType, String peerId,
                                              String text, BiConsumer<String, String> sendResponse) {
        ChannelInboundDispatcher.processInboundForAgent(agent, channelType, peerId, text, sendResponse);
    }

    /**
     * Streaming-aware counterpart to {@link #processInboundForAgent}: wires
     * LLM tokens into a {@link ChannelStreamingSink} so the user
     * sees progressive edits rather than waiting for the full response
     * (JCLAW-94). {@link #runStreaming} starts its own virtual thread, so
     * this call returns before queue acquisition; the sink is
     * sealed asynchronously when the LLM call completes.
     *
     * <p>The sink receives text-only tokens (reasoning and status callbacks
     * are no-ops). On completion the full response is handed to
     * {@link ChannelStreamingSink#seal}, which on Telegram either performs
     * one final HTML edit or falls back to the chunked planner path for
     * oversize / media-rich responses.
     *
     * @param agent       the bound agent
     * @param channelType channel identifier
     * @param peerId      channel-specific peer id
     * @param text        inbound message text
     * @param sinkFactory factory that returns a streaming sink for the
     *                    given message id; called inside the streaming
     *                    virtual thread once the persisted message id is
     *                    known
     */
    public static CompletionStage<?> processInboundForAgentStreaming(
            Agent agent, String channelType, String peerId, String text,
            Function<Long, ChannelStreamingSink> sinkFactory) {
        return ChannelInboundDispatcher.processInboundForAgentStreaming(agent, channelType, peerId, text, sinkFactory);
    }

    /**
     * JCLAW-136 overload: accepts inbound file attachments (images, audio,
     * documents, video) alongside the text. The caller (webhook or polling
     * runner) has already resolved Telegram file_ids via Bot API getFile and
     * streamed the bytes into the agent's {@code attachments/staging}
     * directory, so each {@link services.AttachmentService.Input} points at
     * a real staged file the runner can finalize. Empty list is the
     * text-only path — same behavior as before.
     *
     * @param agent       the bound agent
     * @param channelType channel identifier
     * @param peerId      channel-specific peer id
     * @param text        inbound message text
     * @param sinkFactory factory that returns a streaming sink for the
     *                    given message id
     * @param attachments staged file metadata to finalize against the new
     *                    user message; empty list is the text-only path
     */
    public static CompletionStage<?> processInboundForAgentStreaming(
            Agent agent, String channelType, String peerId, String text,
            Function<Long, ChannelStreamingSink> sinkFactory,
            List<AttachmentService.Input> attachments) {
        return ChannelInboundDispatcher.processInboundForAgentStreaming(agent, channelType, peerId, text,
                sinkFactory, attachments);
    }

    /**
     * Chat-type-aware variant: stamps the Telegram {@code chat.type} onto the
     * conversation at creation so {@link ConversationService#effectiveHistoryLimit}
     * (and any other chat-type-scoped behavior) can distinguish a plain DM from a
     * plain group. Only {@link channels.TelegramInboundTurn} and
     * {@link channels.WhatsAppInbound} pass a real value; every other
     * overload delegates with {@code chatType=null}, leaving the column null and
     * behavior unchanged. The chat type is stamped once at creation — an existing
     * conversation row is never re-stamped.
     *
     * @param agent       the bound agent
     * @param channelType channel identifier
     * @param peerId      channel-specific peer id
     * @param text        inbound message text
     * @param sinkFactory factory that returns a streaming sink for the given
     *                    message id
     * @param attachments staged file metadata to finalize; empty list is the
     *                    text-only path
     * @param chatType    Telegram {@code chat.type} ("private"/"group"/
     *                    "supergroup"), or null
     * @param carriesOutsideText whether {@code text} carries words its sender did not write,
     *                    such as a task's result quoted or forwarded into it, which marks the
     *                    conversation as having read outside content (JF-717)
     */
    public static CompletionStage<?> processInboundForAgentStreaming(
            Agent agent, String channelType, String peerId, String text,
            Function<Long, ChannelStreamingSink> sinkFactory,
            List<AttachmentService.Input> attachments,
            @Nullable String chatType, boolean carriesOutsideText) {
        return ChannelInboundDispatcher.processInboundForAgentStreaming(agent, channelType, peerId, text,
                sinkFactory, attachments, chatType, carriesOutsideText);
    }

    /**
     * JCLAW-370: compute the conversation peer key for an inbound Telegram
     * message. Delegates to {@link TelegramMessageAddressing#telegramConversationPeerId}.
     *
     * @param ownerKey        the binding owner key (binding's telegramUserId)
     * @param chatType        Telegram {@code chat.type} string (nullable → treated as group)
     * @param chatId          Telegram chat id
     * @param messageThreadId forum-topic thread id, or null for a non-topic message
     * @return the composite conversation peer key
     */
    public static String telegramConversationPeerId(String ownerKey, @Nullable String chatType, String chatId,
                                                    @Nullable Integer messageThreadId) {
        return TelegramMessageAddressing.telegramConversationPeerId(ownerKey, chatType, chatId, messageThreadId);
    }

    /**
     * JCLAW-370: prefix sender attribution onto a group message so the agent
     * knows WHO spoke in a shared group conversation. Delegates to
     * {@link TelegramMessageAddressing#telegramSenderAttributed}.
     *
     * @param text            the raw inbound message text
     * @param chatType        Telegram {@code chat.type} string (nullable → treated as group)
     * @param fromDisplayName sender's display name, or null
     * @param fromId          sender's Telegram user id
     * @return the (possibly attributed) message text
     */
    public static String telegramSenderAttributed(String text, @Nullable String chatType,
                                                  @Nullable String fromDisplayName,
                                                  @Nullable String fromId) {
        return TelegramMessageAddressing.telegramSenderAttributed(text, chatType, fromDisplayName, fromId);
    }

    /**
     * Best-effort delivery of a response to an external channel. Web channel
     * responses are already persisted to the DB by {@link #run}, and an open chat
     * page fetches them as they commit. External channels need explicit
     * dispatch because there is no persistent connection to push through.
     *
     * <p>JCLAW-141: resolves the right {@link channels.Channel} via
     * {@link channels.ChannelRegistry#forChannel} (which carries Telegram's
     * per-binding bot token, looked up from (agent, peerId)) and calls the generic
     * {@link channels.Channel#sendText(String, String, Agent)} — no channel-type
     * switch.
     * The agent-aware overload lets Telegram's planner resolve workspace file
     * links; the other channels ignore the agent. A null channel (unknown type,
     * or a Telegram conversation with no enabled binding) drops the dispatch,
     * matching the prior null-branch behavior.
     */
    public static boolean dispatchToChannel(Agent agent, String channelType, @Nullable String peerId, String text) {
        return ChannelInboundDispatcher.dispatchToChannel(agent, channelType, peerId, text);
    }

    /**
     * {@link #dispatchToChannel}, for the reply of the turn that ran in {@code conversationId}: on Telegram the
     * messages it went out as are recorded as that conversation's reply (JF-723).
     */
    public static void dispatchReplyToChannel(Agent agent, String channelType, @Nullable String peerId, String text,
                                              long conversationId) {
        ChannelInboundDispatcher.dispatchReplyToChannel(agent, channelType, peerId, text, conversationId);
    }

    /**
     * {@link #dispatchToChannel} into {@code thread}, the one a waiting Slack message was sent in (JF-1403); the channel's
     * own flow, or any other channel, as {@link #dispatchToChannel}.
     */
    public static boolean dispatchToChannel(Agent agent, String channelType, @Nullable String peerId,
                                            @Nullable String thread, String text) {
        return ChannelInboundDispatcher.dispatchToChannel(agent, channelType, peerId, thread, text);
    }

    /** {@link #dispatchReplyToChannel} into {@code thread}, as {@link #dispatchToChannel(Agent, String, String, String, String)}. */
    public static void dispatchReplyToChannel(Agent agent, String channelType, @Nullable String peerId,
                                              @Nullable String thread, String text, long conversationId) {
        if (ChannelInboundDispatcher.inSlackThread(channelType, thread)) {
            ChannelInboundDispatcher.dispatchToChannel(agent, channelType, peerId, thread, text);
        } else {
            ChannelInboundDispatcher.dispatchReplyToChannel(agent, channelType, peerId, text, conversationId);
        }
    }


}
