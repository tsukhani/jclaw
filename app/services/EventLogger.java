package services;

import models.EventLog;
import org.hibernate.SessionFactory;
import org.jspecify.annotations.Nullable;
import play.Logger;
import play.db.DB;
import play.db.jpa.JPA;
import services.telemetry.TelemetryDataSource;
import utils.AppClock;
import utils.GsonHolder;
import utils.SecretRedactor;

import javax.sql.DataSource;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

public final class EventLogger {

    /**
     * The stored message cap, matching {@code EventLog.message}'s column length. Longer messages are
     * cut from the tail — so a caller whose message must keep its last part (an actionable error's
     * retry instruction) renders to this cap itself rather than letting the tail be dropped here.
     */
    public static final int MESSAGE_MAX_CHARS = 500;

    private EventLogger() {}

    private static final String LEVEL_ERROR = "ERROR";

    /** Category for rejected webhooks that failed platform signature verification (JCLAW-16). */
    public static final String WEBHOOK_SIGNATURE_FAILURE = "WEBHOOK_SIGNATURE_FAILURE";

    // JCLAW-272: subagent lifecycle event taxonomy, emitted by JCLAW-265 (spawn),
    // JCLAW-266 (limit exceeded) and JCLAW-270/273 (completion).
    public static final String SUBAGENT_SPAWN = "SUBAGENT_SPAWN";
    public static final String SUBAGENT_COMPLETE = "SUBAGENT_COMPLETE";
    public static final String SUBAGENT_ERROR = "SUBAGENT_ERROR";
    public static final String SUBAGENT_KILL = "SUBAGENT_KILL";
    public static final String SUBAGENT_LIMIT_EXCEEDED = "SUBAGENT_LIMIT_EXCEEDED";
    public static final String SUBAGENT_TIMEOUT = "SUBAGENT_TIMEOUT";

    private static final ConcurrentLinkedQueue<EventLog> pending = new ConcurrentLinkedQueue<>();

    /** One event as {@link #record} received it, message untruncated: what the capture seams hand back. */
    public record Captured(String level, String category, @Nullable String agentId, @Nullable String channel,
                           String message, @Nullable String details) {}

    /** A class, not a record: two listeners with equal state must stay two entries in the set. */
    private static final class Listener {
        final Predicate<Captured> match;
        final List<Captured> seen = new CopyOnWriteArrayList<>();

        Listener(Predicate<Captured> match) {
            this.match = match;
        }
    }

    private static final ScopedValue<List<Captured>> CAPTURE = ScopedValue.newInstance();
    private static final CopyOnWriteArraySet<Listener> LISTENERS = new CopyOnWriteArraySet<>();
    private static final int BATCH_SIZE = 20;

    static {
        // DoomedTransaction is compiled ahead of the application and cannot name this class, so it is handed the sink.
        DoomedTransaction.reportTo(line -> error(Tx.CATEGORY, line));
    }

    /** Set at the start of graceful shutdown (by {@code ShutdownJob}).
     *  Once true, EventLogger logs to the file only and skips DB persistence:
     *  H2's own exit hook can still close the database at SIGTERM, in the cases
     *  the fork leaves that hook in place (see conf/application.conf), and a
     *  batched flush would then fail to begin a transaction and emit a "Failed
     *  to flush N event logs" WARN.
     *  File logging — the actual shutdown observability — is unaffected. */
    private static final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    /** Marks shutdown started — called first by {@code ShutdownJob},
     *  before any subsystem teardown, so EventLogger goes file-only and the
     *  shutdown logging doesn't trip the batch flush. The first call
     *  also logs the "Shutting down JClaw"
     *  banner: the symmetric counterpart to Play's "Application 'JClaw' is now
     *  started !" and the opening bookend to "Graceful shutdown complete". The
     *  compareAndSet keeps the banner to exactly one line even if two calls
     *  race. */
    public static void markShuttingDown() {
        // Flush the pending tail to the DB BEFORE flipping the flag: once
        // shuttingDown is set, both record() and flush() go file-only, so any
        // events queued by the scheduled @Every("30s") flush window but not yet
        // batched would otherwise be lost on a clean stop (JCLAW-402). This
        // bypasses flush()'s shuttingDown early-return via flushPendingForShutdown().
        flushPendingForShutdown();
        if (shuttingDown.compareAndSet(false, true)) {
            info("shutdown", "Shutting down JClaw");
        }
    }

    /**
     * Drain and persist the pending queue regardless of the shuttingDown flag.
     * Used by {@link #markShuttingDown()} to write the tail before the
     * file-only flip; flush() itself early-returns once shuttingDown is set.
     * Public so the shutdown-tail behavior is unit-testable without flipping
     * the process-global flag, a one-way latch that would send every later
     * test's logging file-only (see EventLoggerTest's JCLAW-334 note).
     */
    public static void flushPendingForShutdown() {
        var batch = new ArrayList<EventLog>();
        EventLog e;
        while ((e = pending.poll()) != null) batch.add(e);
        if (batch.isEmpty()) return;

        writeShutdownBatch(batch, EventLogger::writeOnNewConnection);
    }

