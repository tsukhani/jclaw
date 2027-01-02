package agents;

import models.MessageRole;
import models.TaskRun;
import models.TaskRunMessage;
import org.jspecify.annotations.Nullable;
import play.Logger;
import services.AttachmentService;
import services.BackgroundWork;
import services.EventLogger;
import services.TaskLifecycleEvents;
import services.TaskService;
import services.Tx;
import utils.AppClock;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * {@link AgentExecutionSink} backed by a {@link TaskRun}. Each
 * {@code append...} call writes a {@link TaskRunMessage} row carrying the
 * same data shape AgentRunner currently writes to {@code Message} via
 * {@link ConversationSink}. Lifecycle hooks ({@link #onComplete},
 * {@link #onFailure}) close the TaskRun row with timing, status, and
 * outcome.
 *
 * <p>The caller ({@code TaskExecutor}) creates and
 * persists the {@link TaskRun} row, then wraps it here. This sink does
 * not create or own the TaskRun — it just writes to it. Mirrors the
 * {@link ConversationSink} pattern where the Conversation is constructed
 * by the caller.
 *
 * <p>Each {@code append...} runs in its own short {@link Tx} so the
 * transcript is durable incrementally — a crash mid-fire leaves the
 * already-written turns in the DB rather than the whole fire as an
 * all-or-nothing transaction. The cut-off fire is never run
 * again; the abandoned TaskRun keeps the partial
 * transcript as an audit record.
 *
 * <p>Attachments on user messages are accepted at the interface level
 * but ignored on this sink: task fires don't have external file uploads.
 *
 * <p>Part of JCLAW-21's Tasks foundation.
 */
public final class TaskRunSink implements AgentExecutionSink {

    private final Long taskRunId;
    private final AtomicInteger turnIndex = new AtomicInteger(0);
    private final AtomicBoolean toolRan = new AtomicBoolean(false);

    public TaskRunSink(TaskRun taskRun) {
        if (taskRun == null || taskRun.id == null) {
            throw new IllegalArgumentException(
                    "taskRun must be persisted before being wrapped in TaskRunSink");
        }
        this.taskRunId = taskRun.id;
    }

    public Long taskRunId() {
        return taskRunId;
    }

    /** Whether the fire handed any call to its tool, so running the fire again could repeat what the tool did. */
    public boolean toolRan() {
        return toolRan.get();
    }

    @Override
    public void noteToolOutcome(@Nullable String toolCallId, ToolRegistry.ToolResult.Outcome outcome) {
        if (outcome == ToolRegistry.ToolResult.Outcome.DISPATCHED) toolRan.set(true);
    }

    @Override
    public void appendUserMessage(String content,
                                  @Nullable List<AttachmentService.Input> attachments) {
        // Attachments don't apply to task runs — there's no external upload
        // path that feeds a task fire. The parameter exists on the interface
        // for ConversationSink's benefit.
        appendInTx(new MessageFields(MessageRole.USER, content, null, null, null, null, null, false));
    }

    @Override
    public void appendAssistantMessage(@Nullable String content, @Nullable String toolCalls,
                                       @Nullable String usageJson, @Nullable String reasoning,
                                       boolean truncated) {
        appendInTx(new MessageFields(MessageRole.ASSISTANT, content, toolCalls, null, null,
                usageJson, reasoning, truncated));
    }

    @Override
    public void appendToolResult(@Nullable String toolCallId, String result,
                                 @Nullable String structuredJson) {
        // {@code toolCallId} identifies which assistant tool-call this row
        // answers; matches the data layout that ConversationService.appendToolResult
        // uses (the id goes into the tool_results column).
        appendInTx(new MessageFields(MessageRole.TOOL, result, null, toolCallId, structuredJson,
                null, null, false));
    }

    /** Column-shaped bundle mirroring the {@link TaskRunMessage} write surface. */
    private record MessageFields(MessageRole role, @Nullable String content, @Nullable String toolCalls,
                                  @Nullable String toolResults, @Nullable String toolResultStructured,
                                  @Nullable String usageJson, @Nullable String reasoning,
                                  boolean truncated) {}

    private void appendInTx(MessageFields fields) {
        int idx = turnIndex.getAndIncrement();
        Tx.run(() -> {
            // Locked: H2 takes a row under a run whose delete is not committed yet, and would keep the message with no run.
            var taskRun = TaskService.findRunLocked(taskRunId);
            if (taskRun == null) return null;
            var msg = new TaskRunMessage();
            msg.taskRun = taskRun;
            msg.turnIndex = idx;
            msg.role = fields.role();
            msg.content = fields.content();
            msg.toolCalls = fields.toolCalls();
            msg.toolResults = fields.toolResults();
            msg.toolResultStructured = fields.toolResultStructured();
            msg.usageJson = fields.usageJson();
            msg.reasoning = fields.reasoning();
            msg.truncated = fields.truncated();
            msg.save();
            return null;
        });
    }

    /**
     * Persist a terminal status, tolerating a store that is already gone.
     *
     * <p>JCLAW-1144: db-scheduler interrupts its executor threads at shutdown, and an
     * interrupt inside H2 file I/O closes the store's FileChannel for every caller. The
     * close-out write then fails, and letting that escape replaces the run's real error with
     * an MVStoreException and reaches db-scheduler as "Unhandled exception" plus "Failed
     * while completing execution". Nothing is lost by swallowing it: the row stays RUNNING
     * and BootConsistencyCheck reconciles it to FAILED on the next boot.
     *
     * <p>Swallowed only while shutting down. At any other time a failed close-out write is a
     * real fault and must propagate. Deliberately not an isShuttingDown() early-return: the
     * write usually succeeds even mid-shutdown, and skipping it would discard a terminal
     * status that would have persisted fine.
     *
     * <p>{@code close} answers whether it closed the run, and only that is announced: a close that finds the run gone
     * changes nothing, and one that finds it closed already leaves the announcement to the writer that closed it.
     */
    private void persistTerminalStatus(String what, BooleanSupplier close) {
        try {
            if (close.getAsBoolean()) BackgroundWork.announceTaskRun(taskRunId);
        } catch (RuntimeException e) {
            if (!EventLogger.isShuttingDown()) throw e;
            // play.Logger, not EventLogger: this path exists because the DB is unreachable.
            Logger.warn("TaskRunSink: %s for run %d not persisted during shutdown (%s); "
                    + "BootConsistencyCheck will reconcile it", what, taskRunId, e.toString());
        }
    }

    /**
     * Close the run as {@code status}, with what {@code outcome} writes on it, and answer true; false, changing nothing,
     * when the run is gone or closed already. The row is read under its write lock, held until the commit, so a cancel
     * being saved at the same moment is waited for and then seen (JF-46).
     */
    private boolean close(TaskRun.Status status, Consumer<TaskRun> outcome) {
        return Tx.run(() -> {
            var fresh = TaskService.findRunLocked(taskRunId);
            if (fresh == null || fresh.status != TaskRun.Status.RUNNING) return false;
            fresh.completedAt = AppClock.now();
            fresh.durationMs = Duration.between(fresh.startedAt, fresh.completedAt).toMillis();
            fresh.status = status;
            outcome.accept(fresh);
            fresh.save();
            return true;
        });
    }

    /** Close the run as COMPLETED, unless it was canceled first: the cancel stands. */
    @Override
    public void onComplete(String outputSummary) {
        persistTerminalStatus("completion",
                () -> close(TaskRun.Status.COMPLETED, run -> run.outputSummary = outputSummary));
    }

    /** Close the run as FAILED, unless it was canceled first: the cancel stands. */
    @Override
    public void onFailure(String error) {
        persistTerminalStatus("failure", () -> close(TaskRun.Status.FAILED, run -> run.error = error));
    }

    /**
     * JCLAW-414: close the run as {@link TaskRun.Status#CANCELLED} when its fire bailed on a cancel
     * ({@link agents.RunCancelledException}). The cancel endpoint stamps the row itself for instant UI feedback, so
     * this usually finds the run closed and leaves the endpoint's stamp. {@code announce} publishes
     * {@link TaskLifecycleEvents#BUS_RUN_CANCELLED} when this call is the one that closes the run;
     * a shutdown's cancel passes false.
     */
    public void onCancelled(String note, boolean announce) {
        persistTerminalStatus("cancellation", () -> close(TaskRun.Status.CANCELLED, run -> {
            run.outputSummary = note;
            if (announce) TaskLifecycleEvents.publishRunCancelled(run.task.id, taskRunId);
        }));
    }

    @Override
    public String executionLabel() {
        return "task-run:" + taskRunId;
    }
}
