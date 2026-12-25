import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.JvmStats;
import utils.JvmStats.PoolFigures;
import utils.JvmStats.PoolReading;
import utils.ProcessRss;

import java.util.List;

/**
 * JVM runtime figures behind the Maintenance panel.
 *
 * <p>Absolute values are unassertable — heap and RSS move between any two statements —
 * so what is pinned here are the invariants a caller relies on: the three memory figures
 * are distinct rather than one number copied three times, absent readings stay absent
 * instead of being rendered as a real 0, and the RSS cache actually caches.
 */
class JvmStatsTest extends UnitTest {

    @Test
    void readsTheHeapAsAConsistentTriple() {
        var s = JvmStats.snapshot();
        assertTrue(s.heapUsed() > 0, "a running JVM has a non-empty heap");
        assertTrue(s.heapCommitted() >= s.heapUsed(),
                "committed must cover used: used=%d committed=%d"
                        .formatted(s.heapUsed(), s.heapCommitted()));
        // heapMax is -1 when undefined, which is a legitimate reading, not a failure.
        assertTrue(s.heapMax() == -1 || s.heapMax() >= s.heapCommitted(),
                "max must cover committed when defined: committed=%d max=%d"
                        .formatted(s.heapCommitted(), s.heapMax()));
    }

    /**
     * The whole point of reporting non-heap separately. Metaspace and the code cache are
     * invisible to every heap figure, so a panel showing only the heap under-reports what
     * the JVM holds — this asserts the second figure is genuinely its own reading.
     */
    @Test
    void reportsNonHeapSeparatelyFromTheHeap() {
        var s = JvmStats.snapshot();
        assertTrue(s.nonHeapUsed() > 0, "classes are loaded, so non-heap is in use");
        assertNotEquals(s.heapUsed(), s.nonHeapUsed(),
                "non-heap must be its own reading, not the heap figure repeated");
    }

    private static final long MB = 1024L * 1024;

    /**
     * The pools as HotSpot names them, at a serving instance's sizes: {@code Metaspace}'s
     * 64 MB already holds the 11 MB that {@code Compressed Class Space} reports again.
     */
    private static List<PoolReading> hotspotPools(long metaspaceMax) {
        return List.of(
                new PoolReading("ZGC Young Generation", false, 300 * MB, 400 * MB, -1),
                new PoolReading("CodeHeap 'non-nmethods'", true, 3 * MB, 4 * MB, 6 * MB),
                new PoolReading("Metaspace", true, 64 * MB, 66 * MB, metaspaceMax),
                new PoolReading("CodeHeap 'profiled nmethods'", true, 29 * MB, 30 * MB, 117 * MB),
                new PoolReading("Compressed Class Space", true, 11 * MB, 12 * MB, 1024 * MB),
                new PoolReading("CodeHeap 'non-profiled nmethods'", true, 13 * MB, 14 * MB, 117 * MB));
    }

    @Test
    void nonHeapCountsClassSpaceOnceAndLeavesTheHeapPoolsOut() {
        var f = JvmStats.poolFigures(hotspotPools(-1));
        assertEquals((64 + 3 + 29 + 13) * MB, f.nonHeapUsed());
        assertEquals((66 + 4 + 30 + 14) * MB, f.nonHeapCommitted());
    }

    @Test
    void metaspaceIsTheMetaspacePoolWithItsClassSpaceInside() {
        var f = JvmStats.poolFigures(hotspotPools(-1));
        assertEquals(64 * MB, f.metaspaceUsed());
        assertEquals(66 * MB, f.metaspaceCommitted());
    }

    @Test
    void reportsNoMetaspaceCapWhenThePoolIsUnbounded() {
        assertEquals(-1, JvmStats.poolFigures(hotspotPools(-1)).metaspaceMax());
    }

    @Test
    void reportsTheMetaspaceCapWhenOneIsSet() {
        assertEquals(512 * MB, JvmStats.poolFigures(hotspotPools(512 * MB)).metaspaceMax());
    }

    /** A JVM other than HotSpot names its pools differently; metaspace is then absent, not 0. */
    @Test
    void leavesMetaspaceAbsentOnAJvmWithoutAMetaspacePool() {
        var f = JvmStats.poolFigures(List.of(
                new PoolReading("class storage", true, 40 * MB, 42 * MB, -1),
                new PoolReading("JIT code cache", true, 20 * MB, 21 * MB, -1)));
        assertEquals(new PoolFigures(60 * MB, 63 * MB, -1, -1, -1), f);
    }

    @Test
    void readsNothingFromNoPools() {
        assertEquals(new PoolFigures(0, 0, -1, -1, -1), JvmStats.poolFigures(List.of()));
    }

