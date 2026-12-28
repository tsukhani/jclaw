import agents.AgentExecutionSink;
import agents.AgentRunner;
import agents.ContextWindowManager;
import agents.ConversationSink;
import agents.CurrentTimeInjector;
import agents.MediaAccess;
import agents.StreamedMediaRetry;
import agents.ToolCallLoopRunner;
import agents.ToolResultPruner;
import agents.TurnFrames;
import agents.TurnModel;
import agents.TurnOutcome;
import agents.TurnOwnership;
import agents.VisionAudioAssembler;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.sun.net.httpserver.HttpServer;
import llm.LlmProvider;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ProviderConfig;
import llm.LlmTypes.ToolCall;
import llm.LlmTypes.ToolDef;
import llm.OpenAiProvider;
import llm.ProviderRegistry;
import llm.ReportedWindows;
import llm.TokenUsageEstimator;
import llm.TurnUsage;
import llm.routing.SubscriptionUsage;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import models.SessionCompaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.SessionCompactor;
import utils.AppClock;
import utils.CircuitBreakers;
import utils.LatencyTrace;
import utils.LlmErrorTemplates.Failure;
import utils.LlmErrorTemplates.Remedy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/**
 * A provider's refusal of a request longer than its context window: the fallback first, then one
 * trimmed retry per turn, then the context-window message — on the sync loop, the streaming
 * continuation rounds and the first streamed round.
 *
 * <p>The model is {@code gpt-4o} so the token estimate runs on its own encoding with no safety
 * multiplier, which {@code ContextWindowSafetyMultiplierTest} flips process-wide.
 */
class ContextOverflowRecoveryTest extends TransactionalUnitTest {

    private static final String MODEL = "gpt-4o";
    private static final int WINDOW = 100_000;
    private static final String SYSTEM = "You are terse.";
    private static final String CURRENT = "Current question?";
    private static final String SHORT_ANSWER = "Short answer.";
    /** The system prompt of a request the resend trimmed by one message, as the trim's notice ends it (JF-419). */
    private static final String TRIMMED_SYSTEM = SYSTEM + "\n\n" + leftOut(1);
    /** Large enough that dropping it alone meets the retry budget beside a streamed turn's full system prompt. */
    private static final String OLDEST = "Oldest question about the harbour. ".repeat(2000);
    /** About 3,500 tokens: the resend keeps it unless a reported window, converted by the provider's count, binds. */
    private static final String MIDDLE = "The middle answer about the ledger. ".repeat(500);
    /**
     * The slot llama.cpp reports to the sync loop, far below the catalog's {@link #WINDOW}. Less the reply's 4,096,
     * the resend's share of it holds MIDDLE in the estimate's tokens, but not once a count of twice the estimate
     * halves it.
     */
    private static final int REPORTED_WINDOW = 10_240;
    /**
     * The slot llama.cpp reports to a first streamed round, whose full system prompt and tools the sync loop's request
     * lacks: over the whole request in the estimate's tokens, so only the conversion by its count leaves MIDDLE out.
     */
    private static final int STREAMED_REPORTED_WINDOW = 40_960;
    /**
     * About 40,000 tokens: with it, any turn's request is over {@link #STREAMED_REPORTED_WINDOW}'s trim target, and
     * without it, a turn's full system prompt and tools beside a few short messages are well under it.
     */
    private static final String LONG_BRIEF = "The long brief about the harbour survey. ".repeat(5000);
    /** A catalog window that keeps even {@link #LONG_BRIEF} under the prologue's trim and the summary trigger. */
    private static final int LARGE_WINDOW = 1_000_000;
    /** The prompt size a slot refusing {@link #LONG_BRIEF} reports, near the estimate's own count of that request. */
    private static final int SLOT_COUNT = 60_000;
    /**
     * A latest question of about 17,000 tokens, which a resend keeps whatever its budget: beside it, a reported window of
     * {@link #NARROW_SLOT} taken in the estimate's tokens leaves a reply less room than the model's cap of 4,096.
     */
    private static final String LONG_QUESTION = "Which of the harbour's ledgers balanced last year? ".repeat(1_500);
    private static final int NARROW_SLOT = 20_480;
    /** About 3,500 tokens, one of the exchanges of a conversation a slot of {@link #STREAMED_REPORTED_WINDOW} cannot hold. */
    private static final String EXCHANGE_TEXT = "The ledger for the harbour survey shows the late payments. ".repeat(250);
    /** A slot whose window is the summary's cap, as the default cap of 8,192 is a pool of 32,768's share among four. */
    private static final int CAPPED_SLOT = 16_384;
    /** About 900 tokens, one of the exchanges of a conversation {@link #CAPPED_SLOT} cannot hold. */
    private static final String MEDIUM_EXCHANGE_TEXT = "The ledger for the harbour survey shows the late payments. "
            .repeat(60);
    private static final String GENERIC_REPLY =
            "I'm sorry, I encountered an error communicating with the AI provider. Please try again.";
    /** The current-time block a streamed turn sends after the question, whose text changes each minute. */
    private static final String CLOCK = "user:<current time>";
    private static final String ANSWER_NUDGE = "Write the full answer now as markdown. Keep any reasoning brief.";
    private static final String SYNTHESIS_NUDGE = "Synthesize the final response for me now using the tool results "
            + "above. Do not call any more tools. Write the full answer as markdown.";

    private final List<HttpServer> servers = new ArrayList<>();
    private final List<String> providers = new ArrayList<>();
    private final List<String> registered = new ArrayList<>();

    @BeforeEach
    void setup() {
        // OLDEST is the weight a refusal trims; a later turn would otherwise read it as a short preview.
        ConfigService.set(ToolResultPruner.USER_PREVIEW_PERCENT_KEY, "0");
    }

    @AfterEach
    void teardown() {
        ConfigService.delete(ToolResultPruner.USER_PREVIEW_PERCENT_KEY);
        CompactionDefaults.reset();
        servers.forEach(s -> s.stop(0));
        for (var name : registered) {
            ConfigService.delete("provider." + name + ".baseUrl");
            ConfigService.delete("provider." + name + ".apiKey");
            ConfigService.delete("provider." + name + ".models");
        }
        if (!registered.isEmpty()) ProviderRegistry.refresh();
        providers.forEach(name -> CircuitBreakers.remove(LlmResilience.breakerName(name)));
        providers.forEach(SubscriptionUsage::clearForTest);
        providers.forEach(ReportedWindows::forget);
    }

    // ─── sync loop ───────────────────────────────────────────────────────────

    @Test
    void aSyncRoundRefusedForLengthIsResentOnceWithoutTheOldestHistoryAndAnswers() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer from the smaller request."));
        var provider = provider("primary", primary);

        var outcome = runSyncLoop(provider, null, "web");

