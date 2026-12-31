package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PostRemove;
import jakarta.persistence.PostUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.hibernate.query.NativeQuery;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.search.LuceneIndexer;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/**
 * {@code @DynamicUpdate}: a run's end and an edit, an unpause or a cancel each save a row they read a moment before, and an
 * update of every column would undo the other's (JF-1813).
 */
@Entity
@DynamicUpdate
@Table(name = "task", indexes = {
        @Index(name = "idx_task_status_next_run", columnList = "status,next_run_at")
})
public class Task extends TimestampedModel {

    /**
     * Fire-shape enum. JCLAW-21 introduced INTERVAL as the fourth value
     * to express "recurring every N seconds" — complements CRON
     * (calendar-aligned recurrence) for the simple-fixed-period case
     * where a cron expression is overkill (e.g. "every 5 minutes" is
     * cleaner as INTERVAL than the cron equivalent).
     */
    public enum Type {
        IMMEDIATE(false), SCHEDULED(false), INTERVAL(true), CRON(true);

        /** The types that fire again after a fire. */
        public static final List<Type> REPEATING = Arrays.stream(values()).filter(Type::recurring).toList();

        private final boolean recurring;

        Type(boolean recurring) {
            this.recurring = recurring;
        }

        public boolean recurring() {
            return recurring;
        }
    }

    /**
     * Task lifecycle state.
     *
     * <p>Two non-running "alive" states distinguish one-shot vs recurring:
     * <ul>
     *   <li>{@code PENDING} — one-shot ({@code IMMEDIATE} / {@code SCHEDULED})
     *       waiting to fire. Terminal-bound: transitions {@code PENDING →
     *       RUNNING → COMPLETED} (or {@code FAILED}). Once a one-shot fires
     *       successfully it stops being PENDING forever.</li>
     *   <li>{@code ACTIVE} — recurring ({@code CRON} / {@code INTERVAL})
     *       in its steady-state. Cycle: {@code ACTIVE → RUNNING → ACTIVE}.
     *       The Task row is the recurrence config; the {@code scheduled_tasks}
     *       row carries the next fire time. Recurring tasks never reach
     *       {@code COMPLETED} unless explicitly canceled.</li>
     * </ul>
     *
     * <p>JCLAW-258 introduced {@code LOST} between {@code RUNNING} and
     * {@code FAILED}: a Task observed as {@code RUNNING} whose
     * db-scheduler {@code scheduled_tasks.last_heartbeat} has gone stale
     * (older than {@link services.LostTaskDetector#STALE_THRESHOLD}) is
     * reconciled to LOST for operator visibility. db-scheduler's own
     * dead-execution detection (at the longer heartbeat-misses threshold)
     * then ends the cut-off fire, a one-shot LOST → FAILED and a recurring
     * task LOST → ACTIVE. LOST is visibility-only, not terminal —
     * Design A in the ticket. Enum ordering keeps status-pill rendering
     * on a natural progression (idle → ongoing → mid-fire → trouble →
     * terminal).
     */
    public enum Status { PENDING, ACTIVE, RUNNING, LOST, COMPLETED, FAILED, CANCELLED }

    /**
     * Initial status for a freshly-created Task. Recurring types
     * ({@code CRON} / {@code INTERVAL}) start at {@link Status#ACTIVE};
     * one-shot types ({@code IMMEDIATE} / {@code SCHEDULED}) start at
     * {@link Status#PENDING}. Used by every code path that constructs
     * new Tasks (and by {@code retry} / un-cancel paths to put a
     * resumed task back into its "alive" state).
     */
    public static Status initialStatusFor(Type type) {
        return type.recurring() ? Status.ACTIVE : Status.PENDING;
    }

