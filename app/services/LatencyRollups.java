package services;

import com.google.gson.JsonObject;
import models.LatencyMetric;
import models.LatencyRollup;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import utils.AppClock;
import utils.LatencyStats;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * The Chat Performance dashboard's latency window (JF-1520). Over the 30-day default its read scanned every sample: on a
 * live install 205,000 rows and 110-270 MB for a 45 KB answer (JF-1512). It now reads an hourly rollup, one row per
 * ended hour, agent, channel and segment, and samples only for the window's partial first hour and the hours not yet
 * rolled up; {@link LatencyStats.Segments} makes the answer the one the samples alone would give.
 *
 * <p>A sample's {@code createdAt} is set as it is saved, so an ended hour takes no more samples, and its rollup, written
 * once by {@link #rollUpEndedHours}, stays equal to them until retention deletes both. Hours are rolled up in order, so
 * every hour before the latest one in the rollup is in it. A sample saved into an hour already rolled up all the same,
 * by a clock set back or a {@code createdAt} given by hand, is added to that hour at the next run: each run takes the
 * samples up to the newest id it read, {@link #SEEN_KEY}, and the next one adds those after it that fall before the
 * rollup's end.
 */
public final class LatencyRollups {

    /** How long an ended hour waits for its rollup, for a flush that saved samples into it to commit. */
    static final Duration SETTLE = Duration.ofMinutes(5);

    /** The newest sample id the last run read; internal state, no setting. */
    public static final String SEEN_KEY = "latency.metrics.rollupSeenId";

    private LatencyRollups() {}

    /** A window's answer: every channel its samples name, whatever the channel filter, and its segments' histograms. */
    public record Window(SortedSet<String> channels, JsonObject segments) {}

    /**
     * The window from {@code since}, of one agent when given; a sample counts in the segments when {@code counted} takes
     * its channel.
     */
    public static Window read(Instant since, @Nullable String agentId, Predicate<@Nullable String> counted) {
        var into = new Into(new TreeSet<>(), new LatencyStats.Segments(), counted);
        var wholeHours = ceilHour(since);
        var rolledUpTo = rolledUpTo();
        if (rolledUpTo == null || !rolledUpTo.isAfter(wholeHours)) {
            samples(since, null, agentId, into);
        } else {
            samples(since, wholeHours, agentId, into);
            rollups(wholeHours, rolledUpTo, agentId, into);
            samples(rolledUpTo, null, agentId, into);
        }
        return new Window(into.channels(), into.segments().toJson());
    }

    /**
     * Adds the samples saved since the last run into hours already rolled up, then rolls up every ended hour after the
     * latest one, a day of samples to a transaction, and returns the hours written or added to. Run with no
     * transaction open, so each day commits as it is written.
     */
    public static synchronized int rollUpEndedHours() {
        var end = AppClock.now().minus(SETTLE).truncatedTo(ChronoUnit.HOURS);
        var newest = Tx.inOwnTransaction(() -> JPA.em().createQuery("SELECT MAX(m.id) FROM LatencyMetric m", Long.class)
                .getSingleResult());
        if (newest == null) return 0;
        var seen = seenId();
        var rolledUpTo = Tx.inOwnTransaction(LatencyRollups::rolledUpTo);
        int hours = 0;
        if (seen != null && rolledUpTo != null) {
            hours += Tx.inOwnTransaction(() -> addLate(seen, newest, rolledUpTo));
        }
        var from = Tx.inOwnTransaction(() -> firstSampleHour(rolledUpTo));
        while (from != null && from.isBefore(end)) {
            var dayFrom = from;
            var to = earlier(from.plus(1, ChronoUnit.DAYS), end);
            hours += Tx.inOwnTransaction(() -> rollUp(dayFrom, to, newest));
            from = Tx.inOwnTransaction(() -> firstSampleHour(to));
        }
        ConfigService.set(SEEN_KEY, Long.toString(newest));
        return hours;
    }

    /** Retention: deletes the samples and the rollup before {@code hour}, an hour's start, so both keep the same hours. */
    public static synchronized int deleteBefore(Instant hour) {
        return Tx.inOwnTransaction(() -> {
            LatencyRollup.delete("hourStart < ?1", hour);
            return LatencyMetric.delete("createdAt < ?1", hour);
        });
    }

    /** Deletes every sample and the whole rollup: the operator's reset. */
    public static synchronized void clear() {
        Tx.inOwnTransaction(() -> {
            LatencyMetric.deleteAll();
            LatencyRollup.deleteAll();
        });
    }

    private record Into(SortedSet<String> channels, LatencyStats.Segments segments, Predicate<@Nullable String> counted) {

        /** Whether a row of {@code channel} counts in the segments; every channel is listed either way. */
        boolean takes(@Nullable String channel) {
            if (channel != null) channels.add(channel);
            return counted.test(channel);
        }
    }

    private record Group(Instant hour, @Nullable String agentId, @Nullable String channel, String segment,
                         List<Long> values) {}

    private static void samples(Instant from, @Nullable Instant to, @Nullable String agentId, Into into) {
        var jpql = new StringBuilder("SELECT m.channel, m.segment, m.latencyMs FROM LatencyMetric m"
                + " WHERE m.createdAt >= :from");
        if (to != null) jpql.append(" AND m.createdAt < :to");
        if (agentId != null) jpql.append(" AND m.agentId = :agent");
        var query = JPA.em().createQuery(jpql.toString(), Object[].class).setParameter("from", from);
        if (to != null) query.setParameter("to", to);
        if (agentId != null) query.setParameter("agent", agentId);
        for (var r : query.getResultList()) {
            if (into.takes((String) r[0])) into.segments().sample((String) r[1], (Long) r[2]);
        }
    }

    private static void rollups(Instant from, Instant to, @Nullable String agentId, Into into) {
        var jpql = new StringBuilder("SELECT r.channel, r.segment, r.sumMs, r.buckets FROM LatencyRollup r"
                + " WHERE r.hourStart >= :from AND r.hourStart < :to");
        if (agentId != null) jpql.append(" AND r.agentId = :agent");
        var query = JPA.em().createQuery(jpql.toString(), Object[].class).setParameter("from", from).setParameter("to", to);
        if (agentId != null) query.setParameter("agent", agentId);
        for (var r : query.getResultList()) {
            if (into.takes((String) r[0])) into.segments().rollup((String) r[1], (Long) r[2], (String) r[3]);
        }
    }

    /** The newest sample id the last run read; with none, or one that is not a number, this run adds no late sample. */
    private static @Nullable Long seenId() {
        var stored = ConfigService.get(SEEN_KEY);
        if (stored == null || !stored.matches("\\d{1,18}")) return null;
        return Long.parseLong(stored);
    }

    /** The end of the latest hour rolled up, or null with none. */
    private static @Nullable Instant rolledUpTo() {
        var latest = JPA.em().createQuery("SELECT MAX(r.hourStart) FROM LatencyRollup r", Instant.class).getSingleResult();
        return latest == null ? null : latest.plus(1, ChronoUnit.HOURS);
    }

    /** The hour of the first sample at or after {@code after}, or of the first of all; ordered, so it reads one row. */
    private static @Nullable Instant firstSampleHour(@Nullable Instant after) {
        var query = JPA.em().createQuery("SELECT m.createdAt FROM LatencyMetric m"
                + (after == null ? "" : " WHERE m.createdAt >= :after") + " ORDER BY m.createdAt", Instant.class);
        if (after != null) query.setParameter("after", after);
        var first = query.setMaxResults(1).getResultList();
        return first.isEmpty() ? null : first.getFirst().truncatedTo(ChronoUnit.HOURS);
    }

    /** Rolls up the hours from {@code from} to {@code to}, of the samples up to id {@code newest}: the next run adds the rest. */
    private static int rollUp(Instant from, Instant to, long newest) {
        return write(groups(JPA.em().createQuery("SELECT m.agentId, m.channel, m.segment, m.latencyMs, m.createdAt"
                        + " FROM LatencyMetric m WHERE m.createdAt >= :from AND m.createdAt < :to AND m.id <= :newest",
                        Object[].class)
                .setParameter("from", from).setParameter("to", to).setParameter("newest", newest).getResultList()));
    }

    /** Adds to their hours the samples after id {@code seen}, up to {@code newest}, saved into hours already rolled up. */
    private static int addLate(long seen, long newest, Instant rolledUpTo) {
        return write(groups(JPA.em().createQuery("SELECT m.agentId, m.channel, m.segment, m.latencyMs, m.createdAt"
                        + " FROM LatencyMetric m WHERE m.id > :seen AND m.id <= :newest AND m.createdAt < :rolledUpTo",
                        Object[].class)
                .setParameter("seen", seen).setParameter("newest", newest).setParameter("rolledUpTo", rolledUpTo)
                .getResultList()));
    }

    private static Map<String, Group> groups(List<Object[]> samples) {
        var groups = new HashMap<String, Group>();
        for (var r : samples) {
            var hour = ((Instant) r[4]).truncatedTo(ChronoUnit.HOURS);
            var agentId = (String) r[0];
            var channel = (String) r[1];
            var segment = (String) r[2];
            groups.computeIfAbsent(LatencyRollup.keyOf(hour, agentId, channel, segment),
                    _ -> new Group(hour, agentId, channel, segment, new ArrayList<>())).values().add((Long) r[3]);
        }
        return groups;
    }

    /** Writes each group into its hour's row, adding to a row already there; returns the hours written to. */
    private static int write(Map<String, Group> groups) {
        var hours = new HashSet<Instant>();
        groups.forEach((key, group) -> {
            var sum = group.values().stream().mapToLong(Long::longValue).sum();
            var row = JPA.em().find(LatencyRollup.class, key);
            if (row == null) {
                row = new LatencyRollup();
                row.rollupKey = key;
                row.hourStart = group.hour();
                row.agentId = group.agentId();
                row.channel = group.channel();
                row.segment = group.segment();
                row.sumMs = sum;
                row.buckets = LatencyStats.buckets(group.values());
            } else {
                row.sumMs += sum;
                row.buckets = LatencyStats.buckets(row.buckets, group.values());
            }
            row.save();
            hours.add(group.hour());
        });
        return hours.size();
    }

    private static Instant ceilHour(Instant at) {
        var hour = at.truncatedTo(ChronoUnit.HOURS);
        return hour.equals(at) ? hour : hour.plus(1, ChronoUnit.HOURS);
    }

    private static Instant earlier(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }
}
