package services;

import agents.AgentRunner;
import agents.BackgroundCompletion;
import agents.DangerousActionGate;
import agents.QueueDrainOrchestrator;
import agents.TurnCancellation;
import com.google.gson.reflect.TypeToken;
import io.opentelemetry.context.Context;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.PendingInbound;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.voice.VoiceOverlays;
import utils.AppClock;
import utils.GsonHolder;

import java.lang.reflect.Type;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Per-conversation message queue that serializes agent processing.
 * Prevents state corruption when multiple messages arrive simultaneously.
 *
 * A message that arrives while a turn runs waits in line (JF-245). What runs next follows the conversation's
 * channel: on Telegram, Slack and WhatsApp the front sender's unbroken run of waiting messages goes as one turn,
 * and everywhere else each runs as its own.
 *
 * A message queued from an external channel or web chat is also kept in a {@link PendingInbound} row until its
 * USER row is appended, so a restart re-queues it (JCLAW-1521, JF-351).
 */
public class ConversationQueue {

    /** The event-log category tag for queue events. */
    private static final String QUEUE = "queue";

    private static final ConcurrentHashMap<Long, QueueState> queues = new ConcurrentHashMap<>();
    private static final int MAX_QUEUE_SIZE = 20;
    // Process-wide so a state evicted and recreated under a still-running stopped turn never reissues its generation.
    private static final AtomicLong GENERATIONS = new AtomicLong();
    // Not the generation: a drain hands the next message over under the same one, so two turns would share it. Seeded
    // from the boot time, as ConversationTurnStream's event ids are, so an id a page kept from before a restart names no
    // turn after it; about 1.8e15 now, under 2^53, so JavaScript reads it exactly.
    private static final AtomicLong TURNS = new AtomicLong(AppClock.now().toEpochMilli() * 1_000L);

    /**
     * @param skipUserAppend JCLAW-273: this message's content is already a persisted
     *                       USER row (a yield-resume announce), so the drain must run
     *                       it without re-appending {@code text}. Carried on the record
     *                       because the enqueue/drain boundary drops call arguments.
     * @param attachments    JCLAW-1514: the staged files the message arrived with, finalized
     *                       onto the drained turn's USER row
     * @param pendingId      JCLAW-1521: the {@link PendingInbound} row that keeps the message across
     *                       a restart, consumed with its USER row; null when it has none
     * @param ownerInitiated JF-148: {@link DangerousActionGate#ownerInitiated} where the message was
     *                       enqueued, which its drained turn runs under. A row a restart restores has
     *                       none recorded, so it drains as a guest's.
     * @param senderId       JF-237: the channel's id of the member who sent it, {@link DangerousActionGate#senderId}
     *                       where it was enqueued; null where none was bound, and for a row stored before the column
     *                       existed. In a group chat it is what makes the message one member's.
     * @param waiter         JF-702: the sender waiting on the message's reply, which its turn runs for; null when its
     *                       reply goes to its channel, or nowhere
     * @param notice         JF-206: the {@link BackgroundCompletion} notice a wake's turn reads; null for any other
     *                       message
     */
    public record QueuedMessage(String text, String channelType, String peerId, Agent agent,
                                boolean skipUserAppend, List<AttachmentService.Input> attachments,
                                @Nullable Long pendingId, boolean ownerInitiated, @Nullable String senderId,
                                @Nullable Waiter waiter, @Nullable Long notice) {
        public QueuedMessage {
            attachments = List.copyOf(attachments);
        }

        public QueuedMessage(String text, String channelType, String peerId, Agent agent, boolean skipUserAppend,
                             List<AttachmentService.Input> attachments, @Nullable Long pendingId,
                             boolean ownerInitiated, @Nullable String senderId, @Nullable Waiter waiter) {
            this(text, channelType, peerId, agent, skipUserAppend, attachments, pendingId, ownerInitiated, senderId,
                    waiter, null);
        }

        public QueuedMessage(String text, String channelType, String peerId, Agent agent, boolean skipUserAppend,
                             List<AttachmentService.Input> attachments, @Nullable Long pendingId,
                             boolean ownerInitiated, @Nullable String senderId) {
            this(text, channelType, peerId, agent, skipUserAppend, attachments, pendingId, ownerInitiated, senderId,
                    null);
        }

        /** The wake that starts the turn reading {@code notice}, which is already a saved row. */
        public static QueuedMessage wake(String channelType, String peerId, Agent agent, Long notice) {
            return new QueuedMessage("", channelType, peerId, agent, true, List.of(), null,
                    DangerousActionGate.ownerInitiated(), DangerousActionGate.senderId(), null, notice);
        }

        public QueuedMessage(String text, String channelType, String peerId, Agent agent,
                             boolean skipUserAppend, List<AttachmentService.Input> attachments) {
            this(text, channelType, peerId, agent, skipUserAppend, attachments, null);
        }

        public QueuedMessage(String text, String channelType, String peerId, Agent agent,
                             boolean skipUserAppend, List<AttachmentService.Input> attachments,
                             @Nullable Waiter waiter) {
            this(text, channelType, peerId, agent, skipUserAppend, attachments, null,
                    DangerousActionGate.ownerInitiated(), DangerousActionGate.senderId(), waiter);
        }

        public QueuedMessage(String text, String channelType, String peerId, Agent agent) {
            this(text, channelType, peerId, agent, false);
        }

        public QueuedMessage(String text, String channelType, String peerId, Agent agent, boolean skipUserAppend) {
            this(text, channelType, peerId, agent, skipUserAppend, List.of());
        }

        public QueuedMessage(String text, String channelType, String peerId, Agent agent,
                             @Nullable List<AttachmentService.Input> attachments) {
            this(text, channelType, peerId, agent, false, attachments == null ? List.of() : attachments);
        }

        private QueuedMessage withPendingId(@Nullable Long id) {
            return new QueuedMessage(text, channelType, peerId, agent, skipUserAppend, attachments, id, ownerInitiated,
                    senderId, waiter, notice);
        }

        public List<String> attachmentNames() {
            return attachments.stream().map(a -> a.originalFilename() != null ? a.originalFilename() : a.kind()).toList();
        }
    }

    /**
     * The sender of a message who waits on its reply, as the voice overlay waits on an utterance (JF-702): no channel
     * carries a voice reply, so a queued message's reply comes back here, and its turn runs on the sender's own cancel
     * flag, so the sender's barge-in, or the operator's Stop, reaches it whether it waits or runs.
     */
    public static final class Waiter {
        private final AtomicBoolean cancel;
        private final Consumer<String> onReply;
        private final Runnable onEnd;
        private final Runnable onQueued;
        private final AtomicBoolean queued = new AtomicBoolean();
        private final AtomicBoolean ended = new AtomicBoolean();

        /** {@link #Waiter(AtomicBoolean, Consumer, Runnable, Runnable)} with nothing to do as the message queues. */
        public Waiter(AtomicBoolean cancel, Consumer<String> onReply, Runnable onEnd) {
            this(cancel, onReply, onEnd, () -> { });
        }

        /**
         * @param cancel   the sender's cancel flag, which its message's turn runs on
         * @param onReply  sent the queued message's reply once its turn has saved it
         * @param onEnd    run once the queued message's turn has ended, after any reply, or once the message is dropped
         *                 unrun, when {@code cancel} is set first
         * @param onQueued run once the message waits behind another turn, under the queue's lock and before any drain
         *                 can send {@code onReply} its reply, so it must not wait
         */
        public Waiter(AtomicBoolean cancel, Consumer<String> onReply, Runnable onEnd, Runnable onQueued) {
            this.cancel = cancel;
            this.onReply = onReply;
            this.onEnd = onEnd;
            this.onQueued = onQueued;
        }

        public AtomicBoolean cancel() {
            return cancel;
        }

        /** Whether the message waited behind another turn, so its reply comes here rather than from its own stream. */
        public boolean queued() {
            return queued.get();
        }

        /** The queued message's turn has ended; runs {@code onEnd} once. */
        public void ended() {
            if (ended.compareAndSet(false, true)) onEnd.run();
        }

        private void dropped() {
            TurnCancellation.cancel(cancel);
            ended();
        }
    }