    /**
     * JCLAW-733: guard the documented lifecycle. Sets {@link #status} to
     * {@code next} when the transition is legal, otherwise throws
     * {@link IllegalStateException} rather than silently corrupting state. A
     * same-state assignment is an allowed no-op (idempotent revive/reset paths).
     * Does not persist — callers {@code save()} as before.
     *
     * <p>Owners of a status change route through here so an out-of-lifecycle
     * write (e.g. {@code PENDING -> COMPLETED}, skipping {@code RUNNING}) fails
     * fast. The legal edges follow the {@link Status} Javadoc: the two "alive"
     * states fire into {@code RUNNING} or are {@code CANCELLED}; {@code RUNNING}
     * settles to a terminal or back to its alive state; {@code LOST}/{@code
     * FAILED} re-fire or are retried to an alive state; {@code CANCELLED}/{@code
     * COMPLETED} are revived to an alive state (or re-fired).
     */
    public void transitionTo(Status next) {
        if (next == null) {
            throw new IllegalArgumentException("next status must not be null");
        }
        if (next != status && !isLegalTransition(status, next)) {
            throw new IllegalStateException(
                    "Illegal task status transition: " + status + " -> " + next);
        }
        status = next;
    }

    private static boolean isLegalTransition(Status from, Status to) {
        return switch (from) {
            case PENDING, ACTIVE -> to == Status.RUNNING || to == Status.CANCELLED;
            case RUNNING -> to == Status.COMPLETED || to == Status.FAILED || to == Status.LOST
                    || to == Status.ACTIVE || to == Status.PENDING || to == Status.CANCELLED;
            case LOST -> to == Status.RUNNING || to == Status.FAILED
                    || to == Status.ACTIVE || to == Status.PENDING;
            case FAILED -> to == Status.ACTIVE || to == Status.PENDING || to == Status.RUNNING;
            case CANCELLED -> to == Status.ACTIVE || to == Status.PENDING || to == Status.RUNNING;
            case COMPLETED -> to == Status.ACTIVE || to == Status.PENDING || to == Status.RUNNING;
        };
    }

    @ManyToOne
    @JoinColumn(name = "agent_id")
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Agent agent;

    /** Longest {@link #name} its column, of the default length, holds: UTF-16 units, as in {@code String.length()}. */
    public static final int NAME_MAX_CHARS = 255;

    @Column(nullable = false)
    public String name;

    @Column(columnDefinition = "TEXT")
    public String description;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    public Type type;

    @Column(name = "cron_expression")
    public String cronExpression;

    /**
     * For {@link Type#INTERVAL} Tasks: the recurrence period in
     * seconds. Mandatory when {@code type=INTERVAL}; null otherwise.
     * Validation happens at scheduling time
     * ({@code TaskSchedulingService.computeFirstFire}) — the entity
     * itself accepts null so a malformed Task can be persisted long
     * enough to be flagged in the UI rather than failing at save.
     */
    @Column(name = "interval_seconds")
    public Long intervalSeconds;

    @Column(name = "scheduled_at")
    public Instant scheduledAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    public Status status = Status.PENDING;

    /**
     * Pause flag. When {@code true}, {@code TaskExecutionHandler}
     * skips the fire body and re-schedules the next occurrence (for
     * INTERVAL/CRON) or removes the row (for IMMEDIATE/SCHEDULED)
     * without invoking {@code TaskExecutor.runTask}. Operators flip
     * this via {@code TaskSchedulingService.pause(taskId)} /
     * {@code resume(taskId)}; toggling does NOT cancel the
     * scheduled_tasks row, so resuming on a CRON Task picks up its
     * existing cadence without operator-side rescheduling.
     */
    @Column(nullable = false)
    public boolean paused;

    /**
     * When true, a one-shot reminder is hard-deleted (task + run history) after
     * a successful COMPLETED fire — a fired one-off reminder has served its
     * purpose and need not linger. Defaults true for reminders at creation and
     * false for regular tasks (which keep their audit history). Enforcement
     * (in {@code TaskExecutor}) is gated on reminder + one-shot type, so it
     * never removes a recurring reminder (which never completes) or a regular
     * task. The user-visible Notification (the nudge) is preserved.
     */
    // @ColumnDefault is load-bearing, not cosmetic: without a DEFAULT, Hibernate
    // emits `ADD COLUMN ... boolean NOT NULL`, which fails when the task table
    // already has rows (can't backfill NULL into a NOT NULL column) — the DDL
    // rolls back, the column never lands, and every Task query then errors on
    // the missing column. The DEFAULT lets the migration backfill existing rows.
    // Any future NOT-NULL column added to an already-populated table needs this.
    @Column(name = "auto_delete_on_complete", nullable = false)
    @ColumnDefault("false")
    public boolean autoDeleteOnComplete;

    @Column(name = "retry_count", nullable = false)
    public int retryCount;

