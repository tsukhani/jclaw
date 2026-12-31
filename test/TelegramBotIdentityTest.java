import channels.TelegramBotIdentity;
import channels.TelegramBotIdentityTestHooks;
import channels.TelegramChannel;
import com.google.gson.JsonParser;
import models.Agent;
import models.TelegramBinding;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.Tx;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Coverage for {@link TelegramBotIdentity} (JCLAW-371). The bot user id is
 * derived from the token prefix with no API call; the username is resolved via
 * a {@code getMe} call routed (in tests) to an embedded {@link MockTelegramServer}.
 * On a {@code getMe} failure the identity degrades to {@code (userId, null)} so
 * mention-by-handle stays dormant rather than aborting the inbound turn.
 *
 * <p>Mirrors {@code ApiTelegramBindingsProbeTest}'s getMe harness: redirect a
 * token to the mock via {@link TelegramChannel#installForTest}, shape the getMe
 * response with {@link MockTelegramServer#respondWith}, and clear the per-token
 * caches in teardown so identities don't leak across tests.
 */
class TelegramBotIdentityTest extends FunctionalTest {

    private static final String OK_TOKEN = "424242:identity-ok";
    private static final String FAIL_TOKEN = "777:identity-fail";

    private static final String GET_ME_OK =
            "{\"ok\":true,\"result\":{\"id\":424242,\"is_bot\":true,"
                    + "\"first_name\":\"JClaw Bot\",\"username\":\"jclaw_id_bot\"}}";
    private static final String UNAUTHORIZED =
            "{\"ok\":false,\"error_code\":401,\"description\":\"Unauthorized\"}";

    private MockTelegramServer server;

    @BeforeEach
    void setup() throws Exception {
        // A bot an earlier class left enabled would be registered with the real Telegram by each test's API call.
        Fixtures.deleteDatabase();
        server = new MockTelegramServer();
        server.start();
        TelegramChannel.installForTest(OK_TOKEN, server.telegramUrl());
        TelegramChannel.installForTest(FAIL_TOKEN, server.telegramUrl());
        TelegramBotIdentityTestHooks.clear(OK_TOKEN);
        TelegramBotIdentityTestHooks.clear(FAIL_TOKEN);
    }

    /** Each test binds the same tokens, which a binding holds uniquely; the agents, uniquely named, may stay. */
    @AfterEach
    void teardown() {
        try {
            Tx.run(() -> seededAgents.forEach(id -> TelegramBinding.delete("agent.id = ?1", id)));
        } finally {
            if (server != null) server.close();
            TelegramChannel.clearForTest(OK_TOKEN);
            TelegramChannel.clearForTest(FAIL_TOKEN);
            TelegramBotIdentityTestHooks.clear(OK_TOKEN);
            TelegramBotIdentityTestHooks.clear(FAIL_TOKEN);
        }
    }

    private final List<Long> seededAgents = new ArrayList<>();

    private Long bindToken(String token) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "jf889-identity-" + UUID.randomUUID();
            agent.modelProvider = "jf889-no-provider";
            agent.modelId = "gpt-4.1";
            agent.save();
            seededAgents.add(agent.id);
            var b = new TelegramBinding();
            b.agent = agent;
            b.botToken = token;
            b.telegramUserId = "42";
            b.enabled = false;
            b.save();
            return b.id;
        });
    }

    private static @Nullable String storedUsername(Long bindingId) {
        return Tx.run(() -> TelegramBinding.<TelegramBinding>findById(bindingId).botUsername);
    }

    @Test
    void theFirstResolveKeepsTheUsernameOnTheTokensBindingForTheQueuePanel() {
        server.respondWith("getMe", 200, GET_ME_OK);
        var bindingId = bindToken(OK_TOKEN);

        TelegramBotIdentity.resolve(OK_TOKEN);

        assertEquals("jclaw_id_bot", storedUsername(bindingId));
    }

    @Test
    void aBindingRecreatedWithTheSameTokenIsNamedOnItsNextResolve() {
        server.respondWith("getMe", 200, GET_ME_OK);
        var first = bindToken(OK_TOKEN);
        TelegramBotIdentity.resolve(OK_TOKEN);
        Tx.run(() -> TelegramBinding.delete("id = ?1", first));
        var agentId = enabledAgent();
        login();
        var created = POST("/api/channels/telegram/bindings", "application/json", """
                {"botToken": "%s", "agentId": %d, "telegramUserId": "42", "enabled": false}
                """.formatted(OK_TOKEN, agentId));
        assertIsOk(created);
        var recreated = JsonParser.parseString(getContent(created)).getAsJsonObject().get("id").getAsLong();

        TelegramBotIdentity.resolve(OK_TOKEN);

        assertEquals("jclaw_id_bot", storedUsername(recreated));
    }

    @Test
    void aBindingSwitchedBackToATokenItHeldIsNamedOnItsNextResolve() {
        server.respondWith("getMe", 200, GET_ME_OK);
        var bindingId = bindToken(OK_TOKEN);
        TelegramBotIdentity.resolve(OK_TOKEN);
        login();
        for (var token : new String[] {FAIL_TOKEN, OK_TOKEN}) {
            assertIsOk(PUT("/api/channels/telegram/bindings/" + bindingId, "application/json",
                    "{\"botToken\": \"%s\"}".formatted(token)));
        }
        assertNull(storedUsername(bindingId), "a token change clears the name the old token gave");

        TelegramBotIdentity.resolve(OK_TOKEN);

        assertEquals("jclaw_id_bot", storedUsername(bindingId));
    }

    private Long enabledAgent() {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "jf889-identity-" + UUID.randomUUID();
            agent.modelProvider = "jf889-no-provider";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            seededAgents.add(agent.id);
            return agent.id;
        });
    }

    private void login() {
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    @Test
    void aResolveTheCacheAnswersWritesNothing() {
        server.respondWith("getMe", 200, GET_ME_OK);
        var bindingId = bindToken(OK_TOKEN);
        TelegramBotIdentity.resolve(OK_TOKEN);
        Tx.run(() -> {
            TelegramBinding b = TelegramBinding.findById(bindingId);
            b.botUsername = "set_elsewhere";
            b.save();
        });

        TelegramBotIdentity.resolve(OK_TOKEN);

        assertEquals("set_elsewhere", storedUsername(bindingId), "only a getMe this class makes writes the name");
    }

    @Test
    void aFailedResolveLeavesTheBindingWithoutAUsername() {
        server.respondWith("getMe", 401, UNAUTHORIZED);
        var bindingId = bindToken(FAIL_TOKEN);

        TelegramBotIdentity.resolve(FAIL_TOKEN);

        assertNull(storedUsername(bindingId));
    }

    @Test
    void derivesUserIdFromTokenPrefixWithoutApiCall() {
        // No getMe override needed for the id — it's parsed from the token.
        server.respondWith("getMe", 200, GET_ME_OK);
        var identity = TelegramBotIdentity.resolve(OK_TOKEN);
        assertEquals(424242L, identity.userId(),
                "user id should be the numeric token prefix before ':'");
    }

    @Test
    void resolvesUsernameViaGetMe() {
        server.respondWith("getMe", 200, GET_ME_OK);
        var identity = TelegramBotIdentity.resolve(OK_TOKEN);
        assertEquals("jclaw_id_bot", identity.username(),
                "username should come from the getMe result");
        assertEquals(1, server.countRequests("getMe"),
                "resolve should call getMe exactly once");
    }

    @Test
    void cachesIdentityPerTokenSoGetMeFiresOnce() {
        server.respondWith("getMe", 200, GET_ME_OK);
        TelegramBotIdentity.resolve(OK_TOKEN);
        TelegramBotIdentity.resolve(OK_TOKEN);
        TelegramBotIdentity.resolve(OK_TOKEN);
        assertEquals(1, server.countRequests("getMe"),
                "the per-token cache must serve repeat resolves without re-calling getMe");
    }

    @Test
    void fallsBackToNullUsernameWhenGetMeFails() {
        server.respondWith("getMe", 401, UNAUTHORIZED);
        var identity = TelegramBotIdentity.resolve(FAIL_TOKEN);
        assertEquals(777L, identity.userId(),
                "user id should still be derived from the token on getMe failure");
        assertNull(identity.username(),
                "username should be null when getMe fails — mention-by-handle stays dormant");
    }

    @Test
    void suppressesGetMeForTheBackoffWindowAfterAFailure() {
        // resolve runs once per inbound update, so an un-backed-off failure means a
        // blocking getMe on every message for as long as the token stays broken.
        server.enqueueResponse("getMe", 401, UNAUTHORIZED); // first call fails
        server.respondWith("getMe", 200, GET_ME_OK);        // would succeed if re-called
        var first = TelegramBotIdentity.resolve(OK_TOKEN);
        assertNull(first.username(), "first resolve sees the getMe failure → null username");
        var second = TelegramBotIdentity.resolve(OK_TOKEN);
        assertNull(second.username(), "the backoff still degrades to (userId, null)");
        assertEquals(424242L, second.userId(),
                "the token-derived user id survives the backoff");
        assertEquals(1, server.countRequests("getMe"),
                "the second resolve must be served from the backoff, not re-call getMe");
    }

    @Test
    void clearingTheBackoffLetsGetMeRunAgain() {
        // The failure is held, not cached, so it must be droppable — otherwise a blip
        // would permanently disable mention-by-handle. The window itself is wall-clock,
        // so this covers the drop rather than waiting it out.
        server.enqueueResponse("getMe", 401, UNAUTHORIZED);
        server.respondWith("getMe", 200, GET_ME_OK);
        assertNull(TelegramBotIdentity.resolve(OK_TOKEN).username(),
                "first resolve sees the getMe failure → null username");

        TelegramBotIdentityTestHooks.clear(OK_TOKEN);
        assertEquals("jclaw_id_bot", TelegramBotIdentity.resolve(OK_TOKEN).username(),
                "a dropped backoff must let getMe run again");
        assertEquals(2, server.countRequests("getMe"),
                "exactly one getMe per non-backed-off resolve");
    }

    @Test
    void blankTokenResolvesToEmptyIdentityWithoutApiCall() {
        var identity = TelegramBotIdentity.resolve("   ");
        assertNull(identity.userId());
        assertNull(identity.username());
        assertEquals(0, server.countRequests("getMe"),
                "a blank token must not trigger a getMe call");
    }
}
