package services;

import agents.AgentRunner;
import agents.BackgroundCompletion;
import agents.DangerousActionGate;
import agents.QueueDrainOrchestrator;
import agents.SideConversations;
import agents.TurnCancellation;
import channels.ChannelStreamingSink;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import io.opentelemetry.context.Context;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.Message;
import models.PendingInbound;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.voice.VoiceOverlays;
import utils.AppClock;
import utils.GsonHolder;

import java.io.IOException;
import java.lang.reflect.Type;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.IntStream;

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
    private static final ScopedValue<Runnable> BEFORE_LOCK_FOR_TEST = ScopedValue.newInstance();
    private static final ScopedValue<Runnable> BEFORE_READ_LOCK_FOR_TEST = ScopedValue.newInstance();
    private static final ScopedValue<Consumer<Long>> BEFORE_SWEEP_LOCK_FOR_TEST = ScopedValue.newInstance();
    /**
     * How many requests may wait. In a web conversation a Chat send past it is refused, so the operator chooses in the
     * Queue panel what goes (JF-228 D6). In any other conversation, whose Queue panel only lists the senders' messages
     * (JF-690) or is not offered, an arrival past it drops the oldest it {@link Waiting#droppable may} (JF-245), a Chat
     * send into it included.
     */
    public static final int MAX_QUEUE_SIZE = 20;
    /** How many answered requests a conversation's Queue panel keeps (JF-689 D4). */
    public static final int MAX_ANSWERED = 20;
    /** How long answered requests stay once nothing runs or waits (D4). */
    public static final Duration ANSWERED_KEPT = Duration.ofMinutes(10);
    // Process-wide so a state evicted and recreated under a still-running stopped turn never reissues its generation.
    private static final AtomicLong GENERATIONS = new AtomicLong();
    // Not the generation: a drain hands the next message over under the same one, so two turns would share it. Seeded
    // from the boot time, as ConversationTurnStream's event ids are, so an id a page kept from before a restart names no
    // turn after it; about 1.8e15 now, under 2^53, so JavaScript reads it exactly.
    private static final AtomicLong TURNS = new AtomicLong(AppClock.now().toEpochMilli() * 1_000L);
    // A waiting request's id, which the chat page's Queue panel names (JF-228); seeded as TURNS, so an id a page kept
    // from before a restart names no request after it.
    private static final AtomicLong ITEMS = new AtomicLong(AppClock.now().toEpochMilli() * 1_000L);

    /**
     * @param skipUserAppend JCLAW-273: this message's content is already a persisted
     *                       USER row (a yield-resume announce), so the drain must run
     *                       it without re-appending {@code text}. Carried on the record
     *                       because the enqueue/drain boundary drops call arguments.
     * @param attachments    JCLAW-1514: the staged files the message arrived with, finalized
     *                       onto the drained turn's USER row
     * @param pendingId      JCLAW-1521: the {@link PendingInbound} row that keeps the message across
     *                       a restart, consumed with its USER row; null when it has none
     * @param ownerInitiated JF-148: {@link DangerousActionGate#ownerInitiatedIn(Conversation)} for the chat it was
     *                       sent in, where it was enqueued, which its drained turn runs under; false for one that
     *                       names no chat. A row a restart restores has none recorded, so it drains as a guest's.
     * @param senderId       JF-237: the channel's id of the member who sent it, {@link DangerousActionGate#senderId}
     *                       where it was enqueued; null where none was bound, and for a row stored before the column
     *                       existed. In a group chat it is what makes the message one member's.
     * @param senderName     JF-889: that member's display name as the channel sent it,
     *                       {@link DangerousActionGate#senderName} where it was enqueued, which the Queue panel heads
     *                       its group with; null where the channel sent none
     * @param waiter         JF-702: the sender waiting on the message's reply, which its turn runs for; null when its
     *                       reply goes to its channel, or nowhere
     * @param notice         JF-206: the {@link BackgroundCompletion} notice a wake's turn reads; null for any other
     *                       message
     * @param kind           JF-692: the kind its USER row is saved with, which its stored row keeps for a restart;
     *                       null for a plain request
     * @param senderThread   JF-1403: the thread it was sent in, {@link DangerousActionGate#senderThread} where it was
     *                       enqueued, in a conversation that holds several (Slack); null elsewhere, and for a stored
     *                       row a restart restores, which never interrupts a Slack reply
     * @param liveReply      JF-1404: its channel's sink factory, through which the turn that answers it streams, as its
     *                       inbound turn would have; null answers it in one piece at the turn's end, as for a stored row
     *                       a restart restores. Kept in memory only.
     */
    public record QueuedMessage(String text, String channelType, String peerId, Agent agent,
                                boolean skipUserAppend, List<AttachmentService.Input> attachments,
                                @Nullable Long pendingId, boolean ownerInitiated, @Nullable String senderId,
                                @Nullable String senderName, @Nullable Waiter waiter, @Nullable Long notice,
                                Message.@Nullable Kind kind, @Nullable String senderThread,
                                @Nullable Function<Long, ChannelStreamingSink> liveReply) {
        public QueuedMessage {
            attachments = List.copyOf(attachments);
        }

        @SuppressWarnings("java:S107") // the record's components, less the live reply
        public QueuedMessage(String text, String channelType, String peerId, Agent agent, boolean skipUserAppend,
                             List<AttachmentService.Input> attachments, @Nullable Long pendingId,
                             boolean ownerInitiated, @Nullable String senderId, @Nullable String senderName,
                             @Nullable Waiter waiter, @Nullable Long notice, Message.@Nullable Kind kind,
                             @Nullable String senderThread) {
            this(text, channelType, peerId, agent, skipUserAppend, attachments, pendingId, ownerInitiated, senderId,
                    senderName, waiter, notice, kind, senderThread, null);
        }

        @SuppressWarnings("java:S107") // the record's components, less the thread
        public QueuedMessage(String text, String channelType, String peerId, Agent agent, boolean skipUserAppend,
                             List<AttachmentService.Input> attachments, @Nullable Long pendingId,
                             boolean ownerInitiated, @Nullable String senderId, @Nullable String senderName,
                             @Nullable Waiter waiter, @Nullable Long notice, Message.@Nullable Kind kind) {
            this(text, channelType, peerId, agent, skipUserAppend, attachments, pendingId, ownerInitiated, senderId,
                    senderName, waiter, notice, kind, null);
        }

        public QueuedMessage(String text, String channelType, String peerId, Agent agent, boolean skipUserAppend,
                             List<AttachmentService.Input> attachments, @Nullable Long pendingId,
                             boolean ownerInitiated, @Nullable String senderId, @Nullable Waiter waiter,
                             @Nullable Long notice, Message.@Nullable Kind kind) {
            this(text, channelType, peerId, agent, skipUserAppend, attachments, pendingId, ownerInitiated, senderId,
                    null, waiter, notice, kind);
        }

        public QueuedMessage(String text, String channelType, String peerId, Agent agent, boolean skipUserAppend,
                             List<AttachmentService.Input> attachments, @Nullable Long pendingId,
                             boolean ownerInitiated, @Nullable String senderId) {
            this(text, channelType, peerId, agent, skipUserAppend, attachments, pendingId, ownerInitiated, senderId,
                    null, null, null);
        }

        /** The wake that starts the turn reading {@code notice}, which is already a saved row of {@code chat}. */
        public static QueuedMessage wake(Conversation chat, Agent agent, Long notice) {
            return new QueuedMessage("", chat.channelType, chat.peerId, agent, true, List.of(), null,
                    DangerousActionGate.ownerInitiatedIn(chat), DangerousActionGate.senderId(),
                    DangerousActionGate.senderName(), null, notice, null, DangerousActionGate.senderThread());
        }

        public QueuedMessage(String text, String channelType, String peerId, Agent agent,
                             boolean skipUserAppend, List<AttachmentService.Input> attachments) {
            this(text, channelType, peerId, agent, skipUserAppend, attachments, null);
        }

        public QueuedMessage(String text, String channelType, String peerId, Agent agent,
                             boolean skipUserAppend, List<AttachmentService.Input> attachments,
                             @Nullable Waiter waiter) {
            this(text, channelType, peerId, agent, skipUserAppend, attachments, waiter, null);
        }

        /** A message sent in {@code chat}, which records whether the owner's tag counts there; null names no chat. */
        public QueuedMessage(String text, String channelType, String peerId, Agent agent,
                             boolean skipUserAppend, List<AttachmentService.Input> attachments,
                             @Nullable Waiter waiter, @Nullable Conversation chat) {
            this(text, channelType, peerId, agent, skipUserAppend, attachments, waiter, chat, null);
        }

        /** {@link #QueuedMessage(String, String, String, Agent, boolean, List, Waiter, Conversation)} with its live reply. */
        public QueuedMessage(String text, String channelType, String peerId, Agent agent,
                             boolean skipUserAppend, List<AttachmentService.Input> attachments,
                             @Nullable Waiter waiter, @Nullable Conversation chat,
                             @Nullable Function<Long, ChannelStreamingSink> liveReply) {
            this(text, channelType, peerId, agent, skipUserAppend, attachments, null,
                    chat != null && DangerousActionGate.ownerInitiatedIn(chat), DangerousActionGate.senderId(),
                    DangerousActionGate.senderName(), waiter, null, null, DangerousActionGate.senderThread(), liveReply);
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
                    senderId, senderName, waiter, notice, kind, senderThread, liveReply);
        }

        public List<String> attachmentNames() {
            return attachments.stream().map(a -> a.originalFilename() != null ? a.originalFilename() : a.kind()).toList();
        }

        /** Whether the operator sent it from Chat: on a Telegram, Slack or WhatsApp line, theirs rather than a sender's. */
        public boolean fromChat() {
            return ChannelType.WEB.value.equals(channelType);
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

    /** A request waiting in line, as the chat page's Queue panel names, pauses and moves it (JF-228). */
    static final class Waiting {
        final long id = ITEMS.incrementAndGet();
        final QueuedMessage message;
        final Instant queuedAt;
        /** Skipped by every hand-over until resumed; it keeps its place in line meanwhile. Guarded by the state's lock. */
        boolean paused;
        /** How the operator steered it into the turn {@link #steerTurn} names (JF-205); null when not. Guarded likewise. */
        @Nullable SteerForm steer;
        /** The {@link QueueState#ownerTurn} it was steered into: once another turn runs, the steer no longer applies. */
        long steerTurn;

        Waiting(QueuedMessage message, Instant queuedAt, boolean paused) {
            this.message = message;
            this.queuedAt = queuedAt;
            this.paused = paused;
        }

        Waiting(QueuedMessage message) {
            this(message, AppClock.now(), false);
        }

        /** Whether the Queue panel lists it: a yield resume's announce is already a saved row, and no one's request. */
        boolean listed() {
            return !message.skipUserAppend();
        }

        /**
         * Whether a full channel line may drop it: a message, or a wake, whose notice is then released and sent on
         * (JF-206). Not a yield resume's announce, which nothing else would bring to the agent.
         */
        boolean droppable() {
            return listed() || message.notice() != null;
        }
    }

    static class QueueState {
        /** In run order, paused requests in their places; guarded by this state's lock. */
        final List<Waiting> pending = new ArrayList<>();
        boolean processing; // all reads/writes guarded by synchronized(this)
        /**
         * The flag a Telegram, Slack or WhatsApp turn streams on ({@link #cancellationFlag}): a {@link #stop} of that
         * turn sets and replaces it, and a drain renews it when set.
         */
        volatile AtomicBoolean cancelled = new AtomicBoolean(false);
        /** Renewed on every acquire and every {@link #stop}; a release carrying another value is a no-op. */
        long generation;
        /** The current owner's own cancel flag, which {@link #stop} flips; set on every acquire and hand-over. */
        @Nullable AtomicBoolean ownerCancel;
        /** The current owner's {@link #ownerTurn id}, renewed with {@link #ownerCancel}; 0 while no turn owns it. */
        long ownerTurn;
        /** The owner the last {@link #stop} ended, for a run of it that has yet to read its flag ({@link #ownerCancel}). */
        @Nullable StoppedOwner lastStopped;
        /**
         * Where the owner's reply goes, so a stop sends its notice there itself (JF-197b), answering whether it went
         * out; null when it cannot.
         */
        @Nullable Predicate<String> ownerNotice;
        /**
         * The member whose message the running turn answers (JF-237); null when none is recorded, or when a batch
         * on a channel holds more than one member's.
         */
        @Nullable String ownerSender;
        /**
         * The thread that member wrote in, where the conversation holds several (JF-1403); null elsewhere, and when the
         * batch's messages came from more than one thread or from a restart, which no Slack message's matches.
         */
        @Nullable String ownerThread;
        /** Whether the owner's message has yet to be saved as its USER row, so its reply cannot have been saved. */
        boolean ownerRequestPending;
        /**
         * The message the owner answers, which the Queue panel shows running (JF-228); null while no turn owns it, and
         * once its turn, still owning it, gave up an unsaved request no stop listed ({@link #dropUnsavedRequest}).
         */
        @Nullable QueuedMessage ownerMessage;
        /**
         * The kind of the unsaved request an owner gave up ({@link #dropUnsavedRequest}); null when none, or a plain
         * request. Whatever ends that owner, its drain, release or stop, rechecks the side whose included answer it was
         * once the line is handed on (JF-955), so a recheck waiting on an Include never holds up the next request.
         */
        Message.@Nullable Kind droppedKind;
        /** When the owner took the conversation; null while no turn owns it. */
        @Nullable Instant ownerStartedAt;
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
        /** What that marker says when a restart's stop owes it ({@link #stopForRestart}); null for a person's stop. */
        @Nullable String markerOwedWarning;
        /** What the last {@link #stop} still owes before the conversation it left owned by no turn is handed on. */
        int holds;
        /** Whether a restart waits for the running turn: its end holds the conversation ({@link #holdAtTurnEnd}). */
        boolean holdAtTurnEnd;
        /** The generation of the hold the marked turn's end left; 0 when none. */
        long turnEndHold;
        /**
         * How many {@link #clearWaiting}, {@link #dropWaiting}, {@link #cancel(Long, long)}, {@link #cancelFromChat}
         * and {@link #takeSteered} calls took a message out of the line. A read after one lists fewer messages while
         * busy, as one after a hand-over does, and the chat page tells the two apart by this count: it stops holding
         * the requests gone as about to be sent.
         */
        int clears;
        /**
         * The requests {@link #takeSteered} joined to the turn {@link #ownerTurn} names, which the Queue panel then lists
         * as that turn's own request is: answered with its reply, or interrupted by its stop. Guarded by the state's lock.
         */
        final List<TakenSteer> steeredIn = new ArrayList<>();
        /** Counts the lines {@link #takeLine} took to store, so {@link #storeLine} writes only the newest. */
        final AtomicLong linesTaken = new AtomicLong();
        /** Orders the line's stores, which run outside this state's lock (JF-228 D5). */
        final Object lineStores = new Object();
        /** The requests answered here, oldest first, at most {@link #MAX_ANSWERED}; memory only, so a restart loses them (D5). */
        final List<Answered> answered = new ArrayList<>();
        /** When nothing last ran or waited, from which the answered requests stay {@link #ANSWERED_KEPT}; null until then. */
        @Nullable Instant emptySince;
        /** The {@link InterruptedRequests} row owed the stop marker {@link #markerOwedTo} names; null when none. */
        @Nullable Long markerOwedEntry;
        /**
         * The request whose row the turn {@link #markerOwedTo} names is still writing; null when none. Until that write
         * ends it is a copy of an included answer the conversation holds (JF-955), in neither the line nor the rows.
         */
        @Nullable QueuedMessage markerOwedRequest;
        /**
         * The generations whose owner's request a {@link #stop} listed as interrupted ({@link #stopListedRequest}), each
         * until the turn that stop ended releases it. Guarded by the state's lock.
         */
        final Set<Long> listedStops = new HashSet<>();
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
            ownerThread = null;
            ownerRequestPending = false;
            ownerRequestWriting = false;
            ownerReplySaved = false;
            ownerMessage = null;
            ownerStartedAt = null;
            steeredIn.clear();
            noteIfEmpty(this);
            return wasProcessing;
        }

        /** Whether a hand-over has something to run: a paused request never runs by itself (JF-228). */
        boolean hasRunnable() {
            return pending.stream().anyMatch(waiting -> !waiting.paused);
        }

        /**
         * Puts a message that interrupts its own sender's turn ahead of everyone else's, but behind theirs that already
         * lead the line, as {@link #turnEnd} hands them over: a turn sending its saved reply is not stopped, so several
         * can arrive on it.
         */
        void addAheadOfOthers(Waiting own) {
            int at = 0;
            while (at < pending.size() && !pending.get(at).paused
                    && sameSendersRun(own.message, pending.get(at).message)) at++;
            pending.add(at, own);
        }

        int listedCount() {
            return (int) pending.stream().filter(Waiting::listed).count();
        }

        @Nullable Waiting find(long id) {
            return pending.stream().filter(waiting -> waiting.id == id).findFirst().orElse(null);
        }

        /** The form {@code waiting} is steered into the running turn with; null when it is not, or into an earlier one. */
        @Nullable SteerForm steerOf(Waiting waiting) {
            return ownerTurn != 0 && waiting.steerTurn == ownerTurn ? waiting.steer : null;
        }

        /** The Steer {@code waiting} shows: its form, or missed once the reply it was to join is saved; null for none. */
        @Nullable String steerWire(Waiting waiting) {
            var form = steerOf(waiting);
            if (form == null) return null;
            return ownerReplySaved ? STEER_MISSED : form.wire;
        }

        /**
         * Why {@code waiting} cannot be steered into the running turn: it carries files, or the turn answers no request
         * of the operator's (a subagent's result) or one trusted otherwise (JF-205); null when it can, or nothing runs.
         */
        @Nullable SteerRefusal steerRefusal(Waiting waiting) {
            var owner = ownerMessage;
            if (!processing || ownerCancel == null || owner == null) return null;
            if (!waiting.message.attachments().isEmpty()) return SteerRefusal.ATTACHMENTS;
            if (owner.skipUserAppend() || owner.ownerInitiated() != waiting.message.ownerInitiated()) {
                return SteerRefusal.NOT_YOURS;
            }
            return null;
        }

        synchronized boolean isProcessing() {
            return processing;
        }
    }

    /** A request answered in a web conversation, which its Queue panel shows grayed out (JF-689 D4). */
    record Answered(long id, String text, List<String> attachmentNames, Instant answeredAt) {}

    /** Under the state lock, once the line may have emptied: the answered requests' {@link #ANSWERED_KEPT} starts. */
    private static void noteIfEmpty(QueueState state) {
        if (state.processing || !state.pending.isEmpty()) return;
        expireAnswered(state);
        state.emptySince = AppClock.now();
    }

    /**
     * Under the state lock, as a turn takes the conversation or a request starts to wait: the answered requests stay
     * until the line empties again, unless it already stood empty {@link #ANSWERED_KEPT} with no read to clear them.
     */
    private static void noteBusy(QueueState state) {
        expireAnswered(state);
        state.emptySince = null;
    }

    /** Under the state lock: the answered requests go once the line has stood empty {@link #ANSWERED_KEPT}. */
    private static void expireAnswered(QueueState state) {
        var since = state.emptySince;
        if (since != null && !AppClock.now().isBefore(since.plus(ANSWERED_KEPT))) state.answered.clear();
    }

    /** Whether the Queue panel follows {@code message} from the line into Answered or Interrupted: an operator's Chat request. */
    private static boolean followed(QueuedMessage message) {
        return !message.skipUserAppend() && ChannelType.WEB.value.equals(message.channelType());
    }

    /** Under the state lock: the request the owner answered joins the answered ones, the oldest past the limit going. */
    private static void recordAnswered(QueueState state) {
        var owner = state.ownerMessage;
        if (owner == null || !followed(owner)) return;
        state.answered.add(new Answered(ITEMS.incrementAndGet(), owner.text(), owner.attachmentNames(), AppClock.now()));
        for (var steered : steeredIntoOwner(state)) {
            state.answered.add(new Answered(ITEMS.incrementAndGet(), steered.text(), steered.attachmentNames(),
                    AppClock.now()));
        }
        while (state.answered.size() > MAX_ANSWERED) state.answered.removeFirst();
    }

    /** A request {@link #takeSteered} joined to the turn {@code turn}. */
    record TakenSteer(long turn, QueuedMessage message) {}

    /** Under the state lock: the requests steered into the owner's turn, in the order they joined it. */
    private static List<QueuedMessage> steeredIntoOwner(QueueState state) {
        return state.steeredIn.stream().filter(t -> t.turn() == state.ownerTurn).map(TakenSteer::message).toList();
    }

    /** Returned by {@link #tryAcquireOwnership} when the message was queued instead of acquiring. */
    public static final long NOT_ACQUIRED = -1L;

    /**
     * Returned by {@link #tryAcquireOwnership} when a Chat send found {@link #MAX_QUEUE_SIZE} requests waiting in a web
     * conversation: nothing was queued and nothing dropped (JF-228 D6), and the files staged for the send are deleted.
     */
    public static final long QUEUE_FULL = -2L;

    /**
     * Returned by {@link #tryAcquireOwnership} for a send Always interrupt put at the front of the line, the running
     * turn stopped for it (JF-689): it runs next rather than waiting its turn.
     */
    public static final long INTERRUPTING = -3L;

    /**
     * Try to acquire the conversation for processing.
     *
     * @param conversationId the conversation to acquire
     * @param message        the inbound message asking for processing
     * @return {@code true} when acquired (caller should process the
     *         message), {@code false} when the conversation is already
     *         being processed and the message was queued / handled
     *         in line (JF-245), or a Chat send was refused at
     *         {@link #MAX_QUEUE_SIZE}
     */
    public static boolean tryAcquire(Long conversationId, QueuedMessage message) {
        return tryAcquireOwnership(conversationId, message, null) >= 0;
    }

    /**
     * {@link #tryAcquire} that returns the ownership generation the caller must pass to
     * {@link #drainTurn} / {@link #releaseOwnership(Long, long)}, for a message sent on its conversation's own
     * channel.
     *
     * @param ownerCancel the turn's own cancel flag, which {@link #stop} flips; null registers a fresh one, which
     *                    {@link #ownerCancel} hands the turn (JF-197)
     * @return the acquired generation (non-negative), {@link #NOT_ACQUIRED} when queued, or {@link #QUEUE_FULL} when a
     *         Chat send was refused
     */
    public static long tryAcquireOwnership(Long conversationId, QueuedMessage message,
                                           @Nullable AtomicBoolean ownerCancel) {
        return tryAcquireOwnership(conversationId, message.channelType(), message, ownerCancel, null);
    }

    /**
     * {@link #tryAcquireOwnership(Long, QueuedMessage, AtomicBoolean)} whose turn's reply goes to {@code ownerNotice},
     * where a stop sends its notice itself (JF-197b); null leaves the notice to the stopped turn.
     *
     * @param conversationChannel the conversation's own channel, which decides what a full line does (D6). Not the
     *                            message's: a Chat send is "web" whatever conversation it goes into.
     */
    public static long tryAcquireOwnership(Long conversationId, String conversationChannel, QueuedMessage message,
                                           @Nullable AtomicBoolean ownerCancel,
                                           @Nullable Predicate<String> ownerNotice) {
        return tryAcquireOwnership(conversationId, conversationChannel, message, ownerCancel, ownerNotice, false);
    }

    /**
     * {@link #tryAcquireOwnership(Long, String, QueuedMessage, AtomicBoolean, Predicate)} under the conversation's
     * Always interrupt (JF-689): an operator's Chat send that finds a turn running goes to the front of the line and
     * stops that turn, as Send now does, so it runs next and the stopped request is listed as interrupted for it. It
     * never waits, so the limit does not refuse it.
     *
     * @param alwaysInterrupt the conversation's {@code Conversation.alwaysInterrupt}
     * @return as the overload returns, or {@link #INTERRUPTING} for a send Always interrupt put at the front
     */
    public static long tryAcquireOwnership(Long conversationId, String conversationChannel, QueuedMessage message,
                                           @Nullable AtomicBoolean ownerCancel,
                                           @Nullable Predicate<String> ownerNotice, boolean alwaysInterrupt) {
        return tryAcquireOwnership(conversationId, conversationChannel, message, ownerCancel, ownerNotice,
                alwaysInterrupt, false);
    }

    /**
     * {@link #tryAcquireOwnership(Long, String, QueuedMessage, AtomicBoolean, Predicate, boolean)} that, given
     * {@code ownTurnInterrupts}, also lets a message stop a running turn that answers its own sender (JF-1399): it goes
     * to the front of the line, behind any of its sender's already there, and stops that turn as its sender's
     * {@code /stop} would, but with the reply taken back and no notice sent, so it runs next. While that turn has yet to
     * save its request, it stops nothing and runs once the turn ends: a stop would lose the sender's earlier message, as
     * a person's {@code /stop} means to and a new message does not (JF-1791). A message from anyone else, or one with no
     * sender, waits as before, so in a group no member cuts off another's reply.
     *
     * @param ownTurnInterrupts {@code ConversationService.newMessageInterrupts} for the conversation
     * @return as the overload returns, {@link #INTERRUPTING} for a message put at the front
     */
    @SuppressWarnings("java:S107") // the overload's surface plus the one switch this adds
    public static long tryAcquireOwnership(Long conversationId, String conversationChannel, QueuedMessage message,
                                           @Nullable AtomicBoolean ownerCancel,
                                           @Nullable Predicate<String> ownerNotice, boolean alwaysInterrupt,
                                           boolean ownTurnInterrupts) {
        boolean refusedWhenFull = refusedWhenFull(conversationChannel, message);
        boolean interrupts = alwaysInterrupt && refusedWhenFull;

        // All processing-flag + queue decisions must be atomic to prevent
        // TOCTOU races where two threads both believe they acquired the conversation.
        // We only DECIDE under the lock; the EventLogger emits (synchronous file-append
        // + a batched DB flush) happen AFTER releasing it, mirroring the "Message queued"
        // log below — never hold the ingress lock across that I/O.
        var dropped = new ArrayList<Waiting>();
        var decided = underLiveLock(conversationId, state -> {
            state.lastActivityMs = AppClock.now().toEpochMilli();

            if (!state.processing && ownerCancel != null && CHANNEL_STOPS.containsKey(ownerCancel)) {
                // JF-197b: a stop set and renewed the conversation's flag after this streamed channel message read it.
                // On that flag its turn would end at once as stopped; it runs as a drained message, on a fresh one.
                markQueued(message);
                state.processing = true;
                state.generation = GENERATIONS.incrementAndGet();
                long generation = state.generation;
                var storeFailure = addWaiting(state, conversationId, message);
                return new Acquisition(NOT_ACQUIRED, storeFailure, new Handed(generation, handOver(state)), null);
            }
            if (!state.processing) return takeIdle(state, message, ownerCancel, ownerNotice);
            // Under the lock: the turn the sender is matched against cannot hand the conversation on meanwhile.
            // Its own sender's turn, in its own thread (JF-1403): a Slack conversation holds every thread of its channel.
            // A background completion is no message of the person's, though its thread inherited their id.
            boolean ownTurn = !interrupts && ownTurnInterrupts && message.notice() == null && message.senderId() != null
                    && message.senderId().equals(state.ownerSender)
                    && Objects.equals(message.senderThread(), state.ownerThread);
            if (interrupts || ownTurn) return joinAtTheFront(state, conversationId, message, ownTurn);
            if (refusedWhenFull && state.listedCount() >= MAX_QUEUE_SIZE) {
                return new Acquisition(QUEUE_FULL, null, Handed.NONE, null);
            }
            markQueued(message);
            dropOldestWhenFull(state, conversationChannel, dropped);
            // Written under the lock, so no drain can take the message before its row commits.
            discardPending(waitingPendingIds(dropped));
            return new Acquisition(NOT_ACQUIRED, addWaiting(state, conversationId, message), Handed.NONE, null);
        });

        if (decided.outcome() == QUEUE_FULL) {
            discardStaged(message);
            return QUEUE_FULL;
        }
        dropWaiters(conversationId, dropped);
        // Queued too: every tab open on the conversation re-reads its queue and shows the message waiting (JF-202).
        announceBusy(conversationId, true);
        if (decided.outcome() != NOT_ACQUIRED) return decided.outcome();
        var interrupt = decided.interrupt();
        if (interrupt != null) applyInterrupt(conversationId, conversationChannel, message, interrupt);

        var storeFailure = decided.storeFailure();
        if (storeFailure != null) {
            EventLogger.warn(QUEUE, message.agent().name, message.channelType(),
                    "Queued message for conversation %d not stored; a restart drops it: %s"
                            .formatted(conversationId, storeFailure.getMessage()));
        }

        var handed = decided.handed();
        if (!handed.messages().isEmpty()) {
            QueueDrainOrchestrator.runOwned(conversationId, handed.generation(), handed.messages());
            return NOT_ACQUIRED;
        }

        if (!dropped.isEmpty()) {
            EventLogger.warn(QUEUE, message.agent().name, message.channelType(),
                    "Queue overflow for conversation %d, dropped oldest message".formatted(conversationId));
        }

        EventLogger.info(QUEUE, message.agent().name, message.channelType(),
                "Message queued for conversation %d (position: %d)"
                        .formatted(conversationId, getQueueSize(conversationId)));

        return interrupt != null ? INTERRUPTING : NOT_ACQUIRED;
    }

    /** {@link #tryAcquireOwnership}'s message put at the front, after the lock: it stops the turn it interrupts. */
    private static void applyInterrupt(Long conversationId, String conversationChannel, QueuedMessage message,
                                       Interrupt interrupt) {
        storeLine(conversationId, interrupt.state(), interrupt.line());
        var stopped = interrupt.stopped();
        if (stopped != null && interrupt.ownTurn()) {
            // As the sender's own /stop of that turn, unless it no longer answers them, but with its reply taken back
            // and no notice: the turn of the message that stopped it answers both (the operator's ruling, JF-1821).
            stopWhen(conversationId, conversationChannel, s -> operatorStoppable(s, conversationChannel),
                    StopWords.owing(ChannelStop.RETRACTED), stopped, new OwnMessageOnly(message.senderId()), message);
        } else if (stopped != null) {
            stopWhen(conversationId, ChannelType.WEB.value, s -> operatorStoppable(s, ChannelType.WEB.value),
                    StopWords.owing(null), stopped, null, message);
        }
    }

    /** {@link #tryAcquireOwnership}'s message goes to the front of the line; called under the state's lock. */
    private static Acquisition joinAtTheFront(QueueState state, Long conversationId, QueuedMessage message,
                                              boolean ownTurn) {
        markQueued(message);
        var storeFailure = addWaiting(state, conversationId, message);
        var joined = state.pending.removeLast();
        if (ownTurn) state.addAheadOfOthers(joined);
        else state.pending.addFirst(joined);
        // A stop's notice or owed marker holds it with no turn behind it: the message runs next with nothing stopped.
        // So does an own message on a turn yet to save its request, which a stop would drop with no row (JF-1791).
        boolean stops = state.ownerCancel != null && !(ownTurn && state.ownerRequestPending);
        @Nullable Long stopped = stops ? state.ownerTurn : null;
        return new Acquisition(NOT_ACQUIRED, storeFailure, Handed.NONE,
                new Interrupt(state, takeLine(state), stopped, ownTurn));
    }

    /** {@link #tryAcquireOwnership}'s send takes the idle conversation; called under the state's lock. */
    private static Acquisition takeIdle(QueueState state, QueuedMessage message, @Nullable AtomicBoolean ownerCancel,
                                        @Nullable Predicate<String> ownerNotice) {
        noteBusy(state);
        state.processing = true;
        state.ownerCancel = ownerCancel != null ? ownerCancel : new AtomicBoolean(false);
        state.ownerTurn = TURNS.incrementAndGet();
        state.ownerNotice = ownerNotice;
        state.ownerSender = message.senderId();
        state.ownerThread = message.senderThread();
        state.ownerRequestPending = !message.skipUserAppend();
        state.ownerRequestWriting = false;
        state.ownerReplySaved = false;
        state.ownerMessage = message;
        state.ownerStartedAt = AppClock.now();
        state.generation = GENERATIONS.incrementAndGet();
        return new Acquisition(state.generation, null, Handed.NONE, null);
    }

    /**
     * What {@link #tryAcquireOwnership} decided under the lock: the generation it acquired, {@link #NOT_ACQUIRED} or
     * {@link #QUEUE_FULL}, with what it does once the lock is let go.
     */
    private record Acquisition(long outcome, @Nullable RuntimeException storeFailure, Handed handed,
                               @Nullable Interrupt interrupt) {}

    /**
     * A message put at the front: the line to store, the turn to stop, null when it stops none, and whether it stops that
     * turn as its own sender's ({@code ownTurnInterrupts}) rather than as Always interrupt.
     */
    private record Interrupt(QueueState state, @Nullable LineStore line, @Nullable Long stopped, boolean ownTurn) {}

    /**
     * Under the state lock, as a message joins the line. A web conversation never drops a waiting request (D6): a Chat
     * send is refused before this, and anything else runs its line over the limit, as a restore does. Any other
     * conversation keeps JF-245's oldest-first drop, a Chat send into it included: a Telegram, Slack or WhatsApp Queue
     * only lists the senders' messages and a voice or app conversation has none, so a refusal would leave only
     * {@code /queue clear} to make room.
     *
     * @return whether the oldest droppable message left the line, added to {@code dropped}
     */
    private static boolean dropOldestWhenFull(QueueState state, String conversationChannel, List<Waiting> dropped) {
        if (ChannelType.WEB.value.equals(conversationChannel) || state.pending.size() < MAX_QUEUE_SIZE) return false;
        var oldest = state.pending.stream().filter(Waiting::droppable).findFirst().orElse(null);
        if (oldest == null) return false;
        state.pending.remove(oldest);
        dropped.add(oldest);
        return true;
    }

    /**
     * Puts {@code message} at the end of {@code state}'s line, with its row written first when it is stored; the
     * caller holds {@code state}'s lock. Returns the write's failure, which leaves the message waiting unstored, else
     * null.
     */
    private static @Nullable RuntimeException addWaiting(QueueState state, Long conversationId, QueuedMessage message) {
        noteBusy(state);
        var queued = message;
        @Nullable RuntimeException failure = null;
        if (isStored(message)) {
            try {
                queued = message.withPendingId(insertPending(conversationId, message));
            } catch (RuntimeException e) {
                failure = e;
            }
        }
        state.pending.add(new Waiting(queued));
        return failure;
    }

    /**
     * A stored message a restart left, with the pause it was saved with, and when it was first queued (JF-228 D5).
     */
    public record Restored(QueuedMessage message, boolean paused, Instant queuedAt) {}

    /** What {@link #tryAcquireRestoredLine} started: the message the caller must run under {@code generation}. */
    public record RestoredStart(long generation, QueuedMessage message) {}

    /**
     * {@link #tryAcquireOwnership} for the stored messages a restart left on one conversation (JCLAW-1521).
     * They predate everything this process received, so none interrupts: the first unpaused one acquires
     * when no turn holds the conversation, and the rest queue ahead of the messages that arrived since the
     * restart, in their own order, the paused ones still paused (JF-228 D5). Past the limit, a web conversation drops
     * nothing (D6), and any other drops its oldest, as for any arrival; none is stored again.
     *
     * @param conversationChannel the conversation's own channel, as {@link #tryAcquireOwnership(Long, String,
     *                            QueuedMessage, AtomicBoolean, Predicate)} takes it
     * @param restored            the conversation's {@link #restoreLine restored} messages, in line order; not empty
     * @return what the caller must run, or null when every message was queued
     */
    public static @Nullable RestoredStart tryAcquireRestoredLine(Long conversationId, String conversationChannel,
                                                                 List<Restored> restored) {
        var first = restored.getFirst().message();
        var dropped = new ArrayList<Waiting>();
        var decided = underLiveLock(conversationId, state -> {
            noteBusy(state);
            @Nullable RestoredStart started = null;
            var queued = new ArrayList<Waiting>();
            for (var r : restored) {
                if (started == null && !state.processing && !r.paused()) {
                    var message = r.message();
                    state.processing = true;
                    state.ownerCancel = new AtomicBoolean(false);
                    state.ownerTurn = TURNS.incrementAndGet();
                    state.ownerNotice = replyTarget(message);
                    state.ownerSender = message.senderId();
                    state.ownerThread = message.senderThread();
                    state.ownerRequestPending = true;
                    state.ownerRequestWriting = false;
                    state.ownerReplySaved = false;
                    state.ownerMessage = message;
                    state.ownerStartedAt = AppClock.now();
                    state.generation = GENERATIONS.incrementAndGet();
                    started = new RestoredStart(state.generation, message);
                } else {
                    queued.add(new Waiting(r.message(), r.queuedAt(), r.paused()));
                }
            }
            state.pending.addAll(0, queued);
            // A web conversation never drops a waiting request (D6), one the operator paused least of all: its line may
            // run over the limit until the operator runs or cancels one.
            while (!ChannelType.WEB.value.equals(conversationChannel) && state.pending.size() > MAX_QUEUE_SIZE) {
                var oldest = state.pending.stream().filter(Waiting::droppable).findFirst();
                if (oldest.isEmpty()) break;
                state.pending.remove(oldest.orElseThrow());
                dropped.add(oldest.orElseThrow());
            }
            return new RestoredLine(started, state.processing);
        });
        var started = decided.started();
        if (!dropped.isEmpty()) {
            discardPending(waitingPendingIds(dropped));
            dropWaiters(conversationId, dropped);
            EventLogger.warn(QUEUE, first.agent().name, first.channelType(),
                    "Queue overflow for conversation %d, dropped %d oldest message(s)"
                            .formatted(conversationId, dropped.size()));
        }
        if (started != null) announceBusy(conversationId, true);
        // Paused ones only: nothing runs, but an open chat page lists them.
        else if (!decided.busy()) announceBusy(conversationId, false);
        return started;
    }

    /** What {@link #tryAcquireRestoredLine} decided under the lock: what it started, and whether a turn holds it. */
    private record RestoredLine(@Nullable RestoredStart started, boolean busy) {}

    /**
     * The current ownership generation, for a caller that holds the queue without having been handed its generation:
     * an inline child's turn inside its parent's, and the sync engine's owned-queue entry, which only tests call (the
     * 3-arg {@code AgentRunner.runWithOwnedQueue}).
     */
    public static long currentGeneration(Long conversationId) {
        var state = queues.get(conversationId);
        if (state == null) return 0;
        synchronized (state) {
            return state.generation;
        }
    }

    /**
     * Whether a stop listed as interrupted the request of the turn that held {@code conversationId} at
     * {@code generation}, so that Queue again can send it with the files staged for it (JF-689, JF-950). Only a web
     * conversation's stop lists one, and none whose listing failed. Answers until that turn releases the conversation.
     */
    public static boolean stopListedRequest(Long conversationId, long generation) {
        var state = queues.get(conversationId);
        if (state == null) return false;
        synchronized (state) {
            return state.listedStops.contains(generation);
        }
    }

    /**
     * Whether the turn that holds {@code conversationId} at {@code generation}, ending without saving its request,
     * deletes the files staged for it: not when a stop listed the request ({@link #stopListedRequest}). Otherwise, while
     * that turn still owns the conversation, it no longer answers the request, so no stop before its release lists it
     * with files about to go (JF-951). The answer and that change share the stop's lock. The request then leaves the
     * conversation unrun, so the side whose included answer it was is rechecked once the turn's end has handed the
     * conversation on ({@link QueueState#droppedKind}, JF-955).
     */
    public static boolean dropUnsavedRequest(Long conversationId, long generation) {
        var state = queues.get(conversationId);
        if (state == null) return true;
        synchronized (state) {
            if (state.listedStops.contains(generation)) return false;
            if (state.processing && state.generation == generation) {
                var dropped = unsavedRequestKind(state);
                if (dropped != null) state.droppedKind = dropped;
                state.ownerMessage = null;
            }
        }
        return true;
    }

    /**
     * Stop the turn running in {@code conversationId}, whatever the channel (GH-12): set its owner's cancel flag, write
     * the stop marker, hand the conversation to the next pending message or, with none, release it so the next send
     * acquires instead of queueing, and end the turn on the conversation's stream as stopped. A request the turn has
     * written but not committed gets its marker once it commits, and only then is the conversation handed on (JF-225).
     * The stopped turn's later release carries a stale generation and changes nothing but ending
     * {@link #stopListedRequest}'s answer for that generation. The operator's Stop makes this stop through
     * {@link #stopOperatorTurn}; tests drive the queue through this one.
     *
     * @return {@code true} when a turn owned the conversation and was stopped; {@code false}, changing nothing,
     *         otherwise
     */
    public static boolean stop(Long conversationId) {
        return stopWhen(conversationId, null, _ -> true, StopWords.owing(null), null, null, null)
                == OperatorStop.STOPPED;
    }

    /**
     * Ends the turn running in {@code conversationId} because JClaw is about to stop (JF-1766): as {@link #stop} does
     * on any channel, but its chat is left {@code warning}, on the stop marker and, on Telegram, Slack and WhatsApp, as
     * a message too. The conversation is then held as {@link #holdAtTurnEnd} holds it, so what waits there stays in
     * line for the next boot, except on voice, where any stop drops it; {@link #releaseTurnEndHold} lets it go when
     * JClaw does not stop after all.
     *
     * @return whether the person was told, completed once the channel's send ends, and true at once where there is no
     *         channel to tell; null, changing nothing, when no turn runs there or all it has left is to send its reply
     */
    public static @Nullable CompletableFuture<Boolean> stopForRestart(Long conversationId, @Nullable String channelType,
                                                                      String warning) {
        var words = new StopWords(ownedStop(channelType, true), warning, new CompletableFuture<>());
        return stopWhen(conversationId, channelType, _ -> true, words, null, null, null) == OperatorStop.STOPPED
                ? words.told() : null;
    }

    /**
     * What a stop leaves behind.
     *
     * @param owed    what it owes the channel, recorded against the stopped flag; null when nothing
     * @param warning what a restart's stop says in place of a person's stop, after which the conversation is held; null
     *                for a person's
     * @param told    completed with whether the person on the channel was told; read by a restart's alone
     */
    private record StopWords(@Nullable ChannelStop owed, @Nullable String warning, CompletableFuture<Boolean> told) {

        static StopWords owing(@Nullable ChannelStop owed) {
            return new StopWords(owed, null, new CompletableFuture<>());
        }

        /** @param shown what the stopped turn left unsaved */
        String notice(ConversationTurnStream.Unsaved shown) {
            return warning != null ? RestartWarning.inChat(warning, shown) : AgentRunner.STOP_NOTICE;
        }

        /** Writes the marker under the stopped request; null when a reply or a marker already follows it. */
        @Nullable Long mark(Long conversationId, ConversationTurnStream.Unsaved shown) {
            if (owed == ChannelStop.RETRACTED) return ConversationService.appendInterruptMarker(conversationId, shown);
            var marker = ConversationService.appendStopMarker(conversationId, shown, warning);
            if (marker == null && warning == null) ConversationService.stopInterrupted(conversationId);
            return marker;
        }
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
        SILENT,
        /**
         * A newer message of the same person's stopped it (JF-1399): the stopped turn takes its reply back and sends
         * nothing, and that message's turn answers both.
         */
        RETRACTED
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
        return stopWhen(conversationId, channelType, state -> operatorStoppable(state, channelType),
                StopWords.owing(ownedStop(channelType, notice)), turn, ownMessageOnly, null);
    }

    /** What the operator's stop of a turn on {@code channelType} owes the person on its channel; null off the channels. */
    private static @Nullable ChannelStop ownedStop(@Nullable String channelType, boolean notice) {
        var stop = notice ? ChannelStop.NOTICE : ChannelStop.SILENT;
        return channelType != null && EXTERNAL_CHANNELS.contains(channelType) ? stop : null;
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

    /** What a stop that owes its channel {@code owed} leaves the stopped turn to tell, once the stop sent its own notice. */
    private static @Nullable ChannelStop stillOwed(@Nullable ChannelStop owed, boolean sent, boolean warns) {
        if (owed != ChannelStop.NOTICE) return owed;
        if (sent) return ChannelStop.SENT;
        // With nowhere to send it, the turn's own notice would say a person stopped it: the next boot's note tells.
        return warns ? ChannelStop.SILENT : ChannelStop.NOTICE;
    }

    /**
     * @param channelType the conversation's, which decides whether the queue is dropped; null keeps it
     * @param words       what the stop leaves in the chat and owes its channel
     * @param turn        the {@link #ownerTurn id} of the turn to stop, which must still own the conversation; null
     *                    stops whatever runs
     * @param ownMessageOnly when set, the stop applies only to a turn answering that member's message
     * @param interrupter    the request that runs in the stopped one's place (Run now, Send now, Always interrupt); null
     *                       for a plain Stop. On a web conversation the stopped request is listed as interrupted for it,
     *                       or as stopped (JF-689 D1, D2).
     */
    private static OperatorStop stopWhen(Long conversationId, @Nullable String channelType,
                                         Predicate<QueueState> allowed, StopWords words,
                                         @Nullable Long turn, @Nullable OwnMessageOnly ownMessageOnly,
                                         @Nullable QueuedMessage interrupter) {
        var state = queues.get(conversationId);
        if (state == null) return OperatorStop.IDLE;
        AtomicBoolean stopped;
        long stoppedGeneration;
        var owed = words.owed();
        @Nullable Predicate<String> notice = null;
        @Nullable RuntimeException markerFailure = null;
        @Nullable RuntimeException listFailure = null;
        boolean listed = false;
        boolean markerOwed;
        var shown = ConversationTurnStream.Unsaved.NONE;
        Message.@Nullable Kind stoppedKind;
        Message.@Nullable Kind droppedKind;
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
            state.holdAtTurnEnd |= words.warning() != null;
            // Committed before the release, so the next turn's request cannot land ahead of it. The reply's commit
            // takes this lock too, so it either landed already, and no marker is due, or will be refused.
            @Nullable Long marker = null;
            try {
                // The turn publishes no frame after this read but its terminal, so the marker keeps what was seen.
                shown = ConversationTurnStream.holdForStop(conversationId, state.generation);
                marker = words.mark(conversationId, shown);
            } catch (RuntimeException e) {
                markerFailure = e;
            }
            notice = owed == ChannelStop.NOTICE ? state.ownerNotice : null;
            var stop = stillOwed(owed, notice != null, words.warning() != null);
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
            if (markerOwed) state.markerOwedWarning = words.warning();
            var listing = listStoppedRequest(conversationId, state, channelType, interrupter, marker,
                    markerFailure != null, markerOwed);
            listed = listing.listed();
            listFailure = listing.failure();
            if (listed) state.listedStops.add(stoppedGeneration);
            var stoppedOwner = state.ownerMessage;
            stoppedKind = stoppedOwner == null ? null : stoppedOwner.kind();
            // The stopped turn's end finds its generation stale, so the request it gave up is rechecked here.
            droppedKind = state.droppedKind;
            state.droppedKind = null;
            release = releaseAfterStop(state, channelType, notice != null, markerOwed, stoppedGeneration);
        }
        // The watchers' turn ends now, not when the stopped turn next looks at its flag.
        ConversationTurnStream.stop(conversationId, stoppedGeneration);
        // Ahead of the database work below: nothing else ends a read turn's wait on its model call (JF-894).
        TurnCancellation.cancel(stopped);
        if (markerFailure != null) {
            EventLogger.warn(QUEUE, "Stop marker not written for conversation %d: %s"
                    .formatted(conversationId, markerFailure.getMessage()));
        }
        var takenOut = new ArrayList<Message.@Nullable Kind>();
        if (listFailure != null) {
            EventLogger.warn(QUEUE, "Stopped request of conversation %d not listed as interrupted: %s"
                    .formatted(conversationId, listFailure.getMessage()));
            // Unlisted, it never runs again; its side keeps the mark only while its row holds the answer.
            takenOut.add(stoppedKind);
        }
        takenOut.add(droppedKind);
        if (listed) {
            try {
                takenOut.addAll(InterruptedRequests.dropOverLimit(conversationId));
            } catch (RuntimeException e) {
                // Not rethrown, or the request handed on below never runs. Only its transaction throws, and rolls back.
                EventLogger.warn(QUEUE, ("Dropping the interrupted requests of conversation %d past the last %d failed, so "
                        + "they stay listed: %s").formatted(conversationId, InterruptedRequests.MAX, e.getMessage()));
            }
        }
        dropWaiters(conversationId, release.dropped());
        if (notice == null) words.told().complete(owed == null);
        handOnAfterStop(conversationId, release, notice, words, shown, markerOwed);
        // Last: the recheck can wait on an Include of any side, which a stop must not keep the next request waiting for.
        SideConversations.takenOut(conversationId, takenOut);
        return OperatorStop.STOPPED;
    }

    /** After {@link #stopWhen} let the conversation go, outside its lock: sends what is owed, or runs what it handed on. */
    private static void handOnAfterStop(Long conversationId, StopRelease release, @Nullable Predicate<String> notice,
                                        StopWords words, ConversationTurnStream.Unsaved shown,
                                        boolean markerOwed) {
        if (notice != null) {
            // Ahead of the thread, whose drain can find nothing queued and announce the conversation idle.
            announceBusy(conversationId, true);
            sendThenHandOn(conversationId, release.handedGeneration(), notice, words, shown);
        } else if (markerOwed) {
            // Announces nothing: still busy, until the request's transaction ends, which may already have handed it on.
        } else if (release.handed().isEmpty()) {
            if (!release.held()) announceBusy(conversationId, false);
        } else {
            // The message left the queue: every tab open on the conversation reads it again. Ahead of the run, as
            // afterChange does, so the run's own release, announced on its thread, comes last.
            announceBusy(conversationId, true);
            QueueDrainOrchestrator.runOwned(conversationId, release.handedGeneration(), release.handed());
        }
    }

    /** @param held whether a restart holds the conversation now (JF-1188), so it stays busy */
    private record StopRelease(List<QueuedMessage> handed, long handedGeneration, List<Waiting> dropped,
                               boolean held) {}

    /** @param listed whether the owner's request was listed */
    private record StopListing(boolean listed, @Nullable RuntimeException failure) {
        static final StopListing NONE = new StopListing(false, null);
    }

    /**
     * Under the state lock, once a stop has written its marker: on a web conversation the stopped request is listed as
     * interrupted for {@code interrupter}, or as stopped (JF-689 D1, D2), unless its reply was saved before the stop
     * landed, when it joins the answered ones instead.
     */
    private static StopListing listStoppedRequest(Long conversationId, QueueState state, @Nullable String channelType,
                                                  @Nullable QueuedMessage interrupter, @Nullable Long marker,
                                                  boolean markerFailed, boolean markerOwed) {
        var owner = state.ownerMessage;
        if (!ChannelType.WEB.value.equals(channelType) || owner == null || !followed(owner)) return StopListing.NONE;
        // A request row already committed with no marker written had its reply saved before the stop landed.
        if (!state.ownerRequestPending && marker == null && !markerFailed) {
            recordAnswered(state);
            return StopListing.NONE;
        }
        // Under the lock, as the marker is, so a reread the hand-over cues finds it listed.
        boolean listed = false;
        try {
            var entry = InterruptedRequests.record(conversationId, owner, interrupter,
                    state.ownerRequestPending ? null : marker);
            // Only a gone conversation lists nothing, and then no steered request can be listed either.
            if (entry == null) return StopListing.NONE;
            if (markerOwed) state.markerOwedEntry = entry;
            listed = true;
            // Its row is saved, under the turn's own: the marker closes both, and either can run again.
            for (var steered : steeredIntoOwner(state)) {
                InterruptedRequests.record(conversationId, steered, interrupter, null);
            }
            return new StopListing(true, null);
        } catch (RuntimeException e) {
            return new StopListing(listed, e);
        }
    }

    /**
     * Under the state lock, once a stop has set its turn's flag: hold the conversation for what the stop owes or a
     * restart, else hand it to the next queued message, else free it.
     */
    private static StopRelease releaseAfterStop(QueueState state, @Nullable String channelType, boolean noticeOwed,
                                                boolean markerOwed, long stoppedGeneration) {
        if (noticeOwed || markerOwed) {
            // Decision 6: owned by the notice and the owed marker, and by no turn, so a message that arrives
            // meanwhile queues behind them and a second Stop finds nothing to stop. The last done hands it on.
            long handedGeneration = state.generation;
            state.holds = (noticeOwed ? 1 : 0) + (markerOwed ? 1 : 0);
            if (markerOwed) {
                state.markerOwedTo = stoppedGeneration;
                state.markerOwedRequest = state.ownerMessage;
            }
            state.ownerCancel = null;
            state.ownerTurn = 0;
            state.ownerNotice = null;
            state.ownerSender = null;
            state.ownerThread = null;
            state.ownerRequestPending = false;
            state.ownerRequestWriting = false;
            state.ownerReplySaved = false;
            state.ownerMessage = null;
            state.ownerStartedAt = null;
            var dropped = stopDropsQueue(channelType) ? dropAll(state) : List.<Waiting>of();
            return new StopRelease(List.of(), handedGeneration, dropped, false);
        }
        if (state.holdAtTurnEnd) {
            var dropped = stopDropsQueue(channelType) ? dropAll(state) : List.<Waiting>of();
            holdAfterTurn(state);
            return new StopRelease(List.of(), state.generation, dropped, true);
        }
        if (!stopDropsQueue(channelType) && state.hasRunnable()) {
            // JCLAW-117: the next message takes the conversation under this lock, so no arrival overtakes it.
            var handed = handOver(state);
            return new StopRelease(handed, state.generation, List.of(), false);
        }
        // Paused requests stay: a stop runs only what the operator has not held back (JF-228).
        var dropped = stopDropsQueue(channelType) ? dropAll(state) : List.<Waiting>of();
        state.finishProcessing();
        return new StopRelease(List.of(), 0, dropped, false);
    }

    /**
     * Decision 6: off the stop's thread, so the Stop request returns at once, send the notice, then hand the
     * conversation, which the stop left owned at {@code generation}, to what is queued, or release it: the notice
     * reaches the person ahead of the next message's reply. A platform thread: a channel's send can wait out a rate
     * limit, and a virtual thread must not park on a timed wait (JDK-8373224).
     */
    private static void sendThenHandOn(Long conversationId, long generation, Predicate<String> notice,
                                       StopWords words, ConversationTurnStream.Unsaved shown) {
        // The stop's span does not follow a new thread by itself.
        Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name("stop-notice")
                .start(Context.current().wrap(() -> {
                    boolean sent = false;
                    try {
                        sent = notice.test(words.notice(shown));
                    } catch (RuntimeException e) {
                        EventLogger.warn(QUEUE, "Stop notice for conversation %d not sent: %s"
                                .formatted(conversationId, e.getMessage()));
                    } finally {
                        words.told().complete(sent);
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
        long held = underLiveLock(conversationId, state -> state.processing ? NOT_ACQUIRED : becomeHeld(state));
        if (held == NOT_ACQUIRED) return NOT_ACQUIRED;
        announceBusy(conversationId, true);
        return held;
    }

    /** Under the state lock: processing, owned by no turn but by one hold, at a fresh generation, which it returns. */
    private static long becomeHeld(QueueState state) {
        noteBusy(state);
        // Unstamped: evictIdle never takes a processing state, and the drain that ends the hold stamps it.
        state.processing = true;
        state.holds = 1;
        state.ownerCancel = null;
        state.ownerTurn = 0;
        state.ownerNotice = null;
        state.ownerSender = null;
        state.ownerThread = null;
        state.ownerRequestPending = false;
        state.ownerRequestWriting = false;
        state.ownerReplySaved = false;
        state.ownerMessage = null;
        state.ownerStartedAt = null;
        state.generation = GENERATIONS.incrementAndGet();
        return state.generation;
    }

    /**
     * Marks the turn running in {@code conversationId} as the one a restart waits for (JF-1188). However that turn ends,
     * finished, failed or stopped, its end holds the conversation rather than handing it to what waits: the stored
     * requests stay in line for the next boot to run after its "back" notice, and one sent before JClaw stops queues
     * behind them.
     *
     * @return the id of the turn marked, or null when no turn runs there and nothing was marked
     */
    public static @Nullable Long holdAtTurnEnd(Long conversationId) {
        var state = queues.get(conversationId);
        if (state == null) return null;
        synchronized (state) {
            if (stoppableFlag(state) == null) return null;
            state.holdAtTurnEnd = true;
            return state.ownerTurn;
        }
    }

    /**
     * Undoes {@link #holdAtTurnEnd} for a restart that did not happen: a turn still running ends as any does, and the
     * hold its end left hands the conversation to what waits, or releases it.
     */
    public static void releaseTurnEndHold(Long conversationId) {
        var state = queues.get(conversationId);
        if (state == null) return;
        long held;
        synchronized (state) {
            state.holdAtTurnEnd = false;
            held = state.turnEndHold;
            state.turnEndHold = 0;
        }
        if (held != 0) releaseHold(conversationId, held);
    }

    /**
     * Under the state lock, at the end of the turn {@link #holdAtTurnEnd} marked: held at a fresh generation, which the
     * ended turn's own late release cannot match.
     */
    private static void holdAfterTurn(QueueState state) {
        state.holdAtTurnEnd = false;
        state.turnEndHold = becomeHeld(state);
    }

    /** End a hold at {@code generation}: what queued behind it runs, or the conversation is released. */
    public static void handOn(Long conversationId, long generation) {
        releaseHold(conversationId, generation);
    }

    /**
     * Leaves {@code kind} on the hold at {@code generation} as a request it gave up unrun, which no hold does yet: a stop
     * takes its turn's before it holds. Tests only.
     *
     * @return whether a hold at {@code generation} took it
     */
    public static boolean leaveUnrunOnHoldForTest(Long conversationId, long generation, Message.Kind kind) {
        var state = queues.get(conversationId);
        if (state == null) return false;
        synchronized (state) {
            if (state.generation != generation || state.holds == 0) return false;
            state.droppedKind = kind;
            return true;
        }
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
        var drained = drainTurn(conversationId, generation);
        if (!drained.handed().isEmpty()) QueueDrainOrchestrator.runOwned(conversationId, generation, drained.handed());
        // Last: the recheck can wait on an Include of any side, which the next request must not wait for.
        if (drained.unrun() != null) SideConversations.takenOut(conversationId, List.of(drained.unrun()));
    }

    /**
     * Where a message's reply goes when its turn runs drained, so a stop of that turn sends its notice there itself
     * (JF-197b), answering whether the channel took it; null off Telegram, Slack and WhatsApp.
     */
    public static @Nullable Predicate<String> replyTarget(Agent agent, @Nullable String channelType,
                                                          @Nullable String peerId) {
        if (channelType == null || peerId == null || !EXTERNAL_CHANNELS.contains(channelType)) return null;
        return text -> AgentRunner.dispatchToChannel(agent, channelType, peerId, text);
    }

    /** {@link #replyTarget(Agent, String, String)} for {@code message}, whose {@link Waiter} takes its reply first. */
    public static @Nullable Predicate<String> replyTarget(QueuedMessage message) {
        var waiter = message.waiter();
        if (waiter != null) {
            return text -> {
                waiter.onReply.accept(text);
                return true;
            };
        }
        var channelType = message.channelType();
        var peerId = message.peerId();
        if (channelType == null || peerId == null || !EXTERNAL_CHANNELS.contains(channelType)) return null;
        // In the thread it was sent in, where its conversation holds several (JF-1403).
        var thread = message.senderThread();
        return text -> AgentRunner.dispatchToChannel(message.agent(), channelType, peerId, thread, text);
    }

    /**
     * Sends the notice of a stop of the turn that owns {@code conversationId} at {@code generation} to {@code notice}:
     * the live reply a drained channel turn streams through, which the notice ends as an inbound turn's, in place of the
     * new message {@link #replyTarget(QueuedMessage)} sends (JF-1404). False, changing nothing, once that turn no longer
     * owns the conversation: a stop came first, and sent its notice there.
     */
    public static boolean noticeThrough(Long conversationId, long generation, Predicate<String> notice) {
        var state = queues.get(conversationId);
        if (state == null) return false;
        synchronized (state) {
            if (state.generation != generation || !state.processing) return false;
            state.ownerNotice = notice;
            return true;
        }
    }

    /**
     * Where the reply of {@code message}'s turn, running on {@code turnCancel} in {@code conversationId}, goes:
     * {@link #replyTarget(QueuedMessage)}, but on a voice conversation a yield-resume's, the agent's once a subagent it
     * yielded on ends, goes to the overlay open there, which speaks it on that flag (JF-704). Any other voice message no
     * utterance waits on, such as one sent through the API with the conversation's id, is answered only to its sender,
     * whether it ran at once or queued. On Telegram the messages the reply goes out as are recorded as the
     * conversation's, so a reply quoting one there does not mark it (JF-723).
     */
    public static @Nullable Consumer<String> replyTarget(Long conversationId, QueuedMessage message,
                                                         AtomicBoolean turnCancel) {
        var channelType = message.channelType();
        if (message.waiter() == null && message.skipUserAppend() && ChannelType.VOICE.value.equals(channelType)) {
            return text -> VoiceOverlays.speak(conversationId, text, turnCancel);
        }
        var peerId = message.peerId();
        if (message.waiter() != null || channelType == null || peerId == null
                || !EXTERNAL_CHANNELS.contains(channelType)) {
            var target = replyTarget(message);
            return target == null ? null : text -> {
                var _ = target.test(text);
            };
        }
        var thread = message.senderThread();
        return text -> AgentRunner.dispatchReplyToChannel(message.agent(), channelType, peerId, thread, text,
                conversationId);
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
        @Nullable Long entry;
        @Nullable QueuedMessage written;
        @Nullable String warning;
        synchronized (state) {
            if (state.generation == generation) {
                state.ownerRequestWriting = false;
                if (committed) state.ownerRequestPending = false;
                return;
            }
            if (state.markerOwedTo != generation) return;
            state.markerOwedTo = 0;
            entry = state.markerOwedEntry;
            state.markerOwedEntry = null;
            written = state.markerOwedRequest;
            state.markerOwedRequest = null;
            warning = state.markerOwedWarning;
            state.markerOwedWarning = null;
            held = state.generation;
        }
        var unwritten = committed || written == null ? null : written.kind();
        // A thread of its own: this runs inside the ending transaction's completion, where no write can be made.
        Thread.ofVirtual().inheritInheritableThreadLocals(false).name("stop-marker")
                .start(Context.current().wrap(() -> markThenHandOn(conversationId, held, committed, warning, entry,
                        unwritten)));
    }

    /**
     * @param warning   what a restart's stop says in the marker; null for a person's stop
     * @param entry     the interrupted request the marker is written for, which then points at it; null when none
     * @param unwritten the kind of the request whose row did not commit; null when it did, or the request has none
     */
    private static void markThenHandOn(Long conversationId, long generation, boolean committed,
                                       @Nullable String warning, @Nullable Long entry,
                                       Message.@Nullable Kind unwritten) {
        try {
            // The stop came before the turn's request committed, so before it streamed any reply to keep.
            var marker = committed
                    ? ConversationService.appendStopMarker(conversationId, ConversationTurnStream.Unsaved.NONE, warning)
                    : null;
            if (marker != null) {
                if (entry != null) InterruptedRequests.linkMarker(entry, marker);
                // The stop's terminal frame went out before the request committed: an open chat page fetches both now.
                ConversationTurnStream.rowsSaved(conversationId);
            }
        } catch (RuntimeException e) {
            EventLogger.warn(QUEUE, "Stop marker not written for conversation %d: %s"
                    .formatted(conversationId, e.getMessage()));
        } finally {
            releaseHold(conversationId, generation);
        }
        // A Dismiss made while the row was written left the side marked for this request, which is now no copy.
        if (unwritten != null) SideConversations.takenOut(conversationId, List.of(unwritten));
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
     * The conversation's shared cancel flag, which a Telegram, Slack or WhatsApp turn reads before it acquires the
     * conversation and streams on ({@code ChannelInboundDispatcher}), so a {@link #stop} of that turn sets it.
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
     * or none if the queue is empty.
     *
     * <p><b>Ownership semantics (JCLAW-117)</b>
     * When this method hands messages on, the {@code processing} flag STAYS
     * {@code true} — the caller inherits ownership of the conversation queue
     * and is responsible for releasing it (via {@link #releaseOwnership},
     * or by re-entering {@code drainTurn} after their run completes; the re-entry
     * will find nothing runnable and clear the flag itself).
     *
     * <p>Keeping ownership atomic across the pop closes a prior race where a
     * new inbound message could {@code tryAcquire} in the gap between drain
     * popping B and the caller actually starting to run B — letting C
     * overtake an older queued message.
     *
     * <p>Does NOT remove the QueueState from the map: the next message reuses
     * it, and {@link #evictIdle} takes it once it has stood idle.
     *
     * <p>On Telegram, Slack and WhatsApp returns the front sender's unbroken run of waiting messages; elsewhere just
     * the next message.
     *
     * @param conversationId the conversation being drained
     * @param generation     the generation the caller acquired with; a stale one
     *                       (the conversation was {@link #stop}ped since) only ends
     *                       {@link #stopListedRequest}'s answer for it
     * @return the next message(s) to process, or none when the queue holds nothing runnable (in which case ownership
     *         is released), and the kind of the request the turn ended without running, whose side the caller rechecks
     *         ({@link agents.SideConversations#takenOut}) once it has handed the conversation on
     */
    public static Drained drainTurn(Long conversationId, long generation) {
        var state = queues.get(conversationId);
        if (state == null) return Drained.NONE;

        boolean released = false;
        List<QueuedMessage> handed = List.of();
        Message.@Nullable Kind unrun;
        synchronized (state) {
            if (state.generation != generation) {
                // The stopped turn's end, after which nothing asks whether its stop listed its request.
                state.listedStops.remove(generation);
                return Drained.NONE;
            }
            // Guards a shared flag left set, which no path leaves today: only stop() sets it, renewing it under this lock.
            // A fresh flag, not a reset: a stopped channel turn still holds the old one and must stay canceled.
            if (state.cancelled.get()) state.cancelled = new AtomicBoolean(false);
            state.lastActivityMs = System.currentTimeMillis();
            // Its turn ended unstopped (a stop makes the generation stale, and a hold owns no message), but drain also
            // ends a turn that failed: only one that saved its reply, or the error it answered with, was answered.
            if (state.ownerReplySaved) recordAnswered(state);
            unrun = takeUnrunKind(state);

            if (state.holdAtTurnEnd) {
                holdAfterTurn(state);
            } else if (state.hasRunnable()) {
                handed = handOver(state);
            } else {
                // Nothing to do, or only paused requests — release ownership. The next inbound message will re-acquire via tryAcquire.
                released = state.finishProcessing();
            }
        }
        if (released) announceBusy(conversationId, false);
        return new Drained(handed, unrun);
    }

    /**
     * What {@link #drainTurn} leaves its caller.
     *
     * @param handed the requests the conversation is handed to, which the caller runs
     * @param unrun  the kind of the request the ending turn never ran; null when it ran, or was a plain request
     */
    public record Drained(List<QueuedMessage> handed, Message.@Nullable Kind unrun) {
        static final Drained NONE = new Drained(List.of(), null);
    }

    /**
     * {@link #drainTurn} for a caller that runs nothing it hands on, as a test: the side of a request the turn never ran
     * is rechecked before it returns.
     */
    public static List<QueuedMessage> drain(Long conversationId, long generation) {
        var drained = drainTurn(conversationId, generation);
        if (drained.unrun() != null) SideConversations.takenOut(conversationId, List.of(drained.unrun()));
        return drained.handed();
    }

    /** Under the state lock: the kind of the owner's request while it is unsaved; else null. */
    private static Message.@Nullable Kind unsavedRequestKind(QueueState state) {
        var owner = state.ownerMessage;
        return state.ownerRequestPending && owner != null ? owner.kind() : null;
    }

    /**
     * Under the state lock, as an unstopped owner ends: the kind of the request it leaves without running, which its
     * side is rechecked for. Either it still holds it unsaved, as a turn that failed before it ran does, or it gave it
     * up ({@link #dropUnsavedRequest}).
     */
    private static Message.@Nullable Kind takeUnrunKind(QueueState state) {
        var unrun = unsavedRequestKind(state);
        if (unrun == null) unrun = state.droppedKind;
        state.droppedKind = null;
        return unrun;
    }

    /**
     * Under the state lock, with a message pending: the message(s) the drain returns, all of them in
     * the front sender's run on a Telegram, Slack or WhatsApp conversation ({@link #batchesBySender}). Ownership transfers to the caller — processing stays true — with the cancel
     * flag {@link #ownerCancel} hands the drained run: the {@link Waiter}'s, when the front message has one, so its
     * sender's stop reaches the run (JF-702), and a fresh one otherwise. The run's reply goes where
     * {@link #replyTarget(QueuedMessage)} sends it, which is also where a stop sends its notice, unless the run streams
     * into a live reply, which then takes the notice ({@link #noticeThrough}, JF-1404).
     */
    private static List<QueuedMessage> handOver(QueueState state) {
        state.ownerTurn = TURNS.incrementAndGet();
        int at = 0;
        while (state.pending.get(at).paused) at++;
        var run = state.pending.subList(at, turnEnd(state.pending, at));
        List<QueuedMessage> handed = run.stream().map(w -> w.message).toList();
        run.clear();
        var waiter = handed.getFirst().waiter();
        state.ownerCancel = waiter != null ? waiter.cancel() : new AtomicBoolean(false);
        state.ownerNotice = replyTarget(handed.getFirst());
        var sender = handed.getFirst().senderId();
        state.ownerSender = handed.stream().allMatch(m -> Objects.equals(sender, m.senderId())) ? sender : null;
        var thread = handed.getFirst().senderThread();
        state.ownerThread = handed.stream().allMatch(m -> Objects.equals(thread, m.senderThread())) ? thread : null;
        state.ownerRequestPending = handed.stream().anyMatch(m -> !m.skipUserAppend());
        state.ownerRequestWriting = false;
        state.ownerReplySaved = false;
        state.ownerMessage = handed.getFirst();
        state.ownerStartedAt = AppClock.now();
        return handed;
    }

    /**
     * Where the turn that hands over {@code line[at]} ends, exclusive: the end of the front sender's run on Telegram,
     * Slack and WhatsApp, else just past it. The drain and the Queue panel's batches both read it, so the batches the
     * panel shows are the turns the drain runs.
     */
    private static int turnEnd(List<Waiting> line, int at) {
        var first = line.get(at).message;
        int end = at + 1;
        if (!batchesBySender(first)) return end;
        while (end < line.size() && !line.get(end).paused && sameSendersRun(first, line.get(end).message)) end++;
        return end;
    }

    /** Whether the messages waiting behind {@code message} run together: a sender's on Telegram, Slack and WhatsApp. */
    private static boolean batchesBySender(QueuedMessage message) {
        return !message.skipUserAppend() && EXTERNAL_CHANNELS.contains(message.channelType());
    }

    /**
     * Whether {@code next} joins the batch {@code first} starts: the same sender, trust and reply target, so a batch
     * keeps the owner's trust only when every message is the owner's and its reply goes where each was sent from. A
     * Slack conversation holds every thread of its channel, so the thread is part of that target (JF-1403).
     */
    private static boolean sameSendersRun(QueuedMessage first, QueuedMessage next) {
        return batchesBySender(next)
                && first.ownerInitiated() == next.ownerInitiated()
                && Objects.equals(first.senderId(), next.senderId())
                && Objects.equals(first.senderThread(), next.senderThread())
                && Objects.equals(first.channelType(), next.channelType())
                && Objects.equals(first.peerId(), next.peerId());
    }

    /**
     * Release queue ownership explicitly. Callers that received a non-empty
     * result from {@link #drainTurn} must either call this on completion or
     * re-invoke {@code drainTurn} (which releases ownership automatically when
     * nothing runnable waits).
     *
     * <p>This is the fail-safe exit path for drained-message processors —
     * their {@code finally} block calls this to guarantee the turn gives up
     * the conversation even when the run throws an exception that
     * short-circuits the normal re-drain.
     */
    public static void releaseOwnership(Long conversationId, long generation) {
        var state = queues.get(conversationId);
        if (state == null) return;
        boolean released;
        Message.@Nullable Kind unrun;
        synchronized (state) {
            if (state.generation != generation) {
                state.listedStops.remove(generation);
                return;
            }
            state.lastActivityMs = System.currentTimeMillis();
            unrun = takeUnrunKind(state);
            if (state.holdAtTurnEnd) {
                holdAfterTurn(state);
                released = false;
            } else {
                released = state.finishProcessing();
            }
        }
        if (released) announceBusy(conversationId, false);
        if (unrun != null) SideConversations.takenOut(conversationId, List.of(unrun));
    }

    /** Unfenced {@link #drain(Long, long)} against the current generation; tests only. */
    public static List<QueuedMessage> drain(Long conversationId) {
        return drain(conversationId, currentGeneration(conversationId));
    }

    /** Unfenced {@link #releaseOwnership(Long, long)} against the current generation; tests only. */
    public static void releaseOwnership(Long conversationId) {
        releaseOwnership(conversationId, currentGeneration(conversationId));
    }

    /**
     * Drops what deleted conversations still hold waiting, paused requests included, which nothing would run or evict
     * any more; their stored rows went with them. A turn still running keeps its conversation's state until it ends,
     * and {@link #evictIdle} takes it from there. Each dropped message ends as the drain ends one on finding the
     * conversation gone: a sender waiting on it is told its turn ended, with nothing stopped, so the voice overlay
     * listens again (JF-702), and the notice a wake was to read is released, so its result is still sent on (JF-206).
     * The files staged for it are deleted, on a thread of their own.
     */
    public static void forgetDeleted(Collection<Long> conversationIds) {
        var dropped = new HashMap<Long, List<Waiting>>();
        for (var id : conversationIds) {
            var state = queues.get(id);
            if (state == null) continue;
            synchronized (state) {
                if (!state.pending.isEmpty()) dropped.put(id, List.copyOf(state.pending));
                state.pending.clear();
                state.answered.clear();
                // A turn still running answers a request no panel shows now: none is listed as answered or interrupted.
                state.ownerMessage = null;
                if (!state.processing) queues.remove(id, state);
            }
        }
        dropped.forEach((id, unrun) -> endUnrun(id, unrun, false));
        var withFiles = dropped.values().stream().flatMap(List::stream).map(w -> w.message)
                .filter(m -> !m.attachments().isEmpty()).toList();
        if (withFiles.isEmpty()) return;
        // Called from the deleting transaction's completion (Tx.afterCommit): finding the workspace reads the agent's
        // row, which would otherwise run inside that completion.
        Thread.ofVirtual().inheritInheritableThreadLocals(false).name("staged-discard")
                .start(() -> withFiles.forEach(ConversationQueue::discardStaged));
    }

    /** Drops the conversation's in-memory state as a restart does, its owner and pending messages included; tests only. */
    public static void forgetForTest(Long conversationId) {
        queues.remove(conversationId);
    }

    /**
     * Runs {@code body} once, under the lock of the conversation's state, made when it has none, and returns what it
     * returns. {@link #evictIdle} and {@link #forgetDeleted} can take that state from the map between the lookup and
     * the lock, so the lookup is made again, onto a fresh state, until the state locked is the one the map holds: no
     * acquire changes a state that no later message, read or Stop would find.
     */
    private static <R> R underLiveLock(Long conversationId, Function<QueueState, R> body) {
        while (true) {
            var state = queues.computeIfAbsent(conversationId, _ -> new QueueState());
            if (BEFORE_LOCK_FOR_TEST.isBound()) BEFORE_LOCK_FOR_TEST.get().run();
            synchronized (state) {
                if (queues.get(conversationId) == state) return body.apply(state);
            }
        }
    }

    /** {@link #underLiveLock} for a read, which makes no state: null when the conversation has none. */
    private static <R> @Nullable R underLiveLockIfAny(Long conversationId, Function<QueueState, R> body) {
        while (true) {
            var state = queues.get(conversationId);
            if (state == null) return null;
            if (BEFORE_READ_LOCK_FOR_TEST.isBound()) BEFORE_READ_LOCK_FOR_TEST.get().run();
            synchronized (state) {
                if (queues.get(conversationId) == state) return body.apply(state);
            }
        }
    }

    /**
     * Run {@code body} with {@code beforeLock} run by each acquire it makes, once the acquire has its state from the
     * map and before it locks it, so a test can land an idle sweep in between.
     */
    public static <T> T callWithBeforeLockHookForTest(Runnable beforeLock, Supplier<T> body) {
        return ScopedValue.where(BEFORE_LOCK_FOR_TEST, beforeLock).call(body::get);
    }

    /**
     * Run {@code body} with {@code beforeLock} run in each {@link #holds} it makes, every time the read has taken the
     * conversation's state from the map and not yet locked it, so a test can land an idle sweep in between.
     */
    public static <T> T callWithReadHookForTest(Runnable beforeLock, Supplier<T> body) {
        return ScopedValue.where(BEFORE_READ_LOCK_FOR_TEST, beforeLock).call(body::get);
    }

    /**
     * Run {@code body} with {@code beforeLock} given each conversation whose state a sweep it makes has read, before
     * the sweep locks that state, so a test can land a delete and an acquire in between.
     */
    public static <T> T callWithSweepHookForTest(Consumer<Long> beforeLock, Supplier<T> body) {
        return ScopedValue.where(BEFORE_SWEEP_LOCK_FOR_TEST, beforeLock).call(body::get);
    }

    /**
     * Announce a change the caller made under the state lock (the conversation taken or given up, or a message queued),
     * only once it has let the lock go, since the bus's own listeners run on this thread: {@link
     * NotificationBus#BUS_CONVERSATION_BUSY}, which the outline's listener, the Conversations page and a chat's Side list
     * read, and the conversation stream's queue cue, on which every tab open on the conversation reads its queue again.
     * Neither waits on a client: every turn takes and gives up its conversation, and its thread must not wait on an SSE
     * client. Neither throws, so a caller always reaches the release of what it acquired.
     */
    private static void announceBusy(Long conversationId, boolean busy) {
        NotificationBus.publishDetached(NotificationBus.BUS_CONVERSATION_BUSY,
                Map.of("conversationId", conversationId, "busy", busy));
        ConversationTurnStream.queueChanged(conversationId);
    }

    public static List<Long> pendingIdsOf(List<QueuedMessage> messages) {
        return messages.stream().map(QueuedMessage::pendingId).filter(Objects::nonNull).toList();
    }

    private static List<Long> waitingPendingIds(Collection<Waiting> waiting) {
        return waiting.stream().map(w -> w.message.pendingId()).filter(Objects::nonNull).toList();
    }

    /** Under the state lock: every waiting message leaves the queue unrun, with the rows that would run it again. */
    private static List<Waiting> dropAll(QueueState state) {
        var dropped = List.copyOf(state.pending);
        discardPending(waitingPendingIds(dropped));
        state.pending.clear();
        noteIfEmpty(state);
        return dropped;
    }

    private static volatile boolean discardsFailForTest;

    /**
     * Test seam: whether each {@link #discardPending} fails inside the database ahead of its delete, as when the
     * database cannot be written. Process-wide, so it reaches a delete made on a thread of its own.
     */
    public static void failDiscardsForTest(boolean fail) {
        discardsFailForTest = fail;
    }

    /**
     * Delete the rows of messages that will never run, so a restart cannot resurrect them. A failure is
     * logged, not thrown: the message is already gone from the queue. In a transaction of its own, so a failed delete
     * never dooms a caller's, such as the turn whose request row a stop refused (JF-1094); a caller must not have
     * written these rows in its own transaction, or the delete waits on their lock for H2's lock timeout, under the
     * queue's state lock where the caller holds it.
     */
    public static void discardPending(Collection<Long> pendingIds) {
        if (pendingIds.isEmpty()) return;
        try {
            Tx.inOwnTransaction(() -> {
                if (discardsFailForTest) {
                    JPA.em().createNativeQuery("SELECT * FROM pending_inbound_undeletable_in_test").getResultList();
                }
                PendingInbound.deleteByIds(pendingIds);
            });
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
                row.senderId, row.senderName, null, null,
                row.messageKind == null ? null : new Message.Kind(row.messageKind, row.metadata));
    }

    /**
     * One conversation's stored rows as the line they were (JF-228 D5): in the order the Queue panel last left them,
     * then any queued since in arrival order, each with its pause.
     */
    public static List<Restored> restoreLine(List<PendingInbound> rows) {
        return rows.stream()
                .sorted(Comparator.comparingInt((PendingInbound r) -> r.queueOrder == null ? Integer.MAX_VALUE : r.queueOrder)
                        .thenComparing(r -> r.id))
                .map(r -> new Restored(restore(r), r.paused, r.createdAt))
                .toList();
    }

    /** Each stored request's place and pause as {@link #takeLine} found them; {@code taken} orders the takes. */
    private record LineStore(long taken, Map<Long, PendingInbound.LinePlace> places) {}

    /** Under the state lock: the line to {@link #storeLine} once the lock is let go; null when none of it is stored. */
    private static @Nullable LineStore takeLine(QueueState state) {
        var places = new HashMap<Long, PendingInbound.LinePlace>();
        int order = 0;
        for (var waiting : state.pending) {
            var id = waiting.message.pendingId();
            if (id != null) places.put(id, new PendingInbound.LinePlace(order, waiting.paused));
            order++;
        }
        return places.isEmpty() ? null : new LineStore(state.linesTaken.incrementAndGet(), places);
    }

    /**
     * Store each request's place and pause, so a restart keeps both (JF-228 D5). Never under the state lock, which a
     * row-lock wait here would hold for H2's lock timeout against the conversation's Stop, sends and reads; and after
     * the start, stop or cue its write was for, since only a restart reads what it stores. A line taken after this one
     * holds the whole line as it stands, so this one is skipped once another was taken.
     */
    private static void storeLine(Long conversationId, QueueState state, @Nullable LineStore line) {
        if (line == null) return;
        synchronized (state.lineStores) {
            if (line.taken() != state.linesTaken.get()) return;
            try {
                Tx.run(() -> PendingInbound.storeLine(line.places()));
            } catch (RuntimeException e) {
                EventLogger.warn(QUEUE, "Queue order of conversation %d not stored; a restart restores the order before: %s"
                        .formatted(conversationId, e.getMessage()));
            }
        }
    }

    /** The operator's Chat send into a web conversation, whose Queue panel lets them choose what goes instead (D6). */
    private static boolean refusedWhenFull(String conversationChannel, QueuedMessage message) {
        return ChannelType.WEB.value.equals(conversationChannel) && ChannelType.WEB.value.equals(message.channelType())
                && !message.skipUserAppend();
    }

    private static boolean isStored(QueuedMessage message) {
        return message.pendingId() == null && !message.skipUserAppend() && message.agent().id != null
                && STORED_CHANNELS.contains(message.channelType());
    }

    private static Long insertPending(Long conversationId, QueuedMessage message) {
        // A caller's transaction commits after the lock is released, when a drain may already have run the message.
        return Tx.inOwnTransaction(() -> {
            var row = new PendingInbound();
            row.conversation = JPA.em().getReference(Conversation.class, conversationId);
            row.agent = JPA.em().getReference(Agent.class, message.agent().id);
            row.channelType = message.channelType();
            row.peerId = message.peerId();
            row.senderId = message.senderId();
            row.senderName = message.senderName();
            row.text = message.text();
            row.attachments = message.attachments().isEmpty() ? null : GsonHolder.GSON.toJson(message.attachments());
            if (message.kind() != null) {
                row.messageKind = message.kind().messageKind();
                row.metadata = message.kind().metadata();
            }
            row.save();
            return row.id;
        });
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
        IntStream.range(0, messages.size())
                .forEach(i -> sb.append("\n---\nMessage %d:\n%s\n".formatted(i + 1, messages.get(i).text())));
        return sb.toString();
    }

    /**
     * A message waiting in a conversation's queue, as the chat page shows it.
     *
     * @param id              what the Queue panel names it by (JF-228)
     * @param attachmentNames each attachment's original file name, or its kind when it came without one
     * @param position        its place in line, 1 for the next to run, paused requests counted where they stand
     * @param paused          skipped until resumed
     * @param queuedAt        when it was sent, ISO-8601
     * @param batch           on a Telegram, Slack or WhatsApp conversation, the turn that answers it, 1 for the next to
     *                        run: the messages that share one are answered together, as one reply (JF-690); null on any
     *                        other conversation, where each runs as its own
     * @param fromChat        the operator sent it from Chat ({@link QueuedMessage#fromChat})
     * @param senderName      on a message a sender sent, their display name as the channel sent it (JF-889); null when
     *                        the channel sent none, and on one sent from Chat
     * @param steer           {@code redirect} or {@code ask} while it waits to join the running turn at that turn's
     *                        next model call, {@code missed} once the turn has saved its reply and makes no further
     *                        call, so it runs as its own turn (JF-205 D17); null when not steered into the running turn
     * @param steerRefusal    {@code attachments} or {@code not_yours} when a Steer into the running turn would be
     *                        refused (D16, F20); null when it would be taken, or nothing runs
     * @param messageKind     the kind its row is saved with, as a side conversation's included answer's is, so the
     *                        transcript draws it waiting as it draws the row (JF-692 M1-64); null for a plain request
     * @param metadata        the metadata object its row is saved with beside {@code messageKind}
     */
    public record PendingView(long id, String text, List<String> attachmentNames, int position, boolean paused,
                              String queuedAt, @Nullable Integer batch, boolean fromChat, @Nullable String senderName,
                              @Nullable String steer, @Nullable String steerRefusal, @Nullable String messageKind,
                              @Nullable JsonElement metadata) {}

    /**
     * The request the running turn answers, as the Queue panel marks it (JF-228).
     *
     * @param turn      the turn's id, which Run now names (JF-226)
     * @param text      the request; null when the turn runs a subagent's result, which is no one's request
     * @param startedAt when the turn took the conversation, ISO-8601
     * @param startedBy what started the background work whose result the turn runs (JF-205, M1-13); null for a request
     */
    public record RunningView(long turn, @Nullable String text, List<String> attachmentNames, String startedAt,
                              BackgroundCompletion.@Nullable Origin startedBy) {}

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
     * @param clears         how many removals ({@code /queue clear}, the Queue panel's Cancel and Clear all, a voice
     *                       barge-in over a waiting utterance) have dropped a message from this queue, so a reader can
     *                       tell a shorter list that one left from one a hand-over left
     * @param running        the request the running turn answers; null while no turn runs
     * @param limit          how many requests may wait ({@link #MAX_QUEUE_SIZE})
     * @param answered       the requests answered here, newest first (JF-689 D4)
     * @param answeredClearsInMs how long until they clear, once nothing runs or waits; null while something does. A
     *                       span rather than an instant, so a reader whose clock runs ahead still waits it out.
     */
    public record Snapshot(boolean busy, int queueSize, boolean stoppable, boolean stopDropsQueue,
                           List<PendingView> pending, int clears, @Nullable RunningView running, int limit,
                           List<AnsweredView> answered, @Nullable Long answeredClearsInMs) {}

    /** A request answered in this conversation, as its Queue panel shows it grayed out (JF-689). */
    public record AnsweredView(long id, String text, List<String> attachmentNames, String answeredAt) {}

    public static Snapshot snapshot(Long conversationId, @Nullable String channelType) {
        var state = queues.get(conversationId);
        if (state == null) {
            return new Snapshot(false, 0, false, stopDropsQueue(channelType), List.of(), 0, null, MAX_QUEUE_SIZE,
                    List.of(), null);
        }
        boolean batches = channelType != null && EXTERNAL_CHANNELS.contains(channelType);
        // Only Chat's own conversations offer Steer (JF-205): elsewhere the waiting messages are their senders'.
        boolean web = ChannelType.WEB.value.equals(channelType);
        Snapshot snapshot;
        @Nullable Long notice = null;
        synchronized (state) {
            var views = pendingViews(state, web, batches);
            @Nullable RunningView running = null;
            var owner = state.ownerMessage;
            if (state.processing && state.ownerCancel != null && owner != null && state.ownerStartedAt != null) {
                running = new RunningView(state.ownerTurn, owner.skipUserAppend() ? null : owner.text(),
                        owner.attachmentNames(), state.ownerStartedAt.toString(), null);
                notice = owner.notice();
            }
            expireAnswered(state);
            @Nullable Long answeredClearsInMs = null;
            var emptySince = state.emptySince;
            if (!state.processing && state.pending.isEmpty() && emptySince != null) {
                answeredClearsInMs = Duration.between(AppClock.now(), emptySince.plus(ANSWERED_KEPT)).toMillis();
            }
            var answered = state.answered.reversed().stream()
                    .map(a -> new AnsweredView(a.id(), a.text(), a.attachmentNames(), a.answeredAt().toString()))
                    .toList();
            if (answered.isEmpty()) answeredClearsInMs = null;
            snapshot = new Snapshot(state.processing, state.pending.size(), operatorStoppable(state, channelType),
                    stopDropsQueue(channelType), views, state.clears, running, MAX_QUEUE_SIZE, answered,
                    answeredClearsInMs);
        }
        var running = snapshot.running();
        // A database read, so outside the lock a turn's boundary takes (takeSteered).
        if (running == null || notice == null) return snapshot;
        return new Snapshot(snapshot.busy(), snapshot.queueSize(), snapshot.stoppable(), snapshot.stopDropsQueue(),
                snapshot.pending(), snapshot.clears(), new RunningView(running.turn(), running.text(),
                running.attachmentNames(), running.startedAt(), BackgroundCompletion.originOf(notice)),
                snapshot.limit(), snapshot.answered(), snapshot.answeredClearsInMs());
    }

    /** The listed waiting requests as the Queue panel shows them; the caller holds {@code state}'s lock. */
    private static List<PendingView> pendingViews(QueueState state, boolean web, boolean batches) {
        var views = new ArrayList<PendingView>();
        int turn = 0;
        int end = 0;
        for (int at = 0; at < state.pending.size(); at++) {
            if (at == end) {
                turn++;
                end = turnEnd(state.pending, at);
            }
            var waiting = state.pending.get(at);
            if (!waiting.listed()) continue;
            var message = waiting.message;
            var refusal = web ? state.steerRefusal(waiting) : null;
            var kind = message.kind();
            views.add(new PendingView(waiting.id, message.text(), message.attachmentNames(), at + 1,
                    waiting.paused, waiting.queuedAt.toString(), batches ? turn : null, message.fromChat(),
                    message.fromChat() ? null : message.senderName(), state.steerWire(waiting),
                    refusal == null ? null : refusal.wire,
                    kind == null ? null : kind.messageKind(),
                    kind == null || kind.metadata() == null ? null : JsonParser.parseString(kind.metadata())));
        }
        return views;
    }

    /**
     * Remove answered (JF-689 D4, D8): the answered requests leave the Queue panel at once.
     *
     * @return how many left
     */
    public static int removeAnswered(Long conversationId) {
        var state = queues.get(conversationId);
        if (state == null) return 0;
        int removed;
        boolean busy;
        synchronized (state) {
            removed = state.answered.size();
            state.answered.clear();
            busy = state.processing;
        }
        if (removed > 0) announceBusy(conversationId, busy);
        return removed;
    }

    /** Has every tab open on the conversation read its queue again, for a change kept outside the line (JF-689). */
    public static void cueReread(Long conversationId) {
        announceBusy(conversationId, isBusy(conversationId));
    }

    /**
     * Whether {@link #MAX_QUEUE_SIZE} requests already wait in {@code conversationId}, as {@link #queueAgain} refuses one
     * more at. The line can fill once this answers, so that refusal still decides.
     */
    public static boolean isFull(Long conversationId) {
        var state = queues.get(conversationId);
        if (state == null) return false;
        synchronized (state) {
            return state.listedCount() >= MAX_QUEUE_SIZE;
        }
    }

    /**
     * Queue again (JF-689 D1), and a side conversation's Include (JF-692): {@code message}, a request a stop listed as
     * interrupted or a side's answer, goes to the end of the line, unpaused, and starts at once when nothing runs.
     * Refused at {@link #MAX_QUEUE_SIZE}, as a Chat send is (D6).
     *
     * @param take takes it off the Interrupted list, checks a side's answer is still its latest, or takes an included
     *             answer's rows out of the transcript, under the lock and before it waits, so a failure or a crash
     *             never leaves it both listed and waiting: a second Queue again would run it twice, and a Dismiss would
     *             delete the staged files it waits with. False, and nothing is queued, when it is no longer listed, no
     *             longer the side's latest, or could not be taken off.
     * @return {@code FULL} at the limit, {@code GONE} when {@code take} was false, else {@code QUEUED} or {@code STARTED}
     */
    public static InterruptedRequests.Requeue queueAgain(Long conversationId, QueuedMessage message, BooleanSupplier take) {
        var decided = underLiveLock(conversationId, state -> {
            if (state.listedCount() >= MAX_QUEUE_SIZE) return Requeued.REFUSED_FULL;
            if (!take.getAsBoolean()) return Requeued.REFUSED_GONE;
            // No lastActivityMs stamp: evictIdle never takes a state with a request waiting or running.
            var storeFailure = addWaiting(state, conversationId, message);
            return new Requeued(storeFailure, startIdle(state), state.processing, null);
        });
        var refused = decided.refused();
        if (refused != null) return refused;
        var storeFailure = decided.storeFailure();
        if (storeFailure != null) {
            EventLogger.warn(QUEUE, message.agent().name, message.channelType(),
                    "Request queued again in conversation %d not stored; a restart drops it: %s"
                            .formatted(conversationId, storeFailure.getMessage()));
        }
        afterChange(conversationId, decided.busy(), decided.handed());
        return decided.handed().messages().isEmpty()
                ? InterruptedRequests.Requeue.QUEUED : InterruptedRequests.Requeue.STARTED;
    }

    /** What {@link #queueAgain} decided under the lock; {@code refused} is null once the request joined the line. */
    private record Requeued(@Nullable RuntimeException storeFailure, Handed handed, boolean busy,
                            InterruptedRequests.@Nullable Requeue refused) {
        static final Requeued REFUSED_FULL = new Requeued(null, Handed.NONE, false, InterruptedRequests.Requeue.FULL);
        static final Requeued REFUSED_GONE = new Requeued(null, Handed.NONE, false, InterruptedRequests.Requeue.GONE);
    }

    /** A message {@link #waitingLine} lists, with the pause Chat's Queue panel gave it (JF-228). */
    public record WaitingRequest(QueuedMessage message, boolean paused) {}

    /**
     * The messages waiting in the queue of {@code conversationId}, in the order they run, as {@code /queue} lists them
     * (JF-227): those {@code peerId} sent on {@code channelType}, or with a null {@code channelType} every sender's, as
     * Chat's {@code /queue} lists them. A subagent result waiting to wake the agent is no sender's message, so it is
     * left out. Given {@code ownMessageOnly}, only the messages that member sent (JF-237): in a group chat
     * {@code peerId} names the chat, so the sender is what makes a message theirs, and a message with no sender
     * recorded is no member's.
     */
    public static List<WaitingRequest> waitingLine(Long conversationId, @Nullable String channelType,
                                                   @Nullable String peerId, @Nullable OwnMessageOnly ownMessageOnly) {
        var state = queues.get(conversationId);
        if (state == null) return List.of();
        synchronized (state) {
            return state.pending.stream()
                    .filter(w -> isWaitingFrom(w.message, channelType, peerId, ownMessageOnly))
                    .map(w -> new WaitingRequest(w.message, w.paused))
                    .toList();
        }
    }

    /**
     * {@code /queue clear} (JF-227): drop the {@link #waitingLine} messages, and the rows that would run them again after a
     * restart. The running turn carries on, and a subagent result waiting behind it keeps its place, as does every
     * other sender's message.
     *
     * @return how many messages were dropped
     */
    public static int clearWaiting(Long conversationId, @Nullable String channelType, @Nullable String peerId) {
        return clearWaiting(conversationId, channelType, peerId, null);
    }

    /** {@link #clearWaiting(Long, String, String)} of one member's messages only, as {@link #waitingLine} lists them. */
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
    private static List<Waiting> dropMatching(Long conversationId, Predicate<QueuedMessage> drop) {
        var state = queues.get(conversationId);
        if (state == null) return List.of();
        List<Waiting> dropped;
        boolean busy;
        synchronized (state) {
            dropped = state.pending.stream().filter(w -> drop.test(w.message)).toList();
            if (dropped.isEmpty()) return dropped;
            state.pending.removeAll(dropped);
            state.clears++;
            discardPending(waitingPendingIds(dropped));
            busy = state.processing;
            noteIfEmpty(state);
        }
        dropWaiters(conversationId, dropped);
        // Every tab open on the conversation reads the queue again; paused requests may wait with no turn running.
        announceBusy(conversationId, busy);
        return dropped;
    }

    /** Whether the message whose {@link Waiter} runs on {@code flag} still waits in {@code conversationId}'s queue. */
    public static boolean isWaiting(Long conversationId, AtomicBoolean flag) {
        var state = queues.get(conversationId);
        if (state == null) return false;
        synchronized (state) {
            return state.pending.stream().anyMatch(w -> waitsOn(w.message, flag));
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

    /**
     * Outside the state lock: {@link #endUnrun} for messages a stop, a clear or an overflow took out of the line, and
     * the files staged for them deleted.
     */
    private static void dropWaiters(Long conversationId, Collection<Waiting> dropped) {
        endUnrun(conversationId, dropped, true);
        dropped.forEach(waiting -> discardStaged(waiting.message));
        var kinds = new ArrayList<Message.@Nullable Kind>();
        dropped.forEach(waiting -> kinds.add(waiting.message.kind()));
        SideConversations.takenOut(conversationId, kinds);
    }

    /**
     * Whether {@code conversationId}'s line holds a request whose kind {@code copy} matches: waiting, the running turn's
     * before its row is saved, or a stopped turn's whose row is still being written; else what {@code saved} finds among
     * the rows a request becomes. {@code saved} runs under the line's lock, so a request on its way between the line and
     * a row is seen in one place or the other. Never call it holding a line's lock.
     */
    public static boolean holds(Long conversationId, Predicate<Message.@Nullable Kind> copy, BooleanSupplier saved) {
        var held = underLiveLockIfAny(conversationId, state -> holdsIn(state, copy, saved));
        if (held != null) return held;
        // A read makes no line, which only evictIdle would take away. One made while the rows were read may have
        // taken a copy from them, as Queue again takes an Interrupted entry, so it is read once it exists.
        if (saved.getAsBoolean()) return true;
        held = underLiveLockIfAny(conversationId, state -> holdsIn(state, copy, saved));
        return held != null && held;
    }

    /** Under {@code state}'s lock: {@link #holds}'s answer for a conversation that has a line. */
    private static boolean holdsIn(QueueState state, Predicate<Message.@Nullable Kind> copy, BooleanSupplier saved) {
        if (state.pending.stream().anyMatch(waiting -> copy.test(waiting.message.kind()))) return true;
        var owner = state.ownerMessage;
        if (state.ownerRequestPending && owner != null && copy.test(owner.kind())) return true;
        var writing = state.markerOwedRequest;
        if (writing != null && copy.test(writing.kind())) return true;
        return saved.getAsBoolean();
    }

    /**
     * Outside the state lock: each {@link Waiter} on a message that will never run learns its turn ended, its cancel
     * flag set first when {@code canceled}, and the notice a wake was to read is
     * {@link BackgroundCompletion#release released}.
     */
    private static void endUnrun(Long conversationId, Collection<Waiting> unrun, boolean canceled) {
        for (var waiting : unrun) {
            var message = waiting.message;
            var waiter = message.waiter();
            if (waiter != null) {
                if (canceled) waiter.dropped();
                else waiter.ended();
            }
            var notice = message.notice();
            if (notice != null) BackgroundCompletion.release(conversationId, notice);
        }
    }

    /** Outside the state lock: only a message's own turn moves its staged files, so one that never runs deletes them. */
    public static void discardStaged(QueuedMessage message) {
        discardStaged(message.agent().name, message.channelType(), message.attachments());
    }

    /**
     * Outside the state lock: {@code attachments}, staged for a message that will never run, whether or not it reached
     * the queue (JF-891). What cannot be deleted is logged, since the message ends either way.
     */
    public static void discardStaged(String agentName, String channelType, List<AttachmentService.Input> attachments) {
        if (attachments.isEmpty()) return;
        try {
            AttachmentService.discardStaged(agentName, attachments);
        } catch (IOException | RuntimeException e) {
            EventLogger.warn(QUEUE, agentName, channelType,
                    "Could not delete the staged files of a message that will not run: " + e.getMessage());
        }
    }

    /** Take the wake queued to read {@code notice} out of the queue unrun: its agent read the notice another way. */
    public static void withdrawWake(Long conversationId, Long notice) {
        var state = queues.get(conversationId);
        if (state == null) return;
        boolean removed;
        boolean busy;
        synchronized (state) {
            removed = state.pending.removeIf(w -> notice.equals(w.message.notice()));
            busy = state.processing;
            if (removed) noteIfEmpty(state);
        }
        if (removed) announceBusy(conversationId, busy);
    }

    /** {@link PendingView#steer} of a request whose turn saved its reply before taking it. */
    static final String STEER_MISSED = "missed";

    /**
     * The two ways the operator steers a waiting request into the running turn (JF-205 D16): a Redirect joins as written,
     * an Ask inside {@link #ASK_FRAMING} (D14). Its USER row carries {@link #messageKind}, so the transcript shows the
     * form and the operator's own words while the model reads what it was sent (D15).
     */
    public enum SteerForm {
        REDIRECT("redirect", "steer_redirect"),
        ASK("ask", "steer_ask");

        public final String wire;
        public final String messageKind;

        SteerForm(String wire, String messageKind) {
            this.wire = wire;
            this.messageKind = messageKind;
        }

        public static @Nullable SteerForm of(@Nullable String wire) {
            return Arrays.stream(values()).filter(form -> form.wire.equals(wire)).findFirst().orElse(null);
        }

        /** The form a row of {@code messageKind} was steered with; null for a row no one steered. */
        public static @Nullable SteerForm ofKind(@Nullable String messageKind) {
            return Arrays.stream(values()).filter(form -> form.messageKind.equals(messageKind)).findFirst().orElse(null);
        }

        /** What the model is sent, and the row saves. */
        public String content(String text) {
            return this == ASK ? ASK_FRAMING.formatted(text) : text;
        }
    }

    /** Saved in each Ask's USER row, which later turns replay, so a new wording reaches only the Asks steered after it. */
    static final String ASK_FRAMING = """
            The operator asked this while you were working. Answer it, then carry on with the task you were doing \
            from where you left off, without restarting, changing or dropping it.

            Question: %s""";

    /** Why a waiting request cannot join the running turn (JF-205). */
    public enum SteerRefusal {
        /** Files cannot join a turn whose request is already built (D16). */
        ATTACHMENTS("attachments"),
        /** The turn answers no request of the operator's, or one whose trust differs from this one's (F20). */
        NOT_YOURS("not_yours");

        public final String wire;

        SteerRefusal(String wire) {
            this.wire = wire;
        }
    }

    /** What a Steer found (JF-205). */
    public enum SteerResult {
        /** It joins the turn at that turn's next model call. */
        MARKED,
        /** The turn has saved its reply and makes no further model call, so it runs as its own turn (D17). */
        MISSED,
        /** It no longer waits. Nothing changed. */
        GONE,
        /** No turn runs, it is stopping, or another than the one named runs. Nothing changed. */
        NO_TURN,
        ATTACHMENTS,
        NOT_YOURS
    }

    /**
     * A request a turn took at a model boundary, with what its USER row needs (JF-205).
     *
     * @param kind the kind it waited with, as a side conversation's included answer does (JF-692); null for a plain
     *             request
     */
    public record Steered(String text, SteerForm form, Instant queuedAt, @Nullable Long pendingId,
                          Message.@Nullable Kind kind) {
        public Steered(String text, SteerForm form, Instant queuedAt, @Nullable Long pendingId) {
            this(text, form, queuedAt, pendingId, null);
        }
    }

    /**
     * Steer one waiting request into the running turn (JF-205): it joins that turn as a user message after the turn's
     * current tool round, before its next model call ({@link #takeSteered}), and never enters a call or a reply under
     * way. Its pause is cleared, since a steer that misses runs it as its own turn, and pausing it again withdraws the
     * steer (JF-228: a paused request is skipped by every hand-over). Steering again changes the form. A turn other than
     * {@code turn} running now is {@link SteerResult#NOT_YOURS} when it would refuse the request on trust (F20), else
     * {@link SteerResult#NO_TURN}.
     *
     * @param turn the {@link #ownerTurn id} of the turn the page showed running; null steers into whatever runs
     */
    public static SteerResult steer(Long conversationId, long itemId, SteerForm form, @Nullable Long turn) {
        var state = queues.get(conversationId);
        if (state == null) return SteerResult.GONE;
        SteerResult result;
        @Nullable LineStore line = null;
        synchronized (state) {
            var waiting = state.find(itemId);
            if (waiting == null || !waiting.listed()) return SteerResult.GONE;
            // A stopping turn takes nothing more at a boundary (takeSteered), so a steer into it could never join.
            if (!state.processing || state.ownerCancel == null || state.ownerMessage == null
                    || state.ownerCancel.get()) {
                return SteerResult.NO_TURN;
            }
            var refusal = state.steerRefusal(waiting);
            if (turn != null && turn != state.ownerTurn) {
                // F20: the reply the page showed ended and one that would refuse the request runs now; nothing is lost.
                return refusal == SteerRefusal.NOT_YOURS ? SteerResult.NOT_YOURS : SteerResult.NO_TURN;
            }
            if (refusal == SteerRefusal.ATTACHMENTS) return SteerResult.ATTACHMENTS;
            if (refusal == SteerRefusal.NOT_YOURS) return SteerResult.NOT_YOURS;
            waiting.steer = form;
            waiting.steerTurn = state.ownerTurn;
            if (waiting.paused) {
                waiting.paused = false;
                line = takeLine(state);
            }
            result = state.ownerReplySaved ? SteerResult.MISSED : SteerResult.MARKED;
        }
        announceBusy(conversationId, true);
        storeLine(conversationId, state, line);
        return result;
    }

    /**
     * At a model boundary of the turn whose cancel flag is {@code turnFlag}, once a tool round's results are in: take
     * the requests steered into it, which {@code write} saves as USER rows, and return them in line order for the
     * turn's next call. Under the lock a {@link #stop} takes, so a stop lands either before the take, and they stay
     * in line, or after the rows are saved. Reads nothing from the database when none is steered.
     *
     * @param write saves the rows; false, or a throw, leaves every request waiting as it was
     */
    public static List<Steered> takeSteered(Long conversationId, AtomicBoolean turnFlag,
                                            Predicate<List<Steered>> write) {
        var state = queues.get(conversationId);
        if (state == null) return List.of();
        List<Steered> taken;
        @Nullable LineStore line;
        synchronized (state) {
            if (!state.processing || state.ownerCancel != turnFlag || turnFlag.get() || state.ownerReplySaved) {
                return List.of();
            }
            var joining = state.pending.stream().filter(w -> w.listed() && !w.paused && state.steerOf(w) != null)
                    .toList();
            if (joining.isEmpty()) return List.of();
            taken = joining.stream().map(w -> new Steered(w.message.text(), Objects.requireNonNull(w.steer),
                    w.queuedAt, w.message.pendingId(), w.message.kind())).toList();
            boolean written;
            try {
                written = write.test(taken);
            } catch (RuntimeException e) {
                EventLogger.warn(QUEUE, "Steered request(s) of conversation %d not saved; they wait in line: %s"
                        .formatted(conversationId, e.getMessage()));
                written = false;
            }
            if (!written) return List.of();
            state.pending.removeAll(joining);
            state.steeredIn.removeIf(t -> t.turn() != state.ownerTurn);
            for (var w : joining) state.steeredIn.add(new TakenSteer(state.ownerTurn, w.message));
            // Gone for good, as a clear's are: the reader must not hold its list for a turn that will never start.
            state.clears++;
            noteIfEmpty(state);
            line = takeLine(state);
        }
        announceBusy(conversationId, true);
        storeLine(conversationId, state, line);
        return taken;
    }

    /** What a Queue panel action on one waiting request found (JF-228). */
    public enum ItemChange {
        DONE,
        /** It no longer waits: it already ran or was canceled. Nothing changed. */
        GONE,
        /**
         * A move named another line than the one waiting now: a turn took its first request, or another write changed it.
         * Nothing changed.
         */
        LINE_CHANGED,
        /** A channel sender's message, which is theirs and not the operator's to cancel. Nothing changed. */
        NOT_FROM_CHAT
    }

    /** What Run now did (JF-228 Decided 3, D7). */
    public enum RunNow {
        /** The turn it named was stopped, and the request runs in its place. */
        STOPPED,
        /** It runs next: the turn it named had already ended, or none was named. */
        PROMOTED,
        /** Nothing ran, so it started at once. */
        STARTED,
        /** It no longer waits. Nothing changed. */
        GONE
    }

    /** A turn {@link #startIdle} gave the conversation to, which the caller runs once it has let the lock go. */
    private record Handed(long generation, List<QueuedMessage> messages) {
        static final Handed NONE = new Handed(0, List.of());
    }

    /** Under the state lock, with no turn owning the conversation: hand it to the first unpaused request, if any. */
    private static Handed startIdle(QueueState state) {
        if (state.processing || !state.hasRunnable()) return Handed.NONE;
        noteBusy(state);
        // No lastActivityMs stamp: evictIdle never takes a processing state, and the drain that ends this turn stamps it.
        state.processing = true;
        state.generation = GENERATIONS.incrementAndGet();
        return new Handed(state.generation, handOver(state));
    }

    /**
     * After the lock: have every tab open on the conversation read its queue again, then run what was handed. In that
     * order, as {@link #tryAcquireOwnership} does, so the run's own release, announced on its thread, comes last.
     */
    private static void afterChange(Long conversationId, boolean busy, Handed handed) {
        announceBusy(conversationId, busy || !handed.messages().isEmpty());
        if (!handed.messages().isEmpty()) QueueDrainOrchestrator.runOwned(conversationId, handed.generation(), handed.messages());
    }

    /**
     * Pause or resume one waiting request (JF-228 Decided 6): a paused one is skipped, and a resumed one runs from the
     * place it kept, at once when nothing runs. The pause is stored with its row, so a restart keeps it (D5).
     */
    public static ItemChange setPaused(Long conversationId, long itemId, boolean paused) {
        var state = queues.get(conversationId);
        if (state == null) return ItemChange.GONE;
        Handed handed;
        boolean busy;
        LineStore line;
        synchronized (state) {
            var waiting = state.find(itemId);
            if (waiting == null || !waiting.listed()) return ItemChange.GONE;
            waiting.paused = paused;
            if (paused) waiting.steer = null;
            line = takeLine(state);
            handed = paused ? Handed.NONE : startIdle(state);
            busy = state.processing;
        }
        afterChange(conversationId, busy, handed);
        storeLine(conversationId, state, line);
        return ItemChange.DONE;
    }

    /**
     * Pause or resume every waiting request (Pause all, Resume all).
     *
     * @return how many changed
     */
    public static int setAllPaused(Long conversationId, boolean paused) {
        var state = queues.get(conversationId);
        if (state == null) return 0;
        Handed handed;
        boolean busy;
        LineStore line;
        int changed = 0;
        synchronized (state) {
            for (var waiting : state.pending) {
                if (waiting.listed() && waiting.paused != paused) {
                    waiting.paused = paused;
                    if (paused) waiting.steer = null;
                    changed++;
                }
            }
            if (changed == 0) return 0;
            line = takeLine(state);
            handed = paused ? Handed.NONE : startIdle(state);
            busy = state.processing;
        }
        afterChange(conversationId, busy, handed);
        storeLine(conversationId, state, line);
        return changed;
    }

    /**
     * Move one waiting request to place {@code to} among the listed ones (drag-and-drop, the Move menu, Alt+arrows).
     * A yield resume's announce keeps its own place. Refused unless {@code seen}, the listed ids in order, is the line
     * waiting now, so a move made against a line that changed since the page read it moves nothing.
     *
     * @param to 0-based
     * @throws IllegalArgumentException when {@code to} is outside the line {@code seen} names
     */
    public static ItemChange move(Long conversationId, long itemId, int to, List<Long> seen) {
        var state = queues.get(conversationId);
        if (state == null) return ItemChange.GONE;
        boolean busy;
        LineStore stored;
        synchronized (state) {
            var waiting = state.find(itemId);
            if (waiting == null || !waiting.listed()) return ItemChange.GONE;
            var line = new ArrayList<>(state.pending.stream().filter(Waiting::listed).toList());
            if (!line.stream().map(w -> w.id).toList().equals(seen)) return ItemChange.LINE_CHANGED;
            if (to < 0 || to >= line.size()) {
                throw new IllegalArgumentException("to must be from 0 to " + (line.size() - 1));
            }
            line.remove(waiting);
            line.add(to, waiting);
            var next = line.iterator();
            IntStream.range(0, state.pending.size()).forEach(i -> {
                if (state.pending.get(i).listed()) state.pending.set(i, next.next());
            });
            stored = takeLine(state);
            busy = state.processing;
        }
        announceBusy(conversationId, busy);
        storeLine(conversationId, state, stored);
        return ItemChange.DONE;
    }

    /**
     * Cancel one waiting request (JF-228 Decided 8): it leaves the line and its stored row goes, so a restart cannot run
     * it. The running reply carries on.
     */
    public static ItemChange cancel(Long conversationId, long itemId) {
        return cancel(conversationId, itemId, false);
    }

    /**
     * Cancel on a Telegram, Slack or WhatsApp conversation (JF-690, M1 D11): the operator's own message from Chat goes
     * as {@link #cancel(Long, long)} takes it; a sender's message stays, {@link ItemChange#NOT_FROM_CHAT}.
     */
    public static ItemChange cancelFromChat(Long conversationId, long itemId) {
        return cancel(conversationId, itemId, true);
    }

    private static ItemChange cancel(Long conversationId, long itemId, boolean onlyFromChat) {
        var state = queues.get(conversationId);
        if (state == null) return ItemChange.GONE;
        boolean busy;
        Waiting waiting;
        synchronized (state) {
            waiting = state.find(itemId);
            if (waiting == null || !waiting.listed()) return ItemChange.GONE;
            if (onlyFromChat && !waiting.message.fromChat()) return ItemChange.NOT_FROM_CHAT;
            state.pending.remove(waiting);
            state.clears++;
            discardPending(waitingPendingIds(List.of(waiting)));
            busy = state.processing;
            noteIfEmpty(state);
        }
        dropWaiters(conversationId, List.of(waiting));
        announceBusy(conversationId, busy);
        return ItemChange.DONE;
    }

    /**
     * Run now (JF-228 Decided 3, D7, Notes 1): the request goes to the front of the line, its pause cleared, and the
     * turn named {@code turn} is stopped as the operator's Stop stops it, so the request runs next; the rest keep their
     * order behind it and nothing is dropped. When that turn has already ended, or none is named, nothing is stopped.
     * When nothing runs, the request starts at once.
     *
     * @param turn the {@link #ownerTurn id} of the turn the page showed running; null stops nothing
     */
    public static RunNow runNow(Long conversationId, @Nullable String channelType, long itemId, @Nullable Long turn) {
        var state = queues.get(conversationId);
        if (state == null) return RunNow.GONE;
        Handed handed;
        boolean stopNamed;
        String agentName;
        LineStore line;
        QueuedMessage request;
        synchronized (state) {
            var waiting = state.find(itemId);
            if (waiting == null || !waiting.listed()) return RunNow.GONE;
            request = waiting.message;
            agentName = waiting.message.agent().name;
            waiting.paused = false;
            state.pending.remove(waiting);
            state.pending.addFirst(waiting);
            line = takeLine(state);
            handed = startIdle(state);
            stopNamed = handed == Handed.NONE && turn != null && state.ownerTurn == turn;
        }
        try {
            if (handed != Handed.NONE) {
                afterChange(conversationId, true, handed);
                return RunNow.STARTED;
            }
            // Outside the lock, as the operator's Stop runs it: the stop hands the conversation to the front request.
            if (stopNamed && stopWhen(conversationId, channelType, s -> operatorStoppable(s, channelType),
                    StopWords.owing(ownedStop(channelType, true)), turn, null, request) == OperatorStop.STOPPED) {
                EventLogger.info(QUEUE, agentName, channelType,
                        "Run now stopped the turn in conversation %d to run a waiting request next".formatted(conversationId));
                return RunNow.STOPPED;
            }
            announceBusy(conversationId, true);
            return RunNow.PROMOTED;
        } finally {
            storeLine(conversationId, state, line);
        }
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

    /** Every conversation {@link #isBusy} is true for, read in one pass. */
    public static Set<Long> busyIds() {
        var ids = new HashSet<Long>();
        queues.forEach((id, state) -> {
            if (state.isProcessing()) ids.add(id);
        });
        return ids;
    }

    /** When the turn now running in {@code conversationId} took it; null while none runs. */
    public static @Nullable Instant runningSince(Long conversationId) {
        var state = queues.get(conversationId);
        if (state == null) return null;
        synchronized (state) {
            return state.processing ? state.ownerStartedAt : null;
        }
    }

    /**
     * Periodic sweep that removes idle {@link QueueState} entries whose
     * {@code lastActivityMs} is older than {@code olderThanMs} ago AND which
     * are quiescent (no pending messages, not processing, no cancellation
     * pending). Called by {@code jobs.ConversationQueueEvictionJob} (JCLAW-286).
     *
     * <p>The per-state check runs under the state's monitor, but an acquire reads
     * its state from the map before it takes that monitor, so this sweep, as
     * {@link #forgetDeleted} can, may remove a state an acquire is about to
     * lock. Every acquire (a message's, a restored line's, a notice hold's and
     * Queue again's) goes through {@link #underLiveLock}, which then locks a
     * fresh state instead, kept until a sweep takes it in turn: none starts a
     * turn on, holds, or queues a message in a state the map has dropped.
     *
     * <p>A state is removed only while the map still holds it: between this
     * sweep reading an entry and locking its state, a delete and an acquire
     * can put a busy state in its place.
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
        for (var entry : queues.entrySet()) {
            var state = entry.getValue();
            if (BEFORE_SWEEP_LOCK_FOR_TEST.isBound()) BEFORE_SWEEP_LOCK_FOR_TEST.get().accept(entry.getKey());
            synchronized (state) {
                if (state.lastActivityMs <= threshold
                        && state.pending.isEmpty()
                        && !state.processing
                        // An idle state whose shared flag is still set, which no path leaves: stop() renews it at once.
                        && !state.cancelled.get()
                        && queues.remove(entry.getKey(), state)) {
                    evicted++;
                }
            }
        }
        return evicted;
    }
}
