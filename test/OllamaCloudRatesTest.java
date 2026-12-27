import llm.ProviderRegistry;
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
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;


/**
 * JF-1353: Ollama Cloud's published prices, read from ollama.com/pricing's table. Each read stores every model it lists;
 * a stored model the page leaves out is dropped once three reads spanning 47 hours have missed it, and a page listing no
 * model or fewer than half the stored ones is taken for broken and keeps the table.
 */
class OllamaCloudRatesTest extends UnitTest {

    private static final Instant READ_AT = Instant.parse("2026-12-22T03:00:00Z");
    private static final String LITELLM = PricingRefreshService.LITELLM_URL;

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
        ProviderRegistry.refresh();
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

    /** The five-model page without {@code dropped}, with deepseek-v4.1-flash's input price at {@code flashInput}. */
    private static String pageWithout(String dropped, String flashInput) {
        var rows = new ArrayList<String>();
        rows.add(OllamaPricingFixture.row("clef", "$0.24", "-", "-"));
        rows.add(OllamaPricingFixture.row("deepseek-v4.1-flash", flashInput, "$0.006", "$1.20"));
        rows.add(OllamaPricingFixture.row("deepseek-v4.1-flash (Off-Peak)", "$0.15", "$0.003", "$0.60"));
        rows.add(OllamaPricingFixture.row("deepseek-v4-pro", "$1.32", "$0.044", "$3.96"));
        rows.add(OllamaPricingFixture.row("deepseek-v4-pro (Off-Peak)", "$0.66", "$0.022", "$1.98"));
        rows.add(OllamaPricingFixture.row("gpt-oss:120b", "$0.15", "$0.014", "$0.60"));
        rows.add(OllamaPricingFixture.row("kimi-k3.1-pro", "$2.00", "$0.20", "$10.00"));
        rows.removeIf(r -> r.contains(">" + dropped + "<") || r.contains(">" + dropped + " (Off-Peak)<"));
        return OllamaPricingFixture.page(rows.toArray(String[]::new));
    }

    private static OllamaCloudRates.Refreshed readAt(Instant at, String html) {
        return AppClock.callWith(Clock.fixed(at, ZoneOffset.UTC), () -> OllamaCloudRates.refresh(html));
    }

    private static Map<String, ModelRates> storedModels() {
        return OllamaCloudRates.stored().models();
    }

    @Test
    void eachListedModelHasItsInputCachedAndOutputPricesWithOffPeakWhereListedAndDashAsUnknown() {
        var read = OllamaCloudRates.parse(OllamaPricingFixture.fivePage());

        assertEquals(fiveModels(), read.models());
        assertEquals(List.copyOf(fiveModels().keySet()), List.copyOf(read.models().keySet()));
        assertEquals(List.of(), read.warnings());
    }

    @Test
    void anOffPeakRowMatchesItsModelWhateverItsCaseOrPlace() {
        var read = OllamaCloudRates.parse(OllamaPricingFixture.page(
                OllamaPricingFixture.row("DeepSeek-V4-Pro (off-peak)", "$0.66", "$0.022", "$1.98"),
                OllamaPricingFixture.row("deepseek-v4-pro", "$1.32", "$0.044", "$3.96")));

        assertEquals(Map.of("deepseek-v4-pro", new ModelRates(new Rates(1.32, 0.044, 3.96), new Rates(0.66, 0.022, 1.98))),
                read.models());
        assertEquals(List.of(), read.warnings());
    }

    @Test
    void anOffPeakRowWithNoOtherRowForItsModelIsLeftOutWithAWarning() {
        var read = OllamaCloudRates.parse(OllamaPricingFixture.page(
                OllamaPricingFixture.row("kimi-k3.1-pro", "$2.00", "$0.20", "$10.00"),
                OllamaPricingFixture.row("deepseek-v4-pro (Off-Peak)", "$0.66", "$0.022", "$1.98")));

        assertEquals(Map.of("kimi-k3.1-pro", new ModelRates(new Rates(2.00, 0.20, 10.00), null)), read.models());
        assertEquals(List.of("https://ollama.com/pricing lists off-peak prices for deepseek-v4-pro but no other prices "
                + "for it, so they were left out"), read.warnings());
    }

