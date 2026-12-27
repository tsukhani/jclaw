import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mcp.McpAppPage;
import mcp.McpResources;
import models.McpServer;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The Content-Security-Policy an MCP Apps view page is served under, where the wheel relay goes in its HTML, and the
 * pages it refuses before any request.
 */
class McpAppPageTest extends UnitTest {

    /** {@code frame-ancestors 'self'} is what lets the chat page frame the view. */
    private static final String HOST = "; object-src 'none'; form-action 'none'; frame-ancestors 'self'; sandbox allow-scripts";

    private static final McpAppPage.Host JCLAW = new McpAppPage.Host("jclaw.example");
    private static final McpAppPage.Reach REMOTE = new McpAppPage.Reach(JCLAW, false);

    private static McpAppPage.Policy connecting(McpAppPage.Reach reach, String... origins) {
        var list = new JsonArray();
        for (var o : origins) list.add(o);
        var csp = new JsonObject();
        csp.add("connectDomains", list);
        var ui = new JsonObject();
        ui.add("csp", csp);
        return McpAppPage.policy(ui, reach);
    }

    private static String connectSrc(McpAppPage.Policy policy) {
        var header = policy.header();
        var start = header.indexOf("connect-src ") + "connect-src ".length();
        return header.substring(start, header.indexOf(';', start));
    }

    private static String policy(String uiJson) {
        return McpAppPage.policy(JsonParser.parseString(uiJson).getAsJsonObject(), REMOTE).header();
    }

    @Test
    void everyViewPageGetsTheRelayScriptInConfWithoutTheCommentThatOpensIt() throws IOException {
        var source = Files.readString(Play.getFile("conf/mcp-app-input-relay.js").toPath());
        assertTrue(source.startsWith("/*\n"), "the file opens with the comment that says why");
        var code = source.substring(source.indexOf("*/") + 2).strip();
        assertEquals("<script>" + code + "</script>", McpAppPage.inputRelay());
        // Inside a script element, either would end the script early or change how the rest of the page is read.
        assertEquals(-1, code.indexOf("</"), code);
        assertEquals(-1, code.indexOf("<!--"), code);
    }

    @Test
    void theWheelRelayGoesRightAfterALeadingDoctypeHoweverItIsWrittenOrPreceded() {
        var relay = McpAppPage.inputRelay();
        assertEquals("<!doctype html>" + relay + "<html><body></body></html>",
                McpAppPage.withInputRelay("<!doctype html><html><body></body></html>"));
        assertEquals("<!DOCTYPE html>" + relay + "\n<html>", McpAppPage.withInputRelay("<!DOCTYPE html>\n<html>"));
        assertEquals("\uFEFF \n<!-- built by prefab -->\n<!DocType html>" + relay + "<html>",
                McpAppPage.withInputRelay("\uFEFF \n<!-- built by prefab -->\n<!DocType html><html>"),
                "after a byte order mark, whitespace and a comment");
        assertEquals("<!--a--><!--b--><!doctype html>" + relay, McpAppPage.withInputRelay("<!--a--><!--b--><!doctype html>"),
                "after two comments");
        assertEquals("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE html>" + relay + "<html>",
                McpAppPage.withInputRelay("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE html><html>"),
                "after an XML declaration, which the parser reads as a comment");
        assertEquals("<!build 7><!doctype html>" + relay, McpAppPage.withInputRelay("<!build 7><!doctype html>"),
                "after a <! that opens neither a comment nor a doctype, read as a comment");
        assertEquals("<!--><!doctype html>" + relay, McpAppPage.withInputRelay("<!--><!doctype html>"),
                "after an empty comment closed at once");
        assertEquals("<!---><!doctype html>" + relay, McpAppPage.withInputRelay("<!---><!doctype html>"),
                "after an empty comment closed at its dash");
        assertEquals("<!----><!doctype html>" + relay, McpAppPage.withInputRelay("<!----><!doctype html>"),
                "after an empty comment");
        assertEquals("<!-- a --!><!doctype html>" + relay, McpAppPage.withInputRelay("<!-- a --!><!doctype html>"),
                "after a comment closed with --!>");
    }

