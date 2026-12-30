import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import llm.ProviderRegistry;
import llm.routing.SubscriptionUsage;
import models.Agent;
import models.MessageRole;
import models.OutOfTurnCall;
import models.SideAnswerUsage;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.ConversationService;
import services.OllamaCloudRates;
import services.OutOfTurnCalls;
import services.SubscriptionValue;
import services.TimezoneResolver;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * JF-1353: the cost response carries each subscription's fee and value over 7 days, 30 days and all time, fleet-wide,
 * each turn priced at Ollama's published price for when it ran. JF-1375: measured from the start date, the verdicts get
 * windows of their own, while the windows the tables bill stay cut at the reset. JF-1390: the credit period's estimate
 * counts from when Ollama began charging in dollars, when that is later than the period's start.
 */
class ChatCostSubscriptionValueTest extends FunctionalTest {

    private static final String OLLAMA = "ollama-cloud";
    private static final String RESET_KEY = "cost.metrics.resetAt";
    private static final List<String> PROVIDER_KEYS = List.of(".baseUrl", ".apiKey", ".paymentModality",
            ".subscriptionMonthlyUsd", ".subscriptionStartedAt", ".subscriptionMeasureFrom");
    private static final String MEASURE_FROM = "provider.ollama-cloud.subscriptionMeasureFrom";
    private static final String CHARGED_FROM_KEY = SubscriptionUsage.chargedFromKey(OLLAMA);
    private static final double CENT = 1e-6;
    private static final String PER_TOKEN = "jf1353-pertoken";