    /** Channels that acknowledge a message to the platform before JClaw stores it, so a queued one is kept in a row. */
    public static final Set<String> EXTERNAL_CHANNELS =
            Set.of(ChannelType.TELEGRAM.value, ChannelType.SLACK.value, ChannelType.WHATSAPP.value);

    /**
     * Where a queued message is kept in a row, so a restart runs it: the external channels, and web chat, whose page
     * shows a message waiting and never sends it again (JF-351). A voice utterance is answered only to the overlay that
     * heard it, which a restart closes, and an app's caller waits on its own request, so theirs are not kept.
     */
    static final Set<String> STORED_CHANNELS = Set.of(ChannelType.TELEGRAM.value, ChannelType.SLACK.value,
            ChannelType.WHATSAPP.value, ChannelType.WEB.value);

    private static final Type ATTACHMENT_LIST = new TypeToken<List<AttachmentService.Input>>() {}.getType();

    /** The generation a stop ended and the flag it set. */
    private record StoppedOwner(long generation, AtomicBoolean flag) {}

    static class QueueState {
        final ArrayDeque<QueuedMessage> pending = new ArrayDeque<>();
        boolean processing = false; // all reads/writes guarded by synchronized(this)
        /** Signals in-flight processing to cancel. Set by {@link #cancelTurn}, renewed on drain, replaced by {@link #stop}. */
        volatile AtomicBoolean cancelled = new AtomicBoolean(false);
        /** Renewed on every acquire and every {@link #stop}; a release carrying another value is a no-op. */
        long generation = 0;
        /** The current owner's own cancel flag, which {@link #stop} flips; set on every acquire and hand-over. */
        @Nullable AtomicBoolean ownerCancel;
        /** The current owner's {@link #ownerTurn id}, renewed with {@link #ownerCancel}; 0 while no turn owns it. */
        long ownerTurn;
        /** The owner the last {@link #stop} ended, for a run of it that has yet to read its flag ({@link #ownerCancel}). */
        @Nullable StoppedOwner lastStopped;
        /** Where the owner's reply goes, so a stop sends its notice there itself (JF-197b); null when it cannot. */
        @Nullable Consumer<String> ownerNotice;
        /**
         * The member whose message the running turn answers (JF-237); null when none is recorded, or when a batch
         * on a channel holds more than one member's.
         */
        @Nullable String ownerSender;
        /** Whether the owner's message has yet to be saved as its USER row, so its reply cannot have been saved. */
        boolean ownerRequestPending;
        /**
         * Whether that USER row is written in a transaction still open (JF-225): a stop reads committed rows only, so it
         * cannot mark the row itself.
         */
        boolean ownerRequestWriting;
        /**
         * Whether the owner's own reply is saved ({@link #commitReplyIfOwner}), so all its turn has left is to send it.
         * Not read from the rows: a resumed turn's request, saved while the turn before it ran, reads as answered by
         * that turn's reply (JF-263).
         */
        boolean ownerReplySaved;
        /** The stopped generation whose written request is owed its stop marker; 0 when none. */
        long markerOwedTo;
        /** What the last {@link #stop} still owes before the conversation it left owned by no turn is handed on. */
        int holds;
        /**
         * How many {@link #clearWaiting} and {@link #dropWaiting} calls dropped a message. A read after a clear lists
         * fewer messages while busy, as one after a hand-over does, and the chat page tells the two apart by this count.
         */
        int clears;
        /**
         * Wall-clock ms of the last activity that touched this state (tryAcquire / drain /
         * releaseOwnership). Used by {@link #evictIdle} to skip recently-active entries.
         * Volatile so the read path of evictIdle's iterator doesn't have to take the lock
         * before deciding whether a state is even a candidate; the authoritative check
         * (under the per-state lock) re-reads it.
         */
        volatile long lastActivityMs = System.currentTimeMillis();

        /** @return whether the conversation was busy until now */
        synchronized boolean finishProcessing() {
            boolean wasProcessing = processing;
            processing = false;
            ownerCancel = null;
            ownerTurn = 0;
            ownerNotice = null;
            ownerSender = null;
            ownerRequestPending = false;
            ownerRequestWriting = false;
            ownerReplySaved = false;
            return wasProcessing;
        }

        synchronized boolean isProcessing() {
            return processing;
        }
    }

    /** Returned by {@link #tryAcquireOwnership} when the message was queued instead of acquiring. */
    public static final long NOT_ACQUIRED = -1L;

    /**
     * Try to acquire the conversation for processing.
     *
     * @param conversationId the conversation to acquire
     * @param message        the inbound message asking for processing
     * @return {@code true} when acquired (caller should process the
     *         message), {@code false} when the conversation is already
     *         being processed and the message was queued / handled
     *         in line (JF-245)
     */
    public static boolean tryAcquire(Long conversationId, QueuedMessage message) {
        return tryAcquireOwnership(conversationId, message, null) != NOT_ACQUIRED;
    }

    /**
     * {@link #tryAcquire} that returns the ownership generation the caller must pass to
     * {@link #drain(Long, long)} / {@link #releaseOwnership(Long, long)}.
     *
     * @param ownerCancel the turn's own cancel flag, which {@link #stop} flips; null registers a fresh one, which
     *                    {@link #ownerCancel} hands the turn (JF-197)
     * @return the acquired generation (non-negative), or {@link #NOT_ACQUIRED} when queued
     */
    public static long tryAcquireOwnership(Long conversationId, QueuedMessage message,
                                           @Nullable AtomicBoolean ownerCancel) {
        return tryAcquireOwnership(conversationId, message, ownerCancel, null);
    }

    /**
     * {@link #tryAcquireOwnership(Long, QueuedMessage, AtomicBoolean)} whose turn's reply goes to {@code ownerNotice},
     * where a stop sends its notice itself (JF-197b); null leaves the notice to the stopped turn.
     */
    public static long tryAcquireOwnership(Long conversationId, QueuedMessage message,
                                           @Nullable AtomicBoolean ownerCancel,
                                           @Nullable Consumer<String> ownerNotice) {
        var state = queues.computeIfAbsent(conversationId, _ -> new QueueState());

        // All processing-flag + queue decisions must be atomic to prevent
        // TOCTOU races where two threads both believe they acquired the conversation.
        // We only DECIDE under the lock; the EventLogger emits (synchronous file-append
        // + a batched DB flush) happen AFTER releasing it, mirroring the "Message queued"
        // log below — never hold the ingress lock across that I/O.
        boolean droppedOverflow = false;
        var dropped = new ArrayList<QueuedMessage>();
        @Nullable RuntimeException storeFailure = null;
        long acquired = NOT_ACQUIRED;
        List<QueuedMessage> handed = List.of();
        long handedGeneration = 0;
        synchronized (state) {
            state.lastActivityMs = System.currentTimeMillis();

            if (!state.processing && ownerCancel != null && CHANNEL_STOPS.containsKey(ownerCancel)) {
                // JF-197b: a stop set and renewed the conversation's flag after this streamed channel message read it.
                // On that flag its turn would end at once as stopped; it runs as a drained message, on a fresh one.
                markQueued(message);
                state.processing = true;
                state.generation = GENERATIONS.incrementAndGet();
                handedGeneration = state.generation;
                var queued = message;
                if (isStored(message)) {
                    try {
                        queued = message.withPendingId(insertPending(conversationId, message));
                    } catch (RuntimeException e) {
                        storeFailure = e;
                    }
                }
                state.pending.addLast(queued);
                handed = handOver(state);
            } else if (!state.processing) {
                state.processing = true;
                state.ownerCancel = ownerCancel != null ? ownerCancel : new AtomicBoolean(false);
                state.ownerTurn = TURNS.incrementAndGet();
                state.ownerNotice = ownerNotice;
                state.ownerSender = message.senderId();
                state.ownerRequestPending = !message.skipUserAppend();
                state.ownerRequestWriting = false;
                state.ownerReplySaved = false;
                state.generation = GENERATIONS.incrementAndGet();
                acquired = state.generation;
            } else {
                markQueued(message);
                if (state.pending.size() >= MAX_QUEUE_SIZE) {
                    var oldest = state.pending.pollFirst();
                    if (oldest != null) dropped.add(oldest);
                    droppedOverflow = true;
                }
                // Written under the lock, so no drain can take the message before its row commits.
                var queued = message;
                discardPending(pendingIdsOf(dropped));
                if (isStored(message)) {
                    try {
                        queued = message.withPendingId(insertPending(conversationId, message));
                    } catch (RuntimeException e) {
                        storeFailure = e;
                    }
                }
                state.pending.addLast(queued);
            }
        }

        dropWaiters(conversationId, dropped);
        // Queued too: every tab open on the conversation re-reads its queue and shows the message waiting (JF-202).
        announceBusy(conversationId, true);
        if (acquired != NOT_ACQUIRED) return acquired;

        if (storeFailure != null) {
            EventLogger.warn(QUEUE, message.agent().name, message.channelType(),
                    "Queued message for conversation %d not stored; a restart drops it: %s"
                            .formatted(conversationId, storeFailure.getMessage()));
        }

        if (!handed.isEmpty()) {
            QueueDrainOrchestrator.runOwned(conversationId, handedGeneration, handed);
            return NOT_ACQUIRED;
        }

        if (droppedOverflow) {
            EventLogger.warn(QUEUE, message.agent().name, message.channelType(),
                    "Queue overflow for conversation %d, dropped oldest message".formatted(conversationId));
        }

        EventLogger.info(QUEUE, message.agent().name, message.channelType(),
                "Message queued for conversation %d (position: %d)"
                        .formatted(conversationId, getQueueSize(conversationId)));

        return NOT_ACQUIRED;
    }

