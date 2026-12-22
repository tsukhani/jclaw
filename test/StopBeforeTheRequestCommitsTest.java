import agents.AgentRunner;
import agents.ConversationSink;
import channels.ChannelTransport;
import channels.SlackChannel;
import channels.TelegramChannel;
import channels.WhatsAppChannel;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.MessageRole;
import models.SlackBinding;
import models.TelegramBinding;
import models.WhatsAppBinding;
import models.WhatsAppConversationWindow;
import models.WhatsAppTransport;
import org.awaitility.core.ThrowingRunnable;
import org.hibernate.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.DB;
import play.db.jpa.JPA;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationQueue.OperatorStop;
import services.ConversationQueue.QueuedMessage;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import utils.AppClock;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/**
 * JF-225: a stop that lands while a turn's request row is written but not yet committed reads the conversation without
 * it, as the live database's READ COMMITTED does, so it cannot write that request's marker itself. The marker goes
 * under the request once the row commits, before anything the next message adds. The test database's pooled
 * connections read committed rows only, as the live database's do; so that no test rests on the pool's default, each
 * stop here either reads through a connection set to READ COMMITTED or, in the {@code withEveryConnection...} tests,
 * runs with every pooled connection held at that level for the whole run.
 */
class StopBeforeTheRequestCommitsTest extends UnitTest {

    private static final String MODEL = "uncommitted-stop-model";
    private static final String EARLIER = "What is two and two?";
    private static final String EARLIER_REPLY = "Four.";
    private static final String ASK = "Summarize the report.";
    private static final String NEXT = "And the appendix?";
    private static final String NEXT_REPLY = "The appendix lists the sources.";
    private static final String PEER = "5151";
    private static final String MARKER = "assistant (stop_marker): " + ConversationService.STOP_MARKER_CONTENT;
    private static final List<String> EARLIER_ROWS = List.of("user: " + EARLIER, "assistant: " + EARLIER_REPLY);
    private static final Map<Integer, String> ISOLATION_LEVELS = Map.of(
            Connection.TRANSACTION_READ_UNCOMMITTED, "READ UNCOMMITTED",
            Connection.TRANSACTION_READ_COMMITTED, "READ COMMITTED",
            Connection.TRANSACTION_REPEATABLE_READ, "REPEATABLE READ",
            Connection.TRANSACTION_SERIALIZABLE, "SERIALIZABLE");
    /** The channels whose messages reach an agent through a binding, which a turn's reply and a stop's notice go to. */
    private static final Set<String> BOUND_CHANNELS = Set.of("telegram", "slack", "whatsapp");
    /** The window in which a hand-over or a second notice that came too soon would show. */
    private static final Duration HAND_OVER = Duration.ofMillis(500);

