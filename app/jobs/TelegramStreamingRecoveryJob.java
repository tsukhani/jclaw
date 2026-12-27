package jobs;

import channels.TelegramChannel;
import models.Conversation;
import models.TelegramBinding;
import org.jspecify.annotations.Nullable;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import play.db.jpa.NoTransaction;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import services.ConversationQueue;
import services.EventLogger;
import services.InboundRecoverySweep;
import services.SystemEventDelivery;
import services.SystemEvents;
import services.Tx;
import utils.AotTraining;

import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * JCLAW-95: finalize Telegram streaming placeholders left orphaned by a JVM
 * crash or restart.
 *
 * <p>When the {@code TelegramStreamingSink} sends its initial placeholder
 * message it writes the (messageId, chatId) onto the {@code Conversation}
 * row. On seal / errorFallback the columns are cleared. If the process dies
 * between those two points the placeholder sits on Telegram indefinitely
 * as "partial text..." — unsealed, unedited, confusing.
 *
 * <p>This job runs once at application startup. It scans for conversations
 * with a non-null {@code activeStreamMessageId}, looks up the agent's
 * {@link TelegramBinding} for its bot token, and edits each orphan with a
 * short note so the user sees closure on the interrupted turn rather than
 * a ghost message. Failures per row are swallowed — a stale placeholder
 * that Telegram no longer knows about (e.g., user deleted the chat) just
 * produces a logged warning and we continue.
 *
 * <p>It is also the boot sweep (JCLAW-1521): after the placeholders,
 * {@link InboundRecoverySweep} sends the same note to every other channel
 * turn the restart cut off and re-queues the stored messages that never
 * started. The cutoff is the JVM's start, so nothing this process wrote is
 * touched.
 *
 * <p>JF-354, JF-351: it also claims the {@link SystemEvents} a hand-off that
 * stopped the previous run recorded. The conversation that asked for it is
 * held, its placeholder left unedited, until {@link SystemEventDelivery} has
 * told it and the operator's direct messages that JClaw is back.
 *
 * <p>Runs after {@link DefaultConfigJob} and the priority-0 jobs that
 * register tools and MCP servers, because a re-queued message runs a turn.
 * {@code @NoTransaction} so each write commits on its own, before the
 * re-queued turns that write the same conversations start.
 */
@OnApplicationStart(priority = 50)
@NoTransaction
public class TelegramStreamingRecoveryJob extends Job<Void> {

    private static final String EVENT_CATEGORY_CHANNEL = "channel";
    private static final String CHANNEL_TELEGRAM = "telegram";

    /** User-facing text edited into each orphaned placeholder but the restart asker's. */
    public static final String INTERRUPT_NOTE = InboundRecoverySweep.INTERRUPT_NOTE;

    @Override
    public void doJob() {
        boot();
    }

    /** The boot sweep of this JVM, after the hand-off that stopped the previous run; null in a training run. */
    public static @Nullable Swept boot() {
        var runtime = ManagementFactory.getRuntimeMXBean();
        // jclaw.sh stops a training JVM right after its first answered request: a re-queued turn would die mid-call.
        if (AotTraining.isTrainingRun(runtime.getInputArguments())) return null;
        var start = Instant.ofEpochMilli(runtime.getStartTime());
        // After the training check: a restart's training JVM boots first and must leave the event to the real boot.
        return sweep(start, SystemEventDelivery.newest(SystemEvents.claim(start, start.toEpochMilli())));
    }

    /** {@link #sweep(Instant, SystemEvents.SystemEvent)} after a stop no hand-off recorded. */
    public static InboundRecoverySweep.Outcome sweep(Instant bootCutoff) {
        return sweep(bootCutoff, null).outcome();
    }

    /**
     * What the boot sweep did.
     *
     * @param notice the thread {@link SystemEventDelivery#deliver} sends the notice on; null when it sends nothing
     */
    public record Swept(InboundRecoverySweep.Outcome outcome, @Nullable Thread notice) {}

    /**
     * The boot sweep, which tests run with a cutoff and an event of their own: only the boot claims events from the
     * file, so no test takes another's.
     *
     * @param bootCutoff placeholders and rows from before it belong to a process that no longer runs
     * @param event      the hand-off that stopped the previous run; null for none
     */
    public static Swept sweep(Instant bootCutoff, SystemEvents.@Nullable SystemEvent event) {
        var stoppedAt = InboundRecoverySweep.previousRunStopped(bootCutoff);
        var askerId = InboundRecoverySweep.restartAsker(event, bootCutoff, stoppedAt);
        var held = askerId == null || stoppedAt == null ? null
                : InboundRecoverySweep.holdAsker(askerId, bootCutoff, stoppedAt);
        InboundRecoverySweep.Outcome outcome;
        Thread notice = null;
        try {
            var recovered = recoverPlaceholders(bootCutoff, held == null ? null : held.conversationId());
            if (held != null) held = held.withPlaceholder(recovered.askerPlaceholder());
            outcome = InboundRecoverySweep.run(bootCutoff, stoppedAt, recovered.edited(),
                    held == null ? null : held.conversationId());
        } finally {
            // Last, so the asker's restored messages are in its queue, behind the notice, before the hold ends.
            if (event != null) {
                notice = SystemEventDelivery.deliver(event, held, stoppedAt);
            } else if (held != null) {
                ConversationQueue.handOn(held.conversationId(), held.generation());
            }
        }
        return new Swept(outcome, notice);
    }

