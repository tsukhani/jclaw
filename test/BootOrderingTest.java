import jobs.ChannelRunnerJob;
import jobs.DbSchedulerBootstrapJob;
import jobs.DbSchedulerSchemaInitJob;
import jobs.DefaultConfigJob;
import jobs.LmStudioProbeJob;
import jobs.McpStartupJob;
import jobs.OllamaLocalProbeJob;
import jobs.OwnFoldersJob;
import jobs.ToolRegistrationJob;
import org.junit.jupiter.api.Test;
import play.jobs.OnApplicationStart;
import play.test.UnitTest;

import java.util.List;

/**
 * JCLAW-413: boot-ordering invariants enforced via {@code @OnApplicationStart}
 * priority (play1 1.13.27+ runs startup jobs in ascending priority order — lower
 * runs first). Guards against a priority/async change silently reintroducing the
 * boot races these orderings prevent (notably JCLAW-411: a task firing on the
 * scheduler's first poll before the tool registry has been published).
 */
class BootOrderingTest extends UnitTest {

    private static int priority(Class<?> jobClass) {
        var a = jobClass.getAnnotation(OnApplicationStart.class);
        assertNotNull(a, jobClass.getSimpleName() + " must be @OnApplicationStart");
        return a.priority();
    }

    private static boolean isSync(Class<?> jobClass) {
        return !jobClass.getAnnotation(OnApplicationStart.class).async();
    }

    @Test
    void schedulerBootstrapRunsAfterConfigToolsAndSchema() {
        int bootstrap = priority(DbSchedulerBootstrapJob.class);
        assertTrue(priority(DefaultConfigJob.class) < bootstrap,
                "config must be seeded before the scheduler can fire tasks");
        assertTrue(priority(ToolRegistrationJob.class) < bootstrap,
                "built-in tools must register before the scheduler fires (JCLAW-411)");
        assertTrue(priority(DbSchedulerSchemaInitJob.class) < bootstrap,
                "scheduled_tasks schema must exist before the scheduler starts");
    }

    @Test
    void defaultConfigRunsBeforeItsStartupReaders() {
        int config = priority(DefaultConfigJob.class);
        assertTrue(config < priority(ToolRegistrationJob.class),
                "DefaultConfigJob must run before ToolRegistrationJob reads config");
        assertTrue(config < priority(OllamaLocalProbeJob.class),
                "DefaultConfigJob must run before the Ollama probe reads config");
        assertTrue(config < priority(LmStudioProbeJob.class),
                "DefaultConfigJob must run before the LM-Studio probe reads config");
    }

    /** A command, a server or a turn could replace a link before JClaw has followed it (JF-1611). */
    @Test
    void theLinksToJClawsOwnFoldersAreFollowedBeforeAnythingThatRunsACommandStarts() {
        int links = priority(OwnFoldersJob.class);
        assertTrue(isSync(OwnFoldersJob.class), "OwnFoldersJob must be synchronous");
        assertTrue(priority(DefaultConfigJob.class) < links, "the backup folder is a setting");
        for (var starter : List.of(McpStartupJob.class, ChannelRunnerJob.class, DbSchedulerBootstrapJob.class)) {
            assertTrue(links < priority(starter), "OwnFoldersJob must run before " + starter.getSimpleName());
        }
    }

    @Test
    void orderedBootJobsAreSynchronous() {
        // Async jobs are only *submitted* in priority order; the before/after
        // guarantee these orderings depend on requires the jobs to be synchronous.
        assertTrue(isSync(DefaultConfigJob.class), "DefaultConfigJob must be synchronous");
        assertTrue(isSync(ToolRegistrationJob.class), "ToolRegistrationJob must be synchronous");
        assertTrue(isSync(DbSchedulerSchemaInitJob.class), "DbSchedulerSchemaInitJob must be synchronous");
        assertTrue(isSync(DbSchedulerBootstrapJob.class), "DbSchedulerBootstrapJob must be synchronous");
    }
}
