import org.awaitility.Awaitility;
import org.awaitility.core.ConditionFactory;
import services.ConversationQueue;
import services.ConversationTurnStream;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The waits test classes share, so a wait for a condition is one Awaitility call rather than a poll loop of its own. */
public final class AwaitFixture {

    private AwaitFixture() {}

    /**
     * An Awaitility wait that checks its condition at once, then every 10 ms, on the calling thread, for at most 30 s.
     * The calling thread, so a condition reads that thread's transaction, {@code ScopedValue}s and {@code ThreadLocal}s;
     * 10 ms, because Awaitility's default first check after 100 ms would slow a class whose loops slept 10 to 50 ms.
     * It leaves other threads' uncaught exceptions alone: Awaitility's default handler is JVM-wide, so a thread that
     * dies by design, or one an earlier class in the same test JVM left behind, would fail whichever wait was running.
     */
    public static ConditionFactory await() {
        return Awaitility.await()
                .dontCatchUncaughtExceptions()
                .pollInSameThread()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(30));
    }

    /** Waits until no turn holds conversation {@code conversationId}. */
    public static void awaitIdle(long conversationId) {
        await().untilAsserted(() -> assertFalse(ConversationQueue.isBusy(conversationId),
                "the conversation's turn never ended"));
    }

    /** {@link #awaitIdle}, and until the turn's stream to the conversation's watchers has closed, which comes after. */
    public static void awaitTurnEnded(long conversationId) {
        await().untilAsserted(() -> {
            assertFalse(ConversationQueue.isBusy(conversationId), "the conversation's turn never ended");
            assertNull(ConversationTurnStream.current(conversationId), "the ended turn's stream never closed");
        });
    }
}
