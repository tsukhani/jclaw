package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import org.jspecify.annotations.Nullable;
import play.db.jpa.GenericModel;

import java.time.Instant;

/**
 * The {@link CompressionMetric} events of one hour that share every field the Chat Compression panel groups or
 * filters by, counted and summed (JF-659). {@code services.CompressionMetrics} adds each event to its hour in the
 * transaction that saves it, so the panel's totals read a row per group and hour rather than a row per event.
 */
@Entity
@Table(name = "compression_rollups", indexes = {
        @Index(name = "ix_cr_kind_hour", columnList = "kind, hour_start"),
        @Index(name = "ix_cr_agent_hour", columnList = "agent_id, hour_start")
})
public class CompressionRollup extends GenericModel {

    /** {@link #groupKey()}: a unique index over the grouped columns would let two rows with a null in them coexist. */
    @Id
    @Column(name = "rollup_key", length = 768)
    public String rollupKey;

    /** {@code hour_start}, as {@code HOUR} is reserved in H2. */
    @Column(name = "hour_start", nullable = false)
    public Instant hourStart;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    public CompressionMetric.Kind kind;

    @Column(name = "agent_id", length = 255)
    public String agentId;

    @Column(length = 32)
    public String channel;

    @Column(name = "content_type", length = 20)
    public String contentType;

    @Column(length = 40)
    public String algorithm;

    @Column(name = "tool_name", length = 255)
    public String toolName;

    @Column(name = "result_hash", length = 16)
    public String resultHash;

    @Column(name = "ccr_hit")
    public Boolean ccrHit;

    @Column(nullable = false)
    public long events;

    @Column(name = "tokens_before", nullable = false)
    public long tokensBefore;

    @Column(name = "tokens_after", nullable = false)
    public long tokensAfter;

    /**
     * The group's primary key: the hour's epoch second, then each grouped field as its length, a colon and the
     * value, or {@code ~} when null, so no two groups share a key whatever their values hold.
     */
    public String groupKey() {
        var key = new StringBuilder().append(hourStart.getEpochSecond());
        for (var field : new @Nullable String[]{kind.name(), agentId, channel, contentType, algorithm, toolName,
                resultHash, ccrHit == null ? null : ccrHit.toString()}) {
            key.append('|');
            if (field == null) key.append('~');
            else key.append(field.length()).append(':').append(field);
        }
        return key.toString();
    }
}
