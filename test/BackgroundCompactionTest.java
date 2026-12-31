import agents.AgentRunner;
import agents.BackgroundCompletion;
import agents.CompactionGate;
import agents.ContextWindowManager;
import agents.ToolRegistry;
import agents.TurnOutcome;
import agents.TurnOwnership;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.ProviderRegistry;
import llm.TokenUsageEstimator;
import models.Agent;
import models.Conversation;
import models.SessionCompaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.ConfigService;
import services.ConversationService;
import services.NotificationBus;
import services.SessionCompactor;
import services.TaskRunReports;
import services.Tx;
import slash.Commands;
import utils.CircuitBreakers;
import utils.LatencyStats;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * JF-367: automatic compaction runs between turns. A reply whose next turn comes near the trigger has the summary
 * written after it, so the next turn starts compacted; a turn past the trigger whose request the window still takes is
 * sent as it is beside the summary call; a conversation runs one compaction at a time, and a failed one leaves it as it
 * was. The provider stub answers turns at once and holds summary calls until {@link #summaryGate} opens, on a 1,000,000
 * token window whose trigger each test sets with {@link SessionCompactor#TRIGGER_TOKENS_KEY}. It counts each prompt as the
 * client's own estimate unless a test sets {@link #reportedPrompt}: the trigger counts on from that count (JF-420).
 */
class BackgroundCompactionTest extends TransactionalUnitTest {

    private static final String MODEL = "jf367-model";
    private static final String SECTION = SummaryFixture.SUMMARY_REQUEST_MARK;
    private static final String LEDGER_TOOL = "jf420_ledger";
    /** {@link #reportedPrompt}'s value for a provider that counts a prompt as the client estimated it. */
    private static final int AS_ESTIMATED = -1;

    private HttpServer llmServer;
    private ExecutorService serverThreads;
    private String provider;
    private String channel;
    private final List<JsonObject> turns = new CopyOnWriteArrayList<>();
    private final List<JsonObject> summaries = new CopyOnWriteArrayList<>();
    private final List<Long> conversations = new CopyOnWriteArrayList<>();
    private final AtomicInteger reportedPrompt = new AtomicInteger(AS_ESTIMATED);
    /** What the ledger call reports for its prompt, as {@link #reportedPrompt} does for a reply. */
    private final AtomicInteger ledgerPrompt = new AtomicInteger(AS_ESTIMATED);
    /** Whether a call answering the ledger's result is refused with a 400. */
    private final AtomicBoolean refuseContinuations = new AtomicBoolean();
    private final AtomicBoolean failSummaries = new AtomicBoolean();
    private final AtomicInteger summariesInFlight = new AtomicInteger();
    private final AtomicInteger mostSummariesAtOnce = new AtomicInteger();
    private volatile CountDownLatch summaryGate = new CountDownLatch(0);

    @BeforeEach
    void setUp() throws Exception {
        CompactionDefaults.reset();
        ToolRegistryFixture.publishForTest(List.of());
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        var id = UUID.randomUUID().toString().substring(0, 8);
        provider = "jf367-" + id;
        channel = "jf367-" + id;
        serverThreads = Executors.newVirtualThreadPerTaskExecutor();
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.setExecutor(serverThreads);
        llmServer.createContext("/chat/completions", exchange -> {
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            var request = JsonParser.parseString(body).getAsJsonObject();
            if (!body.contains(SECTION)) {
                turns.add(request);
                if (refuseContinuations.get() && !readsTheLedger(request) && answersATool(request)) {
                    var error = "{\"error\":{\"message\":\"bad request\"}}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(400, error.length);
                    exchange.getResponseBody().write(error);
                    exchange.close();
                    return;
                }
                LlmReplyFixture.send(exchange, readsTheLedger(request)
                        ? ledgerCall(ledgerPrompt.get() == AS_ESTIMATED ? asEstimated(request) : ledgerPrompt.get())
                        : reply("Reply " + turns.size(), reportedPrompt.get() == AS_ESTIMATED ? asEstimated(request)
                                : reportedPrompt.get()));
                return;
            }
            summaries.add(request);
            mostSummariesAtOnce.accumulateAndGet(summariesInFlight.incrementAndGet(), Math::max);
            try {
                if (!summaryGate.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("the gate never opened");
                if (failSummaries.get()) {
                    var error = "{\"error\":{\"message\":\"bad request\"}}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(400, error.length);
                    exchange.getResponseBody().write(error);
                    exchange.close();
                } else {
                    LlmReplyFixture.send(exchange, reply(SummaryFixture.asSummaryInJson("SUMMARY " + summaries.size()), 10));
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } finally {
                summariesInFlight.decrementAndGet();
            }
        });
        llmServer.start();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"JF-367\",\"contextWindow\":1000000,\"maxTokens\":4096}]");
        ConfigService.set(ContextWindowManager.SAFETY_MULTIPLIER_PREFIX + provider, "1.0");
        ProviderRegistry.refresh();
    }

    @AfterEach
    void tearDown() {
        try {
            summaryGate.countDown();
            for (var id : conversations) awaitCompaction(id);
            if (llmServer != null) llmServer.stop(0);
            if (serverThreads != null) serverThreads.shutdownNow();
            for (var key : List.of("baseUrl", "apiKey", "models")) ConfigService.delete("provider." + provider + "." + key);
            ConfigService.delete(ContextWindowManager.SAFETY_MULTIPLIER_PREFIX + provider);
            ProviderRegistry.refresh();
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        } finally {
            try {
                ToolRegistryFixture.release();
            } finally {
                CompactionDefaults.reset();
            }
        }
    }

    // ─── After a reply ──────────────────────────────────────────────────

    @Test
    void aReplyThatBringsTheChatNearTheTriggerHasItsSummaryStoredBeforeTheNextTurn() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        commit();
        // Short of the trigger when the turn starts, within the margin once its reply is stored.
        int trigger = nextTurnTokens(agent, convo.id) * 100 / 95;
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(trigger));
        reportedPrompt.set(trigger);
        summaryGate = new CountDownLatch(1);

        run(agent, convo, "Next?");
        reportedPrompt.set(10);
        assertTrue(openGateAndAwait(convo.id).compacted());

        assertEquals(1, turns.size());
        assertEquals(1, summaries.size(), "the summary is written after the reply");
        assertFalse(systemPrompt(turns.getFirst()).contains(SessionCompactor.PRIOR_SUMMARY_HEADER),
                "the turn itself went uncompacted: it was short of the trigger");
        var stored = latestCompaction(convo.id);
        assertEquals(SummaryFixture.asSummary("SUMMARY 1"), stored.summary);

        long rewriteBefore = prologueRewrite("sum_ms");
        long countBefore = prologueRewrite("count");
        run(agent, convo, "And then?");

        assertEquals(2, turns.size());
        assertEquals(1, summaries.size(), "the next turn writes no summary of its own");
        assertTrue(systemPrompt(turns.get(1)).endsWith(SessionCompactor.PRIOR_SUMMARY_HEADER + "\n\n"
                + SessionCompactor.segmentLabel(stored) + "\n\n" + SummaryFixture.asSummary("SUMMARY 1")), "the next turn starts on the stored summary");
        assertEquals(countBefore + 1, prologueRewrite("count"));
        long rewriteMs = prologueRewrite("sum_ms") - rewriteBefore;
        assertTrue(rewriteMs < 50, "the next turn's prologue_rewrite took " + rewriteMs + " ms");
    }

    /**
     * A turn that read the conversation's row before a background summary was stored, and saves its reply after, leaves
     * the summary's boundary in place: the next turn starts on the summary, not on the whole chat summarized again.
     */
    @Test
    void aReplySavedAcrossTheSummarysWriteLeavesTheNextTurnStartingOnTheSummary() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        commit();
        var read = new CountDownLatch(1);
        var save = new Semaphore(0);
        var failed = new AtomicReference<RuntimeException>();
        var turn = Thread.ofPlatform().start(() -> {
            try {
                Tx.run(() -> {
                    Conversation row = Conversation.findById(convo.id);
                    read.countDown();
                    save.acquireUninterruptibly();
                    ConversationService.appendAssistantMessage(row, "Reply 1", null);
                });
            } catch (RuntimeException e) {
                failed.set(e);
            }
        });
        Instant boundary;
        try {
            assertTrue(read.await(30, TimeUnit.SECONDS), "test precondition: the turn read the conversation's row");
            var compaction = CompletableFuture.supplyAsync(() -> SessionCompactor.compact(convo.id, provider + "/" + MODEL,
                    _ -> SummaryFixture.asSummary("SUMMARY 1")), r -> Thread.ofPlatform().start(r));
            var result = compaction.get(30, TimeUnit.SECONDS);
            assertTrue(result.compacted(), "test precondition: the summary was stored, but " + result);
            boundary = compactionSince(convo.id);
            assertNotNull(boundary, "test precondition: the summary set the boundary");
        } finally {
            save.release();
        }
        assertTrue(turn.join(Duration.ofSeconds(30)), "the turn never saved its reply");
        if (failed.get() != null) throw failed.get();

        assertEquals(boundary, compactionSince(convo.id));
        var stored = latestCompaction(convo.id);
        var next = CompactionGate.nextTurnRequest(agent, convo.id);
        assertNotNull(next);
        assertTrue(((String) next.messages().getFirst().content()).endsWith(SessionCompactor.PRIOR_SUMMARY_HEADER
                + "\n\n" + SessionCompactor.segmentLabel(stored) + "\n\n" + SummaryFixture.asSummary("SUMMARY 1")),
                "the next turn starts on the stored summary");
    }

    @Test
    void aStreamedReplyThatBringsTheChatNearTheTriggerHasItsSummaryStoredBeforeTheNextTurn() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        commit();
        int trigger = nextTurnTokens(agent, convo.id) * 100 / 95;
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(trigger));
        reportedPrompt.set(trigger);
        summaryGate = new CountDownLatch(1);

        var started = new AtomicReference<CompletableFuture<SessionCompactor.CompactionResult>>();
        assertEquals("Reply 1", stream(agent, convo, "Next?", () -> started.set(CompactionGate.runningForTest(convo.id))));
        reportedPrompt.set(10);
        assertNotNull(started.get(), "the compaction is running when the reply completes");
        summaryGate.countDown();
        assertTrue(started.get().get(30, TimeUnit.SECONDS).compacted());

        assertEquals(1, summaries.size());
        assertEquals(SummaryFixture.asSummary("SUMMARY 1"), latestCompaction(convo.id).summary);
    }

    @Test
    void anUnreadStreamedTurnWhoseContinuationFailsHasTheSummaryItsErrorReplyBringsNearStored() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        ToolRegistry.publish(List.of(ledgerTool("[]")));
        commit();
        int trigger = nextTurnTokens(agent, convo.id) * 100 / 95;
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(trigger));
        ledgerPrompt.set(trigger);
        refuseContinuations.set(true);
        summaryGate = new CountDownLatch(1);

        var outcome = streamUnread(agent, convo, "Next?");

        assertEquals(TurnOutcome.Status.FAILED, outcome.status());
        assertEquals("I'm sorry, I encountered an error communicating with the AI provider. Please try again.",
                outcome.reply());
        assertTrue(openGateAndAwait(convo.id).compacted(), "the saved error reply carries the ledger call's count");
        assertEquals(2, turns.size(), "the ledger call, then the refused continuation");
        assertEquals(1, summaries.size());
    }

    // A completion landing while the turn's tool runs is saved ahead of the round, whose rows are written together once
    // its tools end, and no turn reads it before its wake's. The summary this reply brings near must keep the turn's
    // prompt, the latest message the user wrote, so the next request does not open on the round's tool call.
    @Test
    void aNoticePostedWhileTheTurnsToolRanIsNotWhereTheSummaryAfterTheReplyEnds() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        var notice = new AtomicReference<Long>();
        ToolRegistry.publish(List.of(ledgerToolPostingANotice(convo.id, notice)));
        commit();
        int trigger = nextTurnTokens(agent, convo.id) * 100 / 95;
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(trigger));
        // No tail budget: the kept rows start at the latest user message the summary may not take.
        ConfigService.set(SessionCompactor.KEEP_PERCENT_KEY, "0");
        ledgerPrompt.set(trigger);
        reportedPrompt.set(trigger);
        summaryGate = new CountDownLatch(1);

        try {
            run(agent, convo, "Next?");
            assertNotNull(notice.get(), "test precondition: the tool posted the notice");
            var result = openGateAndAwait(convo.id);

            assertTrue(result.compacted(), result.skipReason());
            assertEquals(26, result.turnsCompacted(), "the seeded rows, up to the turn's prompt");
            commit();
            JPA.em().clear();
            assertEquals(Set.of(notice.get()), BackgroundCompletion.untaken(convo.id),
                    "test precondition: no turn has read the notice");
            Instant prompt = JPA.em().createQuery("SELECT m.createdAt FROM Message m WHERE m.conversation.id = :c"
                    + " AND m.content = 'Next?'", Instant.class).setParameter("c", convo.id).getSingleResult();
            assertEquals(prompt, ((Conversation) Conversation.findById(convo.id)).compactionSince);
            var next = CompactionGate.nextTurnRequest(agent, convo.id);
            assertNotNull(next);
            assertEquals(List.of("user: Next?", "assistant calls " + LEDGER_TOOL, "tool: []", "assistant: Reply 2"),
                    shown(next.messages()));
        } finally {
            if (notice.get() != null) BackgroundCompletion.release(convo.id, notice.get());
        }
    }

    @Test
    void aReplyWellShortOfTheTriggerStartsNoCompaction() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        commit();
        // The margin starts at 90% of the trigger; this chat sits at about 80%.
        int trigger = nextTurnTokens(agent, convo.id) * 100 / 80;
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(trigger));
        reportedPrompt.set(trigger * 80 / 100);

        run(agent, convo, "Next?");

        assertNull(CompactionGate.runningForTest(convo.id));
        assertEquals(0, summaries.size());
        assertEquals(0L, compactionCount(convo.id));
    }

    @Test
    void aLargeLastCallWhoseNextTurnIsFarFromTheTriggerStoresNoSummary() throws Exception {
        // A final call past the trigger, as a big tool result makes one, while the next request, that result compressed
        // once read, is not: the count the provider gave that call loses what the compression took off.
        var agent = createAgent();
        agent.compressionEnabled = true;
        agent.save();
        var convo = conversation(agent);
        seed(convo, 26, 400);
        commit();
        var ledger = ledgerJson(4_500);
        var found = new CountDownLatch(1);
        ToolRegistry.publish(List.of(ledgerToolHoldingTheCompaction(ledger, found)));
        int trigger = nextTurnTokens(agent, convo.id) + 3_500;
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(trigger));
        reportedPrompt.set(trigger);

        run(agent, convo, "Next?");
        var measuring = CompactionGate.runningForTest(convo.id);
        found.countDown();

        assertEquals(2, turns.size(), "the ledger call, then the reply on its result");
        assertNotNull(measuring, "the reply came near the trigger, so the next request was measured");
        assertEquals("not near the trigger", measuring.get(30, TimeUnit.SECONDS).skipReason());
        assertEquals(0, summaries.size());
        assertEquals(0L, compactionCount(convo.id));
        var next = CompactionGate.nextTurnRequest(agent, convo.id);
        assertNotNull(next);
        var result = next.messages().stream().filter(m -> "tool".equals(m.role())).findFirst().orElseThrow();
        assertTrue(((String) result.content()).length() < ledger.length() / 4, "the next request carries it compressed");
    }

    @Test
    void aReplyTheProviderCountedPastTheTriggerHasItsSummaryStoredThoughTheLocalEstimateIsShortOfIt() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        commit();
        // The local estimate puts this chat at 80% of the trigger, the provider's count at 104%.
        int estimated = nextTurnTokens(agent, convo.id);
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(estimated * 100 / 80));
        reportedPrompt.set(estimated * 130 / 100);
        summaryGate = new CountDownLatch(1);

        run(agent, convo, "Next?");

        assertTrue(openGateAndAwait(convo.id).compacted());
        assertEquals(1, turns.size());
        assertFalse(systemPrompt(turns.getFirst()).contains(SessionCompactor.PRIOR_SUMMARY_HEADER),
                "the turn went as it was: its start had no provider count to go by");
        assertEquals(1, summaries.size(), "the summary was written after the reply");
    }

    // ─── A turn past the trigger ────────────────────────────────────────

    @Test
    void aTurnPastTheTriggerWhoseRequestFitsIsSentWithoutWaitingAndTheNextTurnStartsNoSecondSummary() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        commit();
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(nextTurnTokens(agent, convo.id) / 2));
        summaryGate = new CountDownLatch(1);

        assertEquals("Reply 1", run(agent, convo, "Next?").response());
        var running = CompactionGate.runningForTest(convo.id);
        assertNotNull(running, "the summary is still being written");
        assertFalse(running.isDone());
        assertEquals("Reply 2", run(agent, convo, "And then?").response());
        assertFalse(running.isDone(), "the second turn did not wait for it either");

        summaryGate.countDown();
        assertTrue(running.get(30, TimeUnit.SECONDS).compacted());
        awaitCompaction(convo.id);

        assertEquals(1, summaries.size(), "two turns in quick succession start one summary");
        assertEquals(1L, compactionCount(convo.id));
        for (var turn : turns) {
            assertFalse(systemPrompt(turn).contains(SessionCompactor.PRIOR_SUMMARY_HEADER), "both went uncompacted");
        }
        run(agent, convo, "After that?");
        assertTrue(systemPrompt(turns.getLast()).endsWith("SUMMARY 1"), "the turn after it carries the summary");
        assertEquals(1, summaries.size());
    }

    @Test
    void aSummaryStoredAfterAReplyIsAnnouncedToTheOpenChatWithTheRowsItSummarized() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        commit();
        int trigger = nextTurnTokens(agent, convo.id) * 100 / 95;
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(trigger));
        reportedPrompt.set(trigger);
        summaryGate = new CountDownLatch(1);
        var announced = compactedEvents(convo.id);
        try {
            run(agent, convo, "Next?");
            assertEquals(List.of(), announced.events(), "nothing is announced before the summary is stored");
            var result = openGateAndAwait(convo.id);

            assertTrue(result.compacted());
            assertEquals(1, announced.events().size(), "one announcement per stored summary: " + announced.events());
            var data = announced.events().getFirst();
            assertEquals(convo.id, data.get("conversationId"));
            assertEquals(result.turnsCompacted(), data.get("rows"));
            assertTrue(((Long) data.get("ms")) >= 0L);
        } finally {
            announced.unsubscribe().run();
        }
    }

    @Test
    void aFailedBackgroundSummaryAnnouncesNothing() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        commit();
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(nextTurnTokens(agent, convo.id) / 2));
        failSummaries.set(true);
        summaryGate = new CountDownLatch(1);
        var announced = compactedEvents(convo.id);
        try {
            run(agent, convo, "Next?");

            assertFalse(openGateAndAwait(convo.id).compacted());
            assertEquals(List.of(), announced.events());
        } finally {
            announced.unsubscribe().run();
        }
    }

    /** The {@code conversation.compacted} events published for {@code conversationId}, scoped so another conversation's don't count. */
    private record Announcements(List<Map<String, Object>> events, Runnable unsubscribe) {}

    private static Announcements compactedEvents(Long conversationId) {
        var events = new CopyOnWriteArrayList<Map<String, Object>>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_COMPACTED.equals(type)
                    && conversationId.equals(data.get("conversationId"))) {
                events.add(data);
            }
        });
        return new Announcements(events, unsubscribe);
    }

    @Test
    void aFailedBackgroundSummaryLeavesTheConversationAsItWasAndTheNextTurnTriesAgain() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        commit();
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(nextTurnTokens(agent, convo.id) / 2));
        failSummaries.set(true);
        summaryGate = new CountDownLatch(1);

        run(agent, convo, "Next?");
        var failed = openGateAndAwait(convo.id);

        assertFalse(failed.compacted());
        assertEquals("The summary failed on 4 tries (last: HTTP 400). The older messages are kept as they are.",
                failed.skipReason());
        assertEquals(0L, compactionCount(convo.id));
        assertNull(Tx.run(() -> ((Conversation) Conversation.findById(convo.id)).compactionSince),
                "the floor did not move");

        failSummaries.set(false);
        summaryGate = new CountDownLatch(1);
        int before = summaries.size();
        run(agent, convo, "And then?");
        var retried = openGateAndAwait(convo.id);

        assertTrue(retried.compacted(), "the next turn past the trigger started another");
        assertEquals(before + 1, summaries.size());
        assertEquals(1L, compactionCount(convo.id));
        assertEquals(SummaryFixture.asSummary("SUMMARY " + summaries.size()), latestCompaction(convo.id).summary);
    }

    @Test
    void aResetWhileTheBackgroundSummaryIsWrittenLeavesTheNextTurnWithNothingOfTheClearedOnes() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        commit();
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(nextTurnTokens(agent, convo.id) / 2));
        summaryGate = new CountDownLatch(1);
        run(agent, convo, "Next?");
        awaitSummaries(1);

        Commands.execute(Commands.Command.RESET, agent, channel, convo.peerId, convo);
        commit();
        var overtaken = openGateAndAwait(convo.id);

        assertEquals(SessionCompactor.CompactionResult.skipped(RESET_REASON), overtaken);
        assertEquals(0L, compactionCount(convo.id));
        run(agent, convo, "A fresh start.");
        assertEquals(1, summaries.size());
        assertFalse(systemPrompt(turns.getLast()).contains(SessionCompactor.PRIOR_SUMMARY_HEADER));
        assertFalse(turns.getLast().toString().contains("the ledger for account"), "no cleared row is sent either");
    }

    @Test
    void slashCompactOvertakenByAResetSaysTheConversationWasReset() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        commit();
        summaryGate = new CountDownLatch(1);
        var compact = RaceFixture.fork(() -> Commands.execute(Commands.Command.COMPACT, agent, channel, convo.peerId,
                convo, null, true));
        awaitSummaries(1);

        Commands.execute(Commands.Command.RESET, agent, channel, convo.peerId, convo);
        commit();
        summaryGate.countDown();

        assertEquals("> Compaction skipped\n\n" + RESET_REASON, compact.get(30, TimeUnit.SECONDS).responseText());
        assertEquals(0L, compactionCount(convo.id));
    }

    private static final String RESET_REASON =
            "The conversation was reset while it was being summarized, so nothing was stored.";

    @Test
    void slashCompactWaitsForTheRunningSummaryRatherThanRunningBesideIt() throws Exception {
        var agent = createAgent();
        var convo = conversation(agent);
        seed(convo, 26, 1200);
        commit();
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(nextTurnTokens(agent, convo.id) / 2));
        summaryGate = new CountDownLatch(1);
        run(agent, convo, "Next?");
        var running = CompactionGate.runningForTest(convo.id);
        assertNotNull(running);

        awaitSummaries(1);

        var compactResult = new AtomicReference<Commands.Result>();
        var slash = Thread.ofVirtual().start(() -> compactResult.set(Commands.execute(Commands.Command.COMPACT,
                Tx.run(() -> (Agent) Agent.findById(agent.id)), channel, convo.peerId,
                Tx.run(() -> (Conversation) Conversation.findById(convo.id)), null, true)));
        slash.join(500);
        assertTrue(slash.isAlive(), "/compact waits while the background summary runs");
        assertEquals(1, summaries.size(), "and sends nothing meanwhile");

        summaryGate.countDown();
        slash.join(30_000);
        assertFalse(slash.isAlive());

        assertEquals(1, mostSummariesAtOnce.get(), "never two summary calls on the conversation at once");
        assertTrue(compactResult.get().responseText().startsWith("> Conversation Compacted"),
                compactResult.get().responseText());
        assertEquals(2L, compactionCount(convo.id), "the background summary, then /compact's on what it left");
    }

    // ─── Helpers ────────────────────────────────────────────────────────

    private Agent createAgent() {
        var agent = new Agent();
        agent.name = "jf367-agent";
        agent.modelProvider = provider;
        agent.modelId = MODEL;
        agent.enabled = true;
        agent.save();
        return agent;
    }

    private Conversation conversation(Agent agent) {
        var convo = ConversationService.create(agent, channel, "u-jf367");
        conversations.add(convo.id);
        return convo;
    }

    /** The request the conversation's next turn starts from, as the gate counts it. */
    private int nextTurnTokens(Agent agent, Long conversationId) {
        var turn = CompactionGate.nextTurnRequest(agent, conversationId);
        assertNotNull(turn);
        return ContextWindowManager.adjustedPromptTokens(provider, MODEL,
                TokenUsageEstimator.estimateChatRequest(MODEL, turn.messages(), turn.tools()));
    }

    private static void awaitCompaction(Long conversationId) {
        var running = CompactionGate.runningForTest(conversationId);
        if (running == null) return;
        try {
            running.get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("the compaction did not end", e);
        }
    }

    /** Opens {@link #summaryGate} on the compaction the last turn left running, and returns how it ended. */
    private SessionCompactor.CompactionResult openGateAndAwait(Long conversationId) throws Exception {
        var running = CompactionGate.runningForTest(conversationId);
        assertNotNull(running, "the turn left a compaction running");
        summaryGate.countDown();
        return running.get(30, TimeUnit.SECONDS);
    }

    private void awaitSummaries(int count) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).until(() -> summaries.size() >= count);
        assertEquals(count, summaries.size(), "summary calls that reached the provider");
    }

    private long prologueRewrite(String field) {
        var stats = LatencyStats.snapshot().getAsJsonObject(channel);
        if (stats == null || !stats.has("prologue_rewrite")) return 0;
        return stats.getAsJsonObject("prologue_rewrite").get(field).getAsLong();
    }

    private static String systemPrompt(JsonObject request) {
        return request.getAsJsonArray("messages").get(0).getAsJsonObject().get("content").getAsString();
    }

    private static SessionCompaction latestCompaction(Long conversationId) {
        JPA.em().clear();
        var latest = Tx.run(() -> SessionCompaction.findLatest(Conversation.findById(conversationId)));
        assertNotNull(latest, "a summary was stored");
        return latest;
    }

    private static Instant compactionSince(Long conversationId) {
        JPA.em().clear();
        return Tx.run(() -> Conversation.<Conversation>findById(conversationId).compactionSince);
    }

    private static long compactionCount(Long conversationId) {
        JPA.em().clear();
        return Tx.run(() -> SessionCompaction.count("conversation.id = ?1", conversationId));
    }

    private static AgentRunner.RunResult run(Agent agent, Conversation convo, String message) throws Exception {
        var result = new AtomicReference<AgentRunner.RunResult>();
        var error = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var a = Tx.run(() -> (Agent) Agent.findById(agent.id));
                var c = Tx.run(() -> (Conversation) Conversation.findById(convo.id));
                result.set(AgentRunner.run(a, c, message));
            } catch (Exception e) {
                error.set(e);
            }
        });
        thread.join(60_000);
        assertFalse(thread.isAlive(), "the turn must finish within 60 s");
        if (error.get() != null) throw error.get();
        return result.get();
    }

    /** A streamed turn's completed reply; {@code onComplete} runs inside the completion callback. */
    private String stream(Agent agent, Conversation convo, String message, Runnable onComplete) throws Exception {
        var completed = new AtomicReference<String>();
        var failed = new AtomicReference<Exception>();
        var done = new CountDownLatch(1);
        var cb = new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                content -> {
                    onComplete.run();
                    completed.set(content);
                    done.countDown();
                },
                error -> {
                    failed.set(error);
                    done.countDown();
                },
                done::countDown);
        AgentRunner.runStreaming(agent, convo.id, channel, convo.peerId, message, new AtomicBoolean(false), cb, null);
        assertTrue(done.await(60, TimeUnit.SECONDS), "the streamed turn must end within 60 s");
        if (failed.get() != null) throw failed.get();
        return completed.get();
    }

    /** The streaming engine's turn with no reader attached, on a thread holding no transaction, and how it ended. */
    private static TurnOutcome streamUnread(Agent agent, Conversation convo, String message) throws Exception {
        var outcome = new AtomicReference<TurnOutcome>();
        var thread = Thread.ofVirtual().start(() -> {
            var a = Tx.run(() -> (Agent) Agent.findById(agent.id));
            var c = Tx.run(() -> (Conversation) Conversation.findById(convo.id));
            var cb = new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                    _ -> { }, () -> { });
            outcome.set(AgentRunner.runStreamingOnCallerThread(a, c, message, null,
                    new TurnOwnership.Acquire(new AtomicBoolean(), false), cb, false, null));
        });
        thread.join(60_000);
        assertFalse(thread.isAlive(), "the turn must finish within 60 s");
        return outcome.get();
    }

    private static boolean answersATool(JsonObject request) {
        var messages = request.getAsJsonArray("messages");
        return "tool".equals(messages.get(messages.size() - 1).getAsJsonObject().get("role").getAsString());
    }

    /** A turn offered the ledger tool and not yet answered by it. */
    private static boolean readsTheLedger(JsonObject request) {
        if (!request.has("tools") || !request.get("tools").toString().contains(LEDGER_TOOL)) return false;
        var messages = request.getAsJsonArray("messages");
        return !"tool".equals(messages.get(messages.size() - 1).getAsJsonObject().get("role").getAsString());
    }

    private static String ledgerCall(int promptTokens) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[
                  {"id":"call_1","type":"function","function":{"name":"%s","arguments":"{}"}}]},
                  "finish_reason":"tool_calls"}],"usage":{"prompt_tokens":%d,"completion_tokens":5}}"""
                .formatted(LEDGER_TOOL, promptTokens);
    }

    private static ToolRegistry.Tool ledgerTool(String result) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return LEDGER_TOOL; }
            @Override public String description() { return "Reads the ledger"; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) { return result; }
        };
    }

    /**
     * {@link #ledgerTool}, whose definition a background compaction gets only once {@code found} opens: one that stores
     * no summary waits for nothing else, so it could end before the test finds it running.
     */
    private static ToolRegistry.Tool ledgerToolHoldingTheCompaction(String result, CountDownLatch found) {
        var ledger = ledgerTool(result);
        return new ToolRegistry.Tool() {
            @Override public String name() { return ledger.name(); }
            @Override public String description() { return ledger.description(); }
            @Override public Map<String, Object> parameters() {
                try {
                    if ("compaction".equals(Thread.currentThread().getName()) && !found.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("the test never looked for the compaction");
                    }
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return ledger.parameters();
            }
            @Override public String execute(String argsJson, Agent agent) { return ledger.execute(argsJson, agent); }
        };
    }

    /**
     * {@link #ledgerTool} answering {@code []}, whose run is when a task's report lands in {@code conversationId}: its
     * notice, held for a wake, goes in {@code notice}.
     */
    private static ToolRegistry.Tool ledgerToolPostingANotice(Long conversationId, AtomicReference<Long> notice) {
        var ledger = ledgerTool("[]");
        return new ToolRegistry.Tool() {
            @Override public String name() { return ledger.name(); }
            @Override public String description() { return ledger.description(); }
            @Override public Map<String, Object> parameters() { return ledger.parameters(); }
            @Override public String execute(String argsJson, Agent agent) {
                notice.set(Tx.run(() -> BackgroundCompletion.post(Conversation.findById(conversationId),
                        "Task 'digest' (run 4) completed.", TaskRunReports.MESSAGE_KIND_RESULT, "{}").id));
                return ledger.execute(argsJson, agent);
            }
        };
    }

    /** A request's messages after its system prompt, an assistant's tool calls by name. */
    private static List<String> shown(List<ChatMessage> messages) {
        return messages.subList(1, messages.size()).stream().map(m -> m.toolCalls() != null && !m.toolCalls().isEmpty()
                ? m.role() + " calls " + String.join(", ", m.toolCalls().stream().map(c -> c.function().name()).toList())
                : m.role() + ": " + m.content()).toList();
    }

    /** A JSON array of ledger entries of at least {@code tokens} tokens, which the JSON compressor cuts to a few. */
    private static String ledgerJson(int tokens) {
        var entries = new ArrayList<String>();
        while (TokenUsageEstimator.estimateText(MODEL, "[" + String.join(",", entries) + "]").tokens() < tokens) {
            IntStream.range(0, 20).forEach(_ -> {
                int n = entries.size();
                entries.add("{\"id\":%d,\"account\":%d,\"memo\":\"Invoice %d settled against the March statement\"}"
                        .formatted(n, 40_000 + n, n));
            });
        }
        return "[" + String.join(",", entries) + "]";
    }

    /** The request's messages as the client's local tokenizer counts them, tools aside. */
    private static int asEstimated(JsonObject request) {
        var messages = new ArrayList<ChatMessage>();
        for (var element : request.getAsJsonArray("messages")) {
            var message = element.getAsJsonObject();
            var content = message.get("content");
            messages.add(new ChatMessage(message.get("role").getAsString(),
                    content != null && content.isJsonPrimitive() ? content.getAsString() : "", null, null, null));
        }
        return TokenUsageEstimator.estimateChatRequest(MODEL, messages, List.of()).promptTokens();
    }

    private static String reply(String content, int promptTokens) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":%d,"completion_tokens":5}}""".formatted(content, promptTokens);
    }

    /** Alternating user and assistant rows of {@code chars} characters of ledger prose, near 4 characters a token. */
    private static void seed(Conversation convo, int rows, int chars) {
        Tx.run(() -> {
            var managed = (Conversation) Conversation.findById(convo.id);
            IntStream.range(0, rows).forEach(r -> {
                var sb = new StringBuilder(chars + 120);
                sb.append("Row ").append(r).append('.');
                for (int i = 0; sb.length() < chars; i++) {
                    sb.append(" Note ").append(i).append(": the ledger for account ").append(r * 10_000 + i)
                            .append(" lists invoices, refunds and adjustments in order.");
                }
                if (r % 2 == 0) ConversationService.appendUserMessage(managed, sb.toString());
                else ConversationService.appendAssistantMessage(managed, sb.toString(), null);
            });
        });
    }

    private static void commit() {
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }
}
