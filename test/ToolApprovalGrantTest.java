import jakarta.persistence.PersistenceException;
import models.Agent;
import models.Config;
import models.ToolApprovalGrant;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.Tx;
import utils.UniqueViolations;

import java.util.List;
import java.util.concurrent.CountDownLatch;

/** {@link ToolApprovalGrant#upsert}, the always-grant an approval tap persists (JCLAW-385). */
class ToolApprovalGrantTest extends UnitTest {

    private static final String TOOL = "grant_race_tool";

    @Test
    void anUpsertThatLosesTheInsertRaceKeepsTheFirstGrantAndLeavesItsCallersTransactionToCommit() {
        var agentId = newAgent();
        var holderInserted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = RaceFixture.fork(() -> Tx.run(() -> {
            var grant = new ToolApprovalGrant();
            grant.agent = Agent.findById(agentId);
            grant.toolName = TOOL;
            grant.grantingChannel = "slack";
            grant.grantingPeer = "C-FIRST";
            grant.save();
            holderInserted.countDown();
            RaceFixture.awaitLatch(release);
            return null;
        }));
        RaceFixture.awaitLatch(holderInserted);
        var callersKey = "jf1084.grant-race." + System.nanoTime();

        var caller = RaceFixture.fork(() -> Tx.run(() -> {
            ToolApprovalGrant.upsert(Agent.findById(agentId), TOOL, "telegram", "555");
            ConfigService.set(callersKey, "kept");
            return null;
        }));
        // Past the exists() check, which cannot see the holder's uncommitted row: held on it at the insert.
        RaceFixture.awaitInsertRunningInto("tool_approval_grant");
        release.countDown();
        holder.join();
        caller.join();

        assertEquals("kept", stored(callersKey), "the lost race left the caller's transaction to commit");
        assertEquals(List.of(TOOL + " slack C-FIRST"), grants(agentId));
    }

    @Test
    void aGrantStandsWhenItsCallersTransactionRollsBack() {
        var agentId = newAgent();

        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            ToolApprovalGrant.upsert(Agent.findById(agentId), TOOL, "telegram", "555");
            throw new IllegalStateException("the caller failed after the tap");
        }));

        assertEquals("the caller failed after the tap", thrown.getMessage());
        assertEquals(List.of(TOOL + " telegram 555"), grants(agentId));
    }

    @Test
    void aGrantIsVisibleToAnotherThreadBeforeItsCallerCommits() {
        var agentId = newAgent();

        var seenElsewhere = Tx.run(() -> {
            ToolApprovalGrant.upsert(Agent.findById(agentId), TOOL, "telegram", "555");
            return RaceFixture.fork(() -> Tx.run(() -> ToolApprovalGrant.exists(agentId, TOOL))).join();
        });

        assertTrue(seenElsewhere, "a gate check on another thread must not wait for the tapping turn to end");
    }

    @Test
    void anUpsertThatFailsForAnyReasonButACollisionThrows() {
        var ghost = new Agent();
        ghost.id = -1L;

        var thrown = assertThrows(PersistenceException.class,
                () -> ToolApprovalGrant.upsert(ghost, TOOL, "telegram", "555"));

        assertFalse(UniqueViolations.causedBy(thrown), "control: the failure is no duplicate key");
        assertEquals(List.of(), grants(-1L));
    }

    @Test
    void aGrantCoversOnlyItsOwnTool() {
        var agentId = newAgent();
        var other = "grant_other_tool";

        Tx.run(() -> { ToolApprovalGrant.upsert(Agent.findById(agentId), TOOL, "telegram", "555"); return null; });

        assertEquals(List.of(true, false), Tx.run(() -> List.of(
                ToolApprovalGrant.exists(agentId, TOOL), ToolApprovalGrant.exists(agentId, other))),
                "the agent's other tool is not granted");
        Tx.run(() -> { ToolApprovalGrant.upsert(Agent.findById(agentId), other, "slack", "C-SECOND"); return null; });
        assertEquals(List.of(other + " slack C-SECOND", TOOL + " telegram 555"), grants(agentId),
                "a grant on a second tool is a row of its own");
    }

    private static Long newAgent() {
        return Tx.run(() -> AgentService.create("grant-race-" + System.nanoTime(), "openrouter", "gpt-4.1").id);
    }

    private static List<String> grants(Long agentId) {
        return Tx.run(() -> ToolApprovalGrant.findByAgent(agentId).stream()
                .map(g -> g.toolName + " " + g.grantingChannel + " " + g.grantingPeer).toList());
    }

    private static String stored(String key) {
        return Tx.run(() -> {
            var config = Config.findByKey(key);
            return config == null ? null : config.value;
        });
    }
}
