import llm.routing.SubscriptionUsage;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.OllamaCloudRates;
import services.OllamaCloudRates.ModelRates;
import services.OllamaCloudRates.Rates;
import services.SubscriptionValue;
import services.SubscriptionValue.MeasureFrom;
import services.SubscriptionValue.Plan;
import services.SubscriptionValue.ProviderValue;
import services.SubscriptionValue.Turn;
import services.SubscriptionValue.Window;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * JF-1353: each subscription window's fee and its turns' value at Ollama's published prices, each turn priced at the
 * rate for when it ran. JF-1375: the verdict windows a plan measured from its start date gets beside them. JF-1390: the
 * credit period's estimate from when its provider began charging in dollars. Pure: the clock, the prices and the turns
 * are the test's.
 */
class SubscriptionValueTest extends UnitTest {

    private static final String OLLAMA = "ollama-cloud";
    private static final Instant NOW = Instant.parse("2026-12-22T15:00:00Z"); // a Tuesday, in peak hours
    private static final double CENT = 1e-9;

    private static final Rates FLASH_PEAK = new Rates(0.30, 0.006, 1.20);
    private static final Rates FLASH_OFF_PEAK = new Rates(0.15, 0.003, 0.60);
    private static final Rates KIMI = new Rates(2.00, 0.20, 10.00);
    private static final Rates CLEF = new Rates(0.24, null, null);

    private static final OllamaCloudRates.Table TABLE = new OllamaCloudRates.Table(Map.of(
            "deepseek-v4.1-flash", new ModelRates(FLASH_PEAK, FLASH_OFF_PEAK),
            "kimi-k3.1-pro", new ModelRates(KIMI, null),
            "clef", new ModelRates(CLEF, null)), Instant.parse("2026-12-22T03:00:00Z"));

    private static Turn turn(String at, String model, long prompt, long cached, long completion, long total) {
        return new Turn(Instant.parse(at), OLLAMA, """
                {"prompt":%d,"cached":%d,"completion":%d,"total":%d,"reasoning":40000,"modelProvider":"%s","modelId":"%s"}
                """.formatted(prompt, cached, completion, total, OLLAMA, model));
    }

    // Monday 14:00 UTC, peak: 200k uncached × $0.30 + 800k cached × $0.006 + 100k output × $1.20 = $0.1848.
    private static final Turn FLASH_AT_PEAK = turn("2026-12-21T14:00:00Z", "deepseek-v4.1-flash",
            1_000_000, 800_000, 100_000, 1_100_000);
    // Saturday 14:00 UTC, off-peak: the same tokens at half the price, $0.0924.
    private static final Turn FLASH_OFF_PEAK_TURN = turn("2026-12-19T14:00:00Z", "deepseek-v4.1-flash",
            1_000_000, 800_000, 100_000, 1_100_000);
    // No off-peak price for kimi, so 10:00 UTC is priced at its only price: 500k × $2 + 50k × $10 = $1.50.
    private static final Turn KIMI_TURN = turn("2026-12-01T10:00:00Z", "kimi-k3.1-pro", 500_000, 0, 50_000, 550_000);
    // No published price at all.
    private static final Turn UNLISTED = turn("2026-12-20T09:00:00Z", "minimax-m3.5", 300_000, 0, 10_000, 310_000);
    // A dated build at its base model's peak price: 100k × $0.30 = $0.03, beyond 30 days.
    private static final Turn DATED = turn("2026-10-01T13:00:00Z", "deepseek-v4.1-flash:1214", 100_000, 0, 0, 100_000);
    // clef publishes an input price only: a turn of input alone is priced, $0.24 ...
    private static final Turn CLEF_INPUT_ONLY = turn("2026-12-21T13:00:00Z", "clef", 1_000_000, 0, 0, 1_000_000);
    // ... and one with output has its input priced, $0.00024, and its 10 output tokens unpriced: unknown, not free.
    private static final Turn CLEF_WITH_OUTPUT = turn("2026-12-21T13:30:00Z", "clef", 1_000, 0, 10, 1_010);
    private static final double CLEF_INPUT = 0.00024;

