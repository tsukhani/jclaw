package jobs;

import play.db.jpa.NoTransaction;
import play.jobs.OnApplicationStart;
import play.server.Server;
import services.scrape.ScrapeIndex;
import services.search.SearchIndexRebuild;

/**
 * Hands what {@link FullTextSearchInitJob} found short in the search index to a thread that rebuilds it once JClaw
 * answers (JF-900), and has the scrapes a stop left waiting for the index put into it (JF-1830). After that job, which
 * has priority 0. A serving start's work alone: the AOT training run stops as soon as it has started, and would leave the
 * index as short as it found it.
 */
@OnApplicationStart(priority = 1)
@NoTransaction
public class SearchIndexRebuildJob extends ServingStartJob {

    @Override
    protected void start() {
        SearchIndexRebuild.start(SearchIndexRebuildJob::serverUp);
        ScrapeIndex.resume();
    }

    /** Whether the server is binding, a start's last step: the fork sets both ports there, before it opens either. */
    private static boolean serverUp() {
        return Server.httpPort != 0 || Server.httpsPort != 0;
    }
}
