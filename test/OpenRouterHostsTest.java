import com.google.gson.JsonParser;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.OpenRouterHosts;
import services.OpenRouterHosts.Host;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** JF-1269: OpenRouter's host list for a model, and which host a turn's upstream costs name. */
class OpenRouterHostsTest extends UnitTest {

    private static final AtomicInteger PROVIDERS = new AtomicInteger();

    private static final Host RELACE = new Host("Relace", "relace", 0.1, 0.4, 0.002, -1);
    private static final Host MORPH = new Host("Morph", "morph/fp8", 0.1, 0.4, 0.003, -1);
    private static final Host ALIBABA = new Host("Alibaba", "alibaba", 0.165, 0.66, 0.0033, -1);
    private static final Host NO_CACHE_PRICE = new Host("Plain", "plain", 0.2, 0.8, -1, -1);

    private static final String ENDPOINTS = """
            {"data":{"id":"vendor/model","endpoints":[
              {"provider_name":"Together","tag":"together","pricing":{"prompt":"0.00000024","completion":"0.00000096",
               "input_cache_read":"0.0000000048"}},
              {"provider_name":"Odd","tag":"odd","pricing":{"prompt":"n/a","completion":"0.000001","input_cache_write":"-1"}},
              {"provider_name":"No pricing","tag":"none"}
            ]}}""";

    // ─── parse ───────────────────────────────────────────────────────

    @Test
    void theHostListReadsEachHostsPricesPerMillionTokensAndMinusOneForAPriceItLacks() {
        var hosts = OpenRouterHosts.parse(JsonParser.parseString(ENDPOINTS));

        assertEquals(List.of(new Host("Together", "together", 0.24, 0.96, 0.0048, -1),
                new Host("Odd", "odd", -1, 1.0, -1, -1)), round(hosts));
    }

    @Test
    void anAnswerWithoutTheEndpointsShapeHasNoHosts() {
        assertEquals(List.of(), OpenRouterHosts.parse(JsonParser.parseString("{\"data\":{\"id\":\"m\"}}")));
        assertEquals(List.of(), OpenRouterHosts.parse(JsonParser.parseString("[]")));
    }

    // ─── match ───────────────────────────────────────────────────────

    @Test
    void aTurnsCostsNameTheOneHostWhosePricesReproduceThem() {
        // 48,438 uncached tokens and 266 written at Alibaba's 0.165/0.66 (a 2026-12-17 turn's breakdown).
        var matched = OpenRouterHosts.match(List.of(RELACE, ALIBABA), 48_438, 0, 0, 266, 0.00799227, 0.00017556);

        assertEquals(List.of(ALIBABA), matched);
    }

    @Test
    void twoHostsAtOnePriceBothMatch() {
        var matched = OpenRouterHosts.match(List.of(RELACE, MORPH, ALIBABA), 48_473, 0, 0, 38, 0.0048473, 0.0000152);

        assertEquals(List.of(RELACE, MORPH), matched);
    }

    @Test
    void cachedTokensAreMatchedAtEachHostsOwnCachePriceSoTheyTellHostsApart() {
        // 13,476 uncached and 95,744 cached: Relace reads its cache at 0.002/M, Morph at 0.003/M.
        var promptCost = (13_476 * 0.1 + 95_744 * 0.002) / 1_000_000;

        assertEquals(List.of(RELACE), OpenRouterHosts.match(List.of(RELACE, MORPH), 13_476, 95_744, 0, 970,
                promptCost, 970 * 0.4 / 1_000_000));
    }

    @Test
    void aHostThatListsNoCachePriceChargesCachedTokensAsAnyOtherInput() {
        var promptCost = (1_000 * 0.2 + 9_000 * 0.2) / 1_000_000;

        assertEquals(List.of(NO_CACHE_PRICE), OpenRouterHosts.match(List.of(NO_CACHE_PRICE), 1_000, 9_000, 0, 10,
                promptCost, 10 * 0.8 / 1_000_000));
    }

    @Test
    void costsNoHostReproducesMatchNone() {
        assertEquals(List.of(), OpenRouterHosts.match(List.of(RELACE, ALIBABA), 48_700, 0, 0, 2, 0.011688, 0.00000192));
    }

