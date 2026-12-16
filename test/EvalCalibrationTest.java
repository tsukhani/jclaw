import agents.ToolRegistry;
import models.Agent;
import models.AgentToolConfig;
import models.Task;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationService;
import services.Tx;
import services.evals.EvalCapture;
import services.evals.EvalCase;
import services.evals.EvalCheck;
import services.evals.EvalSuite;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-suite calibration of the eval agent (JCLAW-883): a suite declares the tools
 * it needs and capture grants exactly those before a sweep.
 *
 * <p>Without it a suite's pass rate depends on whatever the last sweep or the last
 * click in the agent editor left behind, which looks identical to a quality signal.
 *
 * <p>Everything here seeds and reads through {@code Tx.run}, which commits, because
 * {@code EvalCapture.calibrate} writes on its own committed transaction. A seed left
 * uncommitted fails with a foreign-key violation — the calibrating thread cannot see
 * it. That is the same visibility boundary the production bug fell foul of from the
 * other side: {@code Tx.run} joined the request's transaction, so the grants stayed
 * invisible to the sweep's virtual threads.
 */
class EvalCalibrationTest extends UnitTest {

    /**
     * JCLAW-894: these tests assert exactly which tools an agent is offered, which
     * reads the process-global registry. An earlier class that left a stub
     * published would change the answer — ToolSystemTest's four-tool stub does not
     * even contain datetime, which the first assertion below expects.
     */
    @BeforeEach
    void lockRegistry() {
        ToolRegistryFixture.canonicalForTest();
    }

    @AfterEach
    void unlockRegistry() {
        ToolRegistryFixture.release();
    }

    private static EvalSuite suiteNeeding(String... tools) {
        return new EvalSuite("calibration-fixture", "fixture", List.of(tools),
                List.of(new EvalCase("a-case", "hello", "a case",
                        List.of(EvalCheck.of(EvalCheck.Kind.CONTAINS_ALL, List.of("hi"))))));
    }

    private static Long seedAgent(String name) {
        return Tx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1").id);
    }

    private static void calibrate(EvalSuite suite, Long agentId) {
        Tx.run(() -> {
            EvalCapture.calibrate(suite, (Agent) Agent.findById(agentId));
            return null;
        });
    }

    private static List<String> grantedTo(Long agentId) {
        return Tx.run(() -> AgentToolConfig.findByAgent((Agent) Agent.findById(agentId)).stream()
                .filter(c -> c.enabled)
                .map(c -> c.handle())
                .sorted()
                .toList());
    }

    private static List<String> offeredTo(Long agentId) {
        return Tx.run(() -> ToolRegistry.getToolDefsForAgent((Agent) Agent.findById(agentId)).stream()
                .map(d -> d.function().name())
                .sorted()
                .toList());
    }

    /** A task of the kind a previous sweep's task_manager call would have left behind. */
    private static void seedTask(Long agentId, String name) {
        Tx.run(() -> {
            var task = new Task();
            task.agent = (Agent) Agent.findById(agentId);
            task.name = name;
            task.type = Task.Type.CRON;
            task.cronExpression = "0 0 9 * * 1-5";
            task.save();
            return null;
        });
    }

    private static long taskCountFor(Long agentId) {
        return Tx.run(() -> Task.count("agent = ?1", (Agent) Agent.findById(agentId)));
    }

    /** A conversation on {@code channel}, as a steered case's ({@code eval}) or the operator's own. */
    private static Long seedConversation(Long agentId, String channel) {
        return Tx.run(() -> ConversationService.create((Agent) Agent.findById(agentId), channel, "eval-capture").id);
    }

    private static List<Long> conversationsOf(Long agentId) {
        return Tx.run(() -> JPA.em()
                .createQuery("SELECT c.id FROM Conversation c WHERE c.agent.id = :agent ORDER BY c.id", Long.class)
                .setParameter("agent", agentId)
                .getResultList());
    }

