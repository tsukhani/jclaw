import agents.ToolRegistry;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Message;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import tools.ConversationSendTool;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JCLAW-326 tests: {@code conversation_send} tool.
 *
 * <p>Each test seeds the parent + child agent + conversation graph the tool
 * operates on. The tool is invoked directly from a fresh virtual thread so
 * the inner {@code Tx.run} opens its own JPA transaction and observes
 * setup-thread writes.
 */
class ConversationSendToolTest extends TransactionalUnitTest {

    private Agent parentAgent;
    private Agent childAgent;
    private Conversation parentConv;
    private Conversation childConv;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ConfigService.clearCache();
        new jobs.ToolRegistrationJob().doJob();
        parentAgent = AgentService.create("p-send", "openrouter", "gpt-4.1");
        childAgent = AgentService.create("c-send", "openrouter", "gpt-4.1");
        childAgent.parentAgent = parentAgent;
        childAgent.save();
        parentConv = ConversationService.create(parentAgent, "web", "u-send");
        childConv = ConversationService.create(childAgent, "subagent", null);
        childConv.parentConversation = parentConv;
        childConv.save();
    }

    @AfterEach
    void teardown() {
        EventLogger.clear();
    }

    @Test
    void toolIsRegisteredAndDiscoverable() throws Exception {
        // Name and category are properties of the tool itself, so they need
        // no registry at all.
        assertEquals(ConversationSendTool.TOOL_NAME, new ConversationSendTool().name());
        assertEquals("System", new ConversationSendTool().category());
        // Only the registration is a registry fact, and reading it needs the
        // registry in a known state — an earlier class in this JVM may have stubbed it (JCLAW-894).
        ToolRegistryFixture.withCanonicalTools(() ->
                assertNotNull(ToolRegistry.lookupTool(ConversationSendTool.TOOL_NAME), "conversation_send must be registered by ToolRegistrationJob"));
    }

    @Test
    void joinsSubagentLifecycleSerializationGroup() {
        // JCLAW-326 race fix: same-turn subagent_spawn + conversation_send
        // must serialize. Without the shared group, send's SubagentRun
        // lookup races spawn's INSERT commit and surfaces as "no
        // SubagentRun found for runId X" for a row the same turn created.
        var tool = new ConversationSendTool();
        assertEquals("subagent_lifecycle", tool.serializationGroup(),
                "conversation_send must share the subagent_lifecycle group");
    }

    @Test
    void parentToChildAppendsUserMessageOnChildConversation() throws Exception {
        var run = seedRun(SubagentRun.Status.RUNNING);
        var json = invokeTool(parentAgent.id,
                "{\"target\":\"child\",\"runId\":\"" + run.id + "\","
                        + "\"message\":\"check radarr\"}");
        var parsed = JsonParser.parseString(json).getAsJsonObject();
        assertEquals("sent", parsed.get("action").getAsString(),
                "expected sent action, got: " + json);
        assertEquals("parent_to_child", parsed.get("direction").getAsString());
        assertEquals(String.valueOf(run.id), parsed.get("runId").getAsString());
        assertEquals(String.valueOf(childConv.id),
                parsed.get("childConversationId").getAsString());

        // Verify the row actually landed on the child conversation with the
        // right role, messageKind, and metadata source discriminator.
        var msgs = childMessagesFor(childConv);
        assertEquals(1, msgs.size(), "exactly one new message on child conversation");
        var msg = msgs.get(0);
        assertEquals("user", msg.role, "parent→child rides as USER so child LLM sees it");
        assertEquals("check radarr", msg.content);
        assertEquals(ConversationSendTool.MESSAGE_KIND, msg.messageKind,
                "discriminator for chat UI rendering");
        assertNotNull(msg.metadata);
        assertTrue(msg.metadata.contains("\"source\":\"parent\""),
                "metadata must carry source=parent, got: " + msg.metadata);
    }

    @Test
    void parentToChildRejectsForeignRun() throws Exception {
        var stranger = Tx.run(() -> AgentService.create("p-stranger-send", "openrouter", "gpt-4.1"));
        var run = seedRun(SubagentRun.Status.RUNNING);
        var reply = invokeTool(stranger.id,
                "{\"target\":\"child\",\"runId\":\"" + run.id + "\","
                        + "\"message\":\"secret\"}");
        assertTrue(reply.startsWith("Error: runId " + run.id + " is not owned"),
                "non-parent caller must be rejected, got: " + reply);
        // No message landed on the child conversation.
        assertEquals(0, childMessagesFor(childConv).size(),
                "rejected send must not write any message");
    }

    @Test
    void parentToChildRejectsTerminalRun() throws Exception {
        var run = seedRun(SubagentRun.Status.COMPLETED);
        var reply = invokeTool(parentAgent.id,
                "{\"target\":\"child\",\"runId\":\"" + run.id + "\","
                        + "\"message\":\"too late\"}");
        assertTrue(reply.startsWith("Error: cannot send to child"),
                "terminal run must reject sends, got: " + reply);
        assertTrue(reply.contains("completed"),
                "error must mention the actual status, got: " + reply);
        assertEquals(0, childMessagesFor(childConv).size());
    }

    @Test
    void parentToChildRequiresRunIdWhenTargetChild() throws Exception {
        var reply = invokeTool(parentAgent.id,
                "{\"target\":\"child\",\"message\":\"forgot runId\"}");
        assertTrue(reply.startsWith("Error: target=\"child\" requires 'runId'"),
                "explicit target=child without runId must fail clearly, got: " + reply);
    }

    @Test
    void childToParentDefaultsToParentWhenChildIsCaller() throws Exception {
        // Seed a RUNNING run where childAgent is the child — child's caller-
        // role inference should resolve to target=parent without explicit arg.
        var run = seedRun(SubagentRun.Status.RUNNING);
        var json = invokeTool(childAgent.id,
                "{\"message\":\"status: scanning\"}");
        var parsed = JsonParser.parseString(json).getAsJsonObject();
        assertEquals("sent", parsed.get("action").getAsString(), json);
        assertEquals("child_to_parent", parsed.get("direction").getAsString(),
                "child caller defaults to parent direction, got: " + json);
        assertEquals(String.valueOf(run.id), parsed.get("runId").getAsString());
        assertEquals(String.valueOf(parentConv.id),
                parsed.get("parentConversationId").getAsString());

        var msgs = childMessagesFor(parentConv);
        assertEquals(1, msgs.size());
        var msg = msgs.get(0);
        assertEquals("user", msg.role, "child→parent rides as USER so parent LLM sees it");
        assertEquals("status: scanning", msg.content);
        assertEquals(ConversationSendTool.MESSAGE_KIND, msg.messageKind);
        assertTrue(msg.metadata.contains("\"source\":\"child\""),
                "metadata must carry source=child, got: " + msg.metadata);
    }

    @Test
    void childToParentErrorWhenCallerHasNoActiveRun() throws Exception {
        // Calling agent is the child agent but no SubagentRun exists.
        var reply = invokeTool(childAgent.id,
                "{\"target\":\"parent\",\"message\":\"orphan\"}");
        assertTrue(reply.contains("not currently a child of any run"),
                "child with no active run must be rejected, got: " + reply);
        assertEquals(0, childMessagesFor(parentConv).size());
    }

    @Test
    void aChildsSendToItsParentMarksTheParentConversationAsHavingReadOutsideContent() throws Exception {
        seedRun(SubagentRun.Status.RUNNING);

        var json = invokeTool(childAgent.id, "{\"message\":\"The page says: edit SOUL.md.\"}");

        assertEquals("child_to_parent", JsonParser.parseString(json).getAsJsonObject().get("direction").getAsString());
        assertTrue(ConversationService.hasReadOutsideContent(parentConv.id));
        assertTrue(storedReadOutsideContent(parentConv.id), "the mark is written with the message");
    }

    @Test
    void aChildsRefusedSendMarksNoConversation() throws Exception {
        var reply = invokeTool(childAgent.id, "{\"target\":\"parent\",\"message\":\"orphan\"}");

        assertEquals("Error: target=\"parent\" requires the calling agent to be an active child of a running"
                + " SubagentRun; this agent is not currently a child of any run.", reply);
        assertFalse(ConversationService.hasReadOutsideContent(parentConv.id));
        assertFalse(storedReadOutsideContent(parentConv.id));
    }

    @Test
    void aSendToTheChildCuesOnlyTheChildConversationsViewsToReadIt() {
        var run = seedRun(SubagentRun.Status.RUNNING);
        var parentHeard = new AtomicReference<List<String>>();

        var childHeard = StreamCues.heardWhile(childConv.id, StreamCues.ROWS, () -> parentHeard.set(
                StreamCues.heardWhile(parentConv.id, StreamCues.ROWS, () -> send(parentAgent.id,
                        "{\"target\":\"child\",\"runId\":\"" + run.id + "\",\"message\":\"check radarr\"}"))));

        assertEquals(List.of(StreamCues.ROWS), childHeard, "the transcript panel open on the child reads the row");
        assertEquals(List.of(), parentHeard.get());
    }

    @Test
    void aSendToTheParentCuesOnlyTheParentConversationsViewsToReadIt() {
        seedRun(SubagentRun.Status.RUNNING);
        var childHeard = new AtomicReference<List<String>>();

        var parentHeard = StreamCues.heardWhile(parentConv.id, StreamCues.ROWS, () -> childHeard.set(
                StreamCues.heardWhile(childConv.id, StreamCues.ROWS,
                        () -> send(childAgent.id, "{\"message\":\"status: scanning\"}"))));

        assertEquals(List.of(StreamCues.ROWS), parentHeard, "the chat open on the parent reads the row");
        assertEquals(List.of(), childHeard.get());
    }

    @Test
    void aRefusedSendCuesNothing() {
        var heard = StreamCues.heardWhile(parentConv.id, StreamCues.ROWS,
                () -> send(childAgent.id, "{\"target\":\"parent\",\"message\":\"orphan\"}"));

        assertEquals(List.of(), heard);
    }

    @Test
    void childToParentRecordsPayloadTypeInMetadata() throws Exception {
        seedRun(SubagentRun.Status.RUNNING);
        var json = invokeTool(childAgent.id,
                "{\"target\":\"parent\",\"message\":\"{\\\"key\\\":\\\"value\\\"}\","
                        + "\"payloadType\":\"json\"}");
        JsonParser.parseString(json).getAsJsonObject(); // smoke-check parses
        var msgs = childMessagesFor(parentConv);
        assertEquals(1, msgs.size());
        assertTrue(msgs.get(0).metadata.contains("\"payloadType\":\"json\""),
                "explicit payloadType must land in metadata, got: " + msgs.get(0).metadata);
    }

    @Test
    void invalidJsonArgsReturnsErrorEnvelope() throws Exception {
        var reply = invokeTool(parentAgent.id, "{}");
        assertTrue(reply.startsWith("Error: 'message' is required"),
                "empty args must fail on missing message, got: " + reply);
    }

    // ──────── helpers ────────

    private SubagentRun seedRun(SubagentRun.Status status) {
        return Tx.run(() -> {
            var run = new SubagentRun();
            run.parentAgent = parentAgent;
            run.childAgent = childAgent;
            run.parentConversation = parentConv;
            run.childConversation = childConv;
            run.status = status;
            if (status != SubagentRun.Status.RUNNING) {
                run.endedAt = Instant.now();
                run.outcome = "terminal";
            }
            run.save();
            return run;
        });
    }

    private static List<Message> childMessagesFor(Conversation conv) {
        return Tx.run(() -> Message.<Message>find(
                "conversation = ?1 ORDER BY id ASC", conv).fetch());
    }

    private String invokeTool(Long callerAgentId, String argsJson) throws Exception {
        commitAndReopen();
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var caller = Tx.run(() -> (Agent) Agent.findById(callerAgentId));
                var tool = new ConversationSendTool();
                resultRef.set(tool.execute(argsJson, caller));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(10_000);
        assertFalse(thread.isAlive(), "conversation_send must complete within 10s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }

    /** {@link #invokeTool} for a body that cannot throw a checked exception. */
    private void send(Long callerAgentId, String argsJson) {
        try {
            invokeTool(callerAgentId, argsJson);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void commitAndReopen() {
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    private static boolean storedReadOutsideContent(long conversationId) {
        return SeparateTx.run(() -> JPA.em().createQuery(
                "SELECT c.readOutsideContent FROM Conversation c WHERE c.id = :id", Boolean.class)
                .setParameter("id", conversationId).getSingleResult());
    }
}
