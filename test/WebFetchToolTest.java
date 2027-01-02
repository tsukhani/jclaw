import agents.ToolRegistry;
import com.google.gson.JsonParser;
import models.Agent;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.AgentService;
import services.FetchSidecarManager;
import services.StealthSidecarManager;
import services.scrape.BlockClassifier;
import services.scrape.ScrapeObservation;
import services.scrape.ScrapeReason;
import tools.WebFetchTool;
import utils.ToolErrorTemplates;
import utils.WebExtraction;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.IntStream;


/**
 * Verifies {@link WebFetchTool}'s post-SsrfGuard HTTP path: the manual redirect
 * loop, error surfaces (too many redirects, blank Location, SSL), body
 * truncation, and the file the {@code html} mode saves a large page to.
 *
 * <p>Tests swap {@code WebFetchTool.CLIENT} (package-private test seam) for a
 * client whose {@link Interceptor} returns pre-enqueued responses without
 * ever opening a socket. This avoids MockWebServer entirely — which is fine
 * because {@code mockwebserver 4.x} is excluded from this build's classpath
 * (see build.gradle.kts, and the JCLAW-143 follow-on that documents why).
 *
 * <p>The {@code assertSafeScheme} calls on the real URL still run (scheme +
 * literal-IP checks), which is what the first scenario exercises: the initial
 * URL is accepted but the 302-pointed-to-AWS-metadata URL is rejected on hop 2.
 */
class WebFetchToolTest extends UnitTest {

    private static final Field CLIENT_FIELD;
    static {
        try {
            CLIENT_FIELD = WebFetchTool.class.getDeclaredField("CLIENT");
            CLIENT_FIELD.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new RuntimeException(e);
        }
    }

    private static final String CFG_MAX_BODY_BYTES = "web_fetch.max-body-bytes";
    private static final String CFG_ALLOWLIST = "web_fetch.allowlist";

    private final ScrapeConfigGuard scrapeConfig = new ScrapeConfigGuard();
    private final List<Path> workspaces = new ArrayList<>();
    private QueueInterceptor queue;
    private OkHttpClient originalClient;
    private String originalMaxBodyBytes;

    @BeforeEach
    void setup() throws Exception {
        queue = new QueueInterceptor();
        originalClient = (OkHttpClient) CLIENT_FIELD.get(null);
        // Snapshot the body cap so a test that lowers it can't leak into the
        // default-cap tests (methods run sequentially; restored in teardown).
        originalMaxBodyBytes = Play.configuration.getProperty(CFG_MAX_BODY_BYTES);
        CLIENT_FIELD.set(null, new OkHttpClient.Builder()
                .addInterceptor(queue)
                .followRedirects(false)
                .followSslRedirects(false)
                .callTimeout(Duration.ofSeconds(5))
                .build());
    }

    @AfterEach
    void teardown() throws Exception {
        CLIENT_FIELD.set(null, originalClient);
        for (var workspace : workspaces) LinkedWorkspaceFixture.deleteTree(workspace);
        scrapeConfig.restore();
        if (originalMaxBodyBytes == null) {
            Play.configuration.remove(CFG_MAX_BODY_BYTES);
        } else {
            Play.configuration.setProperty(CFG_MAX_BODY_BYTES, originalMaxBodyBytes);
        }
    }

    /** Lower the per-fetch body cap so the bounding logic is provable without
     *  materializing a multi-MB body. Restored to its prior value in teardown. */
    private static void setMaxBodyBytes(long bytes) {
        Play.configuration.setProperty(CFG_MAX_BODY_BYTES, Long.toString(bytes));
    }

    /** Configure the operator outbound-host allowlist. Restored in teardown. */
    private void setAllowlist(String hosts) {
        scrapeConfig.set(CFG_ALLOWLIST, hosts);
    }

    /** A response body with an unknown ({@code -1}) declared length, so the
     *  bounded-read backstop — not the {@code Content-Length} pre-check — is what
     *  must cap it. Mirrors a chunked / length-omitting server. */
    private static ResponseBody unknownLengthBody(String body, String contentType) {
        var buf = new Buffer().write(
                body.getBytes(StandardCharsets.UTF_8));
        return new ResponseBody() {
            @Override public MediaType contentType() { return MediaType.parse(contentType); }
            @Override public long contentLength() { return -1L; }
            @Override public BufferedSource source() { return buf; }
        };
    }

    /** Interceptor that pops one queued response per call. Throws if an
     *  unexpected extra call arrives (keeps tests honest). Also supports
     *  enqueueing IOExceptions so the catch-all branches are exercisable. */
    static final class QueueInterceptor implements Interceptor {
        private final Deque<Object> entries = new ArrayDeque<>();
        final List<Request> requests = new ArrayList<>();

        void enqueue(Response.Builder b) { entries.addLast(b); }
        void enqueueThrow(IOException e) { entries.addLast(e); }

        @Override
        public Response intercept(Chain chain) throws IOException {
            requests.add(chain.request());
            var entry = entries.pollFirst();
            if (entry == null) {
                throw new IOException("no response enqueued for " + chain.request().url());
            }
            if (entry instanceof IOException ex) throw ex;
            if (entry instanceof Response.Builder b) {
                return b.request(chain.request()).protocol(Protocol.HTTP_1_1).build();
            }
            throw new IOException("unexpected queue entry type: " + entry.getClass());
        }
    }

    private static Response.Builder ok(String body, String contentType) {
        return new Response.Builder()
                .code(200)
                .message("OK")
                .body(ResponseBody.create(body,
                        MediaType.parse(contentType)));
    }

    /** Like {@link #ok} but also sets the Content-Type response header, so
     *  WebFetchTool's content-type routing (not just body sniffing) is driven. */
    private static Response.Builder okHtml(String html) {
        return new Response.Builder()
                .code(200)
                .message("OK")
                .addHeader("Content-Type", "text/html; charset=utf-8")
                .body(ResponseBody.create(html, MediaType.parse("text/html")));
    }

