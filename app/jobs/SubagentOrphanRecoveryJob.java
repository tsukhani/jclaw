package jobs;

import mcp.McpAllowlist;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import play.db.jpa.NoTransaction;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import services.CodingRunFolders;
import services.EventLogger;
import services.NotificationBus;
import services.SubagentRegistry;
import services.Tx;
import utils.AppClock;

import java.nio.file.Path;
import java.util.List;

/**
 * JCLAW-270: boot-time sweep for orphaned async-spawn rows.
 *
 * <p>Async-spawn child runs (JCLAW-270) execute on dedicated virtual threads —
 * they do not survive a JVM restart. Any {@link SubagentRun} row left in
 * {@link SubagentRun.Status#RUNNING} when this job fires therefore belongs to
 * either a freshly-issued spawn that hasn't begun yet (raced this job), or a
 * pre-restart orphan whose VT vanished. The threshold {@link #ORPHAN_AGE_SECONDS}
 * separates the two — rows younger than the threshold are left alone; rows
 * older are stamped {@code FAILED} with a clear {@code outcome} so the audit
 * log reflects truth.
 *
 * <p><b>No completion announce.</b> The orphaned run's parent Conversation
 * may have moved on (the operator could have closed it, kept chatting, or
 * deleted it); surfacing a stale "your subagent failed" card hours after the
 * fact would be more disruptive than helpful. The audit row + the WARN-level
 * EventLog row are enough — operators inspecting the events page can pivot to
 * the child conversation directly.
 *
 * <p>Synchronous-spawn rows can also be orphaned by a JVM kill mid-run; this
 * job handles them identically (same RUNNING state in the DB, same lack of
 * an in-process Future to resume). The sweep is a one-shot at boot, not a
 * recurring job — there is no in-flight detection during steady state, only
 * "leftovers from the prior JVM."
 *
 * <p>JCLAW-664: external coding-harness runs ({@code runtime:"acp"}) are the
 * same {@link SubagentRun} rows in the same RUNNING state, so this sweep
 * reconciles them too. Their in-memory {@code Process} handle
 * ({@link services.SubagentRegistry}) does not survive a restart any more than
 * a VT does — the row is stamped FAILED here so the audit log reflects truth.
 * (Reaping a harness OS process that outlived the JVM is out of scope: no PID
 * is persisted, and a normal shutdown already tears its process down.)
 *
 * <p>{@code @NoTransaction}: each orphan's mark commits on its own, so one the database rejects costs only that orphan.
 */
@OnApplicationStart
@NoTransaction
public class SubagentOrphanRecoveryJob extends Job<Void> {

    private static final String EVENT_CATEGORY_SUBAGENT = "subagent";

    /**
     * Minimum age before a {@code RUNNING} row is considered orphaned.
     * Larger than the typical bootstrap-to-startup window for fresh spawns,
     * small enough that a real orphan doesn't sit RUNNING for hours.
     */
    static final long ORPHAN_AGE_SECONDS = 60;

    private static volatile @Nullable Long marksFailForTest;

    /**
     * Test seam: whether the mark of run {@code runId} fails inside the database ahead of its write, as when the database
     * cannot be written; null fails none. Process-wide, so it reaches the job's own thread.
     */
    public static void failMarksForTest(@Nullable Long runId) {
        marksFailForTest = runId;
    }

    @Override
    public void doJob() {
        var cutoff = AppClock.now().minusSeconds(ORPHAN_AGE_SECONDS);
        List<SubagentRun> orphans;
        try {
            orphans = Tx.run(() -> SubagentRun.find(
                    "status = ?1 AND startedAt < ?2",
                    SubagentRun.Status.RUNNING, cutoff).fetch());
        } catch (RuntimeException e) {
            EventLogger.warn(EVENT_CATEGORY_SUBAGENT,
                    "SubagentOrphanRecoveryJob query failed: " + e.getMessage());
            return;
        }
        if (orphans.isEmpty()) return;

        for (var orphan : orphans) {
            var failed = markFailed(orphan.id);
            if (failed == null) continue;
            if (failed.workdir != null) CodingRunFolders.removeRunCaches(Path.of(failed.workdir), failed.id);
            // A throw would fail this synchronous start job, and with it the boot.
            try {
                SubagentRegistry.publishRunEvent(NotificationBus.BUS_SUBAGENT_RUN_ENDED, failed);
            } catch (RuntimeException e) {
                EventLogger.warn(EVENT_CATEGORY_SUBAGENT, "Orphaned SubagentRun " + orphan.id
                        + " was marked FAILED but its end was not announced: " + e.getMessage());
            }
            EventLogger.warn(EVENT_CATEGORY_SUBAGENT,
                    "Marked orphaned SubagentRun " + orphan.id + " FAILED at boot");
        }
        EventLogger.flush();
    }

    /** The run as marked FAILED, or null when it was no longer RUNNING or its mark failed. */
    private static @Nullable SubagentRun markFailed(Long orphanId) {
        try {
            return Tx.run(() -> {
                if (orphanId.equals(marksFailForTest)) {
                    JPA.em().createNativeQuery("SELECT * FROM subagent_run_unwritable_in_test").getResultList();
                }
                var fresh = (SubagentRun) SubagentRun.findById(orphanId);
                if (fresh == null || fresh.status != SubagentRun.Status.RUNNING) return null;
                fresh.status = SubagentRun.Status.FAILED;
                fresh.endedAt = AppClock.now();
                fresh.outcome = "Subagent run did not survive JVM restart (VT / harness process gone)";
                fresh.save();
                McpAllowlist.releaseSubagentGrants(fresh.childAgent);
                return fresh;
            });
        } catch (RuntimeException e) {
            EventLogger.warn(EVENT_CATEGORY_SUBAGENT,
                    "Failed to recover orphaned SubagentRun " + orphanId + ": " + e.getMessage());
            return null;
        }
    }
}
