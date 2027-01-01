import com.google.gson.JsonParser;
import models.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.EventLogger;
import services.Tx;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Functional HTTP tests for the task lifecycle endpoints under {@code /api/tasks/{id}}.
 * Mirrors the {@code ApiTasksControllerUpdateTest} setup pattern.
 */
class ApiTasksControllerLifecycleTest extends FunctionalTest {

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
        var resp = POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """);
        assertIsOk(resp);
    }

    private Long seedAgent() {
        var resp = POST("/api/agents", "application/json", """
                {"name": "task-lifecycle-agent", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                """);
        assertIsOk(resp);
        return Long.parseLong(extractId(getContent(resp)));
    }

    private Long seedTask(Long agentId, String name, String schedule) {
        var resp = POST("/api/tasks", "application/json", """
                {"agentId": %d, "name": "%s", "schedule": "%s"}
                """.formatted(agentId, name, schedule));
        assertIsOk(resp);
        return Long.parseLong(extractId(getContent(resp)));
    }

    private static String extractId(String json) {
        var m = Pattern.compile("\"id\":(\\d+)").matcher(json);
        if (!m.find()) throw new AssertionError("no id in: " + json);
        return m.group(1);
    }

    @ParameterizedTest(name = "{0}OnATaskThatIsGoneSaysSo")
    @ValueSource(strings = {"cancel", "pause", "resume", "run", "reenable", "retry", "trust"})
    void anActionOnATaskThatIsGoneSaysSo(String action) {
        assertRefused(404, "not_found", "This task does not exist: it may have been deleted.",
                POST("/api/tasks/999999/" + action, "application/json", ""));
    }

    @ParameterizedTest(name = "{0}OnA{1}TaskNamesItsState")
    @CsvSource(delimiter = '|', value = {
            "cancel   | RUNNING   | Only a PENDING or ACTIVE task can be canceled, and this one is RUNNING.",
            "cancel   | CANCELLED | Only a PENDING or ACTIVE task can be canceled, and this one is CANCELLED.",
            "pause    | COMPLETED | Only a PENDING or ACTIVE task can be paused, and this one is COMPLETED.",
            "resume   | LOST      | Only a PENDING or ACTIVE task can be resumed, and this one is LOST.",
            "reenable | ACTIVE    | Only a CANCELLED task can be re-enabled, and this one is ACTIVE.",
            "reenable | COMPLETED | Only a CANCELLED task can be re-enabled, and this one is COMPLETED.",
            "retry    | PENDING   | Only a FAILED or LOST task can be retried, and this one is PENDING.",
            "retry    | CANCELLED | Only a FAILED or LOST task can be retried, and this one is CANCELLED."
    })
    void anActionOnATaskInAnotherStateNamesThatStateAndChangesNothing(String action, Task.Status status, String message) {
        var taskId = seedTask(seedAgent(), action + "-refused", "every 1h");
        Tx.run(() -> {
            Task task = Task.findById(taskId);
            task.status = status;
            task.save();
        });

        assertRefused(400, "task_state", message,
                POST("/api/tasks/" + taskId + "/" + action, "application/json", ""));
        assertEquals(status, Tx.run(() -> Task.<Task>findById(taskId).status));
    }

    // --- cancel ---

    @Test
    void cancelTransitionsPendingToCancelled() {
        var agentId = seedAgent();
        var taskId = seedTask(agentId, "cancel-me", "every 1h");

        var resp = POST("/api/tasks/" + taskId + "/cancel", "application/json", "");
        assertIsOk(resp);
        assertTrue(getContent(resp).contains("\"status\":\"CANCELLED\""),
                "task must report CANCELLED: " + getContent(resp));
    }

    // --- pause ---

    @Test
    void pauseSucceedsForPendingTask() {
        var agentId = seedAgent();
        var taskId = seedTask(agentId, "pause-me", "every 1h");
        var resp = POST("/api/tasks/" + taskId + "/pause", "application/json", "");
        assertIsOk(resp);
    }

    // --- resume ---

    @Test
    void resumeSucceedsForPendingTask() {
        var agentId = seedAgent();
        var taskId = seedTask(agentId, "resume-me", "every 1h");
        // Pause first then resume — exercises both flag flips.
        assertIsOk(POST("/api/tasks/" + taskId + "/pause", "application/json", ""));
        var resp = POST("/api/tasks/" + taskId + "/resume", "application/json", "");
        assertIsOk(resp);
    }

    @Test
    void resumeClearsTheFailedRunCountAndThePauseReason() {
        var agentId = seedAgent();
        var taskId = seedTask(agentId, "paused-by-failures", "every 1h");
        Tx.run(() -> {
            var t = (Task) Task.findById(taskId);
            t.failedOccurrences = 3;
            t.paused = true;
            t.pauseReason = "Paused after 3 scheduled runs in a row failed. Last error (permanent error): boom";
            t.save();
            return null;
        });

        var resp = POST("/api/tasks/" + taskId + "/resume", "application/json", "");

        assertIsOk(resp);
        var body = JsonParser.parseString(getContent(resp)).getAsJsonObject();
        assertFalse(body.get("paused").getAsBoolean());
        assertEquals(0, body.get("failedOccurrences").getAsInt());
        assertTrue(body.get("pauseReason").isJsonNull(), body::toString);
        var stored = Tx.run(() -> {
            var t = (Task) Task.findById(taskId);
            return t.failedOccurrences + ":" + t.paused + ":" + t.pauseReason;
        });
        assertEquals("0:false:null", stored);
    }

    // --- reenable ---

    @Test
    void reenableRevivesCancelledRecurringTaskToActive() {
        var agentId = seedAgent();
        var taskId = seedTask(agentId, "reenable-me", "every 1h");
        // Cancel first so the task is in the only state reenable accepts.
        assertIsOk(POST("/api/tasks/" + taskId + "/cancel", "application/json", ""));

        var resp = POST("/api/tasks/" + taskId + "/reenable", "application/json", "");
        assertIsOk(resp);
        // Recurring (INTERVAL) revives to ACTIVE; the schedule is re-armed.
        assertTrue(getContent(resp).contains("\"status\":\"ACTIVE\""),
                "re-enabled recurring task must report ACTIVE: " + getContent(resp));
    }

    private static void assertRefused(int status, String code, String message, Http.Response response) {
        assertStatus(status, response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(List.of("error", code, message), List.of(body.get("type").getAsString(),
                body.get("code").getAsString(), body.get("message").getAsString()));
    }
}
