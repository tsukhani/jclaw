import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.ConfigService;
import services.Tx;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * {@code PUT /api/providers/{name}/display-name} (JF-1471): the name the web UI and Telegram show a provider by, set
 * and cleared while the provider's own name, and every row under it, stays as it was.
 */
class ProviderDisplayNameTest extends FunctionalTest {

    private final List<String> minted = new ArrayList<>();

    @BeforeEach
    void login() {
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    @AfterEach
    void dropMintedProviders() {
        for (var name : minted) {
            for (var row : ConfigService.entriesUnder("provider." + name + ".")) ConfigService.delete(row.key());
        }
        ProviderRegistry.refreshNow();
        clearCookies();
    }

    /** A provider the registry serves, so the providers list names it. */
    private String mintProvider() {
        var name = "jf1471-" + UUID.randomUUID().toString().substring(0, 8);
        minted.add(name);
        Tx.run(() -> {
            ConfigService.set("provider." + name + ".baseUrl", "https://llm.example.test/v1");
            ConfigService.set("provider." + name + ".apiKey", "jf1471-test-key");
        });
        ProviderRegistry.refreshNow();
        return name;
    }

    private static Http.Response rename(String name, String body) {
        return PUT("/api/providers/" + name + "/display-name", "application/json", body);
    }

    private static JsonObject json(Http.Response response) {
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private static String refusal(Http.Response response) {
        return response.status + " " + json(response).get("message").getAsString();
    }

    private static String stored(String name) {
        return ConfigService.entriesUnder("provider." + name + ".displayName").stream()
                .findFirst().map(ConfigService.Entry::value).orElse(null);
    }

    /** The display name the providers list answers for {@code name}: null when it has none. */
    private static JsonElement listed(String name) {
        return JsonParser.parseString(getContent(GET("/api/providers"))).getAsJsonArray().asList().stream()
                .map(JsonElement::getAsJsonObject)
                .filter(p -> p.get("name").getAsString().equals(name))
                .findFirst().orElseThrow(() -> new AssertionError(name + " is not listed"))
                .get("displayName");
    }

    @Test
    void aDisplayNameIsStoredTrimmedAndListedWhileTheNameStays() {
        var name = mintProvider();
        var response = rename(name, "{\"displayName\": \"  Team Claude  \"}");

        assertIsOk(response);
        assertEquals(JsonParser.parseString("{\"provider\":\"" + name + "\",\"displayName\":\"Team Claude\"}"), json(response));
        assertEquals("Team Claude", stored(name));
        assertEquals("Team Claude", listed(name).getAsString());
        assertNotNull(ProviderRegistry.get(name), "the provider is still served under its own name");
    }

    @Test
    void nullOrBlankClearsTheDisplayName() {
        var name = mintProvider();
        assertIsOk(rename(name, "{\"displayName\": \"First\"}"));

        var cleared = rename(name, "{\"displayName\": null}");
        assertIsOk(cleared);
        assertEquals(JsonParser.parseString("{\"provider\":\"" + name + "\",\"displayName\":null}"), json(cleared));
        assertNull(stored(name));
        assertTrue(listed(name).isJsonNull());

        assertIsOk(rename(name, "{\"displayName\": \"Second\"}"));
        assertIsOk(rename(name, "{\"displayName\": \"   \"}"));
        assertNull(stored(name));
    }

    @Test
    void sixtyFourCharactersAreTakenAndSixtyFiveAreNot() {
        var name = mintProvider();
        var longest = "D".repeat(64);
        assertIsOk(rename(name, "{\"displayName\": \"" + longest + "\"}"));
        assertEquals(longest, stored(name));

        assertEquals("400 provider.*.displayName must be at most 64 characters, with no line breaks or other control "
                + "characters.", refusal(rename(name, "{\"displayName\": \"" + longest + "D\"}")));
        assertEquals(longest, stored(name), "a refused name changes nothing");
    }

    @Test
    void aLineBreakIsRefused() {
        var name = mintProvider();
        assertEquals("400 provider.*.displayName must be at most 64 characters, with no line breaks or other control "
                + "characters.", refusal(rename(name, "{\"displayName\": \"Two\\nLines\"}")));
        assertNull(stored(name));
    }

    @Test
    void aProviderNoRowNamesIsNotFoundAndNothingIsWritten() {
        var name = "jf1471-absent-" + UUID.randomUUID().toString().substring(0, 8);
        minted.add(name);
        assertEquals("404 Provider '" + name + "' is not configured", refusal(rename(name, "{\"displayName\": \"X\"}")));
        assertEquals(List.of(), ConfigService.entriesUnder("provider." + name + "."));
    }

    @Test
    void aBodyWithoutAStringDisplayNameIsRefused() {
        var name = mintProvider();
        assertEquals("400 Field 'displayName' is required: the name to show, or null to clear it",
                refusal(rename(name, "{}")));
        assertEquals("400 Field 'displayName' must be a string or null", refusal(rename(name, "{\"displayName\": 7}")));
    }

    @Test
    void aProviderJClawRunsItselfCannotBeRenamed() {
        assertEquals("403 'loadtest-mock' is reserved for a provider JClaw runs itself",
                refusal(rename("loadtest-mock", "{\"displayName\": \"Mock\"}")));
    }

    private static String clash(String taken, String owner) {
        return "400 '" + taken + "' already names the provider " + owner + ": a display name must differ from every "
                + "other provider's name, built-in label and display name.";
    }

    @Test
    void anotherProvidersNameOrDisplayNameIsRefusedCaseIgnored() {
        var first = mintProvider();
        var second = mintProvider();
        assertEquals(clash(first.toUpperCase(), first), refusal(rename(second, "{\"displayName\": \"" + first.toUpperCase() + "\"}")));

        assertIsOk(rename(first, "{\"displayName\": \"Team Claude\"}"));
        assertEquals(clash("team claude", first), refusal(rename(second, "{\"displayName\": \"team claude\"}")));
        assertNull(stored(second), "a refused name changes nothing");
    }

    @Test
    void aBuiltInProvidersLabelIsRefusedToEveryOtherProvider() {
        var name = mintProvider();
        assertEquals(clash("OpenRouter", "openrouter"), refusal(rename(name, "{\"displayName\": \"OpenRouter\"}")));
        assertEquals(clash("llama.CPP", "llama-cpp"), refusal(rename(name, "{\"displayName\": \"llama.CPP\"}")));
        assertNull(stored(name));
    }

    @Test
    void aProviderMayTakeItsOwnNameAndKeepItsOwnDisplayName() {
        var name = mintProvider();
        assertIsOk(rename(name, "{\"displayName\": \"" + name + "\"}"));
        assertIsOk(rename(name, "{\"displayName\": \"Team Claude\"}"));
        assertIsOk(rename(name, "{\"displayName\": \"TEAM CLAUDE\"}"));
        assertEquals("TEAM CLAUDE", stored(name));
    }

    @Test
    void aConfigWriteIsHeldToTheSameRule() {
        assertEquals("provider.*.displayName must be at most 64 characters, with no line breaks or other control "
                + "characters.", ConfigService.rejectionFor("provider.jf1471-any.displayName", "a\tb"));
        assertNull(ConfigService.rejectionFor("provider.jf1471-any.displayName", "Fine name"));
        assertNull(ConfigService.rejectionFor("provider.jf1471-any.displayName", ""));
    }
}
