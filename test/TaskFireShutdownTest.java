import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionContext;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import jobs.DbSchedulerBootstrapJob;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Message;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.TaskExecutionHandler;
import services.TaskExecutor;
import services.Tx;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A task fire whose model call fails while JClaw stops (JF-355, JF-1374): the run and its task stay RUNNING and
 * unwritten, since H2's exit hook may already have closed the database, and the fire is not retried. The next start's
 * {@code BootConsistencyCheck} closes them, which {@code BootConsistencyCheckTest} covers. A reply already in hand is
 * kept, though the stop has canceled the fire (JF-46).
 *
 * <p>The stop begins as the provider receives the call, through {@link EventLogger#markShuttingDown}, which
 * {@code ShutdownJob} calls first. That latch is process-global, so every test puts it back with
 * {@link EventLogger#clear} before reading anything.
 */
class TaskFireShutdownTest extends FunctionalTest {

    private static final String MODEL = "fire-model";
    private static final String REJECTION = "{\"error\":{\"message\":\"bad request\"}}";
    private static final Instant NEXT_RUN = Instant.parse("2026-12-24T03:00:00Z");

    private HttpServer server;
    private String provider;
    /** The provider's answer to the call; null to reject it. */
    private volatile String answer;
    /** The task whose fire the stop cancels, as {@code DbSchedulerBootstrapJob.shutdownGracefully} does; null for none. */
    private volatile Long canceledTask;

    @BeforeEach
    void setUp() throws IOException {
        AuthFixture.seedAdminPassword("changeme");
        provider = "jf1445-shutdown-" + UUID.randomUUID().toString().substring(0, 8);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                EventLogger.markShuttingDown();
                if (canceledTask != null) cancelFireAsAStopDoes(canceledTask);
                if (answer != null) {
                    LlmReplyFixture.send(exchange, answer);
                    return;
                }
                var body = REJECTION.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, body.length);
                exchange.getResponseBody().write(body);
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
        EventLogger.clear();
        if (server != null) server.stop(0);
        for (var key : new String[] {".baseUrl", ".apiKey", ".models"}) ConfigService.delete("provider." + provider + key);
        CircuitBreakers.remove(LlmResilience.breakerName(provider));
        ProviderRegistry.refresh();
    }

    @Test
    void aFireWhoseModelCallFailsWhileJClawStopsIsLeftRunningForTheNextStartAndNotRetried() {
        var seeded = seed();

        var fired = fire(seeded);

        assertNull(fired.thrown(), () -> "the failure handler, which would retry or fail it, must not run: "
                + fired.thrown());
        var runId = Tx.run(() -> ((TaskRun) TaskRun.find("task.id = ?1", seeded.taskId()).first()).id);
        assertEquals(List.of("TaskExecutor.runTask: task run " + runId + " cut off by JClaw stopping "
                        + "(llm.LlmProvider$LlmException$ClientError: HTTP 400: " + REJECTION
                        + "); the next start closes it, not run again"),
                fired.events().stream().map(EventLogger.Captured::message)
                        .filter(m -> m.startsWith("TaskExecutor.runTask")).toList());
        var categories = fired.events().stream().map(EventLogger.Captured::category).toList();
        assertEquals(List.of("TASK_STARTED"), categories.stream().filter(c -> c.startsWith("TASK_")).toList(),
                categories::toString);
        login();
        var runs = JsonParser.parseString(getContent(GET("/api/tasks/" + seeded.taskId() + "/runs"))).getAsJsonArray();
        assertEquals(1, runs.size(), runs::toString);
        var run = runs.get(0).getAsJsonObject();
        assertEquals("RUNNING", run.get("status").getAsString(), run::toString);
        assertTrue(run.get("error").isJsonNull(), run::toString);
        assertTrue(run.get("outputSummary").isJsonNull(), run::toString);
        assertTrue(run.get("deliveryStatus").isJsonNull(), run::toString);
        var task = task(seeded);
        assertEquals("RUNNING", task.get("status").getAsString(), task::toString);
        assertEquals(0, task.get("retryCount").getAsInt(), task::toString);
        assertTrue(task.get("lastError").isJsonNull(), task::toString);
        assertEquals(NEXT_RUN.toString(), task.get("nextRunAt").getAsString(), task::toString);
        assertEquals(List.of(), delivered(seeded));
    }

    @Test
    void aFireThatCannotReadWhetherItsRunIsThereWhileJClawStopsIsLeftRunningForTheNextStart() {
        var seeded = seed();

        var fired = fire(seeded, () -> {
            EventLogger.markShuttingDown();
            JPA.em().createNativeQuery("SELECT * FROM task_run_unreadable_in_test").getResultList();
        });

        assertNull(fired.thrown(), () -> "the failure handler, which would retry or fail it, must not run: "
                + fired.thrown());
        var runId = Tx.run(() -> ((TaskRun) TaskRun.find("task.id = ?1", seeded.taskId()).first()).id);
        var logged = fired.events().stream().map(EventLogger.Captured::message).toList();
        assertEquals(1, logged.size(), logged::toString);
        assertTrue(logged.getFirst().startsWith("TaskExecutor.runTask: task run " + runId + " cut off by JClaw stopping ("),
                logged::toString);
        assertTrue(logged.getFirst().endsWith("); the next start closes it, not run again"), logged::toString);
        assertEquals(List.of("RUNNING", "RUNNING"), Tx.run(() -> {
            TaskRun run = TaskRun.findById(runId);
            return List.of(run.status.name(), run.task.status.name());
        }));
    }

    @Test
    void aReplyInHandWhenAStopCancelsTheFireIsKeptAndDelivered() {
        var seeded = seed();
        canceledTask = seeded.taskId();
        answer = """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"The report."},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":5}}""";

        var fired = fire(seeded);

        assertNull(fired.thrown(), () -> "the fire threw " + fired.thrown());
        assertEquals(List.of("TASK_STARTED", "TASK_COMPLETED", "TASK_DELIVERED"),
                fired.events().stream().map(EventLogger.Captured::category).filter(c -> c.startsWith("TASK_")).toList());
        assertEquals(List.of("COMPLETED", "The report.", "COMPLETED"), Tx.run(() -> {
            TaskRun run = TaskRun.find("task.id = ?1", seeded.taskId()).first();
            return List.of(run.status.name(), run.outputSummary, run.task.status.name());
        }));
        assertEquals(List.of("subagent_send: The report."), delivered(seeded));
    }

    private static void cancelFireAsAStopDoes(Long taskId) {
        var runId = Tx.run(() -> ((TaskRun) TaskRun.find("task.id = ?1", taskId).first()).id);
        assertEquals(1, DbSchedulerBootstrapJob.cancelInFlightRuns(Set.of(runId)));
    }

    private record Seeded(String agentName, long conversationId, long taskId) {}

    private record Fired(Throwable thrown, List<EventLogger.Captured> events) {}

    /** An agent on the stub provider, its web conversation, and a one-shot task delivering there. */
    private Seeded seed() {
        var name = "jf1445-" + UUID.randomUUID().toString().substring(0, 8);
        return Tx.run(() -> {
            var agent = AgentService.create(name, provider, MODEL, null, null, false);
            var convo = ConversationService.create(agent, "web", "jf1445-" + UUID.randomUUID());
            var task = new Task();
            task.agent = agent;
            task.name = "Morning report " + name;
            task.description = "Report on yesterday.";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.PENDING;
            task.maxRetries = 3;
            task.delivery = "web:" + convo.id;
            task.nextRunAt = NEXT_RUN;
            task.createdAt = Instant.now();
            task.updatedAt = Instant.now();
            task.save();
            return new Seeded(agent.name, convo.id, task.id);
        });
    }

    /**
     * The production fire body, as db-scheduler runs it, on a thread of its own: what it threw and what it logged.
     * The shutdown latch is put back once it returns.
     */
    private static Fired fire(Seeded seeded) {
        return fire(seeded, () -> {});
    }

    /** {@link #fire(Seeded)} with {@code beforeRead} run ahead of its read of whether its run is still there. */
    private static Fired fire(Seeded seeded, Runnable beforeRead) {
        var instance = new TaskInstance<Void>(TaskExecutionHandler.TASK_NAME, Long.toString(seeded.taskId()));
        var ctx = new ExecutionContext(null, new Execution(Instant.now(), instance), null, null);
        var thrown = new AtomicReference<Throwable>();
        var joined = new AtomicReference<Boolean>();
        var events = EventLogger.captureMatchingForTest(e -> seeded.agentName().equals(e.agentId()), _ -> {
            var thread = Thread.ofVirtual().start(() -> {
                try {
                    TaskExecutor.callWithRunCheckHooksForTest(() -> {}, beforeRead,
                            () -> TaskExecutionHandler.buildTask().execute(instance, ctx));
                } catch (Exception e) {
                    thrown.set(e);
                }
            });
            try {
                joined.set(thread.join(Duration.ofSeconds(60)));
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                joined.set(false);
            } finally {
                EventLogger.clear();
            }
        });
        assertEquals(Boolean.TRUE, joined.get(), "the fire should finish within 60s");
        return new Fired(thrown.get(), events);
    }

    private JsonObject task(Seeded seeded) {
        return JsonParser.parseString(getContent(GET("/api/tasks/" + seeded.taskId()))).getAsJsonObject();
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    /** What a fire delivered into the task's web conversation. */
    private static List<String> delivered(Seeded seeded) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 AND messageKind = ?2 ORDER BY id ASC",
                    seeded.conversationId(), "subagent_send").fetch();
            return rows.stream().map(m -> m.messageKind + ": " + m.content).toList();
        });
    }
}