    private static final List<Turn> TURNS = List.of(FLASH_AT_PEAK, FLASH_OFF_PEAK_TURN, KIMI_TURN, UNLISTED, DATED,
            CLEF_INPUT_ONLY, CLEF_WITH_OUTPUT);

    private static ProviderValue compute(Plan plan, List<Turn> turns, Instant resetAt, Instant now) {
        var all = SubscriptionValue.compute(List.of(plan), turns, resetAt, now, ZoneOffset.UTC,
                name -> OLLAMA.equals(name) ? TABLE : null);
        assertEquals(1, all.size());
        return all.getFirst();
    }

    private static SubscriptionUsage.Credit periodFrom(Instant from) {
        return new SubscriptionUsage.Credit(null, null, from, null, null);
    }

    private static Plan plan(String startedAt) {
        return plan(startedAt, MeasureFrom.RESET);
    }

    private static Plan plan(String startedAt, MeasureFrom measureFrom) {
        return new Plan(OLLAMA, 100, startedAt == null ? null : LocalDate.parse(startedAt),
                periodFrom(Instant.parse("2026-12-17T00:00:00Z")), measureFrom);
    }

    private static Window window(ProviderValue value, String key) {
        return value.windows().stream().filter(w -> w.key().equals(key)).findFirst().orElseThrow();
    }

    @Test
    void eachWindowValuesItsTurnsAtThePriceForWhenTheyRanAndCountsWhatHasNoPrice() {
        var value = compute(plan("2026-03-17"), TURNS, null, NOW);

        assertEquals(List.of("7d", "30d", "all"), value.windows().stream().map(Window::key).toList());
        var week = window(value, "7d");
        assertEquals("2026-12-15T15:00:00Z", week.from());
        assertEquals("2026-12-22T15:00:00Z", week.to());
        assertEquals("window", week.startKind());
        assertEquals(7d, week.days(), CENT);
        assertEquals(100d * 7 / 30, week.fee(), CENT);
        assertEquals(5, week.turns());
        assertEquals(1_100_000 + 1_100_000 + 310_000 + 1_000_000 + 1_010, week.tokens());
        assertEquals(1_600_000, week.cached());
        assertEquals(0.1848 + 0.0924 + 0.24 + CLEF_INPUT, week.value(), CENT);
        assertEquals(310_000 + 10, week.unpricedTokens());
        assertEquals(List.of("clef", "minimax-m3.5"), week.unpricedModels());

        var month = window(value, "30d");
        assertEquals("2026-11-22T15:00:00Z", month.from());
        assertEquals(100d, month.fee(), CENT);
        assertEquals(6, month.turns());
        assertEquals(0.1848 + 0.0924 + 0.24 + CLEF_INPUT + 1.5, month.value(), CENT);

        var all = window(value, "all");
        assertEquals("2026-03-17T00:00:00Z", all.from());
        assertEquals("start-date", all.startKind());
        assertEquals(280.625, all.days(), CENT);
        assertEquals(100 * 280.625 / 30, all.fee(), CENT);
        assertEquals(7, all.turns());
        assertEquals(0.1848 + 0.0924 + 0.24 + CLEF_INPUT + 1.5 + 0.03, all.value(), CENT);

        assertEquals("2026-03-17", value.startedAt());
        assertEquals("2026-10-01T13:00:00Z", value.firstTurnAt());
        assertEquals("2026-12-22T03:00:00Z", value.ratesFetchedAt());
        assertEquals(100d, value.monthlyUsd(), CENT);
    }

