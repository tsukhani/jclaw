import agents.AgentRunner;
import agents.BackgroundCompletion;
import agents.ConversationSink;
import agents.CurrentTimeInjector;
import agents.QueueDrainOrchestrator;
import agents.RunCancelledException;
import agents.ToolRegistry;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.Message;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTurnStream;
import services.EventLogger;
import services.SubagentRegistry;
import services.TaskRunReports;
import services.Tx;
import services.scrape.ScrapeJobService;
import services.telemetry.OtelRuntime;
import services.voice.VoiceOverlays;
import tools.SubagentSpawnTool;
import tools.SubagentYieldTool;
import tools.WebScrapeTool;
import tools.scrape.ScrapeJobRequest;
import utils.AppClock;
import utils.CircuitBreakers;
import utils.LatencyStats;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/**
 * JF-678: a subagent's yield resume, a task run's report and a scrape job's follow-up run on the streaming engine with
 * no reader attached. The conversation's views get the turn's tokens as the model sends them; the turn saves the rows
 * and usage a sync turn saves, plus its reasoning, and its latency trace gains the first token and the tool rounds. A
 * provider failure is retried, failed over or saved as the reply, which goes to the conversation's channel, as the sync
 * engine's was, unless a view may have seen a delta of the failing call: then the failure ends the call, and its error
 * reply is saved and sent.
 */
class BackgroundTurnStreamingTest extends UnitTest {

    private static final String MODEL = "background-model";
    private static final String FALLBACK_MODEL = "background-fallback";
    private static final String NOOP = "jf678_noop";
    private static final String ASK = "Run the tool, then answer.";
    private static final String ANNOUNCE = "[subagent result] the report is ready";
    private static final String JOB_DONE = "[scrape] The crawl of example.org finished: 3 pages read.";
    private static final String THOUGHT = "The tool ran, so I can answer.";
    private static final String PROVIDER_ERROR_REPLY =
            "I'm sorry, I encountered an error communicating with the AI provider. Please try again.";
    private static final Long MISSING_CHILD = 999_999_999L;
    /** Past the 1 ms below which the persist is not timed. */
    private static final long PERSIST_HOLD_MS = 20;
    /** Well past the broken attempt's first token, which comes at once. */
    private static final long RETRY_FIRST_TOKEN_MS = 1_000;

    private interface Responder {
        void respond(HttpExchange exchange) throws Exception;
    }

