package services;

import com.google.gson.Gson;
import play.Logger;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static utils.GsonHolder.GSON;

/**
 * In-memory pub/sub bus pushing typed events, {@code { "type": "skill.promoted", "data": { ... } }}, to the SSE
 * clients of {@code /api/events} and to the in-process {@link #subscribeEvents} listeners.
 *
 * <p>A publish runs the {@link #subscribeEvents} listeners on the caller's thread and hands the SSE fan-out to one
 * bus-owned platform thread, so no caller, a turn's thread above all, waits on a client. Fan-outs run one at a time,
 * in submission order; each dispatches every client on a virtual thread of its own and waits for them all against one
 * shared {@link #LISTENER_TIMEOUT_MS} deadline. A client that throws is dropped, and one still writing at the deadline
 * is interrupted and dropped, so a client slow on every write delays later events for all clients until it stalls
 * past the deadline.
 */
public final class NotificationBus {

    private NotificationBus() {}

    /** JCLAW-662: bus event type for one persisted step of a coding-harness run
     *  (Rail B). Payload carries {@code runId}, {@code conversationId} (the chat the run
     *  was started from), {@code seq}, {@code kind}, {@code text}. */
    public static final String BUS_CODINGRUN_STEP = "codingrun.step";
    /** JCLAW-662: bus event type signaling a run reached its terminal status, so a live
     *  coding-run monitor can stop tailing. Payload carries {@code runId}, {@code status}
     *  and, when the run did not complete, {@code outcome}. */
    public static final String BUS_CODINGRUN_DONE = "codingrun.done";
    /** JCLAW-1206: a new SubagentRun row committed. Payload carries {@code runId},
     *  {@code parentConversationId}, {@code childConversationId}, {@code childAgentId},
     *  {@code status} and {@code label}. */
    public static final String BUS_SUBAGENT_RUN_STARTED = "subagentrun.started";
    /** JCLAW-1206: a SubagentRun terminal status committed; same payload as
     *  {@link #BUS_SUBAGENT_RUN_STARTED}. */
    public static final String BUS_SUBAGENT_RUN_ENDED = "subagentrun.ended";
    /** Rows were saved in the own conversation of a subagent run still running (JF-208), so a transcript open on it
     *  reads them ({@link SubagentRegistry#childRowsSaved}). Payload carries {@code runId} and
     *  {@code childConversationId}. */
    public static final String BUS_SUBAGENT_RUN_ROWS = "subagentrun.rows";
    /** An attachment's bytes were deleted from the workspace (JF-934), so every chat tab showing it marks it deleted
     *  however old its row is. Payload carries {@code conversationId}, its message's, and {@code uuid}. */
    public static final String BUS_ATTACHMENT_DELETED = "attachment.deleted";
    /** A conversation's queue went from idle to busy or back, or a message joined, left or moved in its queue
     *  (JF-202), which {@link ConversationTopics} reads a turn's end from, and on which the Conversations page reads
     *  which conversations are running (JF-1189), and a chat's Side list its sides (JF-233), again. A chat page reads its
     *  queue on the conversation stream's cue
     *  instead ({@link ConversationTurnStream#queueChanged}). Payload carries {@code conversationId} and
     *  {@code busy}; two threads' transitions can arrive out of order, so a reader asks the queue rather than trust it. */
    public static final String BUS_CONVERSATION_BUSY = "conversation.busy";
    /** An item of a conversation's background work started, changed or ended (JF-207), on which a chat's background-work
     *  panel and the Conversations page (JF-1193) read it again. Payload carries {@code conversationId}, {@code kind},
     *  {@code id} and {@code status}, as {@link BackgroundWork} names them. */
    public static final String BUS_CONVERSATION_BACKGROUND_WORK = "conversation.background_work";
    /** A compaction running outside any turn stored a summary of a conversation's older rows. Payload carries
     *  {@code conversationId}, {@code rows} (how many it summarized) and {@code ms}. */
    public static final String BUS_CONVERSATION_COMPACTED = "conversation.compacted";
    /** A frame of a compaction no stream of the conversation carries, a web {@code /compact}'s (JF-429). Payload
     *  carries {@code conversationId} and {@code compaction}, the frame's body as {@link CompactionProgress} writes it. */
    public static final String BUS_CONVERSATION_COMPACTION = "conversation.compaction";
    /** A conversation's {@code /btw} thread gained an exchange or was cleared (JF-213), or a side question whose
     *  answer was not kept had its tokens saved, so an open chat page re-reads the thread and what its side answers
     *  cost (JF-729). Payload carries {@code conversationId}. */
    public static final String BUS_CONVERSATION_BTW = "conversation.btw";
    /** A side conversation of a conversation started, ended a turn or was deleted (JF-233), so a chat page open on that
     *  conversation re-reads its Side list. Payload carries {@code conversationId}, the parent's. */
    public static final String BUS_CONVERSATION_SIDES = "conversation.sides";
    /** A summary model began or finished reading a part of a conversation for its outline's topics (JF-691). Payload
     *  carries {@code conversationId} and {@code summarizing}; the open chat reloads the outline on either. */
    public static final String BUS_CONVERSATION_OUTLINE = "conversation.outline";
    /** JClaw is back after a hand-off that stopped it, and its notice went out (JF-351). Payload carries {@code id},
     *  the hand-off's event, {@code kind} (restart, upgrade, restore, repair or compact), {@code requestedBy},
     *  {@code conversationId} when a turn asked,
     *  {@code detail} when the hand-off names what it acts on (a restore's backup, an upgrade's target version),
     *  {@code occurredAt}, {@code downAt}, {@code backAt} (ISO instants), {@code outcome} (succeeded, failed,
     *  unrecorded or pending), {@code result} and {@code notice}, the text the operator's direct messages carry. */
    public static final String BUS_SYSTEM_BACK = "system.back";
    /** The search index's rebuild moved on (JF-900): at most one a second, and one as each part and the rebuild end.
     *  Payload is the whole {@link services.search.SearchIndexState}, as {@code GET /api/search/index} answers it. */
    public static final String BUS_SEARCH_INDEX = "search.index";

