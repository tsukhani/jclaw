import agents.ToolRegistry;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.ProviderRegistry;
import mcp.McpGrants;
import mcp.McpServerTool;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.ConfigService;
import services.EventLogger;
import services.EventLogger.Captured;
import services.TaskExecutor;
import services.TaskFireDeadline;
import services.TaskRunRegistry;
import services.Tx;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * End-to-end fire test for {@link TaskExecutor}: persist a {@link Task}, mock the LLM provider with an
 * embedded HTTP server, fire the task, and assert the {@link TaskRun} and {@link TaskRunMessage} rows it
 * produces.
 *
 * <p>Same mock-provider pattern as {@code AgentRunnerCoreTest} — no external network, real H2 DB, real
 * {@code ProviderRegistry}.
 */
class TaskExecutorTest extends TransactionalUnitTest {

    private HttpServer llmServer;
    private int port;
    /** Last chat-completions request body, so a test can assert on the tool schema sent. */
    private final AtomicReference<String> lastLlmRequest = new AtomicReference<>();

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

    // === JCLAW-260: fire-time prompt resolution (pure, no fire) ===

    @Test
    void resolveAgentPromptFlattensMultiStepForAgentTask() {
        var t = new Task();
        t.name = "daily-summary";
        t.description = "[\"Fetch orders\",\"Post summary\"]";
        t.noAgent = false;
        assertEquals("1. Fetch orders\n2. Post summary",
                TaskExecutor.resolveAgentPrompt(t));
    }

    @Test
    void resolveAgentPromptKeepsSingleStepVerbatim() {
        var t = new Task();
        t.name = "x";
        t.description = "Just do the thing";
        t.noAgent = false;
        assertEquals("Just do the thing", TaskExecutor.resolveAgentPrompt(t));
    }

    @Test
    void resolveAgentPromptExemptsNoAgentTasks() {
        // script / noAgent tasks deliver their description verbatim — never
        // flattened or numbered, even when it happens to be a JSON array.
        var t = new Task();
        t.name = "x";
        t.description = "[\"line one\",\"line two\"]";
        t.noAgent = true;
        assertEquals("[\"line one\",\"line two\"]",
                TaskExecutor.resolveAgentPrompt(t));
    }

    @Test
    void resolveAgentPromptFallsBackToNameWhenDescriptionBlank() {
        var t = new Task();
        t.name = "fallback-name";
        t.description = "";
        t.noAgent = false;
        assertEquals("fallback-name", TaskExecutor.resolveAgentPrompt(t));
    }

    @Test
    void resolveAgentPromptAppendsToolDeliveryDirective() {
        // JCLAW-419: tool: delivery injects a directive so the agent actually
        // calls the tool — the typed field DRIVES execution.
        var t = new Task();
        t.name = "email-report";
        t.description = "Generate the report";
        t.noAgent = false;
        t.delivery = "tool:send_gmail_message";
        var prompt = TaskExecutor.resolveAgentPrompt(t);
        assertTrue(prompt.startsWith("Generate the report"), prompt);
        assertTrue(prompt.contains("send_gmail_message"), prompt);
        assertTrue(prompt.contains("deliver it by calling"), prompt);
    }

    @Test
    void resolveAgentPromptNoDirectiveForChannelDelivery() {
        // Channel delivery is handled post-run by the dispatcher — no in-prompt
        // directive (would be noise; the agent doesn't deliver it itself).
        var t = new Task();
        t.name = "x";
        t.description = "Do the thing";
        t.noAgent = false;
        t.delivery = "telegram:12345";
        assertEquals("Do the thing", TaskExecutor.resolveAgentPrompt(t));
    }

    // === Happy path: description-as-prompt + assistant reply ===