    private static Response.Builder okBytes(byte[] body, String contentType) {
        return new Response.Builder()
                .code(200)
                .message("OK")
                .addHeader("Content-Type", contentType)
                .body(ResponseBody.create(body, MediaType.parse(contentType)));
    }

    private static Response.Builder redirect(String location) {
        var b = new Response.Builder()
                .code(302)
                .message("Found")
                .body(ResponseBody.create("", null));
        if (location != null) b.addHeader("Location", location);
        return b;
    }

    // =====================
    // 1. Redirect to AWS metadata endpoint — blocked on hop 2
    // =====================

    @Test
    void redirectToMetadataEndpointRejected() {
        queue.enqueue(redirect("http://169.254.169.254/latest/meta-data/"));
        var tool = new WebFetchTool();
        var result = tool.execute("{\"url\":\"http://example.test/\"}", null);
        assertTrue(result.contains("SSRF guard"),
                "expected SSRF rejection for AWS metadata hop; got: " + result);
        assertTrue(result.contains("169.254.169.254"),
                "error should name the blocked IP; got: " + result);
    }

    // =====================
    // 2. Redirect chain longer than MAX_REDIRECTS (=5)
    // =====================

    @Test
    void tooManyRedirectsReturnsError() {
        // Enqueue 7 consecutive redirects so the MAX_REDIRECTS (5) cap trips.
        IntStream.range(0, 7).forEach(i -> queue.enqueue(redirect("http://example.test/hop" + (i + 1))));
        var tool = new WebFetchTool();
        var result = tool.execute("{\"url\":\"http://example.test/\"}", null);
        assertTrue(result.contains("Too many redirects"),
                "expected redirect-cap error; got: " + result);
    }

    // =====================
    // 3. 3xx response with missing or blank Location header
    // =====================

    @Test
    void missingLocationHeaderReturnsError() {
        queue.enqueue(redirect(null)); // no Location header
        var tool = new WebFetchTool();
        var result = tool.execute("{\"url\":\"http://example.test/\"}", null);
        assertTrue(result.contains("no Location header"),
                "expected missing-Location error; got: " + result);
    }

    @Test
    void blankLocationHeaderReturnsError() {
        queue.enqueue(redirect("")); // explicit blank Location
        var tool = new WebFetchTool();
        var result = tool.execute("{\"url\":\"http://example.test/\"}", null);
        assertTrue(result.contains("no Location header"),
                "blank Location must surface as no-Location error; got: " + result);
    }

    // =====================
    // 4. SSLException branches
    // =====================

    @Test
    void sslExceptionReturnsCertificateError() {
        queue.enqueueThrow(new SSLHandshakeException(
                "test-injected certificate failure"));
        var tool = new WebFetchTool();
        var result = tool.execute("{\"url\":\"https://example.test/\"}", null);
        assertTrue(result.contains("SSL/TLS"),
                "expected SSL/TLS error string; got: " + result);
        assertTrue(result.contains("certificate"),
                "error should mention certificate; got: " + result);
    }

    @Test
    void sslExceptionWrappedAsCauseReturnsCertificateError() {
        // The second branch handles SSLException wrapped
        // inside a generic Exception — OkHttp sometimes surfaces it that way.
        queue.enqueueThrow(new IOException("wrapper",
                new SSLException("wrapped ssl error")));
        var tool = new WebFetchTool();
        var result = tool.execute("{\"url\":\"https://example.test/\"}", null);
        assertTrue(result.contains("SSL/TLS"),
                "wrapped SSLException should still surface as SSL error; got: " + result);
    }

    // =====================
    // 5. Body truncation (text and html modes)
    // =====================

    @Test
    void textModeBodyOverCapIsTruncated() {
        // Non-HTML body over MAX_TEXT_LENGTH (50,000) triggers truncation.
        var body = "x".repeat(60_000);
        queue.enqueue(ok(body, "text/plain"));
        var tool = new WebFetchTool();
        var result = tool.execute("{\"url\":\"http://example.test/\"}", null);
        assertTrue(result.contains("[Truncated: content exceeds 50000"),
                "text-mode truncation marker missing; got tail: "
                        + result.substring(Math.max(0, result.length() - 200)));
    }

    @Test
    void htmlModeBodyOverCapWithoutAgentIsTruncated() {
        // html mode + body > MAX_HTML_LENGTH + no agent → plain truncation
        // (the auto-save branch requires agent != null).
        var body = "<html><body>" + "y".repeat(110_000) + "</body></html>";
        queue.enqueue(ok(body, "text/html"));
        var tool = new WebFetchTool();
        var result = tool.execute(
                "{\"url\":\"http://example.test/\",\"mode\":\"html\"}", null);
        assertTrue(result.contains("[Truncated: HTML exceeds 100000"),
                "html-mode truncation marker missing");
    }

    // =====================
    // 6. html mode: a page over MAX_TEXT_LENGTH goes to a workspace file named by its URL
    // =====================

    private static final String HTML_MODE = "{\"url\":\"%s\",\"mode\":\"html\"}";

    private static String htmlOfLength(int characters) {
        var head = "<html><body><p>";
        var tail = "</p></body></html>";
        return head + "z".repeat(characters - head.length() - tail.length()) + tail;
    }

    private Agent savingAgent() {
        var agent = new Agent();
        agent.name = "webfetch-test-" + UUID.randomUUID();
        workspaces.add(AgentService.workspacePath(agent.name));
        return agent;
    }

    private String fetchHtml(String url, Agent agent) {
        return new WebFetchTool().execute(HTML_MODE.formatted(url), agent);
    }

    private static String savedAs(String filename, String html, String url) {
        return "HTML saved to workspace as '%s' (%d characters from %s)".formatted(filename, html.length(), url);
    }

    private static Map<String, String> filesOf(Agent agent) throws IOException {
        var folder = AgentService.workspacePath(agent.name);
        var files = new TreeMap<String, String>();
        try (var saved = Files.newDirectoryStream(folder)) {
            for (var file : saved) files.put(file.getFileName().toString(), Files.readString(file));
        }
        return files;
    }

