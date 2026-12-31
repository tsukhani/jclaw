import agents.AgentRunner;
import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionContext;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmProvider;
import llm.LlmResilience;
import llm.ProviderRegistry;
import llm.routing.ModelRouter;
import llm.routing.RouterPolicy;
import llm.routing.TaskClass;
import models.Message;
import models.MessageRole;
import models.Task;
import models.TaskRun;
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
import services.OperatorAlerts;
import services.TaskExecutionHandler;
import services.TaskRunRegistry;
import services.Tx;
import utils.AppClock;
import utils.CircuitBreaker;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A task fire whose model call fails outright, its retries spent and any fallback failing too, ends FAILED with the
 * provider's error and goes to the task's retry policy, rather than COMPLETED with the chat's apology as its answer.
 * Nothing is delivered. The apology is still the run's last row, carrying the usage of any round billed before the
 * failure, and a chat turn keeps it as its reply. A fire that already ran a tool is not retried, and a cancel that
 * lands during the failing call still ends the run CANCELLED. A fire that every provider's open breaker refused retries
 * no earlier than one of those breakers admits calls again.
 */
class TaskFireCallFailureTest extends FunctionalTest {

    private static final String MODEL = "fire-model";
    private static final String PROMPT = "Report on yesterday.";
    private static final String FALLBACK_ANSWER = "Answered by the fallback.";
    private static final String APOLOGY =
            "I'm sorry, I encountered an error communicating with the AI provider. Please try again.";
    private static final String TOOL_CALL = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"Let me check.",
            "tool_calls":[{"id":"call_1","type":"function","function":{"name":"datetime","arguments":"{\\"action\\":\\"now\\"}"}}]},
            "finish_reason":"tool_calls"}],
            "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""";
    private static final String REJECTION = "{\"error\":{\"message\":\"bad request\"}}";
    private static final Clock FIXED_NOW = Clock.fixed(Instant.parse("2026-12-22T03:00:00Z"), ZoneOffset.UTC);

    /** How the primary answers: a 503 to every call, a tool call and then 503s, a 400 to every call, or no text. */
    private enum Primary { REFUSES, CALLS_A_TOOL_THEN_REFUSES, REJECTS, SAYS_NOTHING }

    private volatile Primary primaryMode = Primary.REFUSES;
    private volatile boolean fallbackAnswers;
    private volatile boolean fallbackRejects;
    /** A task whose running fire the primary cancels as it refuses the call, as an operator or a deadline would. */
    private volatile Long cancelFireOfTask;
    private final AtomicBoolean cancelReachedAFire = new AtomicBoolean();
    private final AtomicInteger primaryCalls = new AtomicInteger();
    private final AtomicInteger fallbackCalls = new AtomicInteger();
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
        primaryServer = server((exchange, toolResults) -> {
            primaryCalls.incrementAndGet();
            if (cancelFireOfTask != null) cancelReachedAFire.compareAndSet(false, cancelRunningFire(cancelFireOfTask));
            switch (primaryMode) {
                case REJECTS -> reply(exchange, 400, REJECTION);
                case CALLS_A_TOOL_THEN_REFUSES -> {
                    if (toolResults == 0) LlmReplyFixture.send(exchange, TOOL_CALL);
                    else refuse(exchange);
                }
                case REFUSES -> refuse(exchange);
                case SAYS_NOTHING -> LlmReplyFixture.send(exchange, answer("").replace("\"stop\"", "\"length\""));
            }
        });
        fallbackServer = server((exchange, _) -> {
            fallbackCalls.incrementAndGet();
            if (fallbackAnswers) LlmReplyFixture.send(exchange, answer(FALLBACK_ANSWER));
            else if (fallbackRejects) reply(exchange, 400, REJECTION);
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
        for (var taskClass : TaskClass.values()) ConfigService.delete(RouterPolicy.modelsKey(taskClass));
        ProviderRegistry.refresh();
    }

    @Test
    void aFireWhoseEveryCallFailsEndsFailedWithTheProvidersErrorAndRetriesInThirtySeconds() {
        var seeded = seed(false, 0, Task.Type.IMMEDIATE);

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
        assertNeitherCompletedNorDelivered(seeded, events);
        assertEndsWithAnUnbilledApology(seeded);
        assertEquals(List.of(), categories(events, "TASK_FAILED"));
    }

    @Test
    void aFireWhoseFallbackFailsTooEndsFailedWithTheFallbacksErrorCarryingThePrimarys() {
        var seeded = seed(true, 0, Task.Type.IMMEDIATE);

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
        assertNeitherCompletedNorDelivered(seeded, events);
        assertEndsWithAnUnbilledApology(seeded);
    }

    @Test
    void aRoutedFireRetriesWhenItsFirstModelFailedInPassingThoughTheNextRejectedTheRequest() {
        fallbackRejects = true;
        var seeded = seedRouted();

        var fired = fire(seeded);

        assertEquals("HTTP 400: " + REJECTION, fired.thrown().getMessage());
        assertEquals(1, fallbackCalls.get());
        assertEquals(List.of("All retries exhausted for " + primary),
                Arrays.stream(fired.thrown().getSuppressed()).map(Throwable::getMessage).toList());
        assertEquals(new JClawFailureHandler.Decision.Reschedule(FIXED_NOW.instant().plusSeconds(30), 1),
                decide(seeded, fired.thrown(), new ArrayList<>(fired.events())));
    }

    @Test
    void aRoutedFireCancelledWhileItsNextModelsRequestIsBuiltEndsCancelledWithoutAskingIt() {
        primaryMode = Primary.SAYS_NOTHING;
        fallbackAnswers = true;
        var seeded = seedRouted();
        var removal = LlmProvider.Fallback.observeRequestBuildsForTest(next -> {
            if (next.provider().config().name().equals(fallback)) {
                cancelReachedAFire.set(cancelRunningFire(seeded.taskId()));
            }
        });

        Fired fired;
        try {
            fired = fire(seeded);
        } finally {
            removal.run();
        }

        assertTrue(cancelReachedAFire.get(), "test precondition: the cancel reached the running fire");
        assertNull(fired.thrown(), () -> "a cancelled fire must not reach the failure handler: " + fired.thrown());
        assertEquals(List.of(2, 0), List.of(primaryCalls.get(), fallbackCalls.get()));
        login();
        var run = onlyRun(seeded);
        assertEquals("CANCELLED", run.get("status").getAsString(), run::toString);
        assertNeitherCompletedNorDelivered(seeded, fired.events());
    }

    @Test
    void aFireThatFailsAfterAToolRanFailsForGoodAndKeepsTheBilledRoundsUsage() throws Exception {
        primaryMode = Primary.CALLS_A_TOOL_THEN_REFUSES;
        var seeded = seed(false, 0, Task.Type.IMMEDIATE);

        var fired = new Fired[1];
        ToolRegistryFixture.withCanonicalTools(() -> fired[0] = fire(seeded));

        var error = "All retries exhausted for " + primary + " (not retried: a tool already ran in this fire)";
        assertEquals(error, fired[0].thrown().getMessage());
        var events = new ArrayList<EventLogger.Captured>(fired[0].events());
        assertEquals(new JClawFailureHandler.Decision.Fail("permanent error"), decide(seeded, fired[0].thrown(), events));
        login();
        assertRunFailed(seeded, error);
        var task = task(seeded);
        assertEquals("FAILED", task.get("status").getAsString(), task::toString);
        assertEquals(0, task.get("retryCount").getAsInt(), task::toString);
        assertEquals(error, task.get("lastError").getAsString(), task::toString);
        assertEquals(List.of("TASK_FAILED"), categories(events, "TASK_FAILED"));
        assertNeitherCompletedNorDelivered(seeded, events);
        var transcript = transcript(seeded);
        assertEquals(List.of("user", "assistant", "tool", "assistant"),
                transcript.stream().map(row -> row.substring(0, row.indexOf(':'))).toList(), transcript::toString);
        assertEquals("assistant: " + APOLOGY, transcript.getLast());
        var usage = JsonParser.parseString(Objects.requireNonNull(finalReplyUsage(seeded))).getAsJsonObject();
        assertEquals(primary, usage.get("modelProvider").getAsString(), usage::toString);
        assertEquals(MODEL, usage.get("modelId").getAsString(), usage::toString);
        assertEquals(100, usage.get("prompt").getAsInt(), usage::toString);
        assertEquals(5, usage.get("completion").getAsInt(), usage::toString);
        assertEquals(105, usage.get("total").getAsInt(), usage::toString);
        assertEquals(1, usage.get("calls").getAsInt(), usage::toString);
        assertEquals("provider", usage.get("usageSource").getAsString(), usage::toString);
        var rows = costRows(seeded);
        assertEquals(1, rows.size(), rows::toString);
        var row = rows.get(0).getAsJsonObject();
        assertEquals("task", row.get("channelType").getAsString(), row::toString);
        assertEquals(usage, JsonParser.parseString(row.get("usageJson").getAsString()), row::toString);
    }

    @Test
    void aFireWhoseRetriesAreSpentFailsTheTaskAndLogsTaskFailedOnce() {
        var seeded = seed(false, 3, Task.Type.IMMEDIATE);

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
        assertNeitherCompletedNorDelivered(seeded, events);
        assertEndsWithAnUnbilledApology(seeded);
    }

    @Test
    void aRecurringFireWhoseRetriesAreSpentFailsItsOccurrenceAndWaitsForTheNextOne() {
        var seeded = seed(false, 3, Task.Type.CRON);

        var fired = fire(seeded);

        var events = new ArrayList<EventLogger.Captured>(fired.events());
        var decision = new AtomicReference<JClawFailureHandler.Decision>();
        var alerts = OperatorAlerts.captureTaskAlertsForTest(
                () -> decision.set(decide(seeded, fired.thrown(), events)));
        var next = Instant.parse("2026-12-22T09:00:00Z");
        var error = "All retries exhausted for " + primary;
        assertEquals(new JClawFailureHandler.Decision.NextOccurrence(next, "retries exhausted"), decision.get());
        assertEquals(List.of(OperatorAlerts.occurrenceAlert(seeded.taskName(), seeded.agentName(), "retries exhausted",
                error, next.atZone(ZoneId.of("UTC")))), alerts);
        login();
        assertRunFailed(seeded, error);
        var task = task(seeded);
        assertEquals("ACTIVE", task.get("status").getAsString(), task::toString);
        assertEquals(1, task.get("failedOccurrences").getAsInt(), task::toString);
        assertEquals(0, task.get("retryCount").getAsInt(), task::toString);
        assertEquals(error, task.get("lastError").getAsString(), task::toString);
        assertFalse(task.get("paused").getAsBoolean(), task::toString);
        assertEquals(List.of("TASK_FAILED"), categories(events, "TASK_FAILED"));
        assertNeitherCompletedNorDelivered(seeded, events);
        assertEndsWithAnUnbilledApology(seeded);
    }

    @Test
    void aFireTheProviderRejectsFailsForGoodWithoutARetry() {
        primaryMode = Primary.REJECTS;
        var seeded = seed(false, 0, Task.Type.IMMEDIATE);

        var fired = fire(seeded);

        var error = "HTTP 400: " + REJECTION;
        assertInstanceOf(LlmProvider.LlmException.ClientError.class, fired.thrown());
        assertEquals(error, fired.thrown().getMessage());
        var events = new ArrayList<EventLogger.Captured>(fired.events());
        assertEquals(new JClawFailureHandler.Decision.Fail("permanent error"), decide(seeded, fired.thrown(), events));
        login();
        assertRunFailed(seeded, error);
        var task = task(seeded);
        assertEquals("FAILED", task.get("status").getAsString(), task::toString);
        assertEquals(0, task.get("retryCount").getAsInt(), task::toString);
        assertEquals(error, task.get("lastError").getAsString(), task::toString);
        assertEquals(List.of("TASK_FAILED"), categories(events, "TASK_FAILED"));
        assertNeitherCompletedNorDelivered(seeded, events);
        assertEndsWithAnUnbilledApology(seeded);
    }

    @Test
    void aFireAnOpenBreakerRefusesRetriesWhenTheBreakerAdmitsCallsAgainWithoutCallingTheProvider() {
        var breaker = openBreaker(primary, 600);
        var seeded = seed(false, 0, Task.Type.IMMEDIATE);

        var fired = fireAtFixedNow(seeded);

        var error = "Circuit breaker open for " + primary + ": not calling it until it recovers";
        assertEquals(error, fired.thrown().getMessage());
        assertEquals(0, primaryCalls.get());
        var reopens = reopensAt(fired.thrown(), breaker, 600);
        var events = new ArrayList<EventLogger.Captured>(fired.events());
        assertEquals(new JClawFailureHandler.Decision.Reschedule(reopens, 1), decide(seeded, fired.thrown(), events));
        login();
        assertRunFailed(seeded, error);
        var task = task(seeded);
        assertEquals("PENDING", task.get("status").getAsString(), task::toString);
        assertEquals(1, task.get("retryCount").getAsInt(), task::toString);
        assertEquals(error, task.get("lastError").getAsString(), task::toString);
        assertEquals(reopens.toString(), task.get("nextRunAt").getAsString(), task::toString);
        assertNeitherCompletedNorDelivered(seeded, events);
    }

    @Test
    void aFireBothBreakersRefuseRetriesWhenTheEarlierOfTheTwoAdmitsCallsAgain() {
        var primaryBreaker = openBreaker(primary, 300);
        var fallbackBreaker = openBreaker(fallback, 600);
        var seeded = seed(true, 0, Task.Type.IMMEDIATE);

        var fired = fireAtFixedNow(seeded);

        var error = "Circuit breaker open for " + fallback + ": not calling it until it recovers";
        assertEquals(error, fired.thrown().getMessage());
        var suppressed = fired.thrown().getSuppressed();
        assertEquals(List.of("Circuit breaker open for " + primary + ": not calling it until it recovers"),
                Arrays.stream(suppressed).map(Throwable::getMessage).toList());
        assertEquals(List.of(0, 0), List.of(primaryCalls.get(), fallbackCalls.get()));
        reopensAt(fired.thrown(), fallbackBreaker, 600);
        var primaryReopens = reopensAt(suppressed[0], primaryBreaker, 300);
        var events = new ArrayList<EventLogger.Captured>(fired.events());
        assertEquals(new JClawFailureHandler.Decision.Reschedule(primaryReopens, 1),
                decide(seeded, fired.thrown(), events));
        login();
        assertRunFailed(seeded, error);
        var task = task(seeded);
        assertEquals(1, task.get("retryCount").getAsInt(), task::toString);
        assertEquals(primaryReopens.toString(), task.get("nextRunAt").getAsString(), task::toString);
        assertNeitherCompletedNorDelivered(seeded, events);
    }

    @Test
    void aFireThePrimarysBreakerRefusesWhoseFallbackFailsRetriesOnTheBackoff() {
        openBreaker(primary, 600);
        var seeded = seed(true, 0, Task.Type.IMMEDIATE);

        var fired = fire(seeded);

        var error = "All retries exhausted for " + fallback;
        assertEquals(error, fired.thrown().getMessage());
        assertEquals(List.of("Circuit breaker open for " + primary + ": not calling it until it recovers"),
                Arrays.stream(fired.thrown().getSuppressed()).map(Throwable::getMessage).toList());
        assertEquals(0, primaryCalls.get());
        var events = new ArrayList<EventLogger.Captured>(fired.events());
        assertEquals(new JClawFailureHandler.Decision.Reschedule(FIXED_NOW.instant().plusSeconds(30), 1),
                decide(seeded, fired.thrown(), events));
        login();
        assertRunFailed(seeded, error);
        var task = task(seeded);
        assertEquals(1, task.get("retryCount").getAsInt(), task::toString);
        assertEquals(FIXED_NOW.instant().plusSeconds(30).toString(), task.get("nextRunAt").getAsString(),
                task::toString);
        assertNeitherCompletedNorDelivered(seeded, events);
    }

    @Test
    void aFireTheOperatorsIsolationRefusesRetriesWhenTheIsolationsCooldownEnds() {
        var breaker = breakerWithWait(primary, 600);
        breaker.trip();
        var seeded = seed(false, 0, Task.Type.IMMEDIATE);

        var fired = fireAtFixedNow(seeded);

        var error = "Circuit breaker for " + primary + " was opened by the operator: not calling it until it is restored";
        assertInstanceOf(LlmProvider.LlmException.ManuallyIsolated.class, fired.thrown());
        assertEquals(error, fired.thrown().getMessage());
        assertEquals(0, primaryCalls.get());
        var reopens = reopensAt(fired.thrown(), breaker, 600);
        var events = new ArrayList<EventLogger.Captured>(fired.events());
        assertEquals(new JClawFailureHandler.Decision.Reschedule(reopens, 1), decide(seeded, fired.thrown(), events));
        login();
        assertRunFailed(seeded, error);
        var task = task(seeded);
        assertEquals("PENDING", task.get("status").getAsString(), task::toString);
        assertEquals(1, task.get("retryCount").getAsInt(), task::toString);
        assertEquals(reopens.toString(), task.get("nextRunAt").getAsString(), task::toString);
        assertNeitherCompletedNorDelivered(seeded, events);
    }

    @Test
    void aFireCancelledDuringItsFailingCallEndsCancelledAndIsNotRetried() {
        var seeded = seed(false, 0, Task.Type.IMMEDIATE);
        cancelFireOfTask = seeded.taskId();

        var fired = fire(seeded);

        assertTrue(cancelReachedAFire.get(), "test precondition: the cancel reached the running fire");
        assertNull(fired.thrown(), () -> "a cancelled fire must not reach the failure handler: " + fired.thrown());
        login();
        var run = onlyRun(seeded);
        assertEquals("CANCELLED", run.get("status").getAsString(), run::toString);
        assertEquals("Canceled by operator", run.get("outputSummary").getAsString(), run::toString);
        assertTrue(run.get("error").isJsonNull(), run::toString);
        var task = task(seeded);
        assertEquals("CANCELLED", task.get("status").getAsString(), task::toString);
        assertEquals(0, task.get("retryCount").getAsInt(), task::toString);
        assertTrue(task.get("lastError").isJsonNull(), task::toString);
        assertNeitherCompletedNorDelivered(seeded, fired.events());
    }

    @Test
    void aFireTheFallbackAnsweredCompletesAndDeliversItsAnswer() {
        fallbackAnswers = true;
        var seeded = seed(true, 0, Task.Type.IMMEDIATE);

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
        var seeded = seed(false, 0, Task.Type.IMMEDIATE);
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

    private record Seeded(long agentId, String agentName, long conversationId, long taskId, String taskName) {}

    private record Fired(Throwable thrown, List<EventLogger.Captured> events) {}

    /**
     * An agent on the primary, its web conversation, and a task delivering there: a one-shot, or a CRON task due
     * daily at 09:00 UTC.
     */
    private Seeded seed(boolean withFallback, int retryCount, Task.Type type) {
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
            task.type = type;
            task.status = type == Task.Type.CRON ? Task.Status.ACTIVE : Task.Status.PENDING;
            if (type == Task.Type.CRON) {
                task.cronExpression = "0 0 9 * * *";
                task.timezone = "UTC";
            }
            task.maxRetries = 3;
            task.retryCount = retryCount;
            task.delivery = "web:" + convo.id;
            task.nextRunAt = Instant.now();
            task.createdAt = Instant.now();
            task.updatedAt = Instant.now();
            task.save();
            return new Seeded(agent.id, agent.name, convo.id, task.id, task.name);
        });
    }

    /** {@link #seed}'s one-shot for a router agent, whose router lists the primary, then the fallback. */
    private Seeded seedRouted() {
        for (var taskClass : TaskClass.values()) {
            ConfigService.set(RouterPolicy.modelsKey(taskClass),
                    "[{\"provider\":\"%s\",\"model\":\"%s\"},{\"provider\":\"%s\",\"model\":\"%s\"}]"
                            .formatted(primary, MODEL, fallback, MODEL));
        }
        var seeded = seed(false, 0, Task.Type.IMMEDIATE);
        Tx.run(() -> {
            var agent = Objects.requireNonNull(AgentService.findById(seeded.agentId()));
            agent.modelProvider = ModelRouter.PROVIDER;
            agent.modelId = ModelRouter.MODEL_ID;
            agent.save();
        });
        return seeded;
    }

    /** The production fire body, as db-scheduler runs it, on a thread of its own; returns what it threw. */
    private static Fired fire(Seeded seeded) {
        return fire(seeded, Clock.systemUTC());
    }

    /** {@link #fire} reading the wall clock at {@link #FIXED_NOW}, as {@link #decide} does. */
    private static Fired fireAtFixedNow(Seeded seeded) {
        return fire(seeded, FIXED_NOW);
    }

    private static Fired fire(Seeded seeded, Clock clock) {
        var instance = new TaskInstance<Void>(TaskExecutionHandler.TASK_NAME, Long.toString(seeded.taskId()));
        var ctx = new ExecutionContext(null, new Execution(Instant.now(), instance), null, null);
        var thrown = new AtomicReference<Throwable>();
        var joined = new AtomicReference<Boolean>();
        var events = EventLogger.captureMatchingForTest(e -> seeded.agentName().equals(e.agentId()), _ -> {
            var thread = Thread.ofVirtual().start(() -> {
                try {
                    AppClock.runWith(clock, () -> TaskExecutionHandler.buildTask().execute(instance, ctx));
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

    /** {@code provider}'s breaker, minted with a {@code waitSeconds} cooldown and opened by failures. */
    private static CircuitBreaker openBreaker(String provider, int waitSeconds) {
        var breaker = breakerWithWait(provider, waitSeconds);
        for (var i = 0; i < 20 && breaker.state() != CircuitBreaker.State.OPEN; i++) breaker.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, breaker.state(), "test precondition: " + provider + "'s breaker is open");
        return breaker;
    }

    /** {@code provider}'s breaker, minted with a {@code waitSeconds} cooldown; the key is set only while it is minted. */
    private static CircuitBreaker breakerWithWait(String provider, int waitSeconds) {
        CircuitBreakers.remove(LlmResilience.breakerName(provider));
        ConfigService.set("llm.breaker.wait-seconds", Integer.toString(waitSeconds));
        try {
            var breaker = LlmResilience.breakerFor(provider);
            assertEquals(waitSeconds * 1000L, breaker.config().cooldownMillis(), "test precondition: the breaker's wait");
            return breaker;
        } finally {
            ConfigService.delete("llm.breaker.wait-seconds");
        }
    }

    /**
     * When {@code refusal}'s breaker admits calls again: {@code waitSeconds} after {@link #FIXED_NOW}, at which the fire
     * read the wall clock, less the moments since the breaker opened, and no earlier than what it has left now.
     */
    private static Instant reopensAt(Throwable refusal, CircuitBreaker breaker, int waitSeconds) {
        var reopens = assertInstanceOf(LlmProvider.LlmException.BreakerOpen.class, refusal).reopensAt();
        assertNotNull(reopens, refusal::toString);
        var leftNow = FIXED_NOW.instant().plus(breaker.cooldownRemaining());
        assertFalse(reopens.isAfter(FIXED_NOW.instant().plusSeconds(waitSeconds)), reopens::toString);
        assertFalse(reopens.isBefore(leftNow), () -> reopens + " is before " + leftNow);
        return reopens;
    }

    // === What the operator sees ===

    private void assertRunFailed(Seeded seeded, String error) {
        var run = onlyRun(seeded);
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
        assertEquals(List.of(), delivered(seeded));
    }

    /** The run ends on the apology, which carries no usage when no round answered. */
    private static void assertEndsWithAnUnbilledApology(Seeded seeded) {
        assertEquals(List.of("user: " + PROMPT, "assistant: " + APOLOGY), transcript(seeded));
        assertNull(finalReplyUsage(seeded));
    }

    private JsonObject onlyRun(Seeded seeded) {
        var runs = JsonParser.parseString(getContent(GET("/api/tasks/" + seeded.taskId() + "/runs"))).getAsJsonArray();
        assertEquals(1, runs.size(), runs::toString);
        return runs.get(0).getAsJsonObject();
    }

    private JsonObject task(Seeded seeded) {
        return JsonParser.parseString(getContent(GET("/api/tasks/" + seeded.taskId()))).getAsJsonObject();
    }

    private JsonArray costRows(Seeded seeded) {
        return JsonParser.parseString(getContent(GET("/api/metrics/cost?agentId=" + seeded.agentId())))
                .getAsJsonObject().getAsJsonArray("rows");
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

    private static String finalReplyUsage(Seeded seeded) {
        return Tx.run(() -> {
            TaskRunMessage reply = TaskRunMessage.find("taskRun.task.id = ?1 AND role = ?2 ORDER BY id DESC",
                    seeded.taskId(), MessageRole.ASSISTANT).first();
            assertNotNull(reply, "the run saved a final reply");
            return reply.usageJson;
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
        void respond(HttpExchange exchange, int toolResults) throws IOException;
    }

    /** A chat-completions server answering by {@code responder}, told how many tool results each request carries. */
    private static HttpServer server(Responder responder) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try {
                var request = JsonParser.parseString(
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                var toolResults = 0;
                for (var m : request.getAsJsonArray("messages")) {
                    if ("tool".equals(m.getAsJsonObject().get("role").getAsString())) toolResults++;
                }
                responder.respond(exchange, toolResults);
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
        reply(exchange, 503, "{\"error\":{\"message\":\"overloaded\"}}");
    }

    private static void reply(HttpExchange exchange, int status, String json) throws IOException {
        var body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    /** Flips the cancel flag of {@code taskId}'s running fire; false when no fire of it is running here. */
    private static boolean cancelRunningFire(long taskId) {
        var runId = Tx.run(() -> {
            TaskRun run = TaskRun.find("task.id = ?1 AND status = ?2", taskId, TaskRun.Status.RUNNING).first();
            return run == null ? null : run.id;
        });
        return runId != null && TaskRunRegistry.requestCancel(runId);
    }

    private static String answer(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}""".formatted(content);
    }
}
