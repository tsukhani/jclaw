package services;

import com.google.gson.JsonObject;
import jakarta.persistence.OptimisticLockException;
import models.Agent;
import models.Task;
import models.TaskRun;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.search.LuceneIndexer;
import utils.AppClock;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * JCLAW-676: pure create/update entity-mapping and the FK-cascade delete for the
 * Task write path, the one copy behind both {@code /api/tasks} and {@code task_manager}
 * (JF-50). Only JSON→entity mapping, the re-arm an unpause needs and the cascade DELETE live here — every
 * validation guard (required fields, a duplicate name, an invalid schedule, delivery
 * or timezone) stays with the caller, which answers a refusal in its own way: a 400 or
 * 409 from {@code ApiTasksController}, an error text from {@code TaskTool}. Relies on
 * the caller's ambient JPA transaction.
 */
public final class TaskWriteService {

    private TaskWriteService() {}

    private static volatile boolean fireChecksFailForTest;

    /**
     * Test seam: whether each read of which fires lost their run fails inside the database, as when it cannot be read.
     * Process-wide, so it reaches a read made on a thread of its own.
     */
    public static void failFireChecksForTest(boolean fail) {
        fireChecksFailForTest = fail;
    }

    // JSON body keys the write mapping reads. Guards in the controller keep
    // their own copies of the subset they validate.
    private static final String KEY_DESCRIPTION = "description";
    private static final String KEY_DELIVERY = "delivery";
    private static final String KEY_PAYLOAD_TYPE = "payloadType";
    private static final String KEY_MODEL_PROVIDER = "modelProvider";
    private static final String KEY_MODEL_ID = "modelId";
    private static final String KEY_ENABLED_TOOL_NAMES = "enabledToolNames";
    private static final String KEY_WORKDIR = "workdir";
    private static final String KEY_PRE_CHECK = "preCheck";
    private static final String KEY_SCRIPT = "script";
    private static final String KEY_NO_AGENT = "noAgent";
    private static final String KEY_AUTO_DELETE = "autoDeleteOnComplete";
    private static final String KEY_CONTEXT_FROM_TASK_IDS = "contextFromTaskIds";
    private static final String KEY_REPEAT_LIMIT = "repeatLimit";
    private static final String KEY_PAUSED = "paused";
    private static final String KEY_TIMEZONE = "timezone";
    private static final String KEY_SCHEDULE = "schedule";

    /** A task's on/off fields. This maps them as they are, so the API first refuses one that is not a boolean. */
    public static final List<String> FLAG_KEYS = List.of(KEY_PAUSED, KEY_AUTO_DELETE);

    /**
     * Task columns whose fire-time behavior is not built yet: script mode, pre-check and
     * noAgent (JCLAW-296), workdir, contextFrom and repeat limit (JCLAW-298). Both write
     * paths refuse them so a caller cannot believe it bounded or gated a task; each
     * ticket re-adds its keys here and to {@code TaskTool}'s schema when it builds them.
     */
    public static final List<String> UNBUILT_KEYS = List.of(
            KEY_WORKDIR, KEY_PRE_CHECK, KEY_SCRIPT, KEY_NO_AGENT,
            KEY_CONTEXT_FROM_TASK_IDS, KEY_REPEAT_LIMIT);

    /**
     * The refusal for the first {@link #UNBUILT_KEYS} entry {@code body} carries a non-null
     * value for, or null when it carries none. A JSON null is read as absent.
     */
    public static @Nullable String unbuiltFieldError(JsonObject body) {
        return UNBUILT_KEYS.stream().filter(key -> body.has(key) && !body.get(key).isJsonNull()).findFirst()
                .map(("'%s' is not available yet: nothing reads it when the task fires, "
                        + "so it would be stored and ignored. Omit it.")::formatted).orElse(null);
    }

    /** The refusal for a task name its column cannot hold, or null when it fits. */
    public static @Nullable String nameTooLongError(String name) {
        return name.length() <= Task.NAME_MAX_CHARS ? null
                : "name must be at most %d characters".formatted(Task.NAME_MAX_CHARS);
    }

    /**
     * Who asked for a new task, decided by the caller: the only layer that can tell an operator's request from an
     * agent's {@code jclaw_api} call.
     *
     * @param originChannel the origin to record for the dangerous-tool gate to judge a fire
     *                      of this task by (JCLAW-1021); {@code null} records no provenance and
     *                      fails closed at fire time
     * @param ownerReadsAlone whether the turn that asked is one where the owner reads the reply alone,
     *                      which keeps {@code jclaw_api} on every fire (JF-148)
     * @param operatorOrMain whether it is the operator or {@code main}, recorded with the delivery
     *                      so a fire delivers the {@code web:<id>} they named (JF-305)
     * @param conversationId the chat it was asked from, for {@link Task#originConversationId}; null for none
     */
    public record AskedBy(@Nullable String originChannel, boolean ownerReadsAlone, boolean operatorOrMain,
                          @Nullable Long conversationId) {}

