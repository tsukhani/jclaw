package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import play.db.jpa.Model;
import utils.AppClock;

import java.time.Instant;

/**
 * One provider call no turn's usage record counts (JF-1437): a plain chat call, such as a compaction summary, a
 * conversation's topics, the Chrome bridge's finder or memory capture, or one web search through a provider's own search,
 * so Chat Cost can set this instance's whole use of a subscription against the provider's count for the account.
 */
@Entity
@Table(name = "out_of_turn_call", indexes = {
        @Index(name = "idx_out_of_turn_call_created_at", columnList = "created_at")
})
public class OutOfTurnCall extends Model {

    @Column(nullable = false, length = 100)
    public String provider;

    /** The model the provider billed, or {@code web_search} for one search. */
    @Column(name = "model_id", nullable = false, length = 200)
    public String modelId;

    @Column(name = "prompt_tokens", nullable = false)
    public long promptTokens;

    /** The part of {@link #promptTokens} read from the provider's cache. */
    @Column(name = "cached_tokens", nullable = false)
    public long cachedTokens;

    @Column(name = "completion_tokens", nullable = false)
    public long completionTokens;

    /** What the provider billed for the call, when it reported a bill; Chat Cost uses it as it uses a turn's (JF-1439). */
    @Column(name = "cost_usd")
    public Double costUsd;

    @Column(name = "created_at", nullable = false, updatable = false)
    public Instant createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) createdAt = AppClock.now();
    }
}