    @Test
    void runTaskCompletesAndPersistsTranscript() throws Exception {
        startLlmServer(simpleResponse("Hi from the task fire."));
        configureProvider();

        var agent = createAgent("task-agent", "test-provider", "test-model");
        var task = persistTask(agent, "Daily summary",
                "Summarize yesterday's activity and report.", Task.Type.IMMEDIATE);

        // Commit so the virtual thread inside runTask sees the rows.
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var events = new ArrayList<Captured>();
        var closed = fireOnVirtualThread(task, agent.name, events);
        JPA.em().clear();

        var fresh = (TaskRun) TaskRun.findById(closed.id);
        assertEquals(TaskRun.Status.COMPLETED, fresh.status,
                "TaskRun should end in COMPLETED");
        assertNotNull(fresh.completedAt, "completedAt must be stamped");
        assertNotNull(fresh.durationMs, "durationMs must be populated");
        assertTrue(fresh.durationMs >= 0, "durationMs must be non-negative");
        assertEquals("Hi from the task fire.", fresh.outputSummary,
                "outputSummary should carry the model's final reply");
        assertNull(fresh.error, "no error on a clean fire");

        var rows = loadMessages(fresh.id);
        assertEquals(2, rows.size(), "user + assistant turns persisted, got: " + rows.size());

        var user = rows.getFirst();
        assertEquals(MessageRole.USER, user.role);
        assertEquals(0, user.turnIndex);
        assertEquals("Summarize yesterday's activity and report.", user.content);

        var assistant = rows.get(1);
        assertEquals(MessageRole.ASSISTANT, assistant.role);
        assertEquals(1, assistant.turnIndex);
        assertEquals("Hi from the task fire.", assistant.content);

        // JCLAW-21 lifecycle audit: TASK_STARTED + TASK_COMPLETED
        // bookmarks must land in event_log with the agent name and a
        // structured details payload carrying task_id / run_id.
        assertTrue(events.stream().anyMatch(e ->
                "TASK_STARTED".equals(e.category())
                && e.message().contains("Daily summary")),
                "TASK_STARTED must reference the task name");
        assertTrue(events.stream().anyMatch(e ->
                "TASK_COMPLETED".equals(e.category())
                && e.details() != null
                && e.details().contains("\"task_id\":" + task.id)
                && e.details().contains("\"run_id\":" + closed.id)),
                "TASK_COMPLETED details must carry task_id and run_id");
    }

    @Test
    void runTaskFallsBackToNameWhenDescriptionIsBlank() throws Exception {
        startLlmServer(simpleResponse("Acknowledged."));
        configureProvider();

        var agent = createAgent("task-agent-2", "test-provider", "test-model");
        var task = persistTask(agent, "Ping the API", "", Task.Type.IMMEDIATE);

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var closed = fireOnVirtualThread(task);
        JPA.em().clear();

        var fresh = (TaskRun) TaskRun.findById(closed.id);
        assertEquals(TaskRun.Status.COMPLETED, fresh.status);

        var rows = loadMessages(fresh.id);
        assertEquals(2, rows.size());
        assertEquals("Ping the API", rows.getFirst().content,
                "blank description should fall back to task.name");
    }

    // === Task-level lifecycle transitions (PENDING/ACTIVE -> RUNNING -> ...) ===

    @Test
    void oneShotFireLeavesTaskCompleted() throws Exception {
        // A one-shot fire drives the documented PENDING -> RUNNING -> COMPLETED
        // path; the task ends terminal (a fired one-shot is done).
        startLlmServer(simpleResponse("done"));
        configureProvider();
        var agent = createAgent("os-agent", "test-provider", "test-model");
        var task = persistTask(agent, "one-shot", "Do it.", Task.Type.IMMEDIATE);

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        fireOnVirtualThread(task);
        JPA.em().clear();

        assertEquals(Task.Status.COMPLETED, taskStatus(task.id),
                "a one-shot fire must end the task COMPLETED");
    }

    @Test
    void recurringFireRestoresTaskToActive() throws Exception {
        // The genuinely new restore: a recurring task goes ACTIVE -> RUNNING ->
        // ACTIVE per fire. Before this fix recurring tasks never entered RUNNING,
        // so a missing restore would now strand them showing RUNNING forever.
        startLlmServer(simpleResponse("tick"));
        configureProvider();
        var agent = createAgent("cron-agent", "test-provider", "test-model");
        var task = persistTask(agent, "recurring", "Do it.", Task.Type.CRON);
        task.status = Task.Status.ACTIVE;   // recurring steady-state
        task.save();

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        fireOnVirtualThread(task);
        JPA.em().clear();

        assertEquals(Task.Status.ACTIVE, taskStatus(task.id),
                "a recurring fire must restore the task to ACTIVE, not strand it RUNNING");
    }

