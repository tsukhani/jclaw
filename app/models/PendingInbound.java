package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import play.db.jpa.Model;
import utils.AppClock;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * A channel or web chat message waiting behind a busy turn, kept so a restart re-queues it (JCLAW-1521,
 * JF-351): the platform acknowledged it before JClaw stored anything, and never sends it again, and the
 * chat page shows it waiting. The drain deletes the row in the transaction that appends the message's USER
 * row.
 */
@Entity
@Table(name = "pending_inbound")
public class PendingInbound extends Model {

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

    /** The channel's id of the member who sent it; null for a row stored before the column existed. */
    @Column(name = "sender_id")
    public String senderId;

    @Column(nullable = false, columnDefinition = "TEXT")
    public String text;

    /** The staged files as a JSON array of {@code AttachmentService.Input}; null when there are none. */
    @Column(columnDefinition = "TEXT")
    public String attachments;

    @Column(name = "created_at", nullable = false, updatable = false)
    public Instant createdAt;

    /** The operator paused it in Chat's Queue panel, so a restart keeps it from running (JF-228 D5). */
    @ColumnDefault("false")
    @Column(nullable = false)
    public boolean paused;

    /** Its place in line once the Queue panel last changed the line, 0 first; null until then (JF-228 D5). */
    @Column(name = "queue_order")
    public Integer queueOrder;

    /** The kind its USER row is saved with, as a side's included answer's is (JF-692 D22); null for a plain request. */
    @Column(name = "message_kind")
    public String messageKind;

    /** The metadata JSON its USER row is saved with beside {@link #messageKind}. */
    @Column(columnDefinition = "TEXT")
    public String metadata;

    @PrePersist
    void onCreate() {
        if (createdAt == null) createdAt = AppClock.now();
    }

    /** Rows from before {@code cutoff}, oldest first, so a conversation's messages re-queue in arrival order. */
    public static List<PendingInbound> createdBefore(Instant cutoff) {
        return PendingInbound.find("createdAt < ?1 ORDER BY id", cutoff).fetch();
    }

    /** When the first of these rows arrived; null when there are none, or none is left. */
    public static @Nullable Instant earliestArrival(Collection<Long> ids) {
        if (ids.isEmpty()) return null;
        return JPA.em().createQuery("SELECT MIN(p.createdAt) FROM PendingInbound p WHERE p.id IN :ids", Instant.class)
                .setParameter("ids", ids).getSingleResult();
    }

    public record LinePlace(int order, boolean paused) {}

    /** Store each row's place and pause; a row already consumed is simply not there to update. */
    public static void storeLine(Map<Long, LinePlace> places) {
        var update = JPA.em().createQuery(
                "UPDATE PendingInbound p SET p.queueOrder = :order, p.paused = :paused WHERE p.id = :id");
        places.forEach((id, place) -> update.setParameter("order", place.order()).setParameter("paused", place.paused())
                .setParameter("id", id).executeUpdate());
    }

    /**
     * The kind and metadata the one request {@code ids} names is to be saved with; null when it is a plain request, or
     * the ids name none or several, which a batch of plain channel messages always is.
     */
    public static Message.@Nullable Kind kindOf(Collection<Long> ids) {
        if (ids.size() != 1) return null;
        PendingInbound row = PendingInbound.findById(ids.iterator().next());
        return row == null || row.messageKind == null ? null : new Message.Kind(row.messageKind, row.metadata);
    }

    public static void deleteByIds(Collection<Long> ids) {
        if (ids.isEmpty()) return;
        JPA.em().createQuery("DELETE FROM PendingInbound p WHERE p.id IN :ids")
                .setParameter("ids", ids).executeUpdate();
    }
}
