import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import models.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.DB;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.EventLogger;
import services.TaskExecutionHandler;
import services.TaskRunRegistry;
import services.TaskSchedulingServiceTestHooks;
import services.Tx;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * JCLAW-258 functional tests for {@code POST /api/tasks/{id}/retry} —
 * the AC change that extends acceptance from FAILED-only to FAILED-or-LOST.
 *
 * <p>A recording stub stands in for db-scheduler. We verify:
 * <ul>
 *   <li>Retry on a LOST Task transitions to PENDING (the recovery
 *       intent) and resets retryCount/lastError just like FAILED.</li>
 *   <li>Retry on a LOST Task removes the stale {@code scheduled_tasks}
 *       row (operator pre-emption of db-scheduler's auto-recovery).</li>
 *   <li>Retry fires a recurring task at once, not at its next cron time.</li>
 *   <li>Retry continues to work on FAILED (no regression).</li>
 *   <li>Retry on a non-retryable status returns 400.</li>
 * </ul>
 */
class ApiTasksControllerRetryTest extends FunctionalTest {

    private static final String AGENT_NAME = "api-retry-test-agent";

    /** Midnight on 1 January, so its next cron time is never now. */
    static final String YEARLY = "0 0 0 1 1 *";

    private final TaskToolTest.RecordingSchedulerStub stub = new TaskToolTest.RecordingSchedulerStub();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        TaskSchedulingServiceTestHooks.setSchedulerClient(stub.proxy());
        AuthFixture.seedAdminPassword("changeme");
        login();
    }

    @AfterEach
    void teardown() throws Exception {
        TaskSchedulingServiceTestHooks.reset();
        EventLogger.flush();
        truncateScheduledTasks();
    }

    private void login() {
        var resp = POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """);
        assertIsOk(resp);
    }

    private Long seedAgent() {
        var resp = POST("/api/agents", "application/json", """
                {"name": "%s", "modelProvider": "openrouter", "modelId": "gpt-4.1"}
                """.formatted(AGENT_NAME));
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

    /** Apply a Task mutation and commit it before the next HTTP call. */
    private static void mutateAndCommit(Long taskId, Consumer<Task> mutator) {
        Tx.run(() -> {
            var task = (Task) Task.findById(taskId);
            mutator.accept(task);
            task.save();
        });
    }

    @Test
    void retryAcceptsLostStatus() throws Exception {
        var agent = seedAgent();
        var taskId = seedTask(agent, "lost-retry", "every 1h");

        // Set up the LOST shape: status=LOST plus a picked-but-stale
        // scheduled_tasks row (the production invariant for LOST).
        mutateAndCommit(taskId, t -> {
            t.status = Task.Status.LOST;
            t.lastError = "heartbeat stale";
        });
        insertStaleSchedulerRow(taskId);

        var resp = POST("/api/tasks/" + taskId + "/retry", "application/json", "");
        assertIsOk(resp);
        // LOST flips back to the task's alive-state for its type — ACTIVE
        // here because this is an INTERVAL recurring task. retryCount resets,
        // lastError cleared.
        assertContentMatch("\"status\":\"ACTIVE\"", resp);
        assertContentMatch("\"retryCount\":0", resp);
        // lastError serialized as null (not present as a non-null string).
        assertFalse(getContent(resp).contains("\"lastError\":\"heartbeat stale\""),
                "lastError must be cleared on LOST retry");

        // Operator click pre-empts db-scheduler's auto-recovery —
        // forceRemoveStaleRow must have wiped the stale row.
        assertFalse(scheduledTaskRowExists(taskId),
                "retry on LOST must remove the stale scheduled_tasks row");
    }

    @Test
    void retryFiresALostCronTaskNow() throws Exception {
        var taskId = seedTask(seedAgent(), "lost-cron-retry", YEARLY);
        mutateAndCommit(taskId, t -> t.status = Task.Status.LOST);
        insertStaleSchedulerRow(taskId);
        stub.schedules.clear();
        stub.rescheduleReturns = false;

        var before = Instant.now();
        assertIsOk(POST("/api/tasks/" + taskId + "/retry", "application/json", ""));

        assertFalse(scheduledTaskRowExists(taskId), "the stale row must go before the fresh one is armed");
        assertFiredOnceNow(stub, taskId, before);
    }

    @Test
    void retryFiresAFailedCronTaskNow() {
        var taskId = seedTask(seedAgent(), "failed-cron-retry", YEARLY);
        mutateAndCommit(taskId, t -> t.status = Task.Status.FAILED);
        stub.schedules.clear();
        stub.rescheduleReturns = false;

        var before = Instant.now();
        assertIsOk(POST("/api/tasks/" + taskId + "/retry", "application/json", ""));

        assertFiredOnceNow(stub, taskId, before);
    }

    @Test
    void retryOfALostOneShotStillFiringHereLeavesItToThatFire() throws Exception {
        var taskId = seedTask(seedAgent(), "live-retry", "now");
        assertALostTaskStillFiringHereIsLeftToThatFire(stub, taskId, "/api/tasks/" + taskId + "/retry");
    }

    @Test
    void retryOfAPausedTaskSaysNothingRunsUntilItIsResumed() {
        var taskId = seedTask(seedAgent(), "held-retry", YEARLY);
        mutateAndCommit(taskId, t -> {
            t.status = Task.Status.FAILED;
            t.paused = true;
        });

        var resp = POST("/api/tasks/" + taskId + "/retry", "application/json", "");

        assertIsOk(resp);
        assertEquals("Task 'held-retry' is paused, so nothing runs until it is resumed.",
                resp.getHeader(RequestPrincipal.AGENT_NOTE_HEADER));
    }

    @Test
    void retryStillAcceptsFailedStatus() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "failed-retry", "every 1h");

        mutateAndCommit(taskId, t -> {
            t.status = Task.Status.FAILED;
            t.lastError = "permanent: bad config";
        });

        var resp = POST("/api/tasks/" + taskId + "/retry", "application/json", "");
        assertIsOk(resp);
        // Recurring INTERVAL → returns to ACTIVE (alive-state for its type).
        assertContentMatch("\"status\":\"ACTIVE\"", resp);
        assertContentMatch("\"retryCount\":0", resp);
    }

    @Test
    void retryRejectsPendingTask() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "pending-noretry", "every 1h");

        var resp = POST("/api/tasks/" + taskId + "/retry", "application/json", "");
        // Retry is FAILED-or-LOST only; PENDING is not a valid source state.
        assertStatus(400, resp);
    }

    @Test
    void retryEmitsManualRunEventMentioningLost() {
        var agent = seedAgent();
        var taskId = seedTask(agent, "lost-audit", "every 1h");

        mutateAndCommit(taskId, t -> t.status = Task.Status.LOST);

        var events = EventLogger.captureMatchingForTest(e -> AGENT_NAME.equals(e.agentId()),
                _ -> assertIsOk(POST("/api/tasks/" + taskId + "/retry", "application/json", "")));

        long count = events.stream()
                .filter(e -> e.category().equals("TASK_MGMT_MANUAL_RUN") && e.message().contains("was LOST"))
                .count();
        assertEquals(1L, count,
                "expected one audit row noting the LOST source state");
    }

    // === Helpers ===

    static void assertFiredOnceNow(TaskToolTest.RecordingSchedulerStub stub, Long taskId, Instant before) {
        assertEquals(List.of(taskId.toString()), stub.schedules.stream().map(s -> s.instance().getId()).toList());
        var when = stub.schedules.getFirst().when();
        assertTrue(!when.isBefore(before) && !when.isAfter(Instant.now()), "armed for " + when + ", not for now");
    }

    /** The live fire must keep its row and find the task RUNNING, or it never closes it and the task runs again. */
    static void assertALostTaskStillFiringHereIsLeftToThatFire(TaskToolTest.RecordingSchedulerStub stub, Long taskId,
                                                               String url) throws Exception {
        mutateAndCommit(taskId, t -> t.status = Task.Status.LOST);
        insertStaleSchedulerRow(taskId);
        stub.schedules.clear();
        assertTrue(TaskRunRegistry.tryClaimTask(taskId), "test must own the claim it is simulating");
        try {
            var resp = POST(url, "application/json", "");

            assertIsOk(resp);
            assertEquals("RUNNING",
                    JsonParser.parseString(getContent(resp)).getAsJsonObject().get("status").getAsString());
            assertTrue(scheduledTaskRowExists(taskId), "the live fire's row was removed");
            assertEquals(List.of(), stub.schedules);
        } finally {
            TaskRunRegistry.releaseTask(taskId);
        }
    }

    static void insertStaleSchedulerRow(Long taskId) throws Exception {
        // DB.getDataSource() returns Hikari-pooled connections with autoCommit=false
        // (Hibernate-managed). Force autocommit on so the row lands before
        // the controller's separate-connection SELECT.
        try (var conn = DB.getDataSource().getConnection()) {
            conn.setAutoCommit(true);
            try (var ps = conn.prepareStatement(
                    "INSERT INTO scheduled_tasks "
                    + "(task_name, task_instance, execution_time, picked, "
                    + " picked_by, last_heartbeat, version) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, TaskExecutionHandler.TASK_NAME);
                ps.setString(2, taskId.toString());
                ps.setTimestamp(3, Timestamp.from(Instant.now()));
                ps.setBoolean(4, true);
                ps.setString(5, "test-scheduler");
                ps.setTimestamp(6, Timestamp.from(Instant.now().minusSeconds(120)));
                ps.setLong(7, 1L);
                ps.executeUpdate();
            }
        }
    }

    static boolean scheduledTaskRowExists(Long taskId) throws Exception {
        try (var conn = DB.getDataSource().getConnection()) {
            conn.setAutoCommit(true);
            try (var ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM scheduled_tasks "
                    + "WHERE task_name = ? AND task_instance = ?")) {
                ps.setString(1, TaskExecutionHandler.TASK_NAME);
                ps.setString(2, taskId.toString());
                try (var rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getInt(1) > 0;
                }
            }
        }
    }

    static void truncateScheduledTasks() throws Exception {
        try (var conn = DB.getDataSource().getConnection()) {
            conn.setAutoCommit(true);
            try (var ps = conn.prepareStatement(
                    "DELETE FROM scheduled_tasks WHERE task_name = ?")) {
                ps.setString(1, TaskExecutionHandler.TASK_NAME);
                ps.executeUpdate();
            }
        }
    }
}
