package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import org.jspecify.annotations.Nullable;
import play.db.jpa.GenericModel;

import java.time.Instant;

/**
 * The {@link LatencyMetric} samples of one ended hour that share an agent, a channel and a segment (JF-1520): their sum,
 * and their histogram's buckets as {@code utils.LatencyStats#buckets} writes them, so the Chat Performance dashboard
 * reads a row per group and hour rather than a row per sample. {@code services.LatencyRollups} writes an hour's rows
 * once, after it ends.
 */
@Entity
@Table(name = "latency_rollups", indexes = {
        @Index(name = "ix_lr_hour", columnList = "hour_start"),
        @Index(name = "ix_lr_agent_hour", columnList = "agent_id, hour_start")
})
public class LatencyRollup extends GenericModel {

    /** {@link #keyOf}: a unique index over the grouped columns would let two rows with a null in them coexist. */
    @Id
    @Column(name = "rollup_key", length = 768)
    public String rollupKey;

    /** {@code hour_start}, as {@code HOUR} is reserved in H2. */
    @Column(name = "hour_start", nullable = false)
    public Instant hourStart;

    @Column(name = "agent_id", length = 255)
    public String agentId;

    @Column(length = 32)
    public String channel;

    @Column(length = 40, nullable = false)
    public String segment;

    /** The samples' own sum, unclamped, as the dashboard's {@code sum_ms} adds them. */
    @Column(name = "sum_ms", nullable = false)
    public long sumMs;

    @Column(nullable = false, columnDefinition = "TEXT")
    public String buckets;

    /**
     * A group's primary key: the hour's epoch second, then each grouped field as its length, a colon and the value, or
     * {@code ~} when null, so no two groups share a key whatever their values hold.
     */
    public static String keyOf(Instant hourStart, @Nullable String agentId, @Nullable String channel, String segment) {
        var key = new StringBuilder().append(hourStart.getEpochSecond());
        for (var field : new @Nullable String[]{agentId, channel, segment}) {
            key.append('|');
            if (field == null) key.append('~');
            else key.append(field.length()).append(':').append(field);
        }
        return key.toString();
    }
}
