import agents.AgentRunner;
import models.Agent;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import services.ConversationService;
import services.SubagentRegistry;
import services.TaskFireDeadline;
import services.TaskRunRegistry;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;

/**
 * JCLAW-1567: a task fire and the subagent runs it started. A cancel stops them, and their activity
 * keeps the fire within its idle limit. No {@code Fixtures.deleteDatabase}: every row here is named
 * for this class and test.
 */
class TaskFireSubagentsTest extends TransactionalUnitTest {

    private Long taskRunId;
    private Long childRunId;

    @BeforeEach
    void seed() {
        var suffix = String.valueOf(System.nanoTime() % 1_000_000_000L);
        var agent = agent("tfs-parent-" + suffix, null);
        var task = new Task();
        task.agent = agent;
        task.name = "tfs-task-" + suffix;
        task.type = Task.Type.CRON;
        task.cronExpression = "*/30 * * * *";
        task.status = Task.Status.RUNNING;
        task.save();
        var fire = new TaskRun();
        fire.task = task;
        fire.startedAt = Instant.now();
        fire.status = TaskRun.Status.RUNNING;
        fire.save();
        var child = agent("tfs-child-" + suffix, agent);
        var run = new SubagentRun();
        run.parentAgent = agent;
        run.childAgent = child;
        run.parentTaskRun = fire;
        run.childConversation = ConversationService.create(child, "web", null);
        run.status = SubagentRun.Status.RUNNING;
        run.save();
        taskRunId = fire.id;
        childRunId = run.id;
        // The cancel and the watchdog read these rows on threads of their own.
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    @Test
    void cancellingATaskRunKillsTheSubagentsItStarted() throws Exception {
        var childFuture = new CompletableFuture<AgentRunner.RunResult>();
        TaskRunRegistry.register(taskRunId);
        SubagentRegistry.register(childRunId, childFuture);
        try (var _ = SubagentRegistry.stopWhenTaskRunCancelled(taskRunId)) {
            assertTrue(TaskRunRegistry.requestCancel(taskRunId));

            AwaitFixture.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertTrue(childFuture.isCancelled(), "the subagent the fire was waiting on is stopped"));
            // kill cancels the future before it writes the row, so the row can lag.
            var row = AwaitFixture.await().atMost(Duration.ofSeconds(5)).alias("the child run's row marked KILLED")
                    .until(() -> {
                        JPA.em().clear();
                        return (SubagentRun) SubagentRun.findById(childRunId);
                    }, r -> r.status == SubagentRun.Status.KILLED);
            assertTrue(row.outcome.contains("task run that started it was canceled"), row.outcome);
        } finally {
            SubagentRegistry.unregister(childRunId);
            TaskRunRegistry.unregister(taskRunId);
        }
    }

    @Test
    void aFireWhoseSubagentKeepsWorkingIsNotIdle() throws Exception {
        TaskRunRegistry.register(taskRunId);
        SubagentRegistry.register(childRunId, new CompletableFuture<Void>());
        ScheduledFuture<?> watchdog = null;
        try {
            watchdog = arm(taskRunId, Duration.ofMillis(400), Duration.ZERO);
            // The fire itself records nothing while it waits; only its subagent works, every 50 ms, for three idle
            // limits.
            AwaitFixture.await().pollInterval(Duration.ofMillis(50)).during(Duration.ofMillis(1_200))
                    .atMost(Duration.ofSeconds(5))
                    .failFast("a fire whose subagent works was cut as idle",
                            () -> TaskRunRegistry.isCancelled(taskRunId))
                    .untilAsserted(() -> {
                        SubagentRegistry.touch(childRunId);
                        assertFalse(TaskRunRegistry.isCancelled(taskRunId), "a working subagent keeps its fire alive");
                    });

            AwaitFixture.await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertTrue(
                    TaskRunRegistry.isCancelled(taskRunId),
                    "once the subagent falls silent, the idle limit cuts the fire"));
        } finally {
            TaskFireDeadline.disarm(watchdog, taskRunId);
            SubagentRegistry.unregister(childRunId);
            TaskRunRegistry.unregister(taskRunId);
        }
    }

    private static Agent agent(String name, Agent parent) {
        var agent = new Agent();
        agent.name = name;
        agent.modelProvider = "test-provider";
        agent.modelId = "test-model";
        agent.enabled = true;
        agent.parentAgent = parent;
        agent.save();
        return agent;
    }

    private static ScheduledFuture<?> arm(Long runId, Duration idle, Duration ceiling) throws Exception {
        Method arm = TaskFireDeadline.class.getDeclaredMethod(
                "arm", Long.class, Duration.class, Duration.class, Duration.class);
        arm.setAccessible(true);
        return (ScheduledFuture<?>) arm.invoke(null, runId, idle, ceiling, Duration.ofMillis(25));
    }
}