    private final List<Responder> script = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<Long> conversations = new CopyOnWriteArrayList<>();
    private HttpServer llmServer;
    private ExecutorService serverThreads;
    private String provider;
    private String fallbackProvider;

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.publishForTest(List.of(noopTool(), new SubagentYieldTool()));
        provider = "jf678-" + UUID.randomUUID().toString().substring(0, 8);
        fallbackProvider = provider + "-fb";
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // A call held mid-stream must not hold up the next one.
        serverThreads = Executors.newCachedThreadPool();
        llmServer.setExecutor(serverThreads);
        llmServer.createContext("/chat/completions", exchange -> {
            try {
                var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int call;
                synchronized (bodies) {
                    call = bodies.size();
                    bodies.add(body);
                }
                script.get(Math.min(call, script.size() - 1)).respond(exchange);
            } catch (Exception _) {
                exchange.close();
            }
        });
        llmServer.start();
        register(provider, MODEL);
        register(fallbackProvider, FALLBACK_MODEL);
    }

    @AfterEach
    void tearDown() {
        try {
            if (llmServer != null) llmServer.stop(0);
            if (serverThreads != null) serverThreads.shutdownNow();
            for (var name : new String[] {provider, fallbackProvider}) {
                for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                    ConfigService.delete("provider." + name + suffix);
                }
                CircuitBreakers.remove(LlmResilience.breakerName(name));
            }
            ProviderRegistry.refresh();
            conversations.forEach(ConversationQueue::forgetForTest);
        } finally {
            ToolRegistryFixture.release();
        }
    }

    // --- the watchers get each token as the model sends it ---

    @Test
    void aYieldResumesTokensReachTheConversationsWatchersWhileTheModelIsStillSendingItsReply() throws Exception {
        var convo = seedConversation("web");
        var run = seedYieldedRun(convo);

        var rows = tokensReachWatchersMidStream(convo, () -> SubagentSpawnTool.runAsyncAndAnnounce(run.id(),
                MISSING_CHILD, run.childConversationId(), convo.id, convo.agent.name, "session", "fresh", "probe", 30,
                "read the logs"));

        assertEquals(List.of("user: Subagent failed (probe): Subagent rows vanished before AgentRunner.run",
                "assistant: Hello."), rows);
    }

    @Test
    void aTaskReportsTokensReachTheConversationsWatchersWhileTheModelIsStillSendingItsReply() throws Exception {
        var convo = seedConversation("web");
        var runId = seedReportedTaskRun(convo);

        var rows = tokensReachWatchersMidStream(convo,
                () -> assertTrue(TaskRunReports.report(runId, BackgroundCompletion::wake), "the report was posted"));

        assertEquals(List.of("user: [task result] Task 'digest' (run " + runId + ") completed in 1.0 s. The task has no "
                + "delivery set, so its output is only on the Tasks page. Tell the user how the run ended, without "
                + "fetching or repeating its output here.", "assistant: Hello."), rows);
    }

    @Test
    void aScrapeFollowUpsTokensReachTheConversationsWatchersWhileTheModelIsStillSendingItsReply() throws Exception {
        var convo = seedConversation("web");
        var job = new AtomicReference<Long>();
        try {
            var rows = tokensReachWatchersMidStream(convo, () -> job.set(ScrapeJobService.submitForTest(convo.agent,
                    convo.id, ScrapeJobRequest.forOperator(JsonParser.parseString(
                            "{\"url\":\"https://jobs.test/\",\"maxPages\":10,\"maxDepth\":1}").getAsJsonObject()),
                    true, (_, _, _) -> new WebScrapeTool.JobCrawl("Read nothing.\n", null, null),
                    BackgroundCompletion::wake).id));

            assertEquals(List.of("user: Background scrape job " + job.get() + " for https://jobs.test/ failed: No page "
                    + "was read.\n\nRead nothing.", "assistant: Hello."), rows);
        } finally {
            deleteTree(AgentService.workspacePath(convo.agent.name));
        }
    }

    // --- what the turn saves and times ---

    @Test
    void aYieldResumeSavesTheRowsAndUsageASyncTurnSavesAndKeepsItsReasoning() {
        script.addAll(List.of(json(toolCall()), json(thoughtReply("Done.", THOUGHT)), json(toolCall()),
                json(thoughtReply("Done.", THOUGHT))));
        var sync = seedConversation("web");
        var resumed = seedConversation(sync.agent, "web");
        seedRequest(resumed, ASK);

        AppClock.runWith(atTheStartOfAMinute(), () -> {
            AgentRunner.run(sync.agent, sync, ASK);
            AgentRunner.resumeAndDeliver(resumed.agent, resumed);
        });

        var expected = List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: Done.");
        assertEquals(clockLine(bodies.getFirst()), clockLine(bodies.get(2)),
                "test precondition: both prompts carry the same clock line, so their local estimates can match");
        assertEquals(expected, rows(sync.id));
        assertEquals(expected, rows(resumed.id));
        assertEquals(Arrays.asList(null, null, null, null), reasoning(sync.id), "the sync engine saves no reasoning");
        assertEquals(Arrays.asList(null, null, null, THOUGHT), reasoning(resumed.id));
        assertEquals(usageWithoutTimings(sync.id), usageWithoutTimings(resumed.id));
        var usage = usageWithoutTimings(resumed.id).get(3);
        assertEquals(220, usage.get("prompt").getAsInt());
        assertEquals(9, usage.get("completion").getAsInt());
        assertEquals(229, usage.get("total").getAsInt());
        assertEquals(2, usage.get("calls").getAsInt());
    }

    @Test
    void aWakesTraceTimesWhatASyncTurnTimedPlusItsFirstTokenAndToolRound() {
        script.addAll(List.of(json(toolCall()), json(reply("Done.")), json(toolCall()), json(reply("Done."))));
        var suffix = Long.toString(System.nanoTime() % 10_000_000_000L);
        var syncChannel = "jf678-sync-" + suffix;
        var resumeChannel = "jf678-resume-" + suffix;
        // Every wake streams, a drained one too (JF-679): a sync turn on the wake's text is the baseline.
        var sync = seedConversation(syncChannel);
        AgentRunner.run(sync.agent, sync, JOB_DONE);
        var resumed = seedConversation(resumeChannel);

        BackgroundCompletion.wake(resumed.agent, resumed,
                postNotice(resumed, ScrapeJobService.MESSAGE_KIND_COMPLETE, JOB_DONE), true);

        var expected = List.of("user: " + JOB_DONE, "assistant: ", "tool: ok", "assistant: Done.");
        assertEquals(expected, rows(sync.id));
        assertEquals(expected, rows(resumed.id));
        var syncSegments = segmentCounts(syncChannel);
        var resumeSegments = segmentCounts(resumeChannel);
        assertEquals(1L, syncSegments.get("total"));
        // The sync turn recalls memories on its text; a wake's request is the saved notice, so it has none to recall on.
        assertEquals(1L, syncSegments.remove("memory_recall_count"));
        syncSegments.remove("memory_recall");
        var shared = new TreeMap<>(resumeSegments);
        shared.keySet().retainAll(syncSegments.keySet());
        assertEquals(syncSegments, shared, "every segment the sync engine timed, timed as often");
        var added = new TreeMap<>(resumeSegments);
        added.keySet().removeAll(syncSegments.keySet());
        // The persist mark is timed only when the write takes 1 ms or more.
        added.remove("persist");
        assertEquals(Map.of("ttft", 1L, "ttft_first_signal", 1L, "stream_body", 1L, "tool_round_count", 1L,
                "tool_exec", 1L, "tool_gap", 1L), added, "the first-token and tool-round marks the spike expects");
        assertEquals(1, segment(resumeChannel, "tool_round_count", "sum_ms"), "one tool round");
    }

    @Test
    void aResumeWhoseReplyWriteIsHeldPastAMillisecondTimesItsPersistOnce() {
        script.add(json(reply("Done.")));
        var channel = "jf805-persist-" + Long.toString(System.nanoTime() % 10_000_000_000L);
        var convo = seedConversation(channel);
        seedRequest(convo, ANNOUNCE);

        ConversationSink.callWithReplyCommitHookForTest(() -> pause(PERSIST_HOLD_MS), () -> {
            AgentRunner.resumeAndDeliver(convo.agent, convo);
            return null;
        });

        assertEquals(List.of("user: " + ANNOUNCE, "assistant: Done."), rows(convo.id));
        assertEquals(1L, segmentCounts(channel).get("persist"), "a write of 1 ms or more is timed, once");
        long persisted = segment(channel, "persist", "sum_ms");
        assertTrue(persisted >= PERSIST_HOLD_MS, "the write was held " + PERSIST_HOLD_MS + " ms, timed " + persisted);
    }

    @Test
    void aResumeLogsItsPromptAndItsModelCallInTheStreamingEnginesWording() {
        script.add(json(reply("Done.")));
        var convo = seedConversation("web");
        seedRequest(convo, ANNOUNCE);

        var events = EventLogger.captureForTest(() -> AgentRunner.resumeAndDeliver(convo.agent, convo));

        assertEquals(List.of("Streaming: assembling prompt for conversation id: " + convo.id,
                        "Streaming: calling %s / %s (3 messages, 2 tools, 0 skills)".formatted(provider, MODEL),
                        "Streaming complete (5 chars) [120 prompt, 4 completion, 124 total tokens, N s]"),
                events.stream().filter(e -> "llm".equals(e.category()))
                        .map(e -> e.message().replaceAll("\\d+\\.\\ds]$", "N s]")).toList());
    }

    @Test
    void aResumesTtftAfterAnAttemptTakenBackIsThatAttemptsFirstToken() {
        script.addAll(List.of(brokenAfter("Recov"), firstTokenAfter(RETRY_FIRST_TOKEN_MS, "Recovered.")));
        var channel = "jf805-ttft-" + Long.toString(System.nanoTime() % 10_000_000_000L);
        var convo = seedConversation(channel);
        seedRequest(convo, ANNOUNCE);

        AgentRunner.resumeAndDeliver(convo.agent, convo);

        assertEquals(List.of("user: " + ANNOUNCE, "assistant: Recovered."), rows(convo.id));
        assertEquals(2, bodies.size(), "test precondition: the broken attempt was taken back and asked again");
        assertEquals(1L, segmentCounts(channel).get("ttft"));
        long ttft = segment(channel, "ttft", "sum_ms");
        long body = segment(channel, "stream_body", "sum_ms");
        assertTrue(ttft < RETRY_FIRST_TOKEN_MS, "ttft is " + ttft + " ms, so it ends at the broken attempt's token, "
                + "not at the retry's, which came " + RETRY_FIRST_TOKEN_MS + " ms into its call");
        assertTrue(body >= RETRY_FIRST_TOKEN_MS, "the stream body runs from that token, through the retry: " + body);
    }

    // --- a provider's failure, with no reader attached ---

    @Test
    void aResumeRetriesAServerErrorBeforeAnyOutputAndSpeaksTheReply() {
        script.addAll(List.of(status(500, "upstream down"), json(reply("Recovered."))));
        var convo = seedConversation("voice");
        seedRequest(convo, ANNOUNCE);

        var spoken = speakWhile(convo, () -> AgentRunner.resumeAndDeliver(convo.agent, convo));

        assertEquals(List.of(new Spoken("Recovered.", true)), spoken);
        assertEquals(2, bodies.size(), "the 500 was retried");
        assertEquals(List.of("user: " + ANNOUNCE, "assistant: Recovered."), rows(convo.id));
    }

    @Test
    void aResumeWhoseStreamBreaksAfterATokenNoViewSawIsAskedAgainAndSpeaksTheReply() {
        script.addAll(List.of(brokenAfter("Recov"), json(reply("Recovered."))));
        var convo = seedConversation("voice");
        seedRequest(convo, ANNOUNCE);

        var spoken = speakWhile(convo, () -> AgentRunner.resumeAndDeliver(convo.agent, convo));

        assertEquals(List.of(new Spoken("Recovered.", true)), spoken);
        assertEquals(2, bodies.size(), "no view saw the broken attempt's token, so it was asked again");
        assertEquals(List.of("user: " + ANNOUNCE, "assistant: Recovered."), rows(convo.id));
    }

    @Test
    void aResumeWhoseStreamBreaksAfterATokenNoViewSawFailsOverToItsAgentsFallback() {
        script.addAll(List.of(brokenAfter("Recov"), brokenAfter("Recov"), brokenAfter("Recov"), brokenAfter("Recov"),
                json(reply("From the fallback."))));
        var convo = seedConversation("voice");
        withFallback(convo.agent);
        seedRequest(convo, ANNOUNCE);

        var spoken = speakWhile(convo, () -> AgentRunner.resumeAndDeliver(convo.agent, convo));

        assertEquals(List.of(new Spoken("From the fallback.", true)), spoken);
        assertEquals(List.of(MODEL, MODEL, MODEL, MODEL, FALLBACK_MODEL),
                bodies.stream().map(BackgroundTurnStreamingTest::model).toList());
        assertEquals(List.of("user: " + ANNOUNCE, "assistant: From the fallback."), rows(convo.id));
    }

    @Test
    void aResumeWhoseStreamBreaksAfterAViewHeardATokenSavesAndSpeaksTheErrorReply() {
        script.addAll(List.of(brokenAfter("Recov"), json(reply("Recovered."))));
        var convo = seedConversation("voice");
        seedRequest(convo, ANNOUNCE);
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(convo.id, null, sink);
        try {
            var spoken = speakWhile(convo, () -> AgentRunner.resumeAndDeliver(convo.agent, convo));

            assertEquals(List.of(new Spoken(PROVIDER_ERROR_REPLY, true)), spoken);
            assertEquals(1, bodies.size(), "a retry would show its answer after the text the view already has");
            assertEquals(List.of("user: " + ANNOUNCE, "assistant: " + PROVIDER_ERROR_REPLY), rows(convo.id));
            var events = sink.awaitUntil(all -> types(all).contains("complete"), "heard the turn end");
            assertEquals(List.of("init", "token: Recov", "complete: " + PROVIDER_ERROR_REPLY), frames(events));
        } finally {
            unsubscribe.run();
        }
    }

    @Test
    void aViewOpenedAfterARetryNoViewSawGetsOnlyTheRetrysTokens() throws Exception {
        var heard = new CountDownLatch(1);
        script.addAll(List.of(brokenAfter("Recov"), streamedInTwo("Recovered", ".", heard)));
        var convo = seedConversation("web");
        seedRequest(convo, ANNOUNCE);
        var error = new AtomicReference<Throwable>();
        var turn = Thread.ofVirtual().start(() -> {
            try {
                AgentRunner.resumeAndDeliver(convo.agent, convo);
            } catch (Throwable t) {
                error.set(t);
            }
        });
        var sink = new ConversationTurnStreamTest.RecordingSink();
        Runnable unsubscribe = () -> { };
        try {
            AwaitFixture.await().untilAsserted(() -> assertEquals(2, bodies.size(), "asked the model again"));
            unsubscribe = ConversationTurnStream.subscribe(convo.id, null, sink);
            sink.awaitUntil(events -> tokens(events).equals(List.of("Recovered")), "heard the retry's first token");
            heard.countDown();
            turn.join(30_000);
            assertFalse(turn.isAlive(), "the turn ends within 30 s");
            if (error.get() != null) throw new AssertionError(error.get());

            var events = sink.awaitUntil(all -> types(all).contains("complete"), "heard the turn end");
            assertEquals(List.of("init", "token: Recovered", "token: .", "status: {\"contextTokens\":120}",
                    "status: usage 120 + 4", "complete: Recovered."), frames(events));
            assertEquals(List.of("user: " + ANNOUNCE, "assistant: Recovered."), rows(convo.id));
        } finally {
            heard.countDown();
            unsubscribe.run();
        }
    }

    @Test
    void aViewOpenedAfterAnUnreadSynthesisRetryWasTakenBackGetsNoneOfItsTokens() throws Exception {
        var reached = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        script.addAll(List.of(json(toolCall()), json(reply("")), brokenAfter("Partly synthes"),
                brokenAfter("Partly synthes"), brokenAfter("Partly synthes"), brokenAfter("Partly synthes"),
                heldUntil(reached, go, reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        seedRequest(convo, ASK);
        var error = new AtomicReference<Throwable>();
        var turn = Thread.ofVirtual().start(() -> {
            try {
                AgentRunner.resumeAndDeliver(convo.agent, convo);
            } catch (Throwable t) {
                error.set(t);
            }
        });
        var sink = new ConversationTurnStreamTest.RecordingSink();
        Runnable unsubscribe = () -> { };
        try {
            assertTrue(reached.await(60, TimeUnit.SECONDS), "test precondition: the turn asked the fallback");
            unsubscribe = ConversationTurnStream.subscribe(convo.id, null, sink);
            go.countDown();
            turn.join(30_000);
            assertFalse(turn.isAlive(), "the turn ends within 30 s");
            if (error.get() != null) throw new AssertionError(error.get());

            var events = sink.awaitUntil(all -> types(all).contains("complete"), "heard the turn end");
            assertEquals(List.of("From the fallback."), tokens(events),
                    "each broken retry's tokens were taken back, so a view opened since never gets them");
            assertEquals(List.of(MODEL, MODEL, MODEL, MODEL, MODEL, MODEL, FALLBACK_MODEL),
                    bodies.stream().map(BackgroundTurnStreamingTest::model).toList());
            assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: From the fallback."),
                    rows(convo.id));
        } finally {
            go.countDown();
            unsubscribe.run();
        }
    }

    @Test
    void aResumeFailsOverToItsAgentsFallbackOnARefusal() {
        script.addAll(List.of(status(400, "refused"), json(reply("From the fallback."))));
        var convo = seedConversation("voice");
        withFallback(convo.agent);
        seedRequest(convo, ANNOUNCE);

        var spoken = speakWhile(convo, () -> AgentRunner.resumeAndDeliver(convo.agent, convo));

        assertEquals(List.of(new Spoken("From the fallback.", true)), spoken);
        assertEquals(List.of(MODEL, FALLBACK_MODEL), bodies.stream().map(BackgroundTurnStreamingTest::model).toList());
        assertEquals(List.of("user: " + ANNOUNCE, "assistant: From the fallback."), rows(convo.id));
    }

    @Test
    void aResumeWhoseProviderRefusesWithNoFallbackSavesTheErrorReplyAndSpeaksIt() {
        script.add(status(400, "refused"));
        var convo = seedConversation("voice");
        seedRequest(convo, ANNOUNCE);

        var spoken = speakWhile(convo, () -> AgentRunner.resumeAndDeliver(convo.agent, convo));

        assertEquals(List.of(new Spoken(PROVIDER_ERROR_REPLY, true)), spoken);
        assertEquals(1, bodies.size(), "a refusal is not asked again");
        assertEquals(List.of("user: " + ANNOUNCE, "assistant: " + PROVIDER_ERROR_REPLY), rows(convo.id));
    }

    @Test
    void aResumeWhoseAgentsProviderIsMissingSavesThatReplyAndSpeaksIt() {
        var missing = provider + "-gone";
        var convo = seedConversation("voice", missing);
        seedRequest(convo, ANNOUNCE);

        var spoken = speakWhile(convo, () -> AgentRunner.resumeAndDeliver(convo.agent, convo));

        var reply = ("No LLM provider configured: '%s' is not set up, and this agent has no configured fallback. "
                + "Add it in Settings, or give the agent another provider or a fallback.").formatted(missing);
        assertEquals(List.of(new Spoken(reply, true)), spoken);
        assertEquals(0, bodies.size());
        assertEquals(List.of("user: " + ANNOUNCE, "assistant: " + reply), rows(convo.id));
    }

    // --- where the reply goes, and when ---

    @Test
    void aResumeOnVoiceSpeaksItsReplyWhileItStillHoldsTheConversation() {
        script.add(json(reply("Spoken first.")));
        var convo = seedConversation("voice");
        seedRequest(convo, ANNOUNCE);

        var spoken = speakWhile(convo, () -> AgentRunner.resumeAndDeliver(convo.agent, convo));

        assertEquals(List.of(new Spoken("Spoken first.", true)), spoken,
                "spoken before a message waiting behind the turn can run");
        assertFalse(ConversationQueue.isBusy(convo.id), "released once spoken");
    }

    @Test
    void aResumesTraceEndsBeforeItsReplyIsSpokenAsTheSyncEnginesDid() {
        script.add(json(reply("Timed apart.")));
        var convo = seedConversation("voice");
        seedRequest(convo, ANNOUNCE);
        long before = Math.max(0, segment("voice", "total", "count"));
        var timedWhenSpoken = new CopyOnWriteArrayList<Long>();
        VoiceOverlays.Speaker speaker = (_, _) -> timedWhenSpoken.add(segment("voice", "total", "count"));
        VoiceOverlays.open(convo.id, speaker);
        try {
            AgentRunner.resumeAndDeliver(convo.agent, convo);
        } finally {
            VoiceOverlays.close(convo.id, speaker);
        }

        assertEquals(List.of(before + 1), timedWhenSpoken, "the turn's total was timed before the overlay spoke");
    }

    @Test
    void aResumeThatQueuesBehindABusyConversationSpeaksNoQueuedNotice() {
        var convo = seedConversation("voice");
        seedRequest(convo, ANNOUNCE);
        long held = ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("held", "voice", convo.peerId, convo.agent), null);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, held, "test precondition: the conversation was free");

        var spoken = speakWhile(convo, () -> AgentRunner.resumeAndDeliver(convo.agent, convo));

        assertEquals(List.of(), spoken, "the drained turn speaks its reply; a queued notice is for an inbound sender");
        assertEquals(0, bodies.size());
        assertEquals(1, ConversationQueue.getQueueSize(convo.id));
    }

    @Test
    void aSpeakerThatThrowsReachesTheResumesCallerOnceTheConversationIsFree() {
        script.add(json(reply("Never heard.")));
        var convo = seedConversation("voice");
        seedRequest(convo, ANNOUNCE);
        VoiceOverlays.Speaker speaker = (_, _) -> {
            throw new IllegalStateException("the overlay closed");
        };
        VoiceOverlays.open(convo.id, speaker);
        try {
            var thrown = assertThrows(IllegalStateException.class,
                    () -> AgentRunner.resumeAndDeliver(convo.agent, convo));

            assertEquals("the overlay closed", thrown.getMessage());
            assertFalse(ConversationQueue.isBusy(convo.id));
            assertEquals(List.of("user: " + ANNOUNCE, "assistant: Never heard."), rows(convo.id));
        } finally {
            VoiceOverlays.close(convo.id, speaker);
        }
    }

    @Test
    void aWebResumeSendsItsReplyNowhereAndSavesIt() {
        script.add(json(reply("Read it.")));
        var convo = seedConversation("web");
        seedRequest(convo, ANNOUNCE);

        var result = AgentRunner.runYieldResume(convo.agent, convo);

        assertEquals("Read it.", result.response());
        assertEquals(convo.id, result.conversation().id);
        assertFalse(result.truncated());
        assertTrue(result.sendsReply());
        assertEquals(List.of("user: " + ANNOUNCE, "assistant: Read it."), rows(convo.id));
        assertFalse(ConversationQueue.isBusy(convo.id));
    }

    @Test
    void aResumeThatYieldsAgainReturnsTheRunItWaitsOnAndSpeaksNothing() {
        var convo = seedConversation("voice");
        var runId = seedRunningRun(convo);
        script.add(json(yieldOnly(runId)));
        seedRequest(convo, ANNOUNCE);

        var result = new AtomicReference<AgentRunner.RunResult>();
        var spoken = speakWhile(convo, () -> result.set(AgentRunner.runYieldResume(convo.agent, convo)));

        assertEquals(AgentRunner.YIELDED_RESPONSE, result.get().response());
        assertEquals(List.of(runId), result.get().yieldedRunIds());
        assertEquals(List.of(), spoken);
        assertEquals(1, bodies.size());
        assertFalse(ConversationQueue.isBusy(convo.id));
    }

    // --- the notice the turn reads ---

    @Test
    void aWakeOnABusyConversationQueuesWithItsNoticeAndTheDrainedTurnReadsIt() {
        script.add(json(reply("Read it.")));
        var convo = seedConversation("web");
        long held = ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("held", "web", convo.peerId, convo.agent), null);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, held, "test precondition: the conversation was free");
        var notice = postNotice(convo, ScrapeJobService.MESSAGE_KIND_COMPLETE, JOB_DONE);

        BackgroundCompletion.wake(convo.agent, convo, notice, true);

        assertEquals(0, bodies.size(), "the wake waits for the turn holding the conversation");
        assertEquals(1, ConversationQueue.getQueueSize(convo.id));
        QueueDrainOrchestrator.runOwned(convo.id, held, ConversationQueue.drain(convo.id, held));
        AwaitFixture.await().untilAsserted(() -> {
            assertFalse(ConversationQueue.isBusy(convo.id), "the drained wake's turn ended");
            assertEquals(2, rows(convo.id).size(), "the drained wake replied");
        });
        assertEquals(JOB_DONE, newestUserLine(bodies.getFirst()), "the drained turn took its notice");
        assertEquals(List.of("user: " + JOB_DONE, "assistant: Read it."), rows(convo.id));
        assertEquals(Set.of(), BackgroundCompletion.untaken(convo.id));
    }

    @Test
    void aWokenTurnsInitNamesTheNewestRowSavedBeforeItNotItsNoticeSavedWhileTheTurnBeforeRan() {
        script.add(json(reply("Read it.")));
        var convo = seedConversation("web");
        seedRequest(convo, "ONE");
        // The notice is saved while ONE's turn runs, so ONE's reply, saved after it, is the newest row the woken turn finds.
        var notice = postNotice(convo, ScrapeJobService.MESSAGE_KIND_COMPLETE, JOB_DONE);
        Long oneReply = Tx.run(() -> ConversationService.appendAssistantMessage(Conversation.findById(convo.id), "One.",
                null).id);
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(convo.id, null, sink);
        try {
            BackgroundCompletion.wake(convo.agent, convo, notice, true);

            var events = sink.awaitUntil(all -> types(all).contains("complete"), "heard the woken turn end");
            var init = events.stream().map(ConversationTurnStreamTest.Event::data)
                    .filter(data -> "init".equals(field(data, "type"))).findFirst().orElseThrow();
            assertEquals(String.valueOf(oneReply), field(init, "after"),
                    "the row the woken turn's own rows come after, which its reply bubble pairs by (JF-1472)");
            assertEquals("", field(init, "messageId"), "the woken turn saved no request");
            // Taking the notice moves its time to the end, not its id, which still sorts before ONE's reply.
            assertEquals(List.of("user: ONE", "assistant: One.", "user: " + JOB_DONE, "assistant: Read it."), rows(convo.id));
            assertTrue(notice < oneReply, "test precondition: the notice's id predates ONE's reply");
        } finally {
            unsubscribe.run();
        }
    }

    @Test
    void aWakeWhoseNoticeWasWithdrawnBeforeItsTurnTookItRunsNothingAndFreesTheConversation() throws Exception {
        var convo = seedConversation("voice");
        var notice = postNotice(convo, SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE, ANNOUNCE);
        assertTrue(BackgroundCompletion.withdraw(convo.id, notice), "test precondition: no turn took it");
        var resume = AgentRunner.class.getDeclaredMethod("resumeAndDeliver", Agent.class, Conversation.class,
                Long.class);
        resume.setAccessible(true);

        var published = new CopyOnWriteArrayList<String>();
        BiConsumer<Long, byte[]> observer = (id, frame) -> {
            if (convo.id.equals(id)) published.add(new String(frame, StandardCharsets.UTF_8));
        };
        var midTurn = ConversationTurnStream.observeFramesForTest(observer);
        var terminal = ConversationTurnStream.observeTerminalFramesForTest(observer);
        var view = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(convo.id, null, view);
        List<Spoken> spoken;
        try {
            spoken = speakWhile(convo, () -> {
                try {
                    resume.invoke(null, convo.agent, convo, notice);
                } catch (IllegalAccessException | InvocationTargetException e) {
                    throw new AssertionError(e);
                }
            });
        } finally {
            unsubscribe.run();
            midTurn.run();
            terminal.run();
        }

        assertEquals(List.of(), spoken);
        assertEquals(List.of(), published, "the conversation's views were shown no turn");
        assertEquals(List.of(), view.raw());
        assertNull(ConversationTurnStream.current(convo.id));
        assertEquals(0, bodies.size());
        assertEquals(List.of("user: " + ANNOUNCE), rows(convo.id));
        assertFalse(ConversationQueue.isBusy(convo.id));
    }

    @Test
    void aWakeWhoseNoticeWasWithdrawnEndsTheTurnSpanItBegan() throws Exception {
        TelemetryDefaults.reset();
        OtelRuntime.init();
        try {
            var convo = seedConversation("voice");
            var notice = postNotice(convo, SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE, ANNOUNCE);
            assertTrue(BackgroundCompletion.withdraw(convo.id, notice), "test precondition: no turn took it");
            var resume = AgentRunner.class.getDeclaredMethod("resumeAndDeliver", Agent.class, Conversation.class,
                    Long.class);
            resume.setAccessible(true);

            var spans = OtelRuntime.captureForTest(() -> {
                try {
                    resume.invoke(null, convo.agent, convo, notice);
                } catch (IllegalAccessException | InvocationTargetException e) {
                    throw new AssertionError(e);
                }
            });

            assertEquals(1L, spans.stream().filter(span -> "turn".equals(span.getName())).count(),
                    "the turn span it began is ended, so it is exported");
        } finally {
            TelemetryDefaults.reset();
        }
    }

    // --- a turn that cannot run ---

    @Test
    void aResumeKilledAtItsFirstCheckpointThrowsTheKillAndCallsNoModel() {
        var convo = seedConversation("web");
        seedRequest(convo, ANNOUNCE);

        var thrown = assertThrows(RunCancelledException.class, () -> SubagentRegistry.runAs(
                new SubagentRegistry.RunScope(-1L, new AtomicBoolean(true)),
                () -> AgentRunner.runYieldResume(convo.agent, convo)));

        assertEquals("Subagent run -1 canceled by operator", thrown.getMessage());
        assertEquals(0, bodies.size());
        assertEquals(List.of("user: " + ANNOUNCE), rows(convo.id), "a kill saves no stop marker");
        assertFalse(ConversationQueue.isBusy(convo.id));
    }

    @Test
    void aResumeOnAConversationThatIsGoneThrowsAndCallsNoModel() {
        var seeded = seedConversation("web");
        var missing = new Conversation();
        missing.id = Long.MAX_VALUE - seeded.id;
        missing.agent = seeded.agent;
        missing.channelType = seeded.channelType;
        missing.peerId = seeded.peerId;
        conversations.add(missing.id);

        var thrown = assertThrows(RuntimeException.class, () -> AgentRunner.runYieldResume(missing.agent, missing));

        assertEquals("Conversation not found", thrown.getMessage());
        assertEquals(0, bodies.size());
        assertFalse(ConversationQueue.isBusy(missing.id));
    }

    @Test
    void aTaskReportWhoseChatIsDeletedBeforeItsTurnStartsEndsWithoutAnUncaughtErrorAndFreesItsNotice() {
        var convo = seedConversation("web");
        var runId = seedReportedTaskRun(convo);

        var events = EventLogger.captureForTest(() -> assertTrue(TaskRunReports.report(runId,
                (agent, chat, notice, ownerInitiated) -> {
                    deleteConversation(chat);
                    BackgroundCompletion.wake(agent, chat, notice, ownerInitiated);
                }), "the result was posted"));

        assertEquals(List.of("Task run %d: the turn that reports it failed: Conversation not found".formatted(runId)),
                events.stream().filter(e -> "task".equals(e.category())).map(EventLogger.Captured::message).toList());
        assertEquals(0, bodies.size(), "no model was asked");
        assertEquals(Set.of(), BackgroundCompletion.untaken(convo.id), "the wake released the notice it never took");
        assertFalse(ConversationQueue.isBusy(convo.id));
    }

    @Test
    void aScrapeFollowUpWhoseChatIsDeletedBeforeItsTurnStartsEndsWithoutAnUncaughtErrorAndFreesItsNotice()
            throws Exception {
        var convo = seedConversation("web");
        var job = new AtomicReference<Long>();
        String failed = "the completion turn failed: Conversation not found";
        try {
            var events = EventLogger.captureMatchingForTest(
                    e -> "scrape".equals(e.category()) && e.message().endsWith(failed), seen -> {
                        job.set(ScrapeJobService.submitForTest(convo.agent, convo.id, ScrapeJobRequest.forOperator(
                                JsonParser.parseString("{\"url\":\"https://jobs.test/\",\"maxPages\":10,\"maxDepth\":1}")
                                        .getAsJsonObject()), true,
                                (_, _, _) -> new WebScrapeTool.JobCrawl("Read nothing.\n", null, null),
                                (agent, chat, notice, ownerInitiated) -> {
                                    deleteConversation(chat);
                                    BackgroundCompletion.wake(agent, chat, notice, ownerInitiated);
                                }).id);
                        AwaitFixture.await().untilAsserted(() ->
                                assertFalse(seen.isEmpty(), "logged the completion turn's failure"));
                    });

            assertEquals(List.of("Scrape job %d: %s".formatted(job.get(), failed)),
                    events.stream().map(EventLogger.Captured::message).toList());
            assertEquals(0, bodies.size(), "no model was asked");
            assertEquals(Set.of(), BackgroundCompletion.untaken(convo.id), "the wake released the notice it never took");
            assertFalse(ConversationQueue.isBusy(convo.id));
        } finally {
            deleteTree(AgentService.workspacePath(convo.agent.name));
        }
    }

    @Test
    void aSubagentAnnounceWhoseChatIsDeletedBeforeItsTurnStartsEndsWithoutAnUncaughtErrorAndFreesItsNotice() {
        var convo = seedConversation("web");
        var run = seedYieldedRun(convo);
        var held = new AtomicReference<Set<Long>>();

        var events = EventLogger.captureForTest(() -> SubagentSpawnTool.runWithParentWakeHookForTest(() -> {
            held.set(BackgroundCompletion.untaken(convo.id));
            deleteConversation(convo);
        }, () -> SubagentSpawnTool.runAsyncAndAnnounce(run.id(), MISSING_CHILD, run.childConversationId(), convo.id,
                convo.agent.name, "session", "fresh", "probe", 30, "read the logs")));

        assertEquals(1, held.get().size(), "test precondition: the announce was held for the turn about to be woken");
        assertEquals(List.of("Failed to wake the parent of run %d: Conversation not found".formatted(run.id())),
                events.stream().filter(e -> SubagentSpawnTool.SUBAGENT_CHANNEL.equals(e.category()))
                        .map(EventLogger.Captured::message).toList());
        assertEquals(0, bodies.size(), "no model was asked");
        assertEquals(Set.of(), BackgroundCompletion.untaken(convo.id), "the wake released the notice it never took");
        assertFalse(ConversationQueue.isBusy(convo.id));
    }

    // --- helpers ---

    /**
     * Starts {@code completion} with a watcher on {@code convo}'s stream and the model's reply held after its first
     * token until the watcher has heard that token; returns the conversation's rows once the turn ended.
     */
    private List<String> tokensReachWatchersMidStream(Conversation convo, Runnable completion) throws Exception {
        var heard = new CountDownLatch(1);
        script.add(streamedInTwo("Hel", "lo.", heard));
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(convo.id, null, sink);
        try {
            var error = new AtomicReference<Throwable>();
            var turn = Thread.ofVirtual().start(() -> {
                try {
                    completion.run();
                } catch (Throwable t) {
                    error.set(t);
                }
            });
            try {
                sink.awaitUntil(events -> tokens(events).equals(List.of("Hel")),
                        "heard the first token while the model was still sending the reply");
            } finally {
                heard.countDown();
            }
            turn.join(30_000);
            assertFalse(turn.isAlive(), "the turn ends within 30 s");
            if (error.get() != null) throw new AssertionError(error.get());
            var events = sink.awaitUntil(all -> types(all).contains("complete"), "heard the turn end");
            assertEquals(List.of("init", "token: Hel", "token: lo.", "status: {\"contextTokens\":120}",
                    "status: usage 120 + 4", "complete: Hello."), frames(events));
            assertEquals(1, bodies.size());
            return rows(convo.id);
        } finally {
            unsubscribe.run();
        }
    }

    private record Spoken(String text, boolean whileHeld) {}

    /** What an overlay open on {@code convo} is given to speak while {@code body} runs, and whether the turn held it. */
    private static List<Spoken> speakWhile(Conversation convo, Runnable body) {
        var spoken = new CopyOnWriteArrayList<Spoken>();
        VoiceOverlays.Speaker speaker = (text, _) -> spoken.add(new Spoken(text, ConversationQueue.isBusy(convo.id)));
        VoiceOverlays.open(convo.id, speaker);
        try {
            body.run();
        } finally {
            VoiceOverlays.close(convo.id, speaker);
        }
        return List.copyOf(spoken);
    }

    /** Each frame's type, and its content where it carries one; a usage report by its tokens, its timings aside. */
    private static List<String> frames(List<ConversationTurnStreamTest.Event> events) {
        return events.stream().map(e -> {
            var type = field(e.data(), "type");
            var content = field(e.data(), "content");
            if (content.isEmpty()) return type;
            if (content.startsWith("{\"usage\"")) {
                var usage = JsonParser.parseString(content).getAsJsonObject().getAsJsonObject("usage");
                return type + ": usage " + usage.get("prompt").getAsInt() + " + " + usage.get("completion").getAsInt();
            }
            return type + ": " + content;
        }).toList();
    }

    private static List<String> types(List<ConversationTurnStreamTest.Event> events) {
        return events.stream().map(e -> field(e.data(), "type")).toList();
    }

    private static List<String> tokens(List<ConversationTurnStreamTest.Event> events) {
        return events.stream().filter(e -> "token".equals(field(e.data(), "type")))
                .map(e -> field(e.data(), "content")).toList();
    }

    private static String field(String json, String name) {
        var value = JsonParser.parseString(json).getAsJsonObject().get(name);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    /** How often each segment was timed on {@code channel}. */
    private static Map<String, Long> segmentCounts(String channel) {
        var counts = new TreeMap<String, Long>();
        var byChannel = LatencyStats.snapshot().getAsJsonObject(channel);
        if (byChannel == null) return counts;
        for (var segment : byChannel.entrySet()) {
            counts.put(segment.getKey(), segment.getValue().getAsJsonObject().get("count").getAsLong());
        }
        return counts;
    }

    /** {@code channel}'s {@code segment} histogram's {@code stat}, or -1 when the segment was never timed there. */
    private static long segment(String channel, String segment, String stat) {
        var byChannel = LatencyStats.snapshot().getAsJsonObject(channel);
        if (byChannel == null) return -1L;
        var histogram = byChannel.getAsJsonObject(segment);
        return histogram == null ? -1L : histogram.get(stat).getAsLong();
    }

    /** Each row's usage, less what times the turn, which each engine times its own way. */
    private static List<JsonObject> usageWithoutTimings(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            var usage = new ArrayList<JsonObject>();
            for (var m : messages) {
                if (m.usageJson == null) {
                    usage.add(new JsonObject());
                    continue;
                }
                var json = JsonParser.parseString(m.usageJson).getAsJsonObject();
                for (var field : List.of("durationMs", "reasoningDurationMs", "streamBodyMs", "lastWriteMs")) {
                    json.remove(field);
                }
                usage.add(json);
            }
            return usage;
        });
    }

    /**
     * A running clock that reads the start of the next minute now: the prompt's clock line names the minute, and the
     * local token estimates two turns are compared on count its text.
     */
    private static Clock atTheStartOfAMinute() {
        var now = AppClock.now();
        return Clock.offset(Clock.systemUTC(),
                Duration.between(now, now.truncatedTo(ChronoUnit.MINUTES).plus(1, ChronoUnit.MINUTES)));
    }

    /** The clock line {@link CurrentTimeInjector} puts in a request's prompt. */
    private static String clockLine(String body) {
        var messages = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
        for (var message : messages) {
            var content = message.getAsJsonObject().get("content");
            if (content == null || !content.isJsonPrimitive()) continue;
            for (var line : content.getAsString().split("\n")) {
                if (line.startsWith("- Now: ")) return line;
            }
        }
        return "";
    }

    private static List<String> reasoning(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            var saved = new ArrayList<String>();
            for (var m : messages) saved.add(m.reasoning);
            return saved;
        });
    }

    private static List<String> rows(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY createdAt ASC, id ASC",
                    conversationId).fetch();
            var rendered = new ArrayList<String>();
            for (var m : messages) rendered.add(m.role + ": " + (m.content == null ? "" : m.content));
            return rendered;
        });
    }

    /** The newest user message a request carries, the clock line every turn adds aside. */
    private static String newestUserLine(String body) {
        var messages = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
        for (int i = messages.size() - 1; i >= 0; i--) {
            var message = messages.get(i).getAsJsonObject();
            if (!"user".equals(message.get("role").getAsString())) continue;
            var content = message.get("content").getAsString();
            if (!content.contains(CurrentTimeInjector.HEADING)) return content;
        }
        return "";
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            for (var path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private static String model(String body) {
        return JsonParser.parseString(body).getAsJsonObject().get("model").getAsString();
    }

    /** Deleted as the Conversations page deletes it. */
    private static void deleteConversation(Conversation convo) {
        assertEquals(1, Tx.run(() -> ConversationService.deleteByIds(List.of(convo.id))),
                "test precondition: the conversation was deleted");
    }

    private void register(String name, String model) {
        ConfigService.set("provider." + name + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
        ConfigService.set("provider." + name + ".models",
                "[{\"id\":\"" + model + "\",\"name\":\"Background\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(name) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(name), "test precondition: the stub provider must register");
    }

    private Conversation seedConversation(String channelType) {
        return seedConversation(channelType, provider);
    }

    private Conversation seedConversation(Agent agent, String channelType) {
        var convo = Tx.run(() -> ConversationService.create(Agent.findById(agent.id), channelType,
                "jf678-" + UUID.randomUUID()));
        conversations.add(convo.id);
        return convo;
    }

    private Conversation seedConversation(String channelType, String agentProvider) {
        var peer = "jf678-" + UUID.randomUUID();
        var convo = Tx.run(() -> {
            var agent = AgentService.create("jf678-" + UUID.randomUUID().toString().substring(0, 8), agentProvider,
                    MODEL, null, null, false);
            return ConversationService.create(agent, channelType, peer);
        });
        conversations.add(convo.id);
        return convo;
    }

    /** The request a resume answers, already saved, as a yielded run's announce is. */
    private static void seedRequest(Conversation convo, String text) {
        Tx.run(() -> {
            ConversationService.appendUserMessage(Conversation.findById(convo.id), text);
        });
    }

    private static Long postNotice(Conversation convo, String kind, String text) {
        return Tx.run(() -> BackgroundCompletion.post(Conversation.findById(convo.id), text, kind, "{}").id);
    }

    private void withFallback(Agent agent) {
        Tx.run(() -> {
            Agent managed = Agent.findById(agent.id);
            managed.fallbackProvider = fallbackProvider;
            managed.fallbackModelId = FALLBACK_MODEL;
            managed.save();
        });
        agent.fallbackProvider = fallbackProvider;
        agent.fallbackModelId = FALLBACK_MODEL;
    }

    private record YieldedRun(Long id, Long childConversationId) {}

    /** A run {@code parent}'s turn yielded on, whose child agent is gone, so it fails at once when it runs. */
    private YieldedRun seedYieldedRun(Conversation parent) {
        return Tx.run(() -> {
            Agent parentAgent = Agent.findById(parent.agent.id);
            var child = AgentService.create(provider + "-child-" + UUID.randomUUID().toString().substring(0, 6),
                    provider, MODEL, null, null, false);
            child.parentAgent = parentAgent;
            child.save();
            var childChat = ConversationService.create(child, SubagentSpawnTool.SUBAGENT_CHANNEL, null);
            childChat.parentConversation = Conversation.findById(parent.id);
            childChat.save();
            var run = new SubagentRun();
            run.parentAgent = parentAgent;
            run.childAgent = child;
            run.parentConversation = childChat.parentConversation;
            run.childConversation = childChat;
            run.status = SubagentRun.Status.RUNNING;
            run.yielded = true;
            run.label = "probe";
            run.save();
            return new YieldedRun(run.id, childChat.id);
        });
    }

    private Long seedRunningRun(Conversation parent) {
        return Tx.run(() -> {
            Conversation parentConversation = Conversation.findById(parent.id);
            Agent parentAgent = Agent.findById(parent.agent.id);
            var child = AgentService.create(provider + "-child-" + UUID.randomUUID().toString().substring(0, 6),
                    provider, MODEL, null, null, false);
            child.parentAgent = parentAgent;
            child.save();
            var childChat = ConversationService.create(child, SubagentSpawnTool.SUBAGENT_CHANNEL, null);
            childChat.parentConversation = parentConversation;
            childChat.save();
            var run = new SubagentRun();
            run.parentAgent = parentAgent;
            run.childAgent = child;
            run.parentConversation = parentConversation;
            run.childConversation = childChat;
            run.status = SubagentRun.Status.RUNNING;
            run.save();
            return run.id;
        });
    }

    /** A completed run of a task {@code convo}'s agent runs, whose report {@code convo} waits for. */
    private static Long seedReportedTaskRun(Conversation convo) {
        return Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(convo.agent.id);
            task.name = "digest";
            task.description = "digest";
            task.type = Task.Type.CRON;
            task.cronExpression = "0 0 9 * * *";
            task.status = Task.Status.ACTIVE;
            task.createdAt = Instant.now();
            task.updatedAt = Instant.now();
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.startedAt = Instant.now();
            run.status = TaskRun.Status.COMPLETED;
            run.durationMs = 1_000L;
            run.deliveryStatus = TaskRun.DeliveryStatus.NOT_REQUESTED;
            run.reportConversationId = convo.id;
            run.reportOwnerInitiated = true;
            run.save();
            return run.id;
        });
    }

    private static ToolRegistry.Tool noopTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return NOOP; }
            @Override public String description() { return "Does nothing, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) { return "ok"; }
        };
    }

    private static Responder json(String completion) {
        return exchange -> LlmReplyFixture.send(exchange, completion);
    }

    private static Responder status(int code, String message) {
        return exchange -> {
            var bytes = ("{\"error\":{\"message\":\"" + message + "\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        };
    }

    /** A streamed reply that sends {@code delta} and then breaks off short of the length it announced. */
    private static Responder brokenAfter(String delta) {
        return exchange -> {
            var chunk = contentChunk(delta);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, chunk.length + 1024L);
            var out = exchange.getResponseBody();
            out.write(chunk);
            out.flush();
            exchange.close();
        };
    }

    /** A reply streamed as {@code first}, then, once {@code heard} opens, as {@code rest} and its end. */
    private static Responder streamedInTwo(String first, String rest, CountDownLatch heard) {
        return exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var out = exchange.getResponseBody();
            out.write(contentChunk(first));
            out.flush();
            heard.await(60, TimeUnit.SECONDS);
            out.write(contentChunk(rest));
            out.write(("data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":4,\"total_tokens\":124}}\n\n"
                    + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            exchange.close();
        };
    }

    /** A streamed reply whose first token comes {@code millis} into the call, with its end. */
    private static Responder firstTokenAfter(long millis, String content) {
        return exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            // Real time, not a latch: the test reads the wall-clock ttft and stream-body times this pause splits.
            SimulatedDelay.of(millis);
            var out = exchange.getResponseBody();
            out.write(contentChunk(content));
            // Two SSE events whose \n\n separators are the wire format: escapes keep them visible, a text block would not.
            out.write(("data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":4,\"total_tokens\":124}}\n\n"
                    + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            exchange.close();
        };
    }

    /** {@code completion}, sent once {@code go} opens; {@code reached} opens as the call arrives. */
    private static Responder heldUntil(CountDownLatch reached, CountDownLatch go, String completion) {
        return exchange -> {
            reached.countDown();
            go.await(60, TimeUnit.SECONDS);
            LlmReplyFixture.send(exchange, completion);
        };
    }

    private static byte[] contentChunk(String delta) {
        return ("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + delta + "\"}}]}\n\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static String reply(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content);
    }

    private static String thoughtReply(String content, String reasoning) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s","reasoning_content":"%s"},
                "finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content, reasoning);
    }

    private static String toolCall() {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_noop","type":"function","function":{"name":"%s","arguments":"{}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""".formatted(NOOP);
    }

    private static String yieldOnly(long runId) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_yield","type":"function","function":{"name":"subagent_yield","arguments":"{\\"runId\\":\\"%d\\"}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""".formatted(runId);
    }
}
