import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.ProviderRegistry;
import models.OutOfTurnCall;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.OutOfTurnCalls;
import services.Tx;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * JF-1439: Chat Cost's per-token and free tables count the model calls no turn records, so the cost endpoint returns each
 * one on a provider that is not a subscription as a row under agent 0 and channel {@code outside-turn}, priced as a turn.
 */
class ChatCostOutsideTurnRowsTest extends FunctionalTest {

    private static final List<String> SUFFIXES = List.of(".baseUrl", ".apiKey", ".models", ".paymentModality",
            ".subscriptionMonthlyUsd");

    private final String perToken = "oot-pt-" + UUID.randomUUID().toString().substring(0, 8);
    private final String subscription = "oot-sub-" + UUID.randomUUID().toString().substring(0, 8);
    private final Instant since = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        ConfigService.set("provider." + perToken + ".baseUrl", "https://example.invalid/v1");
        ConfigService.set("provider." + perToken + ".apiKey", "test-key");
        ConfigService.set("provider." + perToken + ".models",
                "[{\"id\":\"cheap-1\",\"promptPrice\":0.5,\"completionPrice\":2.0,\"cachedReadPrice\":0.05}]");
        ConfigService.set("provider." + subscription + ".baseUrl", "https://example.invalid/v1");
        ConfigService.set("provider." + subscription + ".apiKey", "test-key");
        ConfigService.set("provider." + subscription + ".paymentModality", "SUBSCRIPTION");
        ConfigService.set("provider." + subscription + ".subscriptionMonthlyUsd", "20");
        ProviderRegistry.refresh();
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    @AfterEach
    void forget() {
        for (var suffix : SUFFIXES) {
            ConfigService.delete("provider." + perToken + suffix);
            ConfigService.delete("provider." + subscription + suffix);
        }
        ProviderRegistry.refresh();
        clearCookies();
    }

    private static void seed(String provider, String model, Instant at, long prompt, long cached, long completion,
                             Double costUsd) {
        Tx.run(() -> {
            var call = new OutOfTurnCall();
            call.provider = provider;
            call.modelId = model;
            call.promptTokens = prompt;
            call.cachedTokens = cached;
            call.completionTokens = completion;
            call.costUsd = costUsd;
            call.createdAt = at;
            call.save();
        });
    }

    private List<JsonObject> outsideTurnRows(String query) {
        var response = GET("/api/metrics/cost?since=" + since + query);
        assertIsOk(response);
        var out = new ArrayList<JsonObject>();
        for (var r : JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("rows")) {
            var row = r.getAsJsonObject();
            if (OutOfTurnCalls.CHANNEL.equals(row.get("channelType").getAsString())) out.add(row);
        }
        return out;
    }

    private static String fields(JsonObject usage, String... names) {
        return Arrays.stream(names).map(n -> n + "=" + (usage.has(n) ? usage.get(n).getAsString() : "-"))
                .collect(Collectors.joining(" "));
    }

    @Test
    void aPerTokenProvidersCallComesBackAsARowPricedAsATurnAndBilledWhenTheProviderBilledIt() {
        var at = Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        seed(perToken, "cheap-1", at, 1_000_000, 200_000, 100_000, null);
        seed(perToken, "cheap-1", at.plusSeconds(60), 10_000, 0, 1_000, 0.0042);
        seed(perToken, "gone-model", at.plusSeconds(120), 5_000, 0, 500, null);

        var rows = outsideTurnRows("");

        assertEquals(3, rows.size());
        var first = rows.getFirst();
        assertEquals(List.of(at.toString(), "0", perToken), List.of(first.get("timestamp").getAsString(),
                first.get("agentId").getAsString(), first.get("modelProvider").getAsString()));
        var usage = JsonParser.parseString(first.get("usageJson").getAsString()).getAsJsonObject();
        assertEquals("prompt=1000000 cached=200000 completion=100000 total=1100000 calls=1 modelProvider=" + perToken
                        + " modelId=cheap-1 outsideTurn=true promptPrice=0.5 completionPrice=2.0 cachedReadPrice=0.05 costUsd=-",
                fields(usage, "prompt", "cached", "completion", "total", "calls", "modelProvider", "modelId", "outsideTurn",
                        "promptPrice", "completionPrice", "cachedReadPrice", "costUsd"));
        var billed = JsonParser.parseString(rows.get(1).get("usageJson").getAsString()).getAsJsonObject();
        assertEquals("costUsd=0.0042", fields(billed, "costUsd"));
        var unlisted = JsonParser.parseString(rows.get(2).get("usageJson").getAsString()).getAsJsonObject();
        assertEquals("promptPrice=- completionPrice=- costUsd=-", fields(unlisted, "promptPrice", "completionPrice", "costUsd"),
                "a model its provider no longer lists has no price, as a turn on it would have none");
    }

    @Test
    void aSubscriptionsCallsAndCallsBeforeSinceAreLeftOut() {
        seed(subscription, "plan-model", Instant.now().minus(1, ChronoUnit.HOURS), 1_000, 0, 100, null);
        seed(perToken, "cheap-1", since.minusSeconds(60), 1_000, 0, 100, null);

        assertEquals(List.of(), outsideTurnRows(""));
    }

    @Test
    void anAgentsViewLeavesThemOutAndTheirChannelPicksThemAlone() {
        seed(perToken, "cheap-1", Instant.now().minus(1, ChronoUnit.HOURS), 1_000, 0, 100, null);

        assertEquals(List.of(), outsideTurnRows("&agentId=999999"));
        assertEquals(1, outsideTurnRows("&channelType=" + OutOfTurnCalls.CHANNEL).size());
        assertEquals(List.of(), outsideTurnRows("&channelType=web"));
    }
}
