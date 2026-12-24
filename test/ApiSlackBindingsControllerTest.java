import channels.ChannelTransport;
import channels.SlackWebApi;
import com.google.gson.JsonNull;
import com.google.gson.JsonParser;
import models.Agent;
import models.SlackBinding;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.Tx;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Functional HTTP tests for {@code ApiSlackBindingsController} (JCLAW-441).
 * Covers the CRUD surface behind {@code /api/channels/slack/bindings}: the auth
 * boundary, body-validation matrix, the 409 conflict paths (duplicate bot token,
 * agent already bound), secret elision in the projection, and the
 * {@code effectiveRequestUrl}. Mirrors {@code ApiTelegramBindingsControllerTest};
 * companion to {@code WebhookSlackControllerTest} (the webhook side).
 *
 * <p>The controller probes Slack's {@code auth.test} on create (and on a
 * token-changing update) to cache the bot's user id, and {@code conversations.list}
 * for the delivery-scope warning. Both are stubbed for every test to answer as Slack
 * answers a made-up token, {@code invalid_auth}, so no request reaches Slack; a test
 * that needs another answer swaps in its own.
 */
class ApiSlackBindingsControllerTest extends FunctionalTest {

    private static final Field AUTH_TESTER_FIELD;
    private static final Field SCOPE_PROBER_FIELD;
    static {
        try {
            AUTH_TESTER_FIELD = SlackWebApi.class.getDeclaredField("authTester");
            AUTH_TESTER_FIELD.setAccessible(true);
            SCOPE_PROBER_FIELD = SlackWebApi.class.getDeclaredField("scopeProber");
            SCOPE_PROBER_FIELD.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException(e);
        }
    }

