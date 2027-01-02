import jobs.SearchIndexRebuildJob;
import models.Agent;
import models.ScrapeJob;
import models.ScrapeJobPage;
import org.apache.lucene.store.FSDirectory;
import org.junit.jupiter.api.Test;
import play.Play;
import services.AgentService;
import services.Tx;
import services.scrape.ScrapeIndex;
import services.scrape.ScrapeIndex.OnResult;
import services.scrape.ScrapeJobService;
import services.scrape.ScrapeJobService.AgainResult;
import services.scrape.ScrapeVersions;
import services.scrape.ScrapeVersions.DeleteResult;
import services.scrape.ScrapeVersions.MoveResult;
import services.search.LuceneIndexer;
import services.search.LuceneIndexer.Scope;
import services.search.SearchIndexRebuild;
import services.search.SearchIndexState;
import tools.scrape.CrawlListener;
import tools.scrape.ScrapeJobRequest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

/**
 * The search over a scrape's latest version (JF-1830), through {@link ScrapeJobService} with crawlers that fetch nothing.
 * Each test's agent, folders and scrapes are its own.
 */
class ScrapeIndexTest extends ScrapeIndexUnitTest {

    private static final List<String> SERVING = List.of("-XX:AOTCache=app.aot", "-Xmx2g");

    // ==================== switched on ====================

    @Test
    void aWordOfAPageFindsItOnlyOnceTheOperatorMadeItsScrapeSearchable() {
        var agent = agent("si-on");
        var scrape = scraped(agent, fetched(SITE + "a", "# Alpha\n\nThe walrus eats clams."), fetched(SITE + "b", "# Beta\n\nNothing here."),
                blocked(SITE + "c"));
        var other = scraped(agent, fetched(SITE + "x", "Another walrus."));
        assertEquals(List.of(), found("walrus", scrape, other));
        assertEquals("off", status(scrape));

        assertEquals(OnResult.ON, ScrapeIndex.turnOn(scrape));
        awaitStatus("v1, 2 pages, 0 left out", scrape);

        assertEquals(List.of(new ScrapeIndex.Hit(scrape, urlOf(scrape), 1, pageId(scrape, 1, 1), 1, SITE + "a",
                        "scrapes/%d/v1/0001.md".formatted(scrape), "# Alpha The walrus eats clams.")),
                search("walrus", 10, scrape, other).hits(), "the blocked page has nothing to search, and the other scrape is off");
        assertEquals("off", status(other));
    }

    @Test
    void aPageIsFoundByAllItsWordsBeginningsAndPluralsAsChatsSearchFinds() {
        var scrape = searchable(scraped(agent("si-words"), fetched(SITE + "a", "Quotas for every tenant."),
                fetched(SITE + "b", "A tenant without one.")));

        assertEquals(List.of(SITE + "a"), found("tenant quota", scrape));
        assertEquals(List.of(SITE + "a", SITE + "b"), found("TENA", scrape).stream().sorted().toList());
        assertEquals(List.of(), found("tenant missing", scrape));
        assertEquals(List.of(), found(" ", scrape));
        assertEquals(List.of(), found("?!", scrape));
    }

    @Test
    void aSearchNamesAsManyPagesAsAskedForAndSaysWhenThereAreMore() {
        var scrape = searchable(scraped(agent("si-more"), IntStream.rangeClosed(1, 3)
                .mapToObj(i -> fetched(SITE + i, "walrus number " + i)).toArray(CrawlListener.Page[]::new)));

        var two = search("walrus", 2, scrape);
        assertEquals(2, two.hits().size());
        assertTrue(two.more());
        var three = search("walrus", 3, scrape);
        assertEquals(3, three.hits().size());
        assertFalse(three.more());
    }

    @Test
    void aScrapeWithNoVersionCannotBeSearchedAndOneThatIsGoneIsNotFound() {
        var agent = agent("si-none");
        var nothing = scraped(agent, blocked(SITE + "a"));
        assertEquals(OnResult.NO_VERSION, ScrapeIndex.turnOn(nothing));
        assertEquals("off", status(nothing));

        Tx.run(() -> ScrapeJobService.delete(nothing));
        assertEquals(OnResult.NOT_FOUND, ScrapeIndex.turnOn(nothing));
        assertFalse(ScrapeIndex.turnOff(nothing));
    }

