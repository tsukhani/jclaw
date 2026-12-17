package tools;

import agents.ToolContext;
import mcp.McpAllowlist;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.SubagentRun;
import models.TaskRun;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import services.NotificationBus;
import services.SubagentRegistry;
import services.Tx;
import tools.SubagentSpawnTool.SyncRunOutcome;
import utils.AppClock;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;


/**
 * JCLAW-677: all {@link SubagentRun} audit-row DB access for the spawn flow,
 * extracted from {@link SubagentSpawnTool}: the RUNNING insert, the terminal
 * updates (sync + async), and the lookups the run paths need.
 */
final class SubagentRunStore {

    private SubagentRunStore() {}

    /** Insert the SubagentRun audit row and return the generated id. The caller must hold no
     *  transaction (SubagentSpawnTool refuses one that does): {@link Tx#run} would join it,
     *  and the child's thread could not read the row before it commits (JF-163). JCLAW-326: persist
     *  the spawn-time {@code label} on the row so {@code conversation_list} can filter / display
     *  without re-parsing per-run announce-message metadata JSON.
     *
     *  @throws RunNotRecorded when the row's own transaction fails, before the run's start is published */
    static Long insertSubagentRun(Long parentAgentId, @Nullable Long childAgentId,
                                  @Nullable Long parentConvId, @Nullable Long parentTaskRunId,
                                  @Nullable Long childConvId, @Nullable String label, boolean codingHarness) {
        SubagentRun inserted;
        try {
            inserted = Tx.run(() -> {
                var run = new SubagentRun();
                run.parentAgent = Agent.findById(parentAgentId);
                run.childAgent = Agent.findById(childAgentId);
                run.parentConversation = parentConvId == null ? null : Conversation.findById(parentConvId);
                run.parentTaskRun = parentTaskRunId == null ? null : TaskRun.findById(parentTaskRunId);
                run.childConversation = Conversation.findById(childConvId);
                run.label = label != null && !label.isBlank() ? label : null;
                // Recorded at the insert: a run refused approval or a folder fails before it has a workdir to show for it.
                run.runtime = codingHarness ? SubagentSpawnTool.RUNTIME_ACP : null;
                SubagentSpawnTool.failChildSetupStepIfAskedForTest(SubagentSpawnTool.ChildSetupStep.RUN);
                // status defaults to RUNNING, startedAt populated by @PrePersist.
                run.save();
                return run;
            });
        } catch (RuntimeException e) {
            throw new RunNotRecorded(e);
        }
        SubagentRegistry.publishRunEvent(NotificationBus.BUS_SUBAGENT_RUN_STARTED, inserted);
        return inserted.id;
    }

    /** {@link #insertSubagentRun}'s row was not recorded: its transaction failed with {@code failure}. */
    static final class RunNotRecorded extends RuntimeException {
        final RuntimeException failure;

        RunNotRecorded(RuntimeException failure) {
            super(failure);
            this.failure = failure;
        }
    }

    /**
     * Step 5: write the terminal SubagentRun update in its own short Tx.
     * JCLAW-271 / JCLAW-291: belt-and-suspenders against a race where the
     * kill flipped the row but our future.get returned a non-cancel
     * exception path first — re-check the row's status in DB before
     * overwriting.
     */
    static void persistTerminalRun(Long runId, SubagentRun.Status status, String outcome) {
        var ended = Tx.run(() -> {
            var fresh = (SubagentRun) SubagentRun.findById(runId);
            if (fresh != null && fresh.status != SubagentRun.Status.KILLED) {
                fresh.status = status;
                fresh.endedAt = AppClock.now();
                fresh.outcome = outcome;
                fresh.save();
                McpAllowlist.releaseSubagentGrants(fresh.childAgent);
                return fresh;
            }
            return null;
        });
        if (ended != null) SubagentRegistry.publishRunEvent(NotificationBus.BUS_SUBAGENT_RUN_ENDED, ended);
    }

