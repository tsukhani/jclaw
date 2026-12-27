import com.google.gson.JsonParser;
import controllers.ApiAuthController;
import controllers.LoginRateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.EventLogger;
import services.Tx;
import utils.PasswordHasher;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

class ApiAuthControllerTest extends FunctionalTest {

    private static final String MAX_FAILURES_KEY = "auth.login.rate-limit.max-failures";
    // The limiter's counts are process-global, so these sources are this class's own and are cleared after each use.
    private static final String LIMITED = "203.0.113.41";
    private static final String OTHER = "203.0.113.42";
    private static final String CLEARED = "203.0.113.43";
    private static final String INVALID = "401 invalid_credentials Invalid credentials";
    private static final String SIGNED_IN = "200 {\"status\":\"ok\",\"username\":\"admin\"}";

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        // ConfigService caches the password-hash row across test runs; without
        // an invalidate after deleteDatabase the controller would see a stale
        // hash from a previously-seeded test and return 409 instead of letting
        // the setup endpoint proceed against the now-empty Config table.
        ConfigService.clearCache();
    }

    private void seedPassword(String plain) {
        Tx.run(() -> ConfigService.set(ApiAuthController.PASSWORD_HASH_KEY, PasswordHasher.hash(plain)));
    }

    @Test
    void setupSucceedsOnFreshInstall() {
        var resp = POST("/api/auth/setup", "application/json",
                "{\"password\":\"goodpassword123\"}");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"status\":\"ok\""));
        // Subsequent status should now report passwordSet=true.
        assertTrue(getContent(GET("/api/auth/status")).contains("\"passwordSet\":true"));
    }

    @Test
    void setupRejectsPasswordUnderTwelveChars() {
        // JCLAW-741: the floor rose from 8 to 12; an 11-char password is now
        // rejected where it once would have been accepted.
        var resp = POST("/api/auth/setup", "application/json",
                "{\"password\":\"elevenchar1\"}");
        assertEquals(400, resp.status.intValue());
        assertTrue(getContent(resp).contains("password_too_short"), getContent(resp));
        assertTrue(getContent(resp).contains("shorter than 12 characters"),
                "the template names the minimum: " + getContent(resp));
    }

    @Test
    void setupRejectsKnownBreachedPasswordWith400() {
        // JCLAW-741: online HIBP is disabled under %test, so this exercises the
        // offline-list fallback. 1qaz2wsx3edc (12 chars, passes the length
        // floor) is a keyboard-walk seeded in conf/common-passwords.txt.
        var resp = POST("/api/auth/setup", "application/json",
                "{\"password\":\"1qaz2wsx3edc\"}");
        assertEquals(400, resp.status.intValue());
        assertTrue(getContent(resp).contains("password_breached"), getContent(resp));
    }

    @Test
    void setupReturns409WhenPasswordAlreadySet() {
        seedPassword("changeme");
        var resp = POST("/api/auth/setup", "application/json",
                "{\"password\":\"otherpass1\"}");
        assertEquals(409, resp.status.intValue());
        assertTrue(getContent(resp).contains("already_set"));
    }

    @Test
    void setupReturns409ForWellFormedRetryOnAlreadySetInstall() {
        // JCLAW-782: the setIfAbsent-backed write must preserve the 409 already_set
        // shape even for a body that clears every validation gate (>=12 chars, not
        // breached) — a well-formed second bootstrap must not overwrite the first.
        seedPassword("changeme");
        var resp = POST("/api/auth/setup", "application/json",
                "{\"password\":\"validlongpass123\"}");
        assertEquals(409, resp.status.intValue());
        assertTrue(getContent(resp).contains("already_set"), getContent(resp));
    }

    @Test
    void setupReturns400OnMalformedBody() {
        var resp = POST("/api/auth/setup", "application/json", "not-a-json-body");
        assertEquals(400, resp.status.intValue());
    }

    @Test
    void loginRejectsWhenNoPasswordIsSet() {
        // Fresh install — login should 401 even with otherwise-valid creds so a
        // curler can't enumerate account state.
        var resp = POST("/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"anything\"}");
        assertEquals(401, resp.status.intValue());
    }

    @Test
    void loginRejectsTheRightPasswordUnderAnotherUsername() {
        seedPassword("rightpass1");

        var response = POST("/api/auth/login", "application/json",
                "{\"username\":\"root\",\"password\":\"rightpass1\"}");

        assertEquals(INVALID, outcome(response));
        assertEquals("401 authentication_required Authentication required", outcome(GET("/api/config")));
    }

    @Test
    void aSourcePastTheFailureLimitIsTurnedAwayWith429() {
        seedPassword("rightpass1");
        withMaxFailures(2, () -> {
            assertEquals(INVALID, outcome(loginFrom(LIMITED, "wrongpass1")));
            assertEquals(INVALID, outcome(loginFrom(LIMITED, "wrongpass2")));

            assertEquals("429 too_many_attempts Too many login attempts. Try again later.",
                    outcome(loginFrom(LIMITED, "rightpass1")));
            assertEquals(SIGNED_IN, outcome(loginFrom(OTHER, "rightpass1")), "the lockout is the source's own");
        });
    }

    @Test
    void aSuccessfulLoginClearsTheSourcesFailures() {
        seedPassword("rightpass1");
        withMaxFailures(2, () -> {
            assertEquals(INVALID, outcome(loginFrom(CLEARED, "wrongpass1")));
            assertEquals(SIGNED_IN, outcome(loginFrom(CLEARED, "rightpass1")));
            assertEquals(INVALID, outcome(loginFrom(CLEARED, "wrongpass2")));

            assertEquals(SIGNED_IN, outcome(loginFrom(CLEARED, "rightpass1")));
        });
    }

    /** Runs {@code body} with the failure limit at {@code max}, then puts the setting back and clears the sources. */
    private static void withMaxFailures(int max, Runnable body) {
        var saved = Play.configuration.getProperty(MAX_FAILURES_KEY);
        Play.configuration.setProperty(MAX_FAILURES_KEY, String.valueOf(max));
        try {
            body.run();
        } finally {
            if (saved == null) Play.configuration.remove(MAX_FAILURES_KEY);
            else Play.configuration.setProperty(MAX_FAILURES_KEY, saved);
            for (var source : List.of(LIMITED, OTHER, CLEARED)) LoginRateLimiter.recordSuccess(source);
        }
    }

    @Test
    void aSetupAfterAnOutOfBandResetSignsOutTheEarlierSession() {
        seedPassword("rightpass1");
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"rightpass1\"}"));
        // As jclaw.sh reset does: only the hash row goes, and the cookie keeps the generation it was minted under.
        AuthFixture.clearAdminPassword();
        assertIsOk(POST("/api/auth/setup", "application/json", "{\"password\":\"validlongpass123\"}"));

        assertEquals("401 credentials_changed Authentication required", outcome(GET("/api/config")));
    }

    private static Http.Response loginFrom(String source, String password) {
        var request = newRequest();
        request.remoteAddress = source;
        return POST(request, "/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"" + password + "\"}");
    }

    /** {@code response} as {@code "<status> <code> <message>"}, or its status and body where it carries no refusal. */
    private static String outcome(Http.Response response) {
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

    @Test
    void aLoginReHashesAStoredHashBelowTheCurrentWorkFactor() throws Exception {
        var weak = hashAt("rightpass1", 999);
        Tx.run(() -> ConfigService.set(ApiAuthController.PASSWORD_HASH_KEY, weak));

        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"rightpass1\"}"));

        var stored = storedHash();
        assertEquals("1000", stored.split(":")[1], stored);
        assertTrue(PasswordHasher.verify("rightpass1", stored));
    }

    @Test
    void aLoginWhoseHashUpgradeFailsInsideTheDatabaseStillSignsIn() throws Exception {
        var weak = hashAt("rightpass1", 999);
        Tx.run(() -> ConfigService.set(ApiAuthController.PASSWORD_HASH_KEY, weak));
        var databaseFailure = assertThrows(RuntimeException.class, () -> Tx.run(() -> JPA.em()
                .createNativeQuery("SELECT * FROM config_unwritable_in_test").getResultList())).getMessage();

        var response = new Http.Response[1];
        List<EventLogger.Captured> logged;
        ConfigService.failWritesForTest(ApiAuthController.PASSWORD_HASH_KEY);
        try {
            logged = EventLogger.captureMatchingForTest(
                    e -> "auth".equals(e.category()) && e.message().startsWith("Password-hash upgrade"),
                    _ -> response[0] = POST("/api/auth/login", "application/json",
                            "{\"username\":\"admin\",\"password\":\"rightpass1\"}"));
        } finally {
            ConfigService.failWritesForTest(null);
        }

        assertIsOk(response[0]);
        assertNotNull(response[0].cookies.get("PLAY_SESSION"), "the login must still start a session");
        assertEquals(List.of("WARN Password-hash upgrade failed (login still succeeds): " + databaseFailure),
                logged.stream().map(e -> e.level() + " " + e.message()).toList());
        assertEquals(weak, storedHash());
    }

    @Test
    void aLoginLeavesAStoredHashAtTheCurrentWorkFactorAsItIs() {
        seedPassword("rightpass1");
        var before = storedHash();

        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"rightpass1\"}"));

        assertEquals(before, storedHash());
    }

    private static String storedHash() {
        ConfigService.clearCache();
        return Tx.run(() -> ConfigService.get(ApiAuthController.PASSWORD_HASH_KEY));
    }

    private static String hashAt(String plain, int iterations) throws Exception {
        var salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        var key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(new PBEKeySpec(plain.toCharArray(), salt, iterations, 256))
                .getEncoded();
        var b64 = Base64.getEncoder().withoutPadding();
        return "pbkdf2-sha256:%d:%s:%s".formatted(iterations, b64.encodeToString(salt), b64.encodeToString(key));
    }

    @Test
    void loginReturns400OnMalformedBody() {
        var resp = POST("/api/auth/login", "application/json", "{not json");
        assertEquals(400, resp.status.intValue());
    }

    @Test
    void logoutAlwaysSucceeds() {
        // No auth required — logout is idempotent and clears whatever session
        // state may exist (or doesn't).
        var resp = POST("/api/auth/logout", "application/json", "{}");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"status\":\"ok\""));
    }

    @Test
    void resetPasswordWipesTheStoredHash() {
        seedPassword("changeme");
        // Authenticate first so the controller proceeds past the gate.
        var loginResp = POST("/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"changeme\"}");
        assertIsOk(loginResp);

        assertEquals("200 {\"status\":\"ok\"}", outcome(POST("/api/auth/reset-password", "application/json", "{}")));
        assertEquals("200 {\"passwordSet\":false}", outcome(GET("/api/auth/status")));
    }
}
