package tools;

import agents.DangerousActionGate;
import agents.TelegramMessageAddressing;
import agents.ToolAction;
import agents.ToolContext;
import agents.ToolRegistry;
import channels.ChannelRegistry;
import channels.TelegramApprovalService;
import channels.TelegramCallbackDispatcher;
import channels.TelegramMarkdownFormatter;
import com.google.gson.JsonParser;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import services.Tx;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Asks the person whose message this turn answers a yes/no question in their Telegram chat, with buttons only they can
 * tap, and waits for the tap (JF-1398). In a group every member sees the question, so it names the asker.
 *
 * <p>The answer is the asker's alone and approves nothing the operator decides: a tool that asks the operator still
 * asks, and a tool the turn is not offered stays out of reach. So the tool records no grant, and its result tells the
 * model so. {@link ToolRegistry} offers it only on a Telegram turn.
 *
 * <p>A group's members share one conversation, whose turns run one at a time, so a wait there holds every member's
 * next message: it lasts at most {@link #GROUP_WAIT}, or the approval timeout when that is shorter.
 */
public final class ConfirmationRequestTool implements ToolRegistry.Tool {

    public static final String TOOL_NAME = ToolRegistry.CONFIRMATION_REQUEST_TOOL;
    public static final int QUESTION_MAX_CHARS = 1_000;
    public static final Duration GROUP_WAIT = Duration.ofSeconds(120);

    private static final String ARG_QUESTION = "question";
    private static final String LOG_CATEGORY = "tool";

    @Override
    public String name() { return TOOL_NAME; }

    // The result is one of this tool's own sentences, picked by a tap: no text the person wrote reaches it.
    @Override
    public boolean readsOutsideContent(String argsJson, Agent agent) {
        return false;
    }

    @Override
    public String category() { return "Utilities"; }

    @Override
    public String icon() { return "check"; }

    @Override
    public String shortDescription() {
        return "Ask the person in a Telegram chat to confirm with a Yes or No button before going ahead.";
    }

    @Override
    public List<ToolAction> actions() {
        return List.of(new ToolAction("ask", "Ask the person this turn answers a yes/no question and wait for their tap"));
    }

    @Override
    public String description() {
        return """
                Ask the person whose message you are answering in this Telegram chat to confirm something with a Yes \
                or No button, and wait for their tap. Use it before an action they asked for that is hard to undo or \
                acts in their name, such as booking, sending or deleting, with one short question that says exactly \
                what will happen. Only they can tap it, and in a group the question names them. No tap in time counts \
                as No. Their Yes is theirs alone: it never approves a tool that needs the operator's approval, and it \
                cannot give you a tool you were not given.""";
    }

    @Override
    public String summary() {
        return "Ask the person you are answering in a Telegram chat to confirm with a Yes/No button, and wait for the tap.";
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                SchemaKeys.PROPERTIES, Map.of(
                        ARG_QUESTION, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                                SchemaKeys.DESCRIPTION, "The yes/no question, shown to the person as written in plain "
                                        + "text, at most " + QUESTION_MAX_CHARS + " characters")),
                SchemaKeys.REQUIRED, List.of(ARG_QUESTION));
    }

    @Override
    public String execute(String argsJson, Agent agent) {
        var question = question(argsJson);
        if (question.isEmpty()) return "Error: give the question to ask in 'question'.";
        if (question.length() > QUESTION_MAX_CHARS) {
            return "Error: the question is %d characters, and it may be at most %d. Shorten it."
                    .formatted(question.length(), QUESTION_MAX_CHARS);
        }
        var conversationId = ToolContext.conversationId();
        var chat = conversationId == null ? null : Tx.run(() -> telegramChat(conversationId));
        if (chat == null) {
            return "Error: this turn is not in a Telegram chat with an enabled bot, so it cannot ask with buttons. "
                    + "Ask in your reply instead.";
        }
        var asker = DangerousActionGate.senderId();
        if (asker == null) {
            return "Error: this turn answers no one's message, so there is no one to ask. Ask in your reply instead.";
        }
        var group = TelegramMessageAddressing.isGroupPeer(chat.peerId());
        if (!TelegramCallbackDispatcher.keyboardScopeAllows(group ? "group" : "private")) {
            return "Error: buttons are turned off in this chat (telegram.keyboardScope), so no one can tap one. "
                    + "Ask in your reply instead.";
        }
        var html = prompt(question, group, DangerousActionGate.senderName());
        if (html.length() > TelegramApprovalService.CONFIRMATION_MAX_CHARS) {
            return "Error: the question is too long once formatted for Telegram. Shorten it.";
        }

        var address = TelegramMessageAddressing.chatAddress(chat.peerId());
        var future = TelegramApprovalService.confirm(chat.botToken(), address.chatId(), address.threadId(), asker, html);
        // A tap may already have answered it; only a send that failed leaves it expired by now.
        if (future.getNow(null) == TelegramApprovalService.Outcome.EXPIRED) {
            return "Error: the question could not be sent to the chat. Do not go ahead; ask in your reply instead.";
        }
        var wait = waitFor(group);
        TelegramApprovalService.Outcome outcome;
        try (var _ = ToolContext.onCancel(() -> TelegramApprovalService.withdraw(future))) {
            outcome = TelegramApprovalService.await(future, wait);
        }
        EventLogger.info(LOG_CATEGORY, agent.name, ChannelType.TELEGRAM.value,
                "Confirmation answered %s".formatted(outcome));
        return switch (outcome) {
            case APPROVED_ONCE, APPROVED_SESSION, APPROVED_ALWAYS -> "They tapped Yes: confirmed. Go ahead with what "
                    + "you asked about. Their yes is theirs alone: a tool that needs the operator's approval still asks.";
            case DENIED -> "They tapped No: declined. Do not go ahead.";
            case TIMED_OUT -> ("No answer within the %d-second wait, which counts as No. Do not go ahead; you can ask "
                    + "again in your reply.").formatted(wait.toSeconds());
            case EXPIRED -> "The question was withdrawn before they answered, as the turn was stopped. Do not go ahead.";
        };
    }

    /** How long a question waits for its tap: the approval timeout, and in a group no more than {@link #GROUP_WAIT}. */
    public static Duration waitFor(boolean group) {
        var timeout = DangerousActionGate.approvalTimeout();
        return group && timeout.compareTo(GROUP_WAIT) > 0 ? GROUP_WAIT : timeout;
    }

    /** The question as Telegram HTML; in a group it names the asker, whose name is text they chose and is escaped. */
    public static String prompt(String question, boolean group, @Nullable String askerName) {
        var heading = group && askerName != null && !askerName.isBlank()
                ? TelegramMarkdownFormatter.escapeHtml(askerName) + ", please confirm:"
                : "Please confirm:";
        return "<b>" + heading + "</b>\n" + TelegramMarkdownFormatter.escapeHtml(question);
    }

    private static String question(String argsJson) {
        try {
            var value = JsonParser.parseString(argsJson).getAsJsonObject().get(ARG_QUESTION);
            return value != null && value.isJsonPrimitive() ? value.getAsString().strip() : "";
        } catch (RuntimeException _) {
            return "";
        }
    }

    private record Chat(String peerId, String botToken) {}

    /**
     * The Telegram chat {@code conversationId} is in and the bot serving it: the one of the root of its chain, the
     * inbound chat a subagent's conversation sits under with the same peer.
     */
    private static @Nullable Chat telegramChat(Long conversationId) {
        Conversation conversation = Conversation.findById(conversationId);
        if (conversation == null || !ChannelType.TELEGRAM.value.equals(conversation.channelType)
                || conversation.peerId == null) {
            return null;
        }
        var root = conversation;
        while (root.parentConversation != null) root = root.parentConversation;
        var binding = ChannelRegistry.telegramBinding(root.agent, conversation.peerId);
        return binding == null || binding.botToken == null ? null : new Chat(conversation.peerId, binding.botToken);
    }
}
