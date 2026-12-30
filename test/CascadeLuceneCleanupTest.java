import models.Agent;
import models.MessageRole;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
import models.TaskRunMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationService;
import services.TaskExecutor;
import services.TaskWriteService;
import services.Tx;
import services.search.DirectLuceneMessageSearchRepository;
import services.search.LuceneIndexer;
import tools.TaskTool;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

/**
 * JCLAW-673: bulk / cascade deletes never fire an entity's {@code @PostRemove}
 * hook, so agent / conversation / task deletion orphaned the SUBAGENT_RUN, TASK,
 * and TASK_RUN_MESSAGE full-text docs. Each test seeds a doc via the JPA
 * @PostPersist round-trip, performs the parent delete that must clean it, and
 * asserts the doc is gone from search.
 *
 * <p>Opens a clean JVM-global index through {@code LuceneTestIndex} and searches
 * distinctive concatenated tokens (immune to StandardTokenizer word-boundary
 * splitting) so one scope's assertions can't be muddied by another's docs.
 */
class CascadeLuceneCleanupTest extends UnitTest {

    private DirectLuceneMessageSearchRepository repo;

    @BeforeEach
    void setup() {
        LuceneTestIndex.openForTest();
        Fixtures.deleteDatabase();
        repo = new DirectLuceneMessageSearchRepository();
    }

    @AfterEach
    void teardown() {
        LuceneTestIndex.release();
    }

    private static Agent newAgent(String prefix) {
        var a = new Agent();
        a.name = prefix + "-" + System.nanoTime();
        a.modelProvider = "test-provider";
        a.modelId = "test-model";
        a.enabled = true;
        return a;
    }

    // ── SUBAGENT_RUN + TASK + TASK_RUN_MESSAGE via AgentService.delete ─────

    @Test
    void agentDeleteEvictsSubagentRunTaskAndTaskRunMessageDocs() throws Exception {
        var runToken = "subrunagentonlytoken";
        var taskToken = "taskagentonlytoken";
        var trmToken = "trmagentonlytoken";
        long parentId = Tx.run(() -> {
            var parent = newAgent("cl-parent");
            parent.save();
            var child = newAgent("cl-child");
            child.parentAgent = parent;
            child.save();

            var pc = ConversationService.create(parent, "web", "p-" + System.nanoTime());
            var cc = ConversationService.create(child, "subagent", null);
            cc.parentConversation = pc;
            cc.save();

            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = pc;
            run.childConversation = cc;
            run.label = "run-label";
            run.outcome = runToken;
            run.status = SubagentRun.Status.COMPLETED;
            run.endedAt = Instant.now();
            run.save();

            var task = new Task();
            task.agent = parent;
            task.name = "task-name";
            task.description = taskToken;
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.PENDING;
            task.scheduledAt = Instant.now();
            task.nextRunAt = Instant.now();
            task.save();
            seedRunWithMessage(task, Instant.now(), trmToken);
            return parent.id;
        });

        assertEquals(1, repo.searchIds(LuceneIndexer.Scope.SUBAGENT_RUN, runToken, 10).size(),
                "subagent run must be indexed before delete");
        assertEquals(1, repo.searchIds(LuceneIndexer.Scope.TASK, taskToken, 10).size(),
                "task must be indexed before delete");
        assertEquals(1, repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, trmToken, 10).size(),
                "task-run transcript must be indexed before delete");

        Tx.run(() -> {
            AgentService.delete(Agent.findById(parentId));
            return null;
        });