    @Test
    void theWheelRelayGoesFirstInAPageWithNoLeadingDoctype() {
        var relay = McpAppPage.inputRelay();
        assertEquals(relay + "<div id=\"root\"></div>", McpAppPage.withInputRelay("<div id=\"root\"></div>"));
        assertEquals("\uFEFF" + relay + "<html></html>", McpAppPage.withInputRelay("\uFEFF<html></html>"),
                "after a byte order mark");
        assertEquals(relay + "<!-- never closed <!doctype html>", McpAppPage.withInputRelay("<!-- never closed <!doctype html>"),
                "a doctype inside a comment that never closes");
        assertEquals(relay + "<?xml never closed <!doctype html", McpAppPage.withInputRelay("<?xml never closed <!doctype html"),
                "a doctype inside an XML declaration that never closes");
        assertEquals(relay + "<p>a</p><!doctype html>", McpAppPage.withInputRelay("<p>a</p><!doctype html>"),
                "a doctype after content");
        assertEquals(relay + "<!-- a --!> b --><!doctype html>", McpAppPage.withInputRelay("<!-- a --!> b --><!doctype html>"),
                "a doctype after a comment closed with --!> and content that ends like a comment");
        assertEquals(relay + "<!doctype html", McpAppPage.withInputRelay("<!doctype html"), "a doctype that never closes");
        assertEquals(relay, McpAppPage.withInputRelay(""), "an empty page");
    }

    @Test
    void aPageDeclaringNoCspGetsTheSpecsRestrictiveDefault() {
        var expected = "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; "
                + "img-src data:; media-src data:; connect-src 'none'; base-uri 'none'" + HOST;
        assertEquals(expected, McpAppPage.policy(null, REMOTE).header());
        assertEquals(expected, policy("{\"prefersBorder\":true}"), "a ui without csp");
        assertEquals(expected, policy("{\"csp\":\"oops\"}"), "a csp that is not an object");
    }

    @Test
    void serpApisResourceDomainReachesScriptsStylesImagesFontsAndMediaOnly() {
        var cdn = " https://cdn.jsdelivr.net";
        assertEquals("default-src 'none'; script-src 'unsafe-inline'" + cdn + "; style-src 'unsafe-inline'" + cdn
                        + "; img-src data:" + cdn + "; font-src" + cdn + "; media-src data:" + cdn
                        + "; connect-src 'none'; frame-src 'none'; base-uri 'none'" + HOST,
                policy("{\"csp\":{\"resourceDomains\":[\"https://cdn.jsdelivr.net\"]}}"));
    }

    @Test
    void eachDeclaredListReachesItsOwnDirective() {
        assertEquals("default-src 'none'; script-src 'unsafe-inline' https://*.cdn.example; "
                        + "style-src 'unsafe-inline' https://*.cdn.example; img-src data: https://*.cdn.example; "
                        + "font-src https://*.cdn.example; media-src data: https://*.cdn.example; "
                        + "connect-src https://api.example.com wss://rt.example.com:8443; frame-src https://www.youtube.com; "
                        + "base-uri https://cdn.example.com/app/" + HOST,
                policy("{\"csp\":{\"resourceDomains\":[\"https://*.cdn.example\"],"
                        + "\"connectDomains\":[\"https://api.example.com\",\"wss://rt.example.com:8443\"],"
                        + "\"frameDomains\":[\"https://www.youtube.com\"],\"baseUriDomains\":[\"https://cdn.example.com/app/\"]}}"));
    }

    @Test
    void emptyListsDeclareNothing() {
        assertEquals("default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; "
                        + "img-src data:; font-src 'none'; media-src data:; connect-src 'none'; frame-src 'none'; "
                        + "base-uri 'none'" + HOST,
                policy("{\"csp\":{\"resourceDomains\":[],\"connectDomains\":[],\"frameDomains\":[],\"baseUriDomains\":[]}}"));
    }