    /**
     * Writes {@code batch} with {@code write}, and once more on a new connection outside the pool
     * if that throws; never throws. Production's write is that same new-connection write, in its
     * own transaction. The fork closes H2 after Play's {@code stop()}, so the first write normally
     * lands; where it leaves H2's own exit hook in place (see conf/application.conf), that hook can
     * close the database at any moment after SIGTERM, under the pool's connections (Hikari hands a
     * recently used one back unchecked) and before ShutdownJob's job transaction commits (it waits
     * for every teardown component). A new connection reopens it; the retry covers a close in the
     * middle of the first write. Public so a test can make the first write fail without going
     * through the process-global queue.
     */
    public static void writeShutdownBatch(List<EventLog> batch, Consumer<List<EventLog>> write) {
        try {
            write.accept(batch);
            return;
        } catch (Exception first) {
            Logger.info("Writing %d shutdown event logs again on a new connection after: %s", batch.size(), rootCause(first));
        }
        try {
            writeOnNewConnection(batch);
        } catch (Exception ex) {
            Logger.warn("Failed to flush %d event logs on shutdown: %s", batch.size(), rootCause(ex));
        }
    }

    /** Hibernate's message is "JDBC begin transaction failed"; H2's 90121 is at the bottom of the chain. */
    public static Throwable rootCause(Throwable t) {
        var root = t;
        for (var cause = root.getCause(); cause != null && cause != root; cause = root.getCause()) root = cause;
        return root;
    }

    private static void writeOnNewConnection(List<EventLog> batch) {
        writeOnNewConnection(batch, DB.getDataSource());
    }

    /**
     * Throws only for a failure before the commit starts, so the retry never writes a batch twice.
     * The inserts are flushed first for that reason: a commit that throws may still have gone through.
     * Public so a test can pass a pool of its own.
     */
    public static void writeOnNewConnection(List<EventLog> batch, DataSource pool) {
        SessionFactory sessions;
        try (var em = JPA.newEntityManager()) {
            sessions = em.getEntityManagerFactory().unwrap(SessionFactory.class);
        }
        var committing = false;
        try (var connection = TelemetryDataSource.behind(pool).getConnection();
             var session = sessions.withOptions().connection(connection).openSession()) {
            var tx = session.beginTransaction();
            for (var ev : batch) {
                // A failed first write may have numbered rows it never committed, and persist refuses an id.
                ev.id = null;
                session.persist(ev);
            }
            session.flush();
            committing = true;
            tx.commit();
        } catch (SQLException | RuntimeException e) {
            if (!committing) throw new IllegalStateException(e);
            Logger.warn("Shutdown event-log commit or close failed for %d rows, not retried since the commit may have gone through: %s",
                    batch.size(), rootCause(e));
        }
    }

    /** True once graceful shutdown has begun. Lets shutdown-path code skip DB
     *  work that can't run (H2's exit hook may have closed the database) and isn't needed —
     *  e.g. MCP allowlist revocation, which the next boot's connect resyncs. */
    public static boolean isShuttingDown() {
        return shuttingDown.get();
    }

    @SuppressWarnings("java:S6213") // 'record' as method name predates the restricted identifier; rename would churn callers/tests with no real ambiguity
    public static void record(String level, String category, String message, @Nullable String details) {
        record(level, category, null, null, message, details);
    }

    @SuppressWarnings("java:S6213") // 'record' as method name predates the restricted identifier; rename would churn callers/tests with no real ambiguity
    public static void record(String level, String category, @Nullable String agentId, @Nullable String channel,
                              String rawMessage, @Nullable String rawDetails) {
        // Agents pass credentials on command lines and in tool arguments: neither the file nor the table keeps them.
        var message = rawMessage == null ? rawMessage : SecretRedactor.redact(rawMessage);
        var details = rawDetails == null ? null : SecretRedactor.redact(rawDetails);
        // Log to SLF4J first (always safe)
        var logMessage = "[%s/%s] %s".formatted(category, level, message);
        switch (level) {
            case LEVEL_ERROR -> Logger.error(logMessage);
            case "WARN" -> Logger.warn(logMessage);
            default -> Logger.info(logMessage);
        }

        if (CAPTURE.isBound() || !LISTENERS.isEmpty()) {
            var captured = new Captured(level, category, agentId, channel, message, details);
            if (CAPTURE.isBound()) CAPTURE.get().add(captured);
            for (var l : LISTENERS) if (l.match.test(captured)) l.seen.add(captured);
        }

        // During graceful shutdown stay file-only: H2 may have closed the database, so
        // queuing for it is pointless and would trip the batch flush
        // into a doomed "begin transaction failed". The file line above is what
        // shutdown observability needs.
        if (shuttingDown.get()) return;

        // Queue for batch persistence — avoids opening a new transaction per log entry
        // when called from virtual threads (e.g., during tool-execution loops).
        var event = new EventLog();
        // Stamped now: the batched save can run up to 30 s later.
        event.timestamp = AppClock.now();
        event.level = level;
        event.category = category;
        event.agentId = agentId;
        event.channel = channel;
        event.message = message != null && message.length() > MESSAGE_MAX_CHARS
                ? message.substring(0, MESSAGE_MAX_CHARS - 3) + "..." : message;
        event.details = details;
        pending.add(event);

        // On a thread holding a transaction, flush would hop to one of its own (a virtual thread, a second connection)
        // every BATCH_SIZE events, which JF-1084 keeps off that path; EventLogFlushJob writes the batch within 30 s.
        if (pending.size() >= BATCH_SIZE && !JPA.isInsideTransaction()) {
            flush();
        }
    }

