package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import play.db.jpa.Model;
import utils.AppClock;

import java.time.Instant;
import java.util.List;

/**
 * A message JClaw sent to a channel outside any conversation, such as a task result, kept so a
 * reply quoting it can carry its text into the agent's turn (JCLAW-1295). A WhatsApp quote and a
 * Slack thread name only the platform's id for the message they answer. A Telegram reply carries
 * the text itself, so its row only records the delivery: what leaves a reply unmarked is the
 * message being a {@link TelegramAnswer} of the reply's conversation (JF-723).
 */
@Entity
@Table(name = "delivered_message", indexes = @Index(name = "idx_delivered_message_lookup",
        columnList = "channel_type,platform_message_id"))
public class DeliveredMessage extends Model {

    @Column(name = "channel_type", nullable = false)
    public String channelType;

    /**
     * The binding whose bot sent it: a {@code slack_binding}, {@code whatsapp_binding} or {@code telegram_binding}
     * id, by channel type. A reply reaches only that binding's agent, since every bot in a Slack channel receives it.
     * Null on a row recorded before bindings were, which a reply on any binding still matches.
     */
    @Column(name = "binding_id")
    public Long bindingId;

    /** Where it was sent: a Slack channel id, a WhatsApp number, a Telegram chat id. */
    @Column(name = "chat_id", nullable = false)
    public String chatId;

    /** The platform's id for the sent message: a Slack {@code ts}, a WhatsApp or Telegram message id. */
    @Column(name = "platform_message_id", nullable = false)
    public String platformMessageId;

    /**
     * The most characters {@link #source} holds. Raising it would not reach an installed database, whose column
     * {@code jpa.ddl=update} never widens.
     */
    public static final int SOURCE_LENGTH = 255;

    /** Completes "Replying to …", e.g. "the result of task 'payslip'". */
    @SuppressWarnings("java:S3254") // SOURCE_LENGTH is what callers cut the text to, so the column names it too
    @Column(nullable = false, length = SOURCE_LENGTH)
    public String source;

    @Column(nullable = false, columnDefinition = "TEXT")
    public String text;

    @Column(name = "created_at", nullable = false)
    public Instant createdAt;

    /** When a Slack thread reply first carried this message; later replies find it in the conversation. */
    @Column(name = "quoted_at")
    public Instant quotedAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) createdAt = AppClock.now();
    }

    /** One row per id: a message chunked into several sends is quotable by any of them. */
    public static void record(String channelType, long bindingId, String chatId, List<String> platformMessageIds,
                              String source, String text) {
        for (var id : platformMessageIds) {
            var row = new DeliveredMessage();
            row.channelType = channelType;
            row.bindingId = bindingId;
            row.chatId = chatId;
            row.platformMessageId = id;
            row.source = source;
            row.text = text;
            row.save();
        }
    }

    /** Stamp {@link #quotedAt}; true only for the call that stamped it, so concurrent replies quote it once. */
    public static boolean markFirstQuote(Long id) {
        return JPA.em().createQuery(
                        "UPDATE DeliveredMessage d SET d.quotedAt = :now WHERE d.id = :id AND d.quotedAt IS NULL")
                .setParameter("now", AppClock.now())
                .setParameter("id", id)
                .executeUpdate() == 1;
    }

    /** The message with this id that {@code bindingId}'s bot delivered, or null; {@code chatId} null matches any chat. */
    public static @Nullable DeliveredMessage findDelivered(String channelType, long bindingId, @Nullable String chatId,
                                                           String platformMessageId) {
        var sentByThisBot = "channelType = ?1 and platformMessageId = ?2 and (bindingId = ?3 or bindingId is null)";
        return chatId == null
                ? DeliveredMessage.find(sentByThisBot, channelType, platformMessageId, bindingId).first()
                : DeliveredMessage.find(sentByThisBot + " and chatId = ?4",
                        channelType, platformMessageId, bindingId, chatId).first();
    }
}