    @Test
    void aPageThatNoLongerStatesTheOffPeakHoursIsReadWithAWarning() {
        var rows = new String[] {
                OllamaPricingFixture.row("deepseek-v4-pro", "$1.32", "$0.044", "$3.96"),
                OllamaPricingFixture.row("deepseek-v4-pro (Off-Peak)", "$0.66", "$0.022", "$1.98")};
        var changed = OllamaCloudRates.parse(OllamaPricingFixture.pageSaying(
                "Off-peak pricing apply outside 14:00 and 20:00 UTC on weekdays.", rows));

        assertEquals(1, changed.models().size());
        assertEquals(List.of("https://ollama.com/pricing no longer says off-peak prices apply outside 12:00 and 18:00 UTC "
                + "on weekdays and all day on weekends, so turns may be priced at the wrong hours"), changed.warnings());
        assertEquals(List.of(), OllamaCloudRates.parse(OllamaPricingFixture.pageSaying("", OllamaPricingFixture.row(
                "kimi-k3.1-pro", "$2.00", "$0.20", "$10.00"))).warnings(), "no off-peak prices, so no hours to check");
        var refreshed = readAt(READ_AT, OllamaPricingFixture.pageSaying("", rows));
        assertEquals(1, refreshed.models(), "the warning does not stop the read");
    }

    @Test
    void aPageWithoutThePriceTableListsNoModel() {
        assertEquals(Map.of(), OllamaCloudRates.parse("<html><body><table><thead><tr><th>Plan</th><th>Price</th></tr>"
                + "</thead><tbody><tr><td>Pro</td><td>$20</td></tr></tbody></table></body></html>").models());
        assertEquals(Map.of(), OllamaCloudRates.parse("").models());
    }

    @Test
    void aRefreshStoresTheTableAndWhenItWasRead() {
        assertEquals(new OllamaCloudRates.Refreshed(5, List.of()), readAt(READ_AT, OllamaPricingFixture.fivePage()));
        assertEquals(new OllamaCloudRates.Table(fiveModels(), READ_AT), OllamaCloudRates.stored());
    }

    @Test
    void aShortReadUpdatesTheModelsItListsAndKeepsTheOneItLeftOut() {
        readAt(READ_AT, OllamaPricingFixture.fivePage());

        var later = READ_AT.plus(Duration.ofHours(1));
        assertEquals(new OllamaCloudRates.Refreshed(4, List.of()), readAt(later, pageWithout("deepseek-v4-pro", "$0.40")));

        var expected = new LinkedHashMap<>(fiveModels());
        expected.put("deepseek-v4.1-flash", new ModelRates(new Rates(0.40, 0.006, 1.20), new Rates(0.15, 0.003, 0.60)));
        assertEquals(new OllamaCloudRates.Table(expected, later), OllamaCloudRates.stored());
    }

    @Test
    void aModelLeftOutIsDroppedOnceThreeReadsSpanningFortySevenHoursMissedIt() {
        readAt(READ_AT, OllamaPricingFixture.fivePage());
        var short4 = pageWithout("deepseek-v4-pro", "$0.30");

        readAt(READ_AT.plus(Duration.ofHours(1)), short4);
        readAt(READ_AT.plus(Duration.ofHours(2)), short4);
        assertEquals(new OllamaCloudRates.Refreshed(4, List.of()), readAt(READ_AT.plus(Duration.ofHours(3)), short4));
        assertTrue(storedModels().containsKey("deepseek-v4-pro"), "three reads in two hours do not span 47 hours");

        assertEquals(new OllamaCloudRates.Refreshed(4, List.of()),
                readAt(READ_AT.plus(Duration.ofHours(48)).minusSeconds(1), short4));
        assertTrue(storedModels().containsKey("deepseek-v4-pro"), "a second short of 47 hours since the first miss");

        assertEquals(new OllamaCloudRates.Refreshed(4, List.of("deepseek-v4-pro is no longer on "
                        + "https://ollama.com/pricing, so its prices were dropped")),
                readAt(READ_AT.plus(Duration.ofHours(48)), short4));
        assertEquals(List.of("clef", "deepseek-v4.1-flash", "gpt-oss:120b", "kimi-k3.1-pro"),
                storedModels().keySet().stream().sorted().toList());
    }

