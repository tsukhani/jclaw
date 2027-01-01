package controllers;

import com.google.gson.Gson;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.jspecify.annotations.Nullable;
import play.mvc.Controller;
import play.mvc.With;
import services.BackgroundWork;
import services.EventLogger;
import services.TaskLifecycleEvents;
import services.TaskRunQueryService;
import services.TaskRunRegistry;
import services.TaskService;
import utils.ApiResponses;
import utils.AppClock;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static controllers.AgentAccess.Level.OWN_ONLY;
import static utils.GsonHolder.GSON;

/**
 * TaskRun API — the run-history read surface (per-task runs, per-run message
 * trace, the calendar/timeline recent-runs feed) plus the in-flight
 * run-cancel action. Split out of {@code ApiTasksController} (JCLAW-676) along
 * the {@code /api/task-runs/*} route group; every URL path is unchanged.
 *
 * <p>Single-operator scope: like the rest of the Tasks API, id-addressed
 * mutations authenticate via {@link AuthCheck} with no per-caller ownership
 * check (one admin owns every agent and task).
 */
@With(AuthCheck.class)
public class ApiTaskRunsController extends Controller {

    private static final Gson gson = GSON;

    /**
     * Operator-facing view of one TaskRun row. Returns the audit fields
     * (status + timestamps + duration) plus the operator-relevant payload
     * (error, outputSummary, delivery state, trace). Verbose fields like
     * {@code error} and {@code traceJson} are returned raw — the UI
     * decides how to render or truncate them. Keeping the API honest
     * about what's there avoids a second round-trip for "show me the
     * full error" UX.
     */
    private record TaskRunView(Long id, @Nullable String status,
                               @Nullable String startedAt, @Nullable String completedAt, Long durationMs,
                               String error, String outputSummary, @Nullable String latestTurnPreview,
                               @Nullable String deliveryStatus, String deliveryTarget, String deliveryError,
                               String traceJson, @Nullable String createdAt) {
        static TaskRunView of(TaskRun r) {
            return new TaskRunView(
                    r.id,
                    r.status != null ? r.status.name() : null,
                    r.startedAt != null ? r.startedAt.toString() : null,
                    r.completedAt != null ? r.completedAt.toString() : null,
                    r.durationMs,
                    r.error,
                    r.outputSummary,
                    TaskRunQueryService.latestTurnPreviewFor(r),
                    r.deliveryStatus != null ? r.deliveryStatus.name() : null,
                    r.deliveryTarget,
                    r.deliveryError,
                    r.traceJson,
                    r.createdAt != null ? r.createdAt.toString() : null);
        }
    }

    /**
     * Operator-facing view of one {@code task_run_message} row — the
     * turn-by-turn execution trace surfaced in the Tasks UI PeekPanel
     * (JCLAW-22 slice P). Carries the LLM-visible turn fields (role,
     * content, reasoning, tool calls/results) plus the truncation flag.
     * The structured-only {@code toolResultStructured} column is omitted —
     * the agent never sees it and operators don't need it.
     */
    private record TaskRunMessageView(Long id, int turnIndex, @Nullable String role, String content,
                                      String reasoning, String toolCalls, String toolResults,
                                      boolean truncated, @Nullable String createdAt) {
        static TaskRunMessageView of(TaskRunMessage m) {
            return new TaskRunMessageView(
                    m.id, m.turnIndex,
                    m.role != null ? m.role.wireValue() : null,
                    m.content, m.reasoning, m.toolCalls, m.toolResults,
                    m.truncated,
                    m.createdAt != null ? m.createdAt.toString() : null);
        }
    }

