package agents;

import llm.LlmProvider;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTurnStream;
import services.EventLogger;
import services.LoadTestFailures;
import services.SubagentRegistry;
import utils.AppClock;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * One turn's frames on its conversation's {@link ConversationTurnStream}, each built by {@link TurnFrames}. A frame
 * that cannot be built or published is logged and dropped: watching a turn must never break it.
 *
 * <p>An owning broadcast is the turn's own: it begins the turn when the turn acquires its conversation and publishes
 * its one terminal frame, and its {@code init} carries when it began, for a view that joins the turn late (JF-202), and
 * the turn's id, which that view's Stop names (JF-226). A
 * joining one adds frames to the turn open in the conversation when it was made, an inline subagent's in its parent's
 * or a coding run's in the turn that started it, and never ends it; once that turn ends it publishes nothing, so a
 * later turn never gets its frames. Once the turn's cancel flag is set, its next frame of any kind ends it as stopped
 * instead: what it had not committed is gone, and a reply after the flag is one the fenced sink dropped. A frame before
 * the terminal first commits the turn's stop marker while the turn still owns its conversation, so a view that reads
 * the saved rows on {@code stopped} finds it: a streamed turn's runner writes it only at its next cancel checkpoint,
 * and a stop that set the flag wrote it already (JF-677). A subagent run killed during a tool round sets its turn's flag
 * too, and its frame commits no marker, as its runner writes none for a kill.
 *
 * <p>A broadcast with a {@link Tab} builds each frame once for the tab and the watchers both (JF-209).
 */
public final class TurnBroadcast {

    /** What {@link #observeStopMarkerCommitsForTest} registered; empty outside a test. */
    private static final List<Consumer<Long>> STOP_MARKER_COMMIT_OBSERVERS = new CopyOnWriteArrayList<>();

    private final boolean owns;
    private final @Nullable AtomicBoolean cancelled;
    private final @Nullable Tab tab;
    /** The subagent run whose turn this is, read on the turn's thread as the broadcast is made; null for any other. */
    private final SubagentRegistry.@Nullable RunScope run;
    private volatile ConversationTurnStream.@Nullable Turn turn;
    private volatile @Nullable Instant startedAt;
    private volatile @Nullable Long ownerTurn;
    private volatile @Nullable Long request;
    private volatile @Nullable Long after;
    private volatile @Nullable Long conversationId;
    private volatile long generation;

    private TurnBroadcast(boolean owns, @Nullable AtomicBoolean cancelled, @Nullable Tab tab) {
        this.owns = owns;
        this.cancelled = cancelled;
        this.tab = tab;
        run = cancelled == null ? null : SubagentRegistry.currentRun();
    }

    /**
     * The stream of the request that sent a web turn ({@code POST /api/chat/stream}). It gets the very frames the turn's
     * broadcasts build for its watchers, and gets them whether or not the turn is open on the conversation's stream, so
     * a queued request still hears it queued. Its first token is the first that reaches it; it skips a later empty token
     * or reasoning delta, as the chat stream always has; and its terminal waits for {@link #sendTerminal}.
     */
    public static final class Tab {
        private final Consumer<byte[]> out;
        private final AtomicBoolean firstTokenClaimed = new AtomicBoolean();
        private volatile byte @Nullable [] terminal;

        /** {@code out} writes one frame's JSON to the request's stream. */
        public Tab(Consumer<byte[]> out) {
            this.out = out;
        }

        /**
         * Send the terminal frame the turn's broadcast built, once: its terminal callback calls this after the turn
         * released its conversation, so a client that sends its next message on reading it is never queued behind
         * the turn it ends.
         */
        public void sendTerminal() {
            var json = terminal;
            terminal = null;
            if (json != null) out.accept(json);
        }
    }

    /** A streamed turn's, canceled by {@code isCancelled}; it publishes nothing until {@link #acquired}. */
    static TurnBroadcast forStreamedTurn(AtomicBoolean isCancelled, @Nullable Tab tab) {
        return new TurnBroadcast(true, isCancelled, tab);
    }

