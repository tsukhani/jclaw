import agents.UsageMetricsBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmProvider;
import llm.LlmTypes.ProviderMetrics;
import llm.LlmTypes.Usage;
import mockwebserver3.MockWebServer;
import models.Agent;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.OpenRouterHosts;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    /** A provider that prices cache writes apart from input, beside one that lists no cache-write price. */
    private static final String CACHE_WRITING_AND_COHERE = """
            {"data":{"id":"vendor/model","endpoints":[
              {"provider_name":"Anthropic","tag":"anthropic","pricing":{"prompt":"0.000003","completion":"0.000015",
               "input_cache_read":"0.0000003","input_cache_write":"0.00000375"}},
              {"provider_name":"Cohere","tag":"cohere/fp8","pricing":{"prompt":"0.0000001","completion":"0.0000005",
               "input_cache_read":"0.0000000025"}}
            ]}}""";

    @Test
    void aTurnWhoseCallsNameTwoProvidersRecordsEachProvidersHostBesideItsOwnTokensAndNoTurnWideHost() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, COHERE_AND_RELACE));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");
                // Cohere writes 20 tokens and Relace 2,000: the sum, 2,020 for $0.00081, is within 0.5% of Relace's
                // $0.40 per M, so the summed costs alone would name Relace for the whole turn.
                var usage = usage(provider,
                        round(10_000, 20, 0.001, 0.00001, "Cohere"),
                        round(20_000, 2_000, 0.002, 0.0008, "Relace"));

                assertFalse(usage.has("servedBy"), usage.toString());
                assertFalse(usage.has("hostPrices"), usage.toString());
                assertEquals(JsonParser.parseString("[\"Cohere\",\"Relace\"]"), usage.get("servingProviders"));
                var prices = removePrices(usage);
                assertEquals(JsonParser.parseString("""
                        [{"provider":"Cohere","servedBy":["Cohere (cohere/fp8)"],"prompt":10000,"cached":0,
                          "cacheCreation":0,"completion":20},
                         {"provider":"Relace","servedBy":["Relace (relace)"],"prompt":20000,"cached":0,
                          "cacheCreation":0,"completion":2000}]"""), usage.get("hostGroups"));
                assertPrices(prices.getFirst(), 0.1, 0.5, 0.0025, 0.1);
                assertPrices(prices.get(1), 0.1, 0.4, 0.002, 0.1);
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void aProvidersCallsAddUpInItsPartUnderTheSpellingItsFirstCallUsed() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, COHERE_AND_RELACE));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");
                // Relace's two calls: 30,000 read, 10,000 of them from its cache at $0.002 per M, and 2,500 output.
                var usage = usage(provider,
                        round(20_000, 10_000, 2_000, 0.00102, 0.0008, "RELACE"),
                        round(10_000, 20, 0.001, 0.00001, "Cohere"),
                        round(10_000, 0, 500, 0.001, 0.0002, "relace"));

                var prices = removePrices(usage);
                assertEquals(JsonParser.parseString("""
                        [{"provider":"RELACE","servedBy":["Relace (relace)"],"prompt":30000,"cached":10000,
                          "cacheCreation":0,"completion":2500},
                         {"provider":"Cohere","servedBy":["Cohere (cohere/fp8)"],"prompt":10000,"cached":0,
                          "cacheCreation":0,"completion":20}]"""), usage.get("hostGroups"));
                assertPrices(prices.getFirst(), 0.1, 0.4, 0.002, 0.1);
                assertEquals(JsonParser.parseString("[\"RELACE\",\"Cohere\"]"), usage.get("servingProviders"));
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void aSplitPartsCacheWritesAddUpAcrossItsCallsAndArePricedAtItsHostsCacheWritePrice() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, CACHE_WRITING_AND_COHERE));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");
                // Anthropic's calls: 12,000 uncached at $3, 4,000 cache reads at $0.30 and 6,000 cache writes at $3.75
                // per M, $0.0597, and 300 output at $15 per M, $0.0045.
                var usage = usage(provider,
                        round(10_000, 0, 4_000, 100, 0.033, 0.0015, "Anthropic"),
                        round(10_000, 20, 0.001, 0.00001, "Cohere"),
                        round(12_000, 4_000, 2_000, 200, 0.0267, 0.003, "Anthropic"));

                var prices = removePrices(usage);
                assertEquals(JsonParser.parseString("""
                        [{"provider":"Anthropic","servedBy":["Anthropic (anthropic)"],"prompt":22000,"cached":4000,
                          "cacheCreation":6000,"completion":300},
                         {"provider":"Cohere","servedBy":["Cohere (cohere/fp8)"],"prompt":10000,"cached":0,
                          "cacheCreation":0,"completion":20}]"""), usage.get("hostGroups"));
                assertPrices(prices.getFirst(), 3, 15, 0.3, 3.75);
                assertPrices(prices.get(1), 0.1, 0.5, 0.0025, 0.1);
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void aSplitTurnsPartIsMatchedOnlyAmongItsOwnProvidersHosts() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, COHERE_AND_RELACE));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");
                // Cohere's call wrote nothing, and both providers read at $0.10 per M, so the whole list fits both.
                var usage = usage(provider,
                        round(10_000, 0, 0.001, 0, "Cohere"),
                        round(20_000, 2_000, 0.002, 0.0008, "Relace"));

                removePrices(usage);
                var groups = usage.getAsJsonArray("hostGroups");
                assertEquals(JsonParser.parseString("[\"Cohere (cohere/fp8)\"]"),
                        groups.get(0).getAsJsonObject().get("servedBy"));
                assertEquals(JsonParser.parseString("[\"Relace (relace)\"]"),
                        groups.get(1).getAsJsonObject().get("servedBy"));
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void aSplitTurnOneOfWhosePartsFitsNoneOfItsProvidersHostsRecordsNoHost() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, COHERE_AND_RELACE));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");
                // Cohere's call billed three times Cohere's listed input price.
                var usage = usage(provider,
                        round(10_000, 20, 0.003, 0.00001, "Cohere"),
                        round(20_000, 2_000, 0.002, 0.0008, "Relace"));

                assertFalse(usage.has("hostGroups"), usage.toString());
                assertFalse(usage.has("servedBy"), usage.toString());
                assertFalse(usage.has("hostPrices"), usage.toString());
                assertEquals(JsonParser.parseString("[\"Cohere\",\"Relace\"]"), usage.get("servingProviders"));
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void aSplitTurnNamingAProviderTheHostListLacksRecordsNoHostRatherThanMatchingTheWholeList() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, COHERE_AND_RELACE));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");
                // Nowhere's call is billed at Relace's prices, so the whole list would name Relace for it.
                var usage = usage(provider,
                        round(10_000, 20, 0.001, 0.000008, "Nowhere"),
                        round(20_000, 2_000, 0.002, 0.0008, "Relace"));

                assertFalse(usage.has("hostGroups"), usage.toString());
                assertFalse(usage.has("servedBy"), usage.toString());
                assertFalse(usage.has("hostPrices"), usage.toString());
                assertEquals(JsonParser.parseString("[\"Nowhere\",\"Relace\"]"), usage.get("servingProviders"));
            } finally {
                OpenRouterHostsTest.forget(provider);
            }
        }
    }

    @Test
    void aSplitTurnWithACallThatNamedNoProviderRecordsNoHost() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, COHERE_AND_RELACE));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");

                var usage = usage(provider,
                        round(10_000, 20, 0.001, 0.00001, "Cohere"),
                        round(20_000, 2_000, 0.002, 0.0008, "Relace"),
                        round(20_000, 2_000, 0.002, 0.0008, null));

                assertFalse(usage.has("hostGroups"), usage.toString());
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
                assertFalse(usage.has("hostGroups"), usage.toString());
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
                assertFalse(usage.has("hostGroups"), usage.toString());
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
                assertEquals(Set.of("promptPrice", "completionPrice", "cachedReadPrice", "cacheWritePrice"),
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
    void aFailoverPartOnAnOpenRouterModelRecordsTheHostItsCostsNameAndItsMetricsInsideIt() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(OpenRouterHostsTest.json(200, ENDPOINTS));
            var provider = OpenRouterHostsTest.configure(server);
            try {
                OpenRouterHosts.fetch(provider, "vendor/model");
                var turn = new LlmProvider.TurnUsage();
                turn.recordedOn("llama-cpp", "qwen4");
                turn.addRound(LlmProvider.StreamAccumulator.builder().servedBy("llama-cpp", "qwen4")
                        .usage(new Usage(100, 5, 105, 0, 0, 0)).build());
                turn.addRound(LlmProvider.StreamAccumulator.builder().servedBy(provider, "vendor/model")
                        .usage(round(24_000, 1, 0.00576, 0.00000096, "together")).build());
                var agent = new Agent();
                agent.modelProvider = "llama-cpp";
                agent.modelId = "qwen4";

                var usage = JsonParser.parseString(UsageMetricsBuilder.buildUsageJson(turn, null, Duration.ofSeconds(2),
                        agent, new Conversation())).getAsJsonObject();

                var failover = usage.getAsJsonObject("failover");
                assertEquals(JsonParser.parseString("[\"Together (together)\"]"), failover.get("servedBy"),
                        failover.toString());
                assertPrices(failover.getAsJsonObject("hostPrices"), 0.24, 0.96, 0.0048, 0.24);
                assertEquals(JsonParser.parseString("[\"together\"]"), failover.get("servingProviders"));
                assertEquals(JsonParser.parseString("""
                        {"cost_details.upstream_inference_prompt_cost":0.00576,
                         "cost_details.upstream_inference_completions_cost":9.6E-7}"""),
                        failover.get("providerMetrics"));
                for (var key : List.of("servedBy", "hostPrices", "servingProviders", "providerMetrics")) {
                    assertFalse(usage.has(key), "the local model's own part names no host: " + usage);
                }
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
        return round(prompt, 0, completion, promptCost, completionCost, servedBy);
    }

    private static Usage round(int prompt, int cached, int completion, double promptCost, double completionCost,
                               @Nullable String servedBy) {
        return round(prompt, cached, 0, completion, promptCost, completionCost, servedBy);
    }

    private static Usage round(int prompt, int cached, int cacheCreation, int completion, double promptCost,
                               double completionCost, @Nullable String servedBy) {
        return new Usage(prompt, completion, prompt + completion, 0, cached, cacheCreation, promptCost + completionCost,
                new ProviderMetrics(Map.of(
                        "cost_details.upstream_inference_prompt_cost", promptCost,
                        "cost_details.upstream_inference_completions_cost", completionCost)), servedBy);
    }

    /** Takes each host group's prices out of {@code usage}, so its tokens and names compare exactly. */
    private static List<JsonObject> removePrices(JsonObject usage) {
        assertTrue(usage.has("hostGroups"), usage.toString());
        var prices = new ArrayList<JsonObject>();
        for (var group : usage.getAsJsonArray("hostGroups")) {
            prices.add(group.getAsJsonObject().remove("hostPrices").getAsJsonObject());
        }
        return prices;
    }

    private static void assertPrices(JsonObject prices, double prompt, double completion, double cachedRead,
                                     double cacheWrite) {
        assertEquals(Set.of("promptPrice", "completionPrice", "cachedReadPrice", "cacheWritePrice"),
                prices.keySet());
        assertEquals(prompt, prices.get("promptPrice").getAsDouble(), 1e-12);
        assertEquals(completion, prices.get("completionPrice").getAsDouble(), 1e-12);
        assertEquals(cachedRead, prices.get("cachedReadPrice").getAsDouble(), 1e-12);
        assertEquals(cacheWrite, prices.get("cacheWritePrice").getAsDouble(), 1e-12);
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
