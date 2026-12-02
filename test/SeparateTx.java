import play.libs.F;
import services.Tx;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs a block in a transaction of its own, committed before this returns, for a test class that holds one of its
 * own: a {@link TransactionalUnitTest}, or a class that opens one in its setup. There {@link Tx#run} joins the class's
 * transaction, so a row it saves reaches no other thread before the class commits, and a row it reads comes from the
 * class's persistence context. A test whose thread holds no transaction calls {@code Tx.run} itself.
 *
 * <p>A platform thread, not a virtual one (JCLAW-688): under suite load the virtual-thread carrier pool starves
 * (JDK-8373224) and the commit lands after the caller's deadline.
 */
public final class SeparateTx {

    private static final Duration LIMIT = Duration.ofSeconds(60);

    private SeparateTx() {}

    /**
     * {@code block}'s result, its transaction committed. What the block throws is rethrown as {@link Tx#run} throws
     * it, and a block still running after 60 s fails the caller.
     */
    public static <T> T run(F.Function0<T> block) {
        var result = new AtomicReference<T>();
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofPlatform().start(() -> {
            try {
                result.set(Tx.run(block));
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        try {
            if (!thread.join(LIMIT)) throw new AssertionError("the separate transaction did not end within " + LIMIT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for a separate transaction", e);
        }
        switch (failure.get()) {
            case null -> { }
            case RuntimeException e -> throw e;
            case Error e -> throw e;
            default -> throw new IllegalStateException(failure.get());
        }
        return result.get();
    }

    /** {@link #run(F.Function0)} for a block with no result. */
    public static void run(Runnable block) {
        run(() -> {
            block.run();
            return null;
        });
    }
}
