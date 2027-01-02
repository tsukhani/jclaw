import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.catalog.CatalogQuery;
import services.catalog.CatalogRegistry;
import services.catalog.CatalogSkill;
import services.catalog.CategoryFacet;
import services.catalog.MastraDumpParser;
import services.catalog.StaticDumpCatalog;
import services.search.LuceneIndexer;
import services.search.MessageSearch;

import java.io.IOException;
import java.util.List;

/**
 * Coverage for the static-dump catalog (mastra), driven through {@link CatalogRegistry#MASTRA}.
 *
 * <p>Loads from an inline fixture via {@code MASTRA.loadForTest} (no network /
 * disk cache). Each test opens a clean index through {@link LuceneTestIndex};
 * {@link MessageSearch#init()} is called explicitly because
 * {@code FullTextSearchInitJob} skips test mode.
 */
class StaticDumpCatalogTest extends UnitTest {

    // 5 skills with predictable categories: Git&VCS(1), Web&Frontend(2),
    // DevOps&Cloud(1), Documents(1); installs descending 100..60.
    private static final String FIXTURE = """
            {
              "scrapedAt": "2026-01-30T04:51:07.907Z",
              "skills": [
                {"skillId":"git-commit-helper","displayName":"Git Commit Helper","source":"a/tools","installs":100,"owner":"a","repo":"tools","githubUrl":"https://github.com/a/tools"},
                {"skillId":"react-dashboard","displayName":"React Dashboard","source":"b/web","installs":90,"owner":"b","repo":"web","githubUrl":"https://github.com/b/web"},
                {"skillId":"docker-deploy","displayName":"Docker Deploy","source":"c/ops","installs":80,"owner":"c","repo":"ops","githubUrl":"https://github.com/c/ops"},
                {"skillId":"react-router-guide","displayName":"React Router Guide","source":"b/web","installs":70,"owner":"b","repo":"web","githubUrl":"https://github.com/b/web"},
                {"skillId":"pdf-extractor","displayName":"PDF Extractor","source":"d/docs","installs":60,"owner":"d","repo":"docs","githubUrl":"https://github.com/d/docs"}
              ]
            }
            """;

    private static CatalogQuery q(String query, String category, int page, int pageSize) {
        return new CatalogQuery(query, category, page, pageSize, null, "installs");
    }

    private static CatalogQuery qSort(String query, int page, int pageSize, String sort) {
        return new CatalogQuery(query, null, page, pageSize, null, sort);
    }

    @BeforeEach
    void setUp() throws IOException {
        LuceneTestIndex.openForTest();
        MessageSearch.init();
        CatalogRegistry.MASTRA.loadForTest(FIXTURE);
    }

    @AfterEach
    void tearDown() {
        CatalogRegistry.MASTRA.resetForTest();
        LuceneTestIndex.release();
    }

    /** The catalog loads once, so nothing else would fill its index again before the next Refresh. */
    @Test
    void aCatalogWhoseIndexAFailedWriteClosedIsSearchedWholeAgain() {
        LuceneFaults.failAWrite(LuceneIndexer.Scope.SKILLS_CATALOG, () -> { });

        assertEquals(2, CatalogRegistry.MASTRA.query(q("react", null, 0, 10)).total());
        assertFalse(LuceneIndexer.closedByAFailure(LuceneIndexer.Scope.SKILLS_CATALOG));
    }

    @Test
    void parsesSchemaFieldsAndDerivesCategory() {
        var r = CatalogRegistry.MASTRA.query(q("", null, 0, 1));

        assertTrue(r.ready());
        assertEquals(5, r.catalogSize());
        assertEquals("2026-01-30T04:51:07.907Z", r.scrapedAt());

        var top = r.results().getFirst();   // most-installed
        assertEquals("git-commit-helper", top.skillId());
        assertEquals("https://github.com/a/tools", top.url());
        assertEquals(100L, top.installs());
        assertEquals("Git & VCS", top.category());
        assertEquals("mastra", top.provider());
    }

    @Test
    void blankQueryBrowsesMostInstalledFirst() {
        var ids = CatalogRegistry.MASTRA.query(q("", null, 0, 50)).results().stream()
                .map(CatalogSkill::skillId).toList();

        assertEquals(List.of("git-commit-helper", "react-dashboard", "docker-deploy",
                "react-router-guide", "pdf-extractor"), ids);
    }

    @Test
    void sortByNameOrdersAlphabetically() {
        var ids = CatalogRegistry.MASTRA.query(qSort("", 0, 50, "name")).results().stream()
                .map(CatalogSkill::skillId).toList();
        // By displayName: Docker Deploy, Git Commit Helper, PDF Extractor, React Dashboard, React Router Guide
        assertEquals(List.of("docker-deploy", "git-commit-helper", "pdf-extractor",
                "react-dashboard", "react-router-guide"), ids);
    }

    @Test
    void paginationSlicesByInstalls() {
        var page0 = CatalogRegistry.MASTRA.query(q("", null, 0, 2));
        assertEquals(5, page0.total());
        assertEquals(2, page0.results().size());
        assertEquals("git-commit-helper", page0.results().getFirst().skillId());

        var page1 = CatalogRegistry.MASTRA.query(q("", null, 1, 2));
        assertEquals(List.of("docker-deploy", "react-router-guide"),
                page1.results().stream().map(CatalogSkill::skillId).toList());
    }

    @Test
    void facetsCountOverBaseWithAllFirst() {
        var facets = CatalogRegistry.MASTRA.query(q("", null, 0, 50)).facets();

        assertEquals("All", facets.getFirst().category());
        assertEquals(5, facets.getFirst().count());
        assertEquals("Web & Frontend", facets.get(1).category());
        assertEquals(2, facets.get(1).count());
        var rest = facets.subList(2, facets.size()).stream()
                .map(CategoryFacet::category).toList();
        assertTrue(rest.containsAll(List.of("Git & VCS", "DevOps & Cloud", "Documents")));
        assertFalse(rest.contains("Other"));
    }

    @Test
    void categoryFilterNarrowsResultsButNotFacets() {
        var r = CatalogRegistry.MASTRA.query(q("", "Web & Frontend", 0, 50));

        assertEquals(2, r.total());
        assertEquals(List.of("react-dashboard", "react-router-guide"),
                r.results().stream().map(CatalogSkill::skillId).toList());
        assertEquals(5, r.facets().getFirst().count());
    }

    @Test
    void staticCatalogRefreshApplies() {
        // Throwaway instance (own cache name) so we don't touch the real mastra cache.
        var throwaway = new StaticDumpCatalog("test-refresh", "Test", "jclaw.test.unused.url",
                "http://localhost/unused", "test-refresh.json",
                LuceneIndexer.Scope.SKILLS_CATALOG, new MastraDumpParser());
        assertTrue(throwaway.refresh(), "a static dump catalog refresh applies");
    }

    @Test
    void dynamicCatalogRefreshIsNotApplicable() {
        assertFalse(CatalogRegistry.CLAWHUB.refresh(), "a live registry has nothing to snapshot-refresh");
    }

    @Test
    void termQueryMatchesViaLuceneScope() {
        var r = CatalogRegistry.MASTRA.query(q("react", null, 0, 50));

        assertTrue(r.ready());
        assertEquals(2, r.results().size());
        assertEquals(List.of("react-dashboard", "react-router-guide"),
                r.results().stream().map(CatalogSkill::skillId).sorted().toList());
    }
}