    @Test
    void aJsonPageIsFoundByItsTextAndFieldsAndNotByTheNamesAroundThem() {
        var scrape = searchable(scraped(agent("si-json"), fetched(SITE + "a", """
                {"url":"https://jobs.test/a","fetchedBy":"plain","content":"The walrus eats.",
                 "fields":{"price":"twelve","tags":["tusk",null]},"metadata":{"title":"Arctic"},"links":["https://jobs.test/seal"]}"""),
                fetched(SITE + "b", "{ not a record of ours } walrus")));

        assertEquals(List.of(SITE + "a", SITE + "b"), found("walrus", scrape).stream().sorted().toList());
        for (var word : List.of("twelve", "tusk", "arctic")) assertEquals(List.of(SITE + "a"), found(word, scrape), word);
        for (var word : List.of("fetchedBy", "price", "metadata", "seal")) assertEquals(List.of(), found(word, scrape), word);
    }

    // ==================== the latest version ====================

    @Test
    void aFinishedRunAndAMoveToTheTopPutTheirVersionInPlaceOfTheOneBefore() {
        var scrape = searchable(scraped(agent("si-latest"), fetched(SITE + "a", "walrus"), fetched(SITE + "b", "clam")));

        runAgain(scrape, fetched(SITE + "a", "penguin"));
        awaitStatus("v2, 1 pages, 0 left out", scrape);
        assertEquals(List.of(SITE + "a"), found("penguin", scrape));
        assertEquals(List.of(), found("walrus", scrape));
        assertEquals(1, LuceneIndexer.docCount(Scope.SCRAPE_PAGE), "only the latest version is in the index");

        assertEquals(MoveResult.MOVED, Tx.run(() -> ScrapeVersions.move(scrape, 1, 0, List.of(2L, 1L))));
        awaitStatus("v1, 2 pages, 0 left out", scrape);
        assertEquals(List.of(SITE + "a"), found("walrus", scrape));
        assertEquals(List.of(), found("penguin", scrape));
        assertEquals(2, LuceneIndexer.docCount(Scope.SCRAPE_PAGE));
    }

    @Test
    void aRunThatFailsLeavesTheSearchOnTheVersionThatStaysTheLatest() {
        var scrape = searchable(scraped(agent("si-failed"), fetched(SITE + "a", "walrus")));

        Tx.run(() -> ScrapeJobService.runAgainForTest(scrape, null, request(urlOf(scrape)), false, (_, listener, _) -> {
            listener.page(fetched(SITE + "a", "penguin"));
            throw new IllegalStateException("boom");
        }, NO_TURN));
        awaitEnd(scrape);

        assertEquals("v1, 1 pages, 0 left out", status(scrape));
        assertEquals(List.of(SITE + "a"), found("walrus", scrape));
        assertEquals(List.of(), found("penguin", scrape));
    }

    @Test
    void noPageOfAVersionThatIsNoLongerTheLatestIsFoundBeforeTheIndexHasCaughtUp() {
        var scrape = searchable(scraped(agent("si-between"), fetched(SITE + "a", "walrus")));
        var page = pageId(scrape, 1, 1);

        // The row of a scrape whose latest version has just changed, with the index still holding the one before.
        Tx.run(() -> {
            var row = ScrapeIndex.of(scrape);
            row.version = null;
            row.save();
        });

        assertEquals(List.of(page), luceneHits("walrus", scrape));
        assertEquals(List.of(), found("walrus", scrape));
    }

    // ==================== what leaves the index ====================

    @Test
    void turningItOffTakesThePagesOutOfTheIndexAndLeavesTheirFiles() throws Exception {
        var agent = agent("si-off");
        var scrape = searchable(scraped(agent, fetched(SITE + "a", "walrus")));
        var kept = searchable(scraped(agent, fetched(SITE + "b", "walrus")));

        assertTrue(ScrapeIndex.turnOff(scrape));

        awaitDocuments(1);
        assertEquals("off", status(scrape));
        assertEquals(List.of(), luceneHits("walrus", scrape));
        assertEquals(List.of(SITE + "b"), found("walrus", scrape, kept));
        assertEquals("walrus", read(agent, "scrapes/%d/v1/0001.md".formatted(scrape)));
    }

    @Test
    void deletingTheLatestVersionMovesTheSearchToTheNextAndDeletingAnotherChangesNothing() {
        var scrape = searchable(scraped(agent("si-delete-version"), fetched(SITE + "a", "walrus")));
        runAgain(scrape, fetched(SITE + "a", "penguin"));
        runAgain(scrape, fetched(SITE + "a", "seal"));
        awaitStatus("v3, 1 pages, 0 left out", scrape);

        assertEquals(DeleteResult.DELETED, Tx.run(() -> ScrapeVersions.delete(scrape, 2)));
        assertEquals("v3, 1 pages, 0 left out", status(scrape));
        assertEquals(List.of(SITE + "a"), found("seal", scrape));

        assertEquals(DeleteResult.DELETED, Tx.run(() -> ScrapeVersions.delete(scrape, 3)));
        awaitStatus("v1, 1 pages, 0 left out", scrape);
        assertEquals(List.of(), luceneHits("seal", scrape));
        assertEquals(List.of(SITE + "a"), found("walrus", scrape));
        assertEquals(1, LuceneIndexer.docCount(Scope.SCRAPE_PAGE));
    }

