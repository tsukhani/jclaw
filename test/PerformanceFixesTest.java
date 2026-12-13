import models.Agent;
import models.Conversation;
import models.Task;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.ConfigService;
import services.ConversationService;
import services.TaskListQueryService;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests for the performance-critical-fixes proposal:
 * - the task list's LEFT JOIN FETCH: each row's agent comes with the list query, and a task with no agent stays in
 * - Transaction scope: a run releases its connection during the LLM call
 */
class PerformanceFixesTest extends TransactionalUnitTest {

    @BeforeEach
    void setup() throws InterruptedException {
        // Let background virtual threads (processQueueDrain, title generation)
        // spawned by prior AgentRunner.run() calls settle before wiping the DB.
        Thread.sleep(200);
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        llm.ProviderRegistry.refresh(); // clear stale provider cache from prior tests
    }

    @Test
    void theTaskListKeepsATaskWithNoAgentAndLoadsTheOthersAgentWithItsRow() {
        var agent = new Agent();
        agent.name = "task-test-agent";
        agent.modelProvider = "openrouter";
        agent.modelId = "gpt-4.1";
        agent.enabled = true;
        agent.save();
        var older = Instant.parse("2026-01-01T00:00:00Z");
        var withAgent = AppClock.callWith(Clock.fixed(older, ZoneOffset.UTC), () -> newTask("With agent", agent));
        var withoutAgent = AppClock.callWith(Clock.fixed(older.plusSeconds(60), ZoneOffset.UTC),
                () -> newTask("No agent", null));
        JPA.em().flush();
        JPA.em().clear();

        var listed = EntityFetches.of(Agent.class,
                () -> TaskListQueryService.query(null, null, null, null, null, null, null, null));

        assertEquals(List.of(withoutAgent, withAgent), listed.result().tasks().stream().map(t -> t.id).toList());
        assertEquals(2L, listed.result().total());
        assertEquals("task-test-agent", listed.result().tasks().get(1).agent.name);
        assertEquals(0L, listed.fetches(), "each row's agent must come with the list query, not a select per agent");
    }

    private static Long newTask(String name, Agent agent) {
        var task = new Task();
        task.name = name;
        task.agent = agent;
        task.type = Task.Type.IMMEDIATE;
        task.status = Task.Status.PENDING;
        task.save();
        return task.id;
    }

    /**
     * Verifies that {@code AgentRunner.run()}, when called from a virtual
     * thread (the webhook/queue-drain code path), does NOT hold a JDBC
     * connection during the LLM HTTP call.
     *
     * <p>On a virtual thread there is no Play request transaction, so each
     * {@code Tx.run()} block opens and commits its own short transaction.
     * Between the setup Tx.run() and the persistence Tx.run(), the LLM HTTP
     * call runs with no active transaction — verified by inspecting
     * HikariCP's active connection count from inside a mock HTTP server.
     *
     * <p>Note: when run() is called from a Play request thread, the
     * request transaction IS held across the full call (Tx.run piggybacks).
     * This test covers the virtual-thread path, which is the one that
     * matters for connection pool exhaustion under concurrent webhook load.
     */
    @Test
    void syncRunReleasesConnectionDuringLlmCall() throws Throwable {
        var llmHit = new CountDownLatch(1);
        var llmGate = new CountDownLatch(1);
        var activeConnectionsDuringLlm = new AtomicInteger(-1);

        var server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            var ds = play.db.DB.getDataSource("default");
            if (ds instanceof com.zaxxer.hikari.HikariDataSource hds) {
                activeConnectionsDuringLlm.set(hds.getHikariPoolMXBean().getActiveConnections());
            }
            llmHit.countDown();
            try { llmGate.await(10, TimeUnit.SECONDS); } catch (InterruptedException _) {}
            var body = """
                    {"choices":[{"index":0,"message":{"role":"assistant","content":"pong"},"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":1,"completion_tokens":1}}""";
            LlmReplyFixture.send(exchange, body);
        });
        server.start();
        var port = server.getAddress().getPort();

        // Set up provider config from the test thread (ConfigService.set uses
        // its own Tx.run internally, so these commit independently).
        ConfigService.set("provider.test-provider.baseUrl", "http://127.0.0.1:" + port);
        ConfigService.set("provider.test-provider.apiKey", "sk-test");
        ConfigService.set("provider.test-provider.models",
                "[{\"id\":\"test-model\",\"name\":\"Test\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        llm.ProviderRegistry.refresh();

        // Create agent + conversation in the test thread's Play-managed transaction.
        var agent = new Agent();
        agent.name = "tx-scope-agent";
        agent.modelProvider = "test-provider";
        agent.modelId = "test-model";
        agent.enabled = true;
        agent.save();
        var convo = ConversationService.create(agent, "web", "user1");

        // Commit and restart the Play request transaction so the virtual thread's
        // independent Tx.run() blocks can see the rows. Without this, H2's
        // snapshot isolation hides uncommitted rows from other connections.
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        // Record the IDs, then run on a virtual thread (simulating webhook path).
        // The virtual thread re-fetches by ID in its own transactions.
        var agentId = agent.id;
        var convoId = convo.id;

        // Capture the baseline connection count before spawning the AgentRunner
        // virtual thread. The test infrastructure holds connections we don't
        // control (the @tests HTTP request Play tx, the test-runner Job tx,
        // and this thread's own re-begun tx); measuring AgentRunner's
        // contribution as a delta from baseline keeps the assertion robust to
        // changes in framework threading. Pre-Loom, await() suspended the
        // HTTP request and released its connection, so baseline was 1. With
        // VT-aware await(), it blocks and the connection stays held for the
        // duration of the test method, raising baseline to 2.
        var ds = play.db.DB.getDataSource("default");
        int baseline = (ds instanceof com.zaxxer.hikari.HikariDataSource baselineHds)
                ? baselineHds.getHikariPoolMXBean().getActiveConnections() : -1;

        try {
            var testError = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            var testThread = Thread.ofVirtual().start(() -> {
                try {
                    // Re-fetch in an independent transaction (simulates the
                    // webhook path where entities come from their own Tx.run)
                    var a = Tx.run(() -> (Agent) Agent.findById(agentId));
                    var c = Tx.run(() -> (Conversation) Conversation.findById(convoId));

                    var result = agents.AgentRunner.run(a, c, "Hello");
                    assertNotNull(result, "run() should return a result");
                    assertEquals("pong", result.response());
                } catch (Throwable t) {
                    testError.set(t);
                    llmHit.countDown();
                } finally {
                    llmGate.countDown();
                }
            });

            assertTrue(llmHit.await(10, TimeUnit.SECONDS), "LLM request should arrive within 10s");
            if (testError.get() != null) throw testError.get();

            // --- THE KEY ASSERTION ---
            // AgentRunner.run on a virtual thread should add zero connections
            // to the pool during the LLM HTTP call: each Tx.run() block opens
            // and commits its own short transaction, with no JPA work in
            // between except the LLM call itself (which is pure HTTP). Any
            // delta above baseline means run() is leaking a JDBC connection.
            if (baseline >= 0) {
                var active = activeConnectionsDuringLlm.get();
                assertTrue(active <= baseline,
                        ("Expected no extra connections beyond test-infrastructure baseline of %d during the LLM call, " +
                         "but found %d — run() is leaking a JDBC connection").formatted(baseline, active));
            }

            llmGate.countDown();
            testThread.join(10_000);
            assertFalse(testThread.isAlive(), "run() should complete after LLM response");
            if (testError.get() != null) throw testError.get();

            Thread.sleep(300);
        } finally {
            server.stop(0);
        }
    }
}