    /** A turn that already owns {@code conversationId} at {@code generation}, with no cancel flag: it begins now. */
    public static TurnBroadcast owning(Long conversationId, long generation) {
        return owning(conversationId, generation, null);
    }

    /** {@link #owning(Long, long)} for a turn canceled by {@code cancelled}, its owner's flag (JF-197). */
    public static TurnBroadcast owning(Long conversationId, long generation, @Nullable AtomicBoolean cancelled) {
        var broadcast = new TurnBroadcast(true, cancelled, null);
        broadcast.acquired(conversationId, generation);
        return broadcast;
    }

    /** Frames for the turn open in {@code conversationId} now, if any; never begins or ends one. */
    public static TurnBroadcast joining(@Nullable Long conversationId) {
        return joining(conversationId, null);
    }

    private static TurnBroadcast joining(@Nullable Long conversationId, @Nullable Tab tab) {
        var broadcast = new TurnBroadcast(false, null, tab);
        if (conversationId != null) broadcast.turn = ConversationTurnStream.current(conversationId);
        return broadcast;
    }

    /**
     * {@code cb}, with each token, reasoning, status and tool call it gets also published to the turn open in
     * {@code conversationId}, and sent to {@code tab} when there is one: for frames that reach a chat stream outside the
     * turn's own callbacks, a coding run's harness events and the subagent wait relay. Its init and terminal callbacks
     * are {@code cb}'s own.
     */
    public static AgentRunner.StreamingCallbacks alsoPublishing(Long conversationId, AgentRunner.StreamingCallbacks cb,
                                                                @Nullable Tab tab) {
        var broadcast = joining(conversationId, tab);
        return new AgentRunner.StreamingCallbacks(
                cb.onInit(),
                token -> {
                    broadcast.token(token);
                    cb.onToken().accept(token);
                },
                reasoning -> {
                    broadcast.reasoning(reasoning);
                    cb.onReasoning().accept(reasoning);
                },
                status -> {
                    broadcast.status(status);
                    cb.onStatus().accept(status);
                },
                toolCall -> {
                    broadcast.toolCall(toolCall);
                    cb.onToolCall().accept(toolCall);
                },
                cb.onComplete(),
                cb.onError(),
                cb.onCancel());
    }

    /** Begin the turn as it acquires {@code conversationId} at {@code generation}, before it writes anything. */
    void acquired(Long conversationId, long generation) {
        this.conversationId = conversationId;
        this.generation = generation;
        startedAt = AppClock.now();
        // The turn owns the conversation now, a drained one too: its drain handed it over before the run began.
        ownerTurn = ConversationQueue.ownerTurn(conversationId, generation);
        try {
            turn = ConversationTurnStream.begin(conversationId, generation);
        } catch (RuntimeException e) {
            EventLogger.warn("turn-stream", "A turn could not begin on its conversation's stream: %s"
                    .formatted(e.getMessage()));
        }
    }

    /** The id of the message the turn saved as its request, which its {@link #init} names; before that init. */
    public void requestSaved(@Nullable Long messageId) {
        request = messageId;
    }

    /** For a turn that saves no request: the newest row saved before it, which its {@link #init} names; before that init. */
    public void rowsAfter(@Nullable Long messageId) {
        after = messageId;
    }

    public void init(Agent agent, Conversation conversation) {
        if (!owns) return;
        // Set before acquired opens the turn; a queued turn's init, which only its tab gets, has none.
        var started = startedAt;
        var turnId = ownerTurn;
        var messageId = request;
        var rowsAfter = after;
        frame(() -> TurnFrames.json(started == null ? TurnFrames.init(agent, conversation)
                        : TurnFrames.init(agent, conversation, started, turnId, messageId, rowsAfter)),
                ConversationTurnStream.Turn::publishInit, tab != null);
    }

