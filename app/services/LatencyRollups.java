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
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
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
 * by a clock set back or a {@code createdAt} given by hand, is found by its id at the next run, which rebuilds that
 * hour from its samples. A rebuild gives the same rows however often it runs, so the runs look back past the newest id
 * the last one read, to the one before it ({@link #SEEN_KEY}): a save still open while a run read the ids is caught by
 * the next, and a run cut short counts nothing twice.
 */
public final class LatencyRollups {

    /** How long an ended hour waits for its rollup, for a flush that saved samples into it to commit. */
    static final Duration SETTLE = Duration.ofMinutes(5);

    /**
     * How far below the newest id the first run read the second one looks: a flush saves 100 samples at most, so the saves
     * still open while the first run read stay well within it, and the second run rebuilds an hour or two, not all.
     */
    private static final long FIRST_LOOK_BACK = 1_000;

    /** The newest sample ids the last two runs read, older first: internal state, no setting. */
    public static final String SEEN_KEY = "latency.metrics.rollupSeenIds";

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
        var rolled = rolledUpTo();
        // Never the hour under way, which a clock set forward and back again could have rolled up early.
        var rolledUpTo = rolled == null ? null : earlier(rolled, AppClock.now().truncatedTo(ChronoUnit.HOURS));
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
     * Rebuilds the hours already rolled up that a sample saved since the run before last fell into, then rolls up every
     * ended hour after the latest one, a day of samples to a transaction, and returns the hours written. Run with no
     * transaction open, so each day commits as it is written.
     */
    public static synchronized int rollUpEndedHours() {
        var end = AppClock.now().minus(SETTLE).truncatedTo(ChronoUnit.HOURS);
        var newest = Tx.inOwnTransaction(() -> JPA.em().createQuery("SELECT MAX(m.id) FROM LatencyMetric m", Long.class)
                .getSingleResult());
        if (newest == null) return 0;
        var seen = seenIds();
        var rolledUpTo = Tx.inOwnTransaction(() -> unrollUnended(end));
        int hours = 0;
        if (seen != null && rolledUpTo != null) {
            hours += rebuildLate(seen[0], newest, earlier(rolledUpTo, end));
        }
        var from = Tx.inOwnTransaction(() -> firstSampleHour(rolledUpTo));
        while (from != null && from.isBefore(end)) {
            var dayFrom = from;
            var to = earlier(from.plus(1, ChronoUnit.DAYS), end);
            hours += Tx.inOwnTransaction(() -> rollUp(dayFrom, to, newest));
            from = Tx.inOwnTransaction(() -> firstSampleHour(to));
        }
        ConfigService.set(SEEN_KEY, (seen == null ? Math.max(0, newest - FIRST_LOOK_BACK) : seen[1]) + "," + newest);
        return hours;
    }

    /**
     * Deletes the rows of hours from {@code end} on, which only a clock set forward could have rolled up before they
     * ended, so they are rolled up whole once they end; returns the end of the latest hour rolled up after that.
     */
    private static @Nullable Instant unrollUnended(Instant end) {
        var rolledUpTo = rolledUpTo();
        if (rolledUpTo == null || !rolledUpTo.isAfter(end)) return rolledUpTo;
        JPA.em().createQuery("DELETE FROM LatencyRollup r WHERE r.hourStart >= :end").setParameter("end", end).executeUpdate();
        return rolledUpTo();
    }

    /**
     * Deletes one agent's samples and their rollup rows in the caller's transaction, a load test's teardown, and its rollup
     * rows again once that commits, after any run still writing rows it read before the delete.
     */
    public static void deleteAgent(String agentId) {
        JPA.em().createQuery("DELETE FROM LatencyMetric m WHERE m.agentId = :agentId").setParameter("agentId", agentId)
                .executeUpdate();
        deleteAgentRows(agentId);
        Tx.afterCommit(() -> purgeAgent(agentId));
    }

    private static synchronized void purgeAgent(String agentId) {
        Tx.inOwnTransaction(() -> deleteAgentRows(agentId));
    }

    private static void deleteAgentRows(String agentId) {
        JPA.em().createQuery("DELETE FROM LatencyRollup r WHERE r.agentId = :agentId").setParameter("agentId", agentId)
                .executeUpdate();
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

    /** The newest sample ids the last two runs read, older first; with none, or not two numbers, no hour is rebuilt. */
    private static long @Nullable [] seenIds() {
        var stored = ConfigService.get(SEEN_KEY);
        if (stored == null || !stored.matches("\\d{1,18},\\d{1,18}")) return null;
        var comma = stored.indexOf(',');
        return new long[]{Long.parseLong(stored.substring(0, comma)), Long.parseLong(stored.substring(comma + 1))};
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

    /** Rolls up the hours from {@code from} to {@code to}, of the samples up to id {@code newest}: the next run rebuilds for the rest. */
    private static int rollUp(Instant from, Instant to, long newest) {
        return write(groups(JPA.em().createQuery("SELECT m.agentId, m.channel, m.segment, m.latencyMs, m.createdAt"
                        + " FROM LatencyMetric m WHERE m.createdAt >= :from AND m.createdAt < :to AND m.id <= :newest",
                        Object[].class)
                .setParameter("from", from).setParameter("to", to).setParameter("newest", newest).getResultList()));
    }

    /**
     * Rebuilds from their samples, up to id {@code newest}, the hours before {@code rolledUpTo} that a sample after id
     * {@code after} fell into, and returns how many.
     */
    private static int rebuildLate(long after, long newest, Instant rolledUpTo) {
        var days = new TreeMap<Instant, List<Instant>>();
        for (var hour : Tx.inOwnTransaction(() -> lateHours(after, newest, rolledUpTo))) {
            days.computeIfAbsent(hour.truncatedTo(ChronoUnit.DAYS), _ -> new ArrayList<>()).add(hour);
        }
        // A day to a transaction, as a first run's rollup goes.
        for (var hours : days.values()) {
            Tx.inOwnTransaction(() -> {
                for (var hour : hours) {
                    JPA.em().createQuery("DELETE FROM LatencyRollup r WHERE r.hourStart = :hour").setParameter("hour", hour)
                            .executeUpdate();
                    rollUp(hour, hour.plus(1, ChronoUnit.HOURS), newest);
                }
            });
        }
        return days.values().stream().mapToInt(List::size).sum();
    }

    private static Set<Instant> lateHours(long after, long newest, Instant rolledUpTo) {
        var hours = new HashSet<Instant>();
        for (var at : JPA.em().createQuery("SELECT m.createdAt FROM LatencyMetric m"
                        + " WHERE m.id > :after AND m.id <= :newest AND m.createdAt < :rolledUpTo", Instant.class)
                .setParameter("after", after).setParameter("newest", newest).setParameter("rolledUpTo", rolledUpTo)
                .getResultList()) {
            hours.add(at.truncatedTo(ChronoUnit.HOURS));
        }
        return hours;
    }

    private static Map<String, Group> groups(List<Object[]> samples) {
        var groups = new HashMap<String, Group>();
        for (var r : samples) {
            var agentId = (String) r[0];
            var hour = ((Instant) r[4]).truncatedTo(ChronoUnit.HOURS);
            var channel = (String) r[1];
            var segment = (String) r[2];
            groups.computeIfAbsent(LatencyRollup.keyOf(hour, agentId, channel, segment),
                    _ -> new Group(hour, agentId, channel, segment, new ArrayList<>())).values().add((Long) r[3]);
        }
        return groups;
    }

    /** Writes each group's row; returns the hours written to. */
    private static int write(Map<String, Group> groups) {
        var hours = new HashSet<Instant>();
        groups.forEach((key, group) -> {
            var row = new LatencyRollup();
            row.rollupKey = key;
            row.hourStart = group.hour();
            row.agentId = group.agentId();
            row.channel = group.channel();
            row.segment = group.segment();
            row.sumMs = group.values().stream().mapToLong(Long::longValue).sum();
            row.buckets = LatencyStats.buckets(group.values());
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