    @Test
    void anEntryThatIsNotAnOriginIsLeftOutAndReported() {
        var ui = JsonParser.parseString("{\"csp\":{\"connectDomains\":[\"https://ok.example\","
                + "\"https://a.example; script-src *\",\"'unsafe-eval'\",\"*\",\"https:\",\"data:\",\" https://b.example\","
                + "\"https://c.example\\n\",\"javascript://x\",{\"o\":1}],\"frameDomains\":[\"'self'\"]}}").getAsJsonObject();
        var policy = McpAppPage.policy(ui, REMOTE);
        assertEquals("default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; "
                + "img-src data:; font-src 'none'; media-src data:; connect-src https://ok.example; "
                + "frame-src 'none'; base-uri 'none'" + HOST, policy.header());
        assertEquals("{\"connectDomains\":[\"https://a.example; script-src *\",\"'unsafe-eval'\",\"*\",\"https:\",\"data:\","
                + "\" https://b.example\",\"https://c.example\\n\",\"javascript://x\",{\"o\":1}],\"frameDomains\":[\"'self'\"]}",
                policy.dropped().toString());
    }

    @Test
    void aRemoteServersViewCannotReachTheOperatorsMachineOrNetworkHoweverTheHostIsWritten() {
        var policy = connecting(REMOTE, "http://localhost:11434", "http://127.0.0.1:8080", "http://2130706433",
                "http://0x7f.1", "http://127.1", "http://0177.0.0.1", "http://192.168.1.10", "http://10.0.0.5",
                "http://172.16.0.1", "http://169.254.169.254", "http://0.0.0.0", "http://100.100.1.1",
                "https://*.localhost", "http://app.localhost:3000", "http://1.2.3.999",
                "https://api.example.com", "http://8.8.8.8", "https://*.cdn.example");
        assertEquals("https://api.example.com http://8.8.8.8 https://*.cdn.example", connectSrc(policy));
        assertEquals("{\"connectDomains\":[\"http://localhost:11434\",\"http://127.0.0.1:8080\",\"http://2130706433\","
                + "\"http://0x7f.1\",\"http://127.1\",\"http://0177.0.0.1\",\"http://192.168.1.10\",\"http://10.0.0.5\","
                + "\"http://172.16.0.1\",\"http://169.254.169.254\",\"http://0.0.0.0\",\"http://100.100.1.1\","
                + "\"https://*.localhost\",\"http://app.localhost:3000\",\"http://1.2.3.999\"]}", policy.dropped().toString());
    }

    @Test
    void aLocalServersViewKeepsTheOperatorsNetworkButNeverJclawsHost() {
        var policy = connecting(new McpAppPage.Reach(new McpAppPage.Host("jclaw.lan"), true), "http://localhost:3001",
                "http://192.168.1.10:8080", "http://nas.local", "http://jclaw.lan:9000", "https://jclaw.lan:9443",
                "http://JCLAW.LAN", "https://api.example.com");
        assertEquals("http://localhost:3001 http://192.168.1.10:8080 http://nas.local https://api.example.com", connectSrc(policy));
        assertEquals("{\"connectDomains\":[\"http://jclaw.lan:9000\",\"https://jclaw.lan:9443\",\"http://JCLAW.LAN\"]}",
                policy.dropped().toString());
    }

    @Test
    void jclawsHostIsDroppedAtAnyPortAndUnderAWildcardThatCoversIt() {
        var remote = connecting(REMOTE, "https://jclaw.example:9000", "https://jclaw.example:9443", "http://jclaw.example:3000",
                "https://jclaw.example", "https://*.example", "https://*.other.example", "https://other.example");
        assertEquals("https://*.other.example https://other.example", connectSrc(remote));
        assertEquals("{\"connectDomains\":[\"https://jclaw.example:9000\",\"https://jclaw.example:9443\","
                + "\"http://jclaw.example:3000\",\"https://jclaw.example\",\"https://*.example\"]}", remote.dropped().toString());
    }

