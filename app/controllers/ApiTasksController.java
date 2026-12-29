package controllers;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import models.Agent;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.jspecify.annotations.Nullable;
import play.mvc.Controller;
import play.mvc.With;
import services.AgentService;
import services.DeliverySpec;
import services.EventLogger;
import services.JClawCronUtils;
import services.ScheduleShorthandParser;
import services.TaskListQueryService;
import services.TaskRunQueryService;
import services.TaskRunReports;
import services.TaskSchedulingService;
import services.TaskService;
import services.TaskWriteService;
import services.TimezoneResolver;
import services.Tx;
import services.WebDeliveryScope;
import services.search.LuceneIndexer;
import utils.ApiResponses;
import utils.AppClock;
import utils.ChannelOriginTrust;
import utils.Strings;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static controllers.AgentAccess.Level.OWN_ONLY;
import static utils.GsonHolder.GSON;

/**
 * Tasks API.
 *
 * <h2>Single-operator scope</h2>
 * Id-addressed mutations ({@link #update}, {@link #cancel}, {@link #retry},
 * {@link #run}, {@link #pause}, {@link #resume}) authenticate via {@link AuthCheck}
 * and don't add a per-caller ownership check: JClaw is single-operator by
 * design — one admin owns every agent and task, so there is no other user to scope
 * against. The {@link #list} endpoint honors an optional {@code agentId} filter and
 * otherwise returns all tasks.
 */
@With(AuthCheck.class)
public class ApiTasksController extends Controller {

    private static final Gson gson = GSON;

    // JSON body keys read by the controller's write-path validation guards.
    // (The mapping keys travel with the field mapping in TaskWriteService.)
    private static final String KEY_NAME = "name";
    private static final String KEY_AGENT_ID = "agentId";
    private static final String KEY_MODEL_PROVIDER_FIELD = "modelProvider";
    private static final String KEY_MODEL_ID_FIELD = "modelId";
    private static final String KEY_SCHEDULE = "schedule";
    private static final String KEY_DELIVERY = "delivery";
    private static final String KEY_TIMEZONE = "timezone";

    public record TaskRequest(String name, Long agentId, String schedule, String description,
                              String delivery, String payloadType, String modelProvider, String modelId,
                              List<String> enabledToolNames, Boolean autoDeleteOnComplete,
                              Boolean paused, String timezone) {}

    /** Characters of {@code description} an agent's list row keeps; the whole task comes from {@link #get}. */
    public static final int DESCRIPTION_PREVIEW_CHARS = 200;

    /** Asserted after a mutation re-reads the row it just wrote. */
    private static final String TASK_DELETED_MID_REQUEST = "task deleted mid-request";

    private record TaskView(Long id, String name, String description, String type, String status,
                            String cronExpression, Long intervalSeconds, String scheduleDisplay,
                            int retryCount, int maxRetries, String lastError,
                            @Nullable String nextRunAt, @Nullable String lastFiredAt, String createdAt,
                            @Nullable Long agentId, @Nullable String agentName,
                            boolean paused,
                            String delivery,
                            // JF-305: read-only, as originChannel is. True when the operator or main saved
                            // `delivery`, whose web:<id> a fire then delivers whatever the agent reaches.
                            boolean deliverySetByOperator,
                            String payloadType,
                            String modelProvider, String modelId,
                            String enabledToolNames, String workdir,
                            String preCheck, String script, boolean noAgent,
                            boolean autoDeleteOnComplete,
                            String contextFromTaskIds, Integer repeatLimit,
                            String timezone, String effectiveTimezone,
                            @Nullable Long runningRunId,
                            // JCLAW-1062: the recorded provenance of this task. Read-only —
                            // it decides fire-time trust, and a null reads as UNKNOWN and
                            // fails closed, which the Tasks page surfaces rather than hides.
                            String originChannel,
                            int failedOccurrences, @Nullable String pauseReason,
                            @Nullable String undeliveredReason) {
        static TaskView of(Task t) {
            return of(t, null, null, null);
        }

        /**
         * Fullest variant, populated by {@link #list} via three single bulk SQL
         * passes:
         * <ul>
         *   <li>{@code lastFiredAt} — the latest {@link TaskRun#completedAt} for
         *       this task. Drives the Reminders "Fired" column without an N+1
         *       round-trip; {@code null} when the task has no completed run.</li>
         *   <li>{@code runningRunId} (JCLAW-414) — the id of this task's
         *       currently-RUNNING {@link TaskRun}, or {@code null} when none is
         *       in flight. Lets the Tasks Actions column swap the "Run now" bolt
         *       for a cancel control (POST /api/task-runs/{id}/cancel) whether
         *       the row is collapsed or expanded.</li>
         *   <li>{@code undeliveredReason} — why the last run's output did not arrive, or {@code null}
         *       when it did or no delivery was asked for.</li>
         * </ul>
         */
        static TaskView of(Task t, @Nullable Instant lastFiredAt, @Nullable Long runningRunId,
                           @Nullable String undeliveredReason) {
            return new TaskView(t.id, t.name, t.description, t.type.name(), t.status.name(),
                    t.cronExpression, t.intervalSeconds, t.scheduleDisplay,
                    t.retryCount, t.maxRetries, t.lastError,
                    nextRunAtForDisplay(t, lastFiredAt),
                    lastFiredAt != null ? lastFiredAt.toString() : null,
                    t.createdAt.toString(),
                    t.agent != null ? t.agent.id : null,
                    t.agent != null ? t.agent.name : null,
                    t.paused,
                    t.delivery, t.deliverySetByOperator, t.payloadType,
                    t.modelProvider, t.modelId,
                    t.enabledToolNames, t.workdir,
                    t.preCheck, t.script, t.noAgent,
                    t.autoDeleteOnComplete,
                    t.contextFromTaskIds, t.repeatLimit,
                    t.timezone,
                    // JCLAW-261: precomputed effective zone so the UI can
                    // render the actual fire-time zone for each task
                    // without re-running the resolver client-side. Set even
                    // when t.timezone is null (falls back through Config /
                    // conf / JVM default), in a form Intl takes.
                    TimezoneResolver.browserId(TimezoneResolver.resolve(t)),
                    runningRunId,
                    t.originChannel,
                    t.failedOccurrences, t.pauseReason, undeliveredReason);
        }

    }