    @Column(name = "max_retries", nullable = false)
    public int maxRetries = 3;

    /**
     * Scheduled runs of a recurring task that failed in a row, each after its retries; a completed
     * run and a resume reset it. {@code tasks.pauseAfterFailedOccurrences} pauses the task when it is reached.
     */
    @Column(name = "failed_occurrences", nullable = false)
    @ColumnDefault("0")
    public int failedOccurrences;

    /** Why JClaw paused this task, shown on the Tasks page until it is resumed; null for a pause by hand. */
    @Column(name = "pause_reason", columnDefinition = "TEXT")
    public String pauseReason;

    @Column(name = "last_error", columnDefinition = "TEXT")
    public String lastError;

    @Column(name = "next_run_at")
    public Instant nextRunAt;

    /**
     * Operator's raw schedule input ("now", "every 30m", "0 0 9 * * *",
     * "@daily", etc.) preserved verbatim for round-trip rendering in the
     * UI and CLI. Operator types "every 30m" → sees "every 30m" back,
     * not the normalized "intervalSeconds=1800". Set by
     * {@link services.ScheduleShorthandParser}; consumed by the Tasks
     * page's schedule column and the chat tool's listRecurringTasks
     * output.
     */
    @Column(name = "schedule_display")
    public String scheduleDisplay;

    /**
     * JCLAW-294 plumbing for JCLAW-295 (delivery layer). Channel +
     * identifier route for the task's output, e.g. "telegram:12345" or
     * "slack:C0123". Stored verbatim; parsed by the
     * {@code DeliveryDispatcher} that JCLAW-295 wires in. Null = no
     * delivery (operator reads the TaskRun row directly). Set through
     * {@link #setDelivery}, which records {@link #deliverySetByOperator} with it.
     */
    @Column(name = "delivery")
    public String delivery;

    /**
     * JF-305: who saved {@link #delivery}. True when the operator or {@code main} did: they may name any
     * conversation, so a fire delivers their {@code web:<id>} whatever the task's agent reaches. False when
     * the agent did, and a fire judges the target as the agent's ({@code services.WebDeliveryScope}).
     * The default is false, so a row from before the column gains no reach. Code in {@code app/} writes
     * it only through {@link #setDelivery} and {@link #agentChangedTheFire}.
     */
    // @ColumnDefault for the reason given on autoDeleteOnComplete.
    @Column(name = "delivery_set_by_operator", nullable = false)
    @ColumnDefault("false")
    public boolean deliverySetByOperator;

    /**
     * Sets {@link #delivery} together with who is saving it. Every writer of the delivery calls this: one
     * that assigned the field alone would leave an earlier saver's reach on the new target.
     *
     * @param byOperatorOrMain whether the operator or {@code main} is saving it; false for any other agent
     */
    public void setDelivery(@Nullable String spec, boolean byOperatorOrMain) {
        delivery = spec;
        deliverySetByOperator = byOperatorOrMain;
    }

    /**
     * An agent other than {@code main} changed what a fire produces or when it fires. The operator and
     * {@code main} lend their reach to the task as it stood when they saved its target, so from here the
     * target is judged as the agent's until one of them saves it again. Kept otherwise, an agent could
     * rewrite a task pointed at another agent's conversation and have its own text delivered there.
     * Pausing, resuming and {@code autoDeleteOnComplete} switch the task on or off as it stands, and
     * do not call this.
     */
    public void agentChangedTheFire() {
        deliverySetByOperator = false;
    }

    /**
     * JCLAW-294 plumbing for JCLAW-295 (delivery layer). "reminder" routes
     * a fire through ReminderDispatcher; no other value changes a fire.
     */
    @Column(name = "payload_type", length = 50)
    public String payloadType;

    /**
     * The chat an agent ran this task from, waiting on its next run's result; {@code TaskRunReports}
     * moves it onto the run the executor opens. Null when nobody is waiting.
     */
    @Column(name = "report_conversation_id")
    public Long reportConversationId;

    /** Whether the turn that asked for the report was owner-initiated; the report's turn is bound to it. */
    @Column(name = "report_owner_initiated")
    public Boolean reportOwnerInitiated;

    /**
     * With {@link #modelId}, the model this task's fires run on instead of the agent's
     * (applied by {@code AgentRunner.runForTask}); null inherits the agent's current model.
     */
    @Column(name = "model_provider", length = 100)
    public String modelProvider;