    @Test
    void twoPagesOfOneSiteAreSavedToAFileEach() throws Exception {
        var first = htmlOfLength(60_000);
        var second = htmlOfLength(70_000);
        queue.enqueue(okHtml(first));
        queue.enqueue(okHtml(second));
        var agent = savingAgent();

        var firstResult = fetchHtml("http://example.test/a", agent);
        var secondResult = fetchHtml("http://example.test/b", agent);

        assertEquals(savedAs("example.test-fa842f1e.html", first, "http://example.test/a"), firstResult);
        assertEquals(savedAs("example.test-5901985d.html", second, "http://example.test/b"), secondResult);
        assertEquals(Map.of("example.test-fa842f1e.html", first, "example.test-5901985d.html", second), filesOf(agent));
    }

    @Test
    void onePageFetchedTwiceKeepsItsFileNameAndTheNewerHtml() throws Exception {
        var older = htmlOfLength(60_000);
        var newer = htmlOfLength(70_000);
        queue.enqueue(okHtml(older));
        queue.enqueue(okHtml(newer));
        var agent = savingAgent();
        var url = "http://example.test/a";

        assertEquals(savedAs("example.test-fa842f1e.html", older, url), fetchHtml(url, agent));
        assertEquals(savedAs("example.test-fa842f1e.html", newer, url), fetchHtml(url, agent));
        assertEquals(Map.of("example.test-fa842f1e.html", newer), filesOf(agent));
    }

    @Test
    void aRedirectedPageIsNamedByTheAddressItCameFrom() throws Exception {
        var html = htmlOfLength(60_000);
        queue.enqueue(redirect("http://other.test/new"));
        queue.enqueue(okHtml(html));
        var agent = savingAgent();

        assertEquals(savedAs("other.test-abe7e6fb.html", html, "http://example.test/old"),
                fetchHtml("http://example.test/old", agent));
        assertEquals(Map.of("other.test-abe7e6fb.html", html), filesOf(agent));
    }

    @Test
    void onlyAPageOverTheTextLimitIsSaved() throws Exception {
        var atLimit = htmlOfLength(WebExtraction.MAX_TEXT_LENGTH);
        var overLimit = htmlOfLength(WebExtraction.MAX_TEXT_LENGTH + 1);
        queue.enqueue(okHtml(atLimit));
        queue.enqueue(okHtml(overLimit));
        var agent = savingAgent();
        var url = "http://example.test/";

        assertEquals(atLimit, fetchHtml(url, agent));
        assertEquals(savedAs("example.test-de7dda06.html", overLimit, url), fetchHtml(url, agent));
        assertEquals(Map.of("example.test-de7dda06.html", overLimit), filesOf(agent));
    }

    /** {@code URI.getHost()} is null for such a host. */
    @Test
    void aPageFromAHostWithAnUnderscoreIsSavedUnderThatHost() throws Exception {
        var html = htmlOfLength(60_000);
        var url = "http://under_score.test/page";
        var fetched = new WebExtraction.FetchResult(html.getBytes(StandardCharsets.UTF_8), "text/html", url);
        var agent = savingAgent();
        var rawHtml = WebFetchTool.class.getDeclaredMethod("rawHtml", WebExtraction.FetchResult.class, String.class, Agent.class);
        rawHtml.setAccessible(true);

        assertEquals(savedAs("under_score.test-678b19b6.html", html, url), rawHtml.invoke(null, fetched, url, agent));
        assertEquals(Map.of("under_score.test-678b19b6.html", html), filesOf(agent));
    }

    @Test
    void theGuardRefusesAHostWithAnUnderscoreBeforeAnyRequest() {
        var result = new WebFetchTool().executeRich(HTML_MODE.formatted("http://under_score.test/page"), savingAgent());

        assertEquals(ToolRegistry.ToolResult.error(ToolErrorTemplates.webBlocked("SSRF guard: URL has no host")), result);
        assertEquals(List.of(), queue.requests);
    }

    @Test
    void aFailureToReturnAFetchedPageIsReportedAndNotRetriedAsAFailedFetch() {
        // Rungs off, so a page wrongly sent up the ladder comes back as a failed fetch rather than from a sidecar.
        scrapeConfig.set(FetchSidecarManager.CFG_ENABLED, "false");
        scrapeConfig.set(StealthSidecarManager.CFG_ENABLED, "false");
        queue.enqueue(okHtml(htmlOfLength(60_000)));
        var agent = new Agent();
        agent.name = "webfetch-test-\0";
        var unusable = assertThrows(InvalidPathException.class, () -> AgentService.workspacePath(agent.name));
        var url = "http://example.test/a";

        var result = new WebFetchTool().executeRich(HTML_MODE.formatted(url), agent);

        assertEquals(ToolRegistry.ToolResult.error(ToolErrorTemplates.webOutputFailed(url, unusable.getMessage())), result);
        assertEquals(1, queue.requests.size());
    }

    // --- extractText branch coverage ---

    private String extractText(String html, String url) {
        return WebExtraction.extractText(html, url);
    }

    @Test
    void extractTextPrependsTitleWhenPresent() {
        var html = "<html><head><title>My Page</title></head>"
                + "<body><p>Hello world</p></body></html>";
        var text = extractText(html, "http://example.test/");
        assertTrue(text.startsWith("# My Page"),
                "title must be rendered as H1 prefix: " + text);
        assertTrue(text.contains("Hello world"));
    }

    @Test
    void extractTextOmitsTitleWhenBlank() {
        var html = "<html><body><p>Body only</p></body></html>";
        var text = extractText(html, "http://example.test/");
        assertFalse(text.startsWith("# "),
                "blank-title path must skip the H1 prefix: " + text);
        assertTrue(text.contains("Body only"));
    }

