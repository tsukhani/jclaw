import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigKeyCatalog;
import services.ConfigService;

import java.util.List;

/**
 * JF-1375: {@code provider.<name>.subscriptionMeasureFrom}, where Chat Cost's money's-worth verdicts start: {@code reset}
 * or {@code start-date}. Any other value is refused at the write, since Chat Cost would read it as the last reset.
 */
class SubscriptionMeasureFromTest extends FunctionalTest {

    private static final String KEY = "provider.jf1375-sub.subscriptionMeasureFrom";
    private static final String REFUSAL = KEY + " must be 'reset' or 'start-date'.";

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        ConfigService.delete(KEY);
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    @AfterEach
    void forgetTheChoice() {
        ConfigService.delete(KEY);
        clearCookies();
    }

    private Response save(String value) {
        return POST("/api/config", "application/json", "{\"key\":\"" + KEY + "\",\"value\":\"" + value + "\"}");
    }

    private static String refusal(Response resp) {
        return JsonParser.parseString(getContent(resp)).getAsJsonObject().get("message").getAsString();
    }

    @Test
    void eachChoiceIsSaved() {
        assertIsOk(save("start-date"));
        assertEquals("start-date", ConfigService.get(KEY));

        assertIsOk(save("reset"));
        assertEquals("reset", ConfigService.get(KEY));
    }

    @Test
    void anyOtherValueIsRefusedNamingTheChoicesAndTheSavedOneKept() {
        assertIsOk(save("start-date"));

        for (var bad : List.of("start", "", "RESET", "Start-Date", "start_date", " reset")) {
            var resp = save(bad);
            assertEquals(403, resp.status.intValue(), bad);
            assertEquals(REFUSAL, refusal(resp), bad);
        }
        assertEquals("start-date", ConfigService.get(KEY));
    }

    @Test
    void removingTheChoiceLeavesItUnset() {
        assertIsOk(save("start-date"));

        assertIsOk(DELETE("/api/config/" + KEY));

        assertNull(ConfigService.get(KEY));
    }

    @Test
    void theCatalogListsTheChoice() {
        assertTrue(ConfigKeyCatalog.isRead(KEY));
        assertTrue(ConfigKeyCatalog.isRead("provider.ollama-cloud.subscriptionMeasureFrom"));
    }
}
