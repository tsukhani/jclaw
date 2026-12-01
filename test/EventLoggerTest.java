import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.util.DriverDataSource;
import models.EventLog;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.db.DB;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.EventLogger;
import services.telemetry.TelemetryDataSource;
import utils.AppClock;

import javax.sql.DataSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * EventLogger persists to the shared EventLog table via a process-global
 * buffer. play1 runs the unit + functional lanes concurrently, so any other
 * test that logs an event lands rows here too — a bare
 * {@code findRecent(10).size() == 1} assertion flakes ("expected 1 but was
 * 10", JCLAW-428). Each test therefore writes a UNIQUE category and asserts on
 * only its own rows via {@link #mine(String)}, so concurrent cross-talk (which
 * uses other categories) can't perturb the count.
 */
class EventLoggerTest extends UnitTest {

    @BeforeEach
    void setup() {
        EventLogger.clear();
        Fixtures.deleteDatabase();
    }

    /** Events with {@code category}, newest first — isolates this test's own
     *  rows from concurrent cross-talk in the shared EventLog table. */
    private static List<EventLog> mine(String category) {
        return EventLog.findRecent(200).stream()
                .filter(e -> category.equals(e.category))
                .toList();
    }

    @Test
    void recordCreatesEventLog() {
        EventLogger.record("INFO", "eltest.record", "Test message", "{\"key\":\"value\"}");
        EventLogger.flush();

        var events = mine("eltest.record");
        assertEquals(1, events.size());
        assertEquals("INFO", events.getFirst().level);
        assertEquals("eltest.record", events.getFirst().category);
        assertEquals("Test message", events.getFirst().message);
        assertEquals("{\"key\":\"value\"}", events.getFirst().details);
    }

    @Test
    void recordWithAgentAndChannel() {
        EventLogger.record("WARN", "eltest.agentchannel", "agent-1", "telegram", "Delivery failed", null);
        EventLogger.flush();

        var events = mine("eltest.agentchannel");
        assertEquals(1, events.size());
        assertEquals("agent-1", events.getFirst().agentId);
        assertEquals("telegram", events.getFirst().channel);
    }

    @Test
    void recordStampsTheEventWhenItHappensNotWhenItsBatchIsSaved() {
        var happened = Instant.parse("2026-01-02T03:04:05Z");
        AppClock.runWith(Clock.fixed(happened, ZoneOffset.UTC),
                () -> EventLogger.record("INFO", "eltest.stamp", "queued under a fixed clock", null));
        EventLogger.flush();

        var events = mine("eltest.stamp");
        assertEquals(1, events.size());
        assertEquals(happened, events.getFirst().timestamp);
        assertNotEquals(happened, events.getFirst().createdAt, "the save runs later, on the real clock");
    }

    @Test
    void infoConvenienceMethod() {
        EventLogger.info("eltest.info", "Request sent");
        EventLogger.flush();

        var events = mine("eltest.info");
        assertEquals(1, events.size());
        assertEquals("INFO", events.getFirst().level);
        assertEquals("eltest.info", events.getFirst().category);
    }

    @Test
    void warnConvenienceMethod() {
        EventLogger.warn("eltest.warn", "Retry triggered", "attempt 2");
        EventLogger.flush();

        var events = mine("eltest.warn");
        assertEquals(1, events.size());
        assertEquals("WARN", events.getFirst().level);
        assertEquals("Retry triggered", events.getFirst().message);
    }

    @Test
    void errorConvenienceMethod() {
        EventLogger.error("eltest.error", "Tool execution failed");
        EventLogger.flush();

        var events = mine("eltest.error");
        assertEquals(1, events.size());
        assertEquals("ERROR", events.getFirst().level);
    }

    @Test
    void errorWithThrowable() {
        EventLogger.error("eltest.errthrow", "Unhandled exception", new RuntimeException("test error"));
        EventLogger.flush();

        var events = mine("eltest.errthrow");
        assertEquals(1, events.size());
        assertTrue(events.getFirst().details.contains("test error"));
    }

    // ----- JCLAW-272: subagent lifecycle taxonomy ----------------------------

    @Test
    void recordSubagentSpawnPersistsCategoryAndMetadata() {
        EventLogger.recordSubagentSpawn("eltest-spawn-parent", "child-9", "run-abc", "session", "fresh");
        EventLogger.flush();

        // SUBAGENT_SPAWN is a shared constant category; scope to this test's
        // unique parent id so a concurrent subagent test can't add a row here.
        var events = mine(EventLogger.SUBAGENT_SPAWN).stream()
                .filter(e -> "eltest-spawn-parent".equals(e.agentId))
                .toList();
        assertEquals(1, events.size());
        var e = events.getFirst();
        assertEquals("INFO", e.level);
        assertEquals(EventLogger.SUBAGENT_SPAWN, e.category);
        assertEquals("eltest-spawn-parent", e.agentId);
        assertTrue(e.details.contains("\"parent_agent_id\":\"eltest-spawn-parent\""));
        assertTrue(e.details.contains("\"child_agent_id\":\"child-9\""));
        assertTrue(e.details.contains("\"run_id\":\"run-abc\""));
        assertTrue(e.details.contains("\"mode\":\"session\""));
        assertTrue(e.details.contains("\"context\":\"fresh\""));
    }

    @Test
    void recordSubagentLimitExceededOmitsChild() {
        EventLogger.recordSubagentLimitExceeded("eltest-limit-parent", "max depth 3 reached");
        EventLogger.flush();

        var events = mine(EventLogger.SUBAGENT_LIMIT_EXCEEDED).stream()
                .filter(e -> "eltest-limit-parent".equals(e.agentId))
                .toList();
        assertEquals(1, events.size());
        var e = events.getFirst();
        assertEquals("WARN", e.level);
        assertEquals(EventLogger.SUBAGENT_LIMIT_EXCEEDED, e.category);
        assertEquals("eltest-limit-parent", e.agentId);
        assertTrue(e.details.contains("\"parent_agent_id\":\"eltest-limit-parent\""));
        assertTrue(e.details.contains("\"child_agent_id\":null"));
        assertTrue(e.details.contains("\"reason\":\"max depth 3 reached\""));
    }

    @Test
    void errorWithThrowableStringifiesIntoDetails() {
        // The (category, message, Throwable) overload — previously 0%-covered —
        // routes Throwable.toString() into the details field.
        var t = new RuntimeException("synthetic boom");
        EventLogger.error("eltest.cat.throwable", "ouch", t);
        EventLogger.flush();
        var found = mine("eltest.cat.throwable").stream().anyMatch(e ->
                "ouch".equals(e.message)
                && e.details != null
                && e.details.contains("RuntimeException")
                && e.details.contains("synthetic boom"));
        assertTrue(found, "Throwable.toString() must land in details");
    }

    // JCLAW-334 note: the shutdown-only "file-only / skip flush" behavior of
    // markShuttingDown() is deliberately NOT unit-tested here. TestEngine runs
    // unit tests (launcher thread) and functional tests (functionalTestsExecutor,
    // a separate single-thread VT) concurrently, so flipping EventLogger's
    // process-global shuttingDown flag in a test races any functional test that
    // persists via EventLogger (e.g. ApiLogsControllerTest), making it no-op and
    // flaky. The guard is verified by the live restart -> stop check instead.

    // JCLAW-402: the shutdown path must flush the pending tail before going
    // file-only, instead of discarding it. flushPendingForShutdown() (the path
    // markShuttingDown() runs before flipping the flag) is exercised directly so
    // we never touch the process-global shuttingDown flag — keeping the test
    // race-free per the JCLAW-334 note above.
    @Test
    void flushPendingForShutdownPersistsTail() {
        EventLogger.record("INFO", "eltest.shutdown-tail", "queued but not yet batched", null);

        // Tail is still in memory — below BATCH_SIZE, no boundary flush yet.
        assertEquals(0, mine("eltest.shutdown-tail").size());

        EventLogger.flushPendingForShutdown();

        var events = mine("eltest.shutdown-tail");
        assertEquals(1, events.size());
        assertEquals("eltest.shutdown-tail", events.getFirst().category);
        assertEquals("queued but not yet batched", events.getFirst().message);
    }

    // ShutdownJob runs inside a job transaction, which H2's exit hook can close before it commits.
    @Test
    void theShutdownFlushCommitsOnItsOwnWhateverTheTransactionAroundItDoes() throws InterruptedException {
        EventLogger.record("INFO", "eltest.own-tx", "outlives a rolled-back job transaction", null);
        var failure = new AtomicReference<Throwable>();

        // Its own thread: the fork's withTransaction replaces this thread's JPA context instead of nesting.
        Thread.ofPlatform().start(() -> {
            try {
                JPA.withTransaction("default", false, () -> {
                    row("eltest.own-tx-sentinel", "rolled back with the job transaction").save();
                    EventLogger.flushPendingForShutdown();
                    JPA.setRollbackOnly();
                    return null;
                });
            } catch (Throwable t) {
                failure.set(t);
            }
        }).join();

        assertNull(failure.get());
        assertEquals(List.of(), messages("eltest.own-tx-sentinel"));
        assertEquals(List.of("outlives a rolled-back job transaction"), messages("eltest.own-tx"));
    }

    @Test
    void aShutdownBatchWhoseWriteFailsIsStillWritten() {
        var batch = List.of(row("eltest.retry", "first"), row("eltest.retry", "second"));

        EventLogger.writeShutdownBatch(batch, rows -> {
            throw new IllegalStateException("JDBC begin transaction failed");
        });

        assertEquals(List.of("first", "second"), messages("eltest.retry"));
    }

    @Test
    void aShutdownBatchIsWrittenAgainAfterTheFailedWriteNumberedItsRows() {
        var batch = List.of(row("eltest.retry-numbered", "numbered, never committed"));

        EventLogger.writeShutdownBatch(batch, rows -> {
            rows.forEach(e -> e.id = 990_001L);
            throw new IllegalStateException("Database is already closed");
        });

        assertEquals(List.of("numbered, never committed"), messages("eltest.retry-numbered"));
    }

    @Test
    void aShutdownBatchWhoseWriteSucceedsIsNotWrittenAgain() {
        var writes = new AtomicInteger();

        EventLogger.writeShutdownBatch(List.of(row("eltest.no-retry", "stored by the write")),
                rows -> writes.incrementAndGet());

        assertEquals(1, writes.get());
        assertEquals(List.of(), messages("eltest.no-retry"));
    }

    // A null message breaks the NOT NULL column, standing in for a database neither connection can write.
    @Test
    void aShutdownBatchNeitherWriteCanStoreIsDroppedWithoutThrowing() {
        EventLogger.writeShutdownBatch(List.of(row("eltest.unstorable", null)), rows -> {
            throw new IllegalStateException("JDBC begin transaction failed");
        });

        assertEquals(List.of(), messages("eltest.unstorable"));
    }

    /**
     * JF-647: a DEV restart keeps the pool and loads the application's classes anew, so the datasource the pool draws
     * its connections from is an instance of the class an older loader defined. The pool's one connection is in use, so
     * the write's own comes from outside it.
     */
    @Test
    void aShutdownBatchIsWrittenThroughAPoolWhoseDatasourceIsAnOlderClassLoaders() throws Exception {
        var live = DB.getDataSource().unwrap(HikariDataSource.class);
        var raw = new DriverDataSource(live.getJdbcUrl(), live.getDriverClassName(), live.getDataSourceProperties(),
                live.getUsername(), live.getPassword());
        try (var kept = new HikariDataSource()) {
            kept.setDataSource(anOlderLoadersTelemetryDataSource(raw, kept));
            kept.setMaximumPoolSize(1);
            kept.setConnectionTimeout(1_000);
            assertFalse(kept.getDataSource() instanceof TelemetryDataSource, "the class must be another loader's, or the test proves nothing");
            try (var only = kept.getConnection()) {
                assertTrue(only.isValid(1));

                EventLogger.writeOnNewConnection(List.of(row("eltest.older-loader", "written after a reload")), kept);
            }
            assertEquals(List.of("written after a reload"), messages("eltest.older-loader"));
        }
    }

    private static DataSource anOlderLoadersTelemetryDataSource(DataSource raw, HikariDataSource pool) throws ReflectiveOperationException {
        var name = TelemetryDataSource.class.getName();
        var bytes = Play.classes.getApplicationClass(name).enhancedByteCode;
        var older = new ClassLoader(Play.classloader) {
            Class<?> define() {
                return defineClass(name, bytes, 0, bytes.length);
            }
        };
        var constructor = older.define().getDeclaredConstructor(DataSource.class, HikariDataSource.class);
        constructor.setAccessible(true);
        return (DataSource) constructor.newInstance(raw, pool);
    }

    private static EventLog row(String category, String message) {
        var e = new EventLog();
        e.timestamp = AppClock.now();
        e.level = "INFO";
        e.category = category;
        e.message = message;
        return e;
    }

    private static List<String> messages(String category) {
        return mine(category).stream().map(e -> e.message).sorted().toList();
    }
}
