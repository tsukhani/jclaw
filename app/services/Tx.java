package services;

import io.opentelemetry.context.Context;
import jakarta.persistence.RollbackException;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import org.hibernate.Session;
import org.jspecify.annotations.Nullable;
import play.Logger;
import play.db.jpa.JPA;
import play.libs.F;
import utils.VirtualThreads;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Transaction helper for running JPA operations from any thread context.
 * If already inside a JPA transaction (request thread, @OnApplicationStart job),
 * runs the block directly to avoid orphaning the existing EntityManager.
 * Otherwise, delegates to JPA.withTransaction to create a new one.
 */
public final class Tx {

    /** ShutdownJob names each teardown virtual thread {@code shutdown-<component>}. */
    private static final String SHUTDOWN_THREAD_PREFIX = "shutdown-";

    public static final String CATEGORY = "transaction";

    private Tx() {}

    /**
     * JCLAW-1144: name any shutdown component that reaches the database.
     *
     * <p>Teardown must not depend on the DB, and static analysis cannot check that on its
     * own: the access is usually transitive and can sit inside a third-party frame that
     * ArchUnit never imports. Every application transaction passes through here, so this is
     * the one place that sees all of it, whatever the route.
     *
     * <p>The thread name carries the component identity, so a hit names the culprit
     * directly. It reports only what actually executes — a warm config cache means no
     * transaction and no warning — so treat a quiet shutdown as weak evidence, not proof.
     */
    public static boolean isShutdownTeardownThread(boolean shuttingDown, String threadName) {
        return shuttingDown && threadName != null && threadName.startsWith(SHUTDOWN_THREAD_PREFIX);
    }

    private static void warnIfTeardownTouchesDb() {
        var name = Thread.currentThread().getName();
        // play.Logger, not EventLogger: EventLogger's own flush path can reach a transaction,
        // and a warning that re-enters Tx.run would recurse.
        if (isShutdownTeardownThread(EventLogger.isShuttingDown(), name)) {
            Logger.warn("Shutdown teardown reached the database from %s — "
                    + "teardown must not depend on the DB (JCLAW-1143)", name);
        }
    }

    /**
     * Run a block that returns a value, ensuring a JPA transaction is active.
     *
     * <p>{@code T} is explicitly allowed to be nullable: a lookup block that returns
     * null for "no such row" is the common case, and an unbounded {@code <T>} under
     * {@code @NullMarked} would launder that null into a non-null-typed variable at
     * every call site (JCLAW-1160).
     *
     * @throws RollbackException with {@link DoomedTransaction#MESSAGE}, once the transaction this call opened is rolled
     *         back, when an error the block caught doomed it after it saved or tried to save something; a call that
     *         joined its caller's transaction leaves that to the transaction's owner
     */
    @SuppressWarnings("java:S112") // Generic RuntimeException is the correct wrapper for the type-erased Throwable from F.Function0
    public static <T extends @Nullable Object> T run(F.Function0<T> block) {
        warnIfTeardownTouchesDb();
        if (JPA.isInsideTransaction()) {
            try {
                return block.apply();
            } catch (Throwable t) {
                if (t instanceof RuntimeException re) throw re;
                throw new RuntimeException(t);
            }
        }
        var doomed = new AtomicReference<RollbackException>();
        try {
            return JPA.withTransaction("default", false, () -> {
                WriteMark.clear();
                T result = block.apply();
                if (DoomedTransaction.onThisThread()) {
                    // What JPA's own commit() throws for a doomed transaction: the fork rolls it back without one.
                    var e = new RollbackException(DoomedTransaction.MESSAGE);
                    doomed.set(e);
                    throw e;
                }
                return result;
            });
        } catch (Throwable t) {
            // After the rollback, so a flush this triggers cannot join the doomed transaction; only by the call that
            // threw it, so an outer Tx.run it passes through does not log it again.
            if (t == doomed.get()) EventLogger.error(CATEGORY, null, null, DoomedTransaction.MESSAGE, t);
            if (t instanceof RuntimeException re) throw re;
            throw new RuntimeException(t);
        }
    }

    /**
     * Run a void block, ensuring a JPA transaction is active.
     */
    public static void run(Runnable block) {
        run(() -> {
            block.run();
            return null;
        });
    }

