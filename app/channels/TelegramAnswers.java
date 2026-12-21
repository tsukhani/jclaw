package channels;

import models.TelegramAnswer;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import services.Tx;

import java.util.List;

/**
 * The messages a Telegram bot sent as its reply in a conversation ({@link TelegramAnswer}, JF-723), named by the bot
 * its token belongs to: a binding pointed at another bot keeps its id, and the new bot's private chat numbers its
 * messages afresh. A token that names no bot records nothing and matches nothing, so a reply quoting its messages marks
 * the conversation, the safe side.
 */
public final class TelegramAnswers {

    private TelegramAnswers() {}

    /**
     * Record {@code messageIds}, which {@code bindingId}'s bot, holding {@code botToken}, sent into {@code chatId}, as
     * its reply in conversation {@code conversationId}. A failure leaves a reply quoting them marking the conversation,
     * so it is logged and never thrown: the messages are out already.
     */
    public static void record(long conversationId, long bindingId, String botToken, String chatId,
                              List<Integer> messageIds, @Nullable String agentName) {
        var botId = TelegramBotIdentity.userIdFromToken(botToken);
        if (botId == null || messageIds.isEmpty()) return;
        try {
            Tx.run(() -> TelegramAnswer.record(conversationId, bindingId, botId, chatId, messageIds));
        } catch (RuntimeException e) {
            EventLogger.warn("channel", agentName, "telegram",
                    "Could not record the reply's message ids; a reply quoting it will mark the conversation: "
                            + e.getMessage());
        }
    }

    /**
     * Whether message {@code messageId} of {@code chatId} is one {@code bindingId}'s bot, holding {@code botToken},
     * sent as its reply in conversation {@code conversationId}. The caller holds a transaction.
     */
    static boolean isAnswerIn(long conversationId, long bindingId, String botToken, String chatId, int messageId) {
        var botId = TelegramBotIdentity.userIdFromToken(botToken);
        return botId != null && TelegramAnswer.isAnswerIn(conversationId, bindingId, botId, chatId, messageId);
    }
}
