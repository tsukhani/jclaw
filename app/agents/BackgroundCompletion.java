package agents;

import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import utils.AppClock;

import java.util.Collections;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * How a background completion reaches the chat that started it: an async subagent or coding run ending, a task
 * run's report, a scrape job ending (JF-206). {@link #post} saves its notice and {@link #wake} starts the turn that
 * reads it, once the turn holding the conversation, and every message queued before the wake, has run.
 *
 * <p>Each notice is read by the turn its own wake starts, and by no turn before it: until then the model never sees
 * it, and the turn takes it by moving it after every row saved so far. A notice that landed while another turn ran
 * is then the woken turn's last input, not a line inside that turn, and two that land together are read one turn
 * each, in the order they were saved.
 */
public final class BackgroundCompletion {

    /** Whether a subagent or coding run the agent did not wait for wakes it too; unset is off. */
    public static final String WAKE_KEY = "subagent.wakeOnCompletion";

    private static final String EVENT_CATEGORY = "agent";

    // Notices saved and not yet taken, oldest first, by conversation. Kept in memory: a restart drops the wakes
    // too, and every notice left is then an ordinary row.
    private static final ConcurrentHashMap<Long, SortedSet<Long>> UNTAKEN = new ConcurrentHashMap<>();

    private BackgroundCompletion() {}

    /** Whether {@link #WAKE_KEY} is on: a completion nobody waited for wakes its agent as one waited for does. */
    public static boolean wakesOnEveryCompletion() {
        return ConfigService.getBoolean(WAKE_KEY, false);
    }

    /**
     * Save {@code content} in {@code conversation} as a USER-role notice of {@code messageKind}, held for the turn the
     * next {@link #wake} of the conversation starts. Call inside the transaction that records the completion, and
     * wake once it commits.
     *
     * @return the saved row, which the caller may still change inside the same transaction
     */
    public static Message post(Conversation conversation, String content, String messageKind, String metadata) {
        var message = ConversationService.appendMessage(conversation, MessageRole.USER, content, null, null, null);
        message.messageKind = messageKind;
        message.metadata = metadata;
        message.save();
        // Before the commit, so no turn reads the row before its own does.
        UNTAKEN.compute(conversation.id, (_, ids) -> with(ids, message.id));
        return message;
    }

    /**
     * Wake {@code agent} to read {@code conversation}'s oldest notice: at once, or, while a turn holds the
     * conversation, once the messages queued ahead of it have run. Its reply goes out on the conversation's channel.
     *
     * @param ownerInitiated whether the turn that started the background work was the owner's, which the woken turn
     *                       runs as
     */
    public static void wake(Agent agent, Conversation conversation, boolean ownerInitiated) {
        DangerousActionGate.withOwnerInitiated(ownerInitiated, () -> {
            AgentRunner.resumeAndDeliver(agent, conversation);
            return null;
        });
    }

    /**
     * Take {@code conversationId}'s oldest notice for the woken turn about to load its history, which owns the
     * conversation: it moves after every row saved so far. Nothing when no notice waits.
     */
    static void takeNext(Long conversationId) {
        for (var id = poll(conversationId); id != null; id = poll(conversationId)) {
            var taken = id;
            try {
                // None when the transaction that saved it rolled back, or the row is gone: the next one is this wake's.
                if (Tx.run(() -> moveToEnd(taken)) == 1) return;
            } catch (RuntimeException e) {
                EventLogger.warn(EVENT_CATEGORY, "Notice %d in conversation %d is read where it was saved: %s"
                        .formatted(taken, conversationId, e.getMessage()));
                return;
            }
        }
    }

    /**
     * {@code count} wakes of {@code conversationId} left its queue without running: as many notices stop waiting,
     * oldest first, and every turn reads them where they were saved.
     */
    public static void wakesDropped(Long conversationId, int count) {
        // Released where they were saved: no turn owns the conversation for them.
        for (int i = 0; i < count; i++) {
            if (poll(conversationId) == null) return;
        }
    }

    /** The ids of {@code conversationId}'s notices that no turn may read yet. */
    static Set<Long> untaken(Long conversationId) {
        return UNTAKEN.getOrDefault(conversationId, Collections.emptySortedSet());
    }

    private static @Nullable Long poll(Long conversationId) {
        var taken = new AtomicReference<@Nullable Long>();
        UNTAKEN.computeIfPresent(conversationId, (_, ids) -> {
            var rest = new TreeSet<>(ids);
            taken.set(rest.pollFirst());
            return rest.isEmpty() ? null : Collections.unmodifiableSortedSet(rest);
        });
        return taken.get();
    }

    private static int moveToEnd(Long id) {
        return JPA.em().createQuery("UPDATE Message m SET m.createdAt = :now WHERE m.id = :id")
                .setParameter("now", AppClock.now())
                .setParameter("id", id)
                .executeUpdate();
    }

    private static SortedSet<Long> with(@Nullable SortedSet<Long> ids, Long id) {
        var next = ids == null ? new TreeSet<Long>() : new TreeSet<>(ids);
        next.add(id);
        return Collections.unmodifiableSortedSet(next);
    }
}
