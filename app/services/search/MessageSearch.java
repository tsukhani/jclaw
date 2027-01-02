package services.search;

import models.TaskRunMessage;
import org.jspecify.annotations.Nullable;
import play.db.DB;
import play.db.jpa.JPA;
import services.EventLogger;

import java.io.IOException;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * Static facade over the dialect-specific
 * {@link MessageSearchRepository} implementations. Picks the
 * right backend at first call by reading the JDBC product name,
 * then caches the choice for the JVM lifetime — every subsequent
 * call routes through the cached reference without re-asking the
 * connection.
 *
 * <h2>Dialect detection</h2>
 * Same pattern {@code DbSchedulerSchemaInitJob} uses: open a
 * connection, read {@code DatabaseMetaData.getDatabaseProductName},
 * substring-match against "postgresql" (case-insensitive). Default
 * is H2 — JClaw's bundled dialect.
 *
 * <h2>Why static facade vs DI</h2>
 * JClaw's services layer is uniformly static (matches Play 1.x's
 * controller convention); an injected instance would reduce to the
 * same boot-time static reference this facade already is.
 *
 * <p>Tests target the {@code Repository} implementations
 * directly; this facade is the production routing layer.
 *
 * <p>Part of JCLAW-21's Tasks foundation.
 */
public final class MessageSearch {

    // Publish-once-read-many handoff: written once under init()'s
    // synchronized guard, read by every subsequent search/activeDialect
    // call. S3077 targets compound mutation on volatile non-primitives;
    // a pure reference handoff is the textbook valid use of volatile
    // (JMM happens-before through the volatile read/write is sufficient).
    @SuppressWarnings("java:S3077")
    private static volatile @Nullable MessageSearchRepository repo;

    private MessageSearch() {}

    /**
     * Initialize the dialect-appropriate backend once. Idempotent —
     * re-running just re-runs {@code init()} on the cached
     * impl, which is itself idempotent (the Lucene backend's
     * {@code open()} no-ops when already open; Postgres's is a no-op).
     *
     * <p>Called from {@link jobs.FullTextSearchInitJob} at
     * {@code @OnApplicationStart}.
     */
    public static synchronized void init() throws IOException {
        if (repo == null) {
            repo = chooseRepository();
        }
        repo.init();
    }

    /**
     * {@link MessageSearchRepository#search} via the active backend.
     * If {@link #init} hasn't run yet (test path or pre-startup
     * call), returns an empty list rather than NPE — search before
     * init means "no index ready, nothing to find" rather than a
     * bug to surface.
     */
    public static List<TaskRunMessage> search(String query, int limit) throws IOException {
        var current = repo;
        if (current == null) return List.of();
        return current.search(query, limit);
    }

    /**
     * Candidates an agent's own transcript search filters, four times the conversation list's
     * 500 (JCLAW-1064): the filter drops every other agent's hits, so a word common in their
     * transcripts would otherwise leave this agent's page short.
     */
    static final int AGENT_SEARCH_CANDIDATES = 2_000;

    /**
     * {@link #search} narrowed to the task runs of {@code agentId}'s tasks (JF-284). The agent
     * filter runs in SQL over the top {@link #AGENT_SEARCH_CANDIDATES} candidates and before
     * {@code limit}, so another agent's hits never appear or take a place on the page; a query
     * whose matches for this agent rank below that many of every agent's under-reports, as the
     * conversation list's {@code q} filter does. Hits keep the search's order.
     */
    public static List<TaskRunMessage> searchForAgent(String query, long agentId, int limit) throws IOException {
        var ids = searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, query, AGENT_SEARCH_CANDIDATES);
        if (ids.isEmpty()) return List.of();
        var own = new HashSet<>(JPA.em().createQuery("SELECT m.id FROM TaskRunMessage m "
                                + "WHERE m.id IN :ids AND m.taskRun.task.agent.id = :agentId", Long.class)
                .setParameter("ids", ids)
                .setParameter("agentId", agentId)
                .getResultList());
        return DirectLuceneMessageSearchRepository.taskRunMessagesInOrder(
                ids.stream().filter(own::contains).distinct().limit(limit).toList());
    }

    /**
     * JCLAW-304: id-only multi-scope search facade.
     * {@link MessageSearchRepository#searchIds} via the active backend,
     * with the same pre-init no-throw contract as {@link #search}.
     * Callers (controllers wiring {@code q} into list endpoints)
     * intersect the returned id set with their existing JpqlFilter
     * predicates.
     */
    public static List<Long> searchIds(LuceneIndexer.Scope scope, String query, int limit) throws IOException {
        var current = repo;
        if (current == null) return List.of();
        return current.searchIds(scope, query, limit);
    }

    /**
     * JCLAW-415: agent-scoped id search for the per-agent {@code MEMORY} scope.
     * Routes to the active backend's {@link MessageSearchRepository#searchMemoryIds}
     * (the Lucene backend filters on the indexed agent field). Same pre-init
     * no-throw contract as {@link #searchIds}.
     */
    public static List<MessageSearchRepository.ScoredId> searchMemoryIds(String agentId, String query, int limit,
                                                                         IdFilter filter)
            throws IOException {
        var current = repo;
        if (current == null) return List.of();
        return current.searchMemoryIds(agentId, query, limit, filter);
    }

    /** {@link MessageSearchRepository#searchScrapePageIds}, with the same pre-init no-throw contract as {@link #searchIds}. */
    public static List<Long> searchScrapePageIds(Collection<Long> scrapeIds, String query, int limit) throws IOException {
        var current = repo;
        if (current == null) return List.of();
        return current.searchScrapePageIds(scrapeIds, query, limit);
    }

    /**
     * Short name of the active backend: {@code "lucene"}, {@code "postgres"},
     * or {@code "none"} when {@link #init} hasn't run.
     */
    public static String activeDialect() {
        var current = repo;
        return current != null ? current.dialectName() : "none";
    }

    /**
     * Test-only setter so unit tests can install a deterministic
     * backend reference without going through the JDBC dialect
     * detection. Package-private — see
     * {@code MessageSearchTestHooks} for the default-package
     * bridge tests use.
     */
    static void setRepositoryForTest(MessageSearchRepository override) {
        repo = override;
    }

    private static MessageSearchRepository chooseRepository() {
        // The direct Lucene-10 backend works against any JDBC dialect —
        // it owns its own filesystem index and stays in sync via
        // TaskRunMessage's JPA lifecycle hooks rather than DB triggers.
        try {
            String productName;
            try (var conn = DB.getDataSource().getConnection()) {
                productName = conn.getMetaData().getDatabaseProductName()
                        .toLowerCase(Locale.ROOT);
            }
            // Postgres-tsvector remains the explicit opt-in for operators
            // who don't want a sibling Lucene directory. Skeleton today;
            // the column + GIN index + trigger DDL land when an operator
            // first deploys against the Postgres dialect.
            if (productName.contains("postgresql")
                    && "true".equalsIgnoreCase(System.getProperty("jclaw.search.postgres-native"))) {
                return new PostgresMessageSearchRepository();
            }
            return new DirectLuceneMessageSearchRepository();
        } catch (Exception e) {
            EventLogger.warn("search", null, null,
                    "MessageSearch: dialect detection failed (%s); defaulting to direct Lucene"
                            .formatted(e.getMessage()));
            return new DirectLuceneMessageSearchRepository();
        }
    }
}
