package channels;

import agents.AgentRunner;
import agents.DangerousActionGate;
import models.Agent;
import models.TelegramBinding;
import org.jspecify.annotations.Nullable;
import services.ConversationService;
import services.EventLogger;
import services.Tx;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * JCLAW-1231: the inbound Telegram turn, once. The webhook controller and the polling
 * runner each carried a copy — attachment staging, conversation keying, sender
 * attribution, topic routing, the owner-initiated binding and the streaming sink — and
 * the copies had drifted: only the webhook told the sender when the turn failed.
 */
public final class TelegramInboundTurn {

    private static final String LOG_CATEGORY = "channel";
    private static final String CHANNEL_NAME = "telegram";

    private TelegramInboundTurn() {}

    /**
     * Run one inbound message as an agent turn. {@link #receive} runs this on an off-request
     * virtual thread, after the transport's access gate has accepted the message and any
     * coalescing lane has merged it.
     *
     * @param ownerTelegramUserId the binding owner — the DM conversation key, and the
     *                            id {@code message.fromId()} is compared against for
     *                            {@link DangerousActionGate#withOwnerInitiated}
     * @param bindingAgent        the binding's default agent; a forum topic may route
     *                            the turn to an override agent instead
     */
    public static CompletionStage<?> run(Long bindingId, String botToken, String ownerTelegramUserId,
                                         Agent bindingAgent, InboundMessage message) {
        final String chatId = message.chatId();
        try {
            // JCLAW-377: a forum-topic message runs on its per-topic override agent when one is mapped. Resolved
            // before anything is staged: the turn takes its attachments, and the files its reply links, from the
            // workspace of the agent that runs it (JF-43).
            final Agent runAgent = resolveTopicAgent(
                    botToken, chatId, message.messageThreadId(), bindingAgent);
            // JCLAW-136: download each attachment into workspace staging. Rejections (size
            // exceeded, network failures) reply to the user rather than dropping silently.
            var inputs = TelegramChannel.prepareInboundAttachments(botToken, runAgent, message);
            if (inputs == null) return CompletableFuture.completedFuture(null); // already replied + logged

            final String chatType = message.chatType();
            // JCLAW-370: a DM keys off the binding owner; an allowed group/supergroup keys
            // off the chat id (one shared conversation per chat, per forum topic) so members
            // share one transcript owned by the binding's JClaw peer. Sender attribution is
            // prefixed onto group messages so the agent can tell members apart. The outbound
            // sink still routes to the chat id.
            final String peerId = AgentRunner.telegramConversationPeerId(
                    ownerTelegramUserId, chatType, chatId, message.messageThreadId());
            final QuotedReply.Turn turn = turnText(message,
                    repliesToAnswerHere(bindingId, botToken, runAgent, peerId, message));
            // JCLAW-1061: bound HERE, not at the access check — the turn runs on this thread,
            // which the check's thread had already left. Recomputed rather than carried: every
            // coalescing lane keys its bucket per sender, so `message` is one person's and its
            // fromId is the value that was checked at the door.
            final boolean ownerInitiated = ownerTelegramUserId.equals(message.fromId());
            // JCLAW-94/95: the sink owns send/edit/delete of the preview message and delegates
            // to the planner on seal; the factory defers construction until AgentRunner has
            // resolved the conversation id. JCLAW-387 B4: the chat.type stamps the new
            // conversation (plain DM vs group history caps).
            return DangerousActionGate.withOwnerInitiated(ownerInitiated, CHANNEL_NAME, peerId,
                    () -> DangerousActionGate.withSender(message.fromId(), message.fromDisplayName(),
                            () -> AgentRunner.processInboundForAgentStreaming(
                                    runAgent, CHANNEL_NAME, peerId, turn.text(),
                                    convId -> new TelegramStreamingSink(
                                            botToken, chatId, runAgent, convId, chatType,
                                            message.messageId(), message.messageThreadId(), bindingId),
                                    inputs, chatType, turn.carriesOutsideText())));
        } catch (Exception e) {
            EventLogger.error(LOG_CATEGORY, Agent.nameOf(bindingAgent), CHANNEL_NAME,
                    "Error processing message for binding %d: %s".formatted(bindingId, e.getMessage()));
            // The sender is owed an answer on every transport: the polling path used to log
            // only, leaving them waiting on a turn that had already died (JCLAW-1231).
            sendNotice(botToken, message, "Sorry, an error occurred processing your message.");
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Tell {@code message}'s sender why it gets no reply: in its forum topic as a reply to it, and in any other chat
     * as a plain message. No agent goes with it, so no workspace file can.
     */
    static void sendNotice(String botToken, InboundMessage message, String text) {
        var topic = message.messageThreadId();
        TelegramChannel.forToken(botToken).sendTurn(message.chatId(), text, null,
                topic == null ? null : message.messageId(), topic);
    }

    /** The chat {@code message} came from, as {@link InboundOrder} keeps it: one conversation, as a forum topic is. */
    public static String chatKey(Long bindingId, InboundMessage message) {
        return bindingId + ":" + message.chatId() + ":" + message.messageThreadId();
    }

    /**
     * Take {@code message}'s place in its chat's order as it arrives, then route it through the buffer that may hold
     * it: a burst of forwards (JCLAW-387), a long paste the client split into pieces, or an album (JCLAW-136), each
     * handed on as one turn by {@link #run} on a thread named {@code threadName}. A held message keeps its place, so a
     * text sent while it is held waits for it (JF-1024). The poller and the webhook both receive through here.
     *
     * @param isForward whether the update is a forward at all, of the sender's own messages too, which
     *                  {@link InboundMessage#forwardsOutsideText} leaves out
     */
    public static void receive(String threadName, Long bindingId, String botToken, String ownerTelegramUserId,
                               Agent bindingAgent, InboundMessage message, boolean isForward) {
        var place = InboundOrder.shared().reserve(CHANNEL_NAME, chatKey(bindingId, message));
        Consumer<InboundMessage> handOn = merged -> place.handOn(threadName,
                () -> run(bindingId, botToken, ownerTelegramUserId, bindingAgent, merged));
        // A forward is checked first: a forwarded text would otherwise take the paste lane, a forwarded photo the album lane.
        BufferOutcome outcome;
        if (isForward) outcome = TelegramForwardCoalesceBuffer.add(message, handOn);
        else if (TelegramInboundTextBuffer.isEligible(message)) outcome = TelegramInboundTextBuffer.add(message, handOn);
        else outcome = TelegramMediaGroupBuffer.add(message, handOn);
        if (outcome == BufferOutcome.JOINED) place.merged();
    }

    /**
     * The user turn {@code message} becomes: sender-attributed in a group, any quoted reply ahead of it, and whether
     * it carries words its sender did not write ({@link InboundMessage#carriesOutsideText}). A command runs without the
     * quote, but a forward's words stay: they are the command's arguments, which {@code /prompt} stores in its reply.
     */
    public static QuotedReply.Turn turnText(InboundMessage message) {
        return turnText(message, false);
    }

    /** {@link #turnText(InboundMessage)}, whose quote carries no outside text when {@code quotesAnswerHere}. */
    private static QuotedReply.Turn turnText(InboundMessage message, boolean quotesAnswerHere) {
        var text = AgentRunner.telegramSenderAttributed(
                message.text(), message.chatType(), message.fromDisplayName(), message.fromId());
        return new QuotedReply.Turn(QuotedReply.fold(text, message.replyContext()), message.forwardsOutsideText()
                || message.quotesOutsideText() && !quotesAnswerHere && !QuotedReply.isCommand(text));
    }

    /**
     * Whether {@code message} replies to a message {@code bindingId}'s bot, holding {@code botToken}, sent as its reply
     * in the conversation the turn runs in, by the id JClaw recorded then (JF-723). Whatever that reply carried from
     * outside marked the conversation already. A delivery, a reminder, an alert, a reply in an earlier conversation of
     * the chat, one another bot sent, and one sent before JClaw recorded them are no such message, and their quote
     * marks the conversation.
     */
    private static boolean repliesToAnswerHere(long bindingId, String botToken, Agent agent, String peerId,
                                               InboundMessage message) {
        var repliedTo = message.botMessageRepliedTo();
        if (repliedTo == null) return false;
        return Tx.run(() -> {
            var conversation = ConversationService.find(agent, CHANNEL_NAME, peerId);
            return conversation != null && TelegramAnswers.isAnswerIn(conversation.id, bindingId, botToken,
                    message.chatId(), repliedTo);
        });
    }

    /**
     * JCLAW-377: which agent runs a turn for {@code (chatId, threadId)} — the per-topic
     * override when mapped, otherwise {@code defaultAgent}. The read runs in a
     * {@link Tx} (the caller's virtual thread has no ambient JPA transaction) and the
     * resolved agent's name is touched eagerly to avoid detached-proxy access on the
     * streaming path. Falls back to {@code defaultAgent} when the binding cannot be
     * found (e.g. removed between receive and dispatch).
     */
    public static Agent resolveTopicAgent(String botToken, String chatId, @Nullable Integer threadId,
                                          Agent defaultAgent) {
        return Tx.run(() -> {
            TelegramBinding binding = TelegramBinding.findByBotToken(botToken);
            if (binding == null) return defaultAgent;
            Agent resolved = binding.resolveAgentForTopic(chatId, threadId);
            if (resolved != null) {
                var _ = resolved.name; // touch inside tx to avoid detached-proxy access later
            }
            // Fall back to the binding default if a topic-override's agent FK was orphaned
            // (agent deleted): resolveAgentForTopic returns null then, and a null agent NPEs
            // in ConversationService downstream.
            return resolved != null ? resolved : defaultAgent;
        });
    }
}
