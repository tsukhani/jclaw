package channels;

import agents.AgentRunner;
import agents.DangerousActionGate;
import agents.MediaAccess;
import agents.VisionAudioAssembler;
import models.Agent;
import models.DeliveredMessage;
import models.WhatsAppAcceptedMessage;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.jspecify.annotations.Nullable;
import services.AttachmentService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import slash.Commands;
import utils.AppClock;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Shared WhatsApp inbound dispatch (JCLAW-446/450), independent of how the message
 * arrived — the direct analog of {@link SlackInbound}. Both transports normalize
 * their platform payload into a {@link WhatsAppInboundMessage} and hand it here:
 *
 * <ul>
 *   <li>The Cloud-API webhook ({@link controllers.WebhookWhatsAppController})
 *       verifies the HMAC, parses the JSON, and calls {@link #dispatchMessage}.</li>
 *   <li>WhatsApp-Web (the Cobalt runner) receives messages over its socket, parses
 *       the SDK objects, and calls the same {@link #dispatchMessage}.</li>
 * </ul>
 *
 * <p>Every business rule — dedup, access gate, group attribution, peerId routing,
 * media staging, agent dispatch — lives here, never in the transport parsers, so
 * the two transports can never drift.
 */
public final class WhatsAppInbound {

    private WhatsAppInbound() {}

    static final String CHANNEL_WHATSAPP = "whatsapp";
    static final String CATEGORY_CHANNEL = "channel";

    private record ResolvedBinding(WhatsAppBinding binding, Agent agent) {}

    /**
     * Handle one normalized inbound message: dedup it, apply the access gate, and
     * dispatch the bound agent off-thread. Duplicate, reaction, and gate-rejected
     * messages are handled/dropped here. {@code binding}'s simple columns are read
     * directly (works on a detached entity from the socket/webhook thread); the
     * lazy agent association is re-resolved on the virtual thread. Call it outside a
     * transaction: a duplicate leaves the transaction it runs in rollback-only.
     */
    public static void dispatchMessage(WhatsAppBinding binding, WhatsAppInboundMessage msg) {
        if (binding == null || msg == null) return;

        // The claim commits only after the hand-off, so a crash before the hand-off leaves
        // Meta's redelivery unclaimed rather than dropped (JCLAW-1520).
        boolean served;
        try {
            served = Boolean.TRUE.equals(Tx.run(() -> claimAndHandOff(binding, msg)));
        } catch (WhatsAppAcceptedMessage.AlreadyClaimed _) {
            // Outside Tx.run, which has rolled back the transaction the lost claim doomed (JF-1084).
            served = false;
        }
        if (!served) {
            EventLogger.info(CATEGORY_CHANNEL, null, CHANNEL_WHATSAPP,
                    "Duplicate WhatsApp event %s dropped".formatted(msg.messageId()));
        }
    }

    private static boolean claimAndHandOff(WhatsAppBinding binding, WhatsAppInboundMessage msg) {
        // An id-less event cannot be deduped; dropping it would be worse than processing it twice.
        if (!msg.messageId().isBlank() && !WhatsAppAcceptedMessage.claim(msg.messageId(), AppClock.now())) {
            return false;
        }
        handOff(binding, msg);
        return true;
    }

    private static void handOff(WhatsAppBinding binding, WhatsAppInboundMessage msg) {
        // Reactions take their own path (routing them to the agent is out of scope here).
        if (msg.type() == WhatsAppInboundMessage.MessageType.REACTION) {
            dispatchReaction(binding, msg);
            return;
        }
        var bindingId = binding.id;
        var agentIsMain = Boolean.TRUE.equals(Tx.run(() -> {
            WhatsAppBinding b = WhatsAppBinding.findById(bindingId);
            return b != null && b.agent != null && b.agent.isMain();
        }));
        if (!admitted(binding, msg, agentIsMain)) {
            EventLogger.info(CATEGORY_CHANNEL, null, CHANNEL_WHATSAPP,
                    "Message from %s in %s (%s) dropped by access policy (main=%s)".formatted(
                            msg.from(), msg.chatId(), msg.chatType(), agentIsMain));
            return;
        }
        EventLogger.info(CATEGORY_CHANNEL, null, CHANNEL_WHATSAPP,
                "Message received from %s in %s".formatted(msg.from(), msg.chatId()));

        InboundOrder.shared().submit(CHANNEL_WHATSAPP, chatKey(bindingId, msg), "whatsapp-inbound",
                () -> processMessage(bindingId, msg));
    }

    /**
     * Whether the access policy serves {@code msg}. The owner number applies to WhatsApp-Web only, so a
     * custom agent's Cloud-API binding keeps its open DMs and the Main Agent's serves no one (JF-1070).
     */
    public static boolean admitted(WhatsAppBinding binding, WhatsAppInboundMessage msg, boolean agentIsMain) {
        var web = binding.transport == WhatsAppTransport.WHATSAPP_WEB;
        return WhatsAppAccessPolicy.isAllowed(web ? binding.ownerNumber : null, msg.from(), msg.chatType(),
                msg.botMentioned(), agentIsMain);
    }

    /**
     * Whether the binding's owner sent {@code msg}, in a private chat or a group: its owner number, which only a
     * WhatsApp-Web binding has. A Cloud-API sender, a LID and any other number are guests.
     */
    public static boolean fromOwner(WhatsAppBinding binding, WhatsAppInboundMessage msg) {
        return binding.transport == WhatsAppTransport.WHATSAPP_WEB && binding.ownerNumber != null
                && WhatsAppAccessPolicy.sameNumber(binding.ownerNumber, msg.from());
    }

    /**
     * Handle an inbound reaction. Routing it to the agent is out of scope for the
     * foundation (JCLAW-450) — recorded here so the path exists and is observable.
     */
    public static void dispatchReaction(WhatsAppBinding binding, WhatsAppInboundMessage msg) {
        var r = msg.reaction();
        EventLogger.info(CATEGORY_CHANNEL, null, CHANNEL_WHATSAPP,
                "Reaction %s on %s from %s".formatted(
                        r != null ? r.emoji() : "?",
                        r != null ? r.targetMessageId() : "?",
                        msg.from()));
    }

    private static CompletionStage<?> processMessage(Long bindingId, WhatsAppInboundMessage msg) {
        try {
            // Re-resolve binding + agent on this virtual thread; bail if the binding
            // was deleted/disabled between accept and dispatch.
            var resolved = Tx.run(() -> {
                WhatsAppBinding b = WhatsAppBinding.findById(bindingId);
                if (b == null || !b.enabled) return null;
                return new ResolvedBinding(b, b.agent);
            });
            if (resolved == null || resolved.agent() == null) return CompletableFuture.completedFuture(null);
            var binding = resolved.binding();
            var agent = resolved.agent();

            var channel = WhatsAppChannelFactory.forBinding(binding);
            if (channel == null) {
                EventLogger.warn(CATEGORY_CHANNEL, agent.name, CHANNEL_WHATSAPP,
                        "No outbound channel for binding %d (transport %s) — message not processed"
                                .formatted(bindingId, binding.transport));
                return CompletableFuture.completedFuture(null);
            }

            var peerId = conversationPeerId(msg);
            // Bound on this thread, which the access check's thread had already left (JCLAW-1061), and around the
            // media step too: its note for a file that could not be downloaded follows the tools this turn is offered.
            return DangerousActionGate.withOwnerInitiated(fromOwner(binding, msg), CHANNEL_WHATSAPP, peerId, () -> {
                var inbound = inboundTurn(binding, msg, agent);
                var turn = inbound.turn();
                // In a group the sender is what makes a queued message one member's (JF-237).
                return DangerousActionGate.withSender(msg.from(), msg.senderDisplayName(),
                        () -> AgentRunner.processInboundForAgentStreaming(
                        agent, CHANNEL_WHATSAPP, peerId, turn.text(),
                        _ -> new WhatsAppStreamingSink(channel, peerId, agent, msg.messageId()),
                        inbound.attachments(), msg.chatType(), turn.carriesOutsideText()));
            });
        } catch (Exception e) {
            EventLogger.error(CATEGORY_CHANNEL, null, CHANNEL_WHATSAPP,
                    "Error processing message: %s".formatted(e.getMessage()));
            return CompletableFuture.completedFuture(null);
        }
    }

    /** The chat {@code msg} came from, as {@link InboundOrder} keeps it: its conversation's peer on the binding. */
    public static String chatKey(Long bindingId, WhatsAppInboundMessage msg) {
        return bindingId + ":" + conversationPeerId(msg);
    }

    /**
     * Conversation peer key: a 1:1 keys off the sender (DM), a group keys off the
     * chat id so every allowed member shares ONE conversation per group. Mirrors
     * {@link AgentRunner#telegramConversationPeerId} but kept local (no
     * WhatsApp-specifics in {@code AgentRunner}, per the shared-core design).
     * Public for the default-package test seam, mirroring Telegram's equivalents.
     */
    public static String conversationPeerId(WhatsAppInboundMessage msg) {
        return msg.isGroup() ? msg.chatId() : msg.from();
    }

    /** Whether a {@link #conversationPeerId} names a group: only a group keys off its {@code @g.us} chat JID. */
    public static boolean isGroupPeer(String peerId) {
        return peerId.endsWith(WhatsAppCobaltParser.GROUP_SERVER_SUFFIX);
    }

    /** The turn {@code msg} starts, and the media JClaw staged for it. */
    public record InboundTurn(QuotedReply.Turn turn, List<AttachmentService.Input> attachments) {}

    /**
     * Downloads {@code msg}'s media and builds its turn; a part that could not be downloaded is named in the turn, so
     * the agent can ask the sender for it again rather than answer as if nothing had been sent (JF-1156).
     */
    public static InboundTurn inboundTurn(WhatsAppBinding binding, WhatsAppInboundMessage msg, Agent agent) {
        var downloads = WhatsAppMediaDownloader.downloadAll(binding, msg, agent.name);
        var text = msg.text();
        // A command starts no turn, so no conversation is found or opened for it, which /new would leave empty.
        var access = downloads.missed() > 0 && (text == null || Commands.parse(text).isEmpty())
                ? accessOf(agent, msg) : MediaAccess.ALL;
        return new InboundTurn(turnText(binding.id, msg, downloads.missed(), downloads.tooLarge(), access),
                downloads.staged());
    }

    /**
     * What the turn {@code msg} starts can take: the tools it offers are those of the conversation it runs in, which
     * the turn would find or open the same way a moment later.
     */
    private static MediaAccess accessOf(Agent agent, WhatsAppInboundMessage msg) {
        return Tx.run(() -> {
            Agent current = Agent.findById(agent.id);
            if (current == null) return MediaAccess.ALL;
            var conversation = ConversationService.findOrCreate(current, CHANNEL_WHATSAPP, conversationPeerId(msg),
                    msg.chatType());
            DangerousActionGate.proveInboundTagIn(conversation);
            return MediaAccess.forConversation(current, conversation);
        });
    }

    /**
     * The user turn {@code msg} becomes: sender-attributed in a group, with the message it quotes ahead of it
     * when {@code bindingId}'s number delivered it and JClaw recorded it (JCLAW-1297). The Cloud API sends only
     * the quoted id.
     */
    public static QuotedReply.Turn turnText(long bindingId, WhatsAppInboundMessage msg) {
        return turnText(bindingId, msg, 0, 0, MediaAccess.ALL);
    }

    /** {@code tooLarge} of the {@code missedMedia} parts were refused for their size; {@code access} is the agent's. */
    public static QuotedReply.Turn turnText(long bindingId, WhatsAppInboundMessage msg, int missedMedia, int tooLarge,
                                            MediaAccess access) {
        // A caption-less media message carries no text; the pipeline expects "", as Telegram's parser sends (JCLAW-1161).
        var text = Objects.requireNonNullElse(
                senderAttributed(msg, withMissedMedia(msg, missedMedia, tooLarge, access)), "");
        var quotedId = msg.quotedMessageId();
        if (quotedId == null) return new QuotedReply.Turn(text, false);
        var delivered = Tx.run(() -> DeliveredMessage.findDelivered(CHANNEL_WHATSAPP, bindingId, null, quotedId));
        return QuotedReply.fold(text,
                delivered != null ? QuotedReply.block(delivered.source, delivered.text, false) : null, true);
    }

    /**
     * Prefix sender attribution onto a group message so the agent knows who spoke in a shared group conversation.
     * No-op for a DM, empty text or a slash command, which the dispatcher matches on the turn's first token (JF-237).
     * Text of only whitespace is attributed like any other, as {@link AgentRunner#telegramSenderAttributed} does, so
     * the agent still sees who sent it (JF-1240).
     */
    public static @Nullable String senderAttributed(WhatsAppInboundMessage msg) {
        return senderAttributed(msg, msg.text());
    }

    private static @Nullable String senderAttributed(WhatsAppInboundMessage msg, @Nullable String text) {
        if (!msg.isGroup() || text == null || text.isEmpty() || Commands.parse(text).isPresent()) {
            return text;
        }
        var who = msg.senderDisplayName() != null && !msg.senderDisplayName().isBlank()
                ? msg.senderDisplayName() : msg.from();
        return "[%s]: %s".formatted(who, text);
    }

    /**
     * {@code msg}'s caption with the missed-media notes after it; a command's text is left as typed. A part the agent
     * could not take even downloaded gets the note it would then get, as sending it again cannot help (JF-1162).
     */
    private static @Nullable String withMissedMedia(WhatsAppInboundMessage msg, int missed, int tooLarge,
                                                    MediaAccess access) {
        var text = msg.text();
        if (missed <= 0 || (text != null && Commands.parse(text).isPresent())) return text;
        var notes = new ArrayList<String>(2);
        var kind = accessKindOf(msg);
        if (kind != null && !access.canTake(kind)) {
            notes.add(VisionAudioAssembler.cannotTakeNote(kind,
                    msg.media().isEmpty() ? null : msg.media().getFirst().filename()));
        } else {
            if (tooLarge > 0) notes.add(tooLargeNote(msg, tooLarge));
            if (missed > tooLarge) notes.add(missedMediaNote(msg, missed - tooLarge));
        }
        var note = String.join("\n", notes);
        return text == null || text.isBlank() ? note : text + "\n\n" + note;
    }

    /**
     * The line the agent reads for {@code count} parts of {@code msg} refused for being over the download limit. It
     * says a resend cannot help, so the agent states the limit rather than asking the sender for the same file.
     */
    public static String tooLargeNote(WhatsAppInboundMessage msg, int count) {
        var limit = "%d MB".formatted(WhatsAppMediaDownloader.MAX_FILE_BYTES / (1024 * 1024));
        return count == 1
                ? "[The %s attached to this message is larger than the %s JClaw accepts, so it is not included. Sending it again will not help.]"
                        .formatted(kindOf(msg), limit)
                : "[%d %ss attached to this message are larger than the %s JClaw accepts, so they are not included. Sending them again will not help.]"
                        .formatted(count, kindOf(msg), limit);
    }

    /** The line the agent reads for {@code missed} parts of {@code msg} that JClaw could not download. */
    public static String missedMediaNote(WhatsAppInboundMessage msg, int missed) {
        var kind = kindOf(msg);
        return missed == 1
                ? "[The %s attached to this message could not be downloaded, so it is not included.]".formatted(kind)
                : "[%d %ss attached to this message could not be downloaded, so they are not included.]"
                        .formatted(missed, kind);
    }

    private static MediaAccess.@Nullable Kind accessKindOf(WhatsAppInboundMessage msg) {
        return switch (msg.type()) {
            case IMAGE, STICKER -> MediaAccess.Kind.PICTURE;
            case AUDIO -> MediaAccess.Kind.AUDIO;
            case VIDEO -> MediaAccess.Kind.VIDEO;
            case DOCUMENT -> MediaAccess.Kind.FILE;
            case TEXT, LOCATION, REACTION -> null;
        };
    }

    private static String kindOf(WhatsAppInboundMessage msg) {
        return switch (msg.type()) {
            case IMAGE -> "picture";
            case VIDEO -> "video";
            case AUDIO -> msg.media().stream().anyMatch(WhatsAppInboundMessage.PendingMedia::voiceNote)
                    ? "voice note" : "audio file";
            case DOCUMENT -> "document";
            case STICKER -> "sticker";
            case TEXT, LOCATION, REACTION -> "file";
        };
    }
}
