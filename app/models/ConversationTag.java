package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import play.db.jpa.Model;

/**
 * One free-form label on a top-level conversation, as {@link services.ConversationTags} normalized it. The bulk
 * conversation deletes are JPQL and skip entity callbacks, so the row goes with its conversation through the database
 * cascade.
 */
@Entity
@Table(name = "conversation_tag",
        uniqueConstraints = @UniqueConstraint(name = "uk_conversation_tag", columnNames = {"conversation_id", "tag"}),
        indexes = @Index(name = "idx_conversation_tag_tag", columnList = "tag"))
public class ConversationTag extends Model {

    @ManyToOne(optional = false)
    @JoinColumn(name = "conversation_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Conversation conversation;

    @Column(nullable = false, length = 40)
    public String tag;
}
