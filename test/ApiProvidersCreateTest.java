import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.AnthropicProvider;
import llm.OllamaProvider;
import llm.OpenAiProvider;
import llm.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.ConfigService;
import services.Tx;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@code POST /api/providers} (JF-1463): a provider's rows written together or not at all, under a name no row uses yet.
 * Each test mints its own provider names, so no earlier class's rows reach an assertion and no database wipe is needed.
 */
class ApiProvidersCreateTest extends FunctionalTest {

    private static final String KEY = "jf1463-test-key";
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
            for (var row : ConfigService.entriesUnder(prefix(name))) ConfigService.delete(row.key());
        }
        ProviderRegistry.refreshNow();
        clearCookies();
    }

    private String mint(String stem) {
        var name = stem + "-" + UUID.randomUUID().toString().substring(0, 8);
        minted.add(name);
        return name;
    }

    private static String prefix(String name) {
        return "provider." + name + ".";
    }

    private static Http.Response create(String json) {
        return POST("/api/providers", "application/json", json);
    }

    private static JsonObject json(Http.Response response) {
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    /** {@code "<status> <message>"}, the shape an error answer is asserted in. */
    private static String refusal(Http.Response response) {
        return response.status + " " + json(response).get("message").getAsString();
    }

    /** The rows stored under {@code name}, read from the database. */
    private static Map<String, String> rows(String name) {
        var rows = new LinkedHashMap<String, String>();
        for (var row : ConfigService.entriesUnder(prefix(name))) rows.put(row.key(), row.value());
        return rows;
    }

    @Test
    void aCreatedProviderIsListedAtOnceWithItsBillingAndTakesAModel() {
        var name = mint("jf1463-full");
        var response = create("""
                {"name": "%s", "baseUrl": "https://llm.example.test/v1", "apiKey": "%s",
                 "paymentModality": "subscription", "subscriptionMonthlyUsd": 20,
                 "subscriptionStartedAt": "2026-11-01"}
                """.formatted(name, KEY));

        assertEquals(201, response.status.intValue());
        var body = json(response);
        assertEquals(name, body.get("name").getAsString());
        assertEquals("openai-compatible", body.get("type").getAsString());
        assertTrue(body.get("registered").getAsBoolean());
        var config = body.getAsJsonObject("config");
        assertEquals(ConfigService.maskValue(prefix(name) + "apiKey", KEY), config.get(prefix(name) + "apiKey").getAsString());
        assertEquals("SUBSCRIPTION", config.get(prefix(name) + "paymentModality").getAsString());

        var listed = JsonParser.parseString(getContent(GET("/api/providers"))).getAsJsonArray().asList().stream()
                .map(e -> e.getAsJsonObject())
                .filter(p -> p.get("name").getAsString().equals(name))
                .findFirst().orElseThrow(() -> new AssertionError(name + " is not listed"));
        assertEquals("SUBSCRIPTION", listed.get("paymentModality").getAsString());
        assertEquals(20, listed.get("subscriptionMonthlyUsd").getAsInt());
        assertEquals("[\"PER_TOKEN\",\"SUBSCRIPTION\"]", listed.get("supportedModalities").toString());

        var added = POST("/api/providers/" + name + "/models", "application/json", "{\"id\": \"model-one\"}");
        assertIsOk(added);
        assertEquals("model-one", JsonParser.parseString(rows(name).get(prefix(name) + "models")).getAsJsonArray()
                .get(0).getAsJsonObject().get("id").getAsString());
    }

    @Test
    void aNameAloneMakesAnInactiveCard() {
        var name = mint("jf1463-skeleton");
        var response = create("{\"name\": \"%s\"}".formatted(name));

        assertEquals(201, response.status.intValue());
        assertFalse(json(response).get("registered").getAsBoolean());
        assertEquals(Map.of(prefix(name) + "type", "openai-compatible", prefix(name) + "baseUrl", "",
                prefix(name) + "apiKey", "", prefix(name) + "models", "[]"), rows(name));
        assertNull(ProviderRegistry.get(name));
    }

    @Test
    void aNameAnyRowUsesIsAConflictAndChangesNoRow() {
        var name = mint("jf1463-taken");
        Tx.run(() -> ConfigService.set(prefix(name) + "apiKey", "kept"));

        var response = create("""
                {"name": "%s", "baseUrl": "https://elsewhere.example.test/v1", "apiKey": "new"}
                """.formatted(name));

        assertEquals("409 Provider '%s' already exists; change it in Settings > LLM Providers".formatted(name),
                refusal(response));
        assertEquals(Map.of(prefix(name) + "apiKey", "kept"), rows(name));
    }

    @Test
    void aBaseUrlInTheMetadataRangeIsRefusedAndWritesNothing() {
        var name = mint("jf1463-ssrf");
        var url = "http://169.254.169.254/v1";
        var response = create("{\"name\": \"%s\", \"baseUrl\": \"%s\", \"apiKey\": \"%s\"}".formatted(name, url, KEY));

        assertEquals("403 " + ConfigService.rejectionFor(prefix(name) + "baseUrl", url), refusal(response));
        assertEquals(Map.of(), rows(name));
    }

    @Test
    void aNameOfSixtyFourCharactersIsTakenAndSixtyFiveIsNot() {
        var stem = mint("jf1463-len");
        var longest = (stem + "x".repeat(64)).substring(0, 64);
        minted.add(longest);
        assertEquals(201, create("{\"name\": \"%s\"}".formatted(longest)).status.intValue());

        var tooLong = longest + "x";
        minted.add(tooLong);
        assertEquals("400 Field 'name' is required: lowercase letters, digits and hyphens, starting with a letter or "
                + "digit, at most 64 characters", refusal(create("{\"name\": \"%s\"}".formatted(tooLong))));
        assertEquals(Map.of(), rows(tooLong));
    }

    @Test
    void aNameWithADotOrCapitalOrNoNameIsRefused() {
        var expected = "400 Field 'name' is required: lowercase letters, digits and hyphens, starting with a letter or "
                + "digit, at most 64 characters";
        assertEquals(expected, refusal(create("{\"name\": \"jf1463.dotted\"}")));
        assertEquals(expected, refusal(create("{\"name\": \"Jf1463-Upper\"}")));
        assertEquals(expected, refusal(create("{\"baseUrl\": \"https://llm.example.test/v1\"}")));
    }

    @Test
    void aNameJClawRunsItselfIsRefused() {
        assertEquals("403 'loadtest-mock' is reserved for a provider JClaw runs itself",
                refusal(create("{\"name\": \"loadtest-mock\"}")));
        assertEquals("403 'bfl' is reserved for a provider JClaw runs itself", refusal(create("{\"name\": \"bfl\"}")));
        assertEquals("403 " + ConfigService.rejectionFor("provider.router.type", "openai-compatible"),
                refusal(create("{\"name\": \"router\"}")));
    }

    @Test
    void anUnknownTypeOrFieldIsRefused() {
        var name = mint("jf1463-bad");
        assertEquals("400 Field 'type' must be openai-compatible, ollama or anthropic-compatible",
                refusal(create("{\"name\": \"%s\", \"type\": \"anthropic\"}".formatted(name))));
        assertEquals("400 Unknown field(s) apikey, discoveryUrl; a provider takes apiKey, baseUrl, displayName, enabled, keepAlive, "
                        + "leaderboardUrl, local, models, name, paymentModality, subscriptionMeasureFrom, "
                        + "subscriptionMonthlyUsd, subscriptionStartedAt, type, useNativeApi",
                refusal(create("{\"name\": \"%s\", \"apikey\": \"x\", \"discoveryUrl\": \"y\"}".formatted(name))));
        assertEquals("400 Field 'paymentModality' must be PER_TOKEN or SUBSCRIPTION",
                refusal(create("{\"name\": \"%s\", \"paymentModality\": \"monthly\"}".formatted(name))));
        assertEquals("400 Field 'subscriptionMonthlyUsd' must be a number of US dollars, 0 or more",
                refusal(create("{\"name\": \"%s\", \"subscriptionMonthlyUsd\": -1}".formatted(name))));
        assertEquals(Map.of(), rows(name));
    }

    @Test
    void ollamaSettingsGoWithTheOllamaTypeOnly() {
        var refused = mint("jf1463-compat");
        assertEquals("400 'keepAlive' and 'useNativeApi' are Ollama settings: send them with \"type\": \"ollama\"",
                refusal(create("{\"name\": \"%s\", \"keepAlive\": \"5m\"}".formatted(refused))));

        var name = mint("jf1463-gpu");
        var response = create("""
                {"name": "%s", "type": "ollama", "baseUrl": "https://gpu.example.test/v1", "apiKey": "%s",
                 "keepAlive": "-1", "useNativeApi": true, "local": true}
                """.formatted(name, KEY));
        assertEquals(201, response.status.intValue());
        var stored = rows(name);
        assertEquals("ollama", stored.get(prefix(name) + "type"));
        assertEquals("-1", stored.get(prefix(name) + "keepAlive"));
        assertEquals("true", stored.get(prefix(name) + "useNativeApi"));
        assertEquals("true", stored.get(prefix(name) + "local"));
        assertEquals(OllamaProvider.class, ProviderRegistry.get(name).getClass());
    }

    @Test
    void theTypeDecidesTheClientWhateverTheName() {
        var typed = mint("ollama-backup");
        assertEquals(201, create("""
                {"name": "%s", "type": "openai-compatible", "baseUrl": "https://llm.example.test/v1", "apiKey": "%s"}
                """.formatted(typed, KEY)).status.intValue());
        assertEquals(OpenAiProvider.class, ProviderRegistry.get(typed).getClass());

        // The rows a provider had before the type existed: its name still decides.
        var untyped = mint("ollama-legacy");
        Tx.run(() -> {
            ConfigService.set(prefix(untyped) + "baseUrl", "https://llm.example.test/v1");
            ConfigService.set(prefix(untyped) + "apiKey", KEY);
        });
        ProviderRegistry.refreshNow();
        assertEquals(OllamaProvider.class, ProviderRegistry.get(untyped).getClass());
    }

    @Test
    void anAnthropicCompatibleProviderGetsTheMessagesClient() {
        var name = mint("ollama-claude");
        assertEquals(201, create("""
                {"name": "%s", "type": "anthropic-compatible", "baseUrl": "https://llm.example.test/v1", "apiKey": "%s"}
                """.formatted(name, KEY)).status.intValue());
        assertEquals("anthropic-compatible", rows(name).get(prefix(name) + "type"));
        assertEquals(AnthropicProvider.class, ProviderRegistry.get(name).getClass());
    }

    @Test
    void aDisplayNameGivenAtCreationIsStored() {
        var name = mint("jf1471-named");
        assertEquals(201, create("{\"name\": \"%s\", \"displayName\": \"Team Claude\"}".formatted(name))
                .status.intValue());
        assertEquals("Team Claude", rows(name).get(prefix(name) + "displayName"));
    }

    @Test
    void aDisplayNameAnotherProviderGoesByIsRefusedAtCreation() {
        var name = mint("jf1471-copycat");
        assertEquals("403 'OpenRouter' already names the provider openrouter: a display name must differ from every "
                + "other provider's name, built-in label and display name.",
                refusal(create("{\"name\": \"%s\", \"displayName\": \"OpenRouter\"}".formatted(name))));
        assertEquals(Map.of(), rows(name));
    }

    @Test
    void modelsAreStoredAsTheModelRouteStoresThem() {
        var created = mint("jf1463-models");
        assertEquals(201, create("""
                {"name": "%s", "models": [{"id": "vendor/model-a", "contextWindow": 200000, "supportsVision": true}]}
                """.formatted(created)).status.intValue());

        var viaRoute = mint("jf1463-route");
        Tx.run(() -> ConfigService.set(prefix(viaRoute) + "baseUrl", "https://llm.example.test/v1"));
        assertIsOk(POST("/api/providers/" + viaRoute + "/models", "application/json",
                "{\"id\": \"vendor/model-a\", \"contextWindow\": 200000, \"supportsVision\": true}"));

        assertEquals(rows(viaRoute).get(prefix(viaRoute) + "models"), rows(created).get(prefix(created) + "models"));
    }

    @Test
    void aModelWithNoIdOrTwiceIsRefused() {
        var name = mint("jf1463-dup");
        assertEquals("400 Every model in 'models' needs an 'id'",
                refusal(create("{\"name\": \"%s\", \"models\": [{\"name\": \"No id\"}]}".formatted(name))));
        assertEquals("400 Model 'm' appears twice in 'models'",
                refusal(create("{\"name\": \"%s\", \"models\": [{\"id\": \"m\"}, {\"id\": \"m\"}]}".formatted(name))));
        assertEquals(Map.of(), rows(name));
    }
}