    /**
     * {@link #tryAcquireOwnership} for the stored messages a restart left on one conversation (JCLAW-1521).
     * They predate everything this process received, so none interrupts: the first acquires
     * when no turn holds the conversation, and the rest queue ahead of the messages that arrived since the
     * restart, in their own order. Overflow drops the oldest, as for any arrival; none is stored again.
     *
     * @param restored the conversation's {@link #restore restored} messages, oldest first; not empty
     * @return the generation when the first acquired and the caller must run it, or {@link #NOT_ACQUIRED}
     *         when every message was queued
     */
    public static long tryAcquireRestored(Long conversationId, List<QueuedMessage> restored) {
        var state = queues.computeIfAbsent(conversationId, _ -> new QueueState());
        var first = restored.getFirst();
        long acquired = NOT_ACQUIRED;
        var dropped = new ArrayList<QueuedMessage>();
        synchronized (state) {
            var queued = restored;
            if (!state.processing) {
                state.processing = true;
                state.ownerCancel = new AtomicBoolean(false);
                state.ownerTurn = TURNS.incrementAndGet();
                state.ownerNotice = replyTarget(first);
                state.ownerSender = first.senderId();
                state.ownerRequestPending = true;
                state.ownerRequestWriting = false;
                state.ownerReplySaved = false;
                state.generation = GENERATIONS.incrementAndGet();
                acquired = state.generation;
                queued = restored.subList(1, restored.size());
            }
            for (var message : queued.reversed()) state.pending.addFirst(message);
            while (state.pending.size() > MAX_QUEUE_SIZE) dropped.add(state.pending.removeFirst());
        }
        if (!dropped.isEmpty()) {
            discardPending(pendingIdsOf(dropped));
            dropWaiters(conversationId, dropped);
            EventLogger.warn(QUEUE, first.agent().name, first.channelType(),
                    "Queue overflow for conversation %d, dropped %d oldest message(s)"
                            .formatted(conversationId, dropped.size()));
        }
        if (acquired != NOT_ACQUIRED) announceBusy(conversationId, true);
        return acquired;
    }

    /**
     * The current ownership generation, for an owned-queue caller that was handed ownership
     * without its generation (the public 3-arg {@code AgentRunner.runWithOwnedQueue}).
     */
    public static long currentGeneration(Long conversationId) {
        var state = queues.get(conversationId);
        if (state == null) return 0;
        synchronized (state) {
            return state.generation;
        }
    }

    /**
     * Stop the turn running in {@code conversationId}, whatever the channel (GH-12): set its owner's cancel flag, write
     * the stop marker, hand the conversation to the next pending message or, with none, release it so the next send
     * acquires instead of queueing, and end the turn on the conversation's stream as stopped. A request the turn has
     * written but not committed gets its marker once it commits, and only then is the conversation handed on (JF-225).
     * The stopped turn's later release carries a stale generation and is a no-op. The operator's Stop makes this stop through
     * {@link #stopOperatorTurn}; tests drive the queue through this one.
     *
     * @return {@code true} when a turn owned the conversation and was stopped; {@code false}, changing nothing,
     *         otherwise
     */
    public static boolean stop(Long conversationId) {
        return stopWhen(conversationId, null, _ -> true, null, null, null) == OperatorStop.STOPPED;
    }

    /** What the operator's stop found (JF-202). */
    public enum OperatorStop {
        STOPPED, IDLE, UNSTOPPABLE,
        /** A group member's stop of a turn that answers someone else's message (JF-237): nothing changed. */
        NOT_YOURS
    }

    /** A stop limited to the turn that answers {@code sender}'s message; a null sender, with none recorded, matches no turn. */
    public record OwnMessageOnly(@Nullable String sender) {
        boolean sentBy(@Nullable String other) {
            return sender != null && sender.equals(other);
        }
    }

    /** What a stop of a Telegram, Slack or WhatsApp conversation's turn owes the person who sent its message (JF-197b). */
    public enum ChannelStop {
        /** The operator's, which the stop had nowhere to send: the stopped turn tells the person at its end. */
        NOTICE,
        /** The operator's, which the stop sent itself, before the next queued message ran (decision 6). */
        SENT,
        /** Owes the person nothing more: their own {@code /stop} answered them. */
        SILENT
    }

    /** The conversations whose turn the operator's Stop applies to: every one but an app's (JF-197b). */
    private static final Set<String> OPERATOR_STOPPABLE = Set.of(ChannelType.WEB.value, ChannelType.TELEGRAM.value,
            ChannelType.SLACK.value, ChannelType.WHATSAPP.value, ChannelType.VOICE.value);

