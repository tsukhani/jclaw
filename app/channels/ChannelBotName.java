package channels;

import agents.TelegramMessageAddressing;
import models.ChannelType;
import models.Conversation;
import models.SlackBinding;
import models.TelegramBinding;
import models.TelegramTopicBinding;
import org.jspecify.annotations.Nullable;

/**
 * The bot a Telegram or Slack conversation's messages wait on, by the name its binding already holds, which the Queue
 * panel names it by (JF-889). No call to the platform: the binding learns the name where JClaw already asks for it.
 */
public final class ChannelBotName {

    private ChannelBotName() {}

    /**
     * The Telegram bot's username, or the name Slack's {@code auth.test} gave the Slack bot; null on any other channel,
     * on WhatsApp, which gives a bot no username, and while the binding has not learned it. The caller holds a
     * transaction.
     */
    public static @Nullable String of(Conversation conversation) {
        if (conversation.agent == null) return null;
        if (ChannelType.TELEGRAM.value.equals(conversation.channelType)) {
            var binding = telegramBinding(conversation);
            return binding == null ? null : binding.botUsername;
        }
        if (ChannelType.SLACK.value.equals(conversation.channelType)) {
            var binding = SlackBinding.findByAgentOrAncestor(conversation.agent);
            return binding == null ? null : binding.botName;
        }
        return null;
    }

    /** A forum topic routed to another agent runs on that agent, but its bot is the one the topic belongs to. */
    private static @Nullable TelegramBinding telegramBinding(Conversation conversation) {
        if (conversation.peerId != null) {
            var address = TelegramMessageAddressing.chatAddress(conversation.peerId);
            if (address.threadId() != null) {
                var topic = TelegramTopicBinding.findByAgentAndTopic(conversation.agent, address.chatId(),
                        address.threadId());
                if (topic != null) return topic.binding;
            }
        }
        return TelegramBinding.findByAgentOrAncestor(conversation.agent);
    }
}