    @Test
    void deletingTheScrapeTakesItsPagesOutOfTheIndex() {
        var agent = agent("si-delete");
        var scrape = searchable(scraped(agent, fetched(SITE + "a", "walrus")));
        var kept = searchable(scraped(agent, fetched(SITE + "b", "walrus")));

        assertEquals(ScrapeJobService.DeleteResult.DELETED, Tx.run(() -> ScrapeJobService.delete(scrape)));

        awaitDocuments(1);
        assertEquals(List.of(), luceneHits("walrus", scrape));
        assertEquals(List.of(SITE + "b"), found("walrus", scrape, kept));
        assertEquals("off", status(scrape));
    }

    @Test
    void deletingTheAgentTakesThePagesOfItsScrapesAndItsSubagentsOutOfTheIndex() {
        var agent = agent("si-delete-agent");
        var child = agent("si-delete-child");
        Tx.run(() -> {
            Agent row = Agent.findById(child.id);
            row.parentAgent = Agent.findById(agent.id);
            row.save();
        });
        var survivor = searchable(scraped(agent("si-survivor"), fetched(SITE + "c", "walrus")));
        var scrape = searchable(scraped(agent, fetched(SITE + "a", "walrus")));
        var childs = searchable(scraped(child, fetched(SITE + "b", "walrus")));

        Tx.run(() -> AgentService.delete(Agent.findById(agent.id)));

        awaitDocuments(1);
        assertEquals(List.of(), luceneHits("walrus", scrape, childs));
        assertEquals(List.of(SITE + "c"), found("walrus", survivor));
    }

    // ==================== files that are gone ====================

    @Test
    void aPageWhoseFileIsGoneIsLeftOutAndCounted() throws Exception {
        var agent = agent("si-gone");
        var scrape = scraped(agent, fetched(SITE + "a", "walrus one"), fetched(SITE + "b", "walrus two"), fetched(SITE + "c", "walrus three"));
        Files.delete(file(agent, scrape, 1));
        Files.write(file(agent, scrape, 2), new byte[]{'w', (byte) 0xff, (byte) 0xfe});

        ScrapeIndex.turnOn(scrape);
        awaitStatus("v1, 1 pages, 2 left out", scrape);
        assertEquals(List.of(SITE + "c"), found("walrus", scrape));
        assertEquals(0, search("walrus", 10, scrape).filesGone());

        Files.delete(file(agent, scrape, 3));
        assertEquals(new ScrapeIndex.Found(List.of(), 1, false), search("walrus", 10, scrape), "deleted after it was indexed");
    }

    // ==================== a start ====================

    @Test
    void aStartAfterTheIndexFolderIsWipedBringsTheSameHitsBack() throws Exception {
        var agent = agent("si-wiped");
        var scrape = searchable(scraped(agent, fetched(SITE + "a", "walrus one"), fetched(SITE + "b", "walrus two"), fetched(SITE + "c", "walrus three")));
        Files.delete(file(agent, scrape, 3));
        var before = search("walrus one", 10, scrape);
        assertEquals(1, before.hits().size());
        LuceneIndexer.close();
        deleteTree(Path.of(Play.configuration.getProperty(LuceneIndexer.INDEX_PATH_PROPERTY), Scope.SCRAPE_PAGE.dirName()));

        start();

        assertEquals(before, search("walrus one", 10, scrape));
        assertEquals(List.of(SITE + "a", SITE + "b"), found("walrus", scrape).stream().sorted().toList());
        assertEquals("v1, 3 pages, 0 left out", status(scrape));
        SearchIndexRebuild.resetForTest();
        repo.init();
        assertEquals(SearchIndexState.Phase.IDLE, SearchIndexRebuild.state().phase(),
                "a start after that finds the index whole, the page whose file is gone included");
    }

    @Test
    void aStartIndexesWhatAStopCutShort() throws Exception {
        var scrape = scraped(agent("si-cut"), fetched(SITE + "a", "walrus"));
        LuceneIndexer.close();
        assertEquals(OnResult.ON, ScrapeIndex.turnOn(scrape));
        assertEquals("indexing", status(scrape));

        LuceneIndexer.open();
        new SearchIndexRebuildJob().startIn(SERVING);

        awaitStatus("v1, 1 pages, 0 left out", scrape);
        assertEquals(List.of(SITE + "a"), found("walrus", scrape));
    }

