package jobs;

import play.Play;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import services.EventLogger;
import services.search.MessageSearch;

/**
 * Initialize full-text search at {@code @OnApplicationStart}.
 * {@link MessageSearch#init} picks the {@code MessageSearchRepository}
 * implementation and runs its idempotent setup:
 *
 * <ul>
 *   <li><b>Direct Lucene 10 path (default)</b>: opens an FSDirectory
 *       under {@code data/jclaw-lucene/task_run_message/} via
 *       {@link services.search.LuceneIndexer#open}. When the index is
 *       short of its rows, as after the directory was wiped, rebuilds
 *       the memories' here and leaves every other part to
 *       {@link SearchIndexRebuildJob}, once JClaw answers. JPA
 *       lifecycle hooks keep it in sync thereafter (no DB triggers
 *       involved).</li>
 *   <li><b>Postgres-native path</b>: opt-in via the
 *       {@code -Djclaw.search.postgres-native=true} system property
 *       when running against the Postgres dialect. Currently a
 *       logged no-op — the {@code search_vector tsvector} column +
 *       GIN index + update trigger DDL ships when an operator first
 *       deploys against that path.</li>
 * </ul>
 *
 * <p>Re-running on every boot costs microseconds when the index is
 * already in place — both backends' {@code init} short-circuit on
 * the second call.
 *
 * <h2>Test-mode skip</h2>
 * Pre-Lucene-10 the test-mode skip was necessary because H2's
 * {@code FullTextLucene} installed FT_* artifacts that clashed with
 * Play 1.x's {@code Fixtures.deleteDatabase}. The direct Lucene path
 * no longer has that interaction (it lives entirely on disk, outside
 * the JDBC metadata Fixtures iterates over), but we keep the skip:
 * test runs don't need an open FSDirectory locked against the
 * file, and skipping avoids cross-suite contention when parallel
 * worktrees run the suite.
 *
 * <p>Sibling to {@link DbSchedulerSchemaInitJob} — both are
 * {@code @OnApplicationStart} schema-readiness jobs. Play 1.x
 * doesn't strictly order siblings, but neither depends on the
 * other.
 */
@OnApplicationStart
public class FullTextSearchInitJob extends Job<Void> {

    @Override
    public void doJob() {
        if (Play.runningInTestMode()) {
            return;
        }
        try {
            MessageSearch.init();
        } catch (Exception e) {
            // Don't crash the JVM: the facade returns List.of() pre-init, so searches come back empty
            // until the next start re-runs init; the error surfaces in Recent Activity.
            EventLogger.error("search", null, null,
                    "FullTextSearchInitJob: init failed (%s) — searches will return empty until repaired"
                            .formatted(e.getMessage()));
        }
    }
}
