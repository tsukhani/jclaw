import com.github.kagkarlsson.scheduler.task.CompletionHandler;
import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionContext;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.github.kagkarlsson.scheduler.task.helper.CustomTask;
import com.sun.net.httpserver.HttpServer;
import llm.ProviderRegistry;
import models.Agent;
import models.MessageRole;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.ConfigService;
import services.EventLogger;
import services.TaskExecutionHandler;
import services.TaskSchedulingService;
import services.Tx;

import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

/**
 * End-to-end functional test for the JCLAW-21 task fire pipeline.
 * Drives {@link TaskExecutionHandler#buildTask}'s
 * {@code CustomTask<Void>} directly with a {@link TaskInstance} the
 * way db-scheduler's polling thread would after picking up a row.
 * Exercises every component the prior JCLAW-21 commits wired in:
 *
 * <ul>
 *   <li>{@link TaskExecutionHandler}'s decode-and-dispatch (parses
 *       the {@code task_instance} string back to a Task primary key)</li>
 *   <li>{@link services.TaskExecutor}'s TaskRun lifecycle bookkeeping
 *       (opens RUNNING, closes COMPLETED, durationMs populated)</li>
 *   <li>{@link agents.AgentRunner#runForTask} with
 *       {@link agents.TaskRunSink} writes
 *       (user → assistant turns land in
 *       {@code task_run_message})</li>
 *   <li>{@link services.TaskLifecycleEvents} emissions —
 *       TASK_STARTED and TASK_COMPLETED land in
 *       {@code event_log} with structured details</li>
 * </ul>
 *
 * <p>We don't spin up a live db-scheduler instance in the test JVM:
 * {@code DbSchedulerBootstrapJob} starts no scheduler in test mode, so
 * {@code scheduler()} is null at test method time, and direct
 * invocation gives the same coverage of the
 * production lambda. The self-rescheduling CompletionHandler path
 * (CRON / INTERVAL) is covered by unit tests for the helpers; this
 * test exercises the one-shot IMMEDIATE path that's the dominant
 * shape of a JClaw task fire.
 *
 * <p>LLM provider is mocked by an embedded {@link com.sun.net.httpserver.HttpServer}
 * returning a deterministic OpenAI-compatible response — same
 * pattern {@code AgentRunnerCoreTest} and {@code TaskExecutorTest}
 * use.
 */
class TaskFireFunctionalTest extends TransactionalUnitTest {