    @Test
    void twoReadsMissingAModelOverFortySevenHoursKeepIt() {
        readAt(READ_AT, OllamaPricingFixture.fivePage());
        var short4 = pageWithout("deepseek-v4-pro", "$0.30");

        readAt(READ_AT.plus(Duration.ofHours(1)), short4);
        readAt(READ_AT.plus(Duration.ofHours(60)), short4);

        assertTrue(storedModels().containsKey("deepseek-v4-pro"), "two reads are not three");
    }

    @Test
    void aModelListedAgainStartsItsMissedReadsOver() {
        readAt(READ_AT, OllamaPricingFixture.fivePage());
        var short4 = pageWithout("deepseek-v4-pro", "$0.30");
        readAt(READ_AT.plus(Duration.ofHours(1)), short4);
        readAt(READ_AT.plus(Duration.ofHours(2)), short4);
        readAt(READ_AT.plus(Duration.ofHours(3)), OllamaPricingFixture.fivePage());

        readAt(READ_AT.plus(Duration.ofHours(50)), short4);

        assertTrue(storedModels().containsKey("deepseek-v4-pro"), "one miss since it came back");
    }

    @Test
    void aPageListingFewerThanHalfTheStoredModelsIsTakenForBrokenAndKeepsTheTable() {
        readAt(READ_AT, OllamaPricingFixture.fivePage());
        var two = OllamaPricingFixture.page(OllamaPricingFixture.row("clef", "$9.99", "-", "-"),
                OllamaPricingFixture.row("kimi-k3.1-pro", "$9.99", "$0.20", "$10.00"));

        assertEquals(new OllamaCloudRates.Refreshed(0, List.of("https://ollama.com/pricing listed 2 model prices, fewer "
                + "than half the 5 stored, so the stored prices were kept")), readAt(READ_AT.plusSeconds(60), two));
        assertEquals(new OllamaCloudRates.Table(fiveModels(), READ_AT), OllamaCloudRates.stored());

        var three = OllamaPricingFixture.page(OllamaPricingFixture.row("clef", "$9.99", "-", "-"),
                OllamaPricingFixture.row("gpt-oss:120b", "$0.15", "$0.014", "$0.60"),
                OllamaPricingFixture.row("kimi-k3.1-pro", "$2.00", "$0.20", "$10.00"));
        assertEquals(3, readAt(READ_AT.plusSeconds(120), three).models(), "three of five is not fewer than half");
        assertEquals(new ModelRates(new Rates(9.99, null, null), null), storedModels().get("clef"));
    }

    private static final String TWO = OllamaPricingFixture.page(OllamaPricingFixture.row("clef", "$0.24", "-", "-"),
            OllamaPricingFixture.row("kimi-k3.1-pro", "$2.00", "$0.20", "$10.00"));
    private static final OllamaCloudRates.Refreshed REFUSED_TWO = new OllamaCloudRates.Refreshed(0, List.of(
            "https://ollama.com/pricing listed 2 model prices, fewer than half the 5 stored, so the stored prices were "
                    + "kept"));

    private static Map<String, ModelRates> twoModels() {
        return Map.of("clef", fiveModels().get("clef"), "kimi-k3.1-pro", fiveModels().get("kimi-k3.1-pro"));
    }

    @Test
    void theSameShortListOnThreeReadsSpanningFortySevenHoursBecomesTheTable() {
        readAt(READ_AT, OllamaPricingFixture.fivePage());
        var first = READ_AT.plus(Duration.ofHours(1));

        assertEquals(REFUSED_TWO, readAt(first, TWO));
        assertEquals(REFUSED_TWO, readAt(first.plus(Duration.ofHours(1)), TWO));
        assertEquals(new OllamaCloudRates.Table(fiveModels(), READ_AT), OllamaCloudRates.stored(),
                "two reads keep the table");

        var third = first.plus(Duration.ofHours(47));
        assertEquals(new OllamaCloudRates.Refreshed(2, List.of("https://ollama.com/pricing listed the same 2 model "
                + "prices on 3 reads since " + first + ", so they replaced the 5 stored")), readAt(third, TWO));
        assertEquals(new OllamaCloudRates.Table(twoModels(), third), OllamaCloudRates.stored());
    }

