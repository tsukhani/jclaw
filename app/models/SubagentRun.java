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
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import play.db.jpa.Model;
import services.search.LuceneIndexer;
import utils.AppClock;

import java.time.Instant;

/**
 * Audit row for a single subagent invocation (JCLAW-264). When a parent agent
 * spawns a child as a subagent (JCLAW-265), one row is written at spawn time
 * with {@link Status#RUNNING} and the start timestamp, then updated when the
 * child terminates with the terminal status and {@link #outcome} (the child's
 * final reply on success, or an error message on failure).
 *
 * <p>The FKs make the audit log self-contained: which agent spawned which,
 * from which conversation or task fire, and where the child's own conversation
 * lives. Both agents and the child conversation are required; a run has a parent
 * conversation or a parent task run, never both.
 *
 * <p>Indexed on {@code parent_agent_id} for "show me everything a given
 * parent has spawned," {@code started_at} for time-ordered scans, and
 * {@code status} for filtering running vs. terminal rows.
 *
 * <p>This entity carries no spawning logic — that's JCLAW-265's job.
 */
@Entity
@Table(name = "subagent_run", indexes = {
        @Index(name = "idx_subagent_run_parent_agent", columnList = "parent_agent_id"),
        @Index(name = "idx_subagent_run_started_at", columnList = "started_at"),
        @Index(name = "idx_subagent_run_status", columnList = "status")
})
// An update writes only the columns it changed (JF-1224). A run's end, the parent's yield on it and a coding run's folder
// are written by different threads, and a full update would put back what its transaction read before another committed:
// a lost yield flag leaves the parent suspended for good, and a lost end has a killed run read as running.
@DynamicUpdate
public class SubagentRun extends Model {

    public enum Status { RUNNING, COMPLETED, FAILED, KILLED, TIMEOUT }

    /**
     * JCLAW-733: guard the run lifecycle. A row starts {@link Status#RUNNING}
     * (constructor default) and settles exactly once into a terminal status
     * (COMPLETED / FAILED / KILLED / TIMEOUT); a terminal row never transitions
     * again. Sets {@link #status} to {@code next} when legal, otherwise throws
     * {@link IllegalStateException} — so a double-settle (e.g. a late
     * {@code COMPLETED} racing a {@code KILLED}) fails fast instead of silently
     * overwriting the recorded outcome. A same-state assignment is an allowed
     * no-op. Does not persist — callers {@code save()} as before.
     */
    public void transitionTo(Status next) {
        if (next == null) {
            throw new IllegalArgumentException("next status must not be null");
        }
        // Legal iff no-op, or leaving the sole non-terminal state RUNNING.
        if (next != status && status != Status.RUNNING) {
            throw new IllegalStateException(
                    "Illegal subagent-run status transition: " + status + " -> " + next);
        }
        status = next;
    }

