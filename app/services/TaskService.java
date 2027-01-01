package services;

import jakarta.persistence.LockModeType;
import models.Agent;
import models.Task;
import models.TaskRun;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;

import java.util.List;

/**
 * JCLAW-153: entity-lookup accessors for the Task domain so controllers route
 * their finder calls through the service layer instead of reaching into raw
 * {@code Entity.findById(...)}. Thin passthroughs that rely on the caller's
 * ambient JPA transaction — no {@link Tx} wrapper — matching
 * {@link AgentService#findById}.
 */
public final class TaskService {

    private TaskService() {}

    public static @Nullable Task findById(Long id) {
        return Task.findById(id);
    }

    /**
     * Task {@code id} as it is stored, its row locked until the caller's transaction ends; null when the task is gone.
     * Whatever ends a fire reads its task with this, so a cancel or an edit being saved at that moment is waited for and
     * then seen, never overwritten (JF-1813). A transaction that locks a run's row as well locks the run's first, the
     * order in which a re-enable and a delete take the two.
     */
    public static @Nullable Task findLocked(Long id) {
        return locked(Task.class, "SELECT t.id FROM Task t WHERE t.id = :id", id);
    }

    /**
     * {@link #findLocked} with its runs in flight locked first, for a caller that then locks or writes one of them: a
     * delete holds the runs as it takes the task, so with the task's lock held here the two would wait for each other.
     */
    public static @Nullable Task findLockedAfterItsRuns(Long id) {
        JPA.em().createQuery("SELECT r.id FROM TaskRun r WHERE r.task.id = :id AND r.status = :running", Long.class)
                .setParameter("id", id).setParameter("running", TaskRun.Status.RUNNING)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
        return findLocked(id);
    }

    /** {@link #findLocked} for a run; its task is not locked with it. */
    public static @Nullable TaskRun findRunLocked(Long id) {
        return locked(TaskRun.class, "SELECT r.id FROM TaskRun r WHERE r.id = :id", id);
    }

    /**
     * The id alone is locked, then the row read: Hibernate locks an entity the session holds without reading it again,
     * skips the lock for the task of a run it has locked, and throws for a row deleted while its lock was waited for.
     */
    private static <T> @Nullable T locked(Class<T> type, String idQuery, Long id) {
        var em = JPA.em();
        var row = em.createQuery(idQuery, Long.class).setParameter("id", id)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
        if (row.isEmpty()) return null;
        var entity = em.find(type, id);
        em.refresh(entity);
        return entity;
    }

    public static TaskRun findRunById(Long id) {
        return TaskRun.findById(id);
    }

    /**
     * JCLAW-153: recurring-task name conflicts for the create path. Returns the
     * tasks sharing {@code name} + {@code agent} whose type is CRON or INTERVAL
     * and status is not CANCELLED — the set {@code ApiTasksController.create}
     * inspects to 409 a duplicate recurring task. Relies on the caller's
     * ambient transaction.
     *
     * <p>Ordered by {@code id} so callers taking {@code getFirst()} report a
     * deterministic conflict (the oldest matching task) rather than an arbitrary
     * one from an unordered fetch.
     */
    public static List<Task> findRecurringConflicts(String name, Agent agent) {
        return Task.find(
                "name = ?1 AND agent = ?2 AND type IN (?3) AND status != ?4 ORDER BY id",
                name, agent, Task.Type.REPEATING, Task.Status.CANCELLED
        ).fetch();
    }
}
