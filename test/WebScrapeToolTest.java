import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.ScrapeJob;
import models.ScrapeJobPage;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.FetchSidecarManager;
import services.StealthSidecarManager;
import services.scrape.BlockClassifier;
import services.scrape.ScrapeJobService;
import services.scrape.ScrapeReason;
import services.scrape.ScrapeRung;
import services.scrape.ScrapeVersions;
import tools.WebScrapeTool;
import tools.scrape.DataImpulsePlans;
import tools.scrape.ScrapeJobRequest;
import tools.scrape.ScrapeOutput;
import tools.scrape.WebScrapeSettings;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link WebScrapeTool}'s frontier: depth and page budgets, host scoping,
 * dedup, and that one unreachable page does not end the crawl (JCLAW-1083).
 *
 * <p>Swaps {@code WebScrapeTool.CLIENT} for a client whose {@link Interceptor} serves
 * canned pages keyed by URL without opening a socket — the same approach
 * {@code WebFetchToolTest} uses, and for the same reason: SsrfGuard's DNS blocks the
 * loopback a local server would bind, and mockwebserver 4.x is off this classpath.
 *
 * <p>URLs use a routable-looking host so {@code assertSafeScheme} and the literal-IP
 * checks still run for real; only the socket is stubbed.
 */
class WebScrapeToolTest extends TransactionalUnitTest {

    private final ScrapeClientSwap swap = new ScrapeClientSwap();
    private final ScrapeConfigGuard config = new ScrapeConfigGuard();
    private RouteInterceptor routes;

    @BeforeEach
    void setup() throws Exception {
        routes = new RouteInterceptor();
        swap.install(new OkHttpClient.Builder()
                .addInterceptor(routes)
                .callTimeout(Duration.ofSeconds(5))
                .build());
    }

    @AfterEach
    void teardown() throws Exception {
        try {
            config.restore();
        } finally {
            swap.restore();
        }
    }

    private String scrape(String json) {
        return new WebScrapeTool().execute(json, (Agent) null);
    }

    /** Enough body text that the Readability pass clears MIN_READABILITY_CHARS and the
     *  page is not mistaken for an empty one. */
    private static String page(String title, String... hrefs) {
        var links = new StringBuilder();
        for (var h : hrefs) {
            links.append("<a href=\"").append(h).append("\">next</a> ");
        }
        return "<html><head><title>" + title + "</title></head><body><article><p>"
                + "This page is about widgets and how they combine. ".repeat(12)
                + "</p>" + links + "</article></body></html>";
    }

    /** A markdown body long enough not to read as an empty page, carrying one link. */
    private static String markdownPage(String title, String href) {
        return "# " + title + "\n\n"
                + "This page is about widgets and how they combine. ".repeat(12)
                + "\n\n[next](" + href + ")\n";
    }