    @Test
    void eachModelCarriesItsTokensItsCostByKindAndTheShareThatRanOffPeak() {
        var week = window(compute(plan("2026-03-17"), TURNS, null, NOW), "7d");
        var byModel = week.models().stream().collect(Collectors.toMap(
                SubscriptionValue.ModelValue::modelId, m -> m));
        assertEquals(List.of("clef", "deepseek-v4.1-flash", "minimax-m3.5"), byModel.keySet().stream().sorted().toList());

        var flash = byModel.get("deepseek-v4.1-flash");
        assertEquals(2, flash.turns());
        assertEquals(2_200_000, flash.tokens());
        assertEquals(400_000, flash.uncachedInput());
        assertEquals(1_600_000, flash.cached());
        assertEquals(200_000, flash.output());
        assertEquals(0.06 + 0.03, flash.inputCost(), CENT);
        assertEquals(0.0048 + 0.0024, flash.cachedCost(), CENT);
        assertEquals(0.12 + 0.06, flash.outputCost(), CENT);
        assertEquals(0.1848 + 0.0924, flash.value(), CENT);
        assertEquals(0, flash.unpricedTokens());
        assertEquals(1_100_000, flash.offPeakTokens());
        assertEquals(FLASH_PEAK, flash.rates());
        assertEquals(FLASH_OFF_PEAK, flash.offPeakRates());

        var clef = byModel.get("clef");
        assertEquals(0.24 + CLEF_INPUT, clef.value(), CENT);
        assertEquals(0.24 + CLEF_INPUT, clef.inputCost(), CENT);
        assertEquals(10, clef.unpricedTokens());
        assertEquals(CLEF, clef.rates());

        var unlisted = byModel.get("minimax-m3.5");
        assertNull(unlisted.value());
        assertEquals(310_000, unlisted.unpricedTokens());
        assertNull(unlisted.rates());
        assertNull(unlisted.offPeakRates());
    }

    @Test
    void aStartDateTenDaysAgoGivesThirtyDaysTenDaysOfFeeAndLeavesEarlierTurnsOut() {
        var now = Instant.parse("2026-12-22T00:00:00Z");
        var value = compute(plan("2026-12-12"), TURNS, null, now);

        var month = window(value, "30d");
        assertEquals("2026-12-12T00:00:00Z", month.from());
        assertEquals("start-date", month.startKind());
        assertEquals(10d, month.days(), CENT);
        assertEquals(100d * 10 / 30, month.fee(), CENT);
        assertEquals(5, month.turns(), "the kimi turn of Dec 1 and the dated one of Oct 1 ran before the start");
        assertEquals("window", window(value, "7d").startKind());
        assertEquals(10d, window(value, "all").days(), CENT);
    }

    @Test
    void withoutAStartDateAllTimeCountsFromTheProvidersFirstTurnAndSevenAndThirtyDaysKeepTheirLength() {
        var recentOnly = List.of(FLASH_AT_PEAK);
        var value = compute(plan(null), recentOnly, null, NOW);

        var all = window(value, "all");
        assertEquals("2026-12-21T14:00:00Z", all.from());
        assertEquals("first-turn", all.startKind());
        assertEquals(1, all.turns());
        for (var key : List.of("7d", "30d")) {
            assertEquals("window", window(value, key).startKind(), key);
        }
        assertEquals(7d, window(value, "7d").days(), CENT);
        assertEquals(100d, window(value, "30d").fee(), CENT);
        assertNull(value.startedAt());
        assertEquals("2026-12-21T14:00:00Z", value.firstTurnAt());
    }

    @Test
    void withoutAStartDateOrAnyTurnOfItsOwnAllTimeCountsFromTheEarliestTurnOfAnyProvider() {
        var other = new Turn(Instant.parse("2026-09-01T00:00:00Z"), "openrouter",
                "{\"prompt\":1000,\"completion\":10,\"total\":1010,\"modelProvider\":\"openrouter\",\"modelId\":\"m\"}");
        var value = compute(plan(null), List.of(other), null, NOW);

        var all = window(value, "all");
        assertEquals("2026-09-01T00:00:00Z", all.from());
        assertEquals("earliest-turn", all.startKind());
        assertEquals(0, all.turns());
        assertEquals(100 * Duration.between(Instant.parse("2026-09-01T00:00:00Z"), NOW).toMillis() / 86_400_000d / 30,
                all.fee(), CENT);
        assertNull(value.firstTurnAt());
    }

    @Test
    void aResetAfterTheStartDateStartsEveryWindowItReachesAndTheCreditPeriod() {
        var reset = Instant.parse("2026-12-20T00:00:00Z");
        var value = compute(plan("2026-03-17"), TURNS, reset, NOW);

        for (var key : List.of("7d", "30d", "all")) {
            var w = window(value, key);
            assertEquals("2026-12-20T00:00:00Z", w.from(), key);
            assertEquals("reset", w.startKind(), key);
            assertEquals(2.625, w.days(), CENT);
            assertEquals(4, w.turns(), key);
        }
        var credit = value.creditPeriod();
        assertEquals("2026-12-20T00:00:00Z", credit.from());
        assertEquals(0.1848 + 0.24 + CLEF_INPUT, credit.value(), CENT);
        assertEquals(310_000 + 10, credit.unpricedTokens());
        assertEquals(4, credit.turns());
    }

