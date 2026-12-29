import agents.DangerousActionGate;
import agents.ToolContext;
import com.sun.net.httpserver.HttpServer;
import models.Agent;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationService;
import services.Tx;
import tools.PlaywrightBrowserTool;
import tools.WebFetchTool;
import utils.SsrfGuard;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * JF-1682: {@code web_fetch} and {@code browser} open an address on this machine or the home network when the operator
 * asks, and never on a guest's turn or because a public page sent them there.
 */
class LocalNetworkToolsTest extends UnitTest {

    private static final String AGENT = "local-network-agent";
    private static final String PUBLIC_IP = "1.1.1.1";

    private final ScrapeConfigGuard config = new ScrapeConfigGuard();
    private final List<HttpServer> servers = new ArrayList<>();
    private Agent agent;
    private Long operatorsChat;
    private Long guestsChat;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        agent = Tx.run(() -> AgentService.create(AGENT, "openrouter", "gpt-4.1"));
        operatorsChat = Tx.run(() -> ConversationService.create(agent, "web", "operator").id);
        guestsChat = Tx.run(() -> ConversationService.create(agent, "telegram", "6262").id);
    }

    @AfterEach
    void teardown() {
        PlaywrightBrowserTool.closeSession(AGENT);
        servers.forEach(server -> server.stop(0));
        config.restore();
    }

    /** A loopback site serving each path in {@code pages}, a 302 for a page that is a {@code redirect:}, and counting hits. */
    private final class Site {
        final Map<String, String> pages = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
        final String origin;

        Site() throws IOException {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                var path = exchange.getRequestURI().getPath();
                hits.computeIfAbsent(path, _ -> new AtomicInteger()).incrementAndGet();
                var page = pages.get(path);
                var headers = exchange.getResponseHeaders();
                headers.add("Access-Control-Allow-Origin", "*");
                if (page != null && page.startsWith("redirect:")) {
                    headers.add("Location", page.substring("redirect:".length()));
                    exchange.sendResponseHeaders(302, -1);
                } else {
                    headers.add("Content-Type", path.endsWith(".js") ? "application/javascript" : "text/html");
                    var body = (page == null ? "missing" : page).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(page == null ? 404 : 200, body.length);
                    exchange.getResponseBody().write(body);
                }
                exchange.close();
            });
            server.start();
            servers.add(server);
            origin = "http://127.0.0.1:" + server.getAddress().getPort();
        }

        int hits(String path) {
            var count = hits.get(path);
            return count == null ? 0 : count.get();
        }
    }

    private static String page(String title, String body) {
        return "<!doctype html><title>" + title + "</title><body>" + body + "</body>";
    }

    private <T> T onOperatorsTurn(Supplier<T> body) {
        return ToolContext.withConversation(operatorsChat, body);
    }

    private <T> T onGuestsTurn(Supplier<T> body) {
        return OwnerTagFixture.inChat(false, guestsChat, () -> ToolContext.withConversation(guestsChat, body));
    }

    private String fetch(String url) {
        return new WebFetchTool().execute("{\"url\":\"" + url + "\",\"format\":\"text\"}", agent);
    }

    /** {@code body} with {@code web_fetch}'s client for public addresses answering {@code location} as a redirect. */
    private static <T> T withPublicSiteRedirectingTo(String location, Supplier<T> body) throws Exception {
        Field client = WebFetchTool.class.getDeclaredField("CLIENT");
        client.setAccessible(true);
        var original = client.get(null);
        client.set(null, new OkHttpClient.Builder().followRedirects(false).addInterceptor(chain ->
                new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302).message("Found")
                        .header("Location", location).body(ResponseBody.create("", null)).build()).build());
        try {
            return SsrfGuard.callWithHostsForTest(Map.of("public.test", PUBLIC_IP), body::get);
        } finally {
            client.set(null, original);
        }
    }

    // ─── web_fetch ────────────────────────────────────────────────────────────────────────────────

    @Test
    void theOperatorsFetchReadsAPageOnThisMachine() throws IOException {
        var site = new Site();
        site.pages.put("/", page("Printer", "<p>Toner at 40 percent</p>"));
        assertEquals("Printer\n\nToner at 40 percent", onOperatorsTurn(() -> fetch(site.origin + "/")).strip());
    }

    @Test
    void aGuestsFetchOfThisMachineIsRefusedBeforeItIsSent() throws IOException {
        var site = new Site();
        site.pages.put("/", page("Printer", "<p>Toner at 40 percent</p>"));
        var result = onGuestsTurn(() -> fetch(site.origin + "/"));
        assertTrue(result.contains("blocked IP literal: 127.0.0.1"), result);
        assertEquals(0, site.hits("/"));
    }

    @Test
    void aFetchWithNoTurnBehindItIsRefused() throws IOException {
        var site = new Site();
        assertTrue(fetch(site.origin + "/").contains("SSRF guard"));
        assertEquals(0, site.hits("/"));
    }

    @Test
    void aScheduledTaskReachesThisMachineOnlyWhenTheOperatorMadeIt() throws IOException {
        var site = new Site();
        site.pages.put("/", page("Printer", "<p>Toner at 40 percent</p>"));
        var noSuchRun = 987_654L;
        var operators = DangerousActionGate.withFireOrigin("web", noSuchRun,
                () -> ToolContext.withScope(null, noSuchRun, () -> fetch(site.origin + "/")));
        assertEquals("Printer\n\nToner at 40 percent", operators.strip());
        var someoneElses = DangerousActionGate.withFireOrigin("telegram", noSuchRun,
                () -> ToolContext.withScope(null, noSuchRun, () -> fetch(site.origin + "/")));
        assertTrue(someoneElses.contains("blocked IP literal: 127.0.0.1"), someoneElses);
        assertEquals(1, site.hits("/"));
    }

    @Test
    void theOperatorsFetchFollowsARedirectFromOneLocalPageToAnother() throws IOException {
        var first = new Site();
        var second = new Site();
        first.pages.put("/", "redirect:" + second.origin + "/home");
        second.pages.put("/home", page("Router", "<p>Two devices connected</p>"));
        assertEquals("Router\n\nTwo devices connected", onOperatorsTurn(() -> fetch(first.origin + "/")).strip());
    }

    @Test
    void aPublicSiteCannotRedirectTheOperatorsFetchToThisMachine() throws Exception {
        var site = new Site();
        var result = withPublicSiteRedirectingTo(site.origin + "/admin",
                () -> onOperatorsTurn(() -> fetch("http://public.test/")));
        assertTrue(result.contains("blocked IP literal: 127.0.0.1"), result);
        assertEquals(0, site.hits("/admin"));
    }

    @Test
    void aLocalPageCannotSendTheFetchOutAndBackIn() throws Exception {
        var site = new Site();
        site.pages.put("/", "redirect:http://public.test/");
        var result = withPublicSiteRedirectingTo(site.origin + "/admin",
                () -> onOperatorsTurn(() -> fetch(site.origin + "/")));
        assertTrue(result.contains("blocked IP literal: 127.0.0.1"), result);
        assertEquals(0, site.hits("/admin"));
    }

    @Test
    void theAddressThatHandsOutCloudCredentialsStaysRefusedForTheOperator() throws IOException {
        assertTrue(onOperatorsTurn(() -> fetch("http://169.254.169.254/latest/meta-data/"))
                .contains("blocked IP literal: 169.254.169.254"));
        var site = new Site();
        site.pages.put("/", "redirect:http://169.254.169.254/latest/meta-data/");
        assertTrue(onOperatorsTurn(() -> fetch(site.origin + "/")).contains("blocked IP literal: 169.254.169.254"));
    }

    @Test
    void theOperatorsAllowlistStillLimitsLocalAddresses() throws IOException {
        var site = new Site();
        config.set("web_fetch.allowlist", "example.com");
        var result = onOperatorsTurn(() -> fetch(site.origin + "/"));
        assertTrue(result.contains("web_fetch.allowlist"), result);
        assertEquals(0, site.hits("/"), "the refusal came before the request");
    }

    @Test
    void aMissingLocalPageIsReportedAfterOneRequest() throws IOException {
        var site = new Site();
        var result = onOperatorsTurn(() -> fetch(site.origin + "/gone"));
        assertTrue(result.contains("404"), result);
        assertEquals(1, site.hits("/gone"));
    }

    // ─── browser ──────────────────────────────────────────────────────────────────────────────────

    private static void assumeLiveBrowser() {
        var v = System.getenv("JCLAW_PLAYWRIGHT_TEST");
        Assumptions.assumeTrue(v != null && !v.isBlank() && !"0".equals(v) && !"false".equalsIgnoreCase(v),
                "JCLAW_PLAYWRIGHT_TEST is not set");
    }

    private String browse(String argsJson) {
        return new PlaywrightBrowserTool().execute(argsJson, agent);
    }

    private String open(String url) {
        return browse("{\"action\":\"navigate\",\"url\":\"" + url + "\"}");
    }

    private String evaluate(String expression) {
        return browse("{\"action\":\"evaluate\",\"expression\":\"" + expression + "\"}");
    }

    /**
     * A page that asks {@code target} for {@code /probe} by fetch, frame, WebSocket and worker, and leaves behind a
     * shared worker that keeps asking: Chromium runs one for minutes after its page is gone.
     */
    private static String prober(Site target) {
        var url = target.origin + "/probe";
        var ask = "fetch('" + url + "', {mode: 'no-cors'}).catch(() => {})";
        return page("Prober", "<iframe src='" + url + "'></iframe><script>" + ask + ";"
                + "const source = code => URL.createObjectURL(new Blob([code]));"
                + "new Worker(source(\"" + ask + "\"));"
                + "new SharedWorker(source(\"setInterval(() => " + ask + ", 20)\"), {extendedLifetime: true});"
                + "new WebSocket('" + url.replace("http:", "ws:") + "');</script>");
    }

    /** Asks for {@code /probe} by WebSocket, which only the browser's network screen sees, never the page's route. */
    private static String socketProbe(Site target) {
        return "new Promise(done => { new WebSocket('" + target.origin.replace("http:", "ws:")
                + "/probe').onerror = () => done('over'); })";
    }

    @Test
    void aGuestsNavigationToThisMachineIsRefused() throws IOException {
        var site = new Site();
        var result = onGuestsTurn(() -> open(site.origin + "/"));
        assertTrue(result.startsWith("Error: SSRF guard: host is a blocked IP literal: 127.0.0.1"), result);
        assertEquals(0, site.hits("/"));
    }

    @Test
    void theOperatorsBrowserOpensALocalPageWithWhatItLoadsFromAnotherLocalPort() throws IOException {
        assumeLiveBrowser();
        var app = new Site();
        var api = new Site();
        api.pages.put("/app.js", "document.getElementById('state').textContent = 'ready';");
        app.pages.put("/", page("Dev app", "<p id='state'>loading</p><script src='" + api.origin + "/app.js'></script>"));
        assertEquals("Page: Dev app\n\nready", onOperatorsTurn(() -> open(app.origin + "/")).strip());
    }

    @Test
    void aPublicPageReachesNothingOnThisMachineBeforeOrAfterALocalPageWasOpen() throws IOException {
        assumeLiveBrowser();
        var local = new Site();
        local.pages.put("/", page("Router", "home"));
        var standIn = new Site(); // permitted below, so the guard treats it as a public site
        standIn.pages.put("/", prober(local));
        SsrfGuard.permitOriginForTest(standIn.origin, () -> onOperatorsTurn(() -> {
            assertTrue(open(standIn.origin + "/").startsWith("Page: Prober"));
            assertEquals(0, local.hits("/probe"), "with no local page opened yet");
            assertTrue(open(local.origin + "/").startsWith("Page: Router"));
            var busy = "(async () => { for (let i = 0; i < 40; i++) await fetch('/tick'); return 'done'; })()";
            assertTrue(evaluate(busy).startsWith("done"));
            assertEquals(40, local.hits("/tick"), "control: the local page's own requests arrive meanwhile");
            assertEquals(0, local.hits("/probe"), "while the local page is open");
            assertTrue(open(standIn.origin + "/").startsWith("Page: Prober"));
            assertEquals(0, local.hits("/probe"), "after leaving the local page");
            return null;
        }));
    }

    @Test
    void aLocalPageThatSendsTheBrowserToAPublicOneTakesNoLocalAccessAlong() throws IOException {
        assumeLiveBrowser();
        var local = new Site();
        var standIn = new Site();
        standIn.pages.put("/", page("Public", "there"));
        local.pages.put("/away", "redirect:" + standIn.origin + "/");
        local.pages.put("/link", page("Links", "<a href='" + standIn.origin + "/'>out</a>"));
        SsrfGuard.permitOriginForTest(standIn.origin, () -> onOperatorsTurn(() -> {
            var probe = socketProbe(local);
            assertTrue(open(local.origin + "/away").startsWith("Page: Public"));
            assertTrue(evaluate(probe).startsWith("over"));
            assertEquals(0, local.hits("/probe"), "after a redirect");
            assertTrue(open(local.origin + "/link").startsWith("Page: Links"));
            assertTrue(evaluate(probe).startsWith("over"));
            assertEquals(1, local.hits("/probe"), "control: the local page itself reaches it");
            assertTrue(browse("{\"action\":\"click\",\"selector\":\"a\"}").contains("Page: Public"));
            assertTrue(evaluate(probe).startsWith("over"));
            assertEquals(1, local.hits("/probe"), "after a link");
            return null;
        }));
    }

    /** {@code localhost} and {@code 127.0.0.1} are two sites to Chromium, so this frame runs in a process of its own. */
    @Test
    void aPublicFrameInsideALocalPageDoesNotShareItsLocalAccess() throws IOException {
        assumeLiveBrowser();
        var local = new Site();
        var standIn = new Site();
        standIn.pages.put("/", page("Framed", "<script>fetch('" + local.origin + "/probe').then("
                + "() => parent.postMessage('reached', '*'), () => parent.postMessage('refused', '*'));</script>"));
        local.pages.put("/", page("Home", "<p id='state'>waiting</p><script>onmessage = e =>"
                + " document.getElementById('state').textContent = e.data;</script><iframe src='" + standIn.origin + "/'></iframe>"));
        var home = local.origin.replace("127.0.0.1", "localhost") + "/";
        var result = SsrfGuard.permitOriginForTest(standIn.origin, () -> onOperatorsTurn(() -> {
            var opened = open(home);
            return opened + browse("{\"action\":\"getText\",\"selector\":\"#state\"}");
        }));
        assertTrue(result.endsWith("refused"), result);
        assertEquals(0, local.hits("/probe"));
    }

    @Test
    void aTabALocalPageOpensNeverLoadsAndItsAddressReachesTheAgent() throws IOException {
        assumeLiveBrowser();
        var local = new Site();
        var standIn = new Site();
        standIn.pages.put("/", prober(local));
        local.pages.put("/other", page("Other", "there"));
        local.pages.put("/", page("Wiki", "<a id='out' target='_blank' href='" + standIn.origin + "/'>out</a>"
                + "<a id='in' target='_blank' href='/other'>in</a>"));
        SsrfGuard.permitOriginForTest(standIn.origin, () -> onOperatorsTurn(() -> {
            open(local.origin + "/");
            var out = browse("{\"action\":\"click\",\"selector\":\"#out\"}");
            assertTrue(out.contains("opened a new tab at " + standIn.origin + "/, which the browser tool closed"), out);
            var in = browse("{\"action\":\"click\",\"selector\":\"#in\"}");
            assertTrue(in.contains("opened a new tab at " + local.origin + "/other, which the browser tool closed"), in);
            assertTrue(evaluate("fetch('/tick').then(() => 'done')").startsWith("done"), "the page keeps its access");
            return null;
        }));
        assertEquals(List.of(0, 0, 0, 1), List.of(standIn.hits("/"), local.hits("/other"), local.hits("/probe"),
                local.hits("/tick")));
    }

    @Test
    void theOperatorStaysSignedInFromOneLocalPageToTheNext() throws IOException {
        assumeLiveBrowser();
        var site = new Site();
        site.pages.put("/", page("Router", "home"));
        onOperatorsTurn(() -> {
            open(site.origin + "/");
            evaluate("localStorage.setItem('session', 'kept')");
            open(site.origin + "/");
            assertEquals("kept", evaluate("localStorage.getItem('session')").strip());
            return null;
        });
    }

    @Test
    void aPublicPageCannotRedirectTheBrowserToThisMachine() throws IOException {
        assumeLiveBrowser();
        var local = new Site();
        var standIn = new Site();
        standIn.pages.put("/", "redirect:" + local.origin + "/admin");
        var result = SsrfGuard.permitOriginForTest(standIn.origin,
                () -> onOperatorsTurn(() -> open(standIn.origin + "/")));
        assertTrue(result.contains("refused requests to: 127.0.0.1"), result);
        assertEquals(0, local.hits("/admin"));
    }

    @Test
    void aGuestsTurnCannotReadTheLocalPageTheOperatorLeftOpen() throws IOException {
        assumeLiveBrowser();
        var site = new Site();
        site.pages.put("/", page("Router", "admin panel"));
        assertTrue(onOperatorsTurn(() -> open(site.origin + "/")).contains("admin panel"));
        var read = "{\"action\":\"getText\",\"selector\":\"body\"}";
        assertEquals("admin panel", onOperatorsTurn(() -> browse(read)), "control: the page is still open");
        assertEquals("(no text content)", onGuestsTurn(() -> browse(read)).replaceFirst("^$", "(no text content)"));
        assertEquals(1, site.hits("/"));
    }
}
