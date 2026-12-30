package services;

import agents.TurnFrames;
import com.google.gson.JsonArray;
import org.jspecify.annotations.Nullable;
import utils.AppClock;
import utils.VirtualThreads;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * One broadcaster per conversation (JF-200): every turn the conversation runs publishes its frames here, and every
 * view open on the conversation subscribes ({@code GET /api/conversations/{id}/stream}, JF-201).
 *
 * <p>A frame is the one-line JSON the chat stream sends, numbered under the conversation's lock. Ids come from one
 * process-wide counter, so a conversation's ids only increase, even across its state being dropped while idle. The
 * counter starts at the boot's epoch milliseconds times 1,000, so an id a client kept across a restart is below every
 * id this process issues as long as the clock did not step back past the downtime and the earlier process issued
 * fewer than 1,000 frames a millisecond on average.
 *
 * <p>Each turn carries the queue ownership generation it acquired with. A turn that begins after a newer one already
 * has (an operator stop released its conversation before it began) publishes nothing, so its frames can never end the
 * turn that replaced it.
 *
 * <p>The frames of the turn in progress are kept for a client that opens or reconnects during it. A token or reasoning
 * delta merges into the kept frame before it when that frame is a delta of the same kind (JF-202), up to 64 KiB a
 * frame, so a long reply is kept as a few frames per run of text and a late view can rebuild it; a live subscriber
 * still gets every delta. The turn's {@code init} is kept however long the turn runs; past {@link #MAX_REPLAY_FRAMES} or
 * {@link #MAX_REPLAY_BYTES}, the oldest other frames go. Every conversation's replay together stays within
 * {@link #MAX_TOTAL_REPLAY_BYTES}: a frame that would pass it first evicts the oldest frame any conversation keeps, its
 * newest included, and is not kept when only {@code init}s are left. A client whose last id is no longer kept, because
 * its frame went or merged into a later one, gets a {@code resync} frame where the frames it cannot have went, then the
 * kept frames. A conversation with no turn running and no subscriber holds no state, and a deleted one none at all
 * ({@link #forget}).
 *
 * <p>A publish never waits on a client: it numbers the frame, keeps it and offers it to each subscriber's bounded
 * queue under the lock, and a subscriber whose queue is full is closed and dropped. Each subscriber's frames are
 * written by its own virtual thread, which waits only on its queue and on the socket.
 *
 * <p>A cue ({@link #rowsSaved}, {@link #queueChanged}, {@link #checklistClosed}) tells the views subscribed now that
 * state no turn's frames carry changed, so each reads it again, or takes the list a checklist cue carries. It goes out
 * with no id and is never kept: it moves no client's last id, so a reconnect resumes the turn where it left off, and a
 * view that subscribes later reads that state when it opens.
 */
public final class ConversationTurnStream {

    private ConversationTurnStream() {}

    /** Frames of the turn in progress kept for a reconnecting client, a merged run of deltas counting as one. */
    public static final int MAX_REPLAY_FRAMES = 8_192;
    /** Bytes of the turn in progress kept for a reconnecting client. */
    public static final long MAX_REPLAY_BYTES = 2L * 1024 * 1024;
    /** Bytes every conversation's replay holds together: 32 turns at {@link #MAX_REPLAY_BYTES}. */
    public static final long MAX_TOTAL_REPLAY_BYTES = 64L * 1024 * 1024;
    /** Frames one subscriber may fall behind before it is dropped. */
    public static final int MAX_QUEUED_FRAMES = 4_096;
    /** Bytes one subscriber may fall behind before it is dropped; a single larger frame still goes to an empty queue. */
    public static final long MAX_QUEUED_BYTES = 8L * 1024 * 1024;

    private static final byte[] STOPPED = TurnFrames.json(TurnFrames.stopped());
    private static final byte[] RESYNC = TurnFrames.json(TurnFrames.resync());
    /** Without an id line, so the client's last id still names the last frame it got, and a reconnect resumes there. */
    private static final byte[] CAUGHT_UP = dataOnly(TurnFrames.json(TurnFrames.caughtUp()));
    private static final byte[] ROWS = TurnFrames.json(TurnFrames.rows());
    private static final byte[] QUEUE = TurnFrames.json(TurnFrames.queue());
    /** The id a cue's frame carries, below every id {@link #IDS} issues: it is written with no id line. */
    private static final long UNNUMBERED = 0;

    /**
     * Past this, a run of deltas goes on in a new kept frame of its kind, so a long reply is evicted from its oldest
     * text a frame at a time, and no one frame copied under the lock on a catch-up outgrows it by more than a delta.
     */
    private static final long MAX_MERGED_FRAME_BYTES = 64L * 1024;

    private static final AtomicLong IDS = new AtomicLong(AppClock.now().toEpochMilli() * 1_000L);

    /** What every channel's {@code replayBytes} sums to, and the room a publish has reserved and not yet kept. */
    private static final AtomicLong REPLAY_HELD = new AtomicLong();

    private static final ConcurrentHashMap<Long, Channel> CHANNELS = new ConcurrentHashMap<>();

    private static final CopyOnWriteArrayList<BiConsumer<Long, byte[]>> TERMINAL_OBSERVERS =
            new CopyOnWriteArrayList<>();

    private static final CopyOnWriteArrayList<BiConsumer<Long, byte[]>> FRAME_OBSERVERS = new CopyOnWriteArrayList<>();

    private static final CopyOnWriteArrayList<BiConsumer<Long, byte[]>> CUE_OBSERVERS = new CopyOnWriteArrayList<>();

    /**
     * Where one subscriber's frames go. Each write is one whole event: its {@code data:} line, after an {@code id:}
     * line except for a cue or {@code caught_up}.
     */
    public interface Sink {
        void write(byte[] event);

        void close();
    }

    @SuppressWarnings("java:S6218") // never compared or printed: identity-held in a queue
    private record Frame(long id, byte[] json) {}

    /** What {@link Turn#markCall} saw as a model call began; opaque to its holder. */
    public static final class CallMark {
        private final long lastId;
        private final long subscriptions;
        private final boolean unwatched;
        private final long otherFrames;
        private final int reply;
        private final int reasoning;
        private final boolean firstTokenClaimed;

        private CallMark(long lastId, long subscriptions, boolean unwatched, long otherFrames, int reply,
                         int reasoning, boolean firstTokenClaimed) {
            this.lastId = lastId;
            this.subscriptions = subscriptions;
            this.unwatched = unwatched;
            this.otherFrames = otherFrames;
            this.reply = reply;
            this.reasoning = reasoning;
            this.firstTokenClaimed = firstTokenClaimed;
        }
    }

    private static final Frame POISON = new Frame(-1, new byte[0]);

    /**
     * A frame the replay keeps. A delta keeps its text rather than its JSON, so the later deltas merged into it cost
     * an append, and its JSON is built once per client that catches up; it carries the id of the last delta merged in.
     */
    private static final class Kept {
        long id;
        /** The id it was kept under, before any delta merged into it: its age against other conversations' frames. */
        final long firstId;
        private final byte @Nullable [] json;
        private final TurnFrames.@Nullable Chunk kind;
        private final @Nullable StringBuilder text;
        /** What it counts against {@link #MAX_REPLAY_BYTES}: the length of its JSON. */
        long bytes;

        private Kept(Frame frame, TurnFrames.@Nullable Chunk kind, @Nullable String content) {
            this.id = frame.id();
            this.firstId = frame.id();
            this.json = kind == null ? frame.json() : null;
            this.kind = kind;
            this.text = content == null ? null : new StringBuilder(content);
            this.bytes = frame.json().length;
        }

        boolean takes(TurnFrames.Chunk delta) {
            return kind == delta;
        }

        /** Merge the next delta of its kind, {@code frame} carrying {@code content}; returns the bytes it adds. */
        long merge(Frame frame, String content) {
            Objects.requireNonNull(text).append(content);
            id = frame.id();
            long added = (long) frame.json().length - Objects.requireNonNull(kind).overhead();
            bytes += added;
            return added;
        }

        /** Under the channel's lock: what a catching-up client gets, its text copied as it stands now. */
        Snapshot snapshot() {
            return json != null ? new Snapshot(id, json, null, null)
                    : new Snapshot(id, null, kind, Objects.requireNonNull(text).toString());
        }
    }

    /** A kept frame as a catching-up client gets it; a merged delta's JSON is built on the client's writer, off the lock. */
    @SuppressWarnings("java:S6218") // never compared or printed: written to a client once
    private record Snapshot(long id, byte @Nullable [] json, TurnFrames.@Nullable Chunk kind, @Nullable String text) {
        byte[] bytes() {
            return json != null ? json
                    : TurnFrames.chunk(Objects.requireNonNull(kind), Objects.requireNonNull(text));
        }
    }

    /**
     * Start the turn that acquired {@code conversationId} at queue ownership {@code generation}. A turn still open there
     * is one an operator stop released before it noticed (GH-12): it ends first, as stopped, so its late frames never
     * land inside this one. A turn from an older generation than one already begun is returned ended, publishing nothing.
     */
    public static Turn begin(Long conversationId, long generation) {
        var channel = lockChannel(conversationId);
        List<Subscriber> dropped = List.of();
        Turn turn;
        try {
            turn = new Turn(channel, channel.lastIssued, generation);
            var open = channel.turn;
            if (generation < channel.latestGeneration || (open != null && generation < open.generation)) {
                turn.open = false;
                channel.retireIfIdle();
            } else {
                if (open != null) dropped = open.endLocked(STOPPED);
                channel.latestGeneration = generation;
                channel.turn = turn;
            }
        } finally {
            channel.lock.unlock();
        }
        closeDropped(channel, dropped);
        return turn;
    }

    /**
     * What a turn's own frames showed that no saved row holds (JF-217): the reply text it streamed since its last
     * commit, whose rows hold the text before it, and the reasoning it streamed, which only its reply row would have
     * held.
     *
     * @param openCalls the tools of the round under way but for those known only to read, each named once: a stop
     *                  drops the round, so no row says they ran (JF-1766)
     */
    public record Unsaved(String reply, String reasoning, List<String> openCalls) {
        public static final Unsaved NONE = new Unsaved("", "");

        public Unsaved(String reply, String reasoning) {
            this(reply, reasoning, List.of());
        }
    }

    /**
     * For a stop of the turn that acquired {@code conversationId} at {@code generation}: what its own frames showed that
     * no row holds. From then on the turn publishes nothing but its terminal frame, so what its stop marker saves is
     * what its watchers saw. {@link Unsaved#NONE} when that turn is not open.
     */
    public static Unsaved holdForStop(Long conversationId, long generation) {
        var channel = CHANNELS.get(conversationId);
        if (channel == null) return Unsaved.NONE;
        channel.lock.lock();
        try {
            var open = channel.turn;
            if (open == null || open.generation != generation) return Unsaved.NONE;
            open.stopping = true;
            return open.unsavedLocked();
        } finally {
            channel.lock.unlock();
        }
    }

    /** The turn that acquired {@code conversationId} at {@code generation} is about to run the tools {@code calls} names. */
    public static void roundStarted(Long conversationId, long generation, List<String> calls) {
        var channel = CHANNELS.get(conversationId);
        if (channel == null) return;
        channel.lock.lock();
        try {
            var open = channel.turn;
            if (open != null && open.generation == generation) open.openCalls = calls;
        } finally {
            channel.lock.unlock();
        }
    }

    /**
     * The turn that acquired {@code conversationId} at {@code generation} committed rows, which hold the reply text it
     * streamed before them: a round's text on its call's row, or its reply. Called under {@link
     * ConversationQueue#commitIfOwner}'s lock once the rows commit; {@link #holdForStop} runs under that lock too, so a
     * stop reads the text either before the rows commit, which it then refuses, or after this clears it.
     */
    public static void turnCommitted(Long conversationId, long generation) {
        var channel = CHANNELS.get(conversationId);
        if (channel == null) return;
        channel.lock.lock();
        try {
            var open = channel.turn;
            if (open != null && open.generation == generation) {
                open.reply.setLength(0);
                open.openCalls = List.of();
            }
        } finally {
            channel.lock.unlock();
        }
    }

    /** End the turn open in {@code conversationId} as stopped if it is the one that acquired at {@code generation}. */
    public static void stop(Long conversationId, long generation) {
        var channel = CHANNELS.get(conversationId);
        if (channel == null) return;
        Turn open;
        channel.lock.lock();
        try {
            open = channel.turn;
        } finally {
            channel.lock.unlock();
        }
        if (open != null && open.generation == generation) open.stop();
    }

    /** The turn open in {@code conversationId}, or null when none is. */
    public static @Nullable Turn current(Long conversationId) {
        var channel = CHANNELS.get(conversationId);
        if (channel == null) return null;
        channel.lock.lock();
        try {
            return channel.retired ? null : channel.turn;
        } finally {
            channel.lock.unlock();
        }
    }

    /**
     * Subscribe {@code sink} to {@code conversationId}: the kept frames of the turn in progress after
     * {@code lastEventId} (all of them when it is null), its deltas merged, then every frame live. When some frame the
     * client cannot have is gone, dropped or merged into a later one, a {@code resync} frame stands where it was:
     * after the turn's {@code init} when that precedes the gap, with the kept frames after it. Returns the unsubscribe
     * handle, which is idempotent.
     */
    public static Runnable subscribe(Long conversationId, @Nullable Long lastEventId, Sink sink) {
        return subscribe(conversationId, lastEventId, sink, false);
    }

    /**
     * As {@link #subscribe(Long, Long, Sink)}; with {@code markCaughtUp}, a {@code caught_up} frame with no id follows the
     * kept frames, ahead of any live one, so the client can tell the turn it missed from what happens from now on.
     */
    public static Runnable subscribe(Long conversationId, @Nullable Long lastEventId, Sink sink, boolean markCaughtUp) {
        var subscriber = new Subscriber(sink);
        var channel = lockChannel(conversationId);
        List<Snapshot> catchUp;
        try {
            catchUp = channel.catchUp(lastEventId);
            channel.subscribers.add(subscriber);
            channel.subscriptions++;
        } finally {
            channel.lock.unlock();
        }
        VirtualThreads.startUnbound("turn-stream-writer", () -> write(subscriber, catchUp, markCaughtUp));
        return () -> unsubscribe(channel, subscriber);
    }

    /** Whether {@code conversationId} holds any state: a turn running or a subscriber. */
    public static boolean holdsState(Long conversationId) {
        return CHANNELS.containsKey(conversationId);
    }

    public static int subscriberCount(Long conversationId) {
        var channel = CHANNELS.get(conversationId);
        if (channel == null) return 0;
        channel.lock.lock();
        try {
            return channel.subscribers.size();
        } finally {
            channel.lock.unlock();
        }
    }

    /**
     * Cue the views of {@code conversationId} that rows were saved there outside every turn's frames, once the ambient
     * transaction commits, so no view is told of a row it cannot read yet; a rollback cues nothing. A turn's own rows
     * need none: its frames carry them, and a view reads its saved rows when it ends. A running subagent's own
     * conversation also tells the transcript open on it ({@link SubagentRegistry#childRowsSaved}). Never throws.
     */
    public static void rowsSaved(Long conversationId) {
        try {
            Tx.afterCommit(() -> cueQuietly(conversationId, ROWS));
        } catch (RuntimeException e) {
            EventLogger.warn("turn-stream", "Conversation %d's views were not told of its new rows: %s"
                    .formatted(conversationId, e.getMessage()));
        }
        SubagentRegistry.childRowsSaved(conversationId);
    }

    /** Cue the views of {@code conversationId} that its queue changed, so each reads it again. Never throws. */
    public static void queueChanged(Long conversationId) {
        cueQuietly(conversationId, QUEUE);
    }

    /**
     * Hand the views of {@code conversationId} its checklist as stored after its turn ended, once the ambient
     * transaction commits; a rollback hands nothing. Never throws.
     */
    public static void checklistClosed(Long conversationId, JsonArray items) {
        try {
            var json = TurnFrames.json(TurnFrames.checklist(items));
            Tx.afterCommit(() -> cueQuietly(conversationId, json));
        } catch (RuntimeException e) {
            EventLogger.warn("turn-stream", "Conversation %d's views were not given its closed checklist: %s"
                    .formatted(conversationId, e.getMessage()));
        }
    }

    /** A cue's failure is logged: telling the views must never break the write they are told of. */
    private static void cueQuietly(Long conversationId, byte[] json) {
        try {
            cue(conversationId, json);
        } catch (RuntimeException e) {
            EventLogger.warn("turn-stream", "A cue to conversation %d's views failed: %s"
                    .formatted(conversationId, e.getMessage()));
        }
    }

    /** Offer {@code json} to every subscriber of {@code conversationId} now, unnumbered and kept for no one. */
    private static void cue(Long conversationId, byte[] json) {
        if (!CUE_OBSERVERS.isEmpty()) {
            for (var observer : CUE_OBSERVERS) observer.accept(conversationId, json);
        }
        var channel = CHANNELS.get(conversationId);
        if (channel == null) return;
        List<Subscriber> dropped;
        channel.lock.lock();
        try {
            if (channel.retired) return;
            dropped = channel.fanOut(new Frame(UNNUMBERED, json));
        } finally {
            channel.lock.unlock();
        }
        closeDropped(channel, dropped);
    }

    /**
     * Test-only: call {@code observer} with the conversation's id and each cue's frame, on the cueing thread before any
     * subscriber gets it, whether or not one follows the conversation. Process-global, as {@link
     * #observeFramesForTest} is. Returns the handle that removes it.
     */
    public static Runnable observeCuesForTest(BiConsumer<Long, byte[]> observer) {
        CUE_OBSERVERS.add(observer);
        return () -> CUE_OBSERVERS.remove(observer);
    }

    /**
     * Test-only: call {@code observer} with the conversation's id and the frame each time {@link Turn#end} is about to
     * publish an open turn's terminal frame, on the publishing thread before it does. A test reads there what the
     * database holds before any watcher can get that frame (JF-216), or what the conversation's queue holds, to show the
     * turn has not yet released its conversation (JF-209). Process-global: it hears every conversation, so it must keep
     * to the caller's own. Returns the handle that removes it.
     */
    public static Runnable observeTerminalFramesForTest(BiConsumer<Long, byte[]> observer) {
        TERMINAL_OBSERVERS.add(observer);
        return () -> TERMINAL_OBSERVERS.remove(observer);
    }

    /**
     * Test-only: call {@code observer} with the conversation's id and each frame an open turn publishes before its
     * terminal, the very array, on the publishing thread, so a test can tell one frame built once and shared from two
     * equal ones (JF-209). Process-global, as {@link #observeTerminalFramesForTest} is. Returns the handle that removes it.
     */
    public static Runnable observeFramesForTest(BiConsumer<Long, byte[]> observer) {
        FRAME_OBSERVERS.add(observer);
        return () -> FRAME_OBSERVERS.remove(observer);
    }

    /** Bytes the replay holds across every conversation, never more than {@link #MAX_TOTAL_REPLAY_BYTES}. */
    public static long replayBytes() {
        return REPLAY_HELD.get();
    }

    /**
     * Forget a deleted conversation: its turn ends with no frame, so nothing the turn still publishes reaches anyone or
     * is kept, and every subscriber's stream closes. The conversation then holds no state.
     */
    public static void forget(Long conversationId) {
        var channel = CHANNELS.get(conversationId);
        if (channel == null) return;
        List<Subscriber> closing;
        channel.lock.lock();
        try {
            var open = channel.turn;
            if (open != null) open.closeLocked();
            closing = channel.releaseSubscribers();
        } finally {
            channel.lock.unlock();
        }
        for (var subscriber : closing) closeQuietly(subscriber.sink);
    }

    /** Close every subscriber at shutdown; their writers end at the poison pill. */
    public static void shutdown() {
        for (var channel : CHANNELS.values()) closeSubscribers(channel);
    }

    /** Test-only: {@link #shutdown} for {@code conversationId} alone, so a test closes no other class's subscribers. */
    public static void shutdownForTest(Long conversationId) {
        var channel = CHANNELS.get(conversationId);
        if (channel != null) closeSubscribers(channel);
    }

    private static void closeSubscribers(Channel channel) {
        List<Subscriber> closing;
        channel.lock.lock();
        try {
            closing = channel.releaseSubscribers();
        } finally {
            channel.lock.unlock();
        }
        for (var subscriber : closing) closeQuietly(subscriber.sink);
    }

    /** One turn's handle: it publishes frames until its single terminal frame, and drops every frame after that. */
    public static final class Turn {
        private final Channel channel;
        /** The conversation's last id before this turn's first frame. */
        private final long startedAfter;
        private final long generation;
        private final AtomicBoolean firstTokenClaimed = new AtomicBoolean();
        // Written under the channel's lock; read without it only to skip building a frame that would be dropped.
        private volatile boolean open = true;
        // Guarded by the channel's lock, and kept once the turn ends: its stop marker is written after that.
        private final StringBuilder reply = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        /** Under the channel's lock: {@link Unsaved#openCalls}. */
        private List<String> openCalls = List.of();
        /** Under the channel's lock: a stop has read {@link #unsavedLocked}, so no frame but the terminal follows. */
        private boolean stopping;
        /** Under the channel's lock: frames published that were not the turn's own reply or reasoning. */
        private long otherFrames;

        private Turn(Channel channel, long startedAfter, long generation) {
            this.channel = channel;
            this.startedAfter = startedAfter;
            this.generation = generation;
        }

        public boolean isOpen() {
            return open;
        }

        /** True once, for the caller about to publish the turn's first token, which the chat stream stamps. */
        public boolean claimFirstToken() {
            return firstTokenClaimed.compareAndSet(false, true);
        }

        /** Publish one frame's JSON; dropped once the turn has ended. */
        public void publish(byte[] json) {
            append(json, false, null, null, null);
        }

        /** Publish the turn's {@code init}, which the replay keeps for as long as the turn runs. */
        public void publishInit(byte[] json) {
            append(json, true, null, null, null);
        }

        /**
         * Publish one token or reasoning delta, {@code json} being {@link TurnFrames#chunk} of {@code kind} and
         * {@code content}. Every subscriber gets it as its own frame; the replay merges it into the frame before it when
         * that is a delta of the same kind. {@code own} is for the turn's own output rather than a joining broadcast's
         * relay: what it shows is what the turn's stop saves.
         */
        public void publishDelta(TurnFrames.Chunk kind, String content, byte[] json, boolean own) {
            if (!own) {
                append(json, false, kind, content, null);
                return;
            }
            var kept = kind == TurnFrames.Chunk.TOKEN ? reply : reasoning;
            append(json, false, kind, content, () -> kept.append(content));
        }

        /** Publish the first token of the turn's own reply, {@code json} its frame carrying {@code content}. */
        public void publishFirstToken(byte[] json, String content) {
            append(json, false, null, null, () -> reply.append(content));
        }

        /** What the turn's own frames showed that no row holds, for the marker the turn writes when it stops itself. */
        public Unsaved unsaved() {
            channel.lock.lock();
            try {
                return unsavedLocked();
            } finally {
                channel.lock.unlock();
            }
        }

        private Unsaved unsavedLocked() {
            return new Unsaved(reply.toString(), reasoning.toString(), openCalls);
        }

        /**
         * Where one model call of this turn begins, for {@link #takeBack}. The call's first delta starts a kept frame of
         * its own, so what it publishes can be dropped whole.
         */
        public CallMark markCall() {
            channel.lock.lock();
            try {
                channel.newest = null;
                return new CallMark(channel.lastIssued, channel.subscriptions, channel.subscribers.isEmpty(),
                        otherFrames, reply.length(), reasoning.length(), firstTokenClaimed.get());
            } finally {
                channel.lock.unlock();
            }
        }

        /**
         * Take back every frame this turn published since {@code mark}, and the reply and reasoning text they showed,
         * when no client can have them and all were the call's own: no view was subscribed when the call began, none
         * has subscribed since, nothing but the turn's own reply and reasoning went out since (a coding run's relay
         * may publish into the turn meanwhile), and the turn is still open and not stopping. A client that subscribes
         * later never gets them, and the turn's next token is its first again. Returns whether it took them back; when
         * not, they stand, and so must the call.
         */
        public boolean takeBack(CallMark mark) {
            channel.lock.lock();
            try {
                if (!open || stopping || !mark.unwatched || channel.subscriptions != mark.subscriptions
                        || otherFrames != mark.otherFrames) {
                    return false;
                }
                channel.dropKeptAfter(mark.lastId);
                reply.setLength(Math.min(reply.length(), mark.reply));
                reasoning.setLength(Math.min(reasoning.length(), mark.reasoning));
                if (!mark.firstTokenClaimed) firstTokenClaimed.set(false);
                return true;
            } finally {
                channel.lock.unlock();
            }
        }

        /** {@code own}, when given, runs under the lock once the frame is published, so it records only what went out. */
        private void append(byte[] json, boolean pinned, TurnFrames.@Nullable Chunk delta, @Nullable String content,
                            @Nullable Runnable own) {
            if (!open) return;
            // Checked first: a token's publish must not pay for an iterator over no observers.
            if (!FRAME_OBSERVERS.isEmpty()) {
                for (var observer : FRAME_OBSERVERS) observer.accept(channel.conversationId, json);
            }
            // Made before the lock: room can come from another conversation, and no thread holds two channels' locks.
            boolean room = reserve(json.length);
            List<Subscriber> dropped;
            channel.lock.lock();
            try {
                if (!open || stopping) {
                    if (room) REPLAY_HELD.addAndGet(-json.length);
                    return;
                }
                dropped = channel.append(json, pinned, delta, content, room);
                if (own != null) own.run();
                else otherFrames++;
            } finally {
                channel.lock.unlock();
            }
            closeDropped(channel, dropped);
        }

        /** Publish the turn's terminal frame and end it; a second terminal is dropped. */
        public void end(byte[] json) {
            if (!open) return;
            // Outside the lock: an observer reads the database, and must not hold up another turn's begin meanwhile.
            for (var observer : TERMINAL_OBSERVERS) observer.accept(channel.conversationId, json);
            List<Subscriber> dropped;
            channel.lock.lock();
            try {
                if (!open) return;
                dropped = endLocked(json);
                channel.retireIfIdle();
            } finally {
                channel.lock.unlock();
            }
            closeDropped(channel, dropped);
        }

        public void stop() {
            end(STOPPED);
        }

        /** Under the channel's lock. The replay goes with the turn; retiring the channel is the caller's call. */
        private List<Subscriber> endLocked(byte[] json) {
            var dropped = channel.fanOut(channel.number(json));
            closeLocked();
            return dropped;
        }

        /** Under the channel's lock: the turn ends where it stands, publishing nothing. */
        private void closeLocked() {
            open = false;
            channel.turn = null;
            channel.clearReplay();
        }
    }

    private static final class Channel {
        final Long conversationId;
        final ReentrantLock lock = new ReentrantLock();
        // Everything below is guarded by lock.
        boolean retired;
        @Nullable Turn turn;
        /** The newest generation a turn has begun with here. */
        long latestGeneration = Long.MIN_VALUE;
        /** The turn's {@code init}, kept apart from {@link #replay} so no cap evicts it. */
        @Nullable Kept init;
        /** The kept frames other than {@link #init}, oldest first. */
        final ArrayDeque<Kept> replay = new ArrayDeque<>();
        /** The frame kept last, the only one a delta can merge into. */
        @Nullable Kept newest;
        long replayBytes;
        /** The {@link Kept#firstId} of the oldest frame in {@link #replay}; read without the lock to pick what to evict. */
        volatile long oldestKept = Long.MAX_VALUE;
        /**
         * Every frame of this conversation with a larger id is kept, in {@link #replay} or as {@link #init}, or merged
         * into a later frame there.
         */
        long coveredFrom;
        long lastIssued;
        final List<Subscriber> subscribers = new ArrayList<>();
        /** How many subscribers this channel has taken, so a {@link CallMark} can tell one came and went since. */
        long subscriptions;

        Channel(Long conversationId) {
            this.conversationId = conversationId;
            // Every id an earlier state of this conversation issued is at most this.
            this.lastIssued = IDS.get();
            this.coveredFrom = lastIssued;
        }

        /**
         * Number, keep and fan out one frame: {@code pinned} for the turn's {@code init}, a {@code delta} of that kind
         * carrying {@code content}, or neither. {@code room} is whether the frame's length was reserved against
         * {@link #MAX_TOTAL_REPLAY_BYTES}. Returns the subscribers it dropped, still to be closed.
         */
        List<Subscriber> append(byte[] json, boolean pinned, TurnFrames.@Nullable Chunk delta, @Nullable String content,
                                boolean room) {
            var frame = number(json);
            if (room) keep(frame, pinned, delta, content);
            else lose(frame);
            return fanOut(frame);
        }

        Frame number(byte[] json) {
            var frame = new Frame(IDS.incrementAndGet(), json);
            lastIssued = frame.id();
            return frame;
        }

        /** Offer {@code frame} to every subscriber; returns those it dropped, still to be closed. */
        List<Subscriber> fanOut(Frame frame) {
            List<Subscriber> dropped = null;
            for (var it = subscribers.iterator(); it.hasNext(); ) {
                var subscriber = it.next();
                if (subscriber.offer(frame)) continue;
                it.remove();
                // A writer that failed has closed already; only one that fell behind is worth a line.
                boolean fellBehind = !subscriber.closed;
                subscriber.release();
                if (fellBehind) {
                    if (dropped == null) dropped = new ArrayList<>();
                    dropped.add(subscriber);
                }
            }
            return dropped == null ? List.of() : dropped;
        }

        /** Keep {@code frame}, whose whole length is reserved; a merged delta returns what it did not take. */
        private void keep(Frame frame, boolean pinned, TurnFrames.@Nullable Chunk delta, @Nullable String content) {
            var last = newest;
            long added;
            if (delta != null && content != null && last != null && last.takes(delta)
                    && last.bytes < MAX_MERGED_FRAME_BYTES) {
                added = last.merge(frame, content);
            } else {
                var kept = new Kept(frame, delta, content);
                if (pinned && init == null) init = kept;
                else replay.addLast(kept);
                newest = kept;
                added = kept.bytes;
            }
            replayBytes += added;
            long unheld = frame.json().length - added;
            if (unheld > 0) REPLAY_HELD.addAndGet(-unheld);
            // Under the per-conversation caps the newest frame always stays, and init is never in the replay to go.
            while (replay.size() > 1
                    && (replay.size() + (init == null ? 0 : 1) > MAX_REPLAY_FRAMES || replayBytes > MAX_REPLAY_BYTES)) {
                evictOldest();
            }
            headChanged();
        }

        /** {@code frame} found no room under the process-wide budget: what was kept before it serves no client now. */
        private void lose(Frame frame) {
            while (!replay.isEmpty()) evictOldest();
            newest = null;
            coveredFrom = frame.id();
        }

        /** Under the lock: drop the oldest frame in the replay, whichever conversation's publish needs the room. */
        void evictOldest() {
            var evicted = replay.removeFirst();
            replayBytes -= evicted.bytes;
            REPLAY_HELD.addAndGet(-evicted.bytes);
            coveredFrom = evicted.id;
            if (evicted == newest) newest = null;
            headChanged();
        }

        private void headChanged() {
            var head = replay.peekFirst();
            oldestKept = head == null ? Long.MAX_VALUE : head.firstId;
        }

        /**
         * Under the lock: drop the kept frames first numbered after {@code lastId}, which sit at the replay's end, and
         * merge no later delta into a frame kept before them.
         */
        void dropKeptAfter(long lastId) {
            for (var last = replay.peekLast(); last != null && last.firstId > lastId; last = replay.peekLast()) {
                replay.removeLast();
                replayBytes -= last.bytes;
                REPLAY_HELD.addAndGet(-last.bytes);
            }
            newest = null;
            headChanged();
        }

        void clearReplay() {
            REPLAY_HELD.addAndGet(-replayBytes);
            replay.clear();
            init = null;
            newest = null;
            replayBytes = 0;
            coveredFrom = lastIssued;
            headChanged();
        }

        /** Under the lock: every subscriber, released and gone, for the caller to close outside it. */
        List<Subscriber> releaseSubscribers() {
            var released = List.copyOf(subscribers);
            for (var subscriber : released) subscriber.release();
            subscribers.clear();
            retireIfIdle();
            return released;
        }

        /** The frames a new subscriber starts with: what it missed of the turn in progress, with a resync if needed. */
        List<Snapshot> catchUp(@Nullable Long lastEventId) {
            if (lastEventId == null) {
                if (turn == null) return List.of();
                return keptAfter(Long.MIN_VALUE, coveredFrom > turn.startedAfter);
            }
            long last = lastEventId;
            // Ids are process-wide, and a delta's id goes when a later delta merges into its frame, so only an id this
            // conversation issued and still accounts for proves the rest kept. Below the floor only init is kept, and
            // a client that last saw it missed the frames dropped after it.
            boolean known = last >= coveredFrom && (last == coveredFrom || last == lastIssued || keeps(last));
            return known ? keptAfter(last, false) : keptAfter(Long.MIN_VALUE, true);
        }

        private boolean keeps(long id) {
            var pinned = init;
            if (pinned != null && pinned.id == id) return true;
            for (var kept : replay) {
                if (kept.id == id) return true;
            }
            return false;
        }

        /**
         * The kept frames after {@code last} in id order. With {@code resync}, a resync frame goes where the frames
         * that are gone were, carrying the floor's id: after a pinned init that precedes them, so ids still increase.
         */
        private List<Snapshot> keptAfter(long last, boolean resync) {
            var frames = new ArrayList<Snapshot>(replay.size() + 2);
            boolean resyncDue = resync;
            var pinned = init;
            for (var kept : replay) {
                if (pinned != null && pinned.id < kept.id) {
                    resyncDue = add(frames, pinned, last, resyncDue);
                    pinned = null;
                }
                resyncDue = add(frames, kept, last, resyncDue);
            }
            if (pinned != null) resyncDue = add(frames, pinned, last, resyncDue);
            if (resyncDue) frames.add(new Snapshot(coveredFrom, RESYNC, null, null));
            return frames;
        }

        /** Add {@code kept} if it follows {@code last}, after the resync if that is due before it; returns if it still is. */
        private boolean add(List<Snapshot> frames, Kept kept, long last, boolean resyncDue) {
            boolean due = resyncDue;
            if (due && kept.id > coveredFrom) {
                frames.add(new Snapshot(coveredFrom, RESYNC, null, null));
                due = false;
            }
            if (kept.id > last) frames.add(kept.snapshot());
            return due;
        }

        void retireIfIdle() {
            if (retired || turn != null || !subscribers.isEmpty()) return;
            retired = true;
            CHANNELS.remove(conversationId, this);
        }
    }

    private static final class Subscriber {
        final Sink sink;
        // One slot over the cap, so the poison pill always fits.
        final ArrayBlockingQueue<Frame> queue = new ArrayBlockingQueue<>(MAX_QUEUED_FRAMES + 1);
        final AtomicLong queuedBytes = new AtomicLong();
        volatile boolean closed;

        Subscriber(Sink sink) {
            this.sink = sink;
        }

        /** Under the channel's lock, the only place frames are offered; false when the subscriber must go. */
        boolean offer(Frame frame) {
            if (closed || queue.size() >= MAX_QUEUED_FRAMES) return false;
            int length = frame.json().length;
            if (!queue.isEmpty() && queuedBytes.get() + length > MAX_QUEUED_BYTES) return false;
            queuedBytes.addAndGet(length);
            return queue.offer(frame);
        }

        /** Under the channel's lock: no frame follows, and the writer ends at the pill. */
        void release() {
            closed = true;
            queue.clear();
            queuedBytes.set(0);
            while (!queue.offer(POISON)) queue.poll();
        }
    }

    /**
     * Reserve {@code bytes} under {@link #MAX_TOTAL_REPLAY_BYTES}, evicting the oldest frame any conversation keeps until
     * they fit; false, with nothing reserved, when they cannot. Called holding no channel's lock. Kept out of
     * {@link Turn}, its only caller, with the eviction and the releases of the budget it shares across conversations.
     */
    private static boolean reserve(long bytes) {
        if (bytes > MAX_TOTAL_REPLAY_BYTES) return false;
        while (true) {
            long held = REPLAY_HELD.get();
            if (held + bytes <= MAX_TOTAL_REPLAY_BYTES) {
                if (REPLAY_HELD.compareAndSet(held, held + bytes)) return true;
            } else if (!evictOldestKept()) {
                return false;
            }
        }
    }

    /** Evict the oldest frame kept in any conversation's replay; false when no replay keeps one. */
    private static boolean evictOldestKept() {
        Channel oldest = null;
        long oldestId = Long.MAX_VALUE;
        for (var channel : CHANNELS.values()) {
            long id = channel.oldestKept;
            if (id < oldestId) {
                oldestId = id;
                oldest = channel;
            }
        }
        if (oldest == null) return false;
        oldest.lock.lock();
        try {
            // Another publish may have emptied it since the scan; the caller looks again.
            if (!oldest.replay.isEmpty()) oldest.evictOldest();
        } finally {
            oldest.lock.unlock();
        }
        return true;
    }

    private static Channel lockChannel(Long conversationId) {
        while (true) {
            var channel = CHANNELS.computeIfAbsent(conversationId, Channel::new);
            channel.lock.lock();
            if (!channel.retired) return channel;
            channel.lock.unlock();
        }
    }

    private static void unsubscribe(Channel channel, Subscriber subscriber) {
        channel.lock.lock();
        try {
            if (!channel.subscribers.remove(subscriber)) return;
            subscriber.release();
            channel.retireIfIdle();
        } finally {
            channel.lock.unlock();
        }
    }

    /** Outside the lock: closing an SSE stream runs its close hooks, which unsubscribe. */
    private static void closeDropped(Channel channel, List<Subscriber> dropped) {
        if (dropped.isEmpty()) return;
        for (var subscriber : dropped) closeQuietly(subscriber.sink);
        EventLogger.warn("turn-stream", "Closed %d stream(s) of conversation %d that fell too far behind its turn"
                .formatted(dropped.size(), channel.conversationId));
    }

    private static void closeQuietly(Sink sink) {
        try {
            sink.close();
        } catch (RuntimeException _) {
            // A sink that cannot close is already gone.
        }
    }

    /** The subscriber's writer thread: its catch-up frames, then its queue until the pill. Never interrupted. */
    private static void write(Subscriber subscriber, List<Snapshot> catchUp, boolean markCaughtUp) {
        try {
            for (var frame : catchUp) {
                if (subscriber.closed) return;
                subscriber.sink.write(event(frame.id(), frame.bytes()));
            }
            if (markCaughtUp && !subscriber.closed) subscriber.sink.write(CAUGHT_UP);
            while (true) {
                var frame = subscriber.queue.take();
                if (frame == POISON || subscriber.closed) return;
                subscriber.queuedBytes.addAndGet(-frame.json().length);
                subscriber.sink.write(frame.id() == UNNUMBERED ? dataOnly(frame.json()) : event(frame.id(), frame.json()));
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException _) {
            // The next publish finds the subscriber closed and drops it.
            subscriber.closed = true;
            closeQuietly(subscriber.sink);
        }
    }

    private static byte[] dataOnly(byte[] json) {
        return withHead("data: ", json);
    }

    /** {@code id: N\ndata: <json>\n\n} in one array, so the id and its data reach the client in one chunk. */
    private static byte[] event(long id, byte[] json) {
        return withHead("id: " + id + "\ndata: ", json);
    }

    private static byte[] withHead(String head, byte[] json) {
        var headBytes = head.getBytes(StandardCharsets.UTF_8);
        var event = new byte[headBytes.length + json.length + 2];
        System.arraycopy(headBytes, 0, event, 0, headBytes.length);
        System.arraycopy(json, 0, event, headBytes.length, json.length);
        event[event.length - 2] = '\n';
        event[event.length - 1] = '\n';
        return event;
    }
}
