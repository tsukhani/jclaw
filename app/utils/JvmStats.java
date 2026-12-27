package utils;

import com.sun.management.OperatingSystemMXBean;
import org.jspecify.annotations.Nullable;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryType;
import java.util.List;

/**
 * Point-in-time JVM runtime state for the Settings → Performance panel (JCLAW-1057).
 *
 * <p>Memory is reported as three separate figures because collapsing them is how a
 * healthy JVM gets read as a sick one: the heap is what the JVM allocates inside its
 * own arena, non-heap is metaspace and the JIT's code cache (invisible to every heap
 * figure), and {@link #rssBytes} is what the OS actually charges the process. Direct
 * buffers are in neither of the first two, since no memory pool holds them: a 64 MB
 * {@code allocateDirect} moved non-heap by about 110 KB (JF-1501). They show only in
 * {@link #rssBytes}.
 *
 * @param heapUsed            bytes live in the heap
 * @param heapCommitted       bytes the JVM currently holds for the heap
 * @param heapMax             heap ceiling, or -1 when undefined
 * @param nonHeapUsed         metaspace + code cache in use, class space counted once — see
 *                            {@link #poolFigures}
 * @param nonHeapCommitted    bytes currently held for non-heap, counted the same way
 * @param metaspaceUsed       class metadata in use, class space included, or -1 when the JVM
 *                            has no {@code Metaspace} pool
 * @param metaspaceCommitted  bytes held for class metadata, or -1 likewise
 * @param metaspaceMax        the {@code -XX:MaxMetaspaceSize} cap, or -1 when there is none
 * @param rssBytes            what the OS charges the process ({@code VmRSS} on Linux,
 *                            {@code phys_footprint} on macOS), or null where unreadable — see
 *                            {@link ProcessRss}; never a substituted heap figure
 * @param gcCount             collections across every collector since start, or -1
 * @param gcTimeMs            accumulated collection time, or -1
 * @param platformThreads     live <em>platform</em> threads — see note below
 * @param peakPlatformThreads platform-thread high-water mark since start
 * @param uptimeMs            time since JVM start
 * @param processCpuLoad      0..1 share of the machine this process is using, or null
 *                            when the JVM declines to report it
 * @param availableProcessors cores visible to this JVM
 * @param machineMemoryBytes  total physical RAM, or null when unavailable — the bound
 *                            that makes {@code rssBytes} drawable as a proportion
 * @param llmCallsRunning     outbound LLM calls executing now
 * @param llmCallsQueued      outbound LLM calls waiting on the dispatcher — non-zero
 *                            means the cap is throttling, not the provider
 * @param llmCallsMax         the live dispatcher ceiling those two are measured against
 * @param javaVersion         feature.interim.update of the running JDK, e.g. {@code 25.0.2}
 * @param javaVendor          {@code java.vendor}, or null when the build does not set it
 * @param javaVendorVersion   the distribution's own build string ({@code java.vendor.version},
 *                            e.g. {@code Zulu25.32+21-CA}), or null — not every build sets it
 */