    /**
     * {@code work}'s value, its reads and writes in a transaction of their own, so a caller's rollback cannot undo them
     * nor a failed read doom it, and other threads see them at once. On a thread holding a transaction, {@code work}
     * runs on a virtual thread that gets the caller's OTel context and nothing else of the caller's: no transaction, no
     * {@code InheritableThreadLocal} value, no {@code ScopedValue} binding such as {@link utils.AppClock}'s. The caller
     * waits for it untimed, even when interrupted, so writes keep the order the caller's lock gives them; {@code work}
     * must take no lock, and need no row, that a caller waiting here could be holding. What it throws is thrown here, an
     * {@link Error} as the cause of a {@link RuntimeException}, since {@code run} wraps one.
     */
    public static <T extends @Nullable Object> T inOwnTransaction(Supplier<T> work) {
        if (!JPA.isInsideTransaction()) return run(work::get);
        var task = new FutureTask<T>(() -> run(work::get));
        VirtualThreads.startUnbound("own-transaction", Context.current().wrap(task));
        awaitUninterruptibly(task);
        if (task.state() == Future.State.SUCCESS) return task.resultNow();
        var cause = task.exceptionNow();
        if (cause instanceof RuntimeException re) throw re;
        if (cause instanceof Error error) throw error;
        throw new IllegalStateException(cause);
    }

    /** Waits for {@code task} to end, through interrupts, and then restores the interrupt flag a wait cleared. */
    @SuppressWarnings("java:S2142") // re-asserted after the loop; set inside it, each get() would throw at once
    private static void awaitUninterruptibly(Future<?> task) {
        boolean interrupted = false;
        while (!task.isDone()) {
            try {
                task.get();
            } catch (InterruptedException _) {
                interrupted = true;
            } catch (ExecutionException _) {
                // The task has ended; its caller reads the cause.
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    /** {@link #inOwnTransaction(Supplier)} for work that returns nothing. */
    public static void inOwnTransaction(Runnable work) {
        inOwnTransaction(() -> {
            work.run();
            return null;
        });
    }

    /**
     * Run {@code action} once the ambient transaction commits, or immediately when there is
     * no transaction to wait for. For cache and index evictions (JCLAW-1042): an eviction
     * ordered ahead of the commit lets a racing read re-populate the entry from the row the
     * commit has not replaced yet, so the stale value survives the commit for the cache's
     * whole TTL — and for a password hash or a revoked tool grant, "stale" means "still
     * works".
     *
     * <p>The no-transaction arm is load-bearing rather than a convenience. {@link #run} joins
     * an ambient transaction instead of opening its own, so a caller cannot tell from its own
     * code whether it has committed; registering a synchronization with no transaction present
     * would silently drop the eviction and turn a stale entry into a permanent one.
     *
     * <p>Fires only on {@link Status#STATUS_COMMITTED} — a rolled-back write invalidated
     * nothing, so evicting for it would discard a live entry for no reason.
     *
     * <p>The action runs with the transaction's connection already back in the pool: Hibernate
     * releases it inside the JDBC commit, before it calls the synchronization (JF-397, pinned in
     * {@code TxTest}). So an action that waits on a lock holds no connection the lock's holder
     * may need.
     *
     * <p>It runs with the thread's interrupt flag clear, which is set again once it ends: an
     * interrupt an earlier action kept would otherwise close the channel of every file write
     * this one makes.
     */
    public static void afterCommit(Runnable action) {
        if (!JPA.isInsideTransaction()) {
            withInterruptClear(action);
            return;
        }
        afterCommit(JPA.em().unwrap(Session.class), action);
    }

    /**
     * Session-taking overload so a test can drive the commit/rollback boundary explicitly
     * against a fresh EntityManager, rather than depending on when the harness's ambient
     * transaction ends. Public for the same reason
     * {@code ConfigService.scheduleRollbackEviction} is: Play compiles {@code test/} into the
     * default package, which cannot see package-private members.
     */
    public static void afterCommit(Session session, Runnable action) {
        afterCompletion(session, committed -> {
            if (Boolean.TRUE.equals(committed)) action.run();
        });
    }

    /**
     * Run {@code action} once the ambient transaction ends, with whether it committed, or at once, as committed, when
     * there is no transaction to wait for. Unlike {@link #afterCommit}, a rollback runs it too, for state that must not
     * outlive the transaction whichever way it ends. It runs as {@link #afterCommit}'s action does, with the
     * transaction's connection back in the pool and the interrupt flag clear, but still inside its completion: a write
     * it makes needs a thread of its own.
     */
    public static void afterCompletion(Consumer<Boolean> action) {
        if (!JPA.isInsideTransaction()) {
            withInterruptClear(() -> action.accept(true));
            return;
        }
        afterCompletion(JPA.em().unwrap(Session.class), action);
    }

    /** {@link #afterCompletion(Consumer)} on {@code session}'s transaction, for a test that drives its boundary. */
    public static void afterCompletion(Session session, Consumer<Boolean> action) {
        session.getTransaction().registerSynchronization(new Synchronization() {
            @Override
            public void beforeCompletion() {
                // no-op: the action learns the outcome after completion
            }

            @Override
            public void afterCompletion(int status) {
                withInterruptClear(() -> action.accept(status == Status.STATUS_COMMITTED));
            }
        });
    }

    private static void withInterruptClear(Runnable action) {
        var interrupted = Thread.interrupted();
        try {
            action.run();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
