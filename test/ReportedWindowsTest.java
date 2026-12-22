import agents.ContextWindowManager;
import agents.ModelResolver;
import agents.SummaryModels;
import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ProviderConfig;
import llm.OpenAiProvider;
import llm.ReportedWindows;
import llm.TokenUsageEstimator;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import services.ConfigService;
import services.EventLogger;
import services.ProviderModelLists;
import services.SessionCompactor;
import utils.LlmErrorTemplates.Failure;
import utils.LlmErrorTemplates.Remedy;

import java.util.ArrayList;
import java.util.List;

/**
 * The window a provider reported when it refused a request as longer than its context (JF-1275): kept per provider and
 * model, and read in place of the catalog's where it is the smaller.
 */
class ReportedWindowsTest extends TransactionalUnitTest {

    private static final String MODEL = "slot-model";
    private static final int CATALOG = 100_000;
    private static final int REPORTED = 32_089;

    private final List<String> providers = new ArrayList<>();

    @AfterEach
    void forget() {
        providers.forEach(ReportedWindows::forget);
    }

    @Test
    void aWindowReportedBelowTheCatalogsTakesItsPlace() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);

        assertEquals(listed(CATALOG).withContextWindow(REPORTED), ReportedWindows.applyTo(provider, listed(CATALOG)));
    }

    @Test
    void aWindowReportedOneBelowTheCatalogsTakesItsPlace() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);

        assertEquals(REPORTED, ReportedWindows.applyTo(provider, listed(REPORTED + 1)).contextWindow());
    }

    @Test
    void aWindowReportedEqualToTheCatalogsLeavesTheModelAsListed() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);
        var model = listed(REPORTED);

        assertSame(model, ReportedWindows.applyTo(provider, model));
    }

    @Test
    void aWindowReportedAboveTheCatalogsLeavesTheModelAsListed() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);
        var model = listed(REPORTED - 1);

        assertSame(model, ReportedWindows.applyTo(provider, model));
    }

    @Test
    void aModelTheCatalogGivesNoWindowTakesTheReportedOne() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);

        assertEquals(REPORTED, ReportedWindows.applyTo(provider, listed(0)).contextWindow());
    }

    @Test
    void aModelNoProviderReportedAWindowForKeepsItsOwn() {
        var model = listed(CATALOG);

        assertNull(ReportedWindows.of(provider(), MODEL));
        assertSame(model, ReportedWindows.applyTo(provider(), model));
    }

    @Test
    void aModelTheProviderDoesNotListStaysUnlisted() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);

        assertNull(ReportedWindows.applyTo(provider, null));
    }

    @Test
    void aWindowIsKeptForTheProviderAndModelThatReportedItAlone() {
        var provider = provider();
        var other = provider();
        learn(provider, MODEL, REPORTED);

        assertEquals(CATALOG, ReportedWindows.applyTo(other, listed(CATALOG)).contextWindow(),
                "the same model on another provider keeps its catalog window");
        var sibling = new ModelInfo("sibling-model", "Sibling", CATALOG, 4096, false);
        assertSame(sibling, ReportedWindows.applyTo(provider, sibling),
                "another model on the same provider keeps its catalog window");
    }

    @Test
    void theLatestReportReplacesAnEarlierOne() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);
        learn(provider, MODEL, 2 * REPORTED);

        assertEquals(2 * REPORTED, ReportedWindows.of(provider, MODEL));
    }

    @Test
    void aRefusalReportingNoWindowTeachesNothing() {
        var provider = provider();

        ReportedWindows.learn(new Failure(Remedy.CONTEXT_WINDOW_EXCEEDED, provider, MODEL, null, CATALOG));

        assertNull(ReportedWindows.of(provider, MODEL));
    }

    @Test
    void aReportOfNoTokensTeachesNothing() {
        var provider = provider();
        learn(provider, MODEL, 0);

        assertNull(ReportedWindows.of(provider, MODEL));
        var model = listed(CATALOG);
        assertSame(model, ReportedWindows.applyTo(provider, model));
    }

    @Test
    void theRefusalsCountConvertsTheWindowIntoTheEstimatesTokens() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);

        ReportedWindows.counted(provider, MODEL, 3_000, 2_000, 1.4);

        assertEquals(1.5, ReportedWindows.estimatePerToken(provider, MODEL, 1.4));
    }

    @Test
    void aCountScalesWithTheSafetyMultiplierAnEstimateIsMadeWith() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);
        ReportedWindows.counted(provider, MODEL, 3_000, 2_000, 2.0);

        assertEquals(1.5, ReportedWindows.estimatePerToken(provider, MODEL, 2.0), "the multiplier the count was made with");
        assertEquals(0.75, ReportedWindows.estimatePerToken(provider, MODEL, 1.0),
                "a multiplier calibrated down since: the same text is estimated at half the tokens");
        assertEquals(1.875, ReportedWindows.estimatePerToken(provider, MODEL, 2.5), "and one calibrated up");
    }

    @Test
    void aCountWithNoPositiveMultiplierIsIgnored() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);

        ReportedWindows.counted(provider, MODEL, 3_000, 2_000, 0.0);
        ReportedWindows.counted(provider, MODEL, 3_000, 2_000, Double.NaN);

        assertEquals(1.0, ReportedWindows.estimatePerToken(provider, MODEL, 1.4));
    }

    @Test
    void aModelWithNoCountTakesItsWindowAsItIs() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);

        assertEquals(1.0, ReportedWindows.estimatePerToken(provider, MODEL, 1.4));
        assertEquals(1.0, ReportedWindows.estimatePerToken(provider(), MODEL, 1.4), "nor one that reported no window");
    }

    @Test
    void aCountForAModelThatReportedNoWindowIsNotKept() {
        var provider = provider();

        ReportedWindows.counted(provider, MODEL, 3_000, 2_000, 1.4);
        learn(provider, MODEL, REPORTED);

        assertEquals(1.0, ReportedWindows.estimatePerToken(provider, MODEL, 1.4));
    }

    @Test
    void aCountOfNoTokensOnEitherSideIsIgnored() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);
        ReportedWindows.counted(provider, MODEL, 1, 1, 1.4);

        ReportedWindows.counted(provider, MODEL, 0, 2_000, 1.4);
        ReportedWindows.counted(provider, MODEL, 3_000, 0, 1.4);

        assertEquals(1.0, ReportedWindows.estimatePerToken(provider, MODEL, 1.4), "the count of one token each is kept");
    }

    @Test
    void aLaterReportKeepsTheCountAndALaterCountReplacesIt() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);
        ReportedWindows.counted(provider, MODEL, 3_000, 2_000, 1.4);

        learn(provider, MODEL, 2 * REPORTED);
        assertEquals(1.5, ReportedWindows.estimatePerToken(provider, MODEL, 1.4));

        ReportedWindows.counted(provider, MODEL, 1_000, 2_000, 1.4);
        assertEquals(0.5, ReportedWindows.estimatePerToken(provider, MODEL, 1.4));
        assertEquals(2 * REPORTED, ReportedWindows.of(provider, MODEL));
    }

    @Test
    void savingAProvidersBaseUrlForgetsTheWindowsItReportedAndNoOtherProvidersOnes() {
        var provider = provider();
        var other = provider();
        learn(provider, MODEL, REPORTED);
        learn(other, MODEL, REPORTED);

        try {
            assertNull(ConfigService.setWithSideEffects("provider." + provider + ".baseUrl", "http://127.0.0.1:2/v1"));

            assertNull(ReportedWindows.of(provider, MODEL));
            assertEquals(REPORTED, ReportedWindows.of(other, MODEL));
        } finally {
            ConfigService.delete("provider." + provider + ".baseUrl");
        }
    }

    @Test
    void savingAProvidersBaseUrlUnchangedForgetsTheWindowsItReported() {
        var provider = provider();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:2/v1");
        learn(provider, MODEL, REPORTED);

        try {
            assertNull(ConfigService.setWithSideEffects("provider." + provider + ".baseUrl", "http://127.0.0.1:2/v1"));

            assertNull(ReportedWindows.of(provider, MODEL), "the user guide's step after raising the server's context");
        } finally {
            ConfigService.delete("provider." + provider + ".baseUrl");
        }
    }

    @Test
    void deletingAProvidersBaseUrlForgetsTheWindowsItReported() {
        var provider = provider();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:2/v1");
        learn(provider, MODEL, REPORTED);

        ConfigService.deleteWithSideEffects("provider." + provider + ".baseUrl");

        assertNull(ReportedWindows.of(provider, MODEL));
    }

    @Test
    void savingOneOfAProvidersModelsForgetsTheWindowsItReported() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);

        try {
            var written = ProviderModelLists.update(provider, models -> models.size());

            assertNull(written.rejection());
            assertNull(ReportedWindows.of(provider, MODEL));
        } finally {
            ConfigService.delete(ProviderModelLists.key(provider));
        }
    }

    @Test
    void aModelListWrittenOutsideSettingsKeepsTheWindowsItsProviderReported() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);

        try {
            // As a price refresh writes it.
            assertNull(ConfigService.setWithSideEffects(ProviderModelLists.key(provider), "[]"));

            assertEquals(REPORTED, ReportedWindows.of(provider, MODEL));
        } finally {
            ConfigService.delete(ProviderModelLists.key(provider));
        }
    }

    @Test
    void aRefusalNamingNoModelTeachesNothing() {
        var provider = provider();

        ReportedWindows.learn(new Failure(Remedy.CONTEXT_WINDOW_EXCEEDED, provider, null, null, null, REPORTED, null));

        assertNull(ReportedWindows.of(provider, MODEL));
    }

    @Test
    void aNewWindowIsLoggedOnceAndTheSameOneAgainNotAtAll() {
        var provider = provider();

        var logged = EventLogger.captureForTest(() -> {
            learn(provider, MODEL, REPORTED);
            learn(provider, MODEL, REPORTED);
        });

        assertEquals(List.of(provider + " / " + MODEL + " reported a context window of 32,089 tokens; until JClaw "
                        + "restarts or the provider's models or base URL are saved, requests built for it are fitted "
                        + "to that window when it is below the one in Settings → Providers"),
                logged.stream().filter(e -> "llm".equals(e.category())).map(EventLogger.Captured::message).toList());
    }

    @Test
    void theTurnsModelCarriesTheReportedWindow() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);

        var model = ModelResolver.resolveModelInfo(agent(), new Conversation(), llm(provider)).orElseThrow();

        assertEquals(REPORTED, model.contextWindow());
        assertEquals(SessionCompactor.windowBudget(listed(REPORTED)), SessionCompactor.windowBudget(model),
                "compaction budgets the turn's model as it would a catalog window of that size");
    }

    @Test
    void aSummaryModelCarriesTheReportedWindow() {
        var provider = provider();
        learn(provider, MODEL, REPORTED);

        var model = new SummaryModels.Choice(llm(provider), MODEL).info();

        assertNotNull(model);
        assertEquals(REPORTED, model.contextWindow());
        assertEquals(SessionCompactor.summaryCallTokens(listed(REPORTED)), SessionCompactor.summaryCallTokens(model),
                "a summary call is sized to the reported window");
    }

    @Test
    void aSummaryModelNoWindowWasReportedForKeepsItsCatalogWindow() {
        var model = new SummaryModels.Choice(llm(provider()), MODEL).info();

        assertNotNull(model);
        assertEquals(CATALOG, model.contextWindow());
    }

    @Test
    void theOwnModelTakesASummaryRequestThatLeavesTheSmallestReplyRoomInTheProvidersTokensAndNotOneTokenMore() {
        var provider = provider();
        var request = List.of(ChatMessage.system("Summarize the conversation."),
                ChatMessage.user("The ledger for the harbour survey shows the late payments. ".repeat(20)));
        var raw = TokenUsageEstimator.estimateChatRequest(MODEL, request, List.of());
        int estimate = ContextWindowManager.adjustedPromptTokens(provider, MODEL, raw);
        double multiplier = raw.modelMatched() ? 1.0 : ContextWindowManager.resolveSafetyMultiplier(provider, MODEL);
        // The slot counted twice the estimate's tokens in the request it refused.
        learn(provider, MODEL, CATALOG - 1);
        ReportedWindows.counted(provider, MODEL, 1_000, 2_000, multiplier);
        var own = ownSummaryModel(provider);

        learn(provider, MODEL, 2 * estimate + 256);
        assertFalse(own.refuses(request, List.of()), "the window leaves the reply its 256 tokens");
        assertTrue(own.fits(request, List.of()));

        learn(provider, MODEL, 2 * estimate + 255);
        assertTrue(own.refuses(request, List.of()), "one token less, which the estimate unconverted would still take");
        assertFalse(own.fits(request, List.of()));
    }

    @Test
    void aSlotOfTheSummarysDefaultCapStillTakesASummaryOfHalfItsWindow() {
        var provider = provider();
        learn(provider, MODEL, 8_192);
        var request = List.of(ChatMessage.system("Summarize the conversation."),
                ChatMessage.user("The ledger for the harbour survey shows the late payments. ".repeat(300)));
        int estimate = ContextWindowManager.adjustedPromptTokens(provider, MODEL,
                TokenUsageEstimator.estimateChatRequest(MODEL, request, List.of()));
        assertTrue(estimate > 2_000 && estimate < 8_192 - 2_000, "precondition: " + estimate);
        assertEquals(8_192, SessionCompactor.summaryMaxTokens(), "precondition: the default cap");

        var own = ownSummaryModel(provider);

        assertFalse(own.refuses(request, List.of()), "a pool of 32,768 shared by four slots still gets its summaries");
        assertTrue(own.fits(request, List.of()));
    }

    @Test
    void theOwnModelIsHeldToNoReportedWindowItNeverReported() {
        var request = List.of(ChatMessage.user("The ledger for the harbour survey. ".repeat(20_000)));
        var own = ownSummaryModel(provider());

        assertFalse(own.refuses(request, List.of()));
        assertTrue(own.fits(request, List.of()), "a request over the catalog's window, as on a model with none reported");
    }

    // ─── fixtures ────────────────────────────────────────────────────────────

    /** The summary models of an agent with no compaction model, off the router: its own {@link #MODEL} alone. */
    private static SummaryModels ownSummaryModel(String provider) {
        return SummaryModels.resolve(agent(), null, () -> new SummaryModels.Choice(llm(provider), MODEL), null);
    }

    private String provider() {
        var name = "jf1275-" + System.nanoTime();
        providers.add(name);
        return name;
    }

    private static void learn(String provider, String model, int window) {
        ReportedWindows.learn(new Failure(Remedy.CONTEXT_WINDOW_EXCEEDED, provider, model, null, CATALOG, window,
                null));
    }

    private static ModelInfo listed(int window) {
        return new ModelInfo(MODEL, "Slot model", window, 4096, false);
    }

    private static LlmProvider llm(String name) {
        return new OpenAiProvider(new ProviderConfig(name, "http://127.0.0.1:1/v1", "sk-test",
                List.of(listed(CATALOG))));
    }

    private static Agent agent() {
        var agent = new Agent();
        agent.name = "jf1275-agent";
        agent.modelId = MODEL;
        return agent;
    }
}
