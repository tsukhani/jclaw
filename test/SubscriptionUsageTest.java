import jakarta.persistence.PersistenceException;
import llm.LlmProvider.LlmException;
import llm.LlmTypes.ProviderConfig;
import llm.ProviderRegistry;
import llm.routing.SubscriptionUsage;
import llm.routing.SubscriptionUsage.CachedHistory;
import llm.routing.SubscriptionUsage.Credit;
import llm.routing.SubscriptionUsage.Group;
import llm.routing.SubscriptionUsage.HistoryState;
import llm.routing.SubscriptionUsage.Range;
import models.EventLog;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.EventLogger;
import services.Tx;
import utils.AppClock;
import utils.HttpFactories;
import utils.LlmErrorTemplates.Failure;
import utils.LlmErrorTemplates.Remedy;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * JCLAW-1222: reading Ollama Cloud's quota windows, and benching what fails for exhausted credit.
 * JCLAW-1449: reading the request history the same endpoint answers with since the windows went.
 * JF-1238: reading the windows, their resets and the credit from {@code /api/balance}, and the history by model.
 * JF-1355: a credit plan's used included credit is the guard's pressure.
 * JF-1390: when ollama.com began charging a credit plan's account in dollars, learned from the 24h history and kept.
 * JF-1460: whether Chat Cost's cached history is at hand, still being read, or not coming.
 */
class SubscriptionUsageTest extends UnitTest {

    /** The body ollama.com returned for a Max account on 2026-09-17, trimmed of per-model detail. */
    private static final String LIVE_BODY = """
            {"activity":{"cost":"0.00000","period":{"type":"last_4_weeks","starting_at":"2026-08-24T00:00:00Z",\
            "ending_at":"2026-09-17T14:27:59.206747913Z"},"models":[]},\
            "limits":{"session":{"usage":0.017,"models":[{"name":"glm-5.3-flash","request_count":120}]},\
            "weekly":{"usage":0.631,"models":[{"name":"kimi-k3","request_count":1556}]}}}""";

    /** The body ollama.com returned on 2026-10-15: request counts only, no {@code limits}. */
    private static final String HISTORY_BODY = """
            {"range":"7d","scope":"self","granularity":"day","from":"2026-10-08T00:00:00Z",\
            "until":"2026-10-15T13:16:46.941696596Z","totals":{"request_count":8341},"buckets":[\
            {"from":"2026-10-08T00:00:00Z","until":"2026-10-09T00:00:00Z","request_count":952},\
            {"from":"2026-10-09T00:00:00Z","until":"2026-10-10T00:00:00Z","request_count":1137},\
            {"from":"2026-10-10T00:00:00Z","until":"2026-10-11T00:00:00Z","request_count":1352},\
            {"from":"2026-10-11T00:00:00Z","until":"2026-10-12T00:00:00Z","request_count":698},\
            {"from":"2026-10-12T00:00:00Z","until":"2026-10-13T00:00:00Z","request_count":457},\
            {"from":"2026-10-13T00:00:00Z","until":"2026-10-14T00:00:00Z","request_count":1430},\
            {"from":"2026-10-14T00:00:00Z","until":"2026-10-15T00:00:00Z","request_count":1533},\
            {"from":"2026-10-15T00:00:00Z","until":"2026-10-15T13:16:46.941696596Z","partial":true,"request_count":782}]}""";

    /**
     * The shape ollama.com documents for a plan with session and weekly limits, at the figures its settings
     * page showed on 2026-12-18: 45.4% and 75.3% used.
     */
    private static final String LEGACY_BALANCE = """
            {"included":{"session":{"remaining_percent":54.6,"resets_at":"2026-12-17T19:30:00Z"},\
            "weekly":{"remaining_percent":24.7,"resets_at":"2026-12-21T00:00:00Z"}},"purchased":{"balance_usd":0}}""";

    /** The shape ollama.com documents for a monthly plan: credit, and no windows. */
    private static final String MONTHLY_BALANCE = """
            {"included":{"balance_usd":72.5,"allowance_usd":100,\
            "period":{"from":"2026-12-01T00:00:00Z","until":"2027-01-01T00:00:00Z"}},"purchased":{"balance_usd":25}}""";

    /** A balance with neither quota windows nor included credit: only purchased credit, which the guard leaves alone. */
    private static final String PURCHASED_ONLY = """
            {"included":{},"purchased":{"balance_usd":25}}""";

    /** Included credit with an allowance of 0, of which no used share can be taken. */
    private static final String ZERO_ALLOWANCE = """
            {"included":{"balance_usd":10,"allowance_usd":0},"purchased":{"balance_usd":0}}""";

    /** An allowance with no included figure left. */
    private static final String NO_INCLUDED_FIGURE = """
            {"included":{"allowance_usd":300},"purchased":{"balance_usd":0}}""";

    /** A session window 50% used beside included credit 80% used. */
    private static final String WINDOWS_AND_CREDIT = """
            {"included":{"session":{"remaining_percent":50},"balance_usd":60,"allowance_usd":300},\
            "purchased":{"balance_usd":0}}""";

    /** A 7d read in the shape ollama.com documents for {@code group_by=model}, with two malformed groups. */
    private static final String GROUPED_WEEK = """
            {"range":"7d","scope":"self","granularity":"day","group_by":"model",\
            "from":"2026-12-11T00:00:00Z","until":"2026-12-18T09:00:00Z",\
            "totals":{"request_count":1200,"usage_usd":3.5,"groups":[\
            {"model":"glm-5.4","request_count":700,"usage_usd":2.1},\
            {"model":"deepseek-v4.1-flash","request_count":450},{"model":7,"request_count":3},{"model":"no-count"}],\
            "remainder":{"request_count":50,"usage_usd":0.1}},"buckets":[\
            {"from":"2026-12-17T00:00:00Z","until":"2026-12-18T00:00:00Z","request_count":900,"groups":[\
            {"model":"glm-5.4","request_count":500,"usage_usd":1.5},{"model":"deepseek-v4.1-flash","request_count":400}]},\
            {"from":"2026-12-18T00:00:00Z","until":"2026-12-18T09:00:00Z","partial":true,"request_count":0,"groups":[]}]}""";

    private static final String BALANCE = "https://ollama.com/api/balance Bearer sk-secret";
    private static final String WEEK = "https://ollama.com/api/usage?range=7d&group_by=model Bearer sk-secret";
    private static final String DAY = "https://ollama.com/api/usage?range=24h&group_by=model Bearer sk-secret";
    private static final String MONTH = "https://ollama.com/api/usage?range=30d&group_by=model Bearer sk-secret";

    private static final String GUARD_OFF = "budget guard is off";

    private String provider;

