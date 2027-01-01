package services;

import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.ExecutionOperations;
import com.github.kagkarlsson.scheduler.task.FailureHandler;
import llm.LlmResilience;
import models.Task;
import models.TaskRun;
import org.jspecify.annotations.Nullable;
import play.Logger;
import utils.AppClock;
import utils.TransientErrorClassifier;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * db-scheduler {@link FailureHandler} for JClaw task fires.
 * Implements the JCLAW-21 retry policy:
 *
 * <ul>
 *   <li>Transient failures (per
 *   {@link TransientErrorClassifier}), other than a {@link NotRetried},
 *   reschedule on the
 *   {@link #BACKOFF_SECONDS backoff schedule} provided
 *   {@code retryCount &lt; min(maxRetries, backoff schedule length)}. A fire that every
 *   provider it asked refused at an open breaker retries no earlier than one of those
 *   breakers admits calls again ({@link LlmResilience#refusedUntil}), and the refusal
 *   still spends a retry, so a provider that stays down still ends the task.</li>
 *   <li>Permanent failures, or transients with retries exhausted,
 *   mark the Task {@link Task.Status#FAILED} and stop the
 *   db-scheduler row — except on a recurring Task, where they end only
 *   the occurrence: the row moves to the next one with a full retry
 *   budget, and the task is paused once {@link #PAUSE_AFTER_KEY}
 *   occurrences have failed in a row.</li>
 * </ul>
 *
 * <h2>Why policy is in its own static method</h2>
 * db-scheduler's {@link ExecutionOperations} is a concrete class
 * with a non-trivial constructor ({@code TaskRepository},
 * {@code SchedulerListeners}, {@code Execution}, {@code Clock}), so the integration
 * surface is awkward to stub from a unit test. The retry-vs-fail
 * decision lives in {@link #decide(Long, Throwable, Instant)} which takes
 * primitives and returns a {@link Decision} record; the
 * {@link #onFailure} method is then a thin shell that translates
 * the decision into the right
 * {@code executionOps.reschedule}/{@code stop} call. Tests target
 * {@code decide} directly.
 *
 * <h2>Backoff schedule (spec)</h2>
 * {@code 30s, 60s, 5m, 15m, 1h} at retry positions 0–4. Position 5
 * and beyond → permanent. {@code Task.maxRetries} (default 3, per
 * the column default) caps shorter than the backoff array when
 * operators want a tighter ceiling. The min of the two governs.
 *
 * <p>Part of JCLAW-21's Tasks foundation. Wired into
 * {@link TaskExecutionHandler}'s {@code Tasks.custom(...)}
 * registration via {@code .onFailure(new JClawFailureHandler())}.
 */
public final class JClawFailureHandler implements FailureHandler<Void> {

    /**
     * Backoff schedule from the JCLAW-21 spec — seconds at retry
     * positions 0..4. Position {@code i} is the delay applied
     * <em>before</em> the {@code (i+1)}th attempt. Beyond position
     * {@code length-1} the failure is permanent.
     */
    static final long[] BACKOFF_SECONDS = {30, 60, 5 * 60, 15 * 60, 60 * 60};

    /** Settings &gt; Tasks: failed scheduled runs in a row that pause a recurring task. Unset or 0 turns it off. */
    public static final String PAUSE_AFTER_KEY = "tasks.pauseAfterFailedOccurrences";

    /** Failed fires' tasks as each fire loaded them, for {@link #onFailure}: db-scheduler hands it only the error. */
    private static final Map<Long, Task> FAILED_FIRES = new ConcurrentHashMap<>();

    /**
     * A fire's failure that is permanent whatever its cause says: the fire already ran a tool, which a retry would
     * run again. Its cause is the failure itself.
     */
    public static final class NotRetried extends RuntimeException {
        public NotRetried(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Outcome of {@link #decide}: retry at the carried instant (transient + retry budget
     * remains), move a recurring Task on to its next occurrence, or stop the scheduler row
     * and mark the Task FAILED.
     */
    public sealed interface Decision permits Decision.Reschedule, Decision.NextOccurrence, Decision.Fail {
        /**
         * Try again at {@code nextRunAt}; the Task returns from RUNNING to its
         * alive state (PENDING one-shot / ACTIVE recurring) with bumped
         * retryCount for the backoff window.
         *
         * @param nextRunAt      when db-scheduler should fire the next
         *                       attempt
         * @param newRetryCount  the bumped {@code Task.retryCount} value to
         *                       persist
         */
        record Reschedule(Instant nextRunAt, int newRetryCount) implements Decision {}

        /**
         * This occurrence of a recurring Task has failed for good; fire again at the next one.
         *
         * @param nextRunAt the Task's next occurrence
         * @param reason    as for {@link Fail#reason}
         */
        record NextOccurrence(Instant nextRunAt, String reason) implements Decision {}

        /**
         * Stop the row and mark Task FAILED.
         *
         * @param reason human-readable reason persisted to the Task's
         *               {@code lastError} column and emitted in the
         *               {@code TASK_FAILED} lifecycle event
         */
        record Fail(String reason) implements Decision {}
    }

    /** Called by the fire of {@code fired} just before it throws, so that {@link #onFailure} can tell an edit made since. */
    static void noteFailed(Task fired) {
        FAILED_FIRES.put(fired.id, fired);
    }

    @Override
    public void onFailure(ExecutionComplete executionComplete,
                          ExecutionOperations<Void> executionOps) {
        var throwable = executionComplete.getCause().orElse(null);
        var instanceId = executionComplete.getExecution().taskInstance.getId();
        Long jclawTaskId = parseTaskId(instanceId);
        if (jclawTaskId == null) {
            EventLogger.warn("task", null, null,
                    "JClawFailureHandler: undecodable task_instance '%s'; stopping row"
                            .formatted(instanceId));
            executionOps.stop();
            return;
        }

        var fired = FAILED_FIRES.remove(jclawTaskId);
        // JF-355: a fire that fails while JClaw stops was cut off, and an interrupted call reads as
        // transient, so deciding here would retry it from the start after boot. Leave the row as it is:
        // TaskDeadExecutionHandler and the boot sweep end it as RestartCutOff says.
        if (EventLogger.isShuttingDown()) {
            // play.Logger, not EventLogger: H2's exit hook may already have closed the database.
            Logger.warn("JClawFailureHandler: task %d failed while JClaw was stopping (%s); not retried, the next "
                    + "start closes it as cut off", jclawTaskId, throwable != null ? throwable.toString() : "no cause");
            return;
        }
        // JCLAW-1144: every branch below writes to the database -- decide() mutates the Task
        // row, and reschedule/stop rewrite the scheduled_tasks row. When db-scheduler
        // interrupts its executor threads at shutdown, an interrupt inside H2 file I/O closes
        // the store for every caller, so all of this fails and escapes as "Failed while
        // completing execution". Contain it: the execution row is left untouched for
        // TaskDeadExecutionHandler on the next boot, which does not run it again.
        try {
            Decision decision = decide(jclawTaskId, throwable, executionComplete.getExecution().executionTime);
            switch (decision) {
                case Decision.Reschedule r ->
                        executionOps.reschedule(executionComplete, r.nextRunAt());
                case Decision.NextOccurrence n ->
                        executionOps.reschedule(executionComplete, n.nextRunAt());
                case Decision.Fail _ -> executionOps.stop();
            }
            if (fired != null) followEditSince(fired, decision);
        } catch (RuntimeException e) {
            if (!EventLogger.isShuttingDown()) throw e;
            // play.Logger, not EventLogger: this path exists because the DB is unreachable.
            Logger.warn("JClawFailureHandler: task %d outcome not recorded during shutdown (%s); "
                    + "the next start closes it as cut off", jclawTaskId, e.toString());
        }
    }

    /**
     * Take up an edit or a cancel that came too late for the failing fire to see, once the row is written: until then an
     * edit cannot arm the task itself. A recurring task keeps its retry, as when the fire does see the edit.
     */
    private static void followEditSince(Task fired, Decision decision) {
        var edited = TaskSchedulingService.editedSince(fired);
        if (edited == null) return;
        boolean keepsItsRetry = decision instanceof Decision.Reschedule && edited.type.recurring()
                && edited.status != Task.Status.CANCELLED;
        if (!keepsItsRetry) TaskSchedulingService.armAfterMidFireEdit(edited);
    }

    /**
     * Pure-ish policy step: read the Task, classify the error, mutate
     * the Task row (retryCount++ on retry, status=FAILED on permanent, or
     * on to the next occurrence for a recurring Task),
     * return the action db-scheduler should take. Lives in its own
     * method so unit tests can drive it without an
     * {@link ExecutionOperations} stub.
     *
     * <p>Side-effects: writes the Task row in its own short
     * transaction. Returns silently with a Fail decision when the
     * Task row can't be loaded (rare — implies someone deleted the
     * Task between the fire start and the failure surface).
     *
     * @param due when the failed fire was due, which a CRON task's next occurrence counts from; null counts from now
     */
    public static Decision decide(Long jclawTaskId, @Nullable Throwable throwable, @Nullable Instant due) {
        boolean isTransient = !(throwable instanceof NotRetried) && TransientErrorClassifier.isTransient(throwable);
        String errorMessage = describeError(throwable);
        int pauseAfter = ConfigService.getInt(PAUSE_AFTER_KEY, 0);
        @Nullable Instant refusedUntil = LlmResilience.refusedUntil(throwable).orElse(null);

        var outcome = Tx.run(() -> mutateAndDecide(jclawTaskId, isTransient, errorMessage, pauseAfter, due,
                refusedUntil));
        if (outcome == null) {
            EventLogger.warn("task", null, null,
                    "JClawFailureHandler: Task id %d disappeared mid-fire; failing"
                            .formatted(jclawTaskId));
            return new Decision.Fail("Task row missing");
        }

        switch (outcome.decision()) {
            case Decision.Reschedule(Instant nextRunAt, int newRetryCount) ->
                    EventLogger.warn("task", outcome.agentName(), null,
                            "Task '%s' transient failure %d/%d, retry in %ds%s: %s"
                                    .formatted(outcome.taskName(), newRetryCount, outcome.budget(),
                                            outcome.waitSecs(),
                                            nextRunAt.equals(refusedUntil)
                                                    ? ", when its provider's circuit breaker admits calls again"
                                                    : "",
                                            errorMessage));
            case Decision.NextOccurrence(_, String reason) when outcome.paused() -> {
                recordFailure(outcome, reason, errorMessage,
                        "; paused after %d failed runs in a row".formatted(outcome.failedOccurrences()));
                OperatorAlerts.onTaskPaused(outcome.task(), outcome.agentName(), outcome.failedOccurrences(),
                        reason, errorMessage);
            }
            case Decision.NextOccurrence(Instant next, String reason) -> {
                recordFailure(outcome, reason, errorMessage, "; next occurrence at " + next);
                OperatorAlerts.onOccurrenceFailed(outcome.task(), outcome.agentName(), reason, errorMessage, next);
            }
            case Decision.Fail(String reason) -> recordFailure(outcome, reason, errorMessage, "");
        }
        return outcome.decision();
    }

    private static void recordFailure(DecideOutcome outcome, String reason, String errorMessage, String suffix) {
        EventLogger.error("task", outcome.agentName(), null,
                "Task '%s' failed (%s) after %d attempt(s): %s%s"
                        .formatted(outcome.taskName(), reason, outcome.attempts(), errorMessage, suffix));
        // JCLAW-21 lifecycle audit: TASK_FAILED, sibling to TASK_STARTED / TASK_COMPLETED
        // in TaskExecutor. Both the classification (permanent vs exhausted) and the raw
        // message go out so dashboards can group by class while still showing what happened.
        TaskLifecycleEvents.recordFailed(outcome.task(), outcome.runForLifecycle(),
                reason, errorMessage);
    }

    /**
     * Logging/lifecycle data surfaced out of the single {@link #decide}
     * transaction. The {@link Task} and {@link TaskRun} are loaded inside the
     * transaction; logging and {@link TaskLifecycleEvents#recordFailed} run
     * after it commits, off the detached entities. {@code budget},
     * {@code waitSecs}, and {@code attempts} carry the precomputed values
     * the log lines need so the post-commit code doesn't re-read the row.
     */
    private record DecideOutcome(Decision decision, Task task, @Nullable TaskRun runForLifecycle,
                                 String taskName, @Nullable String agentName,
                                 int budget, long waitSecs, int attempts,
                                 int failedOccurrences, boolean paused) {}

    /**
     * Single read+write step run inside one transaction: load the Task under its row's lock,
     * classify, mutate (retryCount bump on retry, status=FAILED on permanent,
     * or on to the next occurrence for a recurring Task),
     * and on the terminal path also load the latest TaskRun for the lifecycle
     * event — all against the same persistence context. Returns {@code null}
     * when the Task row is gone.
     *
     * @param refusedUntil when the open breaker that refused every provider of the fire admits calls again, or null
     */
    private static @Nullable DecideOutcome mutateAndDecide(Long jclawTaskId, boolean isTransient, String errorMessage,
                                                           int pauseAfter, @Nullable Instant due,
                                                           @Nullable Instant refusedUntil) {
        var task = TaskService.findLocked(jclawTaskId);
        if (task == null) return null;

        int currentRetry = task.retryCount;
        int budget = Math.min(task.maxRetries, BACKOFF_SECONDS.length);
        String agentName = task.agent != null ? task.agent.name : null;

        if (isTransient && currentRetry < budget) {
            Instant now = AppClock.now();
            Instant backoffAt = now.plusSeconds(BACKOFF_SECONDS[currentRetry]);
            // JF-1448: a retry inside the breaker's open window is refused again, spending a retry on no call at all.
            Instant nextRunAt = refusedUntil != null && refusedUntil.isAfter(backoffAt) ? refusedUntil : backoffAt;
            long waitSecs = roundedSeconds(Duration.between(now, nextRunAt));
            int newRetryCount = currentRetry + 1;
            task.retryCount = newRetryCount;
            task.lastError = errorMessage;
            task.nextRunAt = nextRunAt;
            // Lifecycle: the fire ended (transiently). Return RUNNING → alive
            // (PENDING one-shot / ACTIVE recurring) for the backoff window so the
            // task isn't shown RUNNING while merely waiting to retry; the next
            // attempt re-enters RUNNING via openRunningTaskRun. Guarded on
            // still-RUNNING so a raced operator cancel (→ CANCELLED) is preserved.
            if (task.status == Task.Status.RUNNING) {
                task.status = Task.initialStatusFor(task.type);
            }
            task.save();
            return new DecideOutcome(new Decision.Reschedule(nextRunAt, newRetryCount),
                    task, null, task.name, agentName, budget, waitSecs, newRetryCount, task.failedOccurrences, false);
        }

        // Permanent OR transient-but-exhausted
        String reason = isTransient ? "retries exhausted" : "permanent error";
        var runForLifecycle =
                (TaskRun) TaskRun.find("task.id = ?1 ORDER BY startedAt DESC", jclawTaskId).first();
        Instant next = task.status == Task.Status.CANCELLED ? null : TaskSchedulingService.nextOccurrenceAfterFire(task, due);
        if (next != null) {
            task.retryCount = 0;
            task.lastError = errorMessage;
            task.nextRunAt = next;
            task.failedOccurrences++;
            if (task.status == Task.Status.RUNNING) task.status = Task.Status.ACTIVE;
            task.save();
            // The row still moves on: a paused task's fires are skipped, so resume keeps its cadence.
            // A pause the operator took during this run stands: it keeps its empty reason and sends no pause alert.
            boolean pause = pauseAfter > 0 && task.failedOccurrences >= pauseAfter && !task.paused;
            if (pause) TaskSchedulingService.pause(task.id, pauseReason(task.failedOccurrences, reason, errorMessage));
            return new DecideOutcome(new Decision.NextOccurrence(next, reason), task, runForLifecycle,
                    task.name, agentName, budget, 0L, currentRetry + 1, task.failedOccurrences, pause);
        }

        // A cancel that raced this run stands: read as FAILED, an edit made in the run would arm the task again (JF-50).
        if (task.status != Task.Status.CANCELLED) task.status = Task.Status.FAILED;
        task.lastError = errorMessage;
        task.save();
        return new DecideOutcome(new Decision.Fail(reason), task, runForLifecycle,
                task.name, agentName, budget, 0L, currentRetry + 1, task.failedOccurrences, false);
    }

    /** Half up to the nearest second: a breaker's reopen time falls between seconds, and truncation read 59.97 s as 59. */
    private static long roundedSeconds(Duration wait) {
        return wait.plusMillis(500).toSeconds();
    }

    /** What the Tasks page shows for a task this handler paused. */
    private static String pauseReason(int failedRuns, String reason, String errorMessage) {
        return "Paused after %d scheduled runs in a row failed. Last error (%s): %s"
                .formatted(failedRuns, reason, errorMessage);
    }

    private static String describeError(@Nullable Throwable throwable) {
        if (throwable == null) return "Unknown error";
        var msg = throwable.getMessage();
        return msg != null ? msg : throwable.getClass().getSimpleName();
    }

    /**
     * Decode {@code task_instance} → JClaw Task primary key. Returns
     * null for any malformed value. Same shape
     * {@link TaskExecutionHandler#parseTaskId} uses — duplicated
     * rather than depended on because both classes are at the same
     * layer (db-scheduler integration) and a shared helper would
     * create coupling for a 4-line method.
     */
    private static @Nullable Long parseTaskId(String instanceId) {
        if (instanceId == null || instanceId.isBlank()) return null;
        try {
            return Long.parseLong(instanceId.trim());
        } catch (NumberFormatException _) {
            return null;
        }
    }
}
