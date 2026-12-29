import com.google.gson.JsonParser;
import com.hp.jipp.encoding.AttributeGroup;
import com.hp.jipp.encoding.IppOutputStream;
import com.hp.jipp.encoding.IppPacket;
import com.hp.jipp.encoding.Tag;
import com.hp.jipp.model.Status;
import com.hp.jipp.model.Types;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.printing.DiscoveredPrinter;
import services.printing.PrintProtocol;
import services.printing.PrinterDiscovery;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;


/**
 * JCLAW-911's printer endpoints, with no printer on the network: a browse finds what the
 * test sets, and {@code PrintBackendTest} runs the real one. The contract each has to honor
 * is that an absent printer is reported as absent rather than as an error.
 */
class ApiPrintersControllerTest extends FunctionalTest {

    @BeforeEach
    void setup() {
        // deleteDatabase already empties CONFIG, which is where PrinterDefaults lives, so no
        // explicit clear() is needed.
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        PrinterDiscovery.setFoundForTest(List.of());
    }

    @AfterEach
    void browseForReal() {
        PrinterDiscovery.setFoundForTest(null);
    }

    private void login() {
        var resp = POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}");
        assertIsOk(resp);
    }

    private static Response putJson(String url, String json) {
        return PUT(url, "application/json", json);
    }

    // --- auth ---

    @Test
    void everyPrinterEndpointRequiresAuth() {
        assertEquals(401, GET("/api/printers").status.intValue());
        assertEquals(401, GET("/api/printers/default").status.intValue());
        assertEquals(401, GET("/api/printers/default/status").status.intValue());
        assertEquals(401, putJson("/api/printers/default", "{\"host\":\"1.2.3.4\"}").status.intValue());
    }

    // --- default: round trip ---

    @Test
    void withNoDefaultSavedTheStatusReportsUnconfiguredRatherThanUnreachable() {
        // The distinction matters to the UI: "you haven't picked a printer" is not a fault,
        // and rendering it as one sends the operator hunting for a network problem.
        login();
        var resp = GET("/api/printers/default/status");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"configured\":false"), body);
        assertTrue(body.contains("\"reachable\":false"), body);
    }

    @Test
    void savingADefaultThenReadingItBackReturnsWhatWasSaved() {
        login();
        var save = putJson("/api/printers/default",
                "{\"name\":\"Front Desk\",\"host\":\"192.0.2.10\",\"port\":631,\"protocol\":\"IPP\"}");
        assertIsOk(save);

        var got = getContent(GET("/api/printers/default"));
        assertTrue(got.contains("192.0.2.10"), got);
        assertTrue(got.contains("Front Desk"), got);
        assertTrue(got.contains("631"), got);
    }

    @Test
    void anEmptyHostClearsTheDefaultEntirely() {
        // The only route back to "no default" — a half-cleared default pointing at an
        // unplugged printer is worse than none.
        login();
        assertIsOk(putJson("/api/printers/default", "{\"host\":\"192.0.2.10\",\"port\":631}"));
        assertTrue(getContent(GET("/api/printers/default")).contains("192.0.2.10"));

        var cleared = putJson("/api/printers/default", "{\"host\":\"\"}");
        assertIsOk(cleared);
        assertTrue(getContent(cleared).contains("cleared"), getContent(cleared));

        var after = getContent(GET("/api/printers/default/status"));
        assertTrue(after.contains("\"configured\":false"), after);
    }

    @Test
    void aSavedDefaultIsReportedAsConfiguredEvenWhenNothingAnswers() {
        login();
        assertIsOk(putJson("/api/printers/default",
                "{\"host\":\"192.0.2.10\",\"port\":9100,\"protocol\":\"RAW\"}"));

        var body = getContent(GET("/api/printers/default/status"));
        assertTrue(body.contains("\"configured\":true"), body);
        assertTrue(body.contains("192.0.2.10"), body);
        // 192.0.2.0/24 is TEST-NET-1 (RFC 5737) and never routes, so this is
        // deterministically unreachable rather than dependent on the test host's network.
        assertTrue(body.contains("\"reachable\":false"), body);
    }

    @Test
    void anOmittedPortFallsBackToTheProtocolDefault() {
        login();
        assertIsOk(putJson("/api/printers/default", "{\"host\":\"192.0.2.11\",\"protocol\":\"IPP\"}"));

        var body = getContent(GET("/api/printers/default/status"));
        assertTrue(body.contains("\"port\":631"), "IPP's default port should fill in: " + body);
    }

    // --- validation ---

    @Test
    void anInvalidSidesValueIsRejectedRatherThanSaved() {
        login();
        var resp = putJson("/api/printers/default",
                "{\"host\":\"192.0.2.10\",\"options\":{\"sides\":\"three-sided\"}}");
        assertEquals(400, resp.status.intValue());
        assertTrue(getContent(resp).contains("sides"), getContent(resp));
        assertTrue(getContent(GET("/api/printers/default/status")).contains("\"configured\":false"),
                "a rejected save must not have persisted anything");
    }

    @Test
    void anInvalidColorModeIsRejected() {
        login();
        var resp = putJson("/api/printers/default",
                "{\"host\":\"192.0.2.10\",\"options\":{\"print-color-mode\":\"ultraviolet\"}}");
        assertEquals(400, resp.status.intValue());
        assertTrue(getContent(resp).contains("color"), getContent(resp));
    }

    @Test
    void vendorOptionsJClawDoesNotInterpretAreSavedUntouched() {
        // The printer announced them and is the authority on whether they are valid;
        // second-guessing here would reject values a device legitimately offers.
        login();
        var resp = putJson("/api/printers/default",
                "{\"host\":\"192.0.2.10\",\"options\":{\"output-bin\":\"stacker-2\",\"sides\":\"one-sided\"}}");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("stacker-2"), getContent(resp));
    }

    @Test
    void blankAndNullOptionValuesAreDroppedRatherThanStoredAsEmpty() {
        login();
        var resp = putJson("/api/printers/default",
                "{\"host\":\"192.0.2.10\",\"options\":{\"media\":\"   \",\"output-bin\":null,\"sides\":\"two-sided-long-edge\"}}");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("two-sided-long-edge"), body);
        assertFalse(body.contains("output-bin"), "a null option is not a setting: " + body);
        // The blank half was unasserted, so widening the guard to `value != null` survived.
        // media is not validated, so a stored "" would have gone unnoticed.
        assertFalse(body.contains("media"), "a whitespace-only option is not a setting: " + body);
    }

    @Test
    void anOptionsFieldThatIsNotAnObjectSavesNoOptions() {
        login();
        var resp = putJson("/api/printers/default",
                "{\"host\":\"192.0.2.10\",\"options\":\"sides=two-sided-long-edge\"}");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"options\":{}"), body);
    }

    @Test
    void aMalformedBodyIsRejected() {
        login();
        assertEquals(400, putJson("/api/printers/default", "not json").status.intValue());
    }

    // --- discovery and options ---

    @Test
    void discoveryReturnsAnEmptyArrayWhenNoPrinterAnswers() {
        login();
        var resp = GET("/api/printers");
        assertIsOk(resp);
        assertEquals("[]", getContent(resp));
    }

    @Test
    void discoveryListsWhatAnsweredAndFlagsTheSavedDefault() {
        login();
        assertIsOk(putJson("/api/printers/default", "{\"host\":\"192.0.2.10\",\"port\":631,\"protocol\":\"IPP\"}"));
        PrinterDiscovery.setFoundForTest(List.of(
                new DiscoveredPrinter("Front Desk", "192.0.2.10", 631, PrintProtocol.IPP, Map.of("pdl", "application/pdf")),
                new DiscoveredPrinter("Warehouse", "192.0.2.11", 9100, PrintProtocol.RAW, Map.of())));

        assertEquals("[{\"name\":\"Front Desk\",\"host\":\"192.0.2.10\",\"port\":631,\"protocol\":\"IPP\","
                + "\"formats\":\"application/pdf\",\"isDefault\":true},"
                + "{\"name\":\"Warehouse\",\"host\":\"192.0.2.11\",\"port\":9100,\"protocol\":\"RAW\","
                + "\"formats\":null,\"isDefault\":false}]", getContent(GET("/api/printers")));
    }

    @Test
    void jobOptionsWithoutAHostSayNothingCameFromAPrinter() {
        // The UI renders this as "pick a printer first" rather than as an empty form.
        login();
        var body = getContent(GET("/api/printers/options"));
        assertTrue(body.contains("\"fromPrinter\":false"), body);
        assertTrue(body.contains("IPP"), "the transports JClaw speaks are not printer-specific: " + body);
    }

    @Test
    void jobOptionsFromAnUnreachablePrinterAreEmptyRatherThanInvented() {
        login();
        var body = getContent(GET("/api/printers/options?host=192.0.2.10&port=631&protocol=IPP"));
        assertTrue(body.contains("\"fromPrinter\":false"), body);
        assertTrue(body.contains("\"options\":[]"), "inventing options would offer settings the device may reject: " + body);
    }

    // --- JF-294: the options route dials the address it is given ---

    private static String optionsUrl(String host, int port) {
        return "/api/printers/options?host=" + URLEncoder.encode(host, StandardCharsets.UTF_8) + "&port=" + port
                + "&protocol=IPP";
    }

    /** The status with the error's code and message, or with the whole body when it is no error. */
    private static String describe(Response resp) {
        var body = getContent(resp);
        var json = JsonParser.parseString(body).getAsJsonObject();
        return json.has("code")
                ? resp.status + " " + json.get("code").getAsString() + " " + json.get("message").getAsString()
                : resp.status + " " + body;
    }

    @Test
    void jobOptionsRefuseAnAddressThatIsNeverAPrinter() {
        login();
        for (var host : List.of("169.254.169.254", "169.254.7.7", "fe80::1", "[fe80::1]", "224.0.0.251", "ff02::fb",
                "0.0.0.0", "::", "169.254.169.254/x?", "user@169.254.169.254")) {
            assertEquals("400 invalid_request '" + host + "' is a link-local, multicast or unspecified address, "
                    + "which is never a printer.", describe(GET(optionsUrl(host, 631))), host);
        }
    }

    @Test
    void jobOptionsDialTheSavedDefaultWhateverItsAddress() {
        // Settings reads the saved default's options by its address, and a print job to it is dialed unscreened.
        // 0.0.0.0 stands in for any address the guard forbids: port 1 refuses at once, so the route reached the dial.
        login();
        assertIsOk(putJson("/api/printers/default", "{\"host\":\"0.0.0.0\",\"port\":1,\"protocol\":\"IPP\"}"));

        assertEquals("200 {\"options\":[],\"protocols\":[\"IPP\",\"IPPS\",\"RAW\",\"LPD\"],\"mediaReady\":null,\"fromPrinter\":false}",
                describe(GET(optionsUrl("0.0.0.0", 1))));
        // Another port on that host is not the printer the operator saved.
        assertEquals("400 invalid_request '0.0.0.0' is a link-local, multicast or unspecified address, which is never a printer.",
                describe(GET(optionsUrl("0.0.0.0", 2))));
    }

    @Test
    void jobOptionsStillDialALoopbackAddress() {
        // Port 1 refuses at once, so the route reached the dial and reports what an absent printer reports.
        login();
        assertEquals("200 {\"options\":[],\"protocols\":[\"IPP\",\"IPPS\",\"RAW\",\"LPD\"],\"mediaReady\":null,\"fromPrinter\":false}",
                describe(GET(optionsUrl("127.0.0.1", 1))));
    }

    @Test
    void aPrinterThatAnswersHasItsOptionsItsPaperAndItsStatusReported() throws Exception {
        login();
        var printer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        printer.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/ipp");
            exchange.sendResponseHeaders(200, 0);
            try (var out = new IppOutputStream(exchange.getResponseBody())) {
                out.write(new IppPacket(Status.successfulOk, 1,
                        AttributeGroup.groupOf(Tag.operationAttributes, Types.attributesCharset.of("utf-8"),
                                Types.attributesNaturalLanguage.of("en")),
                        AttributeGroup.groupOf(Tag.printerAttributes, Types.sidesSupported.of("one-sided"),
                                Types.sidesDefault.of("one-sided"), Types.mediaReady.of("na_legal_8.5x14in"))));
            }
        });
        printer.start();
        try {
            int port = printer.getAddress().getPort();
            assertIsOk(putJson("/api/printers/default",
                    "{\"host\":\"127.0.0.1\",\"port\":" + port + ",\"protocol\":\"IPP\"}"));

            assertEquals("200 {\"options\":[{\"name\":\"sides\",\"label\":\"Sides\",\"values\":[{\"value\":\"one-sided\","
                    + "\"label\":\"one-sided\"}],\"min\":null,\"max\":null,\"defaultValue\":\"one-sided\"}],"
                    + "\"protocols\":[\"IPP\",\"IPPS\",\"RAW\",\"LPD\"],\"mediaReady\":\"na_legal_8.5x14in\",\"fromPrinter\":true}",
                    describe(GET(optionsUrl("127.0.0.1", port))));
            assertEquals("200 {\"configured\":true,\"reachable\":true,\"host\":\"127.0.0.1\",\"port\":" + port + "}",
                    describe(GET("/api/printers/default/status")));
        } finally {
            printer.stop(0);
        }
    }
}
