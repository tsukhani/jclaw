package services;

import models.CompressionMetric;
import models.CompressionMetric.Kind;
import models.CompressionRollup;
import org.hibernate.query.NativeQuery;
import org.jspecify.annotations.Nullable;
import play.Logger;
import play.db.jpa.JPA;
import utils.AppClock;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Records compression-pipeline events (JCLAW-467) and adds each to its hour's {@link CompressionRollup} (JF-659).
 * Recording is best-effort — a failed write never disrupts an agent run — and skipped for agent-less compressions
 * and guards (the pure pipeline test seam passes a null agentId). {@code GET /api/metrics/compression} reads the
 * rollup and {@code /api/metrics/compression/rows} pages the raw rows.
 */
public final class CompressionMetrics {

    // ON DUPLICATE KEY is H2's MySQL mode, which db.url sets. H2 settles the race itself, so two writers adding a
    // group's first event at once both count, and neither fails on the key inside its caller's transaction.
    private static final String UPSERT = "INSERT INTO compression_rollups (rollup_key, hour_start, kind, agent_id,"
            + " channel, content_type, algorithm, tool_name, result_hash, ccr_hit, events, tokens_before,"
            + " tokens_after) VALUES (:rollupKey, :hourStart, :kind, :agentId, :channel, :contentType, :algorithm,"
            + " :toolName, :resultHash, :ccrHit, :events, :tokensBefore, :tokensAfter)"
            + " ON DUPLICATE KEY UPDATE events = events + :events, tokens_before = tokens_before + :tokensBefore,"
            + " tokens_after = tokens_after + :tokensAfter";

    private static final String HOUR_OF_ROW = "FLOOR(EXTRACT(EPOCH FROM created_at) / 3600)";
    private static final String GROUPED = "kind, agent_id, channel, content_type, algorithm, tool_name, result_hash,"
            + " ccr_hit";

    private CompressionMetrics() {}

    public static void recordCompression(@Nullable String agentId, @Nullable String channel, @Nullable String toolName,
                                         String resultHash, String modelId, String contentType, String algorithm,
                                         int tokensBefore, int tokensAfter) {
        if (agentId == null) return; // agent-less (test seam) — nothing to attribute
        var m = new CompressionMetric();
        m.kind = Kind.COMPRESSION;
        m.agentId = agentId;
        m.channel = channel;
        m.toolName = toolName;
        m.resultHash = resultHash;
        m.modelId = modelId;
        m.contentType = contentType;
        m.algorithm = algorithm;
        m.tokensBefore = tokensBefore;
        m.tokensAfter = tokensAfter;
        record(m);
    }

    public static void recordInflationGuard(@Nullable String agentId, @Nullable String channel, String modelId, String contentType,
                                            int tokensBefore, int tokensAfter) {
        if (agentId == null) return;
        var m = new CompressionMetric();
        m.kind = Kind.INFLATION_GUARD;
        m.agentId = agentId;
        m.channel = channel;
        m.modelId = modelId;
        m.contentType = contentType;
        m.tokensBefore = tokensBefore;
        m.tokensAfter = tokensAfter;
        record(m);
    }

    /** One {@code ccr_retrieve} lookup: the calling agent and, on a hit, the tool and result that came back. */
    public static void recordCcrRetrieval(@Nullable String agentId, @Nullable String toolName,
                                          @Nullable String resultHash, boolean hit) {
        var m = new CompressionMetric();
        m.kind = Kind.CCR_RETRIEVAL;
        m.agentId = agentId;
        m.algorithm = "ccr";
        m.ccrHit = hit;
        m.toolName = hit ? toolName : null;
        m.resultHash = hit ? resultHash : null;
        record(m);
    }

    /**
     * Save {@code m}, stamped now unless it carries a {@code createdAt}, to the microsecond, and add it to its
     * hour's rollup in the same transaction, so the rollup never counts an event the raw rows lack or the reverse.
     */
    public static void record(CompressionMetric m) {
        try {
            Tx.run(() -> {
                // The column keeps microseconds and H2 rounds the rest half up, so 10:59:59.9999995 would be
                // stored as 11:00 while the rollup counted it at 10:00.
                m.createdAt = (m.createdAt == null ? AppClock.now() : m.createdAt).truncatedTo(ChronoUnit.MICROS);
                m.save();
                var event = new CompressionRollup();
                event.hourStart = m.createdAt.truncatedTo(ChronoUnit.HOURS);
                event.kind = m.kind;
                event.agentId = m.agentId;
                event.channel = m.channel;
                event.contentType = m.contentType;
                event.algorithm = m.algorithm;
                event.toolName = m.toolName;
                event.resultHash = m.resultHash;
                event.ccrHit = m.ccrHit;
                event.events = 1;
                event.tokensBefore = m.tokensBefore;
                event.tokensAfter = m.tokensAfter;
                add(event);
            });
        } catch (RuntimeException e) {
            // Metrics are best-effort; a write failure must never disrupt the run.
            Logger.debug("[metrics] dropped a compression metric: %s", e.getMessage());
        }
    }