    @Test
    void snapshotReadsMetaspaceAsTheClassMetadataPartOfNonHeap() {
        var s = JvmStats.snapshot();
        assertTrue(s.metaspaceUsed() > 0, "classes are loaded, so metaspace is in use");
        assertTrue(s.metaspaceUsed() < s.nonHeapUsed(),
                "non-heap also holds the code cache: metaspace=%d nonHeap=%d"
                        .formatted(s.metaspaceUsed(), s.nonHeapUsed()));
        assertTrue(s.metaspaceCommitted() >= s.metaspaceUsed(),
                "committed must cover used: used=%d committed=%d"
                        .formatted(s.metaspaceUsed(), s.metaspaceCommitted()));
    }

    @Test
    void countsPlatformThreadsAndTheirPeak() {
        var s = JvmStats.snapshot();
        assertTrue(s.platformThreads() > 0);
        assertTrue(s.peakPlatformThreads() >= s.platformThreads(),
                "peak cannot be below the current count");
    }

    /**
     * The bound that makes process memory drawable as a proportion. Absent stays absent:
     * a bar against a guessed machine size would be a confident lie.
     */
    @Test
    void reportsMachineMemoryAsTheBoundForProcessMemory() {
        var s = JvmStats.snapshot();
        var machine = s.machineMemoryBytes();
        if (machine != null) {
            assertTrue(machine > 0, "a reported machine size is never zero");
            if (s.rssBytes() != null) {
                assertTrue(s.rssBytes() <= machine,
                        "a process cannot be resident in more memory than the machine has: "
                                + s.rssBytes() + " > " + machine);
            }
        }
    }

    @Test
    void reportsTheRunningJdk() {
        var s = JvmStats.snapshot();
        var v = Runtime.version();
        // Always three parts: a GA build's java.version reads "25", which would sit oddly beside "25.0.2".
        assertEquals(v.feature() + "." + v.interim() + "." + v.update(), s.javaVersion());
        assertEquals(System.getProperty("java.vendor"), s.javaVendor());
        assertEquals(System.getProperty("java.vendor.version"), s.javaVendorVersion());
    }

    @Test
    void reportsUptimeAndProcessorCount() {
        var s = JvmStats.snapshot();
        assertTrue(s.uptimeMs() > 0, "the JVM running this test has been up for a while");
        assertEquals(Runtime.getRuntime().availableProcessors(), s.availableProcessors());
    }

    /**
     * Unavailable readings are null, never a number. A CPU share of 0.0 means "idle" and
     * a -1 sentinel rendered raw would show as -100% — both are lies the panel would
     * display with a straight face, so the absent case has to stay absent.
     */
    @Test
    void leavesAnUnavailableCpuShareAbsentRatherThanZero() {
        var cpu = JvmStats.snapshot().processCpuLoad();
        if (cpu != null) {
            assertTrue(cpu >= 0.0 && cpu <= 1.0, "a share must be a fraction, got " + cpu);
        }
    }

    /**
     * The overshoot the snapshot assertion above can only catch by luck. Two
     * {@code getProcessCpuLoad()} samples taken close together underflow the bean's
     * wall-time denominator; 2040.57 is a reading actually measured that way (JCLAW-1180).
     */
    @Test
    void clampsACpuShareThatOvershootsItsDocumentedCeiling() {
        assertEquals(1.0, JvmStats.cpuShare(2040.5714285714287));
        assertEquals(1.0, JvmStats.cpuShare(1.0000001));
        assertEquals(0.5, JvmStats.cpuShare(0.5), "a reading inside the range is passed through");
        assertEquals(0.0, JvmStats.cpuShare(0.0), "an idle process is 0, not absent");
    }

    /** The negative sentinel stays absent — a -1 rendered raw would show as -100%. */
    @Test
    void mapsTheUnavailableSentinelToNullRatherThanANumber() {
        assertNull(JvmStats.cpuShare(-1.0));
    }

    /** GC counters are cumulative; the panel derives a rate from successive samples. */
    @Test
    void accumulatesGcCountersAcrossCollectors() {
        var s = JvmStats.snapshot();
        assertTrue(s.gcCount() >= 0, "counts are summed only when positive, so never negative");
        assertTrue(s.gcTimeMs() >= 0);
    }

    /**
     * The cache is the reason RSS is safe to poll: on macOS each miss spawns {@code ps}.
     * Two calls in a row must therefore hit, and the value must survive invalidation
     * (i.e. re-reading gives an answer of the same availability, not a null on retry).
     */
    @Test
    void cachesTheRssReadingBetweenCalls() {
        ProcessRss.invalidateForTest();
        var first = ProcessRss.bytes();
        assertSame(first, ProcessRss.bytes(), "a second call inside the TTL must not re-read");

        ProcessRss.invalidateForTest();
        var afterInvalidate = ProcessRss.bytes();
        // Availability is a property of the platform, so it cannot flip between reads.
        assertEquals(first == null, afterInvalidate == null,
                "RSS availability must not vary run to run on one platform");
        if (first != null) assertTrue(first > 0, "a resident set is never zero bytes");
    }
}