    /**
     * Visible for tests so they can invoke the recovery pass synchronously
     * without waiting for a JVM restart.
     */
    public static void recoverAll() {
        recoverPlaceholders(null, null);
    }

    /**
     * @param edited           the conversations whose placeholder now carries the interrupt note
     * @param askerPlaceholder the held asker's placeholder, left for its notice; null when it had none
     */
    private record Recovered(Set<Long> edited, InboundRecoverySweep.@Nullable Placeholder askerPlaceholder) {}

    /**
     * Edit every orphaned placeholder from before {@code cutoff} (any, when null) to the interrupt note, but the held
     * asker's, which {@link SystemEventDelivery} edits to its notice once the hand-off's result is known.
     */
    private static Recovered recoverPlaceholders(@Nullable Instant cutoff, @Nullable Long heldAsker) {
        List<Conversation> orphans = Tx.run(() -> cutoff == null
                ? Conversation.find("activeStreamMessageId IS NOT NULL").fetch()
                : Conversation.find("activeStreamMessageId IS NOT NULL AND updatedAt < ?1", cutoff).fetch());
        if (orphans.isEmpty()) return new Recovered(Set.of(), null);

        EventLogger.info(EVENT_CATEGORY_CHANNEL, null, CHANNEL_TELEGRAM,
                "Recovery: %d orphaned streaming placeholder(s) found".formatted(orphans.size()));

        // Fetch all enabled bindings once (agent_id is unique → at most one
        // binding per agent) instead of a per-orphan findByAgent lookup. A
        // disabled binding is simply absent here, which the per-orphan check
        // below treats the same as before (no enabled binding → skip).
        Map<Long, String> tokensByAgentId = Tx.run(() -> tokensByAgentId(TelegramBinding.findAllEnabled()));

        var edited = new HashSet<Long>();
        InboundRecoverySweep.Placeholder askerPlaceholder = null;
        for (var orphan : orphans) {
            try {
                if (orphan.id.equals(heldAsker)) {
                    askerPlaceholder = takePlaceholder(orphan, tokensByAgentId);
                } else if (recoverOne(orphan, tokensByAgentId, INTERRUPT_NOTE)) {
                    edited.add(orphan.id);
                }
            } catch (Exception e) {
                // Per-row failures must not stop the batch. Most commonly the
                // user deleted the chat / message and Telegram 400s us.
                EventLogger.warn(EVENT_CATEGORY_CHANNEL,
                        orphan.agent != null ? orphan.agent.name : null, CHANNEL_TELEGRAM,
                        "Recovery failed for conversation %d (messageId=%s): %s"
                                .formatted(orphan.id, orphan.activeStreamMessageId, e.getMessage()));
            }
        }
        return new Recovered(edited, askerPlaceholder);
    }

    /**
     * Each binding's bot token by its agent's id. A token that did not decrypt reads as null (JCLAW-1455) and is left
     * out: {@code toMap} throws on a null value, and this job failing aborts the boot.
     */
    public static Map<Long, String> tokensByAgentId(List<TelegramBinding> bindings) {
        return bindings.stream()
                .filter(b -> b.botToken != null)
                .collect(Collectors.toUnmodifiableMap(b -> b.agent.id, b -> b.botToken, (first, _) -> first));
    }

    /** Returns whether the placeholder now carries the note. */
    private static boolean recoverOne(Conversation orphan, Map<Long, String> tokensByAgentId, String note)
            throws TelegramApiException {
        var placeholder = takePlaceholder(orphan, tokensByAgentId);
        if (placeholder == null) return false;

        TelegramChannel.editMessageText(placeholder.botToken(), placeholder.chatId(), placeholder.messageId(), note);

        EventLogger.info(EVENT_CATEGORY_CHANNEL, orphan.agent.name, CHANNEL_TELEGRAM,
                "Recovery: note written to orphan messageId=%d for conversation %d"
                        .formatted(placeholder.messageId(), orphan.id));
        return true;
    }

    /** Clear the orphan's checkpoint and return what an edit of its placeholder needs; null when it cannot be edited. */
    private static InboundRecoverySweep.@Nullable Placeholder takePlaceholder(Conversation orphan,
                                                                             Map<Long, String> tokensByAgentId) {
        // Clear the checkpoint first in a separate transaction. If the
        // editMessageText that follows fails, we still want the column cleared so
        // the next boot doesn't re-try indefinitely on a placeholder
        // Telegram will never accept again.
        final Long convId = orphan.id;
        final Integer messageId = orphan.activeStreamMessageId;
        final String chatId = orphan.activeStreamChatId;
        final var agent = orphan.agent;

        Tx.run(() -> {
            var row = (Conversation) Conversation.findById(convId);
            if (row != null) {
                row.activeStreamMessageId = null;
                row.activeStreamChatId = null;
                row.save();
            }
        });

        if (messageId == null || chatId == null || agent == null) return null;

        // Resolve the bot token from the pre-fetched enabled-binding map.
        // A missing entry means the agent has no enabled binding — the
        // placeholder stays visible but we can't edit it without a live
        // token, and re-enabling the binding later won't help (messageId is
        // long gone).
        var botToken = tokensByAgentId.get(agent.id);
        if (botToken == null) {
            EventLogger.info(EVENT_CATEGORY_CHANNEL, agent.name, CHANNEL_TELEGRAM,
                    "Recovery: skipping orphan for conversation %d — no enabled binding with a readable bot token"
                            .formatted(convId));
            return null;
        }
        return new InboundRecoverySweep.Placeholder(botToken, chatId, messageId);
    }
}
