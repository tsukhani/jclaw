package services;

import agents.TurnCancellation;
import com.google.errorprone.annotations.MustBeClosed;
import jakarta.persistence.Query;
import mcp.McpAllowlist;
import models.Agent;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import utils.AppClock;
import utils.ProcessTree;

import java.lang.ScopedValue.CallableOp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * JCLAW-271: in-memory mapping from {@link SubagentRun} id to the
 * {@link Future} carrying the child run's virtual thread, so the operator-
 * facing {@code /subagent kill} slash command (and the SubagentRuns admin
 * page's kill button) can transition the audit row to
 * {@link SubagentRun.Status#KILLED}, then flip a cooperative-cancellation flag
 * the running {@link agents.AgentRunner} checks at safe points.
 *
 * <p>Both spawn paths in {@link tools.SubagentSpawnTool} register their
 * Future here at start and unregister when the run terminates (success,
 * failure, timeout, or kill). The registry is JVM-local — a restart loses
 * every entry, which is fine because the still-RUNNING DB rows are recovered
 * by {@link jobs.SubagentOrphanRecoveryJob} and the canceled VTs are gone
 * anyway. No persistence required.
 *
 * <p><b>Cooperative cancellation (JCLAW-291).</b> {@link #kill(Long, String)}
 * does NOT call {@link Thread#interrupt()} on the running VT. Doing so
 * brought down the entire JVM in production: the JDK's
 * {@code java.nio.channels.FileChannel} contract treats a thread interrupt
 * during a blocked I/O as "close the channel," and H2's MVStore was mid-
 * write on that channel — every subsequent JPA call then threw
 * {@code The database has been closed [90098-232]} until restart. Instead,
 * we flip a {@code volatile} flag on the entry and let
 * {@link agents.AgentRunner}'s checkpoints throw
 * {@link agents.RunCancelledException} at the next safe point (between LLM
 * rounds, between tool calls, at the top of a queue drain). The cost is
 * losing the "instant break a hung HTTP read" property — the
 * {@code runTimeoutSeconds} budget remains the ceiling for that pathological
 * case.
 *
 * <p>{@code kill} is idempotent: calling it on an id that's already terminal
 * (or never registered) returns a {@link KillResult} carrying a clear
 * "nothing to do" reason rather than throwing.
 *
 * <p><b>Test gap (intentional).</b> The original H2-corruption bug cannot be
 * reproduced in the test suite: the test profile uses H2's in-memory
 * mode, which has no FileChannel, so {@code Thread.interrupt()} on the
 * carrier thread is harmless there. The flag-based design is what we ship;
 * future maintainers MUST NOT reintroduce {@code Thread.interrupt()} on the
 * carrier thread — it works fine in tests and detonates in production.
 */
public final class SubagentRegistry {

    private SubagentRegistry() {}

    /** Per-run handle. {@link #cancelRequested} is the cooperative
     *  cancellation flag {@link agents.AgentRunner}'s checkpoints poll;
     *  {@link #future} is kept around so awaiting callers (the spawn-tool's
     *  {@code future.get(timeout)}) see CANCELED on kill rather than blocking
     *  to the full timeout. We deliberately do NOT capture the carrier
     *  Thread — see the class-level comment for why interrupts are forbidden.
     *  {@link #killReason} is set before either, so a waiter woken by them reads why. */
    private record Entry(Future<?> future, AtomicBoolean cancelRequested, AtomicLong lastActivityNanos,
                         AtomicReference<@Nullable String> killReason, AtomicBoolean thinking) {}

    private static final Map<Long, Entry> ACTIVE = new ConcurrentHashMap<>();

    /**
     * The own conversation of each subagent run still running, mapped to the run, for {@link #childRowsSaved}. An inline
     * run's is its parent's, and a coding run's transcript is its steps, so neither is here.
     */
    private static final Map<Long, Long> RUNNING_CHILDREN = new ConcurrentHashMap<>();

    /** Each run another run is waiting on, mapped to the waiting run, while it waits (JCLAW-1564). */
    private static final Map<Long, Long> WAITING_ON = new ConcurrentHashMap<>();

    /**
     * How many waits hold each run a turn cannot go on without ({@link #turnWaitsFor}). A stopped yield hands its runs
     * back before its wait closes, so the next yield's wait on one can overlap it.
     */
    private static final Map<Long, Integer> AWAITED = new ConcurrentHashMap<>();

    /** The run a child's own thread executes, bound by {@link #callAsRun} for the thread's whole life. */
    private static final ScopedValue<RunScope> CURRENT_RUN = ScopedValue.newInstance();

    /**
     * A child thread's run and its stop flag. The awaiting side unregisters a timed-out or
     * killed run while the child can still be mid-tool, so the child keeps the flag itself.
     * {@code handOffs} counts the {@code agent_spawn} hand-offs of the tree this run belongs to: one counter,
     * shared by the first hand-off and every hand-off under it. Null for a run no hand-off started.
     */
    public record RunScope(Long runId, AtomicBoolean stopFlag, @Nullable AtomicInteger handOffs) {
        /** A run no hand-off started. */
        public RunScope(Long runId, AtomicBoolean stopFlag) {
            this(runId, stopFlag, null);
        }

        public boolean stopRequested() {
            return stopFlag.get();
        }
    }

    /**
     * JCLAW-664: the live external-harness {@link Process} per runId (the acp
     * runtime). Populated by {@code tools.SubagentAcpRunner} right after it
     * launches a coding harness so {@link #kill} and {@link #requestStop} can
     * force-terminate the OS process (and its descendants). A harness has no
     * cooperative-cancel checkpoint like the native {@link agents.AgentRunner}
     * does — flipping the flag alone would leave the process orphaned — so the
     * kill/timeout path must destroy it directly. Kept separate from
     * {@link #ACTIVE} because the process is created AFTER the run's Future is
     * registered. Force-destroy only (never {@link Thread#interrupt}): the
     * harness reader VT touches the DB, and an interrupt there could close H2's
     * FileChannel (see the class comment).
     */
    private static final Map<Long, Process> HARNESS_PROCS = new ConcurrentHashMap<>();

    /**
     * Cancellation hooks for harness runs whose subprocess is owned by a library
     * (the ACP SDK's stdio transport) rather than started directly — so there's
     * no {@link Process} to register. The hook stops the subprocess with all it
     * started and closes the {@code AcpSyncClient}, which unblocks the run's
     * blocking {@code prompt()} call. Closed alongside the process on
     * kill/timeout via {@link #destroyHarnessProcess}. Best-effort, like the
     * process handle.
     */
    private static final Map<Long, AutoCloseable> HARNESS_CLOSERS = new ConcurrentHashMap<>();

    /** Shared timer backing {@link #scheduleYieldTimeout}. Daemon PLATFORM thread,
     *  not a VT per yield: a watchdog parks for its whole budget, and per
     *  JDK-8373224 many VTs parked in {@link Thread#sleep} starve the FJP carriers. */
    private static final ScheduledExecutorService YIELD_TIMERS =
            Executors.newSingleThreadScheduledExecutor(r -> {
                var t = new Thread(r, "subagent-yield-watchdog");
                t.setDaemon(true);
                return t;
            });

    /** Armed yield watchdogs by runId, so {@link #unregister} can disarm one
     *  whose subagent finished before its budget elapsed. */
    private static final Map<Long, ScheduledFuture<?>> YIELD_TIMEOUTS = new ConcurrentHashMap<>();

    /** Register the VT-bearing Future under {@code runId}. Called by the
     *  spawn path right after dispatching the VT. The cancellation flag is
     *  allocated here so {@link #isCancelled} works the instant the entry
     *  is in the map, even before the VT body has done any work.
     *  JCLAW-424: {@code lastActivityNanos} is seeded to "now" so the
     *  idle-timeout await starts the inactivity clock at registration. */
    public static void register(Long runId, Future<?> future) {
        if (runId == null || future == null) return;
        ACTIVE.put(runId, new Entry(future, new AtomicBoolean(false), new AtomicLong(System.nanoTime()),
                new AtomicReference<>(), new AtomicBoolean()));
    }

    /** {@link #callAsRun(Long, AtomicInteger, CallableOp)} for a run no hand-off started. */
    public static <R, X extends Throwable> R callAsRun(Long runId, CallableOp<R, X> body) throws X {
        return callAsRun(runId, null, body);
    }

    /**
     * Call {@code body} as run {@code runId}'s child thread, in the hand-off tree {@code handOffs} counts; a run that
     * isn't registered calls it unbound.
     */
    public static <R, X extends Throwable> R callAsRun(Long runId, @Nullable AtomicInteger handOffs,
                                                       CallableOp<R, X> body) throws X {
        var entry = ACTIVE.get(runId);
        if (entry == null) return body.call();
        return ScopedValue.where(CURRENT_RUN, new RunScope(runId, entry.cancelRequested(), handOffs)).call(body);
    }

    /**
     * The hand-off counter of the tree this thread's run belongs to, or null outside one. A {@link ScopedValue} does
     * not cross a new thread, so read it on the spawning thread.
     */
    public static @Nullable AtomicInteger currentHandOffs() {
        return CURRENT_RUN.isBound() ? CURRENT_RUN.get().handOffs() : null;
    }

    /** The run bound to this thread by {@link #callAsRun}, or null when the thread runs no child. */
    public static @Nullable RunScope currentRun() {
        return CURRENT_RUN.isBound() ? CURRENT_RUN.get() : null;
    }

    /**
     * Whether this thread runs a subagent's own turn, its tool calls included ({@code ParallelToolExecutor}
     * rebinds the run on each work-unit thread). Nothing resumes such a turn: its runner takes the turn's end
     * as the run's reply, whether the child shares its parent's conversation (inline) or not.
     */
    public static boolean inSubagentTurn() {
        return CURRENT_RUN.isBound();
    }

    /** Run {@code body} as {@code run}'s thread, for work a run hands to a thread of its own; unbound when null. */
    public static void runAs(@Nullable RunScope run, Runnable body) {
        if (run == null) body.run();
        else ScopedValue.where(CURRENT_RUN, run).run(body);
    }

    /** Ends what {@link #waitingOn} began. */
    @FunctionalInterface
    public interface Waiting extends AutoCloseable {
        @Override void close();
    }

    /**
     * While open, activity {@code children} record also counts as activity of the run bound to this
     * thread, so a run waiting on working children is not idle. A no-op on a thread that runs no child.
     */
    @MustBeClosed
    public static Waiting waitingOn(List<Long> children) {
        var waiter = currentRun();
        if (waiter == null) return () -> {};
        children.forEach(child -> WAITING_ON.put(child, waiter.runId()));
        return () -> children.forEach(child -> WAITING_ON.remove(child, waiter.runId()));
    }

    /**
     * While open, a turn cannot go on until {@code runs} end: {@link #awaited} names them, and their chat is told as it
     * opens and closes (JF-1847). Unlike {@link #waitingOn}, never opened by an async run's own thread, whose chat goes
     * on. Call it outside a transaction.
     */
    @MustBeClosed
    public static Waiting turnWaitsFor(List<Long> runs) {
        runs.forEach(run -> AWAITED.merge(run, 1, Integer::sum));
        BackgroundWork.announceRuns(runs);
        return () -> {
            runs.forEach(run -> AWAITED.computeIfPresent(run, (_, waits) -> waits == 1 ? null : waits - 1));
            // A run that ended is announced as its end is written.
            BackgroundWork.announceRuns(runs.stream().filter(SubagentRegistry::stillWorking).toList());
        };
    }

    private static boolean stillWorking(Long runId) {
        var entry = ACTIVE.get(runId);
        return entry != null && !entry.future().isDone();
    }

    /** The runs a turn waits for now: one it started in the foreground, or one its {@code subagent_yield} collects. */
    public static Set<Long> awaited() {
        return Set.copyOf(AWAITED.keySet());
    }

    /** Whether {@link #awaited} names {@code runId}. */
    public static boolean isAwaited(Long runId) {
        return AWAITED.containsKey(runId);
    }

    /**
     * JCLAW-424: mark the run as having just made progress. Called from
     * {@link agents.AgentRunner#checkSubagentCancel} — i.e. before each LLM
     * round and between tool calls — so the idle-timeout clock resets while
     * the child is actively working, and the clock of each run waiting on it
     * ({@link #waitingOn}). A no-op when the run isn't registered.
     */
    public static void touch(Long runId) {
        if (runId == null) return;
        long now = System.nanoTime();
        // A model can yield on any run, its own parent included, so links can loop; a chain without one
        // takes at most one hop per link.
        int hops = WAITING_ON.size();
        for (Long id = runId; id != null && hops-- >= 0; id = WAITING_ON.get(id)) {
            var entry = ACTIVE.get(id);
            if (entry != null) entry.lastActivityNanos().set(now);
        }
    }

    /**
     * JCLAW-424: nanoseconds since the run last touched activity, or {@code -1}
     * when the run isn't registered (the caller then falls back to wall-clock).
     */
    public static long nanosSinceActivity(Long runId) {
        if (runId == null) return -1L;
        var entry = ACTIVE.get(runId);
        return entry == null ? -1L : System.nanoTime() - entry.lastActivityNanos().get();
    }

    /** Records whether the latest step of a coding run was the harness's reasoning. A no-op when it isn't registered. */
    public static void noteThinking(Long runId, boolean thinking) {
        var entry = ACTIVE.get(runId);
        if (entry != null) entry.thinking().set(thinking);
    }

    /** Whether {@link #noteThinking} last said {@code runId} is thinking. */
    public static boolean isThinking(Long runId) {
        var entry = ACTIVE.get(runId);
        return entry != null && entry.thinking().get();
    }

    /**
     * JCLAW-424: cooperative-stop request used by the idle/ceiling timeout in
     * {@link tools.SubagentSpawnTool}. Flips the same cancel flag {@link #kill}
     * uses (so the running {@link agents.AgentRunner} bails at its next
     * checkpoint with {@link agents.RunCancelledException}) but does NOT write a
     * KILLED audit row — the spawn tool persists the TIMEOUT status itself. The
     * child's thread holds the same flag through {@link #callAsRun}, so its
     * checkpoint still observes the stop after the spawn path unregisters the run.
     */
    public static void requestStop(Long runId) {
        if (runId == null) return;
        var entry = ACTIVE.get(runId);
        // Through TurnCancellation, so the tool the run is in the middle of stops too (JCLAW-1573).
        if (entry != null) TurnCancellation.cancel(entry.cancelRequested());
        // JCLAW-664: a harness run has no cooperative checkpoint to observe the
        // flag, so the idle/ceiling timeout must force-terminate its process here
        // too (no-op for a native run — nothing registered).
        destroyHarnessProcess(runId);
    }

    /** Unregister the entry for {@code runId}. Called from a {@code finally}
     *  block in the VT body so a normal completion clears the slot
     *  regardless of which terminal status it reaches. */
    public static void unregister(Long runId) {
        if (runId == null) return;
        ACTIVE.remove(runId);
        cancelYieldTimeout(runId);
    }

    /** Disarm the pending yield watchdog for {@code runId}, if any. Never
     *  {@code cancel(true)}: a watchdog already inside its callback is
     *  completing a future, and this class does not interrupt running work. */
    public static void cancelYieldTimeout(Long runId) {
        var timer = YIELD_TIMEOUTS.remove(runId);
        if (timer != null) timer.cancel(false);
    }

    /**
     * JCLAW-664: record the live external-harness process for {@code runId} so a
     * later {@link #kill} / {@link #requestStop} can force-terminate it. Called
     * by the acp spawn path right after {@code ProcessBuilder.start()}.
     */
    public static void registerProcess(Long runId, Process proc) {
        if (runId == null || proc == null) return;
        HARNESS_PROCS.put(runId, proc);
        endIfStopped(runId);
    }

    /** JCLAW-664: drop the harness-process handle for {@code runId} once the run
     *  ends. Called from a {@code finally} in the acp spawn path; idempotent with
     *  {@link #destroyHarnessProcess}, which already removes on kill/timeout. */
    public static void unregisterProcess(Long runId) {
        if (runId == null) return;
        HARNESS_PROCS.remove(runId);
    }

    /** Register a cancellation hook for a run whose subprocess the ACP SDK owns;
     *  closed on kill/timeout, when it has to stop that subprocess itself. */
    public static void registerCloser(Long runId, AutoCloseable closer) {
        if (runId == null || closer == null) return;
        HARNESS_CLOSERS.put(runId, closer);
        endIfStopped(runId);
    }

    /**
     * Carries out a stop that came while the harness was being started, when nothing was registered for it to end. Reads
     * the flag the thread holds, since the waiting side may have unregistered the run by now.
     */
    private static void endIfStopped(Long runId) {
        var run = currentRun();
        if (run != null && run.runId().equals(runId) && run.stopRequested()) destroyHarnessProcess(runId);
    }

    /** Drop the cancellation hook once the run ends (from a {@code finally}). */
    public static void unregisterCloser(Long runId) {
        if (runId == null) return;
        HARNESS_CLOSERS.remove(runId);
    }

    /**
     * JCLAW-664: force-terminate the external-harness process for {@code runId}
     * and all it started: under bwrap, the harness is itself a child of that process.
     * Waits for none of the containers it ends with them, since a request or a chat turn may be stopping the run.
     * A no-op for a native run (no process registered). Never {@link Thread#interrupt},
     * because the harness reader VT touches the DB.
     */
    private static void destroyHarnessProcess(Long runId) {
        // SDK-owned runs (ACP): stops the subprocess and unblocks the run's prompt() call. Best-effort.
        var closer = HARNESS_CLOSERS.remove(runId);
        if (closer != null) {
            try {
                closer.close();
            } catch (Exception _) {
                // teardown is best-effort — the run's own finally closes it too
            }
        }
        var proc = HARNESS_PROCS.remove(runId);
        if (proc != null) ProcessTree.stop(proc.toHandle());
    }

    /**
     * Ends every coding harness as JClaw stops, its containers included, and returns once they are gone: left alone, one
     * whose input had closed already worked on without JClaw (JF-1804). Their runs stay RUNNING, for the next boot's
     * {@link jobs.SubagentOrphanRecoveryJob}.
     */
    public static void endHarnesses() {
        HARNESS_CLOSERS.keySet().forEach(SubagentRegistry::destroyHarnessProcess);
        HARNESS_PROCS.keySet().forEach(SubagentRegistry::destroyHarnessProcess);
        ProcessTree.awaitStops();
    }

    /** Test-only: clear the entire registry. Production code must never
     *  call this — concurrent kills would race. */
    public static void clear() {
        ACTIVE.clear();
        RUNNING_CHILDREN.clear();
        HARNESS_PROCS.clear();
        HARNESS_CLOSERS.clear();
        YIELD_TIMEOUTS.keySet().forEach(SubagentRegistry::cancelYieldTimeout);
    }

    /**
     * Test-only helper: flips the cancel flag and writes no row, as
     * {@link #requestStop} does before a timeout saves TIMEOUT. Returns
     * {@code true} when an entry existed and was flipped, {@code false}
     * otherwise (no entry registered for {@code runId}).
     *
     * <p>Public (rather than package-private) because callers live in the
     * default test package and cannot otherwise reach a {@code services}-
     * package member.
     */
    public static boolean cancelForTest(Long runId) {
        if (runId == null) return false;
        var entry = ACTIVE.get(runId);
        if (entry == null) return false;
        entry.cancelRequested().set(true);
        return true;
    }

    /** Snapshot of the currently-registered run ids. For tests + admin
     *  introspection only. */
    public static Set<Long> activeRunIds() {
        return Set.copyOf(ACTIVE.keySet());
    }

    /**
     * JCLAW-291: cooperative-cancellation check used by
     * {@link agents.AgentRunner}'s checkpoints. Returns {@code true} iff a
     * registry entry exists for {@code runId} and its cancel flag has been
     * flipped by {@link #kill}. Cheap — single hash lookup, single volatile
     * read.
     */
    public static boolean isCancelled(Long runId) {
        if (runId == null) return false;
        var entry = ACTIVE.get(runId);
        return entry != null && entry.cancelRequested().get();
    }

    /**
     * What {@link #kill(Long, String, String)} tells the side awaiting {@code runId}, set before the kill cancels the
     * run's future. Null when the run is not registered or no kill reached it while it ran.
     */
    public static @Nullable String killReason(Long runId) {
        var entry = ACTIVE.get(runId);
        return entry == null ? null : entry.killReason().get();
    }

    /**
     * Outcome of a {@link #kill(Long, String)} call.
     *
     * @param killed       true when this call actually transitioned the run
     *                     to a terminal state; false when the run was
     *                     already finished
     * @param finalStatus  the run's status after this call (the kill target
     *                     status, or the prior terminal status when the
     *                     call was a no-op)
     * @param message      human-readable summary used in audit + UI display
     */
    public record KillResult(boolean killed, SubagentRun.@Nullable Status finalStatus, String message) {}

    /**
     * Transition the audit row to {@link SubagentRun.Status#KILLED} with the
     * given {@code reason} as the outcome, then flip the
     * cooperative-cancellation flag for {@code runId}, cancel the
     * registered Future (so awaiting callers unblock with a CancellationException),
     * and emit {@link EventLogger#recordSubagentKill}.
     *
     * <p>The row is written in a transaction of its own and committed on return, whatever
     * becomes of the caller's: a run is stopped for good, so a caller's rollback must not
     * leave it recorded as running. A caller that has written the run's row in a
     * transaction still open would have the kill wait on its own lock.
     *
     * <p>Idempotent: if the run is already terminal (any status other than
     * RUNNING), this is a no-op aside from returning a {@code KillResult}
     * carrying the existing status. If the row doesn't exist at all, returns
     * a {@code KillResult} with {@code killed=false} and a not-found message.
     *
     * <p>JCLAW-291: does NOT call {@link Thread#interrupt()}. See the class
     * comment for why — interrupting the carrier thread closed H2's FileChannel
     * mid-write and brought down the JVM.
     *
     * @param runId the SubagentRun primary key
     * @param reason short human description recorded as the run's outcome and
     *               in the SUBAGENT_KILL event payload
     * @return outcome of the kill attempt
     */
    public static KillResult kill(Long runId, String reason) {
        return kill(runId, reason, reason);
    }

    /**
     * {@link #kill(Long, String)}, telling the side awaiting the run {@code told} rather than {@code reason}. A
     * parent yielded on the run hears it as a user message, so a reason an agent chose must not be what it hears.
     *
     * @param runId  the SubagentRun primary key
     * @param reason recorded as the run's outcome and in the SUBAGENT_KILL event payload
     * @param told   what a caller awaiting the run reads from {@link #killReason}
     * @return outcome of the kill attempt
     */
    public static KillResult kill(Long runId, String reason, String told) {
        if (runId == null) {
            return new KillResult(false, null, "runId is required.");
        }
        var existing = (SubagentRun) Tx.run(() -> SubagentRun.findById(runId));
        if (existing == null) {
            return new KillResult(false, null, "Run " + runId + " not found.");
        }
        // Idempotent terminal-state guard — read inside the same fetch to
        // dodge race with a near-simultaneous terminal write from the spawn
        // VT itself.
        if (existing.status != SubagentRun.Status.RUNNING) {
            return handleAlreadyTerminal(runId, existing.status);
        }

        // Ahead of the row: a second kill that reads KILLED cancels the future itself, perhaps before this one does, and
        // the waiter it wakes must find why. A later kill changes nothing, so it keeps the first one's reason too.
        var entry = ACTIVE.get(runId);
        if (entry != null) entry.killReason().compareAndSet(null, killOutcome(told));

        // The KILLED row commits before the run is stopped: the stop ends the run at once, and a parent yielded on it
        // wakes and may yield on it again, which suspends it for good if the row still reads RUNNING (JF-1224).
        SubagentRun.Status updatedStatus;
        try {
            updatedStatus = transitionToKilled(runId, reason);
        } finally {
            // A kill that cannot be written still stops the run.
            stopKilledRun(runId);
        }

        if (updatedStatus == SubagentRun.Status.KILLED) {
            emitKillEvent(runId, reason);
            return new KillResult(true, SubagentRun.Status.KILLED,
                    "Run " + runId + " killed.");
        }

        return new KillResult(false, updatedStatus,
                "Run " + runId + " was already " + (updatedStatus != null ? updatedStatus.name().toLowerCase() : "gone")
                        + " before kill landed.");
    }

    /**
     * Idempotent terminal case: flip the flag + cancel the Future in case
     * unregister hasn't fired yet, but DO NOT remove the entry — the running
     * VT's own finally block calls unregister(), which is the canonical
     * cleanup path. Removing here would race the AgentRunner checkpoint into
     * reading isCancelled()=false and continuing the round.
     */
    private static KillResult handleAlreadyTerminal(Long runId, SubagentRun.Status status) {
        var stale = ACTIVE.get(runId);
        if (stale != null) {
            // Through TurnCancellation: a run whose yield timed out is terminal with its thread still mid-tool.
            TurnCancellation.cancel(stale.cancelRequested());
            // mayInterruptIfRunning=false: the cooperative flag is the
            // signal; we never want the JDK to interrupt the carrier
            // thread (see class comment for the H2 corruption story).
            stale.future().cancel(false);
        }
        // JCLAW-664: reap any harness process still registered for a run that
        // already went terminal (e.g. a timeout raced this kill) so it can't leak.
        destroyHarnessProcess(runId);
        return new KillResult(false, status,
                "Run " + runId + " is already " + status.name().toLowerCase() + ".");
    }

    /**
     * JCLAW-291: set the flag {@link agents.AgentRunner}'s next checkpoint reads, and cancel the Future so an awaiting
     * caller (sync spawn's {@code future.get(timeout)}) unblocks now rather than at its full timeout.
     *
     * <p>The entry stays in the active map: the VT body's finally block ({@link #unregister}) is the canonical cleanup
     * path, and removing it here would let the runner's checkpoint miss the flag and go on to its next LLM call.
     */
    private static void stopKilledRun(Long runId) {
        var entry = ACTIVE.get(runId);
        if (entry != null) {
            TurnCancellation.cancel(entry.cancelRequested());
            entry.future().cancel(false);
        }
        // JCLAW-664: an acp run's harness has no checkpoint to observe the flag. No-op for a native run.
        destroyHarnessProcess(runId);
    }

    private static String killOutcome(@Nullable String reason) {
        return reason != null && !reason.isBlank() ? reason : "Killed by operator";
    }

    private static SubagentRun.@Nullable Status transitionToKilled(Long runId, String reason) {
        // Read here: the transaction's own thread carries no AppClock binding.
        var endedAt = AppClock.now();
        return Tx.inOwnTransaction(() -> {
            var fresh = (SubagentRun) SubagentRun.findById(runId);
            if (fresh == null) return null;
            if (fresh.status != SubagentRun.Status.RUNNING) {
                // Beat us to a terminal write between our first read and now.
                return fresh.status;
            }
            fresh.status = SubagentRun.Status.KILLED;
            fresh.endedAt = endedAt;
            fresh.outcome = killOutcome(reason);
            fresh.save();
            McpAllowlist.releaseSubagentGrants(fresh.childAgent);
            // In here, so it waits for this transaction's commit and not the caller's.
            publishRunEvent(NotificationBus.BUS_SUBAGENT_RUN_ENDED, fresh);
            return SubagentRun.Status.KILLED;
        });
    }

    /**
     * Remove a finished run: its record, its transcript, and the agent its spawn created. An
     * agent the run only reused (an {@code agent_spawn} hand-off) and a chat an inline run
     * wrote into are the operator's, and stay.
     */
    public static void deleteRun(Long runId) {
        // Read here, not by the caller: deleting a spawned agent clears the persistence context,
        // and can already have taken this run with it when two runs shared one child.
        SubagentRun run = SubagentRun.findById(runId);
        if (run == null) return;
        var child = run.childAgent;
        if (child != null && child.parentAgent != null) {
            AgentService.delete(child);   // its cascade takes the child's conversation and the run row
            return;
        }
        var transcript = run.childConversation;
        boolean inline = transcript != null && run.parentConversation != null
                && transcript.id.equals(run.parentConversation.id);
        if (transcript == null || inline) run.delete();
        else ConversationDeletionCascade.deleteByIds(List.of(transcript.id));
    }

    /**
     * Delete the subagent runs that the task runs matching {@code taskRunWhere} started, stopping
     * any still in flight. A task run owns the runs it started the way a chat does, so the caps and
     * retention that bound task history bound them too. Call it before the task runs themselves
     * go: the runs are found through them. It clears the persistence context when it deletes a
     * spawned agent, so re-read any entity used afterwards.
     *
     * @param taskRunWhere the JPQL predicate over {@code TaskRun r} the caller deletes by
     * @param bind         binds that predicate's parameters
     */
    @SuppressWarnings("java:S2077") // taskRunWhere is a constant at every call site and its values arrive through bind
    public static void deleteRunsStartedBy(String taskRunWhere, Consumer<Query> bind) {
        var query = JPA.em().createQuery("SELECT sr.id, sr.status FROM SubagentRun sr WHERE sr.parentTaskRun.id IN "
                + "(SELECT r.id FROM TaskRun r WHERE " + taskRunWhere + ")", Object[].class);
        bind.accept(query);
        var rows = query.getResultList();
        // Every kill before any delete: a delete can take another of these runs with it, whose kill would then find no
        // row and leave it running.
        for (var row : rows) {
            if (row[1] == SubagentRun.Status.RUNNING) kill((Long) row[0], "The task run that started it was deleted");
        }
        for (var row : rows) deleteRun((Long) row[0]);
    }

    /**
     * Until closed, canceling task run {@code taskRunId} kills every run it started that is still in
     * flight. A fire waiting on a subagent otherwise reaches its next checkpoint only once the subagent
     * has finished, and then discards the result (JCLAW-1567).
     */
    @MustBeClosed
    public static TurnCancellation.Registration stopWhenTaskRunCancelled(Long taskRunId) {
        var flag = TaskRunRegistry.cancelFlag(taskRunId);
        if (flag == null) return TurnCancellation.Registration.none();
        return TurnCancellation.register(flag, () -> {
            List<Long> running = Tx.run(() -> JPA.em().createQuery("SELECT sr.id FROM SubagentRun sr"
                            + " WHERE sr.parentTaskRun.id = :taskRun AND sr.status = :running", Long.class)
                    .setParameter("taskRun", taskRunId)
                    .setParameter("running", SubagentRun.Status.RUNNING)
                    .getResultList());
            running.forEach(runId -> kill(runId, "The task run that started it was canceled"));
        });
    }

    /**
     * JCLAW-1206: announce a run's start or terminal status on the bus, once the transaction
     * that wrote it commits. Call it after the {@link Tx#run} that made the write returns, or, for a write in
     * {@link Tx#inOwnTransaction(java.util.function.Supplier)}, inside it.
     */
    public static void publishRunEvent(String type, SubagentRun run) {
        var data = new LinkedHashMap<String, Object>();
        data.put("runId", run.id);
        data.put("parentConversationId", run.parentConversation == null ? null : run.parentConversation.id);
        data.put("parentTaskRunId", run.parentTaskRun == null ? null : run.parentTaskRun.id);
        data.put("childConversationId", run.childConversation.id);
        data.put("childAgentId", run.childAgent.id);
        data.put("status", run.status.name());
        data.put("label", run.label);
        NotificationBus.publishDetachedAfterCommit(type, data);
        trackRunningChild(run);
        BackgroundWork.announce(run);
        if (NotificationBus.BUS_SUBAGENT_RUN_ENDED.equals(type)) publishCodingRunDone(run);
    }

    /** Keep {@link #RUNNING_CHILDREN} as {@code run}'s status says, once the write that set it commits. */
    private static void trackRunningChild(SubagentRun run) {
        Long runId = run.id;
        Long childId = run.childConversation.id;
        boolean own = run.parentConversation == null || !childId.equals(run.parentConversation.id);
        boolean tracked = own && run.status == SubagentRun.Status.RUNNING
                && BackgroundWork.kindOf(run) == BackgroundWork.Kind.SUBAGENT;
        try {
            Tx.afterCommit(() -> {
                if (tracked) RUNNING_CHILDREN.put(childId, runId);
                else RUNNING_CHILDREN.remove(childId, runId);
            });
        } catch (RuntimeException e) {
            EventLogger.warn("subagent", "Run %d's transcript was not %s: %s"
                    .formatted(runId, tracked ? "followed" : "let go", e.getMessage()));
        }
    }

    /**
     * Tell a transcript open on a running subagent's own conversation that rows were saved there, once they commit
     * ({@link NotificationBus#BUS_SUBAGENT_RUN_ROWS}); any other conversation tells nothing. On the bus rather than the
     * conversation's own stream: a panel holding a stream for as long as its run lasts takes one of the six connections
     * a browser opens to a host over HTTP/1.1, which a few panels and a chat tab use up. Never throws.
     */
    public static void childRowsSaved(Long conversationId) {
        var runId = RUNNING_CHILDREN.get(conversationId);
        if (runId == null) return;
        NotificationBus.publishDetachedAfterCommit(NotificationBus.BUS_SUBAGENT_RUN_ROWS,
                Map.of("runId", runId, "childConversationId", conversationId));
    }

    /**
     * The coding-run monitor's terminal signal: the run's recorded status, and why when it did
     * not complete. Sent for every run, coding or not: only a monitor listens, and only for its own run.
     */
    private static void publishCodingRunDone(SubagentRun run) {
        var done = new LinkedHashMap<String, Object>();
        done.put("runId", run.id);
        done.put("status", run.status.name());
        if (run.status != SubagentRun.Status.COMPLETED && run.outcome != null) done.put("outcome", run.outcome);
        NotificationBus.publishDetachedAfterCommit(NotificationBus.BUS_CODINGRUN_DONE, done);
    }

    /**
     * Read the agent names outside the kill Tx to avoid dragging the
     * event-emit into the critical path's transaction.
     */
    private static void emitKillEvent(Long runId, String reason) {
        var meta = Tx.run(() -> {
            var fresh = (SubagentRun) SubagentRun.findById(runId);
            if (fresh == null) return null;
            String parentName = fresh.parentAgent != null ? fresh.parentAgent.name : null;
            String childName = fresh.childAgent != null ? fresh.childAgent.name : null;
            return new String[]{parentName, childName};
        });
        String parentName = meta != null ? meta[0] : null;
        String childName = meta != null ? meta[1] : null;
        // mode/context not stored on SubagentRun — pass null. The typed
        // EventLogger helper tolerates null fields gracefully.
        EventLogger.recordSubagentKill(parentName, childName,
                String.valueOf(runId), null, null, killOutcome(reason));
    }

    /** Convenience for tests + callers that don't care about the parent agent
     *  for an access check. */
    @SuppressWarnings("unused")
    public static boolean isActive(Long runId) {
        return runId != null && ACTIVE.containsKey(runId);
    }

    /**
     * JCLAW-326: arm a watchdog on the shared timer that fires a synthetic
     * {@link TimeoutException} into the in-flight future after
     * {@code timeoutSeconds} elapse, so the async-spawn await wakes up and
     * the parent's logical turn resumes with a TIMEOUT announce instead of
     * parking for the spawn-time budget. Called by
     * {@code subagent_yield} after the yield is installed.
     *
     * <p>{@link #unregister} disarms it, so a subagent that returns before its
     * budget leaves nothing pending; re-arming for the same run replaces the
     * prior watchdog.
     *
     * <p>Only the {@link CompletableFuture} half of the registered Future is
     * accepted as a target — the future must support
     * {@code completeExceptionally}. The current spawn paths always register
     * a {@link CompletableFuture}, so this is a soft assertion not a
     * portability constraint.
     *
     * <p>No-op when: the run isn't registered (already terminal, or never
     * ran), the future is already done, the registered future isn't a
     * {@link CompletableFuture}, or {@code timeoutSeconds} is non-positive.
     * Returns whether the watchdog was scheduled so the caller can log.
     */
    public static boolean scheduleYieldTimeout(Long runId, int timeoutSeconds) {
        if (runId == null || timeoutSeconds <= 0) return false;
        var entry = ACTIVE.get(runId);
        if (entry == null) return false;
        var future = entry.future();
        if (!(future instanceof CompletableFuture<?> cf) || cf.isDone()) return false;
        var timer = YIELD_TIMERS.schedule(() -> {
            if (!cf.isDone()) {
                cf.completeExceptionally(new TimeoutException(
                        "Yield timeout after " + timeoutSeconds + "s"));
            }
        }, timeoutSeconds, TimeUnit.SECONDS);
        var prior = YIELD_TIMEOUTS.put(runId, timer);
        if (prior != null) prior.cancel(false);
        return true;
    }

    /**
     * JCLAW-153: entity-lookup accessor for a single {@link SubagentRun} so
     * controllers route through the service layer instead of calling
     * {@code SubagentRun.findById(...)} raw. Thin passthrough relying on the
     * caller's ambient JPA transaction — no {@link Tx} wrapper.
     */
    public static SubagentRun findRunById(Long id) {
        return SubagentRun.findById(id);
    }

    // ---- Type-safe helper for callers that want to scope by parent agent ---

    /** Whether a row with the given {@code runId} is owned by {@code parent}.
     *  Returns false when the row is missing or the parent FK doesn't match. */
    @SuppressWarnings("unused")
    public static boolean isOwnedBy(Long runId, Agent parent) {
        if (runId == null || parent == null) return false;
        return Boolean.TRUE.equals(Tx.run(() -> {
            var run = (SubagentRun) SubagentRun.findById(runId);
            return run != null && run.parentAgent != null
                    && parent.id != null && parent.id.equals(run.parentAgent.id);
        }));
    }
}
