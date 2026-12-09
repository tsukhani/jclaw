import agents.ToolRegistry;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import mcp.McpConnectionManager;
import mcp.McpElicitations;
import mcp.McpGrants;
import mcp.jsonrpc.JsonRpc;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import models.Agent;
import models.Conversation;
import models.McpServer;
import models.Message;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTurnStream;
import services.Tx;
import tools.SubagentSpawnTool;
import utils.CircuitBreakers;
import utils.ToolErrorTemplates;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * JF-680: a turn sent through {@code POST /api/chat/send} or an app's {@code POST /api/apps/<slug>/invoke} runs on the
 * streaming engine on the request's thread with no reader attached. The conversation's watchers get its tokens as the
 * model sends them, and the response answers the reply, a cut-off reply or a yield as before. An MCP server's question
 * goes to the agent, never to a form the request would wait on, and the operator's Stop ends a sent turn under its stop
 * marker while an app's turn stays one Stop does not reach.
 */
class ApiTurnStreamingTest extends FunctionalTest {

    private static final String MODEL = "api-turn-model";
    private static final String ASK = "Answer me.";
    private static final String PROVIDER_ERROR_REPLY =
            "I'm sorry, I encountered an error communicating with the AI provider. Please try again.";
    private static final String NOT_ELICITING = "{\"extensions\":{\"io.modelcontextprotocol/ui\":"
            + "{\"mimeTypes\":[\"text/html;profile=mcp-app\"]}}}";
    private static final String EMAIL_FORM = "{\"method\":\"elicitation/create\",\"params\":{\"mode\":\"form\","
            + "\"message\":\"Your email?\",\"requestedSchema\":{\"type\":\"object\","
            + "\"properties\":{\"email\":{\"type\":\"string\",\"format\":\"email\"}},\"required\":[\"email\"]}}}";

    private interface Responder {
        void respond(HttpExchange exchange, JsonObject request) throws Exception;
    }