        assertTrue(repo.searchIds(LuceneIndexer.Scope.SUBAGENT_RUN, runToken, 10).isEmpty(),
                "agent delete must evict the subtree's SUBAGENT_RUN docs");
        assertTrue(repo.searchIds(LuceneIndexer.Scope.TASK, taskToken, 10).isEmpty(),
                "agent delete must evict the subtree's TASK docs");
        assertTrue(repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, trmToken, 10).isEmpty(),
                "agent delete must evict the subtree tasks' TASK_RUN_MESSAGE docs");
    }

    // ── CONVERSATION_MESSAGE via AgentService.delete ──────────────────────

    @Test
    void agentDeleteEvictsConversationMessageDocs() throws Exception {
        var msgToken = "convmsgagentonlytoken";
        long agentId = Tx.run(() -> {
            var agent = newAgent("cl-convmsg");
            agent.save();
            var convo = ConversationService.create(agent, "web", "c-" + System.nanoTime());
            ConversationService.appendUserMessage(convo, msgToken);
            return agent.id;
        });

        assertEquals(1, repo.searchIds(LuceneIndexer.Scope.CONVERSATION_MESSAGE, msgToken, 10).size(),
                "conversation message must be indexed before delete");

        Tx.run(() -> {
            AgentService.delete(Agent.findById(agentId));
            return null;
        });

        assertTrue(repo.searchIds(LuceneIndexer.Scope.CONVERSATION_MESSAGE, msgToken, 10).isEmpty(),
                "agent delete must evict the subtree conversations' CONVERSATION_MESSAGE docs");
    }

    @Test
    void agentDeleteEvictsTheDocsOfTheConversationsItHandedToAnotherAgent() throws Exception {
        long agentId = Tx.run(() -> {
            var agent = newAgent("cl-handing");
            agent.save();
            var other = newAgent("cl-receiving");
            other.save();
            var othersSubagent = newAgent("cl-receiving-sub");
            othersSubagent.parentAgent = other;
            othersSubagent.save();

            var chat = ConversationService.create(agent, "web", "h-" + System.nanoTime());
            var handOff = ConversationService.create(other, "subagent", null);
            handOff.parentConversation = chat;
            handOff.save();
            ConversationService.appendUserMessage(handOff, "handedoffmessagetoken");
            var below = ConversationService.create(othersSubagent, "subagent", null);
            below.parentConversation = handOff;
            below.save();
            ConversationService.appendUserMessage(below, "belowhandoffmessagetoken");
            // Neither of its agents is deleted: it goes because its conversations do.
            var run = new SubagentRun();
            run.parentAgent = other;
            run.childAgent = othersSubagent;
            run.parentConversation = handOff;
            run.childConversation = below;
            run.outcome = "belowhandoffruntoken";
            run.status = SubagentRun.Status.COMPLETED;
            run.endedAt = Instant.now();
            run.save();

            var ownChat = ConversationService.create(other, "web", "o-" + System.nanoTime());
            ConversationService.appendUserMessage(ownChat, "receiversownmessagetoken");
            return agent.id;
        });
        assertEquals(List.of(1, 1, 1, 1), docsOfTheHandOff(), "all indexed before the delete");

        Tx.run(() -> {
            AgentService.delete(Agent.findById(agentId));
            return null;
        });

        assertEquals(List.of(0, 0, 0, 1), docsOfTheHandOff(), "only the other agent's own chat stays");
    }

    /** Docs of the handed-over message, the one below it, the run below it and the receiving agent's own message. */
    private List<Integer> docsOfTheHandOff() throws IOException {
        return List.of(
                repo.searchIds(LuceneIndexer.Scope.CONVERSATION_MESSAGE, "handedoffmessagetoken", 10).size(),
                repo.searchIds(LuceneIndexer.Scope.CONVERSATION_MESSAGE, "belowhandoffmessagetoken", 10).size(),
                repo.searchIds(LuceneIndexer.Scope.SUBAGENT_RUN, "belowhandoffruntoken", 10).size(),
                repo.searchIds(LuceneIndexer.Scope.CONVERSATION_MESSAGE, "receiversownmessagetoken", 10).size());
    }

    // ── SUBAGENT_RUN via ConversationService.deleteByIds ──────────────────

    @Test
    void conversationDeleteEvictsSubagentRunDocs() throws Exception {
        var runToken = "subrunconvonlytoken";
        long parentConvoId = Tx.run(() -> {
            var parent = newAgent("cl-cparent");
            parent.save();
            var child = newAgent("cl-cchild");
            child.parentAgent = parent;
            child.save();

            var pc = ConversationService.create(parent, "web", "p-" + System.nanoTime());
            var cc = ConversationService.create(child, "subagent", null);
            cc.parentConversation = pc;
            cc.save();

            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = pc;
            run.childConversation = cc;
            run.label = "run-label";
            run.outcome = runToken;
            run.status = SubagentRun.Status.COMPLETED;
            run.endedAt = Instant.now();
            run.save();
            return pc.id;
        });

        assertEquals(1, repo.searchIds(LuceneIndexer.Scope.SUBAGENT_RUN, runToken, 10).size(),
                "subagent run must be indexed before delete");

        Tx.run(() -> ConversationService.deleteByIds(List.of(parentConvoId)));

        assertTrue(repo.searchIds(LuceneIndexer.Scope.SUBAGENT_RUN, runToken, 10).isEmpty(),
                "deleting the parent conversation must evict the swept SUBAGENT_RUN docs");
    }

    // ── JCLAW-1066: the child Agent row itself ────────────────────────────

    @Test
    void conversationDeleteRemovesTheSubagentsItCreated() {
        var ids = Tx.run(() -> {
            var parent = newAgent("cl-aparent");
            parent.save();
            var child = newAgent("cl-achild");
            child.parentAgent = parent;
            child.save();

            var pc = ConversationService.create(parent, "web", "p-" + System.nanoTime());
            var cc = ConversationService.create(child, "subagent", null);
            cc.parentConversation = pc;
            cc.save();

            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = pc;
            run.childConversation = cc;
            run.label = "run-label";
            run.outcome = "subrunagentrowtoken";
            run.status = SubagentRun.Status.COMPLETED;
            run.endedAt = Instant.now();
            run.save();
            return List.of(pc.id, child.id, parent.id);
        });
        long parentConvoId = ids.getFirst();
        long childAgentId = ids.get(1);
        long parentAgentId = ids.get(2);

        // Each read in a transaction of its own, so the post-delete lookup reaches the
        // database, not a first-level cache still holding the row.
        assertNotNull(Tx.run(() -> Agent.<Agent>findById(childAgentId)),
                "child agent must exist before the delete");

        Tx.run(() -> ConversationService.deleteByIds(List.of(parentConvoId)));

        assertNull(Tx.run(() -> Agent.<Agent>findById(childAgentId)),
                "deleting the conversation must delete the subagent it spawned, not just its run row");
        assertNotNull(Tx.run(() -> Agent.<Agent>findById(parentAgentId)),
                "the parent agent owns the conversation but must survive its deletion");
    }

    // A run that named agentId ran on an agent the operator made; deleting the chat used to delete it.
    @Test
    void conversationDeleteKeepsAnAgentARunOnlyReused() {
        var ids = Tx.run(() -> {
            var parent = newAgent("cl-rparent");
            parent.save();
            var reused = newAgent("cl-rreused");
            reused.save();
            var chat = ConversationService.create(parent, "web", "p-" + System.nanoTime());

            var inline = new SubagentRun();
            inline.parentAgent = parent;
            inline.childAgent = reused;
            inline.parentConversation = chat;
            inline.childConversation = chat;
            inline.status = SubagentRun.Status.COMPLETED;
            inline.endedAt = Instant.now();
            inline.save();
            return List.of(chat.id, reused.id, inline.id);
        });

        Tx.run(() -> ConversationService.deleteByIds(List.of(ids.getFirst())));

        assertNull(Tx.run(() -> SubagentRun.<SubagentRun>findById(ids.get(2))), "the run goes with its chat");
        assertNotNull(Tx.run(() -> Agent.<Agent>findById(ids.get(1))),
                "an agent the run reused is the operator's, not the run's to delete");
    }

    // ── TASK_RUN_MESSAGE via TaskExecutor.pruneRunHistory ─────────────────

    @Test
    void pruneRunHistoryEvictsTaskRunMessageDocs() throws Exception {
        var prunedToken = "prunedtrmonlytoken";
        var keptToken = "kepttrmonlytoken";
        long taskId = Tx.run(() -> {
            var agent = newAgent("cl-tagent");
            agent.save();
            var task = new Task();
            task.agent = agent;
            task.name = "prune-task";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.PENDING;
            task.scheduledAt = Instant.now();
            task.nextRunAt = Instant.now();
            task.save();

            var now = Instant.now();
            // Two OLD runs (get pruned) carry the pruned token; then exactly
            // MAX_RUNS_PER_TASK newer runs carry the kept token.
            IntStream.range(0, 2).forEach(i -> seedRunWithMessage(task, now.minusSeconds(10_000 + i), prunedToken + i));
            IntStream.range(0, TaskExecutor.MAX_RUNS_PER_TASK)
                    .forEach(i -> seedRunWithMessage(task, now.plusSeconds(i), keptToken));
            return task.id;
        });

        // Both old transcripts are indexed before the prune.
        assertEquals(1, repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, prunedToken + "0", 10).size());
        assertEquals(1, repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, prunedToken + "1", 10).size());
        assertEquals(TaskExecutor.MAX_RUNS_PER_TASK,
                repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, keptToken, 20).size());

        // Through a committed transaction, like the agent- and conversation-delete cases above
        // and like production: TaskExecutor.runTask calls this once the run has committed,
        // and the eviction is ordered after that commit
        // (JCLAW-1042) rather than fired mid-cascade.
        Tx.run(() -> {
            TaskExecutor.pruneRunHistory(taskId);
            return null;
        });

        assertTrue(repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, prunedToken + "0", 10).isEmpty(),
                "pruned run's TASK_RUN_MESSAGE doc must be evicted");
        assertTrue(repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, prunedToken + "1", 10).isEmpty(),
                "pruned run's TASK_RUN_MESSAGE doc must be evicted");
        assertEquals(TaskExecutor.MAX_RUNS_PER_TASK,
                repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, keptToken, 20).size(),
                "kept runs' transcript docs must survive the prune");
    }

    // ── TASK_RUN_MESSAGE via the bulk-delete paths outside TaskExecutor ───

    @Test
    void deleteWithHistoryEvictsTaskRunMessageDocs() throws Exception {
        var token = "deletewithhistorytrmtoken";
        long taskId = Tx.run(() -> {
            var agent = newAgent("cl-dwhagent");
            agent.save();
            var task = seedTask(agent, "delete-with-history-task");
            seedRunWithMessage(task, Instant.now(), token);
            return task.id;
        });

        assertEquals(1, repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, token, 10).size(),
                "the transcript must be indexed before the delete");

        Tx.run(() -> {
            TaskWriteService.deleteWithHistory(Task.findById(taskId));
            return null;
        });

        assertTrue(repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, token, 10).isEmpty(),
                "deleting a task through TaskWriteService must evict its TASK_RUN_MESSAGE docs — "
                        + "the bulk JPQL DELETE never fires TaskRunMessage.@PostRemove");
    }

    @Test
    void theDeleteTaskToolEvictsTaskRunMessageDocs() throws Exception {
        var token = "deletetasktooltrmtoken";
        var agent = Tx.run(() -> {
            var a = newAgent("cl-dttagent");
            a.save();
            seedRunWithMessage(seedTask(a, "delete-task-tool-task"), Instant.now(), token);
            return a;
        });
        assertEquals(1, repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, token, 10).size(),
                "the transcript must be indexed before the delete");

        var reply = new TaskTool().execute("""
                {"action":"deleteTask","name":"delete-task-tool-task"}""", agent);

        assertEquals("Task 'delete-task-tool-task' deleted.", reply);
        assertEquals(List.of(), repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, token, 10));
    }

    private static Task seedTask(Agent agent, String name) {
        var task = new Task();
        task.agent = agent;
        task.name = name;
        task.type = Task.Type.IMMEDIATE;
        task.status = Task.Status.PENDING;
        task.scheduledAt = Instant.now();
        task.nextRunAt = Instant.now();
        task.save();
        return task;
    }

    // ── JCLAW-1042 / VULN-085: the eviction must not outlive a rolled-back transaction ──

    @Test
    void aRolledBackEvictionLeavesTheTranscriptDocIntact() throws Exception {
        var token = "rollbackevicttrmtoken";
        long messageId = Tx.run(() -> {
            var agent = newAgent("cl-rollback");
            agent.save();
            var task = new Task();
            task.agent = agent;
            task.name = "rollback-task";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.PENDING;
            task.scheduledAt = Instant.now();
            task.nextRunAt = Instant.now();
            task.save();
            seedRunWithMessage(task, Instant.now(), token);
            return ((TaskRunMessage) TaskRunMessage.find("content = ?1", token).first()).id;
        });
        assertEquals(1, repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, token, 10).size(),
                "precondition: the transcript is indexed");

        // A cascade that evicts the doc and then fails, which is the shape every caller of
        // removeAll has: collect ids, delete rows, evict — with more work still to come.
        assertThrows(RuntimeException.class, () -> Tx.run(() -> {
            LuceneIndexer.removeAll(LuceneIndexer.Scope.TASK_RUN_MESSAGE, List.of(messageId));
            throw new IllegalStateException("cascade failed after the eviction");
        }));

        assertEquals(1, repo.searchIds(LuceneIndexer.Scope.TASK_RUN_MESSAGE, token, 10).size(),
                "a rolled-back transaction must not destroy the index entry: removeAll commits "
                        + "the index durably, so the row would survive in the database while its "
                        + "document was permanently gone — unsearchable until a restart noticed "
                        + "docCount < rowCount and rebuilt the whole scope");
    }

    private static void seedRunWithMessage(Task task, Instant startedAt, String content) {
        var run = new TaskRun();
        run.task = task;
        run.startedAt = startedAt;
        run.status = TaskRun.Status.COMPLETED;
        run.save();

        var msg = new TaskRunMessage();
        msg.taskRun = run;
        msg.turnIndex = 0;
        msg.role = MessageRole.ASSISTANT;
        msg.content = content;
        msg.save();
    }
}
