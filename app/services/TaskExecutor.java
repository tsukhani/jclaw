package services;

import agents.AgentRunner;
import agents.RunCancelledException;
import agents.TaskRunSink;
import jakarta.persistence.LockModeType;
import llm.LlmTypes;
import models.Agent;
import models.MessageRole;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.search.LuceneIndexer;
import tools.MessageTool;
import utils.AppClock;
import utils.GsonHolder;

import java.lang.ScopedValue.CallableOp;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Orchestrates one fire of a {@link Task}. Creates the {@link TaskRun},
 * wraps it in a {@link TaskRunSink}, drives the agent loop via
 * {@link AgentRunner#runForTask}, and on success routes the assistant's
 * final reply through {@link DeliveryDispatcher#dispatchTaskDelivery} when the
 * Task has a {@link Task#delivery} spec configured.
 *
 * <p>The TaskRun row is created in its own short transaction so
 * db-scheduler's heartbeat monitor and the monitoring UI can observe a
 * row in {@code RUNNING} state even if the body throws partway through.
 * Each {@code sink.append...} call inside {@link TaskRunSink} commits
 * its own short Tx as well, so a crash mid-fire leaves the
 * already-written turns visible in the abandoned TaskRun rather than
 * rolling back the whole transcript.
 *
 * <p>The agent loop runs <em>outside</em> any JPA transaction —
 * {@link AgentRunner#runForTask} does its own short Tx around each
 * persistence write but releases the JDBC connection during the LLM
 * call and tool execution. This matters because a single task fire
 * can spend tens of seconds on the wire; holding a connection through
 * would starve the connection pool.
 *
 * <p>Part of JCLAW-21's Tasks foundation. Caller is
 * {@link TaskExecutionHandler}, the db-scheduler {@code Job} body that
 * fires when a {@link Task}'s scheduled time arrives.
 */
public final class TaskExecutor {

    private TaskExecutor() {}

    /**
     * Per-task cap on persisted run history. Only the most recent
     * {@code MAX_RUNS_PER_TASK} fires of any single Task are retained; older
     * {@code task_run} rows (and their transcripts) are pruned right after each
     * new run opens, so a frequently-recurring task can't grow the table
     * without bound. Operators keep recent per-fire history; durable audit
     * lives in the structured event log, not the transcript.
     */
    public static final int MAX_RUNS_PER_TASK = 10;

    /** What the log says canceled a fire whose run is gone. */
    private static final String TASK_DELETED = "canceled: its task was deleted";

    private static final String CANCELED_BY_OPERATOR = "canceled by operator";

    /** What a test runs in a fire: before its run is registered, and ahead of the read that checks the run is there. */
    private record RunCheckHooks(Runnable beforeRegister, Runnable beforeRead) {}

    private static final ScopedValue<RunCheckHooks> RUN_CHECK_HOOKS_FOR_TEST = ScopedValue.newInstance();

    /**
     * Resolved-in-Tx capture of the task fields the agent loop needs.
     * Pulling them out in a short transaction guarantees the
     * eager-loaded {@link Task#agent} reference is materialized before
     * the outer body crosses a Tx boundary — the agent loop reads
     * {@code agent.name}, {@code agent.modelProvider}, etc. on what
     * may be a detached entity once the surrounding Tx commits, but
     * those are primitive/String fields that remain accessible.
     */
    private record PreparedFire(Agent agent, String userPrompt, @Nullable Set<String> allowedTools, String taskName,
                                @Nullable String modelProvider, @Nullable String modelId) {}

    /**
     * Test seam: run {@code body} with {@code beforeRegister} run by each fire on this thread once its run is open and
     * before a delete can find the fire, and {@code beforeRead} run ahead of the fire's read of whether its run is still
     * there, in that read's transaction. A test deletes the task in between, or fails the read.
     * {@code CapabilityRulesTest} fails the build if {@code app/} calls it.
     */
    public static <T extends @Nullable Object, X extends Throwable> T callWithRunCheckHooksForTest(
            Runnable beforeRegister, Runnable beforeRead, CallableOp<T, X> body) throws X {
        return ScopedValue.where(RUN_CHECK_HOOKS_FOR_TEST, new RunCheckHooks(beforeRegister, beforeRead)).call(body);
    }

    /**
     * Run one fire of {@code task} and return the persisted TaskRun.
     * The returned TaskRun has a terminal status,
     * a populated {@code outputSummary} on success / {@code error} on
     * failure, and — on success when {@link Task#delivery} is set — a
     * populated {@code deliveryStatus} / {@code deliveryTarget} /
     * {@code deliveryError} reflecting the result of dispatching
     * {@code outputSummary} through {@link DeliveryDispatcher#dispatchTaskDelivery}
     * (see {@link #dispatchDelivery}). Delivery failure does NOT fail
     * the TaskRun — the body succeeded; only the post-completion push
     * to the configured channel did not.
     */
    public static @Nullable TaskRun runTask(Task task) {
        Objects.requireNonNull(task, "task");
        if (task.id == null) {
            throw new IllegalArgumentException("task must be persisted before being run");
        }

        // Open the TaskRun in RUNNING state before any LLM/tool work so
        // observers (monitoring UI, db-scheduler heartbeat) see a row to
        // attach to even if the body throws partway through.
        var runOpt = openRunningTaskRun(task);
        if (runOpt.isEmpty()) {
            EventLogger.warn("task", null, null,
                    "TaskExecutor.runTask: Task id %d disappeared between handler resolution and TaskRun creation; skipping"
                            .formatted(task.id));
            return null;
        }
        final TaskRun run = runOpt.orElseThrow();

        // After the run commits, so a prune hiccup never fails the fire that just opened.
        pruneRunHistory(task.id);

        // JCLAW-414: register the in-flight run so an operator cancel
        // (POST /api/task-runs/{id}/cancel) can flip its cooperative-
        // cancellation flag, which the tool loop polls at its checkpoints.
        // The finally below clears the slot on every terminal outcome —
        // normal completion, failure (rethrown), or cancel.
        if (RUN_CHECK_HOOKS_FOR_TEST.isBound()) RUN_CHECK_HOOKS_FOR_TEST.get().beforeRegister().run();
        TaskRunRegistry.register(run.id, task.id, run.task.agent != null ? run.task.agent.id : null);
        // JCLAW-803: bound this fire so a wedged agent loop can't run forever
        // (db-scheduler can't see a hung-but-heartbeating fire). On an idle limit
        // or the ceiling the watchdog flips the same cooperative-cancel flag the
        // operator-cancel path uses; disarmed in the finally on any exit.
        final var deadline = TaskFireDeadline.arm(run.id);
        try (var _ = SubagentRegistry.stopWhenTaskRunCancelled(run.id)) {
            var sink = new TaskRunSink(run);
            // Once registered, not before: a delete that commits from here on finds this fire and cancels it, and one
            // that committed earlier could not, so only a check made now misses neither (JF-945).
            if (!runIsStillThere(task, sink)) return run;

            // JCLAW-21: lifecycle audit — TASK_STARTED bookmark. Operator
            // monitoring (JCLAW-22) reads these to render "running" pills
            // without depending on the heartbeat to catch up. Sibling
            // events COMPLETED (below) and FAILED (in JClawFailureHandler)
            // bracket the fire.
            TaskLifecycleEvents.recordStarted(task, run);
            BackgroundWork.announceTaskRun(run.id);

            sink.onStart();

            // Reminder short-circuit: payloadType="reminder" tasks are
            // operator-visible nudges, not agent work. The description IS the
            // delivered text verbatim — no LLM round, no tool loop, no
            // transcript turns. Closing the TaskRun with the description as
            // outputSummary keeps the monitoring UI consistent (a one-row run
            // whose content is the reminder body) and lets dispatchDelivery
            // route the same string through {@link ReminderDispatcher}.
            if (isReminder(task)) {
                String body = task.description != null && !task.description.isBlank()
                        ? task.description : task.name;
                sink.onComplete(body);
                return finalizeRun(task, run);
            }

            if (!driveAgentLoop(task, sink)) {
                return run;
            }

            return finalizeRun(task, run);
        } finally {
            TaskFireDeadline.disarm(deadline, run.id);
            TaskRunRegistry.unregister(run.id);
        }
    }

    /**
     * Whether the run {@code sink} writes to is still there, so the fire may go on. A fire that finds it gone lost it to
     * a delete of its task or its agent and has nothing to undo: what it wrote went with the run. One that cannot read
     * it cancels itself, since it could otherwise call the model for a deleted agent until its time limit; while JClaw
     * stops, it is left for the next boot as any other fire is.
     */
    private static boolean runIsStillThere(Task task, TaskRunSink sink) {
        var runId = sink.taskRunId();
        try {
            boolean there = Boolean.TRUE.equals(Tx.run(() -> {
                if (RUN_CHECK_HOOKS_FOR_TEST.isBound()) RUN_CHECK_HOOKS_FOR_TEST.get().beforeRead().run();
                return TaskRun.count("id = ?1", runId) > 0;
            }));
            if (!there) logCancel(runId, TASK_DELETED);
            return there;
        } catch (RuntimeException e) {
            if (EventLogger.isShuttingDown()) return leaveForNextBoot(task, sink, e.toString());
            EventLogger.warn("task", null, null,
                    "TaskExecutor.runTask: task run %d canceled: could not check that its task still exists: %s"
                            .formatted(runId, e.getMessage()));
            sink.onCancelled("Canceled: could not check that its task still exists", true);
            // Nothing of the task ran and nobody canceled it, so a one-shot waits to be armed again.
            leaveRunning(task.id, Task.initialStatusFor(task.type));
            return false;
        }
    }

    private static void logCancel(Long taskRunId, String cause) {
        EventLogger.info("task", null, null, "TaskExecutor.runTask: task run %d %s".formatted(taskRunId, cause));
    }

    /**
     * True when the task's {@code payloadType} marks it as a reminder.
     * Stable single-point check so the firing-time branch and the
     * delivery-time routing decision can stay in lockstep without
     * comparing strings in two places.
     */
    public static boolean isReminder(Task task) {
        return task != null && "reminder".equalsIgnoreCase(task.payloadType);
    }

    /**
     * JCLAW-260: resolve the user prompt for an agent fire. A blank
     * description falls back to the task name.
     * For a genuine agent task an ordered step list in {@code description}
     * is flattened into a numbered prompt via
     * {@link TaskSteps#flattenForPrompt}. {@code noAgent} tasks (a shell
     * script, or a verbatim-delivery body) are exempt — their description
     * is used as-is, never numbered. Reminders never reach here; they
     * short-circuit in {@link #runTask} with their description delivered
     * verbatim.
     */
    public static String resolveAgentPrompt(Task task) {
        if (task.description == null || task.description.isBlank()) return task.name;
        var prompt = task.noAgent ? task.description : TaskSteps.flattenForPrompt(task.description);
        return appendToolDeliveryDirective(prompt, task);
    }

    /**
     * JCLAW-419: when the task declares {@code tool:<name>} delivery, append a
     * deterministic instruction so the agent actually calls that tool to deliver
     * its output — making the typed {@code delivery} field <em>drive</em>
     * execution rather than merely label it. Only agent tasks are affected:
     * {@code noAgent} tasks (script / verbatim) and reminders don't run a tool
     * loop, and CHANNEL / NONE delivery are handled post-run by
     * {@link #dispatchDelivery} (the dispatcher) or not at all.
     */
    private static String appendToolDeliveryDirective(String prompt, Task task) {
        if (task.noAgent || isReminder(task)) return prompt;
        var spec = DeliverySpec.parse(task.delivery);
        if (spec.kind() != DeliverySpec.Kind.TOOL || spec.resolvedTool().isBlank()) return prompt;
        return prompt + "\n\nWhen you have produced the final output, deliver it by calling the `"
                + spec.tool() + "` tool.";
    }

    /**
     * Open the TaskRun in RUNNING state. The re-query can race with deletion
     * (Fixtures.deleteDatabase in tests, or an operator cancel + delete in
     * prod) — return {@link Optional#empty()} so {@link #runTask} skips the fire
     * and returns null.
     */
    private static Optional<TaskRun> openRunningTaskRun(Task task) {
        return Tx.run(() -> {
            var resolvedTask = (Task) Task.findById(task.id);
            if (resolvedTask == null) return Optional.<TaskRun>empty();
            // Documented lifecycle: a one-shot (PENDING) or recurring (ACTIVE)
            // task — or a re-fired LOST one — enters RUNNING for the duration of
            // the fire, so the Status pill and LostTaskDetector observe it. Flip
            // only alive/lost states; a task canceled in the race window between
            // the handler's CANCELLED check and here stays CANCELLED (the run we
            // open is reconciled by the normal completion path).
            // A bulk UPDATE, so the condition is on the stored status: a save would
            // write RUNNING over a cancel committed since this entity was loaded.
            JPA.em().createQuery("UPDATE Task t SET t.status = :running, t.updatedAt = :now "
                            + "WHERE t.id = :id AND t.status IN :alive")
                    .setParameter("running", Task.Status.RUNNING)
                    .setParameter("now", AppClock.now())
                    .setParameter("id", resolvedTask.id)
                    .setParameter("alive", List.of(Task.Status.PENDING, Task.Status.ACTIVE, Task.Status.LOST))
                    .executeUpdate();
            JPA.em().refresh(resolvedTask);
            var r = new TaskRun();
            r.task = resolvedTask;
            r.startedAt = AppClock.now();
            r.status = TaskRun.Status.RUNNING;
            var report = TaskRunReports.claimForNewRun(resolvedTask.id);
            if (report != null) {
                r.reportConversationId = report.conversationId();
                r.reportOwnerInitiated = report.ownerInitiated();
                r.ranFromConversationId = report.conversationId();
            }
            r.save();
            return Optional.of(r);
        });
    }

    /**
     * Close a recurring task's occurrence: back to ACTIVE when still RUNNING, and a full retry budget
     * for the next one, since the budget is per occurrence rather than for the task's lifetime. A
     * completed run also ends the task's run of failed occurrences.
     */
    private static void completeOccurrence(Long taskId) {
        Tx.run(() -> {
            var fresh = TaskService.findLocked(taskId);
            if (fresh == null) return null;
            fresh.retryCount = 0;
            fresh.failedOccurrences = 0;
            if (fresh.status == Task.Status.RUNNING) fresh.status = Task.Status.ACTIVE;
            fresh.save();
            return null;
        });
    }

    /**
     * Transition a task <em>out</em> of {@link Task.Status#RUNNING} to
     * {@code to}, but only while it is still RUNNING — so a concurrent operator
     * action that raced this fire (e.g. cancel → {@link Task.Status#CANCELLED})
     * is never clobbered. Its own short Tx; the canonical close-out for every
     * non-crash exit of a fire (success, cancel; the transient/permanent-fail
     * exits live in {@link JClawFailureHandler}).
     * Public so a focused unit test can exercise the guard directly.
     */
    public static void leaveRunning(Long taskId, Task.Status to) {
        leaveRunning(taskId, _ -> to);
    }

    /** {@link #leaveRunning(Long, Task.Status)} for the task {@code fired} was loaded from, once its run is canceled. */
    private static void leaveCanceledRun(Task fired) {
        leaveRunning(fired.id, now -> TaskSchedulingService.statusAfterCanceledRun(fired, now));
    }

    private static void leaveRunning(Long taskId, Function<Task, Task.Status> to) {
        Tx.run(() -> {
            var fresh = TaskService.findLocked(taskId);
            if (fresh != null && fresh.status == Task.Status.RUNNING) {
                fresh.status = to.apply(fresh);
                fresh.save();
            }
            return null;
        });
    }

    /**
     * Cap {@code taskId}'s persisted run history at {@link #MAX_RUNS_PER_TASK}
     * most recent fires: delete the transcript rows first (FK order), then the
     * run rows, keeping the newest by {@code startedAt} ({@code id} as a stable
     * tiebreaker for same-instant fires). Best-effort — runs in its own short
     * transaction and swallows-with-warn any failure, since this is housekeeping
     * that must never break the fire that triggered it. Public so a focused unit
     * test can exercise the cap without driving a full agent loop.
     */
    public static void pruneRunHistory(Long taskId) {
        try {
            Tx.run(() -> {
                var em = JPA.em();
                @SuppressWarnings("unchecked")
                List<Long> keepIds = em.createQuery(
                        "SELECT r.id FROM TaskRun r WHERE r.task.id = :tid "
                                + "ORDER BY r.startedAt DESC, r.id DESC")
                        .setParameter("tid", taskId)
                        .setMaxResults(MAX_RUNS_PER_TASK)
                        .getResultList();
                if (keepIds.size() < MAX_RUNS_PER_TASK) return null;
                ToolImageDeletion.deleteForTaskRunsAfterCommit("r.task.id = :tid AND r.id NOT IN :keep",
                        q -> q.setParameter("tid", taskId).setParameter("keep", keepIds));
                SubagentRegistry.deleteRunsStartedBy("r.task.id = :tid AND r.id NOT IN :keep",
                        q -> q.setParameter("tid", taskId).setParameter("keep", keepIds));
                // JCLAW-673: collect the pruned transcript ids first so their
                // TASK_RUN_MESSAGE full-text docs can be evicted — the bulk JPQL
                // DELETE below never fires TaskRunMessage.@PostRemove.
                List<Long> prunedMessageIds = em.createQuery(
                        "SELECT m.id FROM TaskRunMessage m "
                                + "WHERE m.taskRun.task.id = :tid AND m.taskRun.id NOT IN :keep",
                        Long.class)
                        .setParameter("tid", taskId)
                        .setParameter("keep", keepIds)
                        .getResultList();
                em.createQuery("DELETE FROM TaskRunMessage m "
                                + "WHERE m.taskRun.task.id = :tid AND m.taskRun.id NOT IN :keep")
                        .setParameter("tid", taskId)
                        .setParameter("keep", keepIds)
                        .executeUpdate();
                em.createQuery("DELETE FROM TaskRun r "
                                + "WHERE r.task.id = :tid AND r.id NOT IN :keep")
                        .setParameter("tid", taskId)
                        .setParameter("keep", keepIds)
                        .executeUpdate();
                LuceneIndexer.removeAll(LuceneIndexer.Scope.TASK_RUN_MESSAGE, prunedMessageIds);
                return null;
            });
        } catch (Exception e) {
            EventLogger.warn("task", null, null,
                    "TaskExecutor.pruneRunHistory: failed to cap run history for Task id %d: %s"
                            .formatted(taskId, e.getMessage()));
        }
    }

    /**
     * Resolve the executing agent + user prompt, then drive the agent loop.
     * Returns true once the model has answered, for {@link #finalizeRun} to read
     * how the run closed, false when the fire stopped short: canceled, its task
     * deleted, or cut off by JClaw stopping.
     * Rethrows on RuntimeException so JClawFailureHandler can classify.
     */
    private static boolean driveAgentLoop(Task task, TaskRunSink sink) {
        try {
            // Resolve the executing agent + user prompt inside a short Tx.
            // task.agent is @ManyToOne (EAGER by default), so the captured
            // reference stays usable for the agent-loop reads even after
            // this Tx commits — only primitive/String fields are touched
            // downstream, none of which need a live persistence context.
            var prep = Tx.run(() -> {
                var t = (Task) Task.findById(task.id);
                if (t == null) return null;
                return new PreparedFire(t.agent, resolveAgentPrompt(t),
                        TaskToolPolicy.parse(t.enabledToolNames), t.name, t.modelProvider, t.modelId);
            });
            if (prep == null) {
                // A delete committed since runIsStillThere read the run, and took the run with the task.
                logCancel(sink.taskRunId(), TASK_DELETED);
                return false;
            }

            // Drive the agent loop through the same machinery chat uses —
            // SystemPromptAssembler, ToolCallLoopRunner, ParallelToolExecutor —
            // routed entirely through this sink so writes land in
            // task_run_message rather than conversation_message.
            var outcome = AgentRunner.runForTask(prep.agent(), prep.userPrompt(), sink,
                    prep.allowedTools(), prep.taskName(), prep.modelProvider(), prep.modelId());
            var failure = outcome.failure();
            if (failure != null) throw fireFailure(failure, sink);

            // The assistant's final reply becomes the outputSummary the
            // monitoring UI surfaces. truncated lives on the TaskRun's
            // task_run_message row already (sink.appendAssistantMessage
            // inside runForTask stamped it); the summary is the surface
            // operators see at a glance.
            // No check of the cancel flag first: JClaw stopping and a time limit raise it too, and neither discards a
            // reply in hand. An operator's cancel is on the run's row, which this close then leaves canceled (JF-46).
            sink.onComplete(outcome.content());
            return true;
        } catch (RunCancelledException _) {
            // JCLAW-414: this fire's cooperative-cancel flag was flipped mid-run.
            // A shutdown, an operator (POST /task-runs/{id}/cancel), a delete of
            // its task and JCLAW-803's TaskFireDeadline watchdog (fire blew its max
            // duration) flip it. Do NOT rethrow — a clean cancellation, not a
            // failure for JClawFailureHandler to classify.
            return endCancelled(task, sink, null);
        } catch (RuntimeException e) {
            // An interrupted model or tool call reads as transient, so rethrowing would retry the whole fire.
            if (EventLogger.isShuttingDown()) return leaveForNextBoot(task, sink, e.toString());
            if (TaskRunRegistry.isCancelled(sink.taskRunId())) return endCancelled(task, sink, e);
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            sink.onFailure(msg);
            // A cancel saved since the flag was read kept its run from failing, so there is no failure to retry.
            if (closedAsCancelled(sink.taskRunId())) return endCancelled(task, sink, e);
            // NB: we do NOT emit TASK_FAILED here. Whether this failure is
            // permanent or transient is decided by JClawFailureHandler
            // upstream — emitting at this point would fire a "permanent
            // fail" lifecycle bookmark for every transient retry too. The
            // handler emits TASK_FAILED only when its Decision is Fail.
            throw e;
        }
    }

    /**
     * End a fire whose cancel flag is up, or whose run a cancel closed; {@code failure} is what it threw instead of
     * stopping, if anything. It closes the run if the cancel endpoint has not, so the run is terminal even if the
     * endpoint's write lagged. Always false, {@link #driveAgentLoop}'s answer for a fire that stopped short.
     */
    private static boolean endCancelled(Task task, TaskRunSink sink, @Nullable RuntimeException failure) {
        var timeoutNote = TaskFireDeadline.timeoutNote(sink.taskRunId());
        boolean timedOut = timeoutNote != null;
        if (!timedOut && EventLogger.isShuttingDown()) return leaveForNextBoot(task, sink, "a shutdown's cancel");
        // The operator's cancel endpoint announces its own cancel.
        sink.onCancelled(timeoutNote != null ? timeoutNote : "Canceled by operator", timedOut);
        leaveCanceledRun(task);
        var cause = cancelCause(timeoutNote, sink.taskRunId());
        logCancel(sink.taskRunId(), failure == null ? cause : cause + "; it also failed: " + failure);
        return false;
    }

    private static boolean closedAsCancelled(Long taskRunId) {
        return Tx.run(() -> TaskRun.count("id = ?1 AND status = ?2", taskRunId, TaskRun.Status.CANCELLED)) > 0;
    }

    /**
     * What a fire whose model call failed outright throws, so the catch in {@link #driveAgentLoop} fails the run rather
     * than the apology completing it: the provider's own exception, whose message the failure handler classifies,
     * unless a tool already ran, which a retry would run again. A cancel or deadline that landed during the call wins
     * and ends the run CANCELLED, since the failure would otherwise overwrite it and be retried.
     */
    private static RuntimeException fireFailure(Exception failure, TaskRunSink sink) {
        AgentRunner.checkTaskRunCancel(sink.taskRunId());
        if (sink.toolRan()) {
            return new JClawFailureHandler.NotRetried(Objects.toString(failure.getMessage(), failure.toString())
                    + " (not retried: a tool already ran in this fire)", failure);
        }
        if (failure instanceof RuntimeException unchecked) return unchecked;
        return new IllegalStateException(String.valueOf(failure), failure);
    }

    /** What canceled the fire of run {@code taskRunId}, for its log line; {@code timeoutNote} is its deadline's note. */
    private static String cancelCause(@Nullable String timeoutNote, Long taskRunId) {
        if (timeoutNote != null) return "canceled by its deadline: " + timeoutNote;
        // A task's delete cancels its fires once it commits, so a run gone by now went with its task.
        if (Tx.run(() -> TaskRun.count("id = ?1", taskRunId)) == 0) return TASK_DELETED;
        return CANCELED_BY_OPERATOR;
    }

    /**
     * A fire a shutdown ended (JF-355): its run and task stay RUNNING, unwritten, since H2's exit hook
     * may already have closed the database, and the next boot's {@code BootConsistencyCheck} closes
     * them as {@link RestartCutOff} says. The fire is not retried.
     */
    private static boolean leaveForNextBoot(Task task, TaskRunSink sink, String cause) {
        EventLogger.info("task", task.agent != null ? task.agent.name : null, null,
                "TaskExecutor.runTask: task run %d cut off by JClaw stopping (%s); the next start closes it, not run again"
                        .formatted(sink.taskRunId(), cause));
        return false;
    }

    /**
     * Re-read the closed TaskRun, mark one-shot Tasks COMPLETED on success,
     * emit the TASK_COMPLETED lifecycle event, and route the assistant's
     * final reply through {@link DeliveryDispatcher#dispatchTaskDelivery} when
     * {@link Task#delivery} is set. A run a cancel closed first completes and
     * delivers nothing: only its Task leaves RUNNING, as {@link #leaveCanceledRun} says.
     */
    private static @Nullable TaskRun finalizeRun(Task task, TaskRun run) {
        // Re-read the closed TaskRun so durationMs reflects the
        // sink.onComplete-written value rather than recomputing. When a
        // delivery spec is configured (and this isn't a reminder, which
        // never invokes the message tool), fold the dedup signal — did the
        // fire push via the `message` tool? — into this same Tx so it
        // shares the connection with the re-read instead of opening a
        // second transaction in dispatchDelivery.
        boolean deliveryConfigured = task.delivery != null && !task.delivery.isBlank()
                && !isReminder(task);
        var resolved = Tx.run(() -> {
            var c = (TaskRun) TaskRun.findById(run.id);
            if (c == null) return new Resolved(null, false);
            // Only when we'll actually dispatch delivery below — keeps the
            // LIKE count off the no-delivery / non-COMPLETED paths.
            boolean dedup = deliveryConfigured
                    && c.status == TaskRun.Status.COMPLETED
                    && deliveredViaMessageTool(c.id);
            return new Resolved(c, dedup);
        });
        var closed = resolved.run();
        if (closed != null && closed.status == TaskRun.Status.COMPLETED) {
            // Documented lifecycle close-out. A one-shot (IMMEDIATE/SCHEDULED)
            // ends RUNNING → COMPLETED — terminal; a fired one-shot is done. A
            // recurring (CRON/INTERVAL) ends RUNNING → ACTIVE, ready for its next
            // fire (the scheduled_tasks row carries the next time; per-fire
            // history lives in task_run rows). Both guarded on still-RUNNING, read
            // under the task's lock, so a concurrent operator cancel (→ CANCELLED) is not clobbered.
            // Symmetric with JClawFailureHandler's RUNNING → FAILED on terminal
            // failure.
            if (task.type == Task.Type.IMMEDIATE || task.type == Task.Type.SCHEDULED) {
                leaveRunning(task.id, Task.Status.COMPLETED);
            } else {
                completeOccurrence(task.id);
            }
            TaskLifecycleEvents.recordCompleted(task, closed,
                    closed.durationMs != null ? closed.durationMs : 0L);
            boolean delivered;
            try {
                delivered = dispatchDelivery(task, closed, resolved.deliveredViaMessageTool());
            } finally {
                TaskLifecycleEvents.publishDeliverySettled(task, closed);
            }
            // A delivered one-shot reminder that opted in has served its purpose; the Notification row survives
            // (not a FK). One that did not arrive stays, since nothing else on the Reminders page would say so (JF-1672).
            if (delivered) autoDeleteIfRequested(task);
        } else if (closed != null && closed.status == TaskRun.Status.CANCELLED) {
            // Canceled during the last model call or as the run ended. The cancel endpoint closes the run alone.
            leaveCanceledRun(task);
            logCancel(run.id, CANCELED_BY_OPERATOR);
        }
        return closed;
    }

    /**
     * Carries the re-read TaskRun plus the dedup signal computed in the
     * same Tx (whether the fire pushed via the {@code message} tool), so
     * {@link #dispatchDelivery} doesn't have to open a second transaction
     * for the LIKE count.
     */
    private record Resolved(@Nullable TaskRun run, boolean deliveredViaMessageTool) {}

    /**
     * Push the closed TaskRun's {@link TaskRun#outputSummary} through
     * {@link DeliveryDispatcher#dispatchTaskDelivery} when {@link Task#delivery}
     * is set, and stamp the result onto the TaskRun's delivery columns.
     *
     * <p>Skipped silently (with {@link TaskRun.DeliveryStatus#NOT_REQUESTED})
     * when no delivery spec is configured — that's the legacy default for
     * Tasks created via the HTTP API without a {@code delivery} field, or
     * created in headless contexts where there's no chat to push back to.
     * Empty or whitespace-only output is also skipped: there's nothing
     * useful to deliver, and pushing an empty message to a chat is noise.
     *
     * <p>Delivery failure does NOT fail the TaskRun — the body succeeded,
     * and operators can see the delivery breakdown via the TaskRun's
     * {@link TaskRun#deliveryStatus} / {@link TaskRun#deliveryError}
     * columns plus the TASK_DELIVERY_FAILED lifecycle event.
     *
     * @return whether this sent the output
     */
    private static boolean dispatchDelivery(Task task, TaskRun closed, boolean deliveredViaMessageTool) {
        var spec = task.delivery;
        if (spec == null || spec.isBlank()) {
            // A task's output stays in its run; a reminder with nowhere to go has reached nobody.
            if (isReminder(task)) {
                var reason = "The reminder names no place to deliver it.";
                stampDelivery(closed.id, TaskRun.DeliveryStatus.NOT_DELIVERED, null, reason);
                TaskLifecycleEvents.recordDeliveryFailed(task, closed, "none", reason);
            } else {
                stampDelivery(closed.id, TaskRun.DeliveryStatus.NOT_REQUESTED, null, null);
            }
            return false;
        }
        // JCLAW-419: only CHANNEL delivery is routed through the dispatcher.
        // TOOL delivery is performed by the agent in-run (resolveAgentPrompt
        // injects a directive to call the tool), and the explicit "none"
        // literal is no-delivery — both leave the run NOT_REQUESTED here so a
        // tool: spec never reaches the channel switch and mis-dispatches.
        if (DeliverySpec.parse(spec).kind() != DeliverySpec.Kind.CHANNEL) {
            stampDelivery(closed.id, TaskRun.DeliveryStatus.NOT_REQUESTED, null, null);
            return false;
        }
        // Dedup: if the fire-time agent already pushed via the `message` tool
        // (e.g. a Radarr-monitor-style progress update), the assistant's final
        // reply was a follow-up to that push, not the user-facing payload —
        // auto-delivering it would land a duplicate in the chat. Reminders skip
        // the dedup — their fire path doesn't invoke the message tool. The
        // signal is precomputed in finalizeRun's re-read Tx (see {@link Resolved})
        // so the read shares that transaction rather than opening its own.
        //
        // JCLAW-1017: the tool being *called* was never the right test, and both
        // false positives lost the run's output entirely. A call that errored —
        // task 4003 run 38705 hit `channel_not_found` twice — delivered nothing,
        // and neither does one whose action was react/pin/unpin/delete. Suppression
        // now requires positive evidence: a delivering action whose answering TOOL
        // row carries a success payload. Everything else falls through to the
        // dispatcher, because a duplicate message is a smaller failure than a
        // silently discarded run. There is no third status to stamp for "the fire
        // tried and failed": the dispatcher takes over and its own DELIVERED /
        // NOT_DELIVERED outcome is what distinguishes that case from this one.
        if (deliveredViaMessageTool) {
            stampDelivery(closed.id, TaskRun.DeliveryStatus.NOT_REQUESTED, spec,
                    "Skipped auto-delivery: the fire already delivered it via the 'message' tool");
            return false;
        }
        var content = closed.outputSummary;
        if (content == null || content.isBlank()) {
            stampDelivery(closed.id, TaskRun.DeliveryStatus.NOT_DELIVERED, spec,
                    "TaskRun produced no output to deliver");
            TaskLifecycleEvents.recordDeliveryFailed(task, closed, spec,
                    "TaskRun produced no output to deliver");
            return false;
        }
        // Route through ReminderDispatcher for reminder tasks (writes a
        // Notification row on web, frames the body for telegram).
        // Non-reminders go through the standard chat-message dispatcher.
        // Both need a live EntityManager (TelegramBinding lookup,
        // Conversation.findById, ConversationService.appendMessage, the
        // Notification row save) so each invocation is wrapped in its own
        // short Tx — the db-scheduler carrier thread has no inherited one.
        var result = isReminder(task)
                ? Tx.run(() -> ReminderDispatcher.dispatch(task, closed, spec, content))
                : Tx.run(() -> DeliveryDispatcher.dispatchTaskDelivery(task, content,
                        "the result of task '%s'".formatted(task.name)));
        if (result.ok()) {
            stampDelivery(closed.id, TaskRun.DeliveryStatus.DELIVERED, spec, null);
            TaskLifecycleEvents.recordDelivered(task, closed, spec);
        } else {
            stampDelivery(closed.id, TaskRun.DeliveryStatus.NOT_DELIVERED, spec, result.reason());
            TaskLifecycleEvents.recordDeliveryFailed(task, closed, spec, result.reason());
        }
        return result.ok();
    }

    /**
     * Whether {@code runId}'s transcript shows the fire delivering its own payload: a
     * {@code message} call with a delivering action whose answering TOOL row reports success.
     *
     * <p>Runs inside the caller's transaction — finalizeRun's re-read Tx, with no
     * {@code Tx.run} wrapper of its own — so the transcript read shares that connection.
     *
     * <p>Public as a pure-logic test seam — Play compiles {@code test/} into the default
     * package, which cannot reach a package-private member, and driving this through a real
     * agent loop to assert one boolean would test everything except the boolean.
     */
    public static boolean deliveredViaMessageTool(Long runId) {
        // Element copy, not a cast: Play's find().fetch() hands back a raw List and
        // (List<TaskRunMessage>) on it fails at runtime.
        var rows = TaskRunMessage.find("taskRun.id = ?1 ORDER BY turnIndex", runId).fetch().stream()
                .map(TaskRunMessage.class::cast).toList();

        // Calls that would have delivered something. The tool name alone is not enough:
        // react/pin/unpin/delete name the same tool and push nothing (JCLAW-1017).
        Set<String> deliveringCallIds = new HashSet<>();
        for (var m : rows) {
            var call = rawToolCall(m.toolCalls);
            if (call == null || call.id() == null || call.function() == null) continue;
            if (MessageTool.TOOL_NAME.equals(call.function().name())
                    && MessageTool.isDeliveringCall(call.function().arguments())) {
                deliveringCallIds.add(call.id());
            }
        }
        if (deliveringCallIds.isEmpty()) return false;

        // The outcome is on the TOOL row answering the call, and the columns are not named
        // the way that sentence suggests: tool_results carries the call id, content carries
        // the result text. One success is enough — a fire that sent twice and failed once
        // still delivered, so re-dispatching would duplicate it.
        return rows.stream().anyMatch(m -> m.role == MessageRole.TOOL
                && m.toolResults != null
                && deliveringCallIds.contains(m.toolResults)
                && MessageTool.isSuccessResult(m.content));
    }

    /**
     * Deserialize one recorded tool call, deliberately not through
     * {@code MessageHydrator.parseToolCalls}: that sanitizes the id to {@code [a-zA-Z0-9_-]}
     * for re-shipping to a provider, which rewrites a real id like
     * {@code functions.message:27} and would no longer match the TOOL row it has to join to.
     */
    private static LlmTypes.@Nullable ToolCall rawToolCall(String toolCallsJson) {
        if (toolCallsJson == null || toolCallsJson.isBlank()) return null;
        try {
            return GsonHolder.GSON.fromJson(toolCallsJson, LlmTypes.ToolCall.class);
        } catch (RuntimeException _) {
            return null;
        }
    }

    private static void stampDelivery(Long runId, TaskRun.DeliveryStatus status,
                                      @Nullable String target, @Nullable String error) {
        Tx.run(() -> {
            var fresh = (TaskRun) TaskRun.findById(runId);
            if (fresh == null) return null;
            fresh.deliveryStatus = status;
            fresh.deliveryTarget = target;
            fresh.deliveryError = error;
            fresh.save();
            return null;
        });
    }

    /**
     * JCLAW: auto-delete a one-shot reminder once it was delivered when it
     * opted in ({@link Task#autoDeleteOnComplete}). Hard-deletes the task and
     * its run history; the user-visible {@link models.Notification} (the nudge)
     * is left intact because {@code Notification.sourceTaskId} is a plain id,
     * not a foreign key. Gated on reminder + one-shot type, so a recurring
     * reminder (which never completes) and every regular task (audit history
     * preserved) are untouched. The stored task decides, not {@code task}, the
     * one the fire loaded: an edit made while it was sent can have given it a
     * new schedule, which the fire's completion then arms (JF-50). Best-effort
     * — a failure is logged, never propagated into the fire path.
     */
    private static void autoDeleteIfRequested(Task task) {
        if (!isReminder(task) || task.type.recurring()) return;
        try {
            boolean deleted = Tx.run(() -> {
                // Asked ahead of the locks, which a reminder that stays has no use for.
                if (Task.count("id = ?1 AND autoDeleteOnComplete = true", task.id) == 0) return false;
                var em = JPA.em();
                // The transcript, the runs, then the task: the order a delete by hand takes the rows in. With the task
                // first, the two could each hold what the other waits for.
                List<Long> messageIds = em.createQuery(
                        "SELECT m.id FROM TaskRunMessage m WHERE m.taskRun.task.id = :tid",
                        Long.class)
                        .setParameter("tid", task.id).setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
                em.createQuery("SELECT r.id FROM TaskRun r WHERE r.task.id = :tid", Long.class)
                        .setParameter("tid", task.id).setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
                if (!deletesItself(TaskService.findLocked(task.id), task)) return false;
                // JCLAW-673: the transcript ids are collected before the bulk DELETE so
                // their TASK_RUN_MESSAGE full-text docs can be evicted — bulk JPQL
                // deletes never fire TaskRunMessage.@PostRemove, nor does the Task
                // delete fire Task.@PostRemove for its TASK doc.
                ToolImageDeletion.deleteForTaskRunsAfterCommit("r.task.id = :tid", q -> q.setParameter("tid", task.id));
                SubagentRegistry.deleteRunsStartedBy("r.task.id = :tid", q -> q.setParameter("tid", task.id));
                em.createQuery("DELETE FROM TaskRunMessage m WHERE m.taskRun.task.id = :tid")
                        .setParameter("tid", task.id).executeUpdate();
                em.createQuery("DELETE FROM TaskRun r WHERE r.task.id = :tid")
                        .setParameter("tid", task.id).executeUpdate();
                em.createQuery("DELETE FROM Task t WHERE t.id = :tid")
                        .setParameter("tid", task.id).executeUpdate();
                em.flush();
                LuceneIndexer.removeAll(LuceneIndexer.Scope.TASK_RUN_MESSAGE, messageIds);
                // Deferred alongside removeAll above (JCLAW-1042) — committing the TASK doc
                // here made the removal durable while this transaction could still roll back.
                var taskId = task.id;
                Tx.afterCommit(() -> {
                    LuceneIndexer.remove(LuceneIndexer.Scope.TASK, taskId);
                    LuceneIndexer.commit(LuceneIndexer.Scope.TASK);
                });
                return true;
            });
            if (!deleted) return;
            // No cancel here: this runs inside the fire, which holds the scheduled_tasks row, so
            // cancel always fails "currently executing"; what completes the fire removes it.
            EventLogger.info("TASK_MGMT_AUTO_DELETE",
                    task.agent != null ? task.agent.name : null, null,
                    "Reminder '%s' (id=%d) auto-deleted after it was delivered"
                            .formatted(task.name, task.id));
        } catch (Exception e) {
            EventLogger.warn("task", null, null,
                    "TaskExecutor.autoDeleteIfRequested: failed for Task id %d: %s"
                            .formatted(task.id, e.getMessage()));
        }
    }

    private static boolean deletesItself(@Nullable Task stored, Task fired) {
        return stored != null && isReminder(stored) && stored.autoDeleteOnComplete
                && !TaskSchedulingService.firesDiffer(fired, stored);
    }
}
