package agents;

import com.google.gson.annotations.SerializedName;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import models.SessionCompaction;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.AgentService;
import services.AttachmentService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.InterruptedRequests;
import services.NotificationBus;
import services.SessionCompactor;
import services.SideThreads;
import services.ToolImageDeletion;
import services.Tx;
import services.search.LuceneIndexer;
import utils.AppClock;
import utils.ChannelErrorTemplates;
import utils.GsonHolder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Side conversations (JF-233): {@code /side} with a prompt starts one from a web conversation, a new conversation of
 * the same agent whose first turn answers the prompt beside the parent's, with the same tools. It starts from a copy
 * of the parent's compacted view at the fork (M1 D20), so it keeps working once the parent is deleted or compacts
 * again: the live summary segments and the summarized user messages the parent's next turn would quote beside them,
 * behind a floor of its own, then the rows that turn would load, up to the turn running there, each with its uploads
 * and the tool images it names, and the parent's outside-content mark. Nothing it does is written into the parent
 * until the operator includes its answer there (JF-692). Each runs at once, with its own queue (D19). A {@code /btw}
 * exchange can start one too, holding that exchange after the copy ({@link #continueExchange}, JF-693).
 */
public final class SideConversations {

    private SideConversations() {}

    public static final String WEB_ONLY = "Side conversations are available in web chat.";
    public static final String USAGE = "Put a prompt after the command, for example `/side which bindings use tokens "
            + "older than 90 days?`. It starts a side conversation that works on it beside this one, with the same "
            + "tools, and nothing it does is written here.";
    public static final String NO_CONVERSATION = "Send a message first: `/side` starts from a conversation, and this "
            + "one has none yet.";
    public static final String NOT_CHATS_OWN = "A side conversation starts only from one of Chat's own conversations, "
            + "and this one began outside Chat.";
    public static final String GONE = "This conversation was deleted, so no side conversation started.";
    public static final String NOT_HELD = "This side answer is no longer kept, so no side conversation started.";
    public static final String STARTED = "Started a side conversation. It runs beside this one, and the Side list in "
            + "the Queue panel opens it.";
    public static final String NOT_STARTED = "The side conversation was saved, but its first turn could not start. "
            + "Open it from the Side list to send the prompt again.";
    /**
     * Why a service agent takes no {@code /btw} or {@code /side} (JF-1168), and why the side threads and side
     * conversations it already has take nothing new. Only the agent's own type counts: a subagent of a service agent
     * is not one.
     */
    public static final String SERVICE_AGENT = "A service agent has no owner, so it takes no side questions or side "
            + "conversations. Those it already has can be read but not changed.";

    /** A side's failure reason when nothing more is known: its last turn saved no reply. */
    public static final String NO_REPLY = "It ended without a reply.";
    public static final String STOPPED = "It was stopped before it finished.";
    public static final String COULD_NOT_START = "Its first turn could not start. Open it to send the prompt again.";

    /** The states a side shows in its parent's Side list (D25). */
    public enum State {
        @SerializedName("running") RUNNING,
        @SerializedName("answered") ANSWERED,
        /** Its latest answer was included in the parent; a new answer makes it answered again. */
        @SerializedName("included") INCLUDED,
        @SerializedName("failed") FAILED
    }

    /** The kind of the parent's row an included answer becomes (D22), whose metadata names the side and its title. */
    public static final String MESSAGE_KIND_INCLUDED = "side_answer";

    /**
     * The metadata key holding the side's id, which an included answer keeps steered into a reply too, as the steer's
     * kind replaces {@link #MESSAGE_KIND_INCLUDED}.
     */
    public static final String INCLUDED_SIDE_ID = "sideId";

    /** What the parent's model reads above an included answer (D22). */
    static final String INCLUDED_FRAME = "From side conversation \u201c%s\u201d:\n\n%s";

    /** The request side {@code title}'s included {@code answer} is sent as: the answer under the line naming its side. */
    public static String request(String title, String answer) {
        return INCLUDED_FRAME.formatted(title, answer);
    }

    /** What an Include did (JF-692). */
    public enum Include {
        /** It waits at the end of the parent's line. */
        QUEUED,
        /** Nothing ran in the parent, so it started at once. */
        STARTED,
        /** {@link ConversationQueue#MAX_QUEUE_SIZE} requests already wait in the parent (D6). Nothing changed. */
        FULL,
        /** No side of that conversation has that id, or it was deleted before its answer was marked included. */
        NOT_A_SIDE,
        /** It runs, failed, or has no answer yet, or took a new prompt since. Nothing changed. */
        NO_ANSWER,
        /** Its latest answer is already included, or another tab included it first. Nothing changed. */
        ALREADY_INCLUDED,
        /** Marking it included failed, so it was not queued. Nothing changed. */
        NOT_MARKED
    }

    /** What sending an included answer again did, as Regenerate on its reply does (JF-692). */
    public enum Again {
        /** It waits at the end of the parent's line. */
        QUEUED,
        /** Nothing ran in the parent, so it started at once. */
        STARTED,
        /** {@link ConversationQueue#MAX_QUEUE_SIZE} requests already wait in the parent (D6). Nothing changed. */
        FULL,
        /** No row of that conversation has that id: it was sent again or deleted. Nothing changed. */
        NOT_FOUND,
        /** The row is no included answer. Nothing changed. */
        NOT_INCLUDED,
        /** A turn runs in the parent, whose rows may sit after the answer. Nothing changed. */
        BUSY,
        /** Deleting its row or the rows after it failed, so it was not queued either. Nothing changed. */
        NOT_TAKEN
    }

    /**
     * One side as its parent's Side list shows it.
     *
     * @param at     when it started running, was answered, was included, or failed, ISO-8601
     * @param reason why it failed: the failed turn's {@link utils.ErrorTemplate#whatBroke()}, or {@link #NO_REPLY},
     *               {@link #STOPPED} or {@link #COULD_NOT_START}; null in the other states
     */
    public record Side(long id, String title, State state, String at, @Nullable String reason) {}

    /** The side a {@code /side} started, and whether its first turn did; one that did not is listed as failed. */
    public record Started(long id, String title, boolean running) {}

    /** A side's parent, as its banner and the Conversations list name it; a deleted one by its title at the fork. */
    public record Parent(long id, String title, boolean deleted) {}

    /** A {@code /btw} exchange continued as a side conversation (JF-693), or why it was not. */
    public sealed interface Continuation {
        /** {@code sideId} is the side it was continued as, by this request or an earlier one. */
        record Continued(long sideId) implements Continuation {}

        record Refused(Refusal refusal) implements Continuation {}
    }

    /** Why a {@code /btw} exchange was not continued, with what the operator is told. */
    public enum Refusal {
        /** The thread no longer holds it: dismissed, past the day or the limit, or lost to a restart. */
        NOT_HELD(SideConversations.NOT_HELD),
        NOT_CHATS_OWN(SideConversations.NOT_CHATS_OWN),
        GONE(SideConversations.GONE);

        public final String message;

        Refusal(String message) {
            this.message = message;
        }
    }

    private record Failure(Instant at, String reason) {}

    // One continuation at a time, so a second Continue of an exchange, from another tab or a double click, finds the
    // side the first started rather than forking another.
    private static final Object CONTINUING = new Object();

    // A web turn's failure writes no row, so only this says why one failed; a restart leaves "ended without a reply".
    private static final Map<Long, Failure> FAILURES = new ConcurrentHashMap<>();

    // One Include marks its side at a time, so the second of two Includes of one answer finds the first's mark. Not the
    // parent's line lock: a side taking a new prompt holds its row while its turn builds the prompt, and every read and
    // change of the parent's line would wait out that hold behind the mark.
    private static final Object MARKING = new Object();

    // By side id, how many Includes have marked the side and not yet queued its answer or put the mark back: a request
    // taken out of the parent meanwhile must not take back a mark whose copy is about to wait in the line. Under MARKING.
    private static final Map<Long, Integer> INCLUDING = new HashMap<>();

    // The sides whose recheck found an Include of theirs under way, which the last of those Includes rechecks as it ends:
    // the copy taken out may have been that Include's own, queued and canceled before it ended. Under MARKING.
    private static final Set<Long> RECHECK_OWED = new HashSet<>();

    private static final String TAKEN_OUT_UNCHECKED =
            "Side conversation %d stays marked included though its answer left conversation %d: %s";

    /**
     * Starts a side of {@code parent} answering {@code prompt}, and returns it once its first turn has started; null
     * when {@code parent} was deleted first. The caller holds no transaction: the turn's thread reads the side.
     */
    public static @Nullable Started start(Agent agent, Conversation parent, String prompt, String peerId) {
        var side = fork(agent, parent.id, prompt, peerId, null);
        if (side == null) return null;
        var start = AgentRunner.startStreaming(agent, side.id(), peerId, prompt, callbacks(agent, parent.id, side.id()),
                null, null).join();
        boolean running = start.outcome() == AgentRunner.TurnStart.Outcome.STARTED
                || start.outcome() == AgentRunner.TurnStart.Outcome.QUEUED;
        if (!running) FAILURES.put(side.id(), new Failure(AppClock.now(), COULD_NOT_START));
        EventLogger.info("slash", agent.name, ChannelType.WEB.value, "/side for conversation %d started conversation %d%s"
                .formatted(parent.id, side.id(), running ? "" : ", whose turn could not start: " + start.outcome()));
        publish(parent.id);
        return new Started(side.id(), side.title(), running);
    }

    /**
     * Continues {@code parent}'s {@code /btw} exchange {@code exchangeId} as a side conversation (JF-693): one that starts
     * from the copy a {@code /side} would, followed by that exchange's question and answer, and runs no turn until the
     * operator sends it one. Only that exchange goes along (M1 D21), which stays in the thread marked with the side. An
     * exchange already continued answers the side it was continued as. The caller holds no transaction, so the side is
     * committed before the parent's pages are told of it.
     */
    public static Continuation continueExchange(Agent agent, Conversation parent, long exchangeId) {
        if (!ChannelType.WEB.value.equals(parent.channelType)) return new Continuation.Refused(Refusal.NOT_CHATS_OWN);
        synchronized (CONTINUING) {
            var exchange = SideThreads.exchange(parent.id, exchangeId);
            if (exchange == null) return new Continuation.Refused(Refusal.NOT_HELD);
            if (exchange.sideId() != null) return new Continuation.Continued(exchange.sideId());
            var side = fork(agent, parent.id, exchange.question(), parent.peerId, exchange);
            if (side == null) return new Continuation.Refused(Refusal.GONE);
            SideThreads.continued(parent.id, exchangeId, side.id());
            EventLogger.info("slash", agent.name, ChannelType.WEB.value,
                    "/btw exchange %d of conversation %d continued as side conversation %d"
                            .formatted(exchangeId, parent.id, side.id()));
            publish(parent.id);
            return new Continuation.Continued(side.id());
        }
    }

    /** Whether {@code conversation} is a service agent's side conversation, which takes no new message (JF-1168). */
    public static boolean readOnly(Conversation conversation) {
        return conversation.sideOfId != null && conversation.agent.serviceAgent;
    }

    /**
     * {@code parentId}'s sides in the order the operator gave them, each in its state now. A side no reorder has placed
     * yet, which every side is until the first, comes first, newest first.
     */
    public static List<Side> list(long parentId) {
        return Tx.run(() -> ordered(parentId).stream().map(SideConversations::stateOf).toList());
    }

    /**
     * Moves side {@code sideId} of {@code parentId} to place {@code to}, 0 first, of {@code order}, the sides as the
     * operator's page lists them (D19). Only the list's order changes: every side runs as it did. A side {@code order}
     * misses, as one started since the page last read the list, stays ahead of the placed ones, as a new side lists.
     *
     * @return false when {@code sideId} is no side of {@code parentId}
     * @throws IllegalArgumentException when {@code order} does not list {@code sideId} once, lists an id twice, or
     *                                  {@code to} is no place in it
     */
    public static boolean move(long parentId, long sideId, int to, List<Long> order) {
        if (order.stream().distinct().count() != order.size()) {
            throw new IllegalArgumentException("order lists a side conversation twice.");
        }
        if (!order.contains(sideId)) throw new IllegalArgumentException("order does not list the side conversation moved.");
        if (to < 0 || to >= order.size()) throw new IllegalArgumentException("to is no place in order.");
        boolean moved = Tx.run(() -> {
            var listed = ordered(parentId).stream().map(side -> side.id).toList();
            if (!listed.contains(sideId)) return false;
            var placed = new ArrayList<>(order);
            placed.remove(sideId);
            placed.add(to, sideId);
            placed.retainAll(listed);
            var places = new ArrayList<Long>(listed);
            places.removeAll(placed);
            places.addAll(placed);
            // Every side is given its place, in id order: two moves at once then lock the rows in the same order, and
            // the later one's order stands whole rather than interleaved with the earlier one's.
            var byId = new TreeMap<Long, Integer>();
            IntStream.range(0, places.size()).forEach(place -> byId.put(places.get(place), place));
            byId.forEach((id, place) ->
                    // An update of the one column: a side's own running turn saves its row too.
                    JPA.em().createQuery("UPDATE Conversation c SET c.sideOrder = :place WHERE c.id = :id")
                            .setParameter("place", place).setParameter("id", id).executeUpdate());
            return true;
        });
        if (moved) publish(parentId);
        return moved;
    }

    /**
     * Include (D22): queues side {@code sideId}'s latest answer in its parent {@code parentId} as the operator's request,
     * under a line naming the side, and saved with {@link #MESSAGE_KIND_INCLUDED}, so the transcript shows the answer
     * under a link to the side. It waits in the parent's line as any request does, counted toward its limit (D6), and
     * starts at once when nothing runs there. Only the latest answer goes, never the side's thread, and once only:
     * the side shows it included until it answers again. A side that read outside text marks the parent as having read
     * it, as its answer may carry that text.
     */
    public static Include include(long parentId, long sideId) {
        var outcome = includeLatest(parentId, sideId);
        // The side took a new prompt after its answer was read: read it again, so only its latest answer goes, or none
        // while it has none.
        if (outcome != null) return outcome;
        return Objects.requireNonNullElse(includeLatest(parentId, sideId), Include.NO_ANSWER);
    }

    /** An Include of the answer read now; null when the side holds a newer row by the time it is marked or queued. */
    private static @Nullable Include includeLatest(long parentId, long sideId) {
        var found = Tx.run(() -> answerToInclude(parentId, sideId));
        if (!(found instanceof Answer answer)) return ((Refused) found).why();
        // Before the mark: one put back after a refusal would have shown another tab the side included meanwhile, and
        // refused that tab's Include as already done.
        if (ConversationQueue.isFull(parentId)) return Include.FULL;
        Mark mark;
        try {
            synchronized (MARKING) {
                mark = markIncluded(parentId, sideId, answer.messageId());
                if (mark == Mark.MARKED) INCLUDING.merge(sideId, 1, Integer::sum);
            }
        } catch (RuntimeException e) {
            EventLogger.warn("queue", answer.agent().name, ChannelType.WEB.value,
                    "The answer of side conversation %d could not be marked included, so it was not queued in conversation %d: %s"
                            .formatted(sideId, parentId, e.getMessage()));
            return Include.NOT_MARKED;
        }
        if (mark != Mark.MARKED) {
            return switch (mark) {
                case GONE -> Include.NOT_A_SIDE;
                case NEWER -> null;
                case MARKED, ALREADY -> Include.ALREADY_INCLUDED;
            };
        }
        @Nullable Include outcome;
        try {
            outcome = queueMarked(parentId, sideId, answer);
        } finally {
            // Before the outside-text mark's write, which waits on the parent's running turn: once queued, the answer is
            // a copy the line holds, and a Cancel meanwhile must find the side answered at once.
            endIncluding(parentId, sideId);
        }
        if (outcome == Include.QUEUED || outcome == Include.STARTED) {
            if (answer.readOutside()) persistReadOutsideContent(parentId, answer.agent());
            EventLogger.info("queue", answer.agent().name, ChannelType.WEB.value,
                    "Included the answer of side conversation %d in conversation %d".formatted(sideId, parentId));
            publish(parentId);
        }
        return outcome;
    }

    /** Ends an Include's hold on side {@code sideId}'s mark; the last to end runs the recheck owed meanwhile. */
    private static void endIncluding(long parentId, long sideId) {
        boolean owed;
        synchronized (MARKING) {
            boolean last = INCLUDING.computeIfPresent(sideId, (_, n) -> n == 1 ? null : n - 1) == null;
            owed = last && RECHECK_OWED.remove(sideId);
        }
        if (owed) recheck(parentId, List.of(sideId), TAKEN_OUT_UNCHECKED);
    }

    /**
     * Queues {@code answer}, marked included, in the parent's line; puts back its earlier mark when it did not go.
     * Returns as soon as the line has it, or has refused it.
     */
    private static @Nullable Include queueMarked(long parentId, long sideId, Answer answer) {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put(INCLUDED_SIDE_ID, sideId);
        metadata.put("title", answer.title());
        metadata.put("text", answer.text());
        var request = new ConversationQueue.QueuedMessage(request(answer.title(), answer.text()),
                ChannelType.WEB.value, answer.peerId(), answer.agent(), false, List.of(), null, false, null, null,
                null, new Message.Kind(MESSAGE_KIND_INCLUDED, GsonHolder.GSON.toJson(metadata)));
        var still = new AtomicReference<>(Mark.MARKED);
        InterruptedRequests.Requeue queued;
        try {
            queued = ConversationQueue.queueAgain(parentId, request, () -> {
                // A read, which waits on no row: the side may have been deleted, or taken a new prompt, since its mark.
                still.set(Tx.run(() -> stillLatest(parentId, sideId, answer.messageId())));
                if (still.get() != Mark.MARKED) return false;
                // In memory only, so the turn that runs it finds the mark: the parent's row is the one its running turn
                // holds while it builds the prompt, a wait this lock must not take. Written once the lock is let go.
                if (answer.readOutside()) ConversationService.noteReadOutsideContent(parentId);
                return true;
            });
        } catch (RuntimeException e) {
            // A side left Included with nothing queued could never be included again: its Retry would be refused.
            var unmarkFailure = unmarkIncluded(sideId, answer);
            if (unmarkFailure != null) e.addSuppressed(unmarkFailure);
            publish(parentId);
            throw e;
        }
        var outcome = switch (queued) {
            case QUEUED -> Include.QUEUED;
            case STARTED -> Include.STARTED;
            case FULL -> Include.FULL;
            case GONE, FILE_MISSING, FILES_NOT_COPIED, NOT_TAKEN -> still.get() == Mark.GONE ? Include.NOT_A_SIDE : null;
        };
        // A side gone took its mark with it; one refused room, or one with a newer row, gets its earlier mark back, which
        // a tab that read the side in between hears of.
        if (outcome == Include.FULL || outcome == null) {
            var unmarkFailure = unmarkIncluded(sideId, answer);
            if (unmarkFailure != null) {
                EventLogger.warn("queue", answer.agent().name, ChannelType.WEB.value,
                        "Side conversation %d stays marked included though its answer was not queued in conversation %d: %s"
                                .formatted(sideId, parentId, unmarkFailure.getMessage()));
            }
            publish(parentId);
        }
        return outcome;
    }

    /**
     * Sends {@code messageId}, an included answer of {@code parentId}, again, as Regenerate on its reply does (JF-692):
     * the rows after it and its own row leave the transcript and the same request, framed and of the same kind, goes to
     * the end of the line, so the transcript shows the answer under its label once its turn saves it. The rows go under
     * the line's lock, only while no turn runs there and once the line has room, in one transaction, so a refusal or a
     * failure deletes none of them and the reply keeps its Regenerate. A plain request goes again through Chat's send
     * instead.
     */
    public static Again includeAgain(long parentId, long messageId) {
        var found = Tx.run(() -> includedToSend(parentId, messageId));
        if (!(found instanceof Included(var content, var kind, var agent, var peerId))) {
            return ((NotSent) found).why();
        }
        var request = new ConversationQueue.QueuedMessage(content, ChannelType.WEB.value, peerId, agent, false,
                List.of(), null, false, null, null, null, kind);
        var takeFailure = new AtomicReference<RuntimeException>();
        var busy = new AtomicBoolean();
        var taken = new ArrayList<Long>();
        var answersTaken = new ArrayList<Message.Kind>();
        InterruptedRequests.Requeue queued;
        try {
            queued = ConversationQueue.queueAgain(parentId, request, () -> {
                // A running turn's request and partial reply sit after the answer once saved, and would go with it.
                if (ConversationQueue.isBusy(parentId)) {
                    busy.set(true);
                    return false;
                }
                try {
                    var rewound = Tx.run(() -> rewindTo(parentId, messageId));
                    taken.addAll(rewound.ids());
                    answersTaken.addAll(rewound.answers());
                } catch (RuntimeException e) {
                    takeFailure.set(e);
                    return false;
                }
                return !taken.isEmpty();
            });
        } finally {
            // Only once the delete committed, and outside the line's lock: the index commit writes files.
            LuceneIndexer.removeAll(LuceneIndexer.Scope.CONVERSATION_MESSAGE, taken);
            // The rows after the answer may hold other included answers, which leave the parent with them.
            takenOut(parentId, answersTaken);
        }
        if (busy.get()) return Again.BUSY;
        if (takeFailure.get() != null) {
            EventLogger.warn("queue", agent.name, ChannelType.WEB.value,
                    "Included answer %d and the rows after it could not be taken out of conversation %d, so it was not queued again: %s"
                            .formatted(messageId, parentId, takeFailure.get().getMessage()));
            return Again.NOT_TAKEN;
        }
        return switch (queued) {
            case QUEUED -> Again.QUEUED;
            case STARTED -> Again.STARTED;
            case FULL -> Again.FULL;
            case GONE, FILE_MISSING, FILES_NOT_COPIED, NOT_TAKEN -> Again.NOT_FOUND;
        };
    }

    /**
     * The rows {@link #rewindTo} deleted, and the kind of each among them that can hold a side's included answer.
     */
    private record Rewound(List<Long> ids, List<Message.Kind> answers) {}

    /**
     * Deletes {@code messageId} and every row after it in {@code parentId}, their attachments' rows with them, and
     * takes them off the parent's count; what it deleted, none when it is gone. In the caller's transaction, under the
     * parent's line lock, so it runs six statements however many rows follow, beside those that find the attachments'
     * files; a bulk delete leaves the search index, and the sides whose answers it took out, to the caller once it
     * commits, and those files, with a generated image's copy for the model, to that commit.
     */
    private static Rewound rewindTo(long parentId, long messageId) {
        var em = JPA.em();
        var ids = em.createQuery("SELECT m.id FROM Message m WHERE m.conversation.id = :parent AND m.id >= :from",
                Long.class).setParameter("parent", parentId).setParameter("from", messageId).getResultList();
        if (!ids.contains(messageId)) return new Rewound(List.of(), List.of());
        var answers = em.createQuery("SELECT m.messageKind, m.metadata FROM Message m WHERE m.conversation.id = :parent"
                        + " AND m.id >= :from AND m.messageKind IN :kinds", Object[].class)
                .setParameter("parent", parentId).setParameter("from", messageId)
                .setParameter("kinds", answerKinds()).getResultList().stream()
                .map(row -> new Message.Kind((String) row[0], (String) row[1])).toList();
        var attachments = em.createQuery("SELECT a FROM MessageAttachment a JOIN FETCH a.message m"
                        + " JOIN FETCH m.conversation c JOIN FETCH c.agent WHERE c.id = :parent AND m.id >= :from",
                MessageAttachment.class).setParameter("parent", parentId).setParameter("from", messageId).getResultList();
        AttachmentService.deleteFilesAfterCommit(attachments);
        ToolImageDeletion.deleteCopiesForModelAfterCommit(attachments);
        // Its own statement, not the database's cascade: a JPQL delete evicts the cached attachments too.
        em.createQuery("DELETE FROM MessageAttachment a WHERE a.message.id IN (SELECT m.id FROM Message m"
                        + " WHERE m.conversation.id = :parent AND m.id >= :from)")
                .setParameter("parent", parentId).setParameter("from", messageId).executeUpdate();
        int deleted = em.createQuery("DELETE FROM Message m WHERE m.conversation.id = :parent AND m.id >= :from")
                .setParameter("parent", parentId).setParameter("from", messageId).executeUpdate();
        ConversationService.countRows(parentId, -deleted);
        return new Rewound(ids, answers);
    }

    private sealed interface ToSend permits Included, NotSent {}

    private record Included(String content, Message.Kind kind, Agent agent, String peerId) implements ToSend {}

    private record NotSent(Again why) implements ToSend {}

    /**
     * The included answer {@code messageId} as its request is queued again, or why it is not; in the caller's
     * transaction. One steered into a reply goes again as an included answer, under the line naming its side, as a
     * plain steered request goes again without its Ask's framing.
     */
    private static ToSend includedToSend(long parentId, long messageId) {
        Message row = Message.findById(messageId);
        if (row == null || row.conversation == null || !Long.valueOf(parentId).equals(row.conversation.id)) {
            return new NotSent(Again.NOT_FOUND);
        }
        var included = ConversationService.includedAnswer(row.messageKind, row.metadata);
        boolean steered = !MESSAGE_KIND_INCLUDED.equals(row.messageKind);
        if (!MessageRole.USER.value.equals(row.role) || included == null || row.content == null
                || (steered && included.text() == null)) {
            return new NotSent(Again.NOT_INCLUDED);
        }
        var parent = row.conversation;
        var content = steered ? INCLUDED_FRAME.formatted(included.title(), included.text()) : row.content;
        return new Included(content, new Message.Kind(MESSAGE_KIND_INCLUDED, row.metadata), parent.agent,
                parent.peerId);
    }

    /** Writes the parent's outside-text mark an Include noted; a failure leaves it in memory for the next write. */
    private static void persistReadOutsideContent(long parentId, Agent agent) {
        try {
            ConversationService.persistReadOutsideContent(parentId);
        } catch (RuntimeException e) {
            EventLogger.warn("queue", agent.name, ChannelType.WEB.value,
                    "Conversation %d's outside-text mark from an included answer was not written; it holds until the next write: %s"
                            .formatted(parentId, e.getMessage()));
        }
    }

    private sealed interface ToInclude permits Answer, Refused {}

    /**
     * The answer an Include sends, with what the parent's request is queued as.
     *
     * @param readOutside     whether the side read outside text, which its answer may carry into the parent
     * @param includedThrough the side's earlier included answer, which a failed Include puts back
     * @param includedAt      when that one was included
     */
    private record Answer(long messageId, String title, String text, Agent agent, String peerId, boolean readOutside,
                          @Nullable Long includedThrough, @Nullable Instant includedAt) implements ToInclude {}

    private record Refused(Include why) implements ToInclude {}

    /** The side's latest answer, or why there is none to include; in the caller's transaction. */
    private static ToInclude answerToInclude(long parentId, long sideId) {
        Conversation side = Conversation.findById(sideId);
        Conversation parent = Conversation.findById(parentId);
        if (side == null || parent == null || !Long.valueOf(parentId).equals(side.sideOfId)) {
            return new Refused(Include.NOT_A_SIDE);
        }
        var state = stateOf(side);
        if (state.state() == State.INCLUDED) return new Refused(Include.ALREADY_INCLUDED);
        var last = latestRow(side);
        if (state.state() != State.ANSWERED || last == null || last.content == null) return new Refused(Include.NO_ANSWER);
        return new Answer(last.id, state.title(), last.content, parent.agent, parent.peerId,
                ConversationService.hasReadOutsideContent(sideId), side.sideIncludedThrough, side.sideIncludedAt);
    }

    /** What marking a side's answer included found. */
    private enum Mark {
        /** Marked, or, read again, still the side's latest row as it was marked. */
        MARKED,
        /** Another Include of that answer marked it first. */
        ALREADY,
        /** The side was deleted since its answer was read. */
        GONE,
        /** The side holds a row newer than that answer, so it is no longer the latest (D22). */
        NEWER
    }

    /**
     * Under {@link #MARKING}, before its request takes the parent's line: marks {@code answerId} included while it is
     * still the side's latest row and not yet marked, which refuses the second of two Includes of one answer that both
     * found it answered.
     */
    private static Mark markIncluded(long parentId, long sideId, long answerId) {
        return Tx.run(() -> {
            var latest = stillLatest(parentId, sideId, answerId);
            if (latest != Mark.MARKED) return latest;
            return JPA.em().createQuery("UPDATE Conversation c SET c.sideIncludedThrough = :answer,"
                            + " c.sideIncludedAt = :at WHERE c.id = :id"
                            + " AND (c.sideIncludedThrough IS NULL OR c.sideIncludedThrough <> :answer)")
                    .setParameter("answer", answerId).setParameter("at", AppClock.now()).setParameter("id", sideId)
                    .executeUpdate() > 0 ? Mark.MARKED : Mark.ALREADY;
        });
    }

    /**
     * {@code MARKED} while {@code answerId} is side {@code sideId}'s latest row, else why it is not; in the caller's
     * transaction.
     */
    private static Mark stillLatest(long parentId, long sideId, long answerId) {
        Conversation side = Conversation.findById(sideId);
        if (side == null || !Long.valueOf(parentId).equals(side.sideOfId)) return Mark.GONE;
        var last = latestRow(side);
        return last != null && last.id.equals(answerId) ? Mark.MARKED : Mark.NEWER;
    }

    /**
     * Puts back what {@link #markIncluded} replaced, unless another Include has marked the side since; the failure, or
     * null once put back.
     */
    private static @Nullable RuntimeException unmarkIncluded(long sideId, Answer answer) {
        try {
            Tx.run(() -> JPA.em().createQuery("UPDATE Conversation c SET c.sideIncludedThrough = :was,"
                            + " c.sideIncludedAt = :wasAt WHERE c.id = :id AND c.sideIncludedThrough = :answer")
                    .setParameter("was", answer.includedThrough()).setParameter("wasAt", answer.includedAt())
                    .setParameter("id", sideId).setParameter("answer", answer.messageId()).executeUpdate());
            return null;
        } catch (RuntimeException e) {
            return e;
        }
    }

    /**
     * Once requests of {@code taken} kinds have left {@code parentId}, canceled or cleared from its line, dismissed or
     * dropped from its Interrupted list, deleted from its transcript, dropped by a stop that could not list them, or
     * ended by a turn that never saved them: a side whose included answer went with them, and of which the parent holds
     * no other copy, shows that answer answered again, so it can be included again (JF-955), and a page open on the
     * parent hears of it. A copy is a request or row of the parent naming the side and holding the answer's text. Takes
     * the parent's line lock: never call it holding one.
     */
    public static void takenOut(long parentId, Collection<Message.@Nullable Kind> taken) {
        var sideIds = new LinkedHashSet<Long>();
        for (var kind : taken) {
            var answer = kind == null ? null : ConversationService.includedAnswer(kind.messageKind(), kind.metadata());
            if (answer != null) sideIds.add(answer.sideId());
        }
        recheck(parentId, sideIds, TAKEN_OUT_UNCHECKED);
    }

    /**
     * At boot, once the requests the previous run stored are back in their lines: takes back the mark of each side whose
     * parent holds no copy of its included answer, as {@link #takenOut} says. A request whose stored row could not be
     * written was a copy only in the line a restart loses (JF-1015). Returns how many marks it took back.
     *
     * @param bootCutoff marks from before it belong to a process that no longer runs; a later one's copy may wait in a
     *                   line a DEV reload's fresh classes do not see
     */
    public static int releaseUnheldAfterRestart(Instant bootCutoff) {
        Map<Long, List<Long>> byParent;
        try {
            byParent = Tx.run(() -> JPA.em().createQuery("SELECT c.sideOfId, c.id FROM Conversation c"
                    + " WHERE c.sideIncludedThrough IS NOT NULL AND c.sideOfId IS NOT NULL"
                    + " AND c.sideIncludedAt < :cutoff ORDER BY c.id", Object[].class)
                    .setParameter("cutoff", bootCutoff).getResultList()).stream()
                    .collect(Collectors.groupingBy(row -> (Long) row[0], LinkedHashMap::new,
                            Collectors.mapping(row -> (Long) row[1], Collectors.toUnmodifiableList())));
        } catch (RuntimeException e) {
            EventLogger.warn("queue", "Boot recovery: the side conversations marked included were not read, so none "
                    + "whose answer a restart lost is offered Include again: %s".formatted(e.getMessage()));
            return 0;
        }
        int released = 0;
        for (var marked : byParent.entrySet()) {
            released += recheck(marked.getKey(), marked.getValue(),
                    "Boot recovery: the recheck of side conversation %d of conversation %d failed, so it stays included: %s");
        }
        return released;
    }

    /**
     * Takes back the mark of each of {@code sideIds} whose answer {@code parentId} holds no copy of, as
     * {@link #takenOut} says; how many it took back.
     *
     * @param unchecked the warning for a side whose recheck failed, formatted with its id, the parent's and the cause
     */
    private static int recheck(long parentId, Collection<Long> sideIds, String unchecked) {
        int released = 0;
        for (long sideId : sideIds) {
            try {
                if (releaseUnheld(parentId, sideId)) released++;
            } catch (RuntimeException e) {
                EventLogger.warn("queue", unchecked.formatted(sideId, parentId, e.getMessage()));
            }
        }
        if (released > 0) publish(parentId);
        return released;
    }

    /** Takes back side {@code sideId}'s mark when the parent holds no copy of the answer it marks; whether it did. */
    private static boolean releaseUnheld(long parentId, long sideId) {
        synchronized (MARKING) {
            if (INCLUDING.containsKey(sideId)) {
                RECHECK_OWED.add(sideId);
                return false;
            }
            var marked = Tx.run(() -> markedAnswer(parentId, sideId));
            if (marked == null) return false;
            Predicate<Message.@Nullable Kind> copy = kind -> {
                var answer = kind == null ? null : ConversationService.includedAnswer(kind.messageKind(), kind.metadata());
                return answer != null && answer.sideId() == sideId && marked.text().equals(answer.text());
            };
            if (ConversationQueue.holds(parentId, copy, () -> Tx.run(() -> savedCopy(parentId, copy)))) return false;
            return Tx.run(() -> JPA.em().createQuery("UPDATE Conversation c SET c.sideIncludedThrough = NULL,"
                            + " c.sideIncludedAt = NULL WHERE c.id = :id AND c.sideIncludedThrough = :answer")
                    .setParameter("id", sideId).setParameter("answer", marked.id()).executeUpdate()) > 0;
        }
    }

    private record Marked(long id, String text) {}

    /** The answer side {@code sideId} of {@code parentId} is marked as having included; null when none is. */
    private static @Nullable Marked markedAnswer(long parentId, long sideId) {
        Conversation side = Conversation.findById(sideId);
        if (side == null || !Long.valueOf(parentId).equals(side.sideOfId) || side.sideIncludedThrough == null) return null;
        Message answer = Message.findById(side.sideIncludedThrough);
        return answer == null || answer.content == null ? null : new Marked(answer.id, answer.content);
    }

    /**
     * Whether a request of {@code parentId} that {@code copy} matches is saved, as a row of its transcript or an
     * Interrupted entry. Not a waiting request's stored row: the line holds each of those, and a stopped one's lasts
     * until its turn ends, which may be long after its Interrupted entry was dismissed.
     */
    private static boolean savedCopy(long parentId, Predicate<Message.@Nullable Kind> copy) {
        var rows = new ArrayList<Object[]>(JPA.em().createQuery("SELECT m.messageKind, m.metadata FROM Message m"
                        + " WHERE m.conversation.id = :parent AND m.messageKind IN :kinds", Object[].class)
                .setParameter("parent", parentId).setParameter("kinds", answerKinds()).getResultList());
        rows.addAll(JPA.em().createQuery("SELECT r.messageKind, r.metadata FROM InterruptedRequest r"
                        + " WHERE r.conversation.id = :parent AND r.messageKind IS NOT NULL", Object[].class)
                .setParameter("parent", parentId).getResultList());
        return rows.stream().anyMatch(row -> copy.test(new Message.Kind((String) row[0], (String) row[1])));
    }

    /** The kinds of a row that can hold a side's included answer: its own, and each steer's (JF-692). */
    private static List<String> answerKinds() {
        return Stream.concat(Stream.of(MESSAGE_KIND_INCLUDED),
                Arrays.stream(ConversationQueue.SteerForm.values()).map(form -> form.messageKind)).toList();
    }

    /** {@code parentId}'s sides as {@link #list} orders them; in the caller's transaction. */
    private static List<Conversation> ordered(long parentId) {
        List<Conversation> sides = Conversation.find("sideOfId = ?1 ORDER BY id DESC", parentId).fetch();
        var out = new ArrayList<>(sides);
        out.sort(Comparator.comparing((Conversation c) -> c.sideOrder, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparingLong(c -> -c.id));
        return out;
    }

    /** Each side among {@code conversations} by id, with its parent; the caller's transaction reads the parents. */
    public static Map<Long, Parent> parentsOf(Collection<Conversation> conversations) {
        var parentIds = conversations.stream().map(c -> c.sideOfId).filter(Objects::nonNull).distinct().toList();
        if (parentIds.isEmpty()) return Map.of();
        var titles = new HashMap<Long, @Nullable String>();
        for (var row : JPA.em().createQuery("SELECT c.id, c.preview FROM Conversation c WHERE c.id IN :ids",
                Object[].class).setParameter("ids", parentIds).getResultList()) {
            titles.put((Long) row[0], (String) row[1]);
        }
        var out = new HashMap<Long, Parent>();
        for (var c : conversations) {
            if (c.sideOfId == null) continue;
            boolean deleted = !titles.containsKey(c.sideOfId);
            var title = deleted ? c.sideOfTitle : titles.get(c.sideOfId);
            out.put(c.id, new Parent(c.sideOfId, title != null ? title : "", deleted));
        }
        return out;
    }

    /** Tells a chat page open on {@code parentId} that its Side list changed. */
    public static void publish(long parentId) {
        NotificationBus.publishDetached(NotificationBus.BUS_CONVERSATION_SIDES, Map.of("conversationId", parentId));
    }

    /** Drops what is held of the deleted conversations {@code ids}. */
    public static void forget(Collection<Long> ids) {
        ids.forEach(FAILURES::remove);
        SideThreads.sidesDeleted(ids);
    }

    /** Copies the parent as {@link SideConversations} says, then adds {@code continued}'s question and answer, if any. */
    private static @Nullable Started fork(Agent agent, long parentId, String title, String peerId,
                                          SideThreads.@Nullable Exchange continued) {
        var made = new Long[1];
        var workspace = AgentService.workspacePath(agent.name);
        try {
            return Tx.run(() -> {
                var parent = ConversationService.findById(parentId);
                if (parent == null) return null;
                var side = ConversationService.create(agent, ChannelType.WEB.value, peerId);
                made[0] = side.id;
                side.sideOfId = parent.id;
                side.sideOfTitle = parent.preview;
                side.preview = ConversationService.previewOf(title);
                side.modelProviderOverride = parent.modelProviderOverride;
                side.modelIdOverride = parent.modelIdOverride;
                side.thinkingModeOverride = parent.thinkingModeOverride;
                // A parent held to a task's tool list holds its sides to it as well.
                side.enabledToolNames = parent.enabledToolNames;
                // In the transaction that copies the rows, which may hold the outside text that marked the parent.
                if (ConversationService.hasReadOutsideContent(parent.id)) ConversationService.markReadOutsideContent(side.id);
                var segments = SessionCompaction.findLive(parent);
                for (var segment : segments) copySegment(segment, side);
                var copy = new RowCopy(side, workspace, new HashMap<>());
                var quoted = segments.isEmpty() ? null : copyQuoted(parent, side, copy);
                var loaded = copyBeforeRunningTurn(parentId, parent, side, copy);
                var firstLoaded = loaded.first();
                var lastLoaded = loaded.last();
                var last = lastLoaded != null ? lastLoaded : quoted;
                side.sideInheritedThrough = last != null ? last.id : null;
                var exchangeAt = continued == null ? null : appendExchange(side, continued, last);
                // A floor, as the parent has one: a history that opens past it on a tool call then leads with the note a
                // provider needs before an assistant row (JF-236), and the quote reads the rows behind it.
                if (parent.compactionSince != null) {
                    side.compactionSince = firstLoaded != null ? firstLoaded.createdAt
                            : Objects.requireNonNullElseGet(exchangeAt, AppClock::now);
                }
                side.save();
                return new Started(side.id, side.preview, false);
            });
        } catch (RuntimeException e) {
            if (made[0] != null) discardFiles(agent.name, workspace, made[0]);
            throw e;
        }
    }

    /**
     * Copies the rows of the user's summarized words that the parent's next turn quotes beside the summary (JF-418), so
     * they sit behind the side's floor as they do there; returns the last copy, or null when it copied none.
     */
    private static @Nullable Message copyQuoted(Conversation parent, Conversation side, RowCopy copy) {
        Message last = null;
        int copied = 0;
        var quote = AgentPromptPreparer.userQuote(parent);
        for (var row : SessionCompactor.quotedUserMessages(parent, quote).reversed()) {
            last = copy.of(row);
            copied++;
        }
        ConversationService.countRows(side, copied);
        return last;
    }

    /** The first and the last row a side copied from before its parent's running turn; null where it copied none. */
    private record Loaded(@Nullable Message first, @Nullable Message last) {}

    /**
     * Copies the parent's rows from before its running turn, whose request and what it has saved so far are its, not
     * yet the conversation's. Read again after the rows: a turn that took the parent meanwhile may have put its request
     * among them.
     */
    private static Loaded copyBeforeRunningTurn(long parentId, Conversation parent, Conversation side, RowCopy copy) {
        var rows = ConversationService.loadRecentMessagesBefore(parent, ConversationQueue.runningSince(parentId));
        var forkAt = ConversationQueue.runningSince(parentId);
        Message first = null;
        Message last = null;
        int copied = 0;
        for (var row : rows) {
            if (forkAt != null && !row.createdAt.isBefore(forkAt)) break;
            last = copy.of(row);
            if (first == null) first = last;
            copied++;
        }
        ConversationService.countRows(side, copied);
        return new Loaded(first, last);
    }

    private static void discardFiles(String agentName, Path workspace, long sideId) {
        AttachmentService.deleteConversationAttachments(agentName, sideId);
        try {
            ToolImages.deleteTaken(workspace, ToolImages.TakenIn.CONVERSATION, Set.of(sideId));
        } catch (IOException e) {
            EventLogger.warn("tool", agentName, ChannelType.WEB.value,
                    "The image copies of side conversation %d, which did not start, were not deleted: %s"
                            .formatted(sideId, e.getMessage()));
        }
    }

    /**
     * Appends {@code exchange}'s question and answer to {@code side}, and returns the time both are dated at: the
     * question's own, or just after {@code last}, the newest row the side inherits, when a parent row saved after the
     * question would otherwise sort behind it. Strictly after: a floor loads createdAt >= it and the quote reads
     * createdAt < it, so a floor on the exchange that tied an inherited row would load that row past the floor and drop
     * it from the quote.
     */
    private static Instant appendExchange(Conversation side, SideThreads.Exchange exchange, @Nullable Message last) {
        var at = last == null || exchange.askedAt().isAfter(last.createdAt) ? exchange.askedAt()
                : last.createdAt.plusMillis(1);
        datedAt(ConversationService.appendUserMessage(side, exchange.question()), at);
        datedAt(ConversationService.appendAssistantMessage(side, exchange.answer(), null), at);
        return at;
    }

    private static void datedAt(Message row, Instant at) {
        // The column is not updatable, and a new row's @PrePersist dates it now.
        JPA.em().createQuery("UPDATE Message m SET m.createdAt = :at WHERE m.id = :id")
                .setParameter("at", at)
                .setParameter("id", row.id)
                .executeUpdate();
        row.createdAt = at;
    }

    private static void copySegment(SessionCompaction from, Conversation into) {
        var copy = new SessionCompaction();
        copy.conversation = into;
        copy.turnCount = from.turnCount;
        copy.summaryTokens = from.summaryTokens;
        copy.model = from.model;
        copy.summary = from.summary;
        copy.compactedAt = from.compactedAt;
        copy.coversFrom = from.coversFrom;
        copy.coversTo = from.coversTo;
        copy.save();
    }

    /**
     * Copies the parent's rows into {@code into}, each dated as its row is and with copies of its uploads and of the
     * tool images it names, which deleting the parent would otherwise take from the side ({@code images} maps each
     * image's name to its copy's).
     */
    private record RowCopy(Conversation into, Path workspace, Map<String, String> images) {

        Message of(Message from) {
            var row = new Message();
            row.conversation = into;
            row.subagentRunId = from.subagentRunId;
            row.role = from.role;
            row.toolCalls = from.toolCalls;
            row.reasoning = from.reasoning;
            row.messageKind = from.messageKind;
            row.metadata = from.metadata;
            // The parent's replies were paid for there: a copy of their usage would count each twice in the costs.
            row.usageJson = null;
            row.truncated = from.truncated;
            row.receivedAt = from.receivedAt;
            try {
                row.content = imagesCopied(from.content);
                row.toolResults = imagesCopied(from.toolResults);
                row.toolResultStructured = imagesCopied(from.toolResultStructured);
                row.roundText = imagesCopied(from.roundText);
                row.save();
                if (from.attachments != null) {
                    for (var attachment : from.attachments) AttachmentService.copyInto(attachment, row).save();
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            datedAt(row, from.createdAt);
            return row;
        }

        private @Nullable String imagesCopied(@Nullable String text) throws IOException {
            return ToolImages.copyConversationImages(text, workspace, into.id, images);
        }
    }

    private static AgentRunner.StreamingCallbacks callbacks(Agent agent, long parentId, long sideId) {
        return new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                _ -> publish(parentId),
                error -> {
                    FAILURES.put(sideId, new Failure(AppClock.now(),
                            ChannelErrorTemplates.forTurnFailure(error).whatBroke()));
                    EventLogger.error("channel", agent.name, ChannelType.WEB.value,
                            "Side conversation %d turn error: %s".formatted(sideId, error.getMessage()));
                    publish(parentId);
                },
                () -> publish(parentId));
    }

    /** The side's newest row of its own, a request, a reply or a tool result; null when it has none. */
    private static @Nullable Message latestRow(Conversation side) {
        var floor = side.sideInheritedThrough != null ? side.sideInheritedThrough : 0L;
        List<Message> newest = Message.find("conversation = ?1 AND id > ?2 AND role IN (?3, ?4, ?5)"
                        + " ORDER BY createdAt DESC, id DESC", side, floor, MessageRole.USER.value,
                MessageRole.ASSISTANT.value, MessageRole.TOOL.value).fetch(1);
        return newest.isEmpty() ? null : newest.getFirst();
    }

    private static Side stateOf(Conversation side) {
        var title = side.preview != null ? side.preview : "";
        var since = ConversationQueue.runningSince(side.id);
        if (since != null) return new Side(side.id, title, State.RUNNING, since.toString(), null);
        var last = latestRow(side);
        var failure = FAILURES.get(side.id);
        if (failure != null && (last == null || !failure.at().isBefore(last.createdAt))) {
            return new Side(side.id, title, State.FAILED, failure.at().toString(), failure.reason());
        }
        if (last == null) return new Side(side.id, title, State.FAILED, side.createdAt.toString(), NO_REPLY);
        var at = last.createdAt.toString();
        boolean reply = MessageRole.ASSISTANT.value.equals(last.role);
        if (reply && ConversationService.MESSAGE_KIND_STOP_MARKER.equals(last.messageKind)) {
            return new Side(side.id, title, State.FAILED, at, STOPPED);
        }
        if (reply && last.content != null && !last.content.isBlank()
                && (last.toolCalls == null || last.toolCalls.isBlank())) {
            if (last.id.equals(side.sideIncludedThrough) && side.sideIncludedAt != null) {
                return new Side(side.id, title, State.INCLUDED, side.sideIncludedAt.toString(), null);
            }
            return new Side(side.id, title, State.ANSWERED, at, null);
        }
        return new Side(side.id, title, State.FAILED, at, NO_REPLY);
    }
}
