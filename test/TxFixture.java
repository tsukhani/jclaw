import services.Tx;

import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Commits seed rows before anything else reads them. A test body runs inside a transaction that
 * commits only when the test returns, and {@link Tx#run} joins it, so a row saved inline is
 * invisible to the in-process HTTP handler, to other threads and to after-commit hooks. A fresh
 * thread has no ambient transaction, so {@code Tx.run} opens one there and commits it.
 *
 * <p>A platform thread, not a virtual one (JCLAW-688): under suite load the virtual-thread carrier
 * pool starves (JDK-8373224) and the commit lands after the caller's deadline.
 */
public final class TxFixture {

    private TxFixture() {}

    /**
     * Runs {@code block} in a transaction of its own, committed before this returns, and returns
     * its result. A failure rolls that transaction back and is rethrown as a
     * {@link RuntimeException} whose cause is what {@link Tx#run} threw: the block's own exception
     * when it is unchecked.
     *
     * <p>A {@link Callable}, not a {@code Supplier}: overloads taking both make every lambda call
     * ambiguous, and a {@code Callable} also takes a block that throws a checked exception.
     */
    public static <T> T commitInFreshTx(Callable<T> block) {
        var result = new AtomicReference<T>();
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofPlatform().start(() -> {
            try {
                result.set(Tx.run(block::call));
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
        if (failure.get() != null) throw new RuntimeException(failure.get());
        return result.get();
    }

    /** {@link #commitInFreshTx(Callable)} for a block with no result. */
    public static void commitInFreshTx(Runnable block) {
        commitInFreshTx(() -> {
            block.run();
            return null;
        });
    }
}
