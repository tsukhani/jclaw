import agents.ToolContext;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.DoomedTransaction;
import services.EventLogger;
import services.SubagentRegistry;
import services.Tx;
import tools.AgentSpawnTool;
import tools.SubagentSpawnTool;
import tools.SubagentSpawnTool.ChildSetupStep;
import utils.CircuitBreakers;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * JF-1094, JF-1215: a child whose agent row, a grant its creation writes, a later setup write or its run row fails in
 * the database refuses that spawn with the tool's own error, and a batch skips that child and goes on (JCLAW-823),
 * rather than the transaction the failure doomed failing the whole call. A plain {@link UnitTest}: the spawn's
 * {@code Tx.run} must open its own transaction, as on a turn's thread, where a class transaction would be joined and
 * never throw.
 */
class SubagentChildBootstrapFailureTest extends UnitTest {

    private static final String REFUSAL = "Error: failed to create child agent: ";
    private static final String HINT =
            "children run in parallel; collect them all with one subagent_yield using runIds (or all=true)";
    private static final String TASK_A = "Research topic alpha.";
    private static final String TASK_B = "Research topic beta.";
    private static final String MODEL = "bootstrap-failure-model";
    /** The statement the setup seam fails a step with; a refused child's reason quotes the database's answer. */
    private static final String SETUP_FAILURE_QUERY = "SELECT * FROM child_setup_unwritable_in_test";