    private SlackWebApi.AuthTester liveAuthTester;
    private SlackWebApi.ScopeProber liveScopeProber;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        liveAuthTester = swapAuthTester(_ -> new SlackWebApi.AuthTestResult(false, null, null, null, null,
                "invalid_auth"));
        liveScopeProber = swapScopeProber(_ -> "invalid_auth");
    }

    @AfterEach
    void putBackSlack() {
        swapAuthTester(liveAuthTester);
        swapScopeProber(liveScopeProber);
    }

    private void login() {
        var body = """
                {"username": "admin", "password": "changeme"}
                """;
        var response = POST("/api/auth/login", "application/json", body);
        assertIsOk(response);
    }

    private Long seedAgent(String name) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = name;
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            return agent.id;
        });
    }

    private Long seedDisabledAgent(String name) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = name;
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = false;
            agent.save();
            return agent.id;
        });
    }

    /** Seed a binding directly via the model (no controller probe). */
    private Long seedBinding(Long agentId, String token) {
        return Tx.run(() -> {
            var agent = (Agent) Agent.findById(agentId);
            var b = new SlackBinding();
            b.agent = agent;
            b.botToken = token;
            b.signingSecret = "seed-signing-secret";
            b.transport = ChannelTransport.HTTP;
            b.webhookBaseUrl = "https://example.com";
            b.enabled = true;
            b.save();
            return b.id;
        });
    }

    // ===== Auth gate =====

    @Test
    void listRequiresAuth() {
        assertEquals(401, GET("/api/channels/slack/bindings").status.intValue());
    }

    @Test
    void createRequiresAuth() {
        assertEquals(401, POST("/api/channels/slack/bindings",
                "application/json", "{}").status.intValue());
    }

    @Test
    void updateRequiresAuth() {
        assertEquals(401, PUT("/api/channels/slack/bindings/1",
                "application/json", "{}").status.intValue());
    }

    @Test
    void deleteRequiresAuth() {
        assertEquals(401, DELETE("/api/channels/slack/bindings/1").status.intValue());
    }

    // ===== List =====

    @Test
    void listReturnsEmptyArrayWhenNoBindings() {
        login();
        var response = GET("/api/channels/slack/bindings");
        assertIsOk(response);
        assertContentType("application/json", response);
        assertEquals("[]", getContent(response).trim());
    }

    @Test
    void listReturnsBindingsHidingSecrets() {
        var agentId = seedAgent("sb-agent");
        seedBinding(agentId, "xoxb-secret-bytes");
        login();
        var response = GET("/api/channels/slack/bindings");
        assertIsOk(response);
        var content = getContent(response);
        // BindingView elides botToken/signingSecret/appToken — only presence flags.
        assertFalse(content.contains("xoxb-secret-bytes"),
                "list response should not surface botToken bytes: " + content);
        assertFalse(content.contains("seed-signing-secret"),
                "list response should not surface signingSecret bytes: " + content);
        assertTrue(content.contains("\"hasSigningSecret\":true"),
                "list should flag signing-secret presence: " + content);
        assertTrue(content.contains("\"transport\":\"HTTP\""),
                "list should surface transport: " + content);
        // effectiveRequestUrl carries the binding id appended to the public base.
        assertTrue(content.contains("/api/webhooks/slack/"),
                "list should surface the Events API Request URL: " + content);
    }

    // ===== Create =====

    @Test
    void createRejectsBlankBody() {
        login();
        assertEquals(400, POST("/api/channels/slack/bindings",
                "application/json", "").status.intValue());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidCreateBodies")
    void createRejectsInvalidBody(String name, String body) {
        // Seeding an agent is harmless for the missing/unknown-agentId cases (they
        // reject regardless of what agents exist) and supplies the id the
        // missing-botToken/missing-signingSecret bodies interpolate.
        var agentId = seedAgent("sb-agent");
        login();
        assertEquals(400, POST("/api/channels/slack/bindings",
                "application/json", body.formatted(agentId)).status.intValue());
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> invalidCreateBodies() {
        return java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of("missingBotToken",
                        """
                        {"signingSecret": "s", "agentId": %d}
                        """),
                org.junit.jupiter.params.provider.Arguments.of("missingSigningSecret",
                        """
                        {"botToken": "xoxb-t", "agentId": %d}
                        """),
                org.junit.jupiter.params.provider.Arguments.of("missingAgentId",
                        """
                        {"botToken": "xoxb-t", "signingSecret": "s"}
                        """),
                org.junit.jupiter.params.provider.Arguments.of("unknownAgent",
                        """
                        {"botToken": "xoxb-t", "signingSecret": "s", "agentId": 9999999}
                        """));
    }

    @Test
    void createRejectsDisabledAgent() {
        var disabledAgentId = seedDisabledAgent("disabled-agent");
        login();
        var body = """
                {"botToken": "xoxb-t", "signingSecret": "s", "agentId": %d}
                """.formatted(disabledAgentId);
        assertEquals(400, POST("/api/channels/slack/bindings",
                "application/json", body).status.intValue());
    }

    @Test
    void createRejectsMainAgentWithoutOwner() {
        // JCLAW-354: the main agent has full system access, so a binding to it must set
        // an owner user id — a random workspace user must not be able to reach it. The
        // guard runs before the identity probe, so no network call is made.
        var agentId = seedAgent("main");
        login();
        var body = """
                {"botToken": "xoxb-t", "signingSecret": "s", "agentId": %d}
                """.formatted(agentId);
        assertEquals(400, POST("/api/channels/slack/bindings",
                "application/json", body).status.intValue());
    }

    @Test
    void createRejectsSocketBindingWithoutAppToken() {
        // JCLAW-351: Socket Mode authenticates the WebSocket with an app-level token, so
        // a SOCKET binding must supply one (and needs no signing secret). The guard runs
        // before the identity probe — no network call.
        var agentId = seedAgent("sb-agent");
        login();
        var body = """
                {"botToken": "xoxb-t", "transport": "SOCKET", "agentId": %d}
                """.formatted(agentId);
        assertEquals(400, POST("/api/channels/slack/bindings",
                "application/json", body).status.intValue());
    }

    @Test
    void createConflictsOnDuplicateBotToken() {
        var firstAgentId = seedAgent("agent-a");
        var secondAgentId = seedAgent("agent-b");
        seedBinding(firstAgentId, "xoxb-duplicate");
        login();
        var body = """
                {"botToken": "xoxb-duplicate", "signingSecret": "s", "agentId": %d}
                """.formatted(secondAgentId);
        // Conflict is detected before the auth.test probe — no network.
        assertEquals(409, POST("/api/channels/slack/bindings",
                "application/json", body).status.intValue());
    }

    @Test
    void createConflictsWhenAgentAlreadyBound() {
        // Privacy invariant: one agent → one binding (memory is scoped per agent
        // so re-binding would leak memories across workspaces).
        var agentId = seedAgent("shared-agent");
        var firstId = seedBinding(agentId, "xoxb-first");
        login();
        var body = """
                {"botToken": "xoxb-second", "signingSecret": "s", "agentId": %d}
                """.formatted(agentId);
        var sent = sendCountingAuthTests(() -> POST("/api/channels/slack/bindings", "application/json", body));
        assertAgentAlreadyBound(sent.response(), "shared-agent");
        assertEquals(List.of(Map.of(firstId, agentId), 0), List.of(agentIdByBindingId(), sent.authTests()),
                "the refusal must save nothing and probe auth.test never");
    }

    /** The 409 an agent already backing a Slack binding gets, with that code's own template row. */
    private static void assertAgentAlreadyBound(Http.Response response, String agentName) {
        assertEquals(409, response.status.intValue());
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(List.of("agent_already_bound",
                        "Agent '" + agentName + "' is already bound to another Slack binding",
                        "That agent already backs another binding on this channel."),
                List.of(body.get("code").getAsString(), body.get("message").getAsString(),
                        body.getAsJsonObject("template").get("whatBroke").getAsString()));
    }

    /** Every Slack binding's agent id, by binding id. */
    private static Map<Long, Long> agentIdByBindingId() {
        return Tx.run(() -> {
            List<SlackBinding> bindings = SlackBinding.findAll();
            return bindings.stream().collect(Collectors.toMap(b -> b.id, b -> b.agent.id));
        });
    }

    private record Sent(Http.Response response, int authTests) {}

    /** Sends {@code request} with Slack's {@code auth.test} stubbed, counting the probes it made. */
    private static Sent sendCountingAuthTests(Supplier<Http.Response> request) {
        var calls = new AtomicInteger();
        var live = swapAuthTester(token -> {
            calls.incrementAndGet();
            return new SlackWebApi.AuthTestResult(false, null, null, null, null, "invalid_auth");
        });
        try {
            return new Sent(request.get(), calls.get());
        } finally {
            swapAuthTester(live);
        }
    }

    private static SlackWebApi.AuthTester swapAuthTester(SlackWebApi.AuthTester next) {
        try {
            var previous = (SlackWebApi.AuthTester) AUTH_TESTER_FIELD.get(null);
            AUTH_TESTER_FIELD.set(null, next);
            return previous;
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void createSucceedsElidesSecretsDefaultsHttpAndBuildsRequestUrl() {
        // The one success-path test that exercises the create endpoint end to end
        // (and the best-effort auth.test probe). Asserts the projection contract:
        // secrets elided, presence flagged, HTTP default, and the Request URL.
        var agentId = seedAgent("sb-agent");
        login();
        var body = """
                {"botToken": "xoxb-create-success", "signingSecret": "shh-sec-xyz",
                 "agentId": %d, "webhookBaseUrl": "https://example.com"}
                """.formatted(agentId);
        var response = POST("/api/channels/slack/bindings", "application/json", body);
        assertIsOk(response);
        assertContentType("application/json", response);
        var content = getContent(response);
        assertFalse(content.contains("xoxb-create-success"),
                "create response must elide botToken: " + content);
        assertFalse(content.contains("shh-sec-xyz"),
                "create response must elide signingSecret: " + content);
        assertTrue(content.contains("\"hasSigningSecret\":true"),
                "create response should flag signingSecret presence: " + content);
        assertTrue(content.contains("\"transport\":\"HTTP\""),
                "default transport should be HTTP: " + content);
        assertTrue(content.contains("/api/webhooks/slack/"),
                "create response should carry the Events API Request URL: " + content);
    }

    // ===== Update =====

    @Test
    void updateReturns404ForUnknownBinding() {
        login();
        assertEquals(404, PUT("/api/channels/slack/bindings/9999999",
                "application/json", "{}").status.intValue());
    }

    @Test
    void updateRejectsBlankBody() {
        var agentId = seedAgent("sb-agent");
        var bindingId = seedBinding(agentId, "xoxb-t");
        login();
        assertEquals(400, PUT("/api/channels/slack/bindings/" + bindingId,
                "application/json", "").status.intValue());
    }

    @Test
    void updateAcceptsEnabledToggle() {
        // Toggling enabled doesn't change the token, so no auth.test probe runs.
        var agentId = seedAgent("sb-agent");
        var bindingId = seedBinding(agentId, "xoxb-t");
        login();
        var response = PUT("/api/channels/slack/bindings/" + bindingId,
                "application/json", "{\"enabled\": false}");
        assertIsOk(response);
        assertTrue(getContent(response).contains("\"enabled\":false"),
                "update should surface the toggled enabled state: " + getContent(response));
    }

    @Test
    void updateLeavesSigningSecretWhenOmitted() {
        // Omitting signingSecret (or sending blank) keeps the stored one — the
        // required secret is never nulled out. hasSigningSecret stays true.
        var agentId = seedAgent("sb-agent");
        var bindingId = seedBinding(agentId, "xoxb-t");
        login();
        var response = PUT("/api/channels/slack/bindings/" + bindingId,
                "application/json", "{\"enabled\": true}");
        assertIsOk(response);
        assertTrue(getContent(response).contains("\"hasSigningSecret\":true"),
                "omitting signingSecret must keep the stored secret: " + getContent(response));
    }

    @Test
    void updateConflictsOnSwapToTokenAlreadyUsed() {
        var aId = seedAgent("a");
        var bId = seedAgent("b");
        seedBinding(aId, "xoxb-AAA");
        var bBindingId = seedBinding(bId, "xoxb-BBB");
        login();
        // Attempt to change binding B's token to the one A already has.
        var response = PUT("/api/channels/slack/bindings/" + bBindingId,
                "application/json", "{\"botToken\": \"xoxb-AAA\"}");
        assertEquals(409, response.status.intValue());
    }

    @Test
    void updateConflictsOnReassignToAgentAlreadyBound() {
        var aId = seedAgent("a");
        var bId = seedAgent("b");
        var aBindingId = seedBinding(aId, "xoxb-AAA");
        var bBindingId = seedBinding(bId, "xoxb-BBB");
        login();
        // Attempt to reassign binding B to agent A — A is already bound.
        var sent = sendCountingAuthTests(() -> PUT("/api/channels/slack/bindings/" + bBindingId,
                "application/json", "{\"agentId\": %d}".formatted(aId)));
        assertAgentAlreadyBound(sent.response(), "a");
        assertEquals(List.of(Map.of(aBindingId, aId, bBindingId, bId), 0),
                List.of(agentIdByBindingId(), sent.authTests()),
                "the refusal must leave binding B on its agent and probe auth.test never");
    }

    @Test
    void updateAcceptsReassignWhenAgentBoundIsItself() {
        // Reassigning a binding "to itself" must NOT trip the agent-already-bound
        // 409 — the conflict check filters by (agent matches AND id != current).
        var agentId = seedAgent("sb-agent");
        var bindingId = seedBinding(agentId, "xoxb-t");
        login();
        var response = PUT("/api/channels/slack/bindings/" + bindingId,
                "application/json", "{\"agentId\": %d}".formatted(agentId));
        assertIsOk(response);
    }

    // ===== Delete =====

    @Test
    void deleteReturns404ForUnknownBinding() {
        login();
        assertEquals(404, DELETE("/api/channels/slack/bindings/9999999").status.intValue());
    }

    @Test
    void deleteRemovesBinding() {
        var agentId = seedAgent("sb-agent");
        var bindingId = seedBinding(agentId, "xoxb-t");
        login();
        var response = DELETE("/api/channels/slack/bindings/" + bindingId);
        assertIsOk(response);
        assertTrue(getContent(response).contains("\"status\":\"ok\""),
                "delete should report ok: " + getContent(response));
        var list = GET("/api/channels/slack/bindings");
        assertIsOk(list);
        assertEquals("[]", getContent(list).trim());
    }

    // ===== JCLAW-707: test() health probe, effectiveRequestUrl null branches, and
    // update-helper branches. Seeds use a BLANK bot token so the delivery-scope /
    // auth.test probes short-circuit with no network (SlackWebApi returns early for
    // a blank token) — validation/conflict/null-url cases never reach the probe. =====

    /** Seed a SOCKET binding (app token, no signing secret) directly via the model. */
    private Long seedSocketBinding(Long agentId, String token) {
        return Tx.run(() -> {
            var agent = (Agent) Agent.findById(agentId);
            var b = new SlackBinding();
            b.agent = agent;
            b.botToken = token;
            b.appToken = "xapp-seed";
            b.signingSecret = "seed-socket-secret"; // signing_secret is NOT NULL even for SOCKET
            b.transport = ChannelTransport.SOCKET;
            b.webhookBaseUrl = "https://example.com";
            b.enabled = true;
            b.save();
            return b.id;
        });
    }

    /** Seed an HTTP binding with no public base URL (effectiveRequestUrl must be null). */
    private Long seedBindingNoBaseUrl(Long agentId, String token) {
        return Tx.run(() -> {
            var agent = (Agent) Agent.findById(agentId);
            var b = new SlackBinding();
            b.agent = agent;
            b.botToken = token;
            b.signingSecret = "seed-signing-secret";
            b.transport = ChannelTransport.HTTP;
            b.webhookBaseUrl = null;
            b.enabled = true;
            b.save();
            return b.id;
        });
    }

    /** Seed the main agent + an owner-scoped HTTP binding; returns the binding id. */
    private Long seedMainAgentOwnerBinding() {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "main";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var b = new SlackBinding();
            b.agent = agent;
            b.botToken = "";
            b.signingSecret = "seed-signing-secret";
            b.transport = ChannelTransport.HTTP;
            b.webhookBaseUrl = "https://example.com";
            b.ownerUserId = "U-owner";
            b.enabled = true;
            b.save();
            return b.id;
        });
    }

    @Test
    void testEndpointReturns404ForUnknownBinding() {
        login();
        assertEquals(404, POST("/api/channels/slack/bindings/9999999/test",
                "application/json", "{}").status.intValue());
    }

    @Test
    void testEndpointReportsOkFalseForBlankToken() {
        // A blank bot token fails auth.test WITHOUT a network call (SlackWebApi
        // short-circuits blank tokens), so the health probe returns ok=false — the
        // endpoint's failure verdict, surfaced at HTTP 200.
        var agentId = seedAgent("sb-test-probe");
        var bindingId = seedBinding(agentId, "");
        login();
        var response = POST("/api/channels/slack/bindings/" + bindingId + "/test",
                "application/json", "{}");
        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertFalse(obj.get("ok").getAsBoolean(),
                "a blank bot token must report ok=false from the health probe: " + getContent(response));
    }

    @Test
    void listOmitsRequestUrlForSocketBinding() {
        // effectiveRequestUrl is null for a non-HTTP (SOCKET) binding — Socket Mode
        // needs no public Request URL.
        var agentId = seedAgent("sb-socket");
        seedSocketBinding(agentId, "xoxb-socket");
        login();
        var arr = JsonParser.parseString(getContent(GET("/api/channels/slack/bindings")))
                .getAsJsonArray();
        assertEquals(1, arr.size());
        var row = arr.get(0).getAsJsonObject();
        assertEquals("SOCKET", row.get("transport").getAsString());
        assertTrue(row.get("effectiveRequestUrl").isJsonNull(),
                "a SOCKET binding must expose no Events API Request URL: " + row);
    }

    @Test
    void listOmitsRequestUrlWhenBaseUrlMissing() {
        // effectiveRequestUrl is null for an HTTP binding with no public base URL.
        var agentId = seedAgent("sb-nobase");
        seedBindingNoBaseUrl(agentId, "xoxb-nobase");
        login();
        var arr = JsonParser.parseString(getContent(GET("/api/channels/slack/bindings")))
                .getAsJsonArray();
        var row = arr.get(0).getAsJsonObject();
        assertTrue(row.get("effectiveRequestUrl").isJsonNull(),
                "an HTTP binding without a base URL must expose no Request URL: " + row);
    }

    @Test
    void updateRebuildsRequestUrlAndSetsOptionalFields() {
        // Update webhookBaseUrl + replyToMode + ownerUserId on an HTTP binding.
        // effectiveRequestUrl must be recomputed against the new base.
        var agentId = seedAgent("sb-optional");
        var bindingId = seedBinding(agentId, "");
        login();
        var response = PUT("/api/channels/slack/bindings/" + bindingId, "application/json",
                "{\"webhookBaseUrl\": \"https://new.example.org\", \"replyToMode\": \"thread\", \"ownerUserId\": \"U12345\"}");
        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals("thread", obj.get("replyToMode").getAsString());
        assertEquals("U12345", obj.get("ownerUserId").getAsString());
        assertEquals("https://new.example.org/api/webhooks/slack/" + bindingId,
                obj.get("effectiveRequestUrl").getAsString(),
                "effectiveRequestUrl must be rebuilt from the updated base: " + obj);
    }

    @Test
    void updateWithBlankBotTokenIsANoOp() {
        // applyBotTokenUpdate returns false for a blank token (never nulls the
        // required stored one), so the binding still saves and the sibling field
        // still applies.
        var agentId = seedAgent("sb-blank-token");
        var bindingId = seedBinding(agentId, "xoxb-real-stored-token");
        login();
        var response = PUT("/api/channels/slack/bindings/" + bindingId,
                "application/json", "{\"botToken\": \"\", \"enabled\": false}");
        assertIsOk(response);
        var obj = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertFalse(obj.get("enabled").getAsBoolean(),
                "the sibling enabled toggle must still apply: " + obj);
        var storedToken = Tx.run(() ->
                ((SlackBinding) SlackBinding.findById(bindingId)).botToken);
        assertEquals("xoxb-real-stored-token", storedToken,
                "a blank botToken update must PRESERVE the stored token, never null it");
    }

    @Test
    void updateReassignsToDifferentUnboundAgent() {
        var agentA = seedAgent("sb-from");
        var bindingId = seedBinding(agentA, "");
        var agentB = seedAgent("sb-to");
        login();
        var response = PUT("/api/channels/slack/bindings/" + bindingId,
                "application/json", "{\"agentId\": %d}".formatted(agentB));
        assertIsOk(response);
        assertTrue(getContent(response).contains("\"agentName\":\"sb-to\""),
                "reassigning to an unbound agent must update the binding: " + getContent(response));
    }

    @Test
    void updateRejectsUnknownAgentIdWith400() {
        var agentId = seedAgent("sb-unknown-reassign");
        var bindingId = seedBinding(agentId, "");
        login();
        var response = PUT("/api/channels/slack/bindings/" + bindingId,
                "application/json", "{\"agentId\": 9999999}");
        assertEquals(400, response.status.intValue());
    }

    @Test
    void updateRejectsClearingOwnerOnMainAgentBinding() {
        // JCLAW-354: a main-agent binding must keep an owner user id — clearing it
        // on update is rejected with 400 (the guard runs before save, no network).
        var bindingId = seedMainAgentOwnerBinding();
        login();
        var response = PUT("/api/channels/slack/bindings/" + bindingId,
                "application/json", "{\"ownerUserId\": \"\"}");
        assertEquals(400, response.status.intValue());
    }

    // ===== JF-889: the bot's name, which the Queue panel shows, is what auth.test last answered for the token =====

    private static final SlackWebApi.AuthTestResult NAMED = new SlackWebApi.AuthTestResult(true, "UBOT889", "T889",
            "Harbour", "Harbour Bookings", null);
    private static final SlackWebApi.AuthTestResult REFUSED = new SlackWebApi.AuthTestResult(false, null, null, null,
            null, "invalid_auth");

    private Long seedNamedBinding(Long agentId, String token, String botName) {
        var id = seedBinding(agentId, token);
        Tx.run(() -> {
            var b = (SlackBinding) SlackBinding.findById(id);
            b.botName = botName;
            b.save();
        });
        return id;
    }

    private static String storedBotName(Long bindingId) {
        return Tx.run(() -> ((SlackBinding) SlackBinding.findById(bindingId)).botName);
    }

    /**
     * Sends {@code request} with auth.test answering {@code answer}, users.info naming the bot and the scope probe
     * stubbed, counting probes.
     */
    private static Sent sendWithAuthTest(SlackWebApi.AuthTestResult answer, Supplier<Http.Response> request) {
        try (var _ = SlackUserInfoFixture.answering((_, _) -> SlackUserInfoFixture.named("Harbour Bookings"))) {
            return sendWithAuthTestAndUsersInfo(answer, request);
        }
    }

    private static Sent sendWithAuthTestAndUsersInfo(SlackWebApi.AuthTestResult answer,
                                                     Supplier<Http.Response> request) {
        var calls = new AtomicInteger();
        var liveAuth = swapAuthTester(token -> {
            calls.incrementAndGet();
            return answer;
        });
        var liveScopes = swapScopeProber(token -> null);
        try {
            return new Sent(request.get(), calls.get());
        } finally {
            swapAuthTester(liveAuth);
            swapScopeProber(liveScopes);
        }
    }

    private static final String USERS_READ_MISSING = "This Slack app is missing the users:read scope, so the Queue "
            + "cannot show who sent a waiting message. Add users:read under OAuth & Permissions → Bot Token Scopes, "
            + "then reinstall the app to the workspace: Slack grants a new scope only when the app is reinstalled.";

    @Test
    void aTestWhoseTokenLacksUsersReadSaysToAddItAndReinstallTheApp() {
        var bindingId = seedNamedBinding(seedAgent("sb-users-read-missing"), "jf1246-token-scopeless", "Old Bot");
        login();
        try (var slack = SlackUserInfoFixture.answering((_, _) -> SlackUserInfoFixture.refused("missing_scope"))) {
            var sent = sendWithAuthTestAndUsersInfo(NAMED, () -> POST(
                    "/api/channels/slack/bindings/" + bindingId + "/test", "application/json", "{}"));

            assertIsOk(sent.response());
            assertEquals(JsonParser.parseString("""
                    {"ok":true,"botUserId":"UBOT889","teamId":"T889","teamName":"Harbour","botName":"Harbour Bookings",
                     "error":null,"scopeWarning":"%s"}""".formatted(USERS_READ_MISSING)),
                    JsonParser.parseString(getContent(sent.response())));
            assertEquals(List.of("UBOT889"), slack.asked(), "users.info asks about the bot's own user");
        }
    }

    @Test
    void aTestWhoseTokenHasUsersReadWarnsOfNothing() {
        var bindingId = seedNamedBinding(seedAgent("sb-users-read-ok"), "jf1246-token-scoped", "Old Bot");
        login();
        try (var slack = SlackUserInfoFixture.answering((_, _) -> SlackUserInfoFixture.named("Harbour Bookings"))) {
            var sent = sendWithAuthTestAndUsersInfo(NAMED, () -> POST(
                    "/api/channels/slack/bindings/" + bindingId + "/test", "application/json", "{}"));

            assertIsOk(sent.response());
            assertEquals(JsonParser.parseString("""
                    {"ok":true,"botUserId":"UBOT889","teamId":"T889","teamName":"Harbour","botName":"Harbour Bookings",
                     "error":null,"scopeWarning":null}"""), JsonParser.parseString(getContent(sent.response())));
            assertEquals(List.of("UBOT889"), slack.asked());
        }
    }

    @Test
    void aTestWhoseUsersInfoCallFailsOtherwiseWarnsOfNothing() {
        var bindingId = seedNamedBinding(seedAgent("sb-users-read-down"), "jf1246-token-down", "Old Bot");
        login();
        try (var _ = SlackUserInfoFixture.answering((_, _) -> {
            throw new IllegalStateException("connection reset");
        })) {
            var sent = sendWithAuthTestAndUsersInfo(NAMED, () -> POST(
                    "/api/channels/slack/bindings/" + bindingId + "/test", "application/json", "{}"));

            assertIsOk(sent.response());
            assertEquals(JsonNull.INSTANCE,
                    JsonParser.parseString(getContent(sent.response())).getAsJsonObject().get("scopeWarning"));
        }
    }

    @Test
    void aTestWhoseTokenFailsAsksUsersInfoNothing() {
        var bindingId = seedNamedBinding(seedAgent("sb-users-read-refused"), "jf1246-token-refused", "Old Bot");
        login();
        try (var slack = SlackUserInfoFixture.answering((_, _) -> SlackUserInfoFixture.refused("missing_scope"))) {
            var sent = sendWithAuthTestAndUsersInfo(REFUSED, () -> POST(
                    "/api/channels/slack/bindings/" + bindingId + "/test", "application/json", "{}"));

            assertIsOk(sent.response());
            assertEquals(JsonParser.parseString("""
                    {"ok":false,"botUserId":null,"teamId":null,"teamName":null,"botName":null,
                     "error":"invalid_auth","scopeWarning":null}"""), JsonParser.parseString(getContent(sent.response())));
            assertEquals(List.of(), slack.asked());
        }
    }

    private static SlackWebApi.ScopeProber swapScopeProber(SlackWebApi.ScopeProber next) {
        try {
            var previous = (SlackWebApi.ScopeProber) SCOPE_PROBER_FIELD.get(null);
            SCOPE_PROBER_FIELD.set(null, next);
            return previous;
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void createStoresTheBotNameAuthTestGave() {
        var agentId = seedAgent("sb-name-create");
        login();
        var body = """
                {"botToken": "jf889-token-create", "signingSecret": "s", "agentId": %d}
                """.formatted(agentId);
        var sent = sendWithAuthTest(NAMED, () -> POST("/api/channels/slack/bindings", "application/json", body));
        assertIsOk(sent.response());
        var id = JsonParser.parseString(getContent(sent.response())).getAsJsonObject().get("id").getAsLong();
        assertEquals("Harbour Bookings", storedBotName(id));
    }

    @Test
    void aTokenChangeStoresTheNewBotsName() {
        var bindingId = seedNamedBinding(seedAgent("sb-name-swap"), "jf889-token-old", "Old Bot");
        login();
        var sent = sendWithAuthTest(NAMED, () -> PUT("/api/channels/slack/bindings/" + bindingId,
                "application/json", "{\"botToken\": \"jf889-token-new\"}"));
        assertIsOk(sent.response());
        assertEquals(List.of(1, "Harbour Bookings"), List.of(sent.authTests(), storedBotName(bindingId)));
    }

    @Test
    void aTokenChangeWhoseProbeFailsClearsTheOldBotsName() {
        var bindingId = seedNamedBinding(seedAgent("sb-name-swap-bad"), "jf889-token-old", "Old Bot");
        login();
        var sent = sendWithAuthTest(REFUSED, () -> PUT("/api/channels/slack/bindings/" + bindingId,
                "application/json", "{\"botToken\": \"jf889-token-new\"}"));
        assertIsOk(sent.response());
        assertEquals(1, sent.authTests());
        assertNull(storedBotName(bindingId));
    }

    @Test
    void anUpdateThatKeepsTheTokenProbesNothingAndKeepsTheName() {
        var bindingId = seedNamedBinding(seedAgent("sb-name-keep"), "jf889-token-kept", "Old Bot");
        login();
        var sent = sendWithAuthTest(NAMED, () -> PUT("/api/channels/slack/bindings/" + bindingId,
                "application/json", "{\"botToken\": \"jf889-token-kept\", \"enabled\": false}"));
        assertIsOk(sent.response());
        assertEquals(List.of(0, "Old Bot"), List.of(sent.authTests(), storedBotName(bindingId)));
    }

    @Test
    void aTestThatSucceedsRefreshesTheBotName() {
        var bindingId = seedNamedBinding(seedAgent("sb-name-test"), "jf889-token-test", "Old Bot");
        login();
        var sent = sendWithAuthTest(NAMED, () -> POST("/api/channels/slack/bindings/" + bindingId + "/test",
                "application/json", "{}"));
        assertIsOk(sent.response());
        assertEquals("Harbour Bookings", storedBotName(bindingId));
    }

    @Test
    void aTestThatFailsKeepsTheBotName() {
        var bindingId = seedNamedBinding(seedAgent("sb-name-test-bad"), "jf889-token-test", "Old Bot");
        login();
        var sent = sendWithAuthTest(REFUSED, () -> POST("/api/channels/slack/bindings/" + bindingId + "/test",
                "application/json", "{}"));
        assertIsOk(sent.response());
        assertEquals(List.of(1, "Old Bot"), List.of(sent.authTests(), storedBotName(bindingId)));
    }
}