    @Test
    void threeReadsOfTheShortListWithinFortySevenHoursKeepTheTable() {
        readAt(READ_AT, OllamaPricingFixture.fivePage());
        var first = READ_AT.plus(Duration.ofHours(1));

        readAt(first, TWO);
        readAt(first.plus(Duration.ofHours(1)), TWO);
        assertEquals(REFUSED_TWO, readAt(first.plus(Duration.ofHours(47)).minusSeconds(1), TWO));

        assertEquals(new OllamaCloudRates.Table(fiveModels(), READ_AT), OllamaCloudRates.stored());
    }

    @Test
    void aDifferentShortListStartsTheCountOver() {
        readAt(READ_AT, OllamaPricingFixture.fivePage());
        var first = READ_AT.plus(Duration.ofHours(1));
        var otherTwo = OllamaPricingFixture.page(OllamaPricingFixture.row("clef", "$0.24", "-", "-"),
                OllamaPricingFixture.row("gpt-oss:120b", "$0.15", "$0.014", "$0.60"));

        readAt(first, TWO);
        readAt(first.plus(Duration.ofHours(1)), otherTwo);
        readAt(first.plus(Duration.ofHours(2)), TWO);

        assertEquals(new OllamaCloudRates.Refreshed(0, List.of("https://ollama.com/pricing listed 2 model prices, fewer "
                        + "than half the 5 stored, so the stored prices were kept")),
                readAt(first.plus(Duration.ofHours(48)), TWO), "two reads of this list since it came back");
        assertEquals(new OllamaCloudRates.Table(fiveModels(), READ_AT), OllamaCloudRates.stored());
    }

    @Test
    void aFullReadStartsTheShortListCountOver() {
        readAt(READ_AT, OllamaPricingFixture.fivePage());
        var first = READ_AT.plus(Duration.ofHours(1));

        readAt(first, TWO);
        readAt(first.plus(Duration.ofHours(1)), TWO);
        var full = first.plus(Duration.ofHours(2));
        readAt(full, OllamaPricingFixture.fivePage());

        assertEquals(REFUSED_TWO, readAt(first.plus(Duration.ofHours(48)), TWO), "one short read since the full one");
        assertEquals(new OllamaCloudRates.Table(fiveModels(), full), OllamaCloudRates.stored());
    }