    /**
     * Paginated TaskRun history for one Task. Sorted most-recent first
     * (startedAt DESC). Returns {@code []} for a task that exists but
     * has no runs yet. Returns 404 only if the Task itself is missing.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = TaskRunView.class))))
    @Operation(summary = "Paginated TaskRun history for one task (startedAt DESC), 404 if task missing")
    @AgentAccess(value = OWN_ONLY, reason = "a task another agent owns is refused with agent_scope (JF-284)")
    public static void runs(Long id, Integer limit, Integer offset) {
        Task task = TaskService.findById(id);
        if (task == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "This task does not exist: it may have been deleted.");
            throw ApiResponses.unreachable();
        }
        if (!RequestPrincipal.mayReachAgentScopedRow(task.agent)) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE, "Task " + id + " belongs to another agent.");
        }

        int effectiveLimit = (limit != null && limit > 0) ? Math.min(limit, 200) : 50;
        int effectiveOffset = (offset != null && offset >= 0) ? offset : 0;

        List<TaskRun> rows = TaskRunQueryService.runsForTask(task, effectiveOffset, effectiveLimit);

        renderJSON(gson.toJson(rows.stream().map(TaskRunView::of).toList()));
    }

    /**
     * Turn-by-turn execution trace for one TaskRun — its
     * {@code task_run_message} rows in turn order. Powers the Tasks UI
     * PeekPanel (JCLAW-22 slice P). Returns {@code []} for a run that
     * produced no messages (e.g. a reminder fire, which skips the LLM);
     * 404 only when the TaskRun itself is missing.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = TaskRunMessageView.class))))
    @Operation(summary = "Turn-by-turn message trace for one TaskRun (turnIndex order), 404 if run missing; "
            + "where a GET /api/task-runs/search hit's full message text comes from")
    @AgentAccess(value = OWN_ONLY, reason = "a run of another agent's task is refused with agent_scope (JF-284)")
    public static void runMessages(Long id) {
        TaskRun run = requireRun(id);

        List<TaskRunMessage> rows = TaskRunQueryService.messagesForRun(run);

        renderJSON(gson.toJson(rows.stream().map(TaskRunMessageView::of).toList()));
    }

    /**
     * One TaskRun for the Timeline view (JCLAW-22 slice TL): the run plus its
     * parent task name — enough to plot a bar (startedAt position, duration
     * width, status color) and link to the run's trace.
     */
    private record RecentRunView(Long id, @Nullable Long taskId, @Nullable String taskName,
                                 @Nullable String status, @Nullable String startedAt,
                                 @Nullable String completedAt, Long durationMs) {
        static RecentRunView of(TaskRun r) {
            var task = r.task;
            return new RecentRunView(
                    r.id,
                    task != null ? task.id : null,
                    task != null ? task.name : null,
                    r.status != null ? r.status.name() : null,
                    r.startedAt != null ? r.startedAt.toString() : null,
                    r.completedAt != null ? r.completedAt.toString() : null,
                    r.durationMs);
        }
    }