    private static final Gson gson = GSON;
    private static final CopyOnWriteArrayList<Consumer<String>> listeners = new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<BiConsumer<String, Map<String, Object>>> eventListeners =
            new CopyOnWriteArrayList<>();

    /** Per-listener dispatch timeout. SSE writes hanging longer indicate a dead client. */
    public static final long LISTENER_TIMEOUT_MS = 3_000L;

    // Per-task virtual threads so every listener dispatch runs concurrently — the
    // per-listener timeout then actually caps the dispatcher, instead of futures
    // queueing behind a fixed worker count. A stalled SSE writer parks in the fork's PF-134
    // backpressure wait (LazyChunkedInput.writeChunk), which unmounts a virtual thread cleanly.
    private static final ExecutorService EXECUTOR = Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("notification-bus-", 0).factory());

    // One thread runs the detached fan-outs in submission order, so each client gets them in the order they were
    // made. A platform thread, so the timed wait on a stalled client parks it and not a turn's virtual thread
    // (JDK-8373224). Daemon and never shut down, as RetryScheduler's is. It serves every sender's events, so it
    // inherits no InheritableThreadLocal from the turn that first publishes, and carries no trace context: SSE
    // writes are not traced.
    private static final ExecutorService DISPATCHER = Executors.newSingleThreadExecutor(Thread.ofPlatform()
            .daemon()
            .name("jclaw-notification-dispatcher")
            .inheritInheritableThreadLocals(false)
            .factory());

    /**
     * Subscribe to receive SSE-formatted event strings. Returns an unsubscribe handle. A listener still
     * running at the fan-out deadline is interrupted, so it must not touch H2 or JPA (AGENTS.md).
     */
    public static Runnable subscribe(Consumer<String> listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    /**
     * Subscribe a server-side listener to each event's type and data. It runs on the publisher's
     * thread, so it must return at once, handing any work to a thread of its own; one that throws
     * is logged and kept. Returns an unsubscribe handle.
     */
    public static Runnable subscribeEvents(BiConsumer<String, Map<String, Object>> listener) {
        eventListeners.add(listener);
        return () -> eventListeners.remove(listener);
    }

    /**
     * Publish an event: the {@link #subscribeEvents} listeners hear it before this returns, and the SSE clients
     * afterwards, in submission order, on the bus's dispatcher thread. A failure is logged and never reaches the caller.
     */
    public static void publishDetached(String type, Map<String, Object> data) {
        try {
            notifyEventListeners(type, data);
            var ssePayload = ssePayload(type, data);
            if (listeners.isEmpty()) return;
            DISPATCHER.execute(() -> {
                try {
                    fanOut(ssePayload);
                } catch (RuntimeException e) {
                    Logger.warn(e, "NotificationBus: delivering %s failed", type);
                }
            });
        } catch (RuntimeException e) {
            Logger.warn(e, "NotificationBus: publishing %s failed", type);
        }
    }

    /**
     * Tell only the {@link #subscribeEvents} listeners, before this returns: for an event no browser reads, which would
     * otherwise go to every open tab. A failure is logged and never reaches the caller.
     */
    public static void publishToListeners(String type, Map<String, Object> data) {
        notifyEventListeners(type, data);
    }

    private static void notifyEventListeners(String type, Map<String, Object> data) {
        for (var listener : eventListeners) {
            try {
                listener.accept(type, data);
            } catch (RuntimeException e) {
                Logger.warn(e, "NotificationBus: a listener failed on %s", type);
            }
        }
    }

    private static String ssePayload(String type, Map<String, Object> data) {
        return "data: %s\n\n".formatted(gson.toJson(Map.of("type", type, "data", data)));
    }

    private static void fanOut(String ssePayload) {
        var pairs = new ArrayList<Map.Entry<Consumer<String>, Future<?>>>();
        for (var listener : listeners) {
            // submit, not CompletableFuture.runAsync: only a FutureTask's cancel(true) interrupts the
            // task, and a listener past the deadline has to be aborted, not left parked on a client.
            pairs.add(Map.entry(listener, EXECUTOR.submit(() -> listener.accept(ssePayload))));
        }

        // One shared deadline for the whole fan-out: dispatches run concurrently on
        // their own virtual threads, so the dispatcher's total wait is bounded to
        // LISTENER_TIMEOUT_MS regardless of how many listeners are slow — get() each
        // future against the time REMAINING to that deadline, not a fresh budget each.
        var deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LISTENER_TIMEOUT_MS);
        var failed = new ArrayList<Consumer<String>>();
        for (var pair : pairs) {
            var future = pair.getValue();
            try {
                var remainingNanos = deadlineNanos - System.nanoTime();
                // A non-positive remaining budget still means "wait until the shared
                // deadline" of now — get(0) returns immediately if already done,
                // otherwise times out, so a listener that finished in time is never
                // dropped while late ones are canceled.
                future.get(Math.max(0L, remainingNanos), TimeUnit.NANOSECONDS);
            } catch (TimeoutException _) {
                // An SSE listener stalls only in the fork's PF-134 backpressure wait
                // (LazyChunkedInput.writeChunk), on a client that stopped reading. The interrupt throws
                // out of it and SseStream closes the stream; the client sees the end once it has drained
                // its backlog, and its EventSource then reconnects. One that finished between the
                // timeout and the cancel delivered, so it stays.
                if (!future.cancel(true) && future.state() == Future.State.SUCCESS) continue;
                failed.add(pair.getKey());
            } catch (ExecutionException _) {
                failed.add(pair.getKey());
            } catch (InterruptedException _) {
                // Re-set the flag the catch cleared, then stop processing further
                // futures so the interrupt actually propagates up the call stack.
                Thread.currentThread().interrupt();
                // Dropped, so aborted too, as a listener past the deadline is: left running, its stream would stay open.
                future.cancel(true);
                failed.add(pair.getKey());
                break;
            }
        }
        if (!failed.isEmpty()) listeners.removeAll(failed);
    }

    /**
     * {@link #publishDetached} once the ambient transaction commits, or now when there is none, so a client is never
     * told about a row it cannot read yet; a rollback sends nothing.
     */
    public static void publishDetachedAfterCommit(String type, Map<String, Object> data) {
        try {
            Tx.afterCommit(() -> publishDetached(type, data));
        } catch (RuntimeException e) {
            Logger.warn(e, "NotificationBus: could not schedule %s after commit", type);
        }
    }

    /** Wait until every detached fan-out submitted before this call has finished; tests only. */
    public static void awaitDetachedForTest() {
        try {
            DISPATCHER.submit(() -> {}).get(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException | TimeoutException | RejectedExecutionException e) {
            throw new IllegalStateException("the bus's dispatcher did not drain", e);
        }
    }

    /** Number of active listeners (for diagnostics). */
    public static int listenerCount() {
        return listeners.size();
    }
}
