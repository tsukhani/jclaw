import agents.AgentRunner;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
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
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationQueue.OperatorStop;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JF-217, end to end: a streamed web turn calls an inline {@code subagent_spawn}, whose child runs inside the parent's
 * turn and commits its reply in the parent's conversation. A stop of the parent before it saves that round keeps the
 * text the parent streamed before the call, since the child's commits are not the parent's.
 */
class InlineChildStopMarkerTest extends UnitTest {

    private static final String MODEL = "inline-child-stop-model";
    private static final String ASK = "When does the shop open?";
    private static final String PREAMBLE = "Let me ask a subagent.";
    private static final String TASK = "Look up the shop's opening hours.";
    private static final String CHILD_REPLY = "It opens at nine.";
    /** The request, and the child's rows between its run's boundary markers, which the spawn writes. */
    private static final List<String> CHILD_ROWS = List.of("user: " + ASK, "assistant: Spawning subagent: " + TASK,
            "user: " + TASK, "assistant: " + CHILD_REPLY, "assistant: Subagent completed: " + CHILD_REPLY);

    private HttpServer llmServer;
    private ExecutorService llmThreads;
    private String provider;

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.canonicalForTest();
        provider = "inline-child-stop-" + UUID.randomUUID().toString().substring(0, 8);
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmThreads = Executors.newVirtualThreadPerTaskExecutor();
        llmServer.setExecutor(llmThreads);
        llmServer.createContext("/chat/completions", exchange -> {
            try {
                answer(exchange);
            } catch (Exception _) {
                exchange.close();
            }
        });
        llmServer.start();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"Inline child stop\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        // refresh() returns at once while another thread's refresh runs, and that one may predate this commit.
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) {
            ProviderRegistry.refresh();
            if (ProviderRegistry.get(provider) == null) Thread.sleep(20);
        }
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
    }

    @AfterEach
    void tearDown() {
        try {
            if (llmServer != null) llmServer.stop(0);
            if (llmThreads != null) llmThreads.shutdownNow();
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
    void aStopAfterAnInlineChildRepliedKeepsWhatTheParentStreamedBeforeItCalledTheChild() throws Exception {
        var convo = seedConversation();
        var childReplied = new CountDownLatch(1);
        var stopLanded = new CountDownLatch(1);
        var stop = new AtomicReference<OperatorStop>();
        var tab = new Tab();
        var failure = new AtomicReference<Throwable>();

        // Logged on the parent's thread once the child's run has ended and before the parent saves the round that
        // called it.
        EventLogger.captureMatchingForTest(e -> {
            if (convo.agent.name.equals(e.agentId()) && "Subagent completed".equals(e.message())) {
                childReplied.countDown();
                await(stopLanded);
            }
            return false;
        }, _ -> {
            try {
                AgentRunner.runStreaming(convo.agent, convo.id, "web", convo.peerId, ASK, new AtomicBoolean(),
                        tab.callbacks(), null);
                assertTrue(childReplied.await(60, TimeUnit.SECONDS), "test precondition: the inline child replied");
                assertEquals(CHILD_ROWS, committedRows(convo.id),
                        "test precondition: the child replied and the parent has saved nothing of its round");
                stop.set(stopFromTheChatPage(convo.id));
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                stopLanded.countDown();
            }
        });
        if (failure.get() instanceof AssertionError e) throw e;
        if (failure.get() != null) throw new AssertionError(failure.get());
        assertTrue(tab.ended.await(30, TimeUnit.SECONDS), "the stopped turn must still end");
        awaitIdle(convo.id);

        assertEquals(OperatorStop.STOPPED, stop.get());
        var rows = new ArrayList<>(CHILD_ROWS);
        rows.add("assistant (stop_marker): " + PREAMBLE + "\n\n" + ConversationService.STOPPED_REPLY_NOTE);
        assertEquals(rows, committedRows(convo.id));
    }

    // --- helpers ---

    /**
     * Answers the parent's first round with its preamble and the inline spawn, and the child's call, whose prompt holds
     * the task as a user row, with its reply.
     */
    private static void answer(HttpExchange exchange) throws IOException {
        var messages = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                .getAsJsonObject().getAsJsonArray("messages");
        var userText = new StringBuilder();
        for (var message : messages) {
            var m = message.getAsJsonObject();
            if ("user".equals(m.get("role").getAsString())) userText.append(textOf(m));
        }
        var last = messages.get(messages.size() - 1).getAsJsonObject();
        if ("tool".equals(last.get("role").getAsString())) {
            LlmReplyFixture.send(exchange, completion("It opens at nine, the subagent says.", null));
        } else if (userText.toString().contains(TASK)) {
            LlmReplyFixture.send(exchange, completion(CHILD_REPLY, null));
        } else {
            var arguments = new JsonObject();
            arguments.addProperty("task", TASK);
            arguments.addProperty("mode", "inline");
            LlmReplyFixture.send(exchange, completion(PREAMBLE, arguments));
        }
    }

    private static String textOf(JsonObject message) {
        var content = message.get("content");
        if (content == null || content.isJsonNull()) return "";
        if (content.isJsonPrimitive()) return content.getAsString();
        var text = new StringBuilder();
        for (var part : content.getAsJsonArray()) {
            var p = part.getAsJsonObject();
            if (p.has("text")) text.append(p.get("text").getAsString());
        }
        return text.toString();
    }

    /** A completion saying {@code content}, and calling {@code subagent_spawn} with {@code spawn} when given. */
    private static String completion(String content, JsonObject spawn) {
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", content);
        if (spawn != null) {
            var function = new JsonObject();
            function.addProperty("name", "subagent_spawn");
            function.addProperty("arguments", spawn.toString());
            var call = new JsonObject();
            call.addProperty("id", "call_spawn");
            call.addProperty("type", "function");
            call.add("function", function);
            var calls = new JsonArray();
            calls.add(call);
            message.add("tool_calls", calls);
        }
        var choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("message", message);
        choice.addProperty("finish_reason", spawn == null ? "stop" : "tool_calls");
        var choices = new JsonArray();
        choices.add(choice);
        var usage = new JsonObject();
        usage.addProperty("prompt_tokens", 100);
        usage.addProperty("completion_tokens", 6);
        usage.addProperty("total_tokens", 106);
        var completion = new JsonObject();
        completion.add("choices", choices);
        completion.add("usage", usage);
        return completion.toString();
    }

    private Conversation seedConversation() {
        return Tx.run(() -> {
            var agent = AgentService.create("inline-child-stop-" + UUID.randomUUID().toString().substring(0, 8),
                    provider, MODEL, null, null, false);
            return ConversationService.create(agent, "web", "web-" + UUID.randomUUID());
        });
    }

    /** Each row as its role, its kind when it has one, and its content, read on a connection of its own. */
    private static List<String> committedRows(Long conversationId) {
        try (var connection = DB.getDataSource().getConnection()) {
            connection.setAutoCommit(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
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

    /** The operator's Stop, run as its route runs it: on a thread of its own. */
    private static OperatorStop stopFromTheChatPage(Long conversationId) throws InterruptedException {
        var outcome = new AtomicReference<OperatorStop>();
        var stopper = Thread.ofPlatform().start(() -> outcome.set(ConversationQueue.stopOperatorTurn(conversationId, "web")));
        stopper.join(10_000);
        assertFalse(stopper.isAlive(), "the stop never returned");
        return outcome.get();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitIdle(Long conversationId) throws InterruptedException {
        for (int i = 0; i < 200 && ConversationQueue.isBusy(conversationId); i++) Thread.sleep(50);
        assertFalse(ConversationQueue.isBusy(conversationId), "the turn released its conversation");
    }

    /** The parent turn's own stream: whether it ended. */
    private static final class Tab {
        final CountDownLatch ended = new CountDownLatch(1);

        AgentRunner.StreamingCallbacks callbacks() {
            return new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                    _ -> ended.countDown(), _ -> ended.countDown(), ended::countDown);
        }
    }
}