    /**
     * Map a validated create body onto a fresh {@link Task} and persist it. The
     * caller has already validated agent/name/schedule/delivery/timezone and
     * rejected duplicate recurring names, so this is pure field-mapping + save.
     */
    public static Task persistNewTask(JsonObject body, Agent agent, String name,
                                      ScheduleShorthandParser.ScheduleSpec spec, AskedBy askedBy) {
        var t = new Task();
        t.agent = agent;
        t.name = name;
        t.description = readDescription(body);
        applySchedule(t, spec);

        t.setDelivery(readOptionalString(body, KEY_DELIVERY), askedBy.operatorOrMain());
        t.payloadType = readOptionalString(body, KEY_PAYLOAD_TYPE);
        t.modelProvider = readOptionalString(body, KEY_MODEL_PROVIDER);
        t.modelId = readOptionalString(body, KEY_MODEL_ID);
        t.enabledToolNames = readTextOrList(body, KEY_ENABLED_TOOL_NAMES);
        if (body.has(KEY_PAUSED) && !body.get(KEY_PAUSED).isJsonNull()) {
            t.paused = body.get(KEY_PAUSED).getAsBoolean();
        }
        // Reminders default to auto-delete-after-fire (a fired one-off reminder
        // has served its purpose); regular tasks keep their audit history. An
        // explicit body value overrides.
        if (body.has(KEY_AUTO_DELETE) && !body.get(KEY_AUTO_DELETE).isJsonNull()) {
            t.autoDeleteOnComplete = body.get(KEY_AUTO_DELETE).getAsBoolean();
        } else {
            t.autoDeleteOnComplete = "reminder".equalsIgnoreCase(t.payloadType);
        }
        // JCLAW-261: optional per-task IANA timezone (already validated by the
        // caller's invalid-timezone guard). Persist the trimmed value for
        // all types since the column is cheap and the UI may surface it.
        var tzRaw = readOptionalString(body, KEY_TIMEZONE);
        t.timezone = tzRaw != null ? tzRaw.trim() : null;

        // A fire runs with no conversation, so this is the only provenance the
        // dangerous-tool gate will ever have for the task (JCLAW-1021).
        t.originChannel = askedBy.originChannel();
        t.ownerReadsAlone = askedBy.ownerReadsAlone() ? Boolean.TRUE : null;
        t.originConversationId = askedBy.conversationId();

        t.save();
        return t;
    }

    /**
     * Copy a parsed schedule onto {@code task}, new or edited. The status follows the new type only while the task waits
     * to fire: a running or lost task's fire settles it when it ends ({@link TaskExecutionHandler}), and an edit never
     * brings a completed, failed or canceled task back to life.
     */
    private static void applySchedule(Task task, ScheduleShorthandParser.ScheduleSpec spec) {
        task.type = spec.type();
        if (task.status == Task.Status.PENDING || task.status == Task.Status.ACTIVE) {
            task.status = Task.initialStatusFor(spec.type());
        }
        task.scheduledAt = spec.scheduledAt();
        task.cronExpression = spec.cronExpression();
        task.intervalSeconds = spec.intervalSeconds();
        task.scheduleDisplay = spec.scheduleDisplay();
        // nextRunAt is not authoritative under db-scheduler, whose scheduled_tasks row
        // is what fires (JCLAW-21), but operators read it on the Tasks page.
        task.nextRunAt = spec.scheduledAt() != null ? spec.scheduledAt() : AppClock.now();
    }

    /**
     * The schedule {@code body} gives {@code task}, parsed and not yet applied, or null when it gives none. A date-time
     * with no offset is read in the zone the patch leaves the task in (JCLAW-818): the one {@code body} sets, the
     * default when it clears the task's, else the task's own.
     *
     * @throws IllegalArgumentException when the schedule does not parse
     */
    public static ScheduleShorthandParser.@Nullable ScheduleSpec patchedSchedule(Task task, JsonObject body) {
        if (!body.has(KEY_SCHEDULE) || body.get(KEY_SCHEDULE).isJsonNull()) return null;
        var zone = body.has(KEY_TIMEZONE) ? readOptionalString(body, KEY_TIMEZONE) : task.timezone;
        return ScheduleShorthandParser.parse(body.get(KEY_SCHEDULE).getAsString(), TimezoneResolver.resolve(zone));
    }

