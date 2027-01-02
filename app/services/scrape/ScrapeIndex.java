package services.scrape;

import agents.ToolRegistry;
import models.ScrapeJob;
import models.ScrapeJobIndex;
import models.ScrapeJobPage;
import models.ScrapeJobVersion;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.EventLogger;
import services.Tx;
import services.search.LuceneIndexer;
import services.search.LuceneIndexer.Scope;
import services.search.MessageSearch;
import services.search.SearchIndexRebuild;
import services.search.SearchIndexState;
import services.search.SearchSnippet;
import utils.AppClock;
import utils.JvmShutdown;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The search over the pages of a scrape's latest version (JF-1830), which the operator switches on for one scrape at a
 * time. A scrape searched through here is searched by the operator on its page and by the agent that owns it, and by no
 * other agent: each caller names the scrapes it may search.
 *
 * <p>The {@link ScrapeJobIndex} row says what is wanted and the index follows it. A change writes the row in its own
 * transaction, under the scrape's lock, and {@link #follow} then makes the index match what was committed, on a thread of
 * its own and one scrape at a time. So it sees a change that comes while it works, and {@link #resume} takes up at the next
 * start what a stop cut short. No search trusts the index alone: a page it names counts only while the row says so.
 */
public final class ScrapeIndex {

    private static final ReentrantLock ONE_AT_A_TIME = new ReentrantLock(true);

    private ScrapeIndex() {}

    // ─── The operator's switch ───

    public enum OnResult { ON, NO_VERSION, NOT_FOUND }

    /** Makes a scrape searchable once its latest version is indexed; on one whose indexing failed, tries again. */
    public static OnResult turnOn(Long jobId) {
        return Tx.run(() -> {
            var job = ScrapeVersions.locked(jobId);
            if (job == null) return OnResult.NOT_FOUND;
            if (ScrapeVersions.latest(jobId) == null) return OnResult.NO_VERSION;
            var row = of(jobId);
            if (row == null) {
                row = new ScrapeJobIndex();
                row.job = job;
            }
            if (row.version == null) indexLatest(row);
            return OnResult.ON;
        });
    }

    /** Takes a scrape's pages out of the index, and the tool from its agent when it was the last one. False when it is gone. */
    public static boolean turnOff(Long jobId) {
        return Tx.run(() -> {
            var job = ScrapeVersions.locked(jobId);
            if (job == null) return false;
            var row = of(jobId);
            if (row != null) remove(job, row);
            return true;
        });
    }

    /** For {@link ScrapeVersions#latestChanged}, in the transaction that makes the change. */
    static void latestChanged(ScrapeJob job, @Nullable ScrapeJobVersion latest) {
        var row = of(job.id);
        if (row == null) return;
        if (latest == null) remove(job, row);
        else indexLatest(row);
    }

    /**
     * For an upgrade that puts {@code others} into {@code kept}, before it does: one of them being searchable makes the
     * scrape they become searchable.
     */
    static void merging(Collection<ScrapeJob> others, ScrapeJob kept) {
        var merged = others.stream().map(other -> of(other.id)).filter(Objects::nonNull).toList();
        if (merged.isEmpty()) return;
        merged.forEach(row -> remove(row.job, row));
        if (of(kept.id) != null) return;
        var row = new ScrapeJobIndex();
        row.job = kept;
        row.save();
    }

    /** In the transaction that deletes {@code agentIds}, while their scrapes are still there. */
    public static void agentsDeleted(Collection<Long> agentIds) {
        followAfterCommit(JPA.em().createQuery("SELECT i.job.id FROM ScrapeJobIndex i WHERE i.job.agent.id IN :agents", Long.class)
                .setParameter("agents", agentIds).getResultList());
    }

    private static void indexLatest(ScrapeJobIndex row) {
        row.version = null;
        row.error = null;
        row.save();
        followAfterCommit(List.of(row.job.id));
    }

    private static void remove(ScrapeJob job, ScrapeJobIndex row) {
        row.delete();
        var agent = job.agent;
        Tx.afterCommit(() -> ToolRegistry.invalidateDisabledToolsCache(agent));
        followAfterCommit(List.of(job.id));
    }

    // ─── The index follows ───

    /** Indexes what a stop, or a failure before it, left to do. One short query when that is nothing. */
    public static void resume() {
        followAfterCommit(Tx.run(() -> {
            var left = JPA.em().createQuery("SELECT i.job.id FROM ScrapeJobIndex i WHERE i.version IS NULL ORDER BY i.id",
                    Long.class).getResultList();
            if (!left.isEmpty()) forgetFailures();
            return left;
        }));
    }

    /** So that the page says the scrapes are being indexed, and goes on asking until they are. */
    private static void forgetFailures() {
        JPA.em().createQuery("UPDATE ScrapeJobIndex i SET i.error = NULL WHERE i.version IS NULL AND i.error IS NOT NULL")
                .executeUpdate();
    }

    private static void followAfterCommit(List<Long> jobIds) {
        if (jobIds.isEmpty()) return;
        // The thread takes none of the caller's bindings with it, and is never interrupted: it reads the database.
        Tx.afterCommit(() -> Thread.ofVirtual().name("scrape-index").inheritInheritableThreadLocals(false)
                .start(() -> jobIds.forEach(ScrapeIndex::follow)));
    }

    /** @return false, with {@code work} not run, while a scrape is being indexed */
    public static boolean runWhileIdle(Runnable work) {
        if (!ONE_AT_A_TIME.tryLock()) return false;
        try {
            work.run();
            return true;
        } finally {
            ONE_AT_A_TIME.unlock();
        }
    }

    /** Makes the index hold what the scrape's row asks for, whatever it held before. */
    private static void follow(Long jobId) {
        ONE_AT_A_TIME.lock();
        try {
            boolean matches;
            do {
                var due = Tx.run(() -> dueFor(jobId));
                matches = due == null || carryOut(jobId, due);
            } while (!matches);
        } catch (IOException | RuntimeException e) {
            couldNotFollow(jobId, e);
        } finally {
            ONE_AT_A_TIME.unlock();
        }
    }

    private record Page(Long id, String file) {}

    /** @param version the version to index, or null when the scrape is no longer searched and only its documents go */
    private record Due(@Nullable Integer version, String agentName, List<Page> pages) {}

    private static final Due NOT_SEARCHED = new Due(null, "", List.of());

    /** Null when the index holds what it should. */
    private static @Nullable Due dueFor(Long jobId) {
        var row = of(jobId);
        if (row == null) return NOT_SEARCHED;
        if (row.version != null) return null;
        var latest = ScrapeVersions.latest(jobId);
        if (latest == null) return NOT_SEARCHED;
        var pages = JPA.em().createQuery("SELECT p.id, p.file FROM ScrapeJobPage p WHERE p.job.id = :job "
                        + "AND p.runNumber = :version AND p.file IS NOT NULL ORDER BY p.pageIndex", Object[].class)
                .setParameter("job", jobId).setParameter("version", latest.number)
                .getResultStream().map(page -> new Page((Long) page[0], (String) page[1])).toList();
        return new Due(latest.number, row.job.agent.name, pages);
    }

    /** @return false when the scrape's row asks for something else by now */
    private static boolean carryOut(Long jobId, Due due) throws IOException {
        if (!LuceneIndexer.isOpen()) return leftToTheNextStart(due);
        boolean reopened = LuceneIndexer.reopenIfFailed(Scope.SCRAPE_PAGE);
        boolean matches = write(jobId, due);
        // The commit timer finds the index open, so what could not be indexed while it was closed is taken up here.
        if (reopened) resume();
        return matches;
    }

    private static boolean write(Long jobId, Due due) throws IOException {
        var owner = String.valueOf(jobId);
        LuceneIndexer.removeByOwnerOrThrow(Scope.SCRAPE_PAGE, owner);
        var version = due.version();
        if (version == null) return true;
        int leftOut = 0;
        for (var page : due.pages()) {
            var text = ScrapePageText.of(due.agentName(), page.file());
            if (text == null) leftOut++;
            // A document for a page whose file is gone too, which no search finds: a start compares documents with pages.
            LuceneIndexer.upsertOrThrow(Scope.SCRAPE_PAGE, page.id(), text, owner);
        }
        LuceneIndexer.commitOrThrow(Scope.SCRAPE_PAGE);
        int latest = version;
        int gone = leftOut;
        return Tx.run(() -> indexed(jobId, due, latest, gone));
    }

    /** A start that has not opened the index yet, and a stop that has closed it, leave the rest to {@link #resume}. */
    private static boolean leftToTheNextStart(Due due) throws IOException {
        if (due.version() != null && SearchIndexRebuild.state().phase() == SearchIndexState.Phase.NOT_OPENED) {
            throw new IOException("the search index could not be opened when JClaw started, so JClaw must be restarted");
        }
        return true;
    }

    private static boolean indexed(Long jobId, Due due, int version, int leftOut) {
        var job = ScrapeVersions.locked(jobId);
        var row = of(jobId);
        var latest = ScrapeVersions.latest(jobId);
        if (job == null || row == null || latest == null || latest.number != version) return false;
        row.version = version;
        // An attempt that failed after the operator asked for this one has left its reason here.
        row.error = null;
        row.indexedAt = AppClock.now();
        row.pages = due.pages().size() - leftOut;
        row.leftOut = leftOut;
        row.save();
        var agent = job.agent;
        Tx.afterCommit(() -> ToolRegistry.invalidateDisabledToolsCache(agent));
        EventLogger.info(ScrapeJobService.EVENT_CATEGORY, due.agentName(), null,
                "Scrape job %d: version %d can be searched, %d page(s) of it".formatted(jobId, version, row.pages));
        return true;
    }

    private static void couldNotFollow(Long jobId, Exception e) {
        // The next start takes it up.
        if (JvmShutdown.inProgress()) return;
        var reason = reason(EventLogger.rootCause(e));
        EventLogger.warn(ScrapeJobService.EVENT_CATEGORY,
                "The search index could not follow scrape job %d: %s".formatted(jobId, reason));
        try {
            Tx.run(() -> {
                var job = ScrapeVersions.locked(jobId);
                var row = job == null ? null : of(jobId);
                if (row == null || row.version != null) return;
                row.error = reason;
                row.save();
            });
        } catch (RuntimeException unsaved) {
            EventLogger.warn(ScrapeJobService.EVENT_CATEGORY, "Why scrape job %d could not be indexed was not kept: %s"
                    .formatted(jobId, unsaved.getMessage()));
        }
    }

    /** A file's failure often says its path alone, so its kind goes before it. */
    private static String reason(Throwable cause) {
        var kind = cause.getClass().getSimpleName();
        if (cause instanceof FileSystemException) return "%s: %s".formatted(kind, cause.getMessage());
        return Objects.requireNonNullElse(cause.getMessage(), kind);
    }

    // ─── What can be searched ───

    /** Null on a scrape the operator did not make searchable. */
    public static @Nullable ScrapeJobIndex of(Long jobId) {
        return ofScrapes(List.of(jobId)).get(jobId);
    }

    /** {@link #of} of several scrapes in one query, by scrape id. */
    public static Map<Long, ScrapeJobIndex> ofScrapes(Collection<Long> jobIds) {
        if (jobIds.isEmpty()) return Map.of();
        return JPA.em().createQuery("SELECT i FROM ScrapeJobIndex i WHERE i.job.id IN :jobs", ScrapeJobIndex.class)
                .setParameter("jobs", jobIds)
                .getResultStream().collect(Collectors.toUnmodifiableMap(row -> row.job.id, Function.identity()));
    }

    /** The scrapes of one agent that are searchable, or will be once they are indexed. */
    public static List<ScrapeJobIndex> ofAgent(Long agentId) {
        return JPA.em().createQuery("SELECT i FROM ScrapeJobIndex i JOIN FETCH i.job j WHERE j.agent.id = :agent ORDER BY j.id",
                ScrapeJobIndex.class).setParameter("agent", agentId).getResultList();
    }

    /** Whether the agent has a scrape that was indexed: true too while a newer version of it is being indexed. */
    public static boolean searchableBy(Long agentId) {
        return ScrapeJobIndex.count("job.agent.id = ?1 AND indexedAt IS NOT NULL", agentId) > 0;
    }

    // ─── Searching ───

    /**
     * @param version the version of the scrape the page belongs to, its latest
     * @param file    the workspace path of the page
     * @param snippet the page's text around the first word that matches
     */
    public record Hit(Long scrapeId, String scrapeUrl, int version, Long pageId, int pageIndex, String url, String file,
                      String snippet) {}

    /**
     * @param hits      the best match first
     * @param filesGone pages that matched and whose file was deleted since they were indexed, left out of {@code hits}
     * @param more      whether pages below {@code hits} match too
     */
    public record Found(List<Hit> hits, int filesGone, boolean more) {
        static final Found NOTHING = new Found(List.of(), 0, false);
    }

    /**
     * The pages of {@code jobIds} that hold every word of {@code query}, as Chat's search matches words. Whoever asks
     * may read these scrapes: this does not ask whose they are.
     */
    public static Found search(Collection<Long> jobIds, String query, int limit) throws IOException {
        var ids = MessageSearch.searchScrapePageIds(jobIds, query, limit + 1);
        if (ids.isEmpty()) return Found.NOTHING;
        var pages = Tx.run(() -> searchable(ids));
        var hits = new ArrayList<Hit>();
        int filesGone = 0;
        for (var id : ids.subList(0, Math.min(limit, ids.size()))) {
            var page = pages.get(id);
            if (page == null) continue;
            var text = ScrapePageText.of(page.job.agent.name, page.file);
            if (text == null) filesGone++;
            else hits.add(hit(page, SearchSnippet.around(text, query)));
        }
        return new Found(hits, filesGone, ids.size() > limit);
    }

    /** The pages among {@code ids} of a version that is searched now, by id. */
    private static Map<Long, ScrapeJobPage> searchable(List<Long> ids) {
        return JPA.em().createQuery("SELECT p FROM ScrapeJobPage p JOIN FETCH p.job j JOIN FETCH j.agent "
                        + "JOIN ScrapeJobIndex i ON i.job = p.job AND i.version = p.runNumber WHERE p.id IN :ids", ScrapeJobPage.class)
                .setParameter("ids", ids)
                .getResultStream().collect(Collectors.toUnmodifiableMap(page -> page.id, Function.identity()));
    }

    private static Hit hit(ScrapeJobPage page, String snippet) {
        return new Hit(page.job.id, page.job.url, page.runNumber, page.id, page.pageIndex, page.url, page.file, snippet);
    }
}
