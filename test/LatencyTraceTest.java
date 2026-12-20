import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.LatencyStats;
import utils.LatencyTrace;

class LatencyTraceTest extends UnitTest {

    @Test
    void doubleEndEmitsEachSegmentOnce() {
        // JCLAW-822: end() is fired from racing terminal callbacks, so its
        // single-shot guard must be an atomic CAS — a second end() must be a
        // no-op, not a second emit. Use a UNIQUE channel so this assertion is
        // isolated from the samples other tests leave in the JVM-global
        // LatencyStats singleton.
        var channel = "lt-double-end-" + System.nanoTime();
        var trace = LatencyTrace.forTurn(channel, null);
        // PROLOGUE_DONE is required for end() to emit (early-exit traces skip).
        trace.mark(LatencyTrace.PROLOGUE_DONE);
        // JCLAW-882: the call counter emits from end() too, so it has to be
        // covered by the same guard — a double emit would double the NFR's
        // per-turn call distribution.
        try (var _ = LatencyTrace.bind(trace)) {
            LatencyTrace.countLlmCall();
        }

        trace.end();
        trace.end(); // must be a no-op

        var channelStats = LatencyStats.snapshot().getAsJsonObject(channel);
        assertEquals(1L, channelStats.getAsJsonObject("total").get("count").getAsLong(),
                "a second end() must not re-emit the segments");
        assertEquals(1L, channelStats.getAsJsonObject("llm_call_count").get("count").getAsLong(),
                "a second end() must not re-emit the LLM call count either");
    }

    @Test
    void aPersistUnderAMillisecondIsNotEmitted() {
        var segments = segmentsOfATurnThatPersistedFor(0);

        assertEquals(1L, segments.getAsJsonObject("total").get("count").getAsLong(),
                "test precondition: the turn's trace was emitted");
        assertNull(segments.get("persist"));
    }

    @Test
    void aPersistOfAMillisecondIsEmittedOnceAtThatTime() {
        var persist = segmentsOfATurnThatPersistedFor(1).getAsJsonObject("persist");

        assertNotNull(persist, "a persist of 1 ms is emitted");
        assertEquals(1L, persist.get("count").getAsLong());
        assertEquals(1L, persist.get("sum_ms").getAsLong());
    }

    private static JsonObject segmentsOfATurnThatPersistedFor(long elapsedMs) {
        var channel = "lt-persist-" + elapsedMs + "-" + System.nanoTime();
        var trace = LatencyTrace.forTurn(channel, null);
        trace.mark(LatencyTrace.PROLOGUE_DONE);
        trace.recordPersist(elapsedMs);
        trace.end();
        return LatencyStats.snapshot().getAsJsonObject(channel);
    }
}