    @Test
    void aRebuildDoesNotPutBackAScrapeTurnedOffWhileItRan() throws Exception {
        var scrape = searchable(scraped(agent("si-rebuild-off"), fetched(SITE + "a", "walrus"), fetched(SITE + "b", "walrus")));
        LuceneIndexer.wipeForTest();
        var turnedOff = new AtomicBoolean();

        SearchIndexRebuild.callWithBackfillPagesForTest(10, (scope, rows) -> {
            if (scope != Scope.SCRAPE_PAGE || rows == 0) return;
            // Its rows are read and not yet indexed. A page indexed after the switch shows its documents are gone for good.
            turnedOff.set(ScrapeIndex.turnOff(scrape));
            awaitRemoved(scrape);
        }, () -> {
            repo.init();
            return null;
        });
        SearchIndexRebuild.rebuildHereForTest();

        assertTrue(turnedOff.get(), "the rebuild read the scrape's pages");
        assertEquals(SearchIndexState.Phase.FINISHED, SearchIndexRebuild.state().phase());
        assertEquals(0, LuceneIndexer.docCount(Scope.SCRAPE_PAGE));
    }

    // ==================== indexing that fails ====================

    @Test
    void aScrapeThatCouldNotBeIndexedSaysWhyAndCanBeTriedAgain() throws Exception {
        var scrape = scraped(agent("si-locked"), fetched(SITE + "a", "walrus"));
        LuceneIndexer.close();
        var folder = Path.of(Play.configuration.getProperty(LuceneIndexer.INDEX_PATH_PROPERTY), Scope.SCRAPE_PAGE.dirName());
        try (var directory = FSDirectory.open(folder); var _ = directory.obtainLock("write.lock")) {
            assertThrows(IOException.class, () -> repo.init());
        }

        assertEquals(OnResult.ON, ScrapeIndex.turnOn(scrape));
        awaitStatus("failed: the search index could not be opened when JClaw started", scrape);

        repo.init();
        assertEquals(OnResult.ON, ScrapeIndex.turnOn(scrape));
        awaitStatus("v1, 1 pages, 0 left out", scrape);
        assertEquals(List.of(SITE + "a"), found("walrus", scrape));
    }

    // ==================== helpers ====================

    private static void runAgain(Long scrape, CrawlListener.Page... pages) {
        ScrapeJobRequest request = request(urlOf(scrape));
        assertEquals(AgainResult.QUEUED, Tx.run(() -> ScrapeJobService.runAgainForTest(scrape, null, request, false,
                crawler(null, pages), NO_TURN)));
        assertEquals(ScrapeJob.State.SUCCEEDED, awaitEnd(scrape).state());
    }

    private static ScrapeIndex.Found search(String query, int limit, Long... scrapes) {
        try {
            return ScrapeIndex.search(List.of(scrapes), query, limit);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The addresses of the pages a search finds, the best match first. */
    private static List<String> found(String query, Long... scrapes) {
        return search(query, 10, scrapes).hits().stream().map(ScrapeIndex.Hit::url).toList();
    }

    /** The pages the index itself names, whatever the database says of them. */
    private List<Long> luceneHits(String query, Long... scrapes) {
        try {
            return repo.searchScrapePageIds(Arrays.asList(scrapes), query, 10);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Until the removal a switched-off scrape waits for has run: a second scrape indexed after it comes after it. */
    private void awaitRemoved(Long scrape) {
        awaitStatus("off", scrape);
        assertTrue(ScrapeIndex.turnOff(searchable(scraped(agent("si-after"), fetched(SITE + "z", "after")))));
        awaitDocuments(0);
    }

    /** A start of JClaw as far as the search index goes, its rebuild on this thread. */
    private void start() throws IOException {
        repo.init();
        SearchIndexRebuild.rebuildHereForTest();
    }

    private static String urlOf(Long scrape) {
        return Tx.run(() -> ScrapeJob.<ScrapeJob>findById(scrape).url);
    }

    private static Long pageId(Long scrape, int version, int index) {
        return Tx.run(() -> ScrapeJobPage.find("job.id = ?1 AND runNumber = ?2 AND pageIndex = ?3", scrape, version, index)
                .<ScrapeJobPage>first().id);
    }

    private static Path file(Agent agent, Long scrape, int index) {
        return AgentService.workspacePath(agent.name).resolve("scrapes/%d/v1/%04d.md".formatted(scrape, index));
    }
}