    @Test
    void leaveRunningGuardPreservesConcurrentCancel() throws Exception {
        // The close-out is guarded on still-RUNNING: an operator cancel that
        // raced the fire (-> CANCELLED) must not be dragged back out by a late
        // success/cancel restore. A genuinely RUNNING task does flip.
        var agent = createAgent("guard-agent", "p", "m");
        var cancelled = persistTask(agent, "canceled-task", "x", Task.Type.IMMEDIATE);
        var running = persistTask(agent, "running-task", "x", Task.Type.IMMEDIATE);
        cancelled.status = Task.Status.CANCELLED;
        cancelled.save();
        running.status = Task.Status.RUNNING;
        running.save();

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        onVirtualThread(() -> {
            TaskExecutor.leaveRunning(cancelled.id, Task.Status.COMPLETED);
            TaskExecutor.leaveRunning(running.id, Task.Status.ACTIVE);
        });
        JPA.em().clear();

        assertEquals(Task.Status.CANCELLED, taskStatus(cancelled.id),
                "leaveRunning must not drag a CANCELLED task out — guarded on RUNNING");
        assertEquals(Task.Status.ACTIVE, taskStatus(running.id),
                "leaveRunning flips a still-RUNNING task to the target state");
    }

    @Test
    void leaveRunningWaitsForACancelBeingSavedAndKeepsIt() throws Exception {
        var task = persistTask(createAgent("race-agent", "p", "m"), "cancel-being-saved", "x", Task.Type.IMMEDIATE);
        task.status = Task.Status.RUNNING;
        task.save();
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        task.status = Task.Status.CANCELLED;
        task.save();
        JPA.em().flush();
        var leaving = RaceFixture.fork(() -> {
            TaskExecutor.leaveRunning(task.id, Task.Status.COMPLETED);
            return true;
        });
        RaceFixture.awaitASessionWaitingOnThisTransaction();
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        leaving.get(10, TimeUnit.SECONDS);
        JPA.em().clear();

        assertEquals(Task.Status.CANCELLED, taskStatus(task.id));
    }

