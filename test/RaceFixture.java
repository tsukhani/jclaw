import play.db.jpa.JPA;
import services.Tx;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Forces two writers of one unique key to interleave: one holds its insert uncommitted on a thread of its own, the other
 * starts, and the holder is released once the other's insert is running into it.
 */
public final class RaceFixture {

    private RaceFixture() {}

    /** {@code block}'s outcome, run on a platform thread of its own as a second delivery or request would be. */
    public static <T> CompletableFuture<T> fork(Supplier<T> block) {
        var result = new CompletableFuture<T>();
        Thread.ofPlatform().start(() -> {
            try {
                result.complete(block.get());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        return result;
    }

    /** Waits for {@code latch}, failing after 10 s. */
    public static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Waits until a database session is running an insert into {@code table}. H2 holds an insert of a unique key that
     * another transaction has inserted and not committed until that one ends, without naming it in BLOCKER_ID.
     */
    public static void awaitInsertRunningInto(String table) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (((Number) Tx.run(() -> JPA.em().createNativeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS"
                + " WHERE SESSION_STATE = 'RUNNING' AND LOWER(EXECUTING_STATEMENT) LIKE ?1")
                .setParameter(1, "insert into " + table + " %").getSingleResult())).longValue() == 0) {
            assertTrue(System.nanoTime() < deadline, "no insert into " + table + " started");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }
}