    public void token(String content) {
        var open = watchedMidTurn();
        if (open == null && tab == null) return;
        boolean first = open != null && open.claimFirstToken();
        byte[] shared = null;
        if (open != null) {
            try {
                if (first) {
                    shared = tokenFrame(true, content);
                    if (owns) open.publishFirstToken(shared, content);
                    else open.publish(shared);
                } else {
                    shared = tokenFrame(false, content);
                    open.publishDelta(TurnFrames.Chunk.TOKEN, content, shared, owns);
                }
            } catch (RuntimeException e) {
                warnUnpublished(e);
            }
        }
        if (tab == null) return;
        boolean tabFirst = tab.firstTokenClaimed.compareAndSet(false, true);
        // A cut-off reply that is already whole closes with an empty token.
        if (!tabFirst && content.isEmpty()) return;
        tab.out.accept(shared != null && first == tabFirst ? shared : tokenFrame(tabFirst, content));
    }

    public void reasoning(String content) {
        frame(() -> TurnFrames.chunk(TurnFrames.Chunk.REASONING, content),
                (open, json) -> open.publishDelta(TurnFrames.Chunk.REASONING, content, json, owns),
                tab != null && !content.isEmpty());
    }

    public void status(String content) {
        frame(() -> TurnFrames.json(TurnFrames.status(content)), ConversationTurnStream.Turn::publish, tab != null);
    }

    public void toolCall(AgentRunner.ToolCallEvent event) {
        frame(() -> TurnFrames.json(TurnFrames.toolCall(event)), ConversationTurnStream.Turn::publish, tab != null);
    }

    /**
     * Who may see the deltas of one model call this turn is about to make (JF-678), for a turn no reader is attached to:
     * they can be taken back while no view has been subscribed to the conversation since the call began. A tab reads
     * them as they come, so its turn's never can be; a turn not open publishes none, so there is nothing to take back.
     */
    LlmProvider.Watchers watchCall() {
        if (tab != null) return () -> false;
        var open = owns ? openTurn() : null;
        if (open == null) return () -> true;
        var mark = open.markCall();
        return () -> open.takeBack(mark);
    }

    /** What this turn's own frames showed that no row holds, which its stop marker keeps; nothing for a joining one. */
    public ConversationTurnStream.Unsaved unsaved() {
        var known = turn;
        return owns && known != null ? known.unsaved() : ConversationTurnStream.Unsaved.NONE;
    }

    /** End the turn on its reply; a tab gets the frame at {@link Tab#sendTerminal}. */
    public void complete(String content) {
        end(() -> TurnFrames.json(TurnFrames.complete(content)), true);
    }

    /** End the turn on {@code error}; a tab gets the frame at {@link Tab#sendTerminal}. */
    public void error(Throwable error) {
        // Before the frame, which a load-test client takes as its cue to read the failure (JF-1450).
        LoadTestFailures.record(conversationId, error);
        end(() -> TurnFrames.json(TurnFrames.error(error)), true);
    }

    public void stopped() {
        var open = owns ? openTurn() : null;
        if (open == null) return;
        try {
            open.stop();
        } catch (RuntimeException e) {
            EventLogger.warn("turn-stream", "A turn could not be ended as stopped: %s".formatted(e.getMessage()));
        }
    }

    /**
     * End a sync turn by how it ended: its reply, empty for a yield as a streamed yield's is; {@code stopped} for a
     * subagent kill; an {@code error} for any other failure, or for none recorded, an {@link Error} escaping.
     */
    public void endWith(AgentRunner.@Nullable RunResult result, @Nullable RuntimeException failure) {
        if (failure instanceof RunCancelledException) stopped();
        else if (failure != null) error(failure);
        else if (result == null) error(new IllegalStateException("the turn ended without a reply"));
        else complete(result.yielded() ? "" : result.response());
    }

    /** Whether the turn this publishes to is still open; a joining broadcast made with none open never is. */
    public boolean isOpen() {
        return openTurn() != null;
    }

    /** A streamed turn that reached no terminal callback still ends, so no view waits on it; its tab has no callback left. */
    void endIfOpen() {
        if (owns && openTurn() != null) {
            end(() -> TurnFrames.json(TurnFrames.error(new IllegalStateException("the turn ended without a reply"))), false);
        }
    }

    private boolean cancelled() {
        return cancelled != null && cancelled.get();
    }

