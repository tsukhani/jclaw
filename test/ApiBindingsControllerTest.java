import com.google.gson.JsonParser;
import models.Agent;
import models.AgentBinding;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.FunctionalTest;

import java.util.HashMap;
import java.util.Map;

/**
 * Functional HTTP tests for {@code ApiBindingsController} — the generic
 * agent ↔ channel/peer binding CRUD that backs Settings → Agent Bindings.
 * Covers auth gates, list, create, update, and delete on the four endpoints
 * declared at {@code conf/routes:42-45}.
 *
 * <p>Channel-specific bindings (Telegram, Slack, etc.) live in their own
 * controllers and tests; this file exclusively covers the generic surface.
 */
class ApiBindingsControllerTest extends FunctionalTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
    }

    private void login() {
        var body = """
                {"username": "admin", "password": "changeme"}
                """;
        var response = POST("/api/auth/login", "application/json", body);
        assertIsOk(response);
    }

    private Long seedAgent(String name) {
        return services.Tx.run(() -> {
            var a = new Agent();
            a.name = name;
            a.modelProvider = "openrouter";
            a.modelId = "gpt-4.1";
            a.enabled = true;
            a.save();
            return a.id;
        });
    }

    private Long seedBinding(Long agentId, String channelType, String peerId, int priority) {
        return services.Tx.run(() -> {
            var b = new AgentBinding();
            b.agent = (Agent) Agent.findById(agentId);
            b.channelType = channelType;
            b.peerId = peerId;
            b.priority = priority;
            b.save();
            return b.id;
        });
    }

    // ==========================================================
    // Auth gates — every endpoint must 401 without a logged-in
    // session. Belongs at the @With(AuthCheck.class) class level
    // but verifying once per HTTP verb guards against accidental
    // bypass on any single endpoint.
    // ==========================================================

    @Test
    void listRequiresAuth() {
        var r = GET("/api/bindings");
        assertEquals(401, r.status.intValue());
    }

    @Test
    void createRequiresAuth() {
        var r = POST("/api/bindings", "application/json",
                "{\"agentId\":1,\"channelType\":\"telegram\"}");
        assertEquals(401, r.status.intValue());
    }

    @Test
    void updateRequiresAuth() {
        var r = PUT("/api/bindings/1", "application/json", "{}");
        assertEquals(401, r.status.intValue());
    }

    @Test
    void deleteRequiresAuth() {
        var r = DELETE("/api/bindings/1");
        assertEquals(401, r.status.intValue());
    }

    // ==========================================================
    // GET /api/bindings
    // ==========================================================

    @Test
    void listReturnsEmptyArrayWhenNoBindings() {
        login();
        var r = GET("/api/bindings");
        assertIsOk(r);
        assertEquals("[]", getContent(r));
    }

    @Test
    void listReturnsAllBindings() {
        login();
        var agentId = seedAgent("alpha");
        seedBinding(agentId, "telegram", "12345", 0);
        seedBinding(agentId, "slack", "U99", 5);

        var r = GET("/api/bindings");
        assertIsOk(r);
        var body = getContent(r);
        assertTrue(body.contains("\"channelType\":\"telegram\""),
                "expected telegram binding in body: " + body);
        assertTrue(body.contains("\"channelType\":\"slack\""),
                "expected slack binding in body: " + body);
        assertTrue(body.contains("\"peerId\":\"12345\""),
                "expected peerId 12345: " + body);
        assertTrue(body.contains("\"agentName\":\"alpha\""),
                "expected agentName alpha: " + body);
    }

    @Test
    void listLoadsEachBindingsAgentInTheListQuery() {
        login();
        var alpha = seedAgent("fetch-alpha");
        var beta = seedAgent("fetch-beta");
        var first = seedBinding(alpha, "telegram", "11111", 0);
        var second = seedBinding(alpha, "slack", "U11", 0);
        var third = seedBinding(beta, "telegram", "22222", 0);

        var listed = EntityFetches.of(Agent.class, () -> GET("/api/bindings"));

        assertIsOk(listed.result());
        var agentNameById = new HashMap<Long, String>();
        for (var row : JsonParser.parseString(getContent(listed.result())).getAsJsonArray()) {
            var binding = row.getAsJsonObject();
            agentNameById.put(binding.get("id").getAsLong(), binding.get("agentName").getAsString());
        }
        assertEquals(Map.of(first, "fetch-alpha", second, "fetch-alpha", third, "fetch-beta"), agentNameById);
        assertEquals(0L, listed.fetches(), "each binding's agent must come with the list query, not a select per agent");
    }

    // ==========================================================
    // POST /api/bindings (create)
    // ==========================================================

    @Test
    void createWithValidBodyReturns200AndPersists() {
        login();
        var agentId = seedAgent("alpha");

        var body = """
                {"agentId":%d,"channelType":"telegram","peerId":"54321","priority":3}
                """.formatted(agentId);
        var r = POST("/api/bindings", "application/json", body);
        assertIsOk(r);

        var resp = getContent(r);
        assertTrue(resp.contains("\"channelType\":\"telegram\""), resp);
        assertTrue(resp.contains("\"peerId\":\"54321\""), resp);
        assertTrue(resp.contains("\"priority\":3"), resp);

        // Round-trip via list to confirm persistence
        var listResp = getContent(GET("/api/bindings"));
        assertTrue(listResp.contains("\"peerId\":\"54321\""), listResp);
    }

    @Test
    void createOmittingPriorityDefaultsToZero() {
        login();
        var agentId = seedAgent("alpha");

        var body = """
                {"agentId":%d,"channelType":"web"}
                """.formatted(agentId);
        var r = POST("/api/bindings", "application/json", body);
        assertIsOk(r);
        assertTrue(getContent(r).contains("\"priority\":0"));
    }

    @Test
    void createOmittingPeerIdStoresNull() {
        login();
        var agentId = seedAgent("alpha");

        var body = """
                {"agentId":%d,"channelType":"web","priority":1}
                """.formatted(agentId);
        var r = POST("/api/bindings", "application/json", body);
        assertIsOk(r);
        // peerId field still emitted in BindingView but JSON-null when absent
        assertTrue(getContent(r).contains("\"peerId\":null") || !getContent(r).contains("\"peerId\":\""));
    }

    @Test
    void createExplicitNullPeerIdStoresNull() {
        login();
        var agentId = seedAgent("alpha");

        var body = """
                {"agentId":%d,"channelType":"web","peerId":null}
                """.formatted(agentId);
        var r = POST("/api/bindings", "application/json", body);
        assertIsOk(r);
    }

    @Test
    void createWithUnknownAgentReturns404() {
        login();
        var body = "{\"agentId\":999999,\"channelType\":\"telegram\"}";
        var r = POST("/api/bindings", "application/json", body);
        assertEquals(404, r.status.intValue());
    }

    @Test
    void createRejectsMissingOrNonNumericAgentIdWith400() {
        // Regression (JCLAW-732): an unguarded body.get("agentId").getAsLong()
        // NPE'd on a missing key and threw on a non-numeric/non-primitive one —
        // both surfaced as HTTP 500. Malformed input must yield an actionable 400.
        login();
        // Missing agentId.
        assertStatus(400, POST("/api/bindings", "application/json",
                "{\"channelType\":\"telegram\",\"peerId\":\"123\"}"));
        // Explicit JSON null.
        assertStatus(400, POST("/api/bindings", "application/json",
                "{\"agentId\":null,\"channelType\":\"telegram\"}"));
        // Non-numeric string — getAsLong() threw NumberFormatException.
        assertStatus(400, POST("/api/bindings", "application/json",
                "{\"agentId\":\"abc\",\"channelType\":\"telegram\"}"));
        // Non-primitive (object) — getAsLong() threw UnsupportedOperationException.
        assertStatus(400, POST("/api/bindings", "application/json",
                "{\"agentId\":{},\"channelType\":\"telegram\"}"));
    }

    // ==========================================================
    // PUT /api/bindings/{id} (update)
    // ==========================================================

    @Test
    void updateExistingBindingChangesFields() {
        login();
        var agentId = seedAgent("alpha");
        var bindingId = seedBinding(agentId, "telegram", "old-peer", 0);

        var body = """
                {"peerId":"new-peer","priority":9}
                """;
        var r = PUT("/api/bindings/" + bindingId, "application/json", body);
        assertIsOk(r);

        var resp = getContent(r);
        assertTrue(resp.contains("\"peerId\":\"new-peer\""), resp);
        assertTrue(resp.contains("\"priority\":9"), resp);
    }

    @Test
    void updateCanReassignToDifferentAgent() {
        login();
        var alphaId = seedAgent("alpha");
        var betaId = seedAgent("beta");
        var bindingId = seedBinding(alphaId, "telegram", "peer1", 0);

        var body = """
                {"agentId":%d}
                """.formatted(betaId);
        var r = PUT("/api/bindings/" + bindingId, "application/json", body);
        assertIsOk(r);
        assertTrue(getContent(r).contains("\"agentName\":\"beta\""));
    }

    @Test
    void updateCanChangeChannelType() {
        login();
        var agentId = seedAgent("alpha");
        var bindingId = seedBinding(agentId, "telegram", "peer1", 0);

        var body = "{\"channelType\":\"slack\"}";
        var r = PUT("/api/bindings/" + bindingId, "application/json", body);
        assertIsOk(r);
        assertTrue(getContent(r).contains("\"channelType\":\"slack\""));
    }

    @Test
    void updateExplicitNullPeerIdClears() {
        login();
        var agentId = seedAgent("alpha");
        var bindingId = seedBinding(agentId, "web", "to-be-cleared", 0);

        var body = "{\"peerId\":null}";
        var r = PUT("/api/bindings/" + bindingId, "application/json", body);
        assertIsOk(r);
        var resp = getContent(r);
        assertTrue(resp.contains("\"peerId\":null"), resp);
    }

    @Test
    void updateUnknownBindingReturns404() {
        login();
        var r = PUT("/api/bindings/999999", "application/json", "{}");
        assertEquals(404, r.status.intValue());
    }

    @Test
    void updateWithUnknownAgentIdReturns404() {
        login();
        var agentId = seedAgent("alpha");
        var bindingId = seedBinding(agentId, "telegram", "peer1", 0);

        var body = "{\"agentId\":999999}";
        var r = PUT("/api/bindings/" + bindingId, "application/json", body);
        assertEquals(404, r.status.intValue());
    }

    @Test
    void updateWithNonNumericAgentIdReturns400() {
        // JCLAW-732: a present-but-non-numeric agentId on update must 400, not 500.
        login();
        var agentId = seedAgent("alpha");
        var bindingId = seedBinding(agentId, "telegram", "peer1", 0);

        var r = PUT("/api/bindings/" + bindingId, "application/json", "{\"agentId\":\"abc\"}");
        assertStatus(400, r);
    }

    // ==========================================================
    // DELETE /api/bindings/{id}
    // ==========================================================

    @Test
    void deleteExistingBindingReturns200AndRemovesRow() {
        login();
        var agentId = seedAgent("alpha");
        var bindingId = seedBinding(agentId, "telegram", "peer1", 0);

        var r = DELETE("/api/bindings/" + bindingId);
        assertIsOk(r);
        assertTrue(getContent(r).contains("\"status\":\"ok\""));

        // Confirm gone via list
        var listResp = getContent(GET("/api/bindings"));
        assertEquals("[]", listResp);
    }

    @Test
    void deleteUnknownBindingReturns404() {
        login();
        var r = DELETE("/api/bindings/999999");
        assertEquals(404, r.status.intValue());
    }

    // ==========================================================
    // Resolution order — AgentRouter routes every inbound channel
    // message through these two finders, so the priority this
    // controller persists has to decide which binding wins.
    // ==========================================================

    private static String resolvedAgentName(java.util.function.Supplier<AgentBinding> finder) {
        return services.Tx.run(() -> {
            var b = finder.get();
            return b == null ? null : b.agent.name;
        });
    }

    @Test
    void peerResolutionPicksHighestPriorityBinding() {
        var lowId = seedAgent("low");
        var highId = seedAgent("high");
        // Seeded low-first so insertion order and priority order disagree.
        seedBinding(lowId, "telegram", "shared-peer", 0);
        seedBinding(highId, "telegram", "shared-peer", 7);

        assertEquals("high", resolvedAgentName(
                () -> AgentBinding.findByChannelAndPeer("telegram", "shared-peer")));
    }

    @Test
    void channelWideResolutionPicksHighestPriorityBinding() {
        var lowId = seedAgent("low");
        var highId = seedAgent("high");
        seedBinding(lowId, "web", null, 0);
        seedBinding(highId, "web", null, 4);

        assertEquals("high", resolvedAgentName(
                () -> AgentBinding.findByChannel("web")));
    }
}