    @Test
    void aPageListingNoModelOrNoPageAtAllKeepsTheStoredPrices() {
        readAt(READ_AT, OllamaPricingFixture.fivePage());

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
    void aModelIdResolvesToItsOwnRowThenTheLongestPageNameItExtendsThenItsBase() {
        var models = new LinkedHashMap<>(fiveModels());
        models.put("glm-5.3", new ModelRates(new Rates(1.40, 0.26, 4.40), null));
        models.put("glm-5.3-flash", new ModelRates(new Rates(0.15, 0.03, 0.50), null));
        var table = new OllamaCloudRates.Table(models, READ_AT);
        var flash = fiveModels().get("deepseek-v4.1-flash");

        assertEquals(flash, table.lookup("deepseek-v4.1-flash"));
        assertEquals(flash, table.lookup("deepseek-v4.1-flash:1214"));
        assertEquals(flash, table.lookup("deepseek-v4.1-flash:1017-cloud"));
        assertEquals(flash, table.lookup("DeepSeek-V4.1-Flash"));
        assertEquals(fiveModels().get("gpt-oss:120b"), table.lookup("gpt-oss:120b"));
        assertEquals(fiveModels().get("gpt-oss:120b"), table.lookup("gpt-oss:120b-cloud"));
        assertEquals(models.get("glm-5.3-flash"), table.lookup("glm-5.3-flash-0412"), "the longest name it extends");
        assertEquals(models.get("glm-5.3"), table.lookup("glm-5.3:latest"));
        assertNull(table.lookup("gpt-oss:20b"));
        assertNull(table.lookup("minimax-m3.5"));
        assertNull(table.lookup("glm-5.30"), "a name it extends at neither : nor -");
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

    private static void configureOllamaCloud() {
        ConfigService.set("pricing.refresh.enabled", "true");
        ConfigService.set("provider.ollama-cloud.baseUrl", "https://ollama.com/v1");
        ConfigService.set("provider.ollama-cloud.apiKey", "test-key");
        ProviderRegistry.refresh();
    }

    private static PricingRefreshService.RefreshResult refreshAt(Instant at, int code, String body) {
        return AppClock.callWith(Clock.fixed(at, ZoneOffset.UTC), () -> HttpFactories.callWith(
                canned(code, body, new ArrayList<>()), PricingRefreshService::refresh));
    }

    @Test
    void thePriceRefreshStoresOllamaCloudsPricesAndReportsTheirCountApartFromLiteLlms() {
        configureOllamaCloud();

        var result = refreshAt(READ_AT, 200, OllamaPricingFixture.fivePage());

        assertEquals(new PricingRefreshService.RefreshResult(false, 0, 0, List.of(), List.of(), 5, List.of()), result);
        assertEquals(new OllamaCloudRates.Table(fiveModels(), READ_AT), OllamaCloudRates.stored());
    }

    @Test
    void thePriceRefreshReportsAFailedAShortAndABrokenOllamaRead() {
        configureOllamaCloud();
        refreshAt(READ_AT, 200, OllamaPricingFixture.fivePage());

        assertEquals(new PricingRefreshService.RefreshResult(false, 0, 0, List.of(), List.of(), 0, List.of(
                        "Failed to fetch Ollama Cloud's prices from https://ollama.com/pricing, so the stored prices "
                                + "were kept")),
                refreshAt(READ_AT.plusSeconds(60), 503, "busy"));
        assertEquals(new PricingRefreshService.RefreshResult(false, 0, 0, List.of(), List.of(), 4, List.of()),
                refreshAt(READ_AT.plusSeconds(120), 200, pageWithout("kimi-k3.1-pro", "$0.30")));
        assertEquals(new PricingRefreshService.RefreshResult(false, 0, 0, List.of(), List.of(), 0, List.of(
                        "https://ollama.com/pricing listed 1 model prices, fewer than half the 5 stored, so the stored "
                                + "prices were kept")),
                refreshAt(READ_AT.plusSeconds(180), 200, OllamaPricingFixture.page(OllamaPricingFixture.row("clef", "$0.24", "-", "-"))));
        assertTrue(storedModels().containsKey("kimi-k3.1-pro"), "one short read keeps the model it left out");
    }

    @Test
    void thePriceRefreshLeavesOllamaComAloneWhenOllamaCloudIsNotConfigured() {
        ConfigService.set("pricing.refresh.enabled", "true");
        ProviderRegistry.refresh();
        var asked = new ArrayList<String>();

        var result = HttpFactories.callWith(canned(200, OllamaPricingFixture.fivePage(), asked),
                PricingRefreshService::refresh);

        assertEquals(List.of(LITELLM), asked);
        assertEquals(new PricingRefreshService.RefreshResult(false, 0, 0, List.of(), List.of(), 0, List.of()), result);
        assertNull(OllamaCloudRates.stored());
    }

    /**
     * Answers ollama.com/pricing with {@code code} and {@code body}, LiteLLM's manifest with an empty one, and every other
     * address with a 404, recording each address asked.
     */
    private static OkHttpClient canned(int code, String body, List<String> asked) {
        Interceptor interceptor = chain -> {
            var url = chain.request().url().toString();
            asked.add(url);
            var pricing = url.equals("https://ollama.com/pricing");
            var litellm = url.equals(LITELLM);
            return new Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(pricing ? code : litellm ? 200 : 404)
                    .message("canned")
                    .body(ResponseBody.create(pricing ? body : litellm ? "{}" : "", null))
                    .build();
        };
        return new OkHttpClient.Builder().addInterceptor(interceptor).build();
    }
}
