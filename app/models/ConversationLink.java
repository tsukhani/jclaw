package models;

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
 * A two-way link between two top-level conversations, stored once per pair with the smaller id in {@link #lower}. The
 * bulk conversation deletes are JPQL and skip entity callbacks, so the row goes with either conversation through the
 * database cascade.
 */
@Entity
@Table(name = "conversation_link",
        uniqueConstraints = @UniqueConstraint(name = "uk_conversation_link", columnNames = {"lower_id", "higher_id"}),
        indexes = @Index(name = "idx_conversation_link_higher", columnList = "higher_id"))
public class ConversationLink extends Model {

    @ManyToOne(optional = false)
    @JoinColumn(name = "lower_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Conversation lower;

    @ManyToOne(optional = false)
    @JoinColumn(name = "higher_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Conversation higher;
}
