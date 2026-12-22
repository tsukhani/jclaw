import agents.AgentRunner;
import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionContext;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmProvider;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Message;
import models.Task;
import models.TaskRunMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.JClawFailureHandler;
import services.TaskExecutionHandler;
import services.Tx;
import utils.AppClock;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JF-1374: a task fire whose model call fails outright, its retries spent and any fallback failing too, ends FAILED
 * with the provider's error and goes to the task's retry policy, rather than COMPLETED with the chat's apology as its
 * answer. Nothing is delivered and no apology is saved as the fire's reply; a chat turn keeps the apology.
 */
class TaskFireCallFailureTest extends FunctionalTest {

    private static final String MODEL = "fire-model";
    private static final String PROMPT = "Report on yesterday.";
    private static final String FALLBACK_ANSWER = "Answered by the fallback.";
    private static final String APOLOGY =
            "I'm sorry, I encountered an error communicating with the AI provider. Please try again.";
    private static final Clock FIXED_NOW = Clock.fixed(Instant.parse("2026-12-22T03:00:00Z"), ZoneOffset.UTC);

    private volatile boolean fallbackAnswers;
    private HttpServer primaryServer;
    private HttpServer fallbackServer;
    private String primary;
    private String fallback;

    @BeforeEach
    void setUp() throws Exception {
        AuthFixture.seedAdminPassword("changeme");
        var suffix = UUID.randomUUID().toString().substring(0, 8);
        primary = "jf1374-primary-" + suffix;
        fallback = "jf1374-fallback-" + suffix;
        primaryServer = server(TaskFireCallFailureTest::refuse);
        fallbackServer = server(exchange -> {
            if (fallbackAnswers) LlmReplyFixture.send(exchange, answer(FALLBACK_ANSWER));
            else refuse(exchange);
        });
        register(primary, primaryServer);
        register(fallback, fallbackServer);
    }

