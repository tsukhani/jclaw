package agents;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTurnStream;
import services.EventLogger;
import services.TaskRunReports;
import services.Tx;
import services.scrape.ScrapeJobService;
import tools.SubagentSpawnTool;
import utils.AppClock;
import utils.JsonArgs;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * How a background completion reaches the chat that started it: an async subagent or coding run ending, a task
 * run's report, a scrape job ending (JF-206). {@link #post} saves its notice and {@link #wake} starts the turn that
 * reads it, once the turn holding the conversation, and every message queued before the wake, has run.
 *
 * <p>Each notice is read by the turn its own wake starts, and by no turn before it: until then the model never sees
 * it, and the turn takes it by moving it after every row saved so far. A notice that landed while another turn ran
 * is then the woken turn's last input, not a line inside that turn, and two that land together are read one turn
 * each, in the order their wakes queued. Only the model's order moves: the chat lists a notice where it arrived.
 */
public final class BackgroundCompletion {

    /** Whether a subagent or coding run the agent did not wait for wakes it too; unset is off. */
    public static final String WAKE_KEY = "subagent.wakeOnCompletion";

    private static final String EVENT_CATEGORY = "agent";

    // What MessageHydrator keeps out of a tool round: a notice no turn took stays where it was saved.
    private static final Set<String> NOTICE_KINDS = Set.of(SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE,
            TaskRunReports.MESSAGE_KIND_RESULT, ScrapeJobService.MESSAGE_KIND_COMPLETE);

    // Notices saved and not yet moved to the end by their turn, by conversation. Kept in memory: a restart drops the
    // wakes too, and every notice left is then an ordinary row.
    private static final ConcurrentHashMap<Long, Set<Long>> HELD = new ConcurrentHashMap<>();
    // The held notices a turn has taken and is moving to the end, which no release or withdraw reaches. Changed only
    // inside HELD's compute for the notice's conversation, so a take and a release or withdraw never both win.
    private static final Set<Long> TAKING = ConcurrentHashMap.newKeySet();
    // By conversation, the compaction plans reading its rows and the takes ended there since the first of them began,
    // each counted before its notice stops being held (JF-821). Only a read in flight keeps an entry, so a count never
    // goes back to a value a read saw before a take.
    private static final ConcurrentHashMap<Long, PlanReads> PLAN_READS = new ConcurrentHashMap<>();
    private record PlanReads(int plans, long takesEnded) {}
    private static final ConcurrentHashMap<Long, Runnable> UNREAD_DELIVERIES = new ConcurrentHashMap<>();

    private static final ScopedValue<Runnable> WHILE_TAKING_FOR_TEST = ScopedValue.newInstance();

    private BackgroundCompletion() {}

    /**
     * Run {@code body} with {@code whileTaking} run by each {@link #take} it makes, once the notice is taken and before
     * its move to the end commits, so a test can run a compaction in between.
     */
    public static <T> T callWithTakeHookForTest(Runnable whileTaking, Supplier<T> body) {
        return ScopedValue.where(WHILE_TAKING_FOR_TEST, whileTaking).call(body::get);
    }

    /** Whether {@link #WAKE_KEY} is on: a completion nobody waited for wakes its agent as one waited for does. */
    public static boolean wakesOnEveryCompletion() {
        return ConfigService.getBoolean(WAKE_KEY, false);
    }

    /**
     * Save {@code content} in {@code conversation} as a USER-role notice of {@code messageKind}, held for the turn
     * {@link #wake} starts for it, and cue the conversation's views to read it once it commits: no turn's frames carry
     * it. Call inside the transaction that records the completion, and wake once it commits.
     *
     * @param messageKind one of the kinds {@link #isNotice} knows: a subagent announce, a task run's result or a scrape
     *                    job's completion
     * @return the saved row, which the caller may still change inside the same transaction; its id is the notice
     */
    public static Message post(Conversation conversation, String content, String messageKind, String metadata) {
        if (!NOTICE_KINDS.contains(messageKind)) {
            throw new IllegalArgumentException("Not a background completion's message kind: " + messageKind);
        }
        var message = ConversationService.appendMessage(conversation, MessageRole.USER, content, null, null, null);
        message.messageKind = messageKind;
        message.metadata = metadata;
        message.save();
        // Before the commit, so no turn reads the row before its own does.
        HELD.compute(conversation.id, (_, ids) -> with(ids, message.id));
        ConversationTurnStream.rowsSaved(conversation.id);
        return message;
    }

    /**
     * What sends notice {@code noticeId} on if no turn reads it: its wake is dropped from the queue, or fails before
     * its turn starts. Register before waking.
     */
    public static void whenUnread(Long noticeId, Runnable delivery) {
        UNREAD_DELIVERIES.put(noticeId, delivery);
    }

