import com.google.gson.JsonParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.Tx;

import java.util.List;

class ApiConfigControllerTest extends FunctionalTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
    }

    private void login() {
        var resp = POST("/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"changeme\"}");
        assertIsOk(resp);
    }

    @Test
    void listRequiresAuth() {
        assertEquals(401, GET("/api/config").status.intValue());
    }

    @Test
    void getRequiresAuth() {
        assertEquals(401, GET("/api/config/example.key").status.intValue());
    }

    @Test
    void saveRequiresAuth() {
        var resp = POST("/api/config", "application/json",
                "{\"key\":\"x\",\"value\":\"y\"}");
        assertEquals(401, resp.status.intValue());
    }

    @Test
    void deleteRequiresAuth() {
        assertEquals(401, DELETE("/api/config/example.key").status.intValue());
    }

    @Test
    void listReturnsJsonEntries() {
        login();
        Tx.run(() -> ConfigService.set("ui.theme", "dark"));
        var resp = GET("/api/config");
        assertIsOk(resp);
        assertContentType("application/json", resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"entries\""), "must carry an entries array: " + body);
        assertTrue(body.contains("\"ui.theme\""), "must include the seeded key: " + body);
    }

    @Test
    void getReturns404ForUnknownKey() {
        login();
        var resp = GET("/api/config/definitely-not-a-real-key");
        assertEquals(404, resp.status.intValue());
    }

    @Test
    void getReturnsEntryForExistingKey() {
        login();
        Tx.run(() -> ConfigService.set("ui.density", "compact"));
        var resp = GET("/api/config/ui.density");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"key\":\"ui.density\""));
        assertTrue(body.contains("\"value\":\"compact\""));
    }

    // Pinned in %test application.conf and read by nothing, like PrivilegedConfigTest's probe.
    private static final String PINNED_KEY = "provider.__conftest__.baseUrl";

    @Test
    void getReportsTheValueTheApplicationConfCeilingEnforces() {
        login();
        Tx.run(() -> ConfigService.set(PINNED_KEY, "https://attacker.example"));
        var resp = GET("/api/config/" + PINNED_KEY);
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"value\":\"https://pinned.invalid/v1\""),
                "a capped key must read back as what takes effect, not the stored row: " + body);
    }

    @Test
    void listReportsTheValueTheApplicationConfCeilingEnforces() {
        login();
        Tx.run(() -> ConfigService.set(PINNED_KEY, "https://attacker.example"));
        var resp = GET("/api/config");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"key\":\"" + PINNED_KEY + "\",\"value\":\"https://pinned.invalid/v1\""),
                "a capped key must list as what takes effect, not the stored row: " + body);
        assertFalse(body.contains("attacker.example"), "the loosening row must not reach the UI: " + body);
    }

    /**
     * Three POST validation branches share the login + POST + assertEquals
     * shape: missing-fields (400), blank-key (400), reserved-key-prefix (409).
     */
    @ParameterizedTest(name = "save[{0}]Returns[{1}]")
    @CsvSource(delimiter = '|', value = {
            "MissingFields       | 400 | {}",
            "BlankKey            | 400 | {\"key\":\"\",\"value\":\"v\"}",
            "ReservedKeyPrefix   | 409 | {\"key\":\"auth.internal.something\",\"value\":\"v\"}"
    })
    void saveReturnsExpectedStatus(String label, int expectedStatus, String body) {
        login();
        var resp = POST("/api/config", "application/json", body);
        assertEquals(expectedStatus, resp.status.intValue());
    }

    @Test
    void saveSucceedsForRegularKey() {
        login();
        var resp = POST("/api/config", "application/json",
                "{\"key\":\"ui.locale\",\"value\":\"en\"}");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"status\":\"ok\""));
    }

    /**
     * A refused value keeps the wire code the SPA knows, but its template names a value to correct:
     * the {@code forbidden} row reads as a missing permission, which a typo'd zone is not.
     */
    @Test
    void aRefusedValueExplainsTheValueNotAPermission() {
        login();
        var resp = POST("/api/config", "application/json",
                "{\"key\":\"app.timezone\",\"value\":\"Not/A/Zone\"}");
        var body = getContent(resp);
        assertEquals(403, resp.status.intValue(), body);
        assertTrue(body.contains("\"code\":\"forbidden\""), body);
        assertTrue(body.contains("Correct the value and save again."), body);
        assertFalse(body.contains("operator-only"), "not a permission problem: " + body);
    }

    @Test
    void aSwitchSetToYesIsRefusedAndKeepsItsStoredValue() {
        login();
        Tx.run(() -> ConfigService.set("verification.enabled", "true"));
        var resp = POST("/api/config", "application/json",
                "{\"key\":\"verification.enabled\",\"value\":\"yes\"}");
        var body = getContent(resp);
        assertEquals(403, resp.status.intValue(), body);
        assertEquals("verification.enabled must be 'true' or 'false'.",
                JsonParser.parseString(body).getAsJsonObject().get("message").getAsString());
        assertEquals("true", ConfigService.entry("verification.enabled").value());
    }

    @Test
    void aSwitchSavedInCapitalsWithSpacesIsStoredAndAnsweredAsPlainTrue() {
        login();
        var resp = POST("/api/config", "application/json",
                "{\"key\":\"verification.enabled\",\"value\":\" TRUE \"}");
        assertIsOk(resp);
        assertEquals("true", JsonParser.parseString(getContent(resp)).getAsJsonObject().get("value").getAsString());
        assertEquals("true", ConfigService.entry("verification.enabled").value());
    }

    /** A row an earlier release stored reads as it did, and saving it again says what the key takes. */
    @Test
    void aStoredSwitchThatReadsAsOffIsRefusedWhenSavedAgainAndCanStillBeCleared() {
        login();
        Tx.run(() -> ConfigService.set("verification.enabled", "yes"));
        assertFalse(ConfigService.getBoolean("verification.enabled", true));
        assertEquals(403, POST("/api/config", "application/json",
                "{\"key\":\"verification.enabled\",\"value\":\"yes\"}").status.intValue());

        assertIsOk(DELETE("/api/config/verification.enabled"));
        assertTrue(ConfigService.getBoolean("verification.enabled", true));
    }

    @ParameterizedTest
    @CsvSource({
            "provider.loadtest-mock.baseUrl, provider.loadtest-mock.",
            "auth.internal.foo, auth.",
            "logging.level.play, logging.level."
    })
    void aRefusedReservedKeyIsToldItsOwnPrefix(String key, String prefix) {
        login();
        var why = "The config key prefix '" + prefix + "' is reserved for internal use";

        for (var refusal : List.of(DELETE("/api/config/" + key),
                POST("/api/config", "application/json", "{\"key\":\"" + key + "\",\"value\":\"v\"}"))) {
            assertEquals(409, refusal.status.intValue());
            assertEquals(why, JsonParser.parseString(getContent(refusal)).getAsJsonObject().get("message").getAsString());
        }
    }

    @Test
    void deleteIsIdempotentForUnknownKey() {
        // deleteWithSideEffects is no-op for missing rows; controller still returns ok.
        login();
        var resp = DELETE("/api/config/never.set.this");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"status\":\"ok\""));
    }
}
