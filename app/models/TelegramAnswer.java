package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import play.db.jpa.JPA;
import play.db.jpa.Model;

import java.util.List;

/**
 * A message a Telegram bot sent as a reply in a conversation, by the id Telegram gave it (JF-723). A reply quoting it
 * in that conversation brings in nothing the conversation has not read, since whatever outside content the reply
 * carried marked the conversation already; a reply quoting any other message of the bot's marks it, a delivery and a
 * message JClaw has no record of alike.
 */
@Entity
@Table(name = "telegram_answer", indexes = @Index(name = "idx_telegram_answer_lookup",
        columnList = "binding_id,chat_id,message_id"))
public class TelegramAnswer extends Model {

    @ManyToOne(optional = false, fetch = FetchType.LAZY)
    @JoinColumn(name = "conversation_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Conversation conversation;

    /** The {@code telegram_binding} whose bot sent it: Telegram numbers a private chat's messages per bot. */
    @Column(name = "binding_id", nullable = false)
    public long bindingId;

    @Column(name = "chat_id", nullable = false)
    public String chatId;

    @Column(name = "message_id", nullable = false)
    public int messageId;

    public static void record(long conversationId, long bindingId, String chatId, List<Integer> messageIds) {
        var conversation = JPA.em().getReference(Conversation.class, conversationId);
        for (var id : messageIds) {
            var row = new TelegramAnswer();
            row.conversation = conversation;
            row.bindingId = bindingId;
            row.chatId = chatId;
            row.messageId = id;
            row.save();
        }
    }

    /** Whether {@code bindingId}'s bot sent message {@code messageId} of {@code chatId} as a reply in the conversation. */
    public static boolean isAnswerIn(long conversationId, long bindingId, String chatId, int messageId) {
        return count("conversation.id = ?1 and bindingId = ?2 and chatId = ?3 and messageId = ?4",
                conversationId, bindingId, chatId, messageId) > 0;
    }
}
