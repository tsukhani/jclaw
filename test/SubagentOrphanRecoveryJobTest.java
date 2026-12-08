import jobs.SubagentOrphanRecoveryJob;
import models.Agent;
import models.AgentToolConfig;
import models.Conversation;
import models.McpServer;
import models.SubagentRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationService;
import services.Tx;

import java.time.Instant;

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
        // Seed a RUNNING SubagentRun with startedAt older than the
        // ORPHAN_AGE_SECONDS cutoff so the recovery sweep picks it up.
        Long orphanId = Tx.run(() -> {
            Agent parent = AgentService.create("orphan-parent", "openrouter", "gpt-4.1");
            Agent child = AgentService.create("orphan-child", "openrouter", "gpt-4.1");
            Conversation pc = ConversationService.create(parent, "web", "u");
            Conversation cc = ConversationService.create(child, "subagent", null);
            SubagentRun run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = pc;
            run.childConversation = cc;
            run.status = SubagentRun.Status.RUNNING;
            run.startedAt = Instant.now().minusSeconds(3600); // 1h ago
            run.save();
            return run.id;
        });

        new SubagentOrphanRecoveryJob().doJob();

        SubagentRun fresh = Tx.run(() -> (SubagentRun) SubagentRun.findById(orphanId));
        assertEquals(SubagentRun.Status.FAILED, fresh.status,
                "aged RUNNING orphan must be flipped to FAILED");
        assertNotNull(fresh.endedAt);
        assertTrue(fresh.outcome.contains("did not survive"),
                "outcome must annotate the recovery reason: " + fresh.outcome);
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
            SubagentRun run = new SubagentRun();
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
        var ids = Tx.run(() -> {
            Agent parent = AgentService.create("orphan-copy-parent", "openrouter", "gpt-4.1");
            Agent copy = AgentService.create("orphan-copy-parent-sub", "openrouter", "gpt-4.1");
            copy.parentAgent = parent;
            copy.save();
            var server = new McpServer();
            server.name = "orphan-copy-svc";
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
            SubagentRun run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = copy;
            run.parentConversation = ConversationService.create(parent, "web", "u");
            run.childConversation = ConversationService.create(copy, "subagent", null);
            run.status = SubagentRun.Status.RUNNING;
            run.startedAt = Instant.now().minusSeconds(3600);
            run.save();
            return new Long[] {copy.id, run.id};
        });

        new SubagentOrphanRecoveryJob().doJob();

        assertEquals(SubagentRun.Status.FAILED, Tx.run(() -> ((SubagentRun) SubagentRun.findById(ids[1])).status));
        assertEquals(0, Tx.run(() -> AgentToolConfig.count("agent.id = ?1 AND mcpServer is not null", ids[0])),
                "a settled orphan's copy holds no MCP tool rows");
    }
}
