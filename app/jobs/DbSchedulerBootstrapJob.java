package jobs;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerBuilder;
import com.github.kagkarlsson.scheduler.jdbc.DefaultJdbcCustomization;
import mcp.McpConnectionManager;
import org.jspecify.annotations.Nullable;
import play.Play;
import play.db.DB;
import play.jobs.OnApplicationStart;
import services.EventLogger;
import services.TaskExecutionHandler;
import services.TaskRunRegistry;
import utils.AppClock;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.Executors;

/**
 * JCLAW-21: build the db-scheduler {@link Scheduler}, register
 * {@link TaskExecutionHandler}, and start polling.
 *
 * <p>Runs LAST among {@code @OnApplicationStart} jobs
 * ({@code priority = 100}; play1 1.13.27+ runs startup jobs in ascending
 * priority order). Starting the scheduler last guarantees that everything an
 * overdue boot-time fire might touch is already in place before any task can
 * fire: seeded config ({@link DefaultConfigJob}, priority -100), the built-in
 * tool registry ({@link ToolRegistrationJob}), and the {@code scheduled_tasks}
 * schema ({@link DbSchedulerSchemaInitJob}) all run at lower priorities. The
 * {@link DbSchedulerSchemaInitJob#ensureSchema} call below is retained as a
 * cheap defensive re-assert.
 *
 * <h2>Configuration</h2>
 * <ul>
 *   <li><b>DataSource</b>: Play's pool (read via {@link DB#datasource}).</li>
 *   <li><b>Executor</b>: {@link Executors#newVirtualThreadPerTaskExecutor()}
 *       — task fires are LLM-bound (tens of seconds wall-clock) and
 *       virtual threads unmount during blocking I/O, so a single fire
 *       in flight doesn't tie up a platform thread.</li>
 *   <li><b>Polling interval</b>: 2 seconds — the spec's choice;
 *       short enough that ad-hoc fires (e.g. {@code TaskSchedulingService.runNow})
 *       feel snappy, long enough to keep idle CPU at zero.</li>
 *   <li><b>Immediate execution</b>: enabled so {@code runNow} doesn't
 *       have to wait up to one polling interval.</li>
 *   <li><b>Failure handler</b>:
 *       {@link services.JClawFailureHandler} (transient-error
 *       classifier + backoff schedule) is wired into the
 *       {@code Tasks.custom(...)} registration in
 *       {@link services.TaskExecutionHandler#buildTask}.</li>
 * </ul>
 *
 * <h2>Migration of pre-cutover PENDING Tasks</h2>
 * Pre-cutover Tasks (created before this scheduler was wired in)
 * exist as PENDING rows with no corresponding {@code scheduled_tasks}
 * row. {@link BootConsistencyCheck}, driven from {@link #start} once the
 * scheduler is up, registers them with
 * {@link services.TaskSchedulingService} so they don't sit stranded.
 * The crash-recovery case (Task persisted but register() never
 * ran) is closed by the same sweep.
 *
 * <p>Static {@link #scheduler()} reference exposed so {@link ShutdownJob}
 * can stop the same instance (via {@link #shutdownGracefully}), and so
 * {@link services.TaskSchedulingService} can read it for
 * {@code SchedulerClient.schedule}-style operations.
 */
@OnApplicationStart(priority = 100)
public class DbSchedulerBootstrapJob extends ServingStartJob {

    private static final Lifecycle LIFECYCLE = new Lifecycle();

    /** How often a running fire says that it is alive; missing this many in a row, it is given up as dead. */
    public static final Duration HEARTBEAT_INTERVAL = Duration.ofSeconds(30);
    public static final int MISSED_HEARTBEATS_LIMIT = 4;

    public static @Nullable Scheduler scheduler() {
        return LIFECYCLE.current();
    }

    /**
     * Holds the built {@link Scheduler} from its publish to its stop. The start and the stop share
     * one lock (JF-22): the MCP teardown ends the gate's wait early, so a stop must win over a
     * start that has not run yet.
     */
    public static final class Lifecycle {
        /** {@code volatile} for {@link #current()}, which readers call without the lock. */
        // S3077 targets compound mutation on volatile non-primitives; a pure reference handoff is the canonical valid use.
        @SuppressWarnings("java:S3077")
        private volatile @Nullable Scheduler current;