    /** Model id paired with {@link #modelProvider}; a half-set pin is ignored. */
    @Column(name = "model_id", length = 100)
    public String modelId;

    /**
     * JCLAW-294 plumbing for JCLAW-297 (security: per-task toolset
     * restriction). JSON-encoded array of tool names the agent is
     * allowed to use during this task's fires. Null = no per-task
     * restriction (agent's full toolset applies). ToolRegistry filtering
     * is wired by JCLAW-297.
     */
    @Column(name = "enabled_tool_names", columnDefinition = "TEXT")
    public String enabledToolNames;

    /**
     * JCLAW-294 plumbing for JCLAW-298: a working directory for the task's
     * fires. Unbuilt: {@link services.TaskWriteService#UNBUILT_KEYS} refuses it.
     */
    @Column(name = "workdir", length = 500)
    public String workdir;

    /**
     * JCLAW-294 plumbing for JCLAW-296: a pre-fire condition expression or
     * script. Unbuilt: {@link services.TaskWriteService#UNBUILT_KEYS} refuses it.
     */
    @Column(name = "pre_check", columnDefinition = "TEXT")
    public String preCheck;

    /**
     * JCLAW-294 plumbing for JCLAW-296: a shell script body to run in place
     * of the agent. Unbuilt: {@link services.TaskWriteService#UNBUILT_KEYS} refuses it.
     */
    @Column(name = "script", columnDefinition = "TEXT")
    public String script;

    /**
     * JCLAW-294 plumbing for JCLAW-296: whether a fire skips the agent.
     * Unbuilt: {@link services.TaskWriteService#UNBUILT_KEYS} refuses it.
     *
     * <p>{@code @ColumnDefault} is load-bearing for the same reason as
     * {@link #autoDeleteOnComplete}: the ALTER must backfill existing rows.
     */
    @Column(name = "no_agent", nullable = false)
    @ColumnDefault("false")
    public boolean noAgent;

    /**
     * JCLAW-294 plumbing for JCLAW-298: a JSON array of Task ids whose latest
     * outputs a fire would take as context. Unbuilt:
     * {@link services.TaskWriteService#UNBUILT_KEYS} refuses it.
     */
    @Column(name = "context_from_task_ids", columnDefinition = "TEXT")
    public String contextFromTaskIds;

    /**
     * JCLAW-294 plumbing for JCLAW-298: the most fires a recurring task
     * would run. Unbuilt: {@link services.TaskWriteService#UNBUILT_KEYS} refuses it.
     */
    @Column(name = "repeat_limit")
    public Integer repeatLimit;

    /**
     * JCLAW-261: optional IANA timezone (e.g. {@code "America/New_York"},
     * {@code "Asia/Tokyo"}) for {@link Type#CRON} and {@link Type#SCHEDULED}
     * fire-time resolution. When non-null, the scheduler interprets the
     * cron expression / {@link #scheduledAt} wall-clock in this zone.
     *
     * <p>When null the effective zone comes from {@link services.TimezoneResolver},
     * whose chain ends at the operator's own wall-clock zone ({@code app.timezone},
     * Settings &rarr; Timezone) rather than the server's JVM zone — so a zone-less
     * 9 AM task fires at the operator's 9 AM. The order lives in that class alone:
     * a second copy here is a copy that drifts out of step with the resolver.
     *
     * <p>{@link Type#INTERVAL} and {@link Type#IMMEDIATE} ignore this field —
     * their fire schedule is duration-based, with no wall-clock dependence.
     */
    @Column(name = "timezone", length = 64)
    public String timezone;

    /**
     * JCLAW-1021: the {@code channelType} of the conversation the task was created
     * from ({@code "web"}, {@code "telegram"}, …). A fire drives the tool loop with a
     * stub, unpersisted Conversation, so this column is the fire's only provenance for
     * {@link utils.ChannelOriginTrust}. Null on rows written before the column existed
     * and on headless creation, and null classifies as
     * {@link utils.ChannelOriginTrust.Trust#UNKNOWN} — untrusted, never the operator.
     * Nullable on purpose: a NOT NULL column could not be added to a populated table.
     */
    @Column(name = "origin_channel", length = 50)
    public String originChannel;

