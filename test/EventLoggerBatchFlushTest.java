import models.Config;
import models.EventLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.EventLogger;
import services.Tx;

/**
 * The batch flush {@link EventLogger#record} trips at its batch size, on a thread holding a transaction: a plain unit
 * test, unlike the transactional {@code EventLoggerTest}, so the caller's transaction is one this test opens and ends.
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
            for (var i = 0; i < 25; i++) EventLogger.info(category, "event " + i);
            return EventLog.count("category = ?1", category);
        });

        assertEquals(0L, seenInside, "the batch was written in the caller's transaction");
        assertEquals("kept", Tx.run(() -> {
            var config = Config.findByKey(callersKey);
            return config == null ? null : config.value;
        }));
        assertEquals(0L, saved(category), "the batch waits for a flush outside a transaction");
        EventLogger.flush();
        assertEquals(25L, saved(category));
    }

    private static long saved(String category) {
        return Tx.run(() -> EventLog.count("category = ?1", category));
    }
}
