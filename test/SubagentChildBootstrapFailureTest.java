import agents.ToolContext;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import mcp.McpAllowlist;
import models.Agent;
import models.Conversation;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.SubagentRegistry;
import services.Tx;
import tools.SubagentSpawnTool;
import utils.CircuitBreakers;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * JF-1094: a child agent whose row, or a grant its creation writes, fails in the database refuses that spawn with the
 * tool's own error, and a batch skips that child and goes on (JCLAW-823), rather than the transaction the failure
 * doomed failing the whole call. A plain {@link UnitTest}: the spawn's {@code Tx.run} must open its own transaction, as
 * on a turn's thread, where a class transaction would be joined and never throw.
 */
class SubagentChildBootstrapFailureTest extends UnitTest {

    private static final String REFUSAL = "Error: failed to create child agent: ";
    private static final String HINT =
            "children run in parallel; collect them all with one subagent_yield using runIds (or all=true)";
    private static final String TASK_A = "Research topic alpha.";
    private static final String TASK_B = "Research topic beta.";
    private static final String MODEL = "bootstrap-failure-model";

    private @Nullable HttpServer llmServer;
    private @Nullable String provider;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
    }

    @AfterEach
    void putBack() {
        McpAllowlist.failNewAgentGrantsForTest(0);
        if (llmServer != null) llmServer.stop(0);
        if (provider != null) {
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + provider + suffix);
            }
            ProviderRegistry.refresh();
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        }
    }

    @Test
    void aSingleSpawnWhoseChildTheDatabaseRefusesReturnsTheRefusalAndLeavesNoChild() {
        // The child is named after its parent plus a suffix, which takes it past Agent.name's 255 characters.
        var parent = parent("p".repeat(250));
        var conv = conversationOf(parent);

        var result = spawn(parent, conv, "{\"task\":\"" + TASK_A + "\"}");

        assertEquals(REFUSAL + childInsertFailure(parent), result);
        assertEquals(0L, children(parent));
    }

    @Test
    void aBatchWhoseChildrenTheDatabaseRefusesListsEveryTaskAsSkippedAndLeavesNoChild() {
        var parent = parent("b".repeat(250));
        var conv = conversationOf(parent);

        var result = spawn(parent, conv, "{\"tasks\":[\"" + TASK_A + "\",\"" + TASK_B + "\"]}");

        var refusal = REFUSAL + childInsertFailure(parent);
        assertEquals(skippedBatch(Map.of(TASK_A, refusal, TASK_B, refusal)), JsonParser.parseString(result));
        assertEquals(0L, children(parent));
    }

    @Test
    void aBatchWhoseChildsGrantsFailSkipsThatChildAndGoesOn() {
        var parent = parent("grant-parent");
        var conv = conversationOf(parent);
        var databaseFailure = assertThrows(RuntimeException.class, () -> Tx.run(() -> JPA.em()
                .createNativeQuery("SELECT * FROM mcp_grant_unwritable_in_test").getResultList())).getMessage();

        McpAllowlist.failNewAgentGrantsForTest(2);
        var result = spawn(parent, conv, "{\"tasks\":[\"" + TASK_A + "\",\"" + TASK_B + "\"]}");

        assertEquals(skippedBatch(Map.of(TASK_A, REFUSAL + databaseFailure, TASK_B, REFUSAL + databaseFailure)),
                JsonParser.parseString(result));
        assertEquals(0L, children(parent));
    }

    @Test
    void aBatchWhoseFirstChildsGrantsFailStillStartsTheNextChild() throws Exception {
        var stub = stubProvider();
        var parent = Tx.run(() -> AgentService.create("grant-next-parent", stub, MODEL, null, null, false));
        var conv = conversationOf(parent);
        var databaseFailure = assertThrows(RuntimeException.class, () -> Tx.run(() -> JPA.em()
                .createNativeQuery("SELECT * FROM mcp_grant_unwritable_in_test").getResultList())).getMessage();

        McpAllowlist.failNewAgentGrantsForTest(1);
        var result = spawn(parent, conv, "{\"tasks\":[\"" + TASK_A + "\",\"" + TASK_B + "\"]}");

        List<SubagentRun> runs = Tx.run(() -> SubagentRun.find("parentAgent.id = ?1", parent.id).fetch());
        assertEquals(1, runs.size(), result);
        var runId = runs.getFirst().id;
        assertEquals(batch(List.of(String.valueOf(runId)), Map.of(TASK_A, REFUSAL + databaseFailure)),
                JsonParser.parseString(result));
        assertEquals(1L, children(parent));
        assertEquals(SubagentRun.Status.COMPLETED, awaitEnded(runId));
    }

    private static Agent parent(String name) {
        return Tx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1", null, null, false));
    }

    private static Conversation conversationOf(Agent parent) {
        return Tx.run(() -> ConversationService.create(Agent.findById(parent.id), "web", "u-bootstrap-failure"));
    }

    private static String spawn(Agent parent, Conversation conv, String args) {
        return ToolContext.withConversation(conv.id,
                () -> new SubagentSpawnTool().execute(args, Tx.run(() -> (Agent) Agent.findById(parent.id))));
    }

    private static long children(Agent parent) {
        return Tx.run(() -> Agent.count("parentAgent.id = ?1", parent.id));
    }

    /**
     * The database's answer to an insert of a child of {@code parent}, named as a spawn names one. H2 quotes a value too
     * long for its column by its first 80 characters and its length, so a spawn's child draws the same answer.
     */
    private static String childInsertFailure(Agent parent) {
        var childName = parent.name + "-sub-" + Long.toString(System.nanoTime(), 36);
        return assertThrows(RuntimeException.class, () -> Tx.run(() -> AgentService.create(childName,
                parent.modelProvider, parent.modelId, parent.thinkingMode, "Subagent of " + parent.name, false,
                Agent.findById(parent.id)))).getMessage();
    }

    /** The batch's reply when no child started: every task listed as skipped with its reason. */
    private static JsonObject skippedBatch(Map<String, String> reasons) {
        return batch(List.of(), reasons);
    }

    /** The batch's reply: the runs it started, and each task it skipped with its reason. */
    private static JsonObject batch(List<String> runIds, Map<String, String> reasons) {
        var expected = new JsonObject();
        var ids = new JsonArray();
        runIds.forEach(ids::add);
        expected.add("run_ids", ids);
        expected.addProperty("count", runIds.size());
        expected.addProperty("status", "RUNNING");
        var skipped = new JsonObject();
        reasons.forEach(skipped::addProperty);
        expected.add("skipped", skipped);
        expected.addProperty("skipped_count", reasons.size());
        expected.addProperty("hint", HINT);
        return expected;
    }

    /** A provider of this test's own on a loopback model stub, which answers every call with one reply. */
    private String stubProvider() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> LlmReplyFixture.send(exchange, """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":5}}"""));
        server.start();
        llmServer = server;
        var name = "bootstrap-failure-" + UUID.randomUUID().toString().substring(0, 8);
        provider = name;
        ConfigService.set("provider." + name + ".baseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
        ConfigService.set("provider." + name + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"Stub\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        // refresh() returns at once while another thread's refresh runs, and that one may predate these writes.
        for (var i = 0; i < 50 && ProviderRegistry.get(name) == null; i++) {
            ProviderRegistry.refresh();
            if (ProviderRegistry.get(name) == null) Thread.sleep(20);
        }
        assertNotNull(ProviderRegistry.get(name), "test precondition: the stub provider must register");
        return name;
    }

    /** The run's status once it has ended and left the registry, which it does in its thread's {@code finally}. */
    private static SubagentRun.Status awaitEnded(Long runId) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        SubagentRun.Status status;
        do {
            status = Tx.run(() -> SubagentRun.<SubagentRun>findById(runId).status);
            if (status != SubagentRun.Status.RUNNING && !SubagentRegistry.activeRunIds().contains(runId)) return status;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        return fail("run " + runId + " did not end within 10s; last status " + status);
    }
}