    /** The open turn the watchers get this frame through; once the cancel flag is set, it ends as stopped instead. */
    private ConversationTurnStream.@Nullable Turn watched() {
        var open = openTurn();
        if (open != null && cancelled()) {
            stopped();
            return null;
        }
        return open;
    }

    /** {@link #watched} for a frame before the terminal, which commits the turn's stop marker first. */
    private ConversationTurnStream.@Nullable Turn watchedMidTurn() {
        var open = openTurn();
        // A kill sets the flag while the run's tools run (ParallelToolExecutor.forwardKill), and the marker says the user
        // stopped the turn: a timeout kills a run too.
        if (open != null && cancelled() && (run == null || !run.stopRequested())) commitStopMarker(open);
        return watched();
    }

    private void commitStopMarker(ConversationTurnStream.Turn open) {
        var id = conversationId;
        if (id == null) return;
        STOP_MARKER_COMMIT_OBSERVERS.forEach(observer -> observer.accept(id));
        try {
            ConversationQueue.commitIfOwner(id, generation, null, () -> {
                // Under the queue's lock: the turn ends before it releases, and a drained next turn keeps the generation.
                if (open.isOpen()) ConversationService.appendStopMarkerIfUnanswered(id, open.unsaved());
            });
        } catch (RuntimeException e) {
            EventLogger.warn("queue", "Stop marker not written for conversation %d: %s".formatted(id, e.getMessage()));
        }
    }

    /**
     * Test-only: call {@code observer} with the conversation's id on a frame's thread each time the frame found its turn
     * open and its cancel flag set, before it takes the queue's lock to commit the turn's stop marker, so a test can end
     * the turn and hand its conversation on in between (JF-763). Process-global: it hears every turn, so it must keep to
     * the caller's own. Returns the handle that removes it.
     */
    public static Runnable observeStopMarkerCommitsForTest(Consumer<Long> observer) {
        STOP_MARKER_COMMIT_OBSERVERS.add(observer);
        return () -> STOP_MARKER_COMMIT_OBSERVERS.remove(observer);
    }

    /**
     * Build one frame and give it to the watchers and, when {@code toTab}, the tab. A frame the watchers alone would
     * get is logged and dropped if it fails; the tab's own failure is the turn's, as its callbacks' always was.
     */
    private void frame(Supplier<byte[]> build, BiConsumer<ConversationTurnStream.Turn, byte[]> publish, boolean toTab) {
        var open = watchedMidTurn();
        if (open == null && !toTab) return;
        byte[] json;
        try {
            json = build.get();
        } catch (RuntimeException e) {
            if (toTab) throw e;
            warnUnpublished(e);
            return;
        }
        if (open != null) {
            try {
                publish.accept(open, json);
            } catch (RuntimeException e) {
                warnUnpublished(e);
            }
        }
        if (toTab) Objects.requireNonNull(tab).out.accept(json);
    }

    private void end(Supplier<byte[]> terminal, boolean toTab) {
        if (!owns) return;
        var open = watched();
        var receiver = toTab ? tab : null;
        if (open == null && receiver == null) return;
        byte[] json;
        try {
            json = terminal.get();
        } catch (RuntimeException e) {
            if (open != null) {
                EventLogger.warn("turn-stream", "A turn's terminal frame could not be built: %s".formatted(e.getMessage()));
                stopped();
            }
            if (receiver != null) throw e;
            return;
        }
        if (open != null) {
            try {
                open.end(json);
            } catch (RuntimeException e) {
                EventLogger.warn("turn-stream", "A turn's terminal frame could not be published: %s"
                        .formatted(e.getMessage()));
                stopped();
            }
        }
        if (receiver != null) receiver.terminal = json;
    }

    private static byte[] tokenFrame(boolean first, String content) {
        return first ? TurnFrames.json(TurnFrames.firstToken(content)) : TurnFrames.chunk(TurnFrames.Chunk.TOKEN, content);
    }

    private static void warnUnpublished(RuntimeException e) {
        EventLogger.warn("turn-stream", "A frame of a turn could not be published: %s".formatted(e.getMessage()));
    }

    private ConversationTurnStream.@Nullable Turn openTurn() {
        var known = turn;
        return known != null && known.isOpen() ? known : null;
    }
}
