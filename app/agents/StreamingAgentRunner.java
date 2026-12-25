package agents;

import channels.ChannelStreamingSink;
import com.google.gson.JsonObject;
import io.opentelemetry.context.Context;
import llm.FallbackTurn;
import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ToolDef;
import llm.ProviderRegistry;
import llm.ReportedWindows;
import llm.routing.RouteDecision;
import llm.routing.RoutedTurn;
import llm.routing.SubscriptionUsage;
import memory.MemoryAutoCapture;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.AttachmentService;
import services.CompactionProgress;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import utils.LatencyTrace;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * JCLAW-678: the streaming execution engine extracted from {@link AgentRunner}.
 * Owns the {@code agent-stream} virtual thread, the prologue/queue phase, the
 * streaming LLM call loop (round-1 retry + audio-format fallback, tool-call
 * continuation, truncation handling, usage reporting), and the terminal-callback
 * trace wrapper. {@link AgentRunner#runStreaming} is a thin delegator into
 * {@link #runStreaming}; the public {@link AgentRunner.StreamingCallbacks},
 * {@link AgentRunner.ToolCallEvent}, and {@link AgentRunner.RunResult} records stay
 * declared on {@link AgentRunner}.
 */
final class StreamingAgentRunner {

    private StreamingAgentRunner() {}

    /**
     * Run the agent with streaming. Resolves the conversation inside the virtual thread
     * so it commits in its own transaction before inserting messages. Entry point for
     * {@link AgentRunner#runStreaming}.
     *
     * @param agent          the executing agent
     * @param conversationId persisted Conversation id, or {@code null} when
     *                       the channel hasn't created one yet (the runner
     *                       creates one inside the virtual thread)
     * @param channelType    {@code "web"}, {@code "telegram"},
     *                       {@code "slack"}, {@code "whatsapp"}
     * @param peerId         channel-specific peer identifier
     * @param userMessage    the user's input text
     * @param isCancelled    flag the transport flips on disconnect or /stop
     * @param cb             event callbacks for SSE / streaming transports
     * @param acceptedAtNs   {@code System.nanoTime()} at process entry, or {@code null}
     * @param attachments    per-file metadata the frontend roundtripped, or {@code null}
     * @param admission      completed with how the turn was taken in, before the model is called; or {@code null}
     */
    @SuppressWarnings("java:S107") // Streaming entrypoint signature retained for binary compat with channel callers
    static void runStreaming(Agent agent, @Nullable Long conversationId, String channelType, String peerId,
                             String userMessage,
                             AtomicBoolean isCancelled,
                             AgentRunner.StreamingCallbacks cb,
                             @Nullable Long acceptedAtNs,
                             @Nullable List<AttachmentService.Input> attachments,
                             @Nullable CompletableFuture<AgentRunner.TurnStart> admission) {
        runStreaming(agent, conversationId, channelType, peerId, userMessage, isCancelled, cb, acceptedAtNs,
                attachments, admission, null);
    }

    /**
     * {@link #runStreaming} whose reply goes to a channel's sink, which {@code stopNotice} ends with a stop's notice:
     * the stop sends it itself, before the next queued message runs (JF-197b).
     */
    @SuppressWarnings("java:S107") // the streaming entrypoint's surface plus where a stop's notice goes
    static void runStreaming(Agent agent, @Nullable Long conversationId, String channelType, String peerId,
                             String userMessage,
                             AtomicBoolean isCancelled,
                             AgentRunner.StreamingCallbacks cb,
                             @Nullable Long acceptedAtNs,
                             @Nullable List<AttachmentService.Input> attachments,
                             @Nullable CompletableFuture<AgentRunner.TurnStart> admission,
                             @Nullable Consumer<String> stopNotice) {
        runStreaming(agent, conversationId, channelType, peerId, userMessage, isCancelled, cb, acceptedAtNs,
                attachments, admission, stopNotice, null, null);
    }

    /**
     * {@link #runStreaming(Agent, Long, String, String, String, AtomicBoolean, AgentRunner.StreamingCallbacks, Long,
     * List, CompletableFuture, Consumer)} whose message, should it queue, carries {@code liveReply}: the channel's sink
     * factory, through which the turn that answers it streams as this one would have (JF-1404).
     */
    @SuppressWarnings("java:S107") // the streaming entrypoint's surface plus a stop's notice and the live reply
    static void runStreaming(Agent agent, @Nullable Long conversationId, String channelType, String peerId,
                             String userMessage,
                             AtomicBoolean isCancelled,
                             AgentRunner.StreamingCallbacks cb,
                             @Nullable Long acceptedAtNs,
                             @Nullable List<AttachmentService.Input> attachments,
                             @Nullable CompletableFuture<AgentRunner.TurnStart> admission,
                             @Nullable Consumer<String> stopNotice,
                             Function<Long, ChannelStreamingSink> liveReply) {
        var turn = new TurnRequest(agent, conversationId, channelType, peerId, userMessage, attachments,
                new TurnOwnership.Acquire(isCancelled, false), cb, acceptedAtNs, admission, stopNotice, null, true,
                null, null, liveReply);
        Runnable toEnd = () -> runToEnd(turn, false);
        Thread.ofVirtual().name("agent-stream").start(Context.current().wrap(toEnd));
    }

    /**
     * {@link #runStreaming} whose frames also go to {@code tab}, the chat stream that sent the turn (JF-209), and whose
     * message, should it queue, carries {@code waiter}, its sender waiting on the reply (JF-702).
     */
    @SuppressWarnings("java:S107") // the streaming entrypoint's surface plus a stop's notice, the request's stream and its sender
    static void runStreaming(Agent agent, @Nullable Long conversationId, String channelType, String peerId,
                             String userMessage,
                             AtomicBoolean isCancelled,
                             AgentRunner.StreamingCallbacks cb,
                             @Nullable Long acceptedAtNs,
                             @Nullable List<AttachmentService.Input> attachments,
                             @Nullable CompletableFuture<AgentRunner.TurnStart> admission,
                             @Nullable Consumer<String> stopNotice,
                             TurnBroadcast.@Nullable Tab tab,
                             ConversationQueue.@Nullable Waiter waiter) {
        var turn = new TurnRequest(agent, conversationId, channelType, peerId, userMessage, attachments,
                new TurnOwnership.Acquire(isCancelled, false), cb, acceptedAtNs, admission, stopNotice, tab, true,
                waiter, null);
        // The request thread's span (JCLAW-34) does not follow a new virtual thread by
        // itself; the wrap is what makes the turn a child of the HTTP server span.
        Runnable toEnd = () -> runToEnd(turn, false);
        Thread.ofVirtual().name("agent-stream").start(Context.current().wrap(toEnd));
    }

    /**
     * A streamed turn's inputs: whose it is, its message, how it holds its conversation, whether a reader watches, who
     * waits on the message's reply should it queue (JF-702), and {@code onOutcome}, which is given how the turn ended,
     * once.
     *
     * <p>{@code onOutcome} runs once the turn's latency trace has ended, as the sync engine's send did, and before the
     * turn releases its conversation, so a reply it sends on reaches the channel ahead of the reply of a message waiting
     * behind the turn (JF-263); a stopped turn's runs after, its stop having handed the conversation on already. It must
     * not throw.
     */
    @SuppressWarnings("java:S107") // every input either entry hands a streamed turn
    record TurnRequest(Agent agent, @Nullable Long conversationId, String channelType, String peerId,
                       String userMessage, @Nullable List<AttachmentService.Input> attachments,
                       TurnOwnership ownership, AgentRunner.StreamingCallbacks cb, @Nullable Long acceptedAtNs,
                       @Nullable CompletableFuture<AgentRunner.TurnStart> admission,
                       @Nullable Consumer<String> stopNotice, TurnBroadcast.@Nullable Tab tab, boolean reader,
                       ConversationQueue.@Nullable Waiter waiter, @Nullable Consumer<TurnOutcome> onOutcome,
                       @Nullable Function<Long, ChannelStreamingSink> liveReply) {

        /**
         * The inputs bar {@code liveReply}: how a channel message that queues streams the turn that answers it
         * (JF-1404), which only an inbound channel turn has.
         */
        @SuppressWarnings("java:S107") // the canonical inputs bar the live reply
        TurnRequest(Agent agent, @Nullable Long conversationId, String channelType, String peerId,
                    String userMessage, @Nullable List<AttachmentService.Input> attachments,
                    TurnOwnership ownership, AgentRunner.StreamingCallbacks cb, @Nullable Long acceptedAtNs,
                    @Nullable CompletableFuture<AgentRunner.TurnStart> admission,
                    @Nullable Consumer<String> stopNotice, TurnBroadcast.@Nullable Tab tab, boolean reader,
                    ConversationQueue.@Nullable Waiter waiter, @Nullable Consumer<TurnOutcome> onOutcome) {
            this(agent, conversationId, channelType, peerId, userMessage, attachments, ownership, cb, acceptedAtNs,
                    admission, stopNotice, tab, reader, waiter, onOutcome, null);
        }

        @SuppressWarnings("java:S107") // the canonical inputs bar the waiter and the outcome's consumer
        TurnRequest(Agent agent, @Nullable Long conversationId, String channelType, String peerId,
                    String userMessage, @Nullable List<AttachmentService.Input> attachments,
                    TurnOwnership ownership, AgentRunner.StreamingCallbacks cb, @Nullable Long acceptedAtNs,
                    @Nullable CompletableFuture<AgentRunner.TurnStart> admission,
                    @Nullable Consumer<String> stopNotice, TurnBroadcast.@Nullable Tab tab, boolean reader) {
            this(agent, conversationId, channelType, peerId, userMessage, attachments, ownership, cb, acceptedAtNs,
                    admission, stopNotice, tab, reader, null, null);
        }
    }

    /**
     * {@code turn} on the calling thread, returning how it ended once its terminal callback has run (JF-203). The
     * thread's bindings reach the turn, as an {@code agent-stream} fork drops them: an inline subagent's run marker, the
     * current subagent run, the event-log capture. An {@link Error} the turn hits reaches the caller once the turn has
     * ended through its error callback.
     */
    static TurnOutcome runOnCallerThread(TurnRequest turn) {
        return runToEnd(turn, true);
    }

    private static TurnOutcome runToEnd(TurnRequest turn, boolean callerThread) {
        try {
            return runTurn(turn, callerThread);
        } finally {
            // A no-op once the turn was taken in; a caller awaiting it must never wait on a turn that died first.
            if (turn.admission() != null) turn.admission().complete(AgentRunner.TurnStart.FAILED);
        }
    }

    private static TurnOutcome runTurn(TurnRequest turn, boolean callerThread) {
        var agent = turn.agent();
        var channelType = turn.channelType();
        var isCancelled = cancelFlag(turn);
        final Long[] conversationIdRef = {null};
        // GH-12: the queue generation acquired with, so a release after an operator stop is a no-op.
        final long[] generationRef = {0};
        // The turn's fenced sink, once acquired; the finally reads its drop count.
        final ConversationSink[] sinkRef = {null};
        // queueReleased is shared between the wrapper's terminal
        // callbacks (which release before a web turn's cb.onComplete
        // flushes the SSE terminal, and after a channel turn's sink
        // has sent its reply) and this finally block (which does
        // a defense-in-depth release for exception paths that didn't
        // reach a terminal callback). The CAS inside releaseQueueOnce
        // guarantees exactly one drain per turn regardless of which
        // path fires first.
        final var queueReleased = new AtomicBoolean(false);
        var terminal = new TurnTerminal(!turn.reader());
        var trace = LatencyTrace.forTurn(channelType, turn.acceptedAtNs());
        trace.mark(LatencyTrace.PROLOGUE_REQUEST_PARSED);
        boolean inline = turn.ownership() instanceof TurnOwnership.Inline;
        var broadcast = inline
                ? TurnBroadcast.joining(turn.conversationId())
                : TurnBroadcast.forStreamedTurn(isCancelled, turn.tab());
        var tracedCb = wrapCallbacksWithTrace(turn.cb(), trace, conversationIdRef, generationRef, queueReleased,
                isCancelled, agent, broadcast, !inline, channelType, sinkRef, terminal, turn.onOutcome());
        StreamedCall.run(turn.reader(), inline ? null : broadcast, isCancelled, () -> {
            // JCLAW-882: bind the turn to its thread so every provider
            // dispatch on it — round 1, each tool-loop continuation, the empty-
            // continuation retry, any prologue compaction call — counts against
            // this turn's llm_call_count.
            try (var _ = LatencyTrace.bind(trace)) {
                // Phase 1: Resolve conversation, acquire queue, persist user message
                var conversationOpt = resolveConversationAndAcquireQueue(turn, isCancelled, tracedCb,
                        conversationIdRef, generationRef, sinkRef, broadcast, terminal);
                if (conversationOpt.isEmpty()) return; // queued, not-found, or error — already handled
                var conversation = conversationOpt.get();
                trace.conversationId(conversation.id);

                trace.mark(LatencyTrace.PROLOGUE_CONV_RESOLVED);
                trace.agentId(AgentRunner.agentIdOf(agent));

                if (CancellationManager.checkCancelled(isCancelled, agent, channelType, tracedCb)) return;

                // Phase 2: Assemble prompt, resolve provider, call LLM in streaming loop
                streamRoutedLlmLoop(agent, conversation, channelType, turn.userMessage(), turn.attachments(),
                        isCancelled, tracedCb, trace, Objects.requireNonNull(sinkRef[0]), terminal);

            } catch (RunCancelledException kill) {
                // A subagent or task kill at a round's checkpoint ends the turn stopped, as the sync engine's broadcast
                // ends a killed turn; the outcome carries the kill to the run's caller.
                terminal.killedBy(kill);
                tracedCb.onCancel().run();
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                EventLogger.error("llm", agent.name, channelType,
                        "Streaming error: %s".formatted(e.getMessage()));
                tracedCb.onError().accept(e);
            } catch (@SuppressWarnings("java:S1181") Throwable t) {
                // Ended through onError either way, or the client, given no terminal event, waits until it gives up
                // (JF-189). agent-stream is a virtual-thread root, where an Error escaping reached only system.out; a
                // caller's thread still gets it.
                EventLogger.error("llm", agent.name, channelType, "Streaming error: %s".formatted(t), t);
                tracedCb.onError().accept(new RuntimeException(t.toString(), t));
                if (callerThread && t instanceof Error error) throw error;
            } finally {
                var sink = sinkRef[0];
                if (sink != null && sink.droppedRows() > 0) {
                    logDroppedRows(agent, channelType, sink);
                }
                EventLogger.flush();
                broadcast.endIfOpen();
                // Its terminal callback ended it already, unless the turn reached none: a wake whose notice was withdrawn.
                trace.end();
                // Defense-in-depth: if a terminal callback already drained
                // the queue (the normal happy / error / cancel paths via
                // the wrapper's releaseQueueOnce), the CAS inside
                // releaseQueueOnce no-ops here. The block only fires for
                // exception paths that returned without invoking any
                // terminal callback.
                terminal.disarmYieldKill();
                QueueDrainOrchestrator.releaseQueueOnce(conversationIdRef, generationRef, queueReleased);
            }
        });
        return terminal.outcome();
    }

    /**
     * The flag that stops the turn: the one its acquire registers as the owner's, the one registered for the generation
     * a drain handed over, or, for an inline child, one nothing sets, as the sync engine gives it none.
     */
    private static AtomicBoolean cancelFlag(TurnRequest turn) {
        return switch (turn.ownership()) {
            case TurnOwnership.Acquire acquire -> acquire.cancel();
            case TurnOwnership.Owned owned -> ConversationQueue.ownerCancel(ownedConversation(turn), owned.generation());
            case TurnOwnership.Inline _ -> new AtomicBoolean();
        };
    }

    private static Long ownedConversation(TurnRequest turn) {
        return Objects.requireNonNull(turn.conversationId(), "a turn handed its conversation's queue names it");
    }

    /**
     * A streamed turn's end: the kill a yielded round arms, what the turn knows of its reply before its terminal
     * callback, and the {@link TurnOutcome} that callback records, the first terminal winning.
     */
    static final class TurnTerminal {
        private final boolean unread;
        private volatile TurnCancellation.Registration yieldKill = TurnCancellation.Registration.none();
        private volatile @Nullable Long conversationId;
        private volatile boolean queued;
        private volatile boolean refused;
        private volatile boolean truncated;
        private volatile @Nullable List<Long> yieldedRunIds;
        private volatile @Nullable Exception failure;
        private volatile @Nullable RunCancelledException kill;
        private volatile @Nullable Supplier<@Nullable String> usage;
        private volatile Runnable afterSavedReply = () -> { };
        private final AtomicReference<@Nullable TurnOutcome> outcome = new AtomicReference<>();

        TurnTerminal(boolean unread) {
            this.unread = unread;
        }

        /** Whether no reader is attached to the turn, so a failure ends in a saved reply. */
        boolean unread() {
            return unread;
        }

        void conversation(Long id) {
            conversationId = id;
        }

        @Nullable Long conversationId() {
            return conversationId;
        }

        /** Arms {@code kill} until a terminal closes it, just before it releases the conversation (JF-219). */
        void armYieldKill(TurnCancellation.Registration kill) {
            yieldKill = kill;
        }

        void disarmYieldKill() {
            yieldKill.close();
        }

        void queuing() {
            queued = true;
        }

        void refusing() {
            refused = true;
        }

        void replying(boolean replyTruncated) {
            truncated = replyTruncated;
        }

        void yielding(List<Long> runIds) {
            yieldedRunIds = List.copyOf(runIds);
        }

        /** The failure whose saved reply the turn completes on. */
        void failing(Exception error) {
            failure = error;
        }

        void killedBy(RunCancelledException cause) {
            kill = cause;
        }

        boolean killed() {
            return kill != null;
        }

        void stopped(boolean stopNotice) {
            record(TurnOutcome.stopped(conversationId, stopNotice, kill));
        }

        /**
         * The turn's rounds so far: their usage as its reply would save it, or null while none has counted, and what a
         * saved reply on them starts, the compaction the sync engine starts after its error reply.
         */
        void countingRounds(Supplier<@Nullable String> usageJson, Runnable afterReplySaved) {
            usage = usageJson;
            afterSavedReply = afterReplySaved;
        }

        void savedReply() {
            afterSavedReply.run();
        }

        @Nullable String usageJson() {
            var known = usage;
            return known == null ? null : known.get();
        }

        void completed(String content) {
            var id = conversationId;
            var runs = yieldedRunIds;
            var error = failure;
            if (queued) record(TurnOutcome.queued(id, content));
            else if (refused) record(TurnOutcome.refused(id, content));
            else if (runs != null) record(TurnOutcome.yielded(id, runs));
            else if (error != null) record(TurnOutcome.failed(id, error, content));
            else record(TurnOutcome.replied(id, content, truncated));
        }

        void record(TurnOutcome ended) {
            outcome.compareAndSet(null, ended);
        }

        /** Whether a terminal callback has recorded how the turn ended. */
        boolean ended() {
            return outcome.get() != null;
        }

        TurnOutcome outcome() {
            var ended = outcome.get();
            return ended != null ? ended : TurnOutcome.failed(conversationId,
                    new IllegalStateException("the turn ended without a reply"), "");
        }
    }

    /** One line per turn that lost its conversation mid-write; the count and the id, never the content. */
    static void logDroppedRows(Agent agent, @Nullable String channelType, ConversationSink sink) {
        EventLogger.info("queue", agent.name, channelType,
                "Dropped %d message rows a stopped turn wrote after losing conversation %d"
                        .formatted(sink.droppedRows(), sink.conversation().id));
    }

    /**
     * Wrap a caller's {@link AgentRunner.StreamingCallbacks} so the trace captures the three
     * boundaries only the transport layer knows about:
     * {@code FIRST_TOKEN} on the first token write, and {@code TERMINAL_SENT} +
     * {@link LatencyTrace#end()} after the caller's onComplete/onError handler
     * returns (i.e. after the final SSE frame, Telegram edit, etc. is delivered).
     * Invoking the caller's handler first ensures the mark captures the
     * post-delivery timestamp.
     *
     * <p>Also handles the conversation-queue early release. The terminal
     * callbacks (onComplete / onError / onCancel) call
     * {@link QueueDrainOrchestrator#processQueueDrain} BEFORE invoking the wrapped caller's handler,
     * so the queue lock is freed before the SSE terminal frame flushes to
     * the wire. Without this, a fast client (e.g. the loadtest worker firing
     * back-to-back turns inside the same conversation) would observe the
     * SSE close, immediately fire the next request, and race the post-
     * onComplete finally block — the next {@code tryAcquire} would see
     * {@code processing=true} and short-circuit with the canned "queued"
     * response. The queueReleased CAS makes the release single-shot so the
     * outer finally block is a defense-in-depth path for exception cases.
     *
     * <p>A Telegram, Slack or WhatsApp turn's completion and error release only once the handler returns (JF-263): its
     * sink sends the reply as several messages (chunks, files, trailing text), and a message waiting behind the turn
     * would otherwise run, and its reply reach the chat, between them. No client there fires on a terminal frame. A
     * stopped turn still releases first: its stop already handed the conversation on, and sent its notice ahead of the
     * next message's reply (JF-197b).
     *
     * <p>{@code conversationIdRef} is captured as a 1-element array so the
     * caller can populate it AFTER the wrapper is constructed (during
     * {@link #resolveConversationAndAcquireQueue}). The terminal callbacks
     * read {@code conversationIdRef[0]} lazily — null means the queue
     * acquire never succeeded (e.g. the canned-queued response path),
     * so there's nothing to release.
     *
     * <p>Every frame is also published to the conversation's watchers through {@code broadcast}, which the acquire
     * begins, so the queued and not-found paths publish nothing. The terminal goes out before the release: a drained
     * next turn's frames must not overtake it. Without {@code broadcastsDeltas}, as for an inline child, tokens and
     * reasoning are not: the child's answer is its parent's tool result, not its parent's reply, so the parent's
     * watchers get its status and tool frames only, as from the sync engine's inline child.
     *
     * <p>A Telegram, Slack or WhatsApp turn a stop ended before its reply was saved ends stopped, whichever terminal it
     * reaches (JF-197b): a stop after the last cancel check reaches the completion with the reply its sink refused, and
     * the channel must get neither that reply nor an error, only what the stop owes it.
     *
     * <p>Each terminal records the turn's {@link TurnOutcome} on {@code terminal} before the caller's handler runs. A turn
     * no reader is attached to saves the sync engine's reply for a failure it would answer, and completes on it. The
     * first terminal ends the trace and then gives the outcome to {@code onOutcome}, and a turn that has one releases
     * only after it, whatever its channel, since what it sends there must not land behind the next message's reply
     * (JF-263).
     */
    @SuppressWarnings("java:S107") // the trace, the queue slots, the cancel flag, the broadcast and what it gets, the turn's channel, sink, terminal and outcome's consumer
    private static AgentRunner.StreamingCallbacks wrapCallbacksWithTrace(AgentRunner.StreamingCallbacks cb, LatencyTrace trace,
                                                              Long[] conversationIdRef,
                                                              long[] generationRef,
                                                              AtomicBoolean queueReleased,
                                                              AtomicBoolean isCancelled,
                                                              Agent agent, TurnBroadcast broadcast,
                                                              boolean broadcastsDeltas,
                                                              String channelType, ConversationSink[] sinkRef,
                                                              TurnTerminal terminal,
                                                              @Nullable Consumer<TurnOutcome> onOutcome) {
        var firstTokenSeen = new AtomicBoolean(false);
        boolean channelTurn = ConversationQueue.EXTERNAL_CHANNELS.contains(channelType);
        boolean releasesAfterHandler = channelTurn || onOutcome != null;
        Runnable tellOutcome = outcomeTeller(onOutcome, trace, terminal);
        Runnable release = () -> {
            terminal.disarmYieldKill();
            QueueDrainOrchestrator.releaseQueueOnce(conversationIdRef, generationRef, queueReleased);
        };
        Runnable stopped = () -> {
            terminal.stopped(owesStopNotice(isCancelled));
            // A kill saves no marker, as the sync engine's saves none: a timeout kills a run too, and the marker says
            // the user stopped it.
            if (!terminal.killed()) writeStopMarker(conversationIdRef, generationRef, queueReleased, broadcast);
            broadcast.stopped();
            release.run();
            try {
                tellOutcome.run();
                cb.onCancel().run();
            } finally {
                trace.mark(LatencyTrace.TERMINAL_SENT);
                trace.end();
            }
        };
        Consumer<String> completed = content -> {
            terminal.completed(content);
            broadcast.complete(content);
            runTerminal(() -> {
                tellOutcome.run();
                cb.onComplete().accept(content);
            }, releasesAfterHandler, release, trace);
        };
        return new AgentRunner.StreamingCallbacks(
                conversation -> {
                    broadcast.init(agent, conversation);
                    cb.onInit().accept(conversation);
                },
                token -> {
                    // A stop's terminal runs before a canceled synthesis pushes its note (CancellationManager
                    // .cancelledReturn), and the reader and watchers were already told the turn is over.
                    if (terminal.ended()) return;
                    if (firstTokenSeen.compareAndSet(false, true)) {
                        trace.mark(LatencyTrace.FIRST_TOKEN);
                    }
                    trace.mark(LatencyTrace.FIRST_SIGNAL);
                    if (broadcastsDeltas) broadcast.token(token);
                    cb.onToken().accept(token);
                },
                reasoning -> {
                    // Reasoning and tool-call deltas are output too, so they stop the
                    // prefill clock even though the reader sees nothing yet.
                    trace.mark(LatencyTrace.FIRST_SIGNAL);
                    trace.noteReasoning();
                    if (broadcastsDeltas) broadcast.reasoning(reasoning);
                    cb.onReasoning().accept(reasoning);
                },
                status -> {
                    broadcast.status(status);
                    cb.onStatus().accept(status);
                },
                toolCall -> {
                    trace.mark(LatencyTrace.FIRST_SIGNAL);
                    broadcast.toolCall(toolCall);
                    cb.onToolCall().accept(toolCall);
                },
                content -> {
                    if (isCancelled.get()) {
                        if (channelTurn && stoppedBeforeTheReply(isCancelled, sinkRef)) {
                            stopped.run();
                            return;
                        }
                        writeStopMarker(conversationIdRef, generationRef, queueReleased, broadcast);
                    }
                    recordStopIfRefused(sinkRef, isCancelled, terminal);
                    completed.accept(content);
                },
                error -> {
                    if (channelTurn && isCancelled.get() && ConversationQueue.channelStop(isCancelled) != null) {
                        stopped.run();
                        return;
                    }
                    var saved = terminal.unread() ? saveFailureReply(error, sinkRef[0], terminal) : null;
                    if (saved != null) {
                        terminal.failing(error);
                        completed.accept(saved);
                        return;
                    }
                    recordStopIfRefused(sinkRef, isCancelled, terminal);
                    terminal.record(TurnOutcome.failed(terminal.conversationId(), error, ""));
                    broadcast.error(error);
                    runTerminal(() -> {
                        tellOutcome.run();
                        cb.onError().accept(error);
                    }, releasesAfterHandler, release, trace);
                },
                stopped
        );
    }

    /** Gives {@code terminal}'s outcome to {@code onOutcome} the first time it runs, after ending the trace. */
    private static Runnable outcomeTeller(@Nullable Consumer<TurnOutcome> onOutcome, LatencyTrace trace,
                                          TurnTerminal terminal) {
        var told = new AtomicBoolean(false);
        return () -> {
            if (onOutcome == null || !told.compareAndSet(false, true)) return;
            // The sync engine ended its trace before it sent the reply on, so the send is no part of the turn's total.
            trace.mark(LatencyTrace.TERMINAL_SENT);
            trace.end();
            onOutcome.accept(terminal.outcome());
        };
    }

    private static void runTerminal(Runnable handler, boolean releasesAfterHandler, Runnable release,
                                    LatencyTrace trace) {
        if (!releasesAfterHandler) release.run();
        try { handler.run(); }
        finally {
            if (releasesAfterHandler) release.run();
            trace.mark(LatencyTrace.TERMINAL_SENT);
            trace.end();
        }
    }

    /**
     * The reply the sync engine saves for {@code failure}, saved through {@code sink} with the usage of the rounds the
     * turn completed (JF-203). Null when none was saved: a failure the sync engine throws rather than answers, a turn
     * that failed before it had a sink, or a write its stop refused.
     */
    private static @Nullable String saveFailureReply(Exception failure, @Nullable ConversationSink sink,
                                                     TurnTerminal terminal) {
        if (sink == null) return null;
        String reply;
        if (failure instanceof SavedReplyFailure saved) reply = saved.reply;
        else if (failure instanceof LlmProvider.LlmException) reply = ToolCallLoopRunner.providerErrorReply(failure, sink.conversation());
        else return null;
        var usageJson = terminal.usageJson();
        if (!sink.commitReply(() -> sink.appendAssistantMessage(reply, null, usageJson, null, false))) return null;
        terminal.savedReply();
        return reply;
    }

    /**
     * A sink that refused a write means the turn lost its conversation, to a stop or, for an inline child, to its
     * parent's stop: its reply is not saved, whatever its callbacks are then told.
     */
    private static void recordStopIfRefused(ConversationSink[] sinkRef, AtomicBoolean isCancelled,
                                            TurnTerminal terminal) {
        var sink = sinkRef[0];
        if (sink != null && sink.refused()) terminal.stopped(owesStopNotice(isCancelled));
    }

    /** Whether the stop that set {@code isCancelled} had nowhere to send its notice, so the turn's caller sends it. */
    private static boolean owesStopNotice(AtomicBoolean isCancelled) {
        return ConversationQueue.channelStop(isCancelled) == ConversationQueue.ChannelStop.NOTICE;
    }

    /**
     * A failure the sync engine answers with its message as the turn's reply: a missing provider, an unavailable
     * router. A reader is told through onError, as of any failure.
     */
    private static final class SavedReplyFailure extends RuntimeException {
        private final String reply;

        SavedReplyFailure(String reply) {
            super(reply);
            this.reply = reply;
        }
    }

    /** Whether a stop, not a bare cancel, set the turn's flag before its reply's commit, which the sink then refused. */
    private static boolean stoppedBeforeTheReply(AtomicBoolean isCancelled, ConversationSink[] sinkRef) {
        var sink = sinkRef[0];
        return sink != null && sink.refused() && ConversationQueue.channelStop(isCancelled) != null;
    }

    /** A stopped turn marks its unanswered request before releasing; a failure must never skip the release. */
    private static void writeStopMarker(Long[] conversationIdRef, long[] generationRef, AtomicBoolean queueReleased,
                                        TurnBroadcast broadcast) {
        var conversationId = conversationIdRef[0];
        if (conversationId == null || queueReleased.get()) return;
        try {
            ConversationQueue.writeStopMarkerIfOwner(conversationId, generationRef[0], broadcast.unsaved());
        } catch (RuntimeException e) {
            EventLogger.warn("queue", "Stop marker not written for conversation %d: %s"
                    .formatted(conversationId, e.getMessage()));
        }
    }

    /**
     * Phase 1 of streaming: resolve or create the conversation, take its queue as the turn's {@link TurnOwnership}
     * says, and persist the user message unless the ownership skips it. Returns the conversation or {@link
     * Optional#empty()} if the request was queued, not found, or errored (in which case callbacks have already been
     * invoked), or if the notice its wake was to read was withdrawn (in which case none are, and only {@code terminal}
     * records it). A turn that holds the queue, by acquiring it or by a drain's hand-over, writes the conversation id and
     * generation to {@code conversationIdRef[0]} and {@code generationRef[0]} before anything else can throw, so its
     * end releases it, and begins on {@code broadcast}; an inline child does neither. Its sink goes to {@code
     * sinkRef[0]}. The request's {@code admission}, when given, learns the outcome: not found, queued, or started once
     * the user's message is saved.
     */
    @SuppressWarnings("java:S107") // the turn, its cancel flag and callbacks, slots for its ownership and sink, its broadcast and terminal
    private static Optional<Conversation> resolveConversationAndAcquireQueue(
            TurnRequest turn, AtomicBoolean isCancelled, AgentRunner.StreamingCallbacks cb,
            Long[] conversationIdRef, long[] generationRef, ConversationSink[] sinkRef, TurnBroadcast broadcast,
            TurnTerminal terminal) {
        var admission = turn.admission();
        if (turn.ownership() instanceof TurnOwnership.Owned owned) {
            conversationIdRef[0] = ownedConversation(turn);
            generationRef[0] = owned.generation();
        }

        Conversation conversation;
        try {
            conversation = Tx.run(() -> conversationFor(turn));
        } catch (RuntimeException e) {
            discardUnsaved(turn, conversationIdRef[0], generationRef[0]);
            throw e;
        }

        if (conversation == null) {
            discardStaged(turn);
            return conversationGone(admission, cb);
        }
        terminal.conversation(conversation.id);

        long generation = switch (turn.ownership()) {
            case TurnOwnership.Acquire acquire -> ConversationQueue.tryAcquireOwnership(conversation.id,
                    conversation.channelType, queuedMessage(turn, acquire, conversation), isCancelled, turn.stopNotice(),
                    conversation.alwaysInterrupt, ConversationService.newMessageInterrupts(conversation));
            case TurnOwnership.Owned owned -> owned.generation();
            case TurnOwnership.Inline _ -> ConversationQueue.currentGeneration(conversation.id);
        };
        if (turn.ownership() instanceof TurnOwnership.Acquire && generation == ConversationQueue.QUEUE_FULL) {
            if (admission != null) admission.complete(AgentRunner.TurnStart.queueFull(conversation.id));
            terminal.refusing();
            cb.onInit().accept(conversation);
            cb.onComplete().accept(AgentRunner.QUEUE_FULL_RESPONSE);
            return Optional.empty();
        }
        if (turn.ownership() instanceof TurnOwnership.Acquire
                && (generation == ConversationQueue.NOT_ACQUIRED || generation == ConversationQueue.INTERRUPTING)) {
            if (admission != null) admission.complete(waitingStart(conversation.id, generation));
            terminal.queuing();
            cb.onInit().accept(conversation);
            // A channel message that stopped its sender's turn runs next, so it was never left waiting (JF-1399).
            boolean runsNext = generation == ConversationQueue.INTERRUPTING
                    && !ChannelType.WEB.value.equals(conversation.channelType);
            cb.onComplete().accept(runsNext ? "" : AgentRunner.QUEUED_MESSAGE_RESPONSE);
            return Optional.empty();
        }
        if (!(turn.ownership() instanceof TurnOwnership.Inline)) {
            // JCLAW-1386: recorded before the user-message save, so a save that throws is still released.
            generationRef[0] = generation;
            conversationIdRef[0] = conversation.id;
            // Once per turn and ahead of any stop check, so a turn stopped at once leaves no notice held. A withdrawn
            // notice was read inline by a subagent_yield: the wake has nothing to answer, and its watchers see no turn.
            var notice = noticeOf(turn.ownership());
            if (notice != null && !BackgroundCompletion.take(conversation.id, notice)) {
                terminal.record(TurnOutcome.withdrawn(conversation.id));
                return Optional.empty();
            }
            broadcast.acquired(conversation.id, generation);
        }

        var sink = sinkFor(turn, conversation, generation, isCancelled);
        sinkRef[0] = sink;
        if (skipsUserAppend(turn.ownership())) {
            sink.answers(answeredRow(turn.ownership(), conversation.id));
            broadcast.rowsAfter(Tx.run(() -> ConversationService.newestMessageId(conversation.id)));
        } else if (!saveRequest(turn, conversation.id, generation, sink)) {
            return conversationGone(admission, cb);
        }

        broadcast.requestSaved(sink.savedRequestId());
        cb.onInit().accept(conversation);
        if (admission != null) admission.complete(AgentRunner.TurnStart.started(conversation.id));
        return Optional.of(conversation);
    }

    /** The conversation the turn names, else a new web chat, else its channel's conversation with its sender. */
    private static @Nullable Conversation conversationFor(TurnRequest turn) {
        var conversationId = turn.conversationId();
        if (conversationId != null) return ConversationService.findById(conversationId);
        if (ChannelType.WEB.value.equals(turn.channelType())) {
            return ConversationService.create(turn.agent(), turn.channelType(), turn.peerId());
        }
        return ConversationService.findOrCreate(turn.agent(), turn.channelType(), turn.peerId());
    }

    /** What the caller of a request left waiting hears: that it waits on an interrupt, or its place in the queue. */
    private static AgentRunner.TurnStart waitingStart(long conversationId, long generation) {
        if (generation == ConversationQueue.INTERRUPTING) return AgentRunner.TurnStart.interrupting(conversationId);
        // Read after the enqueue, so the turn ahead may have taken the message already: it is next either way.
        int position = Math.max(1, ConversationQueue.getQueueSize(conversationId));
        return AgentRunner.TurnStart.queued(conversationId, position);
    }

    /**
     * The end of a turn whose conversation is gone, once its request's files are deleted: the caller may answer at once,
     * and the request never runs.
     */
    private static Optional<Conversation> conversationGone(@Nullable CompletableFuture<AgentRunner.TurnStart> admission,
                                                           AgentRunner.StreamingCallbacks cb) {
        if (admission != null) admission.complete(AgentRunner.TurnStart.NOT_FOUND);
        cb.onError().accept(new ConversationNotFoundException());
        return Optional.empty();
    }

    /**
     * Saves the turn's request as its USER row, which moves the files staged for it into the conversation's folder.
     * A request whose row is not saved, because the save threw or the turn was canceled or stopped first, never runs, so
     * its files are deleted (JF-891), whatever channel it came on; not when the stop listed it as interrupted, since
     * Queue again sends it with those files (JF-689, JF-950). The listing and the decision to delete take the queue's
     * lock, and whichever comes first decides: a stop after the decision lists nothing, though the files go only after
     * it, outside the lock (JF-951). A conversation deleted since the turn found it takes its files whatever a stop
     * listed: nothing can send the request there again.
     *
     * @return false when the conversation was deleted since the turn found it, so no row was saved
     */
    private static boolean saveRequest(TurnRequest turn, Long conversationId, long generation, ConversationSink sink) {
        boolean saved = false;
        try {
            AgentRunner.requestAboutToBeSaved(conversationId);
            saved = sink.commit(() -> sink.appendUserMessage(turn.userMessage(), turn.attachments()));
            AgentRunner.requestCommitted(conversationId);
        } finally {
            if (sink.requestSkipped()) discardStaged(turn);
            else if (!saved) discardUnsaved(turn, conversationId, generation);
        }
        return !sink.requestSkipped();
    }

    /**
     * Settles a request whose turn ends before saving it, as {@link #saveRequest} says: unless a stop listed it, the turn
     * answers no request from then on, so a stop before its release lists nothing, and its files are deleted.
     *
     * @param held the conversation the turn holds at {@code generation}; null while it holds none
     */
    private static void discardUnsaved(TurnRequest turn, @Nullable Long held, long generation) {
        // An inline child carries no request of its own: the queue's request it would drop is its parent's.
        if (turn.ownership() instanceof TurnOwnership.Inline) return;
        if (held == null || ConversationQueue.dropUnsavedRequest(held, generation)) discardStaged(turn);
        if (held != null) AgentRunner.requestLeftUnsaved(held);
    }

    /** An inline child's turn carries no request of its own. */
    private static void discardStaged(TurnRequest turn) {
        var attachments = turn.attachments();
        if (attachments == null || turn.ownership() instanceof TurnOwnership.Inline) return;
        ConversationQueue.discardStaged(turn.agent().name, turn.channelType(), attachments);
    }

    private static ConversationQueue.QueuedMessage queuedMessage(TurnRequest turn, TurnOwnership.Acquire acquire,
                                                                 Conversation conversation) {
        var notice = acquire.notice();
        if (notice != null) {
            return ConversationQueue.QueuedMessage.wake(conversation, turn.agent(), notice);
        }
        var attachments = turn.attachments();
        return new ConversationQueue.QueuedMessage(turn.userMessage(), turn.channelType(), turn.peerId(), turn.agent(),
                acquire.skipUserAppend(), attachments == null ? List.of() : attachments, turn.waiter(), conversation,
                turn.liveReply());
    }

    private static @Nullable Long noticeOf(TurnOwnership ownership) {
        return switch (ownership) {
            case TurnOwnership.Acquire acquire -> acquire.notice();
            case TurnOwnership.Owned owned -> owned.notice();
            case TurnOwnership.Inline _ -> null;
        };
    }

    /**
     * The saved row a turn that saves none answers: its notice, else the newest USER row. Read before the turn's first
     * tool runs, since an inline child it calls saves its task in this conversation (JF-76).
     */
    private static @Nullable Long answeredRow(TurnOwnership ownership, Long conversationId) {
        var notice = noticeOf(ownership);
        return notice != null ? notice : Tx.run(() -> MemoryAutoCapture.latestUserMessageId(conversationId));
    }

    private static boolean skipsUserAppend(TurnOwnership ownership) {
        return switch (ownership) {
            case TurnOwnership.Acquire acquire -> acquire.skipUserAppend();
            case TurnOwnership.Owned owned -> owned.skipUserAppend();
            case TurnOwnership.Inline _ -> false;
        };
    }

    /**
     * Every write of the turn goes through this one sink, fenced on its ownership. An inline child writes inside its
     * parent's turn, as the sync engine's does.
     */
    private static ConversationSink sinkFor(TurnRequest turn, Conversation conversation, long generation,
                                            AtomicBoolean isCancelled) {
        return switch (turn.ownership()) {
            case TurnOwnership.Inline _ -> ConversationSink.insideParentTurn(conversation,
                    ConversationQueue.isBusy(conversation.id), generation, null);
            case TurnOwnership.Owned owned -> new ConversationSink(conversation, generation, isCancelled,
                    owned.pendingIds(), owned.kind());
            case TurnOwnership.Acquire _ -> new ConversationSink(conversation, generation, isCancelled);
        };
    }

    /**
     * Phase 2 entry: a conversation on the model router (JCLAW-1222) gets its model chosen first and the
     * whole loop bound to that choice; any other conversation runs the loop as it is. A routed turn that may speculate
     * starts its call on the previous turn's model while the router decides ({@link RouteSpeculation}).
     */
    @SuppressWarnings("java:S107") // streamLlmLoop's call surface plus the turn's attachments
    private static void streamRoutedLlmLoop(Agent agent, Conversation conversation, String channelType,
                                            String userMessage, @Nullable List<AttachmentService.Input> attachments,
                                            AtomicBoolean isCancelled, AgentRunner.StreamingCallbacks cb,
                                            LatencyTrace trace, AgentExecutionSink sink,
                                            TurnTerminal terminal)
            throws InterruptedException {
        var embedding = QueryEmbedPrefetch.startForRoutedTurn(agent, conversation, userMessage, trace);
        if (!TurnRouting.usesRouter(agent, conversation)) {
            FallbackTurn.run(agent, conversation, () -> {
                streamLlmLoop(agent, conversation, channelType, userMessage, isCancelled, cb, trace, sink, terminal);
                return null;
            });
            return;
        }
        var prior = TurnRouting.priorTurn(conversation);
        // A speculated call is a read stream's (startRound1), which a turn no reader is attached to does not make.
        var speculation = StreamedCall.unread() ? null
                : RouteSpeculation.start(agent, conversation, prior, userMessage, attachments, channelType, trace);
        if (speculation != null) {
            QueryEmbedPrefetch.callWith(embedding, () -> {
                streamSpeculatively(speculation, agent, conversation, channelType, userMessage, isCancelled, cb, trace,
                        sink, terminal);
                return null;
            });
            return;
        }
        var route = TurnRouting.decide(agent, conversation, prior, userMessage, attachments, channelType, trace);
        if (route == null) {
            cb.onError().accept(new SavedReplyFailure(TurnRouting.ROUTER_UNAVAILABLE_ERROR));
            return;
        }
        QueryEmbedPrefetch.callWith(embedding, () -> RoutedTurn.callWith(route, conversation, () -> {
            // Emitted before the prologue so the chat shows the model while the reply is still streaming.
            cb.onStatus().accept(routeFrame(agent, conversation));
            streamLlmLoop(agent, conversation, channelType, userMessage, isCancelled, cb, trace, sink, terminal);
            return null;
        }));
    }

    /** A round 1 started on the previous turn's model while the router decided, with the inputs it was built on. */
    private record Speculated(Round1Request request, LlmProvider.StreamAccumulator call,
                              RouteSpeculation.ModelInputs inputs, long startedNanos) {
        long runningMs() {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        }
    }

    /** What a speculated turn hands {@link #streamLlmLoop}: the round 1 the route kept, or the call it discarded. */
    private record SpeculationOutcome(Long conversationId, @Nullable Speculated kept,
                                      LlmProvider.TurnUsage.@Nullable DiscardedCall discarded) {}

    private static final ScopedValue<SpeculationOutcome> SPECULATION = ScopedValue.newInstance();

    private static @Nullable SpeculationOutcome speculationFor(Conversation conversation) {
        if (!SPECULATION.isBound()) return null;
        var outcome = SPECULATION.get();
        return outcome.conversationId().equals(conversation.id) ? outcome : null;
    }

    /**
     * JF-377: build the prompt for the previous turn's model and start its call, its output held, while the router
     * decides on another thread. A route that keeps the model and every input the request took from it releases the
     * held output, and the turn goes on from that call; any other route cancels it and runs the turn on its own model.
     */
    @SuppressWarnings("java:S107") // streamLlmLoop's call surface plus the speculation
    private static void streamSpeculatively(RouteSpeculation speculation, Agent agent, Conversation conversation,
                                            String channelType, String userMessage, AtomicBoolean isCancelled,
                                            AgentRunner.StreamingCallbacks cb, LatencyTrace trace,
                                            AgentExecutionSink sink, TurnTerminal terminal)
            throws InterruptedException {
        var held = new RouteSpeculation.Held(cb);
        Speculated started;
        try {
            started = speculation.onPreviousModel(conversation,
                    () -> startRound1(agent, conversation, channelType, userMessage, isCancelled, held.callbacks(), trace));
        } catch (RouteSpeculation.Abandoned _) {
            started = null;
        }
        if (started == null && CancellationManager.checkCancelled(isCancelled, agent, channelType, cb)) return;
        RouteDecision route;
        try {
            route = speculation.awaitRoute();
        } catch (RuntimeException | Error e) {
            if (started != null) discard(started, held, trace);
            throw e;
        }
        if (route == null) {
            if (started != null) discard(started, held, trace);
            cb.onError().accept(new SavedReplyFailure(TurnRouting.ROUTER_UNAVAILABLE_ERROR));
            return;
        }
        if (CancellationManager.checkCancelled(isCancelled, agent, channelType, cb)) {
            if (started != null) discard(started, held, trace);
            return;
        }
        var speculated = started;
        RoutedTurn.callWith(route, conversation, () -> {
            var kept = speculated != null
                    && speculated.inputs().equals(RouteSpeculation.ModelInputs.of(agent, conversation)) ? speculated : null;
            LlmProvider.TurnUsage.DiscardedCall discarded = null;
            if (kept != null) {
                trace.recordRouteSpeculation(true, kept.runningMs());
            } else if (speculated != null) {
                discarded = discard(speculated, held, trace);
                var reason = route.primary().equals(speculation.target())
                        ? "its request no longer matches the route (thinking level or model settings)"
                        : "the router chose " + route.primary().describe();
                EventLogger.info("router", agent.name, channelType, "Discarded the call started on %s while the router decided: %s"
                        .formatted(speculation.target().describe(), reason));
            }
            cb.onStatus().accept(routeFrame(agent, conversation));
            if (kept != null) held.release();
            var outcome = new SpeculationOutcome(Objects.requireNonNull(conversation.id), kept, discarded);
            ScopedValue.where(SPECULATION, outcome).call(() -> {
                streamLlmLoop(agent, conversation, channelType, userMessage, isCancelled, cb, trace, sink, terminal);
                return null;
            });
            return null;
        });
    }

    private static LlmProvider.TurnUsage.DiscardedCall discard(Speculated started, RouteSpeculation.Held held,
                                                               LatencyTrace trace) {
        var discarded = RouteSpeculation.discard(started.call(), held, started.inputs());
        trace.recordRouteSpeculation(false, started.runningMs());
        return discarded;
    }

    /** The prompt build and round 1's dispatch, under the previous turn's model; null when the build ended the turn. */
    private static @Nullable Speculated startRound1(Agent agent, Conversation conversation, String channelType,
                                                    String userMessage, AtomicBoolean isCancelled,
                                                    AgentRunner.StreamingCallbacks held, LatencyTrace trace) {
        var request = prepareRound1(agent, conversation, channelType, userMessage, isCancelled, held, trace);
        if (request == null) return null;
        var inputs = RouteSpeculation.ModelInputs.of(agent, conversation);
        long startedNanos = System.nanoTime();
        // streamFirstRoundWithRetry's first dispatch, with the null fallback a routed turn's round 1 takes.
        var call = LlmProvider.chatStreamAccumulateWithFailover(request.primary(), null,
                Objects.requireNonNull(inputs.modelId(), "agent has no model configured"),
                request.prepared().messages(), request.prepared().tools(), held.onToken(), held.onReasoning(),
                request.maxTokens(), request.thinkingMode(), channelType);
        return new Speculated(request, call, inputs, startedNanos);
    }

    /** Round 1's request as the prompt build left it, for the model the turn's route binds. */
    private record Round1Request(LlmProvider primary, AgentPromptPreparer.PreparedPrologue prepared,
                                 @Nullable String thinkingMode, @Nullable Integer maxTokens,
                                 @Nullable ModelInfo modelInfo, boolean supportsAudio) {}

    /**
     * Phase 2's prologue: resolve the provider, build and rewrite the prompt, and size the call. Null when the turn
     * ended here, its callbacks already told: no provider, or a cancel.
     */
    private static @Nullable Round1Request prepareRound1(Agent agent, Conversation conversation, String channelType,
                                                         String userMessage, AtomicBoolean isCancelled,
                                                         AgentRunner.StreamingCallbacks cb, LatencyTrace trace) {
        EventLogger.info("llm", agent.name, channelType,
                "Streaming: assembling prompt for conversation id: %d".formatted(conversation.id));

        var primary = resolveStreamingProvider(agent, conversation, channelType, cb);
        if (primary == null) return null;

        if (CancellationManager.checkCancelled(isCancelled, agent, channelType, cb)) return null;

        var prepared = AgentPromptPreparer.buildStreamingPrologue(agent, conversation, channelType, userMessage);

        trace.mark(LatencyTrace.PROLOGUE_PROMPT_BUILT);

        var modelInfo = ModelResolver.resolveModelInfo(agent, conversation, primary).orElse(null);
        var supportsAudioForStream = modelInfo != null && modelInfo.supportsAudio();
        prepared = rewriteReportingCompaction(agent, conversation, primary, prepared, modelInfo, cb.onStatus());
        var messages = prepared.messages();

        if (CancellationManager.checkCancelled(isCancelled, agent, channelType, cb)) return null;
        // Round 1's checkpoint and heartbeat, as the sync loop's first round has (JCLAW-291).
        AgentRunner.checkSubagentCancel(conversation);

        trace.mark(LatencyTrace.PROLOGUE_PROMPT_ASSEMBLED);

        var tools = prepared.tools();
        var thinkingMode = ModelResolver.resolveThinkingMode(agent, conversation, primary);
        EventLogger.info("llm", agent.name, channelType,
                "Streaming: calling %s / %s (%d messages, %d tools, %d skills%s)"
                        .formatted(primary.config().name(), ModelResolver.effectiveModelId(agent, conversation),
                                messages.size(), tools.size(), prepared.assembled().skills().size(),
                                thinkingMode != null ? ", thinking=" + thinkingMode : ""));
        var maxTokens = ContextWindowManager.effectiveMaxTokens(agent, conversation, primary, messages, tools);

        trace.mark(LatencyTrace.PROLOGUE_DONE);
        return new Round1Request(primary, prepared, thinkingMode, maxTokens, modelInfo, supportsAudioForStream);
    }

    /**
     * Phase 2 of streaming: assemble the prompt, resolve the provider, and run
     * the streaming LLM call loop (including tool-call continuation, retry on
     * transient errors, truncation handling, and usage reporting). A speculated
     * turn's round 1, when its route kept it, stands in for the prompt build
     * and the first dispatch.
     */
    // S107: the loop's surface plus the turn's terminal. MustBeClosed: the kill stays armed on the terminal until a
    // terminal callback closes it, just before the release (runTurn).
    @SuppressWarnings({"java:S107", "MustBeClosed"})
    private static void streamLlmLoop(Agent agent, Conversation conversation,
                                       String channelType, String userMessage,
                                       AtomicBoolean isCancelled, AgentRunner.StreamingCallbacks cb,
                                       LatencyTrace trace, AgentExecutionSink sink,
                                       TurnTerminal terminal)
            throws InterruptedException {

        var speculation = speculationFor(conversation);
        var kept = speculation != null ? speculation.kept() : null;
        var request = kept != null ? kept.request()
                : prepareRound1(agent, conversation, channelType, userMessage, isCancelled, cb, trace);
        if (request == null) return;
        var primary = request.primary();
        var prepared = request.prepared();
        var messages = prepared.messages();
        var tools = prepared.tools();
        var thinkingMode = request.thinkingMode();
        var maxTokens = request.maxTokens();
        var modelInfo = request.modelInfo();

        // Stream with tool call handling (HTTP, no JPA)
        var streamStartMs = System.currentTimeMillis() - (kept != null ? kept.runningMs() : 0L);
        // Turn-level cumulative usage. Each LLM round (first round here, plus
        // any tool-result continuation rounds inside handleToolCallsStreaming)
        // folds its per-round usage into this object. buildUsageJson below
        // reads from this cumulative so stats pills reflect the whole turn,
        // not just round 1 (JCLAW-76).
        var turnUsage = new LlmProvider.TurnUsage();
        var discarded = speculation != null ? speculation.discarded() : null;
        if (discarded != null) turnUsage.discarded(discarded);
        // JCLAW-108: route the actual LLM call through the effective modelId,
        // so conversation overrides take effect on the wire. Failover and
        // tool-loop continuations use the same effective id.
        var effectiveModelIdForCall = Objects.requireNonNull(
                ModelResolver.effectiveModelId(agent, conversation), "agent has no model configured");
        turnUsage.recordedOn(primary.config().name(), effectiveModelIdForCall);
        // JCLAW-1190: resolved once per turn; round 1 and every continuation round share it.
        var fallback = ModelResolver.fallbackFor(agent, conversation);
        // A routed turn fails over by promotion below, which moves the whole turn; the provider-level
        // failover would switch this one call and leave the rest of the turn on the model that refused.
        var routed = RoutedTurn.current(conversation);
        var roundOneFallback = routed != null ? null : fallback;
        var overflow = new ContextWindowManager.OverflowBudget();
        var access = MediaAccess.forTurn(agent, tools);
        var media = new StreamedMediaRetry(prepared.audioBearers(), prepared.imageBearers(), request.supportsAudio(),
                modelInfo != null && modelInfo.supportsVision(), access);
        // Round-1 stream, with a transient-5xx retry and a media-format refusal's resend. A resend's
        // messages carry transcripts or captions in place of the refused media, so the tool-call
        // continuation loop below goes on from them rather than sending the refused media again.
        var round1 = streamRound1SettlingMedia(primary, effectiveModelIdForCall, messages, tools, cb,
                maxTokens, thinkingMode, channelType, isCancelled, agent, conversation, overflow, media, true,
                roundOneFallback, kept != null ? kept.call() : null);
        if (round1 == null) return; // canceled mid-stream
        var accumulator = round1.accumulator();
        messages = round1.messages();

        if (CancellationManager.checkCancelled(isCancelled, agent, channelType, cb)) return;

        if (accumulator.error() != null) SubscriptionUsage.noteFailure(accumulator.error());
        var promoted = routed != null ? promoteRoutedFailover(routed, accumulator, agent, conversation, channelType, cb) : null;
        if (promoted != null) {
            primary = promoted;
            effectiveModelIdForCall = Objects.requireNonNull(
                    ModelResolver.effectiveModelId(agent, conversation), "agent has no model configured");
            turnUsage.recordedOn(primary.config().name(), effectiveModelIdForCall);
            thinkingMode = ModelResolver.resolveThinkingMode(agent, conversation, primary);
            maxTokens = ContextWindowManager.effectiveMaxTokens(agent, conversation, primary, messages, tools);
            modelInfo = ModelResolver.resolveModelInfo(agent, conversation, primary).orElse(null);
            fallback = ModelResolver.fallbackFor(agent, conversation);
            roundOneFallback = fallback;
            // The prologue built the uploads for the model that refused (JF-838, JF-852).
            messages = VisionAudioAssembler.forModel(messages, modelInfo, access);
            media = media.promotedTo(modelInfo);
            // The promoted call starts round 1 again, from its checkpoint.
            AgentRunner.checkSubagentCancel(conversation);
            var promotedRound = streamRound1SettlingMedia(primary, effectiveModelIdForCall, messages, tools, cb,
                    maxTokens, thinkingMode, channelType, isCancelled, agent, conversation, overflow, media, false,
                    fallback, null);
            if (promotedRound == null) return; // canceled mid-stream
            accumulator = promotedRound.accumulator();
            messages = promotedRound.messages();
            if (accumulator.error() != null) SubscriptionUsage.noteFailure(accumulator.error());
        }

        // After a routed turn's promotion, so the next-best model's window is tried before anything is trimmed.
        if (ToolCallLoopRunner.overflowed(primary, accumulator)) {
            var ctx = new ToolCallLoopRunner.StreamingTurnContext(agent, conversation, conversation.id, tools,
                    primary, roundOneFallback, cb, thinkingMode, isCancelled, trace, turnUsage, new ArrayList<>(),
                    channelType, sink, overflow);
            var recovered = ToolCallLoopRunner.recoverOverflowedStream(ctx, messages, accumulator);
            if (recovered == null) return; // canceled mid-stream
            // Round 1's own failure was noted above; a later call's that ends the turn is noted here, as
            // continuationFailure notes a continuation's.
            if (recovered != accumulator && recovered.error() != null) SubscriptionUsage.noteFailure(recovered.error());
            accumulator = recovered;
        }

        // The AUDIO_PASSTHROUGH_OUTCOME log already fired inside the helper; here we only surface a
        // terminal round-1 error to the caller (a streamed error can't be un-sent, so this ends the turn).
        if (accumulator.error() != null) {
            cb.onError().accept(accumulator.error());
            return;
        }

        // Round 1 folded into turn-level usage. addRound also propagates
        // round-local reasoning/content timing into TurnUsage so the
        // turn-level reasoningDurationMs spans first-reasoning → first-content
        // across every round (matches the frontend's live measurement).
        UsageMetricsBuilder.addRoundAndReport(turnUsage, accumulator, cb);
        var turnModel = modelInfo;
        var turnPrimary = primary;
        terminal.countingRounds(() -> turnUsage.hasProviderUsage() || turnUsage.hasJtokkitUsage()
                        ? UsageMetricsBuilder.buildUsageJson(turnUsage, withReportedWindow(turnPrimary, turnModel),
                                streamStartMs, agent, conversation, trace.streamBodyMs())
                        : null,
                () -> CompactionGate.afterReply(agent, conversation, turnPrimary, turnUsage));

        // JCLAW-104: the image collector lives at turn scope (not per recursion level) so a screenshot
        // captured mid-chain still reaches buildImagePrefix when the final synthesis happens in round N.
        var turn = new ToolCallLoopRunner.StreamingTurnContext(agent, conversation, conversation.id, tools, primary,
                fallback, cb, thinkingMode, isCancelled, trace, turnUsage, new ArrayList<>(), channelType, sink, overflow,
                new AtomicBoolean(), media);
        StreamingPostAccumulator post;
        try {
            var resent = ToolCallLoopRunner.resendCutOffStream(turn, messages, accumulator, 0);
            if (resent == null) {
                CancellationManager.checkCancelled(isCancelled, agent, channelType, cb);
                return;
            }
            if (resent.error() != null) {
                cb.onError().accept(resent.error());
                return;
            }
            // A second cut-off in the turn (max tokens hit mid-tool-call): the call is not run.
            post = ToolCallLoopRunner.isCutOffToolCall(resent)
                    ? new StreamingPostAccumulator(cutOffReply(resent.content(), agent, channelType, cb), true)
                    : runPostAccumulatorToolLoop(resent, turn, messages);
        } catch (LlmProvider.LlmException continuationFailed) {
            // Told inside the turn's model binding, as round 1's failure is: a no-reader turn's saved error reply then
            // starts its compaction on the model the turn ran on, not on the configured one (a router's is "auto").
            EventLogger.error("llm", agent.name, channelType,
                    "Streaming error: %s".formatted(continuationFailed.getMessage()));
            cb.onError().accept(continuationFailed);
            return;
        }

        // JF-219: armed until the terminal below closes it, just before it releases the conversation, so a stop any
        // time until then kills the runs a yielded round waits on.
        terminal.armYieldKill(ToolCallLoopRunner.killOnCancel(isCancelled, post.yieldedRunIds()));
        if (CancellationManager.checkCancelled(isCancelled, agent, channelType, cb)) return;

        // JCLAW-273: parent agent yielded into an async subagent. No final
        // assistant message to persist or emit; the parent's logical turn
        // resumes later from tools.SubagentSpawnTool#runAsyncAndAnnounce
        // once the child terminates.
        if (AgentRunner.YIELDED_RESPONSE.equals(post.content())) {
            terminal.yielding(post.yieldedRunIds());
            handleStreamingYield(agent, channelType, trace, cb);
            return;
        }

        trace.mark(LatencyTrace.STREAM_BODY_END);
        terminal.replying(post.replyTruncated());
        boolean committed = finalizeStreamingTurn(post.content(), post.replyTruncated(), turnUsage, modelInfo,
                streamStartMs, agent, conversation, primary, channelType, trace, sink, cb);

        // JCLAW-39: async memory auto-capture for the completed streaming turn.
        // Placed after finalize (response persisted + terminal emitted) so it
        // never blocks delivery; the YIELDED_RESPONSE path above already returned.
        // A reply the fence dropped belongs to a stopped turn, whose exchange is not captured.
        if (committed) {
            MemoryAutoCapture.captureAsync(agent, conversation.id, sink.requestId(), userMessage, post.content());
        }
    }

    /**
     * JCLAW-1222: hand a routed turn to the router's next-best model when round 1 failed before the user
     * saw anything — no visible or thinking delta — and a fallback on another provider exists.
     * Once anything has streamed the failure stands, for the reason JCLAW-1182 gives: a second model
     * cannot silently take over an answer already on screen. Returns the promoted provider, or null.
     */
    private static @Nullable LlmProvider promoteRoutedFailover(RoutedTurn.Binding routed,
                                                               LlmProvider.StreamAccumulator accumulator,
                                                               Agent agent, Conversation conversation,
                                                               String channelType,
                                                               AgentRunner.StreamingCallbacks cb) {
        if (!(accumulator.error() instanceof LlmProvider.LlmException failure) || accumulator.deltaSent()) return null;
        var from = routed.active();
        var to = routed.fallback();
        var provider = to != null ? ProviderRegistry.get(to.provider()) : null;
        if (to == null || provider == null) return null;
        routed.promote();
        EventLogger.warn("router", agent.name, channelType, "Failing over from %s to %s: %s"
                .formatted(from.describe(), to.describe(), failure.getMessage()));
        cb.onStatus().accept(routeFrame(agent, conversation));
        return provider;
    }

    /** The route status frame; call inside the {@link RoutedTurn} binding. */
    private static String routeFrame(Agent agent, Conversation conversation) {
        var frame = new JsonObject();
        frame.add("route", Objects.requireNonNull(ModelResolver.routeJson(agent, conversation)));
        return frame.toString();
    }

    /**
     * Resolve the streaming LLM provider for an agent+conversation. Fires
     * {@code cb.onError} and returns {@code null} when no provider is configured.
     */
    private static @Nullable LlmProvider resolveStreamingProvider(Agent agent, Conversation conversation,
                                                         @Nullable String channelType,
                                                         AgentRunner.StreamingCallbacks cb) {
        var providerName = ModelResolver.effectiveModelProvider(agent, conversation);
        var primary = providerName != null ? ProviderRegistry.get(providerName) : null;
        if (primary == null) {
            var error = AgentRunner.missingProviderError(providerName);
            EventLogger.error("llm", agent.name, channelType, error);
            cb.onError().accept(new SavedReplyFailure(error));
            return null;
        }
        return primary;
    }

    /**
     * Run the round-1 streaming call and retry once on transient HTTP 5xx errors, unless the turn's smaller resend takes
     * the retry's place ({@link #smallerResendFollows}). Returns {@code null} when cancellation fired during either
     * await. A {@code started} call, already dispatched, is awaited in place of the first.
     *
     * <p>JCLAW-1182: the dispatch is secondary-aware, the way the synchronous loop's has been
     * since JCLAW-300. It fails over only while the user cannot see the switch: on a breaker
     * refusal, or a failure before the call's first delta.
     */
    @SuppressWarnings("java:S107") // Streaming first-round invocation needs the full call surface
    private static LlmProvider.@Nullable StreamAccumulator streamFirstRoundWithRetry(
            LlmProvider primary, String effectiveModelIdForCall, List<ChatMessage> messages,
            @Nullable List<ToolDef> tools,
            AgentRunner.StreamingCallbacks cb, @Nullable Integer maxTokens,
            @Nullable String thinkingMode, @Nullable String channelType,
            AtomicBoolean isCancelled, Agent agent, Conversation conversation,
            ContextWindowManager.OverflowBudget overflow, LlmProvider.@Nullable Fallback fallback,
            LlmProvider.@Nullable StreamAccumulator started)
            throws InterruptedException {
        var accumulator = started != null ? started : StreamedCall.start(
                primary, fallback, effectiveModelIdForCall, messages, tools,
                cb.onToken(), cb.onReasoning(), maxTokens, thinkingMode, channelType);

        if (!CancellationManager.awaitAccumulatorOrCancel(accumulator, isCancelled, agent, channelType, cb)) return null;

        // Retry once on transient 5xx errors. Matched on the class the driver attaches
        // (JCLAW-1167), not on the message, which a 4xx body quoting "HTTP 5" also matches.
        // JCLAW-1188: a breaker's refusal is not transient — retrying re-enters the same open
        // breaker and can spend a HALF_OPEN permit the first refusal was waiting on.
        // An unread call has retried already, as the sync engine's does.
        // Made after a delta too, unlike the failover, which must not let another model take over a shown answer: the
        // retry's tokens follow the partial text, but the reply's end replaces what streamed with the retry's answer in
        // the web chat, Telegram, an off-thread Slack draft and WhatsApp. Only a Slack assistant thread and voice keep
        // the doubled start, a trade the operator chose over ending in an error (JF-1389).
        if (!StreamedCall.unread() && accumulator.error() instanceof LlmProvider.LlmException.ServerError
                && !(accumulator.error() instanceof LlmProvider.LlmException.BreakerOpen)
                && !smallerResendFollows(agent, conversation, primary, messages, tools, overflow, accumulator)) {
            EventLogger.warn("llm", agent.name, channelType, "Retrying streaming after transient error");
            accumulator = StreamedCall.start(
                    primary, fallback, effectiveModelIdForCall, messages, tools,
                    cb.onToken(), cb.onReasoning(), maxTokens, thinkingMode, channelType);
            if (!CancellationManager.awaitAccumulatorOrCancel(accumulator, isCancelled, agent, channelType, cb)) return null;
        }
        return accumulator;
    }

    /**
     * Whether the turn's overflow recovery answers {@code acc}, a round-1 call on {@code messages}, with a smaller resend
     * to {@code primary}: before any output, it failed in the primary's own refusal for length, or in a fallback's
     * failure carrying it, and the trim has something to drop. Round 1's 5xx retry would resend what the primary
     * refused, so the resend takes its place; when the trim has nothing to drop, no resend follows and the retry is made.
     */
    private static boolean smallerResendFollows(Agent agent, Conversation conversation, LlmProvider primary,
                                                List<ChatMessage> messages, @Nullable List<ToolDef> tools,
                                                ContextWindowManager.OverflowBudget overflow,
                                                LlmProvider.StreamAccumulator acc) {
        var refusal = ContextWindowManager.refusalBy(primary, acc.error());
        // Round 1 carries no tool images, so the recovery's trim adds nothing to messages.
        return refusal != null && !acc.deltaSent() && overflow.wouldTrim(messages, agent, conversation, primary, tools,
                ContextWindowManager.Additions.NONE, refusal);
    }

    /**
     * Round 1's stream with the 5xx retry ({@link #streamFirstRoundWithRetry}), sent again with transcripts or captions
     * when the provider refused its media ({@link StreamedMediaRetry}); null when the turn was canceled while waiting.
     * {@code firstCall} is false for a routed turn's promoted call, whose model the turn's first call already logged
     * each medium's passthrough for.
     */
    @SuppressWarnings("java:S107") // streamFirstRoundWithRetry's call surface, the media, which call it is and a started call
    private static StreamedMediaRetry.@Nullable Sent streamRound1SettlingMedia(
            LlmProvider primary, String effectiveModelId, List<ChatMessage> messages,
            @Nullable List<ToolDef> tools,
            AgentRunner.StreamingCallbacks cb, @Nullable Integer maxTokens,
            @Nullable String thinkingMode, @Nullable String channelType,
            AtomicBoolean isCancelled, Agent agent, Conversation conversation,
            ContextWindowManager.OverflowBudget overflow, StreamedMediaRetry media,
            boolean firstCall, LlmProvider.@Nullable Fallback fallback,
            LlmProvider.@Nullable StreamAccumulator started) throws InterruptedException {
        var acc = streamFirstRoundWithRetry(primary, effectiveModelId, messages, tools, cb, maxTokens,
                thinkingMode, channelType, isCancelled, agent, conversation, overflow, fallback, started);
        if (acc == null) return null;
        return media.settle(agent, conversation, primary, firstCall, messages, acc, rewritten ->
                streamFirstRoundWithRetry(primary, effectiveModelId, rewritten, tools, cb, maxTokens,
                        thinkingMode, channelType, isCancelled, agent, conversation, overflow, fallback, null));
    }

    /**
     * Outcome of {@link #runPostAccumulatorToolLoop}: the (possibly tool-loop-extended)
     * content, plus the round-1 reply-truncation flag that rides through to the persist
     * site so the chat UI can render a "Reply was truncated" marker (JCLAW-291).
     */
    private record StreamingPostAccumulator(String content, boolean replyTruncated, List<Long> yieldedRunIds) {
        StreamingPostAccumulator(String content, boolean replyTruncated) {
            this(content, replyTruncated, List.of());
        }
    }

    /**
     * Post round-1 processing: detect the empty-toolCalls truncation case, then drive
     * the tool-call loop if the model produced tool calls.
     */
    private static StreamingPostAccumulator runPostAccumulatorToolLoop(LlmProvider.StreamAccumulator accumulator,
                                                                        ToolCallLoopRunner.StreamingTurnContext turn,
                                                                        List<ChatMessage> messages) {
        var content = accumulator.content();

        // JCLAW-291: detect the empty-toolCalls truncation case — a plain
        // assistant reply that hit max_tokens. Sibling to the tool-call
        // truncation guard in the caller; that one fires only when toolCalls is
        // non-empty (incomplete JSON args), this one fires when toolCalls
        // is empty (the model just ran out of output budget mid-reply).
        boolean replyTruncated = TruncationDiagnostics.isTruncationFinish(accumulator.finishReason())
                && accumulator.toolCalls().isEmpty();
        if (replyTruncated) {
            TruncationDiagnostics.logEmptyToolCallsTruncation("streamLlmLoop", turn.agent(), turn.conversation(),
                    turn.provider(), turn.channelType(), accumulator.finishReason(), messages, turn.tools());
        }
        if (replyTruncated && (content == null || content.isBlank())) {
            // JCLAW-1203: nothing to mark — the output budget went to reasoning. Recover as an
            // empty continuation would; only when every retry is empty report the cut.
            var recovery = ToolCallLoopRunner.recoverEmptyReply(turn, messages, accumulator);
            if (recovery.cancelled() != null) return new StreamingPostAccumulator(recovery.cancelled(), false);
            if (recovery.content() != null) return new StreamingPostAccumulator(recovery.content(), recovery.truncated());
            var note = ToolCallLoopRunner.emptyReplyDiagnostic(turn);
            turn.cb().onToken().accept(note);
            return new StreamingPostAccumulator(note, true);
        }

        if (!accumulator.toolCalls().isEmpty()) {
            var outcome = ToolCallLoopRunner.handleToolCallsStreaming(turn, messages, accumulator.toolCalls(), content,
                    accumulator.providerContent(), 0, AgentRunner.maxToolRounds());
            return new StreamingPostAccumulator(outcome.content(), outcome.truncated(), outcome.yieldedRunIds());
        }
        return new StreamingPostAccumulator(content, replyTruncated);
    }

    /**
     * JCLAW-273: parent agent yielded into an async subagent. Fire {@code cb.onComplete}
     * with empty content so transports release their per-turn resources cleanly.
     */
    private static void handleStreamingYield(Agent agent, String channelType, LatencyTrace trace,
                                              AgentRunner.StreamingCallbacks cb) {
        EventLogger.info(AgentRunner.EVT_CATEGORY_AGENT, agent.name, channelType,
                "Streaming parent turn suspended via subagent_yield");
        trace.mark(LatencyTrace.STREAM_BODY_END);
        cb.onComplete().accept("");
    }

    /**
     * {@code modelInfo}, resolved before round 1, with the window {@code provider} reported since, as a refusal of this
     * turn's teaches one (JF-1275), so the usage records the window the next turn runs on, as the sync turn's does.
     */
    private static @Nullable ModelInfo withReportedWindow(LlmProvider provider, @Nullable ModelInfo modelInfo) {
        return provider.config() != null ? ReportedWindows.applyTo(provider.config().name(), modelInfo) : modelInfo;
    }

    /**
     * Persist the final assistant message and emit the terminal usage frame. Persist
     * BEFORE the terminal frame so the assistant message is committed by the time
     * {@code emitUsageAndComplete} fires {@code cb.onComplete}.
     *
     * @return whether the assistant row committed; false when the turn had lost the conversation
     */
    @SuppressWarnings("java:S107") // Final persist receives every piece of turn state by design
    private static boolean finalizeStreamingTurn(String content, boolean replyTruncated,
                                               LlmProvider.TurnUsage turnUsage,
                                               @Nullable ModelInfo modelInfo, long streamStartMs,
                                               Agent agent, Conversation conversation, LlmProvider primary,
                                               String channelType, LatencyTrace trace, AgentExecutionSink sink,
                                               AgentRunner.StreamingCallbacks cb) {
        // Build usage JSON before persisting so it can be stored alongside the message.
        // JCLAW-108: pass the conversation so resolved (override-aware) model identity
        // goes into usageJson. streamBodyMs (FIRST_TOKEN → STREAM_BODY_END) is the
        // denominator for realized generation rate.
        var usageJson = UsageMetricsBuilder.buildUsageJson(turnUsage, withReportedWindow(primary, modelInfo),
                streamStartMs, agent, conversation, trace.streamBodyMs());

        var finalContent = content;
        var finalReasoning = turnUsage.reasoningText();
        var finalTruncated = replyTruncated;
        long persistStartNs = System.nanoTime();
        boolean committed = sink.commitReply(() ->
            sink.appendAssistantMessage(finalContent, null, usageJson, finalReasoning, finalTruncated));
        trace.recordPersist((System.nanoTime() - persistStartNs) / 1_000_000L);
        // Ahead of the completion, which releases the conversation: a turn sent on it finds the compaction this reply
        // starts already running, and the close-out reads the list before that turn's message is stored.
        if (committed) {
            CompactionGate.afterReply(agent, conversation, primary, turnUsage);
            ChecklistCloseout.afterReply(agent, conversation.id, content, replyTruncated);
        }
        UsageMetricsBuilder.emitUsageAndComplete(agent, channelType, content, turnUsage, streamStartMs, usageJson, cb);
        return committed;
    }

    /**
     * The reply to a first round cut off again after its resend, its marker already sent to the reader. The
     * turn then ends through {@link #finalizeStreamingTurn} like any other, so the row is flagged truncated
     * and carries the turn's usage.
     */
    private static String cutOffReply(String content, Agent agent, String channelType,
                                      AgentRunner.StreamingCallbacks cb) {
        EventLogger.warn("llm", agent.name, channelType,
                "Response truncated (finish_reason=length) with pending tool calls — skipping execution of incomplete tool arguments");
        var reply = content.isEmpty()
                ? "I tried to use a tool but my response was too long and got cut off, so the tool call was not run."
                : content;
        cb.onToken().accept(reply.equals(content) ? "" : "\n\n*[Response was truncated — the incomplete tool call was not run.]*");
        return reply;
    }

    /**
     * {@link AgentPromptPreparer#applyMediaRewrite}, its compaction's progress going to {@code onStatus} as status
     * frames between the turn's init and its first token.
     */
    private static AgentPromptPreparer.PreparedPrologue rewriteReportingCompaction(
            Agent agent, Conversation conversation, LlmProvider primary, AgentPromptPreparer.PreparedPrologue prepared,
            @Nullable ModelInfo model, Consumer<String> onStatus) {
        return ScopedValue.where(CompactionProgress.SINK, onStatus).call(() ->
                AgentPromptPreparer.applyMediaRewrite(agent, conversation, primary, prepared, model));
    }
}
