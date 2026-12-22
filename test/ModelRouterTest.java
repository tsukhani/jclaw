import llm.LlmResilience;
import llm.ProviderRegistry;
import llm.ReportedWindows;
import llm.routing.ModelRouter;
import llm.routing.ModelRouter.RouteRequest;
import llm.routing.RouteDecision;
import llm.routing.RouteDecision.Target;
import llm.routing.RouterPolicy;
import llm.routing.RouterPolicy.Candidate;
import llm.routing.SubscriptionUsage;
import llm.routing.SubscriptionUsage.Credit;
import llm.routing.SubscriptionUsage.Snapshot;
import llm.routing.TaskClass;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import utils.AppClock;
import utils.CircuitBreakers;
import utils.LlmErrorTemplates.Failure;
import utils.LlmErrorTemplates.Remedy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * JCLAW-1222: how the router chooses among the operator's models; JF-1355: a credit plan's used included credit
 * feeds the budget guard. Each test mints its own provider names — the registry, the usage cache and the breaker
 * registry are all process-global and keep what earlier tests left — and passes its policy explicitly rather than
 * writing router keys.
 */
class ModelRouterTest extends UnitTest {

    private static final String CHAT = "hello, how are you today";
    private static final String REASONING = "Prove that there are infinitely many primes";

    private String sub;
    private String sub2;
    private String perToken;
    private final List<String> minted = new ArrayList<>();

    @BeforeEach
    void seedProviders() {
        var id = UUID.randomUUID().toString().substring(0, 8);
        sub = provider("mr-sub-" + id, true,
                model("light", 100_000, false), model("heavy", 100_000, false), model("small-window", 1_000, false),
                model("eyes", 100_000, true));
        sub2 = provider("mr-sub2-" + id, true, model("light", 100_000, false));
        perToken = provider("mr-pt-" + id, false, model("light", 100_000, false), model("heavy", 100_000, false));
        // refresh() returns at once while another thread's refresh runs, and that one may predate these writes.
        AwaitFixture.await().untilAsserted(() -> {
            ProviderRegistry.refresh();
            minted.forEach(n -> assertNotNull(ProviderRegistry.get(n), "test precondition: " + n + " must register"));
        });
    }

