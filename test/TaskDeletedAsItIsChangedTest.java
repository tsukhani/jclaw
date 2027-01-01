import com.google.gson.JsonParser;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.TaskRunRegistry;
import services.TaskWriteService;
import services.Tx;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * JF-1819: a request that reads a task or a run, and finds it deleted when it comes to change it, as a reminder deletes
 * itself once it is delivered. It is answered as one sent a moment later is.
 */
class TaskDeletedAsItIsChangedTest extends FunctionalTest {

    private Long taskId;

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}"));
        taskId = Tx.run(() -> {
            var task = new Task();
            task.agent = AgentService.create("jf1819-" + UUID.randomUUID().toString().substring(0, 8), "openrouter",
                    "gpt-4.1");
            task.name = "race";
            task.description = "Report.";
            task.type = Task.Type.INTERVAL;
            task.intervalSeconds = 3600L;
            task.status = Task.Status.ACTIVE;
            task.save();
            return task.id;
        });
    }

    @ParameterizedTest
    @CsvSource({"PATCH, ACTIVE", "DELETE, ACTIVE", "cancel, ACTIVE", "pause, ACTIVE", "resume, ACTIVE", "trust, ACTIVE",
            "run, ACTIVE", "run, CANCELLED", "run, LOST", "reenable, CANCELLED", "retry, FAILED", "retry, LOST"})
    void aChangeThatLosesToTheDeleteOfItsTaskIsToldTheTaskIsGone(String action, Task.Status status) {
        inStatus(status);

        var response = RaceFixture.whileSaving(() -> TaskWriteService.deleteWithHistory(Task.findById(taskId)),
                () -> send(action));

        assertGone("This task does not exist: it may have been deleted.", response);
        assertEquals(0, Tx.run(() -> Task.count("id = ?1", taskId)));
    }

    @Test
    void aStopThatLosesToTheDeleteOfItsRunIsToldTheRunIsGone() {
        var runId = runInFlight();

        var response = RaceFixture.whileSaving(() -> TaskWriteService.deleteWithHistory(Task.findById(taskId)),
                () -> POST("/api/task-runs/" + runId + "/cancel", "application/json", ""));

        assertGone("This run does not exist: it may have been deleted.", response);
    }

    /** The delete takes the run's row, then the task's. A request that held the task's would each wait for the other. */
    @ParameterizedTest
    @CsvSource({"run, CANCELLED", "reenable, CANCELLED"})
    void bringingBackATaskWhoseDeleteHasItsRunsButNotYetTheTaskLetsTheDeleteThrough(String action, Task.Status status)
            throws Exception {
        inStatus(status);
        runInFlight();
        assertTrue(TaskRunRegistry.tryClaimTask(taskId), "as the run's fire holds it");
        CompletableFuture<Http.Response> answer;
        try {
            answer = Tx.run(() -> {
                JPA.em().createQuery("DELETE FROM TaskRun r WHERE r.task.id = :id").setParameter("id", taskId)
                        .executeUpdate();
                var sent = RaceFixture.fork(() -> send(action));
                RaceFixture.awaitASessionWaitingOnThisTransaction();
                TaskWriteService.deleteWithHistory(Task.findById(taskId));
                return sent;
            });
            assertGone("This task does not exist: it may have been deleted.", answer.get(10, TimeUnit.SECONDS));
        } finally {
            TaskRunRegistry.releaseTask(taskId);
        }
    }

    private Http.Response send(String action) {
        var path = "/api/tasks/" + taskId;
        return switch (action) {
            case "PATCH" -> PatchFixture.patch(newRequest(), path, "{\"schedule\": \"0 0 9 * * *\"}");
            case "DELETE" -> DELETE(path);
            default -> POST(path + "/" + action, "application/json", "");
        };
    }

    private void inStatus(Task.Status status) {
        Tx.run(() -> {
            Task task = Task.findById(taskId);
            task.status = status;
            task.save();
        });
    }

    private Long runInFlight() {
        return Tx.run(() -> {
            var run = new TaskRun();
            run.task = Task.findById(taskId);
            run.startedAt = Instant.now();
            run.save();
            return run.id;
        });
    }

    private static void assertGone(String message, Http.Response response) {
        assertStatus(404, response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(List.of("not_found", message),
                List.of(body.get("code").getAsString(), body.get("message").getAsString()));
    }
}