    private static void drop(Long agentId) {
        var conversations = conversationsOf(agentId);
        if (!conversations.isEmpty()) Tx.run(() -> ConversationService.deleteByIds(conversations));
        Tx.run(() -> {
            var agent = (Agent) Agent.findById(agentId);
            if (agent != null) {
                AgentToolConfig.delete("agent = ?1", agent);
                agent.delete();
            }
            return null;
        });
    }

    @Test
    void grantsExactlyWhatTheSuiteDeclaresAndRevokesTheRest() {
        var id = seedAgent(Agent.EVALTEST_AGENT_NAME);
        try {
            calibrate(suiteNeeding("datetime", "web_search"), id);
            assertEquals(List.of("datetime", "web_search"), grantedTo(id));

            // A second suite needing less must REVOKE, not accumulate — otherwise a
            // sweep inherits reach from whichever suite ran before it.
            calibrate(suiteNeeding("datetime"), id);
            assertEquals(List.of("datetime"), grantedTo(id));

            // And the granted tool is genuinely reachable, not merely recorded.
            assertEquals(List.of("datetime"), offeredTo(id));
        } finally {
            drop(id);
        }
    }

    @Test
    void aSuiteDeclaringNoToolsLeavesTheAgentWithNone() {
        var id = seedAgent(Agent.EVALTEST_AGENT_NAME);
        try {
            calibrate(suiteNeeding("datetime"), id);
            calibrate(suiteNeeding(), id);

            assertTrue(grantedTo(id).isEmpty());
            assertTrue(offeredTo(id).isEmpty(),
                    "grounding and structured-output declare nothing and must reach nothing");
        } finally {
            drop(id);
        }
    }

    @Test
    void anAgentTheOperatorConfiguredIsNeverRewritten() {
        // Pointing capture at your own agent must not rewrite its configuration. The
        // suite's cases then fail naming the missing tool, which is the correct
        // outcome for an agent this code does not own.
        var id = seedAgent("operators-own-agent");
        try {
            seedTask(id, "operators-own-task");
            var conversation = seedConversation(id, "eval");
            calibrate(suiteNeeding("datetime", "web_search"), id);
            assertTrue(grantedTo(id).isEmpty(), "no grants were written to a non-eval agent");
            assertEquals(List.of(conversation), conversationsOf(id),
                    "a non-eval agent's conversations survive calibration, whatever their channel");
            // JCLAW-907 widened calibration to delete tasks. Deleting an operator's
            // scheduled work because they pointed capture at their own agent would be
            // far worse than the misconfiguration it punishes.
            assertEquals(1L, taskCountFor(id), "a non-eval agent's tasks must survive calibration");
        } finally {
            drop(id);
        }
    }

    @Test
    void aProvisionedAgentIsVisibleToTheTransactionThatCalibratesIt() {
        // JCLAW-906: ensureEvalAgent saved the new agent into the CALLER's transaction,
        // so calibrate's committed transaction could not see it and the AgentToolConfig
        // insert violated its foreign key. That rolled back the agent too, so the
        // failure was self-perpetuating — every retry took the same path, and
        // "auto-provisioned on first capture" was false in every doc promising it.
        //
        // Driven through provision() rather than ensureEvalAgent() on purpose: the
        // latter needs a 'main' agent to copy from, and whether one exists depends on the
        // classes this JVM ran before: several create one under that exact name.
        var agent = Tx.run(() -> EvalCapture.provision("openrouter", "gpt-4.1"));
        try {
            assertNotNull(agent, "provisioning must return a managed instance");

            // The property that was actually missing. Present-in-this-transaction was
            // always true; visible-from-another was not, and that is what calibrate
            // and every sweep thread need.
            var visibleElsewhere = Tx.run(
                    () -> Agent.findByName(Agent.EVALTEST_AGENT_NAME) != null);
            assertTrue(visibleElsewhere,
                    "a provisioned agent must be committed, not merely saved");

            // And the very next thing capture does must now succeed.
            calibrate(suiteNeeding("datetime"), agent.id);
            assertEquals(List.of("datetime"), grantedTo(agent.id));
        } finally {
            drop(agent.id);
        }
    }

