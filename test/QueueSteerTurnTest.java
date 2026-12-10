import agents.AgentRunner;
import agents.CurrentTimeInjector;
import agents.QueueDrainOrchestrator;
import agents.ToolRegistry;
import agents.TurnBroadcast;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.Message;
import models.PendingInbound;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationQueue.SteerForm;
import services.ConversationService;
import services.ConversationTurnStream;
import services.InterruptedRequests;
import services.Tx;
import utils.CircuitBreakers;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * JF-205: a request the operator steers into a running turn joins it after the tool round under way, as the last user
 * message of the turn's next model call, saved between that round's rows and the reply; steered during the turn's last
 * model call, it stays in line and runs as its own turn. Driven end to end against a stub provider, on the streaming
 * engine a Chat turn runs on and on the sync engine.
 */
class QueueSteerTurnTest extends UnitTest {

    private static final String MODEL = "steer-model";
    private static final String NOOP = "jf205_noop";
    private static final String FETCH = "jf205_fetch";
    /** Over the 4,000-character floor at which ToolResultPruner stubs an earlier result. */
    private static final String FETCHED = "r".repeat(5_000);
    private static final String TASK = "Check the three configs, then summarise them.";
    private static final String STEERED = "Only the staging config, skip production.";
    private static final String FRAMED = "The operator asked this while you were working. Answer it, then carry on with "
            + "the task you were doing from where you left off, without restarting, changing or dropping it.\n\n"
            + "Question: " + STEERED;

    private static final String SECOND = "Which test runner does it use?";
    private static final String SECOND_FRAMED = "The operator asked this while you were working. Answer it, then carry "
            + "on with the task you were doing from where you left off, without restarting, changing or dropping it."
            + "\n\nQuestion: " + SECOND;
    private static final String ROUND_CAP_KEY = "chat.maxToolRounds";
    private static final String CLOSING_NUDGE = "You have used every tool round this turn allows, so no more tools can "
            + "run. Tell me what you did, what is left to do, and anything I need to decide. Write it as markdown.";
    private static final String ROUND_CAP_NOTE = "\n\n*[This turn stopped at the tool-round limit.]*";

    private interface Responder {
        void respond(HttpExchange exchange) throws Exception;
    }

