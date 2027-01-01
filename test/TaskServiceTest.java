import jakarta.persistence.LockModeType;
import models.Agent;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.DB;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.TaskService;
import services.Tx;

import java.sql.SQLException;
import java.time.Instant;

/** JF-1813: {@link TaskService#findLocked} answers the stored task and holds its row, whatever the session has read. */
class TaskServiceTest extends UnitTest {

    private Long taskId;
    private Long runId;

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        Tx.run(() -> {
            var agent = new Agent();
            agent.name = "find-locked";
            agent.modelProvider = "test-provider";
            agent.modelId = "test-model";
            agent.save();
            var task = new Task();
            task.agent = agent;
            task.name = "find-locked";
            task.description = "Say hello.";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.RUNNING;
            task.nextRunAt = Instant.now();
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.startedAt = Instant.now();
            run.status = TaskRun.Status.RUNNING;
            run.save();
            taskId = task.id;
            runId = run.id;
        });
    }

    @Test
    void aTaskTheTransactionHasReadIsReadAgainUnderTheLock() {
        Tx.run(() -> {
            assertEquals(Task.Status.RUNNING, ((Task) Task.findById(taskId)).status);
            SeparateTx.run(() -> {
                Task task = Task.findById(taskId);
                task.status = Task.Status.CANCELLED;
                task.save();
            });

            assertEquals(Task.Status.CANCELLED, TaskService.findLocked(taskId).status);
            assertTrue(isLocked());
        });
    }

    /** Hibernate takes the task of a run it reads with a lock for locked as well, though it locks the run's row alone. */
    @Test
    void aTaskReadThroughALockedRunIsLockedAsWell() {
        Tx.run(() -> {
            JPA.em().find(TaskRun.class, runId, LockModeType.PESSIMISTIC_WRITE);
            assertFalse(isLocked());

            TaskService.findLocked(taskId);

            assertTrue(isLocked());
        });
    }

    @Test
    void aTaskDeletedWhileItsLockIsWaitedForIsGone() {
        var found = RaceFixture.whileSaving(() -> {
            JPA.em().createQuery("DELETE FROM TaskRun").executeUpdate();
            JPA.em().createQuery("DELETE FROM Task").executeUpdate();
        }, () -> Tx.run(() -> TaskService.findLocked(taskId) != null));

        assertFalse(found);
    }

    private boolean isLocked() {
        try (var connection = DB.getDataSource().getConnection();
             var lock = connection.prepareStatement("SELECT id FROM task WHERE id = ? FOR UPDATE NOWAIT")) {
            lock.setLong(1, taskId);
            try (var row = lock.executeQuery()) {
                assertTrue(row.next());
                return false;
            } finally {
                connection.rollback();
            }
        } catch (SQLException _) {
            return true;
        }
    }
}