    /** A weekday two to four days back, so its peak and off-peak hours are both past and inside every window. */
    private Instant weekday;
    private LocalDate started;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        SubscriptionValue.forgetForTest();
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
        ProviderRegistry.refresh();
        noHistoryRead();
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
        ConfigService.delete(CHARGED_FROM_KEY);
        for (var suffix : PROVIDER_KEYS) {
            ConfigService.delete("provider." + OLLAMA + suffix);
            ConfigService.delete("provider." + PER_TOKEN + suffix);
        }
        ProviderRegistry.refresh();
        SubscriptionUsage.clearForTest(OLLAMA);
        SubscriptionValue.forgetForTest();
        clearCookies();
    }

    /**
     * Every history range as read just now and found empty, so no request of the test starts a read of ollama.com: the
     * cost request runs on a server thread no canned transport reaches.
     */
    private static void noHistoryRead() {
        for (var range : SubscriptionUsage.Range.values()) SubscriptionUsage.putHistoryForTest(OLLAMA, range, null);
    }

    private static boolean isWeekend(Instant day) {
        return switch (day.atZone(ZoneOffset.UTC).getDayOfWeek()) {
            case SATURDAY, SUNDAY -> true;
            default -> false;
        };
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

    private static long reply(Agent agent, Instant at, String model, long prompt, long cached, long completion) {
        return record(agent, at, """
                {"prompt":%d,"cached":%d,"completion":%d,"total":%d,"reasoning":0,"modelProvider":"%s","modelId":"%s"}
                """.formatted(prompt, cached, completion, prompt + completion, OLLAMA, model));
    }

    /** A chat reply carrying {@code usage}, in a conversation of its own; returns the conversation's id. */
    private static long record(Agent agent, Instant at, String usage) {
        return AppClock.callWith(Clock.fixed(at, ZoneOffset.UTC), () -> Tx.run(() -> {
            var conversation = ConversationService.create(Agent.findById(agent.id), "web", "jf1353-" + at);
            ConversationService.appendAssistantMessage(conversation, "a reply", null, usage);
            return conversation.id;
        }));
    }

    private static String usage(String provider, String model, long prompt) {
        var named = provider == null ? "" : "\"modelProvider\":\"" + provider + "\",";
        return "{\"prompt\":" + prompt + ",\"cached\":0,\"completion\":0,\"total\":" + prompt + "," + named
                + "\"modelId\":\"" + model + "\"}";
    }

    private static List<SubscriptionValue.ProviderValue> forFleet(Instant now) {
        return forFleet(null, now);
    }

    private static List<SubscriptionValue.ProviderValue> forFleet(Instant resetAt, Instant now) {
        return Tx.run(() -> SubscriptionValue.forFleet(resetAt, now));
    }

    private static SubscriptionValue.ProviderValue ollamaValue(List<SubscriptionValue.ProviderValue> values) {
        return values.stream().filter(v -> v.provider().equals(OLLAMA)).findFirst().orElseThrow();
    }

    private static SubscriptionValue.Window window(List<SubscriptionValue.ProviderValue> values, String key) {
        var ollama = values.stream().filter(v -> v.provider().equals(OLLAMA)).findFirst().orElseThrow();
        return ollama.windows().stream().filter(w -> w.key().equals(key)).findFirst().orElseThrow();
    }

    /** {@code held} equals {@code full}, the costs, summed in another order, to the cent's billionth. */
    private static void assertSameWindow(SubscriptionValue.Window full, SubscriptionValue.Window held) {
        assertEquals(full.from(), held.from());
        assertEquals(full.startKind(), held.startKind());
        assertEquals(full.fee(), held.fee(), 1e-9);
        assertEquals(full.turns(), held.turns());
        assertEquals(full.tokens(), held.tokens());
        assertEquals(full.cached(), held.cached());
        assertEquals(full.value(), held.value(), 1e-9);
        assertEquals(full.unpricedTokens(), held.unpricedTokens());
        assertEquals(full.unpricedModels(), held.unpricedModels());
        assertEquals(full.models().size(), held.models().size());
        for (var f : full.models()) {
            var h = held.models().stream().filter(m -> m.modelId().equals(f.modelId())).findFirst().orElseThrow();
            assertEquals(f.tokens(), h.tokens(), f.modelId());
            assertEquals(f.turns(), h.turns(), f.modelId());
            if (f.value() == null) {
                assertNull(h.value(), f.modelId());
            } else {
                assertEquals(f.value(), h.value(), 1e-9, f.modelId());
            }
        }
    }

    /**
     * Agent one: a turn at 14:00 UTC (peak: 200k × $0.30 + 800k × $0.006 + 100k × $1.20 = $0.1848), one at 03:00 UTC
     * (off-peak, half that: $0.0924) and one on a model Ollama does not list. Agent two: a peak turn of a dated build.
     */
    private static Agent agentById(long id) {
        return Tx.run(() -> Agent.<Agent>findById(id));
    }

    private long seedTurns() {
        var one = agent("jf1353-one");
        var two = agent("jf1353-two");
        reply(one, at(14), "deepseek-v4.1-flash", 1_000_000, 800_000, 100_000);
        reply(one, at(3), "deepseek-v4.1-flash", 1_000_000, 800_000, 100_000);
        reply(one, at(5), "minimax-m3.5", 300_000, 0, 10_000);
        reply(two, at(15), "deepseek-v4.1-flash:1214", 100_000, 0, 0);
        // kimi has no off-peak price, so this turn's value, 100k × $2.00 = $0.20, holds at any hour it runs.
        reply(one, Instant.now().minus(25, ChronoUnit.DAYS), "kimi-k3.1-pro", 100_000, 0, 0);
        return one.id;
    }

    /** The cost response with the subscriptions' figures, which Chat Cost asks for. */
    private JsonObject cost(String query) {
        var response = GET("/api/metrics/cost" + query + (query.isEmpty() ? "?" : "&") + "subscriptions=true");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private static JsonObject ollama(JsonObject cost) {
        return cost.getAsJsonArray("subscriptions").asList().stream()
                .filter(s -> s.getAsJsonObject().get("provider").getAsString().equals(OLLAMA))
                .map(JsonElement::getAsJsonObject)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no ollama-cloud entry: " + cost.get("subscriptions")));
    }

    private static JsonObject window(JsonObject subscription, String key) {
        return subscription.getAsJsonArray("windows").asList().stream()
                .filter(w -> w.getAsJsonObject().get("key").getAsString().equals(key))
                .map(JsonElement::getAsJsonObject)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no " + key + " window: " + subscription));
    }

    private static JsonObject verdict(JsonObject subscription, String key) {
        return subscription.getAsJsonArray("verdictWindows").asList().stream()
                .filter(w -> w.getAsJsonObject().get("key").getAsString().equals(key))
                .map(JsonElement::getAsJsonObject)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no " + key + " verdict window: " + subscription));
    }

    private void choose(String measureFrom) {
        assertIsOk(POST("/api/config", "application/json",
                "{\"key\":\"" + MEASURE_FROM + "\",\"value\":\"" + measureFrom + "\"}"));
    }

    private static double days(JsonObject window) {
        return Duration.between(Instant.parse(window.get("from").getAsString()),
                Instant.parse(window.get("to").getAsString())).toMillis() / 86_400_000d;
    }

    /** The windows a reset at 04:00 on {@link #weekday} gives, whatever the verdicts are measured from. */
    private void assertCutAtTheReset(JsonObject ollama) {
        for (var key : List.of("7d", "30d", "all")) {
            var w = window(ollama, key);
            assertEquals(at(4).toString(), w.get("from").getAsString(), key);
            assertEquals("reset", w.get("startKind").getAsString(), key);
            assertEquals(100 * days(w) / 30, w.get("fee").getAsDouble(), CENT, key);
            assertEquals(3, w.get("turns").getAsInt(), key);
            assertEquals(0.1848 + 0.03, w.get("value").getAsDouble(), CENT, key);
        }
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
    void withoutAStartDateAllTimeStartsAtTheProvidersFirstTurnAndThirtyDaysKeepsItsLength() {
        ConfigService.delete("provider.ollama-cloud.subscriptionStartedAt");
        ProviderRegistry.refresh();
        seedTurns();

        var ollama = ollama(cost(""));

        assertTrue(ollama.get("startedAt").isJsonNull());
        var all = window(ollama, "all");
        assertEquals("first-turn", all.get("startKind").getAsString());
        assertEquals(ollama.get("firstTurnAt").getAsString(), all.get("from").getAsString());
        assertEquals(5, all.get("turns").getAsInt());
        assertEquals("window", window(ollama, "30d").get("startKind").getAsString());
        assertEquals(100d, window(ollama, "30d").get("fee").getAsDouble(), CENT);
    }

    @Test
    void taskRunAndBtwTurnsCountBesideChatReplies() {
        var one = agent("jf1353-tasks");
        var at = at(14);
        AppClock.runWith(Clock.fixed(at, ZoneOffset.UTC), () -> Tx.run(() -> {
            var conversation = ConversationService.create(Agent.findById(one.id), "web", "jf1353-btw");
            var sideAnswer = new SideAnswerUsage();
            sideAnswer.conversation = conversation;
            sideAnswer.usageJson = usage(OLLAMA, "kimi-k3.1-pro", 500_000);
            sideAnswer.save();
            var task = new Task();
            task.agent = Agent.findById(one.id);
            task.name = "jf1353-task";
            task.description = "a priced task";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.initialStatusFor(Task.Type.IMMEDIATE);
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.startedAt = at;
            run.status = TaskRun.Status.COMPLETED;
            run.completedAt = at;
            run.durationMs = 100L;
            run.save();
            var runReply = new TaskRunMessage();
            runReply.taskRun = run;
            runReply.role = MessageRole.ASSISTANT;
            runReply.content = "a priced task reply";
            runReply.usageJson = usage(OLLAMA, "kimi-k3.1-pro", 250_000);
            runReply.createdAt = at;
            runReply.save();
            return null;
        }));

        var week = window(ollama(cost("")), "7d");

        assertEquals(2, week.get("turns").getAsInt());
        assertEquals(1.0 + 0.5, week.get("value").getAsDouble(), CENT);
    }

    @Test
    void aRecordNamingNoProviderCountsUnderItsAgentsAndOneNamingAnotherIsLeftOut() {
        var one = agent("jf1353-attribution");
        record(one, at(14), usage(null, "kimi-k3.1-pro", 500_000));
        record(one, at(15), usage("openrouter", "kimi-k3.1-pro", 700_000));

        var week = window(ollama(cost("")), "7d");

        assertEquals(1, week.get("turns").getAsInt());
        assertEquals(500_000, week.get("tokens").getAsLong());
    }

    @Test
    void aPerTokenProviderGetsNoSubscriptionEntry() {
        ConfigService.set("provider." + PER_TOKEN + ".baseUrl", "https://example.invalid/v1");
        ConfigService.set("provider." + PER_TOKEN + ".apiKey", "sk-test");
        ProviderRegistry.refresh();

        var providers = new ArrayList<String>();
        cost("").getAsJsonArray("subscriptions").forEach(e -> providers.add(e.getAsJsonObject().get("provider")
                .getAsString()));

        assertEquals(List.of(OLLAMA), providers);
    }

    @Test
    void theAccountShareCountsFromThePeriodStartEvenBeforeTheStartDate() {
        seedTurns();
        var periodFrom = Instant.now().minus(26, ChronoUnit.DAYS);
        SubscriptionUsage.putSnapshotForTest(OLLAMA, new SubscriptionUsage.Snapshot(Map.of(), Map.of(),
                new SubscriptionUsage.Credit(270d, 300d, periodFrom, periodFrom.plus(30, ChronoUnit.DAYS), null), null,
                Instant.now()));

        var ollama = ollama(cost(""));

        var share = ollama.getAsJsonObject("accountShare");
        assertEquals(periodFrom.toString(), share.get("from").getAsString());
        assertEquals(5, share.get("turns").getAsInt(), "the turn 25 days back, before the start date, counts");
        assertEquals(0.1848 + 0.0924 + 0.03 + 0.2, share.get("value").getAsDouble(), CENT);
        assertEquals(310_000, share.get("unpricedTokens").getAsLong());
        assertTrue(share.get("byModel").isJsonNull(), "no history read at hand");
        assertEquals(4, window(ollama, "all").get("turns").getAsInt(), "All still starts at the start date");
    }

    @Test
    void theAccountShareCountsFromWhenOllamaBeganChargingWhenThatIsLaterWhateverTheChoice() {
        seedTurns();
        var periodFrom = Instant.now().minus(26, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        ConfigService.set(CHARGED_FROM_KEY, "{\"periodFrom\":\"%s\",\"chargedFrom\":\"%s\"}".formatted(periodFrom, at(4)));
        SubscriptionUsage.clearForTest(OLLAMA);
        noHistoryRead();
        SubscriptionUsage.putSnapshotForTest(OLLAMA, new SubscriptionUsage.Snapshot(Map.of(), Map.of(),
                new SubscriptionUsage.Credit(270d, 300d, periodFrom, periodFrom.plus(30, ChronoUnit.DAYS), null), null,
                Instant.now()));

        var share = ollama(cost("")).getAsJsonObject("accountShare");
        assertEquals(at(4).toString(), share.get("from").getAsString());
        assertEquals(3, share.get("turns").getAsInt(), "the 03:00 turn and the one 25 days back ran before charging began");
        assertEquals(0.1848 + 0.03, share.get("value").getAsDouble(), CENT);
        assertEquals(310_000, share.get("unpricedTokens").getAsLong());

        choose("start-date");
        assertEquals(share, ollama(cost("")).getAsJsonObject("accountShare"), "measured from the start date");
    }

    @Test
    void aThirtyOneDayCreditPeriodReadsBackToItsFirstDay() {
        var one = agent("jf1353-period");
        var periodFrom = Instant.now().minus(30 * 24 + 12, ChronoUnit.HOURS);
        reply(one, Instant.now().minus(30 * 24 + 6, ChronoUnit.HOURS), "kimi-k3.1-pro", 100_000, 0, 0);
        SubscriptionUsage.putSnapshotForTest(OLLAMA, new SubscriptionUsage.Snapshot(Map.of(), Map.of(),
                new SubscriptionUsage.Credit(270d, 300d, periodFrom, periodFrom.plus(31, ChronoUnit.DAYS), null), null,
                Instant.now()));

        var share = ollama(cost("")).getAsJsonObject("accountShare");

        assertEquals(periodFrom.toString(), share.get("from").getAsString());
        assertEquals(1, share.get("turns").getAsInt(), "the turn on the period's first day, 30 days and 6 hours back");
        assertEquals(0.2, share.get("value").getAsDouble(), CENT);
    }

    @Test
    void theSubscriptionsFiguresComeOnlyWhenAsked() {
        seedTurns();

        var response = GET("/api/metrics/cost");

        assertIsOk(response);
        assertEquals(new JsonArray(), JsonParser.parseString(getContent(response)).getAsJsonObject()
                .getAsJsonArray("subscriptions"));
    }

    @Test
    void withoutAStartDateOrAnOllamaTurnAllTimeStartsAtTheEarliestTurnOfAnyProvider() {
        ConfigService.delete("provider.ollama-cloud.subscriptionStartedAt");
        ProviderRegistry.refresh();
        var other = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "jf1353-openrouter";
            agent.modelProvider = "openrouter";
            agent.modelId = "x/y";
            agent.enabled = true;
            agent.save();
            return agent;
        });
        var at = Instant.now().minus(12, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        record(other, at, usage("openrouter", "x/y", 1_000));

        var ollama = ollama(cost(""));

        var all = window(ollama, "all");
        assertEquals("earliest-turn", all.get("startKind").getAsString());
        assertEquals(at.toString(), all.get("from").getAsString());
        assertEquals(0, all.get("turns").getAsInt());
        var days = Duration.between(at, Instant.parse(all.get("to").getAsString())).toMillis() / 86_400_000d;
        assertEquals(100 * days / 30, all.get("fee").getAsDouble(), CENT);
        assertTrue(ollama.get("firstTurnAt").isJsonNull());
    }

    @Test
    void withoutACreditReadingThereIsNoAccountShare() {
        seedTurns();

        assertTrue(ollama(cost("")).get("accountShare").isJsonNull());
    }

    @Test
    void theHeldAllTimeFiguresEqualAFullRebuildAfterNewTurns() {
        var one = seedTurns();
        var built = Instant.now();
        forFleet(built);
        reply(agentById(one), built.plusSeconds(30), "kimi-k3.1-pro", 500_000, 0, 50_000);
        reply(agentById(one), built.plusSeconds(60), "minimax-m3.5", 1_000, 0, 0);
        var later = built.plus(2, ChronoUnit.MINUTES);

        var held = window(forFleet(later), "all");
        SubscriptionValue.forgetForTest();
        var full = window(forFleet(later), "all");

        assertEquals(6, full.turns());
        assertSameWindow(full, held);
    }

    @Test
    void theHeldAllTimeFiguresFromTheStartDateEqualAFullRebuildAfterNewTurns() {
        var one = seedTurns();
        ConfigService.set(MEASURE_FROM, "start-date");
        var built = Instant.now();
        forFleet(at(4), built);
        reply(agentById(one), built.plusSeconds(30), "kimi-k3.1-pro", 500_000, 0, 50_000);
        reply(agentById(one), built.plusSeconds(60), "minimax-m3.5", 1_000, 0, 0);
        var later = built.plus(2, ChronoUnit.MINUTES);

        var held = ollamaValue(forFleet(at(4), later)).verdictWindows().getLast();
        SubscriptionValue.forgetForTest();
        var full = ollamaValue(forFleet(at(4), later)).verdictWindows().getLast();

        assertEquals("all", full.key());
        assertEquals(6, full.turns(), "the four since the start date, the 03:00 one before the reset among them, and two new");
        assertSameWindow(full, held);
    }

    @Test
    void aDeletedConversationLeavesAllTimeOnlyOnceTheHeldFiguresAreRebuilt() {
        ConfigService.delete("provider.ollama-cloud.subscriptionStartedAt");
        ProviderRegistry.refresh();
        seedTurns();
        var old = reply(agent("jf1353-old"), Instant.now().minus(40, ChronoUnit.DAYS), "kimi-k3.1-pro", 500_000, 0, 0);
        var built = Instant.now();
        assertEquals(6, window(forFleet(built), "all").turns());

        Tx.run(() -> ConversationService.deleteByIds(List.of(old)));

        assertEquals(6, window(forFleet(built.plus(9, ChronoUnit.MINUTES)), "all").turns(),
                "held: a request reads no row older than 30 days");
        assertEquals(5, window(forFleet(built.plus(10, ChronoUnit.MINUTES)), "all").turns(),
                "rebuilt in full after 10 minutes");
    }

    @Test
    void aChangedStartDateRebuildsTheHeldFiguresAtOnce() {
        seedTurns();
        var now = Instant.now();
        assertEquals(4, window(forFleet(now), "all").turns());

        ConfigService.set("provider.ollama-cloud.subscriptionStartedAt", started.minusDays(10).toString());
        ProviderRegistry.refresh();

        assertEquals(5, window(forFleet(now.plusSeconds(1)), "all").turns());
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
            var response = GET(request, "/api/metrics/cost?subscriptions=true");
            assertIsOk(response);
            var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
            assertEquals(new JsonArray(), body.getAsJsonArray("subscriptions"));
        } finally {
            clearCookies();
        }
    }

    @Test
    void untilAChoiceIsMadeTheVerdictsWeighTheWindowsCutAtTheReset() {
        seedTurns();
        ConfigService.set(RESET_KEY, at(4).toString());

        var ollama = ollama(cost(""));

        assertEquals("reset", ollama.get("measureFrom").getAsString());
        assertTrue(ollama.get("verdictWindows").isJsonNull());
        assertCutAtTheReset(ollama);
        var now = Instant.now();
        var unset = ollamaValue(forFleet(at(4), now));
        ConfigService.set(MEASURE_FROM, "reset");
        assertEquals(unset, ollamaValue(forFleet(at(4), now)), "choosing the last reset changes nothing");
    }

    @Test
    void measuredFromTheStartDateTheVerdictsCountFromItWhileTheRowsWindowsAndFeesStayCutAtTheReset() {
        seedTurns();
        ConfigService.set(RESET_KEY, at(4).toString());
        var underReset = cost("");

        choose("start-date");
        var underStart = cost("");

        assertEquals(underReset.get("since"), underStart.get("since"));
        assertEquals(underReset.get("resetAt"), underStart.get("resetAt"));
        assertEquals(underReset.getAsJsonArray("rows"), underStart.getAsJsonArray("rows"));
        var ollama = ollama(underStart);
        assertEquals("start-date", ollama.get("measureFrom").getAsString());
        assertCutAtTheReset(ollama);

        var week = verdict(ollama, "7d");
        assertEquals(Instant.parse(week.get("to").getAsString()).minus(Duration.ofDays(7)).toString(),
                week.get("from").getAsString());
        assertEquals("window", week.get("startKind").getAsString());
        assertEquals(4, week.get("turns").getAsInt(), "the 03:00 turn counts, though it ran before the reset");
        assertEquals(0.1848 + 0.0924 + 0.03, week.get("value").getAsDouble(), CENT);
        var startOfDay = started.atStartOfDay(TimezoneResolver.appZone()).toInstant().toString();
        for (var key : List.of("30d", "all")) {
            var w = verdict(ollama, key);
            assertEquals(startOfDay, w.get("from").getAsString(), key);
            assertEquals("start-date", w.get("startKind").getAsString(), key);
            assertEquals(100 * days(w) / 30, w.get("fee").getAsDouble(), CENT, key);
            assertEquals(4, w.get("turns").getAsInt(), "the turn 25 days back ran before the start: " + key);
            assertEquals(0.1848 + 0.0924 + 0.03, w.get("value").getAsDouble(), CENT, key);
            assertEquals(310_000, w.get("unpricedTokens").getAsLong(), key);
        }

        var now = Instant.now();
        var measuredFromStart = ollamaValue(forFleet(at(4), now));
        ConfigService.set(MEASURE_FROM, "reset");
        var measuredFromReset = ollamaValue(forFleet(at(4), now));
        assertEquals(measuredFromReset.windows(), measuredFromStart.windows(), "the fees the tables bill");
        assertEquals(measuredFromReset.accountShare(), measuredFromStart.accountShare());
        assertNull(measuredFromReset.verdictWindows());
    }

    @Test
    void aResetInsideTheCreditPeriodLeavesTheShareCountingFromThePeriodStartUnderEitherChoice() {
        seedTurns();
        ConfigService.set(RESET_KEY, at(4).toString());
        var periodFrom = Instant.now().minus(10, ChronoUnit.DAYS);
        SubscriptionUsage.putSnapshotForTest(OLLAMA, new SubscriptionUsage.Snapshot(Map.of(), Map.of(),
                new SubscriptionUsage.Credit(270d, 300d, periodFrom, periodFrom.plus(30, ChronoUnit.DAYS), null), null,
                Instant.now()));

        for (var choice : List.of("reset", "start-date")) {
            choose(choice);
            var share = ollama(cost("")).getAsJsonObject("accountShare");

            assertEquals(periodFrom.toString(), share.get("from").getAsString(), choice);
            assertEquals(4, share.get("turns").getAsInt(), "the 03:00 turn before the reset counts: " + choice);
            assertEquals(0.1848 + 0.0924 + 0.03, share.get("value").getAsDouble(), CENT, choice);
            assertEquals(310_000, share.get("unpricedTokens").getAsLong(), choice);
        }
    }

    @Test
    void theShareComesByModelFromOllamasHistoryBesideThisInstancesTurnsOverOneSpan() {
        seedTurns();
        SubscriptionUsage.putSnapshotForTest(OLLAMA, new SubscriptionUsage.Snapshot(Map.of(), Map.of(),
                new SubscriptionUsage.Credit(270d, 300d, weekday.minus(1, ChronoUnit.DAYS), null, null), null,
                Instant.now()));
        var readAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        var day = new SubscriptionUsage.Bucket(weekday, weekday.plus(1, ChronoUnit.DAYS), 4, false, List.of(
                new SubscriptionUsage.Group("kimi-k3.1-pro", 1, 1.25),
                new SubscriptionUsage.Group("deepseek-v4.1-flash", 2, 0.50),
                new SubscriptionUsage.Group("web_search", 1, 0.10)));
        var history = new SubscriptionUsage.Snapshot(Map.of(), Map.of(), null,
                new SubscriptionUsage.History("7d", 4, List.of(day), List.of(), 0), readAt);
        for (var range : SubscriptionUsage.Range.values()) SubscriptionUsage.putHistoryForTest(OLLAMA, range, history);

        var byModel = ollama(cost("")).getAsJsonObject("accountShare").getAsJsonObject("byModel");

        assertEquals(weekday.toString(), byModel.get("from").getAsString(), "the history starts after the period does");
        assertEquals(readAt.toString(), byModel.get("to").getAsString());
        var rows = new ArrayList<String>();
        for (var m : byModel.getAsJsonArray("models")) {
            var row = m.getAsJsonObject();
            rows.add(row.get("model").getAsString() + " " + money(row.get("value")) + " / " + money(row.get("accountUsd"))
                    + " unpriced " + row.get("unpricedTokens").getAsLong());
        }
        assertEquals(List.of(
                "kimi-k3.1-pro 0.0000 / 1.2500 unpriced 0",
                "deepseek-v4.1-flash 0.2772 / 0.5000 unpriced 0",
                "web_search 0.0000 / 0.1000 unpriced 0",
                "deepseek-v4.1-flash:1214 0.0300 / - unpriced 0",
                "minimax-m3.5 - / - unpriced 310000"), rows);
    }

    @Test
    void theShareCountsTheCallsAndSearchesNoTurnRecordsAsThisInstances() {
        seedTurns();
        SubscriptionUsage.putSnapshotForTest(OLLAMA, new SubscriptionUsage.Snapshot(Map.of(), Map.of(),
                new SubscriptionUsage.Credit(270d, 300d, weekday.minus(1, ChronoUnit.DAYS), null, null), null,
                Instant.now()));
        var day = new SubscriptionUsage.Bucket(weekday, weekday.plus(1, ChronoUnit.DAYS), 21, false, List.of(
                new SubscriptionUsage.Group("kimi-k3.1-pro", 1, 1.25),
                new SubscriptionUsage.Group("web_search", 20, 0.24)));
        var history = new SubscriptionUsage.Snapshot(Map.of(), Map.of(), null,
                new SubscriptionUsage.History("7d", 21, List.of(day), List.of(), 0), Instant.now());
        for (var range : SubscriptionUsage.Range.values()) SubscriptionUsage.putHistoryForTest(OLLAMA, range, history);
        Tx.run(() -> {
            outOfTurn(at(9), "kimi-k3.1-pro", 100_000, 10_000);
            IntStream.range(0, 4).forEach(_ -> outOfTurn(at(10), OutOfTurnCalls.WEB_SEARCH, 0, 0));
        });

        var share = ollama(cost("")).getAsJsonObject("accountShare");

        assertEquals(List.of(4, 1, 4, 0), List.of(share.get("turns").getAsInt(), share.get("calls").getAsInt(),
                share.get("searches").getAsInt(), share.get("unpricedSearches").getAsInt()));
        assertEquals(0.1848 + 0.0924 + 0.03 + 0.30 + 4 * 0.012, share.get("value").getAsDouble(), CENT,
                "the three priced turns of the weekday, the kimi call and four searches at $0.24 ÷ 20");
        var rows = new ArrayList<String>();
        for (var m : share.getAsJsonObject("byModel").getAsJsonArray("models")) {
            var row = m.getAsJsonObject();
            rows.add(row.get("model").getAsString() + " " + money(row.get("value")) + " / " + money(row.get("accountUsd")));
        }
        assertEquals(List.of("kimi-k3.1-pro 0.3000 / 1.2500", "web_search 0.0480 / 0.2400",
                "deepseek-v4.1-flash 0.2772 / -", "deepseek-v4.1-flash:1214 0.0300 / -", "minimax-m3.5 - / -"), rows);
    }

    @Test
    void whileOllamasHistoryIsStillBeingReadTheShareSaysItIsPendingAndOnceItLandsItIsExact() {
        seedTurns();
        SubscriptionUsage.putSnapshotForTest(OLLAMA, new SubscriptionUsage.Snapshot(Map.of(), Map.of(),
                new SubscriptionUsage.Credit(270d, 300d, weekday.minus(1, ChronoUnit.DAYS), null, null), null,
                Instant.now()));
        Tx.run(() -> {
            IntStream.range(0, 4).forEach(_ -> outOfTurn(at(10), OutOfTurnCalls.WEB_SEARCH, 0, 0));
        });
        for (var range : SubscriptionUsage.Range.values()) SubscriptionUsage.putHistoryInFlightForTest(OLLAMA, range);

        var pending = ollama(cost("")).getAsJsonObject("accountShare");

        assertEquals("pending", pending.get("history").getAsString());
        assertEquals(List.of(4, 4), List.of(pending.get("searches").getAsInt(), pending.get("unpricedSearches").getAsInt()),
                "the searches wait for the history's price");
        assertTrue(pending.get("byModel").isJsonNull());

        var day = new SubscriptionUsage.Bucket(weekday, weekday.plus(1, ChronoUnit.DAYS), 21, false, List.of(
                new SubscriptionUsage.Group("kimi-k3.1-pro", 1, 1.25),
                new SubscriptionUsage.Group("web_search", 20, 0.24)));
        var history = new SubscriptionUsage.Snapshot(Map.of(), Map.of(), null,
                new SubscriptionUsage.History("7d", 21, List.of(day), List.of(), 0), Instant.now());
        for (var range : SubscriptionUsage.Range.values()) SubscriptionUsage.putHistoryForTest(OLLAMA, range, history);

        var landed = ollama(cost("")).getAsJsonObject("accountShare");

        assertEquals("present", landed.get("history").getAsString());
        assertEquals(0, landed.get("unpricedSearches").getAsInt());
        assertEquals(0.1848 + 0.0924 + 0.03 + 4 * 0.012, landed.get("value").getAsDouble(), CENT,
                "the three priced turns of the weekday and four searches at $0.24 ÷ 20");
        assertFalse(landed.get("byModel").isJsonNull());
    }

    @Test
    void aShareWithNoHistoryReadComingSaysTheHistoryIsUnavailable() {
        seedTurns();
        SubscriptionUsage.putSnapshotForTest(OLLAMA, new SubscriptionUsage.Snapshot(Map.of(), Map.of(),
                new SubscriptionUsage.Credit(270d, 300d, weekday.minus(1, ChronoUnit.DAYS), null, null), null,
                Instant.now()));

        assertEquals("unavailable", ollama(cost("")).getAsJsonObject("accountShare").get("history").getAsString(),
                "every range was read just now and found nothing");
    }

    private static void outOfTurn(Instant at, String model, long prompt, long completion) {
        var call = new OutOfTurnCall();
        call.provider = OLLAMA;
        call.modelId = model;
        call.promptTokens = prompt;
        call.completionTokens = completion;
        call.createdAt = at;
        call.save();
    }

    private static String money(JsonElement usd) {
        return usd == null || usd.isJsonNull() ? "-" : "%.4f".formatted(usd.getAsDouble());
    }

    @Test
    void measuredFromTheStartDateWithNoStartDateTheVerdictsAreTheResets() {
        ConfigService.delete("provider.ollama-cloud.subscriptionStartedAt");
        ProviderRegistry.refresh();
        seedTurns();
        ConfigService.set(RESET_KEY, at(4).toString());

        choose("start-date");
        var ollama = ollama(cost(""));

        assertEquals("start-date", ollama.get("measureFrom").getAsString());
        assertTrue(ollama.get("verdictWindows").isJsonNull());
        assertCutAtTheReset(ollama);
    }

    @Test
    void aChangedChoiceRebuildsTheHeldFiguresAtOnce() {
        seedTurns();
        var now = Instant.now();
        assertNull(ollamaValue(forFleet(at(4), now)).verdictWindows());

        ConfigService.set(MEASURE_FROM, "start-date");

        var all = ollamaValue(forFleet(at(4), now.plusSeconds(1))).verdictWindows().getLast();
        assertEquals("all", all.key());
        assertEquals(4, all.turns());
    }

    @Test
    void removingTheChoiceMeasuresFromTheLastResetAgain() {
        seedTurns();
        ConfigService.set(RESET_KEY, at(4).toString());
        choose("start-date");

        assertIsOk(DELETE("/api/config/" + MEASURE_FROM));

        var ollama = ollama(cost(""));
        assertEquals("reset", ollama.get("measureFrom").getAsString());
        assertTrue(ollama.get("verdictWindows").isJsonNull());
        assertCutAtTheReset(ollama);
    }
}