    private final List<Responder> script = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<Long> conversations = new CopyOnWriteArrayList<>();
    private HttpServer llmServer;
    private ExecutorService serverThreads;
    private String provider;

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.publishForTest(List.of(noopTool(), fetchTool()));
        provider = "jf205-" + UUID.randomUUID().toString().substring(0, 8);
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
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
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"Steer\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
    }

    @AfterEach
    void tearDown() {
        try {
            if (llmServer != null) llmServer.stop(0);
            if (serverThreads != null) serverThreads.shutdownNow();
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + provider + suffix);
            }
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
            ProviderRegistry.refresh();
            conversations.forEach(ConversationQueue::forgetForTest);
        } finally {
            ToolRegistryFixture.release();
        }
    }

    // --- streaming, the engine every Chat turn runs on ---

    @Test
    void aRedirectSteeredDuringTheFirstRoundIsTheSecondCallsLastMessageAndSavedBeforeTheReply() throws Exception {
        var convo = seedConversation();
        var release = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        script.addAll(List.of(heldThen(reached, release, toolCall()), json(reply("Staging only, then."))));
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(convo.id, null, sink);
        try {
            startDrained(convo, TASK, STEERED);
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
            assertEquals(ConversationQueue.SteerResult.MARKED, steer(convo, SteerForm.REDIRECT));
            int clears = ConversationQueue.snapshot(convo.id, "web").clears();
            var heard = BusyAnnouncements.heardWhile(convo.id, () -> {
                release.countDown();
                awaitIdleUnchecked(convo, 5);
            });

            assertEquals(List.of(BusyAnnouncements.busy(convo.id, true), BusyAnnouncements.busy(convo.id, false)),
                    heard, "every tab reads the line the take left, then the end of the turn");
            assertEquals(clears + 1, ConversationQueue.snapshot(convo.id, "web").clears(),
                    "a tab stops holding the steered request as about to be sent");
            assertEquals(List.of(STEERED, TASK), ConversationQueue.snapshot(convo.id, "web").answered().stream()
                    .map(ConversationQueue.AnsweredView::text).toList(), "both are answered by the turn's reply");

            assertEquals(2, bodies.size(), "the steer made no model call of its own");
            assertEquals(userMessage(STEERED), lastMessage(bodies.get(1)));
            assertEquals(List.of("user: " + TASK, "assistant: ", "tool: ok", "user: " + STEERED,
                    "assistant: Staging only, then."), rows(convo.id));
            assertEquals(List.of("null", "null", "null", "steer_redirect {\"text\":\"" + STEERED + "\"}", "null"),
                    kinds(convo.id));
            assertEquals(List.of(), pendingTexts(convo), "the stored row went with the USER row");
            assertEquals(List.of(), ConversationQueue.snapshot(convo.id, "web").pending());
            var frames = sink.awaitUntil(all -> all.stream().anyMatch(e -> e.data().contains("\"complete\"")),
                    "heard the turn end");
            assertEquals(1, frames.stream().filter(e -> e.data().contains("{\\\"steered\\\":1}")).count(),
                    "every tab watching the turn is told to read the steered row");
        } finally {
            release.countDown();
            unsubscribe.run();
        }
    }

    @Test
    void aRedirectSteeredIntoATurnADirectSendStartedJoinsItsSecondCall() throws Exception {
        var convo = seedConversation();
        var release = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        script.addAll(List.of(heldThen(reached, release, toolCall()), json(reply("Staging only, then."))));
        // A Chat send to a free conversation: the turn takes the queue on its own flag rather than a drain's.
        AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, TASK, new AtomicBoolean(false),
                noCallbacks(), null);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
            queue(convo, STEERED);
            assertEquals(ConversationQueue.SteerResult.MARKED, steer(convo, SteerForm.REDIRECT));
        } finally {
            release.countDown();
        }
        awaitIdle(convo, 5);

        assertEquals(2, bodies.size(), "the steer made no model call of its own");
        assertEquals(userMessage(STEERED), lastMessage(bodies.get(1)));
        assertEquals(List.of("user: " + TASK, "assistant: ", "tool: ok", "user: " + STEERED,
                "assistant: Staging only, then."), rows(convo.id));
        assertEquals(List.of("null", "null", "null", "steer_redirect {\"text\":\"" + STEERED + "\"}", "null"),
                kinds(convo.id));
        assertEquals(List.of(), ConversationQueue.snapshot(convo.id, "web").pending());
    }

    @Test
    void aRedirectSteeredIntoATurnStreamingToItsRequestJoinsItsSecondCallAndTellsThatRequestToReadIt()
            throws Exception {
        var convo = seedConversation();
        var release = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        script.addAll(List.of(heldThen(reached, release, toolCall()), json(reply("Staging only, then."))));
        var requestFrames = new CopyOnWriteArrayList<String>();
        // POST /api/chat/stream: the turn also streams to the request that sent it.
        AgentRunner.runStreamingToTab(convo.agent, convo.id, convo.peerId, TASK, new AtomicBoolean(false),
                noCallbacks(), new TurnBroadcast.Tab(frame -> requestFrames.add(new String(frame, StandardCharsets.UTF_8))),
                null, null);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
            queue(convo, STEERED);
            assertEquals(ConversationQueue.SteerResult.MARKED, steer(convo, SteerForm.REDIRECT));
        } finally {
            release.countDown();
        }
        awaitIdle(convo, 5);

        assertEquals(2, bodies.size(), "the steer made no model call of its own");
        assertEquals(userMessage(STEERED), lastMessage(bodies.get(1)));
        assertEquals(List.of("user: " + TASK, "assistant: ", "tool: ok", "user: " + STEERED,
                "assistant: Staging only, then."), rows(convo.id));
        assertEquals("steer_redirect {\"text\":\"" + STEERED + "\"}", kinds(convo.id).get(3));
        assertEquals(List.of(), ConversationQueue.snapshot(convo.id, "web").pending());
        assertEquals(1, requestFrames.stream().filter(f -> f.contains("{\\\"steered\\\":1}")).count(),
                "the request's own stream is told to read the steered row");
    }

    @Test
    void anAskSteeredDuringTheFirstRoundReachesTheModelFramedAndIsSavedFramedWithTheOperatorsWords()
            throws Exception {
        var convo = seedConversation();
        var release = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        script.addAll(List.of(heldThen(reached, release, toolCall()), json(reply("Staging is fine. Carrying on."))));
        startDrained(convo, TASK, STEERED);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
            assertEquals(ConversationQueue.SteerResult.MARKED, steer(convo, SteerForm.ASK));
        } finally {
            release.countDown();
        }
        awaitIdle(convo, 5);

        assertEquals(2, bodies.size());
        assertEquals(userMessage(FRAMED), lastMessage(bodies.get(1)));
        assertEquals(List.of("user: " + TASK, "assistant: ", "tool: ok", "user: " + FRAMED,
                "assistant: Staging is fine. Carrying on."), rows(convo.id));
        assertEquals("steer_ask {\"text\":\"" + STEERED + "\"}", kinds(convo.id).get(3));
    }

    @Test
    void twoRequestsSteeredBeforeOneBoundaryJoinTheNextCallInLineOrderAndAreAnsweredTogether() throws Exception {
        var convo = seedConversation();
        var release = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        script.addAll(List.of(heldThen(reached, release, toolCall()), json(reply("Staging only; bats."))));
        startDrained(convo, TASK, STEERED, SECOND);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
            assertEquals(ConversationQueue.SteerResult.MARKED, steer(convo, 0, SteerForm.REDIRECT));
            assertEquals(ConversationQueue.SteerResult.MARKED, steer(convo, 1, SteerForm.ASK));
        } finally {
            release.countDown();
        }
        awaitIdle(convo, 6);

        assertEquals(2, bodies.size(), "the steers made no model call of their own");
        var sent = messagesOf(bodies.get(1));
        assertEquals(List.of(userMessage(STEERED), userMessage(SECOND_FRAMED)),
                List.of(sent.get(sent.size() - 2).toString(), sent.get(sent.size() - 1).toString()));
        assertEquals(List.of("user: " + TASK, "assistant: ", "tool: ok", "user: " + STEERED,
                "user: " + SECOND_FRAMED, "assistant: Staging only; bats."), rows(convo.id));
        assertEquals(List.of("null", "null", "null", "steer_redirect {\"text\":\"" + STEERED + "\"}",
                "steer_ask {\"text\":\"" + SECOND + "\"}", "null"), kinds(convo.id));
        assertEquals(List.of(SECOND, STEERED, TASK), ConversationQueue.snapshot(convo.id, "web").answered().stream()
                .map(ConversationQueue.AnsweredView::text).toList(), "all three are answered by the turn's reply");
        assertEquals(List.of(), ConversationQueue.snapshot(convo.id, "web").pending());
    }

    @Test
    void aRequestSteeredDuringTheCallThatReachedTheRoundCapJoinsTheClosingCall() throws Exception {
        var convo = seedConversation();
        var release = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        script.addAll(List.of(json(toolCall()), heldThen(reached, release, toolCall()), json(reply("Staging only."))));
        withRoundCap(1, () -> {
            startDrained(convo, TASK, STEERED);
            try {
                assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached its capped call");
                assertEquals(ConversationQueue.SteerResult.MARKED, steer(convo, SteerForm.REDIRECT));
            } finally {
                release.countDown();
            }
            awaitIdle(convo, 5);
        });

        assertEquals(3, bodies.size(), "the closing call took it; no turn of its own ran");
        var sent = messagesOf(bodies.get(2));
        assertEquals(List.of(userMessage(STEERED), userMessage(CLOSING_NUDGE)),
                List.of(sent.get(sent.size() - 2).toString(), sent.get(sent.size() - 1).toString()));
        assertEquals(List.of("user: " + TASK, "assistant: ", "tool: ok", "user: " + STEERED,
                "assistant: Staging only." + ROUND_CAP_NOTE), rows(convo.id));
        assertEquals(List.of(), ConversationQueue.snapshot(convo.id, "web").pending());
    }

    @Test
    void aRequestSteeredDuringTheTurnsLastModelCallStaysInLineAndRunsAsItsOwnTurn() throws Exception {
        var convo = seedConversation();
        var release = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        script.addAll(List.of(heldThen(reached, release, reply("All three summarised.")),
                json(reply("Staging only, noted."))));
        startDrained(convo, TASK, STEERED);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
            assertEquals(ConversationQueue.SteerResult.MARKED, steer(convo, SteerForm.ASK));
        } finally {
            release.countDown();
        }
        awaitIdle(convo, 4);

        assertEquals(2, bodies.size());
        assertEquals(STEERED, newestUserLine(bodies.get(1)), "its own turn sends it as written");
        assertEquals(List.of("user: " + TASK, "assistant: All three summarised.", "user: " + STEERED,
                "assistant: Staging only, noted."), rows(convo.id));
        assertEquals(List.of("null", "null", "null", "null"), kinds(convo.id));
    }

    @Test
    void aSteerJoiningALaterRoundLeavesTheTurnsLongRequestAndEarlierResultsWholeInTheNextCall() throws Exception {
        var convo = seedConversation();
        // Over the 40,000 characters past which an earlier turn's message is shortened on this 100,000-token window.
        var longTask = "Summarise the notes below. " + "n".repeat(45_000);
        var release = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        script.addAll(List.of(json(fetches(1)), json(fetches(2)), heldThen(reached, release, fetches(3)),
                json(reply("Summarised."))));
        startDrained(convo, longTask, STEERED);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached its third call");
            assertEquals(ConversationQueue.SteerResult.MARKED, steer(convo, SteerForm.REDIRECT));
        } finally {
            release.countDown();
        }
        // The request, a call row and a result row for each of the 12 fetches, the steered row and the reply.
        awaitIdle(convo, 1 + 12 * 2 + 1 + 1);

        assertEquals(4, bodies.size());
        var sent = messagesOf(bodies.get(3));
        assertEquals(List.of(longTask, STEERED), userTexts(sent), "the turn's request goes whole beside the steer");
        assertEquals(Collections.nCopies(12, FETCHED), toolTexts(sent),
                "no result of the turn's own rounds is stubbed");
    }

    @Test
    void aSteeredRequestPausedBeforeTheBoundaryStaysOutOfTheTurnAndWaitsPaused() throws Exception {
        var convo = seedConversation();
        var release = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        script.addAll(List.of(heldThen(reached, release, toolCall()), json(reply("All three summarised."))));
        startDrained(convo, TASK, STEERED);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
            assertEquals(ConversationQueue.SteerResult.MARKED, steer(convo, SteerForm.ASK));
            long item = ConversationQueue.snapshot(convo.id, "web").pending().getFirst().id();
            assertEquals(ConversationQueue.ItemChange.DONE, ConversationQueue.setPaused(convo.id, item, true));
        } finally {
            release.countDown();
        }
        awaitIdle(convo, 4);

        assertEquals(2, bodies.size());
        assertEquals("tool", JsonParser.parseString(lastMessage(bodies.get(1))).getAsJsonObject().get("role")
                .getAsString());
        assertEquals(List.of("user: " + TASK, "assistant: ", "tool: ok", "assistant: All three summarised."),
                rows(convo.id));
        var waiting = ConversationQueue.snapshot(convo.id, "web").pending();
        assertEquals(List.of(STEERED + " paused=true steer=null"), waiting.stream()
                .map(p -> p.text() + " paused=" + p.paused() + " steer=" + p.steer()).toList());
    }

    @Test
    void aStopAfterASteerJoinedListsTheSteeredRequestAsInterruptedBesideTheTurnsOwn() throws Exception {
        var convo = seedConversation();
        var release = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        var secondRelease = new CountDownLatch(1);
        var secondReached = new CountDownLatch(1);
        script.addAll(List.of(heldThen(reached, release, toolCall()),
                heldThen(secondReached, secondRelease, reply("Never shown."))));
        startDrained(convo, TASK, STEERED);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
            assertEquals(ConversationQueue.SteerResult.MARKED, steer(convo, SteerForm.REDIRECT));
            release.countDown();
            assertTrue(secondReached.await(30, TimeUnit.SECONDS), "test precondition: the steer joined the next call");

            assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(convo.id, "web"));
        } finally {
            release.countDown();
            secondRelease.countDown();
        }
        await(() -> !ConversationQueue.isBusy(convo.id), "the conversation is free");

        assertEquals(List.of(STEERED, TASK), InterruptedRequests.list(convo.id).stream()
                .map(InterruptedRequests.View::text).toList(), "either can be queued again");
        assertEquals(List.of(), ConversationQueue.snapshot(convo.id, "web").answered());
    }

    @Test
    void aTurnWithNothingSteeredSendsItsToolResultLastAndTheRequestRunsAfterIt() throws Exception {
        var convo = seedConversation();
        script.addAll(List.of(json(toolCall()), json(reply("Done.")), json(reply("Staging only, noted."))));
        startDrained(convo, TASK, STEERED);
        awaitIdle(convo, 6);

        assertEquals(3, bodies.size());
        assertEquals("tool", JsonParser.parseString(lastMessage(bodies.get(1))).getAsJsonObject().get("role")
                .getAsString());
        assertEquals(List.of("user: " + TASK, "assistant: ", "tool: ok", "assistant: Done.", "user: " + STEERED,
                "assistant: Staging only, noted."), rows(convo.id));
    }

    // --- sync, the engine a channel's webhook and an ACP child run take ---

    @Test
    void aSyncTurnTakesARequestSteeredDuringItsFirstRoundBeforeItsNextCall() throws Exception {
        var convo = seedConversation();
        var release = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        script.addAll(List.of(heldThen(reached, release, toolCall()), json(reply("Staging only, then."))));
        var turn = Thread.ofVirtual().start(() -> AgentRunner.run(convo.agent, convo, TASK));
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
            assertFalse(ConversationQueue.tryAcquire(convo.id, new ConversationQueue.QueuedMessage(STEERED, "web",
                    convo.peerId, convo.agent)), "test precondition: the request queued behind the turn");
            assertEquals(ConversationQueue.SteerResult.MARKED, steer(convo, SteerForm.REDIRECT));
        } finally {
            release.countDown();
        }
        turn.join(TimeUnit.SECONDS.toMillis(30));
        awaitIdle(convo, 5);

        assertEquals(2, bodies.size());
        assertEquals(userMessage(STEERED), lastMessage(bodies.get(1)));
        assertEquals(List.of("user: " + TASK, "assistant: ", "tool: ok", "user: " + STEERED,
                "assistant: Staging only, then."), rows(convo.id));
        assertEquals("steer_redirect {\"text\":\"" + STEERED + "\"}", kinds(convo.id).get(3));
    }

    @Test
    void aSyncTurnTellsTheTabsWatchingItToReadTheSteeredRow() throws Exception {
        var convo = seedConversation();
        var release = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        script.addAll(List.of(heldThen(reached, release, toolCall()), json(reply("Staging only, then."))));
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(convo.id, null, sink);
        try {
            var turn = Thread.ofVirtual().start(() -> AgentRunner.run(convo.agent, convo, TASK));
            try {
                assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
                assertFalse(ConversationQueue.tryAcquire(convo.id, new ConversationQueue.QueuedMessage(STEERED, "web",
                        convo.peerId, convo.agent)), "test precondition: the request queued behind the turn");
                assertEquals(ConversationQueue.SteerResult.MARKED, steer(convo, SteerForm.REDIRECT));
            } finally {
                release.countDown();
            }
            turn.join(TimeUnit.SECONDS.toMillis(30));
            awaitIdle(convo, 5);

            var frames = sink.awaitUntil(all -> all.stream().anyMatch(e -> e.data().contains("\"complete\"")),
                    "heard the turn end");
            assertEquals(1, frames.stream().filter(e -> e.data().contains("{\\\"steered\\\":1}")).count(),
                    "every tab watching the turn is told to read the steered row");
        } finally {
            release.countDown();
            unsubscribe.run();
        }
    }

    // --- helpers ---

    /** Runs {@code first} as the turn a queue drain hands on, with {@code waiting} queued behind it in order. */
    private static void startDrained(Conversation convo, String first, String... waiting) {
        long held = ConversationQueue.tryAcquireOwnership(convo.id, new ConversationQueue.QueuedMessage("held",
                convo.channelType, convo.peerId, convo.agent), null);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, held, "test precondition: the conversation was free");
        queue(convo, first);
        for (var text : waiting) queue(convo, text);
        var handed = ConversationQueue.drain(convo.id, held);
        assertEquals(List.of(first), handed.stream().map(ConversationQueue.QueuedMessage::text).toList());
        QueueDrainOrchestrator.runOwned(convo.id, held, handed);
    }

    private static void queue(Conversation convo, String text) {
        assertFalse(ConversationQueue.tryAcquire(convo.id, new ConversationQueue.QueuedMessage(text,
                convo.channelType, convo.peerId, convo.agent)), "test precondition: the message queued");
    }

    /** Steers the first request waiting into the turn the Queue panel shows running. */
    private static ConversationQueue.SteerResult steer(Conversation convo, SteerForm form) {
        return steer(convo, 0, form);
    }

    /** Steers the request at {@code index} in the line into the turn the Queue panel shows running. */
    private static ConversationQueue.SteerResult steer(Conversation convo, int index, SteerForm form) {
        var snapshot = ConversationQueue.snapshot(convo.id, "web");
        assertNotNull(snapshot.running(), "test precondition: a turn runs");
        return ConversationQueue.steer(convo.id, snapshot.pending().get(index).id(), form, snapshot.running().turn());
    }

    private interface Body {
        void run() throws Exception;
    }

    /** Runs {@code body} with {@code chat.maxToolRounds} at {@code rounds}, then puts the key back as it was. */
    private static void withRoundCap(int rounds, Body body) throws Exception {
        var prior = ConfigService.get(ROUND_CAP_KEY);
        ConfigService.set(ROUND_CAP_KEY, String.valueOf(rounds));
        try {
            body.run();
        } finally {
            if (prior == null) ConfigService.delete(ROUND_CAP_KEY);
            else ConfigService.set(ROUND_CAP_KEY, prior);
        }
    }

    private static AgentRunner.StreamingCallbacks noCallbacks() {
        return new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                _ -> { }, () -> { });
    }

    private static String userMessage(String content) {
        var message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", content);
        return message.toString();
    }

    /** The last message a request to the model carried, as JSON. */
    private static String lastMessage(String body) {
        var messages = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
        return messages.get(messages.size() - 1).toString();
    }

    /** The newest user message a request carries, the clock line a turn's first call adds aside. */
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

    private static void awaitIdleUnchecked(Conversation convo, int rows) {
        try {
            awaitIdle(convo, rows);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static JsonArray messagesOf(String body) {
        return JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
    }

    /** The user messages a request carries, the clock line a turn's first call adds aside. */
    private static List<String> userTexts(JsonArray messages) {
        var texts = new ArrayList<String>();
        for (var element : messages) {
            var message = element.getAsJsonObject();
            if (!"user".equals(message.get("role").getAsString())) continue;
            var content = message.get("content").getAsString();
            if (!content.contains(CurrentTimeInjector.HEADING)) texts.add(content);
        }
        return texts;
    }

    private static List<String> toolTexts(JsonArray messages) {
        var texts = new ArrayList<String>();
        for (var element : messages) {
            var message = element.getAsJsonObject();
            if ("tool".equals(message.get("role").getAsString())) texts.add(message.get("content").getAsString());
        }
        return texts;
    }

    private static void awaitIdle(Conversation convo, int rows) throws InterruptedException {
        await(() -> !ConversationQueue.isBusy(convo.id) && rows(convo.id).size() == rows,
                "the conversation is free with " + rows + " rows");
    }

    private static void await(BooleanSupplier done, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(20);
        assertTrue(done.getAsBoolean(), "never " + what);
    }

    private static List<String> rows(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            var rendered = new ArrayList<String>();
            for (var m : messages) rendered.add(m.role + ": " + (m.content == null ? "" : m.content));
            return rendered;
        });
    }

    /** Each row's kind and metadata, "null" for a row with no kind. */
    private static List<String> kinds(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            var kinds = new ArrayList<String>();
            for (var m : messages) kinds.add(m.messageKind == null ? "null" : m.messageKind + " " + m.metadata);
            return kinds;
        });
    }

    private static List<String> pendingTexts(Conversation convo) {
        return Tx.run(() -> {
            List<PendingInbound> pending = PendingInbound.find("conversation.id = ?1 ORDER BY id", convo.id).fetch();
            return pending.stream().map(p -> p.text).toList();
        });
    }

    private Conversation seedConversation() {
        var peer = "jf205-" + UUID.randomUUID();
        var convo = Tx.run(() -> {
            var agent = AgentService.create("jf205-" + UUID.randomUUID().toString().substring(0, 8), provider,
                    MODEL, null, null, false);
            return ConversationService.create(agent, "web", peer);
        });
        conversations.add(convo.id);
        return convo;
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

    private static ToolRegistry.Tool fetchTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return FETCH; }
            @Override public String description() { return "Returns a long page, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) { return FETCHED; }
        };
    }

    /** A completion calling {@link #FETCH} four times, with ids of its own round. */
    private static String fetches(int round) {
        var calls = new ArrayList<String>();
        for (int k = 1; k <= 4; k++) {
            calls.add("{\"id\":\"call_r%d_%d\",\"type\":\"function\",\"function\":{\"name\":\"%s\",\"arguments\":\"{}\"}}"
                    .formatted(round, k, FETCH));
        }
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[%s]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""".formatted(String.join(",", calls));
    }

    private static Responder json(String completion) {
        return exchange -> LlmReplyFixture.send(exchange, completion);
    }

    /** Opens {@code reached} and answers {@code completion} once {@code release} opens. */
    private static Responder heldThen(CountDownLatch reached, CountDownLatch release, String completion) {
        return exchange -> {
            reached.countDown();
            release.await(60, TimeUnit.SECONDS);
            LlmReplyFixture.send(exchange, completion);
        };
    }

    private static String reply(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content);
    }

    private static String toolCall() {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_noop","type":"function","function":{"name":"%s","arguments":"{}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""".formatted(NOOP);
    }
}