        public @Nullable Scheduler current() {
            return current;
        }

        public synchronized void publish(Scheduler built) {
            current = built;
        }

        /**
         * Starts {@code built} unless it was stopped, or replaced by a dev reload, while the gate
         * waited: {@code start()} on a stopped scheduler submits to its shut-down executors.
         *
         * @return whether it started
         */
        public synchronized boolean startIfCurrent(Scheduler built) {
            if (current != built) return false;
            built.start();
            return true;
        }

        /** Stops the published scheduler after {@code beforeStop}; does nothing when none is published. */
        public synchronized void stop(Runnable beforeStop) {
            Scheduler local = current;
            if (local == null) return;
            try {
                beforeStop.run();
                local.stop();
            } finally {
                current = null;
            }
        }
    }

    @Override
    @SuppressWarnings("java:S2696") // Static scheduler handoff is intentional: shutdown hook needs the same instance
    protected void start() throws Exception {
        // Skip in test mode. Fixtures.deleteDatabase wipes the task table
        // between tests but cannot touch db-scheduler's scheduled_tasks
        // table (non-JPA, created by DbSchedulerSchemaInitJob). A live
        // scheduler polling at 2s intervals fires orphan rows pointing
        // at deleted Tasks, surfacing as NPEs in TaskExecutor and
        // cascading into MCP_SERVER row-lock timeouts on subsequent
        // Fixtures.deleteDatabase calls. Mirrors FullTextSearchInitJob's
        // test-mode skip.
        if (Play.runningInTestMode()) {
            EventLogger.info("task", null, null,
                    "DbSchedulerBootstrap: skipping scheduler start in test mode");
            return;
        }

        // Capture the boot instant BEFORE the scheduler starts: BootConsistencyCheck
        // uses it as the orphaned-run reconciliation cutoff, so a re-fire opened by
        // this generation's first poll (startedAt after now) is left in-flight while
        // every prior-generation RUNNING run is reconciled to FAILED. A per-bootstrap
        // instant — not RuntimeMXBean's JVM-start, which is constant for the JVM's
        // life — keeps this correct across Play dev-mode hot reloads, where
        // @OnApplicationStart re-runs in the SAME JVM on each code change.
        Instant bootInstant = AppClock.now();

        // Defense-in-depth: re-assert the scheduled_tasks DDL. Priority ordering
        // (this job runs last) already means DbSchedulerSchemaInitJob has run,
        // but the idempotency check is cheap and keeps the bootstrap robust if
        // the schema job is ever reordered or removed.
        DbSchedulerSchemaInitJob.ensureSchema();

        var datasource = DB.getDataSource();
        if (datasource == null) {
            EventLogger.error("task", null, null,
                    "DbSchedulerBootstrap: no DataSource available — db-scheduler will not start");
            return;
        }

        DbSchedulerShutdownLogFilter.install();
        var jclawTask = TaskExecutionHandler.buildTask();

        SchedulerBuilder builder = Scheduler.create(datasource, jclawTask)
                .pollingInterval(Duration.ofSeconds(2))
                // Bound Scheduler.stop()'s internal wait BELOW ShutdownJob's
                // 15s parallel-shutdown cap. Without this, stop() waits
                // db-scheduler's 30s default, the ShutdownJob latch abandons
                // the await (which does NOT kill the poll threads), Play dev
                // reload swaps classloaders, and the orphaned scheduler polls
                // the closed Hikari pool every 2s forever — the "HikariDataSource
                // has been closed / Will keep running" ERROR spam (14k+
                // occurrences in one dev morning). At 5s, stop() completes and
                // the executor is force-terminated inside the shutdown window.
                .shutdownMaxWait(Duration.ofSeconds(5))
                // JCLAW-258: shorten heartbeat from db-scheduler's default to
                // 30 s so a crash-interrupted fire surfaces faster. 30 s × 4
                // missed = 120 s before db-scheduler declares an execution
                // dead and hands it to TaskDeadExecutionHandler, which does
                // not run a cut-off fire again (JF-355); LostTaskDetector flips the visible
                // Task.status to LOST at the 60 s mark (2 missed heartbeats),
                // so operator visibility consistently leads scheduler
                // recovery by roughly 60 s. Floor of missedHeartbeatsLimit
                // is 4 (SchedulerBuilder refuses less) — pinning to the floor (rather
                // than 2 to mirror the visibility threshold) keeps the
                // safety margin db-scheduler's authors mandate for the
                // re-fire path.
                .heartbeatInterval(HEARTBEAT_INTERVAL)
                .missedHeartbeatsLimit(MISSED_HEARTBEATS_LIMIT)
                .executorService(Executors.newVirtualThreadPerTaskExecutor())
                .enableImmediateExecution()
                // db-scheduler's JdbcRunner inspects connection.getAutoCommit()
                // to decide whether to commit. Play 1.x's Hibernate
                // configuration sets autoCommit=false on its Hikari pool
                // connections (because Hibernate manages JPA transactions).
                // When db-scheduler grabs a connection from that pool, it
                // sees autoCommit=false and — without this flag — assumes
                // "the transaction is externally managed" and silently
                // SKIPS the commit. The INSERT into scheduled_tasks runs
                // but is then rolled back when Hikari recycles the
                // connection, so client.scheduleIfNotExists() appears to succeed but
                // no row lands. .commitWhenAutocommitDisabled(true) tells
                // db-scheduler to always commit/rollback explicitly even
                // when autoCommit is off — which is what we need since
                // db-scheduler is the EXTERNAL caller from JPA's view.
                .commitWhenAutocommitDisabled(true);

        // db-scheduler's AutodetectJdbcCustomization only switches on
        // MSSQL/Postgres/Oracle/MariaDB/MySQL; H2 falls through to the
        // default and a SILENCABLE warn fires each boot ("No
        // database-specific jdbc-overrides applied..."). Our
        // scheduled_tasks DDL uses TIMESTAMP WITH TIME ZONE (zone-aware),
        // which DefaultJdbcCustomization(persistTimestampInUTC=false)
        // handles correctly via setObject(OffsetDateTime). The warn's
        // suggested .alwaysPersistTimestampInUTC() would actually be
        // wrong here — that flips to a setTimestamp(..., UTC_Calendar)
        // path intended for zone-less TIMESTAMP columns.
        //
        // We only wire the explicit customization on H2 so that an
        // operator switching to Postgres via %prod.db.url still gets
        // PostgreSqlJdbcCustomization, which provides the single-statement
        // claim-and-fetch (UPDATE ... RETURNING with FOR UPDATE SKIP LOCKED).
        if (isH2(datasource)) {
            builder = builder.jdbcCustomization(new DefaultJdbcCustomization(false));
        }

        var built = builder.build();

        // JCLAW-411/413: built-in tools are guaranteed registered before this
        // point — ToolRegistrationJob runs at default priority (0), this job at
        // 100 — so an overdue boot-time fire no longer races an empty ToolRegistry.
        // Publish the SchedulerClient synchronously so web-UI CRUD can schedule
        // tasks immediately (TaskSchedulingService.register writes via 'built').
        TaskExecutionHandler.setSchedulerClient(built);
        LIFECYCLE.publish(built);

        // JCLAW-496: DEFER the polling start and the overdue-task sweep onto a
        // background thread that first waits (bounded) for MCP connections to
        // resolve. Boot — and the web UI — stay fast (this job returns now),
        // while no due/overdue task FIRES before its MCP tools are registered:
        // a task scheduled at boot otherwise raced the async MCP connect (the
        // root trigger behind JCLAW-495). Nothing fires until built.start() runs.
        Thread.ofVirtual().name("scheduler-mcp-gate").start(() -> {
            McpConnectionManager.awaitStartupConnected();
            if (!LIFECYCLE.startIfCurrent(built)) return;
            EventLogger.info("task", null, null,
                    "db-scheduler started (polling 2s, virtual-thread executor, "
                    + "registered task '%s')".formatted(TaskExecutionHandler.TASK_NAME));
            // The sweep needs the live SchedulerClient ('built') we just started.
            try {
                BootConsistencyCheck.sweep(built, bootInstant);
            } catch (Exception e) {
                // Don't crash the gate thread if sweep throws — the scheduler
                // is already alive and TaskSchedulingService.register calls from
                // CRUD operations keep the system live for newly-created Tasks.
                // Pre-existing PENDING orphans get picked up on the next restart.
                EventLogger.warn("task", null, null,
                        "BootConsistencyCheck.sweep raised at startup: %s".formatted(e.getMessage()));
            }
        });
    }