    @AfterEach
    void cleanUp() {
        for (var name : minted) {
            SubscriptionUsage.clearForTest(name);
            ReportedWindows.forget(name);
            CircuitBreakers.remove(LlmResilience.breakerName(name));
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models", ".paymentModality"}) {
                ConfigService.delete("provider." + name + suffix);
            }
        }
    }

    private String provider(String name, boolean subscription, String... models) {
        ConfigService.set("provider." + name + ".baseUrl", "http://127.0.0.1:1/v1");
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
        ConfigService.set("provider." + name + ".models", "[" + String.join(",", models) + "]");
        if (subscription) ConfigService.set("provider." + name + ".paymentModality", "SUBSCRIPTION");
        minted.add(name);
        return name;
    }

    private static String model(String id, int contextWindow, boolean vision) {
        return "{\"id\":\"%s\",\"name\":\"%s\",\"contextWindow\":%d,\"supportsVision\":%s,\"supportsThinking\":true,\"thinkingLevels\":[\"high\",\"low\"]}"
                .formatted(id, id, contextWindow, vision);
    }

    private static RouterPolicy policy(Map<TaskClass, List<Candidate>> classes) {
        return new RouterPolicy(classes, 0.75, 0.95);
    }

    /** The same policy with the prepaid-first preference turned off (JCLAW-1222 follow-up). */
    private static RouterPolicy inListOrder(Map<TaskClass, List<Candidate>> classes) {
        return new RouterPolicy(classes, 0.75, 0.95, null, RouterPolicy.DEFAULT_CLASSIFIER_TIMEOUT_SECONDS, false);
    }

    private static RouteRequest request(String message) {
        return new RouteRequest(message, null, null, 0, 0, false, false, true);
    }

    private static RouteDecision route(RouteRequest request, RouterPolicy policy) {
        var decision = ModelRouter.route(request, policy);
        assertNotNull(decision, "the policy lists resolvable models, so a route must exist");
        return decision;
    }

    @Test
    void prepaidModelsServeBeforePerTokenOnesWhateverTheListedOrder() {
        var p = policy(Map.of(TaskClass.CHAT, List.of(new Candidate(perToken, "light"), new Candidate(sub, "light"))));
        var d = route(request(CHAT), p);
        assertEquals(TaskClass.CHAT, d.taskClass());
        assertEquals(new Target(sub, "light"), d.primary());
        assertEquals(new Target(perToken, "light"), d.fallback(), "the per-token model is kept as the fallback");
    }

    @Test
    void aHeavyClassUsesItsOwnListWhileTheBudgetAllows() {
        SubscriptionUsage.putSnapshotForTest(sub, Map.of("weekly", 0.5));
        var p = policy(Map.of(
                TaskClass.CHAT, List.of(new Candidate(sub, "light")),
                TaskClass.REASONING, List.of(new Candidate(sub, "heavy"))));
        var d = route(request(REASONING), p);
        assertEquals(TaskClass.REASONING, d.taskClass());
        assertEquals(new Target(sub, "heavy"), d.primary());
        assertFalse(d.downshifted());
    }

    @Test
    void withoutQuotaWindowsAPrepaidProviderIsNeitherDownshiftedNorSkipped() {
        SubscriptionUsage.putSnapshotForTest(sub, Map.of());
        var p = policy(Map.of(
                TaskClass.CHAT, List.of(new Candidate(sub, "light")),
                TaskClass.REASONING, List.of(new Candidate(sub, "heavy"), new Candidate(perToken, "heavy"))));
        var d = route(request(REASONING), p);
        assertEquals(new Target(sub, "heavy"), d.primary(), "a read without windows leaves the guard off");
        assertFalse(d.downshifted());
        assertTrue(d.skipped().stream().noneMatch(s -> s.startsWith(sub + "/")), "skipped: " + d.skipped());
    }

    @Test
    void pastTheDownshiftThresholdAHeavyClassDropsToTheLightSubscriptionModel() {
        SubscriptionUsage.putSnapshotForTest(sub, Map.of("session", 0.1, "weekly", 0.8));
        var p = policy(Map.of(
                TaskClass.CHAT, List.of(new Candidate(sub, "light")),
                TaskClass.REASONING, List.of(new Candidate(sub, "heavy"), new Candidate(perToken, "heavy"))));
        var d = route(request(REASONING), p);
        assertEquals(new Target(sub, "light"), d.primary(),
                "a lighter subscribed model beats paying per token for the heavy one");
        assertTrue(d.downshifted());
        assertEquals(new Target(perToken, "heavy"), d.fallback());
        assertTrue(d.skipped().stream().anyMatch(s -> s.contains("weekly 80% ≥ downshift 75%")), "skipped: " + d.skipped());
        assertTrue(d.reason().contains("downshifted by budget"));
    }

    @Test
    void theChatClassNeverDownshiftsButAnExhaustedProviderIsSkippedForEveryClass() {
        SubscriptionUsage.putSnapshotForTest(sub, Map.of("weekly", 0.8));
        var chatOnly = policy(Map.of(TaskClass.CHAT, List.of(new Candidate(sub, "light"), new Candidate(perToken, "light"))));
        assertEquals(new Target(sub, "light"), route(request(CHAT), chatOnly).primary());

        SubscriptionUsage.putSnapshotForTest(sub, Map.of("weekly", 0.97));
        var d = route(request(CHAT), chatOnly);
        assertEquals(new Target(perToken, "light"), d.primary(), "per-token is the fallback once the plan is spent");
        assertNull(d.fallback());
    }

    /** A reading with {@code windows} beside {@code includedUsd} of included credit left of a $100 allowance. */
    private static Snapshot creditReading(Map<String, Double> windows, double includedUsd) {
        return new Snapshot(windows, Map.of(), new Credit(includedUsd, 100.0, null, null, 0.0), null, AppClock.now());
    }

    @Test
    void onACreditPlanAHeavyClassKeepsItsModelJustBelowDownshiftAndMovesToChatAtIt() {
        var p = policy(Map.of(
                TaskClass.CHAT, List.of(new Candidate(sub, "light")),
                TaskClass.REASONING, List.of(new Candidate(sub, "heavy"), new Candidate(perToken, "heavy"))));

        SubscriptionUsage.putSnapshotForTest(sub, creditReading(Map.of(), 25.01));
        var below = route(request(REASONING), p);
        assertEquals(new Target(sub, "heavy"), below.primary());
        assertFalse(below.downshifted());
        assertEquals(List.of(), below.skipped());

        SubscriptionUsage.putSnapshotForTest(sub, creditReading(Map.of(), 25));
        var at = route(request(REASONING), p);
        assertEquals(new Target(sub, "light"), at.primary());
        assertTrue(at.downshifted());
        assertEquals(new Target(perToken, "heavy"), at.fallback());
        assertEquals(List.of(sub + "/heavy: credit 75% used ≥ downshift 75%"), at.skipped());
    }

    @Test
    void onACreditPlanEveryClassKeepsTheProviderJustBelowExhaustedAndSkipsItAtIt() {
        var chatOnly = policy(Map.of(TaskClass.CHAT, List.of(new Candidate(sub, "light"), new Candidate(perToken, "light"))));
        var reasoning = policy(Map.of(
                TaskClass.CHAT, List.of(new Candidate(sub, "light")),
                TaskClass.REASONING, List.of(new Candidate(sub, "heavy"), new Candidate(perToken, "heavy"))));

        SubscriptionUsage.putSnapshotForTest(sub, creditReading(Map.of(), 5.01));
        assertEquals(new Target(sub, "light"), route(request(CHAT), chatOnly).primary());
        assertEquals(new Target(sub, "light"), route(request(REASONING), reasoning).primary(),
                "below exhausted a heavier class still has the provider's chat model");

        SubscriptionUsage.putSnapshotForTest(sub, creditReading(Map.of(), 5));
        var chat = route(request(CHAT), chatOnly);
        assertEquals(new Target(perToken, "light"), chat.primary());
        assertEquals(List.of(sub + "/light: credit 95% used ≥ exhausted 95%"), chat.skipped());
        var heavy = route(request(REASONING), reasoning);
        assertEquals(new Target(perToken, "heavy"), heavy.primary());
        assertNull(heavy.fallback());
        assertEquals(List.of(sub + "/heavy: credit 95% used ≥ exhausted 95%"), heavy.skipped());
    }

    @Test
    void theSkippedReasonNamesWhicheverOfTheCreditAndTheFullestWindowDecides() {
        var p = policy(Map.of(
                TaskClass.CHAT, List.of(new Candidate(sub, "light")),
                TaskClass.REASONING, List.of(new Candidate(sub, "heavy"))));
        SubscriptionUsage.putSnapshotForTest(sub, creditReading(Map.of("weekly", 0.5), 20));
        assertEquals(List.of(sub + "/heavy: credit 80% used ≥ downshift 75%"), route(request(REASONING), p).skipped());

        SubscriptionUsage.putSnapshotForTest(sub, creditReading(Map.of("weekly", 0.8), 70));
        assertEquals(List.of(sub + "/heavy: weekly 80% ≥ downshift 75%"), route(request(REASONING), p).skipped());

        SubscriptionUsage.putSnapshotForTest(sub, creditReading(Map.of("weekly", 0.8), 20));
        assertEquals(List.of(sub + "/heavy: weekly 80% ≥ downshift 75%"), route(request(REASONING), p).skipped(),
                "at a tie the window is named");
    }

    @Test
    void aProviderBenchedForCreditIsSkipped() {
        SubscriptionUsage.noteFailure(new llm.LlmProvider.LlmException.ClientError("HTTP 402",
                new utils.LlmErrorTemplates.Failure(utils.LlmErrorTemplates.Remedy.QUOTA_EXHAUSTED, sub, "light", null, null)));
        var p = policy(Map.of(TaskClass.CHAT, List.of(new Candidate(sub, "light"), new Candidate(sub2, "light"))));
        var d = route(request(CHAT), p);
        assertEquals(new Target(sub2, "light"), d.primary());
        assertTrue(d.skipped().contains(sub + "/light: out of credit"), "skipped: " + d.skipped());
    }

    @Test
    void aBreakerInItsCooldownIsSkippedButNotForever() {
        LlmResilience.breakerFor(sub).trip();
        var p = policy(Map.of(TaskClass.CHAT, List.of(new Candidate(sub, "light"), new Candidate(sub2, "light"))));
        var d = route(request(CHAT), p);
        assertEquals(new Target(sub2, "light"), d.primary());
        assertTrue(d.skipped().contains(sub + "/light: circuit breaker open"), "skipped: " + d.skipped());

        LlmResilience.breakerFor(sub).reset();
        assertEquals(new Target(sub, "light"), route(request(CHAT), p).primary());
    }

    @Test
    void aPromptTooBigForAWindowPrefersOneThatFits() {
        var p = policy(Map.of(TaskClass.CHAT, List.of(new Candidate(sub, "small-window"), new Candidate(sub, "light"))));
        var big = new RouteRequest(CHAT, null, null, 0, 5_000, false, false, true);
        assertEquals(new Target(sub, "light"), route(big, p).primary());
        var small = new RouteRequest(CHAT, null, null, 0, 100, false, false, true);
        assertEquals(new Target(sub, "small-window"), route(small, p).primary());
    }

    @Test
    void aPromptPastTheWindowItsProviderReportedPrefersAModelThatHoldsIt() {
        ReportedWindows.learn(new Failure(Remedy.CONTEXT_WINDOW_EXCEEDED, sub, "light", null, 100_000, 4_000, null));
        var p = policy(Map.of(TaskClass.CHAT, List.of(new Candidate(sub, "light"), new Candidate(sub2, "light"))));

        // 90% of the 4,000 reported: 3,600 tokens fit, 3,601 do not.
        var over = route(new RouteRequest(CHAT, null, null, 0, 3_601, false, false, true), p);
        assertEquals(new Target(sub2, "light"), over.primary());
        assertTrue(over.skipped().contains(sub + "/light: context window too small"), "skipped: " + over.skipped());
        assertEquals(new Target(sub, "light"),
                route(new RouteRequest(CHAT, null, null, 0, 3_600, false, false, true), p).primary());
    }

    @Test
    void aCountKeptWithTheReportedWindowLeavesTheFitInTheProvidersOwnTokens() {
        ReportedWindows.learn(new Failure(Remedy.CONTEXT_WINDOW_EXCEEDED, sub, "light", null, 100_000, 4_000, null));
        // The slot counted twice the estimate's tokens. The router's prompt size is the last reply's own count
        // (TurnRouting.routeRequest), already in the provider's tokens, so the count converts nothing here.
        ReportedWindows.counted(sub, "light", 1_000, 2_000, 1.0);
        var p = policy(Map.of(TaskClass.CHAT, List.of(new Candidate(sub, "light"), new Candidate(sub2, "light"))));

        assertEquals(new Target(sub, "light"),
                route(new RouteRequest(CHAT, null, null, 0, 3_600, false, false, true), p).primary());
        assertEquals(new Target(sub2, "light"),
                route(new RouteRequest(CHAT, null, null, 0, 3_601, false, false, true), p).primary());
    }

    @Test
    void anImageTurnPrefersAModelThatSeesButFallsBackWhenNoneDoes() {
        var withEyes = policy(Map.of(TaskClass.CHAT, List.of(new Candidate(sub, "light"), new Candidate(sub, "eyes"))));
        var imageTurn = new RouteRequest(CHAT, null, null, 0, 0, true, false, true);
        assertEquals(new Target(sub, "eyes"), route(imageTurn, withEyes).primary());

        var blind = policy(Map.of(TaskClass.CHAT, List.of(new Candidate(sub, "light"))));
        assertEquals(new Target(sub, "light"), route(imageTurn, blind).primary(),
                "a preference never empties the list: the caption path covers a blind model");
    }

    @Test
    void theModelThePreviousTurnLandedOnIsKeptForTheSameClass() {
        var p = policy(Map.of(TaskClass.CHAT, List.of(new Candidate(sub, "light"), new Candidate(sub2, "light"))));
        var followOn = new RouteRequest(CHAT, TaskClass.CHAT, new Target(sub2, "light"), 0, 0, false, false, true);
        var d = route(followOn, p);
        assertEquals(new Target(sub2, "light"), d.primary());
        assertTrue(d.sticky());

        var otherClass = new RouteRequest(CHAT, TaskClass.REASONING, new Target(sub2, "light"), 0, 0, false, false, true);
        assertEquals(new Target(sub, "light"), route(otherClass, p).primary(), "stickiness is per class");
    }

    @Test
    void withThePrepaidPreferenceOffTheOperatorsOrderStands() {
        var classes = Map.of(TaskClass.CHAT, List.of(new Candidate(perToken, "light"), new Candidate(sub, "light")));
        assertEquals(new Target(sub, "light"), route(request(CHAT), policy(classes)).primary(),
                "on by default, a prepaid model is tried first whatever the order");

        var d = route(request(CHAT), inListOrder(classes));
        assertEquals(new Target(perToken, "light"), d.primary(),
                "off, an operator who ranked a per-token model first gets it");
        assertEquals(new Target(sub, "light"), d.fallback());
    }

    @Test
    void withThePreferenceOffStickinessKeepsThePreviousModelWhateverItsBilling() {
        var classes = Map.of(TaskClass.CHAT, List.of(new Candidate(sub, "light"), new Candidate(perToken, "light")));
        var followOn = new RouteRequest(CHAT, TaskClass.CHAT, new Target(perToken, "light"), 0, 0, false, false, true);
        var d = route(followOn, inListOrder(classes));
        assertEquals(new Target(perToken, "light"), d.primary());
        assertTrue(d.sticky());
    }

    @Test
    void stickinessNeverLiftsAPerTokenModelAheadOfAPrepaidOne() {
        var p = policy(Map.of(TaskClass.CHAT, List.of(new Candidate(sub, "light"), new Candidate(perToken, "light"))));
        var followOn = new RouteRequest(CHAT, TaskClass.CHAT, new Target(perToken, "light"), 0, 0, false, false, true);
        var d = route(followOn, p);
        assertEquals(new Target(sub, "light"), d.primary());
        assertFalse(d.sticky());
    }

    @Test
    void whenEveryCandidateIsFilteredOutTheFiltersAreRelaxedRatherThanFailTheTurn() {
        SubscriptionUsage.putSnapshotForTest(sub, Map.of("weekly", 0.99));
        var p = policy(Map.of(TaskClass.CHAT, List.of(new Candidate(sub, "light"))));
        var d = route(request(CHAT), p);
        assertEquals(new Target(sub, "light"), d.primary());
        assertTrue(d.relaxed());
    }

    @Test
    void unresolvableCandidatesAreSkippedWithTheirReason() {
        var p = policy(Map.of(TaskClass.CHAT, List.of(
                new Candidate("mr-missing-" + UUID.randomUUID(), "x"), new Candidate(sub, "no-such-model"),
                new Candidate(sub, "light"))));
        var d = route(request(CHAT), p);
        assertEquals(new Target(sub, "light"), d.primary());
        assertTrue(d.skipped().stream().anyMatch(s -> s.endsWith("provider not configured")), "skipped: " + d.skipped());
        assertTrue(d.skipped().contains(sub + "/no-such-model: model not registered"), "skipped: " + d.skipped());
    }

    @Test
    void nothingResolvableMeansNoRoute() {
        var p = policy(Map.of(TaskClass.CHAT, List.of(new Candidate("mr-missing-" + UUID.randomUUID(), "x"))));
        assertNull(ModelRouter.route(request(CHAT), p));
        assertNull(ModelRouter.route(request(CHAT), policy(Map.of())), "an unconfigured router routes nothing");
    }

    @Test
    void theCatalogEntryAdvertisesTheUnionOfItsModels() {
        var p = policy(Map.of(
                TaskClass.CHAT, List.of(new Candidate(sub, "small-window")),
                TaskClass.CODING, List.of(new Candidate(sub, "eyes"))));
        var model = ModelRouter.catalogModel(p);
        assertEquals("auto", model.id());
        assertEquals(100_000, model.contextWindow());
        assertTrue(model.supportsVision(), "one listed model sees, so an image turn can be steered to it");
        assertTrue(model.toolCallingSupported());
        assertEquals(List.of("low", "high"), model.thinkingLevels(), "levels in ladder order, not listing order");
    }

    @Test
    void isPrepaidCoversSubscriptionsButNotPerTokenProviders() {
        assertTrue(ModelRouter.isPrepaid(ProviderRegistry.get(sub).config()));
        assertFalse(ModelRouter.isPrepaid(ProviderRegistry.get(perToken).config()));
    }
}