    /**
     * What {@link #applyPatch} did.
     *
     * @param anyChange whether the patch held a field to write
     * @param rearm     whether it moved the task's next fire, so the caller must pass the saved task to
     *                  {@link TaskSchedulingService#update}
     */
    public record PatchOutcome(boolean anyChange, boolean rearm) {}

    /**
     * Apply a patch to {@code task}, which the caller then saves: {@code schedule}, from {@link #patchedSchedule}, and
     * every field {@link #applyOptionalFieldUpdates} maps. An unpause does what {@link TaskSchedulingService#resume}
     * does: a one-shot whose time came while it was paused has no scheduler row left, and is armed again after commit.
     *
     * @param byOperatorOrMain as in {@link #applyOptionalFieldUpdates}
     */
    public static PatchOutcome applyPatch(Task task, JsonObject body,
                                          ScheduleShorthandParser.@Nullable ScheduleSpec schedule,
                                          boolean byOperatorOrMain) {
        var zoneBefore = task.timezone;
        boolean pausedBefore = task.paused;
        if (schedule != null) {
            applySchedule(task, schedule);
            if (!byOperatorOrMain) task.agentChangedTheFire();
        }
        boolean fieldsChanged = applyOptionalFieldUpdates(task, body, byOperatorOrMain);
        // A CRON task's next fire is computed in its zone when it is armed, so without a re-arm its row would keep the
        // old zone's time (JCLAW-1106).
        boolean rearm = schedule != null || TaskSchedulingService.zoneChangeMovesTheFire(task, zoneBefore);
        if (pausedBefore && !task.paused && !rearm) TaskSchedulingService.reArmAfterUnpause(task);
        return new PatchOutcome(schedule != null || fieldsChanged, rearm);
    }

    /** The description to store, empty for none. A model that sends an object has it kept as its JSON. */
    private static String readDescription(JsonObject body) {
        var el = body.get(KEY_DESCRIPTION);
        if (el != null && el.isJsonObject()) return el.toString();
        return Objects.requireNonNullElse(readTextOrList(body, KEY_DESCRIPTION), "");
    }

    /**
     * A field stored as a JSON array string that arrives as that string or as a real array, whichever the caller or
     * the model sends: {@code enabledToolNames} (JCLAW-1068) and {@code description}, whose steps (JCLAW-260) are a
     * list. {@link #readOptionalString} cannot take the array form: {@code JsonArray.getAsString()} throws for any
     * size but one, so a two-element list failed the write instead of persisting.
     */
    public static @Nullable String readTextOrList(JsonObject body, String key) {
        if (!body.has(key)) return null;
        var el = body.get(key);
        if (el.isJsonNull()) return null;
        if (el.isJsonArray()) return el.getAsJsonArray().isEmpty() ? null : el.toString();
        return readOptionalString(body, key);
    }

    public static @Nullable String readOptionalString(JsonObject body, String key) {
        if (!body.has(key)) return null;
        var el = body.get(key);
        if (el.isJsonNull()) return null;
        var s = el.getAsString();
        return (s == null || s.isBlank()) ? null : s;
    }

    /**
     * Apply every non-schedule, non-name patchable field present in the body.
     * Pure mapping — {@link #applyPatch} applies the schedule and arms the
     * scheduler, and the name, which only the API patches, is its own to apply.
     *
     * @param byOperatorOrMain whether the operator or {@code main} is asking. A {@code delivery} in the
     *                         body is recorded as theirs or as the agent's (JF-305), and any other string
     *                         field an agent changes makes the saved target the agent's
     *                         ({@link Task#agentChangedTheFire}); the two flags leave it alone.
     * @return true if any field was touched.
     */
    private static boolean applyOptionalFieldUpdates(Task task, JsonObject body, boolean byOperatorOrMain) {
        // Split per-field-kind so each helper stays well under the cognitive-
        // complexity bar; the boolean OR reduction below preserves "any field
        // touched" semantics without short-circuiting.
        boolean changed = applyOptionalStringFields(task, body, byOperatorOrMain);
        // Every string field is part of what a fire produces or when it fires; the flags below are not.
        if (changed && !byOperatorOrMain) task.agentChangedTheFire();
        changed |= applyOptionalBooleanFields(task, body);
        return changed;
    }