    /**
     * Wake {@code agent} to read notice {@code noticeId} in {@code conversation}: at once, or, while a turn holds the
     * conversation, once the messages queued ahead of it have run. Its reply goes out on the conversation's channel.
     * Nothing when the notice was {@link #withdraw withdrawn}.
     *
     * @param ownerInitiated whether the turn that started the background work was the owner's in {@code conversation},
     *                       which the woken turn runs as
     */
    public static void wake(Agent agent, Conversation conversation, Long noticeId, boolean ownerInitiated) {
        if (!untaken(conversation.id).contains(noticeId)) return;
        try {
            DangerousActionGate.withOwnerInitiated(ownerInitiated, conversation, () -> {
                AgentRunner.resumeAndDeliver(agent, conversation, noticeId);
                return null;
            });
        } catch (RuntimeException e) {
            release(conversation.id, noticeId);
            throw e;
        }
    }

    /**
     * The woken turn's first step, which owns the conversation: notice {@code noticeId} moves after every row saved
     * so far. False when it was withdrawn, and the turn has nothing to read. The notice stays held until the move's
     * transaction ends: a compaction that found it unheld before the move committed would summarize it where it was
     * saved, and the turn would read it there and again at the end (JF-821). Call outside a transaction: inside one the
     * notice is held until the caller's ends, and a history the turn loads before that leaves its own notice out.
     */
    static boolean take(Long conversationId, Long noticeId) {
        if (!claim(conversationId, noticeId)) return false;
        UNREAD_DELIVERIES.remove(noticeId);
        try {
            if (WHILE_TAKING_FOR_TEST.isBound()) WHILE_TAKING_FOR_TEST.get().run();
            Tx.run(() -> moveToEnd(noticeId));
        } catch (RuntimeException e) {
            EventLogger.warn(EVENT_CATEGORY, "Notice %d in conversation %d is read where it was saved: %s"
                    .formatted(noticeId, conversationId, e.getMessage()));
        } finally {
            Tx.afterCompletion(_ -> endTake(conversationId, noticeId));
        }
        return true;
    }

    /**
     * {@code read}'s result, run again until no take in conversation {@code conversationId} ends while it runs. A read
     * that loaded a notice's row before its take's move committed and then found the notice unheld would put it in a
     * summary where it was saved, while its turn reads it at the end (JF-821). Call outside a transaction, so a second
     * run reads the rows afresh.
     */
    public static <T> T readBetweenTakes(Long conversationId, Supplier<T> read) {
        PLAN_READS.merge(conversationId, new PlanReads(1, 0),
                (reads, _) -> new PlanReads(reads.plans() + 1, reads.takesEnded()));
        try {
            while (true) {
                long before = takesEnded(conversationId);
                var result = read.get();
                if (takesEnded(conversationId) == before) return result;
            }
        } finally {
            PLAN_READS.computeIfPresent(conversationId,
                    (_, reads) -> reads.plans() == 1 ? null : new PlanReads(reads.plans() - 1, reads.takesEnded()));
        }
    }

    /**
     * No turn will take notice {@code noticeId}: every turn reads it where it was saved, or on the floor of a compaction
     * that summarized past it ({@link #keepAboveFloor}), and what {@link #whenUnread} registered for it sends it on.
     */
    public static void release(Long conversationId, Long noticeId) {
        if (!unhold(conversationId, noticeId)) return;
        var delivery = UNREAD_DELIVERIES.remove(noticeId);
        if (delivery == null) return;
        // Off the thread that dropped the wake, an inbound message's or a stop's, which a channel send would hold up.
        Thread.ofVirtual().name("notice-delivery-" + noticeId).inheritInheritableThreadLocals(false).start(() -> {
            try {
                delivery.run();
            } catch (RuntimeException e) {
                EventLogger.warn(EVENT_CATEGORY, "Notice %d in conversation %d was not sent on: %s"
                        .formatted(noticeId, conversationId, e.getMessage()));
            }
        });
    }

    /**
     * Withdraw notice {@code noticeId}, which its agent has read another way, and the wake queued for it: every turn
     * reads it where it was saved, and nothing sends it on.
     *
     * @return false when a turn has already taken it, or it was released
     */
    public static boolean withdraw(Long conversationId, Long noticeId) {
        if (!unhold(conversationId, noticeId)) return false;
        UNREAD_DELIVERIES.remove(noticeId);
        ConversationQueue.withdrawWake(conversationId, noticeId);
        return true;
    }

