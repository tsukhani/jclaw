import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceCurrentlyExecutingException;
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceNotFoundException;
import com.github.kagkarlsson.scheduler.task.CompletionHandler;
import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.ExecutionContext;
import com.github.kagkarlsson.scheduler.task.ExecutionOperations;
import com.github.kagkarlsson.scheduler.task.SchedulableInstance;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Task;
import models.TaskRun;
import org.hibernate.Session;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.EventLogger;
import services.JClawFailureHandler;
import services.LostTaskDetector;
import services.TaskExecutionHandler;
import services.TaskSchedulingService;
import services.TaskSchedulingServiceTestHooks;
import services.Tx;
import tools.TaskTool;
import utils.AppClock;
import utils.CircuitBreakers;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JF-50: an edit of a task's schedule that lands while a fire of it runs is what the task follows once that fire ends,
 * whichever door the edit came through and however the fire ends. The edit itself can change neither the status, which
 * is RUNNING, nor the scheduler row, which the fire holds.
 */
class TaskEditedDuringItsFireTest extends FunctionalTest {

    private static final String MODEL = "jf50-model";
    private static final String NAME = "jf50-task";
    private static final String NINE_DAILY = "0 0 9 * * *";
    private static final String LATER = "2099-06-01T09:00";
    private static final long WAIT_SECONDS = 30;

    /** The two ways a task's schedule is edited. */
    private enum Door { API, TOOL }

    private final CountDownLatch asked = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final SchedulerRow row = new SchedulerRow();
    private volatile boolean modelRefuses;
    private HttpServer llmServer;
    private String provider;
    private Agent agent;

