package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import play.db.jpa.Model;
import utils.AppClock;

import java.time.Instant;

/**
 * One topic of a conversation's outline (JF-691): a heading a summary model wrote for a run of its exchanges. A topic
 * covers every row after the topic before it up to {@link #throughMessageId}, so the chat counts its rows from the rows
 * still there and a deleted message only moves the range (M1 D37). Written once per part and never summarized again;
 * only the conversation's last topic is extended, when the next part continues it (D33).
 */
@Entity
@Table(name = "conversation_topic", indexes = {
        @Index(name = "idx_conversation_topic_conversation", columnList = "conversation_id,through_message_id")
})
public class ConversationTopic extends Model {

    @ManyToOne(optional = false)
    @JoinColumn(name = "conversation_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Conversation conversation;

    @Column(nullable = false, length = 300)
    public String heading;

    /** The id of the last row it covers. No FK: the row may be deleted and the topic keeps its place. */
    @Column(name = "through_message_id", nullable = false)
    public Long throughMessageId;

    /**
     * {@code "providerName/modelId"} that wrote its heading last, or {@link services.ConversationTopics#FOLDED_BY} for the
     * topic of a backlog's older exchanges, which no model read.
     */
    @Column(nullable = false, length = 255)
    public String model;

    @Column(name = "created_at", nullable = false, updatable = false)
    public Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    public Instant updatedAt;

    @PrePersist
    void onCreate() {
        var now = AppClock.now();
        createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = AppClock.now();
    }
}
