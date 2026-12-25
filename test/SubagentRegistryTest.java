import agents.TurnCancellation;
import jakarta.persistence.PersistenceException;
import models.Agent;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationService;
import services.SubagentRegistry;
import services.Tx;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

/**
 * Direct unit-level coverage for SubagentRegistry.kill — the controller
 * tests reach kill via /api/subagent-runs/{id}/kill but only exercise the
 * happy + 404 paths. This test hits the null-id and already-terminal arms
 * from the service layer directly.
 */
class SubagentRegistryTest extends UnitTest {

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        SubagentRegistry.clear();
    }

    @AfterEach
    void tearDown() {
        SubagentRegistry.clear();
    }

    @Test
    void killReturnsErrorForNullRunId() {
        var result = SubagentRegistry.kill(null, "reason");
        assertFalse(result.killed());
        assertNull(result.finalStatus());
        assertTrue(result.message().contains("runId is required"),
                "message must call out missing runId: " + result.message());
    }

    @Test
    void killReturnsNotFoundForUnknownRunId() {
        var result = SubagentRegistry.kill(999999999L, "reason");
        assertFalse(result.killed());
        assertNull(result.finalStatus());
        assertTrue(result.message().contains("not found"),
                "message must say not found: " + result.message());
    }

    @Test
    void killReportsCurrentStatusForAlreadyCompletedRun() {
        // Already-terminal idempotent path: kill returns killed=false but
        // finalStatus is set to the existing terminal status.
        Long runId = Tx.run(() -> {
            Agent parent = AgentService.create("kill-completed-p", "openrouter", "gpt-4.1");
            Agent child = AgentService.create("kill-completed-c", "openrouter", "gpt-4.1");
            var pc = ConversationService.create(parent, "web", "u");
            var cc = ConversationService.create(child, "subagent", null);
            SubagentRun run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = pc;
            run.childConversation = cc;
            run.status = SubagentRun.Status.COMPLETED;
            run.startedAt = Instant.now().minusSeconds(60);
            run.endedAt = Instant.now();
            run.save();
            return run.id;
        });

        var result = SubagentRegistry.kill(runId, "ignored");
        assertFalse(result.killed());
        assertEquals(SubagentRun.Status.COMPLETED, result.finalStatus());
        assertTrue(result.message().contains("already"),
                "message: " + result.message());
    }

    @Test
    void killFlipsRunningRowToKilled() {
        // Happy path: RUNNING row gets stamped KILLED.
        Long runId = Tx.run(() -> {
            Agent parent = AgentService.create("kill-running-p", "openrouter", "gpt-4.1");
            Agent child = AgentService.create("kill-running-c", "openrouter", "gpt-4.1");
            var pc = ConversationService.create(parent, "web", "u");
            var cc = ConversationService.create(child, "subagent", null);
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

        var result = SubagentRegistry.kill(runId, "operator-supplied");
        assertTrue(result.killed());
        assertEquals(SubagentRun.Status.KILLED, result.finalStatus());

        SubagentRun fresh = Tx.run(() -> (SubagentRun) SubagentRun.findById(runId));
        assertEquals(SubagentRun.Status.KILLED, fresh.status);
        assertNotNull(fresh.endedAt);
    }

    @Test
    void theRunIsStoppedOnlyOnceItsKillIsCommittedThoughTheCallersTransactionIsStillOpen() throws Exception {
        var runId = runningRun("kill-order");
        var future = new CompletableFuture<Void>();
        SubagentRegistry.register(runId, future);
        var stopFlag = SubagentRegistry.callAsRun(runId, () -> SubagentRegistry.currentRun().stopFlag());
        var atStop = new CompletableFuture<SubagentRun.Status>();
        var atCancel = new CompletableFuture<SubagentRun.Status>();
        // Another thread's read, which sees committed rows alone, as the woken parent's does.
        future.whenComplete((_, _) -> atCancel.complete(RaceFixture.fork(() -> statusOf(runId)).join()));

        try (var _ = TurnCancellation.register(stopFlag, () -> atStop.complete(statusOf(runId)))) {
            Tx.run(() -> {
                assertTrue(SubagentRegistry.kill(runId, "operator-supplied").killed());
                assertEquals(SubagentRun.Status.KILLED, atCancel.getNow(null), "read as the run's waiter was released");
                assertEquals(SubagentRun.Status.KILLED, atStop.join(), "read as the run's stop flag was set");
            });
        }
        assertTrue(future.isCancelled());
    }

    @Test
    void aKillsReasonIsThereForTheRunsWaiterBeforeTheKillIsCommitted() {
        // A second kill that reads KILLED releases the waiter itself, perhaps before the first has stopped the run.
        var runId = runningRun("kill-reason");
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        var locked = new CountDownLatch(1);
        var reasonWhileTheKillWaits = RaceFixture.fork(() -> Tx.run(() -> {
            SubagentRun run = SubagentRun.findById(runId);
            run.label = "held";
            run.save();
            locked.countDown();
            RaceFixture.awaitASessionWaitingOnThisTransaction();
            return SubagentRegistry.killReason(runId);
        }));
        RaceFixture.awaitLatch(locked);

        assertTrue(SubagentRegistry.kill(runId, "an agent's words", "Killed by agent main").killed());
        assertEquals("Killed by agent main", reasonWhileTheKillWaits.join());
    }

    @Test
    void aRunWhoseKillCannotBeWrittenIsStoppedAllTheSame() {
        var runId = runningRun("kill-unwritten");
        var future = new CompletableFuture<Void>();
        SubagentRegistry.register(runId, future);
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = RaceFixture.fork(() -> Tx.run(() -> {
            SubagentRun run = SubagentRun.findById(runId);
            run.label = "held";
            run.save();
            locked.countDown();
            RaceFixture.awaitLatch(release);
            return null;
        }));
        try {
            RaceFixture.awaitLatch(locked);
            // H2 gives up on the held row after 2 s.
            assertThrows(PersistenceException.class, () -> SubagentRegistry.kill(runId, "operator-supplied"));
        } finally {
            release.countDown();
            holder.join();
        }

        assertTrue(future.isCancelled(), "the run's waiter is released");
        assertTrue(SubagentRegistry.isCancelled(runId), "the run stops at its next checkpoint");
        assertEquals(SubagentRun.Status.RUNNING, statusOf(runId), "the kill was not written");
    }

    private static SubagentRun.Status statusOf(Long runId) {
        return Tx.run(() -> ((SubagentRun) SubagentRun.findById(runId)).status);
    }

    private static Long runningRun(String name) {
        return Tx.run(() -> {
            var parent = AgentService.create(name + "-p", "openrouter", "gpt-4.1");
            var child = AgentService.create(name + "-c", "openrouter", "gpt-4.1");
            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = ConversationService.create(parent, "web", "u");
            run.childConversation = ConversationService.create(child, "subagent", null);
            run.save();
            return run.id;
        });
    }
}
