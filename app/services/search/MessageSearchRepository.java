package services.search;

import models.TaskRunMessage;

import java.io.IOException;
import java.util.Collection;
import java.util.List;

/**
 * Full-text search over {@link TaskRunMessage#content}. Two
 * implementations live behind this interface so the choice of
 * backend tracks the configured Hibernate dialect:
 *
 * <ul>
 *   <li>{@link DirectLuceneMessageSearchRepository} — the default
 *       (H2) path. JClaw owns its own Lucene 10 index directly via
 *       {@link LuceneIndexer}; the JPA hooks on
 *       {@link TaskRunMessage} drive sync (not DB triggers, since
 *       H2's {@code FullTextLucene} ships an older Lucene that
 *       {@code IllegalAccessError}s against Lucene 10). JClaw
 *       operators get full-text without standing up
 *       a separate Postgres instance.</li>
 *   <li>{@link PostgresMessageSearchRepository} — for the
 *       operator-opt-in Postgres path. Uses {@code tsvector}
 *       columns with GIN indexes, the canonical Postgres FT
 *       shape. Skeleton at this point — the column + trigger DDL
 *       lands when an operator first deploys with the
 *       Postgres dialect.</li>
 * </ul>
 *
 * <p>The right implementation is selected at boot by
 * {@link MessageSearch} based on the JDBC product name.
 * {@link jobs.FullTextSearchInitJob} calls {@link #init} once at
 * startup; everything else routes through the static facade.
 *
 * <p>Part of JCLAW-21's Tasks foundation.
 */
public interface MessageSearchRepository {

    /**
     * One-time initialization. Idempotent — re-running on every boot
     * costs microseconds when the schema is already in place.
     *
     * <p>For the Lucene backend this opens every scope's index, rebuilds
     * the memories' when it is short of its table, and marks any other
     * short scope for {@link SearchIndexRebuild#start}.
     *
     * <p>For Postgres this is currently a no-op — the
     * {@code search_vector} column + GIN index + trigger DDL is
     * left to operator-side migration when the Postgres dialect is
     * first deployed.
     */
    void init() throws IOException;

    /**
     * Return matching {@link TaskRunMessage} rows, ordered by
     * relevance (highest score first), capped at {@code limit}.
     * Empty {@code query} returns an empty list — the call is
     * intentionally non-exceptional so caller code doesn't need a
     * guard for "operator typed nothing into the search box".
     *
     * <p>Preserved for the legacy {@code /api/task-runs/search}
     * endpoint that wants typed {@link TaskRunMessage} rows back
     * directly. New list-endpoint callers should prefer
     * {@link #searchIds} — taking just the ids lets the caller
     * intersect them with other JpqlFilter predicates without
     * round-tripping unused entity rows through JPA.
     *
     * @param query     the search string; case-insensitive,
     *                  tokenized per the dialect's analyzer
     * @param limit     hard cap on result count
     * @return matching rows ordered by relevance
     */
    List<TaskRunMessage> search(String query, int limit) throws IOException;

    /**
     * JCLAW-304: id-only search across an arbitrary scope. Returns the
     * matching primary-key ids ordered by Lucene's relevance scoring,
     * capped at {@code limit}. Empty / null query returns an empty
     * list (same non-exceptional contract as {@link #search}).
     *
     * <p>Callers hydrate the entity rows themselves — usually by
     * intersecting the returned id set with their existing JPQL
     * equality predicates rather than fetching every match.
     *
     * @param scope     which on-disk index to query
     * @param query     the search string; tokenized per the
     *                  dialect's analyzer
     * @param limit     hard cap on result count
     * @return matching ids ordered by relevance
     */
    List<Long> searchIds(LuceneIndexer.Scope scope, String query, int limit) throws IOException;

    /**
     * A matching id paired with its relevance score, normalized to {@code [0,1]}
     * with the top hit at {@code 1.0} (JCLAW-532). Lets the agent-recall caller
     * rank by real relevance instead of list position.
     */
    record ScoredId(long id, double score) {}

    /**
     * JCLAW-415: agent-scoped id search over the per-agent {@code MEMORY}
     * scope — returns only {@code agentId}'s matching memory ids, relevance
     * ordered and capped at {@code limit}. The Lucene backend filters on the
     * indexed agent field; the default returns empty (Memory-on-Postgres
     * searches via {@code to_tsvector} in {@code JpaMemoryStore}, not here).
     *
     * <p>JCLAW-532: each id carries its top-normalized relevance score so recall
     * can blend real relevance with importance rather than deriving relevance
     * from rank position.
     */
    default List<ScoredId> searchMemoryIds(String agentId, String query, int limit) throws IOException {
        return searchMemoryIds(agentId, query, limit, IdFilter.NONE);
    }

    /**
     * As {@link #searchMemoryIds(String, String, int)}, matching only ids {@code filter} passes (JF-147,
     * JF-1060): filtered before ranking, so {@code limit} fills with the rest.
     */
    default List<ScoredId> searchMemoryIds(String agentId, String query, int limit, IdFilter filter)
            throws IOException {
        return List.of();
    }

    /**
     * The pages of {@code scrapeIds} that hold every word of {@code query}, the best match first (JF-1830). A page is
     * found while it is indexed: whether its scrape may still be searched is for the caller to check against the database.
     */
    default List<Long> searchScrapePageIds(Collection<Long> scrapeIds, String query, int limit) throws IOException {
        return List.of();
    }

    /**
     * Short identifier for log lines. {@code "lucene"} or {@code "postgres"}.
     */
    String dialectName();
}