    @Test
    void depthZeroReadsOnlyTheSeed() {
        routes.put("https://site.test/", page("Home", "/a", "/b"));
        routes.put("https://site.test/a", page("A"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":0}");

        assertTrue(out.contains("Scraped 1 page from"), out.substring(0, 120));
        assertTrue(out.contains("# Home"));
        assertFalse(out.contains("# A"), "depth 0 must not follow links");
        assertEquals(1, routes.pageHits().size());
    }

    @Test
    void followsLinksToTheGivenDepth() {
        routes.put("https://site.test/", page("Home", "/a"));
        routes.put("https://site.test/a", page("A", "/b"));
        routes.put("https://site.test/b", page("B"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":1}");

        assertTrue(out.contains("# Home"));
        assertTrue(out.contains("# A"));
        assertFalse(out.contains("# B"), "depth 1 must not reach a grandchild");
    }

    @Test
    void sameHostOnlyIsTheDefaultAndExcludesOffHostLinks() {
        routes.put("https://site.test/", page("Home", "https://other.test/x"));
        routes.put("https://other.test/x", page("Offsite"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":1}");

        assertFalse(out.contains("# Offsite"));
        assertTrue(out.contains("same host only"));
    }

    @Test
    void subdomainsCountAsTheSameSite() {
        routes.put("https://site.test/", page("Home", "https://docs.site.test/guide"));
        routes.put("https://docs.site.test/guide", page("Guide"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":1}");
        assertTrue(out.contains("# Guide"), "docs.site.test is part of a site.test crawl");
    }

    @Test
    void offHostIsFollowedWhenSameHostOnlyIsFalse() {
        routes.put("https://site.test/", page("Home", "https://other.test/x"));
        routes.put("https://other.test/x", page("Offsite"));
        var out = scrape(
                "{\"url\":\"https://site.test/\",\"maxDepth\":1,\"sameHostOnly\":false}");
        assertTrue(out.contains("# Offsite"));
    }

    @Test
    void pageBudgetStopsTheCrawlAndSaysWhatWasLeft() {
        routes.put("https://site.test/", page("Home", "/a", "/b", "/c"));
        for (var p : List.of("a", "b", "c")) {
            routes.put("https://site.test/" + p, page(p.toUpperCase()));
        }
        var out = scrape("{\"url\":\"https://site.test/\",\"maxPages\":2,\"maxDepth\":1}");

        assertTrue(out.contains("Scraped 2 pages"), out.substring(0, 160));
        // Silent truncation would read as a complete crawl.
        assertTrue(out.contains("page budget (2) reached"), out.substring(0, 200));
        assertTrue(out.contains("not read"), out.substring(0, 200));
        assertEquals(2, routes.pageHits().size());
    }

    @Test
    void theDepthCeilingIsReadFromRuntimeConfig() {
        routes.put("https://site.test/", page("Home", "/a"));
        routes.put("https://site.test/a", page("A", "/b"));
        routes.put("https://site.test/b", page("B", "/c"));
        routes.put("https://site.test/c", page("C"));
        var request = "{\"url\":\"https://site.test/\",\"maxDepth\":3}";
        assertFalse(scrape(request).contains("# C"), "the default ceiling of 2 caps a request for 3");

        config.set(WebScrapeSettings.MAX_DEPTH, "3");
        assertTrue(scrape(request).contains("# C"), "a Settings ceiling of 3 must admit depth 3");
    }

    @Test
    void aUrlIsFetchedOnceEvenWhenLinkedRepeatedlyOrWithAFragment() {
        routes.put("https://site.test/", page("Home", "/a", "/a#section", "/a"));
        routes.put("https://site.test/a", page("A", "/"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":2}");

        assertEquals(2, routes.pageHits().size(), "seed + /a only: " + routes.pageHits());
        assertTrue(out.contains("Scraped 2 pages"));
    }

    @Test
    void aHomePageAskedForWithoutItsSlashIsReadOnceWhenItsLinksHaveOne() {
        routes.put("https://site.test", page("Home", "/", "/a"));
        routes.put("https://site.test/", page("Home", "/", "/a"));
        routes.put("https://site.test/a", page("A", "/"));
        var out = scrape("{\"url\":\"https://site.test\",\"maxDepth\":2}");

        assertEquals(2, routes.pageHits().size(), "the home page and /a: " + routes.pageHits());
        assertTrue(out.contains("Scraped 2 pages"), out);
    }

    @Test
    void aHomePageWithAQueryAndNoSlashIsReadOnceToo() {
        routes.put("https://site.test?lang=en", page("Home", "/?lang=en"));
        routes.put("https://site.test/?lang=en", page("Home", "/?lang=en"));
        var out = scrape("{\"url\":\"https://site.test?lang=en\",\"maxDepth\":2}");

        assertEquals(1, routes.pageHits().size(), routes.pageHits().toString());
        assertTrue(out.contains("Scraped 1 page from"), out);
    }

    @Test
    void aFolderWithAndWithoutItsSlashStaysTwoPages() {
        routes.put("https://site.test/", page("Home", "/docs", "/docs/"));
        routes.put("https://site.test/docs", page("Without"));
        routes.put("https://site.test/docs/", page("With"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":1}");

        assertTrue(out.contains("# Without") && out.contains("# With\n"), out);
    }

    @Test
    void queryStringsAreDistinctPagesNotDuplicates() {
        routes.put("https://site.test/", page("Home", "/p?id=1", "/p?id=2"));
        routes.put("https://site.test/p?id=1", page("One"));
        routes.put("https://site.test/p?id=2", page("Two"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":1}");

        assertTrue(out.contains("# One") && out.contains("# Two"),
                "a query parameter can select a different page");
    }

    @Test
    void aShortPageIsDeliveredAndItsLinksFollowed() {
        config.set(FetchSidecarManager.CFG_ENABLED, "false");
        config.set(StealthSidecarManager.CFG_ENABLED, "false");
        routes.put("https://site.test/", "<html><head><title>Tiny</title></head><body><p>Just a short note.</p>"
                + "<a href=\"/good\">next</a></body></html>");
        routes.put("https://site.test/good", page("Good"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":1}");

        assertFalse(out.contains("Not retrieved"), out);
        assertTrue(out.contains("Just a short note."), "a page under the thin-content floor was still fetched");
        assertTrue(out.contains("# Good"), "and its links are followed");
    }

    @Test
    void oneUnreachablePageDoesNotEndTheCrawl() {
        routes.put("https://site.test/", page("Home", "/broken", "/good"));
        routes.fail("https://site.test/broken", new IOException("connection reset"));
        routes.put("https://site.test/good", page("Good"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":1}");

        assertTrue(out.contains("Not retrieved"), "the failure is reported");
        assertTrue(out.contains("connection reset"));
        assertTrue(out.contains("# Good"), "the crawl continues past a broken link");
    }

    /** JCLAW-1287: the characters browsers send raw after the host reach a crawl from the page,
     *  not from the caller, so parsing them strictly cost the link rather than reporting anything. */
    @Test
    void aLinkCarryingACharacterBrowsersSendRawIsHarvestedRatherThanDropped() {
        routes.put("https://site.test/", page("Home", "/x?family=Roboto|Open+Sans"));
        routes.put("https://site.test/x?family=Roboto%7COpen+Sans", page("Found"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":1}");

        assertTrue(out.contains("# Found"), "the link is followed, not silently dropped: " + out);
        assertEquals(2, routes.pageHits().size(), routes.pageHits().toString());
    }

    @Test
    void aMarkdownPagesLinkCarriesTheSameCharactersThroughTheSameParse() {
        // The markdown lane resolves each link against the page's own final URL rather than through
        // jsoup, so it is a second strict parse of the same page-supplied string.
        routes.put("https://site.test/", markdownPage("Home", "/x?a=b|c"), "text/markdown; charset=utf-8");
        routes.put("https://site.test/x?a=b%7Cc", page("Found"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":1}");

        assertTrue(out.contains("# Found"), "the markdown link is followed: " + out);
    }

    @Test
    void eachPageIsAttributedToItsSourceUrl() {
        routes.put("https://site.test/", page("Home", "/a"));
        routes.put("https://site.test/a", page("A"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":1}");

        assertTrue(out.contains("## https://site.test/"));
        assertTrue(out.contains("## https://site.test/a"));
    }

    @Test
    void nonHtmlPagesYieldNoLinksToFollow() {
        routes.put("https://site.test/", "{\"a\":1}", "application/json");
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":2}");

        assertEquals(1, routes.pageHits().size());
        assertTrue(out.contains("{\"a\":1}"), "JSON passes through unchanged");
    }

    @Test
    void aRefusedPageReachesTheClassifierWithItsBody() {
        // The harness scores this path as its own lane, so a crawl's refusals must carry what rung 1's do.
        routes.refuse("https://site.test/gated", 403,
                "<script>window._cf_chl_opt={cvId: '3',cType: 'interactive'};</script>",
                "cf-mitigated", "challenge");

        var obs = new WebScrapeTool().fetchSingle("https://site.test/gated");

        assertEquals(403, obs.status());
        assertEquals("challenge", obs.header("cf-mitigated"));
        assertEquals(ScrapeReason.TURNSTILE, BlockClassifier.classify(obs));
    }

    /** Serves canned responses keyed by URL; records every URL actually requested. */
    static final class RouteInterceptor implements Interceptor {
        private final Map<String, String> bodies = new HashMap<>();
        private final Map<String, String> types = new HashMap<>();
        private final Map<String, IOException> failures = new HashMap<>();
        private final Map<String, Refusal> refusals = new HashMap<>();

        record Refusal(int code, String body, List<String> headers) {}
        // Written from the crawl's fetch workers, several at once.
        final List<String> hits = new CopyOnWriteArrayList<>();
        private final Map<String, Hold> holds = new ConcurrentHashMap<>();

        /** A request held on arrival until the test releases it. */
        record Hold(CountDownLatch arrived, CountDownLatch release) {}

        Hold hold(String url) {
            var hold = new Hold(new CountDownLatch(1), new CountDownLatch(1));
            holds.put(url, hold);
            return hold;
        }

        /** Hits with robots.txt filtered out. RobotsCache is a process-global cache, so
         *  whether a given test observes that fetch depends on which test ran first —
         *  asserting on raw hits would make frontier tests order-dependent. */
        List<String> pageHits() {
            return hits.stream().filter(u -> !u.endsWith("/robots.txt")).toList();
        }

        void put(String url, String body) { put(url, body, "text/html; charset=utf-8"); }

        void put(String url, String body, String contentType) {
            bodies.put(url, body);
            types.put(url, contentType);
        }

        void fail(String url, IOException e) { failures.put(url, e); }

        void refuse(String url, int code, String body, String... headers) {
            refusals.put(url, new Refusal(code, body, List.of(headers)));
        }

        @Override
        public Response intercept(Chain chain) throws IOException {
            var url = chain.request().url().toString();
            hits.add(url);
            var hold = holds.remove(url);
            if (hold != null) {
                hold.arrived().countDown();
                try {
                    hold.release().await(4, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            var failure = failures.get(url);
            if (failure != null) {
                throw failure;
            }
            var refusal = refusals.get(url);
            if (refusal != null) {
                var refused = new Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(refusal.code())
                        .message("Refused")
                        .body(ResponseBody.create(refusal.body(), MediaType.parse("text/html")));
                for (int i = 0; i < refusal.headers().size(); i += 2) {
                    refused.addHeader(refusal.headers().get(i), refusal.headers().get(i + 1));
                }
                return refused.build();
            }
            var body = bodies.get(url);
            if (body == null) {
                throw new IOException("no route for " + url);
            }
            var type = types.get(url);
            return new Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .addHeader("Content-Type", type)
                    .body(ResponseBody.create(body, MediaType.parse(type)))
                    .build();
        }
    }

    // Output formats, extraction and saving (JCLAW-1271)

    private static String errorCode(ToolRegistry.ToolResult result) {
        return JsonParser.parseString(Objects.requireNonNull(result.structuredJson()))
                .getAsJsonObject().getAsJsonObject("error").get("code").getAsString();
    }

    @Test
    void jsonFormatIsOneObjectWithARecordPerPage() {
        routes.put("https://site.test/", page("Home", "/a"));
        routes.put("https://site.test/a", page("A"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":1,\"format\":\"json\"}");

        var root = JsonParser.parseString(out).getAsJsonObject();
        assertTrue(root.get("summary").getAsString().startsWith("Scraped 2 pages"), out);
        var pages = root.getAsJsonArray("pages");
        assertEquals(2, pages.size());
        assertEquals("https://site.test/", pages.get(0).getAsJsonObject().get("url").getAsString());
        assertTrue(pages.get(1).getAsJsonObject().get("content").getAsString().contains("# A"), out);
    }

    @Test
    void extractCollectsTheFieldsFromEveryPageWithoutTheirContent() {
        routes.put("https://site.test/", page("Home", "/a"));
        routes.put("https://site.test/a", page("A"));
        var out = scrape("""
                {"url": "https://site.test/", "maxDepth": 1, "extract": {"title": "title"}}""");

        var pages = JsonParser.parseString(out).getAsJsonObject().getAsJsonArray("pages");
        assertEquals("[\"Home\"]", pages.get(0).getAsJsonObject().getAsJsonObject("fields").get("title").toString());
        assertEquals("[\"A\"]", pages.get(1).getAsJsonObject().getAsJsonObject("fields").get("title").toString());
        assertFalse(out.contains("widgets and how they combine"), "extract replaces the page content: " + out);
    }

    @Test
    void textFormatReadsWithoutMarkup() {
        routes.put("https://site.test/", page("Home"));
        var out = scrape("{\"url\":\"https://site.test/\",\"maxDepth\":0,\"format\":\"text\"}");

        assertTrue(out.contains("=== https://site.test/ ==="), out);
        assertFalse(out.contains("# Home"), "no Markdown heading: " + out);
        assertTrue(out.contains("widgets and how they combine"), out);
    }

    @Test
    void aBadArgumentIsRefusedBeforeTheCrawlStarts() {
        routes.put("https://site.test/", page("Home"));
        var result = new WebScrapeTool().executeRich(
                "{\"url\":\"https://site.test/\",\"format\":\"html\"}", (Agent) null);

        assertEquals("web_bad_argument", errorCode(result));
        assertTrue(routes.pageHits().isEmpty(), "nothing may be fetched for a refused call");
    }

    @Test
    void saveWritesTheCrawlToTheWorkspaceAndReturnsOnlyTheSummary() throws Exception {
        routes.put("https://site.test/", page("Home", "/a"));
        routes.put("https://site.test/a", page("A"));
        var name = "scrapesave" + (System.nanoTime() % 1_000_000);
        var agent = AgentService.create(name, "openrouter", "gpt-4.1");
        try {
            var out = new WebScrapeTool().execute("""
                    {"url": "https://site.test/", "maxDepth": 1, "format": "json", "save": true}""", agent);

            var saved = Pattern.compile("workspace file '([^']+\\.jsonl)'").matcher(out);
            assertTrue(saved.find(), out);
            assertFalse(out.contains("widgets and how they combine"), "the content goes to the file: " + out);
            var lines = Files.readAllLines(AgentService.workspacePath(name).resolve(saved.group(1)));
            assertEquals(2, lines.size(), "one JSON record per page");
            assertEquals("https://site.test/a",
                    JsonParser.parseString(lines.get(1)).getAsJsonObject().get("url").getAsString());
        } finally {
            AgentService.delete(agent);
            deleteTree(AgentService.workspacePath(name));
        }
    }

    @Test
    void aSavedCrawlIsNamedForItsFormat() throws Exception {
        routes.put("https://site.test/", page("Home"));
        var name = "scrapeext" + (System.nanoTime() % 1_000_000);
        var agent = AgentService.create(name, "openrouter", "gpt-4.1");
        try {
            for (var format : List.of("markdown", "text")) {
                var out = new WebScrapeTool().execute("""
                        {"url": "https://site.test/", "maxDepth": 0, "format": "%s", "save": true}""".formatted(format),
                        agent);
                var expected = format.equals("text") ? "txt" : "md";
                assertTrue(Pattern.compile("workspace file '[^']+\\." + expected + "'").matcher(out).find(),
                        format + ": " + out);
            }
        } finally {
            AgentService.delete(agent);
            deleteTree(AgentService.workspacePath(name));
        }
    }

    @Test
    void aSectionHeadingNamesTheRungOnlyWhenItWasNotPlain() {
        assertEquals("\n\n=== https://site.test/ ===",
                WebScrapeTool.sectionHeading(ScrapeOutput.Format.TEXT, "https://site.test/", ScrapeRung.PLAIN));
        assertEquals("\n\n=== https://site.test/ (via BROWSER) ===",
                WebScrapeTool.sectionHeading(ScrapeOutput.Format.TEXT, "https://site.test/", ScrapeRung.BROWSER));
        assertEquals("\n\n---\n\n## https://site.test/",
                WebScrapeTool.sectionHeading(ScrapeOutput.Format.MARKDOWN, "https://site.test/", ScrapeRung.PLAIN));
        assertEquals("\n\n---\n\n## https://site.test/ _(via IMPERSONATE)_",
                WebScrapeTool.sectionHeading(ScrapeOutput.Format.MARKDOWN, "https://site.test/", ScrapeRung.IMPERSONATE));
        assertEquals("\n\n---\n\n## https://site.test/ _(via PROVIDER)_",
                WebScrapeTool.sectionHeading(ScrapeOutput.Format.JSON, "https://site.test/", ScrapeRung.PROVIDER));
    }

    // Background jobs (JCLAW-1272)

    @Test
    void backgroundAnswersWithinTheCallAndTheCrawlRunsAfterIt() throws Exception {
        routes.put("https://site.test/", page("Home", "/a"));
        routes.put("https://site.test/a", page("A"));
        var name = "scrapebg" + (System.nanoTime() % 1_000_000);
        var agent = SeparateTx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
        try {
            // Off the test's own transaction, as a tool call runs: the job starts once its row commits.
            var result = SeparateTx.run(() -> new WebScrapeTool().executeRich(
                    "{\"url\": \"https://site.test/\", \"maxDepth\": 1, \"background\": true}", agent));

            assertTrue(result.text().startsWith("Started background scrape job"), result.text());
            var id = JsonParser.parseString(Objects.requireNonNull(result.structuredJson())).getAsJsonObject()
                    .getAsJsonObject("scrapeJob").get("id").getAsLong();
            assertEquals(ScrapeJob.State.SUCCEEDED, awaitTerminal(id));
            assertEquals(2, (int) SeparateTx.run(() -> ((ScrapeJob) ScrapeJob.findById(id)).pagesFetched));
            var folder = AgentService.workspacePath(name).resolve("scrapes/%d/v1".formatted(id));
            assertTrue(Files.readString(folder.resolve("0002.md")).contains("# A"));
            assertTrue(Files.readString(folder.resolve("combined.md")).contains("## https://site.test/a"));
        } finally {
            SeparateTx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                return null;
            });
            deleteTree(AgentService.workspacePath(name));
        }
    }

    @Test
    void backgroundRefusesABadArgumentAsAnInlineCallDoesAndStartsNothing() {
        var name = "scrapebgbad" + (System.nanoTime() % 1_000_000);
        var agent = SeparateTx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
        try {
            var badSelector = SeparateTx.run(() -> new WebScrapeTool().executeRich(
                    "{\"url\": \"https://site.test/\", \"background\": true, \"extract\": {\"x\": \"div[[\"}}", agent));
            var badMinutes = SeparateTx.run(() -> new WebScrapeTool().executeRich(
                    "{\"url\": \"https://site.test/\", \"background\": true, \"maxMinutes\": \"soon\"}", agent));

            assertEquals("web_bad_argument", errorCode(badSelector));
            assertEquals("web_bad_argument", errorCode(badMinutes));
            assertTrue(badMinutes.text().contains("maxMinutes"), badMinutes.text());
            assertEquals(0L, (long) SeparateTx.run(() -> ScrapeJob.count("agent.id = ?1", agent.id)));
            assertTrue(routes.pageHits().isEmpty(), "nothing may be fetched for a refused call");
        } finally {
            SeparateTx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                return null;
            });
        }
    }

    @Test
    void aPausedBackgroundCrawlResumesWithoutReadingAPageTwice() throws Exception {
        var held = twoLevelSite();
        var name = "scrapebgpause" + (System.nanoTime() % 1_000_000);
        var agent = SeparateTx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
        try {
            var id = startBackground(agent);
            assertTrue(held.arrived().await(10, TimeUnit.SECONDS), "the crawl reaches the held page");
            assertEquals(ScrapeJobService.PauseResult.PAUSING, SeparateTx.run(() -> ScrapeJobService.pause(id)));
            held.release().countDown();

            assertEquals(ScrapeJob.State.PAUSED, awaitJob(id, ScrapeJob.State.PAUSED));
            int beforeResume = SeparateTx.run(() -> ((ScrapeJob) ScrapeJob.findById(id)).pagesRead);
            assertTrue(beforeResume < 13, "the pause stopped it partway, after " + beforeResume + " pages");

            assertEquals(ScrapeJobService.ResumeResult.RESUMED, SeparateTx.run(() -> ScrapeJobService.resume(id)));
            assertEquals(ScrapeJob.State.SUCCEEDED, awaitJob(id, ScrapeJob.State.SUCCEEDED));
            assertEveryPageReadOnce(id);
        } finally {
            SeparateTx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                return null;
            });
            deleteTree(AgentService.workspacePath(name));
        }
    }

    @Test
    void aBackgroundCrawlLeftRunningByAStoppedAppContinuesWithoutReadingAPageTwice() throws Exception {
        var held = twoLevelSite();
        var name = "scrapebgrestart" + (System.nanoTime() % 1_000_000);
        var agent = SeparateTx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
        try {
            var id = startBackground(agent);
            assertTrue(held.arrived().await(10, TimeUnit.SECONDS), "the crawl reaches the held page");
            SeparateTx.run(() -> ScrapeJobService.pause(id));
            held.release().countDown();
            awaitJob(id, ScrapeJob.State.PAUSED);
            // What a stopped app leaves behind: the row says RUNNING and no thread is running it.
            SeparateTx.run(() -> {
                ScrapeJob job = ScrapeJob.findById(id);
                job.state = ScrapeJob.State.RUNNING;
                job.save();
                return null;
            });

            SeparateTx.run(() -> {
                ScrapeJobService.tickOnce();
                return null;
            });
            assertEquals(ScrapeJob.State.SUCCEEDED, awaitJob(id, ScrapeJob.State.SUCCEEDED));
            assertEveryPageReadOnce(id);
        } finally {
            SeparateTx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                return null;
            });
            deleteTree(AgentService.workspacePath(name));
        }
    }

    @Test
    void aBackgroundJobRecordsWhetherItsChatsTurnWasTheOwners() throws Exception {
        var held = twoLevelSite();
        var name = "scrapeowned" + (System.nanoTime() % 1_000_000);
        var agent = SeparateTx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
        var jobs = new ArrayList<Long>();
        try {
            var ownersDm = SeparateTx.run(() -> ConversationService.create(agent, "telegram", "5151").id);
            var guestsDm = SeparateTx.run(() -> ConversationService.create(agent, "telegram", "6262").id);
            var json = "{\"url\": \"https://site.test/\", \"maxDepth\": 2, \"background\": true}";
            jobs.add(jobId(call(true, ownersDm, json, agent)));
            // Of an address of its own, which the crawl waits at too: the owner's is not a guest's to run.
            jobs.add(jobId(call(false, guestsDm, json.replace("https://site.test/", "https://site.test/p3"), agent)));

            assertEquals(List.of(true, false), SeparateTx.run(() -> jobs.stream()
                            .map(id -> ((ScrapeJob) ScrapeJob.findById(id)).ownerInitiated).toList()),
                    "[the owner's job from their DM, a guest's from theirs]: what each completion turn runs as");
        } finally {
            // Paused before the held page lets go, so no job ends and wakes a turn in a chat being deleted.
            for (var id : jobs) SeparateTx.run(() -> ScrapeJobService.pause(id));
            held.release().countDown();
            for (var id : jobs) awaitJob(id, ScrapeJob.State.PAUSED);
            SeparateTx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                return null;
            });
            deleteTree(AgentService.workspacePath(name));
        }
    }

    @Test
    void askingAgainForAnAddressTheAgentHasAddsNoRow() throws Exception {
        routes.put("https://site.test/", page("Home"));
        routes.put("http://www.site.test/", page("Home again"));
        var name = "scrapebgagain" + (System.nanoTime() % 1_000_000);
        var agent = SeparateTx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
        try {
            var json = "{\"url\": \"https://site.test/\", \"maxDepth\": 0, \"background\": true}";
            var first = jobId(call(true, null, json, agent));
            assertEquals(ScrapeJob.State.SUCCEEDED, awaitTerminal(first));
            var second = call(true, null, "{\"url\": \"http://WWW.site.test\", \"maxDepth\": 0, \"maxPages\": 3, "
                    + "\"maxMinutes\": 2, \"background\": true}", agent);

            assertEquals(("Started background scrape job %1$d again for http://WWW.site.test (up to 3 pages, depth 0, "
                    + "2 minutes). This agent already had that scrape, so it reads the site afresh as version 2. Until it "
                    + "finishes, version 1 in the workspace folder 'scrapes/%1$d/v1' stays the latest. It keeps running "
                    + "after this turn. Each page is written to the workspace folder 'scrapes/%1$d/v2' as it is read, and "
                    + "every page is combined in 'scrapes/%1$d/v2/combined.md' when the job ends. No conversation will be "
                    + "told when it finishes; read the folder later.").formatted(first), second.text());
            assertEquals("{\"scrapeJob\":{\"id\":%1$d,\"url\":\"http://WWW.site.test\",\"folder\":\"scrapes/%1$d/v2\","
                    .formatted(first) + "\"version\":2}}", second.structuredJson());
            assertEquals(ScrapeJob.State.SUCCEEDED, awaitTerminal(first));
            assertEquals(1L, (long) SeparateTx.run(() -> ScrapeJob.count("agent.id = ?1", agent.id)));
            var folder = AgentService.workspacePath(name).resolve("scrapes/" + first);
            assertTrue(Files.readString(folder.resolve("v1/0001.md")).contains("# Home"));
            assertTrue(Files.readString(folder.resolve("v2/0001.md")).contains("# Home again"));
            assertEquals(2, (int) SeparateTx.run(() -> ScrapeVersions.latest(first).number));
        } finally {
            SeparateTx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                return null;
            });
            deleteTree(AgentService.workspacePath(name));
        }
    }

    @Test
    void askingForAnAddressWhoseNextRunHasNotEndedAlsoNamesTheLatestVersion() throws Exception {
        routes.put("https://site.test/", page("Home"));
        var name = "scrapebglatest" + (System.nanoTime() % 1_000_000);
        var agent = SeparateTx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
        try {
            var json = "{\"url\": \"https://site.test/\", \"maxDepth\": 0, \"background\": true}";
            var id = jobId(call(true, null, json, agent));
            assertEquals(ScrapeJob.State.SUCCEEDED, awaitTerminal(id));
            SeparateTx.run(() -> {
                ScrapeJob job = ScrapeJob.findById(id);
                job.runNumber = 2;
                job.folder = "scrapes/%d/v2".formatted(id);
                job.pagesRead = 0;
                job.state = ScrapeJob.State.INTERRUPTED;
                return job.save();
            });

            assertEquals(("Nothing was started: this agent already has background scrape job %1$d for https://site.test/, "
                    + "which was interrupted and goes on once it is resumed, with 0 pages read so far. Its pages are in the "
                    + "workspace folder 'scrapes/%1$d/v2'. Until it finishes, version 1 in the workspace folder "
                    + "'scrapes/%1$d/v1' stays the latest. No conversation will be told when it finishes; read the folder "
                    + "later.").formatted(id), call(true, null, json, agent).text());
        } finally {
            SeparateTx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                return null;
            });
            deleteTree(AgentService.workspacePath(name));
        }
    }

    @Test
    void askingForAnAddressWhoseJobHasNotEndedPointsToIt() throws Exception {
        var held = twoLevelSite();
        var name = "scrapebglive" + (System.nanoTime() % 1_000_000);
        var agent = SeparateTx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
        var id = new AtomicLong();
        try {
            var chat = SeparateTx.run(() -> ConversationService.create(agent, "web", "u-" + name).id);
            var elsewhere = SeparateTx.run(() -> ConversationService.create(agent, "web", "u2-" + name).id);
            // Only the page it is held at, so what it has read does not change under the test.
            var json = "{\"url\": \"https://site.test/p3\", \"background\": true}";
            id.set(jobId(call(true, chat, json, agent)));
            assertTrue(held.arrived().await(10, TimeUnit.SECONDS), "the crawl reaches the held page");

            var head = ("Nothing was started: this agent already has background scrape job %1$d for "
                    + "https://site.test/p3, which is %2$s, with 0 pages read so far. Its pages are in the workspace folder "
                    + "'scrapes/%1$d/v1'. ");
            var fromTheSameChat = call(true, chat, json, agent);
            assertEquals(head.formatted(id.get(), "running") + "A message in this conversation will say when it finishes, "
                    + "so do not start it again or check on it.", fromTheSameChat.text());
            assertEquals(id.get(), jobId(fromTheSameChat));
            assertEquals(head.formatted(id.get(), "running") + "This conversation will not be told when it finishes; read "
                    + "the folder later.", call(true, elsewhere, json, agent).text());

            SeparateTx.run(() -> ScrapeJobService.pause(id.get()));
            held.release().countDown();
            awaitJob(id.get(), ScrapeJob.State.PAUSED);
            assertTrue(call(true, chat, json, agent).text().contains("which is paused and goes on once it is resumed, "));
            assertEquals(1L, (long) SeparateTx.run(() -> ScrapeJob.count("agent.id = ?1", agent.id)));
        } finally {
            // Paused before the held page lets go, so no job ends and wakes a turn in a chat being deleted.
            SeparateTx.run(() -> ScrapeJobService.pause(id.get()));
            held.release().countDown();
            awaitJob(id.get(), ScrapeJob.State.PAUSED);
            SeparateTx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                return null;
            });
            deleteTree(AgentService.workspacePath(name));
        }
    }

    @Test
    void aGuestRunsAgainOnlyAJobAGuestAskedForInThatChat() throws Exception {
        var held = twoLevelSite();
        var name = "scrapebgguest" + (System.nanoTime() % 1_000_000);
        var agent = SeparateTx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
        var guests = new AtomicLong();
        try {
            var chat = SeparateTx.run(() -> ConversationService.create(agent, "telegram", "6262").id);
            var json = "{\"url\": \"https://site.test/\", \"maxDepth\": 0, \"background\": true}";
            var owners = jobId(call(true, null, json, agent));
            awaitTerminal(owners);

            var refused = call(false, chat, json, agent);

            assertEquals("web_bad_argument", errorCode(refused));
            assertTrue(refused.text().contains("this agent already has a background scrape of that address, and only the "
                    + "operator or the binding's owner can run it again; leave background out to read the address in this "
                    + "turn"), refused.text());
            assertFalse(refused.text().contains("scrapes/"), "where the owner's pages are is not a guest's to know");
            assertEquals(1, (int) SeparateTx.run(() -> ScrapeJob.<ScrapeJob>findById(owners).runNumber));

            guests.set(SeparateTx.run(() -> {
                var job = new ScrapeJob();
                job.agent = Agent.findById(agent.id);
                job.conversation = Conversation.findById(chat);
                job.url = "https://site.test/p3";
                job.options = "{\"url\":\"https://site.test/p3\"}";
                job.state = ScrapeJob.State.FAILED;
                return job.<ScrapeJob>save().id;
            }));
            var again = call(false, chat, json.replace("https://site.test/", "https://site.test/p3"), agent);
            assertEquals(guests.get(), jobId(again));
            assertEquals(List.of(2, false), SeparateTx.run(() -> {
                ScrapeJob job = ScrapeJob.findById(guests.get());
                return List.of(job.runNumber, job.ownerInitiated);
            }));
        } finally {
            // Paused before the held page lets go, so the job does not end and wake a turn in a chat being deleted.
            SeparateTx.run(() -> ScrapeJobService.pause(guests.get()));
            held.release().countDown();
            awaitJob(guests.get(), ScrapeJob.State.PAUSED);
            SeparateTx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                return null;
            });
            deleteTree(AgentService.workspacePath(name));
        }
    }

    private static Long jobId(ToolRegistry.ToolResult result) {
        return JsonParser.parseString(Objects.requireNonNull(result.structuredJson(), result.text())).getAsJsonObject()
                .getAsJsonObject("scrapeJob").get("id").getAsLong();
    }

    /** A seed linking six pages, each linking one more: thirteen pages over two levels, one of them held. */
    private RouteInterceptor.Hold twoLevelSite() {
        var hrefs = new String[6];
        IntStream.rangeClosed(1, 6).forEach(i -> {
            hrefs[i - 1] = "/p" + i;
            routes.put("https://site.test/p" + i, page("P" + i, "/q" + i));
            routes.put("https://site.test/q" + i, page("Q" + i));
        });
        routes.put("https://site.test/", page("Home", hrefs));
        return routes.hold("https://site.test/p3");
    }

    private static Long startBackground(Agent agent) {
        var result = SeparateTx.run(() -> new WebScrapeTool().executeRich(
                "{\"url\": \"https://site.test/\", \"maxDepth\": 2, \"background\": true}", agent));
        return jobId(result);
    }

    private static ScrapeJob.State awaitJob(Long id, ScrapeJob.State wanted) {
        return AwaitFixture.await().atMost(Duration.ofSeconds(20))
                .until(() -> jobState(id), state -> state == wanted || state.terminal());
    }

    private static ScrapeJob.State awaitTerminal(Long id) {
        return AwaitFixture.await().atMost(Duration.ofSeconds(20)).until(() -> jobState(id), ScrapeJob.State::terminal);
    }

    private static ScrapeJob.State jobState(Long id) {
        return SeparateTx.run(() -> ((ScrapeJob) ScrapeJob.findById(id)).state);
    }

    /** Every page of the site recorded once and requested once, across both runs. */
    private void assertEveryPageReadOnce(Long id) {
        List<String> requested = SeparateTx.run(() -> {
            List<ScrapeJobPage> rows = ScrapeJobPage.find("job.id = ?1", id).fetch();
            return rows.stream().map(p -> p.requestedUrl).toList();
        });
        assertEquals(13, requested.size(), requested.toString());
        assertEquals(13, requested.stream().distinct().count(), "no page is recorded twice: " + requested);
        for (var url : requested) {
            assertEquals(1, routes.pageHits().stream().filter(url::equals).count(), url + " was fetched once");
        }
    }

    // A job's DataImpulse plan (JCLAW-1335)

    private static final String MOBILE = "\"proxy\": {\"provider\": \"dataimpulse\", \"plan\": \"mobile\"}";

    private void savePlans(String... plans) {
        for (var plan : DataImpulsePlans.PLANS.keySet()) {
            config.delete(DataImpulsePlans.loginKey(plan));
            config.delete(DataImpulsePlans.passwordKey(plan));
        }
        for (var plan : plans) {
            config.set(DataImpulsePlans.loginKey(plan), plan + "-login");
            config.set(DataImpulsePlans.passwordKey(plan), plan + "-pass");
        }
    }

    /** A tool call on its own thread, as a turn makes it, with the turn's sender and conversation bound. */
    private static ToolRegistry.ToolResult call(boolean ownerInitiated, @Nullable Long conversationId, String json,
                                                @Nullable Agent agent) {
        return SeparateTx.run(() -> OwnerTagFixture.onTurn(ownerInitiated, conversationId,
                () -> ToolContext.withConversation(conversationId, () -> new WebScrapeTool().executeRich(json, agent))));
    }

    @Test
    void aPlanOutsideABackgroundJobIsRefusedAndNothingIsFetched() {
        routes.put("https://site.test/", page("Home"));
        savePlans("mobile");
        for (var json : List.of("{\"url\": \"https://site.test/\", " + MOBILE + "}",
                "{\"url\": \"https://site.test/\", \"background\": false, " + MOBILE + "}")) {
            var result = call(true, null, json, null);
            assertEquals("web_bad_argument", errorCode(result));
            assertTrue(result.text().contains("the proxy choice applies to background jobs"), result.text());
        }
        assertTrue(routes.pageHits().isEmpty(), routes.pageHits().toString());
        // The nearby input that must still pass: an in-turn scrape with no proxy.
        assertTrue(call(true, null, "{\"url\": \"https://site.test/\", \"maxDepth\": 0}", null)
                .text().contains("# Home"));
    }

    @Test
    void whoMayNameAPlanIsTheGatesAnswerNotTheArguments() {
        savePlans();
        var name = "scrapeplantrust" + (System.nanoTime() % 1_000_000);
        var agent = SeparateTx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
        try {
            var telegram = SeparateTx.run(() -> ConversationService.create(agent, "telegram", "group-1").id);
            var web = SeparateTx.run(() -> ConversationService.create(agent, "web", "u-" + name).id);
            var json = "{\"url\": \"https://site.test/\", \"background\": true, " + MOBILE + "}";

            for (var guest : List.of(call(false, telegram, json, agent), call(false, null, json, agent))) {
                assertEquals("web_bad_argument", errorCode(guest));
                assertTrue(guest.text().contains("only the operator or the binding's owner can choose a proxy plan"),
                        guest.text());
            }
            // Past the trust test, each stops at the credentials check instead, so no job is made either way.
            for (var trusted : List.of(call(true, telegram, json, agent), call(false, web, json, agent))) {
                assertTrue(trusted.text().contains("no DataImpulse plan has credentials saved"), trusted.text());
            }
            assertEquals(0L, (long) SeparateTx.run(() -> ScrapeJob.count("agent.id = ?1", agent.id)));
        } finally {
            SeparateTx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                return null;
            });
        }
    }

    @Test
    void aPlanWithoutCredentialsIsRefusedNamingThePlansThatHaveThem() {
        savePlans("mobile", "residential");
        config.delete(DataImpulsePlans.passwordKey("mobile"));
        var name = "scrapeplancreds" + (System.nanoTime() % 1_000_000);
        var agent = SeparateTx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
        try {
            var datacenter = call(true, null, "{\"url\": \"https://site.test/\", \"background\": true, "
                    + "\"proxy\": {\"provider\": \"dataimpulse\", \"plan\": \"datacenter\"}}", agent);
            var mobile = call(true, null, "{\"url\": \"https://site.test/\", \"background\": true, " + MOBILE + "}",
                    agent);
            var manual = call(true, null, "{\"url\": \"https://site.test/\", \"background\": true, "
                    + "\"proxy\": {\"provider\": \"manual\", \"plan\": \"mobile\"}}", agent);

            assertEquals("web_bad_argument", errorCode(datacenter));
            assertTrue(datacenter.text().contains("DataImpulse Datacenter plan has no saved login and password"),
                    datacenter.text());
            assertTrue(datacenter.text().contains("plans with credentials: residential"), datacenter.text());
            assertTrue(mobile.text().contains("DataImpulse Mobile plan has no saved login and password"),
                    "a login alone is not enough: " + mobile.text());
            assertEquals("web_bad_argument", errorCode(manual));
            assertEquals(0L, (long) SeparateTx.run(() -> ScrapeJob.count("agent.id = ?1", agent.id)));
        } finally {
            SeparateTx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                return null;
            });
        }
    }

    @Test
    void anOwnersJobGoesThroughItsPlanAndLeavesTheSwitchOff() throws Exception {
        routes.put("https://site.test/", page("Home"));
        savePlans("mobile");
        config.delete(WebScrapeSettings.PROXY_URL);
        config.set(WebScrapeSettings.PROXY_ENABLED, "false");
        var name = "scrapeplanowner" + (System.nanoTime() % 1_000_000);
        var agent = SeparateTx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
        try {
            var result = call(true, null,
                    "{\"url\": \"https://site.test/\", \"maxDepth\": 0, \"background\": true, " + MOBILE + "}", agent);

            assertTrue(result.text().startsWith("Started background scrape job"), result.text());
            assertTrue(result.text().contains("through the DataImpulse Mobile plan."), result.text());
            var id = JsonParser.parseString(Objects.requireNonNull(result.structuredJson())).getAsJsonObject()
                    .getAsJsonObject("scrapeJob").get("id").getAsLong();
            assertEquals("mobile", ScrapeJobRequest.fromJson(
                    SeparateTx.run(() -> ((ScrapeJob) ScrapeJob.findById(id)).options)).proxyPlan());
            assertEquals(ScrapeJob.State.SUCCEEDED, awaitTerminal(id));
            assertEquals(List.of(DataImpulsePlans.DEFAULT_GATEWAY + "#mobile"),
                    SeparateTx.run(() -> ((ScrapeJob) ScrapeJob.findById(id)).egressRoutes()));
            assertEquals("false", ConfigService.get(WebScrapeSettings.PROXY_ENABLED, ""));
        } finally {
            SeparateTx.run(() -> {
                AgentService.delete(Agent.findById(agent.id));
                return null;
            });
            deleteTree(AgentService.workspacePath(name));
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            for (var path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