    /**
     * JCLAW-1515: opening the run flips the status alone. A full-row save from an entity loaded
     * before a PATCH committed would write the PATCH's old description and schedule back.
     */
    @Test
    void openingARunKeepsAnEditCommittedAfterTheTaskWasLoaded() throws Exception {
        var agent = createAgent("open-run-agent", "p", "m");
        var task = persistTask(agent, "recurring", "Old prompt.", Task.Type.CRON);
        task.cronExpression = "0 0 4 * * *";
        task.status = Task.Status.ACTIVE;
        task.save();
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var open = TaskExecutor.class.getDeclaredMethod("openRunningTaskRun", Task.class);
        open.setAccessible(true);
        onVirtualThread(() -> Tx.run(() -> {
            var loaded = (Task) Task.findById(task.id);
            try {
                onVirtualThread(() -> Tx.run(() -> {
                    var edit = (Task) Task.findById(task.id);
                    edit.description = "New prompt.";
                    edit.cronExpression = "0 30 5 * * *";
                    edit.save();
                }));
                open.invoke(null, loaded);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }));
        JPA.em().clear();

        var after = (Task) Task.findById(task.id);
        assertEquals("New prompt.", after.description, "opening the run wrote the old description back");
        assertEquals("0 30 5 * * *", after.cronExpression, "opening the run wrote the old schedule back");
        assertEquals(Task.Status.RUNNING, after.status, "opening the run must still flip the task to RUNNING");
    }

    // === Auto-delivery wire (Bug 1 fix) ===

    @Test
    void runTaskAutoDeliversToWebConversationViaTaskDelivery() throws Exception {
        startLlmServer(simpleResponse("Reminder: brush your teeth."));
        configureProvider();

        var agent = createAgent("delivery-agent", "test-provider", "test-model");
        var conv = new Conversation();
        conv.agent = agent;
        conv.channelType = "web";
        conv.save();

        var task = persistTask(agent, "brush-teeth",
                "Tell the user to brush their teeth.", Task.Type.SCHEDULED);
        task.delivery = "web:" + conv.id;
        task.save();

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var events = new ArrayList<Captured>();
        var closed = fireOnVirtualThread(task, agent.name, events);
        JPA.em().clear();

        var fresh = (TaskRun) TaskRun.findById(closed.id);
        assertEquals(TaskRun.Status.COMPLETED, fresh.status);
        assertEquals(TaskRun.DeliveryStatus.DELIVERED, fresh.deliveryStatus,
                "auto-delivery must mark the TaskRun delivered");
        assertEquals("web:" + conv.id, fresh.deliveryTarget,
                "deliveryTarget should echo the spec we routed through");
        assertNull(fresh.deliveryError, "no error on successful delivery");

        // The dispatched message lands as a USER row on the target conversation
        // with messageKind="subagent_send" (see DeliveryDispatcher.dispatchWeb).
        var delivered = Tx.run(() -> {
            @SuppressWarnings("unchecked")
            var rows = (List<Object>) (List<?>) Message.find(
                    "conversation.id = ?1 ORDER BY id DESC", conv.id).fetch();
            return rows.isEmpty() ? null : (Message) rows.getFirst();
        });
        assertNotNull(delivered, "auto-delivery must append a Message row to the target conversation");
        assertEquals("Reminder: brush your teeth.", delivered.content);
        assertEquals("subagent_send", delivered.messageKind);

        assertTrue(events.stream().anyMatch(e ->
                        "TASK_DELIVERED".equals(e.category())
                        && e.details() != null
                        && e.details().contains("\"task_id\":" + task.id)
                        && e.details().contains("\"run_id\":" + closed.id)),
                "TASK_DELIVERED lifecycle event must carry task_id and run_id");
    }

    @Test
    void aFireDoesNotDeliverIntoAnotherAgentsConversation() throws Exception {
        startLlmServer(simpleResponse("Output for someone else's chat."));
        configureProvider();

        var agent = createAgent("jf289-fire-agent", "test-provider", "test-model");
        var other = createAgent("jf289-fire-other", "test-provider", "test-model");
        var othersChat = new Conversation();
        othersChat.agent = other;
        othersChat.channelType = "web";
        othersChat.save();

        // Written straight to the row, as a task saved before JF-289 checked the target would hold it, and
        // before JF-305 recorded who saved it: the column's default is the agent.
        var task = persistTask(agent, "jf289-old-target", "Report.", Task.Type.SCHEDULED);
        task.delivery = "web:" + othersChat.id;
        task.save();

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var closed = fireOnVirtualThread(task);
        JPA.em().clear();

        var fresh = (TaskRun) TaskRun.findById(closed.id);
        assertEquals(TaskRun.Status.COMPLETED, fresh.status);
        assertEquals(TaskRun.DeliveryStatus.NOT_DELIVERED, fresh.deliveryStatus);
        assertEquals("Web target conversation " + othersChat.id + " not found.", fresh.deliveryError);
        assertEquals(0L, (long) Tx.run(() -> Message.count("conversation.id = ?1", othersChat.id)));
    }

    @Test
    void aFireDeliversIntoTheConversationTheOperatorSavedForAnotherAgentsTask() throws Exception {
        startLlmServer(simpleResponse("Output the operator sent to another chat."));
        configureProvider();

        var agent = createAgent("jf305-fire-agent", "test-provider", "test-model");
        var other = createAgent("jf305-fire-other", "test-provider", "test-model");
        var othersChat = new Conversation();
        othersChat.agent = other;
        othersChat.channelType = "web";
        othersChat.save();

        var task = persistTask(agent, "jf305-operator-target", "Report.", Task.Type.SCHEDULED);
        task.setDelivery("web:" + othersChat.id, true);
        task.save();

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var closed = fireOnVirtualThread(task);
        JPA.em().clear();

        var fresh = (TaskRun) TaskRun.findById(closed.id);
        assertEquals(TaskRun.Status.COMPLETED, fresh.status);
        assertEquals(TaskRun.DeliveryStatus.DELIVERED, fresh.deliveryStatus);
        assertEquals("web:" + othersChat.id, fresh.deliveryTarget);
        assertNull(fresh.deliveryError);
        var delivered = Tx.run(() -> {
            var contents = new ArrayList<String>();
            for (var row : Message.find("conversation.id = ?1 ORDER BY id ASC", othersChat.id).fetch()) {
                var message = (Message) row;
                contents.add(message.messageKind + ": " + message.content);
            }
            return contents;
        });
        assertEquals(List.of("subagent_send: Output the operator sent to another chat."), delivered);
    }

    @Test
    void runTaskSkipsAutoDeliveryWhenNoDeliverySpec() throws Exception {
        startLlmServer(simpleResponse("Headless reply."));
        configureProvider();

        var agent = createAgent("headless-agent", "test-provider", "test-model");
        var task = persistTask(agent, "headless", "Do something quiet.", Task.Type.IMMEDIATE);
        // task.delivery left null — no auto-delivery should fire.

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var closed = fireOnVirtualThread(task);
        JPA.em().clear();

        var fresh = (TaskRun) TaskRun.findById(closed.id);
        assertEquals(TaskRun.Status.COMPLETED, fresh.status);
        assertEquals(TaskRun.DeliveryStatus.NOT_REQUESTED, fresh.deliveryStatus,
                "absent delivery spec must surface as NOT_REQUESTED, not DELIVERED");
        assertNull(fresh.deliveryTarget);
    }

    // === Provider-missing graceful degradation ===

    @Test
    void runTaskClosesCleanlyWhenNoProviderConfigured() throws Exception {
        // Don't start an LLM server, don't configure a provider — the
        // runForTask provider-missing branch emits a graceful assistant
        // message and the task closes COMPLETED rather than throwing.
        var agent = createAgent("orphan-agent", "nonexistent-provider", "test-model");
        var task = persistTask(agent, "Will fail", "Try anyway.", Task.Type.IMMEDIATE);

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var closed = fireOnVirtualThread(task);
        JPA.em().clear();

        var fresh = (TaskRun) TaskRun.findById(closed.id);
        assertEquals(TaskRun.Status.COMPLETED, fresh.status,
                "graceful provider-missing branch should still close COMPLETED");

        var rows = loadMessages(fresh.id);
        assertEquals(2, rows.size(), "user + provider-missing assistant turn");
        assertTrue(rows.get(1).content.contains("No LLM provider configured"),
                "assistant message should explain the missing provider, got: "
                        + rows.get(1).content);
    }

    // === JF-46: a cancel that lands as the fire ends ===

    private static final String CANCEL_NOTE = "Canceled by operator";

    @Test
    void aCancelDuringTheLastModelCallKeepsTheRunCancelledAndDeliversNothing() throws Exception {
        assertCanceledAsTheEndpointWroteIt(
                fireAnswered(Task.Type.IMMEDIATE, TaskExecutorTest::cancelAsTheEndpointDoes), Task.Status.CANCELLED);
    }

    @Test
    void aCancelDuringARecurringTasksLastModelCallKeepsTheRunCancelledAndTheTaskActive() throws Exception {
        assertCanceledAsTheEndpointWroteIt(
                fireAnswered(Task.Type.INTERVAL, TaskExecutorTest::cancelAsTheEndpointDoes), Task.Status.ACTIVE);
    }

    @Test
    void aFireNobodyCanceledCompletesAndDelivers() throws Exception {
        var ended = fireAnswered(Task.Type.INTERVAL, _ -> {});

        assertEquals(TaskRun.Status.COMPLETED, ended.run().status);
        assertEquals("The report.", ended.run().outputSummary);
        assertEquals(TaskRun.DeliveryStatus.DELIVERED, ended.run().deliveryStatus);
        assertEquals(List.of("TASK_STARTED", "TASK_COMPLETED", "TASK_DELIVERED"), ended.lifecycle());
        assertEquals(List.of("The report."), ended.delivered());
        assertEquals(Task.Status.ACTIVE, ended.task());
    }

    @Test
    void aReplyInHandWhenTheFiresTimeLimitPassesIsKeptAndDelivered() throws Exception {
        var ended = fireAnswered(Task.Type.IMMEDIATE, TaskExecutorTest::passTheTimeLimitOfTheRunningRun);

        assertEquals(TaskRun.Status.COMPLETED, ended.run().status);
        assertEquals("The report.", ended.run().outputSummary);
        assertEquals(List.of("The report."), ended.delivered());
        assertEquals(Task.Status.COMPLETED, ended.task());
    }

    @Test
    void aFireThatBreaksOnceItsCancelIsRequestedEndsCanceledAndDoesNotThrow() throws Exception {
        var ended = fireThatBreaks(Task.Type.IMMEDIATE, taskId -> SeparateTx.run(() -> requestCancel(runningRun(taskId))));

        assertEquals(TaskRun.Status.CANCELLED, ended.run().status);
        assertEquals(CANCEL_NOTE, ended.run().outputSummary);
        assertNull(ended.run().error);
        assertNull(ended.run().deliveryStatus);
        assertEquals(List.of("TASK_STARTED"), ended.lifecycle());
        assertEquals(List.of(), ended.delivered());
        assertEquals(Task.Status.CANCELLED, ended.task());
    }

    @Test
    void aFireThatBreaksAsItsCancelIsSavedEndsCanceledAndDoesNotThrow() throws Exception {
        assertCanceledAsTheEndpointWroteIt(fireThatBreaks(Task.Type.INTERVAL,
                taskId -> SeparateTx.run(() -> stampCanceled(runningRun(taskId)))), Task.Status.ACTIVE);
    }

    @ParameterizedTest
    @CsvSource({"INTERVAL, ACTIVE", "IMMEDIATE, CANCELLED"})
    void aFireThatBreaksOnceItsTimeLimitHasPassedEndsCanceledAndIsNotRetried(Task.Type type, Task.Status atTheEnd)
            throws Exception {
        var ended = fireThatBreaks(type, TaskExecutorTest::passTheTimeLimitOfTheRunningRun);

        assertEquals(TaskRun.Status.CANCELLED, ended.run().status);
        assertEquals("Canceled: exceeded max run duration of 0 seconds", ended.run().outputSummary);
        assertNull(ended.run().error);
        assertEquals(List.of(), ended.delivered());
        assertEquals(atTheEnd, ended.task());
    }

    @Test
    void aFireThatBreaksWithNoCancelFailsItsRunAndThrowsForTheRetryPolicy() {
        var thrown = assertThrows(IllegalStateException.class, () -> fireThatBreaks(Task.Type.IMMEDIATE, _ -> {}));

        assertEquals("The tool list is unreadable", thrown.getMessage());
        JPA.em().clear();
        TaskRun run = TaskRun.find("task.name = ?1", "jf46-task").first();
        assertEquals(TaskRun.Status.FAILED, run.status);
        assertEquals("The tool list is unreadable", run.error);
        assertNull(run.outputSummary);
        assertEquals(Task.Status.RUNNING, run.task.status, "the failure handler moves the task on");
    }

    /** What a fire of a task that delivers to a web chat left behind. */
    private record Ended(TaskRun run, Task.Status task, List<String> lifecycle, List<String> delivered) {}

    /** Fires a task whose model answers, {@code duringTheCall} run with the task's id before the answer goes out. */
    private Ended fireAnswered(Task.Type type, Consumer<Long> duringTheCall) throws Exception {
        startLlmServer(simpleResponse("The report."), () -> duringTheCall.accept(taskIdOf("jf46-task")));
        configureProvider();
        return fireDelivering(type);
    }

    /** Fires a task whose agent has a tool that cannot be described, {@code beforeItBreaks} run as it is asked to be. */
    private Ended fireThatBreaks(Task.Type type, Consumer<Long> beforeItBreaks) throws Exception {
        configureProvider();
        var ended = new Ended[1];
        ToolRegistryFixture.withTools(List.of(new ToolRegistry.Tool() {
            @Override public String name() { return "jf46_broken"; }
            @Override public String description() { return "Breaks."; }
            @Override public Map<String, Object> parameters() {
                beforeItBreaks.accept(taskIdOf("jf46-task"));
                throw new IllegalStateException("The tool list is unreadable");
            }
            @Override public String execute(String argsJson, Agent caller) { return ""; }
        }), () -> ended[0] = fireDelivering(type));
        return ended[0];
    }

    private Ended fireDelivering(Task.Type type) throws Exception {
        var agent = createAgent("jf46-agent", "test-provider", "test-model");
        var chat = new Conversation();
        chat.agent = agent;
        chat.channelType = "web";
        chat.save();
        var task = persistTask(agent, "jf46-task", "Report.", type);
        task.status = Task.initialStatusFor(type);
        task.delivery = "web:" + chat.id;
        task.save();
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var events = new ArrayList<Captured>();
        var run = fireOnVirtualThread(task, agent.name, events);
        JPA.em().clear();
        List<Message> sent = Message.find("conversation.id = ?1 ORDER BY id", chat.id).fetch();
        return new Ended(TaskRun.findById(run.id), taskStatus(task.id),
                events.stream().map(Captured::category).filter(c -> c.startsWith("TASK_")).toList(),
                sent.stream().map(m -> m.content).toList());
    }

    private static Long taskIdOf(String name) {
        return SeparateTx.run(() -> ((Task) Task.find("name = ?1", name).first()).id);
    }

    private static TaskRun runningRun(Long taskId) {
        return TaskRun.find("task.id = ?1 AND status = ?2", taskId, TaskRun.Status.RUNNING).first();
    }

    /** Cancels the task's running run as {@code ApiTaskRunsController.cancelRun} does. */
    private static void cancelAsTheEndpointDoes(Long taskId) {
        SeparateTx.run(() -> {
            var run = runningRun(taskId);
            requestCancel(run);
            stampCanceled(run);
        });
    }

    private static void requestCancel(TaskRun run) {
        assertTrue(TaskRunRegistry.requestCancel(run.id), "the fire is in flight");
    }

    private static void stampCanceled(TaskRun run) {
        run.completedAt = run.startedAt.plusMillis(7);
        run.durationMs = 7L;
        run.status = TaskRun.Status.CANCELLED;
        run.outputSummary = CANCEL_NOTE;
        run.save();
    }

    /** Has {@link TaskFireDeadline} cancel the task's running run for running past its limit. */
    private static void passTheTimeLimitOfTheRunningRun(Long taskId) {
        var runId = SeparateTx.run(() -> runningRun(taskId).id);
        try {
            var arm = TaskFireDeadline.class.getDeclaredMethod("arm", Long.class, Duration.class, Duration.class,
                    Duration.class);
            arm.setAccessible(true);
            var watchdog = (ScheduledFuture<?>) arm.invoke(null, runId, Duration.ZERO, Duration.ofMillis(1),
                    Duration.ofMillis(5));
            AwaitFixture.await().untilAsserted(() -> assertTrue(TaskRunRegistry.isCancelled(runId)));
            watchdog.cancel(false);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        assertEquals("Canceled: exceeded max run duration of 0 seconds", TaskFireDeadline.timeoutNote(runId));
    }

    private static void assertCanceledAsTheEndpointWroteIt(Ended ended, Task.Status taskStatus) {
        var run = ended.run();
        assertEquals(TaskRun.Status.CANCELLED, run.status);
        assertEquals(run.startedAt.plusMillis(7), run.completedAt);
        assertEquals(7L, run.durationMs);
        assertEquals(CANCEL_NOTE, run.outputSummary);
        assertNull(run.error);
        assertNull(run.deliveryStatus);
        assertEquals(List.of("TASK_STARTED"), ended.lifecycle());
        assertEquals(List.of(), ended.delivered());
        assertEquals(taskStatus, ended.task());
    }

    // === Helpers ===

    private Agent createAgent(String name, String provider, String model) {
        var agent = new Agent();
        agent.name = name;
        agent.modelProvider = provider;
        agent.modelId = model;
        agent.enabled = true;
        agent.save();
        return agent;
    }

    // === JCLAW-1068: per-task toolset restriction ===

    @Test
    void enabledToolNamesNarrowsTheToolSchemaSentToTheModel() throws Exception {
        startLlmServer(simpleResponse("done"));
        configureProvider();

        var agent = createAgent("restricted-agent", "test-provider", "test-model");
        var task = persistTask(agent, "restricted", "Do it.", Task.Type.IMMEDIATE);
        task.enabledToolNames = "[\"filesystem\"]";
        task.save();

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        fireOnVirtualThread(task);

        assertEquals(List.of("filesystem"), toolNamesSentToModel(),
                "only the allow-listed tool may be advertised to the model");
    }

    @Test
    void anEntryNamingOneMcpActionOffersThatServersHandle() throws Exception {
        startLlmServer(simpleResponse("done"));
        configureProvider();
        // JF-373: the handle is one tool definition for all its actions, so the action entry must offer it.
        ToolRegistryFixture.publishForTest(List.of(new McpServerTool("jf373exec")));
        try {
            var agent = createAgent("narrowed-agent", "test-provider", "test-model");
            // A custom agent reaches an MCP server only once granted it.
            var grant = McpGrants.newRow(agent, "mcp_jf373exec");
            grant.enabled = true;
            grant.save();
            var task = persistTask(agent, "narrowed", "Do it.", Task.Type.IMMEDIATE);
            task.enabledToolNames = "[\"mcp_jf373exec/search_messages\"]";
            task.save();

            JPA.em().getTransaction().commit();
            JPA.em().getTransaction().begin();
            fireOnVirtualThread(task);

            assertEquals(List.of("mcp_jf373exec"), toolNamesSentToModel());
        } finally {
            ToolRegistryFixture.release();
        }
    }

    @Test
    void aToolMarkedForSubagentsOnlyIsNotOfferedToTheFireItself() throws Exception {
        startLlmServer(simpleResponse("done"));
        configureProvider();

        var agent = createAgent("marked-agent", "test-provider", "test-model");
        var task = persistTask(agent, "marked", "Do it.", Task.Type.IMMEDIATE);
        task.enabledToolNames = "[\"subagents:filesystem\",\"datetime\"]";
        task.save();

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        fireOnVirtualThread(task);

        assertEquals(List.of("datetime"), toolNamesSentToModel());
    }

    @Test
    void aListMarkingEveryToolForSubagentsLeavesTheFireNoToolsNotEveryTool() throws Exception {
        startLlmServer(simpleResponse("done"));
        configureProvider();

        var agent = createAgent("all-marked-agent", "test-provider", "test-model");
        var task = persistTask(agent, "all-marked", "Do it.", Task.Type.IMMEDIATE);
        task.enabledToolNames = "[\"subagents:filesystem\"]";
        task.save();

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        fireOnVirtualThread(task);

        assertEquals(List.of(), toolNamesSentToModel());
    }

    @Test
    void withoutAnAllowlistTheAgentsFullToolsetIsOffered() throws Exception {
        startLlmServer(simpleResponse("done"));
        configureProvider();

        var agent = createAgent("open-agent", "test-provider", "test-model");
        var task = persistTask(agent, "unrestricted", "Do it.", Task.Type.IMMEDIATE);

        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        fireOnVirtualThread(task);

        var names = toolNamesSentToModel();
        assertTrue(names.size() > 1,
                "a null allow-list must leave the agent's toolset intact, got: " + names);
        assertTrue(names.contains("filesystem"),
                "baseline for the restricted case: filesystem is offered when unrestricted");
    }

    /** Tool names in the {@code tools} array of the captured chat-completions request. */
    private List<String> toolNamesSentToModel() {
        var body = lastLlmRequest.get();
        assertNotNull(body, "no chat-completions request was captured");
        var root = JsonParser.parseString(body).getAsJsonObject();
        if (!root.has("tools")) return List.of();
        return root.getAsJsonArray("tools").asList().stream()
                .map(t -> t.getAsJsonObject().getAsJsonObject("function").get("name").getAsString())
                .sorted()
                .toList();
    }

    private Task persistTask(Agent agent, String name, String description, Task.Type type) {
        var task = new Task();
        task.agent = agent;
        task.name = name;
        task.description = description;
        task.type = type;
        task.status = Task.Status.PENDING;
        task.createdAt = Instant.now();
        task.updatedAt = Instant.now();
        task.save();
        return task;
    }

    private void startLlmServer(String staticResponse) throws Exception {
        startLlmServer(staticResponse, () -> {});
    }

    private void startLlmServer(String staticResponse, Runnable beforeTheResponse) throws Exception {
        llmServer = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            lastLlmRequest.set(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8));
            beforeTheResponse.run();
            LlmReplyFixture.send(exchange, staticResponse);
        });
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

