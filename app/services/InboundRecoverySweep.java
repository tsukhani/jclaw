package services;

import agents.QueueDrainOrchestrator;
import agents.SideConversations;
import channels.Channel;
import channels.ChannelRegistry;
import channels.TelegramChannel;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.PendingInbound;
import org.jspecify.annotations.Nullable;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import play.db.jpa.JPA;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What a restart owes the conversations the previous process left (JCLAW-1521). Slack,
 * Telegram and WhatsApp acknowledge a message before JClaw stores it and never send it again, so a
 * turn the restart cut off gets {@link #INTERRUPT_NOTE} on its channel, not a re-run that could
 * repeat what it already did, and each stored message that never started is queued again. A web
 * chat gets the note as a message in it, and only after a stop that could not warn it; a turn
 * {@link RestartWarning} warned gets none, since its chat already says so (JF-1766). The
 * conversation that asked for the restart gets a notice beginning {@link #RESTART_BACK_NOTE} in its
 * place, on any channel (JF-354): resending would restart JClaw again. The boot holds that conversation
 * ({@link #holdAsker}) until
 * {@link SystemEventDelivery} sends the notice, so what waited in its queue runs after it (JF-351). A side conversation
 * whose included answer the restart lost, as one whose stored message could not be written, is offered Include again.
 */
public final class InboundRecoverySweep {

    public static final String INTERRUPT_NOTE =
            "This response was interrupted — please send your message again.";

    /** How the notice the conversation that asked for the restart gets in place of {@link #INTERRUPT_NOTE} begins. */
    public static final String RESTART_BACK_NOTE = "JClaw is back after the restart you asked for.";

    /**
     * How far before the previous run's last write a request still gets the note. Counted from the stop, not
     * the boot, so an outage of any length still notes the turn it cut off; anything older failed long ago.
     */
    public static final Duration NOTE_LOOKBACK = Duration.ofHours(1);

    private static final String CATEGORY = "queue";

    /** The channels whose cut-off turns get the note: those a person reads the conversation on. */
    private static final Set<String> NOTED_CHANNELS = Stream.concat(ConversationQueue.EXTERNAL_CHANNELS.stream(),
            Stream.of(ChannelType.WEB.value)).collect(Collectors.toUnmodifiableSet());

    public record Outcome(int requeued, int notified) {}

    private record Delivery(@Nullable Channel channel, String peerId, Agent agent) {}

    /** A Telegram streaming placeholder the restart cut off, left for the asker's notice to be edited into. */
    public record Placeholder(String botToken, String chatId, int messageId) {

        /** Without the bot token, which a log of this record, or of a {@link HeldAsker} holding it, would print. */
        @Override
        public String toString() {
            return "Placeholder[chatId=" + chatId + ", messageId=" + messageId + "]";
        }
    }

    /**
     * The conversation that asked for the restart, held by the boot until its notice is sent (JF-351).
     *
     * @param generation  the hold's, which {@link ConversationQueue#handOn} ends
     * @param since       the start of the window the interrupt note covers, for an asker the notice does not reach
     * @param cutoff      the boot's
     * @param placeholder its streaming placeholder, or null when it had none
     */
    public record HeldAsker(long conversationId, long generation, Instant since, Instant cutoff,
                            @Nullable Placeholder placeholder) {

        public HeldAsker withPlaceholder(@Nullable Placeholder found) {
            return new HeldAsker(conversationId, generation, since, cutoff, found);
        }
    }

    private InboundRecoverySweep() {}

    /**
     * The conversation a restart's event names, when the event is from before {@code bootCutoff} and within
     * {@link #NOTE_LOOKBACK} of the previous run's last write, either side; null otherwise. An event further off
     * belongs to a restart whose helper died early, or to a database restored since.
     *
     * @param stoppedAt the previous run's last write, from {@link #previousRunStopped}; null when there is none
     */
    public static @Nullable Long restartAsker(SystemEvents.@Nullable SystemEvent event, Instant bootCutoff,
                                              @Nullable Instant stoppedAt) {
        if (event == null || event.conversationId() == null) return null;
        var at = event.occurredAt();
        if (stoppedAt == null || !at.isBefore(bootCutoff)
                || at.isBefore(stoppedAt.minus(NOTE_LOOKBACK)) || at.isAfter(stoppedAt.plus(NOTE_LOOKBACK))) {
            EventLogger.info(CATEGORY, "Boot recovery: the restart record for conversation %d falls outside the previous run, so nobody is told JClaw is back"
                    .formatted(event.conversationId()));
            return null;
        }
        return event.conversationId();
    }

    /**
     * Hold the conversation that asked for the restart until its notice is sent, so the messages a restart restores
     * to its queue, and any that arrive meanwhile, run after the notice; null when it gets no notice.
     *
     * @param stoppedAt the previous run's last write, which {@link #restartAsker} found
     */
    public static @Nullable HeldAsker holdAsker(Long conversationId, Instant cutoff, Instant stoppedAt) {
        var unheld = "Boot recovery: conversation %d, which asked for the restart, %s, so it gets no restart notice";
        boolean present;
        try {
            present = Boolean.TRUE.equals(Tx.run(() -> {
                Conversation conversation = Conversation.findById(conversationId);
                return conversation != null && !hasRequestSince(conversation, cutoff);
            }));
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "Boot recovery: no restart notice for conversation %d: %s"
                    .formatted(conversationId, e.getMessage()));
            return null;
        }
        if (!present) {
            EventLogger.info(CATEGORY, unheld.formatted(conversationId, "is gone or has a newer message"));
            return null;
        }
        long generation = ConversationQueue.holdForNotice(conversationId);
        // A turn of this process owns it, and its own reply comes after the restart.
        if (generation == ConversationQueue.NOT_ACQUIRED) {
            EventLogger.info(CATEGORY, unheld.formatted(conversationId, "is busy"));
            return null;
        }
        return new HeldAsker(conversationId, generation, stoppedAt.minus(NOTE_LOOKBACK), cutoff, null);
    }

    /**
     * @param bootCutoff        rows from before it belong to a process that no longer runs
     * @param stoppedAt         the previous run's last write, from {@link #previousRunStopped}; null when there is none
     * @param placeholderEdited conversations whose user already saw the note on an edited Telegram placeholder
     * @param heldAsker         the conversation {@link #holdAsker} holds for its notice, which gets no interrupt note
     *                          here; null for none
     */
    public static Outcome run(Instant bootCutoff, @Nullable Instant stoppedAt, Set<Long> placeholderEdited,
                              @Nullable Long heldAsker) {
        // Notes first: a re-queued message's USER row would bury the request it answers.
        int notified = noteInterruptedTurns(bootCutoff, stoppedAt, placeholderEdited, heldAsker);
        int requeued = requeueStored(bootCutoff);
        if (requeued > 0 || notified > 0) {
            EventLogger.info(CATEGORY, "Boot recovery: re-queued %d stored message(s), notified %d interrupted turn(s)"
                    .formatted(requeued, notified));
        }
        // After the requeue: an included answer waiting in a restored line is still its side's copy.
        int released = SideConversations.releaseUnheldAfterRestart(bootCutoff);
        if (released > 0) {
            EventLogger.info(CATEGORY, "Boot recovery: %d side conversation(s) whose included answer the restart lost show it answered again"
                    .formatted(released));
        }
        return new Outcome(requeued, notified);
    }

    /** Where a held asker was told: what the owner DMs compare against, so its owner is not told twice. */
    public record Told(String channelType, @Nullable String peerId, @Nullable Long agentId) {}

    /**
     * Append {@code notice} to the held asker, once: {@link #sendNotice} sends it on the conversation's channel. The
     * caller ends the hold.
     *
     * @return where it was told, or null when the notice was not added
     */
    public static @Nullable Told appendNotice(HeldAsker asker, String notice) {
        var conversationId = asker.conversationId();
        try {
            var told = Tx.run(() -> {
                Conversation conversation = Conversation.findById(conversationId);
                // Re-read in the transaction: under a message added since the boot, the notice would answer nothing.
                if (conversation == null || hasRequestSince(conversation, asker.cutoff())) return null;
                ConversationService.appendAssistantMessage(conversation, notice, null);
                ConversationTurnStream.rowsSaved(conversationId);
                return toldIn(conversation);
            });
            if (told == null) {
                EventLogger.info(CATEGORY, "Boot recovery: conversation %d, which asked for the restart, is gone or has a newer message, so it gets no restart notice"
                        .formatted(conversationId));
                return null;
            }
            EventLogger.info(CATEGORY, "Boot recovery: added the restart notice to conversation %d, which asked for the restart"
                    .formatted(conversationId));
            return told;
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "Boot recovery: no restart notice for conversation %d: %s"
                    .formatted(conversationId, e.getMessage()));
            return null;
        }
    }

    /** Where an earlier boot told the asker before it died: the owner DMs compare against it all the same. */
    public static @Nullable Told toldEarlier(Long conversationId) {
        return Tx.run(() -> {
            Conversation conversation = Conversation.findById(conversationId);
            return conversation == null ? null : toldIn(conversation);
        });
    }

    private static Told toldIn(Conversation conversation) {
        return new Told(conversation.channelType, conversation.peerId,
                conversation.agent == null ? null : conversation.agent.id);
    }

    /**
     * Send the notice {@link #appendNotice} added on the held asker's channel, into its placeholder when it has one.
     * Exactly one of {@code delivered} and {@code undelivered} runs, perhaps later and on another thread, so a caller
     * can send it again after a failure. A conversation with no peer has nothing to send to: its row is the notice.
     */
    public static void sendNotice(HeldAsker asker, String notice, Runnable delivered, Runnable undelivered) {
        var conversationId = asker.conversationId();
        Delivery delivery;
        boolean peerless;
        try {
            var read = Tx.run(() -> {
                Conversation conversation = Conversation.findById(conversationId);
                return conversation == null ? null : new Peered(deliveryOf(conversation), conversation.peerId == null);
            });
            if (read == null) {
                undelivered.run();
                return;
            }
            delivery = read.delivery();
            peerless = read.peerless();
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "Boot recovery: the restart notice for conversation %d could not be read: %s"
                    .formatted(conversationId, e.getMessage()));
            undelivered.run();
            return;
        }
        if (peerless && asker.placeholder() == null) {
            delivered.run();
            return;
        }
        send(asker, peerless ? null : delivery, notice, delivered, undelivered);
    }

    private record Peered(Delivery delivery, boolean peerless) {}

    /**
     * What a held asker the notice did not reach gets instead, as any other conversation the restart cut off does:
     * the interrupt note on a turn left unanswered, and on its placeholder whatever the turn's state.
     */
    public static void noteInstead(HeldAsker asker) {
        var conversationId = asker.conversationId();
        @Nullable Delivery delivery = null;
        try {
            delivery = Tx.run(() -> {
                Conversation conversation = Conversation.findById(conversationId);
                if (conversation == null || conversation.peerId == null || conversation.parentConversation != null
                        || !NOTED_CHANNELS.contains(conversation.channelType)) return null;
                return closeInterrupted(conversationId, asker.since(), asker.cutoff());
            });
        } catch (RuntimeException e) {
            EventLogger.warn(CATEGORY, "Boot recovery: no interrupt note for conversation %d: %s"
                    .formatted(conversationId, e.getMessage()));
        }
        if (delivery != null || asker.placeholder() != null) {
            send(asker, delivery, INTERRUPT_NOTE, () -> {}, () -> EventLogger.warn(CATEGORY,
                    "Boot recovery: the interrupt note for conversation %d was not delivered".formatted(conversationId)));
        }
    }

    private static Delivery deliveryOf(Conversation conversation) {
        var peerId = conversation.peerId;
        return new Delivery(peerId == null ? null : ChannelRegistry.forConversation(conversation),
                peerId == null ? "" : peerId, conversation.agent);
    }

    /**
     * Into the placeholder the restart cut off, else as a message: the user sees one either way. Exactly one of
     * {@code delivered} and {@code undelivered} runs.
     *
     * @param delivery the conversation's channel, or null when only its placeholder is told
     */
    private static void send(HeldAsker asker, @Nullable Delivery delivery, String text, Runnable delivered,
                             Runnable undelivered) {
        var placeholder = asker.placeholder();
        if (placeholder != null) {
            try {
                TelegramChannel.editMessageText(placeholder.botToken(), placeholder.chatId(), placeholder.messageId(), text);
                delivered.run();
                return;
            } catch (TelegramApiException | RuntimeException e) {
                EventLogger.warn(CATEGORY, "Boot recovery: the placeholder of conversation %d could not be edited: %s"
                        .formatted(asker.conversationId(), e.getMessage()));
            }
        }
        var channel = delivery == null ? null : delivery.channel();
        if (delivery == null || channel == null) {
            undelivered.run();
        } else {
            channel.sendTextWhenConnected(delivery.peerId(), text, delivery.agent(), delivered, undelivered);
        }
    }

    private static boolean hasRequestSince(Conversation conversation, Instant cutoff) {
        return Message.count("conversation = ?1 AND role = ?2 AND createdAt >= ?3",
                conversation, MessageRole.USER.value, cutoff) > 0;
    }

    private static int noteInterruptedTurns(Instant cutoff, @Nullable Instant stoppedAt, Set<Long> placeholderEdited,
                                            @Nullable Long heldAsker) {
        // Read whatever the rest finds: it speaks of the last stop alone.
        var channels = RestartWarning.takeWebChatsWarned() ? ConversationQueue.EXTERNAL_CHANNELS : NOTED_CHANNELS;
        if (stoppedAt == null) return 0;
        var since = stoppedAt.minus(NOTE_LOOKBACK);
        // A subagent child carries its parent's channel and peer, or no peer: the user hears once, from the parent.
        // An app's conversation is read by its code, which asks again itself, and a voice one ends with its session.
        // A side (/side) shows it ended without a reply, and would offer the note to its parent as its answer.
        List<Long> candidates = Tx.run(() -> JPA.em().createQuery(
                        "SELECT DISTINCT m.conversation.id FROM Message m WHERE m.role = :user"
                                + " AND m.createdAt >= :since AND m.createdAt < :cutoff"
                                + " AND m.conversation.channelType IN :channels"
                                + " AND " + ConversationService.topLevel("m.conversation")
                                + " AND m.conversation.peerId IS NOT NULL AND m.conversation.sideOfId IS NULL"
                                + " AND NOT EXISTS (SELECT n.id FROM Message n WHERE n.conversation = m.conversation"
                                + " AND n.role = :user AND n.createdAt >= :cutoff)", Long.class)
                .setParameter("user", MessageRole.USER.value)
                .setParameter("since", since)
                .setParameter("cutoff", cutoff)
                .setParameter("channels", channels)
                .getResultList());
        int notified = 0;
        for (var conversationId : candidates) {
            // A turn of this process owns it, and its own reply closes the request; the asker waits for its notice.
            if (conversationId.equals(heldAsker) || ConversationQueue.isBusy(conversationId)) continue;
            try {
                var delivery = Tx.run(() -> closeInterrupted(conversationId, since, cutoff));
                if (delivery == null) continue;
                notified++;
                var channel = delivery.channel();
                if (channel != null && !placeholderEdited.contains(conversationId)) {
                    channel.sendTextWhenConnected(delivery.peerId(), INTERRUPT_NOTE, delivery.agent(),
                            () -> EventLogger.warn(CATEGORY, "Boot recovery: the interrupt note for conversation %d was not delivered"
                                    .formatted(conversationId)));
                }
            } catch (RuntimeException e) {
                EventLogger.warn(CATEGORY, "Boot recovery: no interrupt note for conversation %d: %s"
                        .formatted(conversationId, e.getMessage()));
            }
        }
        return notified;
    }

    /** Append the note under the conversation's unanswered request, so no later sweep notes it again; null when answered. */
    private static @Nullable Delivery closeInterrupted(Long conversationId, Instant since, Instant cutoff) {
        Conversation conversation = Conversation.findById(conversationId);
        if (conversation == null || !sentInWindow(conversation, since, cutoff)
                || !ConversationService.isUnanswered(conversation)) return null;
        ConversationService.appendAssistantMessage(conversation, INTERRUPT_NOTE, null);
        ConversationTurnStream.rowsSaved(conversationId);
        return deliveryOf(conversation);
    }

    /** The newest message saved before the boot: the nearest record of when the previous run stopped. */
    public static @Nullable Instant previousRunStopped(Instant cutoff) {
        // One step of idx_message_role_created per role: MAX over every role reads the whole table on H2 2.6.260 (JF-1549).
        return Tx.run(() -> Arrays.stream(MessageRole.values())
                .flatMap(role -> newestBefore(role, cutoff).stream())
                .max(Comparator.naturalOrder())
                .orElse(null));
    }

    /** The time of the role's newest message before {@code cutoff}; empty when it has none. */
    private static List<Instant> newestBefore(MessageRole role, Instant cutoff) {
        // Ordered by the role too, or H2 reads every row of the role to sort them.
        return JPA.em().createQuery("SELECT m.createdAt FROM Message m WHERE m.role = :role AND m.createdAt < :cutoff"
                        + " ORDER BY m.role DESC, m.createdAt DESC", Instant.class)
                .setParameter("role", role.value)
                .setParameter("cutoff", cutoff)
                .setMaxResults(1)
                .getResultList();
    }

    /** Re-read inside the transaction: a live message may have arrived since the scan, and a delivered report is no request. */
    private static boolean sentInWindow(Conversation conversation, Instant since, Instant cutoff) {
        List<Message> newest = Message.find(
                "conversation = ?1 AND role = ?2 AND subagentRunId IS NULL ORDER BY createdAt DESC, id DESC",
                conversation, MessageRole.USER.value).fetch(1);
        if (newest.isEmpty()) return false;
        var request = newest.getFirst();
        return request.messageKind == null && request.createdAt.isBefore(cutoff) && !request.createdAt.isBefore(since);
    }

    /** One conversation's stored rows as their line, and the conversation's channel, which decides what overflow drops. */
    private record RestoredLine(String channel, List<ConversationQueue.Restored> line) {}

    private static int requeueStored(Instant cutoff) {
        Map<Long, RestoredLine> byConversation = Tx.run(() -> {
            Map<Long, List<PendingInbound>> rows = PendingInbound.createdBefore(cutoff).stream()
                    .collect(Collectors.groupingBy(row -> row.conversation.id, LinkedHashMap::new,
                            Collectors.toUnmodifiableList()));
            var lines = new LinkedHashMap<Long, RestoredLine>();
            rows.forEach((conversationId, its) -> lines.put(conversationId,
                    new RestoredLine(its.getFirst().conversation.channelType, ConversationQueue.restoreLine(its))));
            return lines;
        });
        byConversation.forEach((conversationId, restored) -> {
            // The first unpaused one starts a turn unless one of this process holds the conversation.
            var started = ConversationQueue.tryAcquireRestoredLine(conversationId, restored.channel(), restored.line());
            if (started != null) {
                QueueDrainOrchestrator.runOwned(conversationId, started.generation(), List.of(started.message()));
            }
        });
        return byConversation.values().stream().mapToInt(r -> r.line().size()).sum();
    }
}
