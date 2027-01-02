import agents.AgentRunner;
import agents.CancellationManager;
import agents.RunCancelledException;
import agents.ToolRegistry;
import agents.ToolResultPruner;
import agents.TurnBroadcast;
import agents.TurnCancellation;
import agents.TurnOutcome;
import agents.TurnOwnership;
import agents.TurnRouting;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmProvider;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.ProviderRegistry;
import llm.StreamAccumulator;
import llm.routing.ModelRouter;
import llm.routing.RouterPolicy;
import llm.routing.SubscriptionUsage;
import llm.routing.TaskClass;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.PendingInbound;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTurnStream;
import services.EventLogger;
import services.InterruptedRequests;
import services.SubagentRegistry;
import services.Tx;
import tools.SubagentSpawnTool;
import tools.SubagentYieldTool;
import utils.CircuitBreaker;
import utils.CircuitBreakers;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * JF-203: the streaming engine's pieces the sync callers move onto. The caller-thread entry runs a turn on the calling
 * thread and returns its {@link TurnOutcome}; {@link TurnOwnership} parameterizes how the turn holds its conversation;
 * a turn no reader is attached to keeps the sync engine's retries, failover and saved error replies. Also the streaming
 * loop's error branch after a tool round's continuation.
 */
class StreamingTurnEngineTest extends UnitTest {

