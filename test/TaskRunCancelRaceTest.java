import agents.TaskRunSink;
import agents.TurnCancellation;
import com.google.gson.JsonParser;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.TaskRunRegistry;
import services.Tx;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JF-46: {@code POST /api/task-runs/{id}/cancel} and the end of the run's fire at the same moment. One of them closes the
 * run and the other finds it closed: a run the operator is told was canceled is never one its fire goes on to deliver.
 */
class TaskRunCancelRaceTest extends FunctionalTest {

    private Long runId;

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}"));
        runId = Tx.run(() -> {
            var task = new Task();
            task.agent = AgentService.create("jf46-race-" + UUID.randomUUID().toString().substring(0, 8), "openrouter",
                    "gpt-4.1");
            task.name = "race";
            task.description = "Report.";
            task.type = Task.Type.INTERVAL;
            task.status = Task.Status.RUNNING;
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.startedAt = Instant.now();
            run.save();
            return run.id;
        });
        TaskRunRegistry.register(runId);
    }

    @AfterEach
    void tearDown() {
        TaskRunRegistry.unregister(runId);
    }

    @Test
    void aFireThatEndsWhileItsCancelIsBeingSavedFindsTheRunCanceled() throws Exception {
        var closing = new AtomicReference<CompletableFuture<String>>();
        // What a cancel holds runs on the request's thread as it raises the flag, before it commits.
        try (var _ = TurnCancellation.register(Objects.requireNonNull(TaskRunRegistry.cancelFlag(runId)), () -> {}, () -> {
            closing.set(RaceFixture.fork(() -> {
                sink().onComplete("The report.");
                return statusAndSummary();
            }));
            AwaitFixture.await().untilAsserted(() ->
                    assertTrue(closing.get().isDone() || sessionsWaitingOnALock() > 0, "the fire's close ended or waits"));
            return () -> {};
        })) {
            var response = cancel();

            assertStatus(200, response);
            assertEquals("CANCELLED", JsonParser.parseString(getContent(response)).getAsJsonObject().get("status")
                    .getAsString());
        }
        assertEquals("CANCELLED Canceled by operator", closing.get().get(10, TimeUnit.SECONDS),
                "what the fire reads after its close, which decides whether it delivers");
        assertEquals("CANCELLED Canceled by operator", statusAndSummary());
    }

    @Test
    void aCancelThatArrivesWhileTheRunIsBeingCompletedIsRefusedAndLeavesItCompleted() throws Exception {
        var canceling = new AtomicReference<CompletableFuture<Http.Response>>();
        Tx.run(() -> {
            sink().onComplete("The report.");
            JPA.em().flush();
            canceling.set(RaceFixture.fork(this::cancel));
            RaceFixture.awaitASessionWaitingOnThisTransaction();
        });

        assertStatus(400, canceling.get().get(10, TimeUnit.SECONDS));
        assertEquals("COMPLETED The report.", statusAndSummary());
        assertFalse(TaskRunRegistry.isCancelled(runId), "a refused cancel does not stop the fire");
    }

    private Http.Response cancel() {
        return POST("/api/task-runs/" + runId + "/cancel", "application/json", "");
    }

    private TaskRunSink sink() {
        return new TaskRunSink(Tx.run(() -> (TaskRun) TaskRun.findById(runId)));
    }

    private String statusAndSummary() {
        return Tx.run(() -> {
            TaskRun run = TaskRun.findById(runId);
            return run.status + " " + run.outputSummary;
        });
    }

    private static long sessionsWaitingOnALock() {
        return SeparateTx.run(() -> {
            var waiting = (Number) JPA.em().createNativeQuery(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL").getSingleResult();
            return waiting.longValue();
        });
    }
}
