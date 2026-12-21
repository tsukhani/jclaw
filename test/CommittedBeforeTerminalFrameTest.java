import agents.AgentRunner;
import agents.TurnBroadcast;
import agents.TurnCancellation;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.DB;
import play.db.jpa.JPA;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTurnStream;
import services.Tx;
import utils.CircuitBreakers;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JF-216: the chat page merges a conversation's saved rows as soon as a turn's terminal frame reaches it (JF-202b), so
 * every engine commits what the turn leaves, its reply or a stop's marker, before it publishes that frame. Each test
 * reads the conversation's rows as the frame is published, on the publishing thread, through a connection of its own
 * that sees committed rows only; a commit moved after the publish is not there yet.
 */
class CommittedBeforeTerminalFrameTest extends UnitTest {

    private static final String MODEL = "commit-order-model";
    /** The marker of a web turn stopped after its first token, which it keeps (JF-217). */
    private static final String MARKER_ROW = "assistant (stop_marker): Hel\n\n" + ConversationService.STOPPED_REPLY_NOTE;
    private static final String QUEUED = "Your message has been queued and will be processed shortly.";

    /** A terminal frame's type and the conversation's committed rows when it was published. */
    record Terminal(String type, List<String> committedRows) {}

    private interface Responder {
        void respond(HttpExchange exchange) throws Exception;
    }