    private @Nullable HttpServer llmServer;
    private @Nullable String provider;
    private @Nullable Long parentWithWorkspace;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
    }

    @AfterEach
    void putBack() throws InterruptedException {
        McpAllowlist.failNewAgentGrantsForTest(0);
        SubagentSpawnTool.failChildSetupStepForTest(null, 0);
        SubagentSpawnTool.doomChildSetupForTest(0);
        SubagentSpawnTool.failChildDiscardForTest(0);
        try {
            // A run still calling the stub would find it gone.
            List<Long> started = Tx.run(() -> JPA.em().createQuery("SELECT r.id FROM SubagentRun r", Long.class)
                    .getResultList());
            for (var runId : started) awaitEnded(runId);
            if (parentWithWorkspace != null) {
                var id = parentWithWorkspace;
                Tx.run(() -> {
                    Agent parent = Agent.findById(id);
                    if (parent != null) AgentService.delete(parent);
                });
            }
        } finally {
            if (llmServer != null) llmServer.stop(0);
            if (provider != null) {
                for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                    ConfigService.delete("provider." + provider + suffix);
                }
                ProviderRegistry.refresh();
                CircuitBreakers.remove(LlmResilience.breakerName(provider));
            }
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

    static Stream<Arguments> bootstrapSteps() {
        return Stream.of(
                Arguments.of(ChildSetupStep.TOOL_RESTRICTIONS, "fresh",
                        "Error: failed to copy the parent's tool restrictions to the child agent: "),
                Arguments.of(ChildSetupStep.SHELL, "fresh",
                        "Error: failed to grant the child agent its parent's shell: "),
                Arguments.of(ChildSetupStep.MCP_TOOLS, "fresh",
                        "Error: failed to grant the child agent its parent's MCP tools: "),
                // The union runs only for a child that inherits its parent's context.
                Arguments.of(ChildSetupStep.ENABLED_TOOLS, "inherit",
                        "Error: failed to give the child agent its parent's enabled tools: "),
                Arguments.of(ChildSetupStep.CONVERSATION, "fresh", "Error: failed to create the child conversation: "));
    }

    @ParameterizedTest
    @MethodSource("bootstrapSteps")
    void aBatchWhoseFirstChildFailsASetupStepSkipsThatChildAndStartsTheNext(ChildSetupStep step, String context,
                                                                           String refusal) throws Exception {
        var stub = stubProvider();
        var parent = Tx.run(() -> AgentService.create("step-parent", stub, MODEL, null, null, false));
        var conv = conversationOf(parent);
        // An inheriting batch summarizes the parent chat on the parent's model, and an empty chat gives no summary.
        Tx.run(() -> ConversationService.appendUserMessage(Conversation.findById(conv.id),
                "Compare topics alpha and beta."));

        SubagentSpawnTool.failChildSetupStepForTest(step, 1);
        var result = new AtomicReference<String>();
        var events = EventLogger.captureForTest(() -> result.set(spawn(parent, conv,
                "{\"tasks\":[\"" + TASK_A + "\",\"" + TASK_B + "\"],\"context\":\"" + context + "\"}")));

        var runIds = runIds(parent);
        assertEquals(1, runIds.size(), result.get());
        var reason = refusal + setupFailure();
        assertEquals(batch(List.of(String.valueOf(runIds.getFirst())), Map.of(TASK_A, reason)),
                JsonParser.parseString(result.get()));
        assertEquals(1L, children(parent));
        assertEquals(List.of(subagentError(parent, null, context, reason)), subagentErrors(events));
        assertEquals(SubagentRun.Status.COMPLETED, awaitEnded(runIds.getFirst()));
    }

    @Test
    void aBatchWhoseEveryChildFailsALaterStepStartsNoneAndListsEachAsSkipped() {
        var parent = parent("all-fail-parent");
        var conv = conversationOf(parent);

        SubagentSpawnTool.failChildSetupStepForTest(ChildSetupStep.CONVERSATION, 2);
        var result = new AtomicReference<String>();
        var events = EventLogger.captureForTest(() -> result.set(spawn(parent, conv,
                "{\"tasks\":[\"" + TASK_A + "\",\"" + TASK_B + "\"]}")));

        var reason = "Error: failed to create the child conversation: " + setupFailure();
        assertEquals(skippedBatch(Map.of(TASK_A, reason, TASK_B, reason)), JsonParser.parseString(result.get()));
        assertEquals(0L, children(parent));
        assertEquals(List.of(), runIds(parent));
        var skipped = subagentError(parent, null, "fresh", reason);
        assertEquals(List.of(skipped, skipped), subagentErrors(events));
    }

    @Test
    void aBatchWhoseFirstChildsSetupTransactionIsDoomedSkipsThatChildAndStartsTheNext() throws Exception {
        var stub = stubProvider();
        var parent = Tx.run(() -> AgentService.create("doom-parent", stub, MODEL, null, null, false));
        var conv = conversationOf(parent);

        SubagentSpawnTool.doomChildSetupForTest(1);
        var result = new AtomicReference<String>();
        var events = EventLogger.captureForTest(() -> result.set(spawn(parent, conv,
                "{\"tasks\":[\"" + TASK_A + "\",\"" + TASK_B + "\"]}")));

        var runIds = runIds(parent);
        assertEquals(1, runIds.size(), result.get());
        var reason = "Error: failed to set the child up: " + DoomedTransaction.MESSAGE;
        assertEquals(batch(List.of(String.valueOf(runIds.getFirst())), Map.of(TASK_A, reason)),
                JsonParser.parseString(result.get()));
        assertEquals(1L, children(parent));
        assertEquals(List.of(subagentError(parent, null, "fresh", reason)), subagentErrors(events));
        assertEquals(SubagentRun.Status.COMPLETED, awaitEnded(runIds.getFirst()));
    }

    @Test
    void aBatchWhoseFirstChildsRunFailsToRecordDeletesThatChildAndStartsTheNext() throws Exception {
        var stub = stubProvider();
        // With a workspace of its own, which deleting the refused child must leave in place.
        var parent = Tx.run(() -> AgentService.create("run-row-parent", stub, MODEL, null, null, true));
        parentWithWorkspace = parent.id;
        var conv = conversationOf(parent);

        SubagentSpawnTool.failChildSetupStepForTest(ChildSetupStep.RUN, 1);
        var result = new AtomicReference<String>();
        var events = EventLogger.captureForTest(() -> result.set(spawn(parent, conv,
                "{\"tasks\":[\"" + TASK_A + "\",\"" + TASK_B + "\"]}")));

        var runIds = runIds(parent);
        assertEquals(1, runIds.size(), result.get());
        var runId = runIds.getFirst();
        var reason = "Error: failed to record the child's run: " + setupFailure();
        assertEquals(batch(List.of(String.valueOf(runId)), Map.of(TASK_A, reason)),
                JsonParser.parseString(result.get()));
        assertEquals(1L, children(parent));
        Long runConversation = Tx.run(() -> SubagentRun.<SubagentRun>findById(runId).childConversation.id);
        assertEquals(List.of(runConversation), Tx.run(() -> JPA.em()
                .createQuery("SELECT c.id FROM Conversation c WHERE c.parentConversation.id = :parent", Long.class)
                .setParameter("parent", conv.id)
                .getResultList()));
        assertTrue(Files.isDirectory(AgentService.workspacePath(parent.name)),
                "deleting the refused child must leave its parent's workspace");
        var deleted = events.stream().filter(e -> "Agent deleted".equals(e.message())).map(e -> e.agentId()).toList();
        assertEquals(1, deleted.size(), deleted.toString());
        assertEquals(List.of(subagentError(parent, deleted.getFirst(), "fresh", reason)), subagentErrors(events));
        assertEquals(SubagentRun.Status.COMPLETED, awaitEnded(runId));
    }

    @Test
    void aBatchWhoseRefusedChildCannotBeDeletedWarnsNamingItAndStartsTheNext() throws Exception {
        var stub = stubProvider();
        var parent = Tx.run(() -> AgentService.create("discard-parent", stub, MODEL, null, null, false));
        var conv = conversationOf(parent);

        SubagentSpawnTool.failChildSetupStepForTest(ChildSetupStep.RUN, 1);
        SubagentSpawnTool.failChildDiscardForTest(1);
        var result = new AtomicReference<String>();
        var events = EventLogger.captureForTest(() -> result.set(spawn(parent, conv,
                "{\"tasks\":[\"" + TASK_A + "\",\"" + TASK_B + "\"]}")));

        var runIds = runIds(parent);
        assertEquals(1, runIds.size(), result.get());
        var runId = runIds.getFirst();
        var reason = "Error: failed to record the child's run: " + setupFailure();
        assertEquals(batch(List.of(String.valueOf(runId)), Map.of(TASK_A, reason)),
                JsonParser.parseString(result.get()));
        Long runChild = Tx.run(() -> SubagentRun.<SubagentRun>findById(runId).childAgent.id);
        List<Agent> stayed = Tx.run(() -> Agent.find("parentAgent.id = ?1 and id <> ?2", parent.id, runChild).fetch());
        assertEquals(1, stayed.size());
        var refused = stayed.getFirst();
        assertEquals(List.of("Child agent '%s' (id %d) stays: its run failed to record, and deleting it failed: %s"
                .formatted(refused.name, refused.id, setupFailure())), subagentWarnings(events));
        assertEquals(List.of(subagentError(parent, refused.name, "fresh", reason)), subagentErrors(events));
        assertEquals(SubagentRun.Status.COMPLETED, awaitEnded(runId));
    }

    @Test
    void aSingleSpawnWhoseChildConversationFailsReturnsTheRefusalAndLeavesNoChild() {
        var parent = parent("single-step-parent");
        var conv = conversationOf(parent);

        SubagentSpawnTool.failChildSetupStepForTest(ChildSetupStep.CONVERSATION, 1);
        var result = spawn(parent, conv, "{\"task\":\"" + TASK_A + "\"}");

        assertEquals("Error: failed to create the child conversation: " + setupFailure(), result);
        assertEquals(0L, children(parent));
        assertEquals(List.of(), runIds(parent));
    }

    @Test
    void aSingleSpawnWhoseRunFailsToRecordReturnsTheRefusalAndDeletesTheChild() {
        var parent = parent("single-run-parent");
        var conv = conversationOf(parent);

        SubagentSpawnTool.failChildSetupStepForTest(ChildSetupStep.RUN, 1);
        var result = spawn(parent, conv, "{\"task\":\"" + TASK_A + "\"}");

        assertEquals("Error: failed to record the child's run: " + setupFailure(), result);
        assertEquals(0L, children(parent));
        assertEquals(List.of(), runIds(parent));
        assertEquals(0L, (long) Tx.run(() -> Conversation.count("parentConversation.id = ?1", conv.id)));
    }

    @Test
    void aHandOffWhoseRunFailsToRecordReturnsTheRefusalAndDeletesOnlyItsConversation() throws Exception {
        var stub = stubProvider();
        var caller = Tx.run(() -> AgentService.create("handoff-caller", stub, MODEL, null, null, false));
        var callee = Tx.run(() -> AgentService.create("handoff-callee", stub, MODEL, null, null, false));
        var conv = conversationOf(caller);

        SubagentSpawnTool.failChildSetupStepForTest(ChildSetupStep.RUN, 1);
        var result = OwnerTagFixture.inChat(true, conv.id, () -> ToolContext.withConversation(conv.id,
                () -> new AgentSpawnTool().execute("{\"agent\":\"handoff-callee\",\"task\":\"" + TASK_A + "\"}",
                        Tx.run(() -> (Agent) Agent.findById(caller.id)))));

        assertEquals("Error: failed to record the child's run: " + setupFailure(), result);
        assertEquals(List.of(), runIds(caller));
        assertEquals(0L, (long) Tx.run(() -> Conversation.count("agent.id = ?1", callee.id)));
        // The operator's agent and the caller's chat stay.
        assertEquals("handoff-callee", Tx.run(() -> Agent.<Agent>findById(callee.id).name));
        assertEquals(List.of(conv.id), Tx.run(() -> JPA.em()
                .createQuery("SELECT c.id FROM Conversation c WHERE c.agent.id = :caller", Long.class)
                .setParameter("caller", caller.id)
                .getResultList()));
    }

    @Test
    void aBatchWithNoFailureStartsEveryChildAndSkipsNone() throws Exception {
        var stub = stubProvider();
        var parent = Tx.run(() -> AgentService.create("success-parent", stub, MODEL, null, null, false));
        var conv = conversationOf(parent);

        var result = new AtomicReference<String>();
        var events = EventLogger.captureForTest(() -> result.set(spawn(parent, conv,
                "{\"tasks\":[\"" + TASK_A + "\",\"" + TASK_B + "\"]}")));

        var runIds = runIds(parent);
        assertEquals(2, runIds.size(), result.get());
        assertEquals(batch(runIds.stream().map(String::valueOf).toList(), Map.of()),
                JsonParser.parseString(result.get()));
        assertEquals(2L, children(parent));
        assertEquals(List.of(), subagentErrors(events));
        for (var runId : runIds) assertEquals(SubagentRun.Status.COMPLETED, awaitEnded(runId));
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

    /** The parent's runs, in the order the spawn recorded them. */
    private static List<Long> runIds(Agent parent) {
        return Tx.run(() -> JPA.em()
                .createQuery("SELECT r.id FROM SubagentRun r WHERE r.parentAgent.id = :parent ORDER BY r.id",
                        Long.class)
                .setParameter("parent", parent.id)
                .getResultList());
    }

    /** The database's answer to the setup seam's statement, which is what a refused child's reason quotes. */
    private static String setupFailure() {
        return assertThrows(RuntimeException.class,
                () -> Tx.run(() -> JPA.em().createNativeQuery(SETUP_FAILURE_QUERY).getResultList())).getMessage();
    }

    /** The details of the SUBAGENT_ERROR a batch logs for a child it skipped, naming the child it made, if any. */
    private static JsonObject subagentError(Agent parent, @Nullable String child, String context, String reason) {
        var expected = new JsonObject();
        expected.addProperty("parent_agent_id", parent.name);
        expected.add("child_agent_id", child == null ? JsonNull.INSTANCE : new JsonPrimitive(child));
        expected.add("run_id", JsonNull.INSTANCE);
        expected.addProperty("mode", "session");
        expected.addProperty("context", context);
        expected.add("outcome", JsonNull.INSTANCE);
        expected.addProperty("reason", reason);
        return expected;
    }

    private static List<JsonElement> subagentErrors(List<EventLogger.Captured> events) {
        return events.stream()
                .filter(e -> EventLogger.SUBAGENT_ERROR.equals(e.category()))
                .map(e -> JsonParser.parseString(e.details()))
                .toList();
    }

    private static List<String> subagentWarnings(List<EventLogger.Captured> events) {
        return events.stream()
                .filter(e -> "WARN".equals(e.level()) && SubagentSpawnTool.SUBAGENT_CHANNEL.equals(e.category()))
                .map(EventLogger.Captured::message)
                .toList();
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

    /** The batch's reply: the runs it started, and each task it skipped with its reason, when it skipped any. */
    private static JsonObject batch(List<String> runIds, Map<String, String> reasons) {
        var expected = new JsonObject();
        var ids = new JsonArray();
        runIds.forEach(ids::add);
        expected.add("run_ids", ids);
        expected.addProperty("count", runIds.size());
        expected.addProperty("status", "RUNNING");
        if (!reasons.isEmpty()) {
            var skipped = new JsonObject();
            reasons.forEach(skipped::addProperty);
            expected.add("skipped", skipped);
            expected.addProperty("skipped_count", reasons.size());
        }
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