    /**
     * Move each of notices {@code noticeIds} saved before {@code floor} onto it, in the caller's transaction (JF-732). A
     * compaction leaves a notice no turn has read out of its summary, and below the floor it then sets, a notice whose
     * wake never runs would reach no turn and no later summary. One its turn has taken is past the floor and stays.
     */
    public static void keepAboveFloor(Set<Long> noticeIds, Instant floor) {
        if (noticeIds.isEmpty()) return;
        JPA.em().createQuery("UPDATE Message m SET m.createdAt = :floor WHERE m.id IN :ids AND m.createdAt < :floor")
                .setParameter("floor", floor)
                .setParameter("ids", noticeIds)
                .executeUpdate();
    }

    /**
     * What started the background work a notice reports, which the Queue panel names on the running item of the turn its
     * wake starts, since that turn did not start from the operator (JF-205, M1-13).
     *
     * @param kind {@code task}, {@code subagent} or {@code scrape}
     * @param name the task's name, the subagent run's label or the scraped address; null when the notice names none
     */
    public record Origin(String kind, @Nullable String name) {}

    /** The origin of notice {@code noticeId}; null when its row is gone or is no notice. */
    public static @Nullable Origin originOf(Long noticeId) {
        return Tx.run(() -> {
            Message message = Message.findById(noticeId);
            if (message == null || !isNotice(message)) return null;
            var kind = switch (message.messageKind) {
                case TaskRunReports.MESSAGE_KIND_RESULT -> "task";
                case SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE -> "subagent";
                case ScrapeJobService.MESSAGE_KIND_COMPLETE -> "scrape";
                default -> null;
            };
            if (kind == null) return null;
            var field = switch (kind) {
                case "task" -> "taskName";
                case "subagent" -> "label";
                default -> "url";
            };
            return new Origin(kind, nameIn(message.metadata, field));
        });
    }

    private static @Nullable String nameIn(@Nullable String metadata, String field) {
        if (metadata == null) return null;
        try {
            var parsed = JsonParser.parseString(metadata);
            if (!(parsed instanceof JsonObject object)) return null;
            var name = JsonArgs.optString(object, field);
            return name == null || name.isBlank() ? null : name;
        } catch (JsonParseException _) {
            return null;
        }
    }

    /** Whether {@code message} is a USER-role notice of a background completion, taken or not. */
    public static boolean isNotice(Message message) {
        // Set.of refuses contains(null), and most rows carry no kind.
        return message.messageKind != null && MessageRole.USER.value.equals(message.role)
                && NOTICE_KINDS.contains(message.messageKind);
    }

    /** The ids of {@code conversationId}'s notices that no turn may read yet. */
    public static Set<Long> untaken(Long conversationId) {
        return HELD.getOrDefault(conversationId, Set.of());
    }

    /** Take held notice {@code noticeId} for its turn, which leaves it held: false when it is not held, or taken. */
    private static boolean claim(Long conversationId, Long noticeId) {
        var claimed = new AtomicBoolean();
        HELD.computeIfPresent(conversationId, (_, ids) -> {
            if (ids.contains(noticeId)) claimed.set(TAKING.add(noticeId));
            return ids;
        });
        return claimed.get();
    }

    /** End the take of notice {@code noticeId}: counted for each plan reading its conversation, then no longer held. */
    private static void endTake(Long conversationId, Long noticeId) {
        HELD.computeIfPresent(conversationId, (_, ids) -> {
            TAKING.remove(noticeId);
            PLAN_READS.computeIfPresent(conversationId,
                    (_, reads) -> new PlanReads(reads.plans(), reads.takesEnded() + 1));
            return without(ids, noticeId);
        });
    }

    private static long takesEnded(Long conversationId) {
        var reads = PLAN_READS.get(conversationId);
        return reads == null ? 0 : reads.takesEnded();
    }

    private static boolean unhold(Long conversationId, Long noticeId) {
        var removed = new AtomicBoolean();
        HELD.computeIfPresent(conversationId, (_, ids) -> {
            if (!ids.contains(noticeId) || TAKING.contains(noticeId)) return ids;
            removed.set(true);
            return without(ids, noticeId);
        });
        return removed.get();
    }

    private static @Nullable Set<Long> without(Set<Long> ids, Long id) {
        var rest = new HashSet<>(ids);
        rest.remove(id);
        return rest.isEmpty() ? null : Set.copyOf(rest);
    }

    private static int moveToEnd(Long id) {
        return JPA.em().createQuery("UPDATE Message m SET m.createdAt = :now WHERE m.id = :id")
                .setParameter("now", AppClock.now())
                .setParameter("id", id)
                .executeUpdate();
    }

    private static Set<Long> with(@Nullable Set<Long> ids, Long id) {
        var next = ids == null ? new HashSet<Long>() : new HashSet<>(ids);
        next.add(id);
        return Set.copyOf(next);
    }
}