    /**
     * Optional-string fields: present-and-null clears, present-and-blank
     * also clears (readOptionalString collapses both to null). Description
     * uniquely coerces null → "" instead of leaving it null.
     */
    private static boolean applyOptionalStringFields(Task task, JsonObject body, boolean byOperatorOrMain) {
        boolean changed = false;
        if (body.has(KEY_DESCRIPTION)) {
            task.description = readDescription(body);
            changed = true;
        }
        if (body.has(KEY_DELIVERY))            { task.setDelivery(readOptionalString(body, KEY_DELIVERY), byOperatorOrMain);   changed = true; }
        if (body.has(KEY_PAYLOAD_TYPE))        { task.payloadType       = readOptionalString(body, KEY_PAYLOAD_TYPE);        changed = true; }
        if (body.has(KEY_MODEL_PROVIDER))      { task.modelProvider     = readOptionalString(body, KEY_MODEL_PROVIDER);      changed = true; }
        if (body.has(KEY_MODEL_ID))            { task.modelId           = readOptionalString(body, KEY_MODEL_ID);            changed = true; }
        if (body.has(KEY_ENABLED_TOOL_NAMES))  { task.enabledToolNames  = readTextOrList(body, KEY_ENABLED_TOOL_NAMES);    changed = true; }
        // JCLAW-1106: an explicit null clears the override and returns the task to the
        // default chain. The caller's invalid-timezone guard covers this path too.
        if (body.has(KEY_TIMEZONE)) {
            var tz = readOptionalString(body, KEY_TIMEZONE);
            task.timezone = tz != null ? tz.trim() : null;
            changed = true;
        }
        return changed;
    }

    /**
     * Boolean fields. Explicit null is ignored (no meaningful semantic) —
     * callers should omit instead.
     */
    private static boolean applyOptionalBooleanFields(Task task, JsonObject body) {
        boolean changed = false;
        if (body.has(KEY_PAUSED) && !body.get(KEY_PAUSED).isJsonNull()) {
            boolean paused = body.get(KEY_PAUSED).getAsBoolean();
            // Only for a paused task: a false that changes nothing must not restart its count of failed runs.
            if (task.paused && !paused) TaskSchedulingService.clearPause(task);
            else task.paused = paused;
            changed = true;
        }
        if (body.has(KEY_AUTO_DELETE) && !body.get(KEY_AUTO_DELETE).isJsonNull()) {
            task.autoDeleteOnComplete = body.get(KEY_AUTO_DELETE).getAsBoolean();
            changed = true;
        }
        return changed;
    }

    /**
     * Hard-delete a task's run history and the task row.
     *
     * <p>FK chain (NOT NULL on both sides): {@code TaskRunMessage → TaskRun →
     * Task}. JPQL bulk deletes cover the descendants in two queries regardless
     * of run-count; the task's user-visible notifications are cleared in
     * lockstep (reminder tasks emit one Notification per fire, and the
     * Reminders surface must not re-show a deleted task's row); then the
     * scheduler row is dropped (idempotent), then the Task row itself.
     *
     * @return false when another delete took the task first, as a reminder's own does once it is delivered
     */
    public static boolean deleteWithHistory(Task task) {
        return deleteRowsOf(task, null);
    }

    /**
     * {@link #deleteWithHistory(Task)} called by the fire of run {@code callerRunId}, which is not canceled when it is
     * its own task it deletes, so its later steps, such as telling someone it deleted the task, still run.
     *
     * @throws OptimisticLockException when another delete took the task first: the rollback is what cancels a fire that
     *     {@link #spareFireDeletingItsOwnTask} spared for a delete it then lost
     */
    public static void deleteWithHistory(Task task, @Nullable Long callerRunId) {
        if (!deleteRowsOf(task, callerRunId)) {
            throw new OptimisticLockException("Task id %d was deleted by another delete first".formatted(task.id));
        }
    }

