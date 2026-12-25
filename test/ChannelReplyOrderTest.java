import agents.AgentRunner;
import agents.QueueDrainOrchestrator;
import channels.ChannelStreamingSink;
import channels.ChannelTransport;
import channels.SlackStreamingSink;
import channels.TelegramChannel;
import channels.TelegramStreamingSink;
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
import models.TelegramBinding;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.Tx;
import utils.CircuitBreakers;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * JF-263: a Telegram, Slack or WhatsApp turn keeps its conversation until every message of its reply is sent, its files
 * included, so the reply of a message waiting behind it cannot reach the chat in between, and a stop in that time has
 * nothing left to stop; a web turn frees its conversation before its terminal frame, so a client that fires its next
 * request on that frame is never told "queued".
 */
class ChannelReplyOrderTest extends UnitTest {

    private static final String MODEL = "reply-order-model";
    private static final String PEER = "6363";
    private static final String ASK = "Tell me the story.";
    private static final String NEXT = "Which planet, and which river?";
    private static final String REPLY = "Jupiter, and the Rajang.";
    private static final String QUEUED = "Your message has been queued and will be processed shortly.";
    /** A yielded run's announce, the request a resumed turn answers. */
    private static final String ANNOUNCE = "Subagent completed (river research): the Rajang.";
    private static final String RESUMED_REPLY = "The run says the Rajang.";
    /** Two paragraphs over Telegram's 4096-character cap, so the story goes out as two messages, (1/2) and (2/2). */
    private static final String STORY = "a".repeat(3000) + "\n\n" + "b".repeat(3000);
    private static final String BAD_REQUEST = "{\"error\":{\"message\":\"bad request\"}}";
    /**
     * How long each of a slow channel's sends and uploads takes while the turn keeps its conversation. A turn that gives
     * it up hands the waiting message on at once, and the send then stays open until the chat shows it: {@link #holdTheSend}.
     * A turn that gave it up on a timer would pass unless its sends outlast the timer: over a second in all in the file
     * and picture tests, whose turns stream, and in the reaction test, whose turn does not. A streamed turn's error ends
     * it on a path of its own, so the error test holds that one send for a second.
     */
    private volatile Duration sendWindow = Duration.ofMillis(250);

