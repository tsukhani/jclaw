package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import play.db.jpa.Model;
import utils.AppClock;

import java.time.Instant;
import java.util.List;

@Entity
@Table(name = "event_log", indexes = {
        @Index(name = EventLog.TIMESTAMP_INDEX, columnList = "timestamp"),
        @Index(name = "idx_event_log_category_level", columnList = "category,level")
})
public class EventLog extends Model {

    /** Named in {@code services.EventLogQuery}'s index hint as well as here. */
    public static final String TIMESTAMP_INDEX = "idx_event_log_timestamp";

    @Column(nullable = false)
    public Instant timestamp;

    @Column(nullable = false, length = 10)
    public String level;

    @Column(nullable = false, length = 50)
    public String category;

    @Column(name = "agent_id")
    public String agentId;

    @Column(length = 50)
    public String channel;

    @Column(nullable = false, length = 500)
    public String message;

    @Column(columnDefinition = "TEXT")
    public String details;

    @Column(name = "created_at", nullable = false, updatable = false)
    public Instant createdAt;

    @PrePersist
    void onCreate() {
        createdAt = AppClock.now();
        if (timestamp == null) {
            timestamp = createdAt;
        }
    }

    public static List<EventLog> findRecent(int limit) {
        return EventLog.find("ORDER BY timestamp DESC").fetch(limit);
    }

    public static long deleteOlderThan(Instant cutoff) {
        return EventLog.delete("timestamp < ?1", cutoff);
    }
}