    /**
     * The flags stops of channel conversations' turns set, by identity, with what each stop owes the channel. Weak, so an
     * entry goes with the stopped turn that holds the flag, whichever way that turn ends.
     */
    private static final Map<AtomicBoolean, ChannelStop> CHANNEL_STOPS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * The operator's Stop, from the chat page's button and from a {@code /stop} typed in Chat (JF-202): under one lock,
     * find the conversation idle, or its turn one the operator cannot stop ({@link #operatorStoppable}), or stop it as
     * {@link #stop} does. Only a stopped turn changes anything. The next queued message then takes the conversation,
     * unless {@link #stopDropsQueue} drops the queue, and on a Telegram, Slack or WhatsApp conversation the person who
     * sent the stopped message is told (JF-197b). There a turn whose reply is saved is found idle: all it has left is
     * to send that reply (JF-263).
     */
    public static OperatorStop stopOperatorTurn(Long conversationId, @Nullable String channelType) {
        return stopOperatorTurn(conversationId, channelType, true);
    }

    /**
     * {@link #stopOperatorTurn(Long, String)}, telling the person on the channel only when {@code notice}: a
     * {@code /stop} they sent on the channel answers them itself.
     */
    public static OperatorStop stopOperatorTurn(Long conversationId, @Nullable String channelType, boolean notice) {
        return stopOperatorTurn(conversationId, channelType, notice, null);
    }

    /**
     * {@link #stopOperatorTurn(Long, String, boolean)} of the turn whose {@link #ownerTurn id} is {@code turn}, the one
     * the chat page shows (JF-226). Once that turn no longer owns the conversation the stop finds it
     * {@link OperatorStop#IDLE} and changes nothing, so a click that lands after its reply cannot stop the message that
     * runs next. Null stops whatever runs.
     */
    public static OperatorStop stopOperatorTurn(Long conversationId, @Nullable String channelType, boolean notice,
                                                @Nullable Long turn) {
        return stopOperatorTurn(conversationId, channelType, notice, turn, null);
    }

    /**
     * {@link #stopOperatorTurn(Long, String, boolean, Long)} that, given {@code ownMessageOnly}, stops the turn only
     * when it answers that member's message and otherwise changes nothing, answering {@link OperatorStop#NOT_YOURS}
     * (JF-237): a group member's {@code /stop}. Idle is still {@link OperatorStop#IDLE}, which reveals nothing.
     */
    public static OperatorStop stopOperatorTurn(Long conversationId, @Nullable String channelType, boolean notice,
                                                @Nullable Long turn, @Nullable OwnMessageOnly ownMessageOnly) {
        var stop = notice ? ChannelStop.NOTICE : ChannelStop.SILENT;
        var owed = channelType != null && EXTERNAL_CHANNELS.contains(channelType) ? stop : null;
        return stopWhen(conversationId, channelType, state -> operatorStoppable(state, channelType), owed, turn,
                ownMessageOnly);
    }

    /**
     * The id of the turn that owns {@code conversationId} at {@code generation}, which the page's Stop names (JF-226):
     * unique to that turn, whereas a drained message runs under the generation of the turn before it. Null when no
     * turn owns the conversation there: it is idle, a stop has made the generation stale, or a stop's notice owns it.
     */
    public static @Nullable Long ownerTurn(Long conversationId, long generation) {
        var state = queues.get(conversationId);
        if (state == null) return null;
        synchronized (state) {
            return state.generation == generation && stoppableFlag(state) != null ? state.ownerTurn : null;
        }
    }

    /**
     * The {@link #ownerTurn id} of the turn running on {@code flag}, the cancel flag its caller gave it, while that turn
     * owns {@code conversationId}; null once it no longer does, or when its message queued instead.
     */
    public static @Nullable Long ownerTurnOf(Long conversationId, AtomicBoolean flag) {
        var state = queues.get(conversationId);
        if (state == null) return null;
        synchronized (state) {
            return stoppableFlag(state) == flag ? state.ownerTurn : null;
        }
    }

    /**
     * What the stop that set {@code flag} owes the channel its turn replies on; null when no stop of a Telegram, Slack or
     * WhatsApp conversation set it, as for a cancel with no stop behind it (JF-197b).
     */
    public static @Nullable ChannelStop channelStop(AtomicBoolean flag) {
        return CHANNEL_STOPS.get(flag);
    }

    /** Whether the operator's Stop applies to the turns of a conversation on {@code channelType}: all but an app's. */
    public static boolean operatorStoppable(@Nullable String channelType) {
        return channelType != null && OPERATOR_STOPPABLE.contains(channelType);
    }

    /**
     * Whether Stop drops the messages queued behind the turn on {@code channelType} rather than running the next: only on
     * voice, whose speaker is the operator. Their Stop ends the exchange, and the overlay listens again at once, so what
     * they say next replaces any utterance still waiting (JF-222, JF-702). Everywhere else they run in arrival order
     * (JF-197b, JF-227), and {@code /queue clear} is how they are dropped.
     */
    public static boolean stopDropsQueue(@Nullable String channelType) {
        return ChannelType.VOICE.value.equals(channelType);
    }

    /**
     * @param channelType the conversation's, which decides whether the queue is dropped; null keeps it
     * @param owed        what the stop owes the channel, recorded against the stopped flag; null when nothing
     * @param turn        the {@link #ownerTurn id} of the turn to stop, which must still own the conversation; null
     *                    stops whatever runs
     * @param ownMessageOnly when set, the stop applies only to a turn answering that member's message
     */
    private static OperatorStop stopWhen(Long conversationId, @Nullable String channelType,
                                         Predicate<QueueState> allowed, @Nullable ChannelStop owed,
                                         @Nullable Long turn, @Nullable OwnMessageOnly ownMessageOnly) {
        var state = queues.get(conversationId);
        if (state == null) return OperatorStop.IDLE;
        AtomicBoolean stopped;
        long stoppedGeneration;
        @Nullable Consumer<String> notice = null;
        @Nullable RuntimeException markerFailure = null;
        boolean markerOwed;
        StopRelease release;
        synchronized (state) {
            // A stop's notice owns it with no turn behind it (decision 6): nothing runs to stop.
            if (!state.processing || state.ownerCancel == null) return OperatorStop.IDLE;
            // Under this lock, so the named turn cannot hand the conversation on between the check and the stop.
            if (turn != null && turn != state.ownerTurn) return OperatorStop.IDLE;
            stopped = stoppableFlag(state);
            if (stopped == null || !allowed.test(state)) return OperatorStop.UNSTOPPABLE;
            if (ownMessageOnly != null && !ownMessageOnly.sentBy(state.ownerSender)) return OperatorStop.NOT_YOURS;
            // A channel turn whose reply is saved keeps the conversation only to send it (JF-263): handed on now, the
            // next message's reply would land among that reply's messages. Ahead of the marker and the stream's hold,
            // since this stop changes nothing.
            if (owed != null && state.ownerReplySaved) return OperatorStop.IDLE;
            // Committed before the release, so the next turn's request cannot land ahead of it. The reply's commit
            // takes this lock too, so it either landed already, and no marker is due, or will be refused.
            try {
                // The turn publishes no frame after this read but its terminal, so the marker keeps what was seen.
                var shown = ConversationTurnStream.holdForStop(conversationId, state.generation);
                ConversationService.appendStopMarkerIfUnanswered(conversationId, shown);
            } catch (RuntimeException e) {
                markerFailure = e;
            }
            var stop = owed;
            if (owed == ChannelStop.NOTICE && state.ownerNotice != null) {
                notice = state.ownerNotice;
                stop = ChannelStop.SENT;
            }
            // Before the flag: a turn that sees it set must find what the stop owes its channel.
            if (stop != null) CHANNEL_STOPS.put(stopped, stop);
            stopped.set(true);
            // A channel turn's flag is the conversation's, and the stale drain never clears it: renew it.
            if (stopped == state.cancelled) state.cancelled = new AtomicBoolean(false);
            stoppedGeneration = state.generation;
            state.lastStopped = new StoppedOwner(stoppedGeneration, stopped);
            state.generation = GENERATIONS.incrementAndGet();
            // The marker above may have closed an older request, or none: the row being written gets its own once it
            // commits, before the next message runs, so it lands under the request and ahead of that message (JF-225).
            markerOwed = state.ownerRequestWriting;
            release = releaseAfterStop(state, channelType, notice != null, markerOwed, stoppedGeneration);
        }
        // The watchers' turn ends now, not when the stopped turn next looks at its flag.
        ConversationTurnStream.stop(conversationId, stoppedGeneration);
        if (markerFailure != null) {
            EventLogger.warn(QUEUE, "Stop marker not written for conversation %d: %s"
                    .formatted(conversationId, markerFailure.getMessage()));
        }
        TurnCancellation.cancel(stopped);
        dropWaiters(conversationId, release.dropped());
        if (notice != null) {
            // Ahead of the thread, whose drain can find nothing queued and announce the conversation idle.
            announceBusy(conversationId, true);
            sendThenHandOn(conversationId, release.handedGeneration(), notice);
        } else if (markerOwed) {
            // Announces nothing: still busy, until the request's transaction ends, which may already have handed it on.
        } else if (release.handed().isEmpty()) {
            announceBusy(conversationId, false);
        } else {
            QueueDrainOrchestrator.runOwned(conversationId, release.handedGeneration(), release.handed());
            // The message left the queue: every tab open on the conversation reads it again.
            announceBusy(conversationId, true);
        }
        return OperatorStop.STOPPED;
    }

    /** What a stop's release did with the conversation: the messages it handed on, at which generation, and dropped. */
    private record StopRelease(List<QueuedMessage> handed, long handedGeneration, List<QueuedMessage> dropped) {}

    /**
     * Under the state lock, once a stop has set its turn's flag: hold the conversation for the stop's notice and owed
     * marker, else hand it to the next queued message, else free it.
     */
    private static StopRelease releaseAfterStop(QueueState state, @Nullable String channelType, boolean noticeOwed,
                                                boolean markerOwed, long stoppedGeneration) {
        if (noticeOwed || markerOwed) {
            // Decision 6: owned by the notice and the owed marker, and by no turn, so a message that arrives
            // meanwhile queues behind them and a second Stop finds nothing to stop. The last done hands it on.
            long handedGeneration = state.generation;
            state.holds = (noticeOwed ? 1 : 0) + (markerOwed ? 1 : 0);
            if (markerOwed) state.markerOwedTo = stoppedGeneration;
            state.ownerCancel = null;
            state.ownerTurn = 0;
            state.ownerNotice = null;
            state.ownerSender = null;
            state.ownerRequestPending = false;
            state.ownerRequestWriting = false;
            state.ownerReplySaved = false;
            var dropped = stopDropsQueue(channelType) ? dropAll(state) : List.<QueuedMessage>of();
            return new StopRelease(List.of(), handedGeneration, dropped);
        }
        if (!stopDropsQueue(channelType) && !state.pending.isEmpty()) {
            // JCLAW-117: the next message takes the conversation under this lock, so no arrival overtakes it.
            var handed = handOver(state);
            return new StopRelease(handed, state.generation, List.of());
        }
        var dropped = dropAll(state);
        state.finishProcessing();
        return new StopRelease(List.of(), 0, dropped);
    }

    /**
     * Decision 6: off the stop's thread, so the Stop request returns at once, send the notice, then hand the
     * conversation, which the stop left owned at {@code generation}, to what is queued, or release it: the notice
     * reaches the person ahead of the next message's reply. A platform thread: a channel's send can wait out a rate
     * limit, and a virtual thread must not park on a timed wait (JDK-8373224).
     */
    private static void sendThenHandOn(Long conversationId, long generation, Consumer<String> notice) {
        // The stop's span does not follow a new thread by itself.
        Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name("stop-notice")
                .start(Context.current().wrap(() -> {
                    try {
                        notice.accept(AgentRunner.STOP_NOTICE);
                    } catch (RuntimeException e) {
                        EventLogger.warn(QUEUE, "Stop notice for conversation %d not sent: %s"
                                .formatted(conversationId, e.getMessage()));
                    } finally {
                        // Whatever the send threw, an Error included: else the conversation stays owned by no one.
                        releaseHold(conversationId, generation);
                    }
                }));
    }

    /**
     * Hold an idle conversation for a notice that no turn sends, the one a restart's asker gets once JClaw is back
     * (JF-351): as a stop's notice owns it (decision 6), a message that arrives meanwhile queues behind it, and a Stop
     * finds nothing to stop. The holder sends the notice, then calls {@link #handOn} with the generation returned.
     *
     * @return the generation the hold owns, or {@link #NOT_ACQUIRED} when a turn holds the conversation already
     */
    public static long holdForNotice(Long conversationId) {
        var state = queues.computeIfAbsent(conversationId, _ -> new QueueState());
        long held;
        synchronized (state) {
            if (state.processing) return NOT_ACQUIRED;
            // Unstamped: evictIdle never takes a processing state, and the drain that ends the hold stamps it.
            state.processing = true;
            state.holds = 1;
            state.ownerCancel = null;
            state.ownerTurn = 0;
            state.ownerNotice = null;
            state.ownerSender = null;
            state.ownerRequestPending = false;
            state.ownerRequestWriting = false;
            state.generation = GENERATIONS.incrementAndGet();
            held = state.generation;
        }
        announceBusy(conversationId, true);
        return held;
    }

    /** End a hold at {@code generation}: what queued behind it runs, or the conversation is released. */
    public static void handOn(Long conversationId, long generation) {
        releaseHold(conversationId, generation);
    }

    /**
     * One of what the stop that left {@code conversationId} owned by no turn at {@code generation} owed is done. The
     * last hands the conversation to what is queued, or releases it.
     */
    private static void releaseHold(Long conversationId, long generation) {
        var state = queues.get(conversationId);
        if (state == null) return;
        synchronized (state) {
            if (state.generation != generation || state.holds == 0) return;
            state.holds--;
            if (state.holds > 0) return;
        }
        var next = drain(conversationId, generation);
        if (!next.isEmpty()) QueueDrainOrchestrator.runOwned(conversationId, generation, next);
    }

    /**
     * Where a message's reply goes when its turn runs drained, so a stop of that turn sends its notice there itself
     * (JF-197b); null off Telegram, Slack and WhatsApp.
     */
    public static @Nullable Consumer<String> replyTarget(Agent agent, @Nullable String channelType,
                                                         @Nullable String peerId) {
        if (channelType == null || peerId == null || !EXTERNAL_CHANNELS.contains(channelType)) return null;
        return text -> AgentRunner.dispatchToChannel(agent, channelType, peerId, text);
    }

    /** {@link #replyTarget(Agent, String, String)} for {@code message}, whose {@link Waiter} takes its reply first. */
    public static @Nullable Consumer<String> replyTarget(QueuedMessage message) {
        var waiter = message.waiter();
        if (waiter != null) return waiter.onReply;
        return replyTarget(message.agent(), message.channelType(), message.peerId());
    }

    /**
     * Where the reply of {@code message}'s turn, running on {@code turnCancel} in {@code conversationId}, goes:
     * {@link #replyTarget(QueuedMessage)}, but on a voice conversation a yield-resume's, the agent's once a subagent it
     * yielded on ends, goes to the overlay open there, which speaks it on that flag (JF-704). Any other voice message no
     * utterance waits on, such as one sent through the API with the conversation's id, is answered only to its sender,
     * whether it ran at once or queued.
     */
    public static @Nullable Consumer<String> replyTarget(Long conversationId, QueuedMessage message,
                                                         AtomicBoolean turnCancel) {
        if (message.waiter() == null && message.skipUserAppend()
                && ChannelType.VOICE.value.equals(message.channelType())) {
            return text -> VoiceOverlays.speak(conversationId, text, turnCancel);
        }
        return replyTarget(message);
    }

    /**
     * The owner at {@code generation} is about to write its message's USER row; its caller must not hold a lock a stop's
     * marker write waits on. False, and it writes none, once a stop has taken the conversation from it: the row would
     * land after the next message's, with no marker. Else, until {@link #endRequestWrite}, a stop owes the row a marker
     * (JF-225).
     */
    public static boolean startRequestWrite(Long conversationId, long generation) {
        var state = queues.get(conversationId);
        if (state == null) return false;
        synchronized (state) {
            if (!state.processing || state.generation != generation) return false;
            if (state.ownerRequestPending) state.ownerRequestWriting = true;
            return true;
        }
    }

    /**
     * The transaction that wrote the USER row of the owner at {@code generation} ended. Once it {@code committed}, the
     * reply can be saved (JF-197b). When a stop took the conversation meanwhile, the marker it owes goes under the row,
     * and only then is the conversation handed on (JF-225).
     */
    public static void endRequestWrite(Long conversationId, long generation, boolean committed) {
        var state = queues.get(conversationId);
        if (state == null) return;
        long held;
        synchronized (state) {
            if (state.generation == generation) {
                state.ownerRequestWriting = false;
                if (committed) state.ownerRequestPending = false;
                return;
            }
            if (state.markerOwedTo != generation) return;
            state.markerOwedTo = 0;
            held = state.generation;
        }
        // A thread of its own: this runs inside the ending transaction's completion, where no write can be made.
        Thread.ofVirtual().inheritInheritableThreadLocals(false).name("stop-marker")
                .start(Context.current().wrap(() -> markThenHandOn(conversationId, held, committed)));
    }

    private static void markThenHandOn(Long conversationId, long generation, boolean committed) {
        try {
            // The stop came before the turn's request committed, so before it streamed any reply to keep.
            if (committed && ConversationService.appendStopMarkerIfUnanswered(conversationId,
                    ConversationTurnStream.Unsaved.NONE)) {
                // The stop's terminal frame went out before the request committed: an open chat page fetches both now.
                NotificationBus.publishDetached(NotificationBus.BUS_CONVERSATION_UPDATED,
                        Map.of("conversationId", conversationId));
            }
        } catch (RuntimeException e) {
            EventLogger.warn(QUEUE, "Stop marker not written for conversation %d: %s"
                    .formatted(conversationId, e.getMessage()));
        } finally {
            releaseHold(conversationId, generation);
        }
    }

    /** Under the state lock: whether the operator's Stop applies to the running turn ({@link #operatorStoppable}). */
    private static boolean operatorStoppable(QueueState state, @Nullable String channelType) {
        return operatorStoppable(channelType) && stoppableFlag(state) != null;
    }

    /** Under the state lock: the running turn's own cancel flag, which {@link #stop} flips; null when no turn runs. */
    private static @Nullable AtomicBoolean stoppableFlag(QueueState state) {
        return state.processing ? state.ownerCancel : null;
    }

    /**
     * Write the stop marker while the turn that acquired {@code generation} still owns the
     * conversation, ignoring its cancel flag: a stopped turn's own cancel path writes it, and an
     * operator {@link #stop} that already wrote one has made the generation stale. {@code shown} is what the turn's own
     * frames showed that no row holds, which the marker keeps.
     *
     * @return {@code true} when the conversation was still owned (whether or not a marker was due)
     */
    public static boolean writeStopMarkerIfOwner(Long conversationId, long generation,
                                                 ConversationTurnStream.Unsaved shown) {
        return commitIfOwner(conversationId, generation, null,
                () -> ConversationService.appendStopMarkerIfUnanswered(conversationId, shown));
    }

    /**
     * The cancel flag of the turn that owns {@code conversationId} at {@code generation}, for a run handed the
     * conversation with no flag in hand, a drained or restored message's (JF-197). Once that turn no longer owns it,
     * as after a {@link #stop}, the flag returned is already set, so the turn ends at its next checkpoint: the one the
     * stop set, and with it what the stop owes the turn's channel (JF-197b), when that stop was the last.
     */
    public static AtomicBoolean ownerCancel(Long conversationId, long generation) {
        var state = queues.get(conversationId);
        if (state == null) return new AtomicBoolean(true);
        synchronized (state) {
            var flag = state.generation == generation ? stoppableFlag(state) : null;
            var last = state.lastStopped;
            if (flag == null && last != null && last.generation() == generation) flag = last.flag();
            return flag != null ? flag : new AtomicBoolean(true);
        }
    }

    /**
     * Run {@code commit} only while the turn that acquired {@code generation} still owns the
     * conversation and its {@code turnCancel} flag (when it has one) is unset. The check and the
     * commit share {@link #stop}'s lock, so a racing write either lands before the stop returns
     * or not at all.
     *
     * @return {@code true} when {@code commit} ran; {@code false}, running nothing, otherwise
     */
    public static boolean commitIfOwner(Long conversationId, long generation, @Nullable AtomicBoolean turnCancel,
                                        Runnable commit) {
        return commitIfOwner(conversationId, generation, turnCancel, commit, false);
    }

    /**
     * {@link #commitIfOwner} for the commit that saves the owner's reply. Once it has run, a stop of a Telegram, Slack
     * or WhatsApp turn finds the conversation {@link OperatorStop#IDLE}: all the turn has left is to send that reply
     * (JF-263).
     */
    public static boolean commitReplyIfOwner(Long conversationId, long generation, @Nullable AtomicBoolean turnCancel,
                                             Runnable commit) {
        return commitIfOwner(conversationId, generation, turnCancel, commit, true);
    }

    private static boolean commitIfOwner(Long conversationId, long generation, @Nullable AtomicBoolean turnCancel,
                                         Runnable commit, boolean reply) {
        var state = queues.get(conversationId);
        if (state == null) return false;
        synchronized (state) {
            if (!state.processing || state.generation != generation) return false;
            if (turnCancel != null && turnCancel.get()) return false;
            commit.run();
            if (reply) state.ownerReplySaved = true;
            return true;
        }
    }

    /**
     * Signal the in-flight turn through the conversation's shared cancel flag, the one a Telegram, Slack or WhatsApp turn
     * streams on, and run its cancel actions; unlike {@link #stop}, the turn writes its own stop marker. A sync turn,
     * an app's included, polls only its own flag, so this never reaches one (JF-224).
     */
    public static void cancelTurn(Long conversationId) {
        var state = queues.get(conversationId);
        if (state == null) return;
        AtomicBoolean flag;
        synchronized (state) {
            // The turn may have released since the caller saw it busy; a set flag would cancel the next one.
            if (!state.processing) return;
            flag = state.cancelled;
            flag.set(true);
        }
        TurnCancellation.cancel(flag);
    }

    /**
     * Run {@code commit} unless {@code turnCancel} is already set, under {@link #stop}'s lock, so a
     * stop either lands first and nothing runs, or after {@code commit} has finished.
     *
     * @return {@code true} when {@code commit} ran
     */
    public static boolean commitUnlessCancelled(Long conversationId, @Nullable AtomicBoolean turnCancel,
                                                Runnable commit) {
        var state = queues.get(conversationId);
        if (state == null || turnCancel == null) {
            commit.run();
            return true;
        }
        synchronized (state) {
            if (turnCancel.get()) return false;
            commit.run();
            return true;
        }
    }

    /**
     * Returns an {@link AtomicBoolean} that becomes {@code true} when {@link #cancelTurn}
     * or {@link #stop} signals that the in-flight processor should cancel. Callers (e.g.
     * {@link agents.AgentRunner}) should poll this in their processing loops.
     *
     * @param conversationId the conversation whose cancel flag is needed
     * @return the conversation's cancellation flag, or a never-canceled
     *         flag when the conversation has no state yet
     */
    public static AtomicBoolean cancellationFlag(Long conversationId) {
        var state = queues.get(conversationId);
        return state != null ? state.cancelled : new AtomicBoolean(false);
    }

    /**
     * Called after processing completes. Returns the next message(s) to process,
     * or empty list if the queue is empty.
     *
     * <p><b>Ownership semantics (JCLAW-117)</b>
     * When this method returns non-empty, the {@code processing} flag STAYS
     * {@code true} — the caller inherits ownership of the conversation queue
     * and is responsible for releasing it (via {@link #releaseOwnership},
     * or by re-entering {@code drain} after their run completes; the re-entry
     * will see an empty pending deque and clear the flag itself).
     *
     * <p>Keeping ownership atomic across the pop closes a prior race where a
     * new inbound message could {@code tryAcquire} in the gap between drain
     * popping B and the caller actually starting to run B — letting C
     * overtake an older queued message.
     *
     * <p>Does NOT remove the QueueState from the map — avoids a race between
     * {@code remove()} and a concurrent {@code computeIfAbsent()} that would
     * permanently orphan the conversation. Idle entries are harmless (empty
     * deque + processing=false) and will be reused on the next message.
     *
     * <p>On Telegram, Slack and WhatsApp returns the front sender's unbroken run of waiting messages; elsewhere just
     * the next message.
     *
     * @param conversationId the conversation being drained
     * @param generation     the generation the caller acquired with; a stale one
     *                       (the conversation was {@link #stop}ped since) changes nothing
     * @return the next message(s) to process, or an empty list when the
     *         queue is empty (in which case ownership is released)
     */
    public static List<QueuedMessage> drain(Long conversationId, long generation) {
        var state = queues.get(conversationId);
        if (state == null) return List.of();

        boolean released;
        synchronized (state) {
            if (state.generation != generation) return List.of();
            // A fresh flag, not a reset: a stopped channel turn still holds the old one and must stay canceled.
            if (state.cancelled.get()) state.cancelled = new AtomicBoolean(false);
            state.lastActivityMs = System.currentTimeMillis();

            if (!state.pending.isEmpty()) return handOver(state);
            // Nothing to do — release ownership. The next inbound message will re-acquire via tryAcquire.
            released = state.finishProcessing();
        }
        if (released) announceBusy(conversationId, false);
        return List.of();
    }

    /**
     * Under the state lock, with a message pending: the message(s) the drain returns, all of them in
     * the front sender's run on a Telegram, Slack or WhatsApp conversation ({@link #batchesBySender}). Ownership transfers to the caller — processing stays true — with the cancel
     * flag {@link #ownerCancel} hands the drained run: the {@link Waiter}'s, when the front message has one, so its
     * sender's stop reaches the run (JF-702), and a fresh one otherwise. The run's reply goes where
     * {@link #replyTarget(QueuedMessage)} sends it, which is also where a stop sends its notice.
     */
    private static List<QueuedMessage> handOver(QueueState state) {
        state.ownerTurn = TURNS.incrementAndGet();
        List<QueuedMessage> handed;
        var first = state.pending.removeFirst();
        var waiter = first.waiter();
        state.ownerCancel = waiter != null ? waiter.cancel() : new AtomicBoolean(false);
        if (batchesBySender(first)) {
            handed = new ArrayList<>(List.of(first));
            while (!state.pending.isEmpty() && sameSendersRun(first, state.pending.peekFirst())) {
                handed.add(state.pending.removeFirst());
            }
        } else {
            handed = List.of(first);
        }
        state.ownerNotice = replyTarget(handed.getFirst());
        var sender = handed.getFirst().senderId();
        state.ownerSender = handed.stream().allMatch(m -> Objects.equals(sender, m.senderId())) ? sender : null;
        state.ownerRequestPending = handed.stream().anyMatch(m -> !m.skipUserAppend());
        state.ownerRequestWriting = false;
        state.ownerReplySaved = false;
        return handed;
    }

    /** Whether the messages waiting behind {@code message} run together: a sender's on Telegram, Slack and WhatsApp. */
    private static boolean batchesBySender(QueuedMessage message) {
        return !message.skipUserAppend() && EXTERNAL_CHANNELS.contains(message.channelType());
    }

    /**
     * Whether {@code next} joins the batch {@code first} starts: the same sender, trust and reply target, so a batch
     * keeps the owner's trust only when every message is the owner's and its reply goes where each was sent from.
     */
    private static boolean sameSendersRun(QueuedMessage first, QueuedMessage next) {
        return batchesBySender(next)
                && first.ownerInitiated() == next.ownerInitiated()
                && Objects.equals(first.senderId(), next.senderId())
                && Objects.equals(first.channelType(), next.channelType())
                && Objects.equals(first.peerId(), next.peerId());
    }

    /**
     * Release queue ownership explicitly. Callers that received a non-empty
     * result from {@link #drain} must either call this on completion or
     * re-invoke {@code drain} (which releases ownership automatically when
     * the pending deque is empty).
     *
     * <p>This is the fail-safe exit path for drained-message processors —
     * their {@code finally} block calls this to guarantee {@code processing}
     * flips back to false even when the run throws an exception that
     * short-circuits the normal re-drain.
     */
    public static void releaseOwnership(Long conversationId, long generation) {
        var state = queues.get(conversationId);
        if (state == null) return;
        boolean released;
        synchronized (state) {
            if (state.generation != generation) return;
            state.lastActivityMs = System.currentTimeMillis();
            released = state.finishProcessing();
        }
        if (released) announceBusy(conversationId, false);
    }

    /** Unfenced {@link #drain(Long, long)} against the current generation; tests only. */
    public static List<QueuedMessage> drain(Long conversationId) {
        return drain(conversationId, currentGeneration(conversationId));
    }

    /** Unfenced {@link #releaseOwnership(Long, long)} against the current generation; tests only. */
    public static void releaseOwnership(Long conversationId) {
        releaseOwnership(conversationId, currentGeneration(conversationId));
    }

    /** Drops the conversation's in-memory state as a restart does, its owner and pending messages included; tests only. */
    public static void forgetForTest(Long conversationId) {
        queues.remove(conversationId);
    }

    /**
     * Publish {@link NotificationBus#BUS_CONVERSATION_BUSY} for a change the caller made under the state lock (the
     * conversation taken or given up, or a message queued), only once it has let the lock go, since the bus's own
     * listeners run on this thread. Detached: every turn takes and gives up its conversation, and its thread must not
     * wait on an SSE client. The publish never throws, so a caller always reaches the release of what it acquired.
     */
    private static void announceBusy(Long conversationId, boolean busy) {
        NotificationBus.publishDetached(NotificationBus.BUS_CONVERSATION_BUSY,
                Map.of("conversationId", conversationId, "busy", busy));
    }

    public static List<Long> pendingIdsOf(List<QueuedMessage> messages) {
        return messages.stream().map(QueuedMessage::pendingId).filter(Objects::nonNull).toList();
    }

    /**
     * Delete the rows of messages that will never run, so a restart cannot resurrect them. A failure is
     * logged, not thrown: the message is already gone from the queue.
     */
    public static void discardPending(Collection<Long> pendingIds) {
        if (pendingIds.isEmpty()) return;
        try {
            Tx.run(() -> PendingInbound.deleteByIds(pendingIds));
        } catch (RuntimeException e) {
            EventLogger.warn(QUEUE, "Stored message(s) %s not deleted; a restart re-queues them: %s"
                    .formatted(pendingIds, e.getMessage()));
        }
    }

    /** The queued message a stored row holds, carrying the row's id so the drain consumes it. */
    public static QueuedMessage restore(PendingInbound row) {
        List<AttachmentService.Input> attachments = row.attachments == null
                ? List.of() : GsonHolder.GSON.fromJson(row.attachments, ATTACHMENT_LIST);
        return new QueuedMessage(row.text, row.channelType, row.peerId, row.agent, false, attachments, row.id, false,
                row.senderId);
    }

    private static boolean isStored(QueuedMessage message) {
        return message.pendingId() == null && !message.skipUserAppend() && message.agent().id != null
                && STORED_CHANNELS.contains(message.channelType());
    }

    private static Long insertPending(Long conversationId, QueuedMessage message) {
        Supplier<Long> insert = () -> Tx.run(() -> {
            var row = new PendingInbound();
            row.conversation = JPA.em().getReference(Conversation.class, conversationId);
            row.agent = JPA.em().getReference(Agent.class, message.agent().id);
            row.channelType = message.channelType();
            row.peerId = message.peerId();
            row.senderId = message.senderId();
            row.text = message.text();
            row.attachments = message.attachments().isEmpty() ? null : GsonHolder.GSON.toJson(message.attachments());
            row.save();
            return row.id;
        });
        if (!JPA.isInsideTransaction()) return insert.get();
        // A caller's transaction commits after the lock is released, when a drain may already have run the message.
        try {
            return CompletableFuture.supplyAsync(insert, r -> Thread.ofVirtual().start(r)).join();
        } catch (CompletionException e) {
            throw e.getCause() instanceof RuntimeException cause ? cause : e;
        }
    }

    /**
     * Format collected messages into a single prompt.
     *
     * @param messages the queued messages to combine
     * @return the single message verbatim when only one was queued; a
     *         labeled multi-message block when multiple are present
     */
    public static String formatCollectedMessages(List<QueuedMessage> messages) {
        if (messages.size() == 1) return messages.getFirst().text();

        var sb = new StringBuilder("[Queued messages while agent was busy]\n");
        for (int i = 0; i < messages.size(); i++) {
            sb.append("\n---\nMessage %d:\n%s\n".formatted(i + 1, messages.get(i).text()));
        }
        return sb.toString();
    }

    /**
     * A message waiting in a conversation's queue, as the chat page shows it.
     *
     * @param attachmentNames each attachment's original file name, or its kind when it came without one
     * @param position        its place in line, 1 for the next to run
     */
    public record PendingView(String text, List<String> attachmentNames, int position) {}

    /**
     * A conversation's queue as the chat page reads it, taken under one lock so its parts agree.
     *
     * @param queueSize      every waiting message, a yield resume's announce included
     * @param stoppable      whether the operator's Stop can stop the running turn ({@link #operatorStoppable})
     * @param stopDropsQueue whether that Stop drops every waiting message rather than running the next
     *                       ({@link #stopDropsQueue})
     * @param pending        the waiting messages in the order they run; one that is already a saved row (a yield
     *                       resume's announce) is left out, since the conversation shows it, but keeps its place in
     *                       line
     * @param clears         how many {@code /queue clear}s, or voice barge-ins over a waiting utterance, have dropped a
     *                       message from this queue, so a reader can tell a shorter list that a clear left from one a
     *                       hand-over left
     */
    public record Snapshot(boolean busy, int queueSize, boolean stoppable, boolean stopDropsQueue,
                           List<PendingView> pending, int clears) {}

    public static Snapshot snapshot(Long conversationId, @Nullable String channelType) {
        var state = queues.get(conversationId);
        if (state == null) return new Snapshot(false, 0, false, stopDropsQueue(channelType), List.of(), 0);
        var views = new ArrayList<PendingView>();
        synchronized (state) {
            int position = 0;
            for (var message : state.pending) {
                position++;
                if (message.skipUserAppend()) continue;
                views.add(new PendingView(message.text(), message.attachmentNames(), position));
            }
            return new Snapshot(state.processing, state.pending.size(), operatorStoppable(state, channelType),
                    stopDropsQueue(channelType), views, state.clears);
        }
    }

    /**
     * The messages waiting in the queue of {@code conversationId}, in the order they run, as {@code /queue} lists them
     * (JF-227): those {@code peerId} sent on {@code channelType}, or with a null {@code channelType} every sender's, as
     * Chat's {@code /queue} lists them. A subagent result waiting to wake the agent is no sender's message, so it is
     * left out.
     */
    public static List<QueuedMessage> waiting(Long conversationId, @Nullable String channelType,
                                              @Nullable String peerId) {
        return waiting(conversationId, channelType, peerId, null);
    }

    /**
     * {@link #waiting(Long, String, String)} narrowed, given {@code ownMessageOnly}, to the messages that member sent
     * (JF-237): in a group chat {@code peerId} names the chat, so the sender is what makes a message theirs. A message
     * with no sender recorded is no member's.
     */
    public static List<QueuedMessage> waiting(Long conversationId, @Nullable String channelType,
                                              @Nullable String peerId, @Nullable OwnMessageOnly ownMessageOnly) {
        var state = queues.get(conversationId);
        if (state == null) return List.of();
        synchronized (state) {
            return state.pending.stream().filter(m -> isWaitingFrom(m, channelType, peerId, ownMessageOnly)).toList();
        }
    }

    /**
     * {@code /queue clear} (JF-227): drop the {@link #waiting} messages, and the rows that would run them again after a
     * restart. The running turn carries on, and a subagent result waiting behind it keeps its place, as does every
     * other sender's message.
     *
     * @return how many messages were dropped
     */
    public static int clearWaiting(Long conversationId, @Nullable String channelType, @Nullable String peerId) {
        return clearWaiting(conversationId, channelType, peerId, null);
    }

    /** {@link #clearWaiting(Long, String, String)} of one member's messages only, as {@link #waiting(Long, String, String, OwnMessageOnly)}. */
    public static int clearWaiting(Long conversationId, @Nullable String channelType, @Nullable String peerId,
                                   @Nullable OwnMessageOnly ownMessageOnly) {
        return dropMatching(conversationId, m -> isWaitingFrom(m, channelType, peerId, ownMessageOnly)).size();
    }

    /**
     * Drop the message waiting in {@code conversationId}'s queue for the {@link Waiter} on {@code flag}, as the voice
     * overlay's barge-in does to an utterance still waiting (JF-702): the newest replaces it, as it replaces the one
     * the overlay's own running turn answers (JF-222).
     *
     * @return whether such a message was waiting; once it has left the queue to run, {@link #ownerTurnOf} finds it
     */
    public static boolean dropWaiting(Long conversationId, AtomicBoolean flag) {
        return !dropMatching(conversationId, m -> waitsOn(m, flag)).isEmpty();
    }

    /**
     * Drop the waiting messages {@code drop} picks, and the rows that would run them again after a restart. It counts
     * as a clear, so the chat drops their Queued rows at once.
     *
     * @return the messages dropped
     */
    private static List<QueuedMessage> dropMatching(Long conversationId, Predicate<QueuedMessage> drop) {
        var state = queues.get(conversationId);
        if (state == null) return List.of();
        List<QueuedMessage> dropped;
        synchronized (state) {
            dropped = state.pending.stream().filter(drop).toList();
            if (dropped.isEmpty()) return dropped;
            state.pending.removeIf(drop);
            state.clears++;
            discardPending(pendingIdsOf(dropped));
        }
        dropWaiters(conversationId, dropped);
        // Something was queued, so a turn still holds the conversation; every tab open on it reads the queue again.
        announceBusy(conversationId, true);
        return dropped;
    }

    /** Whether the message whose {@link Waiter} runs on {@code flag} still waits in {@code conversationId}'s queue. */
    public static boolean isWaiting(Long conversationId, AtomicBoolean flag) {
        var state = queues.get(conversationId);
        if (state == null) return false;
        synchronized (state) {
            return state.pending.stream().anyMatch(m -> waitsOn(m, flag));
        }
    }

    private static boolean waitsOn(QueuedMessage message, AtomicBoolean flag) {
        var waiter = message.waiter();
        return waiter != null && waiter.cancel() == flag;
    }

    /** Under the state lock, before a drain can run {@code message} and send its {@link Waiter} the reply. */
    private static void markQueued(QueuedMessage message) {
        var waiter = message.waiter();
        if (waiter == null) return;
        waiter.queued.set(true);
        waiter.onQueued.run();
    }

    /** Under the state lock: every waiting message leaves the queue unrun, with the rows that would run it again. */
    private static List<QueuedMessage> dropAll(QueueState state) {
        var dropped = List.copyOf(state.pending);
        discardPending(pendingIdsOf(dropped));
        state.pending.clear();
        return dropped;
    }

    /**
     * Outside the state lock: each {@link Waiter} on a dropped message learns that it will never run, and the notice a
     * dropped wake was to read is {@link BackgroundCompletion#release released}.
     */
    private static void dropWaiters(Long conversationId, List<QueuedMessage> dropped) {
        for (var message : dropped) {
            var waiter = message.waiter();
            if (waiter != null) waiter.dropped();
            var notice = message.notice();
            if (notice != null) BackgroundCompletion.release(conversationId, notice);
        }
    }

    /** Take the wake queued to read {@code notice} out of the queue unrun: its agent read the notice another way. */
    public static void withdrawWake(Long conversationId, Long notice) {
        var state = queues.get(conversationId);
        if (state == null) return;
        boolean removed;
        synchronized (state) {
            removed = state.pending.removeIf(m -> notice.equals(m.notice()));
        }
        if (removed) announceBusy(conversationId, true);
    }

    // A Chat send into a channel conversation waits as "web" from the operator, never as the channel's sender.
    private static boolean isWaitingFrom(QueuedMessage message, @Nullable String channelType, @Nullable String peerId,
                                         @Nullable OwnMessageOnly ownMessageOnly) {
        return !message.skipUserAppend() && (channelType == null
                || (channelType.equals(message.channelType()) && Objects.equals(peerId, message.peerId())
                && (ownMessageOnly == null || ownMessageOnly.sentBy(message.senderId()))));
    }

    /** Number of pending messages waiting in a conversation's queue (0 when it has no state). */
    public static int getQueueSize(Long conversationId) {
        var state = queues.get(conversationId);
        if (state == null) return 0;
        synchronized (state) {
            return state.pending.size();
        }
    }

    /** True when the conversation has an owner currently running a turn against it. */
    public static boolean isBusy(Long conversationId) {
        var state = queues.get(conversationId);
        return state != null && state.isProcessing();
    }

    /**
     * Periodic sweep that removes idle {@link QueueState} entries whose
     * {@code lastActivityMs} is older than {@code olderThanMs} ago AND which
     * are quiescent (no pending messages, not processing, no cancellation
     * pending). Called by {@code jobs.ConversationQueueEvictionJob} (JCLAW-286).
     *
     * <p>The per-state check runs under the state's monitor so a concurrent
     * {@link #tryAcquire} that just did {@code computeIfAbsent} cannot lose
     * its state to a racing eviction — the {@code synchronized (state)} block
     * in {@code tryAcquire} stamps {@code lastActivityMs} and flips
     * {@code processing}, both of which this sweep observes before removing.
     *
     * <p>{@link ConcurrentHashMap}'s entry iterator is safe for concurrent
     * removal via {@link java.util.Iterator#remove()}.
     *
     * @param olderThanMs idle threshold in ms — entries whose
     *                    {@code lastActivityMs} is older than
     *                    {@code now - olderThanMs} are eligible for
     *                    eviction
     * @return number of entries evicted (visible to tests)
     */
    public static int evictIdle(long olderThanMs) {
        var threshold = System.currentTimeMillis() - olderThanMs;
        var evicted = 0;
        var it = queues.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            var state = entry.getValue();
            synchronized (state) {
                if (state.lastActivityMs <= threshold
                        && state.pending.isEmpty()
                        && !state.processing
                        && !state.cancelled.get()) {
                    it.remove();
                    evicted++;
                }
            }
        }
        return evicted;
    }
}
