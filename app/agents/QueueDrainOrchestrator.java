package agents;

import channels.ChannelStreamingSink;
import org.jspecify.annotations.Nullable;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.Tx;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Post-turn conversation-queue draining + ownership-release machinery. The two
 * operations here cooperate to make sure that, no matter how a turn
 * terminates (normal complete, error, cancel, or exception), the
 * conversation's queue lock is released exactly once and any messages
 * queued during the turn get re-processed.
 *
 * <h2>JCLAW-117 ownership-transfer invariant</h2>
 * {@link ConversationQueue#drainTurn} returns the pending messages and
 * <em>keeps</em> {@code processing=true} when the list is non-empty —
 * ownership transfers to the caller, who is then responsible for either
 * re-draining (which auto-releases on empty) or explicitly calling
 * {@link ConversationQueue#releaseOwnership} on early-exit paths. This
 * class implements that contract on the agent-runner side; the
 * {@code QueueDrainOwnershipTest} regression suite pins the underlying
 * invariant.
 *
 * <h2>Release timing (JCLAW-…fast-loop race)</h2>
 * The terminal callbacks (onComplete / onError / onCancel) call
 * {@link #releaseQueueOnce} BEFORE invoking the wrapped caller's handler,
 * so the queue lock is freed before the SSE terminal frame flushes to
 * the wire. Without this, a fast client (e.g. the loadtest worker firing
 * back-to-back turns inside the same conversation) would observe the
 * SSE close, immediately fire the next request, and race the post-
 * onComplete finally block — the next {@code tryAcquire} would see
 * {@code processing=true} and short-circuit with the canned "queued"
 * response. The {@code queueReleased} CAS makes the release single-shot
 * so the outer finally block remains a defense-in-depth path for
 * exception cases.
 *
 * <p>A Telegram, Slack or WhatsApp turn releases only once its reply is sent (JF-263): the streamed turn after its
 * sink's seal or error returns, its files uploaded, a sync or drained one after the send {@link AgentRunner} makes
 * before releasing. The reply can go out as several messages, and a message waiting behind the turn would otherwise
 * run, and its reply reach the chat, between them. Telegram's document copy of a photo the reply already showed
 * (JCLAW-126) uploads beside the reply's later messages, and the send waits up to a minute for it; a copy still
 * uploading after that is the one message the next reply can overtake.
 */
public final class QueueDrainOrchestrator {

    private QueueDrainOrchestrator() {}

    /** What {@link #observeConversationReadsForTest} registered; empty outside a test. */
    private static final List<Consumer<Long>> CONVERSATION_READ_OBSERVERS = new CopyOnWriteArrayList<>();

    /**
     * Test-only: call {@code observer} with the conversation's id on a drain thread each time it is about to read the
     * conversation it was handed, so a test can stop the request in between, or fail the read by throwing (JF-1017).
     * Process-global: it hears every drain, so it must keep to the caller's own. Returns the handle that removes it.
     */
    public static Runnable observeConversationReadsForTest(Consumer<Long> observer) {
        CONVERSATION_READ_OBSERVERS.add(observer);
        return () -> CONVERSATION_READ_OBSERVERS.remove(observer);
    }

    /**
     * Idempotent queue release helper. The
     * {@link AtomicBoolean#compareAndSet} ensures exactly one drain
     * fires per turn even if multiple terminal callbacks race (which
     * shouldn't happen in normal flow, but the CAS makes the invariant
     * local to this method rather than relying on caller discipline).
     *
     * <p>{@code conversationIdRef} is a 1-element array so callers can
     * populate it after the wrapper that owns it has been constructed;
     * a {@code null} entry means the queue acquire never succeeded (e.g.
     * the queued-canned-response short-circuit) and the call is a safe
     * no-op. {@code generationRef} holds the generation the acquire returned.
     */
    static void releaseQueueOnce(Long[] conversationIdRef, long[] generationRef, AtomicBoolean queueReleased) {
        if (conversationIdRef[0] == null) return;
        if (!queueReleased.compareAndSet(false, true)) return;
        processQueueDrain(conversationIdRef[0], generationRef[0]);
    }

    /**
     * Drain the conversation queue after processing completes, then
     * re-process any waiting messages on a virtual thread. Each drained
     * message gets a full {@link AgentRunner#runWithOwnedQueue}
     * invocation (which reuses the queue ownership transferred by this
     * method's {@link ConversationQueue#drainTurn} call), streamed with no reader
     * attached, so the conversation's open views get its tokens. For external
     * channels (Telegram, Slack, WhatsApp), the response is dispatched
     * back through the channel via {@link AgentRunner#dispatchToChannel}
     * before the run releases the conversation (JF-263),
     * unless the turn yielded or was stopped before its reply; an operator
     * stop sends {@link AgentRunner#STOP_NOTICE} in its place (JF-197b).
     * For web, the response is persisted to the DB, and an open chat page
     * fetches it once it commits. On voice, an utterance's reply goes to the
     * overlay that waits on it (JF-702), a yield-resume's to the overlay open
     * on the conversation (JF-704), and any other is only saved.
     *
     * <p>Called from the {@code finally} block of both
     * {@link AgentRunner#run} and {@link AgentRunner#runStreaming} (via
     * {@link #releaseQueueOnce}). Failures are logged but never
     * propagated — the primary request must not fail because a queued
     * message's re-processing fails.
     *
     * <p>{@code generation} is the one the caller acquired with; after an operator
     * {@link ConversationQueue#stop} it is stale and this call changes nothing (GH-12) but ending
     * {@link ConversationQueue#stopListedRequest}'s answer for it.
     */
    static void processQueueDrain(Long conversationId, long generation) {
        // JCLAW-117: drainTurn() keeps processing=true when it hands on a
        // non-empty list — ownership transfers to this call. The drain
        // thread runOwned starts must either re-drain on success (the turn's
        // end will re-invoke processQueueDrain, and a later empty drain
        // releases) or explicitly releaseOwnership on early-exit paths
        // (findById returned null, or run threw before finally could fire).
        var drained = ConversationQueue.drainTurn(conversationId, generation);
        if (!drained.handed().isEmpty()) runOwned(conversationId, generation, drained.handed());
        // Last: the recheck can wait on an Include of any side, which the next request must not wait for (JF-955).
        var unrun = drained.unrun();
        if (unrun != null) SideConversations.takenOut(conversationId, List.of(unrun));
    }

    /**
     * Run {@code messages} on a drain thread and send the reply on their channel. The caller holds the
     * conversation at {@code generation} and hands it to the run, whose end drains or releases it: the
     * messages {@link #processQueueDrain} drained, or a stored message the boot sweep re-queued (JCLAW-1521).
     */
    public static void runOwned(Long conversationId, long generation, List<ConversationQueue.QueuedMessage> messages) {
        var drained = List.copyOf(messages);
        var sender = singleSender(drained);
        // A batch never spans threads, so the first message's thread is every one's (JF-1403).
        startDrainThread(() -> DangerousActionGate.withSender(sender == null ? null : sender.senderId(),
                sender == null ? null : sender.senderName(), sender == null ? null : sender.senderThread(), () -> {
            runDrained(conversationId, generation, drained);
            return null;
        }));
    }

    /**
     * JF-148: the drain thread inherits no trust, so the turn is the owner's only when every message it
     * runs was enqueued on one of the owner's turns; a batch holds one sender's messages, so a guest's never ride on the owner's trust.
     */
    public static boolean ownerInitiated(List<ConversationQueue.QueuedMessage> drained) {
        return !drained.isEmpty() && drained.stream().allMatch(ConversationQueue.QueuedMessage::ownerInitiated);
    }

    /**
     * The first drained message, when every one came from its member, so what the run queues in turn is theirs; null
     * when none or several. Its name is the first message's: a member renamed mid-batch is still one member.
     */
    private static ConversationQueue.@Nullable QueuedMessage singleSender(List<ConversationQueue.QueuedMessage> drained) {
        if (drained.isEmpty()) return null;
        var first = drained.getFirst();
        if (first.senderId() == null) return null;
        return drained.stream().allMatch(m -> Objects.equals(first.senderId(), m.senderId())) ? first : null;
    }

    private static void runDrained(Long conversationId, long generation, List<ConversationQueue.QueuedMessage> drained) {
        // JCLAW-273: a yield-resume's content is already a persisted announce row,
        // so it must not be re-appended. Dropping it from the combined block leaves
        // a mixed drain appending only the real inputs; when it is the whole drain
        // there is nothing to append and the run skips the append entirely.
        var appendable = drained.stream().filter(m -> !m.skipUserAppend()).toList();
        boolean skipUserAppend = appendable.isEmpty();
        var combined = skipUserAppend ? "" : ConversationQueue.formatCollectedMessages(appendable);
        var attachments = appendable.stream().flatMap(m -> m.attachments().stream()).toList();
        var pendingIds = ConversationQueue.pendingIdsOf(appendable);
        // Read from the request, not its stored row: a request whose row could not be written runs from memory.
        var kind = appendable.size() == 1 ? appendable.getFirst().kind() : null;
        // A wake never batches with another message (ConversationQueue.batchesBySender), so a drain holds one at most.
        var notice = drained.stream().map(ConversationQueue.QueuedMessage::notice).filter(Objects::nonNull)
                .findFirst().orElse(null);
        var msg = drained.getFirst(); // channel info is the same for all queued messages
        boolean runStarted = false;
        boolean filesSettled = false;
        var waiter = msg.waiter();
        try {
            CONVERSATION_READ_OBSERVERS.forEach(observer -> observer.accept(conversationId));
            var conversation = Tx.run(() -> ConversationService.findById(conversationId));
            if (conversation == null) {
                ConversationQueue.releaseOwnership(conversationId, generation);
                // Gone, it takes its requests' files whatever a stop listed: nothing can send them there again.
                drained.forEach(ConversationQueue::discardStaged);
                filesSettled = true;
                return;
            }
            var cancel = ConversationQueue.ownerCancel(conversationId, generation);
            var sink = waiter == null ? liveReply(conversationId, generation, drained) : null;
            runStarted = true;
            // JCLAW-117: the caller transferred queue ownership to this run —
            // use the owned-queue variant to avoid re-acquire.
            var result = DangerousActionGate.withOwnerInitiated(ownerInitiated(drained), conversation,
                    () -> sink == null
                            ? AgentRunner.runWithOwnedQueue(msg.agent(), conversation, combined,
                                    attachments, skipUserAppend, notice, generation, pendingIds, kind,
                                    ConversationQueue.replyTarget(conversationId, msg, cancel))
                            : AgentRunner.runWithOwnedQueue(msg.agent(), conversation, combined,
                                    attachments, skipUserAppend, notice, generation, pendingIds, kind,
                                    ChannelInboundDispatcher.channelCallbacks(sink, cancel)));
            // Stopped before its USER row consumed them, the rows would run the message again after a restart.
            if (result.stopped()) ConversationQueue.discardPending(pendingIds);
        } catch (Exception e) {
            EventLogger.error("queue", msg.agent().name, msg.channelType(),
                    "Failed to process queued message: %s".formatted(e.getMessage()));
            // Dropped rather than retried at every boot; a row the USER append consumed is already gone.
            ConversationQueue.discardPending(pendingIds);
            if (!runStarted) {
                // Before the release, so a stop after it lists nothing (JF-951).
                settleUnstarted(conversationId, generation, drained);
                filesSettled = true;
                AgentRunner.requestLeftUnsaved(conversationId);
                // Exception before run() — release so we don't wedge the queue.
                // If runWithOwnedQueue started and threw, its own finally ran
                // processQueueDrain which will observe pending and release
                // ownership correctly on the empty path.
                ConversationQueue.releaseOwnership(conversationId, generation);
            }
        } finally {
            // An Error skips the catch.
            if (!runStarted && !filesSettled) settleUnstarted(conversationId, generation, drained);
            // A turn that yielded, failed or found its conversation gone sends no reply, and the waiter still waits.
            if (waiter != null) waiter.ended();
            // A no-op once the turn took it; a wake whose turn never started would otherwise leave it hidden until a
            // restart, and its result unsent.
            if (notice != null) BackgroundCompletion.release(conversationId, notice);
        }
    }

    /**
     * The live reply the drained turn streams through (JF-1404), built from the newest of {@code drained} whose channel
     * gave one, as its inbound turn would have streamed, its typing cue started; a stop now ends it with its notice.
     * Null answers in one piece at the turn's end: a message a restart restored carries none, a stop that came first
     * sent its notice as a new message, and a factory that fails is logged.
     */
    private static @Nullable ChannelStreamingSink liveReply(Long conversationId, long generation,
                                                            List<ConversationQueue.QueuedMessage> drained) {
        var newest = drained.reversed().stream().filter(m -> m.liveReply() != null).findFirst().orElse(null);
        if (newest == null) return null;
        ChannelStreamingSink sink;
        try {
            sink = Objects.requireNonNull(newest.liveReply()).apply(conversationId);
        } catch (RuntimeException e) {
            EventLogger.warn("queue", newest.agent().name, newest.channelType(),
                    "Queued message's live reply not built, so its answer is sent whole: %s".formatted(e.getMessage()));
            return null;
        }
        if (!ConversationQueue.noticeThrough(conversationId, generation, sink::stop)) return null;
        sink.startTypingHeartbeat();
        return sink;
    }

    /**
     * A turn that never started moved none of its messages' staged files, and nothing else will, so they go unless a
     * stop listed the request for Queue again (JF-950).
     */
    private static void settleUnstarted(Long conversationId, long generation,
                                        List<ConversationQueue.QueuedMessage> drained) {
        if (ConversationQueue.dropUnsavedRequest(conversationId, generation)) {
            drained.forEach(ConversationQueue::discardStaged);
        }
    }

    /**
     * Start the thread that re-processes a drained message.
     *
     * <p>JCLAW-1226: it is forked from the turn that just finished, but the message it runs
     * may be a different sender's — so it must <em>not</em> inherit that turn's
     * {@link DangerousActionGate} trust flags ({@code OWNER_INITIATED}, {@code SENDER_ID},
     * {@code SENDER_NAME}, the fire origin), which are the only {@code InheritableThreadLocal}s in
     * {@code app/}. Inheriting them let
     * a guest message queued behind an owner's turn spend the owner's identity at the gate.
     *
     * <p>Public as a test seam: this is the fork whose inheritance the regression pins.
     */
    public static Thread startDrainThread(Runnable body) {
        return Thread.ofVirtual().inheritInheritableThreadLocals(false).name("agent-drain").start(body);
    }
}