    @Test
    void theCreditPeriodValuesJClawsTurnsSinceItBegan() {
        var credit = compute(plan("2026-03-17"), TURNS, null, NOW).creditPeriod();

        assertEquals("2026-12-17T00:00:00Z", credit.from());
        assertEquals(0.1848 + 0.0924 + 0.24 + CLEF_INPUT, credit.value(), CENT);
        assertEquals(310_000 + 10, credit.unpricedTokens());
        assertEquals(5, credit.turns());
    }

    @Test
    void aThirtyOneDayCreditPeriodCountsFromItsFirstDay() {
        var periodFrom = NOW.minus(Duration.ofHours(30 * 24 + 12));
        var onItsFirstDay = turn(NOW.minus(Duration.ofHours(30 * 24 + 6)).toString(), "kimi-k3.1-pro", 100_000, 0, 0,
                100_000);
        var plan = new Plan(OLLAMA, 100, LocalDate.parse("2026-03-17"), periodFrom(periodFrom), MeasureFrom.RESET);

        var credit = compute(plan, List.of(onItsFirstDay), null, NOW).creditPeriod();

        assertEquals(periodFrom.toString(), credit.from());
        assertEquals(1, credit.turns());
        assertEquals(0.2, credit.value(), CENT);
    }

    @Test
    void aPeriodChargedLateCountsJClawsEstimateFromWhenChargingBegan() {
        var periodFrom = periodFrom(Instant.parse("2026-12-17T00:00:00Z"));
        var chargedFrom = Instant.parse("2026-12-21T13:00:00Z");

        var value = compute(new Plan(OLLAMA, 100, LocalDate.parse("2026-03-17"), periodFrom, MeasureFrom.RESET, chargedFrom),
                TURNS, null, NOW);

        var credit = value.creditPeriod();
        assertEquals("2026-12-21T13:00:00Z", credit.from());
        assertEquals(3, credit.turns(), "the clef turns at 13:00 and 13:30 and the flash turn at 14:00; none before");
        assertEquals(0.1848 + 0.24 + CLEF_INPUT, credit.value(), CENT);
        assertEquals(10, credit.unpricedTokens());

        var measured = compute(new Plan(OLLAMA, 100, LocalDate.parse("2026-03-17"), periodFrom, MeasureFrom.START_DATE,
                chargedFrom), TURNS, Instant.parse("2026-12-21T13:30:00Z"), NOW);
        assertEquals("2026-12-21T13:30:00Z", measured.creditPeriod().from(), "a later reset still cuts it");
        assertEquals("2026-12-21T13:00:00Z", measured.verdictCreditPeriod().from(), "measured from the start date too");
        assertEquals(3, measured.verdictCreditPeriod().turns());
    }

    @Test
    void aChargedMomentNoLaterThanThePeriodStartChangesNothing() {
        var periodFrom = Instant.parse("2026-12-17T00:00:00Z");
        var today = compute(plan("2026-03-17"), TURNS, null, NOW);

        for (var chargedFrom : List.of(periodFrom, periodFrom.minusSeconds(1))) {
            var value = compute(new Plan(OLLAMA, 100, LocalDate.parse("2026-03-17"), periodFrom(periodFrom),
                    MeasureFrom.RESET, chargedFrom), TURNS, null, NOW);
            assertEquals(today, value, chargedFrom::toString);
        }
    }

    @Test
    void aCreditStartOlderThanOnePeriodIsCountedFromThirtyOneDaysAgo() {
        var plan = new Plan(OLLAMA, 100, LocalDate.parse("2026-03-17"),
                periodFrom(Instant.parse("2026-11-01T00:00:00Z")), MeasureFrom.RESET);

        var credit = compute(plan, TURNS, null, NOW).creditPeriod();

        assertEquals("2026-11-21T15:00:00Z", credit.from());
        assertEquals(6, credit.turns());
    }