    private final Map<Long, List<Terminal>> heard = new ConcurrentHashMap<>();
    private volatile Responder responder;
    private HttpServer llmServer;
    private String provider;
    private Runnable stopObserving;

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.canonicalForTest();
        provider = "commit-order-" + UUID.randomUUID().toString().substring(0, 8);
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                responder.respond(exchange);
            } catch (Exception _) {
                exchange.close();
            }
        });
        llmServer.start();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"Commit order\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        stopObserving = ConversationTurnStream.observeTerminalFramesForTest((conversationId, frame) -> {
            var terminals = heard.get(conversationId);
            if (terminals != null) terminals.add(new Terminal(type(frame), committedRows(conversationId)));
        });
    }

    @AfterEach
    void tearDown() {
        try {
            if (stopObserving != null) stopObserving.run();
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
    void theCommittedViewSeesAWrittenRowOnlyOnceItsTransactionCommits() throws Exception {
        var convo = seedConversation("web");
        var written = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        var writer = Thread.ofPlatform().start(() -> Tx.run(() -> {
            ConversationService.appendUserMessage(ConversationService.findById(convo.id), "Not committed yet");
            JPA.em().flush();
            written.countDown();
            await(commit);
        }));
        try {
            assertTrue(written.await(30, TimeUnit.SECONDS), "test precondition: the row was written");
            assertEquals(List.of("user: Not committed yet"), rows(convo.id, Connection.TRANSACTION_READ_UNCOMMITTED),
                    "the row is in the database, where a read-uncommitted connection finds it");
            assertEquals(List.of(), committedRows(convo.id));
        } finally {
            commit.countDown();
        }
        writer.join(30_000);
        assertEquals(List.of("user: Not committed yet"), committedRows(convo.id));
    }

    @Test
    void aStreamedTurnsReplyIsCommittedWhenItsCompleteFrameIsPublished() throws Exception {
        responder = exchange -> LlmReplyFixture.send(exchange, reply("It is now."));
        var convo = seedConversation("web");
        var tab = new Tab();

        AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, "What time is it?",
                new AtomicBoolean(), tab.callbacks(), null);

        assertTrue(tab.ended.await(60, TimeUnit.SECONDS), "the turn must reach a terminal callback");
        assertEquals("complete: It is now.", tab.outcome.get());
        assertEquals(List.of(new Terminal("complete", List.of("user: What time is it?", "assistant: It is now."))),
                heard.get(convo.id));
    }

    @Test
    void aSyncTurnsReplyIsCommittedWhenItsCompleteFrameIsPublished() {
        responder = exchange -> LlmReplyFixture.send(exchange, reply("It is now."));
        var convo = seedConversation("telegram");

        var result = AgentRunner.run(convo.agent, convo, "What time is it?");

        assertEquals("It is now.", result.response());
        assertEquals(List.of(new Terminal("complete", List.of("user: What time is it?", "assistant: It is now."))),
                heard.get(convo.id));
    }

    @Test
    void aDrainedTurnsReplyIsCommittedWhenItsCompleteFrameIsPublished() throws Exception {
        var calls = new AtomicInteger();
        var firstCall = new CountDownLatch(1);
        var hold = new CountDownLatch(1);
        responder = exchange -> {
            if (calls.getAndIncrement() > 0) {
                LlmReplyFixture.send(exchange, reply("Still now."));
                return;
            }
            firstCall.countDown();
            hold.await(30, TimeUnit.SECONDS);
            LlmReplyFixture.send(exchange, reply("It is now."));
        };
        var convo = seedConversation("web");
        var streamed = new Tab();
        var queued = new Tab();
        try {
            AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, "What time is it?",
                    new AtomicBoolean(), streamed.callbacks(), null);
            assertTrue(firstCall.await(30, TimeUnit.SECONDS), "test precondition: the first turn reached the model");
            AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, "And now?",
                    new AtomicBoolean(), queued.callbacks(), null);
            assertTrue(queued.ended.await(30, TimeUnit.SECONDS));
            assertEquals("complete: " + QUEUED, queued.outcome.get(),
                    "test precondition: the second message queued behind the first turn");
        } finally {
            hold.countDown();
        }
        assertTrue(streamed.ended.await(60, TimeUnit.SECONDS), "the first turn must reach a terminal callback");
        awaitIdle(convo.id);

        assertEquals(List.of(
                new Terminal("complete", List.of("user: What time is it?", "assistant: It is now.")),
                new Terminal("complete", List.of("user: What time is it?", "assistant: It is now.",
                        "user: And now?", "assistant: Still now."))),
                heard.get(convo.id));
    }

    @Test
    void anOperatorStopsMarkerIsCommittedWhenItsStoppedFrameIsPublished() throws Exception {
        var rest = new CountDownLatch(1);
        responder = holdAfterFirstToken(rest);
        var convo = seedConversation("web");
        var tab = new Tab();
        try {
            AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, "Say hello",
                    new AtomicBoolean(), tab.callbacks(), null);
            assertTrue(tab.firstToken.await(30, TimeUnit.SECONDS), "test precondition: the reply started streaming");

            assertEquals(ConversationQueue.OperatorStop.STOPPED, stopFromTheChatPage(convo.id));
        } finally {
            rest.countDown();
        }
        assertTrue(tab.ended.await(30, TimeUnit.SECONDS), "the stopped turn must still end");
        awaitIdle(convo.id);

        assertEquals(List.of(new Terminal("stopped", List.of("user: Say hello", MARKER_ROW))), heard.get(convo.id));
    }

    @Test
    void aStreamedTurnCanceledAfterItsLastTokenHasItsMarkerCommittedWhenItsStoppedFrameIsPublished() throws Exception {
        var rest = new CountDownLatch(1);
        responder = holdAfterFirstToken(rest);
        var convo = seedConversation("web");
        var tab = new Tab();
        var canceled = new AtomicBoolean();
        try {
            AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, "Say hello", canceled,
                    tab.callbacks(), null);
            assertTrue(tab.firstToken.await(30, TimeUnit.SECONDS), "test precondition: the reply started streaming");
            canceled.set(true);
        } finally {
            rest.countDown();
        }
        assertTrue(tab.ended.await(30, TimeUnit.SECONDS), "the canceled turn must still end");
        assertEquals("cancel", tab.outcome.get());
        awaitIdle(convo.id);

        assertEquals(List.of(new Terminal("stopped", List.of("user: Say hello", MARKER_ROW))), heard.get(convo.id));
    }

    @Test
    void aTokenAfterAStreamedTurnsCancelEndsItsWatchersTurnOnlyOnceItsMarkerIsCommitted() throws Exception {
        assertAChunkAfterTheCancelEndsTheWatchersTurnOnTheCommittedMarker(chunk("content", "lo"));
    }

    @Test
    void aReasoningDeltaAfterAStreamedTurnsCancelEndsItsWatchersTurnOnlyOnceItsMarkerIsCommitted() throws Exception {
        assertAChunkAfterTheCancelEndsTheWatchersTurnOnTheCommittedMarker(chunk("reasoning_content", "Thinking"));
    }

    /**
     * A web turn whose flag is set with no stop's cancel actions, after its first token, and whose next chunk,
     * {@code next}, arrives while the runner still waits on the stream: that chunk's frame ends the watchers' turn,
     * ahead of the runner's own checkpoint.
     */
    private void assertAChunkAfterTheCancelEndsTheWatchersTurnOnTheCommittedMarker(String next) throws Exception {
        var rest = new CountDownLatch(1);
        var end = new CountDownLatch(1);
        responder = holdAfterFirstToken(rest, next, end);
        var convo = seedConversation("web");
        var tab = new Tab();
        var canceled = new AtomicBoolean();
        try {
            AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, "Say hello", canceled,
                    tab.callbacks(), null);
            assertTrue(tab.firstToken.await(30, TimeUnit.SECONDS), "test precondition: the reply started streaming");
            canceled.set(true);
            rest.countDown();
            awaitTerminal(convo.id);
            assertEquals(1, tab.ended.getCount(),
                    "test precondition: the chunk's frame ended the watchers' turn before the runner looked at its flag");
        } finally {
            rest.countDown();
            end.countDown();
        }
        assertTrue(tab.ended.await(30, TimeUnit.SECONDS), "the canceled turn must still end");
        assertEquals("cancel", tab.outcome.get());
        awaitIdle(convo.id);

        assertEquals(List.of(new Terminal("stopped", List.of("user: Say hello", MARKER_ROW))), heard.get(convo.id));
    }

    /**
     * The race the open check under the queue's lock guards (JF-677): a frame's thread finds the canceled turn open and
     * goes to commit its marker, and before it takes the lock the runner stops the turn, writes the marker itself and
     * hands the conversation, at the same generation, to the message queued behind it, whose request is then the newest
     * row and unanswered.
     */
    @Test
    void aFrameThatFoundTheCanceledTurnOpenWritesNoMarkerUnderTheMessageTheConversationWentToMeanwhile()
            throws Exception {
        var rest = new CountDownLatch(1);
        var nextAsked = new CountDownLatch(1);
        var nextAnswer = new CountDownLatch(1);
        var calls = new AtomicInteger();
        // Ends at once after its second chunk: the server answers one call at a time, and the next message's is next.
        var firstReply = holdAfterFirstToken(rest, chunk("content", "lo"), new CountDownLatch(0));
        responder = exchange -> {
            if (calls.getAndIncrement() == 0) {
                firstReply.respond(exchange);
                return;
            }
            nextAsked.countDown();
            nextAnswer.await(30, TimeUnit.SECONDS);
            LlmReplyFixture.send(exchange, reply("Still now."));
        };
        var convo = seedConversation("web");
        var streamed = new Tab();
        var queued = new Tab();
        var canceled = new AtomicBoolean();
        var frame = new AtomicReference<Thread>();
        var held = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        var stopHolding = TurnBroadcast.observeStopMarkerCommitsForTest(conversationId -> {
            if (!convo.id.equals(conversationId) || !frame.compareAndSet(null, Thread.currentThread())) return;
            held.countDown();
            await(go);
        });
        try {
            AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, "Say hello", canceled,
                    streamed.callbacks(), null);
            assertTrue(streamed.firstToken.await(30, TimeUnit.SECONDS), "test precondition: the reply started streaming");
            AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, "And now?",
                    new AtomicBoolean(), queued.callbacks(), null);
            assertTrue(queued.ended.await(30, TimeUnit.SECONDS));
            assertEquals("complete: " + QUEUED, queued.outcome.get(),
                    "test precondition: the second message queued behind the turn");
            // TurnCancellation.cancel sets the flag and then runs its actions off its thread: a frame lands in between.
            canceled.set(true);
            rest.countDown();
            assertTrue(held.await(30, TimeUnit.SECONDS), "test precondition: the next chunk's frame found the turn open");
            TurnCancellation.cancel(canceled);
            assertTrue(streamed.ended.await(30, TimeUnit.SECONDS), "the canceled turn must still end");
            assertTrue(nextAsked.await(30, TimeUnit.SECONDS),
                    "test precondition: the conversation went to the queued message, which saved its request");
            assertEquals(List.of("user: Say hello", MARKER_ROW, "user: And now?"), committedRows(convo.id),
                    "test precondition: the queued message's request is the newest row");
            go.countDown();
            frame.get().join(30_000);
            assertFalse(frame.get().isAlive(), "the frame's thread never ended");
        } finally {
            go.countDown();
            rest.countDown();
            nextAnswer.countDown();
            stopHolding.run();
        }
        awaitIdle(convo.id);

        assertEquals("cancel", streamed.outcome.get());
        var answered = List.of("user: Say hello", MARKER_ROW, "user: And now?", "assistant: Still now.");
        assertEquals(answered, committedRows(convo.id));
        assertEquals(List.of(new Terminal("stopped", List.of("user: Say hello", MARKER_ROW)),
                new Terminal("complete", answered)), heard.get(convo.id));
    }

    // --- helpers ---

    /** The conversation's rows in order, read through a connection of its own at READ COMMITTED. */
    private static List<String> committedRows(Long conversationId) {
        return rows(conversationId, Connection.TRANSACTION_READ_COMMITTED);
    }

    /**
     * Each row as its role, its kind when it has one, and its content, read outside Hibernate on a connection of its
     * own at {@code isolation}, which the pool resets when it takes the connection back. Never throws: it runs inside
     * the publish, where a throw would end the turn under test, so a failed read comes back as its one row.
     */
    private static List<String> rows(Long conversationId, int isolation) {
        try (var connection = DB.getDataSource().getConnection()) {
            connection.setAutoCommit(true);
            connection.setTransactionIsolation(isolation);
            if (connection.getTransactionIsolation() != isolation) {
                return List.of("read at isolation " + connection.getTransactionIsolation() + ", not " + isolation);
            }
            try (var query = connection.prepareStatement(
                    "SELECT role, message_kind, content FROM message WHERE conversation_id = ? ORDER BY id")) {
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

    private Conversation seedConversation(String channelType) {
        var peer = channelType + "-commit-order-" + UUID.randomUUID();
        var convo = Tx.run(() -> {
            var agent = AgentService.create("commit-order-" + UUID.randomUUID().toString().substring(0, 8), provider,
                    MODEL, null, null, false);
            return ConversationService.create(agent, channelType, peer);
        });
        heard.put(convo.id, new CopyOnWriteArrayList<>());
        return convo;
    }

    private static String reply(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content);
    }

    /** A streamed reply whose first token goes out at once and whose end waits for {@code rest}. */
    private static Responder holdAfterFirstToken(CountDownLatch rest) {
        return holdAfterFirstToken(rest, "", new CountDownLatch(0));
    }

    /**
     * A streamed reply whose first token goes out at once, then {@code next} once {@code rest} opens, and its end once
     * {@code end} does: until then a flag set with no stop's cancel actions leaves the runner waiting on the stream.
     */
    private static Responder holdAfterFirstToken(CountDownLatch rest, String next, CountDownLatch end) {
        return exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                out.write(chunk("content", "Hel").getBytes(StandardCharsets.UTF_8));
                out.flush();
                rest.await(30, TimeUnit.SECONDS);
                out.write(next.getBytes(StandardCharsets.UTF_8));
                out.flush();
                end.await(30, TimeUnit.SECONDS);
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
        };
    }

    /** One streamed delta carrying {@code text} in its {@code field}. */
    private static String chunk(String field, String text) {
        return "data: {\"choices\":[{\"index\":0,\"delta\":{\"" + field + "\":\"" + text + "\"}}]}\n\n";
    }

    private static String type(byte[] frame) {
        var json = JsonParser.parseString(new String(frame, StandardCharsets.UTF_8)).getAsJsonObject();
        return json.get("type").getAsString();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /** The operator's Stop, run as its route runs it: on a thread of its own. */
    private static ConversationQueue.OperatorStop stopFromTheChatPage(Long conversationId) throws InterruptedException {
        var outcome = new AtomicReference<ConversationQueue.OperatorStop>();
        var stopper = Thread.ofPlatform()
                .start(() -> outcome.set(ConversationQueue.stopOperatorTurn(conversationId, "web")));
        stopper.join(10_000);
        assertFalse(stopper.isAlive(), "the stop never returned");
        return outcome.get();
    }

    /** Wait for the watchers' turn in {@code conversationId} to end, whatever ended it. */
    private void awaitTerminal(Long conversationId) throws InterruptedException {
        for (int i = 0; i < 1_500 && heard.get(conversationId).isEmpty(); i++) Thread.sleep(20);
        assertFalse(heard.get(conversationId).isEmpty(), "the watchers' turn never ended");
    }

    /** A terminal callback runs after the release, and a drained turn after that: wait for the conversation to idle. */
    private static void awaitIdle(Long conversationId) throws InterruptedException {
        for (int i = 0; i < 200 && ConversationQueue.isBusy(conversationId); i++) Thread.sleep(50);
        assertFalse(ConversationQueue.isBusy(conversationId), "the turn released its conversation");
        for (int i = 0; i < 100 && ConversationTurnStream.current(conversationId) != null; i++) Thread.sleep(20);
        assertNull(ConversationTurnStream.current(conversationId), "no turn is left open");
    }

    /** The turn's own stream: how it ended, and whether a token reached it. */
    private static final class Tab {
        final CountDownLatch firstToken = new CountDownLatch(1);
        final CountDownLatch ended = new CountDownLatch(1);
        final AtomicReference<String> outcome = new AtomicReference<>();

        AgentRunner.StreamingCallbacks callbacks() {
            return new AgentRunner.StreamingCallbacks(
                    _ -> { }, _ -> firstToken.countDown(), _ -> { }, _ -> { }, _ -> { },
                    content -> end("complete: " + content),
                    error -> end("error: " + error.getMessage()),
                    () -> end("cancel"));
        }

        private void end(String how) {
            outcome.compareAndSet(null, how);
            ended.countDown();
        }
    }
}
