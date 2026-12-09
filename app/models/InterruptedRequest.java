package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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
 * A request in a web conversation whose reply was stopped, kept until the operator queues it again or dismisses it
 * (JF-689, M1 D1 to D3): stored, so a restart keeps it, and deleted with its conversation.
 */
@Entity
@Table(name = "interrupted_request")
public class InterruptedRequest extends Model {

    @ManyToOne(optional = false)
    @JoinColumn(name = "conversation_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Conversation conversation;

    @ManyToOne(optional = false)
    @JoinColumn(name = "agent_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Agent agent;

    @Column(name = "channel_type", nullable = false)
    public String channelType;

    @Column(name = "peer_id")
    public String peerId;

    @Column(nullable = false, columnDefinition = "TEXT")
    public String text;

    /** The files it was sent with, as a JSON array of {@code AttachmentService.Input}; null when there are none. */
    @Column(columnDefinition = "TEXT")
    public String attachments;

    /** The kind its USER row is saved with, as a side's included answer's is (JF-692 D22); null for a plain request. */
    @Column(name = "message_kind")
    public String messageKind;

    /** The metadata JSON its USER row is saved with beside {@link #messageKind}. */
    @Column(columnDefinition = "TEXT")
    public String metadata;

    /** The request that took its place; null when a plain Stop stopped it (D2). */
    @Column(name = "interrupted_for", columnDefinition = "TEXT")
    public String interruptedFor;

    /** The stop marker under its partial reply; null when its request row was never written, or not yet. */
    @Column(name = "marker_message_id")
    public Long markerMessageId;

    @Column(name = "interrupted_at", nullable = false, updatable = false)
    public Instant interruptedAt;

    @PrePersist
    void onCreate() {
        if (interruptedAt == null) interruptedAt = AppClock.now();
    }
}
