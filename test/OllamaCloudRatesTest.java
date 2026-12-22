import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConfigService;
import services.OllamaCloudRates;
import services.OllamaCloudRates.ModelRates;
import services.OllamaCloudRates.Rates;
import services.PricingRefreshService;
import utils.AppClock;
import utils.HttpFactories;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** JF-1353: Ollama Cloud's published prices, read from ollama.com/pricing's table and kept while a read looks wrong. */
class OllamaCloudRatesTest extends UnitTest {

    private static final Instant READ_AT = Instant.parse("2026-12-22T03:00:00Z");

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.delete(OllamaCloudRates.CONFIG_KEY);
    }

    @AfterEach
    void forgetTheStoredPrices() {
        ConfigService.delete(OllamaCloudRates.CONFIG_KEY);
        ConfigService.delete("pricing.refresh.enabled");
        for (var suffix : List.of(".baseUrl", ".apiKey")) ConfigService.delete("provider.ollama-cloud" + suffix);
        llm.ProviderRegistry.refresh();
    }

    private static Map<String, ModelRates> fiveModels() {
        var expected = new LinkedHashMap<String, ModelRates>();
        expected.put("clef", new ModelRates(new Rates(0.24, null, null), null));
        expected.put("deepseek-v4.1-flash", new ModelRates(new Rates(0.30, 0.006, 1.20), new Rates(0.15, 0.003, 0.60)));
        expected.put("deepseek-v4-pro", new ModelRates(new Rates(1.32, 0.044, 3.96), new Rates(0.66, 0.022, 1.98)));
        expected.put("gpt-oss:120b", new ModelRates(new Rates(0.15, 0.014, 0.60), null));
        expected.put("kimi-k3.1-pro", new ModelRates(new Rates(2.00, 0.20, 10.00), null));
        return expected;
    }

    @Test
    void eachListedModelHasItsInputCachedAndOutputPricesWithOffPeakWhereListedAndDashAsUnknown() {
        assertEquals(fiveModels(), OllamaCloudRates.parse(OllamaPricingFixture.fivePage()));
        assertEquals(List.copyOf(fiveModels().keySet()),
                List.copyOf(OllamaCloudRates.parse(OllamaPricingFixture.fivePage()).keySet()));
    }

    @Test
    void anOffPeakRowListedBeforeItsModelStillFoldsIntoIt() {
        var page = OllamaPricingFixture.page(
                OllamaPricingFixture.row("deepseek-v4-pro (Off-Peak)", "$0.66", "$0.022", "$1.98"),
                OllamaPricingFixture.row("deepseek-v4-pro", "$1.32", "$0.044", "$3.96"));
        assertEquals(Map.of("deepseek-v4-pro", new ModelRates(new Rates(1.32, 0.044, 3.96), new Rates(0.66, 0.022, 1.98))),
                OllamaCloudRates.parse(page));
    }

    @Test
    void aPageWithoutThePriceTableListsNoModel() {
        assertEquals(Map.of(), OllamaCloudRates.parse("<html><body><table><thead><tr><th>Plan</th><th>Price</th></tr>"
                + "</thead><tbody><tr><td>Pro</td><td>$20</td></tr></tbody></table></body></html>"));
        assertEquals(Map.of(), OllamaCloudRates.parse(""));
    }

    @Test
    void aRefreshStoresTheTableAndWhenItWasRead() {
        var refreshed = AppClock.callWith(Clock.fixed(READ_AT, ZoneOffset.UTC),
                () -> OllamaCloudRates.refresh(OllamaPricingFixture.fivePage()));

        assertEquals(new OllamaCloudRates.Refreshed(5, List.of()), refreshed);
        var stored = OllamaCloudRates.stored();
        assertEquals(new OllamaCloudRates.Table(fiveModels(), READ_AT), stored);
    }

    @Test
    void aPageListingFewerModelsThanAreStoredKeepsTheStoredPrices() {
        AppClock.callWith(Clock.fixed(READ_AT, ZoneOffset.UTC),
                () -> OllamaCloudRates.refresh(OllamaPricingFixture.fivePage()));
        var four = OllamaPricingFixture.page(
                OllamaPricingFixture.row("clef", "$0.24", "-", "-"),
                OllamaPricingFixture.row("deepseek-v4.1-flash", "$9.99", "$0.006", "$1.20"),
                OllamaPricingFixture.row("gpt-oss:120b", "$0.15", "$0.014", "$0.60"),
                OllamaPricingFixture.row("kimi-k3.1-pro", "$2.00", "$0.20", "$10.00"));

        var refreshed = OllamaCloudRates.refresh(four);

        assertEquals(new OllamaCloudRates.Refreshed(0, List.of("https://ollama.com/pricing listed 4 model prices, fewer "
                + "than the 5 stored, so the stored prices were kept")), refreshed);
        assertEquals(new OllamaCloudRates.Table(fiveModels(), READ_AT), OllamaCloudRates.stored());
    }

    @Test
    void aPageListingAsManyModelsAsAreStoredReplacesThem() {
        AppClock.callWith(Clock.fixed(READ_AT, ZoneOffset.UTC),
                () -> OllamaCloudRates.refresh(OllamaPricingFixture.fivePage()));
        var later = READ_AT.plusSeconds(86_400);
        var five = OllamaPricingFixture.page(
                OllamaPricingFixture.row("clef", "$0.24", "-", "-"),
                OllamaPricingFixture.row("deepseek-v4.1-flash", "$0.40", "$0.006", "$1.20"),
                OllamaPricingFixture.row("deepseek-v4-pro", "$1.32", "$0.044", "$3.96"),
                OllamaPricingFixture.row("gpt-oss:120b", "$0.15", "$0.014", "$0.60"),
                OllamaPricingFixture.row("kimi-k3.1-pro", "$2.00", "$0.20", "$10.00"));

        var refreshed = AppClock.callWith(Clock.fixed(later, ZoneOffset.UTC), () -> OllamaCloudRates.refresh(five));

        assertEquals(new OllamaCloudRates.Refreshed(5, List.of()), refreshed);
        var expected = new LinkedHashMap<>(fiveModels());
        expected.put("deepseek-v4.1-flash", new ModelRates(new Rates(0.40, 0.006, 1.20), null));
        expected.put("deepseek-v4-pro", new ModelRates(new Rates(1.32, 0.044, 3.96), null));
        assertEquals(new OllamaCloudRates.Table(expected, later), OllamaCloudRates.stored());
    }

    @Test
    void aPageListingNoModelOrNoPageAtAllKeepsTheStoredPrices() {
        AppClock.callWith(Clock.fixed(READ_AT, ZoneOffset.UTC),
                () -> OllamaCloudRates.refresh(OllamaPricingFixture.fivePage()));

        assertEquals(new OllamaCloudRates.Refreshed(0, List.of("https://ollama.com/pricing listed no model prices, so "
                + "the stored prices were kept")), OllamaCloudRates.refresh(OllamaPricingFixture.page()));
        assertEquals(new OllamaCloudRates.Refreshed(0, List.of("Failed to fetch Ollama Cloud's prices from "
                + "https://ollama.com/pricing, so the stored prices were kept")), OllamaCloudRates.refresh(null));
        assertEquals(new OllamaCloudRates.Table(fiveModels(), READ_AT), OllamaCloudRates.stored());
    }

    @Test
    void nothingIsStoredUntilARefreshStoresIt() {
        assertNull(OllamaCloudRates.stored());
        assertEquals(new OllamaCloudRates.Refreshed(0, List.of("https://ollama.com/pricing listed no model prices, so "
                + "the stored prices were kept")), OllamaCloudRates.refresh("<html></html>"));
        assertNull(OllamaCloudRates.stored());
    }

    @Test
    void aDatedOrTaggedModelIdResolvesToItsBaseModelsPricesAndAnUnlistedOneToNone() {
        var table = new OllamaCloudRates.Table(fiveModels(), READ_AT);
        var flash = fiveModels().get("deepseek-v4.1-flash");

        assertEquals(flash, table.lookup("deepseek-v4.1-flash"));
        assertEquals(flash, table.lookup("deepseek-v4.1-flash:1214"));
        assertEquals(flash, table.lookup("deepseek-v4.1-flash:1017-cloud"));
        assertEquals(flash, table.lookup("DeepSeek-V4.1-Flash"));
        assertEquals(fiveModels().get("gpt-oss:120b"), table.lookup("gpt-oss:120b"));
        assertNull(table.lookup("gpt-oss:20b"));
        assertNull(table.lookup("minimax-m3.5"));
    }

    @ParameterizedTest
    @CsvSource({
            "2026-12-21T11:59:59Z, true",   // Monday, before noon UTC
            "2026-12-21T12:00:00Z, false",  // Monday, peak opens
            "2026-12-21T17:59:59Z, false",  // Monday, last peak second
            "2026-12-21T18:00:00Z, true",   // Monday, peak closed
            "2026-12-25T14:00:00Z, false",  // Friday afternoon
            "2026-12-26T14:00:00Z, true",   // Saturday afternoon
            "2026-12-27T14:00:00Z, true",   // Sunday afternoon
    })
    void offPeakIsOutsideNoonToSixUtcOnWeekdaysAndAllWeekend(String at, boolean offPeak) {
        assertEquals(offPeak, OllamaCloudRates.offPeak(Instant.parse(at)));
    }

    @Test
    void thePageIsReadFromOllamaComAndAFailedAnswerReadsAsNoPage() {
        var asked = new ArrayList<String>();
        var page = HttpFactories.callWith(canned(200, OllamaPricingFixture.fivePage(), asked),
                OllamaCloudRates::fetchPage);
        assertEquals(OllamaPricingFixture.fivePage(), page);
        assertEquals(List.of("https://ollama.com/pricing"), asked);

        assertNull(HttpFactories.callWith(canned(503, "busy", new ArrayList<>()), OllamaCloudRates::fetchPage));
    }

    @Test
    void thePriceRefreshStoresOllamaCloudsPricesWhenItIsConfigured() {
        ConfigService.set("pricing.refresh.enabled", "true");
        ConfigService.set("provider.ollama-cloud.baseUrl", "https://ollama.com/v1");
        ConfigService.set("provider.ollama-cloud.apiKey", "test-key");
        llm.ProviderRegistry.refresh();

        var result = AppClock.callWith(Clock.fixed(READ_AT, ZoneOffset.UTC), () -> HttpFactories.callWith(
                canned(200, OllamaPricingFixture.fivePage(), new ArrayList<>()), PricingRefreshService::refresh));

        assertEquals(new OllamaCloudRates.Table(fiveModels(), READ_AT), OllamaCloudRates.stored());
        assertFalse(result.warnings().stream().anyMatch(w -> w.contains("ollama.com/pricing")), result.warnings().toString());
    }

    @Test
    void thePriceRefreshLeavesOllamaComAloneWhenOllamaCloudIsNotConfigured() {
        ConfigService.set("pricing.refresh.enabled", "true");
        llm.ProviderRegistry.refresh();
        var asked = new ArrayList<String>();

        HttpFactories.callWith(canned(200, OllamaPricingFixture.fivePage(), asked), PricingRefreshService::refresh);

        assertFalse(asked.contains("https://ollama.com/pricing"), asked.toString());
        assertNull(OllamaCloudRates.stored());
    }

    /** Answers ollama.com/pricing with {@code code} and {@code body}, every other address with a 404, and records each. */
    private static OkHttpClient canned(int code, String body, List<String> asked) {
        Interceptor interceptor = chain -> {
            var url = chain.request().url().toString();
            asked.add(url);
            var pricing = url.equals("https://ollama.com/pricing");
            return new Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(pricing ? code : 404)
                    .message("canned")
                    .body(ResponseBody.create(pricing ? body : "", null))
                    .build();
        };
        return new OkHttpClient.Builder().addInterceptor(interceptor).build();
    }
}