    /**
     * JCLAW-1144: ask in-flight fires to stop before db-scheduler interrupts them.
     *
     * <p>{@code Scheduler.stop()} waits {@code shutdownMaxWait} and then interrupts its
     * executor threads. A thread interrupted inside a {@code Tx.run} block closes H2's
     * FileChannel for every caller, which is the MVStoreException cascade seen on shutdown;
     * db-scheduler's own completion write then fails too, as an ExecutePicked error.
     * Requesting the cancel first gives those fires a reason to exit during the wait
     * {@code stop()} was already going to take, so it costs no additional shutdown time.
     *
     * <p>Best-effort by nature: a fire mid-LLM-round only observes the flag at its next
     * checkpoint, so this reduces how many threads are alive to be interrupted rather than
     * guaranteeing none. It is the same cooperative mechanism the deadline watchdog
     * ({@link services.TaskFireDeadline}) and the operator cancel API already use.
     *
     * <p>Writes nothing: it flips each fire's in-memory flag without running what the fire
     * registered against it ({@code TaskRunRegistry.requestCancelWithoutActions}), since the
     * registered action kills the fire's subagent runs with row writes, and the fire persists
     * its own terminal status on the way out, so teardown stays off the database (JCLAW-1143).
     * The JVM takes the subagent threads with it and the boot consistency check reconciles
     * their rows.
     *
     * @return how many in-flight fires were asked to stop
     */
    public static int cancelInFlightRuns() {
        return cancelInFlightRuns(TaskRunRegistry.activeRunIds());
    }