    @ManyToOne(optional = false)
    @JoinColumn(name = "parent_agent_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Agent parentAgent;

    @ManyToOne(optional = false)
    @JoinColumn(name = "child_agent_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Agent childAgent;

    /** The chat that started the run; null when a task fire did, see {@link #parentTaskRun}. */
    @ManyToOne
    @JoinColumn(name = "parent_conversation_id")
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Conversation parentConversation;

    /**
     * The task fire that started the run, which is deleted with it
     * ({@code SubagentRegistry.deleteRunsStartedBy}). SET NULL is only the net for a run that
     * starts while its task run is being deleted.
     */
    @ManyToOne
    @JoinColumn(name = "parent_task_run_id")
    @OnDelete(action = OnDeleteAction.SET_NULL)
    public TaskRun parentTaskRun;

    @ManyToOne(optional = false)
    @JoinColumn(name = "child_conversation_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Conversation childConversation;

    @Column(name = "started_at", nullable = false, updatable = false)
    public Instant startedAt;

    @Column(name = "ended_at")
    public Instant endedAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    public Status status = Status.RUNNING;

    /**
     * JCLAW-326: operator-provided short display name passed to
     * {@code subagent_spawn}'s {@code label} param, persisted here so
     * {@code conversation_list} can filter (label-glob) and surface a stable
     * display column without parsing the per-run announce-message metadata
     * JSON. Null for pre-JCLAW-326 rows; treated as "unnamed" by the list
     * tool.
     */
    @Column(length = 255)
    public String label;

    /**
     * The child's final reply when {@link #status} is {@link Status#COMPLETED},
     * or an error / interruption message for the terminal failure statuses.
     * Null while the run is still {@link Status#RUNNING}.
     */
    @Column(columnDefinition = "TEXT")
    public String outcome;

    /** JCLAW-666: the harness working directory for a runtime=acp coding
     *  session — its own folder under workspace/<agent>/coding/ by default,
     *  or under the subagent.acp.workdir parent. Null for non-acp runs.
     *  Coding artifacts live HERE (the agent's workspace), not in
     *  MessageAttachment — this path is how the operator and the
     *  CodingRunMonitor find them. */
    @Column(length = 512)
    public String workdir;

    /** {@code acp} for a run handed to the external coding harness; null for a native run and for a row written before this column. */
    @Column(length = 16)
    public String runtime;

    /**
     * JCLAW-273: yield-resume flag for async spawns. When the parent agent
     * invokes {@code subagent_yield} mid-turn with this run id, the tool
     * flips this column to {@code true} and the parent's {@code AgentRunner}
     * loop exits without emitting a final assistant reply. The async-spawn
     * announce VT reads this column after the child terminates and switches
     * the announce-message role from {@code SYSTEM} (the default JCLAW-270
     * fire-and-forget shape) to {@code USER}, then calls
     * {@code AgentRunner.resumeAndDeliver} on the parent conversation so the parent's
     * logical turn resumes with the child's reply as its next user input.
     *
     * <p>Defaults to {@code false} for every plain async spawn that the
     * parent never yields into; that branch keeps the JCLAW-270 semantics
     * (system-role announce, no resume call) unless
     * {@code subagent.wakeOnCompletion} is on.
     */
    @Column(nullable = false)
    public boolean yielded = false;

    /**
     * JCLAW-326: optional caller-tightened resume timeout. When
     * {@code subagent_yield} is invoked with an explicit
     * {@code timeoutSeconds} smaller than the spawn-time
     * {@code runTimeoutSeconds}, the value lands here and a watchdog VT
     * (registered via {@link services.SubagentRegistry#scheduleYieldTimeout})
     * fires a synthetic {@code TimeoutException} into the in-flight future
     * once the window elapses, so the parent's logical turn resumes with a
     * {@code TIMEOUT} announce instead of parking for the full spawn budget.
     *
     * <p>Null when no yield is in flight, or when the yield call accepted
     * the spawn-time budget. The watchdog reads the row at scheduling time;
     * later edits to this column do NOT retroactively rearm an already-armed
     * watchdog (re-yielding the same run is rejected at the tool layer).
     */
    @Column(name = "yield_timeout_seconds")
    public Integer yieldTimeoutSeconds;

    @PrePersist
    void onCreate() {
        if (startedAt == null) startedAt = AppClock.now();
    }

    /**
     * JCLAW-304: mirror this row into the Lucene full-text index under
     * {@link services.search.LuceneIndexer.Scope#SUBAGENT_RUN} as a
     * virtual document combining {@link #label} and {@link #outcome}.
     * The hook fires on every persist and update; {@code outcome} is
     * null while the run is RUNNING, but indexing it as an empty string
     * is harmless — the row gets a fresh content document once the
     * announce-VT writes the terminal outcome and the same hook fires
     * again on that update. Same no-throw contract as the TaskRunMessage
     * hook — the indexer catches and logs failures internally so a
     * transient FS issue never aborts the parent JPA transaction.
     */
    @PostPersist
    @PostUpdate
    void onIndexUpsert() {
        if (id != null) {
            var l = label != null ? label : "";
            var o = outcome != null ? outcome : "";
            LuceneIndexer.upsert(
                    LuceneIndexer.Scope.SUBAGENT_RUN,
                    id, l + " " + o);
        }
    }

    @PostRemove
    void onIndexRemove() {
        if (id != null) {
            LuceneIndexer.remove(
                    LuceneIndexer.Scope.SUBAGENT_RUN, id);
        }
    }
}
