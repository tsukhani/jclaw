import com.google.gson.JsonParser;
import llm.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigKeyCatalog;
import services.ConfigService;
import services.TimezoneResolver;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * JF-1353: {@code provider.<name>.subscriptionStartedAt}, the day a subscription began, from which Chat Cost counts every
 * window's subscription fee. A day still to come, one before 2020, or a value that is not a date, is refused at the
 * write.
 */
class SubscriptionStartedAtTest extends FunctionalTest {

    private static final String PROVIDER = "jf1353-sub";
    private static final String KEY = "provider." + PROVIDER + ".subscriptionStartedAt";

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        ConfigService.set("provider." + PROVIDER + ".baseUrl", "https://example.invalid/v1");
        ConfigService.set("provider." + PROVIDER + ".apiKey", "sk-test");
        ConfigService.delete(KEY);
        ProviderRegistry.refresh();
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    @AfterEach
    void forgetTheProvider() {
        for (var suffix : List.of(".baseUrl", ".apiKey", ".subscriptionStartedAt")) {
            ConfigService.delete("provider." + PROVIDER + suffix);
        }
        ProviderRegistry.refresh();
    }

    private static LocalDate today() {
        return LocalDate.ofInstant(Instant.now(), TimezoneResolver.appZone());
    }

    private Response save(String value) {
        return POST("/api/config", "application/json", "{\"key\":\"" + KEY + "\",\"value\":\"" + value + "\"}");
    }

    private String listedStart() {
        var resp = GET("/api/providers");
        assertIsOk(resp);
        for (var p : JsonParser.parseString(getContent(resp)).getAsJsonArray()) {
            var provider = p.getAsJsonObject();
            if (!provider.get("name").getAsString().equals(PROVIDER)) continue;
            var started = provider.get("subscriptionStartedAt");
            return started.isJsonNull() ? null : started.getAsString();
        }
        throw new AssertionError("provider not listed: " + getContent(resp));
    }

    private static String refusal(Response resp) {
        return JsonParser.parseString(getContent(resp)).getAsJsonObject().get("message").getAsString();
    }

    @Test
    void aPastDayIsSavedAndListedWithItsProvider() {
        assertNull(listedStart(), "unset until the operator sets it");

        assertIsOk(save("2026-03-17"));

        assertEquals("2026-03-17", ConfigService.get(KEY));
        assertEquals("2026-03-17", listedStart());
    }

    @Test
    void todayIsNotTheFuture() {
        assertIsOk(save(today().toString()));
        assertEquals(today().toString(), listedStart());
    }

    @Test
    void aDayAfterTodayIsRefusedWithTheDaysAndNothingIsSaved() {
        var tomorrow = today().plusDays(1);

        var resp = save(tomorrow.toString());

        assertEquals(403, resp.status.intValue(), getContent(resp));
        assertEquals(KEY + " cannot be a future date: " + tomorrow + " is after today, " + today()
                + ". Enter the day the subscription began.", refusal(resp));
        assertNull(ConfigService.get(KEY));
        assertNull(listedStart());
    }

    @Test
    void aValueThatIsNotADateIsRefusedAndTheSavedOneKept() {
        assertIsOk(save("2026-03-17"));

        for (var bad : List.of("2026-3-17", "17/03/2026", "2026-02-30", "soon")) {
            var resp = save(bad);
            assertEquals(403, resp.status.intValue(), bad);
            assertEquals(KEY + " must be a date written YYYY-MM-DD, such as 2026-03-17.", refusal(resp), bad);
        }
        assertEquals("2026-03-17", listedStart());
    }

    @Test
    void aDayBefore2020IsRefusedAndTheFirstDayOf2020Saved() {
        var resp = save("2019-12-31");
        assertEquals(403, resp.status.intValue(), getContent(resp));
        assertEquals(KEY + " must be 2020-01-01 or later: 2019-12-31 is before it. Enter the day the subscription began.",
                refusal(resp));
        var year0226 = save("0226-03-17");
        assertEquals(KEY + " must be 2020-01-01 or later: 0226-03-17 is before it. Enter the day the subscription began.",
                refusal(year0226));
        assertNull(listedStart());

        assertIsOk(save("2020-01-01"));
        assertEquals("2020-01-01", listedStart());
    }

    @Test
    void removingTheSettingLeavesTheStartUnset() {
        assertIsOk(save("2026-03-17"));

        assertIsOk(DELETE("/api/config/" + KEY));

        assertNull(ConfigService.get(KEY));
        assertNull(listedStart());
    }

    @Test
    void anEmptyValueLeavesTheStartUnset() {
        assertIsOk(save("2026-03-17"));

        assertIsOk(save(""));

        assertNull(listedStart());
    }

    @Test
    void theCatalogListsTheStartAndTheStoredPrices() {
        assertTrue(ConfigKeyCatalog.isRead(KEY));
        assertTrue(ConfigKeyCatalog.isRead("provider.ollama-cloud.subscriptionStartedAt"));
        assertTrue(ConfigKeyCatalog.isRead("pricing.ollamaCloud.rates"));
    }
}