    @Test
    void aCostWithinHalfAPercentMatchesAndOneJustBeyondDoesNot() {
        var exact = 100_000 * 0.1 / 1_000_000;
        var reply = 100 * 0.4 / 1_000_000;

        assertEquals(List.of(RELACE), OpenRouterHosts.match(List.of(RELACE), 100_000, 0, 0, 100, exact * 1.0049, reply));
        assertEquals(List.of(), OpenRouterHosts.match(List.of(RELACE), 100_000, 0, 0, 100, exact * 1.0051, reply));
    }

    @Test
    void aCostTooSmallForTheShareToMatterMatchesWithinABillionthOfADollar() {
        // Below 2e-7 dollars, half a percent is under the 1e-9 floor, so the floor decides.
        assertEquals(List.of(RELACE), OpenRouterHosts.match(List.of(RELACE), 0, 0, 0, 0, 0.0, 9e-10));
        assertEquals(List.of(), OpenRouterHosts.match(List.of(RELACE), 0, 0, 0, 0, 0.0, 2e-9));
    }

    // ─── fetch ───────────────────────────────────────────────────────

    @Test
    void aFetchedHostListIsKeptForTheModel() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(json(200, ENDPOINTS));
            var provider = configure(server);
            try {
                assertNull(OpenRouterHosts.cached(provider, "vendor/model"));

                var hosts = OpenRouterHosts.fetch(provider, "vendor/model");

                assertEquals("/v1/models/vendor/model/endpoints", server.takeRequest().getTarget());
                assertEquals(2, hosts.size());
                assertEquals(hosts, OpenRouterHosts.cached(provider, "vendor/model"));
            } finally {
                forget(provider);
            }
        }
    }

    @Test
    void aSuffixedModelWithNoHostListOfItsOwnIsReadAsItsBaseModel() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(json(404, "{\"error\":\"not found\"}"));
            server.enqueue(json(200, ENDPOINTS));
            var provider = configure(server);
            try {
                var hosts = OpenRouterHosts.fetch(provider, "vendor/model:floor");

                assertEquals("/v1/models/vendor/model:floor/endpoints", server.takeRequest().getTarget());
                assertEquals("/v1/models/vendor/model/endpoints", server.takeRequest().getTarget());
                assertEquals(2, hosts.size());
                assertEquals(hosts, OpenRouterHosts.cached(provider, "vendor/model:floor"));
            } finally {
                forget(provider);
            }
        }
    }

    @Test
    void aHostListThatCannotBeReadIsEmptyAndNotKept() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(json(500, "{\"error\":\"down\"}"));
            var provider = configure(server);
            try {
                assertEquals(List.of(), OpenRouterHosts.fetch(provider, "vendor/model"));
                assertNull(OpenRouterHosts.cached(provider, "vendor/model"));
            } finally {
                forget(provider);
            }
        }
    }

    @Test
    void onlyAProviderReachedThroughOpenRouterListsHosts() {
        var provider = "jf1269-lists-" + PROVIDERS.incrementAndGet();
        try {
            ConfigService.set("provider." + provider + ".baseUrl", "https://openrouter.ai/api/v1");
            assertTrue(OpenRouterHosts.listsHosts(provider));
            ConfigService.set("provider." + provider + ".baseUrl", "https://api.together.xyz/v1");
            assertFalse(OpenRouterHosts.listsHosts(provider));
        } finally {
            ConfigService.delete("provider." + provider + ".baseUrl");
        }
        assertFalse(OpenRouterHosts.listsHosts(provider));
    }

    // ─── helpers ─────────────────────────────────────────────────────

    /** A provider of this test's own at {@code server}, so the process-wide cache holds nothing for it yet. */
    static String configure(MockWebServer server) {
        var provider = "jf1269-hosts-" + PROVIDERS.incrementAndGet();
        ConfigService.set("provider." + provider + ".baseUrl", server.url("/v1").toString());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        return provider;
    }

    static void forget(String provider) {
        ConfigService.delete("provider." + provider + ".baseUrl");
        ConfigService.delete("provider." + provider + ".apiKey");
    }

    static MockResponse json(int code, String body) {
        return new MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build();
    }

    /** Per-million prices to a billionth, so the per-token decimals of the answer compare exactly. */
    private static List<Host> round(List<Host> hosts) {
        return hosts.stream().map(h -> new Host(h.name(), h.tag(), r(h.promptPrice()), r(h.completionPrice()),
                r(h.cachedReadPrice()), r(h.cacheWritePrice()))).toList();
    }

    private static double r(double v) {
        return v < 0 ? v : Math.round(v * 1e9) / 1e9;
    }
}
