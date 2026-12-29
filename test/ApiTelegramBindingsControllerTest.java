import channels.ChannelTransport;
import channels.TelegramChannel;
import channels.TelegramPollingRunner;
import channels.TelegramPollingRunnerTestHooks;
import com.google.gson.JsonParser;
import jobs.TelegramCommandsRegistrationJob;
import models.Agent;
import models.TelegramBinding;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.Tx;

import java.util.List;

/**
 * Functional HTTP tests for {@code ApiTelegramBindingsController} (JCLAW-313).
 * Covers the CRUD surface behind {@code /api/channels/telegram/bindings},
 * including the auth boundary, body-validation matrix, and the 409 conflict
 * paths (duplicate bot token, agent already bound). The controller calls
 * {@link TelegramPollingRunner#reconcile} after each mutation, which registers
 * its sessions with an {@link InMemoryPollingApp}; its Bot API calls go to a
 * {@link MockTelegramServer}.
 *
 * <p>Companion to {@code WebhookControllerTest} (webhook side) — this file
 * owns the admin API side.
 */
class ApiTelegramBindingsControllerTest extends FunctionalTest {

    /** The tokens a save or a delete calls Telegram with, but for the tests that count the calls on a mock of their own. */
    private static final List<String> TOKENS = List.of("111:tok", "200:tok", "300:tok", "378:tok", "378b:tok",
            "378c:tok", "400:tok");

