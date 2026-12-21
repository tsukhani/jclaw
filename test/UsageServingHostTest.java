import agents.UsageMetricsBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmProvider;
import llm.LlmTypes.ProviderMetrics;
import llm.LlmTypes.Usage;
import mockwebserver3.MockWebServer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.OpenRouterHosts;

import java.time.Duration;
import java.util.Map;

/** JF-1269: a turn's usage names the OpenRouter host its upstream costs came from, and records that host's prices. */
class UsageServingHostTest extends UnitTest {

    /** Two hosts at one price, and a dearer third. */
    private static final String ENDPOINTS = """
            {"data":{"id":"vendor/model","endpoints":[
              {"provider_name":"ModelRun","tag":"modelrun/fp4","pricing":{"prompt":"0.000000035","completion":"0.00000022",
               "input_cache_read":"0.000000001"}},
              {"provider_name":"Together","tag":"together","pricing":{"prompt":"0.00000024","completion":"0.00000096",
               "input_cache_read":"0.0000000048"}},
              {"provider_name":"PrimaLabs","tag":"primalabs/mxfp4","pricing":{"prompt":"0.00000024","completion":"0.00000096",
               "input_cache_read":"0.0000000048"}}
            ]}}""";

    /** Two providers at one input price, apart only in output price: the hosts JF-1284's built splits mistook. */
    private static final String COHERE_AND_RELACE = """
            {"data":{"id":"vendor/model","endpoints":[
              {"provider_name":"Cohere","tag":"cohere/fp8","pricing":{"prompt":"0.0000001","completion":"0.0000005",
               "input_cache_read":"0.0000000025"}},
              {"provider_name":"Relace","tag":"relace","pricing":{"prompt":"0.0000001","completion":"0.0000004",
               "input_cache_read":"0.000000002"}}
            ]}}""";

