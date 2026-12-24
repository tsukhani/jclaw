import agents.AgentRunner;
import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionContext;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A model call answered 200 with no choices ends a task fire FAILED with that error, retried on the backoff, rather
 * than COMPLETED with "No response received…" delivered as its answer; once a tool ran in the fire it is not retried.
 * A chat turn still replies with that text.
 */
class TaskFireNoChoicesTest extends FunctionalTest {

    private static final String MODEL = "fire-model";
    private static final String PROMPT = "Report on yesterday.";
    private static final String NO_RESPONSE = "No response received from the AI provider.";
    private static final String ERROR = "The AI provider answered with no choices";
    private static final String NO_CHOICES = """
            {"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":0,"total_tokens":100}}""";
    private static final String TOOL_CALL = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"Let me check.",
            "tool_calls":[{"id":"call_1","type":"function","function":{"name":"datetime","arguments":"{\\"action\\":\\"now\\"}"}}]},
            "finish_reason":"tool_calls"}],
            "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""";
    private static final Clock FIXED_NOW = Clock.fixed(Instant.parse("2026-12-24T03:00:00Z"), ZoneOffset.UTC);

    /** Whether the provider calls a tool before its empty answers. */
    private volatile boolean callsAToolFirst;
    private HttpServer server;
    private String provider;

    @BeforeEach
    void setUp() throws Exception {
        AuthFixture.seedAdminPassword("changeme");
        provider = "jf1446-empty-" + UUID.randomUUID().toString().substring(0, 8);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try {
                var request = JsonParser.parseString(
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                var toolResults = 0;
                for (var m : request.getAsJsonArray("messages")) {
                    if ("tool".equals(m.getAsJsonObject().get("role").getAsString())) toolResults++;
                }
                LlmReplyFixture.send(exchange, callsAToolFirst && toolResults == 0 ? TOOL_CALL : NO_CHOICES);
            } finally {
                exchange.close();
            }
        });
        server.start();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"Fire\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        // A refresh another thread is already running returns at once, before this one's keys are read.
        AwaitFixture.await().untilAsserted(() -> {
            ProviderRegistry.refresh();
            assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        });
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
        for (var key : new String[] {".baseUrl", ".apiKey", ".models"}) {
            ConfigService.delete("provider." + provider + key);
        }
        CircuitBreakers.remove(LlmResilience.breakerName(provider));
        ProviderRegistry.refresh();
    }

    @Test
    void aFireAnsweredWithNoChoicesEndsFailedAndRetriesInThirtySeconds() {
        var seeded = seed();

        var fired = fire(seeded);

        assertInstanceOf(LlmProvider.LlmException.class, fired.thrown());
        assertEquals(ERROR, fired.thrown().getMessage());
        var events = new ArrayList<EventLogger.Captured>(fired.events());
        assertEquals(new JClawFailureHandler.Decision.Reschedule(FIXED_NOW.instant().plusSeconds(30), 1),
                decide(seeded, fired.thrown(), events));
        login();
        assertRunFailed(seeded, ERROR);
        var task = task(seeded);
        assertEquals("PENDING", task.get("status").getAsString(), task::toString);
        assertEquals(1, task.get("retryCount").getAsInt(), task::toString);
        assertEquals(ERROR, task.get("lastError").getAsString(), task::toString);
        assertEquals(FIXED_NOW.instant().plusSeconds(30).toString(), task.get("nextRunAt").getAsString(),
                task::toString);
        assertNeitherCompletedNorDelivered(seeded, events);
        assertEquals(List.of("user: " + PROMPT, "assistant: " + NO_RESPONSE), transcript(seeded));
    }

    @Test
    void aFireAnsweredWithNoChoicesAfterAToolRanFailsForGood() throws Exception {
        callsAToolFirst = true;
        var seeded = seed();

        var fired = new Fired[1];
        ToolRegistryFixture.withCanonicalTools(() -> fired[0] = fire(seeded));

        var error = ERROR + " (not retried: a tool already ran in this fire)";
        assertEquals(error, fired[0].thrown().getMessage());
        var events = new ArrayList<EventLogger.Captured>(fired[0].events());
        assertEquals(new JClawFailureHandler.Decision.Fail("permanent error"), decide(seeded, fired[0].thrown(), events));
        login();
        assertRunFailed(seeded, error);
        var task = task(seeded);
        assertEquals("FAILED", task.get("status").getAsString(), task::toString);
        assertEquals(0, task.get("retryCount").getAsInt(), task::toString);
        assertEquals(error, task.get("lastError").getAsString(), task::toString);
        assertNeitherCompletedNorDelivered(seeded, events);
        var transcript = transcript(seeded);
        assertEquals(List.of("user", "assistant", "tool", "assistant"),
                transcript.stream().map(row -> row.substring(0, row.indexOf(':'))).toList(), transcript::toString);
        assertEquals("assistant: " + NO_RESPONSE, transcript.getLast());
    }

    @Test
    void aChatTurnAnsweredWithNoChoicesRepliesThatNoResponseCame() throws Exception {
        var seeded = seed();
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
        assertEquals(NO_RESPONSE, reply.get());
        assertEquals(List.of("user: Hello?", "assistant: " + NO_RESPONSE), chat(seeded));
    }

    // === Seeding and firing ===

    private record Seeded(long agentId, String agentName, long conversationId, long taskId) {}

    private record Fired(Throwable thrown, List<EventLogger.Captured> events) {}

    /** An agent on the stub provider, its web conversation, and a one-shot task delivering there. */
    private Seeded seed() {
        var name = "jf1446-" + UUID.randomUUID().toString().substring(0, 8);
        return Tx.run(() -> {
            var agent = AgentService.create(name, provider, MODEL, null, null, false);
            var convo = ConversationService.create(agent, "web", "jf1446-" + UUID.randomUUID());
            var task = new Task();
            task.agent = agent;
            task.name = "Morning report " + name;
            task.description = PROMPT;
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.PENDING;
            task.maxRetries = 3;
            task.delivery = "web:" + convo.id;
            task.nextRunAt = Instant.now();
            task.createdAt = Instant.now();
            task.updatedAt = Instant.now();
            task.save();
            return new Seeded(agent.id, agent.name, convo.id, task.id);
        });
    }

    /** The production fire body, as db-scheduler runs it, on a thread of its own; returns what it threw. */
    private static Fired fire(Seeded seeded) {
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
            } catch (InterruptedException _) {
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
        var runs = JsonParser.parseString(getContent(GET("/api/tasks/" + seeded.taskId() + "/runs"))).getAsJsonArray();
        assertEquals(1, runs.size(), runs::toString);
        var run = runs.get(0).getAsJsonObject();
        assertEquals("FAILED", run.get("status").getAsString(), run::toString);
        assertEquals(error, run.get("error").getAsString(), run::toString);
        assertTrue(run.get("outputSummary").isJsonNull(), run::toString);
        assertTrue(run.get("deliveryStatus").isJsonNull(), run::toString);
    }

    /** No TASK_COMPLETED or delivery logged, and nothing in the delivery conversation. */
    private static void assertNeitherCompletedNorDelivered(Seeded seeded, List<EventLogger.Captured> events) {
        var categories = events.stream().map(EventLogger.Captured::category).toList();
        assertFalse(categories.contains("TASK_COMPLETED"), categories::toString);
        assertFalse(categories.contains("TASK_DELIVERED"), categories::toString);
        var delivered = Tx.run(() -> Message.count("conversation.id = ?1 AND messageKind = ?2",
                seeded.conversationId(), "subagent_send"));
        assertEquals(0L, delivered);
    }

    private JsonObject task(Seeded seeded) {
        return JsonParser.parseString(getContent(GET("/api/tasks/" + seeded.taskId()))).getAsJsonObject();
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}"));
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
}
