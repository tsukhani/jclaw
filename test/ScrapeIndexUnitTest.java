import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import services.Tx;
import services.scrape.ScrapeIndex;
import services.scrape.ScrapeIndex.OnResult;
import services.search.DirectLuceneMessageSearchRepository;
import services.search.LuceneIndexer;
import services.search.LuceneIndexer.Scope;
import services.search.MessageSearchTestHooks;
import tools.scrape.CrawlListener;

/** What the tests of the search over scraped pages share (JF-1830): an index of this test JVM's own, and scrapes put into it. */
public abstract class ScrapeIndexUnitTest extends ScrapeJobUnitTest {

    protected static final String SITE = "https://jobs.test/";

    protected DirectLuceneMessageSearchRepository repo;

    @BeforeEach
    void openTheIndex() {
        LuceneTestIndex.openForTest();
        repo = new DirectLuceneMessageSearchRepository();
        MessageSearchTestHooks.setRepository(repo);
    }

    @AfterEach
    void closeTheIndex() {
        MessageSearchTestHooks.setRepository(null);
        LuceneTestIndex.release();
    }

    /** A scrape whose only run has finished, or read nothing. */
    protected Long scraped(Agent agent, CrawlListener.Page... pages) {
        var id = submit(agent, null, crawler(null, pages), NO_TURN);
        awaitEnd(id);
        return id;
    }

    protected static Long searchable(Long scrape) {
        assertEquals(OnResult.ON, ScrapeIndex.turnOn(scrape));
        await(() -> status(scrape).startsWith("v"), "scrape " + scrape + " is indexed");
        return scrape;
    }

    /** What the scrape's row says: off, indexing, failed with why, or the version with its page counts. */
    protected static String status(Long scrape) {
        return Tx.run(() -> {
            var row = ScrapeIndex.of(scrape);
            if (row == null) return "off";
            if (row.version != null) return "v%d, %d pages, %d left out".formatted(row.version, row.pages, row.leftOut);
            return row.error == null ? "indexing" : "failed: " + row.error;
        });
    }

    protected static void awaitStatus(String wanted, Long scrape) {
        AwaitFixture.await().atMost(WAIT).untilAsserted(() -> assertEquals(wanted, status(scrape)));
    }

    protected static void awaitDocuments(int count) {
        AwaitFixture.await().atMost(WAIT).untilAsserted(() -> assertEquals(count, LuceneIndexer.docCount(Scope.SCRAPE_PAGE)));
    }
}