    /**
     * JF-148: true when the task was created on a turn where the owner reads the reply alone
     * ({@code DangerousActionGate.ownerReadsAlone}), so every fire is offered {@code jclaw_api}
     * whatever {@link #originChannel} says. Set only at creation; an edit from any other turn
     * clears it and nothing sets it later. Null means not recorded.
     */
    @Column(name = "owner_reads_alone")
    public Boolean ownerReadsAlone;

    /**
     * JF-1066: the id of the conversation the task was created from, so a guest's turn of main reaches only its own
     * chat's tasks. A plain id, not a foreign key: deleting the chat must not delete the owner's task, and an id
     * that no longer matches a chat matches no guest. Null on rows written before the column, on the operator's
     * HTTP creates and on creates from a fire, and null is no chat's.
     */
    @Column(name = "origin_conversation_id")
    public Long originConversationId;

    /**
     * JCLAW-304: mirror this row into the Lucene full-text index under
     * {@link services.search.LuceneIndexer.Scope#TASK} as a virtual
     * document combining {@link #name} and {@link #description}. Same
     * no-throw contract as the TaskRunMessage hook — the indexer
     * catches and logs failures internally so a transient FS issue
     * never aborts the parent JPA transaction.
     */
    @PostPersist
    @PostUpdate
    void onIndexUpsert() {
        if (id != null) {
            var n = name != null ? name : "";
            var d = description != null ? description : "";
            LuceneIndexer.upsert(
                    LuceneIndexer.Scope.TASK,
                    id, n + " " + d);
        }
    }

    @PostRemove
    void onIndexRemove() {
        if (id != null) {
            LuceneIndexer.remove(
                    LuceneIndexer.Scope.TASK, id);
        }
    }

    /**
     * Identify the Task entity to Hibernate by NAME rather than by class literal.
     * In Play 1.x the {@code ApplicationClassloader} can cycle (dev-mode source
     * reload, prod-mode init/teardown races between precompile and runtime),
     * leaving Hibernate's metamodel holding {@code Task.class} from one
     * classloader instance while a runtime call site captures the literal from
     * another. Both classes are named {@code models.Task} but
     * {@code clazz1 != clazz2}, so the typed query fails with
     * "Type specified for TypedQuery [models.Task] is incompatible with the
     * query return type of the same name". Using
     * {@link org.hibernate.query.NativeQuery#addEntity(String)} sidesteps the
     * mismatch — Hibernate looks the entity up in its own metadata by string
     * name, so whichever Class instance the metamodel holds is the one applied.
     */
    private static final String TASK_ENTITY_NAME = "models.Task";

    @SuppressWarnings("unchecked")
    public static List<Task> findByStatus(Status status) {
        return JPA.em()
                .createNativeQuery("SELECT * FROM task WHERE status = ?1")
                .unwrap(NativeQuery.class)
                .addEntity(TASK_ENTITY_NAME)
                .setParameter(1, status.name())
                .getResultList();
    }

    /**
     * Recurring (CRON + INTERVAL) Tasks for the given agent that are
     * still active. Agent-scoped: one agent must never see another agent's
     * recurring schedule (agent isolation).
     */
    public static List<Task> findRecurring(Agent agent) {
        return Task.find(
                "agent = ?1 AND type IN (?2) AND status != ?3",
                agent, Type.REPEATING, Status.CANCELLED).fetch();
    }

    /**
     * Reminder Tasks ({@code payloadType="reminder"}) for the given agent
     * still due to fire — {@code PENDING} (a one-shot waiting) or
     * {@code ACTIVE} (a recurring reminder). Excludes fired/canceled
     * reminders so the agent's {@code listReminders} surfaces only what it
     * can still edit or cancel by name — the {@code /reminders} page's
     * {@code /api/tasks?payloadType=reminder} query narrowed to upcoming
     * fires. Exact {@code "reminder"} match mirrors the REST list filter
     * ({@code ApiTasksController.list}). Agent-scoped for the same
     * agent-isolation reason as {@link #findRecurring} — one agent must
     * never see another's reminders.
     */
    public static List<Task> findReminders(Agent agent) {
        return Task.find(
                "agent = ?1 AND payloadType = ?2 AND status IN (?3, ?4)",
                agent, "reminder", Status.PENDING, Status.ACTIVE).fetch();
    }
}
