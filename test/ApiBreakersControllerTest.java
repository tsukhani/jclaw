import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mcp.McpConnectionManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.OperatorAlerts;
import services.Tx;
import utils.CircuitBreaker;
import utils.CircuitBreakers;

import java.util.List;
import java.util.stream.IntStream;

/**
 * GET /api/breakers, the hand isolation and the hand restore: what the dashboard reads back about why a breaker is
 * where it is, beside what the operator is told, and the refusal of a move that names no breaker or an unknown one.
 * A test that drives a breaker drives an MCP breaker of its own name with an alert destination set that no
 * conversation has, and after it the breaker, its outage and its record go as in {@code OperatorAlertsTest}: the
 * registry and the alerts' memory outlive the class.
 */
class ApiBreakersControllerTest extends FunctionalTest {

    private String server;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        OperatorAlerts.restartForTest();
        AuthFixture.seedAdminPassword("changeme");
        Tx.run(() -> ConfigService.set(OperatorAlerts.KEY, "web:" + Long.MAX_VALUE));
        ConfigService.clearCache();
        server = "breakers-api-" + System.nanoTime();
    }

    @AfterEach
    void forgetTheBreakerItsOutageAndItsRecord() {
        CircuitBreakers.remove(name());
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        OperatorAlerts.restartForTest();
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"changeme\"}"));
    }

    @Test
    void listRequiresAuth() {
        assertEquals(401, GET("/api/breakers").status.intValue());
    }

    @Test
    void anAnnouncedOutageAReconnectEndsIsToldInOrderAndReadsAsReconnectedNotAsTheOperatorsRestore() {
        login();
        var breaker = McpConnectionManager.breaker(server);

        var sent = alerts(() -> {
            failThrice(breaker);
            McpConnectionManager.clearUnlessIsolated(breaker);
        });

        assertEquals(List.of(outageAlert(), new OperatorAlerts.Sent(
                "JClaw: MCP server '" + server + "' reconnected: calls to it are allowed again", true)), sent);
        assertEquals(view("CLOSED", "RECONNECTED", false), listed());
        assertNull(record(), "the outage ended with the reconnect");
    }

    @Test
    void aHandRestoreOfAnAnnouncedOutageIsSilentAndReadsAsTheOperatorsInTheResponseAndTheList() {
        login();

        var response = new JsonElement[1];
        var sent = alerts(() -> {
            failThrice(McpConnectionManager.breaker(server));
            var reset = POST("/api/breakers/reset", "application/json", "{\"name\":\"" + name() + "\"}");
            assertIsOk(reset);
            response[0] = JsonParser.parseString(getContent(reset));
        });

        assertEquals(List.of(outageAlert()), sent);
        assertEquals(view("CLOSED", "MANUAL_RESET", true), response[0]);
        assertEquals(view("CLOSED", "MANUAL_RESET", true), listed());
        assertNull(record());
    }

    @Test
    void anOutageIsolatedByHandOutlastsAReconnectAndKeepsReadingAsTheOperatorsIsolation() {
        login();
        var isolated = view("OPEN", "MANUAL_TRIP", true);
        isolated.addProperty("samples", 3);
        isolated.addProperty("failures", 3);
        isolated.addProperty("failureRate", 1.0);

        var response = new JsonElement[1];
        var sent = alerts(() -> {
            failThrice(McpConnectionManager.breaker(server));
            var trip = POST("/api/breakers/trip", "application/json", "{\"name\":\"" + name() + "\"}");
            assertIsOk(trip);
            response[0] = JsonParser.parseString(getContent(trip));
            McpConnectionManager.clearUnlessIsolated(McpConnectionManager.breaker(server));
        });

        assertEquals(isolated, response[0]);
        assertEquals(isolated, listed());
        assertEquals(List.of(outageAlert()), sent);
        assertEquals("MCP server '" + server + "'", record(), "neither the isolation nor the reconnect ended it");
    }

    @Test
    void aMoveOfAnUnknownBreakerIs404NamingTheKnownOnesAndMintsNone() {
        login();
        McpConnectionManager.breaker(server);
        var unknown = McpConnectionManager.BREAKER_PREFIX + "no-such-" + System.nanoTime();
        var prefix = "404 not_found No circuit breaker named '" + unknown + "'. Known breakers: ";

        for (var path : List.of("/api/breakers/trip", "/api/breakers/reset")) {
            var refused = outcome(POST(path, "application/json", "{\"name\":\"" + unknown + "\"}"));
            assertTrue(refused.startsWith(prefix), refused);
            // Other threads may mint breakers meanwhile, so the list is read for these two names, not as a whole.
            var known = List.of(refused.substring(prefix.length()).split(", "));
            assertTrue(known.contains(name()), refused);
            assertFalse(known.contains(unknown), refused);
        }
        assertTrue(CircuitBreakers.find(unknown).isEmpty(), "a refused move mints no breaker");
    }

    @Test
    void aMoveWithoutABreakerNameIs400() {
        login();
        for (var path : List.of("/api/breakers/trip", "/api/breakers/reset")) {
            for (var body : List.of("{}", "{\"name\":\"  \"}", "{\"name\":null}", "not json")) {
                assertEquals("400 invalid_request A breaker name is required.",
                        outcome(POST(path, "application/json", body)), path + " " + body);
            }
        }
    }

    /** {@code response} as {@code "<status> <code> <message>"}, or its status and body where it carries no refusal. */
    private static String outcome(Response response) {
        var content = getContent(response);
        try {
            var body = JsonParser.parseString(content).getAsJsonObject();
            if (body.has("code")) {
                return response.status + " " + body.get("code").getAsString() + " " + body.get("message").getAsString();
            }
        } catch (RuntimeException _) {
            // Not a JSON object: reported below as it came.
        }
        return response.status + " " + content;
    }

    private String name() {
        return McpConnectionManager.BREAKER_PREFIX + server;
    }

    /** The alerts about this test's server that {@code body} sends, from whichever thread sends them. */
    private List<OperatorAlerts.Sent> alerts(Runnable body) {
        return OperatorAlerts.captureSentForTest(body).stream().filter(s -> s.text().contains(server)).toList();
    }

    private OperatorAlerts.Sent outageAlert() {
        return new OperatorAlerts.Sent("JClaw alert: MCP server '" + server
                + "' tripped on CONSECUTIVE_FAILURES: 3 of the last 3 calls failed, 0 were slow", true);
    }

    /** The stored record of this test's outage: its subject, or null once it has ended. */
    private String record() {
        var entry = ConfigService.entry(OperatorAlerts.BREAKER_KEY_PREFIX + name());
        return entry == null ? null : entry.value();
    }

    /** This test's breaker as GET /api/breakers lists it. */
    private JsonObject listed() {
        var response = GET("/api/breakers");
        assertIsOk(response);
        for (var element : JsonParser.parseString(getContent(response)).getAsJsonArray()) {
            var row = element.getAsJsonObject();
            if (row.get("name").getAsString().equals(name())) return row;
        }
        throw new AssertionError("GET /api/breakers does not list " + name());
    }

    /** The view of this test's breaker with an empty window, in {@code state} for {@code reason}. */
    private JsonObject view(String state, String reason, boolean manual) {
        var view = new JsonObject();
        view.addProperty("name", name());
        view.addProperty("subsystem", "mcp");
        view.addProperty("target", server);
        view.addProperty("state", state);
        view.addProperty("samples", 0);
        view.addProperty("failures", 0);
        view.addProperty("slowCalls", 0);
        view.addProperty("failureRate", 0.0);
        view.addProperty("slowCallRate", 0.0);
        view.addProperty("reason", reason);
        view.addProperty("manual", manual);
        return view;
    }

    private static void failThrice(CircuitBreaker breaker) {
        IntStream.range(0, 3).forEach(_ -> breaker.recordFailure());
        assertEquals(CircuitBreaker.State.OPEN, breaker.state(), "control: three failures in a row open it");
    }
}