    @BeforeEach
    void setUp() throws IOException {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", this::answerOnceReleased);
        llmServer.start();
        var suffix = UUID.randomUUID().toString().substring(0, 8);
        provider = "jf50-" + suffix;
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models", "[{\"id\":\"" + MODEL + "\",\"name\":\"JF-50\","
                + "\"contextWindow\":100000,\"maxTokens\":4096}]");
        ProviderRegistry.refresh();
        agent = Tx.run(() -> AgentService.create("jf50-" + suffix, provider, MODEL));
        TaskSchedulingServiceTestHooks.setSchedulerClient(row.client());
        TaskExecutionHandler.setSchedulerClient(row.client());
    }

    @AfterEach
    void tearDown() {
        released.countDown();
        TaskSchedulingServiceTestHooks.reset();
        TaskExecutionHandler.setSchedulerClient(null);
        llmServer.stop(0);
        for (var key : new String[] {".baseUrl", ".apiKey", ".models"}) ConfigService.delete("provider." + provider + key);
        CircuitBreakers.remove(LlmResilience.breakerName(provider));
        ProviderRegistry.refresh();
    }

    @ParameterizedTest
    @EnumSource(Door.class)
    void aRunningOneShotMadeRecurringFiresNextOnItsNewScheduleAndIsActive(Door door) throws Exception {
        var task = taskOn("now");

        editDuringItsFire(task, door, NINE_DAILY);

        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
        assertEquals(List.of(TaskRun.Status.COMPLETED), runStatuses(task));
    }

    @ParameterizedTest
    @EnumSource(Door.class)
    void aRunningRecurringTaskMadeOneShotFiresNextAtItsNewTimeAndIsPending(Door door) throws Exception {
        var task = taskOn(NINE_DAILY);

        editDuringItsFire(task, door, LATER);

        assertEquals(List.of(Task.Type.SCHEDULED, Task.Status.PENDING), typeAndStatus(task));
        assertEquals(stored(task).scheduledAt, row.fireAt);
    }

    @Test
    void aRunningOneShotMovedToALaterTimeRunsAgainThen() throws Exception {
        var task = taskOn("now");

        editDuringItsFire(task, Door.TOOL, LATER);

        assertEquals(List.of(Task.Type.SCHEDULED, Task.Status.PENDING), typeAndStatus(task));
        assertEquals(stored(task).scheduledAt, row.fireAt);
    }

    @Test
    void aRunningIntervalTaskGivenANewIntervalWaitsThatLongRatherThanFiringAtOnce() throws Exception {
        var task = taskOn("every 1h");
        var before = AppClock.now();

        editDuringItsFire(task, Door.TOOL, "every 2h");

        assertEquals(List.of(Task.Type.INTERVAL, Task.Status.ACTIVE), typeAndStatus(task));
        var twoHours = Duration.ofHours(2);
        assertFalse(row.fireAt.isBefore(before.plus(twoHours)), "fires at " + row.fireAt);
        assertFalse(row.fireAt.isAfter(AppClock.now().plus(twoHours)), "fires at " + row.fireAt);
    }

    @Test
    void anEditThatLeavesTheScheduleAloneLeavesARunningOneShotToEnd() throws Exception {
        var task = taskOn("now");

        fireAndMeanwhile(task, () -> assertEquals("Task '" + NAME + "' updated.", new TaskTool().execute("""
                {"action":"updateTask","name":"%s","description":"Say more."}""".formatted(NAME), agent)));

        assertEquals(List.of(Task.Type.IMMEDIATE, Task.Status.COMPLETED), typeAndStatus(task));
        assertNull(row.fireAt);
    }

    @Test
    void aTaskCanceledAfterTheEditStaysCanceledWhenItsFireEnds() throws Exception {
        var task = taskOn("now");

        fireAndMeanwhile(task, () -> {
            edit(task, Door.TOOL, NINE_DAILY);
            assertEquals("Task '" + NAME + "' canceled.", new TaskTool().execute("""
                    {"action":"cancelTask","name":"%s"}""".formatted(NAME), agent));
        });

        assertEquals(List.of(Task.Type.CRON, Task.Status.CANCELLED), typeAndStatus(task));
        assertNull(row.fireAt);
    }

    @Test
    void aTaskThatLooksLostWhileItsFireGoesOnTakesUpItsNewScheduleWhenTheFireEnds() throws Exception {
        var task = taskOn("now");

        fireAndMeanwhile(task, () -> {
            LostTaskDetector.markLost(List.of(new LostTaskDetector.StaleRow(task, null)));
            edit(task, Door.API, NINE_DAILY);
            assertEquals(List.of(Task.Type.CRON, Task.Status.LOST), typeAndStatus(task));
        });

        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
    }

    @Test
    void aFireThatFailsAfterItsTaskWasMovedToALaterTimeIsRecordedAndTheTaskRunsThen() throws Exception {
        modelRefuses = true;
        var task = taskOn("now");

        editDuringItsFire(task, Door.API, LATER);

        assertEquals(List.of(TaskRun.Status.FAILED), runStatuses(task));
        assertEquals(List.of(Task.Type.SCHEDULED, Task.Status.PENDING), typeAndStatus(task));
        assertEquals(stored(task).scheduledAt, row.fireAt);
        assertEquals(0, stored(task).retryCount);
    }

    @Test
    void aFireThatFailsAfterItsTaskWasMadeRecurringMovesOnToTheNewSchedule() throws Exception {
        modelRefuses = true;
        var task = taskOn("now");

        editDuringItsFire(task, Door.API, NINE_DAILY);

        assertEquals(List.of(TaskRun.Status.FAILED), runStatuses(task));
        assertEquals(List.of(Task.Type.CRON, Task.Status.ACTIVE), typeAndStatus(task));
        assertNextFire(TaskSchedulingService.nextOccurrence(stored(task)));
    }

    @Test
    void aCheckForAnEditThatCannotReadTheTaskAnswersNoneRatherThanFailTheRun() throws Exception {
        var check = TaskSchedulingService.class.getDeclaredMethod("editedSince", Task.class);
        check.setAccessible(true);
        var task = taskOn("now");
        var fired = stored(task);
        edit(task, Door.TOOL, NINE_DAILY);
        assertEquals(task, ((Task) check.invoke(null, fired)).id);
        var answered = new AtomicReference<@Nullable Object>("not asked");

        // The check joins this transaction, whose connection is gone, so its read fails as one on a lost database does.
        var logged = EventLogger.captureForTest(() -> assertThrows(RuntimeException.class, () -> Tx.run(() -> {
            JPA.em().unwrap(Session.class).doWork(Connection::close);
            answered.set(check.invoke(null, fired));
            return null;
        })));

        assertNull(answered.get());
        assertEquals(1, logged.stream().filter(e -> e.message().startsWith(
                "Task id " + task + ": could not check for a schedule edit made while it ran: ")).count());
    }

    // === Helpers ===

    private void answerOnceReleased(HttpExchange exchange) throws IOException {
        asked.countDown();
        try {
            assertTrue(released.await(WAIT_SECONDS, TimeUnit.SECONDS), "the test never released the model's answer");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        if (!modelRefuses) {
            LlmReplyFixture.send(exchange, """
                    {"choices":[{"index":0,"message":{"role":"assistant","content":"Done."},"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":10,"completion_tokens":5}}""");
            return;
        }
        var refusal = "{\"error\":{\"message\":\"bad request\"}}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(400, refusal.length);
        try (var body = exchange.getResponseBody()) {
            body.write(refusal);
        }
    }

    private Long taskOn(String schedule) {
        new TaskTool().execute("""
                {"action":"createTask","name":"%s","description":"Say hello.","schedule":"%s","delivery":"none"}"""
                .formatted(NAME, schedule), agent);
        return Tx.run(() -> Task.find("name = ?1", NAME).<Task>first().id);
    }

    private void edit(Long taskId, Door door, String schedule) {
        switch (door) {
            case API -> assertIsOk(PatchFixture.patch(newRequest(), "/api/tasks/" + taskId, """
                    {"schedule": "%s"}""".formatted(schedule)));
            case TOOL -> assertEquals("Task '" + NAME + "' updated.", new TaskTool().execute("""
                    {"action":"updateTask","name":"%s","schedule":"%s"}""".formatted(NAME, schedule), agent));
        }
    }

    private void editDuringItsFire(Long taskId, Door door, String schedule) throws Exception {
        fireAndMeanwhile(taskId, () -> {
            edit(taskId, door, schedule);
            assertEquals(Task.Status.RUNNING, stored(taskId).status);
        });
    }

    /** Fires the task as db-scheduler does, runs {@code meanwhile} while its model call waits, and ends the fire. */
    private void fireAndMeanwhile(Long taskId, Runnable meanwhile) throws Exception {
        var instance = new TaskInstance<Void>(TaskExecutionHandler.TASK_NAME, taskId.toString());
        var execution = new Execution(AppClock.now(), instance);
        var ended = new CompletableFuture<Ending>();
        row.picked = true;
        Thread.ofVirtual().start(() -> {
            try {
                ended.complete(new Ending(TaskExecutionHandler.buildTask()
                        .execute(instance, new ExecutionContext(null, execution, null, null)), null));
            } catch (RuntimeException e) {
                ended.complete(new Ending(null, e));
            }
        });
        assertTrue(asked.await(WAIT_SECONDS, TimeUnit.SECONDS), "the fire never called the model");
        meanwhile.run();
        released.countDown();
        var ending = ended.get(WAIT_SECONDS, TimeUnit.SECONDS);
        var now = AppClock.now();
        var operations = row.operations(execution);
        if (ending.completion() != null) {
            ending.completion().complete(ExecutionComplete.success(execution, now, now), operations);
        } else {
            new JClawFailureHandler().onFailure(ExecutionComplete.failure(execution, now, now, ending.failure()), operations);
        }
        assertFalse(row.picked, "the fire kept its scheduler row");
    }

    private record Ending(@Nullable CompletionHandler<Void> completion, @Nullable RuntimeException failure) {}

    private static Task stored(Long taskId) {
        return Tx.run(() -> Task.<Task>findById(taskId));
    }

    private static List<Object> typeAndStatus(Long taskId) {
        var task = stored(taskId);
        return List.of(task.type, task.status);
    }

    private static List<TaskRun.Status> runStatuses(Long taskId) {
        return Tx.run(() -> TaskRun.find("task.id = ?1", taskId).<TaskRun>fetch().stream().map(r -> r.status).toList());
    }

    /** {@code expected} is counted from now, so a 09:00 passing between the fire's end and this call is a day later. */
    private void assertNextFire(@Nullable Instant expected) {
        assertNotNull(expected);
        assertNotNull(row.fireAt, "nothing is scheduled");
        assertTrue(Arrays.asList(expected, expected.minus(Duration.ofDays(1))).contains(row.fireAt),
                "fires at " + row.fireAt + ", expected " + expected);
    }

    /** The one scheduler row a task has, answering as db-scheduler does while a fire holds it. */
    private static final class SchedulerRow {
        private volatile @Nullable Instant fireAt;
        private volatile boolean picked;

        SchedulerClient client() {
            return (SchedulerClient) Proxy.newProxyInstance(SchedulerClient.class.getClassLoader(),
                    new Class<?>[] {SchedulerClient.class}, this::dispatch);
        }

        private @Nullable Object dispatch(Object proxy, Method method, Object @Nullable [] args) {
            return switch (method.getName()) {
                case "scheduleIfNotExists" -> {
                    if (fireAt != null) yield false;
                    fireAt = (Instant) args[1];
                    yield true;
                }
                case "cancel" -> {
                    var id = (TaskInstanceId) args[0];
                    if (picked) throw new TaskInstanceCurrentlyExecutingException(id.getTaskName(), id.getId());
                    if (fireAt == null) throw new TaskInstanceNotFoundException(id.getTaskName(), id.getId());
                    fireAt = null;
                    yield null;
                }
                default -> throw new UnsupportedOperationException(method.getName());
            };
        }

        ExecutionOperations<Void> operations(Execution execution) {
            return new ExecutionOperations<>(null, null, execution, null) {
                @Override public void stop() {
                    fireAt = null;
                    picked = false;
                }

                @Override public void remove() {
                    stop();
                }

                @Override public void reschedule(ExecutionComplete completed, Instant next) {
                    fireAt = next;
                    picked = false;
                }

                @Override public void removeAndScheduleNew(SchedulableInstance<?> next) {
                    throw new UnsupportedOperationException("removeAndScheduleNew");
                }
            };
        }
    }
}