    @Test
    void conventionalLocalNamesCountAsTheOperatorsNetworkWithoutDns() {
        var remote = connecting(REMOTE, "http://nas:5000", "https://printer.local", "http://router.lan", "http://files.home",
                "http://box.home.arpa", "https://svc.internal", "http://wiki.intranet", "https://git.corp",
                "http://pc.localdomain", "HTTP://NAS.LOCAL", "https://*.local", "https://local.example.com",
                "https://home.example", "https://corp.example.org");
        assertEquals("https://local.example.com https://home.example https://corp.example.org", connectSrc(remote));
        assertEquals("{\"connectDomains\":[\"http://nas:5000\",\"https://printer.local\",\"http://router.lan\","
                + "\"http://files.home\",\"http://box.home.arpa\",\"https://svc.internal\",\"http://wiki.intranet\","
                + "\"https://git.corp\",\"http://pc.localdomain\",\"HTTP://NAS.LOCAL\",\"https://*.local\"]}",
                remote.dropped().toString());
    }

    @Test
    void anOriginOfThousandsOfLabelsIsReadWithoutOverflowingTheStack() {
        var origin = "https://a" + ".b".repeat(100_000);

        assertEquals(origin, connectSrc(connecting(REMOTE, origin)));
    }

    private static McpServer server(McpServer.Transport transport, String config) {
        var row = new McpServer();
        row.transport = transport;
        row.configJson = config;
        return row;
    }

    @Test
    void aServerIsLocalWhenItRunsHereOrItsUrlNamesALoopbackOrPrivateHost() {
        assertTrue(McpAppPage.isLocal(server(McpServer.Transport.STDIO, "{\"command\":\"npx\"}")));
        for (var url : List.of("http://localhost:3000/mcp", "http://127.0.0.1:8931/mcp", "http://192.168.1.5/mcp",
                "http://[::1]:8080/mcp", "http://[fd00::5]/mcp", "http://mcp.local/mcp", "http://nas:8080/mcp")) {
            assertTrue(McpAppPage.isLocal(server(McpServer.Transport.HTTP, "{\"url\":\"" + url + "\"}")), url);
        }
        for (var url : List.of("https://mcp.serpapi.com/mcp", "http://8.8.8.8/mcp", "not a url")) {
            assertFalse(McpAppPage.isLocal(server(McpServer.Transport.HTTP, "{\"url\":\"" + url + "\"}")), url);
        }
    }

    @Test
    void anAppPageIsTextHtmlWithProfileMcpAppHoweverItsParametersAreWritten() {
        for (var page : List.of("text/html;profile=mcp-app", "text/html; profile=mcp-app",
                "text/html; charset=utf-8; profile=mcp-app", "TEXT/HTML; Profile=\"MCP-App\"", " text/html ;profile = mcp-app ")) {
            assertTrue(McpResources.isAppPage(page), page);
        }
        for (var other : Arrays.asList("text/html", "text/plain;profile=mcp-app", "text/html;profile=mcp-apps",
                "text/html;profile", "text/html;charset=mcp-app", "text/html;profile=\"mcp-app", "", null)) {
            assertFalse(McpResources.isAppPage(other), Objects.toString(other));
        }
    }

    @Test
    void aUriOutsideTheUiSchemeIsRefusedWithoutAsking() {
        var ex = assertThrows(McpAppPage.Unavailable.class, () -> McpAppPage.load("serpapi", "serpapi://engines", JCLAW));
        assertEquals(400, ex.status());
        assertEquals("Not an MCP Apps page URI.", ex.getMessage());
    }

    @Test
    void aServerThatIsNotConnectedIsSaidToBe() {
        var server = "absent-" + System.nanoTime();
        var ex = assertThrows(McpAppPage.Unavailable.class, () -> McpAppPage.load(server, "ui://t.html", JCLAW));
        assertEquals(503, ex.status());
        assertEquals("MCP server '" + server + "' is not connected.", ex.getMessage());
    }
}
