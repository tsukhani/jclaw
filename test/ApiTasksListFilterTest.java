import com.google.gson.JsonParser;
import models.Agent;
import models.Task;
import models.TaskRun;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.Tx;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The {@code type} and payload-type filters of {@code GET /api/tasks}: the Tasks page sends
 * {@code excludePayloadType=reminder} and its type filter, and /reminders sends
 * {@code payloadType=reminder}.
 */
class ApiTasksListFilterTest extends FunctionalTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
    }

    @Test
    void theTasksListLeavesOutRemindersAndTheRemindersListShowsOnlyThem() {
        var ids = Tx.run(() -> {
            var agent = newAgent("payload-filter-agent");
            return new long[]{
                newTask(agent, "no payload type", Task.Type.IMMEDIATE, null),
                newTask(agent, "a reminder", Task.Type.IMMEDIATE, "reminder"),
                newTask(agent, "a text payload", Task.Type.IMMEDIATE, "text")};
        });

        var tasks = GET("/api/tasks?excludePayloadType=reminder");
        assertIsOk(tasks);
        assertEquals(Set.of(ids[0], ids[2]), Set.copyOf(listedIds(tasks)));
        assertEquals("2", tasks.getHeader("X-Total-Count"));

        var reminders = GET("/api/tasks?payloadType=reminder");
        assertIsOk(reminders);
        assertEquals(List.of(ids[1]), listedIds(reminders));
        assertEquals("1", reminders.getHeader("X-Total-Count"));
    }

    @Test
    void filteringByTypeReturnsOnlyThatType() {
        var ids = Tx.run(() -> {
            var agent = newAgent("type-filter-agent");
            return new long[]{
                newTask(agent, "nightly", Task.Type.CRON, null),
                newTask(agent, "once", Task.Type.IMMEDIATE, null)};
        });

        var resp = GET("/api/tasks?type=cron");
        assertIsOk(resp);
        assertEquals(List.of(ids[0]), listedIds(resp));
        assertEquals("1", resp.getHeader("X-Total-Count"));
    }

    @Test
    void aTaskSaysWhyItsLastRunWasNotDeliveredUntilOneIs() {
        var id = Tx.run(() -> {
            var task = newTask(newAgent("undelivered-agent"), "weekly nudge", Task.Type.CRON, "reminder");
            run(task, "2026-01-05T09:00:00Z", TaskRun.DeliveryStatus.DELIVERED, null);
            run(task, "2026-01-12T09:00:00Z", TaskRun.DeliveryStatus.NOT_DELIVERED, "The bot is disabled.");
            return task;
        });
        assertEquals("The bot is disabled.", undeliveredReason(id));

        Tx.run(() -> run(id, "2026-01-19T09:00:00Z", TaskRun.DeliveryStatus.DELIVERED, null));
        assertNull(undeliveredReason(id));
    }

    private static void run(long taskId, String completedAt, TaskRun.DeliveryStatus delivery, @Nullable String error) {
        var run = new TaskRun();
        run.task = Task.findById(taskId);
        run.startedAt = Instant.parse(completedAt);
        run.completedAt = run.startedAt;
        run.status = TaskRun.Status.COMPLETED;
        run.deliveryStatus = delivery;
        run.deliveryError = error;
        run.save();
    }

    /** The reason the list and the single read both give, or null when both give none. */
    private static @Nullable String undeliveredReason(long taskId) {
        var listed = JsonParser.parseString(getContent(GET("/api/tasks?payloadType=reminder"))).getAsJsonArray()
                .get(0).getAsJsonObject().get("undeliveredReason");
        var single = JsonParser.parseString(getContent(GET("/api/tasks/" + taskId))).getAsJsonObject()
                .get("undeliveredReason");
        assertEquals(listed, single);
        return listed == null || listed.isJsonNull() ? null : listed.getAsString();
    }

    private static List<Long> listedIds(Http.Response resp) {
        var ids = new ArrayList<Long>();
        for (var row : JsonParser.parseString(getContent(resp)).getAsJsonArray()) {
            ids.add(row.getAsJsonObject().get("id").getAsLong());
        }
        return ids;
    }

    private static Agent newAgent(String name) {
        var agent = new Agent();
        agent.name = name;
        agent.modelProvider = "openrouter";
        agent.modelId = "gpt-4.1";
        agent.enabled = true;
        agent.save();
        return agent;
    }

    private static long newTask(Agent agent, String name, Task.Type type, String payloadType) {
        var task = new Task();
        task.agent = agent;
        task.name = name;
        task.type = type;
        task.payloadType = payloadType;
        if (type == Task.Type.CRON) {
            task.status = Task.Status.ACTIVE;
            task.cronExpression = "0 0 9 * * *";
        } else {
            task.status = Task.Status.PENDING;
        }
        task.nextRunAt = Instant.now();
        task.save();
        return task.id;
    }
}