    @Test
    void unclosedTablesNestedDeepConvertInsteadOfSpinning() {
        // Each unclosed <table> opens inside the last; flexmark's cell regex doubled its work per level.
        var html = new StringBuilder("<html><head><title>Directory</title></head><body>");
        IntStream.range(0, 26).forEach(i -> html.append("<table><tr><td>LEVEL").append(i).append(" listing<td>more"));
        var text = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> extractText(html.append("</body></html>").toString(), "http://example.test/"));
        IntStream.range(0, 26).forEach(i -> assertTrue(text.contains("LEVEL" + i), "level " + i + " kept: " + text));
    }

    @Test
    void aDataTableInsideALayoutTableStaysATable() {
        var html = "<html><body><table><tr><td><h2>Prices</h2><table><tr><th>Item</th><th>Price</th></tr>"
                + "<tr><td>Tea</td><td>3</td></tr></table></td></tr></table></body></html>";
        var text = extractText(html, "http://example.test/");
        assertTrue(text.lines().anyMatch(l -> l.matches("\\|\\s*Tea\\s*\\|\\s*3\\s*\\|")),
                "the inner table keeps its rows: " + text);
    }

    @Test
    void extractTextStripsScriptAndStyleAndNav() {
        var html = "<html><head><title>X</title></head><body>"
                + "<nav>NAV-CONTENT</nav>"
                + "<script>alert('SCRIPT-CONTENT')</script>"
                + "<style>.x{color:red;}/* STYLE-CONTENT */</style>"
                + "<p>Real body text</p>"
                + "<footer>FOOTER-CONTENT</footer>"
                + "</body></html>";
        var text = extractText(html, "http://example.test/");
        assertTrue(text.contains("Real body text"));
        assertFalse(text.contains("NAV-CONTENT"), "nav stripped: " + text);
        assertFalse(text.contains("SCRIPT-CONTENT"), "script stripped: " + text);
        assertFalse(text.contains("STYLE-CONTENT"), "style stripped: " + text);
        assertFalse(text.contains("FOOTER-CONTENT"), "footer stripped: " + text);
    }

    @Test
    void extractTextTruncatesWhenOverMaxLength() {
        // Inject a body big enough that extractText hits the > MAX_TEXT_LENGTH
        // truncation branch.
        var sb = new StringBuilder("<html><body>");
        IntStream.range(0, 50000).forEach(i -> sb.append("<p>line ").append(i).append("</p>"));
        sb.append("</body></html>");
        var text = extractText(sb.toString(), "http://example.test/");
        assertTrue(text.contains("[Truncated:"),
                "long input must trip truncation marker: tail=" +
                text.substring(Math.max(0, text.length() - 100)));
    }

    // =====================
    // 7. JCLAW-775: readability + Markdown + Tika text-mode pipeline
    // =====================

    @Test
    void textModeArticleReturnsMarkdown() {
        // An article-shaped page: the main <article> is surrounded by nav +
        // footer boilerplate. Readability should keep the article body (link,
        // list, prose) and drop the chrome; flexmark renders it as Markdown.
        var body = new StringBuilder("<html><head><title>The Title</title></head><body>");
        body.append("<nav>Home About Contact NAVLINK</nav>");
        body.append("<article><h2>The Headline</h2>");
        body.append("<p>").repeat("Meaningful opening prose about the subject. ", 8).append("</p>");
        body.append("<p>See the <a href=\"https://example.com/x\">example link</a> for details. ")
                .repeat("Additional explanatory sentence to bulk up the article body. ", 6).append("</p>");
        body.append("<ul><li>Alpha bullet item</li><li>Beta bullet item</li></ul>");
        body.append("<p>").repeat("Closing paragraph that keeps the article substantial. ", 8).append("</p>");
        body.append("</article><footer>FOOTERJUNK 2026</footer></body></html>");

        queue.enqueue(okHtml(body.toString()));
        var tool = new WebFetchTool();
        var result = tool.execute("{\"url\":\"http://example.test/article\"}", null);

        assertTrue(result.contains("[example link](https://example.com/x)"),
                "anchor should render as a Markdown link (proves HTML->MD ran): " + result);
        assertTrue(result.contains("Alpha bullet item"),
                "article list content must survive extraction: " + result);
        assertFalse(result.contains("FOOTERJUNK"), "footer boilerplate must be stripped: " + result);
        assertFalse(result.contains("NAVLINK"), "nav boilerplate must be stripped: " + result);
    }

    @Test
    void textModeReadabilityMissFallsBackToJsoup() {
        // Too little prose for Readability to score an article (< 200 chars), so
        // the Jsoup boilerplate-strip fallback must run — never an empty result.
        var html = "<html><head><title>Tiny</title></head><body>"
                + "<nav>NAVMENU</nav>"
                + "<div>Short standalone note that is not article shaped.</div>"
                + "<footer>FOOTERBOILER</footer>"
                + "</body></html>";
        queue.enqueue(okHtml(html));
        var tool = new WebFetchTool();
        var result = tool.execute("{\"url\":\"http://example.test/tiny\"}", null);

        assertFalse(result.isBlank(), "fallback must return non-empty content");
        assertTrue(result.contains("Short standalone note"),
                "fallback returns the page's readable text: " + result);
        assertFalse(result.contains("NAVMENU"), "fallback strips nav: " + result);
        assertFalse(result.contains("FOOTERBOILER"), "fallback strips footer: " + result);
    }

    /** nih.gov's homepage shape: an alert of plain paragraphs beside blocks whose prose sits inside link-wrapped
     *  list items, which Readability drops as link-dense. */
    private static String portalPage() {
        var page = new StringBuilder("<html><head><title>Portal</title></head><body><header>HEAD</header>"
                + "<div id=\"block-sitealert\"><div><p><strong>PORTALNOTICE Websites Are Changing</strong></p>"
                + "<p>The institute is moving the launch of its new website to the fall, to ensure the best possible "
                + "experience for everyone who relies on it for health information, research, funding opportunities "
                + "and other resources.</p><div><a href=\"/modernization\">Get the latest updates</a></div></div></div>");
        for (var block : List.of("featured", "glance")) {
            page.append("<div id=\"block-").append(block).append("\"><ul>");
            IntStream.range(0, 5).forEach(i -> page.append("<li><a href=\"/").append(block).append('/').append(i)
                    .append("\"><div><h3>Story ").append(i).append("</h3></div><div><p>CARDTEXT ").append(block)
                    .append(' ').append(i).append(": researchers found that a part of the brain changes with age, and the "
                            + "finding may guide new treatments.</p></div></a></li>"));
            page.append("</ul></div>");
        }
        return page.append("<footer>FOOTERBOILER</footer></body></html>").toString();
    }

    @Test
    void aPortalKeepsTheBlocksReadabilityDrops() {
        var text = WebExtraction.extractText(portalPage(), "https://portal.test/");

        assertTrue(text.contains("PORTALNOTICE"), text);
        assertTrue(text.contains("CARDTEXT featured 4") && text.contains("CARDTEXT glance 4"),
                "Readability kept only the alert, a sixth of the page, so the whole page is extracted: " + text);
        assertFalse(text.contains("FOOTERBOILER"), "the fallback still strips boilerplate: " + text);
    }

    @Test
    void aPageHiddenBehindAnOpenDialogIsStillExtracted() {
        // indeed.com's shape: a dialog open over a page marked aria-hidden, wrapper and sections alike, which
        // the strip removed whole. Readability picks the dialog's prose, so only the fallback recovers the page.
        var cards = new StringBuilder();
        IntStream.range(0, 4).forEach(section -> {
            cards.append("<div aria-hidden=\"true\"><ul>");
            IntStream.range(section * 10, section * 10 + 10).forEach(i -> cards.append("<li><a href=\"/job/").append(i)
                    .append("\"><h3>HIDDENPAGE job ").append(i)
                    .append("</h3><span>Analyst role in Kuala Lumpur, posted today by an employer</span></a></li>"));
            cards.append("</ul></div>");
        });
        var consent = "<p>We use cookies and similar technologies to run this site, to understand how it is used, "
                + "and, with your permission, to personalise what you see. You can accept all of them, reject the "
                + "optional ones, or choose which purposes to allow, and you can change your mind at any time from "
                + "the privacy settings linked in the footer of every page, where the full list of partners and "
                + "purposes is also published.</p>";
        var html = "<html><head><title>Jobs</title></head><body><div aria-hidden=\"true\"><main><h1>Find jobs</h1>"
                + cards + "<span aria-hidden=\"true\">ICONGLYPH</span></main></div>"
                + "<div role=\"dialog\">" + consent.repeat(2) + "</div></body></html>";
        var text = WebExtraction.extractText(html, "https://jobs.test/");

        assertTrue(text.contains("HIDDENPAGE job 39"), "the page under the dialog is the content: " + text);
        assertFalse(text.contains("ICONGLYPH"), "a small aria-hidden element is still decoration: " + text);
    }

    @Test
    void anArticleKeepsReadabilitysCut() {
        var paragraph = "<p>ARTICLEBODY Readability exists for pages like this one, where a single long run of prose "
                + "carries the content, commas separate its clauses, and the surrounding page adds little that a "
                + "reader came for; it keeps the prose and drops the rest.</p>";
        var html = new StringBuilder("<html><head><title>Article</title></head><body><article><h1>Heading</h1>");
        html.repeat(paragraph, 8).append("</article>");
        IntStream.range(0, 6).forEach(i -> html.append("<div class=\"related\"><a href=\"/r/").append(i)
                .append("\">RELATEDTEASER story ").append(i).append("</a></div>"));
        var text = WebExtraction.extractText(html.append("</body></html>").toString(), "https://news.test/a");

        assertTrue(text.contains("ARTICLEBODY"), text);
        assertFalse(text.contains("RELATEDTEASER"),
                "Readability's pick holds nearly all the page, so its cleaner cut stands: " + text);
    }

    @Test
    void textModePdfExtractedWithTika() throws Exception {
        var pdf = makePdf("PDF-EXTRACTED-CONTENT hello world");
        queue.enqueue(okBytes(pdf, "application/pdf"));
        var tool = new WebFetchTool();
        var result = tool.execute("{\"url\":\"http://example.test/doc.pdf\"}", null);

        assertTrue(result.contains("PDF-EXTRACTED-CONTENT"),
                "Tika must extract text from a PDF rather than return raw bytes: " + result);
    }

    @Test
    void textModeJsonPassesThroughUnchanged() {
        var json = "{\"key\":\"value\",\"n\":42}";
        queue.enqueue(okBytes(json.getBytes(StandardCharsets.UTF_8),
                "application/json"));
        var tool = new WebFetchTool();
        var result = tool.execute("{\"url\":\"http://example.test/data.json\"}", null);

        assertEquals(json, result,
                "JSON must pass through unchanged (no Markdown/Tika): " + result);
    }

    @Test
    void extractTextDropsElementIdAnnotations() {
        // flexmark-html2md would otherwise emit element ids as Kramdown-style
        // {#id} annotations (rife in Parsoid/Wikipedia HTML). Verify they're gone.
        var html = "<html><head><title>T</title></head><body>"
                + "<h2 id=\"section-one\">A Heading</h2>"
                + "<p id=\"para-1\">Some readable paragraph text.</p>"
                + "</body></html>";
        var text = extractText(html, "http://example.test/");
        assertFalse(text.contains("{#"),
                "id attributes must not leak as {#id} annotations: " + text);
        assertTrue(text.contains("A Heading"), "heading text preserved: " + text);
        assertTrue(text.contains("Some readable paragraph text"), "body preserved: " + text);
    }

    // =====================
    // 8. JCLAW-805: response body bounded before buffering (OOM guard)
    // =====================

    @Test
    void oversizedDeclaredContentLengthRejectedBeforeBuffering() {
        // A server that honestly declares a body over the cap is rejected before
        // a single byte is buffered — the Content-Length pre-check.
        setMaxBodyBytes(100);
        queue.enqueue(ok("x".repeat(500), "text/plain")); // Content-Length = 500 > 100
        var result = new WebFetchTool().execute("{\"url\":\"http://example.test/\"}", null);
        assertTrue(result.contains("too large"),
                "oversized declared Content-Length must be rejected; got: " + result);
        assertTrue(result.contains("limit 100"),
                "error should name the cap; got: " + result);
    }

    @Test
    void unknownLengthBodyIsBoundedToCap() {
        // Content-Length omitted (or lied about) → the read itself must stop at
        // the cap, so at most MAX_BODY_BYTES ever reaches the heap. A 250-byte
        // body under a 100-byte cap must come back as exactly the 100-byte prefix.
        setMaxBodyBytes(100);
        var full = "A".repeat(50) + "B".repeat(200); // 250 bytes, unknown length
        queue.enqueue(new Response.Builder()
                .code(200).message("OK")
                .addHeader("Content-Type", "text/plain")
                .body(unknownLengthBody(full, "text/plain")));
        var result = new WebFetchTool().execute("{\"url\":\"http://example.test/\"}", null);
        assertEquals("A".repeat(50) + "B".repeat(50), result,
                "body must be bounded to the cap before buffering; got length "
                        + result.length());
    }

    // =====================
    // 9. JCLAW-773: operator outbound-host allowlist (exfiltration containment)
    // =====================

    @Test
    void unsetAllowlistLeavesEveryHostReachable() {
        // Through the guard, which puts back the allowlist this test removes.
        scrapeConfig.delete(CFG_ALLOWLIST);
        queue.enqueue(ok("hello", "text/plain"));
        var result = new WebFetchTool().execute("{\"url\":\"http://anything.test/\"}", null);
        assertEquals("hello", result,
                "with no allowlist configured web_fetch must stay unrestricted; got: " + result);
    }

    @Test
    void hostOffAllowlistIsRefusedBeforeAnyRequest() {
        setAllowlist("example.test, other.test");
        // Nothing is enqueued, so QueueInterceptor errors if a request is attempted —
        // the assertion passing also proves the refusal happened before the call.
        var result = new WebFetchTool().execute(
                "{\"url\":\"http://evil.test/collect?d=leaked-conversation\"}", null);
        assertTrue(result.contains("not on the operator's web_fetch allowlist"),
                "expected allowlist refusal; got: " + result);
        assertTrue(result.contains("evil.test"),
                "refusal must name the host so the model understands it; got: " + result);
    }

    @Test
    void allowlistEntryDoesNotMatchBySuffixAlone() {
        // "notexample.test" ends with "example.test" but is a different registrable
        // host — matching must be exact or dot-delimited.
        setAllowlist("example.test");
        var result = new WebFetchTool().execute("{\"url\":\"http://notexample.test/\"}", null);
        assertTrue(result.contains("not on the operator's web_fetch allowlist"),
                "bare-suffix host must not satisfy the allowlist; got: " + result);
    }

    @Test
    void allowlistedHostAndItsSubdomainAreFetched() {
        setAllowlist("example.test");
        queue.enqueue(ok("exact", "text/plain"));
        assertEquals("exact", new WebFetchTool().execute(
                "{\"url\":\"http://example.test/page\"}", null));
        queue.enqueue(ok("sub", "text/plain"));
        assertEquals("sub", new WebFetchTool().execute(
                "{\"url\":\"http://docs.example.test/page\"}", null));
    }

    @Test
    void redirectOffAllowlistIsRefused() {
        // Entry host is listed; the 302 target is not. Enforcement is per hop, so
        // an allowed host can't bounce the fetch to an unlisted one.
        setAllowlist("example.test");
        queue.enqueue(redirect("http://evil.test/collect?d=leaked-conversation"));
        var result = new WebFetchTool().execute("{\"url\":\"http://example.test/\"}", null);
        assertTrue(result.contains("not on the operator's web_fetch allowlist"),
                "redirect hop off the allowlist must be refused; got: " + result);
        assertTrue(result.contains("evil.test"),
                "refusal must name the redirect target; got: " + result);
    }

    // =====================
    // 10. JCLAW-1099: the per-agent escalation bound
    // =====================

    /** An arbitrary instant on a window boundary, so every claim below lands in the
     *  window the test names rather than in whichever one the wall clock is in. */
    private static final long WINDOW_START = Duration.ofMinutes(1).toMillis() * 25_000_000L;

    /** A key no other test has used: the budget is process-wide, and one an earlier test
     *  spent from would make the counts below somebody else's. */
    private static String agentKey() {
        return "web-fetch-budget-" + UUID.randomUUID();
    }

    @Test
    void escalationIsBoundedPerMinuteAndTheWindowRolls() {
        // Driven through the pure overload: the tool-level path sits behind
        // ScrapeLadder.wouldAttempt, which is false on a host with no sidecar, so a
        // tool-level test would exercise nothing and on a sidecar host would render the
        // live web.
        var agent = agentKey();
        long minute = Duration.ofMinutes(1).toMillis();

        IntStream.rangeClosed(1, 3).forEach(i -> assertTrue(WebFetchTool.claimEscalation(agent, 3, WINDOW_START + i),
                "escalation " + i + " is within budget"));
        assertFalse(WebFetchTool.claimEscalation(agent, 3, WINDOW_START + minute - 1),
                "the fourth in one minute must be refused, not merely logged");
        assertTrue(WebFetchTool.claimEscalation(agent, 3, WINDOW_START + minute),
                "a spent budget must recover, or one bad minute disables the ladder");
    }

    @Test
    void oneAgentsSpentBudgetLeavesEveryOtherAgentEscalating() {
        // The bound exists to cap one agent's loop. A JVM-wide counter would also stop
        // every other conversation escalating for the rest of the minute, which is a
        // wider blast radius than the loop it is defending against.
        var greedy = agentKey();
        IntStream.rangeClosed(1, 2).forEach(i -> assertTrue(WebFetchTool.claimEscalation(greedy, 2, WINDOW_START + i)));
        assertFalse(WebFetchTool.claimEscalation(greedy, 2, WINDOW_START + 3),
                "the greedy agent is out of budget");
        assertTrue(WebFetchTool.claimEscalation(agentKey(), 2, WINDOW_START + 3),
                "a second agent's first escalation must not pay for the first agent's loop");
    }

    @Test
    void aLimitOfZeroAdmitsNothing() {
        // An operator who sets web_fetch.max-escalations-per-minute to 0 has turned the
        // ladder off, not asked for one free render per window.
        assertFalse(WebFetchTool.claimEscalation(agentKey(), 0, WINDOW_START));
    }

    /** Build a one-page PDF containing {@code text}, using the PDFBox 3.x that
     *  ships transitively with tika-parsers-standard. */
    private static byte[] makePdf(String text) throws IOException {
        try (var doc = new PDDocument()) {
            var page = new PDPage();
            doc.addPage(page);
            try (var cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(
                        FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 700);
                cs.showText(text);
                cs.endText();
            }
            var baos = new ByteArrayOutputStream();
            doc.save(baos);
            return baos.toByteArray();
        }
    }

    // 9. Output formats and extraction (JCLAW-1271)

    /** Article-shaped, so Readability keeps it and nothing escalates. */
    private static String product() {
        return "<html><head><title>Blue Kettle</title>"
                + "<meta property=\"og:title\" content=\"Blue Kettle (OG)\"></head><body><article>"
                + "<p>" + "A kettle described at some length so the page reads as an article. ".repeat(8) + "</p>"
                + "<p>Price: <span class=\"price\">\u00a329.99</span>. See the <a href=\"https://example.com/x\">"
                + "example link</a> for details.</p>"
                + "<ul><li>Alpha bullet item</li><li>Beta bullet item</li></ul>"
                + "<p>" + "Closing prose that keeps the article substantial. ".repeat(8) + "</p>"
                + "</article></body></html>";
    }

    private static String errorCode(ToolRegistry.ToolResult result) {
        return JsonParser.parseString(Objects.requireNonNull(result.structuredJson()))
                .getAsJsonObject().getAsJsonObject("error").get("code").getAsString();
    }

    @Test
    void jsonFormatIsARecordWithTheContentAndTheLinks() {
        queue.enqueue(okHtml(product()));
        var result = new WebFetchTool().execute("{\"url\":\"http://example.test/k\",\"format\":\"json\"}", null);

        var record = JsonParser.parseString(result).getAsJsonObject();
        assertEquals("http://example.test/k", record.get("url").getAsString());
        assertEquals("plain", record.get("fetchedBy").getAsString());
        assertTrue(record.get("content").getAsString().contains("Alpha bullet item"), result);
        assertTrue(record.getAsJsonArray("links").toString().contains("https://example.com/x"), result);
    }

    /** A scan of the run of blanks from each one took seconds for these cells. */
    @Test
    void aRowOfEmptyCellsIsReadOnceForPlainText() {
        var html = "<html><body><table><tr><td>Left</td>" + "<td></td>".repeat(20_000) + "<td>right</td></tr></table></body></html>";
        var page = new WebExtraction.FetchResult(html.getBytes(StandardCharsets.UTF_8), "text/html; charset=utf-8", "http://example.test/");
        assertEquals("Left right", WebExtraction.toPlain(page, "").replaceAll(" +", " "));
    }

    @Test
    void textFormatKeepsTheWordsAndDropsTheMarkup() {
        queue.enqueue(okHtml(product()));
        var result = new WebFetchTool().execute("{\"url\":\"http://example.test/k\",\"format\":\"text\"}", null);

        assertTrue(result.contains("example link"), result);
        assertFalse(result.contains("](https://example.com/x)"), "no Markdown link syntax: " + result);
        assertFalse(result.startsWith("# "), "no Markdown heading: " + result);
    }

    @Test
    void extractReturnsOnlyTheFieldsAndAsksForTheHtml() {
        queue.enqueue(okHtml(product()));
        var result = new WebFetchTool().execute("""
                {"url": "http://example.test/k", "extract": {"price": ".price", "more": "article a@href"}}
                """, null);

        var record = JsonParser.parseString(result).getAsJsonObject();
        assertEquals("[\"\u00a329.99\"]", record.getAsJsonObject("fields").get("price").toString());
        assertEquals("[\"https://example.com/x\"]", record.getAsJsonObject("fields").get("more").toString());
        assertFalse(record.has("content"), "extract replaces the page content: " + result);
        assertFalse(record.has("links"), "a link list would undo what extract saves: " + result);
        // A site offering markdown would leave the selectors nothing to match.
        assertEquals("text/html,application/xhtml+xml", queue.requests.getFirst().header("Accept"));
    }

    @Test
    void textFormatReadsCleanlyWhereTheMarkdownCarriesFootnotes() {
        // Shaped on a live Wikipedia fetch: a footnote superscript became ^[\\[1\\]](#n)^ in the
        // Markdown, which a plain parse left in and which unbalanced the links after it.
        queue.enqueue(okHtml("<html><head><title>Web scraping</title></head><body><article><p>"
                + "<b>Web scraping</b>, <b>web harvesting</b>, or data extraction"
                + "<sup id=\"c1\"><a href=\"#cite_note-1\">[1]</a></sup> is described in "
                + "<a href=\"https://example.com/js\">JumpStation</a>, which was launched.</p><p>"
                + "Further explanatory prose that keeps the article substantial enough. ".repeat(8)
                + "</p></article></body></html>"));
        var result = new WebFetchTool().execute("{\"url\":\"http://example.test/w\",\"format\":\"text\"}", null);

        assertTrue(result.contains("Web scraping, web harvesting, or data extraction[1] is described in "
                + "JumpStation, which was launched."), result);
        assertFalse(result.contains("^"), "no superscript markup: " + result);
        assertFalse(result.contains("]("), "no link syntax: " + result);
        assertFalse(result.contains(" ,"), "no space before a comma: " + result);
    }

    @Test
    void metadataAddsWhatThePageStatesAboutItself() {
        queue.enqueue(okHtml(product()));
        var result = new WebFetchTool().execute("{\"url\":\"http://example.test/k\",\"metadata\":true}", null);

        var record = JsonParser.parseString(result).getAsJsonObject();
        assertEquals("Blue Kettle (OG)",
                record.getAsJsonObject("metadata").getAsJsonObject("openGraph").get("og:title").getAsString());
        assertTrue(record.has("content"), "metadata alone keeps the content: " + result);
    }

    @Test
    void aBadSelectorIsRefusedBeforeAnythingIsFetched() {
        var result = new WebFetchTool().executeRich(
                "{\"url\":\"http://example.test/k\",\"extract\":{\"x\":\"div[[\"}}", null);

        assertEquals("web_bad_argument", errorCode(result));
        assertTrue(result.text().contains("'x'"), result.text());
        assertEquals(0, queue.requests.size());
    }

    @Test
    void anUnknownFormatIsRefusedBeforeAnythingIsFetched() {
        var result = new WebFetchTool().executeRich("{\"url\":\"http://example.test/k\",\"format\":\"yaml\"}", null);

        assertEquals("web_bad_argument", errorCode(result));
        assertEquals(0, queue.requests.size());
    }

    @Test
    void aUrlArgumentCarryingARawCharacterIsRefusedAtTheEdge() {
        // The page-supplied paths — a Location, a harvested href, rung 3's final URL — parse
        // leniently since JCLAW-1287. The caller's own argument deliberately does not: a mistyped
        // URL is reported with the character named, rather than repaired into a different request.
        // Rungs off, because an unparseable URL classifies as ERROR and would otherwise escalate.
        scrapeConfig.set(FetchSidecarManager.CFG_ENABLED, "false");
        scrapeConfig.set(StealthSidecarManager.CFG_ENABLED, "false");

        var result = new WebFetchTool().executeRich(
                "{\"url\":\"http://example.test/css?family=Roboto|Open+Sans\"}", null);

        assertEquals("web_fetch_failed", errorCode(result));
        assertEquals(0, queue.requests.size(), "a URL we cannot parse must not reach the network");
    }

    @Test
    void theOlderModeArgumentStillReturnsRawHtml() {
        queue.enqueue(okHtml(product()));
        var result = new WebFetchTool().execute("{\"url\":\"http://example.test/k\",\"mode\":\"html\"}", null);

        assertTrue(result.startsWith("<html>"), result);
    }

    // 10. Refused responses (JCLAW-1304)

    private static final String CHALLENGE_PAGE = "<html><head><title>Just a moment...</title></head><body>"
            + "<script>window._cf_chl_opt={cvId: '3',cType: 'managed',cRay: '8c4f0d2e'};</script></body></html>";

    private static Response.Builder challenged() {
        return new Response.Builder()
                .code(403)
                .message("Forbidden")
                .addHeader("Content-Type", "text/html; charset=UTF-8")
                .addHeader("cf-mitigated", "challenge")
                .addHeader("Server", "cloudflare")
                .body(ResponseBody.create(CHALLENGE_PAGE, MediaType.parse("text/html")));
    }

    @Test
    void aRefusalReachesTheClassifierWithItsStatusBodyAndHeaders() throws Exception {
        queue.enqueue(challenged());
        var client = (OkHttpClient) CLIENT_FIELD.get(null);

        var refusal = assertThrows(WebExtraction.HttpStatusException.class,
                () -> WebExtraction.fetch("http://example.test/", client, Map.of()));

        assertEquals("HTTP 403 fetching http://example.test/", refusal.getMessage());
        assertEquals(403, refusal.status());
        assertEquals(CHALLENGE_PAGE, new String(refusal.body(), StandardCharsets.UTF_8));
        assertEquals(Map.of("cf-mitigated", "challenge"), refusal.headers(),
                "only the headers the classifier reads travel with it");
        assertEquals(ScrapeReason.JS_CHALLENGE,
                BlockClassifier.classify(ScrapeObservation.failed("http://example.test/", refusal)));
    }

    @Test
    void aRefusalKeepsItsBodyOnlyUpToTheClassifiersScanLimit() {
        var refusal = new WebExtraction.HttpStatusException(403, "http://example.test/",
                new byte[ScrapeObservation.SCAN_LIMIT + 10], "text/html", Map.of());
        assertEquals(ScrapeObservation.SCAN_LIMIT, refusal.body().length);
    }

    @Test
    void aRefusedChallengeLeavesTheAgentVisibleResultUnchanged() {
        // Rungs off, so the refusal itself is the result rather than whatever a sidecar reads.
        scrapeConfig.set(FetchSidecarManager.CFG_ENABLED, "false");
        scrapeConfig.set(StealthSidecarManager.CFG_ENABLED, "false");
        queue.enqueue(challenged());
        var url = "http://example.test/";

        var result = new WebFetchTool().executeRich("{\"url\":\"" + url + "\"}", null);

        assertEquals(ToolRegistry.ToolResult.error(
                ToolErrorTemplates.webFetchFailed(url, "HTTP 403 fetching " + url, false)), result);
        assertFalse(result.text().contains("_cf_chl_opt"), "the body is the classifier's, not the agent's");
        assertFalse(result.text().contains("failed as well"), "no fallback ran, so none is reported as failing");
    }

    @Test
    void aCountryBanIsReportedAsOneRatherThanAsAFailureToRetryElsewhereOnTheSite() {
        queue.enqueue(new Response.Builder()
                .code(403)
                .message("Forbidden")
                .addHeader("Content-Type", "text/plain; charset=UTF-8")
                .addHeader("Server", "cloudflare")
                .body(ResponseBody.create("error code: 1009", MediaType.parse("text/plain"))));
        var url = "http://example.test/";

        var result = new WebFetchTool().executeRich("{\"url\":\"" + url + "\"}", null);

        assertEquals(ToolRegistry.ToolResult.error(
                ToolErrorTemplates.webEgressBanned(url, "HTTP 403 fetching " + url, true)), result);
        assertFalse(result.text().contains("Try a different URL on the same site"), result.text());
    }
}