    /** Run the fire on a virtual thread so its Tx.run calls don't join the test's open transaction. */
    private TaskRun fireOnVirtualThread(Task task) throws Exception {
        var taskId = task.id;
        var resultRef = new AtomicReference<TaskRun>();
        var errorRef = new AtomicReference<Exception>();

        var thread = Thread.ofVirtual().start(() -> {
            try {
                var t = Tx.run(() -> (Task) Task.findById(taskId));
                resultRef.set(TaskExecutor.runTask(t));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "TaskExecutor.runTask should complete within 30s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }

    /** {@link #fireOnVirtualThread(Task)}, adding to {@code events} what the fire logs for {@code agentName}. */
    private TaskRun fireOnVirtualThread(Task task, String agentName,
                                        List<Captured> events) throws Exception {
        var run = new TaskRun[1];
        var failure = new Exception[1];
        events.addAll(EventLogger.captureMatchingForTest(e -> agentName.equals(e.agentId()), _ -> {
            try {
                run[0] = fireOnVirtualThread(task);
            } catch (Exception e) {
                failure[0] = e;
            }
        }));
        if (failure[0] != null) throw failure[0];
        return run[0];
    }

    /** Run {@code r} on a virtual thread (so its inner Tx.run calls don't
     *  collide with the test thread's open transaction) and join. */
    private void onVirtualThread(Runnable r) throws Exception {
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                r.run();
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(10_000);
        assertFalse(thread.isAlive(), "virtual-thread body should complete within 10s");
        if (errorRef.get() != null) throw errorRef.get();
    }

    /** Current persisted status of a task, read in the test thread's tx. */
    private Task.Status taskStatus(Long id) {
        var t = (Task) Task.findById(id);
        return t == null ? null : t.status;
    }

    private List<TaskRunMessage> loadMessages(Long taskRunId) {
        return Tx.run(() -> {
            var raw = TaskRunMessage.find(
                    "taskRun.id = ?1 ORDER BY turnIndex ASC", taskRunId).fetch();
            var typed = new ArrayList<TaskRunMessage>(raw.size());
            for (var row : raw) typed.add((TaskRunMessage) row);
            return typed;
        });
    }
}
