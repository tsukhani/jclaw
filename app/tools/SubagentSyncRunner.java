package tools;

import agents.AgentRunner;
import agents.RunCancelledException;
import agents.ToolContext;
import models.Agent;
import models.Conversation;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import services.ConfigService;
import services.SubagentRegistry;
import services.Tx;
import tools.SubagentSpawnTool.SyncRunOutcome;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JCLAW-677: synchronous child dispatch and the timeout/cancel policy.
 * Dispatches the child run to a virtual thread and enforces the idle/ceiling
 * budgets via {@link #awaitFuture}.
 */
final class SubagentSyncRunner {

    /** JCLAW-424: bounded grace after a timeout flips the cooperative-stop flag,
     *  giving the child's next checkpoint a chance to observe it and stop cleanly
     *  before the spawn path unregisters the run. A child inside a model call
     *  meets no checkpoint until the call returns, so it takes the whole grace. */
    private static final Duration STOP_GRACE = Duration.ofSeconds(3);

    private static volatile Duration stopGrace = STOP_GRACE;

    private SubagentSyncRunner() {}

    /** {@link SubagentSpawnTool#setStopGraceForTest}'s seam. */
    static void setStopGraceForTest(@Nullable Duration grace) {
        stopGrace = Objects.requireNonNullElse(grace, STOP_GRACE);
    }

    /**
     * Step 4: dispatch the child run to a virtual thread, enforce the
     * idle and ceiling budgets, and translate the await
     * outcome into a {@link SyncRunOutcome}. The child Agent + Conversation
     * are re-fetched inside the VT so they're managed in a fresh persistence
     * context.
     *
     * <p>JCLAW-267: inline mode wraps the runner in
     * {@link services.ConversationService#withSubagentRunIdMarker} so every Message
     * AgentRunner persists during the child run carries the SubagentRun id
     * for the chat UI's nested-turn folding. Session mode runs the child
     * unmarked, in its own Conversation.
     *
     * <p>JCLAW-291: cooperative-cancel registration via
     * {@link services.SubagentRegistry}. We deliberately do NOT capture the
     * carrier Thread — see services.SubagentRegistry's class comment for
     * the H2 FileChannel post-mortem.
     */
    @SuppressWarnings("java:S1181")
    static SyncRunOutcome runChildSynchronously(Long runId, @Nullable Long childAgentId,
                                                @Nullable Long childConvId, ChildMessage message,
                                                int timeoutSeconds, boolean inlineMode,
                                                @Nullable AtomicInteger handOffs) {
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(runId, future);
        Thread.ofVirtual().name("subagent-" + runId).start(() -> {
            try {
                var childAgent = Tx.run(() -> (Agent) Agent.findById(childAgentId));
                var childConv = Tx.run(() -> (Conversation) Conversation.findById(childConvId));
                if (childAgent == null || childConv == null) {
                    throw new IllegalStateException(
                            "Subagent rows vanished before AgentRunner.run");
                }
                future.complete(SubagentRegistry.callAsRun(runId, handOffs,
                        () -> SubagentAcpRunner.executeChildRun(runId, childAgent, childConv, message, inlineMode)));
            } catch (Throwable t) {
                message.discardFiles();
                future.completeExceptionally(t);
            }
        });

        try (var _ = SubagentRegistry.turnWaitsFor(List.of(runId))) {
            int ceilingSeconds = ConfigService.getInt(SubagentSpawnTool.MAX_WALLCLOCK_KEY,
                    SubagentSpawnTool.DEFAULT_MAX_WALLCLOCK_SECONDS);
            return awaitFuture(future, timeoutSeconds, ceilingSeconds, runId);
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    /**
     * JCLAW-424: await the child future on an IDLE-timeout model. The run times
     * out only once it has been INACTIVE (no {@link services.SubagentRegistry#touch})
     * for {@code idleBudgetSeconds}, or once its total runtime reaches the
     * operator-configured {@link SubagentSpawnTool#MAX_WALLCLOCK_KEY} ceiling.
     * An actively-working child resets the idle clock at every LLM round / tool
     * call (see {@link agents.AgentRunner#checkSubagentCancel}) and so never trips
     * the idle budget — fixing the prior failure mode where a child still producing
     * output (e.g. a long report-generation turn) was killed at a fixed
     * wall-clock deadline. Every other terminal path (success, kill,
     * yield-watchdog timeout, runner exception) is translated to a uniform
     * {@link SyncRunOutcome} exactly as before.
     */
    static SyncRunOutcome awaitFuture(
            CompletableFuture<AgentRunner.RunResult> future,
            int idleBudgetSeconds, int ceilingSeconds, Long runId) {
        long idleBudgetNanos = TimeUnit.SECONDS.toNanos(Math.max(1, idleBudgetSeconds));
        long ceilingNanos = ceilingSeconds <= 0 ? Long.MAX_VALUE : TimeUnit.SECONDS.toNanos(ceilingSeconds);
        long startNanos = System.nanoTime();
        var parentStopped = new AtomicBoolean(false);
        var relay = SubagentChatBridge.relayActivity(List.of(runId), SubagentChatBridge.ACTIVITY_RELAY_INTERVAL);
        try (var _ = ToolContext.onCancel(() -> {
                parentStopped.set(true);
                SubagentRegistry.kill(runId, SubagentSpawnTool.PARENT_STOPPED_REASON);
            });
             var _ = SubagentRegistry.waitingOn(List.of(runId))) {
            try {
                // Activity only moves the idle budget's end later, so neither budget can run out before this wait does.
                long untilABudgetEnds = Math.min(idleBudgetNanos, ceilingNanos);
                while (!endsWithin(future, untilABudgetEnds)) {
                    long elapsedNanos = System.nanoTime() - startNanos;
                    long idleNanos = SubagentRegistry.nanosSinceActivity(runId);
                    if (idleNanos < 0) idleNanos = elapsedNanos; // unregistered fallback
                    if (idleNanos >= idleBudgetNanos) {
                        return stopChildOnTimeout(future, runId,
                                "Subagent run exceeded its %d-second idle budget (no activity)".formatted(idleBudgetSeconds));
                    }
                    if (elapsedNanos >= ceilingNanos) {
                        return stopChildOnTimeout(future, runId,
                                "Subagent run exceeded the absolute %d-second ceiling".formatted(ceilingSeconds));
                    }
                    untilABudgetEnds = Math.min(idleBudgetNanos - idleNanos, ceilingNanos - elapsedNanos);
                }
                return endedOutcome(future.get(), runId);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                var reason = "Parent thread interrupted while awaiting subagent";
                return new SyncRunOutcome("", SubagentRun.Status.FAILED, reason, reason, false, false);
            } catch (CancellationException _) {
                // JCLAW-291: kill primitive canceled our Future. Registry already KILLED.
                return new SyncRunOutcome("", SubagentRun.Status.KILLED,
                        parentStopped.get() ? SubagentSpawnTool.PARENT_STOPPED_REASON : killReason(runId), null,
                        true, false);
            } catch (ExecutionException ee) {
                return fromExecutionException(ee, runId);
            }
        } finally {
            relay.cancel(false);
        }
    }

    /** Whether {@code future} ends within {@code nanos}, in whatever way; one still open is left open. */
    private static boolean endsWithin(CompletableFuture<?> future, long nanos) throws InterruptedException {
        try {
            // completeOnTimeout runs on the JDK's delay scheduler, so a run's virtual thread parks untimed (JDK-8373224).
            return future.handle((_, _) -> true).completeOnTimeout(false, nanos, TimeUnit.NANOSECONDS).get();
        } catch (ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    static final String KILLED_REASON = "Killed by operator";
    static final String TRANSCRIPT_STOP_REASON = "Killed by operator via Stop in the subagent's chat";
    static final String SUSPENDED_REASON = "The subagent stopped its turn to wait for another run and gave no reply.";

    /** The reason the kill that ended {@code runId} gave, which its row records too. */
    private static String killReason(Long runId) {
        return Objects.requireNonNullElse(SubagentRegistry.killReason(runId), KILLED_REASON);
    }

    private static SyncRunOutcome endedOutcome(AgentRunner.@Nullable RunResult result, Long runId) {
        // Stop on a session child's own transcript kills the run, as /subagent kill does (JF-197).
        if (result != null && result.stopped()) {
            SubagentRegistry.kill(runId, TRANSCRIPT_STOP_REASON);
            return new SyncRunOutcome("", SubagentRun.Status.KILLED, TRANSCRIPT_STOP_REASON, null, true, false);
        }
        // Nothing resumes a child's turn, so one that suspended anyway has no reply to give (JF-168).
        if (result != null && result.yielded()) {
            releaseYields(result.yieldedRunIds());
            return new SyncRunOutcome("", SubagentRun.Status.FAILED, SUSPENDED_REASON, SUSPENDED_REASON,
                    false, false);
        }
        var reply = result == null ? "" : result.response();
        var truncated = result != null && result.truncated();
        return new SyncRunOutcome(reply, SubagentRun.Status.COMPLETED,
                reply, null, false, truncated);
    }

    /** Undo the yields a dead child turn installed, so no run's end resumes it and delivers to its parent's chat. */
    private static void releaseYields(List<Long> runIds) {
        if (runIds.isEmpty()) return;
        runIds.forEach(SubagentRegistry::cancelYieldTimeout);
        Tx.run(() -> {
            for (var id : runIds) {
                var run = (SubagentRun) SubagentRun.findById(id);
                if (run != null && run.yielded) {
                    run.yielded = false;
                    run.save();
                }
            }
        });
    }

    /**
     * JCLAW-424: on idle/ceiling timeout, flip the cooperative-stop flag and
     * give the child a bounded grace ({@link #STOP_GRACE}) to observe it at
     * its next checkpoint and unwind cleanly — so the absolute ceiling actually
     * halts a runaway rather than orphaning its VT — then return the TIMEOUT
     * outcome.
     */
    private static SyncRunOutcome stopChildOnTimeout(
            CompletableFuture<AgentRunner.RunResult> future, Long runId, String reason) {
        SubagentRegistry.requestStop(runId);
        try {
            endsWithin(future, stopGrace.toNanos());
        } catch (InterruptedException _) {
            // Restore the interrupt flag and stop waiting — don't swallow it
            // (java:S2142); we then finalize the TIMEOUT outcome below.
            Thread.currentThread().interrupt();
        }
        future.cancel(false);
        // JCLAW-424 (AC5): surface the child's partial output so the parent can
        // salvage progress rather than receiving an empty reply. The audit row's
        // outcome still records the timeout reason (terminalOutcome == reason).
        var partial = SubagentRunStore.capturePartialReply(runId);
        return new SyncRunOutcome(partial, SubagentRun.Status.TIMEOUT, reason, reason, false, false);
    }

    /**
     * Translate an {@link ExecutionException} from the child future into a
     * {@link SyncRunOutcome}, preserving the JCLAW-291 (kill) and JCLAW-326
     * (yield-watchdog timeout) terminal semantics.
     */
    private static SyncRunOutcome fromExecutionException(ExecutionException ee, Long runId) {
        var cause = ee.getCause() != null ? ee.getCause() : ee;
        if (cause instanceof RunCancelledException) {
            // JCLAW-291: runner observed the cancel flag at a checkpoint and threw.
            return new SyncRunOutcome("", SubagentRun.Status.KILLED, killReason(runId), null, true, false);
        }
        if (cause instanceof TimeoutException) {
            // JCLAW-326: yield watchdog completed the future exceptionally.
            var reason = cause.getMessage() != null ? cause.getMessage() : "yield timeout";
            return new SyncRunOutcome("", SubagentRun.Status.TIMEOUT, reason, reason, false, false);
        }
        var reason = cause.getMessage() != null ? cause.getMessage() : cause.toString();
        return new SyncRunOutcome("", SubagentRun.Status.FAILED, reason, reason, false, false);
    }
}