    @BeforeEach
    void name() {
        provider = "su-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @AfterEach
    void clear() {
        SubscriptionUsage.clearForTest(provider);
        ConfigService.delete(chargedFromKey());
    }

    private ProviderConfig ollamaCloud() {
        return new ProviderConfig(provider, "https://ollama.com/v1", "sk-secret", List.of());
    }

    private SubscriptionUsage.Snapshot historyReadAt(Instant at) {
        var bucket = new SubscriptionUsage.Bucket(at.minus(Duration.ofHours(1)), at, 1, true,
                List.of(new SubscriptionUsage.Group("kimi-k3.1-pro", 1, 0.25)));
        return new SubscriptionUsage.Snapshot(Map.of(), Map.of(), null,
                new SubscriptionUsage.History("24h", 1, List.of(bucket), List.of(), 0), at);
    }

    private static final CachedHistory NONE_COMING = new CachedHistory(null, HistoryState.UNAVAILABLE);
    private static final CachedHistory COMING = new CachedHistory(null, HistoryState.PENDING);

    private static CachedHistory present(SubscriptionUsage.Snapshot snapshot) {
        return new CachedHistory(snapshot, HistoryState.PRESENT);
    }

    @Test
    void cachedHistoryServesAReadUpToTenMinutesOldAndNothingOlder() {
        var now = Instant.now();
        var nineMinutesOld = historyReadAt(now.minus(Duration.ofMinutes(9)));
        SubscriptionUsage.putHistoryForTest(provider, Range.DAY, nineMinutesOld);
        assertEquals(present(nineMinutesOld), SubscriptionUsage.cachedHistory(ollamaCloud(), Range.DAY));

        SubscriptionUsage.putHistoryForTest(provider, Range.DAY, historyReadAt(now.minus(Duration.ofMinutes(11))));
        assertEquals(NONE_COMING, SubscriptionUsage.cachedHistory(ollamaCloud(), Range.DAY));
    }

    @Test
    void cachedHistoryServesEachRangeItsOwnRead() {
        var day = historyReadAt(Instant.now());
        SubscriptionUsage.putHistoryForTest(provider, Range.DAY, day);
        SubscriptionUsage.putHistoryForTest(provider, Range.WEEK, null);

        assertEquals(present(day), SubscriptionUsage.cachedHistory(ollamaCloud(), Range.DAY));
        assertEquals(NONE_COMING, SubscriptionUsage.cachedHistory(ollamaCloud(), Range.WEEK), "a read that found nothing");
    }

    @Test
    void cachedHistoryOfAProviderNotOnOllamaComHasNoSource() {
        var elsewhere = new ProviderConfig(provider, "https://example.com/v1", "sk-secret", List.of());
        SubscriptionUsage.putHistoryForTest(provider, Range.DAY, historyReadAt(Instant.now()));

        assertEquals(new CachedHistory(null, HistoryState.NO_SOURCE), SubscriptionUsage.cachedHistory(elsewhere, Range.DAY));
    }

    @Test
    void cachedHistoryIsPendingWhileAReadIsUnderWayWithNoneAtHandUntilItLands() {
        SubscriptionUsage.putHistoryInFlightForTest(provider, Range.WEEK);
        assertEquals(COMING, SubscriptionUsage.cachedHistory(ollamaCloud(), Range.WEEK), "the first read after a restart");

        SubscriptionUsage.putHistoryForTest(provider, Range.WEEK, historyReadAt(Instant.now().minus(Duration.ofMinutes(11))));
        SubscriptionUsage.putHistoryInFlightForTest(provider, Range.WEEK);
        assertEquals(COMING, SubscriptionUsage.cachedHistory(ollamaCloud(), Range.WEEK), "a read past ten minutes old");

        var landed = historyReadAt(Instant.now());
        SubscriptionUsage.putHistoryForTest(provider, Range.WEEK, landed);
        assertEquals(present(landed), SubscriptionUsage.cachedHistory(ollamaCloud(), Range.WEEK));
    }

    @Test
    void aReadUnderWayLeavesAHistoryUnderTenMinutesOldPresent() {
        var eightMinutesOld = historyReadAt(Instant.now().minus(Duration.ofMinutes(8)));
        SubscriptionUsage.putHistoryForTest(provider, Range.WEEK, eightMinutesOld);
        SubscriptionUsage.putHistoryInFlightForTest(provider, Range.WEEK);

        assertEquals(present(eightMinutesOld), SubscriptionUsage.cachedHistory(ollamaCloud(), Range.WEEK));
    }

    @Test
    void aWaitedOnReadOfTheSameRangeLeavesCachedHistoryPendingUntilItLands() throws InterruptedException {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Interceptor held = chain -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                    .message("canned").body(ResponseBody.create(HISTORY_BODY, null)).build();
        };
        var client = new OkHttpClient.Builder().addInterceptor(held).build();
        var read = new AtomicReference<SubscriptionUsage.Snapshot>();
        var reader = Thread.ofPlatform().start(() -> read.set(
                HttpFactories.callWith(client, () -> SubscriptionUsage.history(ollamaCloud(), Range.WEEK))));
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the read reached the transport");

            assertEquals(COMING, SubscriptionUsage.cachedHistory(ollamaCloud(), Range.WEEK));
        } finally {
            release.countDown();
            reader.join(Duration.ofSeconds(10));
        }
        assertNotNull(read.get());
        assertEquals(present(read.get()), SubscriptionUsage.cachedHistory(ollamaCloud(), Range.WEEK));
    }

    @Test
    void theLiveResponseParsesIntoItsTwoWindows() {
        var windows = SubscriptionUsage.parseWindows(LIVE_BODY);
        assertEquals(2, windows.size());
        assertEquals(0.017, windows.get("session"), 1e-9);
        assertEquals(0.631, windows.get("weekly"), 1e-9);
    }

    @Test
    void anyWindowUnderLimitsCountsAndFractionsAreClamped() {
        var windows = SubscriptionUsage.parseWindows(
                "{\"limits\":{\"monthly\":{\"usage\":1.4},\"weekly\":{\"usage\":-0.2},\"note\":\"x\",\"session\":{}}}");
        assertEquals(1.0, windows.get("monthly"), 1e-9);
        assertEquals(0.0, windows.get("weekly"), 1e-9);
        assertEquals(2, windows.size(), "a window with no numeric usage is not a window");
    }

    @Test
    void anythingUnreadableParsesToNoWindows() {
        for (var body : new String[] {"", "[]", "not json", "{}", "{\"limits\":[]}", "{\"limits\":{\"weekly\":{\"usage\":\"63%\"}}}"}) {
            assertTrue(SubscriptionUsage.parseWindows(body).isEmpty(), () -> "parsed windows out of " + body);
        }
    }

    @Test
    void onlyOllamaHostsHaveAUsageSource() {
        assertTrue(SubscriptionUsage.hasUsageSource(ollamaCloud()));
        assertTrue(SubscriptionUsage.hasUsageSource(new ProviderConfig("x", "https://api.ollama.com/v1", "k", List.of())));
        assertFalse(SubscriptionUsage.hasUsageSource(new ProviderConfig("x", "http://localhost:11434/v1", "k", List.of())));
        assertFalse(SubscriptionUsage.hasUsageSource(new ProviderConfig("x", "https://notollama.com/v1", "k", List.of())));
        assertFalse(SubscriptionUsage.hasUsageSource(new ProviderConfig("x", "::not a url::", "k", List.of())));
    }

    @Test
    void theRoutersReadTurnsTheBalancesRemainingPercentsIntoUsedWindowsWithTheirResets() {
        var seen = new CopyOnWriteArrayList<String>();
        var snapshot = HttpFactories.callWith(routed(LEGACY_BALANCE, HISTORY_BODY, seen),
                () -> SubscriptionUsage.refreshNow(ollamaCloud()));
        assertNotNull(snapshot);
        assertEquals(List.of(BALANCE, WEEK), seen, "the balance, then the 7d history whose limits would win");
        assertEquals(2, snapshot.windows().size());
        assertEquals(0.454, snapshot.windows().get("session"), 1e-9);
        assertEquals(0.753, snapshot.windows().get("weekly"), 1e-9);
        assertEquals(0.753, snapshot.pressure(), 1e-9);
        assertEquals("weekly", snapshot.fullest().window());
        assertEquals(Map.of("session", Instant.parse("2026-12-17T19:30:00Z"), "weekly", Instant.parse("2026-12-21T00:00:00Z")),
                snapshot.resetsAt());
        assertEquals(new Credit(null, null, null, null, 0.0), snapshot.credit(), "a plan with windows reports its purchased credit only");
        assertSame(snapshot, SubscriptionUsage.snapshots().get(provider), "the reading is kept for routing");
    }

    @Test
    void theUsedFractionIsTheRemainderTakenFromOneHundredOverOneHundredClampedToTheUnitRange() {
        var remainingToUsed = new double[][] {{0, 1}, {50, 0.5}, {100, 0}, {99.9, 0.001}, {100.1, 0}, {120, 0}, {-5, 1}};
        for (var c : remainingToUsed) {
            SubscriptionUsage.clearForTest(provider);
            var body = "{\"included\":{\"session\":{\"remaining_percent\":" + c[0] + "}},\"purchased\":{\"balance_usd\":0}}";
            var snapshot = HttpFactories.callWith(routed(body, HISTORY_BODY, new CopyOnWriteArrayList<>()),
                    () -> SubscriptionUsage.refreshNow(ollamaCloud()));
            assertNotNull(snapshot, () -> "remaining " + c[0]);
            assertEquals(c[1], snapshot.windows().get("session"), 1e-9, () -> "remaining " + c[0]);
        }
    }

    @Test
    void aWindowWithoutANumericRemainingPercentIsNoWindowAndAnUnreadableResetIsDropped() {
        var body = "{\"included\":{\"session\":{\"remaining_percent\":\"54%\",\"resets_at\":\"2026-12-17T19:30:00Z\"},"
                + "\"weekly\":{\"remaining_percent\":24.7,\"resets_at\":\"next Sunday\"}},\"purchased\":{}}";
        var snapshot = HttpFactories.callWith(routed(body, HISTORY_BODY, new CopyOnWriteArrayList<>()),
                () -> SubscriptionUsage.refreshNow(ollamaCloud()));
        assertNotNull(snapshot);
        assertEquals(Set.of("weekly"), snapshot.windows().keySet());
        assertEquals(0.753, snapshot.windows().get("weekly"), 1e-9);
        assertEquals(Map.of(), snapshot.resetsAt());
        assertNull(snapshot.credit(), "an empty purchased object is no credit");
    }

    @Test
    void aMonthlyPlanCarriesItsCreditAndNoWindowsAndItsUsedIncludedCreditIsThePressure() {
        var snapshot = new AtomicReference<SubscriptionUsage.Snapshot>();
        var events = EventLogger.captureForTest(() -> snapshot.set(HttpFactories.callWith(
                routed(MONTHLY_BALANCE, HISTORY_BODY, new CopyOnWriteArrayList<>()), () -> SubscriptionUsage.refreshNow(ollamaCloud()))));
        assertNotNull(snapshot.get());
        assertEquals(Map.of(), snapshot.get().windows());
        assertEquals(0.275, snapshot.get().pressure(), 1e-9, "$72.50 left of $100; the $25 purchased does not count");
        assertEquals(Map.of(), snapshot.get().resetsAt());
        assertEquals(new Credit(72.5, 100.0, Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z"), 25.0),
                snapshot.get().credit());
        assertEquals(List.of(), events.stream().filter(e -> e.message().contains("budget guard")).toList(),
                "a credit plan's guard is on, so nothing says otherwise");
    }

    @Test
    void aCreditReadingsPressureIsTheUsedShareOfItsIncludedCredit() {
        record Case(String what, Map<String, Double> windows, Credit credit, double pressure) {}
        var cases = List.of(
                new Case("none used", Map.of(), credit(300.0, 300.0, null), 0),
                new Case("part used", Map.of(), credit(60.0, 300.0, null), 0.8),
                new Case("all used", Map.of(), credit(0.0, 300.0, null), 1),
                new Case("included above the allowance", Map.of(), credit(350.0, 300.0, null), 0),
                new Case("included below zero", Map.of(), credit(-5.0, 300.0, null), 1),
                new Case("purchased credit lowers nothing", Map.of(), credit(60.0, 300.0, 500.0), 0.8),
                new Case("an allowance of 0", Map.of(), credit(10.0, 0.0, null), 0),
                new Case("no allowance", Map.of(), credit(10.0, null, null), 0),
                new Case("no included figure", Map.of(), credit(null, 300.0, null), 0),
                new Case("credit fuller than the windows", Map.of("weekly", 0.4), credit(60.0, 300.0, null), 0.8),
                new Case("a window fuller than the credit", Map.of("weekly", 0.9), credit(60.0, 300.0, null), 0.9));
        for (var c : cases) {
            var snapshot = new SubscriptionUsage.Snapshot(c.windows(), Map.of(), c.credit(), null, AppClock.now());
            assertEquals(c.pressure(), snapshot.pressure(), 1e-9, c::what);
        }
    }

    private static Credit credit(@Nullable Double includedUsd, @Nullable Double allowanceUsd, @Nullable Double purchasedUsd) {
        return new Credit(includedUsd, allowanceUsd, null, null, purchasedUsd);
    }

    @Test
    void limitsInTheUsageBodyWinOverTheBalancesWindows() {
        var usage = "{\"limits\":{\"weekly\":{\"usage\":0.8}},\"range\":\"7d\",\"buckets\":["
                + "{\"from\":\"2026-12-17T00:00:00Z\",\"until\":\"2026-12-18T00:00:00Z\",\"request_count\":5}]}";
        var snapshot = HttpFactories.callWith(routed(LEGACY_BALANCE, usage, new CopyOnWriteArrayList<>()),
                () -> SubscriptionUsage.refreshNow(ollamaCloud()));
        assertNotNull(snapshot);
        assertEquals(Map.of("weekly", 0.8), snapshot.windows());
        assertEquals(Map.of("weekly", Instant.parse("2026-12-21T00:00:00Z")), snapshot.resetsAt(),
                "a reset is kept only for a window the reading has");
        assertEquals(new Credit(null, null, null, null, 0.0), snapshot.credit());
    }

    @Test
    void aFailedRefreshKeepsTheLastGoodReading() {
        HttpFactories.callWith(routed(LEGACY_BALANCE, HISTORY_BODY, new CopyOnWriteArrayList<>()),
                () -> SubscriptionUsage.refreshNow(ollamaCloud()));
        var failed = HttpFactories.callWith(canned(404, "not found", new CopyOnWriteArrayList<>()),
                () -> SubscriptionUsage.refreshNow(ollamaCloud()));
        assertNull(failed);
        assertEquals(0.753, SubscriptionUsage.snapshots().get(provider).pressure(), 1e-9);
    }

    @Test
    void aFailedBalanceWithNoLimitsInTheWeekLeavesTheLastReadingAndWarnsOnce() {
        HttpFactories.callWith(routed(LEGACY_BALANCE, HISTORY_BODY, new CopyOnWriteArrayList<>()),
                () -> SubscriptionUsage.refreshNow(ollamaCloud()));
        var first = SubscriptionUsage.snapshots().get(provider);
        var failing = routed(Map.of("/api/balance", new Reply(503, "{\"error\":\"unavailable\"}", null),
                "/api/usage", Reply.ok(HISTORY_BODY)), new CopyOnWriteArrayList<>());
        var events = EventLogger.captureForTest(() -> {
            assertNull(HttpFactories.callWith(failing, () -> SubscriptionUsage.refreshNow(ollamaCloud())));
            assertNull(HttpFactories.callWith(failing, () -> SubscriptionUsage.refreshNow(ollamaCloud())));
        });
        assertSame(first, SubscriptionUsage.snapshots().get(provider));
        var warnings = events.stream().filter(e -> "WARN".equals(e.level())).toList();
        assertEquals(1, warnings.size(), events::toString);
        assertEquals("Could not read the balance for provider '" + provider + "' (HTTP 503); its budget guard is blind until it can",
                warnings.getFirst().message());
    }

    @Test
    void aFailedWeekReadStillLetsTheBalanceFeedTheGuard() {
        var client = routed(Map.of("/api/balance", Reply.ok(LEGACY_BALANCE), "/api/usage", new Reply(500, "oops", null)),
                new CopyOnWriteArrayList<>());
        var snapshot = new AtomicReference<SubscriptionUsage.Snapshot>();
        var events = EventLogger.captureForTest(() -> snapshot.set(
                HttpFactories.callWith(client, () -> SubscriptionUsage.refreshNow(ollamaCloud()))));
        assertNotNull(snapshot.get());
        assertEquals(0.753, snapshot.get().pressure(), 1e-9);
        var warnings = events.stream().filter(e -> "WARN".equals(e.level())).toList();
        assertEquals(List.of("Could not read the 7d request history for provider '" + provider + "' (HTTP 500)"),
                warnings.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void anUnknownBalanceShapeWarnsOnceAndLeavesTheLastReading() {
        HttpFactories.callWith(routed(LEGACY_BALANCE, HISTORY_BODY, new CopyOnWriteArrayList<>()),
                () -> SubscriptionUsage.refreshNow(ollamaCloud()));
        var first = SubscriptionUsage.snapshots().get(provider);
        var events = EventLogger.captureForTest(() -> {
            for (var body : List.of("{\"hello\":\"world\"}", "{\"included\":{},\"purchased\":{}}", "[]", "not json")) {
                assertNull(HttpFactories.callWith(routed(body, HISTORY_BODY, new CopyOnWriteArrayList<>()),
                        () -> SubscriptionUsage.refreshNow(ollamaCloud())), body);
            }
        });
        assertSame(first, SubscriptionUsage.snapshots().get(provider));
        assertEquals(1, events.stream().filter(e -> "WARN".equals(e.level())).count(), events::toString);
    }

    @Test
    void aTooManyRequestsReplyStopsEveryReadOfTheProviderUntilItsRetryAfter() {
        var seen = new CopyOnWriteArrayList<String>();
        var limited = routed(Map.of("/api/balance", new Reply(429, "{\"error\":\"too many requests\"}", "120"),
                "/api/usage", Reply.ok(HISTORY_BODY)), seen);
        var start = AppClock.now();
        var events = EventLogger.captureForTest(() -> readRouterAt(start, limited));
        assertEquals(List.of(BALANCE), seen, "the 7d read waits too: ollama.com's limit is per account");
        assertEquals(1, events.stream().filter(e -> "WARN".equals(e.level()) && e.message().contains("HTTP 429")).count(),
                events::toString);

        var ok = routed(LEGACY_BALANCE, HISTORY_BODY, seen);
        var justBefore = start.plusSeconds(119);
        assertNull(readRouterAt(justBefore, ok));
        assertNull(rangeAt(Range.WEEK, justBefore, ok));
        assertNull(rangeAt(Range.DAY, justBefore, ok));
        assertEquals(List.of(BALANCE), seen, () -> "nothing is asked before the Retry-After: " + seen);

        var after = readRouterAt(start.plusSeconds(121), ok);
        assertNotNull(after);
        assertEquals(List.of(BALANCE, BALANCE, WEEK), seen);
    }

    @Test
    void aRetryAfterMissingOrUnreadableWaitsAMinuteAndOneTooLongWaitsAnHourAtMost() {
        record Case(@Nullable String header, Duration backoff) {}
        for (var c : List.of(new Case(null, Duration.ofSeconds(60)), new Case("Wed, 21 Dec 2026 07:28:00 GMT", Duration.ofSeconds(60)),
                new Case("0", Duration.ofSeconds(1)), new Case("999999", Duration.ofHours(1)))) {
            SubscriptionUsage.clearForTest(provider);
            var start = AppClock.now();
            rangeAt(Range.DAY, start, routed(Map.of("/api/usage", new Reply(429, "slow down", c.header())), new CopyOnWriteArrayList<>()));
            var seen = new CopyOnWriteArrayList<String>();
            var ok = canned(200, HISTORY_BODY, seen);
            assertNull(rangeAt(Range.MONTH, start.plus(c.backoff()).minusMillis(1), ok), () -> String.valueOf(c));
            assertEquals(List.of(), seen, () -> c + " is still waiting");
            assertNotNull(rangeAt(Range.MONTH, start.plus(c.backoff()).plusMillis(1), ok), () -> String.valueOf(c));
            assertEquals(List.of(MONTH), seen, () -> c + " has passed");
        }
    }

    @Test
    void aHistoryReadAsksForItsRangeGroupedByModelAndKeepsTheGroupsOfTheTotalAndEachBucket() {
        var seen = new CopyOnWriteArrayList<String>();
        var snapshot = rangeAt(Range.WEEK, AppClock.now(), canned(200, GROUPED_WEEK, seen));
        assertNotNull(snapshot);
        assertEquals(List.of(WEEK), seen);
        assertEquals(1200, snapshot.total());
        assertEquals(List.of(new Group("glm-5.4", 700, 2.1), new Group("deepseek-v4.1-flash", 450, null)), snapshot.groups(),
                "a group without a model name or a count is skipped; one without a cost has none");
        assertEquals(50, snapshot.otherModelsRequestCount());
        assertEquals(List.of(new Group("glm-5.4", 500, 1.5), new Group("deepseek-v4.1-flash", 400, null)),
                snapshot.buckets().getFirst().groups());
        assertEquals(List.of(), snapshot.buckets().getLast().groups());
        assertTrue(snapshot.buckets().getLast().partial());
    }

    @Test
    void freshDoesNotRefetchInsideTheTtl() {
        SubscriptionUsage.putSnapshotForTest(provider, Map.of("weekly", 0.4));
        var seen = new CopyOnWriteArrayList<String>();
        var snapshot = HttpFactories.callWith(canned(200, LIVE_BODY, seen), () -> SubscriptionUsage.fresh(ollamaCloud()));
        assertEquals(0.4, snapshot.pressure(), 1e-9);
        assertTrue(seen.isEmpty(), "a minute-old reading is still current");
    }

    @Test
    void theRescopedResponseParsesIntoItsRequestHistory() {
        var seen = new CopyOnWriteArrayList<String>();
        var snapshot = rangeAt(Range.WEEK, AppClock.now(), canned(200, HISTORY_BODY, seen));
        assertNotNull(snapshot);
        assertEquals(List.of(WEEK), seen);
        assertTrue(snapshot.windows().isEmpty());
        assertEquals(List.of(), snapshot.groups(), "a body read before group_by has no groups");
        assertEquals(0, snapshot.otherModelsRequestCount());
        assertEquals("7d", snapshot.range());
        assertEquals(8341, snapshot.total());
        assertEquals(8, snapshot.buckets().size());
        var first = snapshot.buckets().getFirst();
        assertEquals(Instant.parse("2026-10-08T00:00:00Z"), first.from());
        assertEquals(Instant.parse("2026-10-09T00:00:00Z"), first.until());
        assertEquals(952, first.requestCount());
        assertFalse(first.partial());
        var last = snapshot.buckets().getLast();
        assertEquals(782, last.requestCount());
        assertTrue(last.partial(), "the running day is marked partial");
        assertEquals(Instant.parse("2026-10-15T13:16:46.941696596Z"), last.until());
    }

    @Test
    void aUsageBodyCarryingLimitsKeepsThemBesideItsHistory() {
        var body = "{\"limits\":{\"weekly\":{\"usage\":0.8}},\"range\":\"24h\",\"buckets\":["
                + "{\"from\":\"2026-10-15T12:00:00Z\",\"until\":\"2026-10-15T13:00:00Z\",\"request_count\":5}]}";
        var snapshot = rangeAt(Range.DAY, AppClock.now(), canned(200, body, new CopyOnWriteArrayList<>()));
        assertNotNull(snapshot);
        assertEquals(0.8, snapshot.pressure(), 1e-9);
        assertEquals("weekly", snapshot.fullest().window());
        assertEquals(5, snapshot.total(), "with no totals the buckets are summed");
    }

    @Test
    void malformedBucketsAreSkippedRatherThanFailingTheRead() {
        var body = "{\"range\":\"7d\",\"totals\":{\"request_count\":3},\"buckets\":[1,{\"from\":\"x\"},"
                + "{\"from\":\"2026-10-14T00:00:00Z\",\"until\":\"2026-10-15T00:00:00Z\",\"request_count\":\"3\"},"
                + "{\"from\":\"2026-10-14T00:00:00Z\",\"until\":\"2026-10-15T00:00:00Z\",\"request_count\":3}]}";
        var snapshot = HttpFactories.callWith(canned(200, body, new CopyOnWriteArrayList<>()),
                () -> SubscriptionUsage.history(ollamaCloud(), Range.WEEK));
        assertNotNull(snapshot);
        assertEquals(1, snapshot.buckets().size());
        assertEquals(3, snapshot.total());
    }

    @Test
    void eachRangeIsItsOwnCacheEntryOnTheSameMinute() {
        var seen = new CopyOnWriteArrayList<String>();
        var client = routed(LEGACY_BALANCE, HISTORY_BODY, seen);
        HttpFactories.callWith(client, () -> SubscriptionUsage.history(ollamaCloud(), Range.DAY));
        HttpFactories.callWith(client, () -> SubscriptionUsage.history(ollamaCloud(), Range.DAY));
        HttpFactories.callWith(client, () -> SubscriptionUsage.history(ollamaCloud(), Range.MONTH));
        HttpFactories.callWith(client, () -> SubscriptionUsage.fresh(ollamaCloud()));
        assertEquals(List.of(DAY, MONTH, BALANCE, WEEK), seen, "a range read inside its minute is served from the cache");

        var later = Clock.fixed(AppClock.now().plus(Duration.ofSeconds(61)), ZoneOffset.UTC);
        var reread = AppClock.callWith(later,
                () -> HttpFactories.callWith(client, () -> SubscriptionUsage.history(ollamaCloud(), Range.DAY)));
        assertNotNull(reread);
        assertEquals(DAY, seen.getLast());
        assertEquals(5, seen.size(), "a minute on, the range is read again");
    }

    @Test
    void aHistoryOlderThanAMinuteIsNotServedAfterAFailedReread() {
        HttpFactories.callWith(canned(200, HISTORY_BODY, new CopyOnWriteArrayList<>()),
                () -> SubscriptionUsage.history(ollamaCloud(), Range.WEEK));
        var later = Clock.fixed(AppClock.now().plus(Duration.ofSeconds(90)), ZoneOffset.UTC);
        var reread = AppClock.callWith(later, () -> HttpFactories.callWith(canned(503, "busy", new CopyOnWriteArrayList<>()),
                () -> SubscriptionUsage.history(ollamaCloud(), Range.WEEK)));
        assertNull(reread, "the display never shows counts more than a minute old");
    }

    @Test
    void readingsWithoutLimitsOrIncludedCreditWarnOncePerProcessAndTheirReturnIsLogged() {
        var events = EventLogger.captureForTest(() -> {
            IntStream.range(0, 3).forEach(_ -> {
                HttpFactories.callWith(routed(PURCHASED_ONLY, HISTORY_BODY, new CopyOnWriteArrayList<>()),
                        () -> SubscriptionUsage.refreshNow(ollamaCloud()));
            });
        });
        var warnings = events.stream().filter(e -> e.message().contains(GUARD_OFF)).toList();
        assertEquals(1, warnings.size(), () -> "warned once across three refreshes: " + events);
        assertEquals("WARN", warnings.getFirst().level());
        assertEquals("Usage for provider '" + provider + "' reports neither quota windows nor included credit, so its budget "
                + "guard is off; the router relies on 402 and 429 replies to bench it", warnings.getFirst().message());

        var recovery = EventLogger.captureForTest(() -> HttpFactories.callWith(
                routed(LEGACY_BALANCE, HISTORY_BODY, new CopyOnWriteArrayList<>()), () -> SubscriptionUsage.refreshNow(ollamaCloud())));
        assertEquals(List.of(backOn("quota windows")), guardLines(recovery),
                "the windows' return is not hidden by the earlier warning");
        assertEquals(0.753, SubscriptionUsage.snapshots().get(provider).pressure(), 1e-9);

        var again = EventLogger.captureForTest(() -> HttpFactories.callWith(
                routed(PURCHASED_ONLY, HISTORY_BODY, new CopyOnWriteArrayList<>()), () -> SubscriptionUsage.refreshNow(ollamaCloud())));
        assertTrue(again.stream().noneMatch(e -> e.message().contains(GUARD_OFF)), () -> "once per process: " + again);
    }

    @Test
    void includedCreditAppearingAfterAReadingWithNeitherTurnsTheGuardBackOn() {
        var off = EventLogger.captureForTest(() -> HttpFactories.callWith(
                routed(PURCHASED_ONLY, HISTORY_BODY, new CopyOnWriteArrayList<>()), () -> SubscriptionUsage.refreshNow(ollamaCloud())));
        assertEquals(1, off.stream().filter(e -> e.message().contains(GUARD_OFF)).count(), off::toString);

        var on = EventLogger.captureForTest(() -> HttpFactories.callWith(
                routed(MONTHLY_BALANCE, HISTORY_BODY, new CopyOnWriteArrayList<>()), () -> SubscriptionUsage.refreshNow(ollamaCloud())));
        assertEquals(List.of(backOn("included credit")), guardLines(on));
        assertEquals(0.275, SubscriptionUsage.snapshots().get(provider).pressure(), 1e-9);
    }

    @Test
    void windowsAndIncludedCreditAppearingTogetherAreBothNamedAndTheFullerOneIsThePressure() {
        HttpFactories.callWith(routed(PURCHASED_ONLY, HISTORY_BODY, new CopyOnWriteArrayList<>()),
                () -> SubscriptionUsage.refreshNow(ollamaCloud()));
        var on = EventLogger.captureForTest(() -> HttpFactories.callWith(
                routed(WINDOWS_AND_CREDIT, HISTORY_BODY, new CopyOnWriteArrayList<>()), () -> SubscriptionUsage.refreshNow(ollamaCloud())));
        assertEquals(List.of(backOn("quota windows and included credit")), guardLines(on));
        assertEquals(0.8, SubscriptionUsage.snapshots().get(provider).pressure(), 1e-9, "credit 80% used beats the session's 50%");
    }

    @Test
    void includedCreditWithAnAllowanceOfZeroOrNoIncludedFigureLeavesTheGuardOffAndRecheckedHourly() {
        for (var body : List.of(ZERO_ALLOWANCE, NO_INCLUDED_FIGURE)) {
            SubscriptionUsage.clearForTest(provider);
            var seen = new CopyOnWriteArrayList<String>();
            var client = routed(body, HISTORY_BODY, seen);
            var start = AppClock.now();
            var events = EventLogger.captureForTest(() -> readRouterAt(start, client));
            var snapshot = SubscriptionUsage.snapshots().get(provider);
            assertFalse(snapshot.guarded(), body);
            assertEquals(0.0, snapshot.pressure(), 1e-9, body);
            assertEquals(List.of("WARN Usage for provider '" + provider + "' reports neither quota windows nor included credit, "
                    + "so its budget guard is off; the router relies on 402 and 429 replies to bench it"), guardLines(events), body);

            readRouterAt(start.plus(Duration.ofMinutes(59)), client);
            assertEquals(List.of(BALANCE, WEEK), seen, () -> body + " stands for the hour: " + seen);
            readRouterAt(start.plus(Duration.ofHours(1)).plusSeconds(1), client);
            assertEquals(List.of(BALANCE, WEEK, BALANCE, WEEK), seen, () -> body + " is asked again past the hour: " + seen);
        }
    }

    private String backOn(String carries) {
        return "INFO Usage for provider '" + provider + "' carries " + carries + "; its budget guard is back on";
    }

    private static List<String> guardLines(List<EventLogger.Captured> events) {
        return events.stream().filter(e -> e.message().contains("budget guard")).map(e -> e.level() + " " + e.message()).toList();
    }

    @Test
    void aRangeReadWithoutLimitsDoesNotSpeakForTheGuard() {
        var events = EventLogger.captureForTest(() -> HttpFactories.callWith(canned(200, HISTORY_BODY, new CopyOnWriteArrayList<>()),
                () -> SubscriptionUsage.history(ollamaCloud(), Range.DAY)));
        assertTrue(events.stream().noneMatch(e -> e.message().contains(GUARD_OFF)), events::toString);
    }

    @Test
    void everyFailureAnswersNoHistoryWithAWarning() {
        var failures = List.of(
                canned(401, "{\"error\":\"unauthorized\"}", new CopyOnWriteArrayList<>()),
                canned(429, "slow down", new CopyOnWriteArrayList<>()),
                canned(500, "oops", new CopyOnWriteArrayList<>()),
                throwing(new SocketTimeoutException("timeout")),
                canned(200, "{\"hello\":\"world\"}", new CopyOnWriteArrayList<>()),
                canned(200, "<html>not json</html>", new CopyOnWriteArrayList<>()));
        for (var client : failures) {
            SubscriptionUsage.clearForTest(provider);
            var events = EventLogger.captureForTest(() -> assertNull(
                    HttpFactories.callWith(client, () -> SubscriptionUsage.history(ollamaCloud(), Range.WEEK))));
            assertEquals(1, events.stream().filter(e -> "WARN".equals(e.level())).count(), events::toString);
        }
    }

    @Test
    void aKeyOkHttpRefusesInAHeaderAnswersNoHistoryWithAWarning() {
        var config = new ProviderConfig(provider, "https://ollama.com/v1", "fake-ollama-key-é", List.of());
        var events = EventLogger.captureForTest(() -> assertNull(HttpFactories.callWith(
                canned(200, HISTORY_BODY, new CopyOnWriteArrayList<>()), () -> SubscriptionUsage.history(config, Range.DAY))));
        assertEquals(1, events.stream().filter(e -> "WARN".equals(e.level())).count(), events::toString);
    }

    @Test
    void aProviderOffOllamaComAnswersNoHistoryWithAWarningAndIsNotAsked() {
        var config = new ProviderConfig(provider, "http://127.0.0.1:1/v1", "fake-key", List.of());
        var seen = new CopyOnWriteArrayList<String>();
        var events = EventLogger.captureForTest(() -> assertNull(HttpFactories.callWith(
                canned(200, HISTORY_BODY, seen), () -> SubscriptionUsage.history(config, Range.DAY))));
        assertTrue(seen.isEmpty(), () -> "only ollama.com is asked: " + seen);
        assertEquals(1, events.stream().filter(e -> "WARN".equals(e.level())).count(), events::toString);
    }

    @Test
    void aReadArrivingWhileItsRangeIsFetchedWaitsForThatFetch() throws InterruptedException {
        var calls = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Interceptor slow = chain -> {
            calls.incrementAndGet();
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                    .message("canned").body(ResponseBody.create(HISTORY_BODY, null)).build();
        };
        var client = new OkHttpClient.Builder().addInterceptor(slow).build();
        var first = new AtomicReference<SubscriptionUsage.Snapshot>();
        var second = new AtomicReference<SubscriptionUsage.Snapshot>();
        var a = Thread.ofPlatform().start(() -> first.set(
                HttpFactories.callWith(client, () -> SubscriptionUsage.history(ollamaCloud(), Range.WEEK))));
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the first read reached the transport");
        var b = Thread.ofPlatform().start(() -> second.set(
                HttpFactories.callWith(client, () -> SubscriptionUsage.history(ollamaCloud(), Range.WEEK))));
        b.join(Duration.ofMillis(300));
        release.countDown();
        a.join(Duration.ofSeconds(10));
        b.join(Duration.ofSeconds(10));
        assertNotNull(first.get());
        assertNotNull(second.get(), "a read during the fetch is answered from it, not as no reading");
        assertEquals(1, calls.get(), "one fetch serves both");
    }

    @Test
    void aReadWithoutWindowsLiftsAnEarlierReadingsPressure() {
        SubscriptionUsage.putSnapshotForTest(provider, Map.of("weekly", 0.97));
        HttpFactories.callWith(routed(PURCHASED_ONLY, HISTORY_BODY, new CopyOnWriteArrayList<>()),
                () -> SubscriptionUsage.refreshNow(ollamaCloud()));
        assertEquals(0.0, SubscriptionUsage.snapshots().get(provider).pressure(), 1e-9,
                "a reading from before the windows went must not keep the provider benched");

        SubscriptionUsage.putSnapshotForTest(provider, Map.of("weekly", 0.97));
        HttpFactories.callWith(routed(MONTHLY_BALANCE, HISTORY_BODY, new CopyOnWriteArrayList<>()),
                () -> SubscriptionUsage.refreshNow(ollamaCloud()));
        assertEquals(0.275, SubscriptionUsage.snapshots().get(provider).pressure(), 1e-9,
                "nor beside a credit plan's own reading");
    }

    @Test
    void withTheGuardOffTheRouterAsksOnceAnHour() {
        var seen = new CopyOnWriteArrayList<String>();
        var client = routed(PURCHASED_ONLY, HISTORY_BODY, seen);
        var start = AppClock.now();
        for (var offset : List.of(Duration.ZERO, Duration.ofMinutes(2), Duration.ofMinutes(30), Duration.ofSeconds(3599))) {
            readRouterAt(start.plus(offset), client);
        }
        assertEquals(List.of(BALANCE, WEEK), seen, "a read with no windows stands for the hour");
        readRouterAt(start.plus(Duration.ofHours(1)).plusSeconds(1), client);
        assertEquals(List.of(BALANCE, WEEK, BALANCE, WEEK), seen, "just past the hour the router asks again");
    }

    @Test
    void withIncludedCreditTheRouterAsksOnceAMinuteForTheBalanceAndOnceAnHourForTheDay() {
        var seen = new CopyOnWriteArrayList<String>();
        var client = routed(MONTHLY_BALANCE, HISTORY_BODY, seen);
        var start = AppClock.now();
        readRouterAt(start, client);
        readRouterAt(start.plusSeconds(59), client);
        assertEquals(List.of(BALANCE, DAY), seen, "the credit decides, so the 7d view is not read for limits; the 24h one "
                + "says when charging began; a read inside its minute stands");
        readRouterAt(start.plusSeconds(61), client);
        assertEquals(List.of(BALANCE, DAY, BALANCE), seen, "a credit plan's guard is on, so a minute-old read is stale");
    }

    @Test
    void onACreditPlanAnOutOfCreditReplyBringsTheNextRouterReadForward() {
        try {
            registerOnOllamaCom();
            var seen = new CopyOnWriteArrayList<String>();
            var client = routed(MONTHLY_BALANCE, HISTORY_BODY, seen);
            var start = AppClock.now();
            readRouterAt(start, client);
            SubscriptionUsage.noteFailure(quotaFailure(provider, "kimi-k3", Remedy.QUOTA_EXHAUSTED));
            readRouterAt(start.plusSeconds(10), client);
            assertEquals(List.of(BALANCE, DAY, BALANCE), seen, "a 402 says the credit may be spent: read it again at once");
        } finally {
            unregister();
        }
    }

    @Test
    void onACreditPlanARateLimitDoesNotBringTheRouterReadForward() {
        try {
            registerOnOllamaCom();
            var seen = new CopyOnWriteArrayList<String>();
            var client = routed(MONTHLY_BALANCE, HISTORY_BODY, seen);
            var start = AppClock.now();
            readRouterAt(start, client);
            SubscriptionUsage.noteFailure(quotaFailure(provider, "kimi-k3", Remedy.RATE_LIMITED));
            readRouterAt(start.plusSeconds(10), client);
            assertEquals(List.of(BALANCE, DAY), seen, "a 429 is no spent window on a plan without windows");
            readRouterAt(start.plusSeconds(61), client);
            assertEquals(List.of(BALANCE, DAY, BALANCE), seen, "the minute's read still comes");
        } finally {
            unregister();
        }
    }

    @Test
    void withQuotaWindowsARateLimitBringsTheNextRouterReadForward() {
        try {
            registerOnOllamaCom();
            var seen = new CopyOnWriteArrayList<String>();
            var client = routed(LEGACY_BALANCE, HISTORY_BODY, seen);
            var start = AppClock.now();
            readRouterAt(start, client);
            SubscriptionUsage.noteFailure(quotaFailure(provider, "kimi-k3", Remedy.RATE_LIMITED));
            readRouterAt(start.plusSeconds(10), client);
            assertEquals(List.of(BALANCE, WEEK, BALANCE), seen,
                    "a spent session window surfaces as a 429 first; the 7d view inside its minute comes from the cache");
        } finally {
            unregister();
        }
    }

    @Test
    void withTheGuardOffACreditFailureDoesNotHastenTheRouterRead() {
        try {
            registerOnOllamaCom();
            var seen = new CopyOnWriteArrayList<String>();
            var client = routed(PURCHASED_ONLY, HISTORY_BODY, seen);
            var start = AppClock.now();
            readRouterAt(start, client);
            SubscriptionUsage.noteFailure(quotaFailure(provider, "kimi-k3", Remedy.RATE_LIMITED));
            readRouterAt(start.plus(Duration.ofMinutes(2)), client);
            SubscriptionUsage.noteFailure(quotaFailure(provider, "kimi-k3", Remedy.QUOTA_EXHAUSTED));
            readRouterAt(start.plus(Duration.ofMinutes(3)), client);
            assertEquals(List.of(BALANCE, WEEK), seen, "a 429 or 402 cannot bring back windows the read lacks");
            assertTrue(SubscriptionUsage.isMarkedUnavailable(provider, "kimi-k3"), "the 402 still benches the model");
            assertFalse(SubscriptionUsage.isMarkedUnavailable(provider, "glm-5.3"), "and only the model");
        } finally {
            unregister();
        }
    }

    @Test
    void whenWindowsReturnOnTheHourlyCheckTheMinuteTtlIsBack() {
        var seen = new CopyOnWriteArrayList<String>();
        var withWindows = routed(LEGACY_BALANCE, HISTORY_BODY, seen);
        var start = AppClock.now();
        readRouterAt(start, routed(PURCHASED_ONLY, HISTORY_BODY, seen));
        readRouterAt(start.plus(Duration.ofMinutes(30)), withWindows);
        assertEquals(1, balanceReads(seen), () -> "with the guard off nothing is asked within the hour: " + seen);

        var recheck = start.plus(Duration.ofHours(1)).plusSeconds(1);
        var events = EventLogger.captureForTest(() -> readRouterAt(recheck, withWindows));
        assertEquals(2, balanceReads(seen), seen::toString);
        assertEquals(List.of(backOn("quota windows")), guardLines(events));
        readRouterAt(recheck.plusSeconds(30), withWindows);
        assertEquals(2, balanceReads(seen), seen::toString);
        readRouterAt(recheck.plusSeconds(61), withWindows);
        assertEquals(3, balanceReads(seen), () -> "with windows back, a minute-old read is stale again: " + seen);
    }

    @Test
    void theRouterReadAndTheWeekReadShareOneFetchEitherWayRound() {
        var seen = new CopyOnWriteArrayList<String>();
        var client = routed(LEGACY_BALANCE, HISTORY_BODY, seen);
        var start = AppClock.now();
        readRouterAt(start, client);
        var week = weekAt(start.plusSeconds(30), client);
        assertNotNull(week, "the router's read fetched the 7d view");
        assertEquals(8341, week.total());
        assertEquals(List.of(BALANCE, WEEK), seen);

        SubscriptionUsage.clearForTest(provider);
        seen.clear();
        weekAt(start, client);
        var router = readRouterAt(start.plusSeconds(30), client);
        assertNotNull(router);
        assertEquals(0.753, router.pressure(), 1e-9);
        assertEquals(List.of(WEEK, BALANCE), seen, "the router's read takes the 7d view's minute-old fetch");
    }

    @Test
    void aWeekReadAMinuteAfterTheRouterReadFetchesThoughTheRouterEntryStandsForTheHour() {
        var seen = new CopyOnWriteArrayList<String>();
        var client = routed(PURCHASED_ONLY, HISTORY_BODY, seen);
        var start = AppClock.now();
        readRouterAt(start, client);
        var later = start.plusSeconds(61);
        var week = weekAt(later, client);
        assertNotNull(week, "the 7d view never shows history more than a minute old");
        assertEquals(later, week.fetchedAt());
        assertEquals(List.of(BALANCE, WEEK, WEEK), seen);
    }

    @Test
    void aWeekReadLeavesTheGuardAloneAndItsLimitsReachTheRouterAtItsNextRead() {
        var seen = new CopyOnWriteArrayList<String>();
        var start = AppClock.now();
        var withLimits = "{\"limits\":{\"weekly\":{\"usage\":0.4}},\"range\":\"7d\",\"buckets\":["
                + "{\"from\":\"2026-10-14T00:00:00Z\",\"until\":\"2026-10-15T00:00:00Z\",\"request_count\":5}]}";
        var week = EventLogger.captureForTest(() -> weekAt(start, canned(200, withLimits, seen)));
        assertTrue(week.stream().noneMatch(e -> e.message().contains("budget guard")), week::toString);
        assertNull(SubscriptionUsage.snapshots().get(provider), "a history read is no router reading");

        var router = readRouterAt(start.plusSeconds(30), routed(LEGACY_BALANCE, withLimits, seen));
        assertNotNull(router);
        assertEquals(Map.of("weekly", 0.4), router.windows());
        assertEquals(List.of(WEEK, BALANCE), seen);
    }

    /** The credit period of the account read on 2026-12-22, $8.04317 of $300 spent by 14:16:20Z. */
    private static final Instant PERIOD_FROM = Instant.parse("2026-12-17T11:15:41Z");
    private static final String PERIOD_BALANCE = balance(PERIOD_FROM);
    private static final Instant READ_AT = Instant.parse("2026-12-22T14:16:20Z");

    /** The live shape: counts only until 02:00–03:00Z, charged from 03:00Z. */
    private static final String LATE_START = day(countsOnly("2026-12-22T01:00:00Z"), countsOnly("2026-12-22T02:00:00Z"),
            charged("2026-12-22T03:00:00Z"), charged("2026-12-22T04:00:00Z"), idle("2026-12-22T05:00:00Z"),
            charged("2026-12-22T14:00:00Z"));
    private static final String ALL_CHARGED = day(charged("2026-12-22T12:00:00Z"), charged("2026-12-22T13:00:00Z"),
            charged("2026-12-22T14:00:00Z"));
    private static final String LATE_START_RECORD =
            "{\"periodFrom\":\"2026-12-17T11:15:41Z\",\"chargedFrom\":\"2026-12-22T03:00:00Z\"}";

    @Test
    void aCreditPlansRouterReadLearnsWhenChargingBeganFromTheHourlyHistoryAndKeepsIt() {
        var seen = new CopyOnWriteArrayList<String>();

        readRouterAt(READ_AT, routed(PERIOD_BALANCE, LATE_START, seen));

        assertEquals(List.of(BALANCE, DAY), seen);
        assertEquals(Instant.parse("2026-12-22T03:00:00Z"), SubscriptionUsage.chargedFrom(provider, PERIOD_FROM));
        assertEquals(LATE_START_RECORD, ConfigService.get(chargedFromKey()));
    }

    @Test
    void aPeriodChargedFromItsStartLearnsNothingAndKeepsNoRecord() {
        var seen = new CopyOnWriteArrayList<String>();

        readRouterAt(READ_AT, routed(PERIOD_BALANCE, ALL_CHARGED, seen));

        assertEquals(List.of(BALANCE, DAY), seen);
        assertNull(SubscriptionUsage.chargedFrom(provider, PERIOD_FROM));
        assertNull(ConfigService.get(chargedFromKey()));
    }

    @Test
    void withNoCountsOnlyHourOrNoChargedHourAfterTheLastOneNothingIsLearned() {
        var cases = Map.of(
                "no buckets", day(),
                "idle hours only", day(idle("2026-12-22T12:00:00Z"), idle("2026-12-22T13:00:00Z")),
                "counts only", day(countsOnly("2026-12-22T12:00:00Z"), countsOnly("2026-12-22T13:00:00Z")),
                "idle after the last counts-only hour", day(countsOnly("2026-12-22T12:00:00Z"), idle("2026-12-22T13:00:00Z")),
                "counts only after the charged hours", day(charged("2026-12-22T12:00:00Z"), countsOnly("2026-12-22T13:00:00Z")),
                "no history in the body", "{\"range\":\"24h\"}");
        cases.forEach((what, body) -> {
            SubscriptionUsage.clearForTest(provider);
            var seen = new CopyOnWriteArrayList<String>();
            readRouterAt(READ_AT, routed(PERIOD_BALANCE, body, seen));
            assertEquals(List.of(BALANCE, DAY), seen, what);
            assertNull(SubscriptionUsage.chargedFrom(provider, PERIOD_FROM), what);
            assertNull(ConfigService.get(chargedFromKey()), what);
        });
    }

    @Test
    void anHourIsCountsOnlyWhenItHasRequestsAndNoGroupCarriesADollarFigure() {
        var mixed = hour("2026-12-22T02:00:00Z", 40,
                "{\"model\":\"glm-5.4\",\"request_count\":20},{\"model\":\"kimi-k3\",\"request_count\":20,\"usage_usd\":0.2}");
        var body = day(countsOnly("2026-12-22T00:00:00Z"), idle("2026-12-22T01:00:00Z"), mixed, charged("2026-12-22T03:00:00Z"));

        readRouterAt(READ_AT, routed(PERIOD_BALANCE, body, new CopyOnWriteArrayList<>()));

        assertEquals(Instant.parse("2026-12-22T02:00:00Z"), SubscriptionUsage.chargedFrom(provider, PERIOD_FROM),
                "an hour with one charged model is charged, and an idle hour is neither");
    }

    @Test
    void onlyHoursEndingAfterThePeriodStartCount() {
        var body = day(countsOnly("2026-12-22T01:00:00Z"), charged("2026-12-22T02:00:00Z"));
        var endsAtTheStart = Instant.parse("2026-12-22T02:00:00Z");
        readRouterAt(READ_AT, routed(balance(endsAtTheStart), body, new CopyOnWriteArrayList<>()));
        assertNull(SubscriptionUsage.chargedFrom(provider, endsAtTheStart), "a counts-only hour ending at the start is last period's");

        SubscriptionUsage.clearForTest(provider);
        var endsJustAfter = endsAtTheStart.minusSeconds(1);
        readRouterAt(READ_AT, routed(balance(endsJustAfter), body, new CopyOnWriteArrayList<>()));
        assertEquals(endsAtTheStart, SubscriptionUsage.chargedFrom(provider, endsJustAfter));
    }

    @Test
    void theMomentStandsOnceTheDaysWindowHasScrolledPastIt() {
        var seen = new CopyOnWriteArrayList<String>();
        readRouterAt(READ_AT, routed(PERIOD_BALANCE, LATE_START, seen));

        readRouterAt(READ_AT.plus(Duration.ofHours(25)), routed(PERIOD_BALANCE, ALL_CHARGED, seen));

        assertEquals(List.of(BALANCE, DAY, BALANCE, DAY), seen);
        assertEquals(Instant.parse("2026-12-22T03:00:00Z"), SubscriptionUsage.chargedFrom(provider, PERIOD_FROM));
        assertEquals(LATE_START_RECORD, ConfigService.get(chargedFromKey()));
    }

    @Test
    void theMomentIsReadBackAfterARestart() {
        readRouterAt(READ_AT, routed(PERIOD_BALANCE, LATE_START, new CopyOnWriteArrayList<>()));
        SubscriptionUsage.clearForTest(provider);

        assertEquals(Instant.parse("2026-12-22T03:00:00Z"), SubscriptionUsage.chargedFrom(provider, PERIOD_FROM));

        SubscriptionUsage.clearForTest(provider);
        ConfigService.set(chargedFromKey(), "{\"periodFrom\":\"2026-12-17T11:15:41Z\",\"chargedFrom\":\"2026-12-20T09:00:00Z\"}");
        assertEquals(Instant.parse("2026-12-20T09:00:00Z"), SubscriptionUsage.chargedFrom(provider, PERIOD_FROM),
                "a record an earlier process wrote");

        SubscriptionUsage.clearForTest(provider);
        ConfigService.set(chargedFromKey(), "{\"periodFrom\":\"2026-12-17T11:15:41Z\"}");
        assertNull(SubscriptionUsage.chargedFrom(provider, PERIOD_FROM), "a record without its moment is none");
    }

    @Test
    void withinOnePeriodTheMomentOnlyMovesLater() {
        readRouterAt(READ_AT, routed(PERIOD_BALANCE, LATE_START, new CopyOnWriteArrayList<>()));

        var pausedAgain = day(countsOnly("2026-12-22T05:00:00Z"), charged("2026-12-22T06:00:00Z"));
        readRouterAt(READ_AT.plus(Duration.ofHours(1)), routed(PERIOD_BALANCE, pausedAgain, new CopyOnWriteArrayList<>()));
        assertEquals(Instant.parse("2026-12-22T06:00:00Z"), SubscriptionUsage.chargedFrom(provider, PERIOD_FROM));

        var earlier = day(countsOnly("2026-12-22T01:00:00Z"), charged("2026-12-22T02:00:00Z"));
        readRouterAt(READ_AT.plus(Duration.ofHours(2)), routed(PERIOD_BALANCE, earlier, new CopyOnWriteArrayList<>()));
        assertEquals(Instant.parse("2026-12-22T06:00:00Z"), SubscriptionUsage.chargedFrom(provider, PERIOD_FROM));
        assertEquals("{\"periodFrom\":\"2026-12-17T11:15:41Z\",\"chargedFrom\":\"2026-12-22T06:00:00Z\"}",
                ConfigService.get(chargedFromKey()));
    }

    @Test
    void aRecordForAnotherPeriodIsIgnoredThenReplacedOnceANewTransitionIsSeen() {
        var lastPeriod = "{\"periodFrom\":\"2026-11-17T11:15:41Z\",\"chargedFrom\":\"2026-11-20T03:00:00Z\"}";
        ConfigService.set(chargedFromKey(), lastPeriod);

        readRouterAt(READ_AT, routed(PERIOD_BALANCE, ALL_CHARGED, new CopyOnWriteArrayList<>()));
        assertNull(SubscriptionUsage.chargedFrom(provider, PERIOD_FROM));
        assertEquals(lastPeriod, ConfigService.get(chargedFromKey()), "nothing new is learned, so nothing is written");

        readRouterAt(READ_AT.plus(Duration.ofHours(1)), routed(PERIOD_BALANCE, LATE_START, new CopyOnWriteArrayList<>()));
        assertEquals(Instant.parse("2026-12-22T03:00:00Z"), SubscriptionUsage.chargedFrom(provider, PERIOD_FROM));
        assertEquals(LATE_START_RECORD, ConfigService.get(chargedFromKey()));
        assertNull(SubscriptionUsage.chargedFrom(provider, Instant.parse("2026-11-17T11:15:41Z")));
    }

    @Test
    void theHourlyHistoryIsReadAtMostOnceAnHour() {
        var seen = new CopyOnWriteArrayList<String>();
        var client = routed(PERIOD_BALANCE, LATE_START, seen);
        readRouterAt(READ_AT, client);
        readRouterAt(READ_AT.plusSeconds(61), client);
        readRouterAt(READ_AT.plusSeconds(3599), client);
        assertEquals(List.of(BALANCE, DAY, BALANCE, BALANCE), seen, "the balance each minute, the history within the hour once");

        SubscriptionUsage.clearForTest(provider);
        seen.clear();
        readRouterAt(READ_AT, client);
        readRouterAt(READ_AT.plusSeconds(3600), client);
        assertEquals(List.of(BALANCE, DAY, BALANCE, DAY), seen, "an hour on, the history again");
    }

    @Test
    void aRefusedHistoryReadLeavesTheMomentAndIsAskedAgainOnceTheBackOffHasPassed() {
        readRouterAt(READ_AT, routed(PERIOD_BALANCE, LATE_START, new CopyOnWriteArrayList<>()));
        var seen = new CopyOnWriteArrayList<String>();
        var refused = routed(Map.of("/api/balance", Reply.ok(PERIOD_BALANCE), "/api/usage", new Reply(429, "{}", "30")), seen);
        var hourOn = READ_AT.plus(Duration.ofHours(1));

        readRouterAt(hourOn, refused);
        readRouterAt(hourOn.plusSeconds(29), refused);
        assertEquals(List.of(BALANCE, DAY), seen, "nothing is asked while backing off");
        assertEquals(Instant.parse("2026-12-22T03:00:00Z"), SubscriptionUsage.chargedFrom(provider, PERIOD_FROM));

        readRouterAt(hourOn.plusSeconds(61), refused);
        assertEquals(List.of(BALANCE, DAY, BALANCE, DAY), seen, "a 429 is no answer, so the next read past it asks again");
        assertEquals(LATE_START_RECORD, ConfigService.get(chargedFromKey()));
    }

    @Test
    void aMomentThatCannotBeKeptStandsUntilARestartAndIsLogged() {
        var chargedFromKey = chargedFromKey();
        ConfigService.failWritesForTest(chargedFromKey);
        try {
            var unwritable = assertThrows(PersistenceException.class, () -> ConfigService.set(chargedFromKey, "{}"));
            var events = EventLogger.captureForTest(
                    () -> readRouterAt(READ_AT, routed(PERIOD_BALANCE, LATE_START, new CopyOnWriteArrayList<>())));

            assertEquals(List.of("WARN Could not keep when ollama.com began charging provider '" + provider + "' ("
                    + unwritable.getClass().getSimpleName() + "); the moment stands until a restart"), events.stream()
                    .filter(e -> e.message().contains("began charging")).map(e -> e.level() + " " + e.message()).toList());
            assertEquals(Instant.parse("2026-12-22T03:00:00Z"), SubscriptionUsage.chargedFrom(provider, PERIOD_FROM));
        } finally {
            ConfigService.failWritesForTest(null);
        }
        SubscriptionUsage.clearForTest(provider);
        assertNull(SubscriptionUsage.chargedFrom(provider, PERIOD_FROM), "the write failed, so a restart has nothing to read");
    }

    @Test
    void aMomentThatCannotBeKeptLeavesTheCallersTransactionToCommit() {
        var callers = "su-test.caller." + provider;
        var chargedFromKey = chargedFromKey();
        ConfigService.failWritesForTest(chargedFromKey);
        try {
            var unwritable = assertThrows(PersistenceException.class, () -> ConfigService.set(chargedFromKey, "{}"));
            var events = EventLogger.captureForTest(() -> Tx.run(() -> {
                callersRow(callers).save();
                readRouterAt(READ_AT, routed(PERIOD_BALANCE, LATE_START, new CopyOnWriteArrayList<>()));
            }));

            assertEquals(List.of("WARN Could not keep when ollama.com began charging provider '" + provider + "' ("
                    + unwritable.getClass().getSimpleName() + "); the moment stands until a restart"), events.stream()
                    .filter(e -> e.message().contains("began charging")).map(e -> e.level() + " " + e.message()).toList());
        } finally {
            ConfigService.failWritesForTest(null);
        }
        try {
            assertEquals(1L, Tx.run(() -> EventLog.count("category = ?1", callers)),
                    "the failed write rolled back its own transaction only, so the caller's row committed");
            assertEquals(Instant.parse("2026-12-22T03:00:00Z"), SubscriptionUsage.chargedFrom(provider, PERIOD_FROM));
        } finally {
            Tx.run(() -> EventLog.delete("category = ?1", callers));
        }
    }

    @Test
    void aFailedHistoryReadLeavesTheMomentAndTheNextWaitsTheHour() {
        readRouterAt(READ_AT, routed(PERIOD_BALANCE, LATE_START, new CopyOnWriteArrayList<>()));
        var seen = new CopyOnWriteArrayList<String>();
        var failing = routed(Map.of("/api/balance", Reply.ok(PERIOD_BALANCE),
                "/api/usage", new Reply(503, "unavailable", null)), seen);
        var hourOn = READ_AT.plus(Duration.ofHours(1));

        readRouterAt(hourOn, failing);
        readRouterAt(hourOn.plusSeconds(3599), failing);
        assertEquals(List.of(BALANCE, DAY, BALANCE), seen, "a 503 is no back-off: the next history read waits the hour");
        assertEquals(Instant.parse("2026-12-22T03:00:00Z"), SubscriptionUsage.chargedFrom(provider, PERIOD_FROM));
        assertEquals(LATE_START_RECORD, ConfigService.get(chargedFromKey()));

        readRouterAt(hourOn.plusSeconds(3660), failing);
        assertEquals(List.of(BALANCE, DAY, BALANCE, BALANCE, DAY), seen, "an hour on, it is asked again");
    }

    /** A row written in the caller's own transaction, as TxTest's are. */
    private static EventLog callersRow(String category) {
        var row = new EventLog();
        row.level = "INFO";
        row.category = category;
        row.message = "written in the caller's transaction";
        row.timestamp = AppClock.now();
        return row;
    }

    private String chargedFromKey() {
        return SubscriptionUsage.chargedFromKey(provider);
    }

    private static String balance(Instant periodFrom) {
        return """
                {"included":{"balance_usd":291.95683,"allowance_usd":300,"period":{"from":"%s","until":"%s"}},\
                "purchased":{"balance_usd":0}}""".formatted(periodFrom, periodFrom.plus(Duration.ofDays(31)));
    }

    /** A 24h read in the shape ollama.com answered for {@code group_by=model} on 2026-12-22. */
    private static String day(String... buckets) {
        return "{\"range\":\"24h\",\"granularity\":\"hour\",\"group_by\":\"model\",\"buckets\":["
                + String.join(",", buckets) + "]}";
    }

    /** An hour as ollama.com reported each before it began charging the account in dollars: counts, no usage_usd. */
    private static String countsOnly(String from) {
        return hour(from, 40, "{\"model\":\"glm-5.4\",\"request_count\":40}");
    }

    private static String charged(String from) {
        return hour(from, 40, "{\"model\":\"glm-5.4\",\"request_count\":40,\"usage_usd\":0.61}");
    }

    private static String idle(String from) {
        return hour(from, 0, "");
    }

    private static String hour(String from, int requests, String groups) {
        var start = Instant.parse(from);
        return "{\"from\":\"%s\",\"until\":\"%s\",\"request_count\":%d,\"groups\":[%s]}"
                .formatted(start, start.plus(Duration.ofHours(1)), requests, groups);
    }

    /** The router's read, synchronously: {@code current()} refreshes on a virtual thread the canned transport cannot reach. */
    private SubscriptionUsage.Snapshot readRouterAt(Instant at, OkHttpClient client) {
        return AppClock.callWith(Clock.fixed(at, ZoneOffset.UTC),
                () -> HttpFactories.callWith(client, () -> SubscriptionUsage.fresh(ollamaCloud())));
    }

    private SubscriptionUsage.Snapshot weekAt(Instant at, OkHttpClient client) {
        return rangeAt(Range.WEEK, at, client);
    }

    private SubscriptionUsage.Snapshot rangeAt(Range range, Instant at, OkHttpClient client) {
        return AppClock.callWith(Clock.fixed(at, ZoneOffset.UTC),
                () -> HttpFactories.callWith(client, () -> SubscriptionUsage.history(ollamaCloud(), range)));
    }

    private static long balanceReads(List<String> seen) {
        return seen.stream().filter(BALANCE::equals).count();
    }

    /** {@code noteFailure} acts on a usage source only for a provider the registry knows is on ollama.com. */
    private void registerOnOllamaCom() {
        ConfigService.set("provider." + provider + ".baseUrl", "https://ollama.com/v1");
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models", "[{\"id\":\"kimi-k3\"},{\"id\":\"glm-5.3\"}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(provider), "registered, or the test would pass without a usage source");
    }

    private void unregister() {
        for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
            ConfigService.delete("provider." + provider + suffix);
        }
        ProviderRegistry.refresh();
    }

    @Test
    void aProviderWithNoKeyAnswersNoHistoryWithAWarning() {
        var events = EventLogger.captureForTest(() -> assertNull(SubscriptionUsage.history(provider, Range.DAY)));
        assertTrue(events.stream().anyMatch(e -> "WARN".equals(e.level()) && e.message().contains("no API key")),
                events::toString);
    }

    @Test
    void theAuthorizationValueNeverReachesTheLog() {
        var key = "fake-ollama-key-" + UUID.randomUUID();
        var config = new ProviderConfig(provider, "https://ollama.com/v1", key, List.of());
        var clients = List.of(
                routed(Map.of("/api/balance", new Reply(429, "{\"error\":\"slow down " + key + "\"}", key)),
                        new CopyOnWriteArrayList<>()),
                canned(401, "{\"error\":\"bad token Bearer " + key + "\"}", new CopyOnWriteArrayList<>()),
                canned(500, "upstream echoed " + key, new CopyOnWriteArrayList<>()),
                canned(200, "{\"echo\":\"" + key + "\"}", new CopyOnWriteArrayList<>()),
                throwing(new IOException("connection reset while sending " + key)),
                throwing(new SocketTimeoutException("timeout after Authorization: Bearer " + key)));
        for (var client : clients) {
            SubscriptionUsage.clearForTest(provider);
            var events = EventLogger.captureForTest(() -> {
                HttpFactories.callWith(client, () -> SubscriptionUsage.refreshNow(config));
                HttpFactories.callWith(client, () -> SubscriptionUsage.history(config, Range.DAY));
            });
            assertFalse(events.isEmpty(), "each failure is logged");
            for (var e : events) {
                assertFalse(e.message().contains(key), () -> "the key reached the log: " + e.message());
                assertFalse(Objects.toString(e.details()).contains(key), () -> "the key reached the log: " + e.details());
            }
        }
    }

    @Test
    void exhaustedCreditBenchesAProviderWithoutAUsageSourceForAWhile() {
        SubscriptionUsage.noteFailure(quotaFailure(provider, "m1", Remedy.QUOTA_EXHAUSTED));
        assertTrue(SubscriptionUsage.isMarkedUnavailable(provider, "m1"));
        assertTrue(SubscriptionUsage.isMarkedUnavailable(provider, "another-model"),
                "without a usage API the whole account is presumed out of credit");

        var later = Clock.fixed(AppClock.now().plus(Duration.ofMinutes(16)), ZoneOffset.UTC);
        assertFalse(AppClock.callWith(later, () -> SubscriptionUsage.isMarkedUnavailable(provider, "m1")),
                "the bench lifts once the cooldown passes");
    }

    @Test
    void onAnOllamaHostOnlyTheRefusedModelIsBenched() {
        ConfigService.set("provider." + provider + ".baseUrl", "https://ollama.com/v1");
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models", "[{\"id\":\"kimi-k3\"},{\"id\":\"glm-5.3\"}]");
        try {
            for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) ProviderRegistry.refresh();
            SubscriptionUsage.noteFailure(quotaFailure(provider, "kimi-k3", Remedy.QUOTA_EXHAUSTED));
            assertTrue(SubscriptionUsage.isMarkedUnavailable(provider, "kimi-k3"));
            assertFalse(SubscriptionUsage.isMarkedUnavailable(provider, "glm-5.3"),
                    "Ollama refuses a model its plan tier excludes while the plan itself has headroom");
        } finally {
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + provider + suffix);
            }
        }
    }

    @Test
    void failuresThatSayNothingAboutCreditBenchNothing() {
        SubscriptionUsage.noteFailure(quotaFailure(provider, "m1", Remedy.RATE_LIMITED));
        SubscriptionUsage.noteFailure(quotaFailure(provider, "m1", Remedy.MODEL_NOT_FOUND));
        SubscriptionUsage.noteFailure(new LlmException("no failure record"));
        SubscriptionUsage.noteFailure(new IllegalStateException("not an LLM failure"));
        assertFalse(SubscriptionUsage.isMarkedUnavailable(provider, "m1"));
    }

    private static LlmException quotaFailure(String provider, String model, Remedy remedy) {
        return new LlmException.ClientError("HTTP 402 from " + provider,
                new Failure(remedy, provider, model, null, null));
    }

    /** {@code retryAfter} null sends no {@code Retry-After} header. */
    private record Reply(int code, String body, @Nullable String retryAfter) {

        static Reply ok(String body) {
            return new Reply(200, body, null);
        }
    }

    /**
     * Answers each path, {@code /api/balance} or {@code /api/usage}, with its reply and any other with a 404,
     * recording each request's URL and Authorization header.
     */
    private static OkHttpClient routed(Map<String, Reply> byPath, List<String> seen) {
        Interceptor routed = chain -> {
            seen.add(chain.request().url() + " " + chain.request().header("Authorization"));
            var reply = byPath.getOrDefault(chain.request().url().encodedPath(), new Reply(404, "not found", null));
            var response = new Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(reply.code())
                    .message("routed")
                    .body(ResponseBody.create(reply.body(), null));
            if (reply.retryAfter() != null) response.header("Retry-After", reply.retryAfter());
            return response.build();
        };
        return new OkHttpClient.Builder().addInterceptor(routed).build();
    }

    private static OkHttpClient routed(String balance, String usage, List<String> seen) {
        return routed(Map.of("/api/balance", Reply.ok(balance), "/api/usage", Reply.ok(usage)), seen);
    }

    /** Fails every call with {@code failure}, as a timeout or a dropped connection does. */
    private static OkHttpClient throwing(IOException failure) {
        Interceptor fail = _ -> {
            throw failure;
        };
        return new OkHttpClient.Builder().addInterceptor(fail).build();
    }

    /** Answers every call with {@code code}/{@code body}, recording each request's URL and Authorization header. */
    private static OkHttpClient canned(int code, String body, List<String> seen) {
        Interceptor canned = chain -> {
            seen.add(chain.request().url() + " " + chain.request().header("Authorization"));
            return new Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("canned")
                    .body(ResponseBody.create(body, null))
                    .build();
        };
        return new OkHttpClient.Builder().addInterceptor(canned).build();
    }
}