    private InMemoryPollingApp pollingApp;
    private MockTelegramServer telegram;

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        pollingApp = new InMemoryPollingApp();
        TelegramPollingRunnerTestHooks.setApp(pollingApp);
        telegram = new MockTelegramServer();
        telegram.start();
        TOKENS.forEach(token -> TelegramChannel.installForTest(token, telegram.telegramUrl()));
    }

    @AfterEach
    void teardown() {
        // Not TelegramPollingRunner.stop(): it ends the one SCHEDULER, which a later class's re-reconciles need.
        TelegramPollingRunnerTestHooks.clear();
        pollingApp.shutdownExecutors();
        TOKENS.forEach(TelegramChannel::clearForTest);
        telegram.close();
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

    private Long seedBinding(Long agentId, String token, String tgUserId) {
        return Tx.run(() -> {
            var agent = (Agent) Agent.findById(agentId);
            var b = new TelegramBinding();
            b.agent = agent;
            b.botToken = token;
            b.telegramUserId = tgUserId;
            b.transport = ChannelTransport.WEBHOOK;
            b.webhookSecret = "ws-secret";
            b.webhookBaseUrl = "https://example.com/tg";
            b.enabled = true;
            b.save();
            return b.id;
        });
    }

    // ===== Auth gate =====

    @Test
    void listRequiresAuth() {
        var response = GET("/api/channels/telegram/bindings");
        assertEquals(401, response.status.intValue());
    }

    @Test
    void createRequiresAuth() {
        var response = POST("/api/channels/telegram/bindings",
                "application/json", "{}");
        assertEquals(401, response.status.intValue());
    }

    @Test
    void updateRequiresAuth() {
        var response = PUT("/api/channels/telegram/bindings/1",
                "application/json", "{}");
        assertEquals(401, response.status.intValue());
    }

    @Test
    void deleteRequiresAuth() {
        var response = DELETE("/api/channels/telegram/bindings/1");
        assertEquals(401, response.status.intValue());
    }

    // ===== List =====

    @Test
    void listReturnsEmptyArrayWhenNoBindings() {
        login();
        var response = GET("/api/channels/telegram/bindings");
        assertIsOk(response);
        assertContentType("application/json", response);
        assertEquals("[]", getContent(response).trim());
    }

    @Test
    void listReturnsBindingsHidingSecrets() {
        var agentId = seedAgent("tg-agent");
        seedBinding(agentId, "111:tok", "42");
        login();
        var response = GET("/api/channels/telegram/bindings");
        assertIsOk(response);
        var content = getContent(response);
        // BindingView projects botToken/webhookSecret as elided fields —
        // botToken must not appear in the payload.
        assertFalse(content.contains("111:tok"),
                "list response should not surface botToken bytes: " + content);
        assertTrue(content.contains("\"telegramUserId\":\"42\""),
                "list should include telegramUserId: " + content);
        assertTrue(content.contains("\"hasWebhookSecret\":true"),
                "list should flag webhook-secret presence: " + content);
        assertTrue(content.contains("\"transport\":\"WEBHOOK\""),
                "list should surface transport: " + content);
    }

    // ===== Create =====

    @Test
    void createRejectsBlankBody() {
        login();
        var response = POST("/api/channels/telegram/bindings",
                "application/json", "");
        assertEquals(400, response.status.intValue());
    }

    @Test
    void createRejectsMissingBotToken() {
        var agentId = seedAgent("tg-agent");
        login();
        var body = """
                {"agentId": %d, "telegramUserId": "42"}
                """.formatted(agentId);
        var response = POST("/api/channels/telegram/bindings",
                "application/json", body);
        assertEquals(400, response.status.intValue());
    }

    @Test
    void createRejectsMissingAgentId() {
        login();
        var body = """
                {"botToken": "111:tok", "telegramUserId": "42"}
                """;
        var response = POST("/api/channels/telegram/bindings",
                "application/json", body);
        assertEquals(400, response.status.intValue());
    }

    @Test
    void createRejectsNonNumericTelegramUserId() {
        var agentId = seedAgent("tg-agent");
        login();
        var body = """
                {"botToken": "111:tok", "agentId": %d, "telegramUserId": "abc"}
                """.formatted(agentId);
        var response = POST("/api/channels/telegram/bindings",
                "application/json", body);
        assertEquals(400, response.status.intValue());
    }

    @Test
    void createRejectsUnknownAgent() {
        login();
        var body = """
                {"botToken": "111:tok", "agentId": 9999999, "telegramUserId": "42"}
                """;
        var response = POST("/api/channels/telegram/bindings",
                "application/json", body);
        assertEquals(400, response.status.intValue());
    }

    @Test
    void createRejectsDisabledAgent() {
        var disabledAgentId = seedDisabledAgent("disabled-agent");
        login();
        var body = """
                {"botToken": "111:tok", "agentId": %d, "telegramUserId": "42"}
                """.formatted(disabledAgentId);
        var response = POST("/api/channels/telegram/bindings",
                "application/json", body);
        assertEquals(400, response.status.intValue());
    }

    @Test
    void createConflictsOnDuplicateBotToken() {
        var firstAgentId = seedAgent("agent-a");
        var secondAgentId = seedAgent("agent-b");
        seedBinding(firstAgentId, "duplicate:tok", "1");
        login();
        var body = """
                {"botToken": "duplicate:tok", "agentId": %d, "telegramUserId": "2"}
                """.formatted(secondAgentId);
        var response = POST("/api/channels/telegram/bindings",
                "application/json", body);
        assertEquals(409, response.status.intValue());
    }

    @Test
    void createConflictsWhenAgentAlreadyBound() {
        // Privacy invariant: one agent → one binding (memory is scoped per
        // agent so re-binding would leak memories across users).
        var agentId = seedAgent("shared-agent");
        seedBinding(agentId, "111:tok", "1");
        login();
        var body = """
                {"botToken": "222:tok", "agentId": %d, "telegramUserId": "2"}
                """.formatted(agentId);
        var response = POST("/api/channels/telegram/bindings",
                "application/json", body);
        assertAgentAlreadyBound(response);
    }

    /** The 409 an agent already backing a binding on this channel gets, with that code's own template row. */
    private static void assertAgentAlreadyBound(Http.Response response) {
        assertEquals(409, response.status.intValue());
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(List.of("agent_already_bound", "That agent already backs another binding on this channel."),
                List.of(body.get("code").getAsString(), body.getAsJsonObject("template").get("whatBroke").getAsString()));
    }

    @Test
    void createSucceedsAndReturnsViewWithoutSecrets() {
        var agentId = seedAgent("tg-agent");
        login();
        var body = """
                {"botToken": "200:tok", "agentId": %d, "telegramUserId": "42",
                 "transport": "WEBHOOK", "webhookSecret": "ws", "webhookBaseUrl": "https://example.com/tg"}
                """.formatted(agentId);
        var response = POST("/api/channels/telegram/bindings",
                "application/json", body);
        assertIsOk(response);
        assertContentType("application/json", response);
        var content = getContent(response);
        assertFalse(content.contains("200:tok"),
                "create response must elide botToken: " + content);
        assertFalse(content.contains("\"ws\""),
                "create response must elide webhookSecret: " + content);
        assertTrue(content.contains("\"hasWebhookSecret\":true"),
                "create response should flag webhookSecret presence: " + content);
        assertTrue(content.contains("\"telegramUserId\":\"42\""),
                "create response should surface telegramUserId: " + content);
    }

    // ===== JCLAW-378: per-binding setting overrides =====

    @Test
    void createAcceptsAndReturnsPerBindingOverrides() {
        var agentId = seedAgent("tg-overrides-agent");
        login();
        // enabled=false keeps post-mutation reconcile() off the network.
        var body = """
                {"botToken": "378:tok", "agentId": %d, "telegramUserId": "42",
                 "enabled": false,
                 "replyToMode": "all", "errorReplyPolicy": "silent", "notifierCooldownMs": 12345}
                """.formatted(agentId);
        var response = POST("/api/channels/telegram/bindings",
                "application/json", body);
        assertIsOk(response);
        var content = getContent(response);
        assertTrue(content.contains("\"replyToMode\":\"all\""),
                "create response should surface replyToMode: " + content);
        assertTrue(content.contains("\"errorReplyPolicy\":\"silent\""),
                "create response should surface errorReplyPolicy: " + content);
        assertTrue(content.contains("\"notifierCooldownMs\":12345"),
                "create response should surface notifierCooldownMs: " + content);

        // Persisted verbatim.
        var persisted = Tx.run(() -> TelegramBinding.findByBotToken("378:tok"));
        assertNotNull(persisted);
        assertEquals("all", persisted.replyToMode);
        assertEquals("silent", persisted.errorReplyPolicy);
        assertEquals(12345L, persisted.notifierCooldownMs);
    }

    @Test
    void createOmittingOverridesLeavesThemNull() {
        var agentId = seedAgent("tg-no-overrides-agent");
        login();
        var body = """
                {"botToken": "378b:tok", "agentId": %d, "telegramUserId": "7", "enabled": false}
                """.formatted(agentId);
        var response = POST("/api/channels/telegram/bindings",
                "application/json", body);
        assertIsOk(response);
        var persisted = Tx.run(() -> TelegramBinding.findByBotToken("378b:tok"));
        assertNotNull(persisted);
        assertNull(persisted.replyToMode, "omitted replyToMode must stay null (config fallback)");
        assertNull(persisted.errorReplyPolicy);
        assertNull(persisted.notifierCooldownMs);
    }

    @Test
    void updateChangesAndClearsPerBindingOverrides() {
        var agentId = seedAgent("tg-update-overrides-agent");
        var bindingId = seedBinding(agentId, "378c:tok", "42");
        login();
        // Set overrides on the existing binding (enabled=false avoids reconcile network).
        var set = PUT("/api/channels/telegram/bindings/" + bindingId,
                "application/json",
                "{\"enabled\": false, \"replyToMode\": \"first\", \"errorReplyPolicy\": \"silent\", \"notifierCooldownMs\": 5000}");
        assertIsOk(set);
        var afterSet = Tx.run(() -> TelegramBinding.findById(bindingId));
        assertEquals("first", ((TelegramBinding) afterSet).replyToMode);
        assertEquals("silent", ((TelegramBinding) afterSet).errorReplyPolicy);
        assertEquals(5000L, ((TelegramBinding) afterSet).notifierCooldownMs);

        // Null clears the overrides back to config fallback.
        var clear = PUT("/api/channels/telegram/bindings/" + bindingId,
                "application/json",
                "{\"replyToMode\": null, \"errorReplyPolicy\": null, \"notifierCooldownMs\": null}");
        assertIsOk(clear);
        var afterClear = Tx.run(() -> TelegramBinding.findById(bindingId));
        assertNull(((TelegramBinding) afterClear).replyToMode, "null replyToMode must clear the override");
        assertNull(((TelegramBinding) afterClear).errorReplyPolicy);
        assertNull(((TelegramBinding) afterClear).notifierCooldownMs);
    }

    @ParameterizedTest(name = "createRejectsInvalidOverride[{0}]")
    @CsvSource(delimiter = '|', value = {
            "BadReplyMode     | {\"replyToMode\": \"sideways\"}",
            "BadErrorPolicy   | {\"errorReplyPolicy\": \"yell\"}",
            "NonPositiveCool  | {\"notifierCooldownMs\": 0}"
    })
    void createRejectsInvalidOverrideValues(String label, String overrideFragment) {
        var agentId = seedAgent("tg-bad-override-" + label);
        login();
        // Splice the invalid override fragment into an otherwise-valid create body.
        var inner = overrideFragment.substring(1, overrideFragment.length() - 1);
        var body = ("{\"botToken\": \"378inv-" + label + ":tok\", \"agentId\": " + agentId
                + ", \"telegramUserId\": \"42\", \"enabled\": false, " + inner + "}");
        var response = POST("/api/channels/telegram/bindings",
                "application/json", body);
        assertEquals(400, response.status.intValue(),
                label + " should be rejected: " + getContent(response));
    }

    @Test
    void createDefaultsTransportToPolling() {
        var agentId = seedAgent("tg-agent");
        login();
        // enabled=false so post-mutation reconcile() doesn't trigger a real api.telegram.org call via the SDK; the persisted transport field is still POLLING for assertion.
        var body = """
                {"botToken": "300:tok", "agentId": %d, "telegramUserId": "7", "enabled": false}
                """.formatted(agentId);
        var response = POST("/api/channels/telegram/bindings",
                "application/json", body);
        assertIsOk(response);
        assertTrue(getContent(response).contains("\"transport\":\"POLLING\""),
                "default transport should be POLLING: " + getContent(response));
    }

    // ===== Update =====

    @Test
    void updateReturns404ForUnknownBinding() {
        login();
        var response = PUT("/api/channels/telegram/bindings/9999999",
                "application/json", "{}");
        assertEquals(404, response.status.intValue());
    }

    @Test
    void updateRejectsBlankBody() {
        var agentId = seedAgent("tg-agent");
        var bindingId = seedBinding(agentId, "111:tok", "42");
        login();
        var response = PUT("/api/channels/telegram/bindings/" + bindingId,
                "application/json", "");
        assertEquals(400, response.status.intValue());
    }

    /**
     * Accepted single-field updates that share the seed + PUT + 200 +
     * response-contains skeleton: the enabled toggle, the auto-managed webhook
     * secret, and switching transport. {@code enabled:false} on the transport
     * case keeps post-mutation reconcile() from hitting api.telegram.org while
     * the persisted transport field still asserts as POLLING. JCLAW-339: clearing
     * a WEBHOOK binding's secret regenerates one (it always needs one), so
     * hasWebhookSecret stays true.
     */
    @ParameterizedTest(name = "updateAccepts[{0}]")
    @CsvSource(delimiter = '|', value = {
            "EnabledToggle          | {\"enabled\": false}                          | \"enabled\":false",
            "WebhookSecretAutoKept  | {\"webhookSecret\": null}                     | \"hasWebhookSecret\":true",
            "TransportChange        | {\"transport\": \"POLLING\", \"enabled\": false} | \"transport\":\"POLLING\""
    })
    void updateAcceptsSingleFieldChange(String label, String body, String expectedSubstring) {
        var agentId = seedAgent("tg-agent");
        var bindingId = seedBinding(agentId, "111:tok", "42");
        login();
        var response = PUT("/api/channels/telegram/bindings/" + bindingId,
                "application/json", body);
        assertIsOk(response);
        assertTrue(getContent(response).contains(expectedSubstring),
                label + " should surface " + expectedSubstring + ": " + getContent(response));
    }

    /**
     * Two body-validation rejections that share the seed + PUT + 400
     * skeleton: non-numeric telegramUserId and reference to an unknown
     * agentId.
     */
    @ParameterizedTest(name = "updateRejects[{0}]")
    @CsvSource(delimiter = '|', value = {
            "NonNumericTelegramUserId | {\"telegramUserId\": \"abc\"}",
            "UnknownAgentId           | {\"agentId\": 9999999}"
    })
    void updateRejectsInvalidPayload(String label, String body) {
        var agentId = seedAgent("tg-agent");
        var bindingId = seedBinding(agentId, "111:tok", "42");
        login();
        var response = PUT("/api/channels/telegram/bindings/" + bindingId,
                "application/json", body);
        assertEquals(400, response.status.intValue());
    }

    @Test
    void updateConflictsOnSwapToTokenAlreadyUsed() {
        var aId = seedAgent("a");
        var bId = seedAgent("b");
        seedBinding(aId, "AAA:tok", "1");
        var bBindingId = seedBinding(bId, "BBB:tok", "2");
        login();
        // Attempt to change binding B's token to the one A already has.
        var body = "{\"botToken\": \"AAA:tok\"}";
        var response = PUT("/api/channels/telegram/bindings/" + bBindingId,
                "application/json", body);
        assertEquals(409, response.status.intValue());
    }

    @Test
    void updateConflictsOnReassignToAgentAlreadyBound() {
        var aId = seedAgent("a");
        var bId = seedAgent("b");
        seedBinding(aId, "AAA:tok", "1");
        var bBindingId = seedBinding(bId, "BBB:tok", "2");
        login();
        // Attempt to reassign binding B to agent A — A is already bound.
        var body = "{\"agentId\": %d}".formatted(aId);
        var response = PUT("/api/channels/telegram/bindings/" + bBindingId,
                "application/json", body);
        assertAgentAlreadyBound(response);
    }

    @Test
    void updateAcceptsReassignWhenAgentBoundIsItself() {
        // Reassigning a binding "to itself" must NOT trip the agent-already-bound
        // 409 — the conflict check filters by (agent matches AND id != current).
        var agentId = seedAgent("tg-agent");
        var bindingId = seedBinding(agentId, "111:tok", "42");
        login();
        var body = "{\"agentId\": %d}".formatted(agentId);
        var response = PUT("/api/channels/telegram/bindings/" + bindingId,
                "application/json", body);
        assertIsOk(response);
    }

    // updateCanClearWebhookSecret and updateAcceptsTransportChange merged into
    // updateAcceptsSingleFieldChange above.

    // ===== effectiveWebhookUrl (JCLAW-338) =====

    @Test
    void pollingBindingNeverExposesEffectiveWebhookUrl() {
        // The funnel-derived webhook URL is WEBHOOK-only. A POLLING binding must
        // never carry it — the deriver short-circuits on transport before even
        // probing tailscale — so the read side stays deterministic regardless of
        // whether a Funnel is live on the host running the tests. (The WEBHOOK
        // case can't be asserted here: its value depends on a real `tailscale`
        // CLI + an active Funnel, which CI doesn't have.)
        var agentId = seedAgent("tg-agent");
        login();
        var body = """
                {"botToken": "400:tok", "agentId": %d, "telegramUserId": "9", "enabled": false}
                """.formatted(agentId);
        var create = POST("/api/channels/telegram/bindings", "application/json", body);
        assertIsOk(create);
        assertFalse(getContent(create).contains("/api/webhooks/telegram/"),
                "polling create must not carry a funnel webhook URL: " + getContent(create));

        var list = GET("/api/channels/telegram/bindings");
        assertIsOk(list);
        assertFalse(getContent(list).contains("/api/webhooks/telegram/"),
                "polling list must not carry a funnel webhook URL: " + getContent(list));
    }

    // ===== Delete =====

    @Test
    void deleteReturns404ForUnknownBinding() {
        login();
        var response = DELETE("/api/channels/telegram/bindings/9999999");
        assertEquals(404, response.status.intValue());
    }

    // ===== JCLAW-360: mid-session bot-command registration =====
    //
    // setMyCommands otherwise runs only at @OnApplicationStart, so a binding
    // created or re-enabled via the admin UI would get native autocomplete
    // only after the next JVM restart. The controller now calls
    // TelegramCommandsRegistrationJob.registerOne on the save path; these
    // tests point the token at MockTelegramServer and count the setMyCommands
    // request the registration emits. WEBHOOK transport keeps the reconcile
    // deterministic (no live polling session) — both setWebhook and
    // setMyCommands route through the same SDK client the mock intercepts.

    @Test
    void createRegistersBotCommands() throws Exception {
        var agentId = seedAgent("tg-agent");
        var token = "360c:tok";
        try (var server = new MockTelegramServer()) {
            server.start();
            TelegramChannel.installForTest(token, server.telegramUrl());
            try {
                login();
                var body = """
                        {"botToken": "%s", "agentId": %d, "telegramUserId": "42",
                         "transport": "WEBHOOK", "webhookSecret": "ws", "webhookBaseUrl": "https://example.com/tg"}
                        """.formatted(token, agentId);
                var response = POST("/api/channels/telegram/bindings",
                        "application/json", body);
                assertIsOk(response);
                assertEquals(1, server.countRequests("setMyCommands"),
                        "create should register the slash-command menu exactly once");
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }
    }

    @Test
    void enablingBindingViaUpdateRegistersBotCommands() throws Exception {
        var agentId = seedAgent("tg-agent");
        var token = "360e:tok";
        // Seed disabled so the boot-time pass wouldn't have covered it; the
        // PUT that flips enabled=true is what must trigger registration.
        var bindingId = Tx.run(() -> {
            var agent = (Agent) Agent.findById(agentId);
            var b = new TelegramBinding();
            b.agent = agent;
            b.botToken = token;
            b.telegramUserId = "42";
            b.transport = ChannelTransport.WEBHOOK;
            b.webhookSecret = "ws-secret";
            b.webhookBaseUrl = "https://example.com/tg";
            b.enabled = false;
            b.save();
            return b.id;
        });
        try (var server = new MockTelegramServer()) {
            server.start();
            TelegramChannel.installForTest(token, server.telegramUrl());
            try {
                login();
                var response = PUT("/api/channels/telegram/bindings/" + bindingId,
                        "application/json", "{\"enabled\": true}");
                assertIsOk(response);
                assertEquals(1, server.countRequests("setMyCommands"),
                        "enabling a binding via update should register its slash-command menu");
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }
    }

    @Test
    void registerOneSendsSetMyCommandsForEnabledBinding() throws Exception {
        var agentId = seedAgent("tg-agent");
        var token = "360r:tok";
        var bindingId = seedBinding(agentId, token, "42"); // seedBinding sets enabled=true
        try (var server = new MockTelegramServer()) {
            server.start();
            TelegramChannel.installForTest(token, server.telegramUrl());
            try {
                var binding = Tx.run(() -> (TelegramBinding) TelegramBinding.findById(bindingId));
                TelegramCommandsRegistrationJob.registerOne(binding);
                assertEquals(1, server.countRequests("setMyCommands"),
                        "registerOne should send exactly one setMyCommands for an enabled binding");
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }
    }

    @Test
    void registerOneSkipsDisabledBinding() throws Exception {
        var agentId = seedAgent("tg-agent");
        var token = "360d:tok";
        var bindingId = Tx.run(() -> {
            var agent = (Agent) Agent.findById(agentId);
            var b = new TelegramBinding();
            b.agent = agent;
            b.botToken = token;
            b.telegramUserId = "42";
            b.transport = ChannelTransport.POLLING;
            b.enabled = false;
            b.save();
            return b.id;
        });
        try (var server = new MockTelegramServer()) {
            server.start();
            TelegramChannel.installForTest(token, server.telegramUrl());
            try {
                var binding = Tx.run(() -> (TelegramBinding) TelegramBinding.findById(bindingId));
                TelegramCommandsRegistrationJob.registerOne(binding);
                assertEquals(0, server.countRequests("setMyCommands"),
                        "registerOne must not register commands for a disabled binding");
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }
    }

    @Test
    void deleteRemovesBinding() {
        var agentId = seedAgent("tg-agent");
        var bindingId = seedBinding(agentId, "111:tok", "42");
        login();
        var response = DELETE("/api/channels/telegram/bindings/" + bindingId);
        assertIsOk(response);
        assertTrue(getContent(response).contains("\"status\":\"ok\""),
                "delete should report ok: " + getContent(response));
        // Confirm the row is gone from the read side.
        var list = GET("/api/channels/telegram/bindings");
        assertIsOk(list);
        assertEquals("[]", getContent(list).trim());
    }
}
