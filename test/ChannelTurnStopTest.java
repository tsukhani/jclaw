import agents.AgentRunner;
import agents.BackgroundCompletion;
import agents.DangerousActionGate;
import agents.QueueDrainOrchestrator;
import agents.ToolContext;
import agents.ToolRegistry;
import agents.TurnCancellation;
import channels.Channel;
import channels.ChannelStreamingSink;
import channels.ChannelTransport;
import channels.SlackStreamingSink;
import channels.TelegramApprovalService;
import channels.TelegramChannel;
import channels.TelegramReactionNotifier;
import channels.TelegramStreamingSink;
import channels.WhatsAppStreamingSink;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import controllers.VoiceController;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.SubagentRun;
import models.TelegramBinding;
import models.WhatsAppBinding;
import org.awaitility.core.ThrowingRunnable;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.db.jpa.JPA;
import play.mvc.Http;
import services.AgentService;
import services.ConfigService;
import services.ConversationDeletionCascade;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTurnStream;
import services.CutOffSteps;
import services.EventLogger;
import services.RestartService;
import services.RestartWarning;
import services.SystemEvents;
import services.Tx;
import services.UnansweredMessages;
import services.transcription.AsrSidecarClient;
import services.tts.TtsEngine;
import services.tts.TtsRouter;
import services.voice.SpeakingFloor;
import services.voice.SpeechEngines;
import services.voice.VoiceSession;
import services.voice.VoiceTurnMetrics;
import services.voice.VoiceTurnSpeaker;
import services.voice.WaitingBeat;
import slash.Commands;
import tools.ConfirmationRequestTool;
import tools.SubagentSpawnTool;
import tools.SubagentYieldTool;
import utils.CircuitBreakers;
import utils.LatencyStats;

import java.io.File;
import java.lang.ScopedValue.CallableOp;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.ObjIntConsumer;
import java.util.stream.IntStream;

/**
 * JF-197b: the operator's Stop, and a {@code /stop}, on a Telegram, Slack, WhatsApp or voice conversation. The stopped
 * turn keeps what it streamed, its channel's sink is told once, the next queued message runs, and a stop during
 * {@code subagent_yield} kills the runs the turn waited on. Each channel's sink turns the stop into its own wire calls,
 * which its own test pins; here a recording sink stands in for it. An app's turn stays unstoppable, and {@code /stop}
 * says so (JF-224). A voice barge-in stops the overlay's turn the same way, so the next utterance runs at once and its
 * reply is spoken (JF-222).
 */
class ChannelTurnStopTest extends TransactionalUnitTest {

    private static final String MODEL = "channel-stop-model";
    static final String ASK = "What time is it?";
    private static final String NEXT = "And the date?";
    private static final String THIRD = "And the weather?";
    private static final String REPLY = "It is now.";
    private static final String QUEUED = "Your message has been queued and will be processed shortly.";
    private static final String NOTICE = "This reply was stopped.";
    private static final String DROPPED = "Dropped 1 message rows a stopped turn wrote";
    private static final String FINAL_REPLY = completion(REPLY);
    /** The subagent result a yield-resume answers, as the run's end saves it. */
    private static final String ANNOUNCE = "[subagent reply] The forecast is sunny.";
    private static final String RESUMED = "The forecast is sunny.";
    private static final String CONFIRM_QUESTION = "Book Friday at 3pm?";
    /** {@link #CONFIRM_QUESTION} as a Telegram DM is asked it, with no name. */
    private static final String CONFIRM_PROMPT = "<b>Please confirm:</b>\nBook Friday at 3pm?";

    private interface Responder {
        void respond(HttpExchange exchange) throws Exception;
    }