    /**
     * Test-only: run {@code body} and return every event recorded on this thread meanwhile. An event
     * reaches event_log only when a {@link #flush} writes its batch, and the table also holds what the
     * classes run before in the JVM logged, so a test asserting its own event reads it here.
     */
    public static List<Captured> captureForTest(Runnable body) {
        var seen = new ArrayList<Captured>();
        ScopedValue.where(CAPTURE, seen).run(body);
        return List.copyOf(seen);
    }

    /**
     * Test-only: run {@code body} and return every event that {@code match} accepts, recorded on any
     * thread meanwhile — for an event a background thread logs, which {@link #captureForTest} cannot
     * reach. {@code body} receives the live, read-only list so it can poll for that event. The listener
     * is process-global and sees every event the JVM logs meanwhile, a background thread's that an earlier
     * class left running included, so {@code match} must name the caller's own rows (an agent, task or
     * token it minted). {@link #clear} does not touch it.
     */
    public static List<Captured> captureMatchingForTest(Predicate<Captured> match, Consumer<List<Captured>> body) {
        var listener = new Listener(match);
        LISTENERS.add(listener);
        try {
            body.accept(Collections.unmodifiableList(listener.seen));
        } finally {
            LISTENERS.remove(listener);
        }
        return List.copyOf(listener.seen);
    }

    /**
     * Discard all queued events without persisting. For test isolation only.
     */
    public static void clear() {
        pending.clear();
        shuttingDown.set(false);
    }

    /**
     * Persist all queued events in one transaction of their own: a caller's rollback cannot undo them, and an event
     * whose save fails rolls back only the batch, never the caller's transaction. Call at natural boundaries (end of
     * agent turn, end of request) or when the batch threshold is reached.
     */
    public static void flush() {
        if (shuttingDown.get()) return;
        var batch = new ArrayList<EventLog>();
        EventLog e;
        while ((e = pending.poll()) != null) batch.add(e);
        if (batch.isEmpty()) return;

        try {
            Tx.inOwnTransaction(() -> { for (var ev : batch) ev.save(); });
        } catch (Exception ex) {
            Logger.warn("Failed to flush %d event logs: %s", batch.size(), ex.getMessage());
        }
    }

    public static void info(String category, String message) {
        record("INFO", category, message, null);
    }

    public static void info(String category, String message, @Nullable String details) {
        record("INFO", category, message, details);
    }

    public static void info(String category, @Nullable String agentId, @Nullable String channel, String message) {
        record("INFO", category, agentId, channel, message, null);
    }

    public static void warn(String category, String message) {
        record("WARN", category, message, null);
    }

    public static void warn(String category, String message, @Nullable String details) {
        record("WARN", category, message, details);
    }

    public static void warn(String category, @Nullable String agentId, @Nullable String channel, String message) {
        record("WARN", category, agentId, channel, message, null);
    }

    public static void error(String category, String message) {
        record(LEVEL_ERROR, category, message, null);
    }

    public static void error(String category, String message, @Nullable String details) {
        record(LEVEL_ERROR, category, message, details);
    }

    public static void error(String category, @Nullable String agentId, @Nullable String channel, String message) {
        record(LEVEL_ERROR, category, agentId, channel, message, null);
    }

    public static void error(String category, String message, @Nullable Throwable t) {
        record(LEVEL_ERROR, category, message, t != null ? t.toString() : null);
    }

    /**
     * An ERROR whose details carry the first {@link #MAX_TRACE_LINES} lines of {@code t}'s stack trace, for a
     * failure no handler expects: otherwise the trace reaches only the dying thread's stderr.
     */
    public static void error(String category, @Nullable String agentId, @Nullable String channel, String message,
                             Throwable t) {
        record(LEVEL_ERROR, category, agentId, channel, message, stackTrace(t));
    }