    /** Delete every recorded metric and its rollup (operator-triggered reset). Returns the event count removed. */
    public static long reset() {
        return Tx.run(() -> {
            CompressionRollup.deleteAll();
            return (long) CompressionMetric.deleteAll();
        });
    }

    /**
     * Rebuild the rollup from the raw rows when its event count differs from theirs: on the first boot after the
     * rollup was added, and after a release without it wrote rows. Returns the events the rebuild counted, or
     * {@code -1} when the counts already agreed.
     *
     * <p>Safe beside live writers: the rebuild adds to a group a writer created after its delete rather than
     * replacing it, and a writer whose row it could not see adds that row itself once the rebuild commits.
     */
    public static long reconcileRollup() {
        return Tx.run(() -> {
            // One statement, so a writer committing between two reads cannot fake a mismatch.
            var counts = (Object[]) JPA.em().createNativeQuery("SELECT (SELECT COUNT(*) FROM compression_metrics),"
                    + " (SELECT COALESCE(SUM(events), 0) FROM compression_rollups)").getSingleResult();
            if (asLong(counts[0]) == asLong(counts[1])) return -1L;

            CompressionRollup.deleteAll();
            long events = 0;
            for (var o : JPA.em().createNativeQuery("SELECT " + HOUR_OF_ROW + ", " + GROUPED
                    + ", COUNT(*), SUM(tokens_before), SUM(tokens_after) FROM compression_metrics"
                    + " GROUP BY " + HOUR_OF_ROW + ", " + GROUPED).getResultList()) {
                var r = (Object[]) o;
                var group = new CompressionRollup();
                group.hourStart = Instant.ofEpochSecond(asLong(r[0]) * 3600);
                group.kind = Kind.valueOf((String) r[1]);
                group.agentId = (String) r[2];
                group.channel = (String) r[3];
                group.contentType = (String) r[4];
                group.algorithm = (String) r[5];
                group.toolName = (String) r[6];
                group.resultHash = (String) r[7];
                group.ccrHit = (Boolean) r[8];
                group.events = asLong(r[9]);
                group.tokensBefore = asLong(r[10]);
                group.tokensAfter = asLong(r[11]);
                add(group);
                events += group.events;
            }
            return events;
        });
    }

    private static void add(CompressionRollup group) {
        var upsert = JPA.em().createNativeQuery(UPSERT)
                .setParameter("rollupKey", group.groupKey())
                .setParameter("hourStart", group.hourStart)
                .setParameter("kind", group.kind.name())
                .setParameter("agentId", group.agentId)
                .setParameter("channel", group.channel)
                .setParameter("contentType", group.contentType)
                .setParameter("algorithm", group.algorithm)
                .setParameter("toolName", group.toolName)
                .setParameter("resultHash", group.resultHash)
                .setParameter("ccrHit", group.ccrHit)
                .setParameter("events", group.events)
                .setParameter("tokensBefore", group.tokensBefore)
                .setParameter("tokensAfter", group.tokensAfter);
        // A native write naming no table makes Hibernate evict every second-level cache region, Agent's included.
        upsert.unwrap(NativeQuery.class).addSynchronizedEntityClass(CompressionRollup.class);
        // H2 runs the update half against the snapshot the statement began with, so a writer that waited on a rebuild
        // updates the row the rebuild deleted and reports 0 rows (JF-745). A new statement sees the row it put back.
        for (int attempt = 1; upsert.executeUpdate() == 0; attempt++) {
            if (attempt == 3) throw new IllegalStateException("The compression rollup upsert matched no row 3 times");
        }
    }

    // COUNT and SUM come back as the dialect's integer type from native SQL, and the hour as a decimal.
    private static long asLong(@Nullable Object value) {
        return value == null ? 0 : ((Number) value).longValue();
    }
}