    private volatile Responder first;
    /** Answers every model call after the first. */
    private volatile Responder rest;
    private final AtomicBoolean firstTaken = new AtomicBoolean();
    private final AtomicInteger calls = new AtomicInteger();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer llmServer;
    private ExecutorService llmThreads;
    private String provider;

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.canonicalForTest();
        first = exchange -> LlmReplyFixture.send(exchange, FINAL_REPLY);
        rest = exchange -> LlmReplyFixture.send(exchange, FINAL_REPLY);
        provider = "channel-stop-" + UUID.randomUUID().toString().substring(0, 8);
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            calls.incrementAndGet();
            try {
                requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                if (firstTaken.compareAndSet(false, true)) first.respond(exchange);
                else rest.respond(exchange);
            } catch (Exception _) {
                exchange.close();
            }
        });
        // A thread per request: a barge-in's next utterance asks the model while the turn it interrupted is still held.
        llmThreads = Executors.newCachedThreadPool();
        llmServer.setExecutor(llmThreads);
        llmServer.start();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"Channel stop\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
    }

    @AfterEach
    void tearDown() throws ReflectiveOperationException {
        try {
            if (llmServer != null) llmServer.stop(0);
            if (llmThreads != null) llmThreads.shutdownNow();
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + provider + suffix);
            }
            ProviderRegistry.refresh();
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
            RecordingOverlay.closeAll();
        } finally {
            ToolRegistryFixture.release();
        }
    }

    // --- a streamed channel turn ---

    @Test
    void aStopMidStreamKeepsWhatStreamedTellsThePersonOnceAndRunsTheQueuedMessage() throws Exception {
        var convo = seedConversation("telegram");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var queued = new RecordingSink();
        var answer = new RecordingSink();
        streamOnChannel(convo, ASK, turn);
        turn.awaitEvent("update Hel");
        streamOnChannel(convo, NEXT, queued, answer);
        queued.awaitEnd();

        assertEquals(QueueSnapshots.snapshot(true, 1, true, false,
                        List.of(QueueSnapshots.view(NEXT, List.of(), 1)), 0),
                QueueSnapshots.read(convo.id, "telegram"), "Stop shows, and keeps the message waiting");
        try {
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "telegram"));
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("update Hel", "stop " + NOTICE), turn.events());
        assertEquals(List.of("seal " + QUEUED), queued.events());
        answer.awaitEnd();
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), answer.events(),
                "the waiting message's answer streams into a reply of its own (JF-1404)");
        assertTrue(answer.typing, "with the typing cue while it is written");
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT, "user " + NEXT,
                "assistant " + REPLY), rows(convo.id));
    }

    @Test
    void aStopThatLandsAtTheRepliesCommitSendsTheNoticeAndNotTheReply() {
        var convo = seedConversation("telegram");
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = exchange -> {
            reached.countDown();
            release.await(30, TimeUnit.SECONDS);
            LlmReplyFixture.send(exchange, FINAL_REPLY);
        };
        var turn = new RecordingSink();
        var stop = new AtomicReference<ConversationQueue.OperatorStop>();
        // The thread that calls the model is the turn's own, which commits its reply; the tokens come on the reader's.
        var turnThread = new AtomicReference<Thread>();
        var seen = EventLogger.captureMatchingForTest(e -> {
            if (!convo.agent.name.equals(e.agentId())) return false;
            if (e.message().startsWith("Streaming: calling ")) turnThread.compareAndSet(null, Thread.currentThread());
            return true;
        }, heard -> {
            try {
                streamOnChannel(convo, ASK, turn);
                assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
                // Holding the queue's lock, so the reply's commit waits behind it, after the turn's last cancel check.
                var holder = Thread.ofPlatform().start(() -> ConversationQueue.commitIfOwner(convo.id,
                        ConversationQueue.currentGeneration(convo.id), null, () -> {
                            release.countDown();
                            try {
                                turn.awaitEvent("update " + REPLY);
                            } catch (InterruptedException _) {
                                Thread.currentThread().interrupt();
                            }
                            AwaitFixture.await().untilAsserted(() -> assertTrue(waitsToCommit(turnThread.get()),
                                    "test precondition: the reply's commit waits on the queue's lock"));
                            stop.set(ConversationQueue.stopOperatorTurn(convo.id, "telegram"));
                        }));
                holder.join(30_000);
                turn.awaitEnd();
                AwaitFixture.awaitIdle(convo.id);
                // Logged in the turn's finally, after its sink was stopped.
                AwaitFixture.await().atMost(Duration.ofSeconds(10))
                        .until(() -> heard.stream().anyMatch(e -> e.message().startsWith(DROPPED)));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } finally {
                release.countDown();
            }
        });

        assertEquals(ConversationQueue.OperatorStop.STOPPED, stop.get());
        assertTrue(seen.stream().anyMatch(e -> e.message().startsWith(DROPPED)),
                "test precondition: the stop landed after the last check, so the reply's commit was refused: " + seen);
        assertEquals(List.of("update " + REPLY, "stop " + NOTICE), turn.events());
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
    }

    @Test
    void aStopAfterTheReplyIsSavedStopsNothingAndTheReplyIsDeliveredWithNoNotice() {
        var convo = seedConversation("telegram");
        var saved = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var turn = new RecordingSink();
        var stop = new AtomicReference<ConversationQueue.OperatorStop>();
        // Logged on the turn's thread once its reply is committed, before the reply is handed to the sink.
        EventLogger.captureMatchingForTest(e -> {
            if (convo.agent.name.equals(e.agentId()) && e.message().startsWith("Streaming complete")) {
                saved.countDown();
                await(stopped);
            }
            return false;
        }, _ -> {
            try {
                streamOnChannel(convo, ASK, turn);
                assertTrue(saved.await(30, TimeUnit.SECONDS), "test precondition: the turn saved its reply");
                stop.set(stopFromTheChatPage(convo.id, "telegram"));
                stopped.countDown();
                turn.awaitEnd();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } finally {
                stopped.countDown();
            }
        });

        // All the turn has left is sending its reply, which the next message's reply must not overtake (JF-263).
        assertEquals(ConversationQueue.OperatorStop.IDLE, stop.get());
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), turn.events());
        assertEquals(List.of("user " + ASK, "assistant " + REPLY), rows(convo.id));
    }

    // --- /stop ---

    @Test
    void aStopSentOnTheChannelStopsTheTurnAnswersItselfAndKeepsTheQueue() throws Exception {
        var convo = seedConversation("telegram");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var queued = new RecordingSink();
        var stopReply = new RecordingSink();
        streamOnChannel(convo, ASK, turn);
        turn.awaitEvent("update Hel");
        streamOnChannel(convo, NEXT, queued);
        queued.awaitEnd();
        try {
            streamOnChannel(convo, "/stop", stopReply);
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("seal Stopped."), stopReply.events());
        assertEquals(List.of("update Hel", "stop null"), turn.events(), "the /stop's own reply is the only notice");
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT, "user " + NEXT,
                "assistant " + REPLY), rows(convo.id));
    }

    @Test
    void aStopSentOnTheChannelWithNothingRunningSaysSo() throws Exception {
        var convo = seedConversation("telegram");
        var stopReply = new RecordingSink();

        streamOnChannel(convo, "/stop", stopReply);

        assertEquals(List.of("seal " + Commands.NOTHING_TO_STOP), stopReply.events());
        assertEquals(0, calls.get());
    }

    @Test
    void aStopTypedInChatOnAChannelConversationIsTheStopButton() throws Exception {
        var convo = seedConversation("telegram");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        streamOnChannel(convo, ASK, turn);
        turn.awaitEvent("update Hel");
        var reply = new AtomicReference<String>();
        try {
            onFreshThread(() -> reply.set(Commands.execute(Commands.Command.STOP, convo.agent, "web", "admin", convo,
                    null, true).responseText()));
        } finally {
            release.countDown();
        }
        turn.awaitEnd();

        assertEquals("Stopped.", reply.get());
        assertEquals(List.of("update Hel", "stop " + NOTICE), turn.events());
    }

    @Test
    void aStopTypedInChatOnABusyAppConversationSaysItCannotBeStoppedAndTheTurnStillReplies() throws Exception {
        var convo = seedConversation("app");
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = exchange -> {
            reached.countDown();
            release.await(30, TimeUnit.SECONDS);
            LlmReplyFixture.send(exchange, FINAL_REPLY);
        };
        var result = new AtomicReference<AgentRunner.RunResult>();
        // As ApiAppInvokeController runs an invoke: a sync turn on a thread that holds no transaction.
        var run = Thread.ofVirtual().start(() -> result.set(AgentRunner.run(convo.agent, convo, ASK, List.of())));
        var reply = new AtomicReference<String>();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn reached the model");
            onFreshThread(() -> reply.set(Commands.execute(Commands.Command.STOP, convo.agent, "web", "admin", convo,
                    null, true).responseText()));
        } finally {
            release.countDown();
        }
        run.join(60_000);
        assertFalse(run.isAlive(), "the app's turn never ended");

        assertEquals("This turn can't be stopped.", reply.get());
        assertEquals(REPLY, result.get().response());
        assertFalse(result.get().stopped());
        assertEquals(List.of("user " + ASK, "assistant " + REPLY), rows(convo.id));
        assertEquals(1, calls.get());
        AwaitFixture.awaitIdle(convo.id);
    }

    @Test
    void aStopTypedInChatOnAnAppConversationWhoseTurnRepliedSaysThereIsNothingToStopAndTheNextTurnReplies()
            throws Exception {
        var convo = seedConversation("app");
        onFreshThread(() -> AgentRunner.run(convo.agent, convo, ASK, List.of()));
        var reply = new AtomicReference<String>();
        var next = new AtomicReference<AgentRunner.RunResult>();

        onFreshThread(() -> reply.set(Commands.execute(Commands.Command.STOP, convo.agent, "web", "admin", convo,
                null, true).responseText()));
        onFreshThread(() -> next.set(AgentRunner.run(convo.agent, convo, NEXT, List.of())));

        assertEquals(Commands.NOTHING_TO_STOP, reply.get());
        assertEquals(REPLY, next.get().response());
        assertEquals(List.of("user " + ASK, "assistant " + REPLY, "user " + NEXT, "assistant " + REPLY),
                rows(convo.id));
    }

    // --- a Stop names the turn the page shows (JF-226) ---

    @Test
    void aStopNamingATurnThatEndedLeavesTheQueuedMessageNowRunningToReplyWithNoNotice() throws Exception {
        var convo = seedConversation("telegram");
        var token = "channel-stop-" + System.nanoTime();
        bindTelegram(convo, token);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = exchange -> {
            reached.countDown();
            release.await(30, TimeUnit.SECONDS);
            LlmReplyFixture.send(exchange, FINAL_REPLY);
        };
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            // Never cleared: the turn's typing pulse runs on a thread nothing tracks and can come after the test, when a
            // cleared token would build the real client.
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            try {
                var generation = ConversationQueue.tryAcquireOwnership(convo.id,
                        new ConversationQueue.QueuedMessage(ASK, "telegram", convo.peerId, convo.agent), null);
                var ended = ConversationQueue.ownerTurn(convo.id, generation);
                var queued = new RecordingSink();
                streamOnChannel(convo, NEXT, queued, new TelegramStreamingSink(token, convo.peerId, convo.agent,
                        convo.id, "private", 4322, null));
                queued.awaitEnd();
                // A ends: the drain hands the conversation to the queued message, under A's generation.
                QueueDrainOrchestrator.runOwned(convo.id, generation, ConversationQueue.drain(convo.id, generation));
                assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the queued message runs");
                var drained = ConversationQueue.ownerCancel(convo.id, generation);
                try {
                    assertEquals(ConversationQueue.OperatorStop.IDLE, stopFromTheChatPage(convo.id, "telegram", ended));
                } finally {
                    release.countDown();
                }
                AwaitFixture.awaitIdle(convo.id);
                awaitSentTexts(telegram, 1);

                assertFalse(drained.get(), "the queued message's run was not told to stop");
                assertNull(ConversationQueue.channelStop(drained), "and no stop owes its channel a notice");
                assertEquals(List.of(REPLY), sentTexts(telegram), "its reply, and no notice before it");
                assertEquals(List.of("seal " + QUEUED), queued.events());
                assertEquals(List.of("user " + NEXT, "assistant " + REPLY), rows(convo.id), "and no stop marker");
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void aStopNamingTheRunningChannelTurnByItsInitStopsItTellsThePersonAndRunsTheQueuedMessage() throws Exception {
        var convo = seedConversation("telegram");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var watcher = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(convo.id, null, watcher);
        var turn = new RecordingSink();
        var queued = new RecordingSink();
        var answer = new RecordingSink();
        try {
            streamOnChannel(convo, ASK, turn);
            turn.awaitEvent("update Hel");
            streamOnChannel(convo, NEXT, queued, answer);
            queued.awaitEnd();
            var init = JsonParser.parseString(watcher.awaitUntil(heard -> !heard.isEmpty(), "heard the turn's init")
                    .getFirst().data()).getAsJsonObject();
            try {
                assertEquals(ConversationQueue.OperatorStop.STOPPED,
                        stopFromTheChatPage(convo.id, "telegram", init.get("turn").getAsLong()));
            } finally {
                release.countDown();
            }
            turn.awaitEnd();
            AwaitFixture.awaitIdle(convo.id);
        } finally {
            release.countDown();
            unsubscribe.run();
        }

        assertEquals(List.of("update Hel", "stop " + NOTICE), turn.events());
        assertEquals(List.of("seal " + QUEUED), queued.events());
        answer.awaitEnd();
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), answer.events());
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT, "user " + NEXT,
                "assistant " + REPLY), rows(convo.id));
    }

    // --- voice ---

    @Test
    void aStopOfAVoiceTurnFlushesPlaybackEndsTheOverlaysTurnAndDropsTheQueuedUtterance() throws Exception {
        var convo = seedConversation("voice");
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldAfterFirstToken(reached, release);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var answered = new CountDownLatch(1);
        var queuedAnswer = new AtomicReference<String>();
        var turn = startVoiceTurn(convo, cancel, current, overlay);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn asked the model");
            AgentRunner.runStreaming(convo.agent, convo.id, "voice", convo.peerId, NEXT, new AtomicBoolean(),
                    callbacks(_ -> { }, content -> {
                        queuedAnswer.set(content);
                        answered.countDown();
                    }), null, null);
            assertTrue(answered.await(30, TimeUnit.SECONDS), "test precondition: the utterance queued");
            assertEquals(QueueSnapshots.snapshot(true, 1, true, true,
                            List.of(QueueSnapshots.view(NEXT, List.of(), 1)), 0),
                    QueueSnapshots.read(convo.id, "voice"), "Stop shows, and says it drops the utterance");
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "voice"));
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        overlay.awaitFrames(3);
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(QUEUED, queuedAnswer.get());
        assertEquals(wire(heard(ASK), Map.of("type", "flush"), Map.of("type", "turn_complete", "turn", VOICE_TURN)),
                overlay.frames(), "the stop flushes the playback and ends the turn, and the turn sends nothing after");
        assertNull(current.get(), "the stopped turn is no longer the overlay's");
        assertEquals(0, ConversationQueue.getQueueSize(convo.id));
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id),
                "the queued utterance never ran");
        assertEquals(1, calls.get());
    }

    @Test
    void aStopWhileTheTurnSpeaksPlaysNothingAfterItsFlushAndTurnComplete() throws Exception {
        var convo = seedConversation("voice");
        var release = new CountDownLatch(1);
        first = heldAfter(REPLY + " ", "Bye.", release);
        var synthStarted = new CountDownLatch(1);
        var synthRelease = new CountDownLatch(1);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var turn = startVoiceTurn(convo, cancel, current, overlay, _ -> {
            synthStarted.countDown();
            await(synthRelease);
            return SPOKEN;
        });
        try {
            assertTrue(synthStarted.await(30, TimeUnit.SECONDS), "test precondition: the turn is speaking its reply");
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "voice"));
            overlay.awaitFrames(4);
        } finally {
            synthRelease.countDown();
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wire(heard(ASK), Map.of("type", "reply", "turn", VOICE_TURN, "text", REPLY),
                        Map.of("type", "flush"), Map.of("type", "turn_complete", "turn", VOICE_TURN)),
                overlay.frames(), "neither the sentence synthesizing at the stop nor the rest of the reply plays");
        assertNull(current.get(), "the stopped turn is no longer the overlay's");
    }

    @Test
    void aStopOfTheTurnAnUtteranceStartedFlushesPlaybackAndEndsTheOverlaysTurn() throws Exception {
        var convo = seedConversation("voice");
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldAfterFirstToken(reached, release);
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        var speech = Speech.on(convo, current, overlay);
        speech.starts();
        var turn = speech.endsAsAnUtterance();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn asked the model");
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "voice"));
            overlay.awaitFrames(5);
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        awaitCancelActions();
        assertEquals(wireOf(List.of(CAPTURING, THINKING, heard(ASK), FLUSH, turnComplete(VOICE_TURN))),
                overlay.frames(), "the turn runs on the flag the utterance made the overlay's current one");
        assertTheOverlayListensAgain(overlay.frames());
        assertNull(current.get(), "the stopped turn is no longer the overlay's");
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
        assertEquals(1, calls.get());
    }

    @Test
    void aVoiceTurnNobodyStopsSpeaksItsReplyAndEndsItselfOnce() throws Exception {
        var convo = seedConversation("voice");
        var cancel = new AtomicBoolean();
        var overlay = new RecordingOverlay();
        long replies = voiceSamples(VoiceTurnMetrics.REPLY);
        long turns = voiceSamples(VoiceTurnMetrics.TURN);

        startVoiceTurn(convo, cancel, new AtomicReference<>(cancel), overlay).awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(replies + 1, voiceSamples(VoiceTurnMetrics.REPLY), "endpoint to first audio is sampled");
        assertEquals(turns + 1, voiceSamples(VoiceTurnMetrics.TURN), "endpoint to turn complete is sampled");

        assertEquals(wire(heard(ASK),
                Map.of("type", "reply", "turn", VOICE_TURN, "text", REPLY),
                Map.of("type", "audio", "turn", VOICE_TURN, "index", 0, "audio", "AQID", "engine", "sidecar",
                        "degraded", false),
                Map.of("type", "turn_complete", "turn", VOICE_TURN)), overlay.frames());
        assertEquals(List.of("user " + ASK, "assistant " + REPLY), rows(convo.id));
    }

    @Test
    void aBargeInEndsTheVoiceTurnWithNoFrameFromTheTurnOrItsStop() throws Exception {
        var convo = seedConversation("voice");
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldAfterFirstToken(reached, release);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var turn = startVoiceTurn(convo, cancel, current, overlay);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn asked the model");
            bargeIn(convo, current, overlay);
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        awaitCancelActions();
        assertEquals(wire(heard(ASK), FLUSH), overlay.frames(), "only the barge-in's own flush follows the transcript");
        assertNull(current.get());
    }

    @Test
    void aBargeInWhileTheReplyStreamsHandsTheConversationToTheNextUtteranceWhoseReplyIsSpoken() throws Exception {
        var convo = seedConversation("voice");
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldAfterFirstToken(reached, release);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var turn = startVoiceTurn(convo, cancel, current, overlay);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn asked the model");
            bargeIn(convo, current, overlay);
            // The interrupted turn's model call stays open throughout: the next utterance must not wait on it.
            startNextUtterance(convo, current, overlay, NEXT).awaitEnd();
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wire(heard(ASK), FLUSH, heard(NEXT_TURN, NEXT), replied(NEXT_TURN), spoke(NEXT_TURN),
                turnComplete(NEXT_TURN)), overlay.frames());
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT, "user " + NEXT,
                "assistant " + REPLY), rows(convo.id), "the interrupted request is marked, and the next one answered");
        assertEquals(2, calls.get());
    }

    @Test
    void aBargeInOnceTheReplyHasStreamedStopsNothingAndTheNextUtteranceIsAnswered() throws Exception {
        var convo = seedConversation("voice");
        var synthStarted = new CountDownLatch(1);
        var synthRelease = new CountDownLatch(1);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var turn = startVoiceTurn(convo, cancel, current, overlay, _ -> {
            synthStarted.countDown();
            await(synthRelease);
            return SPOKEN;
        });
        try {
            assertTrue(synthStarted.await(30, TimeUnit.SECONDS), "test precondition: the turn is speaking its reply");
            AwaitFixture.awaitIdle(convo.id);
            bargeIn(convo, current, overlay);
            startNextUtterance(convo, current, overlay, NEXT).awaitEnd();
        } finally {
            synthRelease.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wire(heard(ASK), replied(VOICE_TURN), FLUSH, heard(NEXT_TURN, NEXT), replied(NEXT_TURN),
                spoke(NEXT_TURN), turnComplete(NEXT_TURN)), overlay.frames(),
                "the sentence synthesizing at the barge-in never plays");
        assertEquals(List.of("user " + ASK, "assistant " + REPLY, "user " + NEXT, "assistant " + REPLY),
                rows(convo.id), "a reply already saved gets no stop marker");
    }

    @Test
    void aBargeInDropsTheUtteranceWaitingBehindTheTurnSoTheNewestRunsInItsPlace() throws Exception {
        var convo = seedConversation("voice");
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldAfterFirstToken(reached, release);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var turn = startVoiceTurn(convo, cancel, current, overlay);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn asked the model");
            var answered = new CountDownLatch(1);
            AgentRunner.runStreaming(convo.agent, convo.id, "voice", convo.peerId, NEXT, new AtomicBoolean(),
                    callbacks(_ -> { }, _ -> answered.countDown()), null, null);
            assertTrue(answered.await(30, TimeUnit.SECONDS), "test precondition: an utterance waits behind the turn");
            assertEquals(1, ConversationQueue.getQueueSize(convo.id), "test precondition: it is queued");
            bargeIn(convo, current, overlay);
            assertEquals(0, ConversationQueue.getQueueSize(convo.id), "the waiting utterance is dropped");
            startNextUtterance(convo, current, overlay, THIRD).awaitEnd();
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wire(heard(ASK), FLUSH, heard(NEXT_TURN, THIRD), replied(NEXT_TURN), spoke(NEXT_TURN),
                turnComplete(NEXT_TURN)), overlay.frames());
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT, "user " + THIRD,
                "assistant " + REPLY), rows(convo.id), "the dropped utterance never ran");
        assertEquals(2, calls.get());
    }

    @Test
    void aBargeInWhileTheOverlaySpeaksLeavesATurnItDidNotStartRunning() throws Exception {
        var convo = seedConversation("voice");
        var synthStarted = new CountDownLatch(1);
        var synthRelease = new CountDownLatch(1);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var turn = startVoiceTurn(convo, cancel, current, overlay, _ -> {
            synthStarted.countDown();
            await(synthRelease);
            return SPOKEN;
        });
        var release = new CountDownLatch(1);
        var completed = new AtomicReference<String>();
        try {
            assertTrue(synthStarted.await(30, TimeUnit.SECONDS), "test precondition: the turn is speaking its reply");
            AwaitFixture.awaitIdle(convo.id);
            // Another turn takes the conversation while the overlay still speaks, as a subagent's completion would.
            first = heldAfterFirstToken(release);
            firstTaken.set(false);
            var tokens = new CountDownLatch(1);
            AgentRunner.runStreaming(convo.agent, convo.id, "voice", convo.peerId, NEXT, new AtomicBoolean(),
                    callbacks(_ -> tokens.countDown(), completed::set), null, null);
            assertTrue(tokens.await(30, TimeUnit.SECONDS), "test precondition: the other turn streams");
            bargeIn(convo, current, overlay);
            assertTrue(ConversationQueue.isBusy(convo.id), "the other turn still holds its conversation");
        } finally {
            release.countDown();
            synthRelease.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        awaitCancelActions();
        assertEquals(wire(heard(ASK), replied(VOICE_TURN), FLUSH), overlay.frames());
        assertEquals("Hello", completed.get());
        assertEquals(List.of("user " + ASK, "assistant " + REPLY, "user " + NEXT, "assistant Hello"), rows(convo.id),
                "no stop marker: the other turn was not stopped");
    }

    @Test
    void aSpeechStartWithNoTurnOfTheOverlaysInFlightStopsNothingAndSendsNoFlush() throws Exception {
        var convo = seedConversation("voice");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var tokens = new CountDownLatch(1);
        var completed = new AtomicReference<String>();
        var overlay = new RecordingOverlay();
        AgentRunner.runStreaming(convo.agent, convo.id, "voice", convo.peerId, ASK, new AtomicBoolean(),
                callbacks(_ -> tokens.countDown(), completed::set), null, null);
        try {
            assertTrue(tokens.await(30, TimeUnit.SECONDS), "test precondition: a turn the overlay did not start streams");
            bargeIn(convo, new AtomicReference<>(), overlay);
            assertTrue(ConversationQueue.isBusy(convo.id), "the turn still holds its conversation");
        } finally {
            release.countDown();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of(), overlay.frames());
        assertEquals("Hello", completed.get());
        assertEquals(List.of("user " + ASK, "assistant Hello"), rows(convo.id));
    }

    @Test
    void theOverlaysCancelHandsTheConversationToTheNextUtteranceWithNoFlush() throws Exception {
        var convo = seedConversation("voice");
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldAfterFirstToken(reached, release);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var turn = startVoiceTurn(convo, cancel, current, overlay);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn asked the model");
            assertTrue(abandonTurn(convo, current, overlay), "the overlay had a turn to cancel");
            startNextUtterance(convo, current, overlay, NEXT).awaitEnd();
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wire(heard(ASK), heard(NEXT_TURN, NEXT), replied(NEXT_TURN), spoke(NEXT_TURN),
                turnComplete(NEXT_TURN)), overlay.frames());
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT, "user " + NEXT,
                "assistant " + REPLY), rows(convo.id));
        assertFalse(abandonTurn(convo, new AtomicReference<>(), new RecordingOverlay()),
                "with no turn in flight there is nothing to cancel");
    }

    // --- an utterance waiting behind a subagent's completion (JF-702) ---

    @Test
    void anUtteranceSpokenWhileASubagentsCompletionHoldsTheConversationIsSpokenOnceItRuns() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        long replies = voiceSamples(VoiceTurnMetrics.REPLY);
        long turns = voiceSamples(VoiceTurnMetrics.TURN);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turn = new AtomicReference<VoiceTurn>();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn.set(startVoiceTurn(convo, cancel, current, overlay));
            awaitQueueSize(convo.id, 1);
        } finally {
            release.countDown();
        }
        resume.awaitEnd();
        turn.get().awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(heard(ASK)), completionSpoken(NEXT_TURN), List.of(heard(ASK), THINKING),
                answered(VOICE_TURN)), overlay.frames(), "the completion is spoken first, then the overlay takes up"
                + " its utterance's turn again and thinks until its reply");
        assertTheOverlayListensAgain(overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED, "user " + ASK, "assistant " + REPLY),
                rows(convo.id));
        assertEquals(2, calls.get());
        assertEquals(replies, voiceSamples(VoiceTurnMetrics.REPLY), "the wait would count as voice-to-voice latency");
        assertEquals(turns, voiceSamples(VoiceTurnMetrics.TURN), "the wait would count as voice-to-voice latency");
    }

    @Test
    void aBargeInWhileTheUtteranceWaitsDropsItAndTheNewestIsSpokenOnceTheCompletionIs() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turns = new ArrayList<VoiceTurn>();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turns.add(startVoiceTurn(convo, cancel, current, overlay));
            awaitQueueSize(convo.id, 1);
            bargeIn(convo, current, overlay);
            assertEquals(0, ConversationQueue.getQueueSize(convo.id), "the waiting utterance is dropped");
            turns.getFirst().awaitEnd();
            turns.add(startNextUtterance(convo, current, overlay, NEXT));
            awaitQueueSize(convo.id, 1);
        } finally {
            release.countDown();
        }
        resume.awaitEnd();
        for (var turn : turns) turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(heard(ASK), FLUSH, heard(NEXT_TURN, NEXT)), completionSpoken(NEXT_TURN + 1),
                List.of(heard(NEXT_TURN, NEXT), THINKING), answered(NEXT_TURN)), overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED, "user " + NEXT, "assistant " + REPLY),
                rows(convo.id), "the dropped utterance never ran");
        assertEquals(2, calls.get());
    }

    @Test
    void aStopFromChatWhileTheUtteranceWaitsStopsTheCompletionAndEndsTheOverlaysTurn() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turn = new AtomicReference<VoiceTurn>();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn.set(startVoiceTurn(convo, cancel, current, overlay));
            awaitQueueSize(convo.id, 1);
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "voice"));
            turn.get().awaitEnd();
            overlay.awaitFrames(3);
        } finally {
            release.countDown();
        }
        resume.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wire(heard(ASK), FLUSH, turnComplete(VOICE_TURN)), overlay.frames(),
                "the overlay listens again at once");
        assertNull(current.get());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + ConversationService.STOP_MARKER_CONTENT),
                rows(convo.id), "the waiting utterance never ran");
        assertEquals(1, calls.get());
    }

    @Test
    void aBargeInWhileTheWaitingUtteranceRunsStopsItAsTheOverlaysOwnTurn() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turn = new AtomicReference<VoiceTurn>();
        var asked = new CountDownLatch(1);
        var answer = new CountDownLatch(1);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn.set(startVoiceTurn(convo, cancel, current, overlay));
            awaitQueueSize(convo.id, 1);
            // The completion's call is in flight, so the utterance's own call is the next one the server takes.
            first = reachedThenHeldReply(asked, answer, REPLY);
            firstTaken.set(false);
            release.countDown();
            assertTrue(asked.await(30, TimeUnit.SECONDS), "test precondition: the utterance runs and asked the model");
            bargeIn(convo, current, overlay);
            assertFalse(ConversationQueue.isBusy(convo.id), "the barge-in freed the conversation at once");
        } finally {
            release.countDown();
            answer.countDown();
        }
        resume.awaitEnd();
        turn.get().awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        awaitCancelActions();
        assertEquals(wireOf(List.of(heard(ASK)), completionSpoken(NEXT_TURN), List.of(heard(ASK), THINKING, FLUSH)),
                overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED, "user " + ASK,
                "assistant " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
        assertEquals(2, calls.get());
    }

    @Test
    void anUtteranceWaitingWhenTheOverlayClosesNeverRuns() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turn = new AtomicReference<VoiceTurn>();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn.set(startVoiceTurn(convo, cancel, current, overlay));
            awaitQueueSize(convo.id, 1);
            closeOverlay(current, overlay);
            turn.get().awaitEnd();
        } finally {
            release.countDown();
        }
        resume.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        awaitCancelActions();
        assertEquals(wire(heard(ASK)), overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id),
                "the utterance is not saved with no one to hear its reply");
        assertEquals(1, calls.get());
    }

    @Test
    void aQueueClearFromChatWhileTheUtteranceWaitsEndsTheOverlaysTurnAndTheCompletionStillReplies()
            throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turn = new AtomicReference<VoiceTurn>();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn.set(startVoiceTurn(convo, cancel, current, overlay));
            awaitQueueSize(convo.id, 1);
            assertEquals(1, ConversationQueue.clearWaiting(convo.id, null, null));
            turn.get().awaitEnd();
            overlay.awaitFrames(3);
        } finally {
            release.countDown();
        }
        resume.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(heard(ASK), FLUSH, turnComplete(VOICE_TURN)), completionSpoken(NEXT_TURN)),
                overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id));
        assertEquals(1, calls.get());
    }

    @Test
    void anUtteranceWaitingPastTheOverlaysWatchdogIsToldItIsStillThinkingUntilItsReplyIsSpoken() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turn = new AtomicReference<VoiceTurn>();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn.set(startVoiceTurn(convo, cancel, current, overlay, BEAT));
            awaitQueueSize(convo.id, 1);
            overlay.awaitFrames(3);
        } finally {
            release.countDown();
        }
        resume.awaitEnd();
        turn.get().awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        var frames = overlay.frames();
        int completion = indexOf(frames, replied(NEXT_TURN, RESUMED));
        int answer = indexOf(frames, replied(VOICE_TURN));
        assertTrue(completion >= 4, "two beats came before the completion was let go: " + frames);
        assertTrue(answer >= completion + 5, "the overlay thinks again once the completion is spoken: " + frames);
        assertEquals(wireOf(List.of(heard(ASK)), beats(completion - 2), completionSpoken(NEXT_TURN),
                List.of(heard(ASK)), beats(answer - completion - 4), answered(VOICE_TURN)), frames,
                "no beat while the completion is spoken, and none once the reply arrives");
        awaitABeatStartedNow();
        assertEquals(frames, overlay.frames(), "a beat came after the turn ended");
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED, "user " + ASK, "assistant " + REPLY),
                rows(convo.id));
    }

    @Test
    void aTurnTheOverlayStartedSendsNoBeatWhileItsModelIsSlow() throws Exception {
        var convo = seedConversation("voice");
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldAfterFirstToken(reached, release);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var turn = startVoiceTurn(convo, cancel, current, overlay, BEAT);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn asked the model");
            awaitSpeaking(turn);
            awaitABeatStartedNow();
            assertEquals(wire(heard(ASK)), overlay.frames());
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wire(heard(ASK), Map.of("type", "reply", "turn", VOICE_TURN, "text", "Hello"), spoke(VOICE_TURN),
                turnComplete(VOICE_TURN)), overlay.frames());
    }

    @Test
    void aBargeInWhileTheUtteranceWaitsEndsItsBeats() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turn = new AtomicReference<VoiceTurn>();
        int heard;
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn.set(startVoiceTurn(convo, cancel, current, overlay, BEAT));
            awaitQueueSize(convo.id, 1);
            overlay.awaitFrames(2);
            bargeIn(convo, current, overlay);
            turn.get().awaitEnd();
            heard = overlay.frames().size();
            awaitABeatStartedNow();
            assertEquals(heard, overlay.frames().size(), "a beat came after the barge-in: " + overlay.frames());
        } finally {
            release.countDown();
        }
        resume.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(heard(ASK)), beats(heard - 2), List.of(FLUSH), completionSpoken(NEXT_TURN)),
                overlay.frames(), "the completion, still running at the barge-in, is spoken once it ends");
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id));
    }

    @Test
    void aStopFromChatWhileTheWaitingUtteranceRunsStopsItAsTheOverlaysOwnTurn() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turn = new AtomicReference<VoiceTurn>();
        var asked = new CountDownLatch(1);
        var answer = new CountDownLatch(1);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn.set(startVoiceTurn(convo, cancel, current, overlay));
            awaitQueueSize(convo.id, 1);
            // The completion's call is in flight, so the utterance's own call is the next one the server takes.
            first = reachedThenHeldReply(asked, answer, REPLY);
            firstTaken.set(false);
            release.countDown();
            assertTrue(asked.await(30, TimeUnit.SECONDS), "test precondition: the utterance runs and asked the model");
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "voice"));
            turn.get().awaitEnd();
            overlay.awaitFrames(9);
        } finally {
            release.countDown();
            answer.countDown();
        }
        resume.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        awaitCancelActions();
        assertEquals(wireOf(List.of(heard(ASK)), completionSpoken(NEXT_TURN),
                List.of(heard(ASK), THINKING, FLUSH, turnComplete(VOICE_TURN))), overlay.frames(),
                "the stop flushes the playback and ends the turn the overlay took up again");
        assertTheOverlayListensAgain(overlay.frames());
        assertNull(current.get(), "the stopped turn is no longer the overlay's");
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED, "user " + ASK,
                "assistant " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
        assertEquals(2, calls.get());
    }

    @Test
    void anUtteranceWhoseConversationIsGoneWhenItsTurnComesEndsTheOverlaysTurn() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turn = new AtomicReference<VoiceTurn>();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn.set(startVoiceTurn(convo, cancel, current, overlay));
            awaitQueueSize(convo.id, 1);
            assertEquals(1, SeparateTx.run(() -> ConversationDeletionCascade.deleteByIds(List.of(convo.id))),
                    "test precondition: the conversation is deleted");
        } finally {
            release.countDown();
        }
        resume.awaitEnd();
        turn.get().awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(heard(ASK), turnComplete(VOICE_TURN)), completionSpoken(NEXT_TURN)),
                overlay.frames(), "the deletion drops the utterance, so the overlay listens again at once rather than"
                + " wait on a reply that never comes, and the completion's reply is still spoken, as a turn of its own,"
                + " though the deletion kept it from being saved");
        assertTheOverlayListensAgain(overlay.frames());
        assertEquals(cancel, current.get(), "nothing stopped the turn: it ended");
        assertEquals(List.of(), rows(convo.id));
        assertEquals(1, calls.get(), "the utterance never asked the model");
    }

    @Test
    void anOverflowThatPushesOutTheWaitingUtteranceEndsTheOverlaysTurn() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turn = new AtomicReference<VoiceTurn>();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn.set(startVoiceTurn(convo, cancel, current, overlay));
            awaitQueueSize(convo.id, 1);
            IntStream.range(1, 20).forEach(i -> ConversationQueue.tryAcquire(convo.id,
                    new ConversationQueue.QueuedMessage("Msg " + i, "voice", convo.peerId, convo.agent)));
            assertEquals(20, ConversationQueue.getQueueSize(convo.id), "test precondition: the queue is full");
            awaitCancelActions();
            assertEquals(wire(heard(ASK)), overlay.frames(), "a full queue drops nothing");

            ConversationQueue.tryAcquire(convo.id,
                    new ConversationQueue.QueuedMessage("Overflow", "voice", convo.peerId, convo.agent));
            turn.get().awaitEnd();
            overlay.awaitFrames(3);
            assertEquals(20, ConversationQueue.clearWaiting(convo.id, null, null),
                    "test precondition: the rest is cleared, so none of it runs");
        } finally {
            release.countDown();
        }
        resume.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(heard(ASK), FLUSH, turnComplete(VOICE_TURN)), completionSpoken(NEXT_TURN)),
                overlay.frames());
        assertNull(current.get());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id),
                "the pushed-out utterance never ran");
        assertEquals(1, calls.get());
    }

    @Test
    void anUtteranceWaitingPastTheSpeakersBackstopIsStillSpokenOnceItRuns() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turn = new AtomicReference<VoiceTurn>();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn.set(startVoiceTurn(convo, cancel, current, overlay, VOICE_TURN, _ -> ASK, _ -> SPOKEN, null,
                    BACKSTOP));
            awaitQueueSize(convo.id, 1);
            assertFalse(overlay.heardMoreThan(1, BACKSTOP.plusMillis(500).toMillis()),
                    "the speaker's backstop ended the overlay's turn while its utterance waited: " + overlay.frames());
        } finally {
            release.countDown();
        }
        resume.awaitEnd();
        turn.get().awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(heard(ASK)), completionSpoken(NEXT_TURN), List.of(heard(ASK), THINKING),
                answered(VOICE_TURN)), overlay.frames());
        assertEquals(cancel, current.get(), "nothing stopped the turn: it ended");
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED, "user " + ASK, "assistant " + REPLY),
                rows(convo.id));
        assertEquals(2, calls.get());
    }

    @Test
    void aWaitingUtteranceIsToldItIsStillThinkingWhileItsOwnRunWorksAndNotOnceItsReplyStarts() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turn = new AtomicReference<VoiceTurn>();
        var asked = new CountDownLatch(1);
        var answer = new CountDownLatch(1);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn.set(startVoiceTurn(convo, cancel, current, overlay, BEAT));
            awaitQueueSize(convo.id, 1);
            // The completion's call is in flight, so the utterance's own call is the next one the server takes.
            first = reachedThenHeldReply(asked, answer, REPLY);
            firstTaken.set(false);
            release.countDown();
            assertTrue(asked.await(30, TimeUnit.SECONDS), "test precondition: the utterance runs and asked the model");
            int handedOver = overlay.frames().size();
            overlay.awaitFrames(handedOver + 2);
            assertEquals(wire(THINKING, THINKING), overlay.frames().subList(handedOver, handedOver + 2),
                    "the beats go on while the utterance's own run works");
        } finally {
            release.countDown();
            answer.countDown();
        }
        resume.awaitEnd();
        turn.get().awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        var frames = overlay.frames();
        int completion = indexOf(frames, replied(NEXT_TURN, RESUMED));
        int reply = indexOf(frames, replied(VOICE_TURN));
        assertTrue(completion >= 2 && reply >= completion + 7, "the completion, then the beats: " + frames);
        assertEquals(wireOf(List.of(heard(ASK)), beats(completion - 2), completionSpoken(NEXT_TURN),
                List.of(heard(ASK)), beats(reply - completion - 4), answered(VOICE_TURN)), frames,
                "the beats stop once the reply arrives");
        awaitABeatStartedNow();
        assertEquals(frames, overlay.frames(), "a beat came after the turn ended");
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED, "user " + ASK, "assistant " + REPLY),
                rows(convo.id));
        assertEquals(2, calls.get());
    }

    @Test
    void aWaitingUtterancesReplyIsSpokenSentenceBySentenceItsUnmarkedTailIncluded() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        var turn = new AtomicReference<VoiceTurn>();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn.set(startVoiceTurn(convo, cancel, current, overlay, ChannelTurnStopTest::spokenAsItsText));
            awaitQueueSize(convo.id, 1);
            // The completion's call is in flight, so the utterance's own call is the next one the server takes.
            first = exchange -> LlmReplyFixture.send(exchange, completion(LONG_REPLY));
            firstTaken.set(false);
        } finally {
            release.countDown();
        }
        resume.awaitEnd();
        turn.get().awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(heard(ASK)), completionSpoken(NEXT_TURN), List.of(heard(ASK), THINKING,
                replied(VOICE_TURN, "It is noon."),
                spoke(VOICE_TURN, 0, "It is noon."),
                replied(VOICE_TURN, "It is noon. The sun is high."),
                spoke(VOICE_TURN, 1, "The sun is high."),
                replied(VOICE_TURN, "It is noon. The sun is high. Enjoy the day"),
                spoke(VOICE_TURN, 2, "Enjoy the day"),
                turnComplete(VOICE_TURN))), overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED, "user " + ASK, "assistant " + LONG_REPLY),
                rows(convo.id));
        assertEquals(2, calls.get());
    }

    @Test
    void anUtteranceWhoseRunYieldsOnASubagentOnceTheCompletionAheadOfItIsSpokenEndsTheOverlaysTurn() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var runId = seedRunningRun(convo);
        ToolRegistry.publish(List.of(new SubagentYieldTool()));

        var frames = waitingUtteranceAnswered(convo, exchange -> LlmReplyFixture.send(exchange, yieldOnly(runId)));

        assertEquals(wireOf(List.of(heard(ASK)), completionSpoken(NEXT_TURN), List.of(heard(ASK), THINKING,
                turnComplete(VOICE_TURN))), frames, "the yielded run says nothing, and its turn ends");
        assertTheOverlayListensAgain(frames);
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED, "user " + ASK, "assistant null",
                "tool {\"action\":\"yielded\",\"runId\":\"" + runId + "\"}"), rows(convo.id),
                "the round that yielded, and no reply");
    }

    @Test
    void anUtteranceWhoseReplyHasNothingToSayAloudOnceTheCompletionAheadOfItIsSpokenEndsTheOverlaysTurn()
            throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);

        var frames = waitingUtteranceAnswered(convo, exchange -> LlmReplyFixture.send(exchange, completion("🌞")));

        assertEquals(wireOf(List.of(heard(ASK)), completionSpoken(NEXT_TURN), List.of(heard(ASK), THINKING,
                turnComplete(VOICE_TURN))), frames);
        assertTheOverlayListensAgain(frames);
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED, "user " + ASK, "assistant 🌞"),
                rows(convo.id));
    }

    /**
     * The frames the overlay gets as its utterance waits behind a subagent's completion and, once the completion is
     * spoken, runs with the model answering {@code answer}.
     */
    private List<JsonElement> waitingUtteranceAnswered(Conversation convo, Responder answer) throws Exception {
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var resume = resumeInBackground(convo);
        VoiceTurn turn;
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            turn = startVoiceTurn(convo, cancel, current, overlay);
            awaitQueueSize(convo.id, 1);
            // The completion's call is in flight, so the utterance's own call is the next one the server takes.
            first = answer;
            firstTaken.set(false);
        } finally {
            release.countDown();
        }
        resume.awaitEnd();
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);
        assertEquals(cancel, current.get(), "nothing stopped the turn: it ended");
        assertEquals(2, calls.get());
        return overlay.frames();
    }

    // --- a subagent's completion spoken on the overlay open on its conversation (JF-704) ---

    @Test
    void aSubagentsCompletionIsSpokenSentenceBySentenceOnTheOverlayOpenOnItsConversationAsATurnOfItsOwn()
            throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(LONG_REPLY));
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        overlay.openOn(convo, current, ChannelTurnStopTest::spokenAsItsText);
        var elsewhere = seedConversation("voice");
        var otherOverlay = new RecordingOverlay();
        otherOverlay.openOn(elsewhere, new AtomicReference<>());
        long replies = voiceSamples(VoiceTurnMetrics.REPLY);
        long turns = voiceSamples(VoiceTurnMetrics.TURN);

        resumeInBackground(convo).awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wire(THINKING,
                replied(VOICE_TURN, "It is noon."),
                spoke(VOICE_TURN, 0, "It is noon."),
                replied(VOICE_TURN, "It is noon. The sun is high."),
                spoke(VOICE_TURN, 1, "The sun is high."),
                replied(VOICE_TURN, "It is noon. The sun is high. Enjoy the day"),
                spoke(VOICE_TURN, 2, "Enjoy the day"),
                turnComplete(VOICE_TURN)), overlay.frames(), "numbered as the next utterance would be");
        assertEquals(List.of(), otherOverlay.frames(), "an overlay on another conversation hears nothing");
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + LONG_REPLY), rows(convo.id));
        assertNull(current.get(), "no utterance of the overlay's is in flight");
        assertEquals(1, calls.get());
        assertEquals(replies, voiceSamples(VoiceTurnMetrics.REPLY), "no utterance waited on it");
        assertEquals(turns, voiceSamples(VoiceTurnMetrics.TURN), "no utterance waited on it");
    }

    @Test
    void aSubagentsCompletionOnceTheOverlayHasClosedIsSavedAndSpokenNowhere() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        overlay.openOn(convo, current);
        closeOverlay(current, overlay);

        resumeInBackground(convo).awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of(), overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id));
    }

    @Test
    void aSubagentsCompletionThatEndsWhileTheOverlaySpeaksIsSpokenOnceTheOverlaysTurnHasEnded() throws Exception {
        var convo = seedConversation("voice");
        var synthStarted = new CountDownLatch(1);
        var synthRelease = new CountDownLatch(1);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var turn = startVoiceTurn(convo, cancel, current, overlay, _ -> {
            synthStarted.countDown();
            await(synthRelease);
            return SPOKEN;
        });
        VoiceTurn resume;
        try {
            assertTrue(synthStarted.await(30, TimeUnit.SECONDS), "test precondition: the turn is speaking its reply");
            AwaitFixture.awaitIdle(convo.id);
            seedAnnounce(convo);
            first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
            firstTaken.set(false);
            resume = resumeInBackground(convo);
            awaitRows(convo.id, 4);
            overlay.awaitAReplyWaiting(2, "the completion spoke over the overlay's turn");
        } finally {
            synthRelease.countDown();
        }
        turn.awaitEnd();
        resume.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wire(heard(ASK), replied(VOICE_TURN), spoke(VOICE_TURN), turnComplete(VOICE_TURN),
                THINKING, replied(NEXT_TURN, RESUMED), spoke(NEXT_TURN), turnComplete(NEXT_TURN)), overlay.frames());
        assertEquals(List.of("user " + ASK, "assistant " + REPLY, "user " + ANNOUNCE, "assistant " + RESUMED),
                rows(convo.id));
        assertEquals(cancel, current.get(), "the completion is not the overlay's utterance");
    }

    @Test
    void aSubagentsCompletionQueuedBehindTheOverlaysTurnIsSpokenOnceThatTurnHasSpoken() throws Exception {
        var convo = seedConversation("voice");
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldAfterFirstToken(reached, release);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var turn = startVoiceTurn(convo, cancel, current, overlay, _ -> {
            letACompletionTryToSpeak(convo.id, 4, overlay);
            return SPOKEN;
        });
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn asked the model");
            seedAnnounce(convo);
            resumeInBackground(convo).awaitEnd();
            assertEquals(1, ConversationQueue.getQueueSize(convo.id), "test precondition: the completion waits");
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        overlay.awaitFrames(8);
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wire(heard(ASK), replied(VOICE_TURN, "Hello"), spoke(VOICE_TURN), turnComplete(VOICE_TURN),
                THINKING, replied(NEXT_TURN), spoke(NEXT_TURN), turnComplete(NEXT_TURN)), overlay.frames());
        assertEquals(List.of("user " + ASK, "user " + ANNOUNCE, "assistant Hello", "assistant " + REPLY),
                rows(convo.id));
        assertEquals(2, calls.get());
    }

    @Test
    void aSubagentsCompletionReadyWhileTheOverlayTranscribesItsUtteranceIsSpokenOnceTheUtteranceQueues()
            throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var transcribing = new CountDownLatch(1);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var turn = startVoiceTurn(convo, cancel, current, overlay, VOICE_TURN, _ -> {
            transcribing.countDown();
            letACompletionTryToSpeak(convo.id, 2, overlay);
            return ASK;
        }, _ -> SPOKEN, null, null);
        assertTrue(transcribing.await(30, TimeUnit.SECONDS), "test precondition: the overlay transcribes");

        resumeInBackground(convo).awaitEnd();
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(heard(ASK)), completionSpoken(NEXT_TURN), List.of(heard(ASK), THINKING),
                answered(VOICE_TURN)), overlay.frames(), "the utterance's transcript lands before the completion's"
                + " frames, not among them, and the completion runs ahead of the utterance that queued behind it");
        assertTheOverlayListensAgain(overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED, "user " + ASK, "assistant " + REPLY),
                rows(convo.id));
        assertEquals(2, calls.get());
    }

    @Test
    void aSubagentsCompletionQueuedBehindAWaitingUtteranceIsSpokenOnceThatUtterancesReplyHasBeen() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var completion = resumeInBackground(convo);
        VoiceTurn turn;
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the first completion asked the model");
            turn = startVoiceTurn(convo, cancel, current, overlay, _ -> {
                letACompletionTryToSpeak(convo.id, 6, overlay);
                return SPOKEN;
            });
            awaitQueueSize(convo.id, 1);
            resumeInBackground(convo).awaitEnd();
            assertEquals(2, ConversationQueue.getQueueSize(convo.id), "test precondition: the second completion waits");
        } finally {
            release.countDown();
        }
        completion.awaitEnd();
        turn.awaitEnd();
        overlay.awaitFrames(14);
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(heard(ASK)), completionSpoken(NEXT_TURN), List.of(heard(ASK), THINKING),
                answered(VOICE_TURN), List.of(THINKING), answered(NEXT_TURN + 1)), overlay.frames());
        assertTheOverlayListensAgain(overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "user " + ANNOUNCE, "assistant " + RESUMED, "user " + ASK,
                "assistant " + REPLY, "assistant " + REPLY), rows(convo.id));
        assertEquals(3, calls.get());
    }

    @Test
    void aMessageSentThroughTheApiIntoAVoiceConversationIsNotSpokenOnItsOverlayWhetherItRanAtOnceOrQueued()
            throws Exception {
        var convo = seedConversation("voice");
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        overlay.openOn(convo, current);
        var atOnce = new AtomicReference<AgentRunner.RunResult>();
        onFreshThread(() -> atOnce.set(AgentRunner.run(convo.agent, convo, ASK)));
        assertEquals(REPLY, atOnce.get().response());

        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        firstTaken.set(false);
        var completion = resumeInBackground(convo);
        var queued = new AtomicReference<AgentRunner.RunResult>();
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            onFreshThread(() -> queued.set(AgentRunner.run(convo.agent, convo, NEXT)));
        } finally {
            release.countDown();
        }
        completion.awaitEnd();
        awaitRows(convo.id, 6);
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(QUEUED, queued.get().response());
        assertEquals(wireOf(completionSpoken(VOICE_TURN)), overlay.frames(), "only the subagent's completion is spoken");
        assertEquals(List.of("user " + ASK, "assistant " + REPLY, "user " + ANNOUNCE, "assistant " + RESUMED,
                "user " + NEXT, "assistant " + REPLY), rows(convo.id));
        assertEquals(3, calls.get());
    }

    @Test
    void aBargeInWhileTheOverlaySpeaksASubagentsCompletionCutsItShortAndTheNextCompletionStillRuns()
            throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var synthStarted = new CountDownLatch(1);
        var synthRelease = new CountDownLatch(1);
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        overlay.openOn(convo, current, _ -> {
            synthStarted.countDown();
            await(synthRelease);
            return SPOKEN;
        });
        var completion = resumeInBackground(convo);
        VoiceTurn next;
        try {
            assertTrue(synthStarted.await(30, TimeUnit.SECONDS), "test precondition: the overlay speaks the completion");
            next = resumeInBackground(convo);
            next.awaitEnd();
            assertEquals(1, ConversationQueue.getQueueSize(convo.id), "test precondition: the next completion waits");
            bargeIn(convo, current, overlay);
            assertEquals(1, ConversationQueue.getQueueSize(convo.id), "the barge-in drops no completion");
        } finally {
            synthRelease.countDown();
        }
        completion.awaitEnd();
        overlay.awaitFrames(7);
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wire(THINKING, replied(VOICE_TURN, RESUMED), FLUSH,
                THINKING, replied(NEXT_TURN), spoke(NEXT_TURN), turnComplete(NEXT_TURN)), overlay.frames(),
                "the sentence synthesizing at the barge-in never plays");
        assertEquals(List.of("user " + ANNOUNCE, "user " + ANNOUNCE, "assistant " + RESUMED, "assistant " + REPLY),
                rows(convo.id), "the cut reply stays saved, with no stop marker");
        assertNull(current.get());
    }

    @Test
    void aStopFromChatWhileTheOverlaySpeaksASubagentsCompletionFlushesItAndEndsItsTurn() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var synthStarted = new CountDownLatch(1);
        var synthRelease = new CountDownLatch(1);
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        overlay.openOn(convo, current, _ -> {
            synthStarted.countDown();
            await(synthRelease);
            return SPOKEN;
        });
        var completion = resumeInBackground(convo);
        try {
            assertTrue(synthStarted.await(30, TimeUnit.SECONDS), "test precondition: the overlay speaks the completion");
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "voice"));
            overlay.awaitFrames(4);
        } finally {
            synthRelease.countDown();
        }
        completion.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        awaitCancelActions();
        assertEquals(wire(THINKING, replied(VOICE_TURN, RESUMED), FLUSH, turnComplete(VOICE_TURN)), overlay.frames(),
                "the stop flushes the playback and the overlay listens again");
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id),
                "a reply already saved gets no stop marker");
    }

    @Test
    void closingTheOverlayWhileItSpeaksASubagentsCompletionCutsItShortWithNoFrame() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var synthStarted = new CountDownLatch(1);
        var synthRelease = new CountDownLatch(1);
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        overlay.openOn(convo, current, _ -> {
            synthStarted.countDown();
            await(synthRelease);
            return SPOKEN;
        });
        var completion = resumeInBackground(convo);
        try {
            assertTrue(synthStarted.await(30, TimeUnit.SECONDS), "test precondition: the overlay speaks the completion");
            closeOverlay(current, overlay);
        } finally {
            synthRelease.countDown();
        }
        completion.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        awaitCancelActions();
        assertEquals(wire(THINKING, replied(VOICE_TURN, RESUMED)), overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id));
    }

    @Test
    void theOverlaysCancelWhileItSpeaksASubagentsCompletionCutsItShortWithNoFrame() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var synthStarted = new CountDownLatch(1);
        var synthRelease = new CountDownLatch(1);
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        overlay.openOn(convo, current, _ -> {
            synthStarted.countDown();
            await(synthRelease);
            return SPOKEN;
        });
        var completion = resumeInBackground(convo);
        try {
            assertTrue(synthStarted.await(30, TimeUnit.SECONDS), "test precondition: the overlay speaks the completion");
            assertTrue(abandonTurn(convo, current, overlay), "the overlay's cancel found the completion speaking");
        } finally {
            synthRelease.countDown();
        }
        completion.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        awaitCancelActions();
        assertEquals(wire(THINKING, replied(VOICE_TURN, RESUMED)), overlay.frames(),
                "the sentence synthesizing at the cancel never plays");
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id),
                "the cut reply stays saved, with no stop marker");
        assertNull(current.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "🌞", "```java\\nint x = 1;\\n```"})
    void aSubagentsCompletionWithNothingToSayAloudSendsTheOverlayNoFrameAndTheNextOneIsSpokenAsItsTurn(
            String unspeakable) throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(unspeakable));
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        overlay.openOn(convo, current);

        resumeInBackground(convo).awaitEnd();
        AwaitFixture.awaitIdle(convo.id);
        assertEquals(List.of(), overlay.frames());
        seedAnnounce(convo);
        resumeInBackground(convo).awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wire(THINKING, replied(VOICE_TURN), spoke(VOICE_TURN), turnComplete(VOICE_TURN)),
                overlay.frames(), "only the second completion is spoken, under the turn id the first left unused");
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + unspeakable.replace("\\n", "\n"), "user " + ANNOUNCE,
                "assistant " + REPLY), rows(convo.id));
    }

    @Test
    void aBargeInOnceASubagentsCompletionHasBeenSpokenFlushesItsPlaybackThoughNoUtteranceIsInFlight()
            throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        overlay.openOn(convo, current);
        resumeInBackground(convo).awaitEnd();
        AwaitFixture.awaitIdle(convo.id);
        assertEquals(wireOf(completionSpoken(VOICE_TURN)), overlay.frames(),
                "test precondition: the overlay got the whole completion");

        bargeIn(convo, current, overlay);
        bargeIn(convo, current, overlay);

        assertEquals(wireOf(completionSpoken(VOICE_TURN), List.of(FLUSH)), overlay.frames(),
                "the overlay plays a reply after its last frame, so the barge-in flushes it, and only the first");
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id));
        assertNull(current.get());
    }

    @Test
    void aStopFromChatAsTheOverlayIsAboutToSpeakASubagentsCompletionSendsItNoFrame() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        overlay.openOn(convo, current);
        VoiceTurn completion;
        synchronized (overlay.writeLock) {
            completion = resumeInBackground(convo);
            awaitBlockedOnTheSocket(completion);
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "voice"));
        }
        completion.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        awaitCancelActions();
        assertEquals(List.of(), overlay.frames(),
                "a turn_complete for a turn whose reply frame never came leaves it thinking until its watchdog");
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id));
    }

    // --- a subagent's completion ready while the operator speaks to the overlay (JF-722) ---

    @Test
    void aSubagentsCompletionReadyWhileTheOperatorSpeaksWaitsForTheirUtteranceToQueueAndIsSpokenAheadOfItsReply()
            throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        var speech = Speech.on(convo, current, overlay);
        speech.starts();
        var completion = resumeInBackground(convo);
        awaitRows(convo.id, 2);
        overlay.awaitAReplyWaiting(1, "the completion spoke over the operator");

        var turn = speech.endsAsAnUtterance();
        completion.awaitEnd();
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(CAPTURING, THINKING, heard(ASK)), completionSpoken(NEXT_TURN),
                List.of(heard(ASK), THINKING), answered(VOICE_TURN)), overlay.frames(), "the completion is spoken once"
                + " the utterance has sent its transcript and queued behind it, and the utterance's reply after it");
        assertTheOverlayListensAgain(overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED, "user " + ASK, "assistant " + REPLY),
                rows(convo.id));
        assertEquals(2, calls.get());
    }

    @Test
    void aSubagentsCompletionReadyWhileTheOperatorSpeaksIsSpokenOnceTheVadDiscardsWhatTheySaid() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        var speech = Speech.on(convo, current, overlay);
        speech.starts();
        var completion = resumeInBackground(convo);
        awaitRows(convo.id, 2);
        overlay.awaitAReplyWaiting(1, "the completion spoke over the operator");

        speech.isDiscarded();
        completion.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(CAPTURING), completionSpoken(VOICE_TURN)), overlay.frames(),
                "numbered as the utterance the VAD discarded would have been");
        assertTheOverlayListensAgain(overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id));
        assertNull(current.get());
    }

    @Test
    void aSubagentsCompletionWaitingOnTheOperatorsSpeechWhenTheOverlayClosesIsSavedAndSpokenNowhere()
            throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        Speech.on(convo, current, overlay).starts();
        var completion = resumeInBackground(convo);
        awaitRows(convo.id, 2);
        overlay.awaitAReplyWaiting(1, "the completion spoke over the operator");

        closeOverlay(current, overlay);
        completion.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        awaitCancelActions();
        assertEquals(wire(CAPTURING), overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id));
    }

    @Test
    void aSubagentsCompletionWaitingOnTheOperatorsSpeechEndsUnspokenWhenTheSocketClosesAsTheirUtteranceEnds()
            throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        var speech = Speech.on(convo, current, overlay);
        speech.starts();
        var completion = resumeInBackground(convo);
        awaitRows(convo.id, 2);
        overlay.awaitAReplyWaiting(1, "the completion spoke over the operator");

        overlay.closesAtNextFrame();
        var thrown = assertThrows(AssertionError.class, speech::endsAsAnUtterance);
        completion.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(IllegalStateException.class, thrown.getCause().getClass());
        assertEquals("The outbound channel is closed", thrown.getCause().getMessage());
        assertEquals(wire(CAPTURING), overlay.frames());
        assertEquals(List.of(), List.copyOf(speech.turns()), "the utterance started a turn on a closed socket");
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id));
    }

    @Test
    void aSpeechStartRacingASubagentsCompletionThatJustTookTheFloorCutsItBeforeItsFirstFrame() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        var speech = Speech.on(convo, current, overlay);
        overlay.onceAskedIfOpenWhileAReplyHoldsTheFloor(speech::starts);

        resumeInBackground(convo).awaitEnd();
        AwaitFixture.awaitIdle(convo.id);
        speech.isDiscarded();

        awaitCancelActions();
        assertEquals(wire(CAPTURING), overlay.frames(), "the speech started between the completion's hold on the"
                + " floor and its first frame");
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id),
                "the cut reply stays saved, with no stop marker");
    }

    @Test
    void anUtteranceWhoseStopCannotBeWatchedStillGivesBackItsPlaceSoAWaitingCompletionIsSpoken() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        var handed = new ConcurrentLinkedQueue<Runnable>();
        var speech = Speech.on(convo, current, overlay, new ConcurrentLinkedQueue<>(), (turn, _) -> handed.add(turn));
        speech.starts();
        var completion = resumeInBackground(convo);
        awaitRows(convo.id, 2);
        overlay.awaitAReplyWaiting(1, "the completion spoke over the operator");
        speech.endsAsAnUtteranceUnstarted();
        // The operator's cancel lands before the turn registers its stop, which then starts that stop's action at once.
        assertTrue(abandonTurn(convo, current, overlay), "test precondition: the cancel found the utterance's turn");

        var failure = new AtomicReference<Throwable>();
        var turn = Thread.ofVirtual().start(() -> {
            try {
                TurnCancellation.callWithThreadsRefusedForTest(() -> {
                    Objects.requireNonNull(handed.poll(), "the utterance handed over no turn").run();
                    return null;
                });
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        assertTrue(turn.join(Duration.ofSeconds(30)), "the utterance's turn ends");
        completion.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertInstanceOf(OutOfMemoryError.class, failure.get(),
                "test precondition: endOnStop threw where the OS refused its action a thread");
        assertEquals(wireOf(List.of(CAPTURING, THINKING), completionSpoken(NEXT_TURN)), overlay.frames(),
                "the turn gave its place on the floor back, so the completion waiting on it was spoken");
        assertTheOverlayListensAgain(overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id));
        assertNull(current.get());
    }

    @Test
    void aSpeechStartWhileTheOverlaySpeaksASubagentsCompletionCutsItAndTheNextOneWaitsUntilTheSpeechIsDiscarded()
            throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        var synthStarted = new CountDownLatch(1);
        var synthRelease = new CountDownLatch(1);
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        overlay.openOn(convo, current, _ -> {
            synthStarted.countDown();
            await(synthRelease);
            return SPOKEN;
        });
        var speech = Speech.on(convo, current, overlay);
        var completion = resumeInBackground(convo);
        try {
            assertTrue(synthStarted.await(30, TimeUnit.SECONDS), "test precondition: the overlay speaks the completion");
            resumeInBackground(convo).awaitEnd();
            assertEquals(1, ConversationQueue.getQueueSize(convo.id), "test precondition: the next completion waits");
            speech.starts();
        } finally {
            synthRelease.countDown();
        }
        completion.awaitEnd();
        awaitRows(convo.id, 4);
        overlay.awaitAReplyWaiting(4, "the next completion spoke over the operator");

        speech.isDiscarded();
        overlay.awaitFrames(8);
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wire(THINKING, replied(VOICE_TURN, RESUMED), FLUSH, CAPTURING,
                THINKING, replied(NEXT_TURN), spoke(NEXT_TURN), turnComplete(NEXT_TURN)), overlay.frames(),
                "the sentence synthesizing at the speech start never plays");
        assertEquals(List.of("user " + ANNOUNCE, "user " + ANNOUNCE, "assistant " + RESUMED, "assistant " + REPLY),
                rows(convo.id), "the cut reply stays saved, with no stop marker");
        assertNull(current.get());
    }

    // --- a subagent's completion ready before a stop has ended the overlay's turn (JF-1234) ---

    @ParameterizedTest
    @ValueSource(strings = {"flush", "turn_complete"})
    void aCompletionReadyBeforeAQueueClearHasEndedTheOverlaysTurnIsSpokenOnlyOnceItHas(String held) throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, RESUMED);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var ending = overlay.hold("flush".equals(held) ? FLUSH : turnComplete(VOICE_TURN));
        var resume = resumeInBackground(convo);
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            var turn = startVoiceTurn(convo, cancel, current, overlay);
            awaitQueueSize(convo.id, 1);
            assertEquals(1, ConversationQueue.clearWaiting(convo.id, null, null));
            ending.awaitReached();
            turn.awaitEnd();
            int sent = overlay.frames().size();
            release.countDown();
            assertNoCompletionIsSpokenYet(convo, 2, overlay, sent);
        } finally {
            release.countDown();
            ending.release();
        }
        resume.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(heard(ASK), FLUSH, turnComplete(VOICE_TURN)), completionSpoken(NEXT_TURN)),
                overlay.frames(), "a flush behind the completion's frames would cut its playback");
        assertTheOverlayListensAgain(overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id));
        assertEquals(1, calls.get());
    }

    @Test
    void aCompletionThatRunsAfterAStopFromChatDroppedTheWaitingUtteranceIsSpokenOnlyOnceTheOverlaysTurnHasEnded()
            throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldReply(reached, release, REPLY);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var flush = overlay.hold(FLUSH);
        var stopped = resumeInBackground(convo);
        VoiceTurn next;
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the completion asked the model");
            var turn = startVoiceTurn(convo, cancel, current, overlay);
            awaitQueueSize(convo.id, 1);
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "voice"));
            flush.awaitReached();
            turn.awaitEnd();
            // The stopped completion's own model call is still open, and says nothing once it answers.
            int sent = overlay.frames().size();
            next = resumeAnsweredAtOnce(convo);
            assertNoCompletionIsSpokenYet(convo, 4, overlay, sent);
        } finally {
            release.countDown();
            flush.release();
        }
        stopped.awaitEnd();
        next.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(heard(ASK), FLUSH, turnComplete(VOICE_TURN)), completionSpoken(NEXT_TURN)),
                overlay.frames());
        assertTheOverlayListensAgain(overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + ConversationService.STOP_MARKER_CONTENT,
                "user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id));
        assertEquals(2, calls.get());
    }

    @Test
    void aCompletionThatRunsAfterAStopOfTheOverlaysTurnIsSpokenOnlyOnceThatTurnHasEnded() throws Exception {
        var convo = seedConversation("voice");
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = reachedThenHeldAfterFirstToken(reached, release);
        var cancel = new AtomicBoolean();
        var current = new AtomicReference<>(cancel);
        var overlay = new RecordingOverlay();
        var flush = overlay.hold(FLUSH);
        var turn = startVoiceTurn(convo, cancel, current, overlay);
        VoiceTurn completion;
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the turn asked the model");
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "voice"));
            flush.awaitReached();
            turn.awaitEnd();
            int sent = overlay.frames().size();
            completion = resumeAnsweredAtOnce(convo);
            assertNoCompletionIsSpokenYet(convo, 4, overlay, sent);
        } finally {
            release.countDown();
            flush.release();
        }
        completion.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(heard(ASK), FLUSH, turnComplete(VOICE_TURN)), completionSpoken(NEXT_TURN)),
                overlay.frames());
        assertTheOverlayListensAgain(overlay.frames());
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT,
                "user " + ANNOUNCE, "assistant " + RESUMED), rows(convo.id));
        assertEquals(2, calls.get());
    }

    @Test
    void aCompletionThatRunsAfterAStopOfTheOneBeingSpokenIsSpokenOnlyOnceThatOnesTurnHasEnded() throws Exception {
        var convo = seedConversation("voice");
        seedAnnounce(convo);
        var synthStarted = new CountDownLatch(1);
        var synthRelease = new CountDownLatch(1);
        var current = new AtomicReference<AtomicBoolean>();
        var overlay = new RecordingOverlay();
        overlay.openOn(convo, current, _ -> {
            synthStarted.countDown();
            await(synthRelease);
            return SPOKEN;
        });
        var flush = overlay.hold(FLUSH);
        var spoken = resumeInBackground(convo);
        VoiceTurn next;
        try {
            assertTrue(synthStarted.await(30, TimeUnit.SECONDS), "test precondition: the overlay speaks a completion");
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "voice"));
            flush.awaitReached();
            synthRelease.countDown();
            spoken.awaitEnd();
            int sent = overlay.frames().size();
            next = resumeAnsweredAtOnce(convo);
            assertNoCompletionIsSpokenYet(convo, 4, overlay, sent);
        } finally {
            synthRelease.countDown();
            flush.release();
        }
        next.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(wireOf(List.of(THINKING, replied(VOICE_TURN), FLUSH, turnComplete(VOICE_TURN)),
                completionSpoken(NEXT_TURN)), overlay.frames());
        assertTheOverlayListensAgain(overlay.frames());
        assertEquals(List.of("user " + ANNOUNCE, "assistant " + REPLY, "user " + ANNOUNCE, "assistant " + RESUMED),
                rows(convo.id));
        assertEquals(2, calls.get());
    }

    // --- a web turn's Stop keeps the queue (JF-227) ---

    @Test
    void aStopOfAWebTurnLeavesTheTwoMessagesQueuedBehindItToRunInTheOrderTheyWereSent() throws Exception {
        var convo = seedConversation("web");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var tokens = new CountDownLatch(1);
        var queuedAnswers = new CopyOnWriteArrayList<String>();
        AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, ASK, new AtomicBoolean(),
                callbacks(_ -> tokens.countDown(), _ -> { }), null, null);
        assertTrue(tokens.await(30, TimeUnit.SECONDS), "test precondition: the answer is streaming");
        for (var text : List.of(NEXT, THIRD)) {
            var answered = new CountDownLatch(1);
            AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, text, new AtomicBoolean(),
                    callbacks(_ -> { }, content -> {
                        queuedAnswers.add(content);
                        answered.countDown();
                    }), null, null);
            assertTrue(answered.await(30, TimeUnit.SECONDS), "test precondition: " + text + " queued");
        }
        assertEquals(QueueSnapshots.snapshot(true, 2, true, false, List.of(
                        QueueSnapshots.view(NEXT, List.of(), 1),
                        QueueSnapshots.view(THIRD, List.of(), 2)), 0),
                QueueSnapshots.read(convo.id, "web"), "Stop shows, and keeps both messages waiting");
        try {
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "web"));
        } finally {
            release.countDown();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of(QUEUED, QUEUED), queuedAnswers);
        assertEquals(List.of("user " + ASK, "assistant Hel\n\n" + ConversationService.STOPPED_REPLY_NOTE, "user " + NEXT,
                "assistant " + REPLY, "user " + THIRD, "assistant " + REPLY), rows(convo.id));
        assertEquals(3, calls.get());
    }

    // --- a restart warns the chats it cuts off (JF-1766) ---

    @Test
    void aRestartEndsAWebAndATelegramReplyWithTheWarningKeepsTheWebTextAndRunsNothingThatWaits() throws Exception {
        var spawned = new CopyOnWriteArrayList<RestartService.Plan>();
        var web = seedConversation("web");
        var telegram = seedConversation("telegram");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        rest = heldAfterFirstToken(release);
        var webText = new CountDownLatch(1);
        var turn = new RecordingSink();
        var queued = new RecordingSink();
        try {
            AgentRunner.runStreaming(web.agent, web.id, "web", web.peerId, ASK, new AtomicBoolean(),
                    callbacks(_ -> webText.countDown(), _ -> { }), null, null);
            streamOnChannel(telegram, ASK, turn);
            assertTrue(webText.await(30, TimeUnit.SECONDS), "test precondition: the web answer is streaming");
            turn.awaitEvent("update Hel");
            // It names no sender, so it waits rather than interrupts.
            streamOnChannel(telegram, NEXT, queued, new RecordingSink());
            queued.awaitEnd();
            RestartService.spawnerForTest = spawned::add;

            RestartService.requestRestart(null, null);

            assertEquals(1, spawned.size(), "the restart waits for no reply");
            assertEquals(List.of("user " + ASK, "assistant Hel\n\n" + RestartWarning.RESTARTING), rows(web.id));
            assertEquals(List.of("user " + ASK, "assistant " + RestartWarning.RESTARTING), rows(telegram.id));
            release.countDown();
            turn.awaitEnd();
            assertEquals(List.of("update Hel", "stop " + RestartWarning.RESTARTING), turn.events());
            assertEquals(List.of(NEXT), QueueSnapshots.waiting(telegram.id).stream().map(q -> q.text()).toList(),
                    "what waits runs after the next boot, not into the stop");
            assertEquals(2, calls.get());
        } finally {
            release.countDown();
            RestartService.spawnerForTest = null;
            RestartService.resetHandOffForTest();
            Files.deleteIfExists(SystemEvents.file());
            ConversationQueue.forgetForTest(web.id);
            ConversationQueue.forgetForTest(telegram.id);
        }
    }

    @Test
    void aRestartInTheMiddleOfAStepSaysItMayBeDoneAndTheAgentAskedAgainIsToldWhichStepAndSeesWhatItHadFinished()
            throws Exception {
        var convo = seedConversation("telegram");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        ToolRegistry.publish(List.of(noop("book_table"), slowStep(entered, release), readOnly("read_menu")));
        first = exchange -> LlmReplyFixture.send(exchange, oneCall("book_table").replace("call_1", "call_0"));
        var later = new AtomicInteger();
        rest = exchange -> LlmReplyFixture.send(exchange,
                later.getAndIncrement() == 0 ? twoCalls("read_menu", "slow_step") : FINAL_REPLY);
        var turn = new RecordingSink();
        var again = new RecordingSink();
        RestartService.spawnerForTest = _ -> { };
        try {
            streamOnChannel(convo, ASK, turn);
            assertTrue(entered.await(30, TimeUnit.SECONDS), "test precondition: the slow step runs");

            RestartService.requestRestart(null, null);

            assertEquals("stop " + RestartWarning.RESTARTING + " Its last step may already be done.",
                    turn.events().getLast(), "a customer is not shown a tool's name");
            var marker = RestartWarning.RESTARTING + " Its last step may already be done.";
            assertEquals("assistant " + marker, rows(convo.id).getLast());

            release.countDown();
            turn.awaitEnd();
            ConversationQueue.forgetForTest(convo.id);
            streamOnChannel(convo, ASK, again);
            again.awaitEnd();

            assertEquals("seal " + REPLY, again.events().getLast());
            var history = JsonParser.parseString(requests.getLast()).getAsJsonObject().getAsJsonArray("messages")
                    .asList().stream().map(JsonElement::getAsJsonObject).toList();
            assertEquals(List.of("call_0"), history.stream().filter(m -> m.has("tool_call_id"))
                    .map(m -> m.get("tool_call_id").getAsString()).toList(), "the finished step's result is there");
            assertTrue(history.stream().anyMatch(m -> "assistant".equals(m.get("role").getAsString())
                    && m.has("content") && m.get("content").toString().contains(marker)), history::toString);
            var beside = history.getLast().get("content").getAsString();
            assertTrue(beside.contains(CutOffSteps.HEADING + "\nA restart cut off a reply of yours while this call was "
                    + "running, so its result was never seen:\n- slow_step {}\n\nThe user's newest message above"),
                    () -> "the note names the step, and not read_menu, which only reads: " + beside);
        } finally {
            release.countDown();
            RestartService.spawnerForTest = null;
            RestartService.resetHandOffForTest();
            Files.deleteIfExists(SystemEvents.file());
            ConversationQueue.forgetForTest(convo.id);
        }
    }

    // --- in a group chat a member's /stop stops only the reply to their own message (JF-237) ---

    private static final String GROUP = "-1001234567";

    /** The turn text a Telegram group message becomes, as the inbound turn builds it. */
    private static String groupText(String text, String name, String id) {
        return AgentRunner.telegramSenderAttributed(text, "supergroup", name, id);
    }

    @Test
    void inATelegramGroupAMembersStopLeavesAnotherMembersReplyRunningAndTheOwnersStopsIt() throws Exception {
        var convo = seedConversation("telegram", provider, GROUP);
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var memberReply = new RecordingSink();
        var ownerReply = new RecordingSink();
        streamInGroup(convo, groupText(ASK, "Bea", "7"), turn, "7", false);
        turn.awaitEvent("update Hel");
        try {
            streamInGroup(convo, groupText("/stop", "Ada", "42"), memberReply, "42", false);

            assertEquals(List.of("seal In group chats, you can only stop a reply to your own message."),
                    memberReply.events());
            assertEquals(List.of("update Hel"), turn.events(), "the reply keeps running");
            assertTrue(ConversationQueue.isBusy(convo.id));

            streamInGroup(convo, groupText("/stop", "Owner", "99"), ownerReply, "99", true);
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("seal Stopped."), ownerReply.events());
        assertEquals(List.of("update Hel", "stop null"), turn.events());
        assertEquals(List.of("user " + groupText(ASK, "Bea", "7"),
                "assistant " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
    }

    @Test
    void inATelegramGroupAMembersStopStopsTheReplyToTheirOwnMessage() throws Exception {
        var convo = seedConversation("telegram", provider, GROUP);
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var stopReply = new RecordingSink();
        streamInGroup(convo, groupText(ASK, "Bea", "7"), turn, "7", false);
        turn.awaitEvent("update Hel");
        try {
            streamInGroup(convo, groupText("/stop", "Bea", "7"), stopReply, "7", false);
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("seal Stopped."), stopReply.events());
        assertEquals(List.of("update Hel", "stop null"), turn.events());
    }

    @Test
    void aGroupMembersStopWithNothingRunningAnswersNothingToStopAndRevealsNoOneElsesMessage() throws Exception {
        var convo = seedConversation("telegram", provider, GROUP);
        var reply = new RecordingSink();

        streamInGroup(convo, groupText("/stop", "Ada", "42"), reply, "42", false);

        assertEquals(List.of("seal Nothing to stop."), reply.events());
    }

    @Test
    void inATelegramGroupTheReactorsStopStopsTheTurnTheirReactionStartedAndAnotherMembersIsRefused()
            throws Exception {
        var convo = seedConversation("telegram", provider, GROUP);
        var token = "channel-stop-reaction-" + System.nanoTime();
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        first = exchange -> {
            reached.countDown();
            release.await(30, TimeUnit.SECONDS);
            LlmReplyFixture.send(exchange, FINAL_REPLY);
        };
        var memberReply = new RecordingSink();
        var reactorReply = new RecordingSink();
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            try {
                assertEquals(TelegramReactionNotifier.NOTIFY_OWN, TelegramReactionNotifier.reactionNotifyMode(),
                        "test precondition: the default policy, under which a reaction to the bot's message runs");
                TelegramChannel.forToken(token).recordSentForTest(GROUP, 5);
                var reaction = new TelegramReactionNotifier.ReactionDelta(GROUP, "supergroup", 5, "7", "@bea",
                        List.of("👍"), List.of());
                onFreshThread(() -> TelegramReactionNotifier.handleReaction(convo.agent, token, "99", reaction));
                assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the reaction's turn runs");
                try {
                    streamInGroup(convo, groupText("/stop", "Ada", "42"), memberReply, "42", false);

                    assertEquals(List.of("seal In group chats, you can only stop a reply to your own message."),
                            memberReply.events());
                    assertTrue(ConversationQueue.isBusy(convo.id), "the reaction's turn keeps running");

                    streamInGroup(convo, groupText("/stop", "Bea", "7"), reactorReply, "7", false);
                } finally {
                    release.countDown();
                }
                AwaitFixture.awaitIdle(convo.id);
                // A turn the stop missed sends its reply after it lets the conversation go; unawaited, the send
                // would find the token's client cleared and go to the real Telegram API.
                if (!List.of("seal Stopped.").equals(reactorReply.events())) awaitSentTexts(telegram, 1);

                assertEquals(List.of("seal Stopped."), reactorReply.events());
                assertEquals(List.of("user [reaction] @bea reacted 👍 to message 5.",
                        "assistant " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
            } finally {
                release.countDown();
                TelegramChannel.clearForTest(token);
            }
        }
    }

    private static void streamInGroup(Conversation convo, String text, ChannelStreamingSink sink, String senderId,
                                      boolean fromOwner) throws InterruptedException {
        streamInGroup(convo, text, sink, new RecordingSink(), senderId, fromOwner);
    }

    private static void streamInGroup(Conversation convo, String text, ChannelStreamingSink sink,
                                      ChannelStreamingSink drained, String senderId, boolean fromOwner)
            throws InterruptedException {
        onFreshThread(() -> DangerousActionGate.withOwnerInitiated(fromOwner, convo.channelType, convo.peerId,
                () -> DangerousActionGate.withSender(senderId, () -> {
                    AgentRunner.processInboundForAgentStreaming(convo.agent, convo.channelType, convo.peerId, text,
                            sinks(sink, drained));
                    return null;
                })));
    }

    // --- Telegram interrupt (JF-1399) ---

    @Test
    void aSecondTelegramMessageFromTheSameSenderStopsTheReplyAndBothAreAnswered() throws Exception {
        var convo = seedConversation("telegram");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var next = new RecordingSink();
        var answer = new RecordingSink();
        try {
            streamInGroup(convo, ASK, turn, "4242", true);
            turn.awaitEvent("update Hel");
            streamInGroup(convo, NEXT, next, answer, "4242", true);
            next.awaitEnd();
            turn.awaitEnd();
        } finally {
            release.countDown();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("update Hel", "retract"), turn.events(),
                "taken back with no notice, since the new message's turn answers both");
        assertEquals(List.of("seal "), next.events(), "it runs next, so it is never told it was queued");
        answer.awaitEnd();
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), answer.events(),
                "its answer streams into a reply of its own, as an answer given at once does (JF-1404)");
        assertTrue(answer.typing, "with the typing cue while it is written");
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.INTERRUPT_MARKER_CONTENT, "user " + NEXT,
                "assistant " + REPLY), rows(convo.id));
        assertEquals(UNANSWERED, noteTheModelGot(), "JF-1821: the model is told that both are still open");
    }

    @ParameterizedTest
    @ValueSource(strings = {"telegram", "slack", "whatsapp"})
    void aSubagentsCompletionWaitsForTheReplyToThePersonWhoStartedIt(String channel) throws Exception {
        // The subagent's thread inherits the sender, so its wake carries the same id as the message being answered.
        var convo = seedConversation(channel);
        if ("whatsapp".equals(channel)) bindWhatsApp(convo.agent, true);
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        try {
            streamInGroup(convo, ASK, turn, "4242", true);
            turn.awaitEvent("update Hel");
            var notice = SeparateTx.run(() -> BackgroundCompletion.post(Conversation.findById(convo.id), "The subagent finished.",
                    SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE, "{}").id);
            onFreshThread(() -> DangerousActionGate.withSender("4242", () -> {
                BackgroundCompletion.wake(convo.agent, convo, notice, true);
                return null;
            }));
            assertEquals(1, ConversationQueue.getQueueSize(convo.id), "the completion waits");
            assertEquals(List.of("update Hel"), turn.events(), "and stops nothing");
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals("seal Hello", turn.events().getLast(), "the person's own question is answered");
        assertEquals(List.of("user " + ASK, "user The subagent finished.", "assistant Hello", "assistant " + REPLY),
                rows(convo.id), "in the order saved: the completion came in while the question was being answered");
    }

    /** What the newest turn is told beside {@link #NEXT} when it cut in on the reply to {@link #ASK}. */
    private static final String UNANSWERED = """
            ## Messages not answered yet
            The user sent these 2 messages one after the other, and none has an answer yet: each came in while you were \
            answering the one before it. Read them as if they had been sent together, as one message, and reply to that:
            1. %s
            2. %s
            """.formatted(ASK, NEXT);

    /** The unanswered messages' note in the newest request's trailing message; empty when it has none. */
    private String noteTheModelGot() {
        var messages = JsonParser.parseString(requests.getLast()).getAsJsonObject().getAsJsonArray("messages");
        var beside = messages.get(messages.size() - 1).getAsJsonObject().get("content").getAsString();
        int at = beside.indexOf(UnansweredMessages.HEADING);
        return at < 0 ? "" : beside.substring(at);
    }

    @Test
    void aStepRunningWhenTheNextMessageCutInIsNamedSoThatTheAgentLooksBeforeItMakesTheCallAgain() throws Exception {
        var convo = seedConversation("telegram");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        ToolRegistry.publish(List.of(slowStep(entered, release), readOnly("read_menu")));
        first = exchange -> LlmReplyFixture.send(exchange, twoCalls("read_menu", "slow_step"));
        var turn = new RecordingSink();
        var answer = new RecordingSink();
        try {
            streamInGroup(convo, ASK, turn, "4242", true);
            assertTrue(entered.await(30, TimeUnit.SECONDS), "test precondition: the slow step runs");
            streamInGroup(convo, NEXT, new RecordingSink(), answer, "4242", true);
            answer.awaitEnd();
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(UNANSWERED + """

                ## A step their next message cut off
                This call of yours was running when the user's next message came in, so its result was never seen:
                - slow_step {}
                It may already have worked, in whole or in part, and nobody asked for it to be done twice. Before you \
                make it again, make a call that only reads, to see whether its change is already there. If any of it \
                is, do not make the call again. If none of it is, make it. If you cannot tell, ask the user.
                """, noteTheModelGot(), "and not read_menu, which only reads");
    }

    @Test
    void aMessageSentOnceBothWereAnsweredIsToldOfNoneStillOpen() throws Exception {
        var convo = seedConversation("telegram");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var answer = new RecordingSink();
        var later = new RecordingSink();
        try {
            streamInGroup(convo, ASK, turn, "4242", true);
            turn.awaitEvent("update Hel");
            streamInGroup(convo, NEXT, new RecordingSink(), answer, "4242", true);
            answer.awaitEnd();
        } finally {
            release.countDown();
        }
        AwaitFixture.awaitIdle(convo.id);
        streamInGroup(convo, THIRD, later, "4242", true);
        later.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals("", noteTheModelGot());
    }

    @Test
    void withInterruptTurnedOffASecondTelegramMessageWaitsForTheReply() throws Exception {
        var convo = seedConversation("telegram");
        // Committed apart from this class's open transaction, which would hold the row the turn then writes.
        assertTrue(SeparateTx.run(() -> ConversationService.setNewMessageInterrupts(convo.id, false)));
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var next = new RecordingSink();
        var answer = new RecordingSink();
        try {
            streamInGroup(convo, ASK, turn, "4242", true);
            turn.awaitEvent("update Hel");
            streamInGroup(convo, NEXT, next, answer, "4242", true);
            next.awaitEnd();
            assertEquals(List.of("update Hel"), turn.events(), "the reply goes on");
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("seal " + QUEUED), next.events());
        answer.awaitEnd();
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), answer.events(), "the message that waited has its answer streamed too");
        assertEquals(List.of("user " + ASK, "assistant Hello", "user " + NEXT, "assistant " + REPLY), rows(convo.id),
                "the first reply finished whole, the held stream's");
    }

    @Test
    void inATelegramGroupAnotherMembersMessageWaitsAndTheAskersOwnStopsTheReply() throws Exception {
        var convo = seedConversation("telegram", provider, "-100500");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var other = new RecordingSink();
        var otherAnswer = new RecordingSink();
        var own = new RecordingSink();
        var ownAnswer = new RecordingSink();
        try {
            streamInGroup(convo, ASK, turn, "4242", false);
            turn.awaitEvent("update Hel");
            streamInGroup(convo, NEXT, other, otherAnswer, "5151", false);
            other.awaitEnd();
            assertEquals(List.of("update Hel"), turn.events(), "another member's message stops nothing");

            streamInGroup(convo, THIRD, own, ownAnswer, "4242", false);
            own.awaitEnd();
            turn.awaitEnd();
        } finally {
            release.countDown();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("update Hel", "retract"), turn.events());
        assertEquals(List.of("seal " + QUEUED), other.events());
        assertEquals(List.of("seal "), own.events());
        ownAnswer.awaitEnd();
        otherAnswer.awaitEnd();
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), ownAnswer.events());
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), otherAnswer.events(), "each member's answer streams into its own reply");
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.INTERRUPT_MARKER_CONTENT, "user " + THIRD,
                "assistant " + REPLY, "user " + NEXT, "assistant " + REPLY), rows(convo.id),
                "the asker's message ran first, and the other member's kept its place behind it");
    }

    @Test
    void aSecondTelegramMessageFromTheSameSenderWithdrawsTheConfirmationItsTurnWaitsOn() throws Exception {
        var peer = "777001";
        var convo = seedConversation("telegram", provider, peer);
        var token = "channel-stop-confirm-" + System.nanoTime();
        bindTelegram(convo, token);
        first = exchange -> LlmReplyFixture.send(exchange, confirmationCall(CONFIRM_QUESTION));
        var turn = new RecordingSink();
        var next = new RecordingSink();
        var answer = new RecordingSink();
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            try {
                streamInGroup(convo, ASK, turn, peer, true);
                AwaitFixture.await().untilAsserted(() -> assertEquals(1, telegram.countRequests("sendMessage")));
                var prompt = telegramBodies(telegram, "sendMessage").getFirst();
                assertEquals(CONFIRM_PROMPT, prompt.get("text").getAsString(), "test precondition: the question is asked");
                var approvalId = prompt.getAsJsonObject("reply_markup").getAsJsonArray("inline_keyboard").get(0)
                        .getAsJsonArray().get(0).getAsJsonObject().get("callback_data").getAsString()
                        .substring("a:o:".length());

                streamInGroup(convo, NEXT, next, answer, peer, true);
                next.awaitEnd();
                turn.awaitEnd();
                AwaitFixture.awaitIdle(convo.id);
                // The stop's own thread retires the question, after the answer it completed.
                AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(CONFIRM_PROMPT + "\n\n⏲ No answer in time."),
                        telegramBodies(telegram, "editMessageText").stream().map(b -> b.get("text").getAsString())
                                .toList()));

                assertFalse(TelegramApprovalService.isPending(approvalId), "a later tap answers nothing");
                assertEquals(List.of("retract"), turn.events(),
                        "the turn waiting on the question is taken back, as the new message's turn answers both");
                assertEquals(List.of("seal "), next.events());
                answer.awaitEnd();
                assertEquals(List.of("update " + REPLY, "seal " + REPLY), answer.events());
                assertEquals(2, calls.get(), "the stopped turn asks the model nothing more");
                assertEquals(List.of("user " + ASK, "assistant " + ConversationService.INTERRUPT_MARKER_CONTENT,
                        "user " + NEXT, "assistant " + REPLY), rows(convo.id));
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }
    }

    @Test
    void aSecondSlackMessageFromTheSameSenderStopsTheReplyAndBothAreAnswered() throws Exception {
        var convo = seedConversation("slack");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var next = new RecordingSink();
        var answer = new RecordingSink();
        try {
            streamInGroup(convo, ASK, turn, "U42", true);
            turn.awaitEvent("update Hel");
            streamInGroup(convo, NEXT, next, answer, "U42", true);
            next.awaitEnd();
            turn.awaitEnd();
        } finally {
            release.countDown();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("update Hel", "retract"), turn.events(), "JF-1403: Slack interrupts as Telegram does");
        assertEquals(List.of("seal "), next.events());
        answer.awaitEnd();
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), answer.events());
        assertTrue(answer.typing);
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.INTERRUPT_MARKER_CONTENT, "user " + NEXT,
                "assistant " + REPLY), rows(convo.id));
        assertEquals(UNANSWERED, noteTheModelGot(), "JF-1821: the model is told that both are still open");
    }

    @Test
    void aSlackMessageInAnotherThreadWaitsAndOneInTheSameThreadStopsTheReply() throws Exception {
        var convo = seedConversation("slack");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var elsewhere = new RecordingSink();
        var elsewhereAnswer = new RecordingSink();
        var same = new RecordingSink();
        var sameAnswer = new RecordingSink();
        try {
            streamInThread(convo, ASK, turn, "U42", "1700.0001");
            turn.awaitEvent("update Hel");
            streamInThread(convo, NEXT, elsewhere, elsewhereAnswer, "U42", "1700.0002");
            elsewhere.awaitEnd();
            assertEquals(List.of("update Hel"), turn.events(), "a message in another thread stops nothing (JF-1403)");

            streamInThread(convo, THIRD, same, sameAnswer, "U42", "1700.0001");
            same.awaitEnd();
            turn.awaitEnd();
        } finally {
            release.countDown();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("update Hel", "retract"), turn.events());
        assertEquals(List.of("seal " + QUEUED), elsewhere.events());
        assertEquals(List.of("seal "), same.events());
        sameAnswer.awaitEnd();
        elsewhereAnswer.awaitEnd();
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), sameAnswer.events());
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), elsewhereAnswer.events(),
                "the message that waited in another thread has its answer streamed into that thread's reply");
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.INTERRUPT_MARKER_CONTENT, "user " + THIRD,
                "assistant " + REPLY, "user " + NEXT, "assistant " + REPLY), rows(convo.id));
    }

    @Test
    void inASlackChannelAnotherMembersMessageWaits() throws Exception {
        var convo = seedConversation("slack");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var other = new RecordingSink();
        var otherAnswer = new RecordingSink();
        try {
            streamInGroup(convo, ASK, turn, "U42", false);
            turn.awaitEvent("update Hel");
            streamInGroup(convo, NEXT, other, otherAnswer, "U51", false);
            other.awaitEnd();
            assertEquals(List.of("update Hel"), turn.events(), "another member's message stops nothing");
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("seal " + QUEUED), other.events());
        otherAnswer.awaitEnd();
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), otherAnswer.events());
    }

    @Test
    void aSecondWhatsAppMessageFromTheSameSenderWaitsWhileTheConnectionsInterruptIsOff() throws Exception {
        var convo = seedConversation("whatsapp");
        bindWhatsApp(convo.agent, false);
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var next = new RecordingSink();
        var answer = new RecordingSink();
        try {
            streamInGroup(convo, ASK, turn, "15550001111", true);
            turn.awaitEvent("update Hel");
            streamInGroup(convo, NEXT, next, answer, "15550001111", true);
            next.awaitEnd();
            assertEquals(List.of("update Hel"), turn.events(), "the first reply goes on");
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("seal " + QUEUED), next.events());
        answer.awaitEnd();
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), answer.events(), "WhatsApp's sink sends it whole at the seal, with its typing cue");
        assertTrue(answer.typing);
    }

    @Test
    void aSecondWhatsAppMessageFromTheSameSenderStopsTheReplyOnceTheConnectionsInterruptIsOn() throws Exception {
        var convo = seedConversation("whatsapp");
        bindWhatsApp(convo.agent, true);
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var next = new RecordingSink();
        var answer = new RecordingSink();
        try {
            streamInGroup(convo, ASK, turn, "15550001111", false);
            turn.awaitEvent("update Hel");
            streamInGroup(convo, NEXT, next, answer, "15550001111", false);
            next.awaitEnd();
            turn.awaitEnd();
        } finally {
            release.countDown();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("update Hel", "retract"), turn.events());
        assertEquals(List.of("seal "), next.events(), "it runs next, so it is never told it was queued");
        answer.awaitEnd();
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), answer.events());
        assertTrue(answer.typing, "with the typing cue while it is written");
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.INTERRUPT_MARKER_CONTENT, "user " + NEXT,
                "assistant " + REPLY), rows(convo.id));
        assertEquals(UNANSWERED, noteTheModelGot(), "the model is told that both are still open");
    }

    @Test
    void aWhatsAppReplyStoppedByItsSendersNextMessageSendsNothingAndOneReplyAnswersBoth() {
        var convo = seedConversation("whatsapp");
        bindWhatsApp(convo.agent, true);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        ToolRegistry.publish(List.of(slowStep(entered, release)));
        first = exchange -> LlmReplyFixture.send(exchange, oneCall("slow_step"));
        var whatsapp = new RecordingWhatsApp();
        EventLogger.captureMatchingForTest(e -> convo.agent.name.equals(e.agentId()), heard -> {
            try {
                streamInGroup(convo, ASK, whatsAppSink(whatsapp, convo, "wamid.A"), "15550001111", false);
                assertTrue(entered.await(30, TimeUnit.SECONDS), "test precondition: the slow step runs");
                try {
                    streamInGroup(convo, NEXT, whatsAppSink(whatsapp, convo, "wamid.B"),
                            whatsAppSink(whatsapp, convo, "wamid.B"), "15550001111", false);
                    AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(REPLY), whatsapp.sent(),
                            "one reply, with no queued notice before it"));
                } finally {
                    release.countDown();
                }
                awaitLogged(heard, CANCEL_CHECK_LOG);
                sendsNothingMore(() -> assertEquals(List.of(REPLY), whatsapp.sent(), "the stopped turn sent nothing"));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of(REPLY), whatsapp.sent());
    }

    @Test
    void inAWhatsAppGroupAnotherMembersMessageWaitsThoughTheConnectionsInterruptIsOn() throws Exception {
        var convo = seedConversation("whatsapp");
        bindWhatsApp(convo.agent, true);
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var other = new RecordingSink();
        var otherAnswer = new RecordingSink();
        try {
            streamInGroup(convo, ASK, turn, "15550001111", false);
            turn.awaitEvent("update Hel");
            streamInGroup(convo, NEXT, other, otherAnswer, "15550002222", false);
            other.awaitEnd();
            assertEquals(List.of("update Hel"), turn.events(), "another member's message stops nothing");
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("seal " + QUEUED), other.events());
        otherAnswer.awaitEnd();
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), otherAnswer.events());
    }

    private static WhatsAppStreamingSink whatsAppSink(RecordingWhatsApp channel, Conversation convo, String messageId) {
        return new WhatsAppStreamingSink(channel, convo.peerId, convo.agent, messageId);
    }

    /** The agent's WhatsApp connection, whose setting decides whether a new message interrupts (JF-1823). */
    private static void bindWhatsApp(Agent agent, boolean newMessageInterrupts) {
        var binding = new WhatsAppBinding();
        binding.agent = agent;
        binding.newMessageInterrupts = newMessageInterrupts;
        binding.save();
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    @Test
    void theTurnAnsweringASlackInterruptShowsTheThreadsStatusWhileItsToolRunsAndOnlyItsOwnEndClearsIt()
            throws Exception {
        // Every sink of the thread writes its one status line, and the reply taken back clears it only once the answer
        // has shown its own: the order in which, live, the answer's status was gone before its tools ran (JF-1454).
        var convo = seedConversation("slack");
        var thread = "1700.0001";
        var slack = new SlackThread("turn", "answer");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var later = new AtomicInteger();
        rest = exchange -> LlmReplyFixture.send(exchange,
                later.getAndIncrement() == 0 ? oneCall("lookup") : FINAL_REPLY);
        var turn = new RecordingSink(slack.sink("turn", thread));
        var next = new RecordingSink(slack.sink("next", thread));
        var answer = new RecordingSink(slack.sink("answer", thread));
        var statusWhileTheToolRan = new AtomicReference<String>();
        ToolRegistry.publish(List.of(tool("lookup", () -> {
            await(turn.ended);
            await(next.ended);
            statusWhileTheToolRan.set(slack.statuses().getLast());
        })));
        try {
            streamInThread(convo, ASK, turn, "U42", thread);
            turn.awaitEvent("update Hel");
            streamInThread(convo, NEXT, next, answer, "U42", thread);
            answer.awaitEnd();
        } finally {
            release.countDown();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("update Hel", "retract"), turn.events());
        assertEquals(List.of("seal "), next.events());
        assertEquals(List.of("tool lookup", "update " + REPLY, "seal " + REPLY), answer.events(),
                "the tool's progress reaches the answer's sink");
        assertEquals("answer is typing...", statusWhileTheToolRan.get(),
                "the answer's status shows while its tool runs, the reply taken back and the message's own sink ended");
        var statuses = slack.statuses();
        assertEquals(List.of("answer is typing...", "answer "),
                statuses.subList(statuses.indexOf("answer is typing..."), statuses.size()),
                "only the answer's end clears its status");
        assertEquals(List.of("status is typing...", "start Hel", "end stream", "delete ts-turn"), slack.of("turn"),
                "the reply is taken back without touching the status the newer sinks own");
        assertEquals(List.of("status is typing...", "start " + REPLY, "end stream", "status "), slack.of("answer"));
    }

    // --- an interrupting message whose own request is not saved yet (JF-1791) ---

    @Test
    void aMessageSentBeforeItsSendersInterruptingOneIsSavedLeavesThatOneToBeAnsweredAndRunsNext() throws Exception {
        var convo = seedConversation("telegram");
        var release = new CountDownLatch(1);
        var saving = new CountDownLatch(1);
        var save = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        rest = numberedReplies();
        var turn = new RecordingSink();
        var next = new RecordingSink();
        var nextAnswer = new RecordingSink();
        var third = new RecordingSink();
        var thirdAnswer = new RecordingSink();
        Runnable unobserve = null;
        try {
            streamInGroup(convo, ASK, turn, "4242", true);
            turn.awaitEvent("update Hel");
            unobserve = holdRequestSaves(convo, saving, save);
            streamInGroup(convo, NEXT, next, nextAnswer, "4242", true);
            assertTrue(saving.await(30, TimeUnit.SECONDS), "test precondition: the first message's turn is about to save it");

            streamInGroup(convo, THIRD, third, thirdAnswer, "4242", true);
            third.awaitEnd();
        } finally {
            save.countDown();
            release.countDown();
            if (unobserve != null) unobserve.run();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.INTERRUPT_MARKER_CONTENT, "user " + NEXT,
                "assistant Reply 1", "user " + THIRD, "assistant Reply 2"), rows(convo.id));
        assertEquals(List.of("seal "), third.events(), "it runs next, so it is never told it was queued");
        nextAnswer.awaitEnd();
        thirdAnswer.awaitEnd();
        assertEquals(List.of("update Reply 1", "seal Reply 1"), nextAnswer.events());
        assertEquals(List.of("update Reply 2", "seal Reply 2"), thirdAnswer.events());
    }

    @Test
    void aMessageSentBeforeItsSendersWaitingOnesAreSavedTogetherLeavesBothToBeAnsweredAndRunsNext() throws Exception {
        var convo = seedConversation("telegram", provider, GROUP);
        var release = new CountDownLatch(1);
        var saving = new CountDownLatch(1);
        var save = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        rest = numberedReplies();
        var later = "And the tides?";
        var turn = new RecordingSink();
        var batchAnswer = new RecordingSink();
        var last = new RecordingSink();
        var lastAnswer = new RecordingSink();
        Runnable unobserve = null;
        try {
            streamInGroup(convo, ASK, turn, "7", false);
            turn.awaitEvent("update Hel");
            // Each waits for the one before to join the line, as InboundOrder has a channel's messages do.
            streamInGroup(convo, NEXT, new RecordingSink(), "42", false);
            awaitQueueSize(convo.id, 1);
            streamInGroup(convo, THIRD, new RecordingSink(), batchAnswer, "42", false);
            awaitQueueSize(convo.id, 2);
            unobserve = holdRequestSaves(convo, saving, save);
            release.countDown();
            assertTrue(saving.await(30, TimeUnit.SECONDS), "test precondition: the batch's turn is about to save it");

            streamInGroup(convo, later, last, lastAnswer, "42", false);
            last.awaitEnd();
        } finally {
            save.countDown();
            release.countDown();
            if (unobserve != null) unobserve.run();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("user " + ASK, "assistant Hello", "user " + batchOf(NEXT, THIRD), "assistant Reply 1",
                "user " + later, "assistant Reply 2"), rows(convo.id));
        batchAnswer.awaitEnd();
        lastAnswer.awaitEnd();
        assertEquals(List.of("update Reply 1", "seal Reply 1"), batchAnswer.events());
        assertEquals(List.of("update Reply 2", "seal Reply 2"), lastAnswer.events());
    }

    @Test
    void onceTheInterruptingMessageIsSavedAThirdOneStopsItsReplyAndRunsBehindTheSecond() throws Exception {
        var convo = seedConversation("telegram");
        var release = new CountDownLatch(1);
        var saving = new CountDownLatch(1);
        var save = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var laterCalls = new AtomicInteger();
        rest = exchange -> {
            if (laterCalls.getAndIncrement() == 0) heldAfterFirstToken(release).respond(exchange);
            else LlmReplyFixture.send(exchange, FINAL_REPLY);
        };
        var last = "And the tides?";
        var turn = new RecordingSink();
        var next = new RecordingSink();
        var nextAnswer = new RecordingSink();
        var third = new RecordingSink();
        var lastAnswer = new RecordingSink();
        Runnable unobserve = null;
        try {
            streamInGroup(convo, ASK, turn, "4242", true);
            turn.awaitEvent("update Hel");
            unobserve = holdRequestSaves(convo, saving, save);
            streamInGroup(convo, NEXT, next, nextAnswer, "4242", true);
            assertTrue(saving.await(30, TimeUnit.SECONDS), "test precondition: the first message's turn is about to save it");
            streamInGroup(convo, THIRD, third, "4242", true);
            third.awaitEnd();
            save.countDown();
            nextAnswer.awaitEvent("update Hel");

            streamInGroup(convo, last, new RecordingSink(), lastAnswer, "4242", true);
            nextAnswer.awaitEnd();
        } finally {
            save.countDown();
            release.countDown();
            if (unobserve != null) unobserve.run();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("update Hel", "retract"), nextAnswer.events());
        lastAnswer.awaitEnd();
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), lastAnswer.events());
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.INTERRUPT_MARKER_CONTENT,
                "user " + NEXT, "assistant " + ConversationService.INTERRUPT_MARKER_CONTENT,
                "user " + batchOf(THIRD, last), "assistant " + REPLY), rows(convo.id));
    }

    /** In a group a member's {@code /stop} ends only the reply to their own message, as a new message of theirs does. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aStopSentBeforeTheInterruptingMessageIsSavedStillDropsIt(boolean inAGroup) throws Exception {
        var convo = inAGroup ? seedConversation("telegram", provider, GROUP) : seedConversation("telegram");
        var release = new CountDownLatch(1);
        var saving = new CountDownLatch(1);
        var save = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var next = new RecordingSink();
        var stopReply = new RecordingSink();
        Runnable unobserve = null;
        try {
            streamInGroup(convo, ASK, turn, "4242", !inAGroup);
            turn.awaitEvent("update Hel");
            unobserve = holdRequestSaves(convo, saving, save);
            streamInGroup(convo, NEXT, next, "4242", !inAGroup);
            assertTrue(saving.await(30, TimeUnit.SECONDS), "test precondition: the message's turn is about to save it");

            streamInGroup(convo, "/stop", stopReply, "4242", !inAGroup);
            stopReply.awaitEnd();
        } finally {
            save.countDown();
            release.countDown();
            if (unobserve != null) unobserve.run();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("seal Stopped."), stopReply.events());
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
        assertEquals(1, calls.get(), "the dropped message never reaches the model");

        var later = new RecordingSink();
        streamInGroup(convo, THIRD, later, "4242", !inAGroup);
        later.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);
        assertEquals("", noteTheModelGot(), "the stop covers the message it was typed after and the one before it");
    }

    // --- a waiting message's live reply (JF-1404) ---

    @Test
    void aStopOfTheTurnAnsweringAWaitingMessageEndsItsLiveReplyWithTheNotice() throws Exception {
        var convo = seedConversation("telegram");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var queued = new RecordingSink();
        var answer = new RecordingSink();
        try {
            var generation = ConversationQueue.tryAcquireOwnership(convo.id,
                    new ConversationQueue.QueuedMessage(ASK, "telegram", convo.peerId, convo.agent), null);
            streamOnChannel(convo, NEXT, queued, answer);
            queued.awaitEnd();
            QueueDrainOrchestrator.runOwned(convo.id, generation, ConversationQueue.drain(convo.id, generation));
            answer.awaitEvent("update Hel");
            assertTrue(answer.typing, "the cue shows from the turn's start");

            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "telegram"));
            answer.awaitEnd();
        } finally {
            release.countDown();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("seal " + QUEUED), queued.events());
        assertEquals(List.of("update Hel", "stop " + NOTICE), answer.events(),
                "the notice ends the live reply, keeping what streamed, as it ends an inbound turn's");
        assertEquals(List.of("user " + NEXT, "assistant " + ConversationService.STOP_MARKER_CONTENT), rows(convo.id));
    }

    @Test
    void aNewMessageFromTheSameSenderTakesBackTheLiveReplyToTheirMessageThatWaited() throws Exception {
        var convo = seedConversation("telegram");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var queued = new RecordingSink();
        var answer = new RecordingSink();
        var third = new RecordingSink();
        var thirdAnswer = new RecordingSink();
        try {
            // Held by no sender, so the member's message waits rather than interrupting it.
            var generation = ConversationQueue.tryAcquireOwnership(convo.id,
                    new ConversationQueue.QueuedMessage(ASK, "telegram", convo.peerId, convo.agent), null);
            streamInGroup(convo, NEXT, queued, answer, "4242", true);
            queued.awaitEnd();
            QueueDrainOrchestrator.runOwned(convo.id, generation, ConversationQueue.drain(convo.id, generation));
            answer.awaitEvent("update Hel");

            streamInGroup(convo, THIRD, third, thirdAnswer, "4242", true);
            third.awaitEnd();
            answer.awaitEnd();
        } finally {
            release.countDown();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("update Hel", "retract"), answer.events(), "taken back with no notice, as an inbound reply is");
        assertEquals(List.of("seal "), third.events());
        thirdAnswer.awaitEnd();
        assertEquals(List.of("update " + REPLY, "seal " + REPLY), thirdAnswer.events());
        assertEquals(List.of("user " + NEXT, "assistant " + ConversationService.INTERRUPT_MARKER_CONTENT, "user " + THIRD,
                "assistant " + REPLY), rows(convo.id));
    }

    @Test
    void aWaitingMessageWithNoLiveReplyAsOneARestartRestoresIsAnsweredWhole() throws Exception {
        var convo = seedConversation("telegram");
        var token = "channel-stop-" + System.nanoTime();
        bindTelegram(convo, token);
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            try {
                var generation = ConversationQueue.tryAcquireOwnership(convo.id,
                        new ConversationQueue.QueuedMessage(ASK, "telegram", convo.peerId, convo.agent), null);
                assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convo.id,
                        new ConversationQueue.QueuedMessage(NEXT, "telegram", convo.peerId, convo.agent), null),
                        "test precondition: the message waits, with no channel's sink factory");
                QueueDrainOrchestrator.runOwned(convo.id, generation, ConversationQueue.drain(convo.id, generation));
                AwaitFixture.awaitIdle(convo.id);
                awaitSentTexts(telegram, 1);

                assertEquals(List.of(REPLY), sentTexts(telegram), "sent once, whole, at the turn's end");
                assertEquals(List.of(), telegram.requests().stream().map(MockTelegramServer.RecordedRequest::method)
                        .filter(m -> m.equalsIgnoreCase("editMessageText")).toList(), "with nothing streamed");
                assertEquals(List.of("user " + NEXT, "assistant " + REPLY), rows(convo.id));
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }
    }

    private static void streamInThread(Conversation convo, String text, ChannelStreamingSink sink, String senderId,
                                       String thread) throws InterruptedException {
        streamInThread(convo, text, sink, new RecordingSink(), senderId, thread);
    }

    private static void streamInThread(Conversation convo, String text, ChannelStreamingSink sink,
                                       ChannelStreamingSink drained, String senderId, String thread)
            throws InterruptedException {
        onFreshThread(() -> DangerousActionGate.withOwnerInitiated(true, convo.channelType, convo.peerId,
                () -> DangerousActionGate.withSender(senderId, null, thread, () -> {
                    AgentRunner.processInboundForAgentStreaming(convo.agent, convo.channelType, convo.peerId, text,
                            sinks(sink, drained));
                    return null;
                })));
    }

    // --- /queue (JF-227) ---

    @Test
    void inATelegramOneToOneChatQueueListsTheWaitingMessagesAndQueueClearDropsThemWhileTheReplyFinishes()
            throws Exception {
        var convo = seedConversation("telegram");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var listed = new RecordingSink();
        var cleared = new RecordingSink();
        streamOnChannel(convo, ASK, turn);
        turn.awaitEvent("update Hel");
        try {
            for (var text : List.of(NEXT, THIRD)) {
                var queued = new RecordingSink();
                streamOnChannel(convo, text, queued);
                queued.awaitEnd();
            }

            streamOnChannel(convo, "/queue", listed);
            streamOnChannel(convo, "/queue clear", cleared);
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("seal 2 messages are waiting, in the order they will be answered. Messages one person sent in a row get a single reply:\n1. " + NEXT + "\n2. " + THIRD),
                listed.events());
        assertEquals(List.of("seal Dropped 2 waiting messages."), cleared.events());
        assertEquals(List.of("update Hel", "update lo", "seal Hello"), turn.events(), "the running reply finished");
        assertEquals(List.of("user " + ASK, "assistant Hello"), rows(convo.id), "neither dropped message ran");
        assertEquals(1, calls.get());
    }

    // --- a stop while the turn waits on subagent_yield (JF-219) ---

    @Test
    void aStopDuringASyncTurnsYieldKillsTheRunItWaitedOn() throws Exception {
        var convo = seedConversation("web");
        var runId = seedRunningRun(convo);
        var started = new CountDownLatch(1);
        ToolRegistry.publish(List.of(new SubagentYieldTool(), holdAfterYield(runId, started)));
        first = exchange -> LlmReplyFixture.send(exchange, yieldAndHold(runId));
        var result = new AtomicReference<AgentRunner.RunResult>();
        var run = Thread.ofVirtual().start(() -> result.set(AgentRunner.run(convo.agent, convo, ASK)));

        assertTrue(started.await(30, TimeUnit.SECONDS), "test precondition: the turn yielded on the run");
        assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "web"));
        run.join(60_000);
        assertFalse(run.isAlive(), "the stopped turn never ended");

        assertTrue(result.get().stopped());
        awaitRunState(runId, KILLED_FOR_THE_STOP);
        assertEquals(1, calls.get(), "the stopped turn made no round after the stop");
    }

    @Test
    void aStopDuringAStreamedTurnsYieldKillsTheRunItWaitedOn() throws Exception {
        var convo = seedConversation("web");
        var runId = seedRunningRun(convo);
        var started = new CountDownLatch(1);
        ToolRegistry.publish(List.of(new SubagentYieldTool(), holdAfterYield(runId, started)));
        first = exchange -> LlmReplyFixture.send(exchange, yieldAndHold(runId));
        var ended = new CountDownLatch(1);
        AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, ASK, new AtomicBoolean(),
                new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                        _ -> ended.countDown(), _ -> ended.countDown(), ended::countDown), null, null);

        assertTrue(started.await(30, TimeUnit.SECONDS), "test precondition: the turn yielded on the run");
        assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "web"));
        assertTrue(ended.await(30, TimeUnit.SECONDS), "the stopped turn never ended");
        AwaitFixture.awaitIdle(convo.id);

        awaitRunState(runId, KILLED_FOR_THE_STOP);
        assertEquals(1, calls.get(), "the stopped turn made no round after the stop");
    }

    @Test
    void aStopAfterASyncYieldRoundsResultsAreInStillKillsTheRunItWaitsOn() {
        var convo = seedConversation("web");
        var runId = seedRunningRun(convo);
        ToolRegistry.publish(List.of(new SubagentYieldTool()));
        first = exchange -> LlmReplyFixture.send(exchange, yieldOnly(runId));
        var stop = stopWhenTheRoundYields(convo, () -> AgentRunner.run(convo.agent, convo, ASK));

        assertEquals(ConversationQueue.OperatorStop.STOPPED, stop, "the turn still held its conversation");
        awaitRunState(runId, KILLED_FOR_THE_STOP);
    }

    @Test
    void aStopAfterAStreamedYieldRoundsResultsAreInStillKillsTheRunItWaitsOn() {
        var convo = seedConversation("web");
        var runId = seedRunningRun(convo);
        ToolRegistry.publish(List.of(new SubagentYieldTool()));
        first = exchange -> LlmReplyFixture.send(exchange, yieldOnly(runId));
        var ended = new CountDownLatch(1);
        var stop = stopWhenTheRoundYields(convo, () -> {
            AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, ASK, new AtomicBoolean(),
                    new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                            _ -> ended.countDown(), _ -> ended.countDown(), ended::countDown), null, null);
            await(ended);
        });

        assertEquals(ConversationQueue.OperatorStop.STOPPED, stop, "the turn still held its conversation");
        awaitRunState(runId, KILLED_FOR_THE_STOP);
    }

    @Test
    void aStopAfterASyncYieldRoundReturnedBeforeTheReleaseStillKillsTheRunItWaitsOn() {
        var convo = seedConversation("web");
        var runId = seedRunningRun(convo);
        ToolRegistry.publish(List.of(new SubagentYieldTool()));
        first = exchange -> LlmReplyFixture.send(exchange, yieldOnly(runId));
        // Logged once the round has returned yielded, before the turn lets go of the conversation.
        var stop = stopWhenLogged(convo, "Parent turn suspended via subagent_yield",
                () -> AgentRunner.run(convo.agent, convo, ASK));

        assertEquals(ConversationQueue.OperatorStop.STOPPED, stop, "the turn still held its conversation");
        awaitRunState(runId, KILLED_FOR_THE_STOP);
    }

    @Test
    void aStopAfterAStreamedYieldRoundReturnedBeforeTheReleaseStillKillsTheRunItWaitsOn() {
        var convo = seedConversation("web");
        var runId = seedRunningRun(convo);
        ToolRegistry.publish(List.of(new SubagentYieldTool()));
        first = exchange -> LlmReplyFixture.send(exchange, yieldOnly(runId));
        var ended = new CountDownLatch(1);
        var stop = stopWhenLogged(convo, "Streaming parent turn suspended via subagent_yield", () -> {
            AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, ASK, new AtomicBoolean(),
                    new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                            _ -> ended.countDown(), _ -> ended.countDown(), ended::countDown), null, null);
            await(ended);
        });

        assertEquals(ConversationQueue.OperatorStop.STOPPED, stop, "the turn still held its conversation");
        awaitRunState(runId, KILLED_FOR_THE_STOP);
    }

    // --- decision 6: the stop sends the notice, before the next queued message runs ---

    @Test
    void aStopDuringASlowToolRoundTellsTheTelegramSenderOnceAndBeforeTheNextMessagesReply() throws Exception {
        var convo = seedConversation("telegram");
        var token = "channel-stop-" + System.nanoTime();
        bindTelegram(convo, token);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        ToolRegistry.publish(List.of(slowStep(entered, release)));
        first = exchange -> LlmReplyFixture.send(exchange, oneCall("slow_step"));
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            // Never cleared: the turn's typing pulse runs on a thread nothing tracks and can come after the test, when a
            // cleared token would build the real client.
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            EventLogger.captureMatchingForTest(e -> convo.agent.name.equals(e.agentId()), heard -> {
                try {
                    streamOnChannel(convo, ASK, new TelegramStreamingSink(token, convo.peerId, convo.agent,
                            convo.id, "private", 4321, null));
                    assertTrue(entered.await(30, TimeUnit.SECONDS), "test precondition: the slow step runs");
                    var queued = new RecordingSink();
                    streamOnChannel(convo, NEXT, queued, new TelegramStreamingSink(token, convo.peerId,
                            convo.agent, convo.id, "private", 4322, null));
                    queued.awaitEnd();
                    try {
                        assertEquals(ConversationQueue.OperatorStop.STOPPED,
                                stopFromTheChatPage(convo.id, "telegram"));
                        awaitSentTexts(telegram, 2);
                        assertEquals(List.of(NOTICE, REPLY), sentTexts(telegram),
                                "while the stopped turn is still in its slow step");
                    } finally {
                        release.countDown();
                    }
                    awaitLogged(heard, CANCEL_CHECK_LOG);
                    sendsNothingMore(() -> assertEquals(List.of(NOTICE, REPLY), sentTexts(telegram),
                            "the stopped turn sent nothing more"));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            });
            assertEquals(List.of(NOTICE, REPLY), sentTexts(telegram), "the stopped turn sent nothing more");
        }
    }

    @Test
    void aStopDuringASlowToolRoundTellsTheWhatsAppSenderOnceAndBeforeTheNextMessagesReply() {
        var convo = seedConversation("whatsapp");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        ToolRegistry.publish(List.of(slowStep(entered, release)));
        first = exchange -> LlmReplyFixture.send(exchange, oneCall("slow_step"));
        var whatsapp = new RecordingWhatsApp();
        EventLogger.captureMatchingForTest(e -> convo.agent.name.equals(e.agentId()), heard -> {
            try {
                streamOnChannel(convo, ASK, new WhatsAppStreamingSink(whatsapp, convo.peerId, convo.agent, "wamid.A"));
                assertTrue(entered.await(30, TimeUnit.SECONDS), "test precondition: the slow step runs");
                var queued = new RecordingSink();
                streamOnChannel(convo, NEXT, queued);
                queued.awaitEnd();
                try {
                    assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "whatsapp"));
                    // The next message's reply is sent once its row is saved, so the notice came first if it is here.
                    awaitRow(convo.id, "assistant " + REPLY);
                    assertEquals(List.of(NOTICE), whatsapp.sent(), "while the stopped turn is still in its slow step");
                } finally {
                    release.countDown();
                }
                awaitLogged(heard, CANCEL_CHECK_LOG);
                sendsNothingMore(() -> assertEquals(List.of(NOTICE), whatsapp.sent(),
                        "the stopped turn sent nothing more"));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });

        assertEquals(List.of(NOTICE), whatsapp.sent(), "the stopped turn sent nothing more");
    }

    @Test
    void aStopThatOwesANoticeReturnsAtOnceAndAMessageArrivingWhileItIsSentRunsAfterIt() throws Exception {
        var convo = seedConversation("telegram");
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        var notice = new CountDownLatch(1);
        turn.holdStop = notice;
        streamOnChannel(convo, ASK, turn);
        turn.awaitEvent("update Hel");
        var arrival = new RecordingSink();
        try {
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "telegram"),
                    "the stop returned while its notice was still being sent");
            turn.awaitEvent("stop " + NOTICE);
            assertEquals(ConversationQueue.OperatorStop.IDLE, stopFromTheChatPage(convo.id, "telegram"),
                    "a second stop while the notice goes out finds nothing running");
            release.countDown();
            streamOnChannel(convo, NEXT, arrival);
            arrival.awaitEnd();

            assertEquals(List.of("seal " + QUEUED), arrival.events(), "it queued behind the notice");
            assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT),
                    rows(convo.id), "and has not run");
        } finally {
            notice.countDown();
            release.countDown();
        }
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("update Hel", "stop " + NOTICE), turn.events());
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT, "user " + NEXT,
                "assistant " + REPLY), rows(convo.id));
    }

    // --- the stopped turn's error, and its tool frames ---

    @Test
    void aStoppedChannelTurnThatThenFailsEndsStoppedNotWithTheErrorReply() {
        // No provider: the turn fails, naming it, just after the prompt is assembled.
        var convo = seedConversation("telegram", "channel-stop-none-" + UUID.randomUUID().toString().substring(0, 8));
        var turn = new RecordingSink();
        var assembling = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var stop = new AtomicReference<ConversationQueue.OperatorStop>();
        EventLogger.captureMatchingForTest(e -> {
            if (convo.agent.name.equals(e.agentId()) && e.message().startsWith("Streaming: assembling prompt")) {
                assembling.countDown();
                await(stopped);
            }
            return false;
        }, _ -> {
            try {
                streamOnChannel(convo, ASK, turn);
                assertTrue(assembling.await(30, TimeUnit.SECONDS), "test precondition: the turn got past its checks");
                stop.set(stopFromTheChatPage(convo.id, "telegram"));
                stopped.countDown();
                turn.awaitEnd();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } finally {
                stopped.countDown();
            }
        });

        assertEquals(ConversationQueue.OperatorStop.STOPPED, stop.get());
        assertEquals(List.of("stop " + NOTICE), turn.events());
    }

    @Test
    void aStopThatLandsAsAToolRoundsResultsReachTheSinkShowsNoMoreToolProgressAndOnlyTheNotice() throws Exception {
        // A stop while the tools run refuses the round's save, so no frame of it is ever sent; one after the save
        // meets the frames on their way to the sink. The first frame stops the turn, and the second must not show.
        var convo = seedConversation("telegram");
        ToolRegistry.publish(List.of(noop("noop_a"), noop("noop_b")));
        first = exchange -> LlmReplyFixture.send(exchange, twoNoops());
        var turn = new RecordingSink();
        var stop = new CompletableFuture<ConversationQueue.OperatorStop>();
        turn.onFirstToolProgress = () -> stop.complete(ConversationQueue.stopOperatorTurn(convo.id, "telegram"));

        streamOnChannel(convo, ASK, turn);
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(ConversationQueue.OperatorStop.STOPPED, stop.get(30, TimeUnit.SECONDS));
        assertEquals(List.of("tool noop_a", "stop " + NOTICE), turn.events(),
                "no tool progress and no fallback text after the stop");
        assertEquals(1, calls.get());
    }

    // --- a message that read the conversation's flag before a stop renewed it ---

    @Test
    void aMessageHoldingTheFlagAStopRenewedRunsOnAFreshOneAndGetsItsReply() throws Exception {
        var convo = seedConversation("telegram");
        warmQueue(convo);
        var release = new CountDownLatch(1);
        first = heldAfterFirstToken(release);
        var turn = new RecordingSink();
        streamOnChannel(convo, ASK, turn);
        turn.awaitEvent("update Hel");
        // What a message arriving now reads before its turn takes the conversation.
        var stale = ConversationQueue.cancellationFlag(convo.id);
        try {
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id, "telegram"));
        } finally {
            release.countDown();
        }
        turn.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);
        var events = new CopyOnWriteArrayList<String>();
        var ended = new CountDownLatch(1);

        onFreshThread(() -> AgentRunner.runStreaming(convo.agent, convo.id, "telegram", convo.peerId, NEXT, stale,
                new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                        content -> {
                            events.add("complete " + content);
                            ended.countDown();
                        },
                        e -> {
                            events.add("error " + e.getMessage());
                            ended.countDown();
                        },
                        () -> {
                            events.add("cancel");
                            ended.countDown();
                        }), null, null));
        assertTrue(ended.await(30, TimeUnit.SECONDS), "the message never ended its turn");
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(List.of("complete " + QUEUED), events, "never ended as stopped, so its channel is told nothing");
        assertEquals(List.of("user " + ASK, "assistant " + ConversationService.STOP_MARKER_CONTENT, "user " + NEXT,
                "assistant " + REPLY), rows(convo.id));
    }

    // --- helpers ---

    private static final RunState KILLED_FOR_THE_STOP =
            new RunState(SubagentRun.Status.KILLED, "Killed because the parent turn was stopped");

    /** The kill is the turn flag's cancel action, which runs off the stopping thread: waits up to 10 s. */
    private static void awaitRunState(Long runId, RunState expected) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(expected, runState(runId)));
    }

    /**
     * Runs {@code turn} on its own thread and stops it from the chat page while it logs that its round yielded:
     * after the round's results are saved and its cancel checks are done, before the round ends.
     */
    private ConversationQueue.OperatorStop stopWhenTheRoundYields(Conversation convo, Runnable turn) {
        return stopWhenLogged(convo, "subagent_yield invoked", turn);
    }

    /** Runs {@code turn} on its own thread and stops it from the chat page while it logs {@code fragment}. */
    private ConversationQueue.OperatorStop stopWhenLogged(Conversation convo, String fragment, Runnable turn) {
        var yielding = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var stop = new AtomicReference<ConversationQueue.OperatorStop>();
        EventLogger.captureMatchingForTest(e -> {
            if (convo.agent.name.equals(e.agentId()) && e.message().contains(fragment)) {
                yielding.countDown();
                await(stopped);
            }
            return false;
        }, _ -> {
            var run = Thread.ofVirtual().start(turn);
            try {
                assertTrue(yielding.await(30, TimeUnit.SECONDS), "test precondition: never logged " + fragment);
                stop.set(stopFromTheChatPage(convo.id, "web"));
                stopped.countDown();
                run.join(60_000);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } finally {
                stopped.countDown();
            }
            assertFalse(run.isAlive(), "the turn never ended");
        });
        return stop.get();
    }

    /** What a streamed turn logs at the cancel check that ends it. */
    private static final String CANCEL_CHECK_LOG = "Stream canceled by client disconnect";

    /** A WhatsApp transport that records every text sent through it. */
    static final class RecordingWhatsApp implements Channel {
        private final List<String> sent = new CopyOnWriteArrayList<>();

        @Override public String channelName() {
            return "whatsapp";
        }

        @Override public SendResult trySend(String peerId, String text) {
            sent.add(text);
            return SendResult.OK;
        }

        List<String> sent() {
            return List.copyOf(sent);
        }
    }

    /** A step that takes as long as the test says, whatever happens to its turn meanwhile. */
    private static ToolRegistry.Tool slowStep(CountDownLatch entered, CountDownLatch release) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return "slow_step"; }
            @Override public String description() { return "Takes as long as the test says."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                entered.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return "slow result";
            }
        };
    }

    private static String oneCall(String tool) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_1","type":"function","function":{"name":"%s","arguments":"{}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""".formatted(tool);
    }

    /** One round that asks {@code question} through {@code confirmation_request}. */
    private static String confirmationCall(String question) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_confirm","type":"function","function":{"name":"%s","arguments":"{\\"question\\":\\"%s\\"}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""".formatted(
                ConfirmationRequestTool.TOOL_NAME, question);
    }

    /** The bodies of the Bot API calls of {@code method} the chat received, in order. */
    private static List<JsonObject> telegramBodies(MockTelegramServer telegram, String method) {
        return telegram.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase(method))
                .map(r -> JsonParser.parseString(r.body()).getAsJsonObject())
                .toList();
    }

    private void bindTelegram(Conversation convo, String token) {
        var binding = new TelegramBinding();
        binding.agent = convo.agent;
        binding.botToken = token;
        binding.telegramUserId = convo.peerId;
        binding.transport = ChannelTransport.POLLING;
        binding.enabled = true;
        binding.save();
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    private static List<String> sentTexts(MockTelegramServer telegram) {
        return telegram.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .map(r -> JsonParser.parseString(r.body()).getAsJsonObject().get("text").getAsString())
                .toList();
    }

    private static void awaitSentTexts(MockTelegramServer telegram, int count) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).until(() -> sentTexts(telegram).size() >= count);
    }

    private static void awaitRow(Long conversationId, String row) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertTrue(rows(conversationId).contains(row), "never saved: " + row));
    }

    private static void awaitLogged(List<EventLogger.Captured> seen, String prefix) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertTrue(
                seen.stream().anyMatch(e -> e.message().startsWith(prefix)), "never logged: " + prefix));
    }

    /** Holds 300 ms past a stopped turn's cancel check, failing if {@code sent} stops holding in that time. */
    private static void sendsNothingMore(ThrowingRunnable sent) {
        AwaitFixture.await().pollInterval(Duration.ofMillis(20)).during(Duration.ofMillis(300))
                .atMost(Duration.ofSeconds(5)).untilAsserted(sent);
    }

    /**
     * The conversation's queue state, as any earlier turn leaves it. A streamed channel turn reads the conversation's
     * flag before it takes the conversation, and with no state yet it reads one no other turn or interrupt shares.
     */
    private static void warmQueue(Conversation convo) {
        var earlier = new ConversationQueue.QueuedMessage("earlier", convo.channelType, convo.peerId, convo.agent);
        ConversationQueue.releaseOwnership(convo.id, ConversationQueue.tryAcquireOwnership(convo.id, earlier, null));
    }

    private static String yieldOnly(long runId) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_yield","type":"function","function":{"name":"subagent_yield","arguments":"{\\"runId\\":\\"%d\\"}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""".formatted(runId);
    }

    static String twoNoops() {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_a","type":"function","function":{"name":"noop_a","arguments":"{}"}},
                {"id":"call_b","type":"function","function":{"name":"noop_b","arguments":"{}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""";
    }

    private static String twoCalls(String one, String two) {
        return twoNoops().replace("noop_a", one).replace("noop_b", two);
    }

    private static ToolRegistry.Tool readOnly(String name) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "Only reads."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public boolean readsOnly(String argsJson) { return true; }
            @Override public String execute(String argsJson, Agent agent) { return "read"; }
        };
    }

    static ToolRegistry.Tool noop(String name) {
        return tool(name, () -> { });
    }

    /** A tool that runs {@code whenCalled} on the turn's thread and answers "done". */
    private static ToolRegistry.Tool tool(String name, Runnable whenCalled) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "Does nothing, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                whenCalled.run();
                return "done";
            }
        };
    }

    /** A channel's sink, as the turn drives it: every call, in order, then passed on to the sink it wraps, if any. */
    static final class RecordingSink implements ChannelStreamingSink {
        private static final ChannelStreamingSink NOTHING = new ChannelStreamingSink() {
            @Override public void startTypingHeartbeat() {
                // No sink is wrapped: the recording is the whole of what the call does.
            }
            @Override public void update(String token) {
                // No sink is wrapped: the recording is the whole of what the call does.
            }
            @Override public void seal(String fullText) {
                // No sink is wrapped: the recording is the whole of what the call does.
            }
            @Override public void errorFallback(Exception e) {
                // No sink is wrapped: the recording is the whole of what the call does.
            }
            @Override public void cancel() {
                // No sink is wrapped: the recording is the whole of what the call does.
            }
            @Override public boolean stop(@Nullable String notice) {
                return notice != null;
            }
        };

        private final List<String> events = new ArrayList<>(); // guarded by this
        private final CountDownLatch ended = new CountDownLatch(1);
        private final ChannelStreamingSink passOn;
        /** Run once, on the turn's thread, at the first tool progress the sink is shown. */
        volatile @Nullable Runnable onFirstToolProgress;
        /** When set, a stop of the sink holds until it opens, as a slow channel send does. */
        volatile @Nullable CountDownLatch holdStop;
        /** Whether the turn started the channel's typing cue, which no event records: every turn's sink starts it. */
        volatile boolean typing;

        RecordingSink() {
            this(NOTHING);
        }

        /** Records each call, then makes it on {@code passOn}, a channel's real sink; ended once that returns. */
        RecordingSink(ChannelStreamingSink passOn) {
            this.passOn = passOn;
        }

        @Override public void startTypingHeartbeat() {
            typing = true;
            passOn.startTypingHeartbeat();
        }

        @Override public void update(String token) {
            record("update " + token);
            passOn.update(token);
        }

        @Override public void seal(String fullText) {
            record("seal " + fullText);
            passOn.seal(fullText);
            ended.countDown();
        }

        @Override public void errorFallback(Exception e) {
            record("error " + e.getMessage());
            passOn.errorFallback(e);
            ended.countDown();
        }

        @Override public void cancel() {
            record("cancel");
            passOn.cancel();
            ended.countDown();
        }

        @Override public boolean stop(@Nullable String notice) {
            record("stop " + notice);
            var sent = passOn.stop(notice);
            var hold = holdStop;
            if (hold != null) await(hold);
            ended.countDown();
            return sent;
        }

        @Override public void retract() {
            record("retract");
            passOn.retract();
            ended.countDown();
        }

        @Override public void toolProgress(@Nullable String toolName) {
            record("tool " + toolName);
            passOn.toolProgress(toolName);
            var action = onFirstToolProgress;
            onFirstToolProgress = null;
            if (action != null) action.run();
        }

        @Override public void compacting(String notice) {
            passOn.compacting(notice);
        }

        @Override public void collectGeneratedAttachments(List<String> attachmentUuids) {
            record("media " + attachmentUuids);
            passOn.collectGeneratedAttachments(attachmentUuids);
        }

        private synchronized void record(String event) {
            events.add(event);
            notifyAll();
        }

        synchronized List<String> events() {
            return List.copyOf(events);
        }

        synchronized void awaitEvent(String event) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!events.contains(event)) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                assertTrue(remainingMs > 0, "never heard " + event + "; heard " + events);
                wait(remainingMs);
            }
        }

        void awaitEnd() throws InterruptedException {
            assertTrue(ended.await(30, TimeUnit.SECONDS), "the turn never ended its sink; heard " + events());
        }
    }

    /**
     * One Slack assistant thread as the calls of every sink replying in it reach Slack: each call in order, named for
     * its sink. {@code older}'s status clear waits until {@code newer} has shown its status, the order in which an
     * older sink's end would blank a newer one's status line.
     */
    static final class SlackThread {
        private final String channel = "C-" + UUID.randomUUID();
        private final List<String> calls = new CopyOnWriteArrayList<>();
        private final CountDownLatch newerShown = new CountDownLatch(1);
        private final String older;
        private final String newer;

        SlackThread(String older, String newer) {
            this.older = older;
            this.newer = newer;
        }

        /** A sink streaming natively into {@code thread}, as in an assistant thread, its calls named {@code who}. */
        SlackStreamingSink sink(String who, String thread) {
            return new SlackStreamingSink(channel, thread, "U42", slacker(who), 0L);
        }

        /** {@code who}'s calls, in order. */
        List<String> of(String who) {
            return calls.stream().filter(c -> c.startsWith(who + " ")).map(c -> c.substring(who.length() + 1)).toList();
        }

        /** Every status the thread was set to, in order, each as its sink's name and the status ("" clears it). */
        List<String> statuses() {
            return calls.stream().filter(c -> c.contains(" status ")).map(c -> c.replaceFirst(" status ", " "))
                    .toList();
        }

        private SlackStreamingSink.Slacker slacker(String who) {
            return new SlackStreamingSink.Slacker() {
                @Override public String startStream(String c, @Nullable String th, @Nullable String u, String init) {
                    calls.add(who + " start " + init);
                    return "ts-" + who;
                }
                @Override public @Nullable String appendStream(String c, String ts, String delta) {
                    calls.add(who + " append " + delta);
                    return null;
                }
                @Override public boolean stopStream(String c, String ts) {
                    calls.add(who + " end stream");
                    return true;
                }
                @Override public void setStatus(String c, @Nullable String th, String status) {
                    if (who.equals(older) && status.isEmpty()) await(newerShown);
                    calls.add(who + " status " + status);
                    if (who.equals(newer) && !status.isEmpty()) newerShown.countDown();
                }
                @Override public boolean postFallback(String c, String text, @Nullable String th) {
                    calls.add(who + " post " + text);
                    return true;
                }
                @Override public String postMessage(String c, String text, @Nullable String th) {
                    calls.add(who + " draft " + text);
                    return "draft-" + who;
                }
                @Override public boolean editMessage(String c, String ts, String text) {
                    calls.add(who + " edit " + text);
                    return true;
                }
                @Override public boolean deleteMessage(String c, String ts) {
                    calls.add(who + " delete " + ts);
                    return true;
                }
                @Override public boolean uploadFile(String peer, @Nullable String th, File file, String name,
                                                    @Nullable String caption) {
                    calls.add(who + " upload " + name);
                    return true;
                }
            };
        }
    }

    /** The id {@link #startVoiceTurn} gives its turn, as {@code onUtterance} numbers one. */
    static final int VOICE_TURN = 7;

    /** What the stub TTS speaks every sentence as. */
    private static final TtsRouter.Spoken SPOKEN =
            new TtsRouter.Spoken(new byte[] {1, 2, 3}, TtsEngine.SIDECAR, false);

    private static final Gson GSON = new Gson();

    /** The transcript frame a voice turn sends once the local ASR heard {@code text}. */
    static Map<String, Object> heard(String text) {
        return Map.of("type", "transcript", "turn", VOICE_TURN, "text", text);
    }

    /** The id the utterance after {@link #VOICE_TURN}'s gets, as {@code onUtterance} numbers it. */
    private static final int NEXT_TURN = VOICE_TURN + 1;

    private static final Map<String, Object> FLUSH = Map.of("type", "flush");

    /** The frame the overlay gets as the endpointer hears the operator start speaking. */
    private static final Map<String, Object> CAPTURING = Map.of("type", "state", "value", "capturing");

    /**
     * The frame a voice turn whose utterance waits in the queue repeats, so the overlay's stall watchdog holds off; a reply
     * none of the overlay's utterances asked for opens with it.
     */
    private static final Map<String, Object> THINKING = Map.of("type", "state", "value", "thinking");

    /** How often a test's waiting utterance sends {@link #THINKING}, in place of every 30 s. */
    private static final Duration BEAT = Duration.ofMillis(50);

    /**
     * How long a test's speaker waits on a silent stream, in place of 10 minutes: past the few milliseconds the turn
     * takes to queue its utterance, even on a loaded test JVM.
     */
    private static final Duration BACKSTOP = Duration.ofSeconds(1);

    /** A reply of two sentences and a tail with no closing mark, each of which a voice turn speaks on its own. */
    private static final String LONG_REPLY = "It is noon. The sun is high. Enjoy the day";

    /** Speaks a sentence as its own text's bytes, so each audio frame says which sentence it carries. */
    private static TtsRouter.Spoken spokenAsItsText(String sentence) {
        return new TtsRouter.Spoken(sentence.getBytes(StandardCharsets.UTF_8), TtsEngine.SIDECAR, false);
    }

    /** How many samples of {@code segment} the voice channel holds; none recorded yet is 0. */
    private static long voiceSamples(String segment) {
        var voice = LatencyStats.snapshot().getAsJsonObject(VoiceTurnMetrics.CHANNEL);
        if (voice == null || !voice.has(segment)) return 0;
        return voice.getAsJsonObject(segment).get("count").getAsLong();
    }

    /** {@code parts}' frames, one part after another, as the overlay's socket gets them. */
    @SafeVarargs
    private static List<JsonElement> wireOf(List<Map<String, Object>>... parts) {
        return Arrays.stream(parts)
                .flatMap(List::stream)
                .map(frame -> JsonParser.parseString(GSON.toJson(frame)))
                .toList();
    }

    /** {@code count} {@link #THINKING} frames, as a waiting utterance beats. */
    private static List<Map<String, Object>> beats(int count) {
        return Collections.nCopies(count, THINKING);
    }

    /** The frames turn {@code turn} sends as it speaks {@link #RESUMED}, which no utterance of the overlay asked for. */
    private static List<Map<String, Object>> completionSpoken(int turn) {
        return List.of(THINKING, replied(turn, RESUMED), spoke(turn), turnComplete(turn));
    }

    /**
     * Fails unless the overlay, reading {@code frames} as {@code useVoiceMode.ts} does, ends listening. It thinks from
     * the first frame, as {@code onUtterance}'s thinking frame or a reply's first frame leaves it, and again at each
     * thinking frame; takes a turn's id from its transcript and reply frames; and listens again only at a
     * {@code turn_complete} carrying the id it took last, dropping any other, which leaves it thinking until its 60 s
     * watchdog cancels the turn.
     */
    private static void assertTheOverlayListensAgain(List<JsonElement> frames) {
        boolean thinking = true;
        int turn = -1;
        for (var element : frames) {
            var frame = element.getAsJsonObject();
            switch (frame.get("type").getAsString()) {
                case "state" -> thinking |= "thinking".equals(frame.get("value").getAsString());
                case "transcript", "reply" -> {
                    if (frame.has("turn")) turn = frame.get("turn").getAsInt();
                }
                case "turn_complete" -> {
                    if (frame.get("turn").getAsInt() == turn) thinking = false;
                }
                default -> { }
            }
        }
        assertFalse(thinking, "the overlay is left thinking until its watchdog: " + frames);
    }

    /**
     * In a voice turn's ASR or TTS stub: wait until the conversation holds {@code rows} rows, the last a subagent's
     * completion that queued behind the turn, then until the completion waits for {@code overlay}'s floor, as it must
     * while the turn holds its place there. A frame it sends ends the wait, and the test's frames then show it.
     */
    private static void letACompletionTryToSpeak(Long conversationId, int rows, RecordingOverlay overlay) {
        int sent = overlay.frames().size();
        try {
            awaitRows(conversationId, rows);
            overlay.speaksRatherThanWaits(sent);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Wait out the threads a cancel runs its actions on: once the turns have ended, only those still send the overlay a
     * frame.
     */
    private static void awaitCancelActions() {
        AwaitFixture.await().until(() -> Thread.getAllStackTraces().keySet().stream()
                .noneMatch(thread -> thread.getName().equals("turn-cancel")));
    }

    /** Wait until {@code turn} waits for sentences to speak, by when any beat of its own has started. */
    private static void awaitSpeaking(VoiceTurn turn) {
        AwaitFixture.await().until(() -> Arrays.stream(turn.thread().getStackTrace())
                .anyMatch(frame -> frame.getMethodName().equals("speakAll")));
    }

    /** Wait for the first tick of a beat started now, which one thread runs after the next tick of every older one. */
    private static void awaitABeatStartedNow() throws InterruptedException {
        var ticked = new CountDownLatch(1);
        WaitingBeat.callWithIntervalForTest(BEAT, () -> {
            try (var _ = WaitingBeat.every(new Object(), () -> true, ticked::countDown)) {
                assertTrue(ticked.await(30, TimeUnit.SECONDS), "the beats stopped ticking");
            }
            return null;
        });
    }

    /** The turn a further subagent's end resumes, whose completion {@link #RESUMED} the model answers at once. */
    private VoiceTurn resumeAnsweredAtOnce(Conversation convo) {
        seedAnnounce(convo);
        first = exchange -> LlmReplyFixture.send(exchange, completion(RESUMED));
        firstTaken.set(false);
        return resumeInBackground(convo);
    }

    /**
     * Wait until the conversation holds {@code rows} rows, the last a completion's reply, which is saved before it is
     * spoken, then until that reply waits for {@code overlay}'s floor, failing if it sends a frame past the first
     * {@code sent} instead.
     */
    private static void assertNoCompletionIsSpokenYet(Conversation convo, int rows, RecordingOverlay overlay, int sent)
            throws Exception {
        awaitRows(convo.id, rows);
        overlay.awaitAReplyWaiting(sent, "the completion was spoken ahead of the stop's frames");
    }

    /** The frames turn {@code turn} sends as it speaks {@link #REPLY}. */
    private static List<Map<String, Object>> answered(int turn) {
        return List.of(replied(turn), spoke(turn), turnComplete(turn));
    }

    /** Where {@code frame} first is in {@code frames}; -1 where it is not. */
    private static int indexOf(List<JsonElement> frames, Map<String, Object> frame) {
        return frames.indexOf(wire(frame).getFirst());
    }

    /** The transcript frame turn {@code turn} sends once the local ASR heard {@code text}. */
    private static Map<String, Object> heard(int turn, String text) {
        return Map.of("type", "transcript", "turn", turn, "text", text);
    }

    /** The reply text frame turn {@code turn} sends for {@link #REPLY}. */
    private static Map<String, Object> replied(int turn) {
        return Map.of("type", "reply", "turn", turn, "text", REPLY);
    }

    /** The reply text frame turn {@code turn} sends once it has spoken {@code text} so far. */
    private static Map<String, Object> replied(int turn, String text) {
        return Map.of("type", "reply", "turn", turn, "text", text);
    }

    /** The audio frame turn {@code turn} sends as its {@code index}th chunk, {@code sentence} spoken as its own text. */
    private static Map<String, Object> spoke(int turn, int index, String sentence) {
        return Map.of("type", "audio", "turn", turn, "index", index, "audio",
                Base64.getEncoder().encodeToString(sentence.getBytes(StandardCharsets.UTF_8)), "engine", "sidecar",
                "degraded", false);
    }

    /** The audio frame turn {@code turn} sends for its first sentence, spoken as {@link #SPOKEN}. */
    private static Map<String, Object> spoke(int turn) {
        return Map.of("type", "audio", "turn", turn, "index", 0, "audio", "AQID", "engine", "sidecar",
                "degraded", false);
    }

    private static Map<String, Object> turnComplete(int turn) {
        return Map.of("type", "turn_complete", "turn", turn);
    }

    /** {@code frames} as the overlay's socket receives them, written as {@code Outbound.sendJson} writes a frame. */
    @SafeVarargs
    static List<JsonElement> wire(Map<String, ?>... frames) {
        return Arrays.stream(frames).map(frame -> JsonParser.parseString(GSON.toJson(frame))).toList();
    }

    /** The voice turn the next method starts, speaking every sentence as {@link #SPOKEN}. */
    static VoiceTurn startVoiceTurn(Conversation convo, AtomicBoolean cancel,
                                    AtomicReference<AtomicBoolean> current, RecordingOverlay overlay)
            throws ReflectiveOperationException {
        return startVoiceTurn(convo, cancel, current, overlay, _ -> SPOKEN);
    }

    /**
     * {@code VoiceController.runTurn} on a thread of its own, as {@code onUtterance} starts it, for an utterance the
     * local ASR hears as {@link #ASK}, speaking each sentence with {@code tts}.
     */
    private static VoiceTurn startVoiceTurn(Conversation convo, AtomicBoolean cancel,
                                            AtomicReference<AtomicBoolean> current, RecordingOverlay overlay,
                                            VoiceTurnSpeaker.Synthesizer tts)
            throws ReflectiveOperationException {
        return startVoiceTurn(convo, cancel, current, overlay, VOICE_TURN, _ -> ASK, tts, null, null);
    }

    /** {@link #startVoiceTurn(Conversation, AtomicBoolean, AtomicReference, RecordingOverlay)}, beating every {@code beat}. */
    private static VoiceTurn startVoiceTurn(Conversation convo, AtomicBoolean cancel,
                                            AtomicReference<AtomicBoolean> current, RecordingOverlay overlay,
                                            Duration beat)
            throws ReflectiveOperationException {
        return startVoiceTurn(convo, cancel, current, overlay, VOICE_TURN, _ -> ASK, _ -> SPOKEN, beat, null);
    }

    /**
     * The voice turn numbered {@code turnId}, for an utterance the local ASR transcribes with {@code stt}, whose waiting
     * beat runs every {@code beat}, or every 30 s when null, and whose speaker ends a silent stream after
     * {@code backstop}, or after 10 minutes when null.
     */
    @SuppressWarnings("java:S107") // runTurn's inputs, plus the two waits a test shortens
    private static VoiceTurn startVoiceTurn(Conversation convo, AtomicBoolean cancel,
                                            AtomicReference<AtomicBoolean> current, RecordingOverlay overlay,
                                            int turnId, SpeechEngines.Transcriber stt,
                                            VoiceTurnSpeaker.Synthesizer tts, @Nullable Duration beat,
                                            @Nullable Duration backstop)
            throws ReflectiveOperationException {
        var session = overlay.openOn(convo, current);
        overlay.turnSeq.accumulateAndGet(turnId, Math::max);
        var takeCapture = RecordingOverlay.OVERLAY_TYPE.getDeclaredMethod("takeCapture");
        takeCapture.setAccessible(true);
        var place = takeCapture.invoke(session);
        var runTurn = VoiceController.class.getDeclaredMethod("runTurn", RecordingOverlay.OVERLAY_TYPE,
                SpeakingFloor.Turn.class, AsrSidecarClient.class, byte[].class, AtomicBoolean.class, int.class);
        runTurn.setAccessible(true);
        var engines = new SpeechEngines(stt, tts);
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                // No ASR client: a transcription that got past the stub fails on it rather than start the sidecar.
                CallableOp<Object, ReflectiveOperationException> run = () -> SpeechEngines.callWithStubsForTest(engines,
                        () -> runTurn.invoke(null, session, place, null, new byte[0], cancel, turnId));
                CallableOp<Object, ReflectiveOperationException> beating =
                        beat == null ? run : () -> WaitingBeat.callWithIntervalForTest(beat, run);
                if (backstop == null) beating.call();
                else VoiceTurnSpeaker.callWithBackstopForTest(backstop, beating);
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        return new VoiceTurn(thread, failure);
    }

    /**
     * The utterance the overlay heard next, as {@code onUtterance} starts it: its own flag becomes the overlay's current
     * turn, numbered {@link #NEXT_TURN}, and the local ASR hears {@code text}.
     */
    private static VoiceTurn startNextUtterance(Conversation convo, AtomicReference<AtomicBoolean> current,
                                                RecordingOverlay overlay, String text)
            throws ReflectiveOperationException {
        var cancel = new AtomicBoolean();
        current.set(cancel);
        return startVoiceTurn(convo, cancel, current, overlay, NEXT_TURN, _ -> text, _ -> SPOKEN, null, null);
    }

    /**
     * {@code VoiceController.bargeIn}, as the endpointer's speech start runs it on the overlay's socket: on a thread
     * with no transaction, so the stop's marker commits before it returns.
     */
    private static void bargeIn(Conversation convo, AtomicReference<AtomicBoolean> current, RecordingOverlay overlay)
            throws Exception {
        onTheSocket("bargeIn", convo, current, overlay);
    }

    /**
     * The operator's speech on the overlay's socket, each boundary of it reported to the listener {@code initSession}
     * gives the overlay's session, on the socket's thread as the session reports it. A turn the utterance starts runs as
     * {@code onUtterance} starts it, on a thread the test joins, where the local ASR hears {@link #ASK} and each sentence
     * is spoken as {@link #SPOKEN}.
     */
    private record Speech(VoiceSession.Listener listener, Queue<VoiceTurn> turns) {

        static Speech on(Conversation convo, AtomicReference<AtomicBoolean> current, RecordingOverlay overlay)
                throws ReflectiveOperationException {
            var turns = new ConcurrentLinkedQueue<VoiceTurn>();
            ObjIntConsumer<Runnable> startTurn = (turn, _) -> {
                var failure = new AtomicReference<Throwable>();
                var thread = Thread.ofVirtual().unstarted(() -> {
                    try {
                        SpeechEngines.callWithStubsForTest(new SpeechEngines(_ -> ASK, _ -> SPOKEN), () -> {
                            turn.run();
                            return null;
                        });
                    } catch (Throwable t) {
                        failure.set(t);
                    }
                });
                turns.add(new VoiceTurn(thread, failure));
                thread.start();
            };
            return on(convo, current, overlay, turns, startTurn);
        }

        /**
         * {@link #on(Conversation, AtomicReference, RecordingOverlay)}, each turn an utterance starts given to
         * {@code startTurn} to run.
         */
        static Speech on(Conversation convo, AtomicReference<AtomicBoolean> current, RecordingOverlay overlay,
                         Queue<VoiceTurn> turns, ObjIntConsumer<Runnable> startTurn)
                throws ReflectiveOperationException {
            var session = overlay.openOn(convo, current);
            var listenerFor = VoiceController.class.getDeclaredMethod("listenerFor", RecordingOverlay.OVERLAY_TYPE,
                    AsrSidecarClient.class, AtomicReference.class, ObjIntConsumer.class);
            listenerFor.setAccessible(true);
            // No ASR client: a transcription that got past the stub fails on it rather than start the sidecar.
            var listener = (VoiceSession.Listener) listenerFor.invoke(null, session, null, new AtomicReference<String>(),
                    startTurn);
            return new Speech(listener, turns);
        }

        /** The endpointer heard the operator start speaking. */
        void starts() throws Exception {
            onSocketThread(() -> {
                listener.onSpeechStart();
                return null;
            });
        }

        /** The endpointer dropped the speech as too short to be an utterance. */
        void isDiscarded() throws Exception {
            onSocketThread(() -> {
                listener.onSpeechDiscarded();
                return null;
            });
        }

        /** The endpointer ended the speech as an utterance; the turn it started. */
        VoiceTurn endsAsAnUtterance() throws Exception {
            endsAsAnUtteranceUnstarted();
            var turn = turns.poll();
            assertNotNull(turn, "the utterance started no turn");
            return turn;
        }

        /** The endpointer ended the speech as an utterance, whose turn goes where {@code startTurn} puts it. */
        void endsAsAnUtteranceUnstarted() throws Exception {
            onSocketThread(() -> {
                listener.onUtterance(new byte[0]);
                return null;
            });
        }
    }

    /** {@code VoiceController.abandonTurn}, as the overlay's {@code cancel} frame runs it on the socket's thread. */
    private static boolean abandonTurn(Conversation convo, AtomicReference<AtomicBoolean> current,
                                       RecordingOverlay overlay) throws Exception {
        return Boolean.TRUE.equals(onTheSocket("abandonTurn", convo, current, overlay));
    }

    /** The controller's {@code method} of the overlay on {@code convo}, run on a thread of the socket's own. */
    private static @Nullable Object onTheSocket(String method, Conversation convo,
                                                AtomicReference<AtomicBoolean> current, RecordingOverlay overlay)
            throws Exception {
        var session = overlay.openOn(convo, current);
        var call = VoiceController.class.getDeclaredMethod(method, RecordingOverlay.OVERLAY_TYPE);
        call.setAccessible(true);
        return onSocketThread(() -> call.invoke(null, session));
    }

    private static @Nullable Object onSocketThread(Callable<@Nullable Object> body)
            throws Exception {
        var result = new AtomicReference<@Nullable Object>();
        var failure = new AtomicReference<Throwable>();
        var socket = Thread.ofPlatform().start(() -> {
            try {
                result.set(body.call());
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        socket.join(10_000);
        assertFalse(socket.isAlive(), "the socket's call never returned");
        if (failure.get() != null) throw new AssertionError(failure.get());
        return result.get();
    }

    /** A voice turn's thread, and what it threw. */
    record VoiceTurn(Thread thread, AtomicReference<Throwable> failure) {
        void awaitEnd() throws InterruptedException {
            thread.join(30_000);
            assertFalse(thread.isAlive(), "the voice turn never ended");
            if (failure.get() != null) throw new AssertionError(failure.get());
        }
    }

    /**
     * The voice overlay's socket: every frame written to it, each of which must hold {@link #writeLock}, the lock that
     * keeps a turn winding down and its successor from interleaving their frames.
     */
    static final class RecordingOverlay extends Http.Outbound {
        static final Class<?> OVERLAY_TYPE = voiceControllerClass("Overlay");
        private static final Class<?> BINDING_TYPE = voiceControllerClass("VoiceBinding");
        /** Every overlay a test opened, which {@link #closeAll} withdraws from its conversation. */
        private static final Queue<Object> OPENED = new ConcurrentLinkedQueue<>();

        final Object writeLock = new Object();
        /** Numbers the overlay's turns as {@code onUtterance} does: the first is {@link #VOICE_TURN}. */
        final AtomicInteger turnSeq = new AtomicInteger(VOICE_TURN - 1);
        private final List<JsonElement> frames = new ArrayList<>(); // guarded by this
        private final List<String> unlocked = new ArrayList<>(); // guarded by this
        private @Nullable Object session; // guarded by this
        private @Nullable AtomicReference<AtomicBoolean> sessionCurrent; // guarded by this
        private volatile boolean open = true;
        private volatile boolean closesAtNextFrame;
        private volatile @Nullable SpeakingFloor watchedFloor;
        private final AtomicReference<@Nullable Executable> whileAlone = new AtomicReference<>();
        private final AtomicReference<@Nullable HeldFrame> held = new AtomicReference<>();

        /**
         * The controller's overlay on this socket, open on {@code convo} with {@code current} as its in-flight turn,
         * as {@code init} opens it; opened on first use, speaking each sentence as {@link #SPOKEN}.
         */
        Object openOn(Conversation convo, AtomicReference<AtomicBoolean> current) throws ReflectiveOperationException {
            return openOn(convo, current, _ -> SPOKEN);
        }

        /** {@link #openOn(Conversation, AtomicReference)}, the replies no utterance asked for spoken with {@code tts}. */
        synchronized Object openOn(Conversation convo, AtomicReference<AtomicBoolean> current,
                                   VoiceTurnSpeaker.Synthesizer tts) throws ReflectiveOperationException {
            if (session != null) {
                assertSame(sessionCurrent, current, "test precondition: one socket has one current turn");
                return session;
            }
            var newBinding = BINDING_TYPE.getDeclaredConstructor(Agent.class, String.class, Long.class);
            newBinding.setAccessible(true);
            var binding = newBinding.newInstance(convo.agent, "admin", convo.id);
            var openOverlay = VoiceController.class.getDeclaredMethod("openOverlay", BINDING_TYPE, Http.Outbound.class,
                    Object.class, AtomicReference.class, AtomicInteger.class);
            openOverlay.setAccessible(true);
            Object opened = SpeechEngines.callWithStubsForTest(new SpeechEngines(_ -> "", tts),
                    () -> openOverlay.invoke(null, binding, this, writeLock, current, turnSeq));
            OPENED.add(opened);
            session = opened;
            sessionCurrent = current;
            return opened;
        }

        /** {@code VoiceController.closeOverlay} for every overlay opened, as each socket's end runs it. */
        static void closeAll() throws ReflectiveOperationException {
            var close = VoiceController.class.getDeclaredMethod("closeOverlay", OVERLAY_TYPE);
            close.setAccessible(true);
            for (Object opened; (opened = OPENED.poll()) != null; ) close.invoke(null, opened);
        }

        /** {@code VoiceController.closeOverlay}, as this socket's end runs it ahead of canceling its turn. */
        void closeSession() throws Exception {
            Object opened;
            synchronized (this) {
                opened = session;
            }
            if (opened == null) return;
            var close = VoiceController.class.getDeclaredMethod("closeOverlay", OVERLAY_TYPE);
            close.setAccessible(true);
            onSocketThread(() -> close.invoke(null, opened));
            OPENED.remove(opened);
        }

        private static Class<?> voiceControllerClass(String name) {
            try {
                return Class.forName("controllers.VoiceController$" + name);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }

        /** The socket closes past the next frame's isOpen check, as Play's {@code Outbound.send} then throws. */
        void closesAtNextFrame() {
            closesAtNextFrame = true;
        }

        /**
         * Runs {@code then} once, on the thread that next asks whether the socket is open while a reply none of the
         * overlay's utterances asked for holds its floor alone: before that reply's first frame.
         */
        void onceAskedIfOpenWhileAReplyHoldsTheFloor(Executable then) throws ReflectiveOperationException {
            watchedFloor = floor();
            whileAlone.set(then);
        }

        private SpeakingFloor floor() throws ReflectiveOperationException {
            Object opened;
            synchronized (this) {
                opened = session;
            }
            assertNotNull(opened, "test precondition: the overlay is open");
            return (SpeakingFloor) field(OVERLAY_TYPE, "floor", opened);
        }

        private static Object field(Class<?> type, String name, Object owner) throws ReflectiveOperationException {
            var field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(owner);
        }

        /**
         * Waits until a reply none of the overlay's utterances asked for waits for its floor, where it can send nothing,
         * or until a frame past the first {@code sent} arrives; whether one arrived. It returns once the reply waits, so
         * that the reply goes on waiting for as long as the floor is taken is {@code SpeakingFloorTest}'s to show.
         */
        boolean speaksRatherThanWaits(int sent) throws ReflectiveOperationException {
            var floor = floor();
            var lock = (ReentrantLock) field(SpeakingFloor.class, "lock", floor);
            var changed = (Condition) field(SpeakingFloor.class, "changed", floor);
            AwaitFixture.await().alias("a reply waits for the floor or speaks").until(() -> {
                if (frames().size() > sent) return true;
                lock.lock();
                try {
                    return lock.hasWaiters(changed);
                } finally {
                    lock.unlock();
                }
            });
            return frames().size() > sent;
        }

        /** {@link #speaksRatherThanWaits}, failing with {@code spoke} if it did. */
        void awaitAReplyWaiting(int sent, String spoke) throws ReflectiveOperationException {
            assertFalse(speaksRatherThanWaits(sent), () -> spoke + ": " + frames());
        }

        @Override public void send(String data) {
            if (closesAtNextFrame) {
                closesAtNextFrame = false;
                open = false;
                throw new IllegalStateException("The outbound channel is closed");
            }
            boolean locked = Thread.holdsLock(writeLock);
            var frame = JsonParser.parseString(data);
            var hold = held.get();
            if (hold != null && hold.frame.equals(frame)) hold.awaitRelease();
            synchronized (this) {
                frames.add(frame);
                if (!locked) unlocked.add(data);
                notifyAll();
            }
        }

        /** Keeps {@code frame} from this socket until the hold is {@link HeldFrame#release released}. */
        HeldFrame hold(Map<String, Object> frame) {
            var hold = new HeldFrame(wire(frame).getFirst());
            held.set(hold);
            return hold;
        }

        /**
         * A frame whose thread is kept from sending it with the socket's write lock free, as if it had yet to take the
         * lock: were it held, no other turn could send a frame either, and none would show up ahead of this one.
         */
        final class HeldFrame {
            private final JsonElement frame;
            private final CountDownLatch reached = new CountDownLatch(1);
            private boolean released; // guarded by writeLock

            private HeldFrame(JsonElement frame) {
                this.frame = frame;
            }

            private void awaitRelease() {
                reached.countDown();
                synchronized (writeLock) {
                    try {
                        while (!released) writeLock.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }
            }

            /** Waits until a thread is about to send the frame. */
            void awaitReached() throws InterruptedException {
                assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: " + frame + " is about to be sent");
            }

            void release() {
                synchronized (writeLock) {
                    released = true;
                    writeLock.notifyAll();
                }
            }
        }

        @Override public void sendBinary(byte[] data) {
            throw new UnsupportedOperationException("the overlay's frames are JSON");
        }

        @Override public boolean isOpen() {
            var floor = watchedFloor;
            if (floor != null && floor.heldAlone()) {
                var then = whileAlone.getAndSet(null);
                try {
                    if (then != null) then.execute();
                } catch (Throwable t) {
                    throw new AssertionError(t);
                }
            }
            return open;
        }

        @Override public void close() {
            // A voice turn never closes the overlay's socket; the session does.
        }

        /** Every frame so far, failing if one was written without the socket's write lock. */
        synchronized List<JsonElement> frames() {
            assertEquals(List.of(), unlocked, "frames written outside the socket's write lock");
            return List.copyOf(frames);
        }

        /**
         * Waits up to 30 s for at least {@code count} frames, then fails with those received. A stop's flush and
         * turn_complete come from TurnCancellation's turn-cancel thread, which a turn's end never waits for.
         */
        synchronized void awaitFrames(int count) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (frames.size() < count) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                assertTrue(remainingMs > 0, "the overlay got " + frames);
                wait(remainingMs);
            }
        }

        /** Whether a frame beyond the first {@code count} arrives within {@code ms}. */
        synchronized boolean heardMoreThan(int count, long ms) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
            while (frames.size() <= count) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) return false;
                wait(remainingMs);
            }
            return true;
        }
    }

    private record RunState(SubagentRun.Status status, String outcome) {}

    private static RunState runState(Long runId) {
        return SeparateTx.run(() -> {
            SubagentRun run = SubagentRun.findById(runId);
            return new RunState(run.status, run.outcome);
        });
    }

    /** Runs a message in as a channel's inbound handler does, on a thread with no transaction of the test's. */
    private static void streamOnChannel(Conversation convo, String text, ChannelStreamingSink sink)
            throws InterruptedException {
        streamOnChannel(convo, text, sink, new RecordingSink());
    }

    /** {@link #streamOnChannel(Conversation, String, ChannelStreamingSink)}, the message's drained turn on {@code drained}. */
    private static void streamOnChannel(Conversation convo, String text, ChannelStreamingSink sink,
                                        ChannelStreamingSink drained) throws InterruptedException {
        onFreshThread(() -> AgentRunner.processInboundForAgentStreaming(convo.agent, convo.channelType, convo.peerId,
                text, sinks(sink, drained)));
    }

    /**
     * A channel's sink factory for one message: {@code inbound} for the message's own turn, then {@code drained} for the
     * turn that answers it once it waited or interrupted a reply, which streams through a sink of its own (JF-1404).
     */
    private static Function<Long, ChannelStreamingSink> sinks(ChannelStreamingSink inbound,
                                                             ChannelStreamingSink drained) {
        var built = new AtomicInteger();
        return _ -> built.getAndIncrement() == 0 ? inbound : drained;
    }

    private static void onFreshThread(Runnable body) throws InterruptedException {
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                body.run();
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "the call never returned");
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    private static AgentRunner.StreamingCallbacks callbacks(Consumer<String> onToken, Consumer<String> onComplete) {
        return new AgentRunner.StreamingCallbacks(_ -> { }, onToken, _ -> { }, _ -> { }, _ -> { }, onComplete,
                _ -> { }, () -> { });
    }

    /** A one-round chat completion that replies {@code content}. */
    private static String completion(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content);
    }

    /** A reply of {@code content}, held until {@code release} opens, opening {@code reached} once the request is in. */
    private static Responder reachedThenHeldReply(CountDownLatch reached, CountDownLatch release, String content) {
        return exchange -> {
            reached.countDown();
            release.await(30, TimeUnit.SECONDS);
            LlmReplyFixture.send(exchange, completion(content));
        };
    }

    /** Replies "Reply 1", then "Reply 2", and so on, so each answer names the call it came from. */
    private static Responder numberedReplies() {
        var sent = new AtomicInteger();
        return exchange -> LlmReplyFixture.send(exchange, completion("Reply " + sent.incrementAndGet()));
    }

    /**
     * From now on, holds each turn of {@code convo} about to save its request until {@code release} opens, opening
     * {@code reached} at the first. Returns the handle that ends it.
     */
    private static Runnable holdRequestSaves(Conversation convo, CountDownLatch reached, CountDownLatch release) {
        return AgentRunner.observeRequestSavesForTest(id -> {
            if (!id.equals(convo.id)) return;
            reached.countDown();
            await(release);
        });
    }

    /** The one request two messages that waited together become. */
    private static String batchOf(String one, String two) {
        return "[Queued messages while agent was busy]\n\n---\nMessage 1:\n" + one + "\n\n---\nMessage 2:\n" + two
                + "\n";
    }

    /** The {@link #ANNOUNCE} row a subagent's end saves in its parent conversation before resuming it. */
    private static void seedAnnounce(Conversation convo) {
        ConversationService.appendMessage(convo, MessageRole.USER, ANNOUNCE, null, null, null);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    /** The parent turn a subagent's end resumes, on a thread of its own, as {@code SubagentResponses} starts it. */
    private static VoiceTurn resumeInBackground(Conversation convo) {
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var agent = Tx.run(() -> (Agent) Agent.findById(convo.agent.id));
                var conversation = Tx.run(() -> (Conversation) Conversation.findById(convo.id));
                AgentRunner.resumeAndDeliver(agent, conversation);
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        return new VoiceTurn(thread, failure);
    }

    /** Wait until the conversation holds {@code count} rows, its last write committed. */
    private static void awaitRows(Long conversationId, int count) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).until(() -> rows(conversationId).size() >= count);
        assertEquals(count, rows(conversationId).size(), "test precondition: the rows written");
    }

    private static void awaitQueueSize(Long conversationId, int size) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(size,
                ConversationQueue.getQueueSize(conversationId), "test precondition: the queue's size"));
    }

    /** The end of the overlay's socket, on a {@code bye} or its close: the overlay is closed, then its turn canceled. */
    private static void closeOverlay(AtomicReference<AtomicBoolean> current, RecordingOverlay overlay)
            throws Exception {
        overlay.closeSession();
        var cancelCurrent = VoiceController.class.getDeclaredMethod("cancelCurrent", AtomicReference.class);
        cancelCurrent.setAccessible(true);
        onSocketThread(() -> cancelCurrent.invoke(null, current));
    }

    /** {@link #heldAfterFirstToken}, opening {@code reached} once the turn's request is in. */
    private static Responder reachedThenHeldAfterFirstToken(CountDownLatch reached, CountDownLatch release) {
        return exchange -> {
            reached.countDown();
            heldAfterFirstToken(release).respond(exchange);
        };
    }

    /** A streamed reply whose first token goes out at once and whose rest waits for {@code release}. */
    private static Responder heldAfterFirstToken(CountDownLatch release) {
        return heldAfter("Hel", "lo", release);
    }

    /** A streamed reply that sends {@code before} at once and {@code after} once {@code release} opens. */
    private static Responder heldAfter(String before, String after, CountDownLatch release) {
        return exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                out.write(deltaChunk(before));
                out.flush();
                release.await(30, TimeUnit.SECONDS);
                out.write(deltaChunk(after));
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
        };
    }

    private static byte[] deltaChunk(String content) {
        return ("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + content + "\"}}]}\n\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** One round that yields on {@code runId} beside a call that holds the round open until the turn is stopped. */
    private static String yieldAndHold(long runId) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_yield","type":"function","function":{"name":"subagent_yield","arguments":"{\\"runId\\":\\"%d\\"}"}},
                {"id":"call_hold","type":"function","function":{"name":"hold_after_yield","arguments":"{}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""".formatted(runId);
    }

    /** A tool that waits until the run is marked waited on, opens {@code started}, then waits for its turn's stop. */
    private static ToolRegistry.Tool holdAfterYield(long runId, CountDownLatch started) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return "hold_after_yield"; }
            @Override public String description() { return "Holds its round open until the turn is stopped, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                var stopped = new CountDownLatch(1);
                try (var _ = ToolContext.onCancel(stopped::countDown)) {
                    AwaitFixture.await().atMost(Duration.ofSeconds(10))
                            .until(() -> Tx.run(() -> ((SubagentRun) SubagentRun.findById(runId)).yielded));
                    started.countDown();
                    stopped.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return "held";
            }
        };
    }

    /** A run this conversation's agent started from it, still running. */
    private Long seedRunningRun(Conversation parent) {
        var child = AgentService.create(provider + "-child-" + UUID.randomUUID().toString().substring(0, 6),
                provider, MODEL);
        child.parentAgent = parent.agent;
        child.save();
        var childChat = ConversationService.create(child, SubagentSpawnTool.SUBAGENT_CHANNEL, null);
        childChat.parentConversation = parent;
        childChat.save();
        var run = new SubagentRun();
        run.parentAgent = parent.agent;
        run.childAgent = child;
        run.parentConversation = parent;
        run.childConversation = childChat;
        run.status = SubagentRun.Status.RUNNING;
        run.save();
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return run.id;
    }

    /** Wait until {@code turn}'s thread waits, inside the controller, for the overlay's socket lock the test holds. */
    private static void awaitBlockedOnTheSocket(VoiceTurn turn) {
        AwaitFixture.await().untilAsserted(() -> assertTrue(blockedInTheController(turn.thread()),
                "test precondition: the completion reached the overlay"));
    }

    /** Whether {@code thread} waits, in the queue's commit, for the conversation's lock the test holds. */
    private static boolean waitsToCommit(@Nullable Thread thread) {
        if (thread == null || thread.getState() != Thread.State.BLOCKED) return false;
        var stack = thread.getStackTrace();
        return stack.length > 0 && stack[0].getClassName().equals(ConversationQueue.class.getName())
                && stack[0].getMethodName().equals("commitIfOwner");
    }

    private static boolean blockedInTheController(Thread thread) {
        var stack = thread.getStackTrace();
        return thread.getState() == Thread.State.BLOCKED && stack.length > 0
                && stack[0].getClassName().startsWith("controllers.VoiceController");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /** The operator's Stop, run as its route runs it: on a thread of its own, its marker committed before it returns. */
    private static ConversationQueue.OperatorStop stopFromTheChatPage(Long conversationId, String channelType)
            throws InterruptedException {
        return stopFromTheChatPage(conversationId, channelType, null);
    }

    /** {@link #stopFromTheChatPage(Long, String)} naming the turn the page shows, {@code turn} (JF-226). */
    private static ConversationQueue.OperatorStop stopFromTheChatPage(Long conversationId, String channelType,
                                                                      @Nullable Long turn) throws InterruptedException {
        var outcome = new AtomicReference<ConversationQueue.OperatorStop>();
        var stopper = Thread.ofPlatform().start(() ->
                outcome.set(ConversationQueue.stopOperatorTurn(conversationId, channelType, true, turn)));
        stopper.join(10_000);
        assertFalse(stopper.isAlive(), "the stop never returned");
        return outcome.get();
    }

    /** The conversation's rows in order, each as its role and content, read in a transaction of their own. */
    private static List<String> rows(Long conversationId) {
        return SeparateTx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            return messages.stream().map(m -> m.role + " " + m.content).toList();
        });
    }

    private Conversation seedConversation(String channelType) {
        return seedConversation(channelType, provider);
    }

    private Conversation seedConversation(String channelType, String modelProvider) {
        return seedConversation(channelType, modelProvider, channelType + "-peer-" + UUID.randomUUID());
    }

    private Conversation seedConversation(String channelType, String modelProvider, String peerId) {
        var agent = new Agent();
        agent.name = "channel-stop-agent-" + UUID.randomUUID().toString().substring(0, 8);
        agent.modelProvider = modelProvider;
        agent.modelId = MODEL;
        agent.enabled = true;
        agent.save();
        var convo = ConversationService.create(agent, channelType, peerId);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return convo;
    }
}
