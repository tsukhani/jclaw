import com.google.gson.JsonParser;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.EventLogger;
import services.NotificationBus;
import services.TaskLifecycleEvents;
import services.Tx;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * JCLAW-414: functional HTTP tests for {@code POST /api/task-runs/{runId}/cancel}
 * and the {@code runningRunId} field the Tasks list now carries.
 *
 * <p>The cooperative-cancel flag flip is a no-op here (no live fire is
 * executing on a VT for the seeded run), so what these verify is the
 * controller's status-guard + terminal stamp + the list's runningRunId
 * projection. The flag/checkpoint contract itself lives in
 * {@code TaskRunRegistryTest}.
 */
class ApiTasksControllerCancelRunTest extends FunctionalTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        login();
    }

    @AfterEach
    void teardown() {
        EventLogger.flush();
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    private Long seedAgent() {
        var resp = POST("/api/agents", "application/json", """
                {"name": "cancel-run-agent", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                """);
        assertIsOk(resp);
        return Long.parseLong(extractId(getContent(resp)));
    }

    private Long seedTask(Long agentId, String name) {
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "%s", "schedule": "1d"}
                """.formatted(agentId, name));
        assertIsOk(resp);
        return Long.parseLong(extractId(getContent(resp)));
    }

    private static String extractId(String json) {
        var m = Pattern.compile("\"id\":(\\d+)").matcher(json);
        if (!m.find()) throw new AssertionError("no id in: " + json);
        return m.group(1);
    }

    private static Long seedRun(Long taskId, TaskRun.Status status) {
        return Tx.run(() -> {
            var task = (Task) Task.findById(taskId);
            var r = new TaskRun();
            r.task = task;
            r.startedAt = Instant.now();
            if (status != TaskRun.Status.RUNNING) {
                r.completedAt = Instant.now();
                r.durationMs = 0L;
            }
            r.status = status;
            r.save();
            return r.id;
        });
    }

    @Test
    void stoppingARunThatIsGoneSaysSo() {
        assertRefused(404, "not_found", "This run does not exist: it may have been deleted.",
                POST("/api/task-runs/999999/cancel", "application/json", ""));
    }

    @ParameterizedTest
    @EnumSource(value = TaskRun.Status.class, names = "RUNNING", mode = EnumSource.Mode.EXCLUDE)
    void stoppingARunThatHasEndedSaysSoAndLeavesItAsItEnded(TaskRun.Status ended) {
        var runId = seedRun(seedTask(seedAgent(), "ended-run-task"), ended);

        assertRefused(400, "task_state", "This run has already ended (%s).".formatted(ended),
                POST("/api/task-runs/" + runId + "/cancel", "application/json", ""));
        assertEquals(ended, Tx.run(() -> TaskRun.<TaskRun>findById(runId).status));
    }

    private static void assertRefused(int status, String code, String message, Http.Response response) {
        assertStatus(status, response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(List.of("error", code, message), List.of(body.get("type").getAsString(),
                body.get("code").getAsString(), body.get("message").getAsString()));
    }

    @Test
    void cancellingARunAnnouncesItOnceTheCancelHasCommitted() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "announced-cancel-task");
        var runId = seedRun(taskId, TaskRun.Status.RUNNING);
        var heard = new CopyOnWriteArrayList<String>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (!runId.equals(data.get("runId"))) return;
            heard.add(type + " task=" + data.get("taskId") + " status=" + statusInAFreshTx(runId));
        });
        try {
            assertIsOk(POST("/api/task-runs/" + runId + "/cancel", "application/json", ""));

            AwaitFixture.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(
                    List.of(TaskLifecycleEvents.BUS_RUN_CANCELLED + " task=" + taskId + " status=CANCELLED"), heard));
        } finally {
            unsubscribe.run();
        }
    }

    private static TaskRun.Status statusInAFreshTx(Long runId) {
        // A listener runs on the publisher's thread: an event sent before the commit would let Tx.run there join it.
        var status = new AtomicReference<TaskRun.Status>();
        var t = Thread.ofPlatform().start(() -> status.set(Tx.run(() -> ((TaskRun) TaskRun.findById(runId)).status)));
        try {
            t.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return status.get();
    }

    @Test
    void cancelRunningRunStampsCancelled() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "running-run-task");
        var runId = seedRun(taskId, TaskRun.Status.RUNNING);

        var resp = POST("/api/task-runs/" + runId + "/cancel", "application/json", "");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"status\":\"CANCELLED\""),
                "cancel returns the run as CANCELLED: " + getContent(resp));
    }

    @Test
    void listExposesRunningRunIdAndClearsAfterCancel() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "running-id-task");
        var runId = seedRun(taskId, TaskRun.Status.RUNNING);

        // While the run is RUNNING the task carries its id so the UI can show
        // the cancel control.
        var before = getContent(GET("/api/tasks"));
        assertTrue(before.contains("\"runningRunId\":" + runId),
                "list exposes the running run id: " + before);

        assertIsOk(POST("/api/task-runs/" + runId + "/cancel", "application/json", ""));

        // After cancel the run is terminal, so the task no longer advertises it.
        var after = getContent(GET("/api/tasks"));
        assertFalse(after.contains("\"runningRunId\":" + runId),
                "list drops the running run id once canceled: " + after);
    }
}
