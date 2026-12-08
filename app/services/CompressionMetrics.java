package services;

import jakarta.persistence.Query;
import models.CompressionMetric;
import models.CompressionMetric.Kind;
import models.CompressionRollup;
import org.hibernate.query.NativeQuery;
import org.jspecify.annotations.Nullable;
import play.Logger;
import play.db.jpa.JPA;
import utils.AppClock;

import java.lang.ScopedValue.CallableOp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.BitSet;
import java.util.Collections;
import java.util.EnumMap;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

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

    private static final String SHIFT = "UPDATE compression_rollups SET events = events + :events,"
            + " tokens_before = tokens_before + :tokensBefore, tokens_after = tokens_after + :tokensAfter"
            + " WHERE rollup_key = :rollupKey";
    private static final String DROP_IF_EMPTY = "DELETE FROM compression_rollups WHERE rollup_key = :rollupKey"
            + " AND events = 0";

    private static final String HOUR_OF_ROW = "FLOOR(EXTRACT(EPOCH FROM created_at) / 3600)";
    private static final String HOUR_OF_GROUP = "FLOOR(EXTRACT(EPOCH FROM hour_start) / 3600)";
    private static final String FIELDS = "agent_id, channel, content_type, algorithm, tool_name, result_hash, ccr_hit";

    // The hour of the oldest raw row, NULL with none. Each kind's first row is one seek on ix_cm_kind_created, which
    // H2 2.5 sorts by only when the ORDER BY names the index's columns from the first; MIN(created_at) reads every
    // row. CompressionRollupTest fails a kind missing here, whose rows would read as older than the raw history.
    private static final String FIRST_RAW_HOUR = "(SELECT FLOOR(EXTRACT(EPOCH FROM MIN(o.t)) / 3600) FROM ("
            + "(SELECT created_at AS t FROM compression_metrics WHERE kind = 'COMPRESSION'"
            + " ORDER BY kind, created_at LIMIT 1)"
            + " UNION ALL (SELECT created_at FROM compression_metrics WHERE kind = 'INFLATION_GUARD'"
            + " ORDER BY kind, created_at LIMIT 1)"
            + " UNION ALL (SELECT created_at FROM compression_metrics WHERE kind = 'CCR_RETRIEVAL'"
            + " ORDER BY kind, created_at LIMIT 1)) o)";

    // Rollup hours older than the oldest raw row are history a retention delete kept, never a difference.
    private static final String ROLLUP_SINCE_FIRST_RAW_HOUR = HOUR_OF_GROUP + " >= " + FIRST_RAW_HOUR;

    // COUNT(*) is H2's stored row count, so with the totals equal a start reads no raw row.
    private static final String TOTALS = "SELECT (SELECT COUNT(*) FROM compression_metrics),"
            + " (SELECT COALESCE(SUM(events), 0) FROM compression_rollups WHERE " + ROLLUP_SINCE_FIRST_RAW_HOUR + ")";

    private static final String DIFFERING_HOURS = "SELECT kind, h FROM ("
            + "SELECT kind, " + HOUR_OF_ROW + " AS h, COUNT(*) AS n FROM compression_metrics"
            + " GROUP BY kind, " + HOUR_OF_ROW
            + " UNION ALL SELECT kind, " + HOUR_OF_GROUP + ", -SUM(events) FROM compression_rollups"
            + " WHERE " + ROLLUP_SINCE_FIRST_RAW_HOUR + " GROUP BY kind, " + HOUR_OF_GROUP
            + ") t GROUP BY kind, h HAVING SUM(n) <> 0";

    // One kind's raw groups and rollup groups over hours of one day, side by side, where they differ. One statement,
    // so a writer's raw row and its rollup event are both in it or neither is.
    private static final String DIFFERING_GROUPS = "SELECT h, " + FIELDS + ", SUM(raw_events), SUM(raw_before),"
            + " SUM(raw_after), SUM(rolled_events), SUM(rolled_before), SUM(rolled_after), SUM(rolled_rows) FROM ("
            + "SELECT " + HOUR_OF_ROW + " AS h, " + FIELDS + ", COUNT(*) AS raw_events,"
            + " SUM(tokens_before) AS raw_before, SUM(tokens_after) AS raw_after, 0 AS rolled_events,"
            + " 0 AS rolled_before, 0 AS rolled_after, 0 AS rolled_rows FROM compression_metrics"
            + " WHERE kind = :kind AND created_at >= :from AND created_at < :to GROUP BY " + HOUR_OF_ROW + ", " + FIELDS
            + " UNION ALL SELECT " + HOUR_OF_GROUP + ", " + FIELDS + ", 0, 0, 0, events, tokens_before, tokens_after, 1"
            + " FROM compression_rollups WHERE kind = :kind AND hour_start >= :from AND hour_start < :to"
            + " AND " + ROLLUP_SINCE_FIRST_RAW_HOUR
            + ") t GROUP BY h, " + FIELDS + " HAVING SUM(raw_events) <> SUM(rolled_events)"
            + " OR SUM(raw_before) <> SUM(rolled_before) OR SUM(raw_after) <> SUM(rolled_after)";

    // Plain JPQL, which H2 serves from ix_cm_kind_created (CompressionMetricCleanupJobTest reads the plans): no index
    // leads with created_at. H2 2.5 reads the index in order only when the ORDER BY names its columns from the first.
    private static final String OLDEST_OF_KIND = "SELECT m.createdAt FROM CompressionMetric m WHERE m.kind = :kind"
            + " ORDER BY m.kind, m.createdAt";
    private static final String DELETE_OF_KIND_BEFORE = "DELETE FROM CompressionMetric m WHERE m.kind = :kind"
            + " AND m.createdAt < :before";

    private static final int FETCH_SIZE = 500;

    // Two reconciles reading one difference before either applied it would each add it.
    private static final ReentrantLock RECONCILE = new ReentrantLock();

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
     * Sets the rollup right where its events of a kind and hour differ from the raw rows': on the first start after
     * the rollup was added, after a release without it wrote rows, and after a manual delete. Only the groups that
     * differ change, a day per transaction, each read streaming one kind's groups of that day (JF-907).
     *
     * <p>Rollup hours older than the oldest raw row are kept: they are the history a retention delete left. A delete
     * must take whole hours, or the hour it cut into is set to what is left of it.
     *
     * <p>Safe beside live writers: each read sees a writer's raw row and its rollup event together or neither, and
     * every write here adds the difference to the row as it stands then, so an event added after the read is counted
     * once. Call it with no transaction open, as {@code CompressionRollupJob} does: inside one, no day would commit,
     * or release its locks, before the caller's transaction ends.
     */
    public static Rebuilt reconcileRollup() {
        if (JPA.isInsideTransaction()) {
            throw new IllegalStateException(
                    "The compression rollup reconcile commits a day at a time, so it must run with no transaction open");
        }
        RECONCILE.lock();
        try {
            var days = Tx.run(() -> differingDays());
            var probe = PROBE.isBound() ? PROBE.get() : null;
            int hours = 0;
            long events = 0;
            for (var day : days.values()) {
                hours += day.hours().cardinality();
                events += Tx.run(() -> setRight(day, probe));
            }
            return new Rebuilt(hours, events);
        } finally {
            RECONCILE.unlock();
        }
    }

    /**
     * Deletes the raw rows recorded before the UTC hour {@code before} falls in, and returns how many went (JF-908).
     * Whole hours, as {@link #reconcileRollup} requires, so the rollup keeps every deleted hour as it was and the next
     * reconcile reads none of them.
     *
     * <p>With no row that old it reads each kind's oldest row and nothing else. Otherwise the rollup is reconciled
     * first, under the same lock, so a raw row it lacks is counted before the row goes: an install upgrading from a
     * release without the rollup starts this delete beside {@code CompressionRollupJob}. The rows then go a UTC day
     * at a time, oldest first, each day in a transaction of its own and each kind by a range on
     * {@code ix_cm_kind_created} (JF-910). A day's transaction takes every kind's rows of it, so each commit leaves a
     * whole-hour cut: a commit between two kinds would leave one kind's deleted hours above another kind's oldest row,
     * which the reconcile would read as differences and take out of the rollup.
     *
     * <p>Call it with no transaction open, as the reconcile requires.
     */
    public static int deleteRawBefore(Instant before) {
        var hour = before.truncatedTo(ChronoUnit.HOURS);
        if (Tx.run(() -> oldestBefore(hour)).isEmpty()) return 0;
        RECONCILE.lock();
        try {
            reconcileRollup();
            int deleted = 0;
            while (true) {
                int day = Tx.run(() -> deleteOldestDayBefore(hour));
                if (day == 0) return deleted;
                deleted += day;
            }
        } finally {
            RECONCILE.unlock();
        }
    }

    /** Each kind's oldest raw row, for the kinds whose oldest row is older than {@code hour}. */
    private static EnumMap<Kind, Instant> oldestBefore(Instant hour) {
        var oldest = new EnumMap<Kind, Instant>(Kind.class);
        for (var kind : Kind.values()) {
            for (var first : JPA.em().createQuery(OLDEST_OF_KIND, Instant.class)
                    .setParameter("kind", kind)
                    .setMaxResults(1)
                    .getResultList()) {
                if (first.isBefore(hour)) oldest.put(kind, first);
            }
        }
        return oldest;
    }

    /** Deletes every kind's raw rows of the UTC day the oldest falls in, up to {@code hour}; 0 once none is older. */
    private static int deleteOldestDayBefore(Instant hour) {
        var oldest = oldestBefore(hour);
        if (oldest.isEmpty()) return 0;
        var dayEnd = Collections.min(oldest.values()).truncatedTo(ChronoUnit.DAYS).plus(1, ChronoUnit.DAYS);
        var end = dayEnd.isBefore(hour) ? dayEnd : hour;
        int deleted = 0;
        for (var first : oldest.entrySet()) {
            if (!first.getValue().isBefore(end)) continue;
            deleted += JPA.em().createQuery(DELETE_OF_KIND_BEFORE)
                    .setParameter("kind", first.getKey())
                    .setParameter("before", end)
                    .executeUpdate();
        }
        return deleted;
    }

    /** What a reconcile did: the hours whose counts differed, and the raw events of the groups it set right. */
    public record Rebuilt(int hours, long events) {
        public static final Rebuilt NONE = new Rebuilt(0, 0);
    }

    /** One read of a reconcile: {@code kind}'s groups over {@code [from, to)} of one day, {@code groups} of which differed. */
    public record RollupRead(Kind kind, Instant from, Instant to, int groups) {}

    /** One UTC day with hours to set right: each kind's first and last differing hour, and which of its hours differ. */
    private record Day(EnumMap<Kind, long[]> spans, BitSet hours) {}

    private static SortedMap<Long, Day> differingDays() {
        var totals = (Object[]) JPA.em().createNativeQuery(TOTALS).getSingleResult();
        var days = new TreeMap<Long, Day>();
        if (asLong(totals[0]) == asLong(totals[1])) return days;
        try (var rows = rows(JPA.em().createNativeQuery(DIFFERING_HOURS))) {
            rows.forEach(r -> {
                var kind = Kind.valueOf((String) r[0]);
                long hour = asLong(r[1]);
                var day = days.computeIfAbsent(Math.floorDiv(hour, 24),
                        d -> new Day(new EnumMap<>(Kind.class), new BitSet(24)));
                day.hours().set((int) Math.floorMod(hour, 24));
                day.spans().merge(kind, new long[]{hour, hour},
                        (a, b) -> new long[]{Math.min(a[0], b[0]), Math.max(a[1], b[1])});
            });
        }
        return days;
    }

    private static long setRight(Day day, @Nullable RebuildProbe probe) {
        long events = 0;
        for (var span : day.spans().entrySet()) {
            var kind = span.getKey();
            var from = Instant.ofEpochSecond(span.getValue()[0] * 3600);
            var to = Instant.ofEpochSecond((span.getValue()[1] + 1) * 3600);
            int groups = 0;
            try (var rows = rows(JPA.em().createNativeQuery(DIFFERING_GROUPS)
                    .setParameter("kind", kind.name())
                    .setParameter("from", from)
                    .setParameter("to", to))) {
                if (probe != null) probe.opened(kind, from, to);
                for (var it = rows.iterator(); it.hasNext(); groups++) events += setRight(kind, it.next());
            }
            if (probe != null) probe.applied(new RollupRead(kind, from, to, groups));
        }
        return events;
    }

    /** Sets one differing group right and returns its raw events. */
    private static long setRight(Kind kind, Object[] r) {
        var group = new CompressionRollup();
        group.hourStart = Instant.ofEpochSecond(asLong(r[0]) * 3600);
        group.kind = kind;
        group.agentId = (String) r[1];
        group.channel = (String) r[2];
        group.contentType = (String) r[3];
        group.algorithm = (String) r[4];
        group.toolName = (String) r[5];
        group.resultHash = (String) r[6];
        group.ccrHit = (Boolean) r[7];
        long rawEvents = asLong(r[8]);
        if (asLong(r[14]) == 0) {
            group.events = rawEvents;
            group.tokensBefore = asLong(r[9]);
            group.tokensAfter = asLong(r[10]);
            add(group);
            return rawEvents;
        }
        // The difference, not the raw totals: a writer that committed after the read has added its event already.
        var key = group.groupKey();
        write(SHIFT)
                .setParameter("rollupKey", key)
                .setParameter("events", rawEvents - asLong(r[11]))
                .setParameter("tokensBefore", asLong(r[9]) - asLong(r[12]))
                .setParameter("tokensAfter", asLong(r[10]) - asLong(r[13]))
                .executeUpdate();
        // The shift holds the row's lock until the day commits, so no event lands between it and this delete; a
        // writer that waited finds the row gone and inserts it anew (JF-745).
        if (rawEvents == 0) write(DROP_IF_EMPTY).setParameter("rollupKey", key).executeUpdate();
        return rawEvents;
    }

    /** What {@link #callWithRebuildProbeForTest} hands each read of a reconcile. */
    public interface RebuildProbe {
        /** The read's query has run, and none of its groups is set right yet. */
        default void opened(Kind kind, Instant from, Instant to) {}

        /** The read's groups are set right, in the day's transaction, which has not committed yet. */
        void applied(RollupRead read);
    }

    private static final ScopedValue<RebuildProbe> PROBE = ScopedValue.newInstance();

    /**
     * Test seam: a reconcile on this thread inside {@code body} reports each of its reads to {@code probe}.
     * {@code CapabilityRulesTest} fails the build if anything in {@code app/} calls it.
     */
    public static <T, X extends Throwable> T callWithRebuildProbeForTest(RebuildProbe probe, CallableOp<T, X> body)
            throws X {
        return ScopedValue.where(PROBE, probe).call(body);
    }

    @SuppressWarnings("unchecked")
    private static Stream<Object[]> rows(Query query) {
        return (Stream<Object[]>) query.unwrap(NativeQuery.class).setFetchSize(FETCH_SIZE).getResultStream();
    }

    private static Query write(String sql) {
        var query = JPA.em().createNativeQuery(sql);
        // A native write naming no table makes Hibernate evict every second-level cache region, Agent's included.
        query.unwrap(NativeQuery.class).addSynchronizedEntityClass(CompressionRollup.class);
        return query;
    }

    private static void add(CompressionRollup group) {
        var upsert = write(UPSERT)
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