    private HttpServer llmServer;
    private String provider;
    private Long agentId;
    /** Held until the test opens {@code release}: the first model call, so the test can queue a message behind it. */
    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicBoolean firstTaken = new AtomicBoolean();
    /** When set, the first model call fails with it instead of answering. */
    private volatile @Nullable Integer firstStatus;
    /** What the first model call answers. */
    private volatile String firstReply = STORY;
    /** When set, a model call that reads {@link #ANNOUNCE} is held until the test opens {@code resumedRelease}. */
    private volatile boolean holdResumed;
    private final CountDownLatch resumedReached = new CountDownLatch(1);
    private final CountDownLatch resumedRelease = new CountDownLatch(1);
    /** How many messages wait behind the turn whose reply is being sent, for as long as it keeps its conversation. */
    private volatile int waiting = 1;
    /** When set, a document is still uploading once this line's send is over, as a picture's full-quality copy can be. */
    private volatile @Nullable String documentOutlasts;

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.canonicalForTest();
        provider = "reply-order-" + UUID.randomUUID().toString().substring(0, 8);
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", this::answer);
        llmServer.start();
        var baseUrl = "http://127.0.0.1:" + llmServer.getAddress().getPort();
        Tx.run(() -> {
            ConfigService.set("provider." + provider + ".baseUrl", baseUrl);
            ConfigService.set("provider." + provider + ".apiKey", "sk-test");
            ConfigService.set("provider." + provider + ".models",
                    "[{\"id\":\"" + MODEL + "\",\"name\":\"Reply order\",\"contextWindow\":100000,\"maxTokens\":4096}]");
            return null;
        });
        // refresh() returns at once while another thread's refresh runs, and that one may predate this commit.
        AwaitFixture.await().untilAsserted(() -> {
            ProviderRegistry.refresh();
            assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        });
        agentId = Tx.run(() -> {
            var agent = AgentService.create(provider, provider, MODEL);
            agent.enabled = true;
            agent.save();
            return agent.id;
        });
    }

    @AfterEach
    void tearDown() {
        try {
            release.countDown();
            resumedRelease.countDown();
            if (llmServer != null) llmServer.stop(0);
            Tx.run(() -> {
                for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                    ConfigService.delete("provider." + provider + suffix);
                }
                return null;
            });
            ProviderRegistry.refresh();
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        } finally {
            ToolRegistryFixture.release();
        }
    }

    // --- the order the person's Telegram chat receives the two replies in ---

    @Test
    void aStreamedTelegramReplyReachesTheChatWholeBeforeTheWaitingMessagesReply() throws Exception {
        assertEquals(List.of("(1/2)", "(2/2)", REPLY), chatWithAMessageWaitingBehind((token, conversationId) ->
                AgentRunner.processInboundForAgentStreaming(agent(), "telegram", PEER, ASK,
                        id -> new TelegramStreamingSink(token, PEER, agent(), id, "private", null, null))));
    }

    @Test
    void aWaitingMessagesReplyReachesTheChatWholeBeforeTheReplyOfTheMessageWaitingBehindIt() throws Exception {
        assertEquals(List.of("(1/2)", "(2/2)", REPLY), chatWithAMessageWaitingBehind((_, conversationId) -> {
            var waiting = new ConversationQueue.QueuedMessage(ASK, "telegram", PEER, agent(), false, List.of());
            long generation = ConversationQueue.tryAcquireOwnership(conversationId, waiting, null);
            assertNotEquals(ConversationQueue.NOT_ACQUIRED, generation, "test precondition: the conversation is free");
            QueueDrainOrchestrator.runOwned(conversationId, generation, List.of(waiting));
        }));
    }

    @Test
    void aTelegramReactionsReplyReachesTheChatWholeBeforeTheWaitingMessagesReply() throws Exception {
        // The reaction notifier's turn: run in full, its reply sent with the bot's own send.
        sendWindow = Duration.ofMillis(600);
        assertEquals(List.of("(1/2)", "(2/2)", REPLY), chatWithAMessageWaitingBehind((token, _) ->
                AgentRunner.processInboundForAgent(agent(), "telegram", PEER, ASK,
                        (peer, text) -> TelegramChannel.forToken(token).sendText(peer, text, agent()))));
    }

    @Test
    void aTelegramReplysWorkspaceFileAndClosingTextReachTheChatBeforeTheWaitingMessagesReply() throws Exception {
        // The incident's shape: the story in two parts, the saved file, then a closing line.
        firstReply = STORY + "\n\n[annealing.md](annealing.md)\n\nThat is the story.";
        AgentService.writeWorkspaceFile(agent().name, "annealing.md", "# Annealing");
        assertEquals(List.of("(1/2)", "(2/2)", "senddocument", "That is the story.", REPLY),
                chatShownWithAMessageWaitingBehind(5));
    }

    @Test
    void aTelegramReplysFullQualityPictureCopyReachesTheChatBeforeTheWaitingMessagesReply() throws Exception {
        // The picture goes out as a photo, and its full-quality copy as a document uploading beside the closing line.
        firstReply = STORY + "\n\n[chart.png](chart.png)\n\nThat is all.";
        AgentService.writeWorkspaceFile(agent().name, "chart.png", "png");
        documentOutlasts = "That is all.";
        assertEquals(List.of("(1/2)", "(2/2)", "sendphoto", "That is all.", "senddocument", REPLY),
                chatShownWithAMessageWaitingBehind(6));
    }

    @Test
    void aResumedTurnsReplyReachesTheChatWholeBeforeTheWaitingMessagesReply() throws Exception {
        assertEquals(List.of("(1/2)", "(2/2)", REPLY), chatWithAMessageWaitingBehind((_, conversationId) -> {
            Conversation chat = Tx.run(() -> {
                Conversation found = Conversation.findById(conversationId);
                // The yielded run's announce: the request the resumed turn answers.
                ConversationService.appendUserMessage(found, "[subagent result] " + ASK);
                return found;
            });
            AgentRunner.resumeAndDeliver(agent(), chat);
        }));
    }

    @Test
    void aMessageArrivingWhileATurnRunsIsToldItIsQueuedThroughItsOwnSendAndAnsweredAfterTheReply() throws Exception {
        var told = new CopyOnWriteArrayList<String>();
        // The reaction notifier's and the webhooks' send: the queued notice goes there, not to the turn ahead's.
        assertEquals(List.of("(1/2)", "(2/2)", REPLY), chatWithAMessageWaitingBehind((token, _) ->
                AgentRunner.processInboundForAgentStreaming(agent(), "telegram", PEER, ASK,
                        id -> new TelegramStreamingSink(token, PEER, agent(), id, "private", null, null)),
                () -> AgentRunner.processInboundForAgent(agent(), "telegram", PEER, NEXT,
                        (peer, text) -> told.add(peer + " " + text))));
        assertEquals(List.of(PEER + " " + QUEUED), told);
    }

    @Test
    void aSendThatThrowsReachesTheCallerAndStillFreesTheConversationForTheWaitingMessage() throws Exception {
        var conversationId = conversation("telegram", PEER);
        var failure = new AtomicReference<Throwable>();
        var turn = Thread.ofVirtual().start(() -> {
            try {
                AgentRunner.processInboundForAgent(agent(), "telegram", PEER, ASK, (_, _) -> {
                    throw new IllegalStateException("Telegram is down");
                });
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        queueBehindTheModelCall(conversationId, "telegram", PEER);
        turn.join(30_000);
        assertFalse(turn.isAlive(), "the first turn's call never returned");
        AwaitFixture.awaitIdle(conversationId);

        assertInstanceOf(IllegalStateException.class, failure.get());
        assertEquals("Telegram is down", failure.get().getMessage());
        assertEquals(List.of("user " + ASK, "assistant " + STORY, "user " + NEXT, "assistant " + REPLY),
                rows(conversationId));
    }

    // --- a stop while the reply is being sent: nothing to stop, and the waiting message still runs after it ---

    @Test
    void aStopWhileAStreamedChannelReplyIsSentStopsNothingAndTheWaitingMessageRunsAfterIt() throws Exception {
        var peer = "telegram-peer-" + UUID.randomUUID();
        var conversationId = conversation("telegram", peer);
        var sink = new SlowSink(conversationId);
        var stops = new CopyOnWriteArrayList<ConversationQueue.OperatorStop>();
        sink.whileEnding = () -> stopBothWays(conversationId, stops);
        AgentRunner.processInboundForAgentStreaming(agent(), "telegram", peer, ASK, _ -> sink);
        queueBehindTheModelCall(conversationId, "telegram", peer);
        sink.awaitEnd();
        AwaitFixture.awaitIdle(conversationId);

        assertEquals(List.of(ConversationQueue.OperatorStop.IDLE, ConversationQueue.OperatorStop.IDLE), stops);
        assertEquals(List.of("seal " + STORY), sink.events());
        assertEquals(List.of("user " + ASK, "assistant " + STORY), sink.rowsAtItsEnd(),
                "while the reply was being sent the waiting message had not run");
        assertEquals(List.of("user " + ASK, "assistant " + STORY, "user " + NEXT, "assistant " + REPLY),
                rows(conversationId));
    }

    @Test
    void aStopWhileASyncChannelTurnSendsItsReplyStopsNothingAndTheWaitingMessageRunsAfterIt() throws Exception {
        var conversationId = conversation("telegram", PEER);
        var stops = new CopyOnWriteArrayList<ConversationQueue.OperatorStop>();
        var sent = new CopyOnWriteArrayList<String>();
        var rowsWhenSent = new AtomicReference<List<String>>();
        var turn = Thread.ofVirtual().start(() -> AgentRunner.processInboundForAgent(agent(), "telegram", PEER, ASK,
                (_, text) -> {
                    stopBothWays(conversationId, stops);
                    sent.add(text);
                    rowsWhenSent.set(rows(conversationId));
                }));
        queueBehindTheModelCall(conversationId, "telegram", PEER);
        turn.join(30_000);
        assertFalse(turn.isAlive(), "the first turn's call never returned");
        AwaitFixture.awaitIdle(conversationId);

        assertEquals(List.of(ConversationQueue.OperatorStop.IDLE, ConversationQueue.OperatorStop.IDLE), stops);
        assertEquals(List.of(STORY), sent);
        assertEquals(List.of("user " + ASK, "assistant " + STORY), rowsWhenSent.get());
        assertEquals(List.of("user " + ASK, "assistant " + STORY, "user " + NEXT, "assistant " + REPLY),
                rows(conversationId));
    }

    @Test
    void aStopOfAResumedTurnWhoseRunReportedWhileTheTurnAheadRanStopsItTellsThePersonAndRunsTheWaitingMessage()
            throws Exception {
        holdResumed = true;
        try (var telegram = new MockTelegramServer()) {
            var token = bindTelegram(telegram);
            waiting = 2;
            try {
                var conversationId = conversation("telegram", PEER);
                slowly(telegram, conversationId);
                AgentRunner.processInboundForAgentStreaming(agent(), "telegram", PEER, ASK,
                        id -> new TelegramStreamingSink(token, PEER, agent(), id, "private", null, null));
                ConversationQueue.OperatorStop stop;
                try {
                    assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the first turn reached the model");
                    // Saved while the turn runs, so the turn's reply lands after it and the rows read it answered.
                    reportTheRunsResult(conversationId);
                    assertFalse(ConversationQueue.tryAcquire(conversationId,
                            new ConversationQueue.QueuedMessage(NEXT, "telegram", PEER, agent())));
                    assertEquals(2, ConversationQueue.getQueueSize(conversationId),
                            "test precondition: the resumed turn and the message wait behind the running turn");
                    release.countDown();
                    assertTrue(resumedReached.await(30, TimeUnit.SECONDS),
                            "test precondition: the resumed turn reached the model");
                    waiting = 1;
                    stop = ConversationQueue.stopOperatorTurn(conversationId, "telegram");
                } finally {
                    release.countDown();
                    resumedRelease.countDown();
                }
                awaitSent(telegram, 4);
                AwaitFixture.awaitIdle(conversationId);

                assertEquals(ConversationQueue.OperatorStop.STOPPED, stop, "the resumed turn had saved no reply");
                assertEquals(List.of("(1/2)", "(2/2)", AgentRunner.STOP_NOTICE, REPLY),
                        sentTexts(telegram).stream().map(ChannelReplyOrderTest::label).toList());
                assertEquals(List.of("user " + ASK, "user " + ANNOUNCE, "assistant " + STORY, "user " + NEXT,
                        "assistant " + REPLY), rows(conversationId));
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }
    }

    @Test
    void aStopWhileAReplyIsSentStopsNothingThoughARunReportedAfterTheReplyWasSaved() throws Exception {
        release.countDown();
        try (var telegram = new MockTelegramServer()) {
            var token = bindTelegram(telegram);
            try {
                var conversationId = conversation("telegram", PEER);
                var stops = new CopyOnWriteArrayList<ConversationQueue.OperatorStop>();
                var sent = new CopyOnWriteArrayList<String>();
                var reported = new AtomicBoolean();
                var turn = Thread.ofVirtual().start(() -> AgentRunner.processInboundForAgent(agent(), "telegram",
                        PEER, ASK, (_, text) -> {
                            // Once: a stop that wrongly stops the turn sends its notice through this same send.
                            if (reported.compareAndSet(false, true)) {
                                // The run's announce is now the newest request, and no reply follows it yet.
                                reportTheRunsResult(conversationId);
                                stopBothWays(conversationId, stops);
                            }
                            sent.add(text);
                        }));
                turn.join(30_000);
                assertFalse(turn.isAlive(), "the first turn's call never returned");
                awaitSent(telegram, 1);
                AwaitFixture.awaitIdle(conversationId);

                assertEquals(List.of(ConversationQueue.OperatorStop.IDLE, ConversationQueue.OperatorStop.IDLE), stops);
                assertEquals(List.of(STORY), sent);
                assertEquals(List.of(RESUMED_REPLY), sentTexts(telegram), "the resumed turn's reply, on the channel");
                assertEquals(List.of("user " + ASK, "assistant " + STORY, "user " + ANNOUNCE,
                        "assistant " + RESUMED_REPLY), rows(conversationId));
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }
    }

    // --- Slack and WhatsApp: the waiting message runs only once the reply is sent ---

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"telegram", "slack", "whatsapp"})
    void aStreamedChannelTurnsWaitingMessageStartsOnlyOnceItsSinkHasSentTheReply(String channel) throws Exception {
        var peer = channel + "-peer-" + UUID.randomUUID();
        var conversationId = conversation(channel, peer);
        var sink = new SlowSink(conversationId);
        AgentRunner.processInboundForAgentStreaming(agent(), channel, peer, ASK, _ -> sink);
        queueBehindTheModelCall(conversationId, channel, peer);
        sink.awaitEnd();
        AwaitFixture.awaitIdle(conversationId);

        assertEquals(List.of("seal " + STORY), sink.events());
        assertEquals(List.of("user " + ASK, "assistant " + STORY), sink.rowsAtItsEnd(),
                "while the reply was being sent the waiting message had not run");
        assertEquals(List.of("user " + ASK, "assistant " + STORY, "user " + NEXT, "assistant " + REPLY),
                rows(conversationId));
    }

    @Test
    void aStreamedChannelTurnsWaitingMessageStartsOnlyOnceItsSinkHasSentTheError() throws Exception {
        firstStatus = 400;
        sendWindow = Duration.ofSeconds(1);
        var peer = "slack-peer-" + UUID.randomUUID();
        var conversationId = conversation("slack", peer);
        var sink = new SlowSink(conversationId);
        AgentRunner.processInboundForAgentStreaming(agent(), "slack", peer, ASK, _ -> sink);
        queueBehindTheModelCall(conversationId, "slack", peer);
        sink.awaitEnd();
        AwaitFixture.awaitIdle(conversationId);

        assertEquals(List.of("error HTTP 400: " + BAD_REQUEST), sink.events());
        assertEquals(List.of("user " + ASK), sink.rowsAtItsEnd(),
                "while the error was being sent the waiting message had not run");
        assertEquals(List.of("user " + ASK, "user " + NEXT, "assistant " + REPLY), rows(conversationId));
    }

    @Test
    void aSlackReplysLinkedFileIsUploadedBeforeTheWaitingMessageRuns() throws Exception {
        var agent = agent();
        firstReply = "The story is saved as [annealing.md](annealing.md).";
        AgentService.writeWorkspaceFile(agent.name, "annealing.md", "# Annealing");
        var peer = "slack-peer-" + UUID.randomUUID();
        var conversationId = conversation("slack", peer);
        var slack = new SlowUploadSlacker(conversationId);
        AgentRunner.processInboundForAgentStreaming(agent, "slack", peer, ASK,
                _ -> new SlackStreamingSink(peer, null, "U1", slack, 0L, agent.name));
        queueBehindTheModelCall(conversationId, "slack", peer);
        slack.awaitUpload();
        AwaitFixture.awaitIdle(conversationId);

        assertEquals(List.of("annealing.md"), slack.uploaded);
        assertEquals(List.of("user " + ASK, "assistant " + firstReply), slack.rowsAtUploadEnd,
                "while the file was being uploaded the waiting message had not run");
        assertEquals(List.of("user " + ASK, "assistant " + firstReply, "user " + NEXT, "assistant " + REPLY),
                rows(conversationId));
    }

    // --- web: the next request, fired on the terminal frame, starts ---

    @Test
    void aWebRequestFiredOnTheTerminalFrameOfTheTurnBeforeItStartsAndIsNotQueued() throws Exception {
        release.countDown();
        var conversationId = conversation("web", "admin");
        var nextStart = new AtomicReference<AgentRunner.TurnStart>();
        var nextReply = new AtomicReference<String>();
        var nextEnded = new CountDownLatch(1);
        var next = callbacks(content -> {
            nextReply.set(content);
            nextEnded.countDown();
        });
        var first = callbacks(_ -> {
            try {
                nextStart.set(AgentRunner.startStreaming(agent(), conversationId, "admin", NEXT, next, null, null)
                        .get(30, TimeUnit.SECONDS));
            } catch (Exception e) {
                nextReply.set("not started: " + e);
                nextEnded.countDown();
            }
        });
        AgentRunner.startStreaming(agent(), conversationId, "admin", ASK, first, null, null).get(30, TimeUnit.SECONDS);
        assertTrue(nextEnded.await(30, TimeUnit.SECONDS), "the next turn never ended");
        AwaitFixture.awaitIdle(conversationId);

        assertEquals(REPLY, nextReply.get(), "the next request's reply, or why it never started");
        assertEquals(AgentRunner.TurnStart.Outcome.STARTED, nextStart.get().outcome());
        assertEquals(List.of("user " + ASK, "assistant " + STORY, "user " + NEXT, "assistant " + REPLY),
                rows(conversationId));
    }

    // --- helpers ---

    private interface FirstTurn {
        void run(String token, Long conversationId) throws Exception;
    }

    /**
     * Runs {@code first} on a Telegram chat whose sends are {@link #slowly slow}, queues {@link #NEXT} once its model
     * call is under way, and returns the chat's messages in the order Telegram received them: a story part as its
     * marker, any other as its text.
     */
    private List<String> chatWithAMessageWaitingBehind(FirstTurn first) throws Exception {
        return chatWithAMessageWaitingBehind(first, null);
    }

    /** {@link #chatWithAMessageWaitingBehind(FirstTurn)} that queues {@link #NEXT} with {@code enqueue}, when given. */
    private List<String> chatWithAMessageWaitingBehind(FirstTurn first, @Nullable Runnable enqueue) throws Exception {
        return onTelegram(first, enqueue, telegram -> {
            awaitSent(telegram, 3);
            return sentTexts(telegram).stream().map(ChannelReplyOrderTest::label).toList();
        });
    }

    /**
     * Runs a streamed Telegram turn on a chat whose sends are {@link #slowly slow}, queues {@link #NEXT} behind it, and
     * returns the first {@code count} messages in the order the chat shows them: the order Telegram answered their
     * sends, a file as its upload method.
     */
    private List<String> chatShownWithAMessageWaitingBehind(int count) throws Exception {
        return onTelegram((token, _) -> AgentRunner.processInboundForAgentStreaming(agent(), "telegram", PEER, ASK,
                        id -> new TelegramStreamingSink(token, PEER, agent(), id, "private", null, null)),
                null, telegram -> {
                    awaitShown(telegram, count);
                    return shown(telegram);
                });
    }

    private interface ChatRead {
        List<String> read(MockTelegramServer telegram) throws Exception;
    }

    private List<String> onTelegram(FirstTurn first, @Nullable Runnable enqueue, ChatRead read) throws Exception {
        try (var telegram = new MockTelegramServer()) {
            var token = bindTelegram(telegram);
            try {
                var conversationId = conversation("telegram", PEER);
                slowly(telegram, conversationId);
                var failure = new AtomicReference<Throwable>();
                var turn = Thread.ofVirtual().start(() -> {
                    try {
                        first.run(token, conversationId);
                    } catch (Throwable t) {
                        failure.set(t);
                    }
                });
                if (enqueue == null) {
                    queueBehindTheModelCall(conversationId, "telegram", PEER);
                } else {
                    queueBehindTheModelCall(conversationId, enqueue);
                }
                turn.join(30_000);
                assertFalse(turn.isAlive(), "the first turn's call never returned");
                if (failure.get() != null) throw new AssertionError(failure.get());
                var chat = read.read(telegram);
                AwaitFixture.awaitIdle(conversationId);
                return chat;
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }
    }

    /** Waits for the first turn's model call, queues {@link #NEXT} behind it as an inbound message is, then lets it answer. */
    private void queueBehindTheModelCall(Long conversationId, String channel, String peer) throws InterruptedException {
        queueBehindTheModelCall(conversationId, () -> assertFalse(ConversationQueue.tryAcquire(conversationId,
                new ConversationQueue.QueuedMessage(NEXT, channel, peer, agent())),
                "test precondition: the message waits behind the running turn"));
    }

    /** Waits for the first turn's model call, queues {@link #NEXT} behind it with {@code enqueue}, then lets it answer. */
    private void queueBehindTheModelCall(Long conversationId, Runnable enqueue) throws InterruptedException {
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the first turn reached the model");
            enqueue.run();
            assertEquals(1, ConversationQueue.getQueueSize(conversationId),
                    "test precondition: the message waits behind the running turn");
        } finally {
            release.countDown();
        }
    }

    /** A yielded run's announce saved as the conversation's newest request, then its resumed turn started. */
    private void reportTheRunsResult(Long conversationId) {
        Conversation chat = Tx.run(() -> {
            Conversation found = Conversation.findById(conversationId);
            ConversationService.appendUserMessage(found, ANNOUNCE);
            return found;
        });
        AgentRunner.resumeAndDeliver(agent(), chat);
    }

    /** The operator's Stop, then the person's own {@code /stop} on the channel, each outcome added to {@code stops}. */
    private static void stopBothWays(Long conversationId, List<ConversationQueue.OperatorStop> stops) {
        stops.add(ConversationQueue.stopOperatorTurn(conversationId, "telegram"));
        stops.add(ConversationQueue.stopOperatorTurn(conversationId, "telegram", false));
    }

    private static String label(String text) {
        if (text.startsWith("aaa") && text.endsWith("(1/2)")) return "(1/2)";
        if (text.startsWith("bbb") && text.endsWith("(2/2)")) return "(2/2)";
        return text;
    }

    private void answer(HttpExchange exchange) throws IOException {
        var request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        // NEXT reaches a request only once its own turn saved it: no earlier turn's history holds it.
        boolean answersNext = request.contains(NEXT);
        // The resumed turn's: the first call is under way before the announce is saved.
        if (!answersNext && request.contains(ANNOUNCE)) {
            if (holdResumed) {
                resumedReached.countDown();
                try {
                    resumedRelease.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            LlmReplyFixture.send(exchange, completion(RESUMED_REPLY));
            return;
        }
        if (!answersNext && firstTaken.compareAndSet(false, true)) {
            reached.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            var status = firstStatus;
            if (status != null) {
                var body = BAD_REQUEST.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
                return;
            }
        }
        LlmReplyFixture.send(exchange, completion(answersNext ? REPLY : firstReply));
    }

    private static String completion(String content) {
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", content);
        var choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("message", message);
        choice.addProperty("finish_reason", "stop");
        var choices = new JsonArray();
        choices.add(choice);
        var usage = new JsonObject();
        usage.addProperty("prompt_tokens", 10);
        usage.addProperty("completion_tokens", 5);
        var root = new JsonObject();
        root.add("choices", choices);
        root.add("usage", usage);
        return root.toString();
    }

    /**
     * A channel's sink whose ending send is a slow channel's: {@link #holdTheSend held open}, past the waiting message's
     * request if a turn saves it early. It records the conversation's rows as it ends.
     */
    private final class SlowSink implements ChannelStreamingSink {
        private final Long conversationId;
        private final List<String> events = new ArrayList<>(); // guarded by this
        private final CountDownLatch ended = new CountDownLatch(1);
        private volatile List<String> rowsAtItsEnd = List.of();
        /** Run on the turn's thread as the sink starts to end, while the turn still owns its conversation. */
        volatile Runnable whileEnding = () -> { };

        SlowSink(Long conversationId) {
            this.conversationId = conversationId;
        }

        @Override public void startTypingHeartbeat() {
            // the cue is the channel's own
        }

        @Override public void update(String token) {
            // the live preview plays no part in the order
        }

        @Override public void seal(String fullText) {
            end("seal " + fullText);
        }

        @Override public void errorFallback(Exception e) {
            end("error " + e.getMessage());
        }

        @Override public void cancel() {
            end("cancel");
        }

        @Override public void stop(@Nullable String notice) {
            end("stop " + notice);
        }

        @Override public void toolProgress(@Nullable String toolName) {
            // no tools run
        }

        @Override public void collectGeneratedAttachments(List<String> attachmentUuids) {
            // no tools run
        }

        private void end(String event) {
            synchronized (this) {
                events.add(event);
            }
            whileEnding.run();
            try {
                holdTheSend(conversationId, () -> rows(conversationId).contains("user " + NEXT));
            } finally {
                rowsAtItsEnd = rows(conversationId);
                ended.countDown();
            }
        }

        synchronized List<String> events() {
            return List.copyOf(events);
        }

        List<String> rowsAtItsEnd() {
            return rowsAtItsEnd;
        }

        void awaitEnd() throws InterruptedException {
            assertTrue(ended.await(30, TimeUnit.SECONDS), "the turn never ended its sink; heard " + events());
        }
    }

    /**
     * Slack, as {@link SlackStreamingSink} reaches it, whose file upload is a large one's: {@link #holdTheSend held open},
     * past the waiting message's request if a turn saves it early. It records the conversation's rows as the upload ends.
     */
    private final class SlowUploadSlacker implements SlackStreamingSink.Slacker {
        private final Long conversationId;
        final List<String> uploaded = new CopyOnWriteArrayList<>();
        private final CountDownLatch uploadEnded = new CountDownLatch(1);
        volatile List<String> rowsAtUploadEnd = List.of();

        SlowUploadSlacker(Long conversationId) {
            this.conversationId = conversationId;
        }

        @Override public @Nullable String startStream(String channelId, @Nullable String threadTs,
                                                      @Nullable String recipientUserId, String initialMarkdown) {
            return null;
        }

        @Override public boolean appendStream(String channelId, String ts, String markdownDelta) {
            return true;
        }

        @Override public boolean stopStream(String channelId, String ts) {
            return true;
        }

        @Override public void setStatus(String channelId, @Nullable String threadTs, String status) {
            // no assistant thread here
        }

        @Override public void postFallback(String channelId, String text, @Nullable String threadTs) {
            // the reply's text plays no part in the order
        }

        @Override public String postMessage(String channelId, String text, @Nullable String threadTs) {
            return "1700000000.0001";
        }

        @Override public boolean editMessage(String channelId, String ts, String text) {
            return true;
        }

        @Override public boolean deleteMessage(String channelId, String ts) {
            return true;
        }

        @Override public boolean uploadFile(String peerId, @Nullable String threadTs, File file, String displayName,
                                            @Nullable String caption) {
            uploaded.add(displayName);
            try {
                holdTheSend(conversationId, () -> rows(conversationId).contains("user " + NEXT));
            } finally {
                rowsAtUploadEnd = rows(conversationId);
                uploadEnded.countDown();
            }
            return true;
        }

        void awaitUpload() throws InterruptedException {
            assertTrue(uploadEnded.await(30, TimeUnit.SECONDS), "the sink never uploaded the file");
        }
    }

    /** A web client's callbacks: its terminal frame, the reply or the error, goes to {@code onEnd}. */
    private static AgentRunner.StreamingCallbacks callbacks(Consumer<String> onEnd) {
        return new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { }, onEnd,
                e -> onEnd.accept("error " + e.getMessage()), () -> onEnd.accept("canceled"));
    }

    private static List<String> sentTexts(MockTelegramServer telegram) {
        return telegram.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .map(r -> JsonParser.parseString(r.body()).getAsJsonObject().get("text").getAsString())
                .toList();
    }

    /** The messages Telegram answered the sends of, in that order: a text as its {@link #label}, a file as its method. */
    private static List<String> shown(MockTelegramServer telegram) {
        return telegram.answered().stream()
                .filter(ChannelReplyOrderTest::reachesTheChat)
                .map(ChannelReplyOrderTest::shownAs)
                .toList();
    }

    private static boolean reachesTheChat(MockTelegramServer.RecordedRequest request) {
        return List.of("sendmessage", "sendphoto", "senddocument").contains(request.method().toLowerCase());
    }

    private static String shownAs(MockTelegramServer.RecordedRequest request) {
        return request.method().equalsIgnoreCase("sendMessage")
                ? label(JsonParser.parseString(request.body()).getAsJsonObject().get("text").getAsString().strip())
                : request.method().toLowerCase();
    }

    private static void awaitShown(MockTelegramServer telegram, int count) {
        AwaitFixture.await().untilAsserted(() -> {
            var shown = shown(telegram);
            assertEquals(count, shown.size(), () -> "Telegram showed " + shown);
        });
    }

    private static void awaitSent(MockTelegramServer telegram, int count) {
        AwaitFixture.await().untilAsserted(() -> {
            var sent = sentTexts(telegram);
            assertEquals(count, sent.size(), () -> "Telegram received " + sent);
        });
    }

    /** Has {@code telegram} hold each message and file sent to the chat, but the waiting message's own reply. */
    private void slowly(MockTelegramServer telegram, Long conversationId) {
        telegram.beforeAnswering(request -> {
            if (!reachesTheChat(request) || shownAs(request).equals(REPLY)) return;
            var line = documentOutlasts;
            if (line != null && request.method().equalsIgnoreCase("sendDocument")) {
                AwaitFixture.await().until(() -> shown(telegram).contains(line));
            }
            holdTheSend(conversationId, () -> shown(telegram).contains(REPLY));
        });
    }

    /**
     * Holds a send open for {@link #sendWindow}, as a slow channel does. If in that time a turn takes a message that
     * should still be {@link #waiting}, the send stays open until {@code overtaken}, so what the test reads shows it.
     */
    private void holdTheSend(Long conversationId, Callable<Boolean> overtaken) {
        long end = System.nanoTime() + sendWindow.toNanos();
        BooleanSupplier taken = () -> ConversationQueue.getQueueSize(conversationId) < waiting;
        AwaitFixture.await().until(() -> taken.getAsBoolean() || System.nanoTime() >= end);
        if (taken.getAsBoolean()) AwaitFixture.await().atMost(Duration.ofSeconds(10)).until(overtaken);
    }

    /** The conversation's rows in order, each as its role and content. */
    private static List<String> rows(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            return messages.stream().map(m -> m.role + " " + m.content).toList();
        });
    }

    private String bindTelegram(MockTelegramServer telegram) {
        var token = "reply-order-" + System.nanoTime();
        Tx.run(() -> {
            var binding = new TelegramBinding();
            binding.agent = Agent.findById(agentId);
            binding.botToken = token;
            binding.telegramUserId = PEER;
            binding.transport = ChannelTransport.POLLING;
            binding.enabled = true;
            binding.save();
            return null;
        });
        telegram.start();
        TelegramChannel.installForTest(token, telegram.telegramUrl());
        return token;
    }

    private Agent agent() {
        return Tx.run(() -> Agent.findById(agentId));
    }

    private Long conversation(String channelType, String peerId) {
        return Tx.run(() -> ConversationService.findOrCreate(Agent.findById(agentId), channelType, peerId).id);
    }
}