    private static final String MODEL = "engine-model";
    private static final String FALLBACK_MODEL = "engine-fallback";
    private static final String NOOP = "jf203_noop";
    private static final String ASK = "Run the tool, then answer.";
    private static final String QUEUED = "Your message has been queued and will be processed shortly.";
    private static final String PROVIDER_ERROR_REPLY =
            "I'm sorry, I encountered an error communicating with the AI provider. Please try again.";
    /** Large enough that leaving it out meets the retry budget a refusal for length sets, as in ContextOverflowRecoveryTest. */
    private static final String OLDEST = "Oldest question about the harbour. ".repeat(2000);
    private static final String CONTEXT_LENGTH_BODY = """
            {"error":{"message":"This model's maximum context length is 100000 tokens. However, your messages \
            resulted in 100500 tokens.","type":"invalid_request_error","param":"messages","code":"context_length_exceeded"}}""";
    private static final String BACKOFF_PERCENT = "llm.retry.backoff-percent";
    private static final String STALL_ABORT_SECONDS = "llm.breaker.stall-abort-seconds";
    private static final String QUOTA_BODY = "{\"error\":{\"code\":\"insufficient_quota\",\"message\":\"out of credit\"}}";
    /** What a turn ends on when every synthesis retry after a tool round came back empty. */
    private static final String NO_SYNTHESIS = "*[The model returned no synthesis after tool calls. Tool results are in "
            + "the conversation history above — try rephrasing your request or switching to a larger model.]*";
    /** A web turn's stop marker over the text it had streamed. */
    private static final String STOPPED_MID_REPLY = "%s\n\n" + ConversationService.STOPPED_REPLY_NOTE;
    /** What a streamed turn logs as it ends on its stop ({@code CancellationManager}). */
    private static final String STREAM_CANCELED = "Stream canceled by client disconnect";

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
        provider = "jf203-" + UUID.randomUUID().toString().substring(0, 8);
        fallbackProvider = provider + "-fb";
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // A held call must not hold up the calls behind it, or a call the turn makes after a stop never shows.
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
                SubscriptionUsage.clearForTest(name);
            }
            for (var c : TaskClass.values()) ConfigService.delete(RouterPolicy.modelsKey(c));
            ConfigService.delete(RouterPolicy.SPECULATE);
            ProviderRegistry.refresh();
            conversations.forEach(ConversationQueue::forgetForTest);
        } finally {
            ToolRegistryFixture.release();
        }
    }

    // --- the continuation's error branch ---

    @Test
    void aContinuationTheProviderRefusesEndsTheStreamedTurnWithItsError() throws Exception {
        script.addAll(List.of(json(toolCall()), status(400, "bad request from the stub"), json(reply("Made up."))));
        var convo = seedConversation("web");
        var tab = new Tab();

        AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, ASK, new AtomicBoolean(), tab.callbacks(),
                null);

        assertTrue(tab.ended.await(60, TimeUnit.SECONDS), "the turn must reach a terminal callback");
        var error = assertInstanceOf(LlmProvider.LlmException.ClientError.class, tab.error.get());
        assertEquals("HTTP 400: {\"error\":{\"message\":\"bad request from the stub\"}}", error.getMessage());
        assertNull(tab.completed.get());
        assertEquals(2, bodies.size(), "no synthesis retry follows a failed call");
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok"), rows(convo.id),
                "nothing is saved as the turn's reply");
    }

    // --- the caller-thread entry and its outcome ---

    @Test
    void aCallerThreadTurnEndsOnTheCallingThreadWithItsReplySaved() {
        script.add(json(reply("Hello there.")));
        var convo = seedConversation("web");
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "Hi", acquire(), tab, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Hello there.", false, List.of(), null, false),
                outcome);
        assertEquals("Hello there.", tab.completed.get());
        assertSame(Thread.currentThread(), tab.terminalThread.get());
        assertEquals(List.of("user: Hi", "assistant: Hello there."), rows(convo.id));
        assertFalse(ConversationQueue.isBusy(convo.id), "the turn released the conversation it acquired");
    }

    @Test
    void aCallerThreadTurnLogsIntoTheCallersEventCaptureWhereAForkedTurnDoesNot() {
        script.add(json(reply("Hello there.")));
        var onCaller = seedConversation("web");
        var forked = seedConversation("web");
        var forkedTab = new Tab();

        var onCallerEvents = EventLogger.captureForTest(() -> runOnCallerThread(onCaller, "Hi", acquire(), new Tab(), true));
        var forkedEvents = EventLogger.captureForTest(() -> {
            AgentRunner.runStreaming(forked.agent, forked.id, "web", forked.peerId, "Hi", new AtomicBoolean(),
                    forkedTab.callbacks(), null);
            await(forkedTab.ended);
        });

        assertEquals(List.of(assembling(onCaller)), messagesStartingWith(onCallerEvents, "Streaming: assembling"));
        assertEquals(List.of(), messagesStartingWith(forkedEvents, "Streaming: assembling"));
    }

    @Test
    void anErrorInACallerThreadTurnReachesTheCallerOnceTheTurnEndedThroughOnError() {
        var convo = seedConversation("web");
        var told = new AtomicReference<Exception>();
        var cb = new AgentRunner.StreamingCallbacks(_ -> { throw new StackOverflowError(); }, _ -> { }, _ -> { },
                _ -> { }, _ -> { }, _ -> { }, told::set, () -> { });

        var acquire = acquire();
        var thrown = assertThrows(StackOverflowError.class, () -> AgentRunner.runStreamingOnCallerThread(convo.agent,
                convo, "Hi", null, acquire, cb, false, null));

        assertEquals("java.lang.StackOverflowError", told.get().getMessage());
        assertSame(thrown, told.get().getCause());
        assertFalse(ConversationQueue.isBusy(convo.id), "the turn released the conversation before the Error went on");
        assertEquals(0, bodies.size());
    }

    @Test
    void aReplyCutOffAtTheOutputLimitIsReportedTruncated() {
        script.add(json(reply("Cut sh", "length")));
        var convo = seedConversation("web");

        var outcome = runOnCallerThread(convo, "Hi", acquire(), new Tab(), true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Cut sh", true, List.of(), null, false), outcome);
        assertTrue(lastRow(convo.id).truncated, "the saved row is flagged as the outcome is");
    }

    @Test
    void aYieldedTurnReportsTheRunsItWaitsOnAndSavesNoReply() {
        var convo = seedConversation("web");
        var runId = seedRunningRun(convo);
        script.add(json(yieldOnly(runId)));
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "Delegate it", acquire(), tab, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.YIELDED, convo.id, "", false, List.of(runId), null, false), outcome);
        assertEquals("", tab.completed.get(), "the terminal callback alone cannot tell this from an empty reply");
        assertEquals(1, bodies.size());
    }

    @Test
    void aTurnOnABusyConversationIsQueuedWithoutCallingTheModel() {
        script.add(json(reply("Not this.")));
        var convo = seedConversation("web");
        ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Ahead", "web", convo.peerId, convo.agent), new AtomicBoolean());

        var outcome = runOnCallerThread(convo, "Behind", acquire(), new Tab(), true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.QUEUED, convo.id, QUEUED, false, List.of(), null, false), outcome);
        assertEquals(0, bodies.size());
        assertEquals(List.of(), rows(convo.id));
    }

    @Test
    void aChatSendIntoAWebConversationWithTwentyWaitingEndsRefusedNotReplied() {
        script.add(json(reply("Not this.")));
        var convo = seedConversation("web");
        ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Ahead", "web", convo.peerId, convo.agent), new AtomicBoolean());
        IntStream.rangeClosed(1, ConversationQueue.MAX_QUEUE_SIZE).forEach(i -> ConversationQueue.tryAcquire(convo.id,
                new ConversationQueue.QueuedMessage("Msg " + i, "web", convo.peerId, convo.agent)));
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "One more", acquire(), tab, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REFUSED, convo.id, AgentRunner.QUEUE_FULL_RESPONSE, false,
                List.of(), null, false), outcome);
        assertEquals(AgentRunner.QUEUE_FULL_RESPONSE, tab.completed.get());
        assertEquals(0, bodies.size());
        assertEquals(List.of(), rows(convo.id));
        assertEquals(ConversationQueue.MAX_QUEUE_SIZE, ConversationQueue.getQueueSize(convo.id), "nothing was queued");
    }

    @Test
    void aStopThatLandsAtTheRepliesCommitEndsTheTurnStoppedWithItsReplyUnsaved() throws Exception {
        var convo = seedConversation("web");
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        script.add(exchange -> {
            reached.countDown();
            release.await(30, TimeUnit.SECONDS);
            LlmReplyFixture.send(exchange, reply("Too late."));
        });
        var outcome = new AtomicReference<TurnOutcome>();
        var turn = Thread.ofPlatform().start(() -> outcome.set(runOnCallerThread(convo, "Hi", acquire(), new Tab(),
                false)));
        var stopped = new AtomicBoolean();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
            // Holding the queue's lock, the reply's commit waits on it past the turn's last cancel check; the stop
            // lands there.
            ConversationQueue.commitIfOwner(convo.id, ConversationQueue.currentGeneration(convo.id), null, () -> {
                release.countDown();
                awaitBlockedIn(turn, "commitIfOwner");
                stopped.set(ConversationQueue.stop(convo.id));
            });
            turn.join(60_000);
        } finally {
            release.countDown();
        }

        assertTrue(stopped.get(), "test precondition: the turn still held the conversation");
        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false), outcome.get());
        assertEquals(List.of("user: Hi", "assistant: " + STOPPED_MID_REPLY.formatted("Too late.")), rows(convo.id));
    }

    @Test
    void aTurnStoppedBeforeItsCallEndsStoppedWithoutCallingTheModel() {
        script.add(json(reply("Not this.")));
        var convo = seedConversation("web");
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "Hi", new TurnOwnership.Acquire(new AtomicBoolean(true), false), tab, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false), outcome);
        assertTrue(tab.cancelled.get());
        assertEquals(0, bodies.size());
        assertFalse(ConversationQueue.isBusy(convo.id), "a stopped turn releases the conversation");
    }

    @Test
    void aCallerThreadTurnOnAConversationThatIsGoneEndsFailedWithoutCallingTheModel() {
        script.add(json(reply("Not this.")));
        var gone = missingConversation();
        var tab = new Tab();

        var outcome = runOnCallerThread(gone, "Hi", acquire(), tab, false);

        assertFailed(outcome, null, "", RuntimeException.class, "Conversation not found");
        assertSame(outcome.failure(), tab.error.get());
        assertEquals(0, bodies.size());
        assertFalse(ConversationQueue.isBusy(gone.id), "the turn never took the conversation's queue");
    }

    // --- the parameterized prologue ---

    @Test
    void anOwnedTurnOnAConversationThatIsGoneEndsFailedAndHandsTheQueueOn() {
        script.add(json(reply("Not this.")));
        var gone = missingConversation();
        long generation = ConversationQueue.tryAcquireOwnership(gone.id,
                new ConversationQueue.QueuedMessage("Queued earlier", "web", gone.peerId, gone.agent),
                new AtomicBoolean());
        assertTrue(ConversationQueue.isBusy(gone.id), "test precondition: the drain handed the turn the queue");
        var tab = new Tab();

        var outcome = runOnCallerThread(gone, "Queued earlier",
                new TurnOwnership.Owned(generation, false, List.of(), null, null), tab, false);

        assertFailed(outcome, null, "", RuntimeException.class, "Conversation not found");
        assertSame(outcome.failure(), tab.error.get());
        assertEquals(0, bodies.size());
        assertFalse(ConversationQueue.isBusy(gone.id), "the turn's end hands the queue on, here to nobody");
    }

    @Test
    void aTurnWhoseConversationIsDeletedBeforeItsRequestIsSavedEndsNotFoundWithoutCallingTheModel() {
        script.add(json(reply("Not this.")));
        var convo = seedConversation("web");
        var tab = new Tab();

        var outcome = deletingBeforeTheSave(convo, () -> runOnCallerThread(convo, "Hi", acquire(), tab, false));

        assertFailed(outcome, convo.id, "", RuntimeException.class, "Conversation not found");
        assertSame(outcome.failure(), tab.error.get());
        assertEquals(0, bodies.size());
        assertFalse(ConversationQueue.isBusy(convo.id), "the turn's end hands the queue on, here to nobody");
    }

    /** The delete has the conversation's row as the turn saves its request, and commits as the turn waits (JF-1831). */
    @Test
    void aTurnWhoseConversationIsBeingDeletedAsItsRequestIsSavedEndsNotFoundWithoutCallingTheModel() throws Exception {
        script.add(json(reply("Not this.")));
        var convo = seedConversation("web");
        var tab = new Tab();
        var deleting = new AtomicReference<CompletableFuture<Integer>>();
        var remove = AgentRunner.observeRequestSavesForTest(id -> {
            if (id.equals(convo.id)) deleting.set(deletedOnceAnotherSessionWaits(id));
        });

        TurnOutcome outcome;
        try {
            outcome = runOnCallerThread(convo, "Hi", acquire(), tab, false);
        } finally {
            remove.run();
        }

        assertEquals(1, deleting.get().get(10, TimeUnit.SECONDS));
        assertFailed(outcome, convo.id, "", RuntimeException.class, "Conversation not found");
        assertSame(outcome.failure(), tab.error.get());
        assertEquals(0, bodies.size());
        assertFalse(ConversationQueue.isBusy(convo.id), "the turn's end hands the queue on, here to nobody");
        assertEquals(0L, (long) Tx.run(() -> Message.count("conversation.id = ?1", convo.id)));
    }

    /** Returns once the delete has written its rows, which it commits only when another session waits for one. */
    private static CompletableFuture<Integer> deletedOnceAnotherSessionWaits(Long conversationId) {
        var written = new CountDownLatch(1);
        var delete = RaceFixture.fork(() -> Tx.run(() -> {
            int deleted = ConversationService.deleteByIds(List.of(conversationId));
            written.countDown();
            RaceFixture.awaitASessionWaitingOnThisTransaction();
            return deleted;
        }));
        RaceFixture.awaitLatch(written);
        return delete;
    }

    @Test
    void anOwnedTurnWhoseConversationIsDeletedBeforeItsRequestIsSavedEndsNotFoundAndHandsTheQueueOn() {
        script.add(json(reply("Not this.")));
        var convo = seedConversation("web");
        long generation = ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Queued earlier", "web", convo.peerId, convo.agent),
                new AtomicBoolean());
        var tab = new Tab();

        var outcome = deletingBeforeTheSave(convo, () -> runOnCallerThread(convo, "Queued earlier",
                new TurnOwnership.Owned(generation, false, List.of(), null, null), tab, false));

        assertFailed(outcome, convo.id, "", RuntimeException.class, "Conversation not found");
        assertSame(outcome.failure(), tab.error.get());
        assertEquals(0, bodies.size());
        assertFalse(ConversationQueue.isBusy(convo.id), "the turn's end hands the queue on, here to nobody");
    }

    @Test
    void anInlineTurnWhoseConversationIsDeletedBeforeItsRequestIsSavedEndsNotFoundAndLeavesTheOwnersHold() {
        script.add(json(reply("Not this.")));
        var convo = seedConversation("web");
        long generation = ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Parent turn", "web", convo.peerId, convo.agent),
                new AtomicBoolean());
        var tab = new Tab();

        var outcome = deletingBeforeTheSave(convo,
                () -> runOnCallerThread(convo, "Child task", new TurnOwnership.Inline(), tab, false));

        assertFailed(outcome, convo.id, "", RuntimeException.class, "Conversation not found");
        assertSame(outcome.failure(), tab.error.get());
        assertEquals(0, bodies.size());
        assertTrue(ConversationQueue.isBusy(convo.id), "the owner still holds the conversation");
        assertEquals(generation, ConversationQueue.currentGeneration(convo.id));
    }

    @Test
    void anAcquiringTurnThatSkipsTheUserAppendAnswersTheRowAlreadySaved() {
        script.add(json(reply("Picked it up.")));
        var convo = seedConversation("web");
        Tx.run(() -> {
            ConversationService.appendUserMessage(ConversationService.findById(convo.id), "Saved by the announce");
        });

        var outcome = runOnCallerThread(convo, "", new TurnOwnership.Acquire(new AtomicBoolean(), true), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Picked it up.", false, List.of(), null, false),
                outcome);
        assertEquals(List.of("user: Saved by the announce", "assistant: Picked it up."), rows(convo.id));
        assertEquals(List.of("Saved by the announce"), userTexts(bodies.getFirst()).stream()
                .filter(text -> !text.contains("## Current Date and Time")).toList(), "no empty user row is sent");
    }

    @Test
    void anOwnedTurnDeletesItsPendingRowsWithTheUserRowAndHandsTheQueueOn() {
        script.add(json(reply("Drained.")));
        var convo = seedConversation("telegram");
        long generation = ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Queued earlier", "telegram", convo.peerId, convo.agent),
                new AtomicBoolean());
        var pendingId = seedPending(convo, "Queued earlier");

        var outcome = runOnCallerThread(convo, "Queued earlier",
                new TurnOwnership.Owned(generation, false, List.of(pendingId), null, null), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Drained.", false, List.of(), null, false), outcome);
        assertEquals(List.of("user: Queued earlier", "assistant: Drained."), rows(convo.id));
        assertNull(Tx.run(() -> PendingInbound.findById(pendingId)), "the stored row goes with the user row");
        assertFalse(ConversationQueue.isBusy(convo.id), "the turn's end hands the queue on, here to nobody");
    }

    @Test
    void anOwnedTurnWhoseGenerationWasStoppedEndsStoppedWithoutCallingTheModel() {
        script.add(json(reply("Not this.")));
        var convo = seedConversation("web");
        long generation = ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Queued earlier", "web", convo.peerId, convo.agent),
                new AtomicBoolean());
        var pendingId = seedPending(convo, "Queued earlier");
        assertTrue(ConversationQueue.stop(convo.id), "test precondition: the drain's turn was stopped");
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "Queued earlier",
                new TurnOwnership.Owned(generation, false, List.of(pendingId), null, null), tab, false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false), outcome);
        assertTrue(tab.cancelled.get(), "the owner's flag at that generation is set, so the turn ends at its first check");
        assertEquals(0, bodies.size());
        assertEquals(List.of(), rows(convo.id));
        assertNull(Tx.run(() -> PendingInbound.findById(pendingId)), "a stopped message's stored row does not run again");
    }

    @Test
    void anOwnedTurnThatSkipsTheUserAppendAnswersTheRowAlreadySavedAndHandsTheQueueOn() {
        script.add(json(reply("Picked it up.")));
        var convo = seedConversation("web");
        long generation = ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("", "web", convo.peerId, convo.agent, true), new AtomicBoolean());
        Tx.run(() -> {
            ConversationService.appendUserMessage(ConversationService.findById(convo.id), "Saved by the announce");
        });

        var outcome = runOnCallerThread(convo, "", new TurnOwnership.Owned(generation, true, List.of(), null, null),
                new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Picked it up.", false, List.of(), null, false),
                outcome);
        assertEquals(List.of("user: Saved by the announce", "assistant: Picked it up."), rows(convo.id));
        assertEquals(List.of("Saved by the announce"), userTexts(bodies.getFirst()).stream()
                .filter(text -> !text.contains("## Current Date and Time")).toList(), "no empty user row is sent");
        assertFalse(ConversationQueue.isBusy(convo.id), "the turn's end hands the queue on, here to nobody");
    }

    @Test
    void anInlineTurnWhoseSaveFailsLeavesItsParentsRequestForAStopToList() {
        var convo = seedConversation("web");
        ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Parent turn", "web", convo.peerId, convo.agent),
                new AtomicBoolean());
        var missing = UUID.randomUUID().toString();
        var unstaged = new AttachmentService.Input(missing, "file.txt", "text/plain", 3, MessageAttachment.KIND_FILE);

        var outcome = AgentRunner.runStreamingOnCallerThread(convo.agent, convo, "Child task", List.of(unstaged),
                new TurnOwnership.Inline(), new Tab().callbacks(), false, null);

        assertFailed(outcome, convo.id, "", IllegalStateException.class, "No staged attachment found for id " + missing
                + " under " + AgentService.acquireWorkspacePath(convo.agent.name, "attachments/staging"));
        assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(convo.id, "web"));
        assertEquals(List.of("Parent turn"), Tx.run(() -> InterruptedRequests.list(convo.id)).stream()
                .map(InterruptedRequests.View::text).toList());
    }

    @Test
    void anInlineTurnWhoseParentIsStoppedDuringItsCallSavesNoReplyAndEndsStopped() {
        var convo = seedConversation("web");
        ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Parent turn", "web", convo.peerId, convo.agent),
                new AtomicBoolean());
        var stopped = new AtomicBoolean();
        script.add(exchange -> {
            stopped.set(ConversationQueue.stop(convo.id));
            LlmReplyFixture.send(exchange, reply("Child done."));
        });

        var outcome = runOnCallerThread(convo, "Child task", new TurnOwnership.Inline(), new Tab(), false);

        assertTrue(stopped.get(), "test precondition: the parent held the conversation when it was stopped");
        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false), outcome);
        assertEquals(List.of("user: Child task", "assistant: " + ConversationService.STOP_MARKER_CONTENT),
                rows(convo.id), "the child's reply went to a conversation its parent no longer held");
    }

    @Test
    void anInlineTurnOnTheCallersThreadStampsItsRowsWithTheCallersSubagentRun() {
        script.add(json(reply("Child done.")));
        var convo = seedConversation("web");
        ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Parent turn", "web", convo.peerId, convo.agent),
                new AtomicBoolean());
        var runId = seedRunningRun(convo);

        var outcome = ConversationService.withSubagentRunIdMarker(runId,
                () -> runOnCallerThread(convo, "Child task", new TurnOwnership.Inline(), new Tab(), false));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Child done.", false, List.of(), null, false),
                outcome);
        assertEquals(List.of("user: Child task", "assistant: Child done."), rows(convo.id));
        assertEquals(List.of(runId, runId), subagentRunIds(convo.id));
    }

    @Test
    void anInlineTurnWritesIntoTheOwnersConversationAndNeverReleasesIt() {
        script.add(json(reply("Child done.")));
        var convo = seedConversation("web");
        long generation = ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Parent turn", "web", convo.peerId, convo.agent),
                new AtomicBoolean());

        var outcome = runOnCallerThread(convo, "Child task", new TurnOwnership.Inline(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Child done.", false, List.of(), null, false),
                outcome);
        assertEquals(List.of("user: Child task", "assistant: Child done."), rows(convo.id));
        assertTrue(ConversationQueue.isBusy(convo.id), "the owner still holds the conversation");
        assertEquals(generation, ConversationQueue.currentGeneration(convo.id));
    }

    @Test
    void anInlineTurnWhoseStreamBreaksAfterATokenIsAskedAgainAndReplies() {
        script.addAll(List.of(brokenAfter("Child do"), json(reply("Child done."))));
        var convo = seedConversation("web");
        ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Parent turn", "web", convo.peerId, convo.agent),
                new AtomicBoolean());

        var outcome = runOnCallerThread(convo, "Child task", new TurnOwnership.Inline(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Child done.", false, List.of(), null, false),
                outcome);
        assertEquals(2, bodies.size(),
                "an inline child publishes no tokens, so no watcher saw the broken attempt's and it is retried");
        assertEquals(List.of("user: Child task", "assistant: Child done."), rows(convo.id));
    }

    @Test
    void aRoutedInlineTurnWhoseEveryAttemptBreaksAfterATokenIsHandedToTheRoutersNextModel() {
        routeEveryClassTo(provider, MODEL, fallbackProvider, FALLBACK_MODEL);
        script.addAll(List.of(brokenAfter("Child do"), brokenAfter("Child do"), brokenAfter("Child do"),
                brokenAfter("Child do"), json(reply("From the next model."))));
        var convo = seedConversation("web", ModelRouter.PROVIDER, ModelRouter.MODEL_ID);
        ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Parent turn", "web", convo.peerId, convo.agent),
                new AtomicBoolean());

        var outcome = runOnCallerThread(convo, "Child task", new TurnOwnership.Inline(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "From the next model.", false, List.of(),
                null, false), outcome);
        assertEquals(List.of(MODEL, MODEL, MODEL, MODEL, FALLBACK_MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList());
        assertEquals(List.of("user: Child task", "assistant: From the next model."), rows(convo.id));
    }

    @Test
    void anInlineSynthesisRetryWhoseEveryAttemptBreaksAfterATokenAsksTheAgentsFallback() {
        script.addAll(List.of(json(toolCall()), json(reply("")), brokenAfter("Partly synthes"),
                brokenAfter("Partly synthes"), brokenAfter("Partly synthes"), brokenAfter("Partly synthes"),
                json(reply("From the fallback."))));
        var convo = inlineChildWithFallback();

        var outcome = new AtomicReference<TurnOutcome>();
        var events = EventLogger.captureForTest(() -> outcome.set(
                runOnCallerThread(convo, ASK, new TurnOwnership.Inline(), new Tab(), false)));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "From the fallback.", false, List.of(),
                null, false), outcome.get());
        assertEquals(List.of(MODEL, MODEL, MODEL, MODEL, MODEL, MODEL, FALLBACK_MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "an inline child publishes no tokens, so the retry is retried on the primary and then the fallback is "
                        + "asked, as the sync engine asks it");
        assertEquals(List.of(
                "Synthesis retry on %s failed: All retries exhausted for %s".formatted(provider, provider),
                "Retrying the synthesis on fallback %s / %s".formatted(fallbackProvider, FALLBACK_MODEL)),
                synthesisRetryLog(events));
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: From the fallback."),
                rows(convo.id));
    }

    @Test
    void anInlineSynthesisRetryThatBreaksAfterATokenThreeTimesAnswersOnItsFourthAttemptWithoutTheFallback() {
        script.addAll(List.of(json(toolCall()), json(reply("")), brokenAfter("Partly synthes"),
                brokenAfter("Partly synthes"), brokenAfter("Partly synthes"), json(reply("Synthesized at last.")),
                json(reply("From the fallback."))));
        var convo = inlineChildWithFallback();

        var outcome = runOnCallerThread(convo, ASK, new TurnOwnership.Inline(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Synthesized at last.", false, List.of(),
                null, false), outcome);
        assertEquals(List.of(MODEL, MODEL, MODEL, MODEL, MODEL, MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList());
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: Synthesized at last."),
                rows(convo.id));
    }

    /** A conversation whose agent has a fallback, held by a parent turn an inline child runs inside. */
    private Conversation inlineChildWithFallback() {
        var convo = seedConversation("web");
        withFallback(convo.agent);
        ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Parent turn", "web", convo.peerId, convo.agent),
                new AtomicBoolean());
        return convo;
    }

    // --- the no-reader mode ---

    @Test
    void anUnreadTurnRetriesThreeServerErrorsAsTheSyncEngineDoes() {
        script.addAll(List.of(status(500, "down"), status(500, "down"), status(500, "down"), json(reply("Recovered."))));
        var convo = seedConversation("web");
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "Hi", acquire(), tab, false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Recovered.", false, List.of(), null, false),
                outcome);
        assertEquals(4, bodies.size());
        assertEquals("Recovered.", String.join("", tab.tokens), "an unread turn still streams to its callbacks");
        assertEquals(List.of("user: Hi", "assistant: Recovered."), rows(convo.id));
    }

    @Test
    void anUnreadTurnWhoseFourthAttemptFailsSavesTheProviderErrorReply() {
        script.addAll(List.of(status(500, "down"), status(500, "down"), status(500, "down"), status(500, "down"),
                json(reply("Never sent."))));
        var convo = seedConversation("web");

        var outcome = runOnCallerThread(convo, "Hi", acquire(), new Tab(), false);

        assertFailed(outcome, convo.id, PROVIDER_ERROR_REPLY, LlmProvider.LlmException.ServerError.class,
                "All retries exhausted for " + provider);
        assertEquals(4, bodies.size());
        assertEquals(List.of("user: Hi", "assistant: " + PROVIDER_ERROR_REPLY), rows(convo.id));
    }

    @Test
    void anUnreadTurnRetriesARateLimit() {
        script.addAll(List.of(status(429, "slow down"), json(reply("Recovered."))));
        var convo = seedConversation("web");

        var outcome = runOnCallerThread(convo, "Hi", acquire(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Recovered.", false, List.of(), null, false),
                outcome);
        assertEquals(2, bodies.size());
    }

    @Test
    void anUnreadTurnDoesNotRetryAnExhaustedQuota() {
        script.addAll(List.of(quotaExhausted(), json(reply("Never sent."))));
        var convo = seedConversation("web");

        var outcome = runOnCallerThread(convo, "Hi", acquire(), new Tab(), false);

        assertFailed(outcome, convo.id, PROVIDER_ERROR_REPLY, LlmProvider.LlmException.RateLimited.class,
                "HTTP 429: " + QUOTA_BODY);
        assertEquals(1, bodies.size());
        assertEquals(List.of("user: Hi", "assistant: " + PROVIDER_ERROR_REPLY), rows(convo.id));
    }

    @Test
    void aReadTurnRetriesAServerErrorOnlyOnce() {
        script.addAll(List.of(status(500, "down"), status(500, "down"), json(reply("Recovered."))));
        var convo = seedConversation("web");
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "Hi", acquire(), tab, true);

        assertFailed(outcome, convo.id, "", LlmProvider.LlmException.ServerError.class,
                "HTTP 500: {\"error\":{\"message\":\"down\"}}");
        assertSame(outcome.failure(), tab.error.get());
        assertEquals(2, bodies.size());
        assertEquals(List.of("user: Hi"), rows(convo.id));
    }

    @Test
    void anUnreadTurnFailsOverToTheAgentsFallbackOnARefusal() {
        script.addAll(List.of(status(400, "refused"), json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);

        var outcome = runOnCallerThread(convo, "Hi", acquire(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "From the fallback.", false, List.of(),
                null, false), outcome);
        assertEquals(2, bodies.size());
        assertEquals(MODEL, model(bodies.getFirst()));
        assertEquals(FALLBACK_MODEL, model(bodies.get(1)));
    }

    @Test
    void aReadTurnWhoseCallIsRefusedBeforeAnyOutputIsAnsweredByTheAgentsFallback() {
        script.addAll(List.of(status(400, "refused"), json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "Hi", acquire(), tab, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "From the fallback.", false, List.of(),
                null, false), outcome);
        assertEquals(List.of(MODEL, FALLBACK_MODEL), bodies.stream().map(StreamingTurnEngineTest::model).toList());
        assertEquals(List.of("From the fallback."), tab.tokens, "the reader saw only the fallback's answer");
        assertEquals(List.of("user: Hi", "assistant: From the fallback."), rows(convo.id));
    }

    @Test
    void aReadTurnWhosePrimaryRefusesTheConnectionIsAnsweredByTheAgentsFallbackAndLogsTheFailover() throws Exception {
        int deadPort;
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            deadPort = socket.getLocalPort();
        }
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + deadPort);
        ProviderRegistry.refresh();
        script.add(json(reply("From the fallback.")));
        var convo = seedConversation("whatsapp");
        withFallback(convo.agent);

        var outcome = new AtomicReference<TurnOutcome>();
        var events = EventLogger.captureMatchingForTest(
                event -> event.message().startsWith("Failing over from " + provider + " "),
                _ -> outcome.set(runOnCallerThread(convo, "Hi", acquire(), new Tab(), true)));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "From the fallback.", false, List.of(),
                null, false), outcome.get());
        assertEquals(List.of(FALLBACK_MODEL), bodies.stream().map(StreamingTurnEngineTest::model).toList());
        assertEquals(1, events.size(), () -> "failover events: " + events);
        assertEquals("Failing over from %s to %s / %s: Transport failure calling %s: Failed to connect to /127.0.0.1:%d"
                .formatted(provider, fallbackProvider, FALLBACK_MODEL, provider, deadPort), events.getFirst().message());
    }

    @Test
    void aReadTurnWhoseFirstRoundBreaksAfterATokenEndsInItsErrorWithoutAskingTheFallback() {
        script.addAll(List.of(brokenAfter("The answer is 4"), json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "Hi", acquire(), tab, true);

        assertFailed(outcome, convo.id, "", ProtocolException.class, "unexpected end of stream");
        assertEquals(List.of(MODEL), bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "the fallback would answer again from the top, after the text the reader already has");
        assertEquals(List.of("The answer is 4"), tab.tokens);
    }

    @Test
    void anUnreadTurnWhoseCallFailsSavesTheSyncEnginesErrorReplyAndCompletesOnIt() {
        script.add(status(400, "refused"));
        var convo = seedConversation("web");
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "Hi", acquire(), tab, false);

        assertFailed(outcome, convo.id, PROVIDER_ERROR_REPLY, LlmProvider.LlmException.ClientError.class,
                "HTTP 400: {\"error\":{\"message\":\"refused\"}}");
        assertEquals(PROVIDER_ERROR_REPLY, tab.completed.get());
        assertNull(tab.error.get());
        assertEquals(List.of("user: Hi", "assistant: " + PROVIDER_ERROR_REPLY), rows(convo.id));
        assertNull(lastRow(convo.id).usageJson, "a turn whose every call failed counted no round");
    }

    @Test
    void anUnreadTurnsErrorReplyAfterAToolRoundCarriesThatRoundsUsage() {
        script.addAll(List.of(json(toolCall()), status(400, "refused")));
        var convo = seedConversation("web");

        var outcome = runOnCallerThread(convo, ASK, acquire(), new Tab(), false);

        assertFailed(outcome, convo.id, PROVIDER_ERROR_REPLY, LlmProvider.LlmException.ClientError.class,
                "HTTP 400: {\"error\":{\"message\":\"refused\"}}");
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: " + PROVIDER_ERROR_REPLY),
                rows(convo.id));
        var usageJson = lastRow(convo.id).usageJson;
        assertNotNull(usageJson);
        var usage = JsonParser.parseString(usageJson).getAsJsonObject();
        assertEquals(100, usage.get("prompt").getAsInt(), usageJson);
        assertEquals(5, usage.get("completion").getAsInt(), usageJson);
    }

    @Test
    void anUnreadTurnWithNoProviderSavesTheMissingProviderReply() {
        var missing = provider + "-missing";
        var convo = seedConversation("web", missing);
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "Hi", acquire(), tab, false);

        var expected = missingProvider(missing);
        assertFailed(outcome, convo.id, expected, RuntimeException.class, expected);
        assertEquals(expected, tab.completed.get());
        assertNull(tab.error.get());
        assertEquals(List.of("user: Hi", "assistant: " + expected), rows(convo.id));
        assertEquals(0, bodies.size());
    }

    @Test
    void anUnreadTelegramTurnWithNoProviderNamesItByItsLabelAndLogsItsOwnName() {
        var missing = provider + "-missing";
        var displayName = "provider." + missing + ConfigService.PROVIDER_DISPLAY_NAME_SUFFIX;
        ConfigService.set(displayName, "Team GPU");
        try {
            var convo = seedConversation("telegram", missing);

            var logged = EventLogger.captureMatchingForTest(
                    e -> convo.agent.name.equals(e.agentId()) && "ERROR".equals(e.level()),
                    _ -> runOnCallerThread(convo, "Hi", acquire(), new Tab(), false));

            assertEquals(List.of("user: Hi", "assistant: " + missingProvider("Team GPU")), rows(convo.id));
            assertTrue(logged.stream().anyMatch(e -> missingProvider(missing).equals(e.message())), logged.toString());
        } finally {
            ConfigService.delete(displayName);
        }
    }

    @Test
    void aReadTurnWithNoProviderIsToldThroughItsErrorCallbackAndSavesNoReply() {
        var missing = provider + "-missing";
        var convo = seedConversation("web", missing);
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "Hi", acquire(), tab, true);

        assertFailed(outcome, convo.id, "", RuntimeException.class, missingProvider(missing));
        assertSame(outcome.failure(), tab.error.get());
        assertEquals(List.of("user: Hi"), rows(convo.id));
    }

    @Test
    void anUnreadRoutedTurnWithNoUsableModelSavesTheRouterUnavailableReply() {
        noRouterModels();
        var convo = seedConversation("web", ModelRouter.PROVIDER, ModelRouter.MODEL_ID);
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "Hi", acquire(), tab, false);

        assertFailed(outcome, convo.id, TurnRouting.ROUTER_UNAVAILABLE_ERROR, RuntimeException.class,
                TurnRouting.ROUTER_UNAVAILABLE_ERROR);
        assertEquals(TurnRouting.ROUTER_UNAVAILABLE_ERROR, tab.completed.get());
        assertNull(tab.error.get());
        assertEquals(List.of("user: Hi", "assistant: " + TurnRouting.ROUTER_UNAVAILABLE_ERROR), rows(convo.id));
        assertEquals(0, bodies.size());
    }

    @Test
    void aReadRoutedTurnWithNoUsableModelIsToldThroughItsErrorCallbackAndSavesNoReply() {
        noRouterModels();
        var convo = seedConversation("web", ModelRouter.PROVIDER, ModelRouter.MODEL_ID);
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, "Hi", acquire(), tab, true);

        assertFailed(outcome, convo.id, "", RuntimeException.class, TurnRouting.ROUTER_UNAVAILABLE_ERROR);
        assertSame(outcome.failure(), tab.error.get());
        assertNull(tab.completed.get());
        assertEquals(List.of("user: Hi"), rows(convo.id));
        assertEquals(0, bodies.size());
    }

    @Test
    void anUnreadTurnReachesAViewOfItsConversationAsItsFramesAndCuesNoRows() {
        script.add(json(reply("Hello there.")));
        var convo = seedConversation("web");

        var heard = StreamCues.viewWhile(convo.id, () -> runOnCallerThread(convo, "Hi", acquire(), new Tab(), false));

        assertEquals(ONE_CALL_TURN, heard,
                "no tab streams it, so a chat page open on it follows it on the conversation stream and reads its rows at its end");
        assertEquals(List.of("user: Hi", "assistant: Hello there."), rows(convo.id));
    }

    @Test
    void aReadTurnReachesAViewOfItsConversationAsItsFramesAndCuesNoRows() {
        script.add(json(reply("Hello there.")));
        var convo = seedConversation("web");

        var heard = StreamCues.viewWhile(convo.id, () -> runOnCallerThread(convo, "Hi", acquire(), new Tab(), true));

        assertEquals(ONE_CALL_TURN, heard);
        assertEquals(List.of("user: Hi", "assistant: Hello there."), rows(convo.id));
    }

    /** A turn of one model call, its reply, as a view of its conversation gets it, with no rows cue. */
    private static final List<String> ONE_CALL_TURN = List.of("cue queue", "frame init", "frame token", "frame status",
            "frame status", "frame complete", "cue queue");

    // --- an unread call once a view may have seen its output, and when none can have ---

    @Test
    void anUnreadCallWhoseStreamBreaksAfterADeltaAViewSawIsNotAskedAgainFromTheTop() {
        script.addAll(List.of(brokenAfter("The answer is 4"), json(reply("The answer is 42."))));
        var convo = seedConversation("web");

        var watched = framesWhile(convo.id, () -> runOnCallerThread(convo, "Hi", acquire(), new Tab(), false));

        assertFailed(watched.outcome, convo.id, PROVIDER_ERROR_REPLY, LlmProvider.LlmException.Transport.class,
                "Transport failure calling " + provider + ": unexpected end of stream");
        assertEquals(1, bodies.size(), "a retry would show its answer after the text the watchers already have");
        assertEquals(List.of("token The answer is 4", "complete " + PROVIDER_ERROR_REPLY), watched.textFrames());
        assertEquals(List.of("user: Hi", "assistant: " + PROVIDER_ERROR_REPLY), rows(convo.id));
    }

    @Test
    void anUnreadCallWhoseStreamBreaksAfterADeltaAViewSawDoesNotFailOver() {
        script.addAll(List.of(brokenAfter("The answer is 4"), json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);

        var watched = framesWhile(convo.id, () -> runOnCallerThread(convo, "Hi", acquire(), new Tab(), false));

        assertFailed(watched.outcome, convo.id, PROVIDER_ERROR_REPLY, LlmProvider.LlmException.Transport.class,
                "Transport failure calling " + provider + ": unexpected end of stream");
        assertEquals(List.of(MODEL), bodies.stream().map(StreamingTurnEngineTest::model).toList());
    }

    @Test
    void anUnreadCallWhoseStreamBreaksAfterADeltaNoViewSawIsAskedAgainAndReplies() {
        script.addAll(List.of(brokenAfter("The answer is 4"), json(reply("The answer is 42."))));
        var convo = seedConversation("web");

        var outcome = runOnCallerThread(convo, "Hi", acquire(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "The answer is 42.", false, List.of(), null,
                false), outcome);
        assertEquals(2, bodies.size(), "the broken attempt's token was taken back, as no view had seen it");
        assertEquals(List.of("user: Hi", "assistant: The answer is 42."), rows(convo.id));
    }

    @Test
    void anUnreadRoutedTurnWhoseEveryAttemptBreaksAfterATokenNoViewSawIsHandedToTheRoutersNextModel() {
        routeEveryClassTo(provider, MODEL, fallbackProvider, FALLBACK_MODEL);
        script.addAll(List.of(brokenAfter("The answer is 4"), brokenAfter("The answer is 4"),
                brokenAfter("The answer is 4"), brokenAfter("The answer is 4"), json(reply("From the next model."))));
        var convo = seedConversation("web", ModelRouter.PROVIDER, ModelRouter.MODEL_ID);

        var outcome = runOnCallerThread(convo, "Hi", acquire(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "From the next model.", false, List.of(),
                null, false), outcome);
        assertEquals(List.of(MODEL, MODEL, MODEL, MODEL, FALLBACK_MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "a call whose failure no view saw any of is the sync engine's to hand on");
        assertEquals(List.of("user: Hi", "assistant: From the next model."), rows(convo.id));
    }

    // --- the no-reader mode after a tool round ---

    @Test
    void anUnreadContinuationRetriesServerErrorsAsTheSyncEngineDoes() {
        script.addAll(List.of(json(toolCall()), status(500, "down"), status(500, "down"), json(reply("Recovered."))));
        var convo = seedConversation("web");

        var outcome = runOnCallerThread(convo, ASK, acquire(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Recovered.", false, List.of(), null, false),
                outcome);
        assertEquals(4, bodies.size());
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: Recovered."), rows(convo.id));
    }

    @Test
    void anUnreadContinuationFailsOverToTheAgentsFallbackOnARefusal() {
        script.addAll(List.of(json(toolCall()), status(400, "refused"), json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);

        var outcome = runOnCallerThread(convo, ASK, acquire(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "From the fallback.", false, List.of(),
                null, false), outcome);
        assertEquals(List.of(MODEL, MODEL, FALLBACK_MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList());
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: From the fallback."),
                rows(convo.id));
    }

    @Test
    void anUnreadContinuationBothModelsRefuseSavesTheErrorReplyOnTheFallbacksRefusal() {
        script.addAll(List.of(json(toolCall()), status(400, "refused"), status(400, "the fallback refused too")));
        var convo = seedConversation("web");
        withFallback(convo.agent);

        var outcome = runOnCallerThread(convo, ASK, acquire(), new Tab(), false);

        assertFailed(outcome, convo.id, PROVIDER_ERROR_REPLY, LlmProvider.LlmException.ClientError.class,
                "HTTP 400: {\"error\":{\"message\":\"the fallback refused too\"}}");
        assertEquals(List.of(MODEL, MODEL, FALLBACK_MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList());
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: " + PROVIDER_ERROR_REPLY),
                rows(convo.id));
    }

    @Test
    void anUnreadSynthesisRetryAfterAnEmptyContinuationRetriesAServerError() {
        script.addAll(List.of(json(toolCall()), json(reply("")), status(500, "down"), json(reply("Synthesized."))));
        var convo = seedConversation("web");

        var outcome = runOnCallerThread(convo, ASK, acquire(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Synthesized.", false, List.of(), null,
                false), outcome);
        assertEquals(4, bodies.size());
    }

    @Test
    void anUnreadSynthesisRetryThatFailsOnThePrimaryAsksTheFallbackOnce() {
        script.addAll(List.of(json(toolCall()), json(reply("")), status(500, "down"), status(500, "down"),
                status(500, "down"), status(500, "down"), json(reply("")), json(reply("Asked the fallback twice."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);

        var outcome = runOnCallerThread(convo, ASK, acquire(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, NO_SYNTHESIS, false, List.of(), null,
                false), outcome);
        assertEquals(List.of(MODEL, MODEL, MODEL, MODEL, MODEL, MODEL, FALLBACK_MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "the primary's retry is retried on the primary alone, then the fallback is asked once, as the sync "
                        + "engine asks it");
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: " + NO_SYNTHESIS),
                rows(convo.id));
    }

    @Test
    void anUnreadSynthesisRetryThatBreaksAfterATokenAViewSawAsksNoFallback() {
        script.addAll(List.of(json(toolCall()), json(reply("")), brokenAfter("Partly synthes"),
                json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var watched = new AtomicReference<Watched>();

        var events = EventLogger.captureForTest(() -> watched.set(
                framesWhile(convo.id, () -> runOnCallerThread(convo, ASK, acquire(), new Tab(), false))));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, NO_SYNTHESIS, false, List.of(), null,
                false), watched.get().outcome);
        assertEquals(List.of(MODEL, MODEL, MODEL), bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "the fallback would answer again from the top, after the text the watchers already have");
        assertEquals(List.of("token Partly synthes", "token " + NO_SYNTHESIS, "complete " + NO_SYNTHESIS),
                watched.get().textFrames());
        assertEquals(List.of(
                "Synthesis retry on %s failed: Transport failure calling %s: unexpected end of stream"
                        .formatted(provider, provider),
                "Not asking fallback %s / %s: the synthesis retry failed after its answer began to stream, so the "
                        .formatted(fallbackProvider, FALLBACK_MODEL)
                        + "fallback would answer again from the top",
                "No synthesis retry answered — emitting diagnostic fallback"), synthesisRetryLog(events));
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: " + NO_SYNTHESIS),
                rows(convo.id));
    }

    @Test
    void anUnreadSynthesisRetryThatBreaksAfterATokenNoViewSawIsRetriedAndThenAsksTheFallback() {
        script.addAll(List.of(json(toolCall()), json(reply("")), brokenAfter("Partly synthes"),
                brokenAfter("Partly synthes"), brokenAfter("Partly synthes"), brokenAfter("Partly synthes"),
                json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);

        var outcome = new AtomicReference<TurnOutcome>();
        var events = EventLogger.captureForTest(
                () -> outcome.set(runOnCallerThread(convo, ASK, acquire(), new Tab(), false)));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "From the fallback.", false, List.of(),
                null, false), outcome.get());
        assertEquals(List.of(MODEL, MODEL, MODEL, MODEL, MODEL, MODEL, FALLBACK_MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "each broken attempt's token was taken back, so the primary was asked again and then the fallback");
        assertEquals(List.of(
                "Synthesis retry on %s failed: All retries exhausted for %s".formatted(provider, provider),
                "Retrying the synthesis on fallback %s / %s".formatted(fallbackProvider, FALLBACK_MODEL)),
                synthesisRetryLog(events));
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: From the fallback."),
                rows(convo.id));
    }

    @Test
    void anUnreadSynthesisRetryThatOnlyThoughtStillAsksTheFallback() {
        script.addAll(List.of(json(toolCall()), json(reply("")), json(thoughtOnly("Still weighing it")),
                json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);

        var outcome = runOnCallerThread(convo, ASK, acquire(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "From the fallback.", false, List.of(),
                null, false), outcome);
        assertEquals(List.of(MODEL, MODEL, MODEL, FALLBACK_MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "a retry that answered nothing ended, it did not fail, so the fallback is still asked");
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: From the fallback."),
                rows(convo.id));
    }

    @Test
    void anUnreadSynthesisRetryThatBreaksAfterAThinkingDeltaStillAsksTheFallback() {
        script.addAll(List.of(json(toolCall()), json(reply("")), brokenAfterThinking("Still weighing it"),
                json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);

        var watched = framesWhile(convo.id, () -> runOnCallerThread(convo, ASK, acquire(), new Tab(), false));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "From the fallback.", false, List.of(),
                null, false), watched.outcome);
        assertEquals(List.of(MODEL, MODEL, MODEL, FALLBACK_MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "the watchers saw thinking only, as from a retry that finished having only thought");
        assertEquals(List.of("reasoning Still weighing it", "token From the fallback.", "complete From the fallback."),
                watched.textFrames());
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: From the fallback."),
                rows(convo.id));
    }

    @Test
    void aReadSynthesisRetryThatBreaksAfterATokenAsksNoFallback() {
        script.addAll(List.of(json(toolCall()), json(reply("")), brokenAfter("Partly synthes"),
                json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, ASK, acquire(), tab, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, NO_SYNTHESIS, false, List.of(), null,
                false), outcome);
        assertEquals(List.of(MODEL, MODEL, MODEL), bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "the fallback would answer again from the top, after the text the reader already has");
        assertEquals(List.of("Partly synthes", NO_SYNTHESIS), tab.tokens);
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: " + NO_SYNTHESIS),
                rows(convo.id));
    }

    @Test
    void aReadSynthesisRetryThatBreaksAfterAThinkingDeltaStillAsksTheFallback() {
        script.addAll(List.of(json(toolCall()), json(reply("")), brokenAfterThinking("Still weighing it"),
                json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var outcome = runOnCallerThread(convo, ASK, acquire(), tab, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "From the fallback.", false, List.of(),
                null, false), outcome);
        assertEquals(List.of(MODEL, MODEL, MODEL, FALLBACK_MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList());
        assertEquals(List.of("From the fallback."), tab.tokens);
    }

    @Test
    void anUnreadSynthesisRetryOnTheFallbackRetriesAServerError() {
        script.addAll(List.of(json(toolCall()), json(reply("")), json(reply("")), status(500, "down"),
                json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);

        var outcome = runOnCallerThread(convo, ASK, acquire(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "From the fallback.", false, List.of(),
                null, false), outcome);
        assertEquals(List.of(MODEL, MODEL, MODEL, FALLBACK_MODEL, FALLBACK_MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList());
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: From the fallback."),
                rows(convo.id));
    }

    @Test
    void aReadSynthesisRetryWhileThePrimarysBreakerIsOpenAsksTheFallbackOnce() {
        LlmResilience.breakerFor(provider).trip();
        script.addAll(List.of(json(toolCall()), json(reply("")), json(reply("")),
                json(reply("Asked the fallback twice."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);

        var outcome = runOnCallerThread(convo, ASK, acquire(), new Tab(), true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, NO_SYNTHESIS, false, List.of(), null,
                false), outcome);
        assertEquals(List.of(FALLBACK_MODEL, FALLBACK_MODEL, FALLBACK_MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "the open breaker sent every round to the fallback, and the synthesis retry asks it once");
    }

    @Test
    void aReadContinuationRefusedForLengthReachesTheFallbackOncePerAttempt() {
        assertRefusalForLengthReachesTheFallbackOncePerAttempt(true);
    }

    @Test
    void anUnreadContinuationRefusedForLengthReachesTheFallbackOncePerAttempt() {
        assertRefusalForLengthReachesTheFallbackOncePerAttempt(false);
    }

    /** Both models refuse a continuation as sent, and the primary refuses it trimmed; the fallback answers that. */
    private void assertRefusalForLengthReachesTheFallbackOncePerAttempt(boolean reader) {
        ConfigService.set(ToolResultPruner.USER_PREVIEW_PERCENT_KEY, "0");
        try {
            script.addAll(List.of(json(toolCall()), contextLengthRefusal(), contextLengthRefusal(),
                    contextLengthRefusal(), json(reply("The fallback took the trimmed request."))));
            var convo = seedConversation("web");
            withFallback(convo.agent);
            seedExchange(convo, OLDEST, "Short answer.");

            var outcome = runOnCallerThread(convo, ASK, acquire(), new Tab(), reader);

            assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "The fallback took the trimmed request.",
                    false, List.of(), null, false), outcome);
            assertEquals(List.of(MODEL, MODEL, FALLBACK_MODEL, MODEL, FALLBACK_MODEL), models());
            assertEquals(List.of(true, true, true, false, false),
                    bodies.stream().map(body -> body.contains(OLDEST)).toList(),
                    "each attempt's request went to both models: the one as sent, then the trimmed one");
        } finally {
            ConfigService.delete(ToolResultPruner.USER_PREVIEW_PERCENT_KEY);
        }
    }

    @Test
    void anUnreadResendTrimmedAfterARefusalForLengthRetriesAServerError() {
        ConfigService.set(ToolResultPruner.USER_PREVIEW_PERCENT_KEY, "0");
        try {
            script.addAll(List.of(json(toolCall()), contextLengthRefusal(), status(500, "down"),
                    json(reply("Answer after trimming."))));
            var convo = seedConversation("web");
            seedExchange(convo, OLDEST, "Short answer.");

            var outcome = runOnCallerThread(convo, ASK, acquire(), new Tab(), false);

            assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Answer after trimming.", false,
                    List.of(), null, false), outcome);
            assertEquals(4, bodies.size());
            assertTrue(bodies.get(1).contains(OLDEST), "test precondition: the refused continuation sent the oldest question");
            assertFalse(bodies.get(3).contains(OLDEST), "the retried resend is the trimmed one");
        } finally {
            ConfigService.delete(ToolResultPruner.USER_PREVIEW_PERCENT_KEY);
        }
    }

    @Test
    void anUnreadRoutedTurnRetriesItsFirstRoundAndStartsNoSpeculatedCall() {
        routeEveryClassTo(provider, MODEL);
        ConfigService.set(RouterPolicy.SPECULATE, "all");
        script.addAll(List.of(status(500, "down"), status(500, "down"), json(reply("First.")), status(500, "down"),
                json(reply("Second."))));
        var convo = seedConversation("web", ModelRouter.PROVIDER, ModelRouter.MODEL_ID);

        var first = runOnCallerThread(convo, "Hi", acquire(), new Tab(), false);
        var second = runOnCallerThread(convo, "Hi again", acquire(), new Tab(), false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "First.", false, List.of(), null, false),
                first);
        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Second.", false, List.of(), null, false),
                second, "a call started on the previous turn's model is a read stream's, which no retry follows");
        assertEquals(5, bodies.size());
    }

    @Test
    void anUnreadRoutedTurnWhoseFirstRoundFailsBeforeAnyDeltaIsHandedToTheRoutersNextModel() {
        routeEveryClassTo(provider, MODEL, fallbackProvider, FALLBACK_MODEL);
        script.addAll(List.of(status(400, "refused"), json(reply("From the next model."))));
        var convo = seedConversation("web", ModelRouter.PROVIDER, ModelRouter.MODEL_ID);

        var watched = framesWhile(convo.id, () -> runOnCallerThread(convo, "Hi", acquire(), new Tab(), false));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "From the next model.", false, List.of(),
                null, false), watched.outcome);
        assertEquals(List.of(MODEL, FALLBACK_MODEL), bodies.stream().map(StreamingTurnEngineTest::model).toList());
        assertEquals(List.of("token From the next model.", "complete From the next model."), watched.textFrames());
        assertEquals(List.of(provider + "/" + MODEL, fallbackProvider + "/" + FALLBACK_MODEL + " failover"),
                watched.routes());
        assertEquals(List.of("user: Hi", "assistant: From the next model."), rows(convo.id));
    }

    @Test
    void anUnreadRoutedTurnWhoseFirstRoundBreaksAfterATokenAViewSawIsNotHandedToTheRoutersNextModel() {
        routeEveryClassTo(provider, MODEL, fallbackProvider, FALLBACK_MODEL);
        script.addAll(List.of(brokenAfter("The answer is 4"), json(reply("From the next model."))));
        var convo = seedConversation("web", ModelRouter.PROVIDER, ModelRouter.MODEL_ID);

        var watched = framesWhile(convo.id, () -> runOnCallerThread(convo, "Hi", acquire(), new Tab(), false));

        assertFailed(watched.outcome, convo.id, PROVIDER_ERROR_REPLY, LlmProvider.LlmException.Transport.class,
                "Transport failure calling " + provider + ": unexpected end of stream");
        assertEquals(List.of(MODEL), bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "the next model would answer again from the top, after the text the watchers already have");
        assertEquals(List.of("token The answer is 4", "complete " + PROVIDER_ERROR_REPLY), watched.textFrames());
        assertEquals(List.of(provider + "/" + MODEL), watched.routes());
        assertEquals(List.of("user: Hi", "assistant: " + PROVIDER_ERROR_REPLY), rows(convo.id));
    }

    @Test
    void anUnreadRoutedTurnWhoseFirstRoundBreaksAfterAThinkingDeltaAViewSawIsNotHandedToTheRoutersNextModel() {
        routeEveryClassTo(provider, MODEL, fallbackProvider, FALLBACK_MODEL);
        script.addAll(List.of(brokenAfterThinking("Weighing the sums"), json(reply("From the next model."))));
        var convo = seedConversation("web", ModelRouter.PROVIDER, ModelRouter.MODEL_ID);

        var watched = framesWhile(convo.id, () -> runOnCallerThread(convo, "Hi", acquire(), new Tab(), false));

        assertFailed(watched.outcome, convo.id, PROVIDER_ERROR_REPLY, LlmProvider.LlmException.Transport.class,
                "Transport failure calling " + provider + ": unexpected end of stream");
        assertEquals(List.of(MODEL), bodies.stream().map(StreamingTurnEngineTest::model).toList());
        assertEquals(List.of(provider + "/" + MODEL), watched.routes());
        assertEquals(List.of("reasoning Weighing the sums", "complete " + PROVIDER_ERROR_REPLY), watched.textFrames());
        assertEquals(List.of("user: Hi", "assistant: " + PROVIDER_ERROR_REPLY), rows(convo.id));
    }

    @Test
    void aReadRoutedTurnWhoseFirstRoundIsAbandonedAfterATokenStaysOnItsModel() {
        routeEveryClassTo(provider, MODEL, fallbackProvider, FALLBACK_MODEL);
        var stalled = new StalledAfter("The answer is 4");
        script.addAll(List.of(stalled, json(reply("From the next model."))));
        var convo = seedConversation("web", ModelRouter.PROVIDER, ModelRouter.MODEL_ID);
        var tab = new Tab();
        // Read at dispatch; the sweep that abandons a quiet stream runs every 100 ms here, in place of five seconds.
        ConfigService.set(STALL_ABORT_SECONDS, "1");
        LlmResilience.setSweepPeriodForTest(Duration.ofMillis(100));
        Watched watched;
        try {
            watched = framesWhile(convo.id, () -> runOnCallerThread(convo, "Hi", acquire(), tab, true));
        } finally {
            LlmResilience.setSweepPeriodForTest(null);
            ConfigService.delete(STALL_ABORT_SECONDS);
            stalled.release.countDown();
        }

        var failure = watched.outcome.failure();
        assertNotNull(failure, () -> "the turn did not fail: " + watched.outcome);
        assertEquals(LlmProvider.LlmException.class, failure.getClass(), "the abandonment, not a transport failure");
        assertTrue(failure.getMessage().matches(
                "No response from " + Pattern.quote(provider) + " for \\d+ s: abandoning the stream"),
                failure.getMessage());
        assertEquals(new TurnOutcome(TurnOutcome.Status.FAILED, convo.id, "", false, List.of(), failure, false),
                watched.outcome);
        assertEquals(List.of(MODEL), bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "the next model would answer again from the top, after the text the reader already has");
        assertEquals(List.of("The answer is 4"), tab.tokens);
        assertSame(failure, tab.error.get());
        assertEquals(List.of(provider + "/" + MODEL), watched.routes());
        assertEquals(List.of("user: Hi"), rows(convo.id));
    }

    // --- stops and kills ---

    @Test
    void aStopDuringAnUnreadCallEndsTheTurnWithoutWaitingForTheModel() {
        var held = new HeldCall();
        script.add(held);
        var convo = seedConversation("web");

        var outcome = stoppedOnceHeld(convo, "Hi", new Tab(), held);

        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false), outcome);
        assertEquals(1, bodies.size());
        assertEquals(List.of("user: Hi", "assistant: " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
    }

    @Test
    void aStopDuringAnUnreadSynthesisRetryAfterAnEmptyContinuationAsksNoOtherModel() {
        var held = new HeldCall();
        script.addAll(List.of(json(toolCall()), json(reply("")), held, json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var outcome = stoppedOnceHeld(convo, ASK, tab, held);

        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false), outcome);
        assertEquals(List.of(MODEL, MODEL, MODEL), bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "the stop that ended the retry also ends the turn, so the fallback is not asked");
        assertStoppedNotFailed(tab);
        assertEquals(List.of(), tab.tokens, "nothing streams after the stop ended the turn");
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok",
                "assistant: " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
    }

    @Test
    void aStopDuringAnUnreadSynthesisRetryOnTheFallbackEndsTheTurnWithoutWaitingForIt() {
        var held = new HeldCall();
        script.addAll(List.of(json(toolCall()), json(reply("")), json(reply("")), held));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var outcome = stoppedOnceHeld(convo, ASK, tab, held, Duration.ofSeconds(3));

        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false), outcome);
        assertEquals(List.of(MODEL, MODEL, MODEL, FALLBACK_MODEL),
                bodies.stream().map(StreamingTurnEngineTest::model).toList());
        assertStoppedNotFailed(tab);
        assertEquals(List.of(), tab.tokens, "nothing streams after the stop ended the turn");
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok",
                "assistant: " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
    }

    @Test
    void aStopDuringAnUnreadCallsBackoffEndsTheTurnWithoutWaitingItOut() {
        var previous = Play.configuration.getProperty(BACKOFF_PERCENT);
        // A first backoff of 30 s, so only the stop can end it inside the test's bound.
        Play.configuration.setProperty(BACKOFF_PERCENT, "3000");
        try {
            script.addAll(List.of(status(500, "down"), json(reply("Never sent."))));
            var convo = seedConversation("web");
            var tab = new Tab();

            var outcome = stoppedOnce(convo, "Hi", tab, turn -> awaitParkedIn(turn, "parkForMillis"),
                    Duration.ofSeconds(15));

            assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false),
                    outcome);
            assertEquals(1, bodies.size(), "the stop also keeps the retry from starting");
            assertStoppedNotFailed(tab);
            assertEquals(List.of("user: Hi", "assistant: " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
            assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 1, 1, 0, null),
                    LlmResilience.breakerFor(provider).stats(), "the 500 before the stop counts against the provider");
        } finally {
            if (previous == null) Play.configuration.remove(BACKOFF_PERCENT);
            else Play.configuration.setProperty(BACKOFF_PERCENT, previous);
        }
    }

    @Test
    void aHalfOpenProbeThatGotA500IsNotClosedByAStopDuringItsBackoff() {
        var previous = Play.configuration.getProperty(BACKOFF_PERCENT);
        Play.configuration.setProperty(BACKOFF_PERCENT, "3000");
        var keys = Map.of("llm.breaker.wait-seconds", "0", "llm.breaker.half-open-probes", "1");
        keys.forEach(ConfigService::set);
        CircuitBreaker breaker;
        try {
            breaker = LlmResilience.breakerFor(provider);
        } finally {
            keys.keySet().forEach(ConfigService::delete);
        }
        breaker.trip();
        try {
            script.addAll(List.of(status(500, "down"), json(reply("Never sent."))));
            var convo = seedConversation("web");
            var tab = new Tab();

            var outcome = stoppedOnce(convo, "Hi", tab, turn -> awaitParkedIn(turn, "parkForMillis"),
                    Duration.ofSeconds(15));

            assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false),
                    outcome);
            assertEquals(1, bodies.size(), "test precondition: the probe was the one call made");
            assertEquals(CircuitBreaker.State.OPEN, breaker.state(),
                    "the probe's 500 re-opens the breaker; a stop says nothing that would close it");
        } finally {
            if (previous == null) Play.configuration.remove(BACKOFF_PERCENT);
            else Play.configuration.setProperty(BACKOFF_PERCENT, previous);
        }
    }

    @Test
    void aStopDuringAnUnreadCallsFirstAttemptCountsNoFailureAgainstTheProvider() {
        var held = new HeldCall();
        script.add(held);
        var convo = seedConversation("web");

        var outcome = stoppedOnceHeld(convo, "Hi", new Tab(), held);

        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false), outcome);
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 1, 0, 0, null),
                LlmResilience.breakerFor(provider).stats(), "an attempt the stop cut off says nothing about the provider");
    }

    @Test
    void aStopDuringAnUnreadCallsRetryAfterA500CountsThe500AgainstTheProvider() {
        var held = new HeldCall();
        script.addAll(List.of(status(500, "down"), held));
        var convo = seedConversation("web");
        var tab = new Tab();

        var outcome = stoppedOnceHeld(convo, "Hi", tab, held);

        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false), outcome);
        assertEquals(2, bodies.size(), "test precondition: the stop landed during the retry");
        assertStoppedNotFailed(tab);
        assertEquals(List.of("user: Hi", "assistant: " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
        assertEquals(new CircuitBreaker.Stats(CircuitBreaker.State.CLOSED, 1, 1, 0, null),
                LlmResilience.breakerFor(provider).stats(), "the 500 before the stop counts against the provider");
    }

    @Test
    void aStopDuringAnUnreadRetryOfAnEmptyFirstReplyAsksNoOtherModel() {
        var held = new HeldCall();
        script.addAll(List.of(json(reply("", "length")), held, json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var outcome = stoppedOnceHeld(convo, "Hi", tab, held);

        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false), outcome);
        assertEquals(List.of(MODEL, MODEL), bodies.stream().map(StreamingTurnEngineTest::model).toList(),
                "the stop that ended the retry also ends the turn, so the fallback is not asked");
        assertStoppedNotFailed(tab);
        assertEquals(List.of(), tab.tokens, "nothing streams after the stop ended the turn");
        assertEquals(List.of("user: Hi", "assistant: " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
    }

    @Test
    void aStopDuringAnUnreadContinuationsTrimmedResendEndsTheTurnStoppedNotFailed() {
        ConfigService.set(ToolResultPruner.USER_PREVIEW_PERCENT_KEY, "0");
        try {
            var held = new HeldCall();
            script.addAll(List.of(json(toolCall()), contextLengthRefusal(), held));
            var convo = seedConversation("web");
            seedExchange(convo, OLDEST, "Short answer.");
            var tab = new Tab();

            var outcome = stoppedOnceHeld(convo, ASK, tab, held);

            assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false),
                    outcome);
            assertEquals(3, bodies.size());
            assertFalse(bodies.get(2).contains(OLDEST), "test precondition: the held call is the trimmed resend");
            assertStoppedNotFailed(tab);
            assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok",
                    "assistant: " + ConversationService.STOP_MARKER_CONTENT), rowsAfterTheSeededExchange(convo.id));
        } finally {
            ConfigService.delete(ToolResultPruner.USER_PREVIEW_PERCENT_KEY);
        }
    }

    @Test
    void aStopDuringAnUnreadFirstCallsTrimmedResendEndsTheTurnStoppedNotFailed() {
        var held = new HeldCall();
        script.addAll(List.of(contextLengthRefusal(), held));
        var convo = seedConversation("web");
        seedExchange(convo, OLDEST, "Short answer.");
        var tab = new Tab();

        var outcome = stoppedOnceHeld(convo, "Hi", tab, held);

        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false), outcome);
        assertEquals(2, bodies.size());
        assertFalse(bodies.get(1).contains(OLDEST), "test precondition: the held call is the trimmed resend");
        assertStoppedNotFailed(tab);
        assertEquals(List.of("user: Hi", "assistant: " + ConversationService.STOP_MARKER_CONTENT),
                rowsAfterTheSeededExchange(convo.id));
    }

    // --- a stop during the wait on a model call ---

    @Test
    void aStopEndsAReadTurnsWaitOnItsFirstCallWithinASecond() {
        var held = new HeldCall();
        script.add(held);
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var stopped = stoppedWhileWaiting(convo, "Hi", acquire(), true, held, tab);

        assertEndedOnItsStop(convo, stopped, tab);
        assertEquals(List.of(MODEL), models(), "a call its stop ended is no failure for the fallback to answer");
    }

    @Test
    void aStopEndsAReadTurnsWaitOnTheRetryOfAServerErrorWithinASecond() {
        var held = new HeldCall();
        script.addAll(List.of(status(500, "down"), held));
        var convo = seedConversation("web");
        var tab = new Tab();

        var stopped = stoppedWhileWaiting(convo, "Hi", acquire(), true, held, tab);

        assertEndedOnItsStop(convo, stopped, tab);
        assertEquals(List.of(MODEL, MODEL), models());
    }

    @Test
    void aStopEndsAReadTurnsWaitOnTheFallbackItsCallFailedOverToWithinASecond() {
        var held = new HeldCall();
        script.addAll(List.of(status(500, "down"), held));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var stopped = stoppedWhileWaiting(convo, "Hi", acquire(), true, held, tab);

        assertEndedOnItsStop(convo, stopped, tab);
        assertEquals(List.of(MODEL, FALLBACK_MODEL), models());
    }

    @Test
    void aStopEndsAReadTurnsWaitOnItsCallAfterAToolRoundWithinASecond() {
        var held = new HeldCall(toolCall());
        script.addAll(List.of(json(toolCall()), held));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var stopped = stoppedWhileWaiting(convo, ASK, acquire(), true, held, tab);

        assertEndedOnItsStop(convo, stopped, tab);
        assertEquals(List.of(MODEL, MODEL), models());
    }

    @Test
    void aStopEndsAReadTurnsWaitOnItsSynthesisRetryWithinASecond() {
        var held = new HeldCall();
        script.addAll(List.of(json(toolCall()), json(reply("")), held, json(reply("From the fallback."))));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var stopped = stoppedWhileWaiting(convo, ASK, acquire(), true, held, tab);

        assertEndedOnItsStop(convo, stopped, tab);
        assertEquals(List.of(MODEL, MODEL, MODEL), models(), "the stop that ended the retry asks no fallback");
    }

    @Test
    void aStopEndsAReadTurnsWaitOnItsSynthesisRetryOnTheFallbackWithinASecond() {
        var held = new HeldCall();
        script.addAll(List.of(json(toolCall()), json(reply("")), json(reply("")), held));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var stopped = stoppedWhileWaiting(convo, ASK, acquire(), true, held, tab);

        assertEndedOnItsStop(convo, stopped, tab);
        assertEquals(List.of(MODEL, MODEL, MODEL, FALLBACK_MODEL), models());
    }

    @Test
    void aStopEndsAReadTurnsWaitOnItsTrimmedResendWithinASecond() {
        var held = new HeldCall();
        script.addAll(List.of(contextLengthRefusal(), held));
        var convo = seedConversation("web");
        seedExchange(convo, OLDEST, "Short answer.");
        var tab = new Tab();

        var stopped = stoppedWhileWaiting(convo, "Hi", acquire(), true, held, tab);

        assertEndedOnItsStop(convo, stopped, tab);
        assertEquals(List.of(MODEL, MODEL), models());
        assertFalse(bodies.get(1).contains(OLDEST), "test precondition: the held call is the trimmed resend");
    }

    @Test
    void aStopEndsAReadTurnsWaitOnTheFallbackItsTooLongCallWentToWithinASecond() {
        var held = new HeldCall();
        script.addAll(List.of(contextLengthRefusal(), held));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var stopped = stoppedWhileWaiting(convo, "Hi", acquire(), true, held, tab);

        assertEndedOnItsStop(convo, stopped, tab);
        assertEquals(List.of(MODEL, FALLBACK_MODEL), models());
    }

    @Test
    void aStopEndsAReadRoutedTurnsWaitOnTheCallItStartedWhileTheRouterDecidedWithinASecond() {
        routeEveryClassTo(provider, MODEL);
        ConfigService.set(RouterPolicy.SPECULATE, "all");
        var held = new HeldCall();
        script.addAll(List.of(json(reply("First.")), held));
        var convo = seedConversation("web", ModelRouter.PROVIDER, ModelRouter.MODEL_ID);
        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "First.", false, List.of(), null, false),
                runOnCallerThread(convo, "Hi", acquire(), new Tab(), true), "test precondition: a turn the next one can start on");
        var tab = new Tab();

        var stopped = stoppedWhileWaiting(convo, "Hi again", acquire(), true, held, tab);

        assertEndedOnItsStop(convo, stopped, tab);
        assertEquals(List.of(MODEL, MODEL), models(), "the started call was kept, and nothing followed it");
        assertEquals(List.of(), messagesStartingWith(stopped.log(), "Discarded the call"));
    }

    @Test
    void aClosedChatStreamEndsTheReadTurnsWaitOnItsCallWithinASecond() {
        var held = new HeldCall();
        script.add(held);
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var flag = new AtomicBoolean();
        var tab = new Tab();

        // As the chat stream's close does (ApiChatController.startStream): the turn's own flag, no operator stop.
        var stopped = stoppedWhileWaiting(convo, "Hi", new TurnOwnership.Acquire(flag, false), true, held, tab,
                () -> TurnCancellation.cancel(flag));

        assertEndedOnItsStop(convo, stopped, tab);
        assertEquals(List.of(MODEL), models());
    }

    @Test
    void aStopEndsAReadTurnsWaitWithinASecondWhileItsDropOfTheInterruptedRequestsPastTwentyWaitsAndLogsTheDropsFailure() {
        var held = new HeldCall();
        script.add(held);
        var convo = seedConversation("web");
        withFallback(convo.agent);
        long r1 = InterruptedRequestsFixture.fillToTheLimit(convo, null);
        var tab = new Tab();
        var stop = new AtomicReference<Thread>();
        var stopResult = new AtomicReference<Object>();
        var stopLog = new AtomicReference<List<EventLogger.Captured>>();

        InterruptedRequestsFixture.holdingThenRefusingTheDeleteOf(r1, delete -> {
            try {
                var stopped = stoppedWhileWaiting(convo, "Hi", acquire(), true, held, tab, () -> {
                    stop.set(Thread.ofVirtual().start(() -> stopLog.set(EventLogger.captureForTest(() -> {
                        try {
                            stopResult.set(ConversationQueue.stopOperatorTurn(convo.id, "web"));
                        } catch (RuntimeException e) {
                            stopResult.set(e);
                        }
                    }))));
                    assertTrue(awaitOrFail(delete::awaitReached), "test precondition: the stop's drop waits");
                });

                assertTrue(stop.get().isAlive(), "the turn's wait ended while its stop's drop still waited");
                assertEndedOnItsStop(convo, stopped, tab);
            } finally {
                delete.refuse();
                if (stop.get() != null) {
                    assertTrue(awaitOrFail(() -> stop.get().join(Duration.ofSeconds(30))), "the stop ends");
                }
            }
        });

        assertEquals(List.of(MODEL), models());
        assertEquals(ConversationQueue.OperatorStop.STOPPED, stopResult.get(), "the drop's failure ended no stop");
        var dropFailed = ("Dropping the interrupted requests of conversation %d past the last 20 failed, so they stay "
                + "listed: ").formatted(convo.id);
        assertEquals(List.of("WARN queue null " + dropFailed), stopLog.get().stream()
                .filter(e -> e.message().startsWith(dropFailed))
                .map(e -> String.join(" ", e.level(), e.category(), e.agentId(), e.message().substring(0,
                        dropFailed.length())))
                .toList(), "the stop listed the turn's request, and its failure to drop R1 is logged");
    }

    @Test
    void aStopEndsAReadTurnsWaitWithinASecondWhenALockHeldPastH2sLockTimeoutFailsItsDropOfTheInterruptedRequestsPastTwenty() {
        var held = new HeldCall();
        script.add(held);
        var convo = seedConversation("web");
        withFallback(convo.agent);
        long r1 = InterruptedRequestsFixture.fillToTheLimit(convo, null);
        var tab = new Tab();
        var stop = new AtomicReference<Thread>();
        var stopResult = new AtomicReference<Object>();
        var stopLog = new AtomicReference<List<EventLogger.Captured>>();

        InterruptedRequestsFixture.lockingTheRowOf(r1, lock -> {
            try {
                var stopped = stoppedWhileWaiting(convo, "Hi", acquire(), true, held, tab, () -> {
                    stop.set(Thread.ofVirtual().start(() -> stopLog.set(EventLogger.captureForTest(() -> {
                        try {
                            stopResult.set(ConversationQueue.stopOperatorTurn(convo.id, "web"));
                        } catch (RuntimeException e) {
                            stopResult.set(e);
                        }
                    }))));
                    lock.awaitWaitedOn();
                });

                assertEndedOnItsStop(convo, stopped, tab);
            } finally {
                // Inside the lock: the drop fails on H2's own timeout, not on the lock's release.
                if (stop.get() != null) {
                    assertTrue(awaitOrFail(() -> stop.get().join(Duration.ofSeconds(30))), "the stop ends");
                }
            }
        });

        assertEquals(List.of(MODEL), models());
        assertEquals(ConversationQueue.OperatorStop.STOPPED, stopResult.get(), "the drop's lock timeout ended no stop");
        var dropFailed = ("Dropping the interrupted requests of conversation %d past the last 20 failed, so they stay "
                + "listed: ").formatted(convo.id);
        // Up to H2's statement and build number, which follow the ';'.
        assertEquals(List.of("WARN queue null " + dropFailed
                        + "could not execute statement [Timeout trying to lock table \"INTERRUPTED_REQUEST\""),
                stopLog.get().stream()
                        .filter(e -> e.message().startsWith(dropFailed))
                        .map(e -> String.join(" ", e.level(), e.category(), e.agentId(), e.message().split(";", 2)[0]))
                        .toList(), "the drop's delete timed out on the other connection's lock, and that is logged");
        assertEquals(Stream.concat(Stream.of("Hi"), IntStream.iterate(InterruptedRequests.MAX, i -> i >= 1, i -> i - 1)
                        .mapToObj(i -> "R" + i)).toList(),
                InterruptedRequests.list(convo.id).stream().map(InterruptedRequests.View::text).toList(),
                "the drop rolled back, so R1 stays listed under the stopped request");
    }

    /** {@code wait}'s answer; an interrupt of the test thread fails the test. */
    private static boolean awaitOrFail(InterruptibleWait wait) {
        try {
            return wait.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @FunctionalInterface
    private interface InterruptibleWait {
        boolean await() throws InterruptedException;
    }

    @Test
    void aStopEndsADrainedTurnsWaitOnItsFirstCallWithinASecond() {
        var held = new HeldCall();
        script.add(held);
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var stopped = stoppedWhileWaiting(convo, "Queued earlier", drained(convo, "Queued earlier"), false, held, tab);

        assertEndedOnItsStop(convo, stopped, tab);
        assertEquals(List.of(MODEL), models());
    }

    @Test
    void aStopEndsADrainedTurnsWaitOnItsCallAfterAToolRoundWithinASecond() {
        var held = new HeldCall(toolCall());
        script.addAll(List.of(json(toolCall()), held));
        var convo = seedConversation("web");
        withFallback(convo.agent);
        var tab = new Tab();

        var stopped = stoppedWhileWaiting(convo, ASK, drained(convo, ASK), false, held, tab);

        assertEndedOnItsStop(convo, stopped, tab);
        assertEquals(List.of(MODEL, MODEL), models());
    }

    @Test
    void aStopThatLandsBeforeTheWaitOnACallBeginsEndsTheWaitAtOnce() throws Exception {
        var held = new HeldCall();
        script.add(held);
        var agent = seedConversation("web").agent;
        var flag = new AtomicBoolean();
        try {
            var call = readCall();
            assertTrue(held.reached.await(30, TimeUnit.SECONDS), "test precondition: the call reached the model");
            TurnCancellation.cancel(flag);

            var waited = waitOnTheCall(call, flag, agent, null, Duration.ofSeconds(1));

            assertEquals(new Waited(false, List.of(STREAM_CANCELED)), waited);
            assertEquals("Stream canceled before it was read", Objects.requireNonNull(call.error()).getMessage(),
                    "the stop ended the call itself");
        } finally {
            held.release.countDown();
        }
    }

    @Test
    void aWaitOnACallThatAnswersWhileTheTurnIsLiveReportsTheAnswerAndLeavesNoStopActionOnTheTurnsFlag()
            throws Exception {
        var held = new HeldCall(reply("Answered."));
        script.add(held);
        var agent = seedConversation("web").agent;
        var flag = new AtomicBoolean();
        var registeredWhileParked = new AtomicBoolean();
        try {
            var call = readCall();
            assertTrue(held.reached.await(30, TimeUnit.SECONDS), "test precondition: the call reached the model");

            var waited = waitOnTheCall(call, flag, agent, () -> {
                registeredWhileParked.set(turnCancelActions().containsKey(flag));
                held.release.countDown();
            }, Duration.ofSeconds(30));

            assertEquals(new Waited(true, List.of()), waited);
            assertEquals("Answered.", call.content());
            assertTrue(registeredWhileParked.get(), "test precondition: the wait put its stop action on the flag");
            // A Telegram, Slack or WhatsApp conversation's flag outlives every call of every turn until a stop.
            assertFalse(turnCancelActions().containsKey(flag), "the wait took its stop action back");
        } finally {
            held.release.countDown();
        }
    }

    @Test
    void aStopWhileTheFallbacksRequestIsReshapedEndsTheWaitOnTheCallWithinASecondAndAsksNoFallback()
            throws Exception {
        script.add(status(500, "down"));
        var agent = seedConversation("web").agent;
        var flag = new AtomicBoolean();
        var reshaping = new CountDownLatch(1);
        var reshaped = new CountDownLatch(1);
        var failingOver = new AtomicReference<Thread>();
        // As a fallback with no audio does, awaiting a voice note's transcript before its request is sent.
        var fallback = new LlmProvider.Fallback(Objects.requireNonNull(ProviderRegistry.get(fallbackProvider)),
                FALLBACK_MODEL).sending(messages -> {
                    failingOver.set(Thread.currentThread());
                    reshaping.countDown();
                    awaitWithin(reshaped, Duration.ofSeconds(30));
                    return messages;
                });
        try {
            var call = readCall(fallback);
            assertTrue(reshaping.await(30, TimeUnit.SECONDS),
                    "test precondition: the primary failed and the fallback's request is being built");

            var waited = waitOnTheCall(call, flag, agent, () -> TurnCancellation.cancel(flag), Duration.ofSeconds(1));

            assertEquals(new Waited(false, List.of(STREAM_CANCELED)), waited);
            assertEquals("HTTP 500: {\"error\":{\"message\":\"down\"}}", Objects.requireNonNull(call.error()).getMessage(),
                    "the stop ended the call in the primary's failure");
        } finally {
            reshaped.countDown();
        }
        assertTrue(Objects.requireNonNull(failingOver.get()).join(Duration.ofSeconds(10)), "the failover gave up");
        assertEquals(List.of(MODEL), models(), "a call stopped while its fallback's request was built asks no fallback");
    }

    @Test
    void aStopWhileTheFallbacksRequestIsReshapedBehindTheOpenPrimaryEndsTheTurnsWaitWithinASecondInTheRefusal()
            throws Exception {
        LlmResilience.breakerFor(provider).trip();
        var agent = seedConversation("web").agent;
        var flag = new AtomicBoolean();
        var reshaping = new CountDownLatch(1);
        var reshaped = new CountDownLatch(1);
        var failingOver = new AtomicReference<Thread>();
        var call = new AtomicReference<StreamAccumulator>();
        var fallback = new LlmProvider.Fallback(Objects.requireNonNull(ProviderRegistry.get(fallbackProvider)),
                FALLBACK_MODEL).sending(messages -> {
                    failingOver.set(Thread.currentThread());
                    reshaping.countDown();
                    awaitWithin(reshaped, Duration.ofSeconds(30));
                    return messages;
                });
        try {
            var waited = madeAndWaitedOn(() -> {
                call.set(readCall(fallback));
                return call.get();
            }, flag, agent, _ -> {
                assertTrue(reshaping.await(30, TimeUnit.SECONDS),
                        "test precondition: the breaker turned the call away and the fallback's request is being built");
                TurnCancellation.cancel(flag);
            }, Duration.ofSeconds(1));

            assertEquals(new Waited(false, List.of(STREAM_CANCELED)), waited);
            assertEquals("Circuit breaker for " + provider + " was opened by the operator: not calling it until it is "
                    + "restored", Objects.requireNonNull(call.get().error()).getMessage(),
                    "the stop ended the call in the breaker's refusal");
        } finally {
            reshaped.countDown();
        }
        assertTrue(Objects.requireNonNull(failingOver.get()).join(Duration.ofSeconds(10)), "the failover gave up");
        assertEquals(List.of(), models(), "a call stopped while its fallback's request was built asks no provider");
    }

    @Test
    void aStopThatLandsAtTheErrorRepliesCommitEndsTheTurnStoppedWithItsReplyUnsaved() throws Exception {
        var convo = seedConversation("web");
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        script.add(exchange -> {
            reached.countDown();
            release.await(30, TimeUnit.SECONDS);
            status(400, "refused").respond(exchange);
        });
        var outcome = new AtomicReference<TurnOutcome>();
        var turn = Thread.ofPlatform().start(() -> outcome.set(runOnCallerThread(convo, "Hi", acquire(), new Tab(),
                false)));
        var stopped = new AtomicBoolean();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
            // Holding the queue's lock, the error reply's commit waits on it; the stop lands there.
            ConversationQueue.commitIfOwner(convo.id, ConversationQueue.currentGeneration(convo.id), null, () -> {
                release.countDown();
                awaitBlockedIn(turn, "commitIfOwner");
                stopped.set(ConversationQueue.stop(convo.id));
            });
            turn.join(60_000);
        } finally {
            release.countDown();
        }

        assertTrue(stopped.get(), "test precondition: the turn still held the conversation");
        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false),
                outcome.get());
        assertEquals(List.of("user: Hi", "assistant: " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
    }

    @Test
    void aChannelTurnStoppedWithNowhereToSendItsNoticeOwesItToItsCaller() throws Exception {
        var convo = seedConversation("telegram");
        var stop = new CompletableFuture<ConversationQueue.OperatorStop>();
        script.add(exchange -> {
            stop.complete(ConversationQueue.stopOperatorTurn(convo.id, "telegram"));
            LlmReplyFixture.send(exchange, reply("Too late."));
        });

        var outcome = runOnCallerThread(convo, "Hi", acquire(), new Tab(), false);

        assertEquals(ConversationQueue.OperatorStop.STOPPED, stop.get(30, TimeUnit.SECONDS));
        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, true), outcome);
    }

    @Test
    void aChannelTurnWhoseStopSentItsNoticeOwesNothingMore() throws Exception {
        var convo = seedConversation("telegram");
        var stop = new CompletableFuture<ConversationQueue.OperatorStop>();
        var notices = new CopyOnWriteArrayList<String>();
        var noticed = new CountDownLatch(1);
        script.add(exchange -> {
            stop.complete(ConversationQueue.stopOperatorTurn(convo.id, "telegram"));
            LlmReplyFixture.send(exchange, reply("Too late."));
        });

        var outcome = AgentRunner.runStreamingOnCallerThread(convo.agent, convo, "Hi", null, acquire(),
                new Tab().callbacks(), false, notice -> {
                    notices.add(notice);
                    noticed.countDown();
                    return true;
                });

        assertEquals(ConversationQueue.OperatorStop.STOPPED, stop.get(30, TimeUnit.SECONDS));
        // The stop sends its notice on a thread of its own, which can still be on its way once the stop returns.
        assertTrue(noticed.await(30, TimeUnit.SECONDS), "the stop sent its notice");
        assertEquals(List.of(AgentRunner.STOP_NOTICE), notices);
        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false), outcome);
    }

    @Test
    void aKillAtAToolRoundsCheckpointEndsTheTurnStoppedCarryingTheKill() {
        var convo = seedConversation("web");
        var runId = seedRunningRunIn(convo);
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        try {
            script.add(exchange -> {
                SubagentRegistry.requestStop(runId);
                LlmReplyFixture.send(exchange, toolCall());
            });
            var tab = new Tab();

            var outcome = runOnCallerThread(convo, ASK, acquire(), tab, false);

            var kill = assertInstanceOf(RunCancelledException.class, outcome.failure());
            assertEquals("Subagent run " + runId + " canceled by operator", kill.getMessage());
            assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), kill, false),
                    outcome);
            assertTrue(tab.cancelled.get(), "the turn's callbacks hear a stop, not an error");
            assertNull(tab.error.get());
            assertEquals(1, bodies.size());
            assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok"), rows(convo.id),
                    "no stop marker: the sync engine saves none for a kill, which no user may have asked for");
            assertFalse(ConversationQueue.isBusy(convo.id), "a killed turn releases the conversation");
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void aSkipAppendTurnOnABusyConversationQueuesItsMessageStillSkippingTheAppend() {
        script.add(json(reply("Not this.")));
        var convo = seedConversation("web");
        long generation = ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Ahead", "web", convo.peerId, convo.agent), new AtomicBoolean());

        var outcome = runOnCallerThread(convo, "", new TurnOwnership.Acquire(new AtomicBoolean(), true), new Tab(),
                false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.QUEUED, convo.id, QUEUED, false, List.of(), null, false),
                outcome);
        var drained = ConversationQueue.drain(convo.id, generation);
        assertEquals(1, drained.size());
        assertEquals("", drained.getFirst().text());
        assertTrue(drained.getFirst().skipUserAppend(), "its drain must not save an empty user row");
    }

    // --- an inline child's frames ---

    @Test
    void anInlineTurnsAnswerReachesItsParentsWatchersAsNoReplyDelta() {
        script.add(json(reply("Child done.")));
        var convo = seedConversation("web");
        long generation = ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage("Parent turn", "web", convo.peerId, convo.agent),
                new AtomicBoolean());
        var parent = TurnBroadcast.owning(convo.id, generation);
        try {
            var watched = framesWhile(convo.id,
                    () -> runOnCallerThread(convo, "Child task", new TurnOwnership.Inline(), new Tab(), false));

            assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Child done.", false, List.of(), null,
                    false), watched.outcome);
            assertEquals(List.of("status", "status"), watched.types(),
                    "the child's context and usage reach the parent's watchers, its answer, a tool result, does not");
            assertTrue(ConversationTurnStream.current(convo.id).claimFirstToken(),
                    "the parent's reply still begins its own bubble");
        } finally {
            parent.complete("Parent done.");
        }
    }

    // --- helpers ---

    /** A turn's outcome, with the frames its conversation's watchers were published while it ran. */
    private record Watched(TurnOutcome outcome, List<String> frames) {
        List<String> types() {
            return frames.stream().map(f -> JsonParser.parseString(f).getAsJsonObject().get("type").getAsString())
                    .toList();
        }

        /** Each frame carrying reply text, as its type and its text; a status frame's content is not reply text. */
        List<String> textFrames() {
            var text = new ArrayList<String>();
            for (var frame : frames) {
                var json = JsonParser.parseString(frame).getAsJsonObject();
                var content = json.get("content");
                var type = json.get("type").getAsString();
                if (!"status".equals(type) && content != null && content.isJsonPrimitive()) {
                    text.add(type + " " + content.getAsString());
                }
            }
            return text;
        }

        /** Each route status frame, as the provider and model it names, and whether it reports a failover. */
        List<String> routes() {
            var routes = new ArrayList<String>();
            for (var frame : frames) {
                var json = JsonParser.parseString(frame).getAsJsonObject();
                var content = json.get("content");
                if (!"status".equals(json.get("type").getAsString()) || content == null || !content.isJsonPrimitive()) {
                    continue;
                }
                var status = JsonParser.parseString(content.getAsString()).getAsJsonObject();
                if (!status.has("route")) continue;
                var route = status.getAsJsonObject("route");
                routes.add(route.get("provider").getAsString() + "/" + route.get("model").getAsString()
                        + (route.has("failover") && route.get("failover").getAsBoolean() ? " failover" : ""));
            }
            return routes;
        }
    }

    /**
     * {@code turn}'s outcome and the frames published while it ran, a view open on the conversation throughout, so an
     * unread call's deltas cannot be taken back (JF-678).
     */
    private static Watched framesWhile(Long conversationId, Supplier<TurnOutcome> turn) {
        var frames = new CopyOnWriteArrayList<String>();
        BiConsumer<Long, byte[]> observer = (id, frame) -> {
            if (conversationId.equals(id)) frames.add(new String(frame, StandardCharsets.UTF_8));
        };
        var midTurn = ConversationTurnStream.observeFramesForTest(observer);
        var terminal = ConversationTurnStream.observeTerminalFramesForTest(observer);
        var view = ConversationTurnStream.subscribe(conversationId, null, new ConversationTurnStreamTest.RecordingSink());
        try {
            return new Watched(turn.get(), List.copyOf(frames));
        } finally {
            view.run();
            midTurn.run();
            terminal.run();
        }
    }

    /** Records a turn's callbacks; {@link #ended} opens on its terminal. */
    static final class Tab {
        final List<String> tokens = new CopyOnWriteArrayList<>();
        final AtomicReference<String> completed = new AtomicReference<>();
        final AtomicReference<Exception> error = new AtomicReference<>();
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicReference<Thread> terminalThread = new AtomicReference<>();
        final CountDownLatch ended = new CountDownLatch(1);

        AgentRunner.StreamingCallbacks callbacks() {
            return new AgentRunner.StreamingCallbacks(
                    _ -> { }, tokens::add, _ -> { }, _ -> { }, _ -> { },
                    content -> {
                        completed.set(content);
                        end();
                    },
                    e -> {
                        error.set(e);
                        end();
                    },
                    () -> {
                        cancelled.set(true);
                        end();
                    });
        }

        private void end() {
            terminalThread.set(Thread.currentThread());
            ended.countDown();
        }
    }

    /** A model call that waits to answer until the test lets it, so a stop can land while the turn waits on it. */
    private static final class HeldCall implements Responder {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final String answer;

        HeldCall() {
            this(reply("Too late."));
        }

        /** Answering {@code answer} once released, such as a tool call that a turn its stop missed would act on. */
        HeldCall(String answer) {
            this.answer = answer;
        }

        @Override
        public void respond(HttpExchange exchange) throws Exception {
            reached.countDown();
            release.await(30, TimeUnit.SECONDS);
            LlmReplyFixture.send(exchange, answer);
        }
    }

    /** How a turn stopped while it waited on a model call ended, how long its wait outlived the stop, and its log. */
    private record StoppedWait(TurnOutcome outcome, Duration waitAfterStop, List<EventLogger.Captured> log) {}

    /** {@link #stoppedWhileWaiting}, stopped as the operator's Stop does. */
    private static StoppedWait stoppedWhileWaiting(Conversation convo, String message, TurnOwnership ownership,
                                                   boolean reader, HeldCall held, Tab tab) {
        return stoppedWhileWaiting(convo, message, ownership, reader, held, tab,
                () -> assertTrue(ConversationQueue.stop(convo.id), "test precondition: the turn held the conversation"));
    }

    /**
     * A turn on {@code convo}, run on a virtual thread as the agent-stream and agent-drain threads run one, ended by
     * {@code stop} once it waits on {@code held}; first asserts that the wait parks with no timeout (JDK-8373224).
     */
    private static StoppedWait stoppedWhileWaiting(Conversation convo, String message, TurnOwnership ownership,
                                                   boolean reader, HeldCall held, Tab tab, Runnable stop) {
        var outcome = new AtomicReference<TurnOutcome>();
        var stopped = new AtomicReference<StoppedWait>();
        try {
            EventLogger.captureMatchingForTest(e -> convo.agent.name.equals(e.agentId()), log -> {
                var turn = Thread.ofVirtual().start(
                        () -> outcome.set(runOnCallerThread(convo, message, ownership, tab, reader)));
                try {
                    assertTrue(held.reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the held call");
                    assertEquals(Thread.State.WAITING, parkedOnItsCall(turn),
                            "the turn's thread waits on its call with no timeout");
                    long stoppedAt = System.nanoTime();
                    stop.run();
                    var waited = untilItLeavesItsCall(turn, stoppedAt);
                    assertTrue(turn.join(Duration.ofSeconds(10)), "the stopped turn ends");
                    stopped.set(new StoppedWait(outcome.get(), waited, List.copyOf(log)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            });
        } finally {
            held.release.countDown();
        }
        return stopped.get();
    }

    /** The turn ended stopped, not failed, its wait on the call ending within a second of the stop, which it logged once. */
    private static void assertEndedOnItsStop(Conversation convo, StoppedWait stopped, Tab tab) {
        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, convo.id, "", false, List.of(), null, false),
                stopped.outcome());
        assertTrue(stopped.waitAfterStop().compareTo(Duration.ofSeconds(1)) < 0,
                "the stop ended the wait on the call after " + stopped.waitAfterStop().toMillis() + " ms");
        assertEquals(List.of(STREAM_CANCELED), messagesStartingWith(stopped.log(), STREAM_CANCELED));
        assertStoppedNotFailed(tab);
    }

    /** {@code thread}'s state once it is parked waiting on a model call. */
    private static Thread.State parkedOnItsCall(Thread thread) {
        var parked = new AtomicReference<Thread.State>();
        AwaitFixture.await().pollInterval(Duration.ofMillis(5)).untilAsserted(() -> {
            var state = thread.getState();
            assertTrue((state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) && onItsCall(thread)
                    && thread.getState() == state,
                    () -> "the turn never waited on its call: " + Arrays.toString(thread.getStackTrace()));
            parked.set(state);
        });
        return parked.get();
    }

    /** How long after {@code stoppedAt}, a {@link System#nanoTime} reading, {@code thread} stopped waiting on its call. */
    private static Duration untilItLeavesItsCall(Thread thread, long stoppedAt) {
        AwaitFixture.await().pollInterval(Duration.ofMillis(1)).atMost(Duration.ofSeconds(10)).untilAsserted(
                () -> assertFalse(onItsCall(thread), "the stop never ended the turn's wait on its call"));
        return Duration.ofNanos(System.nanoTime() - stoppedAt);
    }

    private static boolean onItsCall(Thread thread) {
        return Arrays.stream(thread.getStackTrace()).anyMatch(f -> f.getMethodName().equals("awaitCompletion")
                && f.getClassName().equals(StreamAccumulator.class.getName()));
    }

    /** The ownership a drain hands the turn of {@code text}, queued behind a turn that held {@code convo}. */
    private static TurnOwnership drained(Conversation convo, String text) {
        long generation = ConversationQueue.tryAcquireOwnership(convo.id,
                new ConversationQueue.QueuedMessage(text, convo.channelType, convo.peerId, convo.agent),
                new AtomicBoolean());
        return new TurnOwnership.Owned(generation, false, List.of(), null, null);
    }

    /** What the wait on a call returned, and the cancel lines it logged. */
    private record Waited(boolean live, List<String> cancelLines) {}

    /** A call on {@link #MODEL} as a read turn makes it, with no fallback. */
    private StreamAccumulator readCall() {
        return readCall(null);
    }

    /** A call on {@link #MODEL} as a read turn makes it, failing over to {@code fallback}. */
    private StreamAccumulator readCall(LlmProvider.@Nullable Fallback fallback) {
        return LlmProvider.chatStreamAccumulateWithFailover(Objects.requireNonNull(ProviderRegistry.get(provider)),
                fallback, MODEL, List.of(ChatMessage.user("Hi")), null, _ -> { }, _ -> { }, null, null, "web");
    }

    private static void awaitWithin(CountDownLatch latch, Duration within) {
        try {
            assertTrue(latch.await(within.toMillis(), TimeUnit.MILLISECONDS), "the test let it go on");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /** What a test does once the wait on a call has parked. */
    private interface WhileParked {
        void run() throws Exception;
    }

    /** What a test does once the thread that waits on a call has started. */
    private interface OnceStarted {
        void run(Thread waiting) throws Exception;
    }

    /**
     * {@code CancellationManager.awaitAccumulatorOrCancel}, package-private in agents, waiting on {@code call} on a
     * virtual thread. With {@code whileParked}, that runs once the thread parks on the call with no timeout, and the
     * wait must end within {@code within} of it; without, the wait must end within {@code within} of its start.
     */
    private static Waited waitOnTheCall(StreamAccumulator call, AtomicBoolean flag, Agent agent,
                                        @Nullable WhileParked whileParked, Duration within) throws Exception {
        return madeAndWaitedOn(() -> call, flag, agent, whileParked == null ? null : waiting -> {
            assertEquals(Thread.State.WAITING, parkedOnItsCall(waiting), "the wait parks on its call with no timeout");
            whileParked.run();
        }, within);
    }

    /**
     * {@code makeCall} and then {@link #waitOnTheCall}'s wait on the call it returns, on one virtual thread, as a turn's
     * thread makes its call and waits on it. With {@code onceStarted}, that runs given the thread, and the thread must
     * end within {@code within} of it; without, within {@code within} of its start.
     */
    private static Waited madeAndWaitedOn(Supplier<StreamAccumulator> makeCall, AtomicBoolean flag,
                                          Agent agent, @Nullable OnceStarted onceStarted, Duration within)
            throws Exception {
        var wait = CancellationManager.class.getDeclaredMethod("awaitAccumulatorOrCancel",
                StreamAccumulator.class, AtomicBoolean.class, Agent.class, String.class,
                AgentRunner.StreamingCallbacks.class);
        wait.setAccessible(true);
        var live = new AtomicReference<Boolean>();
        var failure = new AtomicReference<Throwable>();
        var cancelLines = new ArrayList<String>();
        EventLogger.captureMatchingForTest(e -> agent.name.equals(e.agentId()), log -> {
            var waiting = Thread.ofVirtual().start(() -> {
                try {
                    live.set((Boolean) wait.invoke(null, makeCall.get(), flag, agent, "web", new Tab().callbacks()));
                } catch (Throwable e) {
                    failure.set(e);
                }
            });
            try {
                if (onceStarted != null) onceStarted.run(waiting);
                assertTrue(waiting.join(within), "the wait ended within " + within);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            cancelLines.addAll(messagesStartingWith(log, STREAM_CANCELED));
        });
        if (failure.get() != null) throw new AssertionError(failure.get());
        return new Waited(live.get(), cancelLines);
    }

    /** {@code TurnCancellation}'s registered actions, by the flag they are registered on. */
    private static Map<?, ?> turnCancelActions() throws ReflectiveOperationException {
        var actions = TurnCancellation.class.getDeclaredField("ACTIONS");
        actions.setAccessible(true);
        return (Map<?, ?>) actions.get(null);
    }

    private List<String> models() {
        return bodies.stream().map(StreamingTurnEngineTest::model).toList();
    }

    /** An unread turn on {@code convo}, its conversation stopped while the turn waits on {@code held}. */
    private static TurnOutcome stoppedOnceHeld(Conversation convo, String message, Tab tab, HeldCall held) {
        return stoppedOnceHeld(convo, message, tab, held, Duration.ofSeconds(10));
    }

    /** {@link #stoppedOnceHeld}, the turn ending within {@code within} of its stop. */
    private static TurnOutcome stoppedOnceHeld(Conversation convo, String message, Tab tab, HeldCall held,
                                               Duration within) {
        try {
            return stoppedOnce(convo, message, tab, _ -> {
                try {
                    assertTrue(held.reached.await(30, TimeUnit.SECONDS),
                            "test precondition: the turn reached the held call");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }, within);
        } finally {
            held.release.countDown();
        }
    }

    /**
     * An unread turn on {@code convo}, run on a thread of its own, its conversation stopped once {@code reached} returns
     * for that thread; the turn must end within {@code within} of the stop.
     */
    private static TurnOutcome stoppedOnce(Conversation convo, String message, Tab tab, Consumer<Thread> reached,
                                           Duration within) {
        var outcome = new AtomicReference<TurnOutcome>();
        var turn = Thread.ofPlatform().start(() -> outcome.set(runOnCallerThread(convo, message, acquire(), tab,
                false)));
        reached.accept(turn);
        assertTrue(ConversationQueue.stop(convo.id), "test precondition: the turn held the conversation");
        try {
            assertTrue(turn.join(within), "the stop ends what the turn was waiting on");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
        return outcome.get();
    }

    /** Waits until {@code thread} is parked inside {@code method}, as a retry's backoff parks the turn's thread. */
    private static void awaitParkedIn(Thread thread, String method) {
        AwaitFixture.await().pollInterval(Duration.ofMillis(5)).untilAsserted(() -> assertTrue(
                thread.getState() == Thread.State.WAITING
                        && Arrays.stream(thread.getStackTrace()).anyMatch(f -> f.getMethodName().equals(method)),
                () -> "the turn never parked in %s: %s".formatted(method, Arrays.toString(thread.getStackTrace()))));
    }

    private static void assertStoppedNotFailed(Tab tab) {
        assertNull(tab.error.get(), "the turn's callbacks hear a stop, not an error");
        assertTrue(tab.cancelled.get());
    }

    /** {@link #rows} less the exchange {@link #seedExchange} put first. */
    private static List<String> rowsAfterTheSeededExchange(Long conversationId) {
        var all = rows(conversationId);
        return all.subList(2, all.size());
    }

    private static TurnOutcome runOnCallerThread(Conversation convo, String message, TurnOwnership ownership, Tab tab,
                                                 boolean reader) {
        return AgentRunner.runStreamingOnCallerThread(convo.agent, convo, message, null, ownership, tab.callbacks(),
                reader, null);
    }

    private static TurnOwnership acquire() {
        return new TurnOwnership.Acquire(new AtomicBoolean(), false);
    }

    /**
     * {@code turn}'s outcome with {@code convo} deleted, as the operator deletes one, once the turn has found it and
     * holds its queue, just before the turn saves its request.
     */
    private static TurnOutcome deletingBeforeTheSave(Conversation convo, Supplier<TurnOutcome> turn) {
        var deleted = new AtomicBoolean();
        var remove = AgentRunner.observeRequestSavesForTest(id -> {
            if (id.equals(convo.id) && deleted.compareAndSet(false, true)) {
                Tx.run(() -> ConversationService.deleteByIds(List.of(id)));
            }
        });
        TurnOutcome outcome;
        try {
            outcome = turn.get();
        } finally {
            remove.run();
        }
        assertTrue(deleted.get(), "test precondition: the turn found the conversation before it was deleted");
        return outcome;
    }

    /** {@code outcome} is the failure the turn reported, with every other field as given. */
    private static void assertFailed(TurnOutcome outcome, Long conversationId, String reply,
                                     Class<? extends Exception> failure, String message) {
        assertInstanceOf(failure, outcome.failure());
        assertEquals(message, outcome.failure().getMessage());
        assertEquals(new TurnOutcome(TurnOutcome.Status.FAILED, conversationId, reply, false, List.of(),
                outcome.failure(), false), outcome);
    }

    private static String missingProvider(String provider) {
        return ("No LLM provider configured: '%s' is not set up, and this agent has no configured fallback. "
                + "Add it in Settings, or give the agent another provider or a fallback.").formatted(provider);
    }

    /** Unset already in a fresh JVM, and every class that sets them deletes them again. */
    private static void noRouterModels() {
        for (var c : TaskClass.values()) ConfigService.delete(RouterPolicy.modelsKey(c));
    }

    private static void awaitBlockedIn(Thread thread, String method) {
        AwaitFixture.await().pollInterval(Duration.ofMillis(5)).untilAsserted(() -> {
            var stack = thread.getStackTrace();
            assertTrue(thread.getState() == Thread.State.BLOCKED && stack.length > 0
                    && stack[0].getMethodName().equals(method),
                    () -> "the turn never waited in %s: %s".formatted(method, Arrays.toString(thread.getStackTrace())));
        });
    }

    private void register(String name, String model) {
        ConfigService.set("provider." + name + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
        ConfigService.set("provider." + name + ".models",
                "[{\"id\":\"" + model + "\",\"name\":\"Engine\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(name) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(name), "test precondition: the stub provider must register");
    }

    private Conversation seedConversation(String channelType) {
        return seedConversation(channelType, provider);
    }

    private Conversation seedConversation(String channelType, String agentProvider) {
        return seedConversation(channelType, agentProvider, MODEL);
    }

    private Conversation seedConversation(String channelType, String agentProvider, String agentModel) {
        var peer = channelType + "-jf203-" + UUID.randomUUID();
        var convo = Tx.run(() -> {
            var agent = AgentService.create("jf203-" + UUID.randomUUID().toString().substring(0, 8), agentProvider,
                    agentModel, null, null, false);
            return ConversationService.create(agent, channelType, peer);
        });
        conversations.add(convo.id);
        return convo;
    }

    /** A web conversation no row holds, as one deleted while a message for it waited; an id no sequence reaches. */
    private Conversation missingConversation() {
        var seeded = seedConversation("web");
        var missing = new Conversation();
        missing.id = Long.MAX_VALUE - seeded.id;
        missing.agent = seeded.agent;
        missing.channelType = seeded.channelType;
        missing.peerId = seeded.peerId;
        conversations.add(missing.id);
        return missing;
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

    /** A running subagent run whose child turn runs in {@code child}, as a session-mode child's does. */
    private Long seedRunningRunIn(Conversation child) {
        return Tx.run(() -> {
            Conversation childConversation = Conversation.findById(child.id);
            Agent childAgent = Agent.findById(child.agent.id);
            var parentAgent = AgentService.create(provider + "-parent-" + UUID.randomUUID().toString().substring(0, 6),
                    provider, MODEL, null, null, false);
            var run = new SubagentRun();
            run.parentAgent = parentAgent;
            run.childAgent = childAgent;
            run.parentConversation = ConversationService.create(parentAgent, "web", "jf203-parent-" + UUID.randomUUID());
            run.childConversation = childConversation;
            run.status = SubagentRun.Status.RUNNING;
            run.save();
            return run.id;
        });
    }

    /** Every task class routed to {@code providerName}'s {@code model}, whichever class the router picks. */
    private static void routeEveryClassTo(String providerName, String model) {
        for (var c : TaskClass.values()) {
            ConfigService.set(RouterPolicy.modelsKey(c),
                    "[{\"provider\":\"%s\",\"model\":\"%s\"}]".formatted(providerName, model));
        }
    }

    /** {@link #routeEveryClassTo(String, String)}, with {@code nextProvider}'s {@code nextModel} next-best. */
    private static void routeEveryClassTo(String providerName, String model, String nextProvider, String nextModel) {
        for (var c : TaskClass.values()) {
            ConfigService.set(RouterPolicy.modelsKey(c),
                    "[{\"provider\":\"%s\",\"model\":\"%s\"},{\"provider\":\"%s\",\"model\":\"%s\"}]"
                            .formatted(providerName, model, nextProvider, nextModel));
        }
    }

    private static void seedExchange(Conversation convo, String question, String answer) {
        Tx.run(() -> {
            Conversation managed = Conversation.findById(convo.id);
            for (var row : List.of(List.of("user", question), List.of("assistant", answer))) {
                var message = new Message();
                message.conversation = managed;
                message.role = row.getFirst();
                message.content = row.get(1);
                message.save();
            }
        });
    }

    private static Long seedPending(Conversation convo, String text) {
        return Tx.run(() -> {
            var row = new PendingInbound();
            row.conversation = Conversation.findById(convo.id);
            row.agent = Agent.findById(convo.agent.id);
            row.channelType = convo.channelType;
            row.peerId = convo.peerId;
            row.text = text;
            row.save();
            return row.id;
        });
    }

    /** The conversation's rows in order, each as its role and content. */
    private static List<String> rows(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            return messages.stream().map(m -> m.role + ": " + (m.content == null ? "" : m.content)).toList();
        });
    }

    private static List<Long> subagentRunIds(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            return messages.stream().map(m -> m.subagentRunId).toList();
        });
    }

    private static Message lastRow(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id DESC", conversationId).fetch(1);
            return messages.getFirst();
        });
    }

    private static String assembling(Conversation convo) {
        return "Streaming: assembling prompt for conversation id: " + convo.id;
    }

    private static List<String> messagesStartingWith(List<EventLogger.Captured> events, String prefix) {
        return events.stream().map(EventLogger.Captured::message).filter(m -> m.startsWith(prefix)).toList();
    }

    /** What the synthesis retries logged, past the line that started them. */
    private static List<String> synthesisRetryLog(List<EventLogger.Captured> events) {
        return events.stream().map(EventLogger.Captured::message)
                .filter(m -> m.startsWith("Synthesis retry") || m.startsWith("Not asking fallback")
                        || m.startsWith("Retrying the synthesis") || m.startsWith("No synthesis retry")
                        || m.startsWith("Every synthesis retry"))
                .toList();
    }

    private static String model(String body) {
        return JsonParser.parseString(body).getAsJsonObject().get("model").getAsString();
    }

    /** The text of each user message a request sent, in order. */
    private static List<String> userTexts(String body) {
        var texts = new ArrayList<String>();
        for (var element : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages")) {
            var message = element.getAsJsonObject();
            var content = message.get("content");
            if ("user".equals(message.get("role").getAsString())) {
                texts.add(content.isJsonPrimitive() ? content.getAsString() : content.toString());
            }
        }
        return texts;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(60, TimeUnit.SECONDS), "the turn must reach a terminal callback");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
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
        return brokenAfter("content", delta);
    }

    /** {@link #brokenAfter(String)}, the delta thinking rather than visible text. */
    private static Responder brokenAfterThinking(String delta) {
        return brokenAfter("reasoning_content", delta);
    }

    private static Responder brokenAfter(String field, String delta) {
        return exchange -> {
            var chunk = deltaChunk(field, delta);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, chunk.length + 1024L);
            var out = exchange.getResponseBody();
            out.write(chunk);
            out.flush();
            exchange.close();
        };
    }

    private static byte[] deltaChunk(String field, String delta) {
        return ("data: {\"choices\":[{\"index\":0,\"delta\":{\"" + field + "\":\"" + delta + "\"}}]}\n\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** A streamed reply that sends {@code delta} and then goes quiet, holding its connection until released. */
    private static final class StalledAfter implements Responder {
        final CountDownLatch release = new CountDownLatch(1);
        private final String delta;

        StalledAfter(String delta) {
            this.delta = delta;
        }

        @Override
        public void respond(HttpExchange exchange) throws Exception {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var out = exchange.getResponseBody();
            out.write(deltaChunk("content", delta));
            out.flush();
            release.await(60, TimeUnit.SECONDS);
            exchange.close();
        }
    }

    private static Responder contextLengthRefusal() {
        return exchange -> {
            var bytes = CONTEXT_LENGTH_BODY.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(400, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        };
    }

    private static Responder quotaExhausted() {
        return exchange -> {
            var bytes = QUOTA_BODY.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(429, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        };
    }

    private static String reply(String content) {
        return reply(content, "stop");
    }

    private static String reply(String content, String finishReason) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"%s"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content, finishReason);
    }

    /** A finished reply that thought and wrote nothing. */
    private static String thoughtOnly(String reasoning) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","reasoning_content":"%s"},
                "finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(reasoning);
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