    /** The first {@link #MAX_TRACE_LINES} lines of {@code t}'s stack trace, as an event's details. */
    public static String stackTrace(Throwable t) {
        var trace = new StringWriter();
        t.printStackTrace(new PrintWriter(trace));
        var lines = trace.toString().lines().toList();
        return lines.size() <= MAX_TRACE_LINES ? String.join("\n", lines)
                : String.join("\n", lines.subList(0, MAX_TRACE_LINES)) + "\n\t... " + (lines.size() - MAX_TRACE_LINES) + " more";
    }

    /** A StackOverflowError's trace runs to a thousand frames. */
    static final int MAX_TRACE_LINES = 60;

    // ----- JCLAW-272: typed subagent lifecycle helpers ---------------------
    //
    // Each helper builds a JSON details payload with a consistent shape so
    // downstream consumers (frontend events page, future analytics) can
    // parse without category-specific branches. Fields are nullable —
    // not every category carries every key (e.g. LIMIT_EXCEEDED has no
    // child yet, TIMEOUT has no mode/context distinction worth recording).
    // The parent agent id also flows into EventLog.agentId so the existing
    // per-agent filter on /api/logs still works.

    /** SUBAGENT_SPAWN — parent dispatched a child agent. */
    public static void recordSubagentSpawn(String parentAgentId, @Nullable String childAgentId,
                                           String runId, @Nullable String mode, @Nullable String context) {
        record("INFO", SUBAGENT_SPAWN, parentAgentId, null,
                "Subagent spawned",
                subagentDetails(parentAgentId, childAgentId, runId, mode, context, null, null));
    }

    /** SUBAGENT_COMPLETE — child finished successfully. {@code outcome} is a short tag (e.g. "ok"). */
    public static void recordSubagentComplete(String parentAgentId, @Nullable String childAgentId,
                                              String runId, @Nullable String mode, @Nullable String context,
                                              String outcome) {
        record("INFO", SUBAGENT_COMPLETE, parentAgentId, null,
                "Subagent completed",
                subagentDetails(parentAgentId, childAgentId, runId, mode, context, outcome, null));
    }

    /** SUBAGENT_ERROR — child raised an unrecoverable error. */
    public static void recordSubagentError(String parentAgentId, @Nullable String childAgentId,
                                           @Nullable String runId, @Nullable String mode, @Nullable String context,
                                           @Nullable String reason) {
        record(LEVEL_ERROR, SUBAGENT_ERROR, parentAgentId, null,
                "Subagent error",
                subagentDetails(parentAgentId, childAgentId, runId, mode, context, null, reason));
    }

    /** SUBAGENT_KILL — operator or supervisor terminated a running child. */
    public static void recordSubagentKill(@Nullable String parentAgentId, @Nullable String childAgentId,
                                          String runId, @Nullable String mode, @Nullable String context,
                                          String reason) {
        record("WARN", SUBAGENT_KILL, parentAgentId, null,
                "Subagent killed",
                subagentDetails(parentAgentId, childAgentId, runId, mode, context, null, reason));
    }

    /** SUBAGENT_LIMIT_EXCEEDED — spawn refused (concurrency, depth, etc.). No child id yet. */
    public static void recordSubagentLimitExceeded(String parentAgentId, String reason) {
        record("WARN", SUBAGENT_LIMIT_EXCEEDED, parentAgentId, null,
                "Subagent spawn limit exceeded",
                subagentDetails(parentAgentId, null, null, null, null, null, reason));
    }

    /** SUBAGENT_TIMEOUT — child exceeded its wall-clock budget. */
    public static void recordSubagentTimeout(String parentAgentId, String runId) {
        record("WARN", SUBAGENT_TIMEOUT, parentAgentId, null,
                "Subagent timed out",
                subagentDetails(parentAgentId, null, runId, null, null, null, null));
    }

    @SuppressWarnings("java:S107") // intentional one-arg-per-payload-key; bundling into a DTO buys nothing here
    private static String subagentDetails(@Nullable String parentAgentId, @Nullable String childAgentId,
                                          @Nullable String runId, @Nullable String mode, @Nullable String context,
                                          @Nullable String outcome, @Nullable String reason) {
        // LinkedHashMap preserves field order in the rendered JSON, which keeps
        // tail -f tail of details readable when humans skim the events page.
        var payload = new LinkedHashMap<String, Object>();
        payload.put("parent_agent_id", parentAgentId);
        payload.put("child_agent_id", childAgentId);
        payload.put("run_id", runId);
        payload.put("mode", mode);          // "session" | "inline"
        payload.put("context", context);    // "fresh" | "inherit"
        payload.put("outcome", outcome);
        payload.put("reason", reason);
        return GsonHolder.GSON.toJson(payload, Map.class);
    }
}