    /**
     * Recent TaskRuns across all tasks for the Calendar's Week/Day grids —
     * most-recent first, each carrying its parent task name so the UI lays out
     * per-day swimlanes without an N+1 round-trip.
     *
     * <p>Two windowing modes:
     * <ul>
     *   <li><b>Range</b> — pass ISO-8601 {@code from} (and optional {@code to},
     *       default now); returns runs with {@code from <= startedAt < to}.
     *       The Week/Day views use this so they can navigate to arbitrary
     *       past/future dates.</li>
     *   <li><b>Rolling</b> — omit {@code from}; returns the last {@code hours}
     *       (default 24, capped at 30 days).</li>
     * </ul>
     * {@code limit} defaults to 200, capped at 500.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = RecentRunView.class))))
    @Operation(summary = "Recent TaskRuns across all tasks for the calendar/timeline (range via from/to or rolling last hours)")
    @AgentAccess(value = OWN_ONLY, reason = "pinned to the caller's own tasks before the query runs (JF-284)")
    public static void recentRuns(Integer hours, Integer limit, String from, String to) {
        int lim = (limit != null && limit > 0) ? Math.min(limit, 500) : 200;
        var window = resolveRunWindow(hours, from, to);
        List<TaskRun> rows = TaskRunQueryService.recentRuns(window.since(), window.until(), lim,
                RequestPrincipal.scopedAgentId(null));
        renderJSON(gson.toJson(rows.stream().map(RecentRunView::of).toList()));
    }

    /**
     * The addressed run, or the request ends: 404 when it does not exist, 403 when its task belongs
     * to another agent. {@code main} reaches every agent's runs; nothing reaches across (JF-284).
     */
    private static TaskRun requireRun(Long id) {
        TaskRun run = orGone(TaskService.findRunById(id));
        if (!RequestPrincipal.mayReachAgentScopedRow(run.task != null ? run.task.agent : null)) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE, "Task run " + id + " belongs to another agent.");
        }
        return run;
    }

    /** {@code run}, or the request ends with a 404 when it is null. */
    private static TaskRun orGone(@Nullable TaskRun run) {
        if (run == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "This run does not exist: it may have been deleted.");
            throw ApiResponses.unreachable();
        }
        return run;
    }

    /**
     * The startedAt window {@link #recentRuns} queries over: {@code since} is
     * always set; {@code until} is null in rolling mode (no upper bound) and
     * set in range mode.
     */
    private record RunWindow(Instant since, @Nullable Instant until) {}

    /**
     * Resolve the {@link RunWindow} from the request: an ISO-8601 {@code from}
     * (with optional {@code to}, default now) yields a bounded range; an absent
     * {@code from} yields a rolling window of the last {@code hours} (default
     * 24, capped at 30 days) with no upper bound. A malformed instant 400s.
     */
    @SuppressWarnings("java:S2259")
    private static RunWindow resolveRunWindow(Integer hours, String from, String to) {
        if (from != null && !from.isBlank()) {
            try {
                var since = Instant.parse(from);
                var until = (to != null && !to.isBlank()) ? Instant.parse(to) : AppClock.now();
                return new RunWindow(since, until);
            } catch (DateTimeException _) {
                ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "from/to must be ISO-8601 instants");
                throw ApiResponses.unreachable();
            }
        }
        int h = (hours != null && hours > 0) ? Math.min(hours, 24 * 30) : 24;
        return new RunWindow(AppClock.now().minusSeconds((long) h * 3600), null);
    }

    /**
     * JCLAW-414: cancel an in-progress task run. Flips the run's cooperative-
     * cancellation flag ({@link services.TaskRunRegistry}) so the agent tool
     * loop bails at its next safe checkpoint (between LLM rounds / tool calls —
     * cooperative, never {@code Thread.interrupt}), and stamps the run CANCELLED
     * immediately for instant UI feedback. A recurring task keeps its schedule and
     * next-run time; a one-shot one ends CANCELLED once its fire stops. 404 when no
     * such run; 400 when the run is not currently RUNNING (already terminal).
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TaskRunView.class)))
    @Operation(summary = "Cancel an in-progress task run by runId (cooperative flag + stamp CANCELLED), 400 if not RUNNING")
    @AgentAccess(value = OWN_ONLY, reason = "cooperative cancel of a run of a task the caller owns (JF-284)")
    public static void cancelRun(Long runId) {
        requireRun(runId);
        // Read again under the row's write lock, held until this request commits: a fire ending at the same moment
        // either closed the run first, which refuses the cancel below, or waits here and finds it canceled (JF-46).
        TaskRun run = orGone(TaskService.findRunLocked(runId));
        if (run.status != TaskRun.Status.RUNNING) {
            ApiResponses.error(400, ApiResponses.TASK_STATE, "This run has already ended (%s).".formatted(run.status));
        }

        // Flip the cooperative flag first so the loop's next checkpoint observes
        // it (no-op if the run isn't in-flight on this JVM), then stamp the row
        // CANCELLED so the UI reflects it at once. TaskRunSink writes nothing
        // over this terminal status once it lands.
        TaskRunRegistry.requestCancel(runId);
        run.completedAt = AppClock.now();
        run.durationMs = run.startedAt != null
                ? Duration.between(run.startedAt, run.completedAt).toMillis() : null;
        run.status = TaskRun.Status.CANCELLED;
        run.outputSummary = "Canceled by operator";
        run.save();
        TaskLifecycleEvents.publishRunCancelled(run.task.id, run.id);
        BackgroundWork.announceTaskRun(run.id);

        EventLogger.info("TASK_MGMT_RUN_CANCEL",
                run.task != null && run.task.agent != null ? run.task.agent.name : null, null,
                "Task run id %d canceled by operator".formatted(runId));

        renderJSON(gson.toJson(TaskRunView.of(run)));
    }
}