    @Test
    void aTurnWhoseCallsNameTwoProvidersRecordsNoHostEvenWhenItsSummedCostsFitOne() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, COHERE_AND_RELACE));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");
                // Cohere writes 20 tokens and Relace 2,000: the sum, 2,020 for $0.00081, is within 0.5% of Relace's
                // $0.40 per M, so the costs alone name Relace.
                var usage = usage(provider,
                        round(10_000, 20, 0.001, 0.00001, "Cohere"),
                        round(20_000, 2_000, 0.002, 0.0008, "Relace"));

                assertFalse(usage.has("servedBy"), usage.toString());
                assertFalse(usage.has("hostPrices"), usage.toString());
                assertEquals(JsonParser.parseString("[\"Cohere\",\"Relace\"]"), usage.get("servingProviders"));
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void theSameSplitWithItsProvidersUnnamedStillReadsAsTheHostItsCostsFit() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, COHERE_AND_RELACE));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");

                var usage = usage(provider,
                        round(10_000, 20, 0.001, 0.00001, null),
                        round(20_000, 2_000, 0.002, 0.0008, null));

                assertEquals(JsonParser.parseString("[\"Relace (relace)\"]"), usage.get("servedBy"));
                assertFalse(usage.has("servingProviders"), usage.toString());
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void aTurnWhoseCallsAllNameOneProviderRecordsOnlyThatProvidersHosts() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, ENDPOINTS));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");
                // Together and PrimaLabs charge alike, so the costs alone name both.
                var usage = usage(provider,
                        round(24_000, 1, 0.00576, 0.00000096, "together"),
                        round(24_700, 1, 0.005928, 0.00000096, "together"));

                assertEquals(JsonParser.parseString("[\"Together (together)\"]"), usage.get("servedBy"));
                assertEquals(0.24, usage.getAsJsonObject("hostPrices").get("promptPrice").getAsDouble(), 1e-12);
                assertEquals(JsonParser.parseString("[\"together\"]"), usage.get("servingProviders"));
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void oneNamedCallBesideACallThatNamedNoneRecordsNoHost() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, ENDPOINTS));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");

                var usage = usage(provider,
                        round(24_000, 1, 0.00576, 0.00000096, "Together"),
                        round(24_700, 1, 0.005928, 0.00000096, null));

                assertFalse(usage.has("servedBy"), usage.toString());
                assertFalse(usage.has("hostPrices"), usage.toString());
                assertEquals(JsonParser.parseString("[\"Together\"]"), usage.get("servingProviders"));
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void aNamedProviderTheHostListDoesNotSpellLikeItMatchesTheWholeListAsBefore() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, ENDPOINTS));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");

                var usage = usage(provider, round(48_700, 2, 0.011688, 0.00000192, "together-ai"));

                assertEquals(JsonParser.parseString("[\"Together (together)\",\"PrimaLabs (primalabs/mxfp4)\"]"),
                        usage.get("servedBy"));
                assertEquals(JsonParser.parseString("[\"together-ai\"]"), usage.get("servingProviders"));
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void aNamedProviderNoneOfWhoseHostsFitsTheCostsRecordsNoHost() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, ENDPOINTS));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");
                // Billed at Together's prices, but named ModelRun, whose one listed host charges less.
                var usage = usage(provider, round(48_700, 2, 0.011688, 0.00000192, "ModelRun"));

                assertFalse(usage.has("servedBy"), usage.toString());
                assertFalse(usage.has("hostPrices"), usage.toString());
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void aCallThatReportedNoUsageBesideANamedOneLeavesTheHostToTheNamedCall() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, ENDPOINTS));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");
                var turn = new LlmProvider.TurnUsage();
                turn.addRound(LlmProvider.StreamAccumulator.builder().build());
                turn.addRound(LlmProvider.StreamAccumulator.builder()
                        .usage(round(48_700, 2, 0.011688, 0.00000192, "Together")).build());

                var usage = JsonParser.parseString(UsageMetricsBuilder.buildCallUsageJson(turn, null,
                        Duration.ofSeconds(2), provider, "vendor/model")).getAsJsonObject();

                assertEquals(JsonParser.parseString("[\"Together (together)\"]"), usage.get("servedBy"));
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void oneProviderNamedInTwoCasesIsOneProvider() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, ENDPOINTS));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");

                var usage = usage(provider,
                        round(24_000, 1, 0.00576, 0.00000096, "Together"),
                        round(24_700, 1, 0.005928, 0.00000096, "TOGETHER"));

                assertEquals(JsonParser.parseString("[\"Together (together)\"]"), usage.get("servedBy"));
                assertEquals(JsonParser.parseString("[\"Together\"]"), usage.get("servingProviders"));
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void aTurnOnAModelWhoseHostListIsKeptRecordsTheHostsItsCostsNameAndThatHostsPrices() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, ENDPOINTS));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");

                // The 2026-12-18 turn: 48,700 read and 2 written, billed at 0.24/0.96.
                var usage = usage(provider, 48_700, 0, 2, 0.011688, 0.00000192);

                assertEquals(JsonParser.parseString("[\"Together (together)\",\"PrimaLabs (primalabs/mxfp4)\"]"),
                        usage.get("servedBy"));
                var prices = usage.getAsJsonObject("hostPrices");
                assertEquals(java.util.Set.of("promptPrice", "completionPrice", "cachedReadPrice", "cacheWritePrice"),
                        prices.keySet());
                assertEquals(0.24, prices.get("promptPrice").getAsDouble(), 1e-12);
                assertEquals(0.96, prices.get("completionPrice").getAsDouble(), 1e-12);
                assertEquals(0.0048, prices.get("cachedReadPrice").getAsDouble(), 1e-12);
                assertEquals(0.24, prices.get("cacheWritePrice").getAsDouble(), 1e-12, "no cache-write price listed");
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void costsThatMatchNoHostRecordNoHost() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, ENDPOINTS));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");

                var usage = usage(provider, 48_700, 0, 2, 0.02, 0.00000192);

                assertFalse(usage.has("servedBy"));
                assertFalse(usage.has("hostPrices"));
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void aTurnOnAModelWithNoHostListKeptRecordsNoHost() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var provider = OpenRouterHostsTest.configure(server);
            try {
                var usage = usage(provider, 48_700, 0, 2, 0.011688, 0.00000192);

                assertFalse(usage.has("servedBy"));
                assertFalse(usage.has("hostPrices"));
                assertEquals(0, server.getRequestCount(), "a provider not reached through OpenRouter fetches no list");
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void aTurnWithoutOpenRoutersCostBreakdownRecordsNoHost() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, ENDPOINTS));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");
                var turn = new LlmProvider.TurnUsage();
                turn.addRound(LlmProvider.StreamAccumulator.builder()
                        .usage(new Usage(48_700, 2, 48_702, 0, 0, 0, 0.011688)).build());

                var usage = JsonParser.parseString(UsageMetricsBuilder.buildCallUsageJson(turn, null,
                        Duration.ofSeconds(2), provider, "vendor/model")).getAsJsonObject();

                assertFalse(usage.has("servedBy"));
                assertFalse(usage.has("hostPrices"));
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    private static Usage round(int prompt, int completion, double promptCost, double completionCost,
                               @Nullable String servedBy) {
        return new Usage(prompt, completion, prompt + completion, 0, 0, 0, promptCost + completionCost,
                new ProviderMetrics(Map.of(
                        "cost_details.upstream_inference_prompt_cost", promptCost,
                        "cost_details.upstream_inference_completions_cost", completionCost)), servedBy);
    }

    private static JsonObject usage(String provider, Usage... rounds) {
        var turn = new LlmProvider.TurnUsage();
        for (var round : rounds) turn.addRound(LlmProvider.StreamAccumulator.builder().usage(round).build());
        return JsonParser.parseString(UsageMetricsBuilder.buildCallUsageJson(turn, null, Duration.ofSeconds(2), provider,
                "vendor/model")).getAsJsonObject();
    }

    private static JsonObject usage(String provider, int prompt, int cached, int completion, double promptCost,
                                    double completionCost) {
        var turn = new LlmProvider.TurnUsage();
        turn.addRound(LlmProvider.StreamAccumulator.builder().usage(new Usage(prompt, completion, prompt + completion, 0,
                cached, 0, promptCost + completionCost, new ProviderMetrics(Map.of(
                        "cost_details.upstream_inference_prompt_cost", promptCost,
                        "cost_details.upstream_inference_completions_cost", completionCost)))).build());
        return JsonParser.parseString(UsageMetricsBuilder.buildCallUsageJson(turn, null, Duration.ofSeconds(2), provider,
                "vendor/model")).getAsJsonObject();
    }
}
