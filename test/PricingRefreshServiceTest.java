import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import models.Agent;
import models.Config;
import models.Conversation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.OperatorAlerts;
import services.PricingRefreshService;
import services.ProviderModelReferences;
import services.TimezoneResolver;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Unit tests for {@link services.PricingRefreshService}. The service does
 * three things in different code paths: catalog ID matching, missing-price
 * filling, and operator-override preservation. Each is exercised here without
 * touching the network — tests pass a hand-built JsonObject mimicking
 * LiteLLM's shape to {@link PricingRefreshService#applyCatalog(JsonObject)}.
 */
class PricingRefreshServiceTest extends UnitTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        // Service short-circuits when the toggle is off; tests need it on
        // for applyCatalog to actually mutate provider configs through the
        // refresh() entrypoint (we mostly call applyCatalog directly here,
        // bypassing the toggle, but the few tests that exercise refresh()
        // need this seeded).
        ConfigService.set("pricing.refresh.enabled", "true");
    }

    /**
     * Build a minimal LiteLLM-shaped catalog. Keys are model ids; each value
     * carries per-token prices in the same field names LiteLLM publishes.
     */
    private static JsonObject catalog(Object... pairs) {
        var obj = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            obj.add((String) pairs[i], JsonParser.parseString((String) pairs[i + 1]));
        }
        return obj;
    }

    private static String pricesJson(double inputPerToken, double outputPerToken) {
        return "{\"input_cost_per_token\":" + inputPerToken
                + ",\"output_cost_per_token\":" + outputPerToken + "}";
    }

    // ─── lookupCatalog: id-matching strategy ──────────────────────────

    @Test
    void lookupMatchesBareId() {
        var c = catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5));
        assertNotNull(PricingRefreshService.lookupCatalog(c, "gpt-4o"));
    }

    @Test
    void lookupStripsProviderPrefix() {
        // OpenRouter ids look like "openai/gpt-4o" — match the bare form.
        var c = catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5));
        assertNotNull(PricingRefreshService.lookupCatalog(c, "openai/gpt-4o"));
    }

    @Test
    void lookupStripsVersionSuffix() {
        // Date-pinned ids like "gpt-4o-2024-08-06" should match "gpt-4o".
        var c = catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5));
        assertNotNull(PricingRefreshService.lookupCatalog(c, "gpt-4o-2024-08-06"));
    }

    @Test
    void lookupStripsBothPrefixAndSuffix() {
        var c = catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5));
        assertNotNull(PricingRefreshService.lookupCatalog(c, "openai/gpt-4o-2024-08-06"));
    }

    @Test
    void lookupStripsOllamaTag() {
        // Local Ollama ids carry :tag suffix — should fall through to bare.
        var c = catalog("kimi-k2.5", pricesJson(0.0, 0.0));
        assertNotNull(PricingRefreshService.lookupCatalog(c, "kimi-k2.5:latest"));
    }

    @Test
    void lookupReturnsNullForUnknownModel() {
        var c = catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5));
        assertNull(PricingRefreshService.lookupCatalog(c, "imaginary-model-9000"));
    }

    @Test
    void lookupPrefersExactMatchOverNormalizedFallback() {
        // Both keys exist; the as-is candidate wins so the more specific
        // entry is used over the bare form.
        var c = catalog(
                "gpt-4o", pricesJson(2.5e-6, 1.0e-5),
                "gpt-4o-2024-08-06", pricesJson(5.0e-6, 2.0e-5)
        );
        var match = PricingRefreshService.lookupCatalog(c, "gpt-4o-2024-08-06");
        assertEquals(5.0e-6, match.get("input_cost_per_token").getAsDouble(), 1e-12);
    }

    // ─── applyCatalog: filling missing prices ────────────────────────

    @Test
    void applyFillsMissingPromptAndCompletionPrices() {
        seedProviderModels("custom-compat", """
                [{"id":"gpt-4o","name":"GPT-4o","supportsThinking":false}]""");
        var c = catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5));

        var result = PricingRefreshService.applyCatalog(c);
        assertEquals(1, result.providersScanned());
        assertEquals(1, result.modelsUpdated());

        var saved = ConfigService.get("provider.custom-compat.models");
        var savedModel = JsonParser.parseString(saved).getAsJsonArray().get(0).getAsJsonObject();
        // Per-million conversion: 2.5e-6 × 1_000_000 = 2.5
        assertEquals(2.5, savedModel.get("promptPrice").getAsDouble(), 1e-9);
        assertEquals(10.0, savedModel.get("completionPrice").getAsDouble(), 1e-9);
    }

    @Test
    void applyFillsCacheReadAndCacheWritePrices() {
        seedProviderModels("custom-compat", """
                [{"id":"gpt-4o","name":"GPT-4o"}]""");
        var c = catalog("gpt-4o",
                "{\"input_cost_per_token\":2.5e-6,\"output_cost_per_token\":1.0e-5,"
                + "\"cache_read_input_token_cost\":1.25e-7,"
                + "\"cache_creation_input_token_cost\":3.125e-6}");

        PricingRefreshService.applyCatalog(c);

        var saved = ConfigService.get("provider.custom-compat.models");
        var savedModel = JsonParser.parseString(saved).getAsJsonArray().get(0).getAsJsonObject();
        assertEquals(0.125, savedModel.get("cachedReadPrice").getAsDouble(), 1e-9);
        assertEquals(3.125, savedModel.get("cacheWritePrice").getAsDouble(), 1e-9);
    }

    @Test
    void aProviderWhoseListWasNotReadKeepsItsStoredPricesAndHasOnlyItsMissingOnesFilled() {
        // Without the provider's own list there is no telling which prices it publishes itself, so LiteLLM only
        // fills the gaps: the stored 99.99 stays though LiteLLM says 2.5.
        seedProviderModels("custom-compat", """
                [{"id":"gpt-4o","promptPrice":99.99}]""");
        var c = catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5));

        var result = PricingRefreshService.applyCatalog(c);
        assertEquals(1, result.modelsUpdated()); // completionPrice was filled
        var saved = ConfigService.get("provider.custom-compat.models");
        var savedModel = JsonParser.parseString(saved).getAsJsonArray().get(0).getAsJsonObject();
        assertEquals(99.99, savedModel.get("promptPrice").getAsDouble(), 1e-9);
        assertEquals(10.0, savedModel.get("completionPrice").getAsDouble(), 1e-9);
    }

    @Test
    void applyTreatsExplicitMinusOneAsMissing() {
        // -1 means "unset" in JClaw's price convention; refresh should
        // treat it the same as field-absent and fill it.
        seedProviderModels("custom-compat", """
                [{"id":"gpt-4o","promptPrice":-1,"completionPrice":-1}]""");
        var c = catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5));

        PricingRefreshService.applyCatalog(c);

        var saved = ConfigService.get("provider.custom-compat.models");
        var savedModel = JsonParser.parseString(saved).getAsJsonArray().get(0).getAsJsonObject();
        assertEquals(2.5, savedModel.get("promptPrice").getAsDouble(), 1e-9);
        assertEquals(10.0, savedModel.get("completionPrice").getAsDouble(), 1e-9);
    }

    @Test
    void aStoredZeroStaysWhenTheProvidersListWasNotRead() {
        seedProviderModels("custom-compat", """
                [{"id":"gpt-4o","promptPrice":0,"completionPrice":0}]""");
        var c = catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5));

        var result = PricingRefreshService.applyCatalog(c);
        assertEquals(0, result.modelsUpdated());
        var saved = ConfigService.get("provider.custom-compat.models");
        var savedModel = JsonParser.parseString(saved).getAsJsonArray().get(0).getAsJsonObject();
        assertEquals(0.0, savedModel.get("promptPrice").getAsDouble(), 1e-9);
        assertEquals(0.0, savedModel.get("completionPrice").getAsDouble(), 1e-9);
    }

    @Test
    void applySkipsFreeAndLocalProviders() {
        // ollama-cloud, ollama-local, lm-studio, and loadtest-mock are in
        // the SKIPPED_PROVIDERS set — they're free / local / synthetic and
        // shouldn't appear in LiteLLM lookups.
        seedProviderModels("ollama-cloud", """
                [{"id":"kimi-k2.5"}]""");
        seedProviderModels("ollama-local", """
                [{"id":"kimi-k2.5"}]""");
        seedProviderModels("lm-studio", """
                [{"id":"qwen3-7b"}]""");
        seedProviderModels("loadtest-mock", """
                [{"id":"mock-model"}]""");
        var c = catalog("kimi-k2.5", pricesJson(2.5e-6, 1.0e-5));

        var result = PricingRefreshService.applyCatalog(c);
        assertEquals(0, result.providersScanned());
        assertEquals(0, result.modelsUpdated());

        // Saved models JSON must remain untouched (no promptPrice key
        // sneaked in from the LiteLLM entry above).
        var saved = ConfigService.get("provider.ollama-cloud.models");
        var savedModel = JsonParser.parseString(saved).getAsJsonArray().get(0).getAsJsonObject();
        assertFalse(savedModel.has("promptPrice"));
    }

    @Test
    void applyHandlesProviderWithNoModels() {
        seedProviderModels("custom-compat", "[]");
        var c = catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5));

        var result = PricingRefreshService.applyCatalog(c);
        assertEquals(1, result.providersScanned());
        assertEquals(0, result.modelsUpdated());
    }

    @Test
    void applyHandlesProviderWithCorruptModelsJson() {
        // Defensive: malformed JSON in provider.X.models shouldn't crash the
        // refresh — that provider is skipped and the others still process.
        seedProviderModels("custom-compat", "this-is-not-valid-json");
        seedProviderModels("anthropic", """
                [{"id":"claude-3-5-sonnet"}]""");
        var c = catalog("claude-3-5-sonnet", pricesJson(3.0e-6, 1.5e-5));

        var result = PricingRefreshService.applyCatalog(c);
        assertEquals(2, result.providersScanned());
        assertEquals(1, result.modelsUpdated());
    }

    @Test
    void applyDoesNotMatchModelAbsentFromCatalog() {
        seedProviderModels("custom-compat", """
                [{"id":"unknown-future-model"}]""");
        var c = catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5));

        var result = PricingRefreshService.applyCatalog(c);
        assertEquals(1, result.providersScanned());
        assertEquals(0, result.modelsUpdated());

        var saved = ConfigService.get("provider.custom-compat.models");
        var savedModel = JsonParser.parseString(saved).getAsJsonArray().get(0).getAsJsonObject();
        assertFalse(savedModel.has("promptPrice"));
    }

    // ─── refresh: toggle gating ──────────────────────────────────────

    @Test
    void refreshSkippedWhenToggleDisabled() {
        ConfigService.set("pricing.refresh.enabled", "false");
        var result = PricingRefreshService.refresh();
        assertTrue(result.skipped());
        assertEquals(0, result.providersScanned());
        assertEquals(0, result.modelsUpdated());
    }

    @Test
    void refreshSkippedWhenToggleAbsent() {
        // Default state: key isn't set at all. Should also skip.
        new Config(); // ensure model class loads under JPA
        ConfigService.set("pricing.refresh.enabled", null);
        var result = PricingRefreshService.refresh();
        assertTrue(result.skipped());
    }

    @Test
    void aProviderWhosePricesTheDatabaseCannotStoreIsAWarningAndTheOtherProvidersPricesAreStored() {
        var unpriced = """
                [{"id":"gpt-4o","name":"GPT-4o"}]""";
        seedProviderModels("unwritable", unpriced);
        seedProviderModels("custom-compat", unpriced);
        var c = catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5));
        var databaseFailure = assertThrows(RuntimeException.class, () -> Tx.run(() -> JPA.em()
                .createNativeQuery("SELECT * FROM config_unwritable_in_test").getResultList())).getMessage();

        PricingRefreshService.RefreshResult result;
        ConfigService.failWritesForTest("provider.unwritable.models");
        try {
            // Stands in for the refresh route's request transaction, which Play's request threads hold.
            result = Tx.run(() -> PricingRefreshService.applyCatalog(c));
        } finally {
            ConfigService.failWritesForTest(null);
        }

        assertEquals(new PricingRefreshService.RefreshResult(false, 2, 1, List.of("unwritable: " + databaseFailure)),
                result);
        assertEquals(JsonParser.parseString("""
                [{"id":"gpt-4o","name":"GPT-4o","promptPrice":2.5,"completionPrice":10.0}]"""),
                JsonParser.parseString(storedRow("provider.custom-compat.models")));
        assertEquals(unpriced, storedRow("provider.unwritable.models"));
    }

    // ─── applyPrices: replacing stale prices (JF-1267) ─────────────────

    @Test
    void aStoredPriceIsReplacedByThePriceTheProvidersOwnListGivesToday() {
        seedProviderModels("openrouter", """
                [{"id":"deepseek/deepseek-v4-pro","promptPrice":0.435,"completionPrice":0.87,"cachedReadPrice":0.003625}]""");
        // LiteLLM's figure for the same model differs; the provider's own list wins where it gives a price.
        var liteLlm = catalog("deepseek/deepseek-v4-pro", pricesJson(1.32e-6, 3.96e-6));
        var listed = Map.of("openrouter", listedPrices("deepseek/deepseek-v4-pro",
                Map.of("promptPrice", 0.888, "completionPrice", 1.508, "cachedReadPrice", 0.2)));

        var result = PricingRefreshService.applyPrices(liteLlm, listed);

        assertEquals(new PricingRefreshService.RefreshResult(false, 1, 1, List.of()), result);
        assertEquals(JsonParser.parseString("""
                [{"id":"deepseek/deepseek-v4-pro","promptPrice":0.888,"completionPrice":1.508,"cachedReadPrice":0.2}]"""),
                JsonParser.parseString(storedRow("provider.openrouter.models")));
    }

    @Test
    void aPriceTheOperatorEnteredStaysWhateverTheProvidersListGives() {
        seedProviderModels("openrouter", """
                [{"id":"vendor/m","promptPrice":5.0,"completionPrice":0.0,"cachedReadPrice":0.1,
                  "operatorPrices":["completionPrice","promptPrice"]}]""");
        var listed = Map.of("openrouter", listedPrices("vendor/m",
                Map.of("promptPrice", 0.888, "completionPrice", 1.508, "cachedReadPrice", 0.2)));

        var result = PricingRefreshService.applyPrices(new JsonObject(), listed);

        assertEquals(new PricingRefreshService.RefreshResult(false, 1, 1, List.of()), result);
        assertEquals(JsonParser.parseString("""
                [{"id":"vendor/m","promptPrice":5.0,"completionPrice":0.0,"cachedReadPrice":0.2,
                  "operatorPrices":["completionPrice","promptPrice"]}]"""),
                JsonParser.parseString(storedRow("provider.openrouter.models")));
    }

    @Test
    void whereTheProvidersListGivesNoPriceLiteLlmsReplacesTheStoredOne() {
        seedProviderModels("custom-compat", """
                [{"id":"gpt-4o","promptPrice":1.0,"completionPrice":4.0}]""");
        var liteLlm = catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5));
        var listed = Map.of("custom-compat", listedPrices("gpt-4o", Map.of()));

        var result = PricingRefreshService.applyPrices(liteLlm, listed);

        assertEquals(new PricingRefreshService.RefreshResult(false, 1, 1, List.of()), result);
        assertEquals(JsonParser.parseString("""
                [{"id":"gpt-4o","promptPrice":2.5,"completionPrice":10.0}]"""),
                JsonParser.parseString(storedRow("provider.custom-compat.models")));
    }

    @Test
    void aPriceNoSourceGivesTodayIsKept() {
        var stored = """
                [{"id":"gone/model","promptPrice":2.0,"completionPrice":6.0}]""";
        seedProviderModels("openrouter", stored);
        var listed = Map.of("openrouter", listedPrices("other/model", Map.of("promptPrice", 1.0)));

        var result = PricingRefreshService.applyPrices(new JsonObject(), listed);

        assertEquals(new PricingRefreshService.RefreshResult(false, 1, 0, List.of()), result);
        assertEquals(stored, storedRow("provider.openrouter.models"));
    }

    @Test
    void aModelTheProvidersListNoLongerHasKeepsItsPricesThoughLiteLlmPricesItElsewhere() {
        var stored = """
                [{"id":"deepseek/deepseek-r1","promptPrice":0.7,"completionPrice":2.5}]""";
        seedProviderModels("openrouter", stored);
        var liteLlm = catalog("deepseek-r1", pricesJson(5.5e-7, 2.19e-6));
        var listed = Map.of("openrouter", listedPrices("deepseek/deepseek-v4-pro", Map.of("promptPrice", 0.888)));

        var result = PricingRefreshService.applyPrices(liteLlm, listed);

        assertEquals(new PricingRefreshService.RefreshResult(false, 1, 0, List.of()), result);
        assertEquals(stored, storedRow("provider.openrouter.models"));
    }

    @Test
    void aPriceAlreadyCurrentIsNeitherCountedNorWritten() {
        var stored = """
                [{"id":"vendor/m","promptPrice":0.888,"completionPrice":1.508}]""";
        seedProviderModels("openrouter", stored);
        var listed = Map.of("openrouter", listedPrices("vendor/m", Map.of("promptPrice", 0.888, "completionPrice", 1.508)));

        var result = PricingRefreshService.applyPrices(new JsonObject(), listed);

        assertEquals(new PricingRefreshService.RefreshResult(false, 1, 0, List.of()), result);
        assertEquals(stored, storedRow("provider.openrouter.models"));
    }

    @Test
    void aRefreshReadsEachProvidersOwnListAndReplacesItsStalePrices() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var list = """
                    {"data":[{"id":"vendor/model","context_length":128000,
                              "pricing":{"prompt":"0.000001","completion":"0.000002"}}]}""";
            server.enqueue(jsonResponse(200, list));
            server.enqueue(jsonResponse(200, list));
            configureProvider("custom-compat", server);
            seedProviderModels("custom-compat", """
                    [{"id":"vendor/model","promptPrice":0.435,"completionPrice":0.87}]""");

            var result = PricingRefreshService.refreshWith(new JsonObject());

            assertEquals(new PricingRefreshService.RefreshResult(false, 1, 1, List.of()), result);
            assertEquals(JsonParser.parseString("""
                    [{"id":"vendor/model","promptPrice":1.0,"completionPrice":2.0}]"""),
                    JsonParser.parseString(storedRow("provider.custom-compat.models")));
        }
    }

    @Test
    void aProviderWhoseListCannotBeReadIsAWarningAndOnlyHasItsMissingPricesFilled() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(jsonResponse(500, "{\"error\":\"down\"}"));
            configureProvider("custom-compat", server);
            seedProviderModels("custom-compat", """
                    [{"id":"gpt-4o","promptPrice":1.0}]""");

            var result = PricingRefreshService.refreshWith(catalog("gpt-4o", pricesJson(2.5e-6, 1.0e-5)));

            assertEquals(new PricingRefreshService.RefreshResult(false, 1, 1, List.of("custom-compat: its model list "
                    + "could not be read (Provider returned HTTP 500), so only its missing prices were filled")), result);
            assertEquals(JsonParser.parseString("""
                    [{"id":"gpt-4o","promptPrice":1.0,"completionPrice":10.0}]"""),
                    JsonParser.parseString(storedRow("provider.custom-compat.models")));
        }
    }

    @Test
    void aRefreshWithNoLiteLlmManifestSaysSoAndStillAppliesTheProvidersOwnList() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var list = """
                    {"data":[{"id":"vendor/model","pricing":{"prompt":"0.000001","completion":"0.000002"}}]}""";
            server.enqueue(jsonResponse(200, list));
            server.enqueue(jsonResponse(200, list));
            configureProvider("custom-compat", server);
            seedProviderModels("custom-compat", """
                    [{"id":"vendor/model","promptPrice":0.435,"completionPrice":0.87}]""");

            var result = PricingRefreshService.refreshWith(null);

            assertEquals(new PricingRefreshService.RefreshResult(false, 1, 1,
                    List.of("Failed to fetch LiteLLM pricing catalog from " + PricingRefreshService.LITELLM_URL)), result);
            assertEquals(JsonParser.parseString("""
                    [{"id":"vendor/model","promptPrice":1.0,"completionPrice":2.0}]"""),
                    JsonParser.parseString(storedRow("provider.custom-compat.models")));
        }
    }

    @Test
    void listedPricesKeepOnlyThePricesAListGives() {
        var listed = PricingRefreshService.ListedPrices.of(List.of(
                Map.of("id", "a", "promptPrice", 0.5, "completionPrice", -1.0, "cachedReadPrice", 0.0),
                Map.of("id", "", "promptPrice", 9.0),
                Map.of("name", "no id", "promptPrice", 9.0)));

        assertEquals(Map.of("a", Map.of("promptPrice", 0.5, "cachedReadPrice", 0.0)), listed.byModel());
    }

    // ─── retireUnlisted: models a provider's list stopped naming (JF-1268) ───────

    private static final Instant T0 = Instant.parse("2026-12-16T19:00:00Z");
    private static final Map<String, Set<String>> LISTS_OTHER = Map.of("openrouter", Set.of("other/model"));

    @Test
    void aModelItsProvidersListLeavesOutIsCountedFromTheFirstRead() {
        seedProviderModels("openrouter", """
                [{"id":"gone/model","promptPrice":1.0},{"id":"kept/model"}]""");

        var retired = retireAt(T0, Map.of("openrouter", Set.of("kept/model")));

        assertEquals(new PricingRefreshService.Retired(List.of(), List.of()), retired);
        assertEquals(JsonParser.parseString("""
                [{"id":"gone/model","promptPrice":1.0,"unlistedSince":"2026-12-16T19:00:00Z","unlistedReads":1},
                 {"id":"kept/model"}]"""), JsonParser.parseString(storedRow("provider.openrouter.models")));
    }

    @Test
    void aModelIsRemovedOnlyOnceThreeReadsSpanningTwoDaysHaveMissedIt() {
        seedProviderModels("openrouter", """
                [{"id":"gone/model"}]""");

        retireAt(T0, LISTS_OTHER);
        retireAt(T0.plus(Duration.ofHours(24)), LISTS_OTHER);
        var thirdReadTooSoon = retireAt(T0.plus(Duration.ofHours(47)).minusSeconds(1), LISTS_OTHER);
        assertEquals(new PricingRefreshService.Retired(List.of(), List.of()), thirdReadTooSoon);
        assertEquals(JsonParser.parseString("""
                [{"id":"gone/model","unlistedSince":"2026-12-16T19:00:00Z","unlistedReads":3}]"""),
                JsonParser.parseString(storedRow("provider.openrouter.models")));

        var removed = retireAt(T0.plus(Duration.ofHours(47)), LISTS_OTHER);

        assertEquals(new PricingRefreshService.Retired(List.of("gone/model on openrouter"), List.of()), removed);
        assertEquals("[]", storedRow("provider.openrouter.models"));
    }

    @Test
    void twoReadsDoNotRemoveAModelHoweverFarApartTheyAre() {
        seedProviderModels("openrouter", """
                [{"id":"gone/model"}]""");

        retireAt(T0, LISTS_OTHER);
        var secondRead = retireAt(T0.plus(Duration.ofDays(3)), LISTS_OTHER);
        assertEquals(new PricingRefreshService.Retired(List.of(), List.of()), secondRead);

        var thirdRead = retireAt(T0.plus(Duration.ofDays(3)).plus(Duration.ofHours(1)), LISTS_OTHER);

        assertEquals(new PricingRefreshService.Retired(List.of("gone/model on openrouter"), List.of()), thirdRead);
    }

    @Test
    void aModelItsProvidersListNamesAgainLosesItsCount() {
        seedProviderModels("openrouter", """
                [{"id":"back/model","promptPrice":1.0,"unlistedSince":"2026-12-16T19:00:00Z","unlistedReads":2,
                  "unlistedAlerted":true}]""");

        var retired = retireAt(T0.plus(Duration.ofDays(2)), Map.of("openrouter", Set.of("back/model")));

        assertEquals(new PricingRefreshService.Retired(List.of(), List.of()), retired);
        assertEquals(JsonParser.parseString("""
                [{"id":"back/model","promptPrice":1.0}]"""), JsonParser.parseString(storedRow("provider.openrouter.models")));
    }

    @Test
    void aSuffixedModelWhoseBaseModelIsListedIsNeverCounted() {
        var stored = """
                [{"id":"minimax/minimax-m4:floor","promptPrice":0.3}]""";
        seedProviderModels("openrouter", stored);
        var lists = Map.of("openrouter", Set.of("minimax/minimax-m4"));

        for (int night = 0; night < 4; night++) {
            assertEquals(new PricingRefreshService.Retired(List.of(), List.of()),
                    retireAt(T0.plus(Duration.ofDays(night)), lists));
        }

        assertEquals(stored, storedRow("provider.openrouter.models"));
    }

    @Test
    void aProviderWithNoListOrAnEmptyOneIsLeftAsItIs() {
        var stored = """
                [{"id":"gone/model"}]""";
        seedProviderModels("openrouter", stored);

        assertEquals(new PricingRefreshService.Retired(List.of(), List.of()), retireAt(T0, Map.of()));
        assertEquals(new PricingRefreshService.Retired(List.of(), List.of()),
                retireAt(T0, Map.of("openrouter", Set.of())));

        assertEquals(stored, storedRow("provider.openrouter.models"));
    }

    @Test
    void aModelStillInUseIsKeptAndTheOperatorIsAlertedOnceNamingTheUse() {
        seedProviderModels("openrouter", """
                [{"id":"gone/model"}]""");
        // ConfigService's cache outlives Fixtures.deleteDatabase, so a later test in this JVM would still see the use.
        ConfigService.set("caption.provider", "openrouter");
        ConfigService.set("caption.model", "gone/model");
        try {
            retireAt(T0, LISTS_OTHER);
            retireAt(T0.plus(Duration.ofHours(24)), LISTS_OTHER);

            var alerts = alertsSent(() -> {
                var kept = retireAt(T0.plus(Duration.ofHours(48)), LISTS_OTHER);
                assertEquals(new PricingRefreshService.Retired(List.of(), List.of(
                        "openrouter: model gone/model is no longer listed but is still in use, so it was kept")), kept);
                retireAt(T0.plus(Duration.ofHours(72)), LISTS_OTHER);
            });

            assertEquals(List.of(new OperatorAlerts.Sent(OperatorAlerts.unlistedModelInUseAlert("openrouter",
                    "gone/model", T0.atZone(TimezoneResolver.appZone()).toLocalDate(),
                    Tx.run(() -> ProviderModelReferences.find("openrouter", "gone/model"))), true)), alerts);
            assertEquals(JsonParser.parseString("""
                    [{"id":"gone/model","unlistedSince":"2026-12-16T19:00:00Z","unlistedReads":4,
                      "unlistedAlerted":true}]"""), JsonParser.parseString(storedRow("provider.openrouter.models")));
        } finally {
            ConfigService.delete("caption.provider");
            ConfigService.delete("caption.model");
        }
    }

    @Test
    void aRemovedModelsChatsGoBackToTheirAgentsModelAndTheOperatorIsTold() {
        seedProviderModels("openrouter", """
                [{"id":"gone/model"}]""");
        var chatId = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "jf1268-agent";
            agent.modelProvider = "other";
            agent.modelId = "x";
            agent.enabled = true;
            agent.save();
            var chat = ConversationService.create(agent, "web", null);
            ConversationService.setModelOverride(chat, "openrouter", "gone/model");
            return chat.id;
        });
        retireAt(T0, LISTS_OTHER);
        retireAt(T0.plus(Duration.ofHours(24)), LISTS_OTHER);

        var events = new ArrayList<EventLogger.Captured>();
        var alerts = alertsSent(() -> events.addAll(EventLogger.captureForTest(
                () -> retireAt(T0.plus(Duration.ofHours(48)), LISTS_OTHER))));

        assertEquals(List.of(new OperatorAlerts.Sent(OperatorAlerts.unlistedModelRemovedAlert("openrouter", "gone/model",
                T0.atZone(TimezoneResolver.appZone()).toLocalDate(), 1), false)), alerts);
        assertEquals(List.of(new EventLogger.Captured("INFO", "llm", null, null, "Removed model gone/model from provider "
                + "openrouter: its own model list has not listed it since 2026-12-16T19:00:00Z", null)),
                events.stream().filter(e -> "llm".equals(e.category())).toList());
        assertEquals(java.util.Arrays.asList(null, null), Tx.run(() -> {
            Conversation chat = Conversation.findById(chatId);
            return java.util.Arrays.asList(chat.modelProviderOverride, chat.modelIdOverride);
        }));
        assertEquals("[]", storedRow("provider.openrouter.models"));
    }

    @Test
    void aRefreshCountsAModelItsProvidersFullListLeavesOut() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var list = """
                    {"data":[{"id":"vendor/model","pricing":{"prompt":"0.000001","completion":"0.000002"}}]}""";
            server.enqueue(jsonResponse(200, list));
            server.enqueue(jsonResponse(200, list));
            configureProvider("custom-compat", server);
            seedProviderModels("custom-compat", """
                    [{"id":"vendor/model","promptPrice":1.0,"completionPrice":2.0},{"id":"gone/model"}]""");

            var result = new PricingRefreshService.RefreshResult[1];
            AppClock.runWith(Clock.fixed(T0, ZoneOffset.UTC), () -> result[0] = PricingRefreshService.refreshWith(new JsonObject()));

            assertEquals(new PricingRefreshService.RefreshResult(false, 1, 0, List.of(), List.of()), result[0]);
            assertEquals(JsonParser.parseString("""
                    [{"id":"vendor/model","promptPrice":1.0,"completionPrice":2.0},
                     {"id":"gone/model","unlistedSince":"2026-12-16T19:00:00Z","unlistedReads":1}]"""),
                    JsonParser.parseString(storedRow("provider.custom-compat.models")));
        }
    }

    @Test
    void aProviderWhoseFullListCannotBeReadIsAWarningAndHasNoModelCounted() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(jsonResponse(200, """
                    {"data":[{"id":"vendor/model","pricing":{"prompt":"0.000001","completion":"0.000002"}}]}"""));
            server.enqueue(jsonResponse(500, "{\"error\":\"down\"}"));
            configureProvider("custom-compat", server);
            var stored = """
                    [{"id":"vendor/model","promptPrice":1.0,"completionPrice":2.0},{"id":"gone/model"}]""";
            seedProviderModels("custom-compat", stored);

            var result = PricingRefreshService.refreshWith(new JsonObject());

            assertEquals(new PricingRefreshService.RefreshResult(false, 1, 0, List.of("custom-compat: its full model "
                    + "list could not be read, so none of its models was checked for removal"), List.of()), result);
            assertEquals(stored, storedRow("provider.custom-compat.models"));
        }
    }

    private static PricingRefreshService.Retired retireAt(Instant when, Map<String, Set<String>> lists) {
        var out = new PricingRefreshService.Retired[1];
        AppClock.runWith(Clock.fixed(when, ZoneOffset.UTC), () -> out[0] = PricingRefreshService.retireUnlisted(lists));
        return out[0];
    }

    /** The alerts {@code body} sends, to a destination that takes none. */
    private static List<OperatorAlerts.Sent> alertsSent(Runnable body) {
        ConfigService.set(OperatorAlerts.KEY, "web:" + Long.MAX_VALUE);
        try {
            return OperatorAlerts.captureSentForTest(body);
        } finally {
            ConfigService.delete(OperatorAlerts.KEY);
        }
    }

    private static PricingRefreshService.ListedPrices listedPrices(String id, Map<String, Double> prices) {
        return new PricingRefreshService.ListedPrices(Map.of(id, prices));
    }

    private static void configureProvider(String name, MockWebServer server) {
        var url = server.url("/").toString();
        ConfigService.set("provider." + name + ".baseUrl", url.substring(0, url.length() - 1));
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
    }

    private static MockResponse jsonResponse(int code, String body) {
        return new MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build();
    }

    private static String storedRow(String key) {
        return Tx.run(() -> Config.findByKey(key).value);
    }

    private void seedProviderModels(String name, String modelsJson) {
        ConfigService.set("provider." + name + ".models", modelsJson);
    }

    // --- private helper branch coverage (reflection) ---

    private static double callExtractPerMillion(com.google.gson.JsonObject entry, String key)
            throws Exception {
        var m = PricingRefreshService.class.getDeclaredMethod(
                "extractPerMillion", com.google.gson.JsonObject.class, String.class);
        m.setAccessible(true);
        return (double) m.invoke(null, entry, key);
    }

    private static boolean callFillIfMissing(com.google.gson.JsonObject model, String field, double value)
            throws Exception {
        var m = PricingRefreshService.class.getDeclaredMethod(
                "fillIfMissing", com.google.gson.JsonObject.class, String.class, double.class);
        m.setAccessible(true);
        return (boolean) m.invoke(null, model, field, value);
    }

    @Test
    void extractPerMillionReturnsNegativeOneForMissingKey() throws Exception {
        var entry = new com.google.gson.JsonObject();
        assertEquals(-1.0, callExtractPerMillion(entry, "absent"), 0.0001);
    }

    @Test
    void extractPerMillionReturnsNegativeOneForNullValue() throws Exception {
        var entry = new com.google.gson.JsonObject();
        entry.add("k", com.google.gson.JsonNull.INSTANCE);
        assertEquals(-1.0, callExtractPerMillion(entry, "k"), 0.0001);
    }

    @Test
    void extractPerMillionConvertsPerTokenToPerMillion() throws Exception {
        var entry = new com.google.gson.JsonObject();
        entry.addProperty("input_cost_per_token", 0.000003);
        assertEquals(3.0, callExtractPerMillion(entry, "input_cost_per_token"), 0.0001);
    }

    @Test
    void fillIfMissingReturnsFalseForNegativeNewValue() throws Exception {
        var model = new com.google.gson.JsonObject();
        assertFalse(callFillIfMissing(model, "promptPrice", -1.0));
        assertFalse(model.has("promptPrice"));
    }

    @Test
    void fillIfMissingPersistsWhenFieldAbsent() throws Exception {
        var model = new com.google.gson.JsonObject();
        assertTrue(callFillIfMissing(model, "promptPrice", 2.5));
        assertEquals(2.5, model.get("promptPrice").getAsDouble(), 0.0001);
    }

    @Test
    void fillIfMissingPreservesExistingNonSentinelValue() throws Exception {
        // Operator-set value (anything other than -1) must survive.
        var model = new com.google.gson.JsonObject();
        model.addProperty("promptPrice", 5.0);
        assertFalse(callFillIfMissing(model, "promptPrice", 99.0));
        assertEquals(5.0, model.get("promptPrice").getAsDouble(), 0.0001);
    }

    @Test
    void fillIfMissingOverwritesSentinelValue() throws Exception {
        // -1 sentinel means "no value yet" → overwrite with the new value.
        var model = new com.google.gson.JsonObject();
        model.addProperty("promptPrice", -1.0);
        assertTrue(callFillIfMissing(model, "promptPrice", 4.2));
        assertEquals(4.2, model.get("promptPrice").getAsDouble(), 0.0001);
    }

    // ─── JCLAW-1077: capabilities from the same catalog ─────────────

    /** LiteLLM capability shape. Unknown flags are null there, not false. */
    private static String capsJson(String... flags) {
        var sb = new StringBuilder("{\"input_cost_per_token\":1.0e-6");
        for (var f : flags) sb.append(",\"").append(f).append("\":true");
        return sb.append('}').toString();
    }

    private static JsonObject savedModel(String provider) {
        return JsonParser.parseString(ConfigService.get("provider." + provider + ".models"))
                .getAsJsonArray().get(0).getAsJsonObject();
    }

    @Test
    void fillsVisionThinkingAndAudioFromTheCatalog() {
        seedProviderModels("together", """
                [{"id":"moonshotai/Kimi-K2.5","supportsVision":false,"supportsThinking":false}]""");
        var c = catalog("together_ai/moonshotai/Kimi-K2.5",
                capsJson("supports_vision", "supports_reasoning", "supports_audio_input"));

        PricingRefreshService.applyCatalog(c);

        var m = savedModel("together");
        assertTrue(m.get("supportsVision").getAsBoolean());
        assertTrue(m.get("supportsThinking").getAsBoolean());
        assertTrue(m.get("supportsAudio").getAsBoolean());
    }

    @Test
    void neverClearsACapabilityTheProviderAlreadyReported() {
        // Upward only: a community catalog may add to what the provider said,
        // never contradict it.
        seedProviderModels("together", """
                [{"id":"some-model","supportsVision":true,"supportsThinking":true}]""");
        var c = catalog("some-model", capsJson()); // no capability flags at all

        PricingRefreshService.applyCatalog(c);

        var m = savedModel("together");
        assertTrue(m.get("supportsVision").getAsBoolean(), "vision survived");
        assertTrue(m.get("supportsThinking").getAsBoolean(), "thinking survived");
    }

    @Test
    void neverOverridesAnExplicitToolsAnswer() {
        // A stored false is the operator's checkbox or a negative learned from a
        // real provider rejection (JCLAW-1076) — not a community file's to undo.
        seedProviderModels("together", """
                [{"id":"chatonly","supportsTools":false}]""");
        var c = catalog("chatonly", capsJson("supports_function_calling"));

        PricingRefreshService.applyCatalog(c);

        assertFalse(savedModel("together").get("supportsTools").getAsBoolean(),
                "an authoritative no is not overturned by the catalog");
    }

    @Test
    void makesAnImplicitToolsYesExplicit() {
        seedProviderModels("together", """
                [{"id":"agentic"}]""");
        var c = catalog("agentic", capsJson("supports_function_calling"));

        PricingRefreshService.applyCatalog(c);

        assertTrue(savedModel("together").get("supportsTools").getAsBoolean());
    }

    @Test
    void matchesCapabilitiesAcrossHostsButNotPrices() {
        // The real shape of the Together miss: LiteLLM keys Kimi under other
        // hosts and in lower case, so the strict chain finds nothing. Capability
        // belongs to the model and may cross hosts; price belongs to the host
        // and must not.
        seedProviderModels("together", """
                [{"id":"moonshotai/Kimi-K2.6"}]""");
        var c = catalog("azure_ai/kimi-k2.6",
                capsJson("supports_vision", "supports_reasoning", "supports_function_calling"));

        PricingRefreshService.applyCatalog(c);

        var m = savedModel("together");
        assertTrue(m.get("supportsVision").getAsBoolean(), "capability crossed hosts");
        assertTrue(m.get("supportsThinking").getAsBoolean());
        assertFalse(m.has("promptPrice"),
                "Azure's price must not be imported for a model served by Together");
    }

    @Test
    void leavesAModelTheCatalogDoesNotCoverAlone() {
        seedProviderModels("together", """
                [{"id":"unknown/Model-X","supportsVision":false}]""");
        var c = catalog("something-else", capsJson("supports_vision"));

        PricingRefreshService.applyCatalog(c);

        var m = savedModel("together");
        assertFalse(m.get("supportsVision").getAsBoolean(), "no capability invented");
        assertFalse(m.has("supportsTools"));
    }
}
