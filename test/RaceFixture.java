import org.hibernate.Session;
import play.db.jpa.JPA;
import services.Tx;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Forces two writers to interleave: one holds its transaction open, the other starts, and the holder goes on once the
 * other runs into it, an insert into a unique key the holder inserted or a write waiting on a row the holder locked.
 */
public final class RaceFixture {

    private static final Duration TEN_SECONDS = Duration.ofSeconds(10);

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

    /**
     * {@code other}'s outcome, when {@code save} is written but not committed as {@code other} runs: the commit comes once
     * {@code other} waits on a row {@code save} wrote.
     */
    public static <T> T whileSaving(Runnable save, Supplier<T> other) {
        // Apart, so that it commits for a test class that holds a transaction of its own as well.
        return SeparateTx.run(() -> {
            save.run();
            JPA.em().flush();
            var running = fork(other);
            awaitASessionWaitingOnThisTransaction();
            return running;
        }).orTimeout(TEN_SECONDS.toSeconds(), TimeUnit.SECONDS).join();
    }

    /**
     * {@code other}'s outcome, run to its end while {@code save} stays uncommitted: a row {@code save} wrote is waited for
     * until the database gives up, 2 s on.
     */
    public static <T> T whileHolding(Runnable save, Supplier<T> other) {
        return SeparateTx.run(() -> {
            save.run();
            JPA.em().flush();
            return fork(other).orTimeout(TEN_SECONDS.toSeconds(), TimeUnit.SECONDS).join();
        });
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
     * Waits until another session waits on a row the caller's transaction holds, failing after 10 s. H2 gives up such a
     * wait after 2 s, so the caller ends its transaction soon after this returns.
     */
    public static void awaitASessionWaitingOnThisTransaction() {
        // Over the connection itself: a query would flush first, and the caller may be inside a flush.
        JPA.em().unwrap(Session.class).doWork(connection -> {
            try (var waiting = connection.prepareStatement(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID = SESSION_ID()")) {
                // Every 5 ms, not the fixture's 10: the session waits within a few ms, and a race class waits here often.
                AwaitFixture.await().atMost(TEN_SECONDS).pollInterval(Duration.ofMillis(5)).untilAsserted(() -> {
                    try (var result = waiting.executeQuery()) {
                        result.next();
                        assertNotEquals(0, result.getInt(1), "no session waited on a row this transaction holds");
                    }
                });
            }
        });
    }

    /**
     * Waits until a database session is running an insert into {@code table}. H2 holds an insert of a unique key that
     * another transaction has inserted and not committed until that one ends, without naming it in BLOCKER_ID.
     */
    public static void awaitInsertRunningInto(String table) {
        AwaitFixture.await().atMost(TEN_SECONDS).untilAsserted(() -> assertNotEquals(0L,
                ((Number) Tx.run(() -> JPA.em().createNativeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS"
                        + " WHERE SESSION_STATE = 'RUNNING' AND LOWER(EXECUTING_STATEMENT) LIKE ?1")
                        .setParameter(1, "insert into " + table + " %").getSingleResult())).longValue(),
                "no insert into " + table + " started"));
    }
}