    private final CountDownLatch modelCalled = new CountDownLatch(1);
    private HttpServer llmServer;
    private String provider;

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.canonicalForTest();
        provider = "uncommitted-stop-" + UUID.randomUUID().toString().substring(0, 8);
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                modelCalled.countDown();
                LlmReplyFixture.send(exchange, """
                        {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                        "usage":{"prompt_tokens":120,"completion_tokens":6,"total_tokens":126}}""".formatted(NEXT_REPLY));
            } catch (Exception _) {
                exchange.close();
            }
        });
        llmServer.start();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"Uncommitted stop\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        // refresh() returns at once while another thread's refresh runs, and that one may predate this commit.
        AwaitFixture.await().untilAsserted(() -> {
            ProviderRegistry.refresh();
            assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        });
    }

    @AfterEach
    void tearDown() {
        try {
            if (llmServer != null) llmServer.stop(0);
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + provider + suffix);
            }
            ProviderRegistry.refresh();
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        } finally {
            ToolRegistryFixture.release();
        }
    }

    @Test
    void aStopWhileTheSyncProloguesRequestIsUncommittedLeavesTheMarkerUnderIt() throws Exception {
        var convo = seedConversation("web", "web-" + UUID.randomUUID());
        var stop = new AtomicReference<OperatorStop>();

        whileTheSyncPrologueHoldsItsRequest(convo, ASK,
                () -> stop.set(readingCommittedRowsOnly(() -> ConversationQueue.stopOperatorTurn(convo.id, "web"))));
        AwaitFixture.awaitIdle(convo.id);
        awaitCommitted(convo.id, "user: " + ASK);

        assertEquals(OperatorStop.STOPPED, stop.get());
        assertEquals(rows(EARLIER_ROWS, "user: " + ASK, MARKER), committedRows(convo.id, "id"));
    }

    @Test
    void theMessageQueuedBehindTheStoppedRequestRunsOnlyOnceTheMarkerIsUnderIt() throws Exception {
        var convo = seedConversation("web", "web-" + UUID.randomUUID());

        whileTheSyncPrologueHoldsItsRequest(convo, ASK, () -> {
            assertFalse(ConversationQueue.tryAcquire(convo.id, message(convo, NEXT)),
                    "test precondition: the next message queues behind the running turn");
            assertEquals(OperatorStop.STOPPED,
                    readingCommittedRowsOnly(() -> ConversationQueue.stopOperatorTurn(convo.id, "web")));
        });
        assertTrue(modelCalled.await(30, TimeUnit.SECONDS), "the next message ran");
        AwaitFixture.awaitIdle(convo.id);

        var expected = rows(EARLIER_ROWS, "user: " + ASK, MARKER, "user: " + NEXT, "assistant: " + NEXT_REPLY);
        assertEquals(expected, committedRows(convo.id, "id"), "as the chat page lists them");
        assertEquals(expected, committedRows(convo.id, "created_at, id"), "as the model is shown them");
    }

    @Test
    void aChannelStopWhileTheRequestIsUncommittedTellsThePersonOnceAndLeavesTheMarkerUnderIt() throws Exception {
        try (var telegram = new MockTelegramServer()) {
            var convo = seedConversation("telegram", PEER);
            var token = bindTelegram(telegram, convo.agent);
            try {
                var stop = new AtomicReference<OperatorStop>();

                whileTheSyncPrologueHoldsItsRequest(convo, ASK, () -> stop.set(readingCommittedRowsOnly(
                        () -> ConversationQueue.stopOperatorTurn(convo.id, "telegram"))));
                AwaitFixture.awaitIdle(convo.id);
                awaitCommitted(convo.id, "user: " + ASK);
                awaitSentTexts(telegram, 1);
                // The notice goes out off the stop's thread: 500 ms lets a second one that was coming arrive.
                holdsFor(HAND_OVER, () -> assertEquals(List.of(AgentRunner.STOP_NOTICE), sentTexts(telegram)));

                assertEquals(OperatorStop.STOPPED, stop.get());
                assertEquals(rows(EARLIER_ROWS, "user: " + ASK, MARKER), committedRows(convo.id, "id"));
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }
    }

    @Test
    void onTelegramTheMessageQueuedBehindTheStoppedRequestWaitsForTheNoticeStillSendingAfterTheMarker()
            throws Exception {
        try (var telegram = new MockTelegramServer()) {
            var convo = seedConversation("telegram", PEER);
            var token = bindTelegram(telegram, convo.agent);
            var noticeSent = new CountDownLatch(1);
            telegram.holdNext("sendMessage", noticeSent);
            try {
                whileTheSyncPrologueHoldsItsRequest(convo, ASK, () -> {
                    assertFalse(ConversationQueue.tryAcquire(convo.id, message(convo, NEXT)),
                            "test precondition: the next message queues behind the running turn");
                    assertEquals(OperatorStop.STOPPED, readingCommittedRowsOnly(
                            () -> ConversationQueue.stopOperatorTurn(convo.id, "telegram")));
                });
                awaitCommitted(convo.id, MARKER);
                awaitSentTexts(telegram, 1);
                // The marker's thread hands the conversation on as soon as the marker commits: 500 ms lets that show.
                holdsFor(HAND_OVER, () -> {
                    assertEquals(List.of(AgentRunner.STOP_NOTICE), sentTexts(telegram),
                            "no reply goes out while the notice is still being sent");
                    assertEquals(1, ConversationQueue.getQueueSize(convo.id), "the next message waits for the notice");
                    assertEquals(1, modelCalled.getCount(), "the next message has not run");
                });
                noticeSent.countDown();
                assertTrue(modelCalled.await(30, TimeUnit.SECONDS), "the next message ran once the notice was sent");
                AwaitFixture.awaitIdle(convo.id);
                awaitSentTexts(telegram, 2);

                assertEquals(List.of(AgentRunner.STOP_NOTICE, NEXT_REPLY), sentTexts(telegram));
                var expected = rows(EARLIER_ROWS, "user: " + ASK, MARKER, "user: " + NEXT, "assistant: " + NEXT_REPLY);
                assertEquals(expected, committedRows(convo.id, "id"), "as the chat page lists them");
                assertEquals(expected, committedRows(convo.id, "created_at, id"), "as the model is shown them");
            } finally {
                noticeSent.countDown();
                TelegramChannel.clearForTest(token);
            }
        }
    }

    @Test
    void onTelegramTheMessageQueuedBehindTheStoppedRequestWaitsForTheMarkerOwedOnceTheNoticeIsSent()
            throws Exception {
        try (var telegram = new MockTelegramServer()) {
            var convo = seedConversation("telegram", PEER);
            var token = bindTelegram(telegram, convo.agent);
            try {
                whileTheSyncPrologueHoldsItsRequest(convo, ASK, () -> {
                    assertFalse(ConversationQueue.tryAcquire(convo.id, message(convo, NEXT)),
                            "test precondition: the next message queues behind the running turn");
                    assertEquals(OperatorStop.STOPPED, readingCommittedRowsOnly(
                            () -> ConversationQueue.stopOperatorTurn(convo.id, "telegram")));
                    awaitSentTexts(telegram, 1);
                    // The notice's thread hands the conversation on as soon as the send returns: 500 ms lets that show.
                    holdsFor(HAND_OVER, () -> {
                        assertEquals(List.of(AgentRunner.STOP_NOTICE), sentTexts(telegram));
                        assertEquals(1, ConversationQueue.getQueueSize(convo.id),
                                "the next message waits for the marker of the request still being written");
                        assertEquals(1, modelCalled.getCount(), "the next message has not run");
                    });
                });
                assertTrue(modelCalled.await(30, TimeUnit.SECONDS), "the next message ran once the marker was written");
                AwaitFixture.awaitIdle(convo.id);
                awaitSentTexts(telegram, 2);

                assertEquals(List.of(AgentRunner.STOP_NOTICE, NEXT_REPLY), sentTexts(telegram));
                var expected = rows(EARLIER_ROWS, "user: " + ASK, MARKER, "user: " + NEXT, "assistant: " + NEXT_REPLY);
                assertEquals(expected, committedRows(convo.id, "id"), "as the chat page lists them");
                assertEquals(expected, committedRows(convo.id, "created_at, id"), "as the model is shown them");
            } finally {
                TelegramChannel.clearForTest(token);
            }
        }
    }

    @Test
    void onSlackTheMessageQueuedBehindTheStoppedRequestWaitsForTheNoticeStillSendingAfterTheMarker()
            throws Exception {
        try (var slack = new SlackApi()) {
            assertTheQueuedMessageWaitsForTheNoticeStillSendingAfterTheMarker(slack);
        }
    }

    @Test
    void onWhatsAppTheMessageQueuedBehindTheStoppedRequestWaitsForTheNoticeStillSendingAfterTheMarker()
            throws Exception {
        try (var whatsApp = new WhatsAppApi()) {
            assertTheQueuedMessageWaitsForTheNoticeStillSendingAfterTheMarker(whatsApp);
        }
    }

    @Test
    void onSlackTheMessageQueuedBehindTheStoppedRequestWaitsForTheMarkerOwedOnceTheNoticeIsSent() throws Exception {
        try (var slack = new SlackApi()) {
            assertTheQueuedMessageWaitsForTheMarkerOwedOnceTheNoticeIsSent(slack);
        }
    }

    @Test
    void onWhatsAppTheMessageQueuedBehindTheStoppedRequestWaitsForTheMarkerOwedOnceTheNoticeIsSent()
            throws Exception {
        try (var whatsApp = new WhatsAppApi()) {
            assertTheQueuedMessageWaitsForTheMarkerOwedOnceTheNoticeIsSent(whatsApp);
        }
    }

    @Test
    void aVoiceStopWhileTheRequestIsUncommittedDropsTheQueuedUtteranceAndLeavesTheMarkerUnderTheRequest()
            throws Exception {
        var convo = seedConversation("voice", "voice-" + UUID.randomUUID());

        whileTheSyncPrologueHoldsItsRequest(convo, ASK, () -> {
            assertFalse(ConversationQueue.tryAcquire(convo.id, message(convo, NEXT)),
                    "test precondition: the utterance queues behind the running turn");
            assertEquals(OperatorStop.STOPPED,
                    readingCommittedRowsOnly(() -> ConversationQueue.stopOperatorTurn(convo.id, "voice")));
            assertEquals(0, ConversationQueue.getQueueSize(convo.id), "the stop dropped the queued utterance");
            assertTrue(ConversationQueue.isBusy(convo.id), "the conversation waits for the request's marker");
        });
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(rows(EARLIER_ROWS, "user: " + ASK, MARKER), committedRows(convo.id, "id"),
                "the dropped utterance never ran");
        assertEquals(1, modelCalled.getCount(), "nothing reached the model");
    }

    @Test
    void withEveryConnectionReadingCommittedRowsOnlyTheStoppedRequestGetsItsMarkerAndTheQueuedMessageRunsAfterIt()
            throws Exception {
        var convo = seedConversation("web", "web-" + UUID.randomUUID());

        try (var _ = everyConnectionReadingCommittedRowsOnly()) {
            whileTheSyncPrologueHoldsItsRequest(convo, ASK, () -> {
                assertFalse(ConversationQueue.tryAcquire(convo.id, message(convo, NEXT)),
                        "test precondition: the next message queues behind the running turn");
                assertEquals(OperatorStop.STOPPED, Tx.run(() -> ConversationQueue.stopOperatorTurn(convo.id, "web")));
            });
            assertTrue(modelCalled.await(30, TimeUnit.SECONDS), "the next message ran");
            AwaitFixture.awaitIdle(convo.id);
        }

        var expected = rows(EARLIER_ROWS, "user: " + ASK, MARKER, "user: " + NEXT, "assistant: " + NEXT_REPLY);
        assertEquals(expected, committedRows(convo.id, "id"), "as the chat page lists them");
        assertEquals(expected, committedRows(convo.id, "created_at, id"), "as the model is shown them");
    }

    @Test
    void withEveryConnectionReadingCommittedRowsOnlyAChannelStopTellsThePersonOnceAndTheQueuedMessageRunsAfterTheMarker()
            throws Exception {
        try (var telegram = new MockTelegramServer()) {
            var convo = seedConversation("telegram", PEER);
            var token = bindTelegram(telegram, convo.agent);
            try (var _ = everyConnectionReadingCommittedRowsOnly()) {
                whileTheSyncPrologueHoldsItsRequest(convo, ASK, () -> {
                    assertFalse(ConversationQueue.tryAcquire(convo.id, message(convo, NEXT)),
                            "test precondition: the next message queues behind the running turn");
                    assertEquals(OperatorStop.STOPPED,
                            Tx.run(() -> ConversationQueue.stopOperatorTurn(convo.id, "telegram")));
                });
                assertTrue(modelCalled.await(30, TimeUnit.SECONDS), "the next message ran");
                AwaitFixture.awaitIdle(convo.id);
                awaitSentTexts(telegram, 2);
            } finally {
                TelegramChannel.clearForTest(token);
            }

            assertEquals(List.of(AgentRunner.STOP_NOTICE, NEXT_REPLY), sentTexts(telegram));
            var expected = rows(EARLIER_ROWS, "user: " + ASK, MARKER, "user: " + NEXT, "assistant: " + NEXT_REPLY);
            assertEquals(expected, committedRows(convo.id, "id"), "as the chat page lists them");
            assertEquals(expected, committedRows(convo.id, "created_at, id"), "as the model is shown them");
        }
    }

    @Test
    void aRequestWrittenAfterTheStopThatTookTheConversationIsNotSaved() throws Exception {
        var convo = seedConversation("web", "web-" + UUID.randomUUID());
        long generation = ConversationQueue.tryAcquireOwnership(convo.id, message(convo, ASK), null);
        var sink = ConversationSink.owningTurn(convo, true, generation,
                ConversationQueue.ownerCancel(convo.id, generation), List.of());

        assertTrue(ConversationQueue.stop(convo.id));
        onItsOwnThread(() -> Tx.run(() -> sink.appendUserMessage(ASK, null)));

        assertEquals(EARLIER_ROWS, committedRows(convo.id, "id"));
        assertEquals(1, sink.droppedRows());
        assertFalse(ConversationQueue.isBusy(convo.id), "the stop released the conversation");
    }

    @Test
    void aStoppedRequestWhoseTransactionCommitsGetsItsMarkerAndThenFreesTheConversation() throws Exception {
        var convo = seedConversation("web", "web-" + UUID.randomUUID());

        stopWhileTheRequestIsWritten(convo, false);
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(rows(EARLIER_ROWS, "user: " + ASK, MARKER), committedRows(convo.id, "id"));
    }

    @Test
    void aStoppedRequestWhoseTransactionRollsBackLeavesNoRowAndFreesTheConversation() throws Exception {
        var convo = seedConversation("web", "web-" + UUID.randomUUID());

        stopWhileTheRequestIsWritten(convo, true);
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(EARLIER_ROWS, committedRows(convo.id, "id"));
        assertTrue(ConversationQueue.tryAcquire(convo.id, message(convo, NEXT)), "a new message takes the conversation");
        ConversationQueue.releaseOwnership(convo.id);
    }

    @Test
    void aStoppedRequestWhoseTransactionRollsBackHandsTheConversationToTheQueuedMessage() throws Exception {
        var convo = seedConversation("web", "web-" + UUID.randomUUID());

        stopWhileTheRequestIsWritten(convo, true, NEXT, () -> { });
        assertTrue(modelCalled.await(30, TimeUnit.SECONDS), "the queued message ran");
        AwaitFixture.awaitIdle(convo.id);

        assertEquals(rows(EARLIER_ROWS, "user: " + NEXT, "assistant: " + NEXT_REPLY), committedRows(convo.id, "id"));
    }

    @Test
    void aConversationDeletedOnceTheStoppedRequestCommitsGetsNoMarkerAndIsFreed() throws Exception {
        var convo = seedConversation("web", "web-" + UUID.randomUUID());

        // Not while the request's transaction is open: that transaction holds the conversation row, so a delete waits
        // for its commit. This one lands between the commit and the marker.
        stopWhileTheRequestIsWritten(convo, false, null, () -> onItsOwnThread(
                () -> assertEquals(1, Tx.run(() -> ConversationService.deleteByIds(List.of(convo.id))))));
        AwaitFixture.awaitIdle(convo.id);

        assertNull(Tx.run(() -> ConversationService.findById(convo.id)));
        assertEquals(List.of(), committedRows(convo.id, "id"));
    }

    @Test
    void aStopMarkerThatCannotBeWrittenStillHandsTheConversationToTheQueuedMessage() {
        var convo = seedConversation("web", "web-" + UUID.randomUUID());
        var markerFailed = new CountDownLatch(1);
        var failure = "Stop marker not written for conversation " + convo.id + ":";

        var heard = EventLogger.captureMatchingForTest(e -> {
            if (!e.message().startsWith(failure)) return false;
            markerFailed.countDown();
            return true;
        }, _ -> {
            try {
                stopWhileTheRequestIsWritten(convo, false, NEXT, () -> lockTheConversationUntil(convo.id, markerFailed));
                assertTrue(modelCalled.await(30, TimeUnit.SECONDS), "the queued message ran");
                AwaitFixture.awaitIdle(convo.id);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });

        assertEquals(1, heard.size(), "the failed marker write was logged");
        assertEquals(rows(EARLIER_ROWS, "user: " + ASK, "user: " + NEXT, "assistant: " + NEXT_REPLY),
                committedRows(convo.id, "id"));
    }

    // --- helpers ---

    private void stopWhileTheRequestIsWritten(Conversation convo, boolean rollBack) throws InterruptedException {
        stopWhileTheRequestIsWritten(convo, rollBack, null, () -> { });
    }

    /**
     * Owns {@code convo} with {@link #ASK} as the request, through a fenced sink on a thread of its own whose
     * transaction writes the request and then waits: the stop runs while it waits, and the transaction then commits, or
     * rolls back when {@code rollBack}. {@code queued}, when set, waits behind the request. {@code onceCommitted} runs
     * once the request commits and before the stop's marker is written.
     */
    private void stopWhileTheRequestIsWritten(Conversation convo, boolean rollBack, String queued,
                                              Body onceCommitted) throws InterruptedException {
        long generation = ConversationQueue.tryAcquireOwnership(convo.id, message(convo, ASK), null);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, generation, "test precondition: the conversation is free");
        if (queued != null) {
            assertFalse(ConversationQueue.tryAcquire(convo.id, message(convo, queued)),
                    "test precondition: the message queues behind the request");
        }
        var sink = ConversationSink.owningTurn(convo, true, generation,
                ConversationQueue.ownerCancel(convo.id, generation), List.of());
        var written = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var hookFailure = new AtomicReference<Throwable>();
        var writer = Thread.ofPlatform().start(() -> {
            try {
                Tx.run(() -> {
                    // Registered ahead of the sink's, so it runs first: Hibernate calls them in registration order.
                    Tx.afterCompletion(committed -> {
                        if (!committed) return;
                        try {
                            onceCommitted.run();
                        } catch (Throwable t) {
                            hookFailure.set(t);
                        }
                    });
                    sink.appendUserMessage(ASK, null);
                    written.countDown();
                    awaitQuietly(release, 30);
                    if (rollBack) throw new IllegalStateException("prompt assembly failed");
                });
            } catch (IllegalStateException _) {
                // The rollback this test asked for.
            }
        });
        try {
            assertTrue(written.await(30, TimeUnit.SECONDS), "test precondition: the request was written");
            assertTrue(readingCommittedRowsOnly(() -> ConversationQueue.stop(convo.id)));
            assertTrue(ConversationQueue.isBusy(convo.id), "the conversation waits for the request's transaction");
        } finally {
            release.countDown();
        }
        writer.join(30_000);
        assertFalse(writer.isAlive(), "the request's transaction ended");
        if (hookFailure.get() instanceof AssertionError e) throw e;
        if (hookFailure.get() != null) throw new AssertionError(hookFailure.get());
    }

    /**
     * {@link #onTelegramTheMessageQueuedBehindTheStoppedRequestWaitsForTheNoticeStillSendingAfterTheMarker} on
     * {@code api}'s channel: the notice's send is held until the marker has committed. That test runs this body over
     * {@code MockTelegramServer}, so a change to what the hand-over guarantees goes into both.
     */
    private void assertTheQueuedMessageWaitsForTheNoticeStillSendingAfterTheMarker(ChannelApi api) throws Exception {
        var convo = seedConversation(api.channelType, PEER);
        api.bind(convo.agent);
        var noticeSent = new CountDownLatch(1);
        api.holdNext(noticeSent);
        try {
            whileTheSyncPrologueHoldsItsRequest(convo, ASK, () -> {
                assertFalse(ConversationQueue.tryAcquire(convo.id, message(convo, NEXT)),
                        "test precondition: the next message queues behind the running turn");
                assertEquals(OperatorStop.STOPPED, readingCommittedRowsOnly(
                        () -> ConversationQueue.stopOperatorTurn(convo.id, api.channelType)));
            });
            awaitCommitted(convo.id, MARKER);
            api.awaitSent(1);
            // The marker's thread hands the conversation on as soon as the marker commits: 500 ms lets that show.
            holdsFor(HAND_OVER, () -> {
                assertEquals(List.of(AgentRunner.STOP_NOTICE), api.sent(),
                        "no reply goes out while the notice is still being sent");
                assertEquals(1, ConversationQueue.getQueueSize(convo.id), "the next message waits for the notice");
                assertEquals(1, modelCalled.getCount(), "the next message has not run");
            });
            noticeSent.countDown();
            assertTrue(modelCalled.await(30, TimeUnit.SECONDS), "the next message ran once the notice was sent");
            AwaitFixture.awaitIdle(convo.id);
            api.awaitSent(2);

            assertEquals(List.of(AgentRunner.STOP_NOTICE, NEXT_REPLY), api.sent());
            var expected = rows(EARLIER_ROWS, "user: " + ASK, MARKER, "user: " + NEXT, "assistant: " + NEXT_REPLY);
            assertEquals(expected, committedRows(convo.id, "id"), "as the chat page lists them");
            assertEquals(expected, committedRows(convo.id, "created_at, id"), "as the model is shown them");
        } finally {
            noticeSent.countDown();
        }
    }

    /**
     * {@link #onTelegramTheMessageQueuedBehindTheStoppedRequestWaitsForTheMarkerOwedOnceTheNoticeIsSent} on
     * {@code api}'s channel: the notice goes out while the request is still uncommitted. That test runs this body over
     * {@code MockTelegramServer}, so a change to what the hand-over guarantees goes into both.
     */
    private void assertTheQueuedMessageWaitsForTheMarkerOwedOnceTheNoticeIsSent(ChannelApi api) throws Exception {
        var convo = seedConversation(api.channelType, PEER);
        api.bind(convo.agent);
        whileTheSyncPrologueHoldsItsRequest(convo, ASK, () -> {
            assertFalse(ConversationQueue.tryAcquire(convo.id, message(convo, NEXT)),
                    "test precondition: the next message queues behind the running turn");
            assertEquals(OperatorStop.STOPPED, readingCommittedRowsOnly(
                    () -> ConversationQueue.stopOperatorTurn(convo.id, api.channelType)));
            api.awaitSent(1);
            // The notice's thread hands the conversation on as soon as the send returns: 500 ms lets that show.
            holdsFor(HAND_OVER, () -> {
                assertEquals(List.of(AgentRunner.STOP_NOTICE), api.sent());
                assertEquals(1, ConversationQueue.getQueueSize(convo.id),
                        "the next message waits for the marker of the request still being written");
                assertEquals(1, modelCalled.getCount(), "the next message has not run");
            });
        });
        assertTrue(modelCalled.await(30, TimeUnit.SECONDS), "the next message ran once the marker was written");
        AwaitFixture.awaitIdle(convo.id);
        api.awaitSent(2);

        assertEquals(List.of(AgentRunner.STOP_NOTICE, NEXT_REPLY), api.sent());
        var expected = rows(EARLIER_ROWS, "user: " + ASK, MARKER, "user: " + NEXT, "assistant: " + NEXT_REPLY);
        assertEquals(expected, committedRows(convo.id, "id"), "as the chat page lists them");
        assertEquals(expected, committedRows(convo.id, "created_at, id"), "as the model is shown them");
    }

    /**
     * A channel's send API on 127.0.0.1, where its channel class is pointed for the binding the test makes: it records
     * the text of each message sent, before it answers, and holds the send of the next one when asked.
     */
    private abstract static class ChannelApi implements AutoCloseable {
        final String channelType;
        private final HttpServer server;
        private final ExecutorService threads = Executors.newCachedThreadPool();
        private final List<String> sent = new CopyOnWriteArrayList<>();
        private final Queue<CountDownLatch> holds = new ConcurrentLinkedQueue<>();

        ChannelApi(String channelType, String answer) throws IOException {
            this.channelType = channelType;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(threads);
            server.createContext("/", exchange -> {
                try {
                    var text = messageText(exchange.getRequestURI().getPath(),
                            new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    if (text != null) {
                        sent.add(text);
                        var hold = holds.poll();
                        if (hold != null) awaitQuietly(hold, 30);
                    }
                    var body = answer.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } finally {
                    exchange.close();
                }
            });
            server.start();
        }

        /** The text of the message a request to {@code path} sends, or null for a call that sends none. */
        abstract String messageText(String path, String body);

        /** Binds {@code agent} to this channel and points the binding's sends here. */
        abstract void bind(Agent agent);

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        }

        /** Hold the next message's send, already recorded, until {@code release} opens, for up to 30 s. */
        void holdNext(CountDownLatch release) {
            holds.add(release);
        }

        List<String> sent() {
            return List.copyOf(sent);
        }

        /** Waits, up to 10 s, until {@code count} messages were sent. */
        void awaitSent(int count) {
            AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertTrue(sent.size() >= count,
                    "only " + sent.size() + " of " + count + " messages were sent"));
        }

        @Override
        public void close() throws Exception {
            holds.forEach(CountDownLatch::countDown);
            server.stop(0);
            threads.shutdownNow();
        }
    }

    /** Slack's Web API, whose {@code chat.postMessage} takes a form. */
    private static final class SlackApi extends ChannelApi {
        private final String token = "uncommitted-stop-slack-" + System.nanoTime();

        SlackApi() throws IOException {
            super("slack", "{\"ok\":true,\"channel\":\"" + PEER + "\",\"ts\":\"1765000000.000100\"}");
        }

        @Override
        String messageText(String path, String body) {
            if (!path.endsWith("/chat.postMessage")) return null;
            for (var field : body.split("&")) {
                if (field.startsWith("text=")) return URLDecoder.decode(field.substring(5), StandardCharsets.UTF_8);
            }
            return null;
        }

        @Override
        void bind(Agent agent) {
            Tx.run(() -> {
                var binding = new SlackBinding();
                binding.agent = Agent.findById(agent.id);
                binding.botToken = token;
                binding.signingSecret = "uncommitted-stop-signing-secret";
                binding.transport = ChannelTransport.HTTP;
                binding.webhookBaseUrl = "https://example.com";
                binding.enabled = true;
                binding.save();
            });
            SlackChannel.installForTest(token, baseUrl() + "api/");
        }

        @Override
        public void close() throws Exception {
            try {
                SlackChannel.clearForTest(token);
            } finally {
                super.close();
            }
        }
    }

    /** WhatsApp's Cloud API, whose messages edge takes JSON; a typing cue or read receipt sends no text. */
    private static final class WhatsAppApi extends ChannelApi {
        private final String phoneNumberId = String.valueOf(System.nanoTime());

        WhatsAppApi() throws IOException {
            super("whatsapp", "{\"messaging_product\":\"whatsapp\",\"messages\":[{\"id\":\"wamid.stop\"}]}");
        }

        @Override
        String messageText(String path, String body) {
            if (!path.endsWith("/messages")) return null;
            var message = JsonParser.parseString(body).getAsJsonObject();
            return message.has("text") ? message.getAsJsonObject("text").get("body").getAsString() : null;
        }

        @Override
        void bind(Agent agent) {
            Tx.run(() -> {
                var binding = new WhatsAppBinding();
                binding.agent = Agent.findById(agent.id);
                binding.transport = WhatsAppTransport.CLOUD_API;
                binding.phoneNumberId = phoneNumberId;
                binding.accessToken = "uncommitted-stop-access-token";
                binding.enabled = true;
                binding.save();
                // The person wrote within the last 24 hours, so a reply goes out as free text.
                WhatsAppConversationWindow.recordInbound(binding.id, PEER, AppClock.now());
            });
            WhatsAppChannel.installForTest(phoneNumberId, baseUrl());
        }

        @Override
        public void close() throws Exception {
            try {
                WhatsAppChannel.clearForTest(phoneNumberId);
            } finally {
                super.close();
            }
        }
    }

    /**
     * Locks the conversation's row from a transaction of its own until {@code until} opens, up to 30 s, so a write to
     * it, the stop marker's, waits out the database's lock timeout and fails. Returns once the row is locked.
     */
    private static void lockTheConversationUntil(Long conversationId, CountDownLatch until) throws InterruptedException {
        var locked = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        Thread.ofPlatform().start(() -> {
            try (var connection = DB.getDataSource().getConnection()) {
                connection.setAutoCommit(false);
                try (var update = connection.prepareStatement(
                        "UPDATE conversation SET message_count = message_count + 1 WHERE id = ?")) {
                    update.setLong(1, conversationId);
                    update.executeUpdate();
                    locked.countDown();
                    awaitQuietly(until, 30);
                } finally {
                    connection.rollback();
                }
            } catch (Throwable t) {
                failure.set(t);
                locked.countDown();
            }
        });
        assertTrue(locked.await(30, TimeUnit.SECONDS), "test precondition: the row was locked");
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    /**
     * Runs {@code text} as a sync turn on {@code convo}, on a thread of its own: on Telegram, Slack or WhatsApp as a
     * message to a binding that does not stream, its reply and a stop's notice sent to the chat, and on any other
     * channel as a chat send.
     * Its prologue transaction writes the request and goes on to assemble the prompt before it commits; a streamed
     * turn, a drained one included, writes its request in a commit no stop can land inside. {@code body} runs while
     * that transaction holds the written request uncommitted; the prologue then goes on.
     */
    private void whileTheSyncPrologueHoldsItsRequest(Conversation convo, String text, Body body) {
        var agentName = convo.agent.name;
        var held = new AtomicBoolean();
        var inPrologue = new CountDownLatch(1);
        var bodyDone = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        // Logged inside the prologue's transaction, after its request row was written and before it commits.
        EventLogger.captureMatchingForTest(e -> {
            if (agentName.equals(e.agentId()) && e.message().startsWith("Calling ") && held.compareAndSet(false, true)) {
                inPrologue.countDown();
                awaitQuietly(bodyDone, 30);
            }
            return false;
        }, _ -> {
            Thread.ofPlatform().start(BOUND_CHANNELS.contains(convo.channelType)
                    ? () -> AgentRunner.processInboundForAgent(convo.agent, convo.channelType, convo.peerId, text,
                            (peer, reply) -> AgentRunner.dispatchToChannel(convo.agent, convo.channelType, peer, reply))
                    : () -> AgentRunner.run(convo.agent, convo, text));
            try {
                assertTrue(inPrologue.await(30, TimeUnit.SECONDS), "test precondition: the prologue wrote the request");
                body.run();
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                bodyDone.countDown();
            }
        });
        if (failure.get() instanceof AssertionError e) throw e;
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    /**
     * Every pooled connection at READ COMMITTED, as on the live database, until closed, when each goes back to the level
     * it had. Each step takes the pool's whole size at once, so it reaches every connection, and sets the level by a
     * statement, which Hikari does not undo when it takes a connection back, as it undoes a
     * {@code setTransactionIsolation}. Closing fails unless every connection was still at READ COMMITTED and the pool
     * opened no other meanwhile.
     */
    private static AutoCloseable everyConnectionReadingCommittedRowsOnly() throws SQLException {
        var levels = setEveryConnection(_ -> Connection.TRANSACTION_READ_COMMITTED);
        return () -> {
            var during = setEveryConnection(session -> levels.getOrDefault(session, Connection.TRANSACTION_READ_COMMITTED));
            assertEquals(levels.keySet(), during.keySet(), "the pool opened no other connection meanwhile");
            assertEquals(Set.of(Connection.TRANSACTION_READ_COMMITTED), Set.copyOf(during.values()),
                    "every connection was still at READ COMMITTED at the end");
        };
    }

    /**
     * Takes every connection the pool may hold at once and sets each to the level {@code levelFor} gives its database
     * session, returning each session's level before.
     */
    private static Map<Long, Integer> setEveryConnection(LongFunction<Integer> levelFor) throws SQLException {
        var pool = DB.getDataSource().unwrap(HikariDataSource.class);
        var taken = new ArrayList<Connection>();
        try {
            for (int i = 0; i < pool.getMaximumPoolSize(); i++) taken.add(pool.getConnection());
            var before = new HashMap<Long, Integer>();
            for (var connection : taken) {
                long session;
                try (var statement = connection.createStatement();
                     var result = statement.executeQuery("SELECT SESSION_ID()")) {
                    result.next();
                    session = result.getLong(1);
                }
                before.put(session, connection.getTransactionIsolation());
                try (var statement = connection.createStatement()) {
                    statement.execute("SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL "
                            + ISOLATION_LEVELS.get(levelFor.apply(session)));
                }
                connection.commit();
            }
            return before;
        } finally {
            for (var connection : taken) connection.close();
        }
    }

    /**
     * {@code stop} in a transaction whose connection reads committed rows only, as every connection on the live
     * database does; the stop's own reads join it.
     */
    private static <T> T readingCommittedRowsOnly(Supplier<T> stop) {
        return Tx.run(() -> {
            var session = JPA.em().unwrap(Session.class);
            var original = new AtomicInteger();
            session.doWork(c -> {
                original.set(c.getTransactionIsolation());
                c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            });
            try {
                return stop.get();
            } finally {
                session.doWork(c -> c.setTransactionIsolation(original.get()));
            }
        });
    }

    /** The conversation's committed rows, read through a connection of its own, ordered by {@code orderBy}. */
    private static List<String> committedRows(Long conversationId, String orderBy) {
        try (var connection = DB.getDataSource().getConnection()) {
            connection.setAutoCommit(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            try (var query = connection.prepareStatement("SELECT role, message_kind, content FROM message"
                    + " WHERE conversation_id = ? ORDER BY " + orderBy)) {
                query.setLong(1, conversationId);
                try (var result = query.executeQuery()) {
                    var rows = new ArrayList<String>();
                    while (result.next()) {
                        var kind = result.getString(2);
                        rows.add(result.getString(1) + (kind == null ? "" : " (" + kind + ")") + ": "
                                + result.getString(3));
                    }
                    return rows;
                }
            }
        } catch (SQLException e) {
            return List.of("unreadable: " + e.getMessage());
        }
    }

    private static List<String> rows(List<String> first, String... rest) {
        var all = new ArrayList<>(first);
        all.addAll(List.of(rest));
        return all;
    }

    /** A conversation of a fresh agent on the stub model, holding an earlier request and its reply. */
    private Conversation seedConversation(String channelType, String peerId) {
        return Tx.run(() -> {
            var agent = AgentService.create("uncommitted-stop-" + UUID.randomUUID().toString().substring(0, 8),
                    provider, MODEL, null, null, false);
            var convo = ConversationService.create(agent, channelType, peerId);
            ConversationService.appendUserMessage(convo, EARLIER);
            ConversationService.appendMessage(convo, MessageRole.ASSISTANT, EARLIER_REPLY, null, null, null);
            return convo;
        });
    }

    private static QueuedMessage message(Conversation convo, String text) {
        return new QueuedMessage(text, convo.channelType, convo.peerId, convo.agent);
    }

    private static String bindTelegram(MockTelegramServer telegram, Agent agent) {
        var token = "uncommitted-stop-" + System.nanoTime();
        Tx.run(() -> {
            var binding = new TelegramBinding();
            binding.agent = Agent.findById(agent.id);
            binding.botToken = token;
            binding.telegramUserId = PEER;
            binding.transport = ChannelTransport.POLLING;
            binding.enabled = true;
            binding.save();
        });
        telegram.start();
        TelegramChannel.installForTest(token, telegram.telegramUrl());
        return token;
    }

    private static List<String> sentTexts(MockTelegramServer telegram) {
        return telegram.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .map(r -> JsonParser.parseString(r.body()).getAsJsonObject().get("text").getAsString())
                .toList();
    }

    /** Waits, up to 10 s, until the mock Telegram server has received {@code count} messages. */
    private static void awaitSentTexts(MockTelegramServer telegram, int count) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertTrue(
                sentTexts(telegram).size() >= count, "only " + sentTexts(telegram) + " of " + count + " were sent"));
    }

    /** Whether {@code latch} opened within {@code seconds}. */
    private static boolean awaitQuietly(CountDownLatch latch, int seconds) {
        try {
            return latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** A test step that may throw, as an assertion or a wait does. */
    @FunctionalInterface
    private interface Body {
        void run() throws Exception;
    }

    private static void onItsOwnThread(Body body) throws InterruptedException {
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofPlatform().start(() -> {
            try {
                body.run();
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "the write ended within 30s");
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    /** The stopped turn's prologue commits after the stop returns: waits, up to 10 s, for {@code row} to commit. */
    private static void awaitCommitted(Long conversationId, String row) {
        AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            var rows = committedRows(conversationId, "id");
            assertTrue(rows.contains(row), row + " never committed: " + rows);
        });
    }

    /** Fails as soon as {@code check} does within {@code window}: what must not happen in it never does. */
    private static void holdsFor(Duration window, ThrowingRunnable check) {
        AwaitFixture.await().during(window).atMost(window.plusSeconds(5))
                .failFast("broken within " + window.toMillis() + " ms", check)
                .untilAsserted(check);
    }
}