    @Test
    void withNoStartDateNoTurnAndNoResetAllTimeHasNoDaysAndNoFee() {
        var value = compute(plan(null), List.of(), null, NOW);

        var all = window(value, "all");
        assertEquals("none", all.startKind());
        assertEquals(NOW.toString(), all.from());
        assertEquals(0d, all.days(), CENT);
        assertEquals(0d, all.fee(), CENT);
        assertEquals(0, all.turns());
        assertEquals(0d, all.value(), CENT);
        assertEquals(List.of(), all.models());
        assertEquals(7d, window(value, "7d").days(), CENT);
        assertNull(value.firstTurnAt());
    }

    @Test
    void outputIsTheCompletionCountNotPlusTheRecordedReasoningUnlessTheTotalHoldsMore() {
        var ollamaStyle = turn("2026-12-21T14:00:00Z", "kimi-k3.1-pro", 0, 0, 100_000, 100_000);
        var reasoningInTotal = turn("2026-12-21T14:00:00Z", "kimi-k3.1-pro", 0, 0, 100_000, 150_000);

        assertEquals(1.0, window(compute(plan(null), List.of(ollamaStyle), null, NOW), "7d").value(), CENT);
        assertEquals(1.5, window(compute(plan(null), List.of(reasoningInTotal), null, NOW), "7d").value(), CENT);
    }

    @Test
    void aProviderWithoutPublishedPricesGetsItsFeesAndNoValue() {
        var other = new Turn(Instant.parse("2026-12-21T14:00:00Z"), "other-sub",
                "{\"prompt\":1000,\"completion\":10,\"total\":1010,\"modelId\":\"m\"}");
        var all = SubscriptionValue.compute(List.of(new Plan("other-sub", 30, null, null, MeasureFrom.RESET)), List.of(other), null, NOW,
                ZoneOffset.UTC, name -> null);

        var value = all.getFirst();
        var week = window(value, "7d");
        assertNull(week.value());
        assertEquals(1, week.turns());
        assertEquals(0, week.unpricedTokens(), "no prices at all is not an unpriced model: the card is not drawn");
        assertEquals("window", week.startKind(), "with no start date, 7 days keep their length");
        assertEquals(30d * 7 / 30, week.fee(), CENT);
        assertNull(week.models().getFirst().value());
        assertNull(value.ratesFetchedAt());
        assertNull(value.creditPeriod());
    }

    @Test
    void aFailedOverTurnCountsEachPartUnderItsOwnProviderAndOnceAsATurn() {
        var ollamaWithOpenRouterFallback = new Turn(Instant.parse("2026-12-21T14:00:00Z"), OLLAMA, """
                {"prompt":1000000,"cached":800000,"completion":100000,"total":1100000,"calls":1,
                 "modelProvider":"ollama-cloud","modelId":"deepseek-v4.1-flash",
                 "failover":{"provider":"openrouter","model":"x/y","calls":1,"prompt":5000000,"cached":0,
                             "cacheCreation":0,"completion":0,"usageSource":"provider"}}
                """);
        var openRouterWithOllamaFallback = new Turn(Instant.parse("2026-12-21T15:00:00Z"), "openrouter", """
                {"prompt":5000000,"cached":0,"completion":0,"total":5000000,"calls":1,
                 "modelProvider":"openrouter","modelId":"x/y",
                 "failover":{"provider":"ollama-cloud","model":"kimi-k3.1-pro","calls":1,"prompt":500000,"cached":0,
                             "cacheCreation":0,"completion":50000,"total":550000,"usageSource":"provider"}}
                """);
        var fallbackAnsweredAll = new Turn(Instant.parse("2026-12-21T16:00:00Z"), "openrouter", """
                {"prompt":0,"cached":0,"completion":0,"total":0,"calls":0,"modelProvider":"openrouter","modelId":"x/y",
                 "failover":{"provider":"ollama-cloud","model":"kimi-k3.1-pro","calls":2,"prompt":500000,"cached":0,
                             "cacheCreation":0,"completion":50000,"total":550000,"usageSource":"provider"}}
                """);

        var week = window(compute(plan(null), List.of(ollamaWithOpenRouterFallback, openRouterWithOllamaFallback,
                fallbackAnsweredAll), null, NOW), "7d");

        assertEquals(0.1848 + 1.5 + 1.5, week.value(), CENT);
        assertEquals(1_100_000 + 550_000 + 550_000, week.tokens());
        assertEquals(2, week.turns(), "its own turn, and the turn the fallback answered whole; not the part of another's");
    }

