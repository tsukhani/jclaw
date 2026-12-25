import jobs.ChannelRunnerJob;
import jobs.DbSchedulerBootstrapJob;
import jobs.McpStartupJob;
import jobs.MemoryEmbeddingBackfillJob;
import jobs.OpenRouterHostsWarmJob;
import jobs.SearchIndexRebuildJob;
import jobs.ServingStartJob;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.EventLogger;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * JF-927: a start job that takes or starts outside work does nothing in the AOT cache's training run, which
 * {@code play aot-gen} stops as soon as it has started, and runs as before in a serving JVM.
 */
class ServingStartJobTest extends UnitTest {

    private static final List<String> RECORDING_THE_CACHE =
            List.of("--enable-native-access=ALL-UNNAMED", "-XX:AOTCacheOutput=app.aot.new", "-Xmx2g");
    private static final List<String> RECORD_MODE = List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=app.aotconf");
    private static final List<String> SERVING = List.of("-XX:AOTCache=app.aot", "-Xmx2g");

    public static class CountingJob extends ServingStartJob {
        final AtomicInteger starts = new AtomicInteger();
        volatile RuntimeException failure;

        @Override
        protected void start() {
            starts.incrementAndGet();
            if (failure != null) throw failure;
        }
    }

    private static EventLogger.Captured leftToTheRealStart(String job) {
        return new EventLogger.Captured("INFO", "system", null, null,
                "AOT training run: " + job + " left to the real start", null);
    }

    private static List<EventLogger.Captured> startIn(ServingStartJob job, List<String> jvmArgs) {
        return EventLogger.captureForTest(() -> {
            try {
                job.startIn(jvmArgs);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Test
    void aJvmRecordingTheCacheLeavesTheJobToTheRealStart() {
        var job = new CountingJob();

        assertEquals(List.of(leftToTheRealStart("CountingJob")), startIn(job, RECORDING_THE_CACHE));
        assertEquals(0, job.starts.get());
    }

    @Test
    void aJvmInRecordModeLeavesTheJobToTheRealStart() {
        var job = new CountingJob();

        assertEquals(List.of(leftToTheRealStart("CountingJob")), startIn(job, RECORD_MODE));
        assertEquals(0, job.starts.get());
    }

    @Test
    void aServingJvmStartsTheJobOnceAndLogsNoSkip() {
        var job = new CountingJob();

        assertEquals(List.of(), startIn(job, SERVING));
        assertEquals(1, job.starts.get());
    }

    @Test
    void aJvmWithNoOptionsServes() {
        var job = new CountingJob();

        assertEquals(List.of(), startIn(job, List.of()));
        assertEquals(1, job.starts.get());
    }

    // This test JVM carries no AOT recording flag, so doJob() must read its real options and serve.
    @Test
    void doJobInThisServingJvmStartsTheJob() {
        var job = new CountingJob();

        var captured = EventLogger.captureForTest(() -> {
            try {
                job.doJob();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertEquals(List.of(), captured);
        assertEquals(1, job.starts.get());
    }

    @Test
    void aFailingStartInAServingJvmThrowsItsOwnException() {
        var job = new CountingJob();
        job.failure = new IllegalStateException("channel token rejected");

        var thrown = assertThrows(IllegalStateException.class, () -> job.startIn(SERVING));

        assertSame(job.failure, thrown);
        assertEquals(1, job.starts.get());
    }

    @Test
    void aTrainingRunStartsNoChannelSession() {
        assertEquals(List.of(leftToTheRealStart("ChannelRunnerJob")), startIn(new ChannelRunnerJob(), RECORDING_THE_CACHE));
    }

    @Test
    void aTrainingRunConnectsNoMcpServer() {
        assertEquals(List.of(leftToTheRealStart("McpStartupJob")), startIn(new McpStartupJob(), RECORDING_THE_CACHE));
    }

    @Test
    void aTrainingRunStartsNoTaskScheduler() {
        assertEquals(List.of(leftToTheRealStart("DbSchedulerBootstrapJob")),
                startIn(new DbSchedulerBootstrapJob(), RECORDING_THE_CACHE));
    }

    // The control for the test above: the scheduler job's own first line is visible to the capture.
    @Test
    void aServingRunReachesTheSchedulerJobsBody() {
        assertEquals(List.of(new EventLogger.Captured("INFO", "task", null, null,
                        "DbSchedulerBootstrap: skipping scheduler start in test mode", null)),
                startIn(new DbSchedulerBootstrapJob(), SERVING));
    }

    @Test
    void aTrainingRunStartsNoEmbeddingBackfill() {
        assertEquals(List.of(leftToTheRealStart("MemoryEmbeddingBackfillJob")),
                startIn(new MemoryEmbeddingBackfillJob(), RECORDING_THE_CACHE));
    }

    @Test
    void aTrainingRunFetchesNoOpenRouterHostList() {
        assertEquals(List.of(leftToTheRealStart("OpenRouterHostsWarmJob")),
                startIn(new OpenRouterHostsWarmJob(), RECORDING_THE_CACHE));
    }

    @Test
    void aTrainingRunRebuildsNoSearchIndex() {
        assertEquals(List.of(leftToTheRealStart("SearchIndexRebuildJob")),
                startIn(new SearchIndexRebuildJob(), RECORDING_THE_CACHE));
    }

    @Test
    void theJobsThatTakeOutsideWorkAreServingStartJobs() {
        assertEquals(List.of(ServingStartJob.class, ServingStartJob.class, ServingStartJob.class, ServingStartJob.class,
                        ServingStartJob.class, ServingStartJob.class),
                Stream.of(ChannelRunnerJob.class, McpStartupJob.class, DbSchedulerBootstrapJob.class,
                                MemoryEmbeddingBackfillJob.class, OpenRouterHostsWarmJob.class, SearchIndexRebuildJob.class)
                        .map(Class::getSuperclass).toList());
    }
}
