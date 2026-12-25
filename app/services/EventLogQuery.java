package services;

import models.EventLog;
import org.hibernate.Session;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import utils.JpqlFilter;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * One page of the event log for {@code GET /api/logs}, which the Logs page polls every 5 s: newest first, the higher
 * id first where timestamps tie, so every plan and every page agree on one order.
 */
public final class EventLogQuery {

    /** How a page is read. */
    public enum Plan {
        /**
         * Walk {@link EventLog#TIMESTAMP_INDEX} newest first and stop once the page is full. H2 2.5.252 otherwise
         * serves a category from {@code idx_event_log_category_level} and sorts every event of it first: 180–220 ms
         * for a category holding 63% of 237,102 events, against 0.1 ms walking (JF-902). An index on
         * {@code (category, timestamp)} was measured and H2 still sorted.
         */
        TIMESTAMP_INDEX,
        /** The database's own plan, which is faster for a rare category: 0.1 ms against 19 ms walking for 0.08%. */
        DATABASE_CHOICE
    }

    /** The filters {@code GET /api/logs} takes; a null or blank one does not filter. */
    public record Filter(@Nullable String category, @Nullable String level, @Nullable String agentId,
                         @Nullable String channel, @Nullable Instant since, @Nullable Instant until,
                         @Nullable String search) {}

    public record Counts(Map<String, Map<String, Long>> byCategoryAndLevel) {

        public long total() {
            return byCategoryAndLevel.values().stream().flatMap(m -> m.values().stream()).mapToLong(Long::longValue).sum();
        }

        /** The events a filter on this category and level matches; a null or blank one matches any. */
        public long matching(@Nullable String category, @Nullable String level) {
            long n = 0;
            for (var byCategory : byCategoryAndLevel.entrySet()) {
                if (isBlank(category) || byCategory.getKey().equals(category)) {
                    for (var byLevel : byCategory.getValue().entrySet()) {
                        if (isBlank(level) || byLevel.getKey().equals(level)) {
                            n += byLevel.getValue();
                        }
                    }
                }
            }
            return n;
        }
    }

    private static final String ORDER = "ORDER BY timestamp DESC, id DESC";

    /** A category or level filter matching more than one event in this many walks the timestamp index: over 2%. */
    private static final int COMMON_ONE_IN = 50;

    /** Counts are kept this long: their GROUP BY reads the whole category index, 12 ms warm and 45 ms cold for 237,102 events. */
    private static final long COUNTS_MAX_AGE_NANOS = Duration.ofMinutes(5).toNanos();

    private record Snapshot(Counts counts, long takenAtNanos) {}

    private static final Object COUNTS_LOCK = new Object();
    private static volatile @Nullable Snapshot snapshot;
    private static volatile @Nullable Boolean h2;

    private EventLogQuery() {}

    /** The page, read by the plan {@link #planFor} picks on H2 and by the database's own plan elsewhere. */
    public static List<EventLog> page(Filter filter, int limit, int offset) {
        var plan = isH2() ? planFor(counts(), filter.category(), filter.level()) : Plan.DATABASE_CHOICE;
        return page(filter, limit, offset, plan);
    }

    /** The page, read by the given plan. {@link Plan#TIMESTAMP_INDEX} is H2's syntax. */
    public static List<EventLog> page(Filter filter, int limit, int offset, Plan plan) {
        if (plan == Plan.DATABASE_CHOICE) {
            var where = where(filter, "agentId");
            var clause = where.hasFilters() ? where.toWhereClause() + " " + ORDER : ORDER;
            return copy(EventLog.find(clause, where.params()).from(offset).fetch(limit));
        }
        var where = where(filter, "agent_id");
        var query = JPA.em().createNativeQuery(timestampIndexSql(where), EventLog.class);
        var params = where.params();
        for (int i = 0; i < params.length; i++) {
            query.setParameter(i + 1, params[i]);
        }
        return copy(query.setFirstResult(offset).setMaxResults(limit).getResultList());
    }

    /**
     * Walk the timestamp index only when the filter names a category or level, or both, matching more than 2% of
     * events. A filter on neither keeps the database's plan, which already walks that index unfiltered.
     */
    public static Plan planFor(Counts counts, @Nullable String category, @Nullable String level) {
        if (isBlank(category) && isBlank(level)) {
            return Plan.DATABASE_CHOICE;
        }
        return counts.matching(category, level) * COMMON_ONE_IN > counts.total()
                ? Plan.TIMESTAMP_INDEX : Plan.DATABASE_CHOICE;
    }

    /**
     * The native SQL {@link Plan#TIMESTAMP_INDEX} runs for a filter, its values bound from {@code ?1} in the order
     * category, level, agent, channel, since, until, search, skipping each the filter leaves out.
     */
    public static String timestampIndexSql(Filter filter) {
        return timestampIndexSql(where(filter, "agent_id"));
    }

    private static String timestampIndexSql(JpqlFilter where) {
        var sql = "SELECT * FROM event_log USE INDEX (" + EventLog.TIMESTAMP_INDEX + ")";
        return where.hasFilters() ? sql + " WHERE " + where.toWhereClause() + " " + ORDER : sql + " " + ORDER;
    }

    private static JpqlFilter where(Filter filter, String agentIdColumn) {
        var search = filter.search();
        return new JpqlFilter()
                .eq("category", filter.category())
                .eq("level", filter.level())
                .eq(agentIdColumn, filter.agentId())
                .eq("channel", filter.channel())
                .gte("timestamp", filter.since())
                .lte("timestamp", filter.until())
                .like("LOWER(message)", search == null || search.isBlank() ? null
                        : "%" + search.toLowerCase(Locale.ROOT) + "%");
    }

    private static Counts counts() {
        synchronized (COUNTS_LOCK) {
            var current = snapshot;
            if (current != null && System.nanoTime() - current.takenAtNanos() < COUNTS_MAX_AGE_NANOS) {
                return current.counts();
            }
            return refreshCounts();
        }
    }

    /** Count the events by category and level now, and keep the counts for the next {@link #page} calls. */
    public static Counts refreshCounts() {
        var byCategoryAndLevel = new HashMap<String, Map<String, Long>>();
        for (var row : JPA.em().createQuery("SELECT e.category, e.level, COUNT(e) FROM EventLog e"
                + " GROUP BY e.category, e.level", Object[].class).getResultList()) {
            byCategoryAndLevel.computeIfAbsent((String) row[0], _ -> new HashMap<>())
                    .put((String) row[1], ((Number) row[2]).longValue());
        }
        var counts = new Counts(byCategoryAndLevel);
        snapshot = new Snapshot(counts, System.nanoTime());
        return counts;
    }

    /** Test seam: the counts kept become {@code by} older, so a test reaches their age limit without waiting for it. */
    public static void ageCountsForTest(Duration by) {
        synchronized (COUNTS_LOCK) {
            var current = Objects.requireNonNull(snapshot, "no counts are kept yet");
            snapshot = new Snapshot(current.counts(), current.takenAtNanos() - by.toNanos());
        }
    }

    private static boolean isH2() {
        var known = h2;
        if (known == null) {
            known = JPA.em().unwrap(Session.class).doReturningWork(conn -> conn.getMetaData().getDatabaseProductName()
                    .toLowerCase(Locale.ROOT).contains("h2"));
            h2 = known;
        }
        return known;
    }

    private static boolean isBlank(@Nullable String value) {
        return value == null || value.isBlank();
    }

    private static List<EventLog> copy(List<?> rows) {
        var out = new ArrayList<EventLog>(rows.size());
        for (var row : rows) {
            out.add((EventLog) row);
        }
        return out;
    }
}