    @Test
    void aUsageRecordWithNoTokensIsLeftOut() {
        var empty = new Turn(Instant.parse("2026-12-21T14:00:00Z"), OLLAMA, "{\"durationMs\":120}");
        var zero = turn("2026-12-21T14:30:00Z", "deepseek-v4.1-flash", 0, 0, 0, 0);

        var week = window(compute(plan("2026-03-17"), List.of(empty, zero, FLASH_AT_PEAK), null, NOW), "7d");

        assertEquals(1, week.turns());
        assertEquals(List.of("deepseek-v4.1-flash"), week.models().stream().map(SubscriptionValue.ModelValue::modelId)
                .toList());
    }

    @Test
    void anOffPeakPriceThePageLeavesOutUnpricesOnlyThatKindOfToken() {
        var table = new OllamaCloudRates.Table(Map.of("deepseek-v4.1-flash",
                new ModelRates(FLASH_PEAK, new Rates(0.15, null, 0.60))), NOW);
        var week = window(SubscriptionValue.compute(List.of(plan("2026-03-17")), List.of(FLASH_OFF_PEAK_TURN), null,
                NOW, ZoneOffset.UTC, name -> table).getFirst(), "7d");

        assertEquals(0.03 + 0.06, week.value(), CENT);
        assertEquals(800_000, week.unpricedTokens());
    }

    @Test
    void anotherProvidersTurnsAndTurnsAfterNowAreLeftOut() {
        var turns = new ArrayList<>(List.of(FLASH_AT_PEAK));
        turns.add(new Turn(Instant.parse("2026-12-21T14:00:00Z"), "openrouter", FLASH_AT_PEAK.usageJson()));
        turns.add(turn("2026-12-23T14:00:00Z", "deepseek-v4.1-flash", 1_000_000, 0, 0, 1_000_000));

        var week = window(compute(plan("2026-03-17"), turns, null, NOW), "7d");
        assertEquals(1, week.turns());
        assertEquals(0.1848, week.value(), CENT);
    }

    private static Window verdict(ProviderValue value, String key) {
        return value.verdictWindows().stream().filter(w -> w.key().equals(key)).findFirst().orElseThrow();
    }

    @Test
    void theLastResetIsTheDefaultChoiceAndSendsNoVerdictWindowsOfItsOwn() {
        var value = compute(plan("2026-03-17"), TURNS, Instant.parse("2026-12-16T00:00:00Z"), NOW);

        assertEquals("reset", value.measureFrom());
        assertNull(value.verdictWindows());
        assertNull(value.verdictCreditPeriod());
    }

    @Test
    void measuredFromTheStartDateTheVerdictsCountEveryTurnSinceItWhileTheWindowsStayCutAtTheReset() {
        var reset = Instant.parse("2026-12-16T00:00:00Z");
        var underReset = compute(plan("2026-03-17"), TURNS, reset, NOW);

        var value = compute(plan("2026-03-17", MeasureFrom.START_DATE), TURNS, reset, NOW);

        assertEquals("start-date", value.measureFrom());
        assertEquals(underReset.windows(), value.windows(), "the windows and fees Chat Cost's tables bill");
        assertEquals(underReset.creditPeriod(), value.creditPeriod());
        assertEquals("reset", window(value, "all").startKind());
        assertEquals(5, window(value, "all").turns());

        var week = verdict(value, "7d");
        assertEquals("2026-12-15T15:00:00Z", week.from());
        assertEquals("window", week.startKind());
        assertEquals(100d * 7 / 30, week.fee(), CENT);
        assertEquals(5, week.turns());
        assertEquals(0.1848 + 0.0924 + 0.24 + CLEF_INPUT, week.value(), CENT);
        var month = verdict(value, "30d");
        assertEquals("2026-11-22T15:00:00Z", month.from());
        assertEquals("window", month.startKind());
        assertEquals(100d, month.fee(), CENT);
        assertEquals(6, month.turns(), "the kimi turn of Dec 1 counts, though it ran before the reset");
        assertEquals(0.1848 + 0.0924 + 0.24 + CLEF_INPUT + 1.5, month.value(), CENT);
        var all = verdict(value, "all");
        assertEquals("2026-03-17T00:00:00Z", all.from());
        assertEquals("2026-12-22T15:00:00Z", all.to());
        assertEquals("start-date", all.startKind());
        assertEquals(280.625, all.days(), CENT);
        assertEquals(100 * 280.625 / 30, all.fee(), CENT);
        assertEquals(7, all.turns(), "every turn since Mar 17, the dated one of Oct 1 included");
        assertEquals(0.1848 + 0.0924 + 0.24 + CLEF_INPUT + 1.5 + 0.03, all.value(), CENT);
        assertEquals(310_000 + 10, all.unpricedTokens());
    }

