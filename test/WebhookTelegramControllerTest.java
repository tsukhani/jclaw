import channels.ChannelTransport;
import channels.TelegramBotIdentityTestHooks;
import channels.TelegramChannel;
import channels.TelegramReactionNotifier;
import channels.TelegramSettings;
import channels.TelegramWebhookRateLimiter;
import models.Agent;
import models.Conversation;
import models.TelegramBinding;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import play.Play;
import play.mvc.Http.Header;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.EventLogger;
import services.Tx;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * Happy-path and edge coverage for
 * {@link controllers.WebhookTelegramController} (JCLAW-313). Sister to
 * {@code WebhookControllerTest}, which owns the negative gates (unknown
 * binding, bad path secret, missing header). This file covers the cases
 * the negative file can't reach because it doesn't inject the
 * {@code x-telegram-bot-api-secret-token} header:
 *
 * <ul>
 *   <li>Valid path-secret + valid secret-token header → 200 with body
 *       parse paths (text, non-message update, malformed JSON).</li>
 *   <li>Peer-mismatch (signature passes, but {@code from.id} doesn't
 *       match the binding's user) — silent drop, 200 to keep Telegram
 *       from retrying.</li>
 * </ul>
 */
class WebhookTelegramControllerTest extends FunctionalTest {

    private static final String SECRET = "telegram-secret-fixture";
    private static final String BOUND_USER_ID = "42";
    private static final String BOT_TOKEN = "999:bot-fixture";

    private MockTelegramServer server;

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        // M1: clear the static per-binding rate-limit counters so a flood test
        // doesn't bleed into unrelated cases (and vice-versa). The default
        // ceiling (60/60s) is permissive enough that other single-request
        // cases never trip the limiter regardless.
        TelegramWebhookRateLimiter.resetForTest();
        // JCLAW-371: the dispatch path now resolves the bot identity via getMe.
        // Redirect that call to an embedded mock so no test hits api.telegram.org;
        // the rejection-branch tests below never spawn the downstream agent path,
        // but the identity resolve still fires before the gate.
        server = new MockTelegramServer();
        server.start();
        server.respondWith("getMe", 200,
                "{\"ok\":true,\"result\":{\"id\":999,\"is_bot\":true,"
                        + "\"first_name\":\"Fixture Bot\",\"username\":\"fixture_bot\"}}");
        TelegramChannel.installForTest(BOT_TOKEN, server.telegramUrl());
        TelegramBotIdentityTestHooks.clear(BOT_TOKEN);
    }

    @AfterEach
    void teardown() {
        if (server != null) server.close();
        TelegramChannel.clearForTest(BOT_TOKEN);
        TelegramBotIdentityTestHooks.clear(BOT_TOKEN);
    }

    private Long seedBinding(boolean enabled) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "tg-webhook-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();

            var b = new TelegramBinding();
            b.agent = agent;
            b.botToken = "999:bot-fixture";
            b.telegramUserId = BOUND_USER_ID;
            b.transport = ChannelTransport.WEBHOOK;
            b.webhookSecret = SECRET;
            b.webhookBaseUrl = "https://example.com/tg";
            b.enabled = enabled;
            b.save();
            return b.id;
        });
    }

    // JCLAW-784 (VULN-011): the secret is no longer in the route — the URL keys on
    // {bindingId} only, and auth is solely the X-Telegram-Bot-Api-Secret-Token header.
    private static Response postWithSecretHeader(Long bindingId,
                                                                String headerSecret, String body) {
        var req = newRequest();
        req.method = "POST";
        req.contentType = "application/json";
        var url = "/api/webhooks/telegram/" + bindingId;
        req.url = url;
        req.path = url;
        req.querystring = "";
        req.body = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        if (headerSecret != null) {
            req.headers.put("x-telegram-bot-api-secret-token",
                    new Header("x-telegram-bot-api-secret-token", headerSecret));
        }
        return makeRequest(req);
    }

    // ===== Header-secret authentication (JCLAW-784: secret no longer in the route) =====

    @Test
    void acceptsValidHeaderSecretWithEmptyUpdate() {
        // JCLAW-784: with the secret gone from the URL, a valid
        // X-Telegram-Bot-Api-Secret-Token header alone authenticates. The body
        // parses as {} which produces a non-message update — ok() without dispatch.
        var bindingId = seedBinding(true);
        var response = postWithSecretHeader(bindingId, SECRET, "{}");
        assertEquals(200, response.status.intValue());
    }

    @Test
    void rejectsWrongHeaderSecret() {
        // A wrong header secret fails the constant-time compare — 401.
        var bindingId = seedBinding(true);
        var response = postWithSecretHeader(bindingId, "wrong-header", "{}");
        assertEquals(401, response.status.intValue());
    }

    @Test
    void rejectsMissingHeaderSecret() {
        // No header at all — the sole auth factor is absent, so reject (fail closed).
        var bindingId = seedBinding(true);
        var response = postWithSecretHeader(bindingId, null, "{}");
        assertEquals(401, response.status.intValue());
    }

    // ===== Body parse fallthroughs =====

    @Test
    void parsesEditedMessageAsNonMessageUpdate() {
        // Telegram delivers edited_message and other update types we
        // currently don't dispatch — parseUpdate returns null and the
        // controller short-circuits to ok().
        var bindingId = seedBinding(true);
        var body = "{\"update_id\":1,\"edited_message\":{}}";
        var response = postWithSecretHeader(bindingId, SECRET, body);
        assertEquals(200, response.status.intValue());
    }

    @Test
    void rejectsPeerMismatchSilently() {
        // The message is well-formed but from a different Telegram user
        // than the binding is locked to. Controller logs + returns 200 so
        // Telegram doesn't retry, but no agent invocation happens.
        var bindingId = seedBinding(true);
        var body = "{"
                + "\"update_id\":1,"
                + "\"message\":{"
                + "  \"message_id\":1,"
                + "  \"date\":1700000000,"
                + "  \"chat\":{\"id\":100,\"type\":\"private\"},"
                + "  \"from\":{\"id\":9999999,\"is_bot\":false,\"first_name\":\"Imposter\"},"
                + "  \"text\":\"hello\""
                + "}"
                + "}";
        var response = postWithSecretHeader(bindingId, SECRET, body);
        assertEquals(200, response.status.intValue());
    }

    // ===== JCLAW-387 B1: forwarded-message coalescing lane =====

    @Test
    void acceptsForwardedMessageFromOwnerAndAnswersItAfterTheCoalesceWindow() {
        // The webhook returns 200 at once; the forward-coalesce lane holds the message for its idle window and
        // starts the turn off-thread, which has no provider here and says so.
        Tx.run(() -> ConfigService.set(TelegramSettings.FORWARD_COALESCE_WINDOW_MS, "50"));
        var bindingId = seedBinding(true);
        var body = "{"
                + "\"update_id\":1,"
                + "\"message\":{"
                + "  \"message_id\":1,"
                + "  \"date\":1700000100,"
                + "  \"forward_date\":1700000000,"
                + "  \"chat\":{\"id\":42,\"type\":\"private\"},"
                + "  \"from\":{\"id\":42,\"is_bot\":false,\"first_name\":\"Owner\"},"
                + "  \"text\":\"a forwarded note\""
                + "}"
                + "}";
        try {
            var response = postWithSecretHeader(bindingId, SECRET, body);
            assertEquals(200, response.status.intValue());
            // To its end, or the turn outlives this test's server and answers through Telegram's own.
            AwaitFixture.await().untilAsserted(() -> assertEquals(1, server.answered().stream()
                    .filter(r -> "sendmessage".equalsIgnoreCase(r.method())).count()));
            Conversation conversation = Tx.run(() -> Conversation.find("channelType", "telegram").first());
            AwaitFixture.awaitIdle(conversation.id);
        } finally {
            Tx.run(() -> ConfigService.delete(TelegramSettings.FORWARD_COALESCE_WINDOW_MS));
        }
    }

    @Test
    void forwardDetectionMatchesWebhookShapedUpdate() {
        // The controller derives isForward from the same raw SDK Update it passes
        // to parseUpdate; assert that detection seam directly against the shape a
        // webhook body deserializes into (forward_date set vs absent).
        var fwdMsg = new Message();
        fwdMsg.setMessageId(1);
        fwdMsg.setText("forwarded");
        fwdMsg.setForwardDate(1700000000);
        var fwdUpdate = new Update();
        fwdUpdate.setMessage(fwdMsg);
        assertTrue(TelegramReactionNotifier.isForward(fwdUpdate),
                "a forwarded webhook message must be detected as a forward");

        var normalMsg = new Message();
        normalMsg.setMessageId(2);
        normalMsg.setText("typed");
        var normalUpdate = new Update();
        normalUpdate.setMessage(normalMsg);
        assertFalse(TelegramReactionNotifier.isForward(normalUpdate),
                "a normal typed webhook message must NOT be detected as a forward");
    }

    @Test
    void silentlyIgnoresGroupMessageWithoutMention() {
        // JCLAW-371: a group message that does NOT address the bot is silently
        // ignored even when it comes from the binding owner — group access is
        // mention-gated, not owner-gated. Controller returns 200 (no retry) and
        // never reaches the agent dispatch path.
        var bindingId = seedBinding(true);
        var body = "{"
                + "\"update_id\":1,"
                + "\"message\":{"
                + "  \"message_id\":1,"
                + "  \"date\":1700000000,"
                + "  \"chat\":{\"id\":-100,\"type\":\"group\"},"
                + "  \"from\":{\"id\":42,\"is_bot\":false,\"first_name\":\"Owner\"},"
                + "  \"text\":\"just chatting, not addressing the bot\""
                + "}"
                + "}";
        var response = postWithSecretHeader(bindingId, SECRET, body);
        assertEquals(200, response.status.intValue());
    }

    @Test
    void disabledBindingShortCircuitsBeforeSignatureCheck() {
        // Disabled bindings must not reach signature verification (a
        // tampered request still gets 200; Telegram stops retrying).
        // This is the JCLAW-89 "operator pause" path.
        var bindingId = seedBinding(false);
        // Wrong header on purpose: disabled-binding short-circuit must
        // win over signature gate. Controller returns 200.
        var response = postWithSecretHeader(bindingId, "anything", "{}");
        assertEquals(200, response.status.intValue());
    }

    @Test
    void swallowsMalformedJsonWithoutErroringTheResponse() {
        // The controller catches JsonParser exceptions and still hits
        // ok() at the end — Telegram never sees a 500 even when the
        // payload is junk. Important to keep retry storms from forming.
        var bindingId = seedBinding(true);
        var response = postWithSecretHeader(bindingId, SECRET, "{not-json");
        assertEquals(200, response.status.intValue());
    }

    @Test
    void unknownBindingTakesPriorityOverHeaderCheck() {
        // Even with a valid-looking secret-token header, an unknown
        // bindingId returns 404 (the missing-row check runs first).
        var response = postWithSecretHeader(99999999L, SECRET, "{}");
        assertEquals(404, response.status.intValue());
    }

    // ===== M1 webhook ingress hardening =====

    @Test
    void floodIsRateLimitedWith429BeforeSecretCheck() {
        // M1: with a small rate-limit ceiling, a flood for one binding starts
        // returning 429 once the window count is exceeded. The requests carry a
        // WRONG header secret on purpose — a 429 (not 401) proves the rate-limit
        // runs BEFORE verifySecret.
        Play.configuration.setProperty("telegram.webhook.rate-limit.max", "3");
        Play.configuration.setProperty("telegram.webhook.rate-limit.window-seconds", "60");
        try {
            var bindingId = seedBinding(true);
            // First `max` (3) requests: wrong secret → 401 (rate limit not yet hit).
            IntStream.range(0, 3).forEach(i -> {
                var r = postWithSecretHeader(bindingId, "wrong-header", "{}");
                assertEquals(401, r.status.intValue(),
                        "request " + (i + 1) + " is under the limit, so the wrong secret yields 401");
            });
            // The 4th exceeds the window → 429, even though the secret is still wrong.
            var flooded = postWithSecretHeader(bindingId, "wrong-header", "{}");
            assertEquals(429, flooded.status.intValue(),
                    "exceeding the rate-limit window returns 429 before the secret check");
        } finally {
            Play.configuration.remove("telegram.webhook.rate-limit.max");
            Play.configuration.remove("telegram.webhook.rate-limit.window-seconds");
        }
    }

    @Test
    void oversizedBodyReturns413() {
        // M1: a body larger than the configured max-body-bytes is rejected with
        // 413 before parsing. Valid secrets are supplied so the only thing that
        // can stop the request is the size guard.
        Play.configuration.setProperty("telegram.webhook.max-body-bytes", "8");
        try {
            var bindingId = seedBinding(true);
            var oversized = "{\"update_id\":1234567890}"; // > 8 bytes
            var response = postWithSecretHeader(bindingId, SECRET, oversized);
            assertEquals(413, response.status.intValue());
            assertTrue(getContent(response).contains("telegram.webhook.max-body-bytes"), getContent(response));
        } finally {
            Play.configuration.remove("telegram.webhook.max-body-bytes");
        }
    }

    // ===== Callback query (inline keyboard) — peer mismatch only =====
    //
    // The accepted-callback path spawns a virtual thread that calls
    // TelegramCallbackDispatcher.dispatch(), which routes through the live
    // OkHttp-backed TelegramChannel against api.telegram.org. That leaks
    // socket activity into the shared test JVM and destabilizes later
    // suite-mates. We only cover the peer-mismatch branch here, which
    // returns 200 BEFORE the dispatcher is invoked. The accepted-callback
    // happy path is covered end-to-end by TelegramChannelTest with a
    // MockTelegramServer harness.

    // ===== JCLAW-375: inbound message_reaction handling =====

    @Test
    void reactionUpdateWithNotifyOffReturns200WithoutDispatch() {
        // JCLAW-375: the handler is wired into the webhook dispatch path. With
        // notify=off the reaction is parsed but gated out — no agent spawn, no
        // network. Controller still returns 200 so Telegram stops retrying.
        ConfigService.set("telegram.reactions.notify", "off");
        try {
            var bindingId = seedBinding(true);
            var body = reactionBody("private", 100, 42, BOUND_USER_ID, "👍"); // 👍
            var response = postWithSecretHeader(bindingId, SECRET, body);
            assertEquals(200, response.status.intValue());
        } finally {
            ConfigService.delete("telegram.reactions.notify");
        }
    }

    @Test
    void reactionUpdateInGroupSuppressedUnderDefaultOwnPolicy() {
        // Default policy is 'own', which suppresses group reactions (the reacted
        // message's author is unattributable from the update). Parsed, gated out,
        // 200, no agent dispatch.
        ConfigService.delete("telegram.reactions.notify"); // → default 'own'
        var bindingId = seedBinding(true);
        var body = reactionBody("supergroup", -100, 42, BOUND_USER_ID, "👍");
        var response = postWithSecretHeader(bindingId, SECRET, body);
        assertEquals(200, response.status.intValue());
    }

    private static String reactionBody(String chatType, long chatId, int messageId,
                                       String reactorId, String emoji) {
        return "{"
                + "\"update_id\":1,"
                + "\"message_reaction\":{"
                + "  \"chat\":{\"id\":" + chatId + ",\"type\":\"" + chatType + "\"},"
                + "  \"message_id\":" + messageId + ","
                + "  \"user\":{\"id\":" + reactorId + ",\"is_bot\":false,\"first_name\":\"Owner\"},"
                + "  \"date\":1700000000,"
                + "  \"old_reaction\":[],"
                + "  \"new_reaction\":[{\"type\":\"emoji\",\"emoji\":\"" + emoji + "\"}]"
                + "}}";
    }

    @Test
    void silentlyDropsCallbackQueryFromOtherUser() {
        // JCLAW-109: callback parsed successfully, signature passes, but
        // from.id != binding.telegramUserId. The controller logs a
        // peer-mismatch warning and returns 200 — never reaches the
        // dispatcher.
        var bindingId = seedBinding(true);
        var body = "{"
                + "\"update_id\":1,"
                + "\"callback_query\":{"
                + "  \"id\":\"cb-2\","
                + "  \"chat_instance\":\"ci-2\","
                + "  \"from\":{\"id\":9999999,\"is_bot\":false,\"first_name\":\"Imposter\"},"
                + "  \"data\":\"action:ok\","
                + "  \"message\":{\"message_id\":5,\"date\":1700000000,"
                + "    \"chat\":{\"id\":100,\"type\":\"private\"},"
                + "    \"from\":{\"id\":9999999,\"is_bot\":false,\"first_name\":\"Imposter\"}}"
                + "}}";
        var response = postWithSecretHeader(bindingId, SECRET, body);
        assertEquals(200, response.status.intValue());
    }

    // JCLAW-377 per-topic agent routing is no longer a webhook-local decision: JCLAW-1231
    // collapsed both transports' copies into channels.TelegramInboundTurn.resolveTopicAgent,
    // covered by TelegramPollingRunnerTest.

    // ===== JCLAW-707: null stored secret + Content-Length ingress-guard branches =====

    /** Like {@link #postWithSecretHeader} but injects arbitrary extra request headers
     *  (content-length, x-forwarded-for) so the ingress-hardening branches that read
     *  those headers can be exercised. */
    private static Response postWithExtraHeaders(Long bindingId,
            String headerSecret, Map<String, String> extraHeaders, String body) {
        var req = newRequest();
        req.method = "POST";
        req.contentType = "application/json";
        var url = "/api/webhooks/telegram/" + bindingId;
        req.url = url;
        req.path = url;
        req.querystring = "";
        req.body = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        if (headerSecret != null) {
            req.headers.put("x-telegram-bot-api-secret-token",
                    new Header("x-telegram-bot-api-secret-token", headerSecret));
        }
        extraHeaders.forEach((k, v) -> req.headers.put(k, new Header(k, v)));
        return makeRequest(req);
    }

    private Long seedBindingWithNullSecret() {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "tg-null-secret-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();

            var b = new TelegramBinding();
            b.agent = agent;
            b.botToken = BOT_TOKEN;
            b.telegramUserId = BOUND_USER_ID;
            b.transport = ChannelTransport.WEBHOOK;
            b.webhookSecret = null;   // no secret stored → verifySecret fails closed
            b.webhookBaseUrl = "https://example.com/tg";
            b.enabled = true;
            b.save();
            return b.id;
        });
    }

    @Test
    void nullStoredSecretRejectsWith401() {
        // A binding with no webhook_secret can never pass verifySecret — the
        // null-secret short-circuit rejects every request with 401 (fail closed),
        // even one carrying a plausible-looking secret token.
        var bindingId = seedBindingWithNullSecret();
        var response = postWithSecretHeader(bindingId, SECRET, "{}");
        assertEquals(401, response.status.intValue());
    }

    @Test
    void oversizedContentLengthHeaderReturns413AndLogsForwardedForIp() {
        // Early ingress guard: a Content-Length header exceeding max-body-bytes is
        // rejected with 413 BEFORE the body is read. With trusted-proxy on, the
        // audit log records the left-most X-Forwarded-For hop, not the socket peer.
        Play.configuration.setProperty("telegram.webhook.max-body-bytes", "8");
        Play.configuration.setProperty("telegram.webhook.trusted-proxy", "true");
        try {
            var bindingId = seedBinding(true);
            var headers = new HashMap<String, String>();
            headers.put("content-length", "100000");        // far above the 8-byte cap
            headers.put("x-forwarded-for", "203.0.113.7, 10.0.0.1");
            var audit = EventLogger.captureMatchingForTest(
                    e -> e.message().contains("for binding " + bindingId + " from "),
                    _ -> assertEquals(413, postWithExtraHeaders(bindingId, SECRET, headers, "{}").status.intValue()));
            assertEquals(List.of("Oversized webhook body (Content-Length) for binding " + bindingId
                            + " from 203.0.113.7"),
                    audit.stream().map(EventLogger.Captured::message).toList());
        } finally {
            Play.configuration.remove("telegram.webhook.max-body-bytes");
            Play.configuration.remove("telegram.webhook.trusted-proxy");
        }
    }

    @Test
    void unparseableContentLengthHeaderIsIgnored() {
        // A non-numeric Content-Length must not crash the guard: contentLengthExceeds
        // swallows the NumberFormatException and falls through. The malformed-JSON
        // body is then swallowed too, so the webhook still returns 200 (no retry).
        var bindingId = seedBinding(true);
        var headers = new HashMap<String, String>();
        headers.put("content-length", "not-a-number");
        var response = postWithExtraHeaders(bindingId, SECRET, headers, "{not-json");
        assertEquals(200, response.status.intValue());
    }
}
