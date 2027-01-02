package services.scrape;

import jakarta.persistence.LockModeType;
import models.ScrapeJob;
import models.ScrapeJobPage;
import models.ScrapeJobVersion;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.EventLogger;
import services.Tx;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * The versions of a scrape (JF-1829): one for each ended run that read a page, in an order the operator can change. The
 * one at the top is the latest, which the scrape's page, its download and its agent get.
 *
 * <p>{@link #latest} alone says which that is, and {@link #latestChanged} is called whenever it changes, by an upgrade
 * and the deletion of a scrape too. Only deleting an agent goes past it: the database takes that agent's scrapes. Every
 * change first locks the scrape's row and then reads the versions, so two at once follow each other.
 */
public final class ScrapeVersions {

    private static final int TOP = 0;

    private ScrapeVersions() {}

    /** Null on a scrape no run of which has left a version yet. */
    public static @Nullable ScrapeJobVersion latest(Long jobId) {
        return latestOf(List.of(jobId)).get(jobId);
    }

    /** {@link #latest} of several scrapes in one query, by scrape id; one with no version is left out. */
    public static Map<Long, ScrapeJobVersion> latestOf(Collection<Long> jobIds) {
        if (jobIds.isEmpty()) return Map.of();
        return JPA.em().createQuery("SELECT v FROM ScrapeJobVersion v WHERE v.job.id IN :jobs AND v.place = :top",
                        ScrapeJobVersion.class)
                .setParameter("jobs", jobIds).setParameter("top", TOP)
                .getResultStream().collect(Collectors.toUnmodifiableMap(version -> version.job.id, Function.identity()));
    }

    /** How many versions each scrape has, by scrape id; one with none is left out. */
    public static Map<Long, Long> countsOf(Collection<Long> jobIds) {
        if (jobIds.isEmpty()) return Map.of();
        return JPA.em().createQuery("SELECT v.job.id, COUNT(v) FROM ScrapeJobVersion v WHERE v.job.id IN :jobs "
                        + "GROUP BY v.job.id", Object[].class)
                .setParameter("jobs", jobIds)
                .getResultStream().collect(Collectors.toUnmodifiableMap(row -> (Long) row[0], row -> (Long) row[1]));
    }

    /** A scrape's versions as the operator ordered them, the latest first. */
    public static List<ScrapeJobVersion> inOrder(Long jobId) {
        List<ScrapeJobVersion> versions = ScrapeJobVersion.find("job.id = ?1 ORDER BY place, id", jobId).fetch();
        return new ArrayList<>(versions);
    }

    public static @Nullable ScrapeJobVersion numbered(Long jobId, int number) {
        return ScrapeJobVersion.find("job.id = ?1 AND number = ?2", jobId, number).first();
    }

    /** The scrape an upgrade made {@code formerJobId} a version of, or null when it made none. */
    public static @Nullable ScrapeJob holding(Long formerJobId) {
        ScrapeJobVersion version = ScrapeJobVersion.find("formerJobId = ?1", formerJobId).first();
        return version == null ? null : version.job;
    }

    /**
     * Keeps what the ended run of {@code job}, whose row the caller has locked, read. A run that finished becomes the
     * latest version; one that failed or was stopped goes just below it, and one that read no page leaves none.
     */
    static void keep(ScrapeJob job) {
        if (!leavesOne(job)) return;
        var version = ScrapeJobVersion.ofLastRun(job);
        reorder(job, inOrder(job.id), order -> insert(order, List.of(version)));
    }

    static boolean leavesOne(ScrapeJob job) {
        return job.state.terminal() && job.pagesFetched > 0;
    }

    /**
     * Whether the last run of {@code job}, in no version, can still be opened by its number: it has not ended, it read
     * nothing, or an upgrade could not give it its version. One whose version was deleted cannot, and leaves another.
     */
    public static boolean opensWithoutOne(ScrapeJob job) {
        return !leavesOne(job) || latest(job.id) == null;
    }

    /** Puts {@code newer}, in their own order, on top when the first of them finished, else just below the top. */
    static void insert(List<ScrapeJobVersion> order, List<ScrapeJobVersion> newer) {
        if (newer.isEmpty()) return;
        boolean onTop = order.isEmpty() || newer.getFirst().state == ScrapeJob.State.SUCCEEDED;
        order.addAll(onTop ? TOP : TOP + 1, newer);
    }

    public enum MoveResult { MOVED, GONE, ORDER_CHANGED }

    /**
     * Moves one version to place {@code to}. Refused unless {@code seen}, the version numbers in the order the caller
     * read them, is their order now, so a move made against a list that changed since moves nothing.
     *
     * @param to 0-based; 0 makes it the latest
     * @throws IllegalArgumentException when {@code to} is outside the order {@code seen} names
     */
    public static MoveResult move(Long jobId, int number, int to, List<Long> seen) {
        var job = locked(jobId);
        if (job == null) return MoveResult.GONE;
        var order = inOrder(jobId);
        var moved = withNumber(order, number);
        if (moved == null) return MoveResult.GONE;
        if (!order.stream().map(version -> (long) version.number).toList().equals(seen)) return MoveResult.ORDER_CHANGED;
        if (to < 0 || to >= order.size()) {
            throw new IllegalArgumentException("to must be from 0 to " + (order.size() - 1));
        }
        reorder(job, order, versions -> {
            versions.remove(moved);
            versions.add(to, moved);
        });
        return MoveResult.MOVED;
    }

    public enum DeleteResult { DELETED, ONLY_ONE, GONE }

    /** Deletes one version with its pages and its files. The only one a scrape has goes with the scrape. */
    public static DeleteResult delete(Long jobId, int number) {
        var job = locked(jobId);
        if (job == null) return DeleteResult.GONE;
        var order = inOrder(jobId);
        var deleted = withNumber(order, number);
        if (deleted == null) return DeleteResult.GONE;
        if (order.size() == 1) return DeleteResult.ONLY_ONE;
        reorder(job, order, versions -> versions.remove(deleted));
        ScrapeJobPage.delete("job = ?1 AND runNumber = ?2", job, number);
        deleted.delete();
        var agentName = job.agent.name;
        var folder = deleted.folder;
        Tx.afterCommit(() -> ScrapeJobFiles.deleteRun(agentName, folder));
        EventLogger.info(ScrapeJobService.EVENT_CATEGORY, agentName, null,
                "Scrape job %d: version %d was deleted".formatted(jobId, number));
        return DeleteResult.DELETED;
    }

    /** Deletes the versions of a scrape that is being deleted, with their pages. Their files are left to the caller. */
    static void deleteAll(ScrapeJob job) {
        boolean hadOne = latest(job.id) != null;
        ScrapeJobPage.delete("job = ?1", job);
        ScrapeJobVersion.delete("job = ?1", job);
        if (hadOne) latestChanged(job, null);
    }

    private static @Nullable ScrapeJobVersion withNumber(List<ScrapeJobVersion> order, int number) {
        return order.stream().filter(version -> version.number == number).findFirst().orElse(null);
    }

    /**
     * The scrape's row as it is now, locked until the transaction ends; null when there is none. The id alone is locked,
     * then the row read, as {@code TaskService.findLocked} does and for its reasons.
     */
    static @Nullable ScrapeJob locked(Long jobId) {
        var row = JPA.em().createQuery("SELECT j.id FROM ScrapeJob j WHERE j.id = :id", Long.class)
                .setParameter("id", jobId).setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
        if (row.isEmpty()) return null;
        ScrapeJob job = ScrapeJob.findById(jobId);
        if (job != null) JPA.em().refresh(job);
        return job;
    }

    private static void reorder(ScrapeJob job, List<ScrapeJobVersion> order, Consumer<List<ScrapeJobVersion>> change) {
        var before = order.isEmpty() ? null : order.getFirst();
        change.accept(order);
        place(order);
        if (!order.getFirst().equals(before)) latestChanged(job, order.getFirst());
    }

    static void place(List<ScrapeJobVersion> order) {
        IntStream.range(TOP, order.size()).forEach(place -> {
            var version = order.get(place);
            version.place = place;
            version.save();
        });
    }

    /**
     * Called for every change of a scrape's latest version, in the transaction that makes it.
     *
     * @param latest null when {@code job} has none any more: it is being deleted, or an upgrade put it into another
     */
    static void latestChanged(ScrapeJob job, @Nullable ScrapeJobVersion latest) {
        var now = latest == null ? "it has no version any more" : "version %d is the latest".formatted(latest.number);
        EventLogger.info(ScrapeJobService.EVENT_CATEGORY, job.agent.name, null, "Scrape job %d: %s".formatted(job.id, now));
        ScrapeIndex.latestChanged(job, latest);
    }
}