    @Test
    void measuredFromAStartDateInsideThirtyDaysTheVerdictsStartThereWhateverTheReset() {
        var now = Instant.parse("2026-12-22T00:00:00Z");

        var value = compute(plan("2026-12-12", MeasureFrom.START_DATE), TURNS, Instant.parse("2026-12-20T00:00:00Z"),
                now);

        assertEquals("2026-12-15T00:00:00Z", verdict(value, "7d").from());
        assertEquals("window", verdict(value, "7d").startKind());
        for (var key : List.of("30d", "all")) {
            var w = verdict(value, key);
            assertEquals("2026-12-12T00:00:00Z", w.from(), key);
            assertEquals("start-date", w.startKind(), key);
            assertEquals(100d * 10 / 30, w.fee(), CENT, key);
            assertEquals(5, w.turns(), key);
        }
        assertEquals("2026-12-20T00:00:00Z", window(value, "all").from());
        assertEquals(4, window(value, "all").turns());
    }

    @Test
    void measuredFromTheStartDateJClawsCreditPeriodEstimateCountsFromThePeriodStartPastTheReset() {
        var value = compute(plan("2026-03-17", MeasureFrom.START_DATE), TURNS, Instant.parse("2026-12-20T00:00:00Z"),
                NOW);

        var cut = value.creditPeriod();
        assertEquals("2026-12-20T00:00:00Z", cut.from(), "creditPeriod keeps its meaning");
        assertEquals(4, cut.turns());
        var estimate = value.verdictCreditPeriod();
        assertEquals("2026-12-17T00:00:00Z", estimate.from());
        assertEquals(5, estimate.turns());
        assertEquals(0.1848 + 0.0924 + 0.24 + CLEF_INPUT, estimate.value(), CENT);
        assertEquals(310_000 + 10, estimate.unpricedTokens());
    }

    @Test
    void measuredFromTheStartDateWithNoStartDateTheVerdictsAreTheResets() {
        var reset = Instant.parse("2026-12-20T00:00:00Z");
        var underReset = compute(plan(null), TURNS, reset, NOW);

        var value = compute(plan(null, MeasureFrom.START_DATE), TURNS, reset, NOW);

        assertEquals("start-date", value.measureFrom());
        assertNull(value.verdictWindows());
        assertNull(value.verdictCreditPeriod());
        assertEquals(underReset.windows(), value.windows());
    }

    @Test
    void measuredFromAStartDateAfterThePeriodStartJClawsEstimateCountsFromTheStartDate() {
        var value = compute(plan("2026-12-20", MeasureFrom.START_DATE), TURNS, null, NOW);

        var estimate = value.verdictCreditPeriod();
        assertEquals("2026-12-20T00:00:00Z", estimate.from());
        assertEquals(4, estimate.turns(), "the off-peak turn of Dec 19 ran before the subscription began");
        assertEquals(0.1848 + 0.24 + CLEF_INPUT, estimate.value(), CENT);
        assertEquals("2026-12-17T00:00:00Z", value.creditPeriod().from(), "creditPeriod keeps its meaning");
    }
}
