package services;

import models.LatencyMetric;
import org.jspecify.annotations.Nullable;
import play.Logger;
import play.db.jpa.JPA;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Async batched writer for per-segment latency samples (JCLAW-515). Mirrors
 * {@link EventLogger}: {@link #enqueue} appends to an in-memory queue off the
 * agent-turn path, and a DB write is only paid once {@link #BATCH_SIZE} samples
 * accumulate (amortized — and {@code LatencyTrace.end()} fires after the terminal
 * SSE frame, so even the batch-tripping turn pays it off the user-visible path).
 * {@code jobs.LatencyMetricFlushJob} drains the tail on a ~30s timer.
 *
 * <p>Tail loss on a hard crash (or a flush racing JPA teardown at shutdown) is
 * acceptable here: these are aggregate latency stats, not an audit log.
 */
public final class LatencyMetricRecorder {

    private LatencyMetricRecorder() {}

    private static final ConcurrentLinkedQueue<LatencyMetric> pending = new ConcurrentLinkedQueue<>();

    // A turn emits ~14 segment samples, so a larger batch than EventLogger's keeps
    // the inline flush off most turns while still bounding the in-memory backlog.
    private static final int BATCH_SIZE = 100;

    /**
     * Agent ids whose samples are never persisted (JCLAW-942). The Chat Performance
     * dashboard reads this table to describe how the operator's agents behave, and a
     * load test is not that: one c=100 run wrote 60,436 rows against 146 from real
     * chat, so the panel's percentiles described synthetic traffic almost entirely.
     *
     * <p>Only the persisted leg is suppressed. The in-memory histograms still record,
     * because that is what the run's own segment breakdown is computed from.
     *
     * <p>Eval capture needs no entry: it never calls {@code LatencyTrace.end()}, so it
     * emits no samples through any leg.
     */
    private static volatile Set<String> excludedAgentIds = Set.of();

    /** Replace the exclusion set. Called when a load test provisions its agents. */
    public static void excludeAgents(Collection<String> agentIds) {
        excludedAgentIds = Set.copyOf(agentIds);
    }

    public static boolean isExcluded(@Nullable String agentId) {
        return agentId != null && excludedAgentIds.contains(agentId);
    }

    /** Queue one sample. Cheap (constructs a detached entity, no DB); flushes inline
     *  only when the batch threshold trips on a thread holding no transaction. */
    public static void enqueue(@Nullable String agentId, String channel, String segment, long latencyMs) {
        if (isExcluded(agentId)) return;
        var m = new LatencyMetric();
        m.agentId = agentId;
        m.channel = channel;
        m.segment = segment;
        m.latencyMs = Math.max(0L, latencyMs);
        pending.add(m);
        // Never inside a transaction the thread holds, as EventLogger.record explains (JF-1084):
        // LatencyMetricFlushJob writes the batch within 30 s instead.
        if (pending.size() >= BATCH_SIZE && !JPA.isInsideTransaction()) {
            flush();
        }
    }

    /** Drain and persist the queue in one transaction of its own: a caller's rollback
     *  cannot undo it, and a sample whose save fails rolls back only the batch, never the
     *  caller's transaction. Called inline at the batch threshold and periodically by
     *  {@code jobs.LatencyMetricFlushJob}. A flush attempted while the JPA layer is
     *  tearing down (graceful shutdown) just fails the Tx and logs a warn below —
     *  acceptable for best-effort stats, and decoupled from EventLogger's shutdown flag
     *  so a test that sets it can't suppress persistence. */
    public static void flush() {
        var batch = new ArrayList<LatencyMetric>();
        LatencyMetric m;
        while ((m = pending.poll()) != null) batch.add(m);
        if (batch.isEmpty()) return;
        try {
            Tx.inOwnTransaction(() -> { for (var row : batch) row.save(); });
        } catch (Exception ex) {
            Logger.warn("Failed to flush %d latency metrics: %s", batch.size(), ex.getMessage());
        }
    }

    /** Discard queued samples without persisting, and forget the excluded agents. Test isolation only. */
    public static void clear() {
        pending.clear();
        excludedAgentIds = Set.of();
    }
}