    /**
     * The id-set overload exists for tests. The no-arg form cancels every run registered in
     * this JVM, a fire an earlier test left in flight included. Tests pass their own sentinel
     * ids instead.
     */
    public static int cancelInFlightRuns(Set<Long> runIds) {
        int asked = 0;
        for (Long runId : runIds) {
            if (TaskRunRegistry.requestCancelWithoutActions(runId)) asked++;
        }
        if (asked > 0) {
            EventLogger.info("task", null, null,
                    "db-scheduler shutdown: requested cooperative cancel of %d in-flight task run(s)"
                            .formatted(asked));
        }
        return asked;
    }

    /**
     * Graceful stop hook for {@link ShutdownJob}. Plugged into the
     * existing parallel-component shutdown list rather than a separate
     * {@code @OnApplicationStop} job so the existing 15-second
     * overall-timeout ceiling covers it and so two competing shutdown
     * windows aren't fighting for Play's 30s scheduler budget.
     *
     * <p>{@link Scheduler#stop} blocks until in-flight fires finish or
     * the executor times out (bounded at 5 s by the {@code shutdownMaxWait}
     * {@link #start} sets, inside ShutdownJob's 15 s cap).
     */
    public static void shutdownGracefully() {
        try {
            LIFECYCLE.stop(DbSchedulerBootstrapJob::cancelInFlightRuns);
        } catch (Exception e) {
            EventLogger.warn("task", null, null,
                    "db-scheduler stop raised: %s".formatted(e.getMessage()));
        }
    }

    private static boolean isH2(DataSource datasource) {
        try (Connection conn = datasource.getConnection()) {
            return conn.getMetaData().getDatabaseProductName()
                    .toLowerCase().contains("h2");
        } catch (SQLException _) {
            // Conservative fallback: if we can't read metadata, let
            // AutodetectJdbcCustomization run (and emit its warn) rather
            // than mis-pin the customization.
            return false;
        }
    }
}