    @Test
    void provisioningAndCalibrationStayCommittedWhenTheCallersTransactionRollsBack() {
        var id = new AtomicReference<Long>();
        try {
            var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
                var agent = EvalCapture.provision("openrouter", "gpt-4.1");
                id.set(agent.id);
                EvalCapture.calibrate(suiteNeeding("datetime"), agent);
                throw new IllegalStateException("roll the caller back");
            }));

            assertEquals("roll the caller back", thrown.getMessage());
            assertEquals(Agent.EVALTEST_AGENT_NAME, Tx.run(() -> ((Agent) Agent.findById(id.get())).name));
            assertEquals(List.of("datetime"), grantedTo(id.get()));
        } finally {
            if (id.get() != null) drop(id.get());
        }
    }

    @Test
    void aCalibrationThatFailsNamesTheStepAndCarriesItsCause() {
        // Never stored, so the grant's insert finds no agent row: the JCLAW-906 failure.
        var unstored = new Agent();
        unstored.id = Long.MAX_VALUE - 1092;
        unstored.name = Agent.EVALTEST_AGENT_NAME;

        var thrown = assertThrows(IllegalStateException.class,
                () -> Tx.run(() -> EvalCapture.calibrate(suiteNeeding("datetime"), unstored)));

        assertEquals("Could not calibrate the eval agent", thrown.getMessage());
        assertEquals(ConstraintViolationException.class, thrown.getCause().getClass(), () -> "cause: " + thrown.getCause());
    }

    @Test
    void calibrationClearsTasksLeftByAPreviousSweep() {
        // JCLAW-907: calibration reset the tool surface but not what the tools DID, so
        // consecutive sweeps of a suite whose cases create tasks each started from a
        // different world. Measured on 2026-07-31: fifteen sweeps of tool-selection
        // produced five different action sequences for one case, several of them the
        // agent correctly declining to duplicate a task its predecessor had created.
        var id = seedAgent(Agent.EVALTEST_AGENT_NAME);
        try {
            seedTask(id, "left-by-the-last-sweep");
            seedTask(id, "and-another");
            assertEquals(2L, taskCountFor(id), "guard: the fixture must actually have seeded state");

            calibrate(suiteNeeding("task_manager"), id);

            assertEquals(0L, taskCountFor(id),
                    "a sweep must not inherit the previous sweep's tasks");
            assertEquals(List.of("task_manager"), grantedTo(id),
                    "clearing task state must not disturb the tool grants");
        } finally {
            drop(id);
        }
    }

    @Test
    void calibrationDeletesTheConversationsADeadSteeredCaseLeftAndNoOther() {
        // JF-912: a steered case's conversation outlives its sweep only when the sweep died mid-turn.
        var id = seedAgent(Agent.EVALTEST_AGENT_NAME);
        try {
            var left = seedConversation(id, "eval");
            var running = seedConversation(id, "eval");
            var operators = seedConversation(id, "web");
            assertEquals(List.of(left, running, operators), conversationsOf(id), "guard: the fixture seeded all three");
            var agent = Tx.run(() -> (Agent) Agent.findById(id));
            long generation = ConversationQueue.tryAcquireOwnership(running,
                    new ConversationQueue.QueuedMessage("a running sweep's case", "eval", "eval-capture", agent),
                    new AtomicBoolean(false));
            try {
                assertTrue(ConversationQueue.isBusy(running), "guard: a turn owns the running case's conversation");
                calibrate(suiteNeeding("datetime"), id);
            } finally {
                ConversationQueue.releaseOwnership(running, generation);
            }

            assertEquals(List.of(running, operators), conversationsOf(id),
                    "the dead case's conversation is gone; a running case's and one on another channel are not");
        } finally {
            drop(id);
        }
    }
}
