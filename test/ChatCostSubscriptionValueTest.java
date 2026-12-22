import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.ConversationService;
import services.OllamaCloudRates;
import services.TimezoneResolver;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * JF-1353: the cost response carries each subscription's fee and value over 7 days, 30 days and all time, fleet-wide,
 * each turn priced at Ollama's published price for when it ran.
 */
class ChatCostSubscriptionValueTest extends FunctionalTest {

    private static final String OLLAMA = "ollama-cloud";
    private static final String RESET_KEY = "cost.metrics.resetAt";
    private static final List<String> PROVIDER_KEYS = List.of(".baseUrl", ".apiKey", ".paymentModality",
            ".subscriptionMonthlyUsd", ".subscriptionStartedAt");
    private static final double CENT = 1e-6;

    /** A weekday two to four days back, so its peak and off-peak hours are both past and inside every window. */
    private Instant weekday;
    private LocalDate started;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.delete(RESET_KEY);
        AuthFixture.seedAdminPassword("changeme");
        var day = Instant.now().minus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.DAYS);
        while (isWeekend(day)) day = day.minus(1, ChronoUnit.DAYS);
        weekday = day;
        started = LocalDate.ofInstant(Instant.now(), TimezoneResolver.appZone()).minusDays(20);
        ConfigService.set("provider.ollama-cloud.baseUrl", "https://ollama.com/v1");
        ConfigService.set("provider.ollama-cloud.apiKey", "test-key");
        ConfigService.set("provider.ollama-cloud.paymentModality", "SUBSCRIPTION");
        ConfigService.set("provider.ollama-cloud.subscriptionMonthlyUsd", "100");
        ConfigService.set("provider.ollama-cloud.subscriptionStartedAt", started.toString());
        llm.ProviderRegistry.refresh();
        AppClock.runWith(Clock.fixed(Instant.parse("2026-12-22T03:00:00Z"), ZoneOffset.UTC),
                () -> OllamaCloudRates.refresh(OllamaPricingFixture.fivePage()));
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    @AfterEach
    void forgetTheSubscription() {
        ConfigService.delete(RESET_KEY);
        ConfigService.delete(OllamaCloudRates.CONFIG_KEY);
        for (var suffix : PROVIDER_KEYS) ConfigService.delete("provider." + OLLAMA + suffix);
        llm.ProviderRegistry.refresh();
        clearCookies();
    }

    private static boolean isWeekend(Instant day) {
        var dow = day.atZone(ZoneOffset.UTC).getDayOfWeek();
        return dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY;
    }

    private Instant at(int hourUtc) {
        return weekday.plus(hourUtc, ChronoUnit.HOURS);
    }

    private static Agent agent(String name) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = name;
            agent.modelProvider = OLLAMA;
            agent.modelId = "deepseek-v4.1-flash";
            agent.enabled = true;
            agent.save();
            return agent;
        });
    }

    private static void reply(Agent agent, Instant at, String model, long prompt, long cached, long completion) {
        var usage = """
                {"prompt":%d,"cached":%d,"completion":%d,"total":%d,"reasoning":0,"modelProvider":"%s","modelId":"%s"}
                """.formatted(prompt, cached, completion, prompt + completion, OLLAMA, model);
        AppClock.runWith(Clock.fixed(at, ZoneOffset.UTC), () -> Tx.run(() -> {
            var conversation = ConversationService.create(Agent.findById(agent.id), "web", "jf1353-" + at);
            ConversationService.appendAssistantMessage(conversation, "a reply", null, usage);
            return null;
        }));
    }

    /**
     * Agent one: a turn at 14:00 UTC (peak: 200k × $0.30 + 800k × $0.006 + 100k × $1.20 = $0.1848), one at 03:00 UTC
     * (off-peak, half that: $0.0924) and one on a model Ollama does not list. Agent two: a peak turn of a dated build.
     */
    private long seedTurns() {
        var one = agent("jf1353-one");
        var two = agent("jf1353-two");
        reply(one, at(14), "deepseek-v4.1-flash", 1_000_000, 800_000, 100_000);
        reply(one, at(3), "deepseek-v4.1-flash", 1_000_000, 800_000, 100_000);
        reply(one, at(5), "minimax-m3.5", 300_000, 0, 10_000);
        reply(two, at(15), "deepseek-v4.1-flash:1214", 100_000, 0, 0);
        reply(one, Instant.now().minus(25, ChronoUnit.DAYS), "deepseek-v4.1-flash", 1_000_000, 0, 0);
        return one.id;
    }

    private JsonObject cost(String query) {
        var response = GET("/api/metrics/cost" + query);
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private static JsonObject ollama(JsonObject cost) {
        for (var s : cost.getAsJsonArray("subscriptions")) {
            if (s.getAsJsonObject().get("provider").getAsString().equals(OLLAMA)) return s.getAsJsonObject();
        }
        throw new AssertionError("no ollama-cloud entry: " + cost.get("subscriptions"));
    }

    private static JsonObject window(JsonObject subscription, String key) {
        for (var w : subscription.getAsJsonArray("windows")) {
            if (w.getAsJsonObject().get("key").getAsString().equals(key)) return w.getAsJsonObject();
        }
        throw new AssertionError("no " + key + " window: " + subscription);
    }

    private static List<String> strings(JsonArray array) {
        var out = new ArrayList<String>();
        array.forEach(e -> out.add(e.getAsString()));
        return out;
    }

    @Test
    void eachWindowPricesEveryTurnAtTheRateForWhenItRanAndNamesWhatHasNoPrice() {
        seedTurns();

        var ollama = ollama(cost("?since=" + Instant.now().minus(7, ChronoUnit.DAYS)));

        assertEquals(started.toString(), ollama.get("startedAt").getAsString());
        assertEquals(100d, ollama.get("monthlyUsd").getAsDouble(), CENT);
        assertEquals("2026-12-22T03:00:00Z", ollama.get("ratesFetchedAt").getAsString());
        var week = window(ollama, "7d");
        assertEquals("window", week.get("startKind").getAsString());
        assertEquals(7d, week.get("days").getAsDouble(), CENT);
        assertEquals(100d * 7 / 30, week.get("fee").getAsDouble(), CENT);
        assertEquals(4, week.get("turns").getAsInt());
        assertEquals(0.1848 + 0.0924 + 0.03, week.get("value").getAsDouble(), CENT);
        assertEquals(310_000, week.get("unpricedTokens").getAsLong());
        assertEquals(List.of("minimax-m3.5"), strings(week.getAsJsonArray("unpricedModels")));
    }

    @Test
    void aStartDateInsideThirtyDaysCutsThatWindowAndAllTimeThereAndLeavesEarlierTurnsOut() {
        seedTurns();

        var ollama = ollama(cost(""));

        var startOfDay = started.atStartOfDay(TimezoneResolver.appZone()).toInstant();
        for (var key : List.of("30d", "all")) {
            var w = window(ollama, key);
            assertEquals(startOfDay.toString(), w.get("from").getAsString(), key);
            assertEquals("start-date", w.get("startKind").getAsString(), key);
            var days = Duration.between(startOfDay, Instant.parse(w.get("to").getAsString())).toMillis() / 86_400_000d;
            assertEquals(days, w.get("days").getAsDouble(), CENT, key);
            assertEquals(100 * days / 30, w.get("fee").getAsDouble(), CENT, key);
            assertEquals(4, w.get("turns").getAsInt(), "the turn 25 days back ran before the start: " + key);
        }
    }

    @Test
    void theValueIsFleetWideWhateverTheAgentFilter() {
        var one = seedTurns();

        var filtered = cost("?agentId=" + one);

        assertEquals(4, filtered.getAsJsonArray("rows").size(), "the rows follow the filter");
        assertEquals(4, window(ollama(filtered), "7d").get("turns").getAsInt(), "the value does not");
    }

    @Test
    void aResetLaterThanTheStartDateStartsEveryWindow() {
        seedTurns();
        ConfigService.set(RESET_KEY, at(4).toString());

        var ollama = ollama(cost(""));

        for (var key : List.of("7d", "30d", "all")) {
            var w = window(ollama, key);
            assertEquals(at(4).toString(), w.get("from").getAsString(), key);
            assertEquals("reset", w.get("startKind").getAsString(), key);
            assertEquals(3, w.get("turns").getAsInt(), "the 03:00 turn ran before the reset: " + key);
            assertEquals(0.1848 + 0.03, w.get("value").getAsDouble(), CENT, key);
        }
    }

    @Test
    void withoutAStartDateAllTimeStartsAtTheProvidersFirstTurn() {
        ConfigService.delete("provider.ollama-cloud.subscriptionStartedAt");
        llm.ProviderRegistry.refresh();
        seedTurns();

        var ollama = ollama(cost(""));

        assertTrue(ollama.get("startedAt").isJsonNull());
        var all = window(ollama, "all");
        assertEquals("first-turn", all.get("startKind").getAsString());
        assertEquals(ollama.get("firstTurnAt").getAsString(), all.get("from").getAsString());
        assertEquals(5, all.get("turns").getAsInt());
    }

    @Test
    void anAgentOtherThanMainGetsNoFleetWideValue() {
        seedTurns();
        var custom = agent("jf1353-custom");
        var request = newRequest();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
        request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(custom.id)));
        try {
            var response = GET(request, "/api/metrics/cost");
            assertIsOk(response);
            var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
            assertEquals(new JsonArray(), body.getAsJsonArray("subscriptions"));
        } finally {
            clearCookies();
        }
    }
}
