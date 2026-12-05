package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import play.db.jpa.Model;
import utils.AppClock;

import java.time.Instant;

/**
 * The token usage of one {@code /btw} answer (JF-213), so the Chat Cost panel counts it as it counts a reply. Only the
 * usage: the question and the answer live in {@code services.SideThreads} and never reach the database.
 */
@Entity
@Table(name = "side_answer_usage", indexes = {
        @Index(name = "idx_side_answer_usage_conversation", columnList = "conversation_id")
})
public class SideAnswerUsage extends Model {

    @ManyToOne(optional = false)
    @JoinColumn(name = "conversation_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Conversation conversation;

    /** The usage JSON a reply's {@link Message#usageJson} carries, naming the model that answered. */
    @Column(name = "usage_json", columnDefinition = "TEXT", nullable = false)
    public String usageJson;

    @Column(name = "created_at", nullable = false, updatable = false)
    public Instant createdAt;

    @PrePersist
    void onCreate() {
        createdAt = AppClock.now();
    }
}
