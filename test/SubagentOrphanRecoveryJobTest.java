import jobs.SubagentOrphanRecoveryJob;
import models.Agent;
import models.AgentToolConfig;
import models.Conversation;
import models.EventLog;
import models.McpServer;
import models.SubagentRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.CodingRunFolders;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.Tx;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

class SubagentOrphanRecoveryJobTest extends UnitTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
    }

    @Test
    void doJobIsNoopWhenNoOrphans() {
        // Empty DB → orphans list is empty → early return without touching
        // anything. The test passes if no exception escapes.
        assertDoesNotThrow(() -> new SubagentOrphanRecoveryJob().doJob());
    }

    @Test
    void doJobFlipsAgedRunningRowToFailed() {
        Long orphanId = seedAgedRunningRun("orphan");

        new SubagentOrphanRecoveryJob().doJob();

        SubagentRun fresh = Tx.run(() -> (SubagentRun) SubagentRun.findById(orphanId));
        assertEquals(SubagentRun.Status.FAILED, fresh.status,
                "aged RUNNING orphan must be flipped to FAILED");
        assertNotNull(fresh.endedAt);
        assertTrue(fresh.outcome.contains("did not survive"),
                "outcome must annotate the recovery reason: " + fresh.outcome);
    }

    @Test
    void theCachesOfARunARestartCutOffGoAndItsOtherFilesStay() throws IOException {
        Long orphanId = seedAgedRunningRun("orphan-caches");
        var dir = Files.createTempDirectory("jclaw-orphan-caches-").toRealPath();
        try {
            var npm = Files.createDirectories(CodingRunFolders.runCaches(dir, orphanId).resolve(".cache/npm"));
            Files.writeString(npm.resolve("a"), "x");
            var written = Files.writeString(dir.resolve("index.html"), "x");
            Tx.run(() -> {
                SubagentRun run = SubagentRun.findById(orphanId);
                run.workdir = dir.toString();
                run.save();
            });

            new SubagentOrphanRecoveryJob().doJob();

            AwaitFixture.await().untilAsserted(() -> assertFalse(Files.exists(dir.resolve(".cache"))));
            assertTrue(Files.exists(written));
        } finally {
            Files.deleteIfExists(dir.resolve("index.html"));
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void anEventWhoseSaveFailsDoesNotUndoTheOrphansFailedMark() {
        Long orphanId = seedAgedRunningRun("orphan-bad-event");
        EventLogger.clear();
        try {
            // event_log.category is 50 characters wide, so the job's flush meets a save that fails.
            EventLogger.warn("c".repeat(51), "an event whose save fails");
            // Inside a caller's transaction, which the flush's failed save must not doom along with the mark it holds.
            Tx.run(() -> new SubagentOrphanRecoveryJob().doJob());
        } finally {
            EventLogger.clear();
        }

        assertEquals(SubagentRun.Status.FAILED,
                Tx.run(() -> ((SubagentRun) SubagentRun.findById(orphanId)).status));
    }

    @Test
    void oneOrphanWhoseMarkFailsLeavesTheOtherMarkedFailed() {
        var unmarkableIds = seedAgedOrphanedCopy("orphan-unmarkable");
        var markedIds = seedAgedOrphanedCopy("orphan-marked");
        Long unmarkable = unmarkableIds[1];
        Long marked = markedIds[1];
        var failure = assertThrows(RuntimeException.class, () -> Tx.run(() -> JPA.em()
                .createNativeQuery("SELECT * FROM subagent_run_unwritable_in_test").getResultList())).getMessage();
        var endedRunIds = new CopyOnWriteArrayList<Long>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_SUBAGENT_RUN_ENDED.equals(type)
                    && (unmarkable.equals(data.get("runId")) || marked.equals(data.get("runId")))) {
                endedRunIds.add((Long) data.get("runId"));
            }
        });

        List<EventLogger.Captured> logged;
        EventLogger.clear();
        SubagentOrphanRecoveryJob.failMarksForTest(unmarkable);
        try {
            logged = EventLogger.captureMatchingForTest(
                    e -> namesRun(e.message(), unmarkable) || namesRun(e.message(), marked), _ -> {
                        // now(), not doJob(): like boot's run(), it goes through Job.call()'s own invocation, so the
                        // class's @NoTransaction decides the transaction.
                        try {
                            new SubagentOrphanRecoveryJob().now().get(30, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    });
        } finally {
            SubagentOrphanRecoveryJob.failMarksForTest(null);
            unsubscribe.run();
        }

        assertEquals(List.of(SubagentRun.Status.RUNNING, SubagentRun.Status.FAILED),
                List.of(status(unmarkable), status(marked)));
        assertEquals(List.of(2L, 0L), List.of(mcpToolRows(unmarkableIds[0]), mcpToolRows(markedIds[0])),
                "only a committed mark releases its copy's MCP tool rows");
        // Sorted: the sweep's query has no order.
        assertEquals(List.of("WARN Failed to recover orphaned SubagentRun " + unmarkable + ": " + failure,
                        "WARN Marked orphaned SubagentRun " + marked + " FAILED at boot"),
                logged.stream().map(e -> e.level() + " " + e.message()).sorted().toList());
        assertEquals(List.of(marked), endedRunIds);
        assertEquals(List.of("WARN Failed to recover orphaned SubagentRun " + unmarkable + ": " + failure),
                Tx.run(() -> EventLog.find("category = ?1 ORDER BY id", "subagent").<EventLog>fetch()
                        .stream().filter(row -> namesRun(row.message, unmarkable))
                        .map(row -> row.level + " " + row.message).toList()));
    }

    @Test
    void doJobLeavesYoungRunningRowAlone() {
        // startedAt just now → still inside the ORPHAN_AGE_SECONDS window,
        // so the sweep ignores it.
        Long youngId = Tx.run(() -> {
            Agent parent = AgentService.create("young-parent", "openrouter", "gpt-4.1");
            Agent child = AgentService.create("young-child", "openrouter", "gpt-4.1");
            Conversation pc = ConversationService.create(parent, "web", "u");
            Conversation cc = ConversationService.create(child, "subagent", null);
            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = pc;
            run.childConversation = cc;
            run.status = SubagentRun.Status.RUNNING;
            run.startedAt = Instant.now();
            run.save();
            return run.id;
        });

        new SubagentOrphanRecoveryJob().doJob();

        SubagentRun fresh = Tx.run(() -> (SubagentRun) SubagentRun.findById(youngId));
        assertEquals(SubagentRun.Status.RUNNING, fresh.status,
                "young RUNNING row must not be touched");
    }

    @Test
    void anOrphanedCopyLosesItsMcpToolRowsWhenItsRunIsSettled() {
        // The boot sweep spares a copy whose run still reads RUNNING; settling the orphan is what releases it.
        var ids = seedAgedOrphanedCopy("orphan-copy");

        new SubagentOrphanRecoveryJob().doJob();

        assertEquals(SubagentRun.Status.FAILED, Tx.run(() -> ((SubagentRun) SubagentRun.findById(ids[1])).status));
        assertEquals(0, mcpToolRows(ids[0]), "a settled orphan's copy holds no MCP tool rows");
    }

    /** An orphan as the sweep finds it, whose child is a copy holding two MCP tool rows: {copy id, run id}. */
    private static Long[] seedAgedOrphanedCopy(String name) {
        return Tx.run(() -> {
            Agent parent = AgentService.create(name + "-parent", "openrouter", "gpt-4.1");
            Agent copy = AgentService.create(name + "-parent-sub", "openrouter", "gpt-4.1");
            copy.parentAgent = parent;
            copy.save();
            var server = new McpServer();
            server.name = name + "-svc";
            server.transport = McpServer.Transport.STDIO;
            server.configJson = "{\"command\":\"true\",\"args\":[]}";
            server.enabled = false;
            server.save();
            for (var action : new String[] {"", "search"}) {
                var row = new AgentToolConfig();
                row.agent = copy;
                row.mcpServer = server;
                row.mcpAction = action;
                row.enabled = true;
                row.save();
            }
            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = copy;
            run.parentConversation = ConversationService.create(parent, "web", "u");
            run.childConversation = ConversationService.create(copy, "subagent", null);
            run.status = SubagentRun.Status.RUNNING;
            run.startedAt = Instant.now().minusSeconds(3600);
            run.save();
            return new Long[] {copy.id, run.id};
        });
    }

    private static long mcpToolRows(Long agentId) {
        return Tx.run(() -> AgentToolConfig.count("agent.id = ?1 AND mcpServer is not null", agentId));
    }

    private static SubagentRun.Status status(Long runId) {
        return Tx.run(() -> ((SubagentRun) SubagentRun.findById(runId)).status);
    }

    private static boolean namesRun(String message, Long runId) {
        var named = "orphaned SubagentRun " + runId;
        return message.contains(named + " ") || message.contains(named + ":");
    }

    /** A RUNNING run started an hour ago, past the {@code ORPHAN_AGE_SECONDS} cutoff, so the sweep picks it up. */
    private static Long seedAgedRunningRun(String name) {
        return Tx.run(() -> {
            Agent parent = AgentService.create(name + "-parent", "openrouter", "gpt-4.1");
            Agent child = AgentService.create(name + "-child", "openrouter", "gpt-4.1");
            Conversation pc = ConversationService.create(parent, "web", "u");
            Conversation cc = ConversationService.create(child, "subagent", null);
            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = pc;
            run.childConversation = cc;
            run.status = SubagentRun.Status.RUNNING;
            run.startedAt = Instant.now().minusSeconds(3600);
            run.save();
            return run.id;
        });
    }
}