    /**
     * Async variant of {@link #persistTerminalRun}: wraps the Tx in a
     * Throwable catch so a persistence failure logs but never aborts the
     * announce post. {@link SubagentRun#outcome} is the reply on COMPLETED
     * and the error reason otherwise — matches the synchronous path's
     * semantics.
     */
    @SuppressWarnings("java:S1181")
    static void persistAsyncTerminalRun(Long runId, SyncRunOutcome outcome) {
        final var finalStatus = outcome.terminalStatus();
        final var outcomeText = finalStatus == SubagentRun.Status.COMPLETED
                ? outcome.reply()
                : outcome.errorReason();
        try {
            var ended = Tx.run(() -> {
                var fresh = (SubagentRun) SubagentRun.findById(runId);
                if (fresh != null && fresh.status != SubagentRun.Status.KILLED) {
                    fresh.status = finalStatus;
                    fresh.endedAt = AppClock.now();
                    fresh.outcome = outcomeText;
                    fresh.save();
                    McpAllowlist.releaseSubagentGrants(fresh.childAgent);
                    return fresh;
                }
                return null;
            });
            if (ended != null) SubagentRegistry.publishRunEvent(NotificationBus.BUS_SUBAGENT_RUN_ENDED, ended);
        } catch (Throwable t) {
            EventLogger.warn(SubagentSpawnTool.SUBAGENT_CHANNEL,
                    "Failed to persist terminal SubagentRun update for run " + runId
                            + ": " + t.getMessage());
        }
    }

    /** How many finished runs a subagent_yield all=true with nothing outstanding names. */
    private static final int FINISHED_NAMED = 10;

    /** A finished run's result as subagent_yield returns it, read back from its row; null unless it ended in the
     *  dispatching conversation or task. */
    static @Nullable Map<String, Object> savedOutcome(Long runId) {
        var taskRunId = ToolContext.taskRunId();
        var convId = ToolContext.conversationId();
        return Tx.run(() -> {
            var run = (SubagentRun) SubagentRun.findById(runId);
            if (run == null || run.status == SubagentRun.Status.RUNNING) return null;
            var inScope = taskRunId != null
                    ? run.parentTaskRun != null && taskRunId.equals(run.parentTaskRun.id)
                    : convId != null && run.parentConversation != null && convId.equals(run.parentConversation.id);
            if (!inScope) return null;
            var completed = run.status == SubagentRun.Status.COMPLETED;
            var m = new LinkedHashMap<String, Object>();
            m.put(SubagentSpawnTool.FIELD_RUN_ID, String.valueOf(runId));
            m.put(SubagentSpawnTool.FIELD_REPLY, completed && run.outcome != null ? run.outcome : "");
            m.put(SubagentSpawnTool.FIELD_STATUS, run.status.name());
            if (!completed && run.outcome != null) m.put(SubagentSpawnTool.FIELD_ERROR, run.outcome);
            return m;
        });
    }

    /** The dispatching conversation's or task's newest finished runs, newest first, as {@code {run_id, status}}. */
    static List<Map<String, Object>> recentFinished() {
        var taskRunId = ToolContext.taskRunId();
        var scopeId = taskRunId != null ? taskRunId : ToolContext.conversationId();
        if (scopeId == null) return List.of();
        var scope = taskRunId != null ? "parentTaskRun.id" : "parentConversation.id";
        return Tx.run(() -> {
            var named = new ArrayList<Map<String, Object>>();
            for (Object o : SubagentRun.find(scope + " = ?1 AND status <> ?2 ORDER BY id DESC",
                    scopeId, SubagentRun.Status.RUNNING).fetch(FINISHED_NAMED)) {
                var run = (SubagentRun) o;
                var m = new LinkedHashMap<String, Object>();
                m.put(SubagentSpawnTool.FIELD_RUN_ID, String.valueOf(run.id));
                m.put(SubagentSpawnTool.FIELD_STATUS, run.status.name());
                named.add(m);
            }
            return named;
        });
    }

    static @Nullable String lookupAgentName(@Nullable Long id) {
        if (id == null) return null;
        return Tx.run(() -> {
            var a = (Agent) Agent.findById(id);
            return Agent.nameOf(a);
        });
    }

    /**
     * JCLAW-424 (AC5): the child's most recent assistant message, captured on a
     * timeout so the parent can salvage partial work. Empty when the child timed
     * out before producing any response, or on any lookup error (defensive — a
     * partial-capture failure must never mask the timeout outcome itself).
     */
    @SuppressWarnings("java:S1181")
    static String capturePartialReply(Long runId) {
        if (runId == null) return "";
        try {
            return Tx.run(() -> {
                var run = (SubagentRun) SubagentRun.findById(runId);
                if (run == null || run.childConversation == null) return "";
                Message last = Message.find(
                        "conversation.id = ?1 and role = ?2 order by createdAt desc, id desc",
                        run.childConversation.id, MessageRole.ASSISTANT.value).first();
                return last != null && last.content != null ? last.content : "";
            });
        } catch (Throwable t) {
            EventLogger.warn(SubagentSpawnTool.SUBAGENT_CHANNEL,
                    "Failed to capture partial reply for run " + runId + ": " + t.getMessage());
            return "";
        }
    }
}