public record JvmStats(long heapUsed, long heapCommitted, long heapMax,
                       long nonHeapUsed, long nonHeapCommitted,
                       long metaspaceUsed, long metaspaceCommitted, long metaspaceMax,
                       @Nullable Long rssBytes,
                       long gcCount, long gcTimeMs,
                       int platformThreads, int peakPlatformThreads,
                       long uptimeMs,
                       @Nullable Double processCpuLoad,
                       int availableProcessors,
                       @Nullable Long machineMemoryBytes,
                       int llmCallsRunning, int llmCallsQueued, int llmCallsMax,
                       String javaVersion, @Nullable String javaVendor,
                       @Nullable String javaVendorVersion) {

    /**
     * The reportable share for one raw {@code getProcessCpuLoad()} reading: null when the JVM
     * declined it, else clamped to 0..1.
     *
     * <p>The clamp is not belt-and-braces. The JDK documents the reading as a 0..1 fraction, but
     * it divides a process-CPU-time delta by an elapsed-wall-time delta, so two samples taken
     * close together underflow the denominator and overshoot — 469 of 20,000 back-to-back calls
     * exceeded 1.0, peaking at 2040 (JCLAW-1180). The Performance panel renders this figure as
     * {@code (c * 100).toFixed(1)}%, so unclamped it would show a CPU share above 100%.
     */
    public static @Nullable Double cpuShare(double rawLoad) {
        return rawLoad < 0 ? null : Math.min(1.0, rawLoad);
    }

    static final String METASPACE_POOL = "Metaspace";
    static final String CLASS_SPACE_POOL = "Compressed Class Space";

    /** One memory pool's reading, as {@link #poolFigures} takes it; {@code max} is -1 when undefined. */
    public record PoolReading(String name, boolean nonHeap, long used, long committed, long max) {}

    /** Non-heap and metaspace, from one pass over the pools. */
    public record PoolFigures(long nonHeapUsed, long nonHeapCommitted,
                              long metaspaceUsed, long metaspaceCommitted, long metaspaceMax) {}

    /**
     * Non-heap and metaspace from the memory pools.
     *
     * <p>HotSpot's {@code Metaspace} pool already includes class space, which it reports
     * again as {@code Compressed Class Space}, so {@code getNonHeapMemoryUsage()}, which
     * sums every non-heap pool, counts class space twice: about 11 MB of a serving
     * instance's 120 MB (JF-1501). Leaving that pool out counts it once.
     */
    public static PoolFigures poolFigures(List<PoolReading> pools) {
        long used = 0;
        long committed = 0;
        long metaUsed = -1;
        long metaCommitted = -1;
        long metaMax = -1;
        for (var pool : pools) {
            if (!pool.nonHeap() || CLASS_SPACE_POOL.equals(pool.name())) continue;
            used += pool.used();
            committed += pool.committed();
            if (METASPACE_POOL.equals(pool.name())) {
                metaUsed = pool.used();
                metaCommitted = pool.committed();
                metaMax = pool.max() > 0 ? pool.max() : -1;
            }
        }
        return new PoolFigures(used, committed, metaUsed, metaCommitted, metaMax);
    }

    /**
     * Read every figure from the platform MXBeans.
     *
     * <p>The thread counts are named "platform" deliberately: {@code ThreadMXBean} does
     * not see virtual threads, and this fork runs virtual-thread-only for request and
     * tool work. A flat, low count here is therefore expected and is not evidence that
     * nothing is running — labeling it "threads" would invite exactly that misreading.
     *
     * <p>Absent values stay absent. GC beans may report -1, and {@code getProcessCpuLoad}
     * returns a negative sentinel when unavailable (commonly on its first call, which is
     * why the panel polls rather than taking a single sample) — a negative CPU share is
     * mapped to null instead of being rendered as a real number.
     */
    public static JvmStats snapshot() {
        var memory = ManagementFactory.getMemoryMXBean();
        var heap = memory.getHeapMemoryUsage();
        var pools = poolFigures(ManagementFactory.getMemoryPoolMXBeans().stream()
                .map(p -> {
                    var u = p.getUsage();
                    return new PoolReading(p.getName(), p.getType() == MemoryType.NON_HEAP,
                            u.getUsed(), u.getCommitted(), u.getMax());
                })
                .toList());
        var threads = ManagementFactory.getThreadMXBean();
        var version = Runtime.version();

        long gcCount = 0;
        long gcTimeMs = 0;
        for (var gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            var count = gc.getCollectionCount();
            var time = gc.getCollectionTime();
            if (count > 0) gcCount += count;
            if (time > 0) gcTimeMs += time;
        }

        Double cpu = null;
        Long machineMemory = null;
        if (ManagementFactory.getOperatingSystemMXBean()
                instanceof OperatingSystemMXBean sun) {
            cpu = cpuShare(sun.getProcessCpuLoad());
            // Only a bounded value can be drawn as a proportion, and "352 MB" has no
            // bound until you know the machine it is resident on.
            var total = sun.getTotalMemorySize();
            if (total > 0) machineMemory = total;
        }

        return new JvmStats(
                heap.getUsed(), heap.getCommitted(), heap.getMax(),
                pools.nonHeapUsed(), pools.nonHeapCommitted(),
                pools.metaspaceUsed(), pools.metaspaceCommitted(), pools.metaspaceMax(),
                ProcessRss.bytes(),
                gcCount, gcTimeMs,
                threads.getThreadCount(), threads.getPeakThreadCount(),
                ManagementFactory.getRuntimeMXBean().getUptime(),
                cpu,
                Runtime.getRuntime().availableProcessors(),
                machineMemory,
                // Process state rather than JVM state strictly speaking, but it is what
                // the caps rendered directly beneath this panel are tuned against, and a
                // second endpoint polled on the same 5s cadence would buy nothing.
                HttpFactories.llmDispatcherRunningCalls(),
                HttpFactories.llmDispatcherQueuedCalls(),
                HttpFactories.llmDispatcherMaxRequests(),
                "%d.%d.%d".formatted(version.feature(), version.interim(), version.update()),
                System.getProperty("java.vendor"),
                System.getProperty("java.vendor.version"));
    }
}
