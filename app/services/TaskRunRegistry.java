package services;

import agents.TurnCancellation;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * JCLAW-414: in-memory registry of in-flight {@link models.TaskRun}s and their
 * cooperative-cancellation flags, so an operator can abort a running task fire
 * from the Tasks UI ({@code POST /api/task-runs/{id}/cancel}).
 *
 * <p>Mirrors {@link SubagentRegistry} but is thinner: a task fire is launched
 * fire-and-forget by db-scheduler's virtual thread, so there is no awaiting
 * caller to unblock — we only need the boolean flag that
 * {@link agents.AgentRunner#checkTaskRunCancel} polls at the tool loop's safe
 * checkpoints (top of each LLM round, between tool calls). When the flag is
 * set, the loop throws {@link agents.RunCancelledException} and the task path
 * closes the run as {@link models.TaskRun.Status#CANCELLED}.
 *
 * <p><b>Cooperative, never preemptive.</b> Like {@link SubagentRegistry}, this
 * deliberately does NOT capture or interrupt the carrier thread — a
 * {@code Thread.interrupt()} during a blocked H2 {@code FileChannel} write
 * closes the MVStore file out from under the JVM (the JDK NIO contract). The
 * cancel takes effect at the next checkpoint, not mid-LLM-call or mid-tool.
 *
 * <p>Per-JVM and process-local: jclaw runs as a single JVM in prod, and a run
 * only executes where its db-scheduler pick fired, so the registry always holds
 * the entry for a run executing on this node.
 */
public final class TaskRunRegistry {

    private TaskRunRegistry() {}

    /**
     * A fire's cooperative-cancellation flag, when it last recorded activity (JCLAW-1567), its task and that task's
     * agent, neither of which changes while the task exists, and whether the fire has deleted that task itself.
     */
    private record Entry(AtomicBoolean cancel, AtomicLong lastActivityNanos, @Nullable Long taskId,
                         @Nullable Long agentId, AtomicBoolean deletedOwnTask) {}

    /** taskRunId → its entry. Present iff the run is currently executing on this JVM. */
    private static final Map<Long, Entry> ACTIVE = new ConcurrentHashMap<>();

    /**
     * JCLAW-803: Task ids with a fire live on this JVM. Distinct from
     * {@link #ACTIVE} (which is keyed by {@code taskRunId} for cancellation) —
     * this is keyed by {@code taskId} so a revived duplicate fire of the same
     * Task can be detected and dropped by {@link #tryClaimTask} before it opens
     * a second RUNNING TaskRun. Process-local by design: a {@code RUNNING} row
     * orphaned by a crashed prior JVM is absent here, so TaskDeadExecutionHandler
     * closes it — only a fire still live in <em>this</em> process is blocked.
     */
    private static final Set<Long> ACTIVE_TASKS = ConcurrentHashMap.newKeySet();

    /** Register {@code taskRunId}, a run of agent {@code agentId}'s task {@code taskId}, as in-flight with a fresh
     *  (un-flipped) cancel flag. Called by {@link services.TaskExecutor} right after the RUNNING
     *  TaskRun row is opened, so {@link #isCancelled} works the instant the
     *  entry is in the map. No-op on a null run id. */
    public static void register(Long taskRunId, @Nullable Long taskId, @Nullable Long agentId) {
        if (taskRunId == null) return;
        ACTIVE.put(taskRunId, new Entry(new AtomicBoolean(false), new AtomicLong(System.nanoTime()), taskId, agentId,
                new AtomicBoolean(false)));
    }

    /** Test-only: {@link #register(Long, Long, Long)} for a run whose task and agent the test does not turn on. */
    public static void register(Long taskRunId) {
        register(taskRunId, null, null);
    }

    /** Remove the entry for {@code taskRunId}. Called from a {@code finally}
     *  block in the fire path so the slot clears on any terminal outcome. */
    public static void unregister(Long taskRunId) {
        if (taskRunId == null) return;
        ACTIVE.remove(taskRunId);
    }

    /**
     * JCLAW-803: atomically claim {@code taskId} as firing on this JVM. Returns
     * {@code true} when the claim is taken (no other live fire for this Task
     * here) and {@code false} when a fire is already in flight for it — in which
     * case the caller ({@link services.TaskExecutionHandler}) must drop the
     * duplicate revive rather than start a second concurrent fire. The claim
     * MUST be released via {@link #releaseTask} in a {@code finally} once the
     * fire terminates. A null id never blocks (returns {@code true}; the caller
     * handles undecodable instance ids on its own skip path).
     */
    public static boolean tryClaimTask(Long taskId) {
        if (taskId == null) return true;
        return ACTIVE_TASKS.add(taskId);
    }

    /** Release a claim taken by {@link #tryClaimTask}. No-op on a null id or an
     *  id that was never claimed. */
    public static void releaseTask(Long taskId) {
        if (taskId == null) return;
        ACTIVE_TASKS.remove(taskId);
    }

    /** True iff a fire for {@code taskId} is currently claimed on this JVM. For
     *  tests + introspection. */
    public static boolean isTaskActive(Long taskId) {
        return taskId != null && ACTIVE_TASKS.contains(taskId);
    }

    /**
     * Cooperative-cancellation poll used by {@link agents.AgentRunner}'s task
     * checkpoints. True iff an entry exists for {@code taskRunId} and its flag
     * has been flipped by {@link #requestCancel}. Cheap — one hash lookup, one
     * volatile read.
     */
    public static boolean isCancelled(@Nullable Long taskRunId) {
        if (taskRunId == null) return false;
        var entry = ACTIVE.get(taskRunId);
        return entry != null && entry.cancel().get();
    }

    /** Record that the fire made progress, for its idle limit ({@link TaskFireDeadline}). */
    public static void touch(@Nullable Long taskRunId) {
        if (taskRunId == null) return;
        var entry = ACTIVE.get(taskRunId);
        if (entry != null) entry.lastActivityNanos().set(System.nanoTime());
    }

    /** Nanoseconds since the fire last recorded activity, or {@code -1} once it has ended. */
    public static long nanosSinceActivity(Long taskRunId) {
        var entry = ACTIVE.get(taskRunId);
        return entry == null ? -1L : System.nanoTime() - entry.lastActivityNanos().get();
    }

    /** The fire's cancel flag, for registering what a cancel must also stop; null once it has ended. */
    public static @Nullable AtomicBoolean cancelFlag(Long taskRunId) {
        var entry = ACTIVE.get(taskRunId);
        return entry == null ? null : entry.cancel();
    }

    /**
     * Flip the cooperative-cancellation flag for {@code taskRunId} so the tool
     * loop bails at its next safe checkpoint. Returns {@code true} when an
     * entry existed (the run is in-flight on this JVM and will observe the
     * flag), {@code false} when none is registered (already finished, or never
     * ran here — the caller still marks the row CANCELLED in the DB). Never
     * touches the fire's thread, and leaves terminal-status persistence to the
     * caller (see {@code ApiTaskRunsController.cancelRun}); what the fire registered
     * against the flag, such as stopping its subagents, runs on threads of its own.
     */
    public static boolean requestCancel(Long taskRunId) {
        if (taskRunId == null) return false;
        var entry = ACTIVE.get(taskRunId);
        if (entry == null) return false;
        // Through TurnCancellation, so what the fire registered runs too: stopping its subagents.
        TurnCancellation.cancel(entry.cancel());
        return true;
    }

    /**
     * Flip the flag without running what the fire registered against it, for shutdown: the JVM takes the
     * fire's subagent threads with it and the boot consistency check reconciles their rows, so teardown makes
     * no database write (JCLAW-1143). Returns what {@link #requestCancel} would.
     */
    public static boolean requestCancelWithoutActions(Long taskRunId) {
        if (taskRunId == null) return false;
        var entry = ACTIVE.get(taskRunId);
        if (entry == null) return false;
        entry.cancel().set(true);
        return true;
    }

    /**
     * Record that the fire of {@code taskRunId} is deleting its own task, so its run is about to go and it goes on;
     * false once that delete has rolled back. No-op when the run is not in flight here.
     */
    static void noteOwnTaskDelete(Long taskRunId, boolean deleting) {
        var entry = ACTIVE.get(taskRunId);
        if (entry != null) entry.deletedOwnTask().set(deleting);
    }

    /** The agent of the task the fire of {@code taskRunId} deleted, its own; null when it deleted none, or has ended. */
    static @Nullable Long ownTaskDeleteAgent(Long taskRunId) {
        var entry = ACTIVE.get(taskRunId);
        return entry != null && entry.deletedOwnTask().get() ? entry.agentId() : null;
    }

    /** The runs in flight on this JVM of task {@code taskId}, without one whose fire deletes that task itself. */
    static Set<Long> runsOfTask(Long taskId) {
        return runsWhere(entry -> taskId.equals(entry.taskId()) && !entry.deletedOwnTask().get());
    }

    /** The runs in flight on this JVM of the tasks of agents {@code agentIds}. */
    static Set<Long> runsOfAgents(Collection<Long> agentIds) {
        return runsWhere(entry -> entry.agentId() != null && agentIds.contains(entry.agentId()));
    }

    private static Set<Long> runsWhere(Predicate<Entry> which) {
        return ACTIVE.entrySet().stream().filter(run -> which.test(run.getValue())).map(Map.Entry::getKey)
                .collect(Collectors.toUnmodifiableSet());
    }

    /** Snapshot of the run ids in flight on this JVM. */
    public static Set<Long> activeRunIds() {
        return Set.copyOf(ACTIVE.keySet());
    }

    /** Test-only: clear the entire registry. Production code must never call
     *  this — concurrent cancels would race. */
    public static void clear() {
        ACTIVE.clear();
        ACTIVE_TASKS.clear();
    }
}