    private static boolean deleteRowsOf(Task task, @Nullable Long callerRunId) {
        var taskId = task.id;
        String taskIdParam = "taskId";

        var em = JPA.em();
        if (callerRunId != null && TaskRun.count("id = ?1 AND task.id = ?2", callerRunId, taskId) > 0) {
            spareFireDeletingItsOwnTask(callerRunId);
        }
        cancelFiresAfterCommit(() -> TaskRunRegistry.runsOfTask(taskId));
        ToolImageDeletion.deleteForTaskRunsAfterCommit("r.task.id = :taskId", q -> q.setParameter(taskIdParam, taskId));
        SubagentRegistry.deleteRunsStartedBy("r.task.id = :taskId", q -> q.setParameter(taskIdParam, taskId));
        // JCLAW-994: collect before the bulk DELETE — it never fires @PostRemove.
        @SuppressWarnings("unchecked")
        List<Long> transcriptIds = em.createQuery(
                        "SELECT m.id FROM TaskRunMessage m WHERE m.taskRun.task.id = :taskId")
                .setParameter(taskIdParam, taskId).getResultList();
        em.createQuery("DELETE FROM TaskRunMessage m WHERE m.taskRun.task.id = :taskId")
                .setParameter(taskIdParam, taskId).executeUpdate();
        em.createQuery("DELETE FROM TaskRun r WHERE r.task.id = :taskId")
                .setParameter(taskIdParam, taskId).executeUpdate();
        // Safe for non-reminder tasks too — they don't write Notifications, so this is a no-op.
        em.createQuery("DELETE FROM Notification n WHERE n.sourceTaskId = :taskId")
                .setParameter(taskIdParam, taskId).executeUpdate();
        em.flush();

        // Idempotent — harmless if the task is already in a terminal
        // state and its scheduler row was already removed by cancel.
        TaskSchedulingService.cancel(taskId);

        // Re-read: deleting the runs above can clear the persistence context and detach `task`.
        var stored = TaskService.findLocked(taskId);
        if (stored == null) return false;
        stored.delete();
        // Last, so a constraint failure in any DB work above aborts before the
        // non-transactional index is touched.
        LuceneIndexer.removeAll(LuceneIndexer.Scope.TASK_RUN_MESSAGE, transcriptIds);
        return true;
    }

    /**
     * Cancels each fire in flight on this JVM whose run is gone once the caller's transaction commits, so it stops at
     * its next check rather than running on, calling the model and saving images, for a run that no longer exists.
     * It looks once the delete has committed, not before: a fire can open its run while the delete is at work, and a
     * delete that rolls back leaves its fires running. A fire that is not in flight yet by then finds its run gone
     * itself, in {@link TaskExecutor#runTask}.
     *
     * @param ofWhatIsDeleted the fires in flight the registry knows to be of what the caller deletes, asked for once it
     *                        has committed: those it cancels when it cannot read whose run is gone
     */
    static void cancelFiresAfterCommit(Supplier<Set<Long>> ofWhatIsDeleted) {
        Tx.afterCommit(() -> cancelFiresWhoseRunIsGone(ofWhatIsDeleted));
    }

    private static void cancelFiresWhoseRunIsGone(Supplier<Set<Long>> ifUnreadable) {
        var active = TaskRunRegistry.activeRunIds();
        if (active.isEmpty()) return;
        Collection<Long> gone;
        try {
            gone = Tx.inOwnTransaction(() -> {
                if (fireChecksFailForTest) {
                    JPA.em().createNativeQuery("SELECT * FROM task_run_unreadable_in_test").getResultList();
                }
                var there = JPA.em().createQuery("SELECT r.id FROM TaskRun r WHERE r.id IN :ids", Long.class)
                        .setParameter("ids", active).getResultList();
                return active.stream().filter(id -> !there.contains(id) && !goesOnAfterItsOwnDelete(id)).toList();
            });
        } catch (RuntimeException e) {
            // Thrown on, it would end the caller's later after-commit work, such as removing a deleted agent's workspace.
            // Not every fire either: that would stop other agents' work.
            gone = ifUnreadable.get();
            EventLogger.warn("task", null, null, ("Could not read which running task fires lost their run to a delete; "
                    + "canceled the %d known to be of what it deleted: %s").formatted(gone.size(), e.getMessage()));
        }
        for (var runId : gone) TaskRunRegistry.requestCancel(runId);
    }

    /**
     * Whether the fire of {@code runId}, whose run is gone, deleted its own task and still has its agent. Read only once
     * the run is found gone: the fire is noted before its delete commits, so no reader finds the one without the other.
     */
    private static boolean goesOnAfterItsOwnDelete(Long runId) {
        var agentId = TaskRunRegistry.ownTaskDeleteAgent(runId);
        return agentId != null && Agent.count("id = ?1", agentId) > 0;
    }

    private static void spareFireDeletingItsOwnTask(Long runId) {
        TaskRunRegistry.noteOwnTaskDelete(runId, true);
        Tx.afterCompletion(committed -> {
            if (Boolean.TRUE.equals(committed)) return;
            TaskRunRegistry.noteOwnTaskDelete(runId, false);
            // What fails this delete can be another of the same task, which passed this fire over when it committed.
            // When that cannot be read the fire goes on, as it would had its own delete committed.
            cancelFiresWhoseRunIsGone(Set::of);
        });
    }
}