    @AfterEach
    void tearDown() {
        for (var server : new HttpServer[] {primaryServer, fallbackServer}) {
            if (server != null) server.stop(0);
        }
        for (var name : new String[] {primary, fallback}) {
            for (var key : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + name + key);
            }
            CircuitBreakers.remove(LlmResilience.breakerName(name));
        }
        ProviderRegistry.refresh();
    }

    @Test
    void aFireWhoseEveryCallFailsEndsFailedWithTheProvidersErrorAndRetriesInThirtySeconds() throws Exception {
        var seeded = seed(false, 0);

        var fired = fire(seeded);

        assertInstanceOf(LlmProvider.LlmException.class, fired.thrown());
        assertEquals("All retries exhausted for " + primary, fired.thrown().getMessage());
        var events = new ArrayList<EventLogger.Captured>(fired.events());
        var decision = decide(seeded, fired.thrown(), events);
        assertEquals(new JClawFailureHandler.Decision.Reschedule(FIXED_NOW.instant().plusSeconds(30), 1), decision);
        login();
        assertRunFailed(seeded, "All retries exhausted for " + primary);
        var task = task(seeded);
        assertEquals(1, task.get("retryCount").getAsInt(), task::toString);
        assertEquals("All retries exhausted for " + primary, task.get("lastError").getAsString(), task::toString);
        assertEquals(FIXED_NOW.instant().plusSeconds(30).toString(), task.get("nextRunAt").getAsString(),
                task::toString);
        assertEquals("PENDING", task.get("status").getAsString(), task::toString);
        assertNothingCompletedOrDelivered(seeded, events);
        assertEquals(List.of(), categories(events, "TASK_FAILED"));
    }

    @Test
    void aFireWhoseFallbackFailsTooEndsFailedWithTheFallbacksErrorCarryingThePrimarys() throws Exception {
        var seeded = seed(true, 0);

        var fired = fire(seeded);

        assertEquals("All retries exhausted for " + fallback, fired.thrown().getMessage());
        assertEquals(List.of("All retries exhausted for " + primary),
                Arrays.stream(fired.thrown().getSuppressed()).map(Throwable::getMessage).toList());
        var events = new ArrayList<EventLogger.Captured>(fired.events());
        assertEquals(new JClawFailureHandler.Decision.Reschedule(FIXED_NOW.instant().plusSeconds(30), 1),
                decide(seeded, fired.thrown(), events));
        login();
        assertRunFailed(seeded, "All retries exhausted for " + fallback);
        var task = task(seeded);
        assertEquals(1, task.get("retryCount").getAsInt(), task::toString);
        assertEquals("All retries exhausted for " + fallback, task.get("lastError").getAsString(), task::toString);
        assertEquals(FIXED_NOW.instant().plusSeconds(30).toString(), task.get("nextRunAt").getAsString(),
                task::toString);
        assertEquals("PENDING", task.get("status").getAsString(), task::toString);
        assertNothingCompletedOrDelivered(seeded, events);
    }

    @Test
    void aFireWhoseRetriesAreSpentFailsTheTaskAndLogsTaskFailedOnce() throws Exception {
        var seeded = seed(false, 3);

        var fired = fire(seeded);

        var events = new ArrayList<EventLogger.Captured>(fired.events());
        assertEquals(new JClawFailureHandler.Decision.Fail("retries exhausted"),
                decide(seeded, fired.thrown(), events));
        login();
        assertRunFailed(seeded, "All retries exhausted for " + primary);
        var task = task(seeded);
        assertEquals("FAILED", task.get("status").getAsString(), task::toString);
        assertEquals(3, task.get("retryCount").getAsInt(), task::toString);
        assertEquals("All retries exhausted for " + primary, task.get("lastError").getAsString(), task::toString);
        assertEquals(List.of("TASK_FAILED"), categories(events, "TASK_FAILED"));
        assertNothingCompletedOrDelivered(seeded, events);
    }

    @Test
    void aFireTheFallbackAnsweredCompletesAndDeliversItsAnswer() throws Exception {
        fallbackAnswers = true;
        var seeded = seed(true, 0);

        var fired = fire(seeded);

        assertNull(fired.thrown(), () -> "the fire threw " + fired.thrown());
        login();
        var run = onlyRun(seeded);
        assertEquals("COMPLETED", run.get("status").getAsString(), run::toString);
        assertEquals(FALLBACK_ANSWER, run.get("outputSummary").getAsString(), run::toString);
        assertEquals("DELIVERED", run.get("deliveryStatus").getAsString(), run::toString);
        assertEquals(List.of("subagent_send: " + FALLBACK_ANSWER), delivered(seeded));
        assertEquals(List.of("user: " + PROMPT, "assistant: " + FALLBACK_ANSWER), transcript(seeded));
        assertEquals(1, fired.events().stream().filter(e -> "TASK_COMPLETED".equals(e.category())).count());
    }

    @Test
    void aChatTurnWhoseEveryCallFailsRepliesWithTheApology() throws Exception {
        var seeded = seed(false, 0);
        var reply = new AtomicReference<String>();
        var error = new AtomicReference<Throwable>();

        var thread = Thread.ofVirtual().start(() -> {
            try {
                var agent = Tx.run(() -> AgentService.findById(seeded.agentId()));
                var convo = Tx.run(() -> ConversationService.findById(seeded.conversationId()));
                reply.set(AgentRunner.run(Objects.requireNonNull(agent), Objects.requireNonNull(convo), "Hello?")
                        .response());
            } catch (Throwable t) {
                error.set(t);
            }
        });

        assertTrue(thread.join(Duration.ofSeconds(60)), "the sync turn must finish");
        assertNull(error.get(), () -> "unexpected error: " + error.get());
        assertEquals(APOLOGY, reply.get());
        assertEquals(List.of("user: Hello?", "assistant: " + APOLOGY), chat(seeded));
    }

    // === Seeding and firing ===

    private record Seeded(long agentId, String agentName, long conversationId, long taskId) {}

    private record Fired(Throwable thrown, List<EventLogger.Captured> events) {}

    /** An agent on the refusing primary, its web conversation, and a one-shot task delivering there. */
    private Seeded seed(boolean withFallback, int retryCount) {
        var name = "jf1374-" + UUID.randomUUID().toString().substring(0, 8);
        return Tx.run(() -> {
            var agent = AgentService.create(name, primary, MODEL, null, null, false);
            if (withFallback) {
                agent.fallbackProvider = fallback;
                agent.fallbackModelId = MODEL;
                agent.save();
            }
            var convo = ConversationService.create(agent, "web", "jf1374-" + UUID.randomUUID());
            var task = new Task();
            task.agent = agent;
            task.name = "Morning report " + name;
            task.description = PROMPT;
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.PENDING;
            task.maxRetries = 3;
            task.retryCount = retryCount;
            task.delivery = "web:" + convo.id;
            task.nextRunAt = Instant.now();
            task.createdAt = Instant.now();
            task.updatedAt = Instant.now();
            task.save();
            return new Seeded(agent.id, agent.name, convo.id, task.id);
        });
    }

    /** The production fire body, as db-scheduler runs it, on a thread of its own; returns what it threw. */
    private static Fired fire(Seeded seeded) throws InterruptedException {
        var instance = new TaskInstance<Void>(TaskExecutionHandler.TASK_NAME, Long.toString(seeded.taskId()));
        var ctx = new ExecutionContext(null, new Execution(Instant.now(), instance), null, null);
        var thrown = new AtomicReference<Throwable>();
        var joined = new AtomicReference<Boolean>();
        var events = EventLogger.captureMatchingForTest(e -> seeded.agentName().equals(e.agentId()), _ -> {
            var thread = Thread.ofVirtual().start(() -> {
                try {
                    TaskExecutionHandler.buildTask().execute(instance, ctx);
                } catch (Exception e) {
                    thrown.set(e);
                }
            });
            try {
                joined.set(thread.join(Duration.ofSeconds(60)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                joined.set(false);
            }
        });
        assertEquals(Boolean.TRUE, joined.get(), "the fire should finish within 60s");
        return new Fired(thrown.get(), events);
    }

    /** What db-scheduler's failure handler decides for the thrown fire, at {@link #FIXED_NOW}. */
    private static JClawFailureHandler.Decision decide(Seeded seeded, Throwable thrown,
                                                       List<EventLogger.Captured> events) {
        assertNotNull(thrown, "the failed fire must throw, so the failure handler runs");
        var decision = new AtomicReference<JClawFailureHandler.Decision>();
        events.addAll(EventLogger.captureForTest(() -> decision.set(
                AppClock.callWith(FIXED_NOW, () -> JClawFailureHandler.decide(seeded.taskId(), thrown, null)))));
        return decision.get();
    }

    // === What the operator sees ===

    private void assertRunFailed(Seeded seeded, String error) {
        var run = onlyRun(seeded);
        assertEquals("FAILED", run.get("status").getAsString(), run::toString);
        assertEquals(error, run.get("error").getAsString(), run::toString);
        assertTrue(run.get("outputSummary").isJsonNull(), run::toString);
        assertTrue(run.get("deliveryStatus").isJsonNull(), run::toString);
    }

    /** No TASK_COMPLETED or delivery, nothing in the delivery conversation, and no apology saved as the reply. */
    private static void assertNothingCompletedOrDelivered(Seeded seeded, List<EventLogger.Captured> events) {
        var categories = events.stream().map(EventLogger.Captured::category).toList();
        assertFalse(categories.contains("TASK_COMPLETED"), categories::toString);
        assertFalse(categories.contains("TASK_DELIVERED"), categories::toString);
        assertEquals(List.of(), delivered(seeded));
        assertEquals(List.of("user: " + PROMPT), transcript(seeded));
    }

    private JsonObject onlyRun(Seeded seeded) {
        var runs = JsonParser.parseString(getContent(GET("/api/tasks/" + seeded.taskId() + "/runs"))).getAsJsonArray();
        assertEquals(1, runs.size(), runs::toString);
        return runs.get(0).getAsJsonObject();
    }

    private JsonObject task(Seeded seeded) {
        return JsonParser.parseString(getContent(GET("/api/tasks/" + seeded.taskId()))).getAsJsonObject();
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    private static List<String> categories(List<EventLogger.Captured> events, String category) {
        return events.stream().map(EventLogger.Captured::category).filter(category::equals).toList();
    }

    private static List<String> transcript(Seeded seeded) {
        return Tx.run(() -> {
            var rows = new ArrayList<String>();
            for (var row : TaskRunMessage.find("taskRun.task.id = ?1 ORDER BY turnIndex ASC", seeded.taskId())
                    .fetch()) {
                var message = (TaskRunMessage) row;
                rows.add(message.role + ": " + message.content);
            }
            return rows;
        });
    }

    /** What a fire delivered into the task's web conversation. */
    private static List<String> delivered(Seeded seeded) {
        return Tx.run(() -> {
            var rows = new ArrayList<String>();
            for (var row : Message.find("conversation.id = ?1 AND messageKind = ?2 ORDER BY id ASC",
                    seeded.conversationId(), "subagent_send").fetch()) {
                var message = (Message) row;
                rows.add(message.messageKind + ": " + message.content);
            }
            return rows;
        });
    }

    private static List<String> chat(Seeded seeded) {
        return Tx.run(() -> {
            var rows = new ArrayList<String>();
            for (var row : Message.find("conversation.id = ?1 ORDER BY id ASC", seeded.conversationId()).fetch()) {
                var message = (Message) row;
                rows.add(message.role + ": " + message.content);
            }
            return rows;
        });
    }

    // === Stub providers ===

    private interface Responder {
        void respond(HttpExchange exchange) throws IOException;
    }

    private static HttpServer server(Responder responder) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                responder.respond(exchange);
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private static void register(String name, HttpServer server) {
        ConfigService.set("provider." + name + ".baseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
        ConfigService.set("provider." + name + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"Fire\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        // A refresh another thread is already running returns at once, before this one's keys are read.
        AwaitFixture.await().untilAsserted(() -> {
            ProviderRegistry.refresh();
            assertNotNull(ProviderRegistry.get(name), "test precondition: the stub provider must register");
        });
    }

    /** A 503 before any delta: retried, then failed over on, as an overloaded provider answers. */
    private static void refuse(HttpExchange exchange) throws IOException {
        var body = "{\"error\":{\"message\":\"overloaded\"}}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(503, body.length);
        exchange.getResponseBody().write(body);
    }

    private static String answer(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}""".formatted(content);
    }
}
