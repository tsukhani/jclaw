import agents.AgentRunner;
import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionContext;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.Task;
import models.TaskRunMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.TaskExecutionHandler;
import services.Tx;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JF-1251: the rounds a fallback answers after the turn's own model failed them are recorded apart from the reply's
 * counts, as a {@code failover} part under the fallback's provider and model, with the bill that provider sent. A free
 * local model then records no cost of its own, and the fallback's bill is not lost.
 */
class FailoverUsageTest extends UnitTest {

    private static final String LOCAL_MODEL = "local-model";
    private static final String PAID_MODEL = "paid-model";
    private static final String TOOL_CALL = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"Let me check.",
            "tool_calls":[{"id":"call_1","type":"function","function":{"name":"datetime","arguments":"{\\"action\\":\\"now\\"}"}}]},
            "finish_reason":"tool_calls"}],
            "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""";
    private static final String LOCAL_ANSWER = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"Answered locally."},"finish_reason":"stop"}],
            "usage":{"prompt_tokens":120,"completion_tokens":7,"total_tokens":127}}""";
    private static final String BILLED_ANSWER = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"Answered by the paid model."},"finish_reason":"stop"}],
            "usage":{"prompt_tokens":200,"completion_tokens":9,"total_tokens":209,"cost":0.0123,
            "prompt_tokens_details":{"cached_tokens":50},"cost_details":{"upstream_inference_cost":0.0123}}}""";

    /**
     * What the local server answers: a tool call, then a 503 once the request carries the tool's result; a 503 to every
     * request; or a final reply to every request.
     */
    private enum Local { TOOL_CALL_THEN_503, ALWAYS_503, ANSWERS }

    private volatile Local local = Local.TOOL_CALL_THEN_503;
    private final AtomicInteger fallbackCalls = new AtomicInteger();
    private HttpServer localServer;
    private HttpServer paidServer;
    private String localProvider;
    private String paidProvider;

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.canonicalForTest();
        var suffix = UUID.randomUUID().toString().substring(0, 8);
        localProvider = "failover-local-" + suffix;
        paidProvider = "failover-paid-" + suffix;
        localServer = server(exchange -> {
            var toolResults = toolResults(exchange);
            switch (local) {
                case ANSWERS -> LlmReplyFixture.send(exchange, LOCAL_ANSWER);
                case ALWAYS_503 -> refuse(exchange);
                case TOOL_CALL_THEN_503 -> {
                    if (toolResults == 0) LlmReplyFixture.send(exchange, TOOL_CALL);
                    else refuse(exchange);
                }
            }
        });
        paidServer = server(exchange -> {
            toolResults(exchange);
            fallbackCalls.incrementAndGet();
            LlmReplyFixture.send(exchange, BILLED_ANSWER);
        });
        register(localProvider, localServer, """
                [{"id":"%s","name":"Local","contextWindow":100000,"maxTokens":4096,
                  "promptPrice":0,"completionPrice":0}]""".formatted(LOCAL_MODEL));
        register(paidProvider, paidServer, """
                [{"id":"%s","name":"Paid","contextWindow":100000,"maxTokens":4096,
                  "promptPrice":1.5,"completionPrice":6}]""".formatted(PAID_MODEL));
    }

    @AfterEach
    void tearDown() {
        try {
            for (var server : new HttpServer[] {localServer, paidServer}) {
                if (server != null) server.stop(0);
            }
            for (var name : new String[] {localProvider, paidProvider}) {
                for (var key : new String[] {".baseUrl", ".apiKey", ".models"}) {
                    ConfigService.delete("provider." + name + key);
                }
                CircuitBreakers.remove(LlmResilience.breakerName(name));
            }
            ProviderRegistry.refresh();
        } finally {
            ToolRegistryFixture.release();
        }
    }

    @Test
    void aStreamedRoundTheFallbackAnsweredIsRecordedApartUnderTheFallbacksProvider() throws Exception {
        var convo = seedConversation(paidProvider, PAID_MODEL);

        var outcome = streamAndAwait(convo, "What time is it?");

        assertEquals("complete: Answered by the paid model.", outcome);
        var usage = lastAssistantUsage(convo);
        assertRecordedAsLocal(usage, 100, 5, 1);
        assertEquals(billedPart(), usage.get("failover"), usage::toString);
    }

    @Test
    void aSyncRoundTheFallbackAnsweredIsRecordedApartUnderTheFallbacksProvider() throws Exception {
        var convo = seedConversation(paidProvider, PAID_MODEL);

        assertEquals("Answered by the paid model.", runSync(convo, "What time is it?"));

        var usage = lastAssistantUsage(convo);
        assertRecordedAsLocal(usage, 100, 5, 1);
        assertEquals(billedPart(), usage.get("failover"), usage::toString);
    }

    @Test
    void aTaskFireTheFallbackAnsweredWholeRecordsTheBillOnlyInItsFailoverPart() throws Exception {
        local = Local.ALWAYS_503;
        var taskId = seedTask(paidProvider, PAID_MODEL);

        fire(taskId);

        var usage = finalTaskReplyUsage(taskId);
        assertRecordedAsLocal(usage, 0, 0, 0);
        assertEquals("provider", usage.get("usageSource").getAsString(), usage::toString);
        assertFalse(usage.has("estimated"), usage::toString);
        assertEquals(billedPart(), usage.get("failover"), usage::toString);
    }

    @Test
    void aTurnOnALocalModelThatDidNotFailOverRecordsNoCostAndNoFailoverPart() throws Exception {
        local = Local.ANSWERS;
        var convo = seedConversation(paidProvider, PAID_MODEL);

        var outcome = streamAndAwait(convo, "Hello.");

        assertEquals("complete: Answered locally.", outcome);
        assertEquals(0, fallbackCalls.get());
        var usage = lastAssistantUsage(convo);
        assertRecordedAsLocal(usage, 120, 7, 1);
        assertFalse(usage.has("failover"), usage::toString);
    }

    @Test
    void aTurnOnAPaidModelKeepsItsBillAmongTheRepliesOwnCounts() throws Exception {
        var convo = seedConversationOn(paidProvider, PAID_MODEL, null, null);

        var outcome = streamAndAwait(convo, "Hello.");

        assertEquals("complete: Answered by the paid model.", outcome);
        var usage = lastAssistantUsage(convo);
        assertEquals(paidProvider, usage.get("modelProvider").getAsString(), usage::toString);
        assertEquals(PAID_MODEL, usage.get("modelId").getAsString(), usage::toString);
        assertEquals(200, usage.get("prompt").getAsInt(), usage::toString);
        assertEquals(0.0123, usage.get("costUsd").getAsDouble(), 0d, usage::toString);
        assertFalse(usage.has("failover"), usage::toString);
    }

    /** The reply's own counts: the local model's, with no bill and none of the fallback's metrics. */
    private void assertRecordedAsLocal(JsonObject usage, int prompt, int completion, int calls) {
        assertEquals(localProvider, usage.get("modelProvider").getAsString(), usage::toString);
        assertEquals(LOCAL_MODEL, usage.get("modelId").getAsString(), usage::toString);
        assertEquals(prompt, usage.get("prompt").getAsInt(), usage::toString);
        assertEquals(completion, usage.get("completion").getAsInt(), usage::toString);
        assertEquals(calls, usage.get("calls").getAsInt(), usage::toString);
        assertEquals(0.0, usage.get("promptPrice").getAsDouble(), 0d, usage::toString);
        assertFalse(usage.has("costUsd"), usage::toString);
        assertFalse(usage.has("providerMetrics"), usage::toString);
    }

    private JsonObject billedPart() {
        return JsonParser.parseString("""
                {"provider":"%s","model":"%s","calls":1,"prompt":200,"completion":9,"total":209,"reasoning":0,
                 "cached":50,"cacheCreation":0,"usageSource":"provider","costUsd":0.0123,
                 "providerMetrics":{"cost_details.upstream_inference_cost":0.0123},
                 "promptPrice":1.5,"completionPrice":6.0}"""
                .formatted(paidProvider, PAID_MODEL)).getAsJsonObject();
    }

    private Conversation seedConversation(String fallbackProvider, String fallbackModel) {
        return seedConversationOn(localProvider, LOCAL_MODEL, fallbackProvider, fallbackModel);
    }

    private static Conversation seedConversationOn(String provider, String model, String fallbackProvider,
                                                   String fallbackModel) {
        var peer = "failover-usage-" + UUID.randomUUID();
        return Tx.run(() -> {
            var agent = AgentService.create("failover-usage-" + UUID.randomUUID().toString().substring(0, 8), provider,
                    model, null, null, false);
            agent.fallbackProvider = fallbackProvider;
            agent.fallbackModelId = fallbackModel;
            agent.save();
            return ConversationService.create(agent, "web", peer);
        });
    }

    private long seedTask(String fallbackProvider, String fallbackModel) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "failover-task-" + UUID.randomUUID().toString().substring(0, 8);
            agent.modelProvider = localProvider;
            agent.modelId = LOCAL_MODEL;
            agent.fallbackProvider = fallbackProvider;
            agent.fallbackModelId = fallbackModel;
            agent.enabled = true;
            agent.save();
            var task = new Task();
            task.agent = agent;
            task.name = "Failover usage";
            task.description = "Report on yesterday.";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.PENDING;
            task.nextRunAt = Instant.now();
            task.createdAt = Instant.now();
            task.updatedAt = Instant.now();
            task.save();
            return task.id;
        });
    }

    /** The production fire body, as db-scheduler runs it, on a thread of its own so a fire that never ends fails. */
    private static void fire(long taskId) throws Exception {
        var instance = new TaskInstance<Void>(TaskExecutionHandler.TASK_NAME, Long.toString(taskId));
        var ctx = new ExecutionContext(null, new Execution(Instant.now(), instance), null, null);
        var error = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                TaskExecutionHandler.buildTask().execute(instance, ctx);
            } catch (Exception e) {
                error.set(e);
            }
        });
        assertTrue(thread.join(Duration.ofSeconds(60)), "the fire should finish within 60s");
        if (error.get() != null) throw error.get();
    }

    private static String streamAndAwait(Conversation convo, String text) throws InterruptedException {
        var outcome = new AtomicReference<String>();
        var terminated = new CountDownLatch(1);
        var cb = new AgentRunner.StreamingCallbacks(
                _ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                content -> end(outcome, terminated, "complete: " + content),
                e -> end(outcome, terminated, "error: " + e.getMessage()),
                () -> end(outcome, terminated, "cancel"));
        AgentRunner.runStreaming(convo.agent, convo.id, convo.channelType, convo.peerId, text,
                new AtomicBoolean(false), cb, null);
        assertTrue(terminated.await(60, TimeUnit.SECONDS), "the turn must reach a terminal callback");
        return outcome.get();
    }

    private static void end(AtomicReference<String> outcome, CountDownLatch terminated, String how) {
        outcome.compareAndSet(null, how);
        terminated.countDown();
    }

    /** {@link AgentRunner#run} on a thread of its own, so a turn that never ends fails the test. */
    private static String runSync(Conversation convo, String text) throws InterruptedException {
        var agentId = convo.agent.id;
        var convoId = convo.id;
        var reply = new AtomicReference<String>();
        var error = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var a = Tx.run(() -> AgentService.findById(agentId));
                var c = Tx.run(() -> ConversationService.findById(convoId));
                reply.set(AgentRunner.run(Objects.requireNonNull(a), Objects.requireNonNull(c), text).response());
            } catch (Throwable t) {
                error.set(t);
            }
        });
        assertTrue(thread.join(Duration.ofSeconds(60)), "the sync turn must finish");
        assertNull(error.get(), () -> "unexpected error: " + error.get());
        return reply.get();
    }

    private static JsonObject lastAssistantUsage(Conversation convo) {
        return Tx.run(() -> {
            Message assistant = Message.find("conversation.id = ?1 AND role = ?2 ORDER BY id DESC",
                    convo.id, MessageRole.ASSISTANT.value).first();
            assertNotNull(assistant, "the reply must be persisted");
            assertNotNull(assistant.usageJson, "the reply must carry its usage record");
            return JsonParser.parseString(assistant.usageJson).getAsJsonObject();
        });
    }

    private static JsonObject finalTaskReplyUsage(long taskId) {
        return Tx.run(() -> {
            TaskRunMessage reply = TaskRunMessage.find(
                    "taskRun.task.id = ?1 AND role = ?2 ORDER BY id DESC", taskId, MessageRole.ASSISTANT).first();
            assertNotNull(reply, "the run saved a final reply");
            assertNotNull(reply.usageJson, "the final reply must carry its usage record");
            return JsonParser.parseString(reply.usageJson).getAsJsonObject();
        });
    }

    private interface Responder {
        void respond(HttpExchange exchange) throws IOException;
    }

    private static HttpServer server(Responder responder) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try {
                responder.respond(exchange);
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private static void register(String name, HttpServer server, String modelsJson) {
        ConfigService.set("provider." + name + ".baseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
        ConfigService.set("provider." + name + ".models", modelsJson);
        // A refresh another thread is already running returns at once, before this one's keys are read.
        AwaitFixture.await().untilAsserted(() -> {
            ProviderRegistry.refresh();
            assertNotNull(ProviderRegistry.get(name), "test precondition: the stub provider must register");
        });
    }

    /** Reads the request, so the server can answer it, and counts the tool results it carries. */
    private static int toolResults(HttpExchange exchange) throws IOException {
        var request = JsonParser.parseString(
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        var count = 0;
        for (var m : request.getAsJsonArray("messages")) {
            if ("tool".equals(m.getAsJsonObject().get("role").getAsString())) count++;
        }
        return count;
    }

    /** A 503 before any delta, which a call fails over on while nothing has streamed. */
    private static void refuse(HttpExchange exchange) throws IOException {
        var body = "{\"error\":{\"message\":\"overloaded\"}}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(503, body.length);
        exchange.getResponseBody().write(body);
    }
}