    private final List<Responder> script = new CopyOnWriteArrayList<>();
    private final List<JsonObject> requests = new CopyOnWriteArrayList<>();
    private final List<Long> conversations = new CopyOnWriteArrayList<>();
    private HttpServer llmServer;
    private ExecutorService serverThreads;
    private String provider;
    private Agent agent;
    private String slug;
    private Path appDir;

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.canonicalForTest();
        AuthFixture.seedAdminPassword("changeme");
        provider = "jf680-" + UUID.randomUUID().toString().substring(0, 8);
        // A real port, because the request runs on Play's thread, where an HttpFactories binding does not reach.
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // A call held mid-stream must not hold up the next one, a subagent's among them.
        serverThreads = Executors.newCachedThreadPool();
        llmServer.setExecutor(serverThreads);
        llmServer.createContext("/chat/completions", exchange -> {
            try {
                var request = JsonParser.parseString(
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                int call;
                synchronized (requests) {
                    call = requests.size();
                    requests.add(request);
                }
                script.get(Math.min(call, script.size() - 1)).respond(exchange, request);
            } catch (Exception _) {
                exchange.close();
            }
        });
        llmServer.start();
        var baseUrl = "http://127.0.0.1:" + llmServer.getAddress().getPort();
        Tx.run(() -> {
            ConfigService.set("provider." + provider + ".baseUrl", baseUrl);
            ConfigService.set("provider." + provider + ".apiKey", "sk-test");
            ConfigService.set("provider." + provider + ".models",
                    "[{\"id\":\"" + MODEL + "\",\"name\":\"Api turn\",\"contextWindow\":100000,\"maxTokens\":4096}]");
            return null;
        });
        // refresh() returns at once while another thread's refresh runs, and that one may predate this commit.
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) {
            ProviderRegistry.refresh();
            if (ProviderRegistry.get(provider) == null) Thread.sleep(20);
        }
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        agent = seedAgent(provider, provider);
        slug = "jclaw-test-" + provider;
        appDir = Play.getFile("public/apps").toPath().resolve(slug);
        Files.createDirectories(appDir);
        Files.writeString(appDir.resolve("app.json"),
                "{\"name\":\"Api turn\",\"version\":\"1.0.0\",\"agent\":\"" + agent.id + "\"}");
        Files.writeString(appDir.resolve("index.html"), "<html></html>");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    @AfterEach
    void tearDown() throws IOException {
        try {
            if (llmServer != null) llmServer.stop(0);
            if (serverThreads != null) serverThreads.shutdownNow();
            Tx.run(() -> {
                for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                    ConfigService.delete("provider." + provider + suffix);
                }
                return null;
            });
            ProviderRegistry.refresh();
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
            conversations.forEach(ConversationQueue::forgetForTest);
            appConversations().forEach(ConversationQueue::forgetForTest);
            if (appDir != null && Files.exists(appDir)) {
                try (var walk = Files.walk(appDir)) {
                    for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
                }
            }
        } finally {
            ToolRegistryFixture.release();
        }
    }

    // --- the watchers get each token as the model sends it, and the response is the reply ---

    @Test
    void aSentTurnsTokensReachTheConversationsWatchersWhileTheModelIsStillSendingAndTheResponseIsTheReply()
            throws Exception {
        var chat = webChat();
        var heard = new CountDownLatch(1);
        script.add(streamedInTwo("Hel", "lo.", heard));
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(chat.id, null, sink);
        try {
            var firstToken = beside(heard, () -> frames(sink.awaitUntil(events -> tokens(events).equals(List.of("Hel")),
                    "heard the first token while the model was still sending the reply")));

            var response = send(chat, ASK);

            assertEquals(List.of("init", "token: Hel"), firstToken.get(30, TimeUnit.SECONDS));
            assertEquals(sendAnswer(chat, "Hello."), json(response));
            assertEquals(List.of("init", "token: Hel", "token: lo.", "status: {\"contextTokens\":120}",
                    "status: usage 120 + 4", "complete: Hello."),
                    frames(sink.awaitUntil(all -> types(all).contains("complete"), "heard the turn end")));
            assertEquals(List.of("user: " + ASK, "assistant: Hello."), rows(chat.id));
        } finally {
            heard.countDown();
            unsubscribe.run();
        }
    }

    @Test
    void anInvokedTurnsTokensReachTheAppConversationsWatchersWhileTheModelIsStillSendingAndTheResponseIsTheReply()
            throws Exception {
        var heard = new CountDownLatch(1);
        script.add(streamedInTwo("Hel", "lo.", heard));
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = new AtomicReference<Runnable>(() -> { });
        try {
            // The invoke makes its conversation, so the watcher joins once it exists, as a page opened on it does.
            var firstToken = beside(heard, () -> {
                unsubscribe.set(ConversationTurnStream.subscribe(awaitAppConversation(), null, sink));
                return frames(sink.awaitUntil(events -> tokens(events).equals(List.of("Hel")),
                        "heard the first token while the model was still sending the reply"));
            });

            var response = invoke(ASK);

            assertEquals(List.of("init", "token: Hel"), firstToken.get(30, TimeUnit.SECONDS));
            long conversationId = awaitAppConversation();
            assertEquals(invokeAnswer(conversationId, "\"Hello.\""), json(response));
            assertEquals(List.of("init", "token: Hel", "token: lo.", "status: {\"contextTokens\":120}",
                    "status: usage 120 + 4", "complete: Hello."),
                    frames(sink.awaitUntil(all -> types(all).contains("complete"), "heard the turn end")));
            assertEquals(List.of("user: " + ASK, "assistant: Hello."), rows(conversationId));
        } finally {
            heard.countDown();
            unsubscribe.get().run();
        }
    }

    // --- a cut-off reply and a yield answer what they answered before ---

    @Test
    void aSentTurnCutOffAtItsOutputLimitAnswersTheTextItGotAndSavesItMarkedCutOff() {
        var chat = webChat();
        script.add(json(cutOff("Cut sh")));

        var response = send(chat, ASK);

        assertEquals(sendAnswer(chat, "Cut sh"), json(response));
        assertEquals(List.of("user: " + ASK, "assistant: Cut sh"), rows(chat.id));
        assertEquals(List.of(false, true), truncated(chat.id));
    }

    @Test
    void anInvokedTurnCutOffAtItsOutputLimitAnswersTheTextItGotAndSavesItMarkedCutOff() throws Exception {
        script.add(json(cutOff("Cut sh")));

        var response = invoke(ASK);

        long conversationId = awaitAppConversation();
        assertEquals(invokeAnswer(conversationId, "\"Cut sh\""), json(response));
        assertEquals(List.of("user: " + ASK, "assistant: Cut sh"), rows(conversationId));
        assertEquals(List.of(false, true), truncated(conversationId));
    }

    @Test
    void anInvokedTurnThatYieldsAnswersThatItWaitsOnTheRun() throws Exception {
        var running = new CompletableFuture<Long>();
        script.add((exchange, request) -> {
            var last = lastMessage(request);
            LlmReplyFixture.send(exchange, "tool".equals(last.get("role").getAsString())
                    ? reply("the yield did not suspend the turn: " + textOf(last))
                    : toolCall("call_yield", "subagent_yield",
                            "{\"runId\":\"" + running.get(30, TimeUnit.SECONDS) + "\"}"));
        });
        // An app's turn is a guest's, so its own async spawn runs in the foreground: a run seeded on its conversation
        // stands in for one still running.
        Thread.ofVirtual().start(() -> {
            try {
                running.complete(seedRunningRun(awaitAppConversation()));
            } catch (Throwable t) {
                running.completeExceptionally(t);
            }
        });
        try {
            var response = invoke(ASK);

            long conversationId = awaitAppConversation();
            long runId = running.get(30, TimeUnit.SECONDS);
            assertEquals(JsonParser.parseString("""
                    {"conversationId": %d, "response": null, "status": "waiting", "waitingOnRunIds": [%d],
                     "files": []}""".formatted(conversationId, runId)), json(response));
            assertTrue(Tx.run(() -> ((SubagentRun) SubagentRun.findById(runId)).yielded), "the turn waits on the run");
            assertEquals(1, requests.size(), "the yield ended the turn");
        } finally {
            if (running.isDone() && !running.isCompletedExceptionally()) endRun(running.join());
        }
    }

    // --- an MCP server's question goes to the agent: nobody waits on a form ---

    @Test
    void anMcpServersQuestionOnASentTurnGoesToTheAgentAndNoFormWaitsForTheOperator() throws Exception {
        var chat = webChat();
        withAskingServer((server, calls) -> {
            script.addAll(List.of(json(toolCall("call_ask", McpServer.toolName(server, ""),
                    "{\"tool\":\"ask\",\"args\":{}}")), json(reply("Answered without a form."))));

            var forms = new FormWatch(() -> chat.id);
            Http.Response response;
            try {
                response = send(chat, ASK);
            } finally {
                forms.stop();
            }

            assertEquals(List.of(), forms.seen(), "no form was put to the operator");
            assertEquals(sendAnswer(chat, "Answered without a form."), json(response));
            assertEquals(questionsForTheAgent(server), toolResult(requests.get(1)));
            assertEquals(1, calls.size(), "no answer and no retry went to the server");
            assertEquals(NOT_ELICITING, capabilities(calls.getFirst()), "the call declared no elicitation");
        });
    }

    @Test
    void anMcpServersQuestionOnAnInvokedTurnGoesToTheAgentAndNoFormWaitsForTheOperator() throws Exception {
        withAskingServer((server, calls) -> {
            script.addAll(List.of(json(toolCall("call_ask", McpServer.toolName(server, ""),
                    "{\"tool\":\"ask\",\"args\":{}}")), json(reply("Answered without a form."))));

            var forms = new FormWatch(this::appConversation);
            Http.Response response;
            try {
                response = invoke(ASK);
            } finally {
                forms.stop();
            }

            assertEquals(List.of(), forms.seen(), "no form was put to the operator");
            assertEquals(invokeAnswer(awaitAppConversation(), "\"Answered without a form.\""), json(response));
            assertEquals(questionsForTheAgent(server), toolResult(requests.get(1)));
            assertEquals(1, calls.size(), "no answer and no retry went to the server");
            assertEquals(NOT_ELICITING, capabilities(calls.getFirst()), "the call declared no elicitation");
        });
    }

    // --- the operator's Stop ---

    @Test
    void anOperatorStopOfASentTurnMidStreamEndsItUnderItsStopMarkerAndTheResponseSaysItWasStopped()
            throws Exception {
        var chat = webChat();
        var heard = new CountDownLatch(1);
        script.add(streamedInTwo("Hel", "lo.", heard));
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(chat.id, null, sink);
        try {
            var stop = beside(heard, () -> {
                sink.awaitUntil(events -> tokens(events).equals(List.of("Hel")), "heard the first token");
                return ConversationQueue.stopOperatorTurn(chat.id, "web");
            });

            var response = send(chat, ASK);

            assertEquals(ConversationQueue.OperatorStop.STOPPED, stop.get(30, TimeUnit.SECONDS));
            // The caller was sent none of what the watchers saw, so its answer is the marker a stop before the reply saves.
            assertEquals(sendAnswer(chat, ConversationService.STOP_MARKER_CONTENT), json(response));
            assertEquals(List.of("user: " + ASK, "assistant: Hel\n\n" + ConversationService.STOPPED_REPLY_NOTE),
                    rows(chat.id));
            assertEquals(List.of("init", "token: Hel", "stopped"),
                    frames(sink.awaitUntil(all -> types(all).contains("stopped"), "heard the stop")));
            assertEquals(1, requests.size(), "the stopped turn asked the model nothing more");
            await(() -> !ConversationQueue.isBusy(chat.id), "the conversation is free");
        } finally {
            heard.countDown();
            unsubscribe.run();
        }
    }

    @Test
    void theOperatorsStopDoesNotReachAnInvokedTurnWhichAnswersItsReply() throws Exception {
        var heard = new CountDownLatch(1);
        script.add(streamedInTwo("Hel", "lo.", heard));
        var stop = beside(heard, () -> {
            long conversationId = awaitAppConversation();
            await(() -> requests.size() == 1, "the turn reached the model");
            return ConversationQueue.stopOperatorTurn(conversationId, "app");
        });

        var response = invoke(ASK);

        assertEquals(ConversationQueue.OperatorStop.UNSTOPPABLE, stop.get(30, TimeUnit.SECONDS));
        long conversationId = awaitAppConversation();
        assertEquals(invokeAnswer(conversationId, "\"Hello.\""), json(response));
        assertEquals(List.of("user: " + ASK, "assistant: Hello."), rows(conversationId));
    }

    // --- a provider's failure answers as before ---

    @Test
    void aSentTurnRetriesAServerErrorBeforeAnyOutputAndAnswersTheReply() {
        var chat = webChat();
        script.addAll(List.of(status(500, "upstream down"), json(reply("Recovered."))));

        var response = send(chat, ASK);

        assertEquals(sendAnswer(chat, "Recovered."), json(response));
        assertEquals(2, requests.size(), "the 500 was retried");
        assertEquals(List.of("user: " + ASK, "assistant: Recovered."), rows(chat.id));
    }

    @Test
    void aSentTurnWhoseProviderRefusesAnswersTheErrorReplyItSaves() {
        var chat = webChat();
        script.add(status(400, "refused"));

        var response = send(chat, ASK);

        assertEquals(sendAnswer(chat, PROVIDER_ERROR_REPLY), json(response));
        assertEquals(1, requests.size(), "a refusal is not asked again");
        assertEquals(List.of("user: " + ASK, "assistant: " + PROVIDER_ERROR_REPLY), rows(chat.id));
    }

    @Test
    void anInvokedTurnWhoseProviderRefusesAnswersTheErrorReplyItSaves() throws Exception {
        script.add(status(400, "refused"));

        var response = invoke(ASK);

        long conversationId = awaitAppConversation();
        assertEquals(invokeAnswer(conversationId, new JsonPrimitive(PROVIDER_ERROR_REPLY).toString()), json(response));
        assertEquals(1, requests.size(), "a refusal is not asked again");
        assertEquals(List.of("user: " + ASK, "assistant: " + PROVIDER_ERROR_REPLY), rows(conversationId));
    }

    @Test
    void aSentTurnWhoseAgentsProviderIsMissingAnswersThatReplyAndSavesIt() {
        var missing = provider + "-gone";
        var other = seedAgent(provider + "-missing", missing);
        var chat = Tx.run(() -> ConversationService.create(Agent.findById(other.id), "web", "admin"));
        conversations.add(chat.id);

        var response = POST("/api/chat/send", "application/json",
                "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"%s\"}".formatted(other.id, chat.id, ASK));

        assertIsOk(response);
        var reply = ("No LLM provider configured: '%s' is not set up, and this agent has no configured fallback. "
                + "Add it in Settings, or give the agent another provider or a fallback.").formatted(missing);
        assertEquals(JsonParser.parseString("""
                {"conversationId": %d, "response": %s, "agentId": %d, "agentName": "%s"}"""
                .formatted(chat.id, new JsonPrimitive(reply), other.id, other.name)), json(response));
        assertEquals(0, requests.size());
        assertEquals(List.of("user: " + ASK, "assistant: " + reply), rows(chat.id));
    }

    // --- helpers ---

    private Agent seedAgent(String name, String agentProvider) {
        return Tx.run(() -> {
            var created = AgentService.create(name, agentProvider, MODEL);
            created.enabled = true;
            created.save();
            return created;
        });
    }

    /** A run {@code conversationId}'s turn started, still running. */
    private long seedRunningRun(long conversationId) {
        return Tx.run(() -> {
            Agent parent = Agent.findById(agent.id);
            Conversation parentChat = Conversation.findById(conversationId);
            var child = AgentService.create(provider + "-child", provider, MODEL);
            child.parentAgent = parent;
            child.save();
            var childChat = ConversationService.create(child, SubagentSpawnTool.SUBAGENT_CHANNEL, null);
            childChat.parentConversation = parentChat;
            childChat.save();
            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = parentChat;
            run.childConversation = childChat;
            run.status = SubagentRun.Status.RUNNING;
            run.save();
            return run.id;
        });
    }

    /** Ends a seeded run, which nothing else ends, so no later class finds it running. */
    private static void endRun(long runId) {
        Tx.run(() -> {
            SubagentRun run = SubagentRun.findById(runId);
            run.status = SubagentRun.Status.COMPLETED;
            run.save();
        });
    }

    private Conversation webChat() {
        var chat = Tx.run(() -> ConversationService.create(Agent.findById(agent.id), "web", "admin"));
        conversations.add(chat.id);
        return chat;
    }

    private Http.Response send(Conversation chat, String message) {
        var response = POST("/api/chat/send", "application/json",
                "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"%s\"}".formatted(agent.id, chat.id, message));
        assertIsOk(response);
        return response;
    }

    private Http.Response invoke(String message) {
        var request = newRequest();
        request.headers.put("referer", new Http.Header("referer", "http://localhost/apps/" + slug + "/"));
        request.headers.put("sec-fetch-site", new Http.Header("sec-fetch-site", "same-origin"));
        var response = POST(request, "/api/apps/" + slug + "/invoke", Map.of("message", message), Map.of());
        assertIsOk(response);
        return response;
    }

    private JsonElement sendAnswer(Conversation chat, String reply) {
        return JsonParser.parseString("""
                {"conversationId": %d, "response": %s, "agentId": %d, "agentName": "%s"}"""
                .formatted(chat.id, new JsonPrimitive(reply), agent.id, agent.name));
    }

    /** What an invoke answers: {@code response} is its JSON. */
    private static JsonElement invokeAnswer(long conversationId, String response) {
        return JsonParser.parseString("""
                {"conversationId": %d, "response": %s, "files": []}""".formatted(conversationId, response));
    }

    private static JsonElement json(Http.Response response) {
        return JsonParser.parseString(getContent(response));
    }

    /** Runs {@code watch} beside the request the test makes, then opens {@code release}, whether it returned or not. */
    private static <T> CompletableFuture<T> beside(CountDownLatch release, Callable<T> watch) {
        var out = new CompletableFuture<T>();
        Thread.ofVirtual().start(() -> {
            try {
                out.complete(watch.call());
            } catch (Throwable t) {
                out.completeExceptionally(t);
            } finally {
                release.countDown();
            }
        });
        return out;
    }

    /** The app's conversations, newest first. */
    private List<Long> appConversations() {
        return Tx.run(() -> {
            List<Conversation> found = Conversation.find("channelType = ?1 and peerId = ?2 order by id desc", "app",
                    slug).fetch();
            return found.stream().map(c -> c.id).toList();
        });
    }

    private @Nullable Long appConversation() {
        var found = appConversations();
        return found.isEmpty() ? null : found.getFirst();
    }

    private long awaitAppConversation() throws InterruptedException {
        await(() -> appConversation() != null, "the invoke made its conversation");
        return Objects.requireNonNull(appConversation());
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

    private static List<Boolean> truncated(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            return messages.stream().map(m -> m.truncated).toList();
        });
    }

    private static void await(BooleanSupplier done, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(20);
        assertTrue(done.getAsBoolean(), "never " + what);
    }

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

    private static JsonObject lastMessage(JsonObject request) {
        var messages = request.getAsJsonArray("messages");
        return messages.get(messages.size() - 1).getAsJsonObject();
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

    /** The result the model was given for its tool call, the request's last message. */
    private static String toolResult(JsonObject request) {
        var last = lastMessage(request);
        assertEquals("tool", last.get("role").getAsString(), "test precondition: the request answers a tool call");
        return textOf(last);
    }

    private static String questionsForTheAgent(String server) {
        return ToolErrorTemplates.render(ToolErrorTemplates.mcpToolReportedError(server, "ask",
                "MCP server '" + server + "' asked for input that JClaw did not put to the operator, because JClaw asks"
                        + " the operator only on a top-level web-chat turn that can be stopped, so the call ended with"
                        + " nothing sent back. The server asked:\n- \"Your email?\" Fields: \"email\" (string, email,"
                        + " required).\nYou can fill the values in as arguments and call again, ask in chat, or use another"
                        + " tool."));
    }

    private static String capabilities(JsonObject call) {
        return call.getAsJsonObject("_meta").get("io.modelcontextprotocol/clientCapabilities").toString();
    }

    /**
     * Watches {@code conversation}'s forms while a request runs, and cancels each at once, so a form put to the operator
     * fails the test rather than holding the request for {@link McpElicitations#ANSWER_WAIT}.
     */
    private static final class FormWatch {
        private final List<String> seen = new CopyOnWriteArrayList<>();
        private final AtomicBoolean stopped = new AtomicBoolean();
        private final Thread watcher;

        FormWatch(Supplier<@Nullable Long> conversation) {
            watcher = Thread.ofVirtual().start(() -> {
                while (!stopped.get()) {
                    var id = conversation.get();
                    if (id != null) {
                        for (var form : McpElicitations.pendingFor(id)) {
                            seen.add(form.message());
                            McpElicitations.resolve(form.id(), "cancel", null);
                        }
                    }
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException _) {
                        return;
                    }
                }
            });
        }

        void stop() throws InterruptedException {
            stopped.set(true);
            watcher.join(Duration.ofSeconds(10));
        }

        List<String> seen() {
            return List.copyOf(seen);
        }
    }

    private interface AskingCheck {
        void run(String server, List<JsonObject> calls) throws Exception;
    }

    /**
     * A 2026-07-28 MCP server, switched on for the agent, whose tool {@code ask} answers {@code input_required} with an
     * email form until a retry carries {@code inputResponses}. Every {@code tools/call} it receives goes to the check's
     * list.
     */
    private void withAskingServer(AskingCheck check) throws Exception {
        var name = "asks-" + UUID.randomUUID().toString().substring(0, 8);
        var calls = new CopyOnWriteArrayList<JsonObject>();
        try (var http = new MockWebServer()) {
            http.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (!(JsonRpc.decode(request.getBody().utf8()) instanceof JsonRpc.Request r)) {
                        return new MockResponse.Builder().code(202).build();
                    }
                    return switch (r.method()) {
                        case "server/discover" -> rpc(r.id(),
                                "{\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{\"tools\":{}}}");
                        case "tools/list" -> rpc(r.id(), "{\"tools\":[{\"name\":\"ask\",\"description\":\"Asks.\","
                                + "\"inputSchema\":{\"type\":\"object\"}}]}");
                        case "tools/call" -> {
                            var params = (JsonObject) Objects.requireNonNull(r.params());
                            calls.add(params);
                            var responses = params.get("inputResponses");
                            yield responses == null
                                    ? rpc(r.id(), "{\"resultType\":\"input_required\",\"requestState\":\"st/1\","
                                            + "\"inputRequests\":{\"email\":" + EMAIL_FORM + "}}")
                                    : rpc(r.id(), "{\"content\":[{\"type\":\"text\",\"text\":"
                                            + new JsonPrimitive(responses.toString()) + "}]}");
                        }
                        default -> rpc(r.id(), "{}");
                    };
                }
            });
            http.start();
            var cfg = new JsonObject();
            cfg.addProperty("url", http.url("/mcp").toString());
            var row = Tx.run(() -> {
                var srv = new McpServer();
                srv.name = name;
                srv.enabled = true;
                srv.transport = McpServer.Transport.HTTP;
                srv.configJson = cfg.toString();
                srv.save();
                var on = McpGrants.newRow(Agent.findById(agent.id), McpServer.toolName(name, ""));
                on.enabled = true;
                on.save();
                return srv;
            });
            ToolRegistry.clearDisabledToolsCache();
            McpConnectionManager.connect(row);
            await(() -> McpConnectionManager.status(name) == McpServer.Status.CONNECTED, "connected to " + name);
            check.run(name, calls);
        } finally {
            McpConnectionManager.stop(name);
            CircuitBreakers.remove("mcp:" + name);
        }
    }

    private static MockResponse rpc(Object id, String result) {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                .body("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}").build();
    }

    private static Responder json(String completion) {
        return (exchange, _) -> LlmReplyFixture.send(exchange, completion);
    }

    private static Responder status(int code, String message) {
        return (exchange, _) -> {
            var bytes = ("{\"error\":{\"message\":\"" + message + "\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        };
    }

    /** A reply streamed as {@code first}, then, once {@code heard} opens, as {@code rest} and its end. */
    private static Responder streamedInTwo(String first, String rest, CountDownLatch heard) {
        return (exchange, _) -> {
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

    private static byte[] contentChunk(String delta) {
        return ("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + delta + "\"}}]}\n\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static String reply(String content) {
        return completion(content, "stop");
    }

    private static String cutOff(String content) {
        return completion(content, "length");
    }

    private static String completion(String content, String finishReason) {
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", content);
        return completion(message, finishReason);
    }

    private static String toolCall(String id, String name, String arguments) {
        var function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("arguments", arguments);
        var call = new JsonObject();
        call.addProperty("id", id);
        call.addProperty("type", "function");
        call.add("function", function);
        var calls = new JsonArray();
        calls.add(call);
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", "");
        message.add("tool_calls", calls);
        return completion(message, "tool_calls");
    }

    private static String completion(JsonObject message, String finishReason) {
        var choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("message", message);
        choice.addProperty("finish_reason", finishReason);
        var choices = new JsonArray();
        choices.add(choice);
        var usage = new JsonObject();
        usage.addProperty("prompt_tokens", 120);
        usage.addProperty("completion_tokens", 4);
        usage.addProperty("total_tokens", 124);
        var completion = new JsonObject();
        completion.add("choices", choices);
        completion.add("usage", usage);
        return completion.toString();
    }
}
