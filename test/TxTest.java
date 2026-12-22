import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import jakarta.persistence.EntityManager;
import jakarta.persistence.FlushModeType;
import jakarta.persistence.NoResultException;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.RollbackException;
import models.EventLog;
import org.awaitility.core.ConditionTimeoutException;
import org.hibernate.Session;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.libs.F;
import play.test.Fixtures;
import play.test.UnitTest;
import services.DoomedTransaction;
import services.EventLogger;
import services.Tx;
import services.WriteMark;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests for {@link Tx} — the transaction helper that adapts between Play's
 * request-thread ambient transaction and the "opened-from-a-virtual-thread"
 * case where we must start one ourselves.
 */
class TxTest extends UnitTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
    }

    @Test
    void runPersistsInNewTransactionWhenNoneActive() {
        // Test thread has no ambient transaction when starting fresh here
        // (Fixtures.deleteDatabase already returned). Tx.run must open one.
        Tx.run(() -> {
            var log = new EventLog();
            log.level = "INFO";
            log.category = "tx-test";
            log.message = "persisted";
            log.timestamp = Instant.now();
            log.save();
        });

        // Read back in a fresh transaction. Persistence only succeeds if the
        // first Tx.run actually committed.
        List<EventLog> rows = Tx.run(() -> EventLog.<EventLog>find(
                "category = ?1", "tx-test").fetch());
        assertEquals(1, rows.size());
        assertEquals("persisted", rows.getFirst().message);
    }

    @Test
    void runPropagatesRuntimeExceptionUnchanged() {
        // Tx.run's rethrow of what its block throws: a RuntimeException must re-surface
        // AS-IS (not wrapped) so callers can catch specific subtypes like
        // IllegalStateException cleanly.
        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            throw new IllegalStateException("boom");
        }));
        assertEquals("boom", thrown.getMessage());
        assertNull(thrown.getCause(), "RuntimeException must not be wrapped");
    }

    // --- JF-1084: a transaction an error caught inside it doomed fails visibly ---

    @Test
    void aBlockThatWroteAndThenCaughtADatabaseErrorThrowsThatNothingWasSavedAndLogsItOnce() {
        var events = EventLogger.captureForTest(() -> {
            var thrown = assertThrows(RollbackException.class, () -> Tx.run(() -> {
                eventRow("tx-test.doomed").save();
                doomWithACaughtDatabaseError();
                return "reported as saved";
            }));
            assertEquals(DoomedTransaction.MESSAGE, thrown.getMessage());
        });

        assertEquals(0L, rows("tx-test.doomed"));
        assertEquals(List.of("ERROR " + DoomedTransaction.MESSAGE), doomedLines(events));
    }

    @Test
    void aBlockThatCatchesAnErrorThatDoesNotDoomTheTransactionReturnsAndCommits() {
        // JPA leaves a transaction it reports NoResultException in to commit, unlike a database error.
        var events = EventLogger.captureForTest(() -> assertEquals("saved", Tx.run(() -> {
            eventRow("tx-test.not-doomed").save();
            try {
                JPA.em().createQuery("select e from EventLog e where e.id = -1", EventLog.class).getSingleResult();
                fail("control: no row has id -1");
            } catch (NoResultException _) {
                // carried on from
            }
            return "saved";
        })));

        assertEquals(1L, rows("tx-test.not-doomed"));
        assertEquals(List.of(), doomedLines(events));
    }

    @Test
    void aJoinedBlockThatDoomsItsCallersTransactionReturnsAndTheCallersTxRunThrows() {
        var joined = new AtomicReference<String>();
        var events = EventLogger.captureForTest(() -> assertThrows(RollbackException.class, () -> Tx.run(() -> {
            eventRow("tx-test.callers").save();
            joined.set(Tx.run(() -> {
                doomWithACaughtDatabaseError();
                return "returned to the caller";
            }));
            return null;
        })));

        assertEquals("returned to the caller", joined.get());
        assertEquals(0L, rows("tx-test.callers"));
        assertEquals(List.of("ERROR " + DoomedTransaction.MESSAGE), doomedLines(events));
    }

    @Test
    void aDoomedOwnTransactionThrowsAtItsCallerAndIsLoggedOnlyWhereItRolledBack() {
        // The own transaction logs on a thread of its own, and nothing names this test there: any doomed transaction
        // the JVM logs meanwhile counts, and would itself be a defect to fix.
        var events = EventLogger.captureMatchingForTest(e -> Tx.CATEGORY.equals(e.category()),
                _ -> Tx.run(() -> {
                    eventRow("tx-test.outer").save();
                    var thrown = assertThrows(RollbackException.class, () -> Tx.inOwnTransaction(() -> {
                        eventRow("tx-test.own").save();
                        doomWithACaughtDatabaseError();
                    }));
                    assertEquals(DoomedTransaction.MESSAGE, thrown.getMessage());
                }));

        assertEquals(1L, rows("tx-test.outer"), "the caller's transaction commits: the doom was the own one's alone");
        assertEquals(0L, rows("tx-test.own"));
        assertEquals(List.of("ERROR " + DoomedTransaction.MESSAGE), doomedLines(events));
    }

    @Test
    void aDoomedOwnTransactionPassingThroughItsCallersTxRunIsLoggedOnce() {
        var events = EventLogger.captureMatchingForTest(e -> Tx.CATEGORY.equals(e.category()), _ -> {
            var thrown = assertThrows(RollbackException.class, () -> Tx.run(() -> {
                eventRow("tx-test.passed-through").save();
                Tx.inOwnTransaction(() -> {
                    eventRow("tx-test.own-passed-through").save();
                    doomWithACaughtDatabaseError();
                });
            }));
            assertEquals(DoomedTransaction.MESSAGE, thrown.getMessage());
        });

        assertEquals(0L, rows("tx-test.passed-through"));
        assertEquals(0L, rows("tx-test.own-passed-through"));
        assertEquals(List.of("ERROR " + DoomedTransaction.MESSAGE), doomedLines(events),
                "logged by the own transaction, not again by the caller's Tx.run it passed through");
    }

    @Test
    void aReadOnlyBlockThatCatchesADatabaseErrorReturnsItsValueAndLogsNothing() {
        var events = EventLogger.captureForTest(() -> assertEquals("read", Tx.run(() -> {
            EventLog.count("category = ?1", "tx-test.read-only");
            doomWithACaughtDatabaseError();
            return "read";
        })));

        assertEquals(List.of(), doomedLines(events));
    }

    @Test
    void aBlockWithAnUnflushedChangeThatCatchesADatabaseErrorThrows() {
        var thrown = assertThrows(RollbackException.class, () -> Tx.run(() -> {
            // So the failing query does not flush the insert first: the change must still be pending at the check.
            JPA.em().setFlushMode(FlushModeType.COMMIT);
            JPA.em().persist(eventRow("tx-test.unflushed"));
            doomWithACaughtDatabaseError();
            assertFalse(WriteMark.isSet(), "control: no statement that may write ran, so only the pending change counts");
            return "reported as saved";
        }));

        assertEquals(DoomedTransaction.MESSAGE, thrown.getMessage());
        assertEquals(0L, rows("tx-test.unflushed"));
    }

    @Test
    void aFailedWriteAloneThrowsAsAnAttemptToSave() {
        var thrown = assertThrows(RollbackException.class, () -> Tx.run(() -> {
            try {
                JPA.em().createNativeQuery("INSERT INTO tx_test_no_such_table VALUES (1)").executeUpdate();
                fail("control: the insert must fail inside the database");
            } catch (PersistenceException _) {
                // Caught and carried on from, as an optional write's site does.
            }
            return "reported as saved";
        }));

        assertEquals(DoomedTransaction.MESSAGE, thrown.getMessage());
    }

    @Test
    void aBlockThatNeverTouchesTheDatabaseLeavesItsEntityManagerUnopened() {
        var context = Tx.run(() -> JPA.currentEntityManager.get().get(JPA.DEFAULT));

        assertFalse(context.materialized, "the check opened an entity manager the block never asked for");
    }

    // --- JF-1092: inOwnTransaction's contract ---

    private record Ran(Thread thread, boolean inTransaction) {}

    @Test
    void ownTransactionWorkOnAThreadWithNoTransactionRunsThereAndCommits() {
        var ran = Tx.inOwnTransaction(() -> {
            eventRow("tx-test.own-inline").save();
            return new Ran(Thread.currentThread(), JPA.isInsideTransaction());
        });

        assertEquals(new Ran(Thread.currentThread(), true), ran);
        assertEquals(1L, rows("tx-test.own-inline"));
    }

    private record Hop(boolean otherThread, boolean inTransaction, boolean otherEntityManager) {}

    @Test
    void ownTransactionWorkUnderACallersTransactionRunsOnAnotherThreadInATransactionOfItsOwn() {
        var caller = Thread.currentThread();
        var hop = Tx.run(() -> {
            var callers = JPA.em();
            return Tx.inOwnTransaction(() -> new Hop(Thread.currentThread() != caller, JPA.isInsideTransaction(),
                    JPA.em() != callers));
        });

        assertEquals(new Hop(true, true, true), hop);
    }

    /** An after-commit callback still holds the finished transaction, which a write joining it would never commit. */
    @Test
    void anAfterCommitCallbacksOwnTransactionWorkCommits() {
        var heldTheFinishedTransaction = new AtomicBoolean();
        Tx.run(() -> {
            eventRow("tx-test.before-commit").save();
            Tx.afterCommit(() -> {
                heldTheFinishedTransaction.set(JPA.isInsideTransaction());
                Tx.inOwnTransaction(() -> eventRow("tx-test.after-commit").save());
            });
        });

        assertTrue(heldTheFinishedTransaction.get(), "control: the callback still holds the finished transaction");
        assertEquals(1L, rows("tx-test.after-commit"));
    }

    @Test
    void aCallerInterruptedWhileItWaitsKeepsWaitingForTheWorkAndKeepsItsInterrupt() throws Exception {
        var caller = Thread.currentThread();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var waitFailure = new AtomicReference<ConditionTimeoutException>();
        var interrupter = Thread.ofPlatform().daemon().start(() -> {
            try {
                started.await();
                AwaitFixture.await().untilAsserted(() -> assertEquals(Thread.State.WAITING, caller.getState(),
                        "the caller never waited for the work"));
                caller.interrupt();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } catch (ConditionTimeoutException e) {
                waitFailure.set(e);
            } finally {
                release.countDown();
            }
        });
        var keptInterrupt = new AtomicBoolean();

        var result = Tx.run(() -> {
            try {
                return Tx.inOwnTransaction(() -> {
                    started.countDown();
                    try {
                        return release.await(30, TimeUnit.SECONDS) ? "ended after the interrupt" : "never released";
                    } catch (InterruptedException _) {
                        return "interrupted itself";
                    }
                });
            } finally {
                // Cleared here, so the interrupt reaches nothing past the wait.
                keptInterrupt.set(Thread.interrupted());
            }
        });
        interrupter.join();

        assertNull(waitFailure.get());
        assertEquals("ended after the interrupt", result);
        assertTrue(keptInterrupt.get(), "the caller keeps its interrupt");
    }

    @Test
    void aRuntimeExceptionTheWorkThrowsReachesTheCallerAsItself() {
        var failure = new IllegalStateException("the work failed");

        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> Tx.inOwnTransaction(() -> {
            throw failure;
        })));

        assertSame(failure, thrown);
    }

    /** {@code Tx.run} wraps it on the work's thread, before the helper's own rethrow sees it. */
    @Test
    void anErrorTheWorkThrowsReachesTheCallerAsTheCauseOfARuntimeException() {
        var failure = new Error("the work failed");

        var thrown = assertThrows(RuntimeException.class, () -> Tx.run(() -> Tx.inOwnTransaction(() -> {
            throw failure;
        })));

        assertEquals(RuntimeException.class, thrown.getClass());
        assertSame(failure, thrown.getCause());
    }

    private static final ContextKey<String> CARRIED = ContextKey.named("tx-test.carried");
    private static final InheritableThreadLocal<String> INHERITED = new InheritableThreadLocal<>();

    private record Seen(@Nullable String otelValue, @Nullable String inheritedValue) {}

    @Test
    void theWorkGetsTheCallersOtelContextAndNoInheritableThreadLocalValue() {
        INHERITED.set("the caller's");
        try (var _ = Context.current().with(CARRIED, "the caller's").makeCurrent()) {
            var seen = Tx.run(() -> Tx.inOwnTransaction(() -> new Seen(Context.current().get(CARRIED), INHERITED.get())));

            assertEquals(new Seen("the caller's", null), seen);
        } finally {
            INHERITED.remove();
        }
    }

    @Test
    void theWorkStaysCommittedWhenItsCallerRollsBack() {
        assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            eventRow("tx-test.rolled-back-caller").save();
            Tx.inOwnTransaction(() -> eventRow("tx-test.own-survives").save());
            throw new IllegalStateException("roll the caller back");
        }));

        assertEquals(0L, rows("tx-test.rolled-back-caller"));
        assertEquals(1L, rows("tx-test.own-survives"));
    }

    @Test
    void workThatSavesAndThenThrowsOnAThreadWithNoTransactionRollsItsOwnTransactionBack() {
        var failure = new IllegalStateException("the work failed after saving");

        var thrown = assertThrows(IllegalStateException.class, () -> Tx.inOwnTransaction(() -> {
            eventRow("tx-test.own-inline-failed").save();
            throw failure;
        }));

        assertSame(failure, thrown);
        assertEquals(0L, rows("tx-test.own-inline-failed"));
    }

    @Test
    void workThatSavesAndThenThrowsUnderACallersTransactionRollsItsOwnTransactionBack() {
        var failure = new IllegalStateException("the work failed after saving");

        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> Tx.inOwnTransaction(() -> {
            eventRow("tx-test.own-hop-failed").save();
            throw failure;
        })));

        assertSame(failure, thrown);
        assertEquals(0L, rows("tx-test.own-hop-failed"));
    }

    private record Clocks(Clock callers, Clock works) {}

    @Test
    void theWorkDoesNotSeeTheCallersScopedValueBinding() {
        var unbound = AppClock.clock();
        var fixed = Clock.fixed(Instant.parse("2001-02-03T04:05:06Z"), ZoneOffset.UTC);

        var clocks = AppClock.callWith(fixed,
                () -> Tx.run(() -> new Clocks(AppClock.clock(), Tx.inOwnTransaction(AppClock::clock))));

        assertEquals(new Clocks(fixed, unbound), clocks);
    }

    /** The same read caught in the caller's own transaction dooms it (JF-1084). */
    @Test
    void aReadThatFailsInTheWorkLeavesTheCallersTransactionAbleToCommit() {
        var result = Tx.run(() -> {
            eventRow("tx-test.caller-after-failed-read").save();
            assertThrows(PersistenceException.class, () -> Tx.inOwnTransaction(
                    () -> JPA.em().createNativeQuery("SELECT * FROM tx_test_no_such_table").getResultList()));
            return "committed";
        });

        assertEquals("committed", result);
        assertEquals(1L, rows("tx-test.caller-after-failed-read"));
    }

    private record Flags(@Nullable Boolean duringTheAction, boolean keptAfterwards) {}

    @Test
    void anAfterCommitActionRunsWithTheInterruptFlagClearAndTheCommittingThreadHasItAgainAfterwards() {
        var during = new AtomicReference<Boolean>();
        var kept = new AtomicBoolean();
        try {
            Tx.run(() -> {
                eventRow("tx-test.interrupted-commit").save();
                Tx.afterCommit(() -> Thread.currentThread().interrupt());
                Tx.afterCommit(() -> during.set(Thread.currentThread().isInterrupted()));
            });
        } finally {
            kept.set(Thread.interrupted());
        }

        assertEquals(new Flags(false, true), new Flags(during.get(), kept.get()));
    }

    private record Completion(boolean committed, boolean interruptedDuring) {}

    @Test
    void anAfterCompletionActionOfARolledBackTransactionRunsWithTheInterruptFlagClearAndTheThreadHasItAgainAfterwards() {
        var completions = new ArrayList<Completion>();
        var kept = new AtomicBoolean();
        try {
            assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
                Tx.afterCompletion(_ -> Thread.currentThread().interrupt());
                Tx.afterCompletion(committed -> completions.add(
                        new Completion(committed, Thread.currentThread().isInterrupted())));
                throw new IllegalStateException("roll the transaction back");
            }));
        } finally {
            kept.set(Thread.interrupted());
        }

        assertEquals(List.of(new Completion(false, false)), completions);
        assertTrue(kept.get(), "the thread has its interrupt again");
    }

    @Test
    void actionsThatRunAtOnceForWantOfATransactionRunWithTheInterruptFlagClearAndTheThreadHasItAgainAfterwards() {
        assertFalse(JPA.isInsideTransaction(), "control: the test thread holds no transaction");
        var during = new ArrayList<Boolean>();
        var kept = new AtomicBoolean();
        Thread.currentThread().interrupt();
        try {
            Tx.afterCommit(() -> during.add(Thread.currentThread().isInterrupted()));
            Tx.afterCompletion(_ -> during.add(Thread.currentThread().isInterrupted()));
        } finally {
            kept.set(Thread.interrupted());
        }

        assertEquals(List.of(false, false), during);
        assertTrue(kept.get(), "the thread has its interrupt again");
    }

    private static void doomWithACaughtDatabaseError() {
        try {
            JPA.em().createNativeQuery("SELECT * FROM tx_test_no_such_table").getResultList();
            fail("control: the query must fail inside the database");
        } catch (PersistenceException _) {
            // Caught and carried on from, as the code the guard is for does.
        }
    }

    private static EventLog eventRow(String category) {
        var row = new EventLog();
        row.level = "INFO";
        row.category = category;
        row.message = "written in the block";
        row.timestamp = Instant.now();
        return row;
    }

    private static long rows(String category) {
        return Tx.run(() -> EventLog.count("category = ?1", category));
    }

    private static List<String> doomedLines(List<EventLogger.Captured> events) {
        return events.stream().filter(e -> Tx.CATEGORY.equals(e.category()))
                .map(e -> e.level() + " " + e.message()).toList();
    }

    // --- afterCommit: eviction ordering (JCLAW-1042) ---

    @Test
    void afterCommitRunsImmediatelyWhenThereIsNoTransactionToWaitFor() throws Exception {
        // The arm that can go quietly wrong. Tx.run joins an ambient transaction rather than
        // opening its own, so a caller cannot tell whether it has already committed; if this
        // arm registered a synchronization instead of running, the eviction would be dropped
        // outright rather than delayed — a permanently stale cache entry, not a briefly one.
        // Driven from a plain thread, which has no JPA context regardless of what the harness
        // holds, so the branch under test is the no-transaction one either way.
        var insideTx = new AtomicBoolean(true);
        var ran = new AtomicBoolean(false);
        var probe = new Thread(() -> {
            insideTx.set(JPA.isInsideTransaction());
            Tx.afterCommit(() -> ran.set(true));
        });
        probe.start();
        probe.join();
        assertFalse(insideTx.get(), "precondition: a plain thread has no ambient JPA transaction");
        assertTrue(ran.get(), "with no transaction to wait for, the action must run immediately");
    }

    @Test
    void afterCommitDefersUntilTheTransactionCommits() {
        // Fresh, thread-unbound EntityManager so the commit boundary is this test's to drive —
        // the same device ConfigServiceTest uses for scheduleRollbackEviction, and for the same
        // reason: driving the harness's own transaction from a test body would disturb it.
        var ran = new AtomicBoolean(false);
        EntityManager em = JPA.newEntityManager("default");
        try {
            em.getTransaction().begin();
            Tx.afterCommit(em.unwrap(Session.class), () -> ran.set(true));
            assertFalse(ran.get(), "the action must not run while the transaction is still open");
            em.getTransaction().commit();
        } finally {
            if (em.isOpen()) em.close();
        }
        assertTrue(ran.get(), "the action must run once the transaction commits");
    }

    @Test
    void afterCommitDoesNotRunOnRollback() {
        // A rolled-back write invalidated nothing, so evicting for it would discard a live
        // cache entry for no reason.
        var ran = new AtomicBoolean(false);
        EntityManager em = JPA.newEntityManager("default");
        try {
            em.getTransaction().begin();
            Tx.afterCommit(em.unwrap(Session.class), () -> ran.set(true));
            em.getTransaction().rollback();
        } finally {
            if (em.isOpen()) em.close();
        }
        assertFalse(ran.get(), "a rolled-back transaction must not fire the after-commit action");
    }

    // --- afterCompletion: either outcome (JF-225) ---

    @Test
    void afterCompletionReportsACommit() {
        var outcomes = new ArrayList<Boolean>();
        EntityManager em = JPA.newEntityManager("default");
        try {
            em.getTransaction().begin();
            Tx.afterCompletion(em.unwrap(Session.class), outcomes::add);
            assertEquals(List.of(), outcomes, "the action must not run while the transaction is still open");
            em.getTransaction().commit();
        } finally {
            if (em.isOpen()) em.close();
        }
        assertEquals(List.of(true), outcomes);
    }

    @Test
    void afterCompletionReportsARollback() {
        var outcomes = new ArrayList<Boolean>();
        EntityManager em = JPA.newEntityManager("default");
        try {
            em.getTransaction().begin();
            Tx.afterCompletion(em.unwrap(Session.class), outcomes::add);
            em.getTransaction().rollback();
        } finally {
            if (em.isOpen()) em.close();
        }
        assertEquals(List.of(false), outcomes);
    }

    @Test
    void afterCompletionOfATxRunThatThrowsReportsARollback() throws Exception {
        var outcomes = new CopyOnWriteArrayList<Boolean>();
        var probe = new Thread(() -> {
            try {
                Tx.run(() -> {
                    Tx.afterCompletion(outcomes::add);
                    throw new IllegalStateException("abandoned");
                });
            } catch (IllegalStateException _) {
                // The rollback under test.
            }
        });
        probe.start();
        probe.join();
        assertEquals(List.of(false), outcomes);
    }

    @Test
    void afterCompletionRunsAtOnceAsCommittedWhenThereIsNoTransactionToWaitFor() throws Exception {
        var outcomes = new CopyOnWriteArrayList<Boolean>();
        var probe = new Thread(() -> Tx.afterCompletion(outcomes::add));
        probe.start();
        probe.join();
        assertEquals(List.of(true), outcomes);
    }

    // --- JF-397: an after-commit action holds no pooled connection ---

    /**
     * Hibernate hands the connection back to the pool inside the JDBC commit, before it calls the synchronizations
     * {@link Tx#afterCommit} registers, so an action that waits on a lock cannot starve the pool for the lock's holder.
     * A release mode that kept the connection until the session closed would turn every such waiter into a held
     * connection.
     */
    @Test
    void anAfterCommitActionRunsOnceTheTransactionsConnectionIsBackInThePool() {
        var connectedBefore = new AtomicReference<Boolean>();
        var connectedDuring = new AtomicReference<Boolean>();
        EntityManager em = JPA.newEntityManager("default");
        try {
            em.getTransaction().begin();
            em.persist(eventLog("jf397-raw"));
            em.flush();
            var session = em.unwrap(Session.class);
            connectedBefore.set(physicallyConnected(session));
            Tx.afterCommit(session, () -> connectedDuring.set(physicallyConnected(session)));
            em.getTransaction().commit();
        } finally {
            if (em.isOpen()) em.close();
        }
        assertEquals(true, connectedBefore.get(), "precondition: the write holds a connection");
        assertEquals(false, connectedDuring.get(), "the after-commit action ran with the connection still checked out");
    }

    /**
     * As above, through {@link Tx#run} on a plain thread, which holds no transaction whatever the runner holds: Play's
     * {@code JPA.withTransaction}, as production commits.
     */
    @Test
    void anAfterCommitActionOfATxRunHoldsNoConnection() throws Exception {
        var connectedBefore = new AtomicReference<Boolean>();
        var connectedDuring = new AtomicReference<Boolean>();
        var failure = new AtomicReference<Throwable>();
        var probe = new Thread(() -> {
            try {
                Tx.run(() -> {
                    eventLog("jf397-tx-run").save();
                    JPA.em().flush();
                    var session = JPA.em().unwrap(Session.class);
                    connectedBefore.set(physicallyConnected(session));
                    Tx.afterCommit(() -> connectedDuring.set(physicallyConnected(session)));
                });
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        probe.start();
        probe.join();
        assertNull(failure.get());
        assertEquals(true, connectedBefore.get(), "precondition: the write holds a connection");
        assertEquals(false, connectedDuring.get(), "the after-commit action ran with the connection still checked out");
    }

    private static boolean physicallyConnected(Session session) {
        return session.unwrap(SharedSessionContractImplementor.class).getJdbcCoordinator().getLogicalConnection()
                .isPhysicallyConnected();
    }

    private static EventLog eventLog(String category) {
        var log = new EventLog();
        log.level = "INFO";
        log.category = category;
        log.message = "persisted";
        log.timestamp = Instant.now();
        return log;
    }

    @Test
    void runWrapsCheckedExceptionInRuntimeException() {
        // Checked Throwable path in Tx.run — anything that's
        // not a RuntimeException gets wrapped so callers only need one catch.
        // Explicit F.Function0 typing disambiguates from the Runnable overload
        // (Runnable.run cannot throw checked exceptions).
        F.Function0<Object> throwing = () -> { throw new Exception("checked"); };
        var thrown = assertThrows(RuntimeException.class, () -> Tx.run(throwing));
        assertNotNull(thrown.getCause());
        assertEquals("checked", thrown.getCause().getMessage());
    }

    // ---- JCLAW-1144: shutdown teardown must not reach the database ----

    /**
     * Tx.run warns when a shutdown component reaches the database, so teardown that depends
     * on the DB names itself instead of surfacing as an unexplained "JDBC begin transaction
     * failed". These cover the predicate rather than the wiring: driving the real path means
     * calling EventLogger.markShuttingDown(), a one-way process-global latch that would send
     * every later test class's logging file-only for the rest of the JVM.
     */
    @Test
    void tripwireFiresForShutdownThreadsDuringShutdown() {
        assertTrue(Tx.isShutdownTeardownThread(true, "shutdown-tailscale-funnel"));
        assertTrue(Tx.isShutdownTeardownThread(true, "shutdown-db-scheduler"));
    }

    @Test
    void tripwireStaysSilentBeforeShutdownStarts() {
        // The thread name alone must not trigger it — nothing is being torn down yet.
        assertFalse(Tx.isShutdownTeardownThread(false, "shutdown-tailscale-funnel"));
    }

    @Test
    void tripwireStaysSilentForOrdinaryThreadsDuringShutdown() {
        // Request and agent threads legitimately finish DB work while shutdown runs.
        assertFalse(Tx.isShutdownTeardownThread(true, "play-vthread-262"));
        assertFalse(Tx.isShutdownTeardownThread(true, "agent-tool-parallel"));
        assertFalse(Tx.isShutdownTeardownThread(true, ""));
        assertFalse(Tx.isShutdownTeardownThread(true, null));
    }
}