    /**
     * Authoritative next-fire instant for the UI. {@code Task.nextRunAt} is
     * stamped at create/update time and never refreshed by the scheduler —
     * db-scheduler owns the live next-fire in its own {@code scheduled_tasks}
     * row, which JCLAW-22 deliberately does NOT read (that would couple the
     * API to the scheduler's internal schema). Instead:
     * <ul>
     *   <li><b>Paused</b> → no next fire (null); it won't fire until resumed.</li>
     *   <li><b>Terminal</b> → the stored value; no further fire is expected.</li>
     *   <li><b>CRON</b> → recomputed from the expression in the task's
     *       effective zone (JCLAW-261), so the column shows e.g. "tomorrow
     *       09:00" rather than the create timestamp.</li>
     *   <li><b>INTERVAL</b> (JCLAW-22 option C) → anchored on the previous
     *       completion: {@code lastFiredAt + intervalSeconds}, because that's
     *       where db-scheduler sets the next fire. {@code now + intervalSeconds}
     *       would jitter a full interval ahead on every page load. Before the
     *       first fire there's no completion to anchor on, so it falls back to
     *       the stored creation-time first-fire projection.</li>
     * </ul>
     *
     * @param lastFiredAt the most-recent {@link TaskRun#completedAt} for this
     *     task (from {@link #list}'s bulk pass), or null when it has never
     *     completed a run.
     */
    public static @Nullable String nextRunAtForDisplay(Task t, @Nullable Instant lastFiredAt) {
        if (t.paused) return null;
        // Only live tasks (PENDING one-shot, ACTIVE recurring, RUNNING mid-fire)
        // have a meaningful "next fire" — terminal-state tasks fall through to
        // the stored value since no further fire is expected.
        boolean live = t.status == Task.Status.PENDING || t.status == Task.Status.ACTIVE
                || t.status == Task.Status.RUNNING;
        if (!live) {
            return t.nextRunAt != null ? t.nextRunAt.toString() : null;
        }
        try {
            if (t.type == Task.Type.CRON && t.cronExpression != null) {
                // JCLAW-261: render the next fire using the same zone the
                // scheduler will fire under, so the column matches the real time.
                var zone = TimezoneResolver.resolve(t);
                var next = JClawCronUtils.nextExecution(t.cronExpression, zone);
                if (next != null) return next.toString();
            }
            if (t.type == Task.Type.INTERVAL && t.intervalSeconds != null && t.intervalSeconds > 0) {
                // Option C: db-scheduler anchors the next INTERVAL fire at the
                // previous completion, so the live next-fire is
                // lastFiredAt + intervalSeconds. Before the first fire fall
                // back to the stored creation-time first-fire projection.
                if (lastFiredAt != null) {
                    return lastFiredAt.plusSeconds(t.intervalSeconds).toString();
                }
                return t.nextRunAt != null ? t.nextRunAt.toString() : null;
            }
        } catch (RuntimeException _) {
            // Fall through to the stored value — better to show something
            // than swallow the row on a malformed expression that somehow
            // got past validation.
        }
        return t.nextRunAt != null ? t.nextRunAt.toString() : null;
    }

    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = TaskView.class))))
    @Operation(summary = "List tasks filtered by status/type/agent/payloadType and full-text q, paginated with X-Total-Count; "
            + "an agent's rows carry a descriptionPreview in place of description, and the whole task comes from GET /api/tasks/{id}")
    @AgentAccess(value = OWN_ONLY, reason = "the agent filter is pinned to the caller before the query runs (JF-284)")
    public static void list(String status, String type, Long agentId, String q,
                             String payloadType, String excludePayloadType,
                             Integer limit, Integer offset) {
        if (q != null && !q.isBlank()) ApiSearchController.noteShortIndex(LuceneIndexer.Scope.TASK);
        var result = TaskListQueryService.query(status, type, RequestPrincipal.scopedAgentId(agentId), q,
                payloadType, excludePayloadType, limit, offset);

        // Empty-FTS short-circuit: a non-blank q that matched nothing renders
        // zero rows with an explicit total of 0.
        if (result.ftsEmpty()) {
            response.setHeader("X-Total-Count", "0");
            renderJSON("[]");
        }
        response.setHeader("X-Total-Count", String.valueOf(result.total()));

        // Bulk-fetch the latest TaskRun.completedAt for each task on the page
        // so the Reminders "Fired" column (and any future "last run" surface)
        // doesn't need an N+1 round-trip; and (JCLAW-414) each task's
        // currently-RUNNING TaskRun id so the Actions column can show a cancel
        // control while a run is in flight.
        var tasks = result.tasks();
        var taskIds = tasks.stream().map(t -> t.id).filter(Objects::nonNull).toList();
        final var fired = TaskRunQueryService.lastFiredAtByTask(taskIds);
        final var running = TaskRunQueryService.runningRunIdByTask(taskIds);
        final var undelivered = TaskRunQueryService.undeliveredReasonByTask(taskIds);
        var views = tasks.stream()
                .map(t -> TaskView.of(t, fired.get(t.id), running.get(t.id), undelivered.get(t.id))).toList();
        // The operator's rows stay whole: the Reminders page shows a task's description as the reminder's text (JF-144).
        renderJSON(RequestPrincipal.isAgentOriginated() ? gson.toJson(agentRows(views)) : gson.toJson(views));
    }

    /** An agent's list rows: the description gives way to a preview, so the list fits {@code jclaw_api}'s response cap. */
    private static JsonArray agentRows(List<TaskView> views) {
        var rows = new JsonArray();
        for (var view : views) {
            var row = gson.toJsonTree(view).getAsJsonObject();
            row.remove("description");
            var description = view.description();
            row.addProperty("descriptionPreview",
                    description == null ? null : Strings.truncate(description, DESCRIPTION_PREVIEW_CHARS));
            row.addProperty("descriptionTruncated",
                    description != null && description.length() > DESCRIPTION_PREVIEW_CHARS);
            rows.add(row);
        }
        return rows;
    }

    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TaskView.class)))
    @Operation(summary = "Get one task by id, its description whole")
    @AgentAccess(value = OWN_ONLY, reason = "a task another agent owns is refused with agent_scope (JF-284)")
    public static void get(Long id) {
        Task task = requireTask(id);
        var ids = List.of(task.id);
        renderJSON(gson.toJson(TaskView.of(task,
                TaskRunQueryService.lastFiredAtByTask(ids).get(task.id),
                TaskRunQueryService.runningRunIdByTask(ids).get(task.id),
                TaskRunQueryService.undeliveredReasonByTask(ids).get(task.id))));
    }

    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TaskView.class)))
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = TaskRequest.class)))
    @Operation(summary = "Create a task from a JSON body (agentId, name, schedule + optional fields) and register it with the scheduler")
    @AgentAccess(value = OWN_ONLY, reason = "a task for another agent is refused with agent_scope (JF-284)")
    public static void create() {
        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        rejectUnbuiltFields(body);

        var agent = requireAgentFromBody(body);
        if (!RequestPrincipal.mayReachAgentScopedRow(agent)) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE,
                    "agentId names another agent; an agent creates tasks for itself only.");
        }
        rejectModelChoiceByACustomAgent(body, null, null);
        var name = requireTaskName(body);
        var spec = requireScheduleSpec(body);
        rejectInvalidDelivery(body);

        rejectDuplicateRecurringTask(name, agent, spec);
        // Stays a controller guard, ordered after the duplicate-recurring 409 and before the persist.
        rejectInvalidTimezone(body);
        rejectNonBooleanFlags(body);

        var origin = RequestPrincipal.callerOrigin();
        var ownerReadsAlone = RequestPrincipal.callerOwnerReadsAlone();
        var byOperatorOrMain = RequestPrincipal.isOperatorOrMainAgent();
        var saved = Tx.run(() -> TaskWriteService.persistNewTask(body, agent, name, spec, origin, ownerReadsAlone,
                byOperatorOrMain));

        TaskSchedulingService.register(saved);

        EventLogger.info("TASK_MGMT_CREATE", agent.name, null,
                "Task '%s' (id=%d, type=%s) created via API"
                        .formatted(saved.name, saved.id, saved.type));

        renderJSON(gson.toJson(TaskView.of(saved)));
    }

    /**
     * JF-286: only main and the operator choose the model a task runs on, so a custom agent's task runs on
     * its own. A field the body leaves out, or echoes unchanged, is no choice.
     */
    private static void rejectModelChoiceByACustomAgent(JsonObject body, @Nullable String provider,
                                                        @Nullable String modelId) {
        if (RequestPrincipal.isOperatorOrMainAgent()) return;
        var changes = (body.has(KEY_MODEL_PROVIDER_FIELD)
                        && !Objects.equals(TaskWriteService.readOptionalString(body, KEY_MODEL_PROVIDER_FIELD), provider))
                || (body.has(KEY_MODEL_ID_FIELD)
                        && !Objects.equals(TaskWriteService.readOptionalString(body, KEY_MODEL_ID_FIELD), modelId));
        if (changes) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE,
                    "Only the operator or the main agent may choose the model a task runs on.");
        }
    }

    /**
     * The addressed task, or the request ends: 404 when it does not exist, 403 when another agent
     * owns it. {@code main} reaches every agent's tasks; nothing reaches across (JF-284).
     */
    private static Task requireTask(Long id) {
        Task task = TaskService.findById(id);
        if (task == null) {
            notFound();
            throw ApiResponses.unreachable();
        }
        if (!RequestPrincipal.mayReachAgentScopedRow(task.agent)) {
            ApiResponses.error(403, ApiResponses.AGENT_SCOPE, "Task " + id + " belongs to another agent.");
        }
        return task;
    }

    /**
     * Resolve and require the {@code agentId} from the request body.
     *
     * <p>Single-operator by design: the one admin
     * principal (admitted by AuthCheck) can address any agent. The 400 here is
     * "you typed an id that doesn't resolve"; a non-existent task addressed in
     * /api/tasks/{id} would be 404, but a non-existent agent named in the
     * request body is bad input.
     */
    @SuppressWarnings("java:S2259")
    private static Agent requireAgentFromBody(JsonObject body) {
        if (!body.has(KEY_AGENT_ID) || body.get(KEY_AGENT_ID).isJsonNull()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "agentId is required");
            throw ApiResponses.unreachable();
        }
        var agent = AgentService.findById(body.get(KEY_AGENT_ID).getAsLong());
        if (agent == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "agentId does not resolve to an existing agent");
            throw ApiResponses.unreachable();
        }
        return agent;
    }

    @SuppressWarnings("java:S2259")
    private static String requireTaskName(JsonObject body) {
        if (!body.has(KEY_NAME) || body.get(KEY_NAME).isJsonNull()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "name is required");
            throw ApiResponses.unreachable();
        }
        var name = body.get(KEY_NAME).getAsString();
        if (name == null || name.isBlank()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "name must be non-blank");
            throw ApiResponses.unreachable();
        }
        return name;
    }

    private static void rejectUnbuiltFields(JsonObject body) {
        var err = TaskWriteService.unbuiltFieldError(body);
        if (err != null) ApiResponses.error(400, ApiResponses.INVALID_REQUEST, err);
    }

    /**
     * JCLAW-417: reject a malformed {@code delivery} at the write boundary via
     * {@link services.DeliverySpec#validate}. Structural only — tool
     * resolution and channel configuration are caller/runtime concerns. No-op
     * when {@code delivery} is absent or explicit-null (the latter clears it).
     *
     * <p>JF-289: an agent other than {@code main} saves a {@code web:<id>} delivery only for a
     * conversation it may deliver into ({@link WebDeliveryScope}); the operator and {@code main} save any,
     * and the task records that they did, so its fire delivers there (JF-305).
     */
    private static void rejectInvalidDelivery(JsonObject body) {
        var delivery = TaskWriteService.readOptionalString(body, KEY_DELIVERY);
        if (delivery == null) return;
        var err = DeliverySpec.validate(delivery);
        if (err == null && !RequestPrincipal.isOperatorOrMainAgent()) {
            err = WebDeliveryScope.refusalFor(RequestPrincipal.callingAgent(), delivery);
        }
        if (err != null) ApiResponses.error(400, ApiResponses.INVALID_REQUEST, err);
    }

    private static void rejectNonBooleanFlags(JsonObject body) {
        TaskWriteService.FLAG_KEYS.forEach(key -> JsonBodyReader.optBooleanOr400(body, key));
    }

    /**
     * JCLAW-261: reject a {@code timezone} {@link TimezoneResolver#rejectionFor} refuses, such as an offset, with a 400
     * at the create and update boundary. Kept a controller guard (not folded into the persist service)
     * so the halt stays at the HTTP boundary; a null/blank value is a no-op
     * (the task inherits the effective default zone at fire time).
     */
    private static void rejectInvalidTimezone(JsonObject body) {
        var tzRaw = TaskWriteService.readOptionalString(body, KEY_TIMEZONE);
        if (tzRaw == null) return;
        var rejection = TimezoneResolver.rejectionFor(tzRaw);
        if (rejection != null) ApiResponses.error(400, ApiResponses.INVALID_REQUEST, rejection);
    }

    @SuppressWarnings("java:S2259")
    private static ScheduleShorthandParser.ScheduleSpec requireScheduleSpec(JsonObject body) {
        if (!body.has(KEY_SCHEDULE) || body.get(KEY_SCHEDULE).isJsonNull()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "schedule is required");
            throw ApiResponses.unreachable();
        }
        try {
            var zone = TimezoneResolver.resolve(TaskWriteService.readOptionalString(body, KEY_TIMEZONE));
            return ScheduleShorthandParser.parse(body.get(KEY_SCHEDULE).getAsString(), zone);
        } catch (IllegalArgumentException e) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid schedule: " + e.getMessage());
            throw ApiResponses.unreachable();
        }
    }

    /**
     * Recurring-type duplicate detection per AC: 409 with the
     * conflicting Task ID. Only CRON / INTERVAL — IMMEDIATE and
     * SCHEDULED are one-shot, so duplicate names are inert and not
     * worth rejecting.
     */
    private static void rejectDuplicateRecurringTask(String name, Agent agent,
                                                      ScheduleShorthandParser.ScheduleSpec spec) {
        if (!spec.type().recurring()) return;
        List<Task> conflicts = TaskService.findRecurringConflicts(name, agent);
        if (!conflicts.isEmpty()) {
            var conflictId = conflicts.getFirst().id;
            ApiResponses.error(409, ApiResponses.CONFLICT,
                    "A recurring task named '%s' already exists for this agent (id=%d)".formatted(name, conflictId),
                    "conflictingTaskId", conflictId);
        }
    }

    /**
     * Rename variant of {@link #rejectDuplicateRecurringTask}: re-checks the
     * duplicate-name rule against the task's current agent and the type the patch
     * leaves it with, excluding the task itself (filtered out by id in the
     * controller) so renaming to its own name is a no-op.
     * Only CRON / INTERVAL are checked — one-shot names are inert (parity with
     * create). 409 with the conflicting Task id. Relies on {@code update}'s
     * ambient action transaction (no {@code Tx.run} wrap — it runs alongside the
     * raw {@code findById}/{@code save} that {@code update} already performs).
     */
    private static void rejectDuplicateRecurringRename(String name, Task task, Task.Type type) {
        if (!type.recurring()) return;
        List<Task> conflicts = TaskService.findRecurringConflicts(name, task.agent)
                .stream().filter(t -> !t.id.equals(task.id)).toList();
        if (!conflicts.isEmpty()) {
            var conflictId = conflicts.getFirst().id;
            ApiResponses.error(409, ApiResponses.CONFLICT,
                    "A recurring task named '%s' already exists for this agent (id=%d)".formatted(name, conflictId),
                    "conflictingTaskId", conflictId);
        }
    }

    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TaskView.class)))
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = TaskRequest.class)))
    @Operation(summary = "Patch a task by id from a JSON body of changed fields, re-registering the scheduler when the schedule changes")
    @AgentAccess(value = OWN_ONLY, reason = "a task another agent owns is refused with agent_scope (JF-284); DangerousActionGate bounds the mutating verb")
    public static void update(Long id) {
        Task task = requireTask(id);

        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }

        rejectUnbuiltFields(body);
        rejectInvalidDelivery(body);
        rejectInvalidTimezone(body);
        rejectNonBooleanFlags(body);
        rejectModelChoiceByACustomAgent(body, task.modelProvider, task.modelId);
        // No field of `task` is set until every check has passed (JF-294): a refusal that came after a
        // save would leave the fields set before it stored.
        var schedule = scheduleUpdate(task, body);
        var name = nameUpdate(task, body, schedule != null ? schedule.type() : task.type);

        var timezoneBefore = task.timezone;
        boolean scheduleChanged = schedule != null;
        boolean byOperatorOrMain = RequestPrincipal.isOperatorOrMainAgent();
        if (schedule != null) applySchedule(task, schedule);
        if (name != null) task.name = name;
        // The name is the fire's prompt when the description is blank (TaskExecutor).
        if ((scheduleChanged || name != null) && !byOperatorOrMain) task.agentChangedTheFire();
        boolean fieldsChanged = TaskWriteService.applyOptionalFieldUpdates(task, body, byOperatorOrMain);

        // True only when nothing above wrote to `task`.
        if (!scheduleChanged && name == null && !fieldsChanged) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "No patchable fields in body");
        }

        // The patch rewrites `description`, which IS the prompt a fire runs. An untrusted turn
        // repointing an operator-created task would otherwise leave origin_channel="web" and have
        // the fire execute its prompt at operator trust. Trust may fall on mutation, never rise,
        // and it falls to the turn behind the request — the rule TaskTool.downgradeOrigin applies,
        // so the operator's own chat keeps web whichever door its agent used (JCLAW-1021).
        var patchOrigin = RequestPrincipal.callerOrigin();
        if (ChannelOriginTrust.isOperatorOrigin(task.originChannel)
                && !ChannelOriginTrust.isOperatorOrigin(patchOrigin)) {
            task.originChannel = patchOrigin;
        }
        // JF-148: likewise, only a turn where the owner reads alone keeps the task's jclaw_api; none sets it.
        if (!RequestPrincipal.callerOwnerReadsAlone()) task.ownerReadsAlone = null;

        task.save();
        // A zone change moves a CRON task's future fire times as surely as a schedule change does:
        // register() resolves the zone when it computes the next fire, so without a
        // re-register the scheduled_tasks row would keep firing on the old zone until
        // some later change happened to rebuild it (JCLAW-1106).
        if (scheduleChanged || TaskSchedulingService.zoneChangeMovesTheFire(task, timezoneBefore)) {
            // cancel-then-register against db-scheduler. No-op in tests
            // where SchedulerClient isn't wired (null-soft per the
            // service's internal client() guard).
            TaskSchedulingService.update(task);
        }

        EventLogger.info("TASK_MGMT_UPDATE",
                task.agent != null ? task.agent.name : null, null,
                "Task '%s' (id=%d) updated via API".formatted(task.name, task.id));

        renderJSON(gson.toJson(TaskView.of(task)));
    }

    /**
     * The schedule {@code body} carries, parsed and not yet applied, or null when it carries
     * none. Passing through ScheduleShorthandParser revalidates cron expressions (with the
     * prepend-0 hint for Unix 5-field) per AC; one that does not parse is a 400.
     */
    @SuppressWarnings("java:S2259")
    private static ScheduleShorthandParser.@Nullable ScheduleSpec scheduleUpdate(Task task, JsonObject body) {
        if (!body.has(KEY_SCHEDULE) || body.get(KEY_SCHEDULE).isJsonNull()) return null;
        try {
            // JCLAW-818: resolve a bare local date-time in the task's zone, not
            // the server default. Prefer a timezone supplied in the same PATCH
            // body over the task's stored zone.
            var tzRaw = TaskWriteService.readOptionalString(body, KEY_TIMEZONE);
            var zone = TimezoneResolver.resolve(tzRaw != null ? tzRaw : task.timezone);
            return ScheduleShorthandParser.parse(body.get(KEY_SCHEDULE).getAsString(), zone);
        } catch (IllegalArgumentException e) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Invalid schedule: " + e.getMessage());
            throw ApiResponses.unreachable();
        }
    }

    /** A parsed schedule drives type + scheduledAt + cronExpression + intervalSeconds + scheduleDisplay together. */
    private static void applySchedule(Task task, ScheduleShorthandParser.ScheduleSpec spec) {
        task.type = spec.type();
        task.scheduledAt = spec.scheduledAt();
        task.cronExpression = spec.cronExpression();
        task.intervalSeconds = spec.intervalSeconds();
        task.scheduleDisplay = spec.scheduleDisplay();
        // nextRunAt mirrors the new fire time so the Tasks page render
        // stays in sync — the scheduled_tasks row is the source of
        // truth at fire time but operators read nextRunAt from the UI.
        task.nextRunAt = spec.scheduledAt() != null ? spec.scheduledAt() : AppClock.now();
    }

    /**
     * The name {@code body} renames the task to, checked and not yet applied, or null when it
     * carries none. Unlike description, name cannot be cleared — present-and-null or
     * present-and-blank is a 400 (mirrors create's {@link #requireTaskName}). A rename of a
     * recurring task re-checks the duplicate-name rule via {@link #rejectDuplicateRecurringRename}.
     *
     * @param type the type the patch leaves the task with, so a rename sent with a schedule
     *             is judged as the task it becomes
     */
    private static @Nullable String nameUpdate(Task task, JsonObject body, Task.Type type) {
        if (!body.has(KEY_NAME)) return null;
        var el = body.get(KEY_NAME);
        var name = el.isJsonNull() ? null : el.getAsString();
        if (name == null || name.isBlank()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "name must be non-blank");
            throw ApiResponses.unreachable();
        }
        rejectDuplicateRecurringRename(name, task, type);
        return name;
    }

    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TaskView.class)))
    @Operation(summary = "Cancel a PENDING or ACTIVE task by id (sets status CANCELLED and unschedules)")
    @AgentAccess(value = OWN_ONLY, reason = "schedule control on a task the caller owns (JF-284)")
    public static void cancel(Long id) {
        Task task = requireTask(id);
        if (task.status != Task.Status.PENDING && task.status != Task.Status.ACTIVE) {
            badRequest();
        }
        task.transitionTo(Task.Status.CANCELLED);
        task.save();
        TaskSchedulingService.cancel(task.id);
        EventLogger.info("TASK_MGMT_DELETE",
                task.agent != null ? task.agent.name : null, null,
                "Task '%s' (id=%d) canceled via API".formatted(task.name, task.id));
        renderJSON(gson.toJson(TaskView.of(task)));
    }

    /**
     * DELETE /api/tasks/{id} — hard-delete a task and its run history.
     *
     * <p>Distinct from {@link #cancel(Long)}: cancel sets the task to
     * {@link Task.Status#CANCELLED} (row stays, can be revived via
     * runNow); delete removes the Task row entirely along with every
     * {@link TaskRun} and {@link TaskRunMessage} that references it.
     * Use cancel for "stop running, I might want this back"; use
     * delete for "I'm done with this, get rid of the row".
     *
     * <p>FK chain (NOT NULL on both sides):
     * {@code TaskRunMessage → TaskRun → Task}.  JPQL bulk deletes
     * cover the descendants in two queries regardless of run-count,
     * then the scheduler row is dropped (idempotent), then the Task
     * row itself.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200")
    @Operation(summary = "Hard-delete a task by id along with its runs, messages, notifications, and scheduler row")
    @AgentAccess(value = OWN_ONLY, reason = "removes a task the caller owns (JF-284)")
    public static void delete(Long id) {
        Task task = requireTask(id);

        var agentName = task.agent != null ? task.agent.name : null;
        var taskName = task.name;
        var taskId = task.id;

        TaskWriteService.deleteWithHistory(task);

        EventLogger.info("TASK_MGMT_HARD_DELETE", agentName, null,
                "Task '%s' (id=%d) hard-deleted via API".formatted(taskName, taskId));
        renderJSON("{\"status\":\"deleted\",\"id\":" + taskId + "}");
    }

    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TaskView.class)))
    @Operation(summary = "Pause a PENDING or ACTIVE task by id so it won't fire until resumed")
    @AgentAccess(value = OWN_ONLY, reason = "schedule control on a task the caller owns (JF-284)")
    public static void pause(Long id) {
        Task task = requireTask(id);
        // Pause only applies to live tasks (PENDING one-shot waiting / ACTIVE
        // recurring ongoing); pausing a terminal Task has no effect since the
        // scheduler row is already gone.
        if (task.status != Task.Status.PENDING && task.status != Task.Status.ACTIVE) {
            badRequest();
        }
        TaskSchedulingService.pause(task.id);
        EventLogger.info("TASK_MGMT_PAUSE",
                task.agent != null ? task.agent.name : null, null,
                "Task '%s' (id=%d) paused via API".formatted(task.name, task.id));
        // Re-read so the response reflects the flipped flag.
        renderJSON(gson.toJson(TaskView.of(Objects.requireNonNull(TaskService.findById(task.id), TASK_DELETED_MID_REQUEST))));
    }

    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TaskView.class)))
    @Operation(summary = "Resume a paused PENDING or ACTIVE task by id so it fires on schedule again")
    @AgentAccess(value = OWN_ONLY, reason = "schedule control on a task the caller owns (JF-284)")
    public static void resume(Long id) {
        Task task = requireTask(id);
        if (task.status != Task.Status.PENDING && task.status != Task.Status.ACTIVE) {
            badRequest();
        }
        TaskSchedulingService.resume(task.id);
        EventLogger.info("TASK_MGMT_RESUME",
                task.agent != null ? task.agent.name : null, null,
                "Task '%s' (id=%d) resumed via API".formatted(task.name, task.id));
        renderJSON(gson.toJson(TaskView.of(Objects.requireNonNull(TaskService.findById(task.id), TASK_DELETED_MID_REQUEST))));
    }

    /**
     * POST /api/tasks/{id}/trust — the operator vouches for a task, recording the operator origin
     * its fires are judged by (JCLAW-1021). The one way an origin rises: every edit can only lower
     * it, and a task created before origins were recorded has none, so its dangerous tools fail
     * closed at fire time until the operator does this.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TaskView.class)))
    @Operation(summary = "Record the operator origin on a task so its fires run dangerous tools at operator trust")
    @AgentAccess(value = OPERATOR_ONLY, reason = "raises a task's fire-time trust to the operator's")
    public static void trust(Long id) {
        Task task = requireTask(id);
        var previous = task.originChannel;
        task.originChannel = ChannelOriginTrust.WEB;
        task.save();
        EventLogger.info("TASK_MGMT_TRUST",
                task.agent != null ? task.agent.name : null, null,
                "Task '%s' (id=%d) origin set to web by the operator (was: %s)"
                        .formatted(task.name, task.id, previous == null ? "none" : previous));
        renderJSON(gson.toJson(TaskView.of(task)));
    }

    /**
     * POST /api/tasks/{id}/reenable — re-arm a CANCELLED task's schedule
     * <em>without</em> an immediate fire. Revives status to the type's
     * initial live state (recurring → ACTIVE, one-shot → PENDING), clears any
     * stale paused flag, and registers a fresh scheduler row at the next
     * natural fire ({@link services.TaskSchedulingService#register}): CRON
     * resumes at its next cron occurrence, INTERVAL at the next interval
     * boundary, a SCHEDULED one-shot at its original time (or immediately if
     * that time has already passed).
     *
     * <p>Distinct from {@link #run} (revives AND fires immediately) and
     * {@link #retry} (the FAILED/LOST "reset retryCount and rerun" path).
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TaskView.class)))
    @Operation(summary = "Re-arm a CANCELLED task's schedule at its next natural fire without firing immediately")
    @AgentAccess(value = OWN_ONLY, reason = "schedule control on a task the caller owns (JF-284)")
    public static void reenable(Long id) {
        Task task = requireTask(id);
        // Re-enable only applies to a CANCELLED task: reviving a live Task
        // would double-schedule, and reviving a COMPLETED/FAILED one would
        // resurrect a finished fire. Anything else is a client error.
        if (task.status != Task.Status.CANCELLED) {
            badRequest();
        }
        task.transitionTo(Task.initialStatusFor(task.type));
        task.paused = false;
        task.save();
        TaskSchedulingService.register(task);
        EventLogger.info("TASK_MGMT_REENABLE",
                task.agent != null ? task.agent.name : null, null,
                "Task '%s' (id=%d) re-enabled via API".formatted(task.name, task.id));
        renderJSON(gson.toJson(TaskView.of(Objects.requireNonNull(TaskService.findById(task.id), TASK_DELETED_MID_REQUEST))));
    }

    /**
     * Operator-initiated immediate fire — distinct from {@link #retry} which
     * is the FAILED-or-LOST "fix and rerun" path. Accepts any current status
     * per AC; revives a CANCELLED task to its live status first so
     * {@link services.TaskExecutionHandler}'s CANCELLED-skip doesn't
     * swallow the fire, and a LOST one, whose stale scheduler row would
     * otherwise pass for a fire in progress. Other terminal states (COMPLETED, FAILED) don't
     * trigger that skip so their status stays intact — re-firing a
     * COMPLETED task is a deliberate operator action and the audit-log
     * record alone is the trail.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TaskView.class)))
    @Operation(summary = "Fire a task immediately by id, reviving a CANCELLED or LOST task first so the run isn't skipped; "
            + "an agent calling from a chat is told there how the run ended")
    @AgentAccess(value = OWN_ONLY, reason = "fires a task the caller owns (JF-284)")
    public static void run(Long id) {
        Task task = requireTask(id);
        // TaskExecutionHandler skips a paused task's fire: say so now rather than leave an agent waiting.
        if (task.paused) {
            response.setHeader(RequestPrincipal.AGENT_NOTE_HEADER, TaskRunReports.pausedNote(task.name));
            renderJSON(gson.toJson(TaskView.of(task)));
            throw ApiResponses.unreachable();
        }

        boolean revivedFromCancel = task.status == Task.Status.CANCELLED;
        boolean wasLost = task.status == Task.Status.LOST;
        if (revivedFromCancel || wasLost) {
            // Recurring tasks resume as ACTIVE, one-shot as PENDING.
            task.transitionTo(wasLost ? TaskSchedulingService.statusRevivedFromLost(task) : Task.initialStatusFor(task.type));
            task.save();
        }

        // Recorded before the fire, so the run the executor opens finds it. The request carries no
        // channel sender, so the report's turn is never owner-initiated. The run is open to any agent;
        // hearing how it ended is not, since a report names the run's errors.
        var chat = RequestPrincipal.callerConversationId();
        if (chat != null && RequestPrincipal.mayReachAgentScopedRow(task.agent) && TaskRunReports.request(task.id, chat, false)) {
            response.setHeader(RequestPrincipal.AGENT_NOTE_HEADER, TaskRunReports.AGENT_NOTE);
        }
        if (wasLost) TaskSchedulingService.forceRemoveStaleRow(task.id);
        TaskSchedulingService.runNow(task.id);

        EventLogger.info("TASK_MGMT_MANUAL_RUN",
                task.agent != null ? task.agent.name : null, null,
                ("Task '%s' (id=%d) run-now via API" + (revivedFromCancel ? " (revived from CANCELLED)" : ""))
                        .formatted(task.name, task.id));

        renderJSON(gson.toJson(TaskView.of(task)));
    }

    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = TaskView.class)))
    @Operation(summary = "Retry a FAILED or LOST task by id (reset retryCount/lastError and fire it now)")
    @AgentAccess(value = OWN_ONLY, reason = "schedule control on a task the caller owns (JF-284)")
    public static void retry(Long id) {
        Task task = requireTask(id);
        // JCLAW-258 extends retry to accept LOST in addition to FAILED.
        // FAILED: no scheduled_tasks row (it was removed when the failure
        // terminated the previous fire) — runNow() inserts a fresh row.
        // LOST: scheduled_tasks row still exists (Design A keeps it intact
        // for db-scheduler's own recovery); operator click pre-empts that
        // auto-recovery by removing the stale row and firing on a fresh one.
        // Never register(): it arms a CRON task for its next cron time.
        boolean wasLost = task.status == Task.Status.LOST;
        if (task.status != Task.Status.FAILED && !wasLost) {
            badRequest();
        }
        task.retryCount = 0;
        // Recurring tasks return to ACTIVE, one-shot to PENDING.
        task.transitionTo(wasLost ? TaskSchedulingService.statusRevivedFromLost(task) : Task.initialStatusFor(task.type));
        task.nextRunAt = AppClock.now();
        task.lastError = null;
        task.save();
        if (wasLost) {
            // LOST rows are picked=true with a stale heartbeat — the regular
            // cancel API refuses to touch them. forceRemoveStaleRow deletes
            // the row directly so the subsequent runNow doesn't take it for
            // a fire in progress. Both run after the commit, in this order.
            TaskSchedulingService.forceRemoveStaleRow(task.id);
        }
        TaskSchedulingService.runNow(task.id);
        if (task.paused) response.setHeader(RequestPrincipal.AGENT_NOTE_HEADER, TaskRunReports.pausedNote(task.name));
        // /retry is operator-initiated re-firing — same intent as /run from
        // the audit timeline's POV. The mechanical distinction (resets
        // retryCount/lastError, FAILED/LOST-only guard) is internal; the
        // operator simply "ran a previously-stuck task again", which maps
        // to the MANUAL_RUN category.
        EventLogger.info("TASK_MGMT_MANUAL_RUN",
                task.agent != null ? task.agent.name : null, null,
                "Task '%s' (id=%d) retried via API (was %s)"
                        .formatted(task.name, task.id, wasLost ? "LOST" : "FAILED"));
        renderJSON(gson.toJson(TaskView.of(task)));
    }

}
