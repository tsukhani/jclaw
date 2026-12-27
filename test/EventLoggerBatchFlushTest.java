import models.Config;
import models.EventLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.EventLogger;
import services.Tx;

import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * {@link EventLogger}'s batch: the flush {@link EventLogger#record} trips at its batch size runs at once on a thread
 * holding no transaction and, on one holding a transaction, waits for one outside it, and a {@link EventLogger#flush}
 * called inside a transaction commits in a transaction of its own,
 * which the caller's rollback cannot undo nor a failed save doom. A plain unit test, unlike the transactional
 * {@code EventLoggerTest}, so the caller's transaction is one this test opens and ends.
 */
class EventLoggerBatchFlushTest extends UnitTest {

    @BeforeEach
    void setUp() {
        EventLogger.clear();
    }

    @AfterEach
    void tearDown() {
        EventLogger.clear();
    }

    @Test
    void aFullBatchRecordedInsideATransactionWaitsForAFlushOutsideIt() {
        var category = "batch-in-tx-" + System.nanoTime();
        var callersKey = "jf1084.event-batch." + System.nanoTime();

        var seenInside = Tx.run(() -> {
            ConfigService.set(callersKey, "kept");
            IntStream.range(0, 25).forEach(i -> EventLogger.info(category, "event " + i));
            return EventLog.count("category = ?1", category);
        });

        assertEquals(0L, seenInside, "the batch was flushed inline on a thread holding a transaction");
        assertEquals("kept", Tx.run(() -> {
            var config = Config.findByKey(callersKey);
            return config == null ? null : config.value;
        }));
        assertEquals(0L, saved(category), "the batch waits for a flush outside a transaction");
        EventLogger.flush();
        assertEquals(25L, saved(category));
    }

    @Test
    void aThreadWithNoTransactionSavesAFullBatchAsItsTwentiethEventIsRecorded() {
        // The queue is process-global: an event another thread logs inside the window trips the batch one event early,
        // so a window that saw one is retried rather than judged.
        var category = Stream.generate(() -> "batch-no-tx-" + System.nanoTime())
                .limit(5)
                .filter(EventLoggerBatchFlushTest::recordedTwentyAlone)
                .findFirst()
                .orElseGet(() -> fail("another thread logged inside each of five 20-event windows"));

        assertEquals(20L, saved(category));
    }

    @Test
    void eventsFlushedInsideATransactionSurviveThatTransactionRollingBack() {
        var category = "flush-rollback-" + System.nanoTime();

        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            IntStream.range(0, 3).forEach(i -> EventLogger.info(category, "event " + i));
            EventLogger.flush();
            throw new IllegalStateException("the caller fails after its flush");
        }));

        assertEquals("the caller fails after its flush", thrown.getMessage());
        assertEquals(3L, saved(category));
    }

    @Test
    void aFailedSaveInTheBatchLeavesTheCallersWriteCommitted() {
        var batchmate = "flush-failed-save-" + System.nanoTime();
        var callersKey = "jf1115.event-flush." + System.nanoTime();

        Tx.run(() -> {
            ConfigService.set(callersKey, "kept");
            EventLogger.info(batchmate, "saved before the bad event fails");
            // event_log.category is 50 characters wide, so this save fails.
            EventLogger.warn("c".repeat(51), "an event whose save fails");
            EventLogger.flush();
        });

        assertEquals("kept", Tx.run(() -> {
            var config = Config.findByKey(callersKey);
            return config == null ? null : config.value;
        }));
        assertEquals(0L, saved(batchmate), "the batch rolls back as one");
    }

    /** Records 20 events under {@code category} from an empty queue; true when no other thread logged meanwhile. */
    private static boolean recordedTwentyAlone(String category) {
        return EventLogger.captureMatchingForTest(e -> !category.equals(e.category()), _ -> {
            EventLogger.clear();
            IntStream.range(0, 20).forEach(i -> EventLogger.info(category, "event " + i));
        }).isEmpty();
    }

    private static long saved(String category) {
        return Tx.run(() -> EventLog.count("category = ?1", category));
    }
}