    private HttpServer llmServer;
    private int port;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        ProviderRegistry.refresh();
    }

    @AfterEach
    void teardown() {
        if (llmServer != null) {
            llmServer.stop(0);
            llmServer = null;
        }
    }

    @Test
    void endToEndFireProducesCompletedTaskRunAndLifecycleEvents() throws Exception {
        startLlmServer(simpleResponse("Daily summary: nothing happened yesterday."));
        configureProvider();

        var agent = createAgent("functional-fire-agent", "test-provider", "test-model");
        var task = persistTask(agent, "Daily summary",
                "Summarize yesterday's activity.", Task.Type.IMMEDIATE);

        // Commit so the inner Tx blocks (TaskExecutor, sinks, runForTask)
        // running on a virtual thread see the persisted rows.
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        // Drive the production lambda directly. TaskInstance carries the
        // Task.id as the instance id (same encoding TaskExecutionHandler
        // decodes); the stub ExecutionContext is never read by the
        // execute body so its null fields are safe.
        var dbTask = TaskExecutionHandler.buildTask();
        var instance = new TaskInstance<Void>(TaskExecutionHandler.TASK_NAME,
                task.id.toString());
        var execution = new Execution(Instant.now(), instance);
        var ctx = new ExecutionContext(null, execution, null, null);

        var errorRef = new AtomicReference<Exception>();
        var events = new ArrayList<EventLogger.Captured>();
        capturing(agent.name, events, () -> {
            var thread = Thread.ofVirtual().start(() -> {
                try {
                    dbTask.execute(instance, ctx);
                } catch (Exception e) {
                    errorRef.set(e);
                }
            });
            thread.join(30_000);
            assertFalse(thread.isAlive(), "execute should complete within 30s");
            return null;
        });
        if (errorRef.get() != null) throw errorRef.get();

        JPA.em().clear();

        var run = assertSingleCompletedRun(task.id);
        assertTaskRunTranscript(run.id);

        assertLifecycleEvents(events, agent.name, task.id, run.id);
    }

    /**
     * Verifies the TaskRun row closed COMPLETED with all lifecycle fields
     * populated. Returns the run for downstream id-based checks.
     */
    private TaskRun assertSingleCompletedRun(Long taskId) {
        var runs = listRunsForTask(taskId);
        assertEquals(1, runs.size(), "exactly one TaskRun for this fire");
        var run = runs.getFirst();
        assertEquals(TaskRun.Status.COMPLETED, run.status,
                "TaskRun should close COMPLETED on the happy path");
        assertNotNull(run.startedAt, "startedAt populated");
        assertNotNull(run.completedAt, "completedAt populated");
        assertNotNull(run.durationMs, "durationMs populated");
        assertTrue(run.durationMs >= 0, "durationMs non-negative");
        assertEquals("Daily summary: nothing happened yesterday.", run.outputSummary,
                "outputSummary carries the model's final reply");
        assertNull(run.error, "no error on a clean fire");
        return run;
    }

    /**
     * Verifies the task_run_message transcript captured both turns of the
     * conversation in order.
     */
    private void assertTaskRunTranscript(Long runId) {
        var msgs = loadMessages(runId);
        assertEquals(2, msgs.size(), "user + assistant turns persisted");
        assertEquals(MessageRole.USER, msgs.getFirst().role);
        assertEquals("Summarize yesterday's activity.", msgs.getFirst().content);
        assertEquals(MessageRole.ASSISTANT, msgs.get(1).role);
        assertEquals("Daily summary: nothing happened yesterday.", msgs.get(1).content);
    }

    /**
     * Verifies the TASK_STARTED + TASK_COMPLETED lifecycle events fired
     * exactly once each, carry the expected ids, and that no TASK_FAILED
     * event leaked from the happy path.
     */
    private void assertLifecycleEvents(List<EventLogger.Captured> events, String agentName, Long taskId, Long runId) {
        var startedEvents = ofCategory(events, "TASK_STARTED");
        var completedEvents = ofCategory(events, "TASK_COMPLETED");
        assertEquals(1, startedEvents.size(), "exactly one TASK_STARTED for this fire");
        assertEquals(1, completedEvents.size(), "exactly one TASK_COMPLETED for this fire");

        var started = startedEvents.getFirst();
        assertEquals("INFO", started.level());
        assertEquals(agentName, started.agentId(),
                "TASK_STARTED carries the executing agent's name");
        assertTrue(started.message().contains("Daily summary"),
                "TASK_STARTED message references the task name");
        assertTrue(started.details() != null && started.details().contains("\"task_id\":" + taskId),
                "TASK_STARTED details carry task_id");
        assertTrue(started.details().contains("\"run_id\":" + runId),
                "TASK_STARTED details carry run_id");
        assertTrue(started.details().contains("\"type\":\"IMMEDIATE\""),
                "TASK_STARTED details carry the Task.Type");

        var completed = completedEvents.getFirst();
        assertEquals("INFO", completed.level());
        assertTrue(completed.details().contains("\"task_id\":" + taskId),
                "TASK_COMPLETED carries task_id");
        assertTrue(completed.details().contains("\"run_id\":" + runId),
                "TASK_COMPLETED carries run_id");
        assertTrue(completed.details().contains("\"duration_ms\":"),
                "TASK_COMPLETED carries duration_ms");

        assertTrue(ofCategory(events, "TASK_FAILED").isEmpty(),
                "TASK_FAILED must not fire on a successful run");
    }

    @Test
    void cancelledTaskIsSkippedWithoutOpeningARun() throws Exception {
        // No LLM server needed — handler short-circuits before runForTask.
        var agent = createAgent("fire-cancel-test-agent", "test-provider", "test-model");
        var task = persistTask(agent, "Was canceled",
                "Should not run.", Task.Type.IMMEDIATE);
        task.status = Task.Status.CANCELLED;
        task.save();

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var dbTask = TaskExecutionHandler.buildTask();
        var instance = new TaskInstance<Void>(TaskExecutionHandler.TASK_NAME,
                task.id.toString());
        var ctx = new ExecutionContext(null,
                new Execution(Instant.now(), instance), null, null);

        var events = new ArrayList<EventLogger.Captured>();
        capturing(agent.name, events, () -> {
            var thread = Thread.ofVirtual().start(() -> dbTask.execute(instance, ctx));
            thread.join(5_000);
            assertFalse(thread.isAlive());
            return null;
        });

        JPA.em().clear();

        // Skip means: no TaskRun row, no lifecycle events.
        var runs = listRunsForTask(task.id);
        assertTrue(runs.isEmpty(), "CANCELLED skip must not open a TaskRun");
        assertTrue(ofCategory(events, "TASK_STARTED").isEmpty());
        assertTrue(ofCategory(events, "TASK_COMPLETED").isEmpty());
        assertTrue(ofCategory(events, "TASK_FAILED").isEmpty());
    }

    /**
     * JCLAW-294 AC: pause a recurring task, observe handler no-ops on
     * fires until resume. Drives the production lambda three times
     * across one pause+resume cycle and verifies the TASK_STARTED
     * count tracks the unpaused fires only.
     */
    @Test
    void recurringPauseResumeCycleSkipsFiresUntilResume() throws Exception {
        startLlmServer(simpleResponse("OK"));
        configureProvider();

        var agent = createAgent("pause-cycle-agent", "test-provider", "test-model");
        // INTERVAL task — recurring shape so the handler's pause-skip
        // routes through scheduleNextIfRecurring (cadence preserved)
        // rather than defaultCompletion (drop the row).
        var task = persistTask(agent, "Cycle task", "Reply OK.", Task.Type.INTERVAL);
        task.intervalSeconds = 3600L;
        task.save();

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var dbTask = TaskExecutionHandler.buildTask();
        var instance = new TaskInstance<Void>(TaskExecutionHandler.TASK_NAME,
                task.id.toString());

        var events = new ArrayList<EventLogger.Captured>();

        // === Fire 1: unpaused → full execution ===
        capturing(agent.name, events, () -> driveFire(dbTask, instance));
        JPA.em().clear();
        assertEquals(1, listRunsForTask(task.id).size(),
                "fire 1 should produce one TaskRun");
        assertEquals(1, ofCategory(events, "TASK_STARTED").size(),
                "fire 1 emits TASK_STARTED");
        assertEquals(1, ofCategory(events, "TASK_COMPLETED").size(),
                "fire 1 emits TASK_COMPLETED");

        // === Pause via the service (matches production caller — both
        // the HTTP /pause and the chat-tool pause action route here) ===
        // The pause call's Tx.run nests in this thread's outer tx; commit
        // + begin so the lambda's VT thread sees paused=true on its next
        // Task.findById read.
        TaskSchedulingService.pause(task.id);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        JPA.em().clear();

        // === Fire 2: paused → handler skips body, no new TaskRun, no
        // new TASK_STARTED. Per the handler's recurring-paused path,
        // it still calls scheduleNextIfRecurring so the cadence
        // continues (we just can't observe that scheduling at this layer
        // because db-scheduler is unwired in this test) ===
        capturing(agent.name, events, () -> driveFire(dbTask, instance));
        JPA.em().clear();
        assertEquals(1, listRunsForTask(task.id).size(),
                "fire 2 (paused) must not open a new TaskRun");
        assertEquals(1, ofCategory(events, "TASK_STARTED").size(),
                "fire 2 (paused) must not emit a new TASK_STARTED");
        assertEquals(1, ofCategory(events, "TASK_COMPLETED").size(),
                "fire 2 (paused) must not emit a new TASK_COMPLETED");

        // === Resume via the service ===
        TaskSchedulingService.resume(task.id);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        JPA.em().clear();

        // === Fire 3: resumed → full execution, second TaskRun + second
        // TASK_STARTED/COMPLETED pair ===
        capturing(agent.name, events, () -> driveFire(dbTask, instance));
        JPA.em().clear();
        assertEquals(2, listRunsForTask(task.id).size(),
                "fire 3 (resumed) should produce a second TaskRun");
        assertEquals(2, ofCategory(events, "TASK_STARTED").size(),
                "fire 3 (resumed) emits a second TASK_STARTED");
        assertEquals(2, ofCategory(events, "TASK_COMPLETED").size(),
                "fire 3 (resumed) emits a second TASK_COMPLETED");
    }

    /**
     * Drive one db-scheduler lambda invocation against {@code instance}.
     * Same execution shape as TaskFireFunctionalTest's primary test —
     * extracted as a helper because the pause/resume test fires three
     * times across one method.
     */
    private static CompletionHandler<Void> driveFire(CustomTask<Void> dbTask,
                                   TaskInstance<Void> instance) throws Exception {
        var ctx = new ExecutionContext(null,
                new Execution(Instant.now(), instance), null, null);
        var errorRef = new AtomicReference<Exception>();
        var completion = new AtomicReference<CompletionHandler<Void>>();
        var t = Thread.ofVirtual().start(() -> {
            try {
                completion.set(dbTask.execute(instance, ctx));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        t.join(30_000);
        if (t.isAlive()) throw new AssertionError("execute did not finish within 30s");
        if (errorRef.get() != null) throw errorRef.get();
        return completion.get();
    }

    @Test
    void pausedTaskIsSkippedWithoutOpeningARun() throws Exception {
        var agent = createAgent("paused-test-agent", "test-provider", "test-model");
        var task = persistTask(agent, "Paused for now",
                "Skip body.", Task.Type.IMMEDIATE);
        task.paused = true;
        task.save();

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var dbTask = TaskExecutionHandler.buildTask();
        var instance = new TaskInstance<Void>(TaskExecutionHandler.TASK_NAME,
                task.id.toString());
        var ctx = new ExecutionContext(null,
                new Execution(Instant.now(), instance), null, null);

        var events = new ArrayList<EventLogger.Captured>();
        capturing(agent.name, events, () -> {
            var thread = Thread.ofVirtual().start(() -> dbTask.execute(instance, ctx));
            thread.join(5_000);
            assertFalse(thread.isAlive());
            return null;
        });

        JPA.em().clear();

        var runs = listRunsForTask(task.id);
        assertTrue(runs.isEmpty(), "paused skip must not open a TaskRun");
        assertTrue(ofCategory(events, "TASK_STARTED").isEmpty(),
                "paused skip must not emit TASK_STARTED — fire body never ran");
    }

    // === JCLAW: reminder auto-delete-on-complete ===

    @Test
    void oneShotReminderAutoDeletesWhenOptedIn() throws Exception {
        var agent = createAgent("autodel-agent", "test-provider", "test-model");
        var task = persistReminder(agent, "Visit Bamboo Hills", Task.Type.SCHEDULED, true, null);
        task.delivery = "web:1";
        task.save();

        var completion = fireViaHandler(task);

        assertEquals(0L, (long) Tx.run(() -> Task.count("id = ?1", task.id)),
                "a one-off reminder that opted in is auto-deleted once it was delivered");
        assertTrue(listRunsForTask(task.id).isEmpty(), "its run history is removed too");
        assertTrue(completion instanceof CompletionHandler.OnCompleteRemove,
                "the fire's own completion reaps the scheduled_tasks row the auto-delete leaves; got: " + completion);
    }

    /** Deleting it would leave nothing on the Reminders page to say that it never arrived (JF-1672). */
    @Test
    void oneShotReminderThatWasNotDeliveredIsKeptWithTheReason() throws Exception {
        var agent = createAgent("undelivered-agent", "test-provider", "test-model");
        var onSlack = persistReminder(agent, "Pay salaries", Task.Type.SCHEDULED, true, null);
        onSlack.delivery = "slack:C042";
        onSlack.save();
        var nowhere = persistReminder(agent, "Water the plants", Task.Type.SCHEDULED, true, null);

        assertEquals("NOT_DELIVERED: Reminders arrive in the web app or on Telegram, not on slack.", keptWith(onSlack));
        assertEquals("NOT_DELIVERED: The reminder names no place to deliver it.", keptWith(nowhere));
    }

    /** Fires {@code reminder}, and returns the delivery result its one kept run shows. */
    private String keptWith(Task reminder) throws Exception {
        fireViaHandler(reminder);
        assertEquals(1L, (long) Tx.run(() -> Task.count("id = ?1", reminder.id)), reminder.name);
        var runs = listRunsForTask(reminder.id);
        assertEquals(1, runs.size());
        return runs.getFirst().deliveryStatus + ": " + runs.getFirst().deliveryError;
    }

    @Test
    void oneShotReminderKeptWhenOptedOut() throws Exception {
        var agent = createAgent("keep-agent", "test-provider", "test-model");
        var task = persistReminder(agent, "Keep me", Task.Type.SCHEDULED, false, null);

        fireViaHandler(task);

        assertEquals(1L, (long) Tx.run(() -> Task.count("id = ?1", task.id)),
                "opting out keeps the reminder after it fires");
    }

    @Test
    void recurringReminderNeverAutoDeletes() throws Exception {
        var agent = createAgent("recurring-rem-agent", "test-provider", "test-model");
        // CRON reminder with the flag set — recurring reminders never "complete",
        // so the one-shot gate keeps it.
        var task = persistReminder(agent, "Weekly nudge", Task.Type.CRON, true, "0 0 9 * * 5");

        fireViaHandler(task);

        assertEquals(1L, (long) Tx.run(() -> Task.count("id = ?1", task.id)),
                "a recurring reminder is never auto-deleted even with the flag set");
    }

    @Test
    void regularOneShotTaskNeverAutoDeletes() throws Exception {
        // A non-reminder task that genuinely COMPLETES keeps its audit history
        // even with the flag set — auto-delete is reminder-only.
        startLlmServer(simpleResponse("done"));
        configureProvider();
        var agent = createAgent("regular-task-agent", "test-provider", "test-model");
        var task = persistTask(agent, "Month-end report", "Summarize.", Task.Type.SCHEDULED);
        task.scheduledAt = Instant.now();
        task.autoDeleteOnComplete = true;   // set, but payloadType is null -> not a reminder
        task.save();

        fireViaHandler(task);

        assertEquals(1L, (long) Tx.run(() -> Task.count("id = ?1", task.id)),
                "auto-delete never applies to a regular task (audit history preserved)");
        assertEquals(1, listRunsForTask(task.id).size(), "its completed run is retained");
    }

    // === Helpers ===

    private Task persistReminder(Agent agent, String name, Task.Type type,
                                 boolean autoDelete, String cron) {
        var t = persistTask(agent, name, "Nudge: " + name, type);
        t.payloadType = "reminder";
        t.autoDeleteOnComplete = autoDelete;
        t.cronExpression = cron;
        if (type == Task.Type.SCHEDULED) t.scheduledAt = Instant.now();
        t.save();
        return t;
    }

    /** Commit the seeded task, fire it once through the production handler on a
     *  fresh tx (db-scheduler's carrier), then clear the test's stale cache. */
    private CompletionHandler<Void> fireViaHandler(Task task) throws Exception {
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var dbTask = TaskExecutionHandler.buildTask();
        var instance = new TaskInstance<Void>(TaskExecutionHandler.TASK_NAME, task.id.toString());
        var completion = driveFire(dbTask, instance);
        JPA.em().clear();
        return completion;
    }

    private Agent createAgent(String name, String provider, String model) {
        var a = new Agent();
        a.name = name;
        a.modelProvider = provider;
        a.modelId = model;
        a.enabled = true;
        a.save();
        return a;
    }

    private Task persistTask(Agent agent, String name, String description, Task.Type type) {
        var t = new Task();
        t.agent = agent;
        t.name = name;
        t.description = description;
        t.type = type;
        t.status = Task.Status.PENDING;
        t.nextRunAt = Instant.now();
        t.createdAt = Instant.now();
        t.updatedAt = Instant.now();
        t.save();
        return t;
    }

    private void startLlmServer(String staticResponse) throws Exception {
        llmServer = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange ->
            LlmReplyFixture.send(exchange, staticResponse));
        llmServer.start();
        port = llmServer.getAddress().getPort();
    }

    private void configureProvider() {
        ConfigService.set("provider.test-provider.baseUrl", "http://127.0.0.1:" + port);
        ConfigService.set("provider.test-provider.apiKey", "sk-test");
        ConfigService.set("provider.test-provider.models",
                "[{\"id\":\"test-model\",\"name\":\"Test\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        ProviderRegistry.refresh();
    }

    private static String simpleResponse(String content) {
        return """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":10,"completion_tokens":5}}""".formatted(
                content.replace("\"", "\\\""));
    }

    private List<TaskRun> listRunsForTask(Long taskId) {
        return Tx.run(() -> {
            var raw = TaskRun.find("task.id = ?1 ORDER BY startedAt ASC", taskId).fetch();
            var typed = new ArrayList<TaskRun>(raw.size());
            for (var r : raw) typed.add((TaskRun) r);
            return typed;
        });
    }

    private List<TaskRunMessage> loadMessages(Long runId) {
        return Tx.run(() -> {
            var raw = TaskRunMessage.find(
                    "taskRun.id = ?1 ORDER BY turnIndex ASC", runId).fetch();
            var typed = new ArrayList<TaskRunMessage>(raw.size());
            for (var r : raw) typed.add((TaskRunMessage) r);
            return typed;
        });
    }

    /** Runs {@code body}, adding to {@code events} what any thread logs for {@code agentName} meanwhile. */
    private static <T> T capturing(String agentName, List<EventLogger.Captured> events, Callable<T> body)
            throws Exception {
        var result = new AtomicReference<T>();
        var failure = new AtomicReference<Exception>();
        events.addAll(EventLogger.captureMatchingForTest(e -> agentName.equals(e.agentId()), _ -> {
            try {
                result.set(body.call());
            } catch (Exception e) {
                failure.set(e);
            }
        }));
        if (failure.get() != null) throw failure.get();
        return result.get();
    }

    private static List<EventLogger.Captured> ofCategory(List<EventLogger.Captured> events, String category) {
        return events.stream().filter(e -> category.equals(e.category())).toList();
    }
}
