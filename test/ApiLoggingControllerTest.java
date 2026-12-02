import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.FunctionalTest;

/**
 * Functional coverage for {@link controllers.ApiLoggingController}.
 *
 * <p>The round-trip test drives a UNIQUE dummy logger so the live
 * {@code Configurator.setLevel} side effect can't change the level of a logger
 * the classes after it in the JVM write to.
 */
class ApiLoggingControllerTest extends FunctionalTest {

    private static final String DUMMY = "test.jclaw.functional.apilogging";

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
        assertEquals(401, GET("/api/logging/levels").status.intValue());
    }

    @Test
    void saveRequiresAuth() {
        var resp = POST("/api/logging/levels", "application/json",
                "{\"logger\":\"play\",\"level\":\"DEBUG\"}");
        assertEquals(401, resp.status.intValue());
    }

    @Test
    void deleteRequiresAuth() {
        assertEquals(401, DELETE("/api/logging/levels/play").status.intValue());
    }

    @Test
    void listExposesValidLevelsAndKnownLoggers() {
        login();
        var body = getContent(GET("/api/logging/levels"));
        assertTrue(body.contains("\"validLevels\""), "must carry the valid-level set: " + body);
        assertTrue(body.contains("\"DEBUG\""), "valid levels must include DEBUG: " + body);
        assertTrue(body.contains("\"knownLoggers\""), "must carry the known-logger corpus: " + body);
        assertTrue(body.contains("\"root\""), "known loggers must always include root: " + body);
    }

    @Test
    void saveRejectsInvalidLevel() {
        login();
        var resp = POST("/api/logging/levels", "application/json",
                "{\"logger\":\"" + DUMMY + "\",\"level\":\"VERBOSE\"}");
        assertEquals(400, resp.status.intValue());
    }

    @Test
    void saveRejectsMalformedLoggerName() {
        login();
        var resp = POST("/api/logging/levels", "application/json",
                "{\"logger\":\"com..example.Foo\",\"level\":\"DEBUG\"}");
        assertEquals(400, resp.status.intValue());
    }

    @Test
    void saveRejectsBlankLogger() {
        login();
        var resp = POST("/api/logging/levels", "application/json",
                "{\"logger\":\"\",\"level\":\"DEBUG\"}");
        assertEquals(400, resp.status.intValue());
    }

    @Test
    void saveThenListThenDeleteRoundTrip() {
        login();

        var saveResp = POST("/api/logging/levels", "application/json",
                "{\"logger\":\"" + DUMMY + "\",\"level\":\"DEBUG\"}");
        assertIsOk(saveResp);
        assertTrue(getContent(saveResp).contains("\"status\":\"ok\""));

        // Match the entry-specific fragment, not the bare name: once applied,
        // the logger is instantiated and lingers in the knownLoggers corpus
        // forever, so a raw substring check would false-match after delete.
        var entryFragment = "\"logger\":\"" + DUMMY + "\"";

        var listBody = getContent(GET("/api/logging/levels"));
        assertTrue(listBody.contains(entryFragment),
                "the saved override must appear in the entries: " + listBody);

        var delResp = DELETE("/api/logging/levels/" + DUMMY);
        assertIsOk(delResp);
        assertTrue(getContent(delResp).contains("\"status\":\"ok\""));

        var afterDelete = getContent(GET("/api/logging/levels"));
        assertFalse(afterDelete.contains(entryFragment),
                "the deleted override must be gone from the entries: " + afterDelete);
    }
}