        assertEquals("Answer from the smaller request.", outcome.content());
        assertEquals(List.of("primary", "primary"), calls);
        assertEquals(List.of("system:" + SYSTEM, "user:" + OLDEST, "assistant:" + SHORT_ANSWER, "user:" + CURRENT),
                sent(primary.bodies.getFirst()));
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT),
                sent(primary.bodies.get(1)));
        assertTrue(primary.bodies.get(1).length() < primary.bodies.getFirst().length(),
                "the retried request is smaller than the refused one");
    }

    @Test
    void aSyncRoundLlamaCppRefusesUpFrontIsResentOnceWithoutTheOldestHistoryAndAnswers() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, llamaCppUpFrontRefusal(), text("Answer from the smaller request."));
        var provider = provider("primary", primary);

        var outcome = runSyncLoop(provider, null, "web");

        assertEquals("Answer from the smaller request.", outcome.content());
        assertEquals(List.of("primary", "primary"), calls);
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT),
                sent(primary.bodies.get(1)), "the resend leaves out the oldest history");
    }

    @Test
    void aSyncResendFitsTheWindowLlamaCppReportedInItsOwnCount() throws Exception {
        var history = history(MIDDLE);
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, llamaCppUpFrontRefusal(REPORTED_WINDOW, 2 * estimate(history)),
                text("Answer within the reported window."));

        var outcome = runSyncLoop(provider("primary", primary), null, "web", history);

        assertEquals("Answer within the reported window.", outcome.content());
        assertEquals(List.of("primary", "primary"), calls);
        assertEquals(List.of("system:" + SYSTEM + "\n\n" + leftOut(2), "user:" + CURRENT), sent(primary.bodies.get(1)),
                "the reported window taken in the estimate's tokens would keep the middle answer; converted by the "
                        + "provider's count of twice the estimate, it has no room for it");
    }

    @Test
    void aSyncResendOfARefusalReportingNoWindowFitsTheCatalogsWindow() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer within the catalog's window."));

        var outcome = runSyncLoop(provider("primary", primary), null, "web", history(MIDDLE));

        assertEquals("Answer within the catalog's window.", outcome.content());
        assertEquals(List.of("primary", "primary"), calls);
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + MIDDLE, "user:" + CURRENT),
                sent(primary.bodies.get(1)));
    }

    @Test
    void aSyncResendIgnoresTheWindowTheFallbackReported() throws Exception {
        var history = history(MIDDLE);
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer within the primary's window."));
        var secondary = serve("fallback", calls, llamaCppUpFrontRefusal(REPORTED_WINDOW, 2 * estimate(history)),
                text("never sent"));

        var outcome = runSyncLoop(provider("primary", primary), provider("fallback", secondary), "web", history);

        assertEquals("Answer within the primary's window.", outcome.content());
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + MIDDLE, "user:" + CURRENT),
                sent(primary.bodies.get(1)),
                "the resend goes to the primary, whose window the fallback did not report");
    }

    @Test
    void aSyncResendAfterTheFallbackRefusedTooFitsTheWindowThePrimaryReported() throws Exception {
        var history = history(MIDDLE);
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, llamaCppUpFrontRefusal(REPORTED_WINDOW, 2 * estimate(history)),
                text("Answer within the primary's reported window."));
        var secondary = serve("fallback", calls, refusal(), text("never sent"));

        var outcome = runSyncLoop(provider("primary", primary), provider("fallback", secondary), "web", history);

        assertEquals("Answer within the primary's reported window.", outcome.content());
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(List.of("system:" + SYSTEM + "\n\n" + leftOut(2), "user:" + CURRENT), sent(primary.bodies.get(1)),
                "the fallback's refusal came last; only the primary's reported window leaves the middle answer out");
    }

    @Test
    void aSyncRoundLlamaCppRefusesTwiceEndsWithTheMessageNamingItsSlotBesideTheWindowInSettings() throws Exception {
        var history = history(MIDDLE);
        var calls = new CopyOnWriteArrayList<String>();
        var refused = llamaCppUpFrontRefusal(REPORTED_WINDOW, 2 * estimate(history));
        var primary = serve("primary", calls, refused, refused, text("never sent"));
        var provider = provider("primary", primary);

        var outcome = runSyncLoop(provider, null, "web", history);

        assertEquals(twoWindowMessage(provider.config().name(), "10,240"), outcome.content());
        assertEquals(List.of("primary", "primary"), calls, "exactly one recovery retry");
    }

    @Test
    void aSyncRoundRefusedForLengthTwiceEndsTheTurnWithTheContextWindowMessage() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), refusal(), text("never sent"));
        var provider = provider("primary", primary);

        var outcome = runSyncLoop(provider, null, "web");

        assertEquals(contextWindowMessage(provider.config().name()), outcome.content());
        assertEquals(List.of("primary", "primary"), calls, "exactly one recovery retry");
    }

    @Test
    void aChannelReaderKeepsTheGenericReplyWhenTheWindowRefusesTwice() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), refusal());
        var provider = provider("primary", primary);

        var outcome = runSyncLoop(provider, null, "telegram");

        assertEquals(GENERIC_REPLY, outcome.content(),
                "the operator's template names the provider and the model, which a channel reader never sees");
        assertEquals(List.of("primary", "primary"), calls);
    }

    @Test
    void aVoiceTurnHearsTheGenericReplyWhenTheWindowRefusesTwice() throws Exception {
        // JF-148: voice is the operator's, but it reads the reply aloud, so it gets no markdown template.
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), refusal());
        var provider = provider("primary", primary);

        var outcome = runSyncLoop(provider, null, "voice");

        assertEquals(GENERIC_REPLY, outcome.content());
        assertEquals(List.of("primary", "primary"), calls);
    }

    @Test
    void aSyncRoundRefusedForAnotherReasonKeepsTheGenericReplyAndIsNotRetried() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, otherClientError(), text("never sent"));
        var provider = provider("primary", primary);

        var outcome = runSyncLoop(provider, null, "web");

        assertEquals(GENERIC_REPLY, outcome.content());
        assertEquals(List.of("primary"), calls);
    }

    @Test
    void aSyncFallbackThatAcceptsTheRefusedListAnswersWithoutAnyTrimming() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal());
        var secondary = serve("fallback", calls, text("The fallback's larger window took it."));

        var outcome = runSyncLoop(provider("primary", primary), provider("fallback", secondary), "web");

        assertEquals("The fallback's larger window took it.", outcome.content());
        assertEquals(List.of("primary", "fallback"), calls);
        assertEquals(sent(primary.bodies.getFirst()), sent(secondary.bodies.getFirst()),
                "the fallback is sent the list the primary refused, untrimmed");
    }

    @Test
    void aSyncTurnTrimsOnlyAfterTheFallbackRefusesToo() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer after the fallback refused."));
        var secondary = serve("fallback", calls, refusal(), text("never sent"));

        var outcome = runSyncLoop(provider("primary", primary), provider("fallback", secondary), "web");

        assertEquals("Answer after the fallback refused.", outcome.content());
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(List.of("system:" + SYSTEM, "user:" + OLDEST, "assistant:" + SHORT_ANSWER, "user:" + CURRENT),
                sent(secondary.bodies.getFirst()));
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT),
                sent(primary.bodies.get(1)));
    }

    @Test
    void aSyncTurnWhoseFallbackFailsWithA5xxAfterThePrimaryRefusedIsResentToThePrimaryWithinItsReportedWindow()
            throws Exception {
        var history = history(MIDDLE);
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, llamaCppUpFrontRefusal(REPORTED_WINDOW, 2 * estimate(history)),
                text("Answer after the fallback failed."));
        var secondary = serve("fallback", calls, serverError());

        var outcome = runSyncLoop(provider("primary", primary), provider("fallback", secondary), "web", history);

        assertEquals("Answer after the fallback failed.", outcome.content());
        assertEquals(List.of("primary", "fallback", "fallback", "fallback", "fallback", "primary"), calls,
                "the sync engine retries the fallback's 500 three times, then the primary is resent once");
        assertEquals(List.of("system:" + SYSTEM + "\n\n" + leftOut(2), "user:" + CURRENT), sent(primary.bodies.get(1)),
                "the primary's refusal, carried behind the fallback's failure, sizes the resend");
    }

    @Test
    void aSyncTurnWhoseFallbackRejectsItsKeyAfterThePrimaryRefusedIsResentTrimmedToThePrimary() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer after the fallback failed."));
        var secondary = serve("fallback", calls, unauthorized(), text("never sent"));

        var outcome = runSyncLoop(provider("primary", primary), provider("fallback", secondary), "web");

        assertEquals("Answer after the fallback failed.", outcome.content());
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT),
                sent(primary.bodies.get(1)));
    }

    @Test
    void aSyncFallbackOutOfCreditAfterThePrimaryRefusedIsLoggedAndBenchedWhileTheResendAnswers() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = provider("primary", serve("primary", calls, refusal(), text("Answer after the fallback failed.")));
        var fallback = provider("fallback", serve("fallback", calls, outOfCredit(), text("never sent")));
        var fallbackName = fallback.config().name();
        var events = new ArrayList<EventLogger.Captured>();

        var outcome = capturing(e -> e.message().startsWith(fallbackName), events,
                () -> runSyncLoop(primary, fallback, "web"));

        assertEquals("Answer after the fallback failed.", outcome.content());
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(List.of(fallbackName + " / " + MODEL + " failed after " + primary.config().name()
                        + " refused the request as longer than the context window: HTTP 402: " + outOfCredit().body()),
                messagesStartingWith(events, fallbackName + " / "), "the resend answers in its place, so it is logged");
        assertEquals(1, messagesStartingWith(events, fallbackName + " is out of credit").size());
        assertTrue(SubscriptionUsage.isMarkedUnavailable(fallbackName, MODEL), "the fallback is benched");
    }

    @Test
    void aSyncFallbackThatAlsoRefusedForLengthIsNotLoggedAsAFailureBesideTheResend() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = provider("primary", serve("primary", calls, refusal(), text("Answer after trimming.")));
        var fallback = provider("fallback", serve("fallback", calls, refusal(), text("never sent")));
        var fallbackName = fallback.config().name();
        var events = new ArrayList<EventLogger.Captured>();

        var outcome = capturing(e -> e.message().startsWith(fallbackName), events,
                () -> runSyncLoop(primary, fallback, "web"));

        assertEquals("Answer after trimming.", outcome.content());
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(List.of(), messagesStartingWith(events, fallbackName), "a refusal for length is not a failure");
    }

    @Test
    void aSyncFallbackFailureAfterThePrimaryFailedForAnotherReasonEndsTheTurnWithTheGenericReply() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, otherClientError(), text("never sent"));
        var secondary = serve("fallback", calls, serverError());

        var outcome = runSyncLoop(provider("primary", primary), provider("fallback", secondary), "web");

        assertEquals(GENERIC_REPLY, outcome.content());
        assertEquals(List.of("primary", "fallback", "fallback", "fallback", "fallback"), calls,
                "no refusal for length rides on the fallback's failure, so nothing is resent");
    }

    @Test
    void aSyncResendThePrimaryRefusesAgainWhileTheFallbackStillFailsEndsTheTurnWithTheGenericReply() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), refusal(), text("never sent"));
        var secondary = serve("fallback", calls, unauthorized());

        var outcome = runSyncLoop(provider("primary", primary), provider("fallback", secondary), "web");

        assertEquals(GENERIC_REPLY, outcome.content(), "the fallback's failure ends the turn, as it did before the resend");
        assertEquals(List.of("primary", "fallback", "primary", "fallback"), calls, "exactly one recovery retry");
    }

    @Test
    void aSyncResendThePrimaryRefusesAgainAsksTheFallbackWhose5xxItFollowedWithItsRetriesAgain() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), refusal(), text("never sent"));
        var secondary = serve("fallback", calls, serverError());

        var outcome = runSyncLoop(provider("primary", primary), provider("fallback", secondary), "web");

        assertEquals(GENERIC_REPLY, outcome.content());
        assertEquals(List.of("primary", "fallback", "fallback", "fallback", "fallback",
                        "primary", "fallback", "fallback", "fallback", "fallback"), calls,
                "the resend fails over as any call does, so the fallback's 500 is retried three times once more");
    }

    @Test
    void aSyncFallbackOutOfCreditAfterThePrimaryRefusedWithNothingToTrimEndsTheTurnOnItBenchedOnce() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = provider("primary", serve("primary", calls, refusal(), text("never sent")));
        var fallback = provider("fallback", serve("fallback", calls, outOfCredit(), text("never sent")));
        var fallbackName = fallback.config().name();
        var events = new ArrayList<EventLogger.Captured>();

        var outcome = capturing(e -> e.message().startsWith(fallbackName), events, () -> runSyncLoop(primary, fallback,
                "web", List.of(ChatMessage.system(SYSTEM), ChatMessage.user(CURRENT))));

        assertEquals(GENERIC_REPLY, outcome.content());
        assertEquals("HTTP 402: " + outOfCredit().body(), outcome.failure().getMessage(),
                "the turn ends on the fallback's failure");
        assertEquals(List.of("primary", "fallback"), calls, "the question alone leaves the trim nothing to drop");
        assertEquals(1, messagesStartingWith(events, fallbackName + " is out of credit").size());
        assertTrue(SubscriptionUsage.isMarkedUnavailable(fallbackName, MODEL), "the fallback is benched");
        assertEquals(List.of(), messagesStartingWith(events, fallbackName + " / "), "no resend answers in its place");
    }

    @Test
    void aSyncFallbackRefusingThePictureAfterThePrimaryRefusedWithNothingToTrimLeavesLaterRoundsUntrimmed()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), toolCall("tc1"), toolCall("tc2"),
                text("Answer after two tool rounds."));
        var secondary = serve("fallback", calls, pictureRefused(), text("never sent"));

        var outcome = runSyncLoopOnAPictureQuestion(provider("primary", primary), provider("fallback", secondary));

        assertEquals("Answer after two tool rounds.", outcome.content());
        assertEquals(List.of("primary", "fallback", "primary", "primary", "primary"), calls);
        assertEquals(List.of("text", "image_url"), firstQuestionParts(primary.bodies.getFirst()));
        assertEquals(List.of("text"), firstQuestionParts(primary.bodies.get(1)),
                "the fallback refused the picture, so the round is sent again with its caption");
        assertEquals(List.of("system:" + SYSTEM, "user:", "assistant->tc1", "tool<-tc1", "assistant->tc2", "tool<-tc2"),
                sent(primary.bodies.get(3)), "no trim spent the turn's budget, so no round is left out");
    }

    @Test
    void aLaterRoundAfterARecoverySendsWithinTheBudgetAndIsNotRetriedAgain() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), toolCall("tc1"), refusal(), text("never sent"));
        var provider = provider("primary", primary);

        var outcome = runSyncLoop(provider, null, "web");

        assertEquals(contextWindowMessage(provider.config().name()), outcome.content());
        assertEquals(List.of("primary", "primary", "primary"), calls,
                "the turn's one retry went to round 1, so round 2's refusal ends it");
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT,
                "assistant->tc1", "tool<-tc1"), sent(primary.bodies.get(2)));
    }

    @Test
    void aSyncEmptyReplyAfterARecoveryIsRetriedWithinTheBudget() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), emptyReply("length"), text("Answer within the budget."));
        var provider = provider("primary", primary);

        var outcome = runSyncLoop(provider, null, "web");

        assertEquals("Answer within the budget.", outcome.content());
        assertEquals(List.of("primary", "primary", "primary"), calls);
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT, "user:" + ANSWER_NUDGE),
                sent(primary.bodies.get(2)), "the retry leaves out what the provider refused");
    }

    @Test
    void aSyncEmptyContinuationAfterARecoveryIsRetriedWithinTheBudget() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), toolCall("tc1"), text(""), text("Answer within the budget."));
        var provider = provider("primary", primary);

        var outcome = runSyncLoop(provider, null, "web");

        assertEquals("Answer within the budget.", outcome.content());
        assertEquals(List.of("primary", "primary", "primary", "primary"), calls);
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT,
                "assistant->tc1", "tool<-tc1", "user:" + SYNTHESIS_NUDGE), sent(primary.bodies.get(3)));
    }

    // ─── streaming continuation rounds ───────────────────────────────────────

    @Test
    void aStreamedContinuationRefusedForLengthIsResentOnceWithASmallerList() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer after trimming."));

        var result = runContinuation(provider("primary", primary), null);

        assertEquals("Answer after trimming.", result);
        assertEquals(List.of("primary", "primary"), calls);
        assertEquals(List.of("system:" + SYSTEM, "user:" + OLDEST, "assistant:" + SHORT_ANSWER, "user:" + CURRENT,
                "assistant->tc1", "tool<-tc1"), sent(primary.bodies.getFirst()));
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT,
                "assistant->tc1", "tool<-tc1"), sent(primary.bodies.get(1)));
    }

    @Test
    void aStreamedResendTellsTheChatHowManyMessagesItLeftOut() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer after trimming."));
        var statuses = new CopyOnWriteArrayList<String>();

        runContinuation(provider("primary", primary), null, statuses::add);

        assertEquals(List.of("{\"contextTrim\":{\"dropped\":1}}"), trimFrames(statuses));
    }

    @Test
    void aStreamedContinuationTheProviderTakesSendsNoTrimFrame() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, text("Answer at once."));
        var statuses = new CopyOnWriteArrayList<String>();

        assertEquals("Answer at once.", runContinuation(provider("primary", primary), null, statuses::add));

        assertEquals(List.of(), trimFrames(statuses));
    }

    private static List<String> trimFrames(List<String> statuses) {
        return statuses.stream().filter(s -> s.startsWith("{\"contextTrim\"")).toList();
    }

    @Test
    void aStreamedContinuationRefusedTwiceEndsTheTurnWithTheContextWindowMessage() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), refusal(), text("never sent"));
        var provider = provider("primary", primary);

        var thrown = assertThrows(LlmProvider.LlmException.class, () -> runContinuation(provider, null));

        assertEquals(contextWindowMessage(provider.config().name()), TurnFrames.error(thrown).get("content"));
        assertEquals(List.of("primary", "primary"), calls, "exactly one recovery retry, and no synthesis retries");
    }

    @Test
    void aStreamedContinuationTriesTheFallbackBeforeTrimming() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("never sent"));
        var secondary = serve("fallback", calls, text("The fallback's larger window took it."));

        var result = runContinuation(provider("primary", primary), provider("fallback", secondary));

        assertEquals("The fallback's larger window took it.", result);
        assertEquals(List.of("primary", "fallback"), calls);
        assertEquals(sent(primary.bodies.getFirst()), sent(secondary.bodies.getFirst()),
                "the fallback is sent the list the primary refused, untrimmed");
    }

    @Test
    void aStreamedContinuationTrimsOnlyAfterTheFallbackRefusesToo() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer after the fallback refused."));
        var secondary = serve("fallback", calls, refusal(), text("never sent"));

        var result = runContinuation(provider("primary", primary), provider("fallback", secondary));

        assertEquals("Answer after the fallback refused.", result);
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT,
                "assistant->tc1", "tool<-tc1"), sent(primary.bodies.get(1)));
    }

    @Test
    void aStreamedTrimmedListThePrimaryRefusesIsSentToTheFallback() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), refusal(), text("never sent"));
        var secondary = serve("fallback", calls, refusal(), text("The fallback took the trimmed list."));

        var result = runContinuation(provider("primary", primary), provider("fallback", secondary));

        assertEquals("The fallback took the trimmed list.", result);
        assertEquals(List.of("primary", "fallback", "primary", "fallback"), calls);
        var trimmed = List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT,
                "assistant->tc1", "tool<-tc1");
        assertEquals(trimmed, sent(primary.bodies.get(1)));
        assertEquals(trimmed, sent(secondary.bodies.get(1)));
    }

    @Test
    void aStreamedContinuationBothModelsRefuseTrimmedEndsTheTurnWithTheContextWindowMessage() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), refusal(), text("never sent"));
        var secondary = serve("fallback", calls, refusal(), refusal(), text("never sent"));
        var fallback = provider("fallback", secondary);

        var thrown = assertThrows(LlmProvider.LlmException.class,
                () -> runContinuation(provider("primary", primary), fallback));

        assertEquals(contextWindowMessage(fallback.config().name()),
                TurnFrames.error(thrown).get("content"), "the last model asked refused it");
        assertEquals(List.of("primary", "fallback", "primary", "fallback"), calls);
    }

    @Test
    void aStreamedContinuationWhoseFallbackFailsWithA5xxAfterThePrimaryRefusedIsResentTrimmedToThePrimary()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer after the fallback failed."));
        var secondary = serve("fallback", calls, serverError(), text("never sent"));

        var result = runContinuation(provider("primary", primary), provider("fallback", secondary));

        assertEquals("Answer after the fallback failed.", result);
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT,
                "assistant->tc1", "tool<-tc1"), sent(primary.bodies.get(1)));
    }

    @Test
    void aStreamedContinuationWhoseFallbackFailsAfterThePrimaryFailedForAnotherReasonEndsTheTurnWithThatFailure()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, otherClientError(), text("never sent"));
        var secondary = serve("fallback", calls, serverError(), text("never sent"));
        var fallback = provider("fallback", secondary);

        var thrown = assertThrows(LlmProvider.LlmException.ServerError.class,
                () -> runContinuation(provider("primary", primary), fallback));

        assertEquals("HTTP 500: " + serverError().body(), thrown.getMessage());
        assertEquals(List.of("primary", "fallback"), calls, "neither a trimmed resend nor a synthesis retry");
    }

    @Test
    void aStreamedResendThePrimaryRefusesAgainWhileTheFallbackStillFailsEndsTheTurnWithTheFallbacksFailure()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), refusal(), text("never sent"));
        var secondary = serve("fallback", calls, serverError(), serverError(), text("never sent"));

        var thrown = assertThrows(LlmProvider.LlmException.ServerError.class,
                () -> runContinuation(provider("primary", primary), provider("fallback", secondary)));

        assertEquals("HTTP 500: " + serverError().body(), thrown.getMessage());
        assertEquals(List.of("primary", "fallback", "primary", "fallback"), calls, "exactly one recovery retry");
    }

    @Test
    void aStreamedContinuationWhoseFallbackFailsAfterItsFirstDeltaIsNotResent() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("never sent"));
        var secondary = serve("fallback", calls, textThenServerError("Partial answer"), text("never sent"));

        var thrown = assertThrows(LlmProvider.LlmException.class,
                () -> runContinuation(provider("primary", primary), provider("fallback", secondary)));

        assertEquals(List.of("primary", "fallback"), calls,
                "a resend would answer again from the top, after the text the reader already saw");
        assertEquals("Stream error: {\"error\":{\"code\":500,\"message\":\"The server had an error.\","
                + "\"type\":\"server_error\"}}", thrown.getMessage());
    }

    @Test
    void aStreamedContinuationWhoseFallbackRequestFailsToBuildOnceStillAsksTheFallbackOnceUntrimmed() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("never sent"));
        var secondary = serve("fallback", calls, text("The fallback's larger window took it."));
        var builds = new AtomicInteger();
        var fallback = provider("fallback", secondary);

        var result = runContinuationFailingBuilds(provider("primary", primary), fallback, 1, builds);

        assertEquals("The fallback's larger window took it.", result);
        assertEquals(List.of("primary", "fallback"), calls);
        assertEquals(2, builds.get(), "the failover's build, then the recovery's");
        assertEquals(sent(primary.bodies.getFirst()), sent(secondary.bodies.getFirst()),
                "the fallback is sent the list the primary refused, untrimmed");
    }

    @Test
    void aFallbackAskedAloneAfterThePrimaryReportedASmallerWindowIsSentTheReplyCapOfItsOwnWindow()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, llamaCppUpFrontRefusal(REPORTED_WINDOW, 2 * REPORTED_WINDOW),
                text("never sent"));
        var secondary = serve("fallback", calls, text("The fallback's larger window took it."));
        var builds = new AtomicInteger();
        var fallback = provider("fallback", secondary);

        var result = runContinuationFailingBuilds(provider("primary", primary), fallback, 1, builds);

        assertEquals("The fallback's larger window took it.", result);
        assertEquals(List.of("primary", "fallback"), calls);
        assertEquals(4096, maxTokens(primary.bodies.getFirst()), "precondition: the catalog's window gave the whole cap");
        assertEquals(4096, maxTokens(secondary.bodies.getFirst()),
                "the list the primary refused is over the window it reported, which would leave the fallback 256");
    }

    @Test
    void aStreamedContinuationWhoseFallbackAskedAloneFailsWithA5xxIsResentTrimmedToThePrimary() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer after the fallback failed."));
        var secondary = serve("fallback", calls, serverError(), text("never sent"));
        var builds = new AtomicInteger();
        var fallback = provider("fallback", secondary);

        var result = runContinuationFailingBuilds(provider("primary", primary), fallback, 1, builds);

        assertEquals("Answer after the fallback failed.", result);
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(2, builds.get(), "the failover's build, then the recovery's");
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT,
                "assistant->tc1", "tool<-tc1"), sent(primary.bodies.get(1)));
    }

    @Test
    void aStreamedContinuationFallbackOutOfCreditAfterThePrimaryRefusedIsLoggedAndBenchedWhileTheResendAnswers()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = provider("primary", serve("primary", calls, refusal(), text("Answer after the fallback failed.")));
        var fallback = provider("fallback", serve("fallback", calls, outOfCredit(), text("never sent")));
        var fallbackName = fallback.config().name();
        var events = new ArrayList<EventLogger.Captured>();

        var result = capturing(e -> e.message().startsWith(fallbackName), events,
                () -> runContinuation(primary, fallback));

        assertEquals("Answer after the fallback failed.", result);
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(List.of(fallbackName + " / " + MODEL + " failed after " + primary.config().name()
                        + " refused the request as longer than the context window: HTTP 402: " + outOfCredit().body()),
                messagesStartingWith(events, fallbackName + " / "), "the resend answers in its place, so it is logged");
        assertEquals(1, messagesStartingWith(events, fallbackName + " is out of credit").size());
        assertTrue(SubscriptionUsage.isMarkedUnavailable(fallbackName, MODEL), "the fallback is benched");
    }

    @Test
    void aStreamedContinuationFallbackOutOfCreditWithNothingToTrimEndsTheTurnOnItBenchedOnce() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = provider("primary", serve("primary", calls, refusal(), text("never sent")));
        var fallback = provider("fallback", serve("fallback", calls, outOfCredit(), text("never sent")));
        var fallbackName = fallback.config().name();
        var events = new ArrayList<EventLogger.Captured>();

        var thrown = assertThrows(LlmProvider.LlmException.class, () -> capturing(
                e -> e.message().startsWith(fallbackName), events, () -> runContinuation(primary,
                        new LlmProvider.Fallback(fallback, MODEL), _ -> {},
                        List.of(ChatMessage.system(SYSTEM), ChatMessage.user(CURRENT)))));

        assertEquals("HTTP 402: " + outOfCredit().body(), thrown.getMessage());
        assertEquals(List.of("primary", "fallback"), calls, "the question alone leaves the trim nothing to drop");
        assertEquals(1, messagesStartingWith(events, fallbackName + " is out of credit").size());
        assertEquals(List.of(), messagesStartingWith(events, fallbackName + " / "), "no resend answers in its place");
    }

    @Test
    void aStreamedContinuationWhoseFallbackAskedAloneIsOutOfCreditIsBenchedAndResentTrimmedToThePrimary()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer after the fallback failed."));
        var secondary = provider("fallback", serve("fallback", calls, outOfCredit(), text("never sent")));
        var fallbackName = secondary.config().name();
        var builds = new AtomicInteger();
        var events = new ArrayList<EventLogger.Captured>();

        var result = capturing(e -> e.message().startsWith(fallbackName), events,
                () -> runContinuationFailingBuilds(provider("primary", primary), secondary, 1, builds));

        assertEquals("Answer after the fallback failed.", result);
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(1, messagesStartingWith(events, fallbackName + " is out of credit").size());
        assertTrue(SubscriptionUsage.isMarkedUnavailable(fallbackName, MODEL), "the fallback is benched");
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT,
                "assistant->tc1", "tool<-tc1"), sent(primary.bodies.get(1)));
    }

    @Test
    void aStreamedContinuationWhoseFallbackAskedAloneFailsAfterItsFirstDeltaIsNotResent() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("never sent"));
        var secondary = serve("fallback", calls, textThenServerError("Partial answer"), text("never sent"));
        var builds = new AtomicInteger();
        var fallback = provider("fallback", secondary);

        var thrown = assertThrows(LlmProvider.LlmException.class,
                () -> runContinuationFailingBuilds(provider("primary", primary), fallback, 1, builds));

        assertEquals(List.of("primary", "fallback"), calls,
                "a resend would answer again from the top, after the text the reader already saw");
        assertEquals("Stream error: {\"error\":{\"code\":500,\"message\":\"The server had an error.\","
                + "\"type\":\"server_error\"}}", thrown.getMessage());
    }

    @Test
    void aStreamedContinuationWhoseFallbackRequestNeverBuildsIsResentTrimmedToThePrimary() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer after trimming."));
        var secondary = serve("fallback", calls, text("never sent"));
        var result = runContinuationFailingBuilds(provider("primary", primary), provider("fallback", secondary),
                Integer.MAX_VALUE, new AtomicInteger());

        assertEquals("Answer after trimming.", result);
        assertEquals(List.of("primary", "primary"), calls);
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT,
                "assistant->tc1", "tool<-tc1"), sent(primary.bodies.get(1)));
    }

    @Test
    void aStreamedContinuationWhoseFallbackRefusesThePictureAfterThePrimaryRefusedWithNothingToTrimLeavesLaterRoundsUntrimmed()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), toolCall("tc2"), text("Answer after two tool rounds."));
        var secondary = serve("fallback", calls, pictureRefused(), text("never sent"));

        var result = runContinuationOnAPictureQuestion(provider("primary", primary), provider("fallback", secondary));

        assertEquals("Answer after two tool rounds.", result);
        assertEquals(List.of("primary", "fallback", "primary", "primary"), calls);
        assertEquals(List.of("text", "image_url"), firstQuestionParts(primary.bodies.getFirst()));
        assertEquals(List.of("text"), firstQuestionParts(primary.bodies.get(1)),
                "the fallback refused the picture, so the continuation is sent again with its caption");
        assertEquals(List.of("system:" + SYSTEM, "user:", "assistant->tc1", "tool<-tc1", "assistant->tc2", "tool<-tc2"),
                sent(primary.bodies.get(2)), "no trim spent the turn's budget, so no round is left out");
    }

    @Test
    void aStreamedEmptyContinuationAfterARecoveryIsRetriedWithinTheBudget() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text(""), text("Answer within the budget."));

        var result = runContinuation(provider("primary", primary), null);

        assertEquals("Answer within the budget.", result);
        assertEquals(List.of("primary", "primary", "primary"), calls);
        assertEquals(List.of("system:" + TRIMMED_SYSTEM, "assistant:" + SHORT_ANSWER, "user:" + CURRENT,
                "assistant->tc1", "tool<-tc1", "user:" + SYNTHESIS_NUDGE), sent(primary.bodies.get(2)));
    }

    @Test
    void aStreamedContinuationRefusedForAnotherReasonEndsTheTurnWithThatRefusal() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, otherClientError(), text("never sent"));

        var thrown = assertThrows(LlmProvider.LlmException.ClientError.class,
                () -> runContinuation(provider("primary", primary), null));

        assertEquals("HTTP 400: " + otherClientError().body(), thrown.getMessage());
        assertEquals(List.of("primary"), calls, "neither a trimmed resend nor a synthesis retry");
    }

    // ─── first streamed round ────────────────────────────────────────────────

    @Test
    void aFirstStreamedRoundRefusedForLengthIsResentWithoutTheOldestHistory() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer after trimming."));
        var name = register("primary", primary);
        var convo = seededConversation(persistAgent(name, null));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("Answer after trimming.", harness.completed.get());
        assertEquals(List.of("primary", "primary"), calls);
        assertEquals(List.of("user:" + OLDEST, "assistant:" + SHORT_ANSWER, "user:" + CURRENT, CLOCK),
                sentAfterSystem(primary.bodies.getFirst()));
        assertEquals(List.of("assistant:" + SHORT_ANSWER, "user:" + CURRENT, CLOCK),
                sentAfterSystem(primary.bodies.get(1)), "the retry drops the oldest history and keeps the question");
        assertTrue(primary.bodies.get(1).length() < primary.bodies.getFirst().length(),
                "the retried request is smaller than the refused one");
    }

    @Test
    void aFirstStreamedRoundResendFitsTheWindowLlamaCppReported() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls,
                llamaCppUpFrontRefusal(STREAMED_REPORTED_WINDOW, 2 * STREAMED_REPORTED_WINDOW),
                text("Answer within the reported window."));
        var name = register("primary", primary);
        var convo = seededConversation(persistAgent(name, null), MIDDLE);

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("Answer within the reported window.", harness.completed.get());
        assertEquals(List.of("primary", "primary"), calls);
        assertEquals(List.of("user:" + OLDEST, "assistant:" + MIDDLE, "user:" + CURRENT, CLOCK),
                sentAfterSystem(primary.bodies.getFirst()));
        assertEquals(List.of("user:" + CURRENT, CLOCK), sentAfterSystem(primary.bodies.get(1)),
                "the reported window taken in the estimate's tokens would keep the middle answer; converted by the "
                        + "provider's count, it has no room for it");
    }

    @Test
    void aFirstStreamedRoundResendAfterTheFallbackRefusedTooFitsTheWindowThePrimaryReported() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls,
                llamaCppUpFrontRefusal(STREAMED_REPORTED_WINDOW, 2 * STREAMED_REPORTED_WINDOW),
                text("Answer within the primary's reported window."));
        var secondary = serve("fallback", calls, refusal(), text("never sent"));
        var primaryName = register("primary", primary);
        var fallbackName = register("fallback", secondary);
        var convo = seededConversation(persistAgent(primaryName, fallbackName), MIDDLE);

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("Answer within the primary's reported window.", harness.completed.get());
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(List.of("user:" + CURRENT, CLOCK), sentAfterSystem(primary.bodies.get(1)),
                "the fallback's refusal came last; only the primary's reported window leaves the middle answer out");
    }

    @Test
    void aFirstStreamedRoundWhoseFallbackFailsWithA5xxAfterThePrimaryRefusedIsResentWithinThePrimarysReportedWindow()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls,
                llamaCppUpFrontRefusal(STREAMED_REPORTED_WINDOW, 2 * STREAMED_REPORTED_WINDOW),
                text("Answer after the fallback failed."));
        var secondary = serve("fallback", calls, serverError(), text("never sent"));
        var primaryName = register("primary", primary);
        var fallbackName = register("fallback", secondary);
        var convo = seededConversation(persistAgent(primaryName, fallbackName), MIDDLE);

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("Answer after the fallback failed.", harness.completed.get());
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(List.of("user:" + CURRENT, CLOCK), sentAfterSystem(primary.bodies.get(1)),
                "the primary's refusal, carried behind the fallback's failure, sizes the resend");
    }

    @Test
    void aFirstStreamedRoundWhoseFallbackFailsAfterThePrimaryFailedForAnotherReasonIsRetriedOnceUntrimmed()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, otherClientError(), otherClientError(), text("never sent"));
        var secondary = serve("fallback", calls, serverError(), serverError(), text("never sent"));
        var primaryName = register("primary", primary);
        var fallbackName = register("fallback", secondary);
        var convo = seededConversation(persistAgent(primaryName, fallbackName));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.completed.get());
        assertEquals("HTTP 500: " + serverError().body(), harness.error.get().getMessage());
        assertEquals(List.of("primary", "fallback", "primary", "fallback"), calls,
                "the first round's one retry after a 5xx, and no trimmed resend");
        assertEquals(sent(primary.bodies.getFirst()), sent(primary.bodies.get(1)), "the same request, sent again");
    }

    @Test
    void aFirstStreamedRoundWithNothingToTrimWhoseFallbackFailsWithA5xxAfterThePrimaryRefusedIsRetriedOnceUntrimmed()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), refusal(), text("never sent"));
        var secondary = serve("fallback", calls, serverError(), text("The fallback's larger window took it."));
        var primaryName = register("primary", primary);
        var fallbackName = register("fallback", secondary);
        var convo = conversation(persistAgent(primaryName, fallbackName), "web");

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("The fallback's larger window took it.", harness.completed.get());
        assertEquals(List.of("primary", "fallback", "primary", "fallback"), calls,
                "the question alone leaves the trim nothing to drop, so the first round's one 5xx retry is made");
        assertEquals(List.of("user:" + CURRENT, CLOCK), sentAfterSystem(primary.bodies.getFirst()));
        assertEquals(sent(primary.bodies.getFirst()), sent(primary.bodies.get(1)), "the same request, sent again");
        assertEquals(sent(secondary.bodies.getFirst()), sent(secondary.bodies.get(1)), "the same request, sent again");
    }

    @Test
    void aFirstStreamedRound5xxThatRefusesForLengthIsResentTrimmedWithoutTheRetry() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, serverErrorRefusingForLength(), text("Answer after trimming."));
        var name = register("primary", primary);
        var convo = seededConversation(persistAgent(name, null));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("Answer after trimming.", harness.completed.get());
        assertEquals(List.of("primary", "primary"), calls);
        assertEquals(List.of("assistant:" + SHORT_ANSWER, "user:" + CURRENT, CLOCK),
                sentAfterSystem(primary.bodies.get(1)), "the trimmed resend, in place of the untrimmed 5xx retry");
    }

    @Test
    void aFirstStreamedRound5xxThatRefusesForLengthWithNothingToTrimIsRetriedOnceUntrimmed() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, serverErrorRefusingForLength(), text("Answer after the retry."),
                text("never sent"));
        var name = register("primary", primary);
        var convo = conversation(persistAgent(name, null), "web");

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("Answer after the retry.", harness.completed.get());
        assertEquals(List.of("primary", "primary"), calls);
        assertEquals(sent(primary.bodies.getFirst()), sent(primary.bodies.get(1)), "the same request, sent again");
    }

    @Test
    void aFirstStreamedRoundRetriedAfterAPlain5xxIsNotRetriedAgainWhenTheRetryRefusesForLengthWithNothingToTrim()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, serverError(), serverErrorRefusingForLength(), text("never sent"));
        var name = register("primary", primary);
        var convo = conversation(persistAgent(name, null), "web");

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.completed.get());
        assertEquals(contextWindowMessage(name), TurnFrames.error(harness.error.get()).get("content"));
        assertEquals(List.of("primary", "primary"), calls, "round 1 retries a 5xx once");
    }

    @Test
    void aFirstStreamedRoundWhoseRetryMeetsThePrimarysRefusalWithNothingToTrimIsNotRetriedAgain() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, serverError(), refusal(), text("never sent"));
        var secondary = serve("fallback", calls, serverError(), serverError(), text("never sent"));
        var primaryName = register("primary", primary);
        var fallbackName = register("fallback", secondary);
        var convo = conversation(persistAgent(primaryName, fallbackName), "web");

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.completed.get());
        assertEquals("HTTP 500: " + serverError().body(), harness.error.get().getMessage());
        assertEquals(List.of("primary", "fallback", "primary", "fallback"), calls, "round 1 retries a 5xx once");
    }

    @Test
    void aFirstStreamedRoundRetriedWithNothingToTrimLeavesLaterRoundsUntrimmed() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), refusal(), toolCall("tc2"),
                text("Answer after two tool rounds."));
        var secondary = serve("fallback", calls, serverError(), toolCall("tc1"), text("never sent"));
        var primaryName = register("primary", primary);
        var fallbackName = register("fallback", secondary);
        var convo = conversation(persistAgent(primaryName, fallbackName), "web");

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("Answer after two tool rounds.", harness.completed.get());
        assertEquals(List.of("primary", "fallback", "primary", "fallback", "primary", "primary"), calls);
        var last = sent(primary.bodies.get(3));
        assertEquals(List.of("user:" + CURRENT, CLOCK, "assistant->tc1", "tool<-tc1", "assistant->tc2", "tool<-tc2"),
                last.subList(1, last.size()), "no trim spent the turn's budget, so no round is left out");
        assertEquals(sent(primary.bodies.getFirst()).getFirst(), last.getFirst(), "the system prompt carries no trim notice");
    }

    @Test
    void aFirstStreamedRoundWhoseFallbackRefusesForLengthAfterThePrimaryFailedForAnotherReasonIsRetriedOnceUntrimmed()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, serverError(), text("The primary answered the retry in full."));
        var secondary = serve("fallback", calls, serverErrorRefusingForLength(), text("never sent"));
        var primaryName = register("primary", primary);
        var fallbackName = register("fallback", secondary);
        var convo = seededConversation(persistAgent(primaryName, fallbackName));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("The primary answered the retry in full.", harness.completed.get());
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(sent(primary.bodies.getFirst()), sent(primary.bodies.get(1)),
                "only the fallback refused for length, so the primary is sent the same request again");
    }

    @Test
    void aFirstStreamedRound5xxRefusingForLengthAfterItsFirstDeltaGetsNoSmallerResendOnlyTheRetry() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, textThenServerErrorRefusingForLength("Partial answer"),
                text("Answer after the retry."), text("never sent"));
        var name = register("primary", primary);
        var convo = seededConversation(persistAgent(name, null));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals(List.of("Partial answer", "Answer after the retry."), harness.tokens);
        assertEquals("Answer after the retry.", harness.completed.get());
        assertEquals(List.of("primary", "primary"), calls);
        assertEquals(sent(primary.bodies.getFirst()), sent(primary.bodies.get(1)),
                "no smaller resend follows output the reader saw: the second call is round 1's untrimmed 5xx retry");
    }

    // --- JF-1389: round 1's 5xx retry is made after a delta too, and the reply ends with the retry's answer alone ---

    @Test
    void aFirstStreamedRound5xxAfterItsFirstDeltaIsRetriedOnceAndTheReplyEndsWithTheRetrysAnswerAlone()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, textThenServerError("Partial answer"),
                text("Partial answer, and the rest of it."), text("never sent"));
        var name = register("primary", primary);
        var convo = seededConversation(persistAgent(name, null));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals(List.of("Partial answer", "Partial answer, and the rest of it."), harness.tokens,
                "the retry's tokens follow the partial text while the reply streams");
        assertEquals("Partial answer, and the rest of it.", harness.completed.get(),
                "the reply's end carries the retry's answer alone, which the chat and the drafts show in its place");
        assertEquals(List.of("primary", "primary"), calls);
    }

    @Test
    void aFirstStreamedRound5xxAfterOnlyThinkingIsRetriedOnceToo() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, reasoningThenServerError("Weighing it up"), text("The answer."),
                text("never sent"));
        var name = register("primary", primary);
        var convo = seededConversation(persistAgent(name, null));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals(List.of("Weighing it up"), harness.reasoning);
        assertEquals(List.of("The answer."), harness.tokens);
        assertEquals("The answer.", harness.completed.get());
        assertEquals(List.of("primary", "primary"), calls);
    }

    @Test
    void aFirstStreamedRound5xxBeforeAnyDeltaIsRetriedOnceAndTheReaderIsShownOnlyTheRetrysAnswer() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, serverError(), text("Answer after the retry."), text("never sent"));
        var name = register("primary", primary);
        var convo = seededConversation(persistAgent(name, null));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals(List.of("Answer after the retry."), harness.tokens);
        assertEquals("Answer after the retry.", harness.completed.get());
        assertEquals(List.of("primary", "primary"), calls);
    }

    @Test
    void aFirstStreamedRoundFallbackOutOfCreditAfterThePrimaryRefusedIsLoggedAndBenchedOnce() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer after the fallback failed."));
        var secondary = serve("fallback", calls, outOfCredit(), text("never sent"));
        var primaryName = register("primary", primary);
        var fallbackName = register("fallback", secondary);
        var convo = seededConversation(persistAgent(primaryName, fallbackName));
        var events = new ArrayList<EventLogger.Captured>();

        var harness = capturing(e -> e.message().startsWith(fallbackName), events, () -> {
            var turn = stream(convo);
            assertTrue(turn.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
            return turn;
        });

        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("Answer after the fallback failed.", harness.completed.get());
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(List.of(fallbackName + " / " + MODEL + " failed after " + primaryName
                        + " refused the request as longer than the context window: HTTP 402: " + outOfCredit().body()),
                messagesStartingWith(events, fallbackName + " / "), "the resend answers in its place, so it is logged");
        assertEquals(1, messagesStartingWith(events, fallbackName + " is out of credit").size(),
                "noted once, though both round 1 and its recovery see it");
        assertTrue(SubscriptionUsage.isMarkedUnavailable(fallbackName, MODEL), "the fallback is benched");
    }

    @Test
    void aFirstStreamedRoundEndingOnTheFallbackOutOfCreditBehindTheRefusedResendBenchesItOnce() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), refusal(), text("never sent"));
        var secondary = serve("fallback", calls, serverError(), outOfCredit(), text("never sent"));
        var primaryName = register("primary", primary);
        var fallbackName = register("fallback", secondary);
        var convo = seededConversation(persistAgent(primaryName, fallbackName));
        var events = new ArrayList<EventLogger.Captured>();

        var harness = capturing(e -> e.message().startsWith(fallbackName), events, () -> {
            var turn = stream(convo);
            assertTrue(turn.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
            return turn;
        });

        assertNull(harness.completed.get());
        assertEquals("HTTP 402: " + outOfCredit().body(), harness.error.get().getMessage());
        assertEquals(List.of("primary", "fallback", "primary", "fallback"), calls, "exactly one recovery retry");
        assertEquals(1, messagesStartingWith(events, fallbackName + " is out of credit").size());
        assertTrue(SubscriptionUsage.isMarkedUnavailable(fallbackName, MODEL), "the fallback is benched");
    }

    @Test
    void anUnreadFirstStreamedRoundWhoseFallbackFailsWithA5xxAfterThePrimaryRefusedIsResentTrimmedToThePrimary()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer after the fallback failed."));
        var secondary = serve("fallback", calls, serverError());
        var primaryName = register("primary", primary);
        var fallbackName = register("fallback", secondary);
        var convo = seededConversation(persistAgent(primaryName, fallbackName));

        var outcome = onVirtualThread(() -> AgentRunner.runStreamingOnCallerThread(convo.agent, convo, CURRENT, null,
                new TurnOwnership.Acquire(new AtomicBoolean(), false), callbacks(), false, null));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Answer after the fallback failed.", false,
                List.of(), null, false), outcome);
        assertEquals(List.of("primary", "fallback", "fallback", "fallback", "fallback", "primary"), calls,
                "an unread call retries the fallback's 500 three times, as the sync engine does, then the primary is "
                        + "resent once");
        assertEquals(List.of("assistant:" + SHORT_ANSWER, "user:" + CURRENT, CLOCK),
                sentAfterSystem(primary.bodies.get(1)));
    }

    @Test
    void aFirstStreamedRoundLlamaCppRunsOutOfSharedMemoryIsRetriedUnchanged() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, llamaCppSharedMemoryRunsOut(), text("Answer after the retry."));
        var name = register("primary", primary);
        var convo = seededConversation(persistAgent(name, null));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("Answer after the retry.", harness.completed.get());
        assertEquals(List.of("primary", "primary"), calls);
        assertEquals(List.of("user:" + OLDEST, "assistant:" + SHORT_ANSWER, "user:" + CURRENT, CLOCK),
                sentAfterSystem(primary.bodies.get(1)), "the retry keeps the oldest history: the request fit");
        assertEquals(sent(primary.bodies.getFirst()), sent(primary.bodies.get(1)), "the same request, sent again");
    }

    @Test
    void aFirstStreamedEmptyReplyAfterARecoveryIsRetriedWithinTheBudget() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), emptyReply("length"), text("Answer within the budget."));
        var name = register("primary", primary);
        var convo = seededConversation(persistAgent(name, null));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("Answer within the budget.", harness.completed.get());
        assertEquals(List.of("primary", "primary", "primary"), calls);
        assertEquals(List.of("assistant:" + SHORT_ANSWER, "user:" + CURRENT, CLOCK, "user:" + ANSWER_NUDGE),
                sentAfterSystem(primary.bodies.get(2)), "the retry leaves out what the provider refused");
    }

    @Test
    void aFirstStreamedRoundRefusedTwiceShowsTheOperatorTheContextWindowMessage() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), refusal(), text("never sent"));
        var name = register("primary", primary);
        var convo = seededConversation(persistAgent(name, null));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.completed.get());
        assertEquals(contextWindowMessage(name), TurnFrames.error(harness.error.get()).get("content"));
        assertEquals(List.of("primary", "primary"), calls, "exactly one recovery retry");
    }

    @Test
    void aFirstStreamedRoundLlamaCppRefusesTwiceShowsTheMessageNamingItsSlotBesideTheWindowInSettings()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var refused = llamaCppUpFrontRefusal(STREAMED_REPORTED_WINDOW, 2 * STREAMED_REPORTED_WINDOW);
        var primary = serve("primary", calls, refused, refused, text("never sent"));
        var name = register("primary", primary);
        var convo = seededConversation(persistAgent(name, null), MIDDLE);

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.completed.get());
        assertEquals(twoWindowMessage(name, "40,960"), TurnFrames.error(harness.error.get()).get("content"));
        assertEquals(List.of("primary", "primary"), calls, "exactly one recovery retry");
    }

    @Test
    void aFirstStreamedRoundTriesTheAgentsFallbackBeforeTrimming() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("never sent"));
        var secondary = serve("fallback", calls, text("The fallback's larger window took it."));
        var primaryName = register("primary", primary);
        var fallbackName = register("fallback", secondary);
        var convo = seededConversation(persistAgent(primaryName, fallbackName));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("The fallback's larger window took it.", harness.completed.get());
        assertEquals(List.of("primary", "fallback"), calls);
        assertEquals(sent(primary.bodies.getFirst()), sent(secondary.bodies.getFirst()),
                "the fallback is sent the list the primary refused, untrimmed");
    }

    @Test
    void aChatWhoseEarlierPictureWasDeletedStillAnswers() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, text("Still here."));
        var convo = seededConversation(persistAgent(
                register("primary", primary, ",\"supportsVision\":true,\"supportsAudio\":true"), null));
        Files.delete(attachPictureAndVoiceNoteToTheOldestQuestion(convo));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("Still here.", harness.completed.get());
        assertEquals(List.of("primary"), calls);
        assertEquals(List.of("text", "input_audio"), firstQuestionParts(primary.bodies.getFirst()));
    }

    @Test
    void aFirstStreamedRoundWhosePictureFileIsGoneTellsTheFallbackThePictureIsMissing() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var picture = new AtomicReference<Path>();
        var primary = serve("primary", calls, () -> delete(picture.get()), refusal(), text("never sent"));
        var secondary = serve("fallback", calls, text("The fallback answered."));
        var primaryName = register("primary", primary, ",\"supportsVision\":true,\"supportsAudio\":true");
        // A fallback that takes the picture but not the voice note beside it is sent that question rebuilt, which
        // reads the picture's file again.
        var fallbackName = register("fallback", secondary, ",\"supportsVision\":true");
        var convo = seededConversation(persistAgent(primaryName, fallbackName));
        picture.set(attachPictureAndVoiceNoteToTheOldestQuestion(convo));

        var harness = stream(convo);

        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("The fallback answered.", harness.completed.get());
        assertEquals(List.of("primary", "fallback"), calls);
        assertEquals(List.of("text", "image_url", "input_audio"), firstQuestionParts(primary.bodies.getFirst()));
        assertEquals(List.of("text"), firstQuestionParts(secondary.bodies.getFirst()));
        assertEquals(List.of("[The image sent here as \"attachments/" + convo.id + "/" + picture.get().getFileName()
                + "\" is no longer in your workspace, so you cannot see it]"),
                firstQuestion(secondary.bodies.getFirst()).get(0).getAsJsonObject().get("text").getAsString().lines()
                        .filter(line -> line.startsWith("[The image")).toList());
    }

    @Test
    void aFirstStreamedRoundWhoseFallbackAskedAloneFailsWithA5xxIsResentTrimmedToThePrimary() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("Answer after the fallback failed."));
        var secondary = serve("fallback", calls, serverError(), text("never sent"));
        var primaryName = register("primary", primary);
        var fallbackName = register("fallback", secondary);
        var convo = seededConversation(persistAgent(primaryName, fallbackName));
        var builds = new AtomicInteger();

        var harness = streamFailingTheFirstBuildOf(fallbackName, builds, convo);

        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        assertEquals("Answer after the fallback failed.", harness.completed.get());
        assertEquals(2, builds.get(), "the failover's build, then the recovery's");
        assertEquals(List.of("primary", "fallback", "primary"), calls);
        assertEquals(sent(primary.bodies.getFirst()), sent(secondary.bodies.getFirst()),
                "the fallback asked alone is sent the list the primary refused, untrimmed");
        assertEquals(List.of("assistant:" + SHORT_ANSWER, "user:" + CURRENT, CLOCK),
                sentAfterSystem(primary.bodies.get(1)));
    }

    @Test
    void aFirstStreamedRoundWhoseFallbackAskedAloneFailsWithNothingToTrimEndsOnThatFailureWithNoResend()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls, refusal(), text("never sent"));
        var secondary = serve("fallback", calls, serverError(), text("never sent"));
        var primaryName = register("primary", primary);
        var fallbackName = register("fallback", secondary);
        var convo = conversation(persistAgent(primaryName, fallbackName), "web");
        var builds = new AtomicInteger();

        var harness = streamFailingTheFirstBuildOf(fallbackName, builds, convo);

        assertNull(harness.completed.get());
        assertEquals("HTTP 500: " + serverError().body(), harness.error.get().getMessage());
        assertEquals(2, builds.get(), "the failover's build, then the recovery's");
        assertEquals(List.of("primary", "fallback"), calls,
                "the question alone leaves the trim nothing to drop, so no resend follows the fallback's failure");
        assertEquals(List.of("user:" + CURRENT, CLOCK), sentAfterSystem(secondary.bodies.getFirst()));
    }

    // ─── a window the provider reported, on later turns (JF-1275) ──────────

    @Test
    void aLaterStreamedTurnIsTrimmedToTheWindowLlamaCppReportedBeforeItIsSentAndIsNotRefused() throws Exception {
        withoutSummaries();
        var calls = new CopyOnWriteArrayList<String>();
        var slot = serveSlot("primary", calls, llamaCppUpFrontRefusal(STREAMED_REPORTED_WINDOW, SLOT_COUNT),
                text("First answer."), text("Second answer."));
        var name = register("primary", slot, LARGE_WINDOW);
        var convo = seededConversation(persistAgent(name, null), LONG_BRIEF, SHORT_ANSWER);

        assertEquals("First answer.", streamedTurn(convo));
        assertEquals(STREAMED_REPORTED_WINDOW, contextWindowOfTheLatestReply(convo),
                "the refused turn's usage reads the window its refusal reported");
        assertEquals("Second answer.", streamedTurn(convo));

        assertEquals(List.of("primary", "primary", "primary"), calls, "the later turn is not refused");
        assertEquals(List.of("assistant:" + SHORT_ANSWER, "user:" + CURRENT, "assistant:First answer.",
                "user:" + CURRENT, CLOCK), sentAfterSystem(slot.bodies.get(2)),
                "the later turn leaves the long brief out before it is sent");
        assertEquals(STREAMED_REPORTED_WINDOW, contextWindowOfTheLatestReply(convo),
                "the later turn's usage reads the window the slot reported");
        assertEquals(LARGE_WINDOW, usageOfTheLatestReply(convo).get("listedWindow").getAsInt(),
                "beside the one Settings lists, so the chat's meter can tell the two apart");
    }

    @Test
    void aLaterSyncTurnIsTrimmedToTheWindowLlamaCppReportedBeforeItIsSentAndIsNotRefused() throws Exception {
        withoutSummaries();
        var calls = new CopyOnWriteArrayList<String>();
        var slot = serveSlot("primary", calls, llamaCppUpFrontRefusal(STREAMED_REPORTED_WINDOW, SLOT_COUNT),
                text("First answer."), text("Second answer."));
        var name = register("primary", slot, LARGE_WINDOW);
        var convo = seededConversation(persistAgent(name, null), LONG_BRIEF, SHORT_ANSWER);

        assertEquals("First answer.", syncTurn(convo));
        assertEquals("Second answer.", syncTurn(convo));

        assertEquals(List.of("primary", "primary", "primary"), calls, "the later turn is not refused");
        assertEquals(List.of("assistant:" + SHORT_ANSWER, "user:" + CURRENT, "assistant:First answer.",
                "user:" + CURRENT, CLOCK), sentAfterSystem(slot.bodies.get(2)),
                "the later turn leaves the long brief out before it is sent");
        assertEquals(STREAMED_REPORTED_WINDOW, contextWindowOfTheLatestReply(convo),
                "the later turn's usage reads the window the slot reported");
    }

    @Test
    void aFallbackAnsweringALaterStreamedTurnWhoseNewestMessageIsOverTheLearnedWindowIsSentTheWholeReplyCap()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var slot = serve("primary", calls, llamaCppUpFrontRefusal(REPORTED_WINDOW, 2 * REPORTED_WINDOW));
        var spare = serve("fallback", calls, text("First answer."), text("Second answer."));

        var refused = aLaterTurnOverTheLearnedWindow(slot, spare, convo -> streamedTurn(convo, LONG_QUESTION));

        assertEquals(List.of("primary", "fallback", "primary", "fallback"), calls);
        assertEquals(4096, maxTokens(spare.bodies.get(1)),
                "the cap the window Settings lists leaves the reply, as on a turn before the slot reported its own: "
                        + "the learned one would leave the fallback 256");
        assertEquals(4096, maxTokens(refused), "the slot refuses the prompt whatever the cap, so it is sent the same");
    }

    @Test
    void aFallbackAnsweringALaterSyncTurnWhoseNewestMessageIsOverTheLearnedWindowIsSentTheWholeReplyCap()
            throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var slot = serve("primary", calls, llamaCppUpFrontRefusal(REPORTED_WINDOW, 2 * REPORTED_WINDOW));
        var spare = serve("fallback", calls, text("First answer."), text("Second answer."));

        var refused = aLaterTurnOverTheLearnedWindow(slot, spare, convo -> syncTurn(convo, LONG_QUESTION));

        assertEquals(List.of("primary", "fallback", "primary", "fallback"), calls);
        assertEquals(4096, maxTokens(spare.bodies.get(1)),
                "the cap the window Settings lists leaves the reply, as on a turn before the slot reported its own: "
                        + "the learned one would leave the fallback 256");
        assertEquals(4096, maxTokens(refused), "the slot refuses the prompt whatever the cap, so it is sent the same");
    }

    private interface Turn {
        String run(Conversation convo) throws Exception;
    }

    /**
     * Runs a first turn {@code slot} refuses with a window of {@link #REPORTED_WINDOW} and {@code spare} answers, then
     * {@code later}, whose newest message is over that window; returns the later turn's request to the slot, after
     * checking the slot's window was learned and the later request trimmed to it as far as it goes.
     */
    private String aLaterTurnOverTheLearnedWindow(ScriptedLlm slot, ScriptedLlm spare, Turn later) throws Exception {
        withoutSummaries();
        var name = register("primary", slot);
        var convo = seededConversation(persistAgent(name, register("fallback", spare)));

        assertEquals("First answer.", streamedTurn(convo));
        assertEquals(REPORTED_WINDOW, ReportedWindows.of(name, MODEL), "precondition: the refusal taught the window");
        assertEquals("Second answer.", later.run(convo));

        var refused = slot.bodies.get(1);
        var sent = sent(refused);
        assertFalse(sent.contains("user:" + OLDEST), "precondition: the later turn is trimmed to the learned window");
        assertTrue(sent.contains("user:" + LONG_QUESTION),
                "precondition: the newest message, over the window, stays: " + sent);
        return refused;
    }

    @Test
    void aLaterTurnOnAProviderThatReportedNoWindowIsSentWholeAndRefusedOnceAsBefore() throws Exception {
        withoutSummaries();
        var calls = new CopyOnWriteArrayList<String>();
        var slot = serveSlot("primary", calls, refusal(), text("First answer."), text("Second answer."));
        var name = register("primary", slot, LARGE_WINDOW);
        var convo = seededConversation(persistAgent(name, null), LONG_BRIEF, SHORT_ANSWER);

        assertEquals("First answer.", streamedTurn(convo));
        assertEquals("Second answer.", streamedTurn(convo));

        assertEquals(List.of("primary", "primary", "primary", "primary"), calls,
                "each turn is refused once and resent smaller");
        assertEquals("user:" + LONG_BRIEF, sentAfterSystem(slot.bodies.get(2)).getFirst(),
                "the later turn is sent with the long brief, which the catalog's window takes");
        assertEquals(LARGE_WINDOW, contextWindowOfTheLatestReply(convo));
        assertFalse(usageOfTheLatestReply(convo).has("listedWindow"), "the window recorded is the one Settings lists");
    }

    @Test
    void aLaterTurnWithSummariesOnSendsTheSlotNothingOverTheWindowItReported() throws Exception {
        var kinds = new CopyOnWriteArrayList<String>();
        var slot = serveSizedSlot(kinds, STREAMED_REPORTED_WINDOW, text("First answer."), text("Second answer."));
        var name = register("primary", slot, LARGE_WINDOW);
        var convo = seededExchanges(persistAgent(name, null), 8);

        assertEquals("First answer.", streamedTurn(convo));
        assertEquals("Second answer.", streamedTurn(convo));

        assertEquals(List.of("refused", "turn", "summary", "summary", "summary", "turn"), kinds,
                "after the one refusal that taught the window, each summary call and the turn fit it");
        assertEquals(3, storedSummaries(convo), "the oldest half of the history, then the rest within the window");
    }

    @Test
    void aSlotNoLargerThanTheSummarysCapStillGetsSummariesFittedToTheRoomItLeaves() throws Exception {
        // As the default cap of 8,192 on a slot of 8,192, a pool of 32,768 shared by four, at a size that leaves a
        // conversation room beside this agent's system prompt and tools.
        ConfigService.set(SessionCompactor.MAX_TOKENS_KEY, String.valueOf(CAPPED_SLOT));
        try {
            var kinds = new CopyOnWriteArrayList<String>();
            var slot = serveSizedSlot(kinds, CAPPED_SLOT, text("First answer."), text("Second answer."));
            var name = register("primary", slot, LARGE_WINDOW);
            var convo = seededExchanges(persistAgent(name, null), 8, MEDIUM_EXCHANGE_TEXT);

            assertEquals("First answer.", streamedTurn(convo));
            assertEquals("Second answer.", streamedTurn(convo));

            assertEquals(List.of("refused", "turn", "summary", "turn"), kinds,
                    "after the one refusal that taught the window, the summary call and the turn fit it");
            assertEquals(1, storedSummaries(convo));
            var summaryCaps = slot.bodies.stream().filter(b -> b.contains("being compacted"))
                    .map(ContextOverflowRecoveryTest::maxTokens).toList();
            assertEquals(1, summaryCaps.size());
            assertTrue(summaryCaps.getFirst() < CAPPED_SLOT - 8_192,
                    "the summary's cap is lowered to the room its prompt of over 8,192 leaves: " + summaryCaps);
        } finally {
            ConfigService.delete(SessionCompactor.MAX_TOKENS_KEY);
        }
    }

    @Test
    void aSummarysCheckOnASlotThatReportedItsWindowIsCappedAtTheRoomItLeavesLessTheMargin() throws Exception {
        ConfigService.set(SessionCompactor.MAX_TOKENS_KEY, String.valueOf(CAPPED_SLOT));
        ConfigService.set(SessionCompactor.CHECK_SUMMARY_KEY, "true");
        try {
            var kinds = new CopyOnWriteArrayList<String>();
            var slot = serveSizedSlot(kinds, CAPPED_SLOT, text("First answer."), text("Second answer."));
            var name = register("primary", slot, LARGE_WINDOW);
            var convo = seededExchanges(persistAgent(name, null), 8, MEDIUM_EXCHANGE_TEXT);

            assertEquals("First answer.", streamedTurn(convo));
            assertEquals("Second answer.", streamedTurn(convo));

            assertEquals(List.of("refused", "turn", "summary", "check", "turn"), kinds);
            var checks = slot.bodies.stream().filter(b -> b.contains(SUMMARY_CHECK)).toList();
            assertEquals(1, checks.size());
            int counted = inTheSlotsTokens(name, checks.getFirst());
            assertTrue(counted + 512 + 256 < CAPPED_SLOT,
                    "precondition: the check leaves the reply more than the floor: " + counted);
            assertEquals(CAPPED_SLOT - counted - 512, maxTokens(checks.getFirst()),
                    "the window the slot reported less the check in its tokens, less the 512-token margin");
        } finally {
            ConfigService.delete(SessionCompactor.MAX_TOKENS_KEY);
        }
    }

    /**
     * A request of system and user text alone, as a check or merge call sends, counted as JClaw counts it in the tokens of
     * {@code provider}'s {@link #MODEL}: the estimate converted by the count of the request the provider refused.
     */
    private static int inTheSlotsTokens(String provider, String body) {
        var request = JsonParser.parseString(body).getAsJsonObject();
        assertFalse(request.has("tools") && !request.getAsJsonArray("tools").isEmpty(), "precondition: no tools");
        var messages = request.getAsJsonArray("messages").asList().stream().map(JsonElement::getAsJsonObject)
                .map(m -> switch (m.get("role").getAsString()) {
                    case "system" -> ChatMessage.system(m.get("content").getAsString());
                    case "user" -> ChatMessage.user(m.get("content").getAsString());
                    default -> throw new AssertionError("precondition: system and user text alone: " + body);
                })
                .toList();
        var raw = TokenUsageEstimator.estimateChatRequest(MODEL, messages, List.of());
        assertTrue(raw.modelMatched(), "precondition: " + MODEL + " is estimated on its own encoding");
        return (int) Math.ceil(ContextWindowManager.adjustedPromptTokens(provider, MODEL, raw)
                / ReportedWindows.estimatePerToken(provider, MODEL, 1.0));
    }

    @Test
    void aRefusedStreamedTurnThatEndsOnItsErrorReplyRecordsTheWindowTheSlotReportedInItsUsage() throws Exception {
        withoutSummaries();
        var calls = new CopyOnWriteArrayList<String>();
        var refused = llamaCppUpFrontRefusal(STREAMED_REPORTED_WINDOW, SLOT_COUNT);
        var slot = serve("primary", calls, toolCall("tc1"), refused, refused);
        var name = register("primary", slot, LARGE_WINDOW);
        var convo = seededConversation(persistAgent(name, null), SHORT_ANSWER);

        var reply = unreadStreamedTurn(convo);

        assertEquals(twoWindowMessage(name, "40,960", "1,000,000"), reply);
        assertEquals(List.of("primary", "primary", "primary"), calls,
                "the tool round, the round the slot refused, and its resend, refused too");
        var usage = usageOfTheLatestReply(convo);
        assertEquals(STREAMED_REPORTED_WINDOW, usage.get("contextWindow").getAsInt(),
                "the error reply's usage, of the round before the refusal, reads the window the refusal reported");
        assertEquals(LARGE_WINDOW, usage.get("listedWindow").getAsInt());
    }

    // ─── the reply's room on a resend (JF-1275) ─────────────────────────────

    @Test
    void aResendSizedByASlotCountingFewerTokensThanTheEstimateKeepsTheModelsWholeReplyCap() throws Exception {
        var history = List.of(ChatMessage.system(SYSTEM), ChatMessage.user(OLDEST), ChatMessage.assistant(SHORT_ANSWER),
                ChatMessage.user(LONG_QUESTION));
        int question = estimate(List.of(ChatMessage.system(SYSTEM), ChatMessage.user(LONG_QUESTION)));
        assertTrue(question > NARROW_SLOT - 4096 - 512 && question < 0.75 * (NARROW_SLOT - 4096) * 1.5,
                "precondition: the resend keeps the question, which leaves the reply under 4,096 of the reported "
                        + "window taken in the estimate's tokens: " + question);
        var calls = new CopyOnWriteArrayList<String>();
        var primary = serve("primary", calls,
                llamaCppUpFrontRefusal(NARROW_SLOT, (int) (estimate(history) / 1.5)), text("Answer."));

        var outcome = runSyncLoop(provider("primary", primary), null, "web", history);

        assertEquals("Answer.", outcome.content());
        assertEquals(List.of("primary", "primary"), calls);
        assertEquals("user:" + LONG_QUESTION, sent(primary.bodies.get(1)).getLast(), "the resend keeps the question");
        assertEquals(4096, maxTokens(primary.bodies.get(1)),
                "in the slot's own tokens, two thirds of the estimate's, the resend leaves the reply its whole cap");
    }

    // ─── the trim itself ─────────────────────────────────────────────────────

    @Test
    void theRetryBudgetIsTighterThanAnEstimateThatAlreadyFitTheWindow() throws Exception {
        var messages = history();
        var estimate = TokenUsageEstimator.estimateChatRequest(MODEL, messages, List.of()).promptTokens();

        int budget = overflowBudget(messages, offlineProvider());

        assertTrue(estimate < WINDOW / 2, "precondition: the estimate says the list fits, got " + estimate);
        assertEquals((int) (estimate * 0.75), budget);
    }

    @Test
    void theRetryBudgetOfAListOverTheWindowIsAQuarterUnderTheTrimTarget() throws Exception {
        var messages = new ArrayList<>(history());
        messages.add(1, ChatMessage.user("Harbour ledger entry. ".repeat(30_000)));

        int budget = overflowBudget(messages, offlineProvider());

        assertEquals((int) ((WINDOW - 4096) * 0.75), budget);
    }

    @Test
    void theRetryBudgetConvertsTheReportedWindowByTheProvidersOwnCount() throws Exception {
        var messages = history();
        int estimate = estimate(messages);

        int budget = overflowBudget(messages, offlineProvider(),
                offlineRefusal("jf127-offline", REPORTED_WINDOW, 2 * estimate));

        assertEquals((int) ((REPORTED_WINDOW - 4096) / 2 * 0.75), budget,
                "the provider counted twice the estimate, so its window holds half as many of the estimate's tokens");
    }

    @Test
    void aReportedWindowWithoutAPromptCountIsTakenInTheEstimatesTokens() throws Exception {
        var messages = history();
        assertTrue(estimate(messages) > REPORTED_WINDOW, "precondition: the estimate is over the reported window");

        int budget = overflowBudget(messages, offlineProvider(),
                offlineRefusal("jf127-offline", REPORTED_WINDOW, null));

        assertEquals((int) ((REPORTED_WINDOW - 4096) * 0.75), budget);
    }

    @Test
    void theRetryBudgetTakesNoCeilingFromTheSettingsWindowARefusalCarriesWithoutAReportedOne() throws Exception {
        var messages = history();
        var settingsOnly = new Failure(Remedy.CONTEXT_WINDOW_EXCEEDED, "jf127-offline", MODEL, null, REPORTED_WINDOW,
                null, null);

        int budget = overflowBudget(messages, offlineProvider(), settingsOnly);

        assertEquals(overflowBudget(messages, offlineProvider()), budget,
                "only a window the provider reported binds the resend; the catalog's is read from the catalog itself");
    }

    @Test
    void aReportedWindowLargerThanTheCatalogsLeavesTheCatalogsCeiling() throws Exception {
        var messages = new ArrayList<>(history());
        messages.add(1, ChatMessage.user("Harbour ledger entry. ".repeat(30_000)));
        int estimate = estimate(messages);

        int budget = overflowBudget(messages, offlineProvider(), offlineRefusal("jf127-offline", 2 * WINDOW, estimate));

        assertEquals((int) ((WINDOW - 4096) * 0.75), budget);
    }

    @Test
    void aProviderCountingFewerTokensThanTheEstimateHoldsMoreOfThemThanItsWindowLessTheReply() throws Exception {
        var messages = history();
        int estimate = estimate(messages);
        int slot = REPORTED_WINDOW - 4096;
        assertTrue(estimate > 2 * slot, "precondition: the provider counts fewer tokens than the estimate");

        int budget = overflowBudget(messages, offlineProvider(),
                offlineRefusal("jf127-offline", REPORTED_WINDOW, 2 * slot));

        assertEquals((int) (estimate / 2 * 0.75), budget,
                "the provider counted the request at twice the slot, so the slot holds half the estimate, more than "
                        + "the slot itself");
    }

    @Test
    void aProviderCountingFewerTokensThanTheEstimateStillHoldsMoreOfThemOnceItsWindowIsLearned() throws Exception {
        var messages = history();
        int estimate = estimate(messages);
        int slot = REPORTED_WINDOW - 4096;
        var provider = offlineProviderThatReported(REPORTED_WINDOW);

        int budget = overflowBudget(messages, provider,
                offlineRefusal(provider.config().name(), REPORTED_WINDOW, 2 * slot));

        assertEquals((int) (estimate / 2 * 0.75), budget,
                "the refusal's own count converts the window it reports, which the provider learned from it raw");
    }

    @Test
    void aRefusalReportingNoWindowIsResentWithinTheWindowTheProviderReportedEarlier() throws Exception {
        var messages = history();
        assertTrue(estimate(messages) > REPORTED_WINDOW, "precondition: the estimate is over the reported window");
        var provider = offlineProviderThatReported(REPORTED_WINDOW);
        var settingsOnly = new Failure(Remedy.CONTEXT_WINDOW_EXCEEDED, provider.config().name(), MODEL, null, WINDOW,
                null, null);

        int budget = overflowBudget(messages, provider, settingsOnly);

        assertEquals((int) ((REPORTED_WINDOW - 4096) * 0.75), budget);
    }

    @Test
    void aSyncCallTheSlotRefusesTeachesTheProviderTheWindowItReported() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var slot = serve("primary", calls, llamaCppUpFrontRefusal(REPORTED_WINDOW, 2 * REPORTED_WINDOW));
        var provider = provider("primary", slot);

        assertThrows(LlmProvider.LlmException.class,
                () -> provider.chat(MODEL, history(), null, null, null, null));

        assertEquals(REPORTED_WINDOW, ReportedWindows.of(provider.config().name(), MODEL));
    }

    @Test
    void aWindowTheFallbackReportedIsLearnedForTheFallbackAlone() throws Exception {
        var history = history(MIDDLE);
        var calls = new CopyOnWriteArrayList<String>();
        var primary = provider("primary", serve("primary", calls, refusal(), text("Answer.")));
        var secondary = provider("fallback", serve("fallback", calls,
                llamaCppUpFrontRefusal(REPORTED_WINDOW, 2 * estimate(history)), text("never sent")));

        runSyncLoop(primary, secondary, "web", history);

        assertNull(ReportedWindows.of(primary.config().name(), MODEL));
        assertEquals(REPORTED_WINDOW, ReportedWindows.of(secondary.config().name(), MODEL));
    }

    @Test
    void aRefusalByAnotherProviderKeepsNoCountForEither() throws Exception {
        var refusedBy = offlineProviderThatReported(REPORTED_WINDOW);
        var resentTo = offlineProviderThatReported(REPORTED_WINDOW);
        var refusal = offlineRefusal(refusedBy.config().name(), REPORTED_WINDOW, 2 * estimate(history()));

        trimForRetry(resentTo, history(), refusal);

        assertEquals(1.0, estimatePerToken(refusedBy), "its count is of a request it was never sent");
        assertEquals(1.0, estimatePerToken(resentTo), "its window was not the one the count was measured against");
        trimForRetry(refusedBy, history(), refusal);
        assertNotEquals(1.0, estimatePerToken(refusedBy), "the refusing provider's own resend keeps its count");
    }

    @Test
    void aConvertedWindowPastTheIntRangeLeavesTheBudgetAsWithNoRefusal() throws Exception {
        var messages = history();

        int budget = overflowBudget(messages, offlineProvider(),
                offlineRefusal("jf127-offline", Integer.MAX_VALUE, 1));

        assertEquals(overflowBudget(messages, offlineProvider()), budget);
    }

    @Test
    void aWindowAnotherProviderReportedLeavesTheBudgetAsWithNoRefusal() throws Exception {
        var messages = history();

        int budget = overflowBudget(messages, offlineProvider(),
                offlineRefusal("jf127-another-provider", REPORTED_WINDOW, 2 * estimate(messages)));

        assertEquals(overflowBudget(messages, offlineProvider()), budget);
    }

    @Test
    void anOversizedToolResultIsTruncatedBeforeAnyHistoryIsDropped() throws Exception {
        var big = "row,value\n".repeat(3_000);
        var messages = List.of(ChatMessage.system(SYSTEM), ChatMessage.user("Old question."),
                ChatMessage.assistant("Old answer."), ChatMessage.user(CURRENT),
                ChatMessage.assistant("", List.of(call("tc1"))), ChatMessage.toolResult("tc1", "lookup", big));
        int budget = TokenUsageEstimator.estimateChatRequest(MODEL, messages, List.of()).promptTokens() / 2;

        var trimmed = trimToBudget(messages, budget);

        assertEquals(messages.subList(0, 5), trimmed.subList(0, 5), "no message is dropped");
        assertEquals(ContextWindowManager.truncateToolResultContent(big, 500, 500), trimmed.get(5).content());
        assertEquals("tc1", trimmed.get(5).toolCallId());
    }

    @Test
    void aToolCallIsDroppedTogetherWithItsResultsAndTheQuestionAndLastRoundStay() throws Exception {
        var messages = List.of(ChatMessage.system(SYSTEM), ChatMessage.user("Old question."),
                ChatMessage.assistant("", List.of(call("tcA"), call("tcB"))),
                ChatMessage.toolResult("tcA", "lookup", "first result"),
                ChatMessage.toolResult("tcB", "lookup", "second result"),
                ChatMessage.user(CURRENT),
                ChatMessage.assistant("", List.of(call("tcC"))),
                ChatMessage.toolResult("tcC", "lookup", "latest result"));

        var trimmed = trimToBudget(messages, 1);

        assertEquals(List.of(ChatMessage.system(SYSTEM + "\n\n" + leftOut(4)), messages.get(5), messages.get(6),
                messages.get(7)), trimmed);
    }

    @Test
    void theQuestionAndTheClockAfterItStayAsOneUserTurn() throws Exception {
        var messages = List.of(ChatMessage.system(SYSTEM), ChatMessage.user("Old question."),
                ChatMessage.assistant("Old answer."), ChatMessage.user(CURRENT),
                ChatMessage.user(CurrentTimeInjector.block()),
                ChatMessage.assistant("", List.of(call("tc1"))), ChatMessage.toolResult("tc1", "lookup", "result"));

        var trimmed = trimToBudget(messages, 1);

        assertEquals(List.of(ChatMessage.system(SYSTEM + "\n\n" + leftOut(2)), messages.get(3), messages.get(4),
                messages.get(5), messages.get(6)), trimmed);
    }

    @Test
    void aListAlreadyWithinTheBudgetIsLeftAlone() throws Exception {
        var messages = history();
        int estimate = TokenUsageEstimator.estimateChatRequest(MODEL, messages, List.of()).promptTokens();

        assertNull(trimToBudget(messages, estimate), "at the budget nothing is removed");
        assertEquals(List.of(ChatMessage.system(TRIMMED_SYSTEM), messages.get(2), messages.get(3)),
                trimToBudget(messages, estimate - 1), "one token over it, the oldest message goes");
    }

    @Test
    void aListWithNothingToRemoveReportsSo() throws Exception {
        var messages = List.of(ChatMessage.system(SYSTEM), ChatMessage.user(CURRENT));

        assertNull(trimToBudget(messages, 1));
    }

    // ─── fixtures ────────────────────────────────────────────────────────────

    private static List<ChatMessage> history() {
        return history(SHORT_ANSWER);
    }

    private static List<ChatMessage> history(String answer) {
        return List.of(ChatMessage.system(SYSTEM), ChatMessage.user(OLDEST),
                ChatMessage.assistant(answer), ChatMessage.user(CURRENT));
    }

    /** What {@code messages} estimate to, as the turn's model is sent them with no tools. */
    private static int estimate(List<ChatMessage> messages) {
        return TokenUsageEstimator.estimateChatRequest(MODEL, messages, List.of()).promptTokens();
    }

    private static String contextWindowMessage(String provider) {
        return "**What broke** — The request was longer than the context window of " + MODEL + " on " + provider
                + " (100,000 tokens).\n\n"
                + "**What to check** — Everything counts toward that limit, not just your last message: the system "
                + "prompt, standing orders, recalled memories, tool results and the whole conversation so far.\n\n"
                + "**How to retry** — Compact or start a fresh conversation, or switch to a model with a larger "
                + "context window.";
    }

    /** The message for a refusal from a server whose window, {@code server} tokens, is below the catalog's. */
    private static String twoWindowMessage(String provider, String server) {
        return twoWindowMessage(provider, server, "100,000");
    }

    private static String twoWindowMessage(String provider, String server, String settings) {
        return "**What broke** — The request was longer than the context window of " + MODEL + " on " + provider
                + ": the server allows " + server + " tokens, less than the " + settings
                + " set in Settings → Providers.\n\n"
                + "**What to check** — Everything counts toward that limit, not just your last message: the system "
                + "prompt, standing orders, recalled memories, tool results and the whole conversation so far.\n\n"
                + "**How to retry** — Lower the model's context window in Settings → Providers to " + server
                + " or less, or raise the server's context size.";
    }

    private record Reply(int status, String body) {}

    private static Reply refusal() {
        return new Reply(400, """
                {"error":{"message":"This model's maximum context length is 100000 tokens. However, your messages \
                resulted in 100500 tokens.","type":"invalid_request_error","param":"messages","code":"context_length_exceeded"}}""");
    }

    /** llama.cpp's refusal of a prompt longer than the slot's context (server-context.cpp at 90a6562cd). */
    private static Reply llamaCppUpFrontRefusal() {
        return llamaCppUpFrontRefusal(100_000, 100_500);
    }

    /** {@link #llamaCppUpFrontRefusal()} from a slot of {@code window} tokens, for a prompt of {@code prompt}. */
    private static Reply llamaCppUpFrontRefusal(int window, int prompt) {
        return new Reply(400, """
                {"error":{"code":400,"message":"request (%d tokens) exceeds the available context size \
                (%d tokens), try increasing it","type":"exceed_context_size_error","n_prompt_tokens":%d,\
                "n_ctx":%d}}""".formatted(prompt, window, prompt, window));
    }

    /**
     * llama.cpp's shared KV pool running out after the stream opened: its first frame carries no text, then the
     * error frame for every slot then processing, then the end of the stream (server-context.cpp at 90a6562cd).
     */
    private static Reply llamaCppSharedMemoryRunsOut() {
        return new Reply(200, "data: {\"id\":\"c1\",\"model\":\"" + MODEL + "\",\"choices\":[{\"index\":0,"
                + "\"delta\":{\"role\":\"assistant\",\"content\":null}}]}\n\n"
                + "data: {\"error\":{\"code\":500,\"message\":\"Context size has been exceeded.\","
                + "\"type\":\"server_error\"}}\n\n");
    }

    /** A stream that sends {@code delta} and then fails with a server error frame. */
    private static Reply textThenServerError(String delta) {
        return new Reply(200, "data: {\"id\":\"c1\",\"model\":\"" + MODEL + "\",\"choices\":[{\"index\":0,"
                + "\"delta\":{\"role\":\"assistant\",\"content\":\"" + delta + "\"}}]}\n\n"
                + "data: {\"error\":{\"code\":500,\"message\":\"The server had an error.\","
                + "\"type\":\"server_error\"}}\n\n");
    }

    /** A stream that sends {@code thinking} as reasoning, no reply text, and then fails with a server error frame. */
    private static Reply reasoningThenServerError(String thinking) {
        return new Reply(200, "data: {\"id\":\"c1\",\"model\":\"" + MODEL + "\",\"choices\":[{\"index\":0,"
                + "\"delta\":{\"role\":\"assistant\",\"reasoning_content\":\"" + thinking + "\"}}]}\n\n"
                + "data: {\"error\":{\"code\":500,\"message\":\"The server had an error.\","
                + "\"type\":\"server_error\"}}\n\n");
    }

    /** {@link #textThenServerError} whose error frame refuses the request for length. */
    private static Reply textThenServerErrorRefusingForLength(String delta) {
        return new Reply(200, "data: {\"id\":\"c1\",\"model\":\"" + MODEL + "\",\"choices\":[{\"index\":0,"
                + "\"delta\":{\"role\":\"assistant\",\"content\":\"" + delta + "\"}}]}\n\n"
                + "data: {\"error\":{\"message\":\"This model's maximum context length is 100000 tokens.\","
                + "\"type\":\"server_error\",\"code\":\"context_length_exceeded\"}}\n\n");
    }

    private static Reply serverError() {
        return new Reply(500, """
                {"error":{"message":"The server had an error while processing your request.","type":"server_error"}}""");
    }

    /** A 500 carrying a refusal-for-length code, which the classifier reads as a refusal for length whatever the status. */
    private static Reply serverErrorRefusingForLength() {
        return new Reply(500, """
                {"error":{"message":"This model's maximum context length is 100000 tokens.","type":"server_error",\
                "code":"context_length_exceeded"}}""");
    }

    /** A 402, which benches the provider as out of credit. */
    private static Reply outOfCredit() {
        return new Reply(402, """
                {"error":{"message":"Insufficient credits on this account.","type":"insufficient_quota"}}""");
    }

    private static Reply unauthorized() {
        return new Reply(401, """
                {"error":{"message":"Incorrect API key provided.","type":"invalid_request_error","code":"invalid_api_key"}}""");
    }

    /** A 400 refusing the request's picture, which the sync loop answers by sending it again as its caption. */
    private static Reply pictureRefused() {
        return new Reply(400, """
                {"error":{"message":"Invalid image: the image format is not supported.","type":"invalid_request_error",\
                "param":"messages","code":"invalid_image_format"}}""");
    }

    private static Reply otherClientError() {
        return new Reply(400, """
                {"error":{"message":"Invalid value for 'temperature'.","type":"invalid_request_error",\
                "param":"temperature","code":"invalid_value"}}""");
    }

    /** {@link #text} for content of any characters, escaped for its JSON body. */
    private static Reply textJson(String content) {
        return new Reply(200, """
                {"choices":[{"index":0,"message":{"role":"assistant","content":%s},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":5}}""".formatted(new JsonPrimitive(content)));
    }

    private static Reply text(String content) {
        return new Reply(200, """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":5}}""".formatted(content));
    }

    /** A reply with no content and no tool call, as when reasoning spent the whole output budget. */
    private static Reply emptyReply(String finishReason) {
        return new Reply(200, """
                {"choices":[{"index":0,"message":{"role":"assistant","content":""},"finish_reason":"%s"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":5}}""".formatted(finishReason));
    }

    private static Reply toolCall(String id) {
        return new Reply(200, """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[{"id":"%s",\
                "type":"function","function":{"name":"jf127_lookup","arguments":"{}"}}]},"finish_reason":"tool_calls"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":5}}""".formatted(id));
    }

    private static ToolCall call(String id) {
        return new ToolCall(id, "function", new FunctionCall("lookup", "{}"));
    }

    /** A chat endpoint answering each request with the next scripted reply, recording what it was sent. */
    private record ScriptedLlm(HttpServer server, List<String> bodies) {
        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }
    }

    private ScriptedLlm serve(String label, List<String> calls, Reply... replies) throws IOException {
        return serve(label, calls, () -> {}, replies);
    }

    /** {@link #serve} that runs {@code onRequest} once each request has arrived, before it is answered. */
    private ScriptedLlm serve(String label, List<String> calls, Runnable onRequest, Reply... replies)
            throws IOException {
        var next = new AtomicInteger();
        return serveAnswering(label, calls, onRequest,
                _ -> replies[Math.min(next.getAndIncrement(), replies.length - 1)]);
    }

    /**
     * A slot with no room for {@link #LONG_BRIEF}: every request carrying it gets {@code refusal}, as llama.cpp refuses a
     * prompt over its window whatever the request before it was, and the others get the next of {@code answers}.
     */
    private ScriptedLlm serveSlot(String label, List<String> calls, Reply refusal, Reply... answers)
            throws IOException {
        var next = new AtomicInteger();
        return serveAnswering(label, calls, () -> {}, body -> body.contains("The long brief about the harbour survey.")
                ? refusal
                : answers[Math.min(next.getAndIncrement(), answers.length - 1)]);
    }

    /** The opening of the instructions a summary's check call sends (JF-418). */
    private static final String SUMMARY_CHECK = "A summary of part of a conversation is being checked";

    /**
     * A llama.cpp slot of {@code window} tokens that counts a request as a quarter of its body's characters, more than
     * the estimate does: one over the window gets its refusal with that count, a summary or check call a summary, and a
     * turn the next of {@code answers}. {@code kinds} records which each request got.
     */
    private ScriptedLlm serveSizedSlot(List<String> kinds, int window, Reply... answers) throws IOException {
        var next = new AtomicInteger();
        var summaries = new AtomicInteger();
        return serveAnswering("primary", new CopyOnWriteArrayList<>(), () -> {}, body -> {
            int count = body.length() / 4;
            if (count > window) {
                kinds.add("refused");
                return llamaCppUpFrontRefusal(window, count);
            }
            if (body.contains("The conversation so far is being compacted")) {
                kinds.add("summary");
                return textJson(SummaryFixture.asSummary("Summary " + summaries.incrementAndGet() + "."));
            }
            if (body.contains(SUMMARY_CHECK)) {
                kinds.add("check");
                return textJson(SummaryFixture.asSummary("Checked summary " + summaries.get() + "."));
            }
            kinds.add("turn");
            return answers[Math.min(next.getAndIncrement(), answers.length - 1)];
        });
    }

    /** A chat endpoint answering each request with what {@code answer} makes of its body. */
    private ScriptedLlm serveAnswering(String label, List<String> calls, Runnable onRequest,
                                       Function<String, Reply> answer) throws IOException {
        var bodies = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            calls.add(label);
            onRequest.run();
            var reply = answer.apply(body);
            if (reply.status() == 200 && reply.body().startsWith("data: ")) {
                var frames = reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, frames.length);
                exchange.getResponseBody().write(frames);
                exchange.close();
                return;
            }
            if (reply.status() == 200) {
                LlmReplyFixture.send(exchange, reply.body());
                return;
            }
            var bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        servers.add(server);
        return new ScriptedLlm(server, bodies);
    }

    private OpenAiProvider provider(String label, ScriptedLlm llm) {
        var name = "jf127-" + label + "-" + System.nanoTime();
        providers.add(name);
        return new OpenAiProvider(new ProviderConfig(name, llm.baseUrl(), "sk-test",
                List.of(new ModelInfo(MODEL, "Test", WINDOW, 4096, false))));
    }

    /** An offline provider of its own that has reported a window of {@code window} for {@link #MODEL}. */
    private OpenAiProvider offlineProviderThatReported(int window) {
        var name = "jf127-offline-" + System.nanoTime();
        providers.add(name);
        ReportedWindows.learn(new Failure(Remedy.CONTEXT_WINDOW_EXCEEDED, name, MODEL, null, WINDOW, window, null));
        return new OpenAiProvider(new ProviderConfig(name, "http://127.0.0.1:1/v1", "sk-test",
                List.of(new ModelInfo(MODEL, "Test", WINDOW, 4096, false))));
    }

    private static OpenAiProvider offlineProvider() {
        return new OpenAiProvider(new ProviderConfig("jf127-offline", "http://127.0.0.1:1/v1", "sk-test",
                List.of(new ModelInfo(MODEL, "Test", WINDOW, 4096, false))));
    }

    private String register(String label, ScriptedLlm llm) {
        return register(label, llm, "");
    }

    /** {@link #register(String, ScriptedLlm)} for a model listed with {@code capabilities}, JSON members led by a comma. */
    private String register(String label, ScriptedLlm llm, String capabilities) {
        return register(label, llm, WINDOW, capabilities);
    }

    /** {@link #register(String, ScriptedLlm)} for a model listed with a window of {@code window}. */
    private String register(String label, ScriptedLlm llm, int window) {
        return register(label, llm, window, "");
    }

    private String register(String label, ScriptedLlm llm, int window, String capabilities) {
        var name = "jf127-" + label + "-" + System.nanoTime();
        providers.add(name);
        registered.add(name);
        ConfigService.set("provider." + name + ".baseUrl", llm.baseUrl());
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
        ConfigService.set("provider." + name + ".models", "[{\"id\":\"" + MODEL + "\",\"name\":\"Test\",\"contextWindow\":"
                + window + ",\"maxTokens\":4096" + capabilities + "}]");
        ProviderRegistry.refresh();
        return name;
    }

    private static Agent persistAgent(String provider, String fallbackProvider) {
        var agent = new Agent();
        agent.name = "jf127-agent-" + System.nanoTime();
        agent.modelProvider = provider;
        agent.modelId = MODEL;
        if (fallbackProvider != null) {
            agent.fallbackProvider = fallbackProvider;
            agent.fallbackModelId = MODEL;
        }
        agent.enabled = true;
        agent.save();
        return agent;
    }

    private static Conversation conversation(Agent agent, String channelType) {
        var convo = ConversationService.create(agent, channelType, "jf127-peer-" + System.nanoTime());
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return convo;
    }

    /** A web conversation whose stored history is the oldest question and its short answer. */
    private static Conversation seededConversation(Agent agent) {
        return seededConversation(agent, SHORT_ANSWER);
    }

    /** A web conversation whose stored history is the oldest question and {@code answer}. */
    private static Conversation seededConversation(Agent agent, String answer) {
        return seededConversation(agent, OLDEST, answer);
    }

    /** A web conversation whose stored history is {@code question} and {@code answer}. */
    private static Conversation seededConversation(Agent agent, String question, String answer) {
        var convo = ConversationService.create(agent, "web", "jf127-peer-" + System.nanoTime());
        for (var row : List.of(ChatMessage.user(question), ChatMessage.assistant(answer))) {
            var msg = new Message();
            msg.conversation = convo;
            msg.role = row.role();
            msg.content = (String) row.content();
            msg.save();
        }
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return convo;
    }

    /**
     * A web conversation whose stored history is {@code exchanges} questions and answers of {@link #EXCHANGE_TEXT}, a
     * second apart from an hour ago, so a summary's floor falls between two of them.
     */
    private static Conversation seededExchanges(Agent agent, int exchanges) {
        return seededExchanges(agent, exchanges, EXCHANGE_TEXT);
    }

    /** {@link #seededExchanges(Agent, int)} with exchanges of {@code text}. */
    private static Conversation seededExchanges(Agent agent, int exchanges, String text) {
        var convo = ConversationService.create(agent, "web", "jf127-peer-" + System.nanoTime());
        var tick = new AtomicLong(AppClock.now().minusSeconds(3_600).toEpochMilli());
        var ticking = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(tick.addAndGet(1_000)); }
        };
        AppClock.runWith(ticking, () -> IntStream.range(0, exchanges).forEach(i -> {
            ConversationService.appendMessage(convo, MessageRole.USER, "Question " + i + ": " + text, null,
                    null, null);
            ConversationService.appendMessage(convo, MessageRole.ASSISTANT, "Answer " + i + ": " + text,
                    null, null, null);
        }));
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return convo;
    }

    /** How many summaries {@code convo} has stored. */
    private static long storedSummaries(Conversation convo) {
        return SeparateTx.run(() -> SessionCompaction.count("conversation.id = ?1", convo.id));
    }

    /** The {@code max_tokens} a request's {@code body} asks for. */
    private static int maxTokens(String body) {
        return JsonParser.parseString(body).getAsJsonObject().get("max_tokens").getAsInt();
    }

    /** Stores a captioned picture and a transcribed voice note on {@code convo}'s oldest question; returns the picture. */
    private static Path attachPictureAndVoiceNoteToTheOldestQuestion(Conversation convo) throws IOException {
        Message question = Message.find("conversation.id = ?1 ORDER BY id", convo.id).first();
        var picture = attach(question, MessageAttachment.KIND_IMAGE, "image/png", "png");
        attach(question, MessageAttachment.KIND_AUDIO, "audio/mp3", "mp3");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return picture;
    }

    private static Path attach(Message question, String kind, String mimeType, String extension) throws IOException {
        var agentName = question.conversation.agent.name;
        var uuid = UUID.randomUUID().toString();
        var relative = "attachments/" + question.conversation.id + "/" + uuid + "." + extension;
        var file = AgentService.acquireWorkspacePath(agentName, relative);
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[] {0, 1, 2, 3, 4, 5, 6, 7});
        var att = new MessageAttachment();
        att.message = question;
        att.uuid = uuid;
        att.kind = kind;
        att.mimeType = mimeType;
        att.originalFilename = "media." + extension;
        att.storagePath = agentName + "/" + relative;
        att.sizeBytes = 8L;
        if (MessageAttachment.KIND_IMAGE.equals(kind)) att.caption = "A red bicycle by the harbor wall.";
        else att.transcript = "Meet me at the harbor at noon.";
        att.save();
        return file;
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The types of the parts the request's first user message carried. */
    private static List<String> firstQuestionParts(String body) {
        return firstQuestion(body).asList().stream()
                .map(part -> part.getAsJsonObject().get("type").getAsString()).toList();
    }

    private static JsonArray firstQuestion(String body) {
        var question = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages").asList().stream()
                .map(JsonElement::getAsJsonObject)
                .filter(m -> MessageRole.USER.value.equals(m.get("role").getAsString()))
                .findFirst().orElseThrow(() -> new AssertionError("the request sent no user message: " + body));
        return question.getAsJsonArray("content");
    }

    /**
     * Each message as {@code role:content}, a tool-call turn as {@code assistant->ids}, a result as {@code tool<-id},
     * and the injected wall-clock block as {@link #CLOCK}.
     */
    private static List<String> sent(String body) {
        var out = new ArrayList<String>();
        for (var element : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages")) {
            var m = element.getAsJsonObject();
            var role = m.get("role").getAsString();
            var calls = m.get("tool_calls");
            if (calls != null && calls.isJsonArray() && !calls.getAsJsonArray().isEmpty()) {
                var ids = new ArrayList<String>();
                calls.getAsJsonArray().forEach(c -> ids.add(c.getAsJsonObject().get("id").getAsString()));
                out.add(role + "->" + String.join(",", ids));
            } else if (MessageRole.TOOL.value.equals(role)) {
                out.add("tool<-" + m.get("tool_call_id").getAsString());
            } else {
                var content = m.get("content");
                var text = content != null && content.isJsonPrimitive() ? content.getAsString() : "";
                out.add(text.contains("## Current Date and Time") ? CLOCK : role + ":" + text);
            }
        }
        return out;
    }

    /** {@link #sent} without the leading system prompt, which a streamed turn assembles in full. */
    private static List<String> sentAfterSystem(String body) {
        var all = sent(body);
        assertTrue(all.getFirst().startsWith("system:"), () -> "the request opens with the system prompt: " + all);
        return all.subList(1, all.size());
    }

    // ─── drivers ─────────────────────────────────────────────────────────────

    private ToolCallLoopRunner.LoopOutcome runSyncLoop(LlmProvider primary, LlmProvider secondary, String channel)
            throws Exception {
        return runSyncLoop(primary, secondary, channel, history());
    }

    private ToolCallLoopRunner.LoopOutcome runSyncLoop(LlmProvider primary, LlmProvider secondary, String channel,
                                                       List<ChatMessage> history) throws Exception {
        var agent = persistAgent(primary.config().name(), null);
        var convo = conversation(agent, channel);
        var fallback = secondary == null ? null : new LlmProvider.Fallback(secondary, MODEL);
        Method m = ToolCallLoopRunner.class.getDeclaredMethod("callWithToolLoop",
                Agent.class, Conversation.class, Long.class, List.class, List.class, LlmProvider.class,
                LlmProvider.Fallback.class, List.class, List.class, AgentExecutionSink.class, Long.class);
        m.setAccessible(true);
        return onVirtualThread(() -> (ToolCallLoopRunner.LoopOutcome) m.invoke(null, agent, convo, convo.id,
                new ArrayList<>(history), List.<ToolDef>of(), primary, fallback, List.of(), List.of(),
                new ConversationSink(convo), null));
    }

    /**
     * {@link #runSyncLoop} on the question alone, stored with a captioned picture its request carries as an image part,
     * as the turn's one image bearer.
     */
    private ToolCallLoopRunner.LoopOutcome runSyncLoopOnAPictureQuestion(LlmProvider primary, LlmProvider secondary)
            throws Exception {
        var question = pictureQuestion(persistAgent(primary.config().name(), null));
        Method m = ToolCallLoopRunner.class.getDeclaredMethod("callWithToolLoop",
                Agent.class, Conversation.class, Long.class, List.class, List.class, LlmProvider.class,
                LlmProvider.Fallback.class, List.class, List.class, AgentExecutionSink.class, Long.class);
        m.setAccessible(true);
        var convo = question.conversation();
        try {
            return onVirtualThread(() -> (ToolCallLoopRunner.LoopOutcome) m.invoke(null, convo.agent, convo, convo.id,
                    new ArrayList<>(question.history()), List.<ToolDef>of(), primary,
                    new LlmProvider.Fallback(secondary, MODEL), List.of(), question.bearers(),
                    new ConversationSink(convo), null));
        } finally {
            delete(question.picture());
        }
    }

    /**
     * The reply of a streamed turn's continuation after one tool round on the question alone, stored with a captioned
     * picture its request carries as an image part, as the turn's one image bearer.
     */
    private String runContinuationOnAPictureQuestion(LlmProvider primary, LlmProvider secondary) throws Exception {
        var question = pictureQuestion(persistAgent(primary.config().name(), null));
        var convo = question.conversation();
        var media = StreamedMediaRetry.class.getDeclaredConstructor(List.class, List.class, boolean.class,
                boolean.class, MediaAccess.class);
        media.setAccessible(true);
        var usage = new TurnUsage();
        var model = new TurnModel(convo.agent, convo, primary, null, new LlmProvider.Fallback(secondary, MODEL),
                new ContextWindowManager.OverflowBudget(),
                media.newInstance(List.of(), question.bearers(), false, true, MediaAccess.forTurn(convo.agent, List.of())),
                null, 0, usage);
        var ctx = new ToolCallLoopRunner.StreamingTurnContext(convo.agent, convo, convo.id, List.of(), model,
                callbacks(), new AtomicBoolean(false), new LatencyTrace(), usage, new ArrayList<>(), "web",
                new ConversationSink(convo), new AtomicBoolean());
        Method m = ToolCallLoopRunner.class.getDeclaredMethod("handleToolCallsStreaming",
                ToolCallLoopRunner.StreamingTurnContext.class, List.class, List.class, String.class, int.class);
        m.setAccessible(true);
        try {
            return onVirtualThread(() -> {
                var outcome = (ToolCallLoopRunner.LoopOutcome) m.invoke(null, ctx, question.history(),
                        List.of(call("tc1")), "", 0);
                return outcome.content();
            });
        } finally {
            delete(question.picture());
        }
    }

    /** A question whose request carries its picture as an image part, the image bearer naming it, and its file. */
    private record PictureQuestion(Conversation conversation, List<ChatMessage> history,
                                   List<VisionAudioAssembler.ImageBearer> bearers, Path picture) {}

    /** {@link #CURRENT} on a new web conversation of {@code agent}, stored with a captioned picture. */
    private static PictureQuestion pictureQuestion(Agent agent) throws IOException {
        var convo = conversation(agent, "web");
        var question = new Message();
        question.conversation = convo;
        question.role = MessageRole.USER.value;
        question.content = CURRENT;
        question.save();
        var picture = attach(question, MessageAttachment.KIND_IMAGE, "image/png", "png");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var pictureIds = MessageAttachment.findByMessage(question).stream().map(a -> a.id).toList();
        var history = List.of(ChatMessage.system(SYSTEM), VisionAudioAssembler.userMessageFor(question, false, true));
        return new PictureQuestion(convo, history,
                List.of(new VisionAudioAssembler.ImageBearer(1, question.id, pictureIds)), picture);
    }

    private String runContinuation(LlmProvider primary, LlmProvider secondary) throws Exception {
        return runContinuation(primary, secondary == null ? null : new LlmProvider.Fallback(secondary, MODEL), _ -> {});
    }

    /**
     * {@link #runContinuation} whose first {@code failing} builds of the request for {@code secondary} fail, as a passing
     * cause such as a database error fails one; {@code builds} counts them all.
     */
    private String runContinuationFailingBuilds(LlmProvider primary, LlmProvider secondary, int failing,
                                                AtomicInteger builds) throws Exception {
        var stopObserving = LlmProvider.Fallback.observeRequestBuildsForTest(built -> {
            if (built.provider() == secondary && builds.incrementAndGet() <= failing) {
                throw new IllegalStateException("no captions");
            }
        });
        try {
            return runContinuation(primary, secondary);
        } finally {
            stopObserving.run();
        }
    }

    private String runContinuation(LlmProvider primary, LlmProvider.Fallback fallback,
                                   Consumer<String> statuses) throws Exception {
        return runContinuation(primary, fallback, statuses, history());
    }

    private String runContinuation(LlmProvider primary, LlmProvider.Fallback fallback,
                                   Consumer<String> statuses, List<ChatMessage> history)
            throws Exception {
        var agent = persistAgent(primary.config().name(), null);
        var convo = conversation(agent, "web");
        var cb = new AgentRunner.StreamingCallbacks(
                _ -> {}, _ -> {}, _ -> {}, statuses, _ -> {}, _ -> {}, _ -> {}, () -> {});
        var ctx = new ToolCallLoopRunner.StreamingTurnContext(agent, convo, convo.id, List.of(), primary, fallback,
                cb, null, new AtomicBoolean(false), new LatencyTrace(), new TurnUsage(),
                new ArrayList<>(), "web", new ConversationSink(convo));
        Method m = ToolCallLoopRunner.class.getDeclaredMethod("handleToolCallsStreaming",
                ToolCallLoopRunner.StreamingTurnContext.class, List.class, List.class, String.class, int.class);
        m.setAccessible(true);
        return onVirtualThread(() ->
                ((ToolCallLoopRunner.LoopOutcome) m.invoke(null, ctx, history, List.of(call("tc1")), "", 0)).content());
    }

    private interface Invocation<T> {
        T call() throws Exception;
    }

    /** {@code body}'s result, with every event {@code match} accepts, logged on any thread meanwhile, added to {@code into}. */
    private static <T> T capturing(Predicate<EventLogger.Captured> match, List<EventLogger.Captured> into,
                                   Invocation<T> body) throws Exception {
        var result = new AtomicReference<T>();
        var error = new AtomicReference<Exception>();
        into.addAll(EventLogger.captureMatchingForTest(match, _ -> {
            try {
                result.set(body.call());
            } catch (Exception e) {
                error.set(e);
            }
        }));
        if (error.get() != null) throw error.get();
        return result.get();
    }

    /** The messages among {@code events} that start with {@code prefix}. */
    private static List<String> messagesStartingWith(List<EventLogger.Captured> events, String prefix) {
        return events.stream().map(EventLogger.Captured::message).filter(m -> m.startsWith(prefix)).toList();
    }

    private static <T> T onVirtualThread(Invocation<T> body) throws Exception {
        var result = new AtomicReference<T>();
        var error = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                result.set(body.call());
            } catch (Exception e) {
                error.set(e);
            }
        });
        thread.join(60_000);
        assertFalse(thread.isAlive(), "the loop must return within 60 s");
        var e = error.get();
        if (e instanceof InvocationTargetException ite && ite.getCause() instanceof RuntimeException re) throw re;
        if (e != null) throw e;
        return result.get();
    }

    private static final class Harness {
        final AtomicReference<String> completed = new AtomicReference<>();
        final AtomicReference<Exception> error = new AtomicReference<>();
        final CountDownLatch terminated = new CountDownLatch(1);
        /** The reply text and the thinking the reader was sent, in the order they came. */
        final List<String> tokens = new CopyOnWriteArrayList<>();
        final List<String> reasoning = new CopyOnWriteArrayList<>();
    }

    private static AgentRunner.StreamingCallbacks callbacks() {
        return new AgentRunner.StreamingCallbacks(_ -> {}, _ -> {}, _ -> {}, _ -> {}, _ -> {}, _ -> {}, _ -> {}, () -> {});
    }

    private static Harness stream(Conversation convo) {
        return stream(convo, CURRENT);
    }

    /**
     * A streamed turn asking {@link #CURRENT} on {@code convo}, once it has ended, whose first build of the request for
     * {@code fallback} fails, as a passing cause such as a database error fails one; {@code builds} counts its builds.
     */
    private static Harness streamFailingTheFirstBuildOf(String fallback, AtomicInteger builds, Conversation convo)
            throws InterruptedException {
        var stopObserving = LlmProvider.Fallback.observeRequestBuildsForTest(built -> {
            if (built.provider().config().name().equals(fallback) && builds.incrementAndGet() == 1) {
                throw new IllegalStateException("no captions");
            }
        });
        try {
            var harness = stream(convo);
            assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
            return harness;
        } finally {
            stopObserving.run();
        }
    }

    private static Harness stream(Conversation convo, String message) {
        var h = new Harness();
        var cb = new AgentRunner.StreamingCallbacks(_ -> {}, h.tokens::add, h.reasoning::add, _ -> {}, _ -> {},
                content -> { h.completed.set(content); h.terminated.countDown(); },
                error -> { h.error.set(error); h.terminated.countDown(); },
                h.terminated::countDown);
        AgentRunner.runStreaming(convo.agent, convo.id, convo.channelType, convo.peerId, message,
                new AtomicBoolean(false), cb, null);
        return h;
    }

    /**
     * Leaves every summary out: a conversation past the smaller window a slot reported is due one, whose calls the slot
     * would answer too, and these turns test the trim that follows.
     */
    private static void withoutSummaries() {
        ConfigService.set(SessionCompactor.MIN_SUMMARY_TOKENS_KEY, String.valueOf(Integer.MAX_VALUE));
    }

    /** The reply of a streamed turn asking {@link #CURRENT} on {@code convo}, once the turn has ended. */
    private static String streamedTurn(Conversation convo) throws InterruptedException {
        return streamedTurn(convo, CURRENT);
    }

    /** The reply of a streamed turn sending {@code message} on {@code convo}, once the turn has ended. */
    private static String streamedTurn(Conversation convo, String message) throws InterruptedException {
        var harness = stream(convo, message);
        assertTrue(harness.terminated.await(60, TimeUnit.SECONDS), "the turn must end");
        assertNull(harness.error.get(), () -> "unexpected error: " + harness.error.get());
        AwaitFixture.awaitTurnEnded(convo.id);
        return harness.completed.get();
    }

    /** The reply of a sync turn asking {@link #CURRENT} on {@code convo}, as a channel runs one. */
    private static String syncTurn(Conversation convo) throws Exception {
        return syncTurn(convo, CURRENT);
    }

    /** The reply of a sync turn sending {@code message} on {@code convo}, as a channel runs one. */
    private static String syncTurn(Conversation convo, String message) throws Exception {
        var reply = onVirtualThread(() -> AgentRunner.run(convo.agent, convo, message).response());
        AwaitFixture.awaitTurnEnded(convo.id);
        return reply;
    }

    /**
     * The reply of a streamed turn asking {@link #CURRENT} on {@code convo} with no reader attached, as {@code POST
     * /api/chat/send} runs one: a failure ends it on the error reply the sync engine saves.
     */
    private static String unreadStreamedTurn(Conversation convo) throws Exception {
        var reply = onVirtualThread(() -> AgentRunner.runForReply(convo.agent, convo, CURRENT, null).response());
        AwaitFixture.awaitTurnEnded(convo.id);
        return reply;
    }

    /** The context window the usage of {@code convo}'s latest reply records. */
    private static int contextWindowOfTheLatestReply(Conversation convo) {
        return usageOfTheLatestReply(convo).get("contextWindow").getAsInt();
    }

    /** The usage {@code convo}'s latest reply records. */
    private static JsonObject usageOfTheLatestReply(Conversation convo) {
        return SeparateTx.run(() -> {
            Message reply = Message.find("conversation.id = ?1 AND role = ?2 ORDER BY id DESC", convo.id,
                    MessageRole.ASSISTANT.value).first();
            return JsonParser.parseString(reply.usageJson).getAsJsonObject();
        });
    }

    private static int overflowBudget(List<ChatMessage> messages, LlmProvider provider) throws Exception {
        return overflowBudget(messages, provider, null);
    }

    /** A turn's first resend of {@code refused}, which {@code refusal} sizes, made for {@code provider}. */
    private static void trimForRetry(LlmProvider provider, List<ChatMessage> refused, Failure refusal)
            throws Exception {
        var m = ContextWindowManager.OverflowBudget.class.getDeclaredMethod("trimForRetry", List.class, Agent.class,
                Conversation.class, LlmProvider.class, List.class, ContextWindowManager.Additions.class, Failure.class);
        m.setAccessible(true);
        m.invoke(new ContextWindowManager.OverflowBudget(), refused, offlineAgent(), new Conversation(), provider,
                List.of(), ContextWindowManager.Additions.NONE, refusal);
    }

    /** The estimate's tokens per token {@code provider} counted for {@link #MODEL}, at a multiplier of 1. */
    private static double estimatePerToken(LlmProvider provider) {
        return ReportedWindows.estimatePerToken(provider.config().name(), MODEL, 1.0);
    }

    private static int overflowBudget(List<ChatMessage> messages, LlmProvider provider, Failure refusal)
            throws Exception {
        var m = ContextWindowManager.class.getDeclaredMethod("overflowBudget",
                List.class, Agent.class, Conversation.class, LlmProvider.class, List.class, Failure.class);
        m.setAccessible(true);
        return (int) m.invoke(null, messages, offlineAgent(), new Conversation(), provider, List.of(), refusal);
    }

    /**
     * {@code provider}'s refusal of {@link #MODEL} beside the catalog's {@link #WINDOW}, reporting {@code window} and
     * {@code prompt} as llama.cpp's does.
     */
    private static Failure offlineRefusal(String provider, Integer window, Integer prompt) {
        return new Failure(Remedy.CONTEXT_WINDOW_EXCEEDED, provider, MODEL, null, WINDOW, window, prompt);
    }

    @SuppressWarnings("unchecked")
    private static List<ChatMessage> trimToBudget(List<ChatMessage> messages, int budget) throws Exception {
        var m = ContextWindowManager.class.getDeclaredMethod("trimToBudget",
                List.class, Agent.class, Conversation.class, LlmProvider.class, List.class, int.class);
        m.setAccessible(true);
        return (List<ChatMessage>) m.invoke(null, messages, offlineAgent(), new Conversation(), offlineProvider(),
                List.of(), budget);
    }

    /** The notice a trim of {@code dropped} messages ends the system prompt on, for a request offered no tools. */
    private static String leftOut(int dropped) {
        return dropped == 1
                ? "[1 earlier message of this conversation is left out of this request to fit the model's context "
                        + "window. It is still stored.]"
                : "[" + dropped + " earlier messages of this conversation are left out of this request to fit the "
                        + "model's context window. They are still stored.]";
    }

    private static Agent offlineAgent() {
        var agent = new Agent();
        agent.name = "jf127-offline-agent";
        agent.modelProvider = "jf127-offline";
        agent.modelId = MODEL;
        return agent;
    }
}
