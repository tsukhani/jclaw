package models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import play.db.jpa.Model;
import utils.AppClock;

import java.time.Instant;

/**
 * One execution of a {@link Task}. Created when db-scheduler fires the task,
 * closed when the agent loop (or a reminder's verbatim delivery) finishes.
 *
 * <p>A Task has one row in {@code task}; a fire produces one row in
 * {@code task_run} plus N rows in {@code task_run_message}. Recurring tasks
 * (INTERVAL, CRON) produce one TaskRun per fire — the chain of runs across
 * time is the audit trail.
 *
 * <p>{@link #completedAt} is nullable: a row whose status is still
 * {@code RUNNING} has no completion yet. A fire a stop of JClaw cut off
 * keeps RUNNING until the next start's {@code BootConsistencyCheck} closes it
 * FAILED, with completedAt set then and the reason in {@link #error}; the
 * fire is not run again (JF-355).
 *
 * <p>Part of JCLAW-21's Tasks foundation. Schema is managed by Hibernate
 * auto-DDL ({@code jpa.ddl=update}); no separate migration file required.
 */
@Entity
@Table(name = "task_run", indexes = {
        @Index(name = "idx_task_run_task", columnList = "task_id"),
        @Index(name = "idx_task_run_started", columnList = "started_at"),
        @Index(name = "idx_task_run_status", columnList = "status")
})
public class TaskRun extends Model {

    public enum Status { RUNNING, COMPLETED, FAILED, CANCELLED }

    public enum DeliveryStatus { NOT_REQUESTED, DELIVERED, NOT_DELIVERED, UNKNOWN }

    @ManyToOne(optional = false)
    @JoinColumn(name = "task_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Task task;

    @Column(name = "started_at", nullable = false)
    public Instant startedAt;

    @Column(name = "completed_at")
    public Instant completedAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    public Status status = Status.RUNNING;

    @Column(name = "duration_ms")
    public Long durationMs;

    @Column(columnDefinition = "TEXT")
    public String error;

    @Column(name = "output_summary", columnDefinition = "TEXT")
    public String outputSummary;

    @Enumerated(EnumType.STRING)
    @Column(name = "delivery_status")
    public DeliveryStatus deliveryStatus;

    @Column(name = "delivery_target", columnDefinition = "TEXT")
    public String deliveryTarget;

    @Column(name = "delivery_error", columnDefinition = "TEXT")
    public String deliveryError;

    @Column(name = "trace_json", columnDefinition = "TEXT")
    public String traceJson;

    /**
     * The chat waiting on this run's result, cleared when {@code TaskRunReports} posts it there, so a
     * run reports once. A run that ends without reporting (a restart or a shutdown cut it short, a retry
     * follows) hands it to the task's next run.
     */
    @Column(name = "report_conversation_id")
    public Long reportConversationId;

    /** Whether the turn that asked for the report was owner-initiated. */
    @Column(name = "report_owner_initiated")
    public Boolean reportOwnerInitiated;

    /**
     * The chat that ran this run, set with {@link #reportConversationId} but kept once the report is posted, so
     * the chat's background work still lists the run after it ends (JF-207).
     */
    @Column(name = "ran_from_conversation_id")
    public Long ranFromConversationId;

    @Column(name = "created_at", nullable = false, updatable = false)
    public Instant createdAt;

    @PrePersist
    void onCreate() {
        var now = AppClock.now();
        if (createdAt == null) createdAt = now;
        if (startedAt == null) startedAt = now;
    }
}
