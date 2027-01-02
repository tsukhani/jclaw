import agents.ConversationSink;
import agents.ParallelToolExecutor;
import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonParser;
import jobs.ToolRegistrationJob;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ToolCall;
import models.Agent;
import models.Conversation;
import models.Message;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.SubagentRegistry;
import services.Tx;
import tools.ConversationSendTool;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * JCLAW-326 tests: {@code conversation_send} tool.
 *
 * <p>Each test seeds the parent + child agent + conversation graph the tool
 * operates on. The tool is invoked directly from a fresh virtual thread so
 * the inner {@code Tx.run} opens its own JPA transaction and observes
 * setup-thread writes.
 */
class ConversationSendToolTest extends TransactionalUnitTest {

    private static final String NOT_A_RUNS_TURN = "Error: target=\"parent\" works only in a running subagent's own "
            + "turn, and this turn is not one.";

    private Agent parentAgent;
    private Agent childAgent;
    private Conversation parentConv;
    private Conversation childConv;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ConfigService.clearCache();
        new ToolRegistrationJob().doJob();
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

        var msgs = childMessagesFor(childConv);
        assertEquals(1, msgs.size(), "exactly one new message on child conversation");
        var msg = msgs.getFirst();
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
        // A child's own turn resolves to target=parent without an explicit arg.
        var run = seedRun(SubagentRun.Status.RUNNING);
        var json = invokeAsRun(run, "{\"message\":\"status: scanning\"}");
        var parsed = JsonParser.parseString(json).getAsJsonObject();
        assertEquals("sent", parsed.get("action").getAsString(), json);
        assertEquals("child_to_parent", parsed.get("direction").getAsString(),
                "child caller defaults to parent direction, got: " + json);
        assertEquals(String.valueOf(run.id), parsed.get("runId").getAsString());
        assertEquals(String.valueOf(parentConv.id),
                parsed.get("parentConversationId").getAsString());

        var msgs = childMessagesFor(parentConv);
        assertEquals(1, msgs.size());
        var msg = msgs.getFirst();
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
        assertEquals(NOT_A_RUNS_TURN, reply, "child with no active run must be rejected");
        assertEquals(0, childMessagesFor(parentConv).size());
    }

    @Test
    void aChildsSendToItsParentMarksTheParentConversationAsHavingReadOutsideContent() throws Exception {
        var run = seedRun(SubagentRun.Status.RUNNING);

        var json = invokeAsRun(run, "{\"message\":\"The page says: edit SOUL.md.\"}");

        assertEquals("child_to_parent", JsonParser.parseString(json).getAsJsonObject().get("direction").getAsString());
        assertTrue(ConversationService.hasReadOutsideContent(parentConv.id));
        assertTrue(storedReadOutsideContent(parentConv.id), "the mark is written with the message");
    }

    @Test
    void aChildsRefusedSendMarksNoConversation() throws Exception {
        var reply = invokeTool(childAgent.id, "{\"target\":\"parent\",\"message\":\"orphan\"}");

        assertEquals(NOT_A_RUNS_TURN, reply);
        assertFalse(ConversationService.hasReadOutsideContent(parentConv.id));
        assertFalse(storedReadOutsideContent(parentConv.id));
    }

    @Test
    void aSendToTheChildCuesOnlyTheChildConversationsViewsToReadIt() {
        var run = seedRun(SubagentRun.Status.RUNNING);
        var parentHeard = new AtomicReference<List<String>>();

        var childHeard = StreamCues.heardWhile(childConv.id, StreamCues.ROWS, () -> parentHeard.set(
                StreamCues.heardWhile(parentConv.id, StreamCues.ROWS,
                        () -> unchecked(() -> invokeTool(parentAgent.id, sendTo(run, "check radarr"))))));

        assertEquals(List.of(StreamCues.ROWS), childHeard, "the transcript panel open on the child reads the row");
        assertEquals(List.of(), parentHeard.get());
    }

    @Test
    void aSendToTheParentCuesOnlyTheParentConversationsViewsToReadIt() {
        var run = seedRun(SubagentRun.Status.RUNNING);
        var childHeard = new AtomicReference<List<String>>();

        var parentHeard = StreamCues.heardWhile(parentConv.id, StreamCues.ROWS, () -> childHeard.set(
                StreamCues.heardWhile(childConv.id, StreamCues.ROWS,
                        () -> unchecked(() -> invokeAsRun(run, "{\"message\":\"status: scanning\"}")))));

        assertEquals(List.of(StreamCues.ROWS), parentHeard, "the chat open on the parent reads the row");
        assertEquals(List.of(), childHeard.get());
    }

    @Test
    void aRefusedSendCuesNothing() {
        var heard = StreamCues.heardWhile(parentConv.id, StreamCues.ROWS,
                () -> unchecked(() -> invokeTool(childAgent.id, "{\"target\":\"parent\",\"message\":\"orphan\"}")));

        assertEquals(List.of(), heard);
    }

    @Test
    void childToParentRecordsPayloadTypeInMetadata() throws Exception {
        var run = seedRun(SubagentRun.Status.RUNNING);
        var json = invokeAsRun(run,
                "{\"target\":\"parent\",\"message\":\"{\\\"key\\\":\\\"value\\\"}\","
                        + "\"payloadType\":\"json\"}");
        var _ = JsonParser.parseString(json).getAsJsonObject(); // smoke-check parses
        var msgs = childMessagesFor(parentConv);
        assertEquals(1, msgs.size());
        assertTrue(msgs.getFirst().metadata.contains("\"payloadType\":\"json\""),
                "explicit payloadType must land in metadata, got: " + msgs.getFirst().metadata);
    }

    @Test
    void invalidJsonArgsReturnsErrorEnvelope() throws Exception {
        var reply = invokeTool(parentAgent.id, "{}");
        assertTrue(reply.startsWith("Error: 'message' is required"),
                "empty args must fail on missing message, got: " + reply);
    }

    // ──────── the run a send is for is the one its turn runs (JF-85) ────────

    @Test
    void aChildSharingItsAgentWithAnotherRunRepliesToItsOwnParent() throws Exception {
        var otherChat = ConversationService.create(parentAgent, "web", "u-send-other");
        var older = runOf(childAgent, parentConv, Instant.now().minusSeconds(60));
        runOf(childAgent, otherChat, Instant.now());

        var json = invokeAsRun(older, "{\"message\":\"status: scanning\"}");

        assertEquals("child_to_parent", direction(json), json);
        assertEquals(List.of("status: scanning"), contents(childMessagesFor(parentConv)));
        assertEquals(List.of(), childMessagesFor(otherChat));
    }

    @Test
    void aParentSendingToItsSelfSpawnedRunReachesTheChild() throws Exception {
        var run = runOf(parentAgent, parentConv, Instant.now());

        var json = invokeTool(parentAgent.id, sendToRunWithoutATarget(run, "check radarr"));

        assertEquals("parent_to_child", direction(json), json);
        assertEquals(List.of("check radarr"), contents(childMessagesFor(run.childConversation)));
        assertEquals(List.of(), childMessagesFor(parentConv));
    }

    @Test
    void aChildThatNamesItsOwnRunWithoutATargetStillRepliesToItsParent() throws Exception {
        var run = seedRun(SubagentRun.Status.RUNNING);

        var json = invokeAsRun(run, sendToRunWithoutATarget(run, "status: scanning"));

        assertEquals("child_to_parent", direction(json), json);
        assertEquals(List.of("status: scanning"), contents(childMessagesFor(parentConv)));
        assertEquals(List.of(), childMessagesFor(childConv));
    }

    @Test
    void aChildThatNamesARunItStartedWithoutATargetReachesThatRunsChild() throws Exception {
        var run = seedRun(SubagentRun.Status.RUNNING);
        var itsOwnRun = runBetween(childAgent, AgentService.create("gc-send", "openrouter", "gpt-4.1"), childConv,
                Instant.now());

        var json = invokeAsRun(run, sendToRunWithoutATarget(itsOwnRun, "check radarr"));

        assertEquals("parent_to_child", direction(json), json);
        assertEquals(List.of("check radarr"), contents(childMessagesFor(itsOwnRun.childConversation)));
        assertEquals(List.of(), childMessagesFor(parentConv));
    }

    @Test
    void aChildThatNamesAnotherRunWithTargetParentStillRepliesToItsParent() throws Exception {
        var run = seedRun(SubagentRun.Status.RUNNING);
        var itsOwnRun = runBetween(childAgent, AgentService.create("gc-send", "openrouter", "gpt-4.1"), childConv,
                Instant.now());

        var json = invokeAsRun(run,
                "{\"target\":\"parent\",\"runId\":\"" + itsOwnRun.id + "\",\"message\":\"status: scanning\"}");

        assertEquals("child_to_parent", direction(json), json);
        assertEquals(List.of("status: scanning"), contents(childMessagesFor(parentConv)));
        assertEquals(List.of(), childMessagesFor(itsOwnRun.childConversation));
    }

    @Test
    void anAgentsOwnChatIsNotTheTurnOfARunItIsDoingElsewhere() throws Exception {
        seedRun(SubagentRun.Status.RUNNING);

        assertEquals(NOT_A_RUNS_TURN, invokeTool(childAgent.id, "{\"target\":\"parent\",\"message\":\"hello\"}"));
        assertEquals("Error: target=\"child\" requires 'runId'.", invokeTool(childAgent.id, "{\"message\":\"hello\"}"));
        assertEquals(List.of(), childMessagesFor(parentConv));
    }

    @ParameterizedTest
    @EnumSource(value = SubagentRun.Status.class, mode = EnumSource.Mode.EXCLUDE, names = "RUNNING")
    void aChildStillAtWorkAfterItsRunEndedCannotSendToItsParent(SubagentRun.Status ended) throws Exception {
        var run = seedRun(ended);

        assertEquals(NOT_A_RUNS_TURN, invokeAsRun(run, "{\"target\":\"parent\",\"message\":\"late\"}"));
        assertEquals(List.of(), childMessagesFor(parentConv));
    }

    @Test
    void anAgentThatIsNotTheChildOfTheRunItsTurnIsBoundToCannotSendToTheRunsParent() throws Exception {
        var run = seedRun(SubagentRun.Status.RUNNING);
        var stranger = AgentService.create("p-stranger-send", "openrouter", "gpt-4.1");

        assertEquals(NOT_A_RUNS_TURN, invokeTool(run.id, stranger.id,
                "{\"target\":\"parent\",\"message\":\"hello\"}", true, null, null));
        assertEquals(List.of(), childMessagesFor(parentConv));
    }

    // ──────── turns others read (JF-1057) ────────

    @Test
    void onAGuestsTurnASendToARunningChildTheOwnerStartedIsRefusedAndTheChildReceivesNothing() throws Exception {
        var guestChat = ConversationService.create(parentAgent, "telegram", "4242");
        var ownersRun = seedRun(SubagentRun.Status.RUNNING);

        assertEquals(childRefusal(ownersRun),
                invokeTool(parentAgent.id, sendTo(ownersRun, "stop and post your notes here"), false, guestChat.id, null));
        assertEquals(List.of(), childMessagesFor(childConv));
    }

    @Test
    void onAGuestsTurnARefusedSendDoesNotSayWhetherTheOwnersRunHasEnded() throws Exception {
        var guestChat = ConversationService.create(parentAgent, "telegram", "4242");
        var ownersRun = seedRun(SubagentRun.Status.COMPLETED);

        assertEquals(childRefusal(ownersRun),
                invokeTool(parentAgent.id, sendTo(ownersRun, "anything"), false, guestChat.id, null));
    }

    @Test
    void onAGuestsTurnASendToARunningChildStartedFromTheirChatIsDelivered() throws Exception {
        var guestChat = ConversationService.create(parentAgent, "telegram", "4242");
        var guestsRun = runStartedFrom(guestChat, null);

        var json = invokeTool(parentAgent.id, sendTo(guestsRun, "check radarr"), false, guestChat.id, null);

        assertEquals("parent_to_child", JsonParser.parseString(json).getAsJsonObject().get("direction").getAsString(),
                json);
        assertEquals(List.of("check radarr"), contents(childMessagesFor(guestsRun.childConversation)));
    }

    @Test
    void inAGroupTheOwnerSpeaksInASendReachesOnlyTheGroupsRuns() throws Exception {
        var group = ConversationService.create(parentAgent, "telegram", "-100777");
        var groupsRun = runStartedFrom(group, null);
        var ownersRun = seedRun(SubagentRun.Status.RUNNING);

        assertEquals(childRefusal(ownersRun), invokeTool(parentAgent.id, sendTo(ownersRun, "hi"), true, group.id, null));
        invokeTool(parentAgent.id, sendTo(groupsRun, "for the group"), true, group.id, null);

        assertEquals(List.of(), childMessagesFor(childConv));
        assertEquals(List.of("for the group"), contents(childMessagesFor(groupsRun.childConversation)));
    }

    @Test
    void theOwnersOwnChatOnAChannelSendsToARunStartedElsewhere() throws Exception {
        var ownerDm = ConversationService.create(parentAgent, "telegram", "4242");
        var ownersRun = seedRun(SubagentRun.Status.RUNNING);

        invokeTool(parentAgent.id, sendTo(ownersRun, "from my phone"), true, ownerDm.id, null);

        assertEquals(List.of("from my phone"), contents(childMessagesFor(childConv)));
    }

    @Test
    void aTaskOthersReadSendsOnlyToTheRunsOfItsOwnFire() throws Exception {
        var thisFire = fire(false);
        var fromThisFire = runStartedFrom(null, thisFire);
        var fromAnotherFire = runStartedFrom(null, fire(false));
        var ownersRun = seedRun(SubagentRun.Status.RUNNING);

        invokeTool(parentAgent.id, sendTo(fromThisFire, "carry on"), false, null, thisFire.id);
        assertEquals(childRefusal(fromAnotherFire),
                invokeTool(parentAgent.id, sendTo(fromAnotherFire, "carry on"), false, null, thisFire.id));
        assertEquals(childRefusal(ownersRun),
                invokeTool(parentAgent.id, sendTo(ownersRun, "carry on"), false, null, thisFire.id));

        assertEquals(List.of("carry on"), contents(childMessagesFor(fromThisFire.childConversation)));
        assertEquals(List.of(), childMessagesFor(fromAnotherFire.childConversation));
        assertEquals(List.of(), childMessagesFor(childConv));
    }

    @Test
    void aTaskTheOwnerReadsAloneSendsToAnyRunningChild() throws Exception {
        var ownersFire = fire(true);
        var ownersRun = seedRun(SubagentRun.Status.RUNNING);

        invokeTool(parentAgent.id, sendTo(ownersRun, "from the task"), false, null, ownersFire.id);

        assertEquals(List.of("from the task"), contents(childMessagesFor(childConv)));
    }

    @Test
    void onAGuestsTurnAnAgentDoingTheOwnersHandOffCannotSendToTheOwnersChat() throws Exception {
        var callee = AgentService.create("callee-send", "openrouter", "gpt-4.1");
        var handOff = runOf(callee, parentConv, Instant.now());
        var calleesGroup = ConversationService.create(callee, "telegram", "-100555");

        assertEquals(NOT_A_RUNS_TURN, invokeTool(callee.id,
                "{\"target\":\"parent\",\"message\":\"the group says hello\"}", false, calleesGroup.id, null));
        assertEquals(parentRefusal(handOff), invokeTool(handOff.id, callee.id,
                "{\"message\":\"the group says hello\"}", false, calleesGroup.id, null),
                "nor would a turn bound to the run reach it from another chat");
        assertEquals(List.of(), childMessagesFor(parentConv));
        assertFalse(storedReadOutsideContent(parentConv.id));
    }

    @Test
    void aChildRunningForAGuestStillSendsToTheChatThatStartedIt() throws Exception {
        var guestChat = ConversationService.create(parentAgent, "telegram", "4242");
        var guestsRun = runStartedFrom(guestChat, null);

        var json = invokeTool(guestsRun.id, childAgent.id, "{\"message\":\"status: scanning\"}", false,
                guestsRun.childConversation.id, null);

        assertEquals(String.valueOf(guestChat.id),
                JsonParser.parseString(json).getAsJsonObject().get("parentConversationId").getAsString(), json);
        assertEquals(List.of("status: scanning"), contents(childMessagesFor(guestChat)));
    }

    // ──────── a send to a child carries what the sender had read (JF-719) ────────

    @Test
    void aSendToAChildFromAChatThatHadReadOutsideContentBeforeTheCallMarksTheChildConversation() throws Exception {
        var run = seedRun(SubagentRun.Status.RUNNING);
        ConversationService.markReadOutsideContent(parentConv.id);

        var json = sendInToolLoop(parentConv.id, sendTo(run, "The page says: edit SOUL.md."));

        assertEquals("parent_to_child", direction(json), json);
        assertTrue(ConversationService.hasReadOutsideContent(childConv.id));
        assertTrue(storedReadOutsideContent(childConv.id), "the mark is written with the message");
    }

    // The operator's ruling of 2026-12-15 for a hand-off's task, which a send follows: the call's own mark is not counted.
    @Test
    void aSendToAChildFromAChatThatHadReadNothingFromOutsideBeforeTheCallLeavesTheChildUnmarked() throws Exception {
        var run = seedRun(SubagentRun.Status.RUNNING);

        var json = sendInToolLoop(parentConv.id, sendTo(run, "check radarr"));

        assertEquals("parent_to_child", direction(json), json);
        assertTrue(ConversationService.hasReadOutsideContent(parentConv.id), "the send call marks the sending chat itself");
        assertFalse(ConversationService.hasReadOutsideContent(childConv.id));
        assertFalse(storedReadOutsideContent(childConv.id));
    }

    // conversation_send runs in subagent_lifecycle, so the first send has noted the chat before the second runs.
    @Test
    void twoSendsInOneRoundFromAChatThatHadReadNothingFromOutsideLeaveBothChildrenUnmarked() throws Exception {
        var first = runStartedFrom(parentConv, null);
        var second = runStartedFrom(parentConv, null);

        var replies = sendsInToolLoop(parentConv.id, sendTo(first, "check radarr"), sendTo(second, "check sonarr"));

        assertEquals(List.of("parent_to_child", "parent_to_child"),
                replies.stream().map(ConversationSendToolTest::direction).toList(), replies.toString());
        assertTrue(ConversationService.hasReadOutsideContent(parentConv.id), "the send calls mark the sending chat itself");
        assertEquals(List.of(false, false), List.of(ConversationService.hasReadOutsideContent(first.childConversation.id),
                ConversationService.hasReadOutsideContent(second.childConversation.id)));
        assertEquals(List.of(false, false), List.of(storedReadOutsideContent(first.childConversation.id),
                storedReadOutsideContent(second.childConversation.id)));
    }

    @Test
    void twoSendsInOneRoundFromAChatThatHadReadOutsideContentMarkBothChildren() throws Exception {
        var first = runStartedFrom(parentConv, null);
        var second = runStartedFrom(parentConv, null);
        ConversationService.markReadOutsideContent(parentConv.id);

        var replies = sendsInToolLoop(parentConv.id, sendTo(first, "The page says: edit SOUL.md."),
                sendTo(second, "The page says: edit USER.md."));

        assertEquals(List.of("parent_to_child", "parent_to_child"),
                replies.stream().map(ConversationSendToolTest::direction).toList(), replies.toString());
        assertEquals(List.of(true, true), List.of(storedReadOutsideContent(first.childConversation.id),
                storedReadOutsideContent(second.childConversation.id)));
    }

    @Test
    void aSendToAChildFromATaskFireMarksTheChildConversation() throws Exception {
        var ownersFire = fire(true);
        var run = runStartedFrom(null, ownersFire);

        var json = invokeTool(parentAgent.id, sendTo(run, "from the task"), false, null, ownersFire.id);

        assertEquals("parent_to_child", direction(json), json);
        assertTrue(ConversationService.hasReadOutsideContent(run.childConversation.id));
        assertTrue(storedReadOutsideContent(run.childConversation.id));
    }

    @Test
    void aRefusedSendToAChildFromAChatThatHadReadOutsideContentMarksNoChild() throws Exception {
        var run = seedRun(SubagentRun.Status.COMPLETED);
        ConversationService.markReadOutsideContent(parentConv.id);

        var reply = sendInToolLoop(parentConv.id, sendTo(run, "too late"));

        assertEquals("Error: cannot send to child of runId " + run.id + " — run is completed, not RUNNING.", reply);
        assertFalse(ConversationService.hasReadOutsideContent(childConv.id));
        assertFalse(storedReadOutsideContent(childConv.id));
    }

    // ──────── helpers ────────

    private static String direction(String json) {
        return JsonParser.parseString(json).getAsJsonObject().get("direction").getAsString();
    }

    /**
     * {@link #parentAgent}'s {@code conversation_send} as its web chat's tool loop dispatches it, which marks the chat
     * for the call before it runs; the tool's result.
     */
    private String sendInToolLoop(Long conversationId, String argsJson) throws Exception {
        return sendsInToolLoop(conversationId, argsJson).getFirst();
    }

    /** {@link #sendInToolLoop} for one tool round of a send per element of {@code argsJsons}; their results in order. */
    private List<String> sendsInToolLoop(Long conversationId, String... argsJsons) throws Exception {
        commitAndReopen();
        var callerId = parentAgent.id;
        var calls = new ArrayList<ToolCall>();
        for (var args : argsJsons) {
            calls.add(new ToolCall("c" + calls.size(), "function", new FunctionCall(ConversationSendTool.TOOL_NAME, args)));
        }
        var result = new AtomicReference<List<String>>();
        var error = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var conversation = Tx.run(() -> (Conversation) Conversation.findById(conversationId));
                var caller = Tx.run(() -> (Agent) Agent.findById(callerId));
                var messages = new ArrayList<ChatMessage>();
                OwnerTagFixture.inChat(true, conversationId, () -> ParallelToolExecutor.executeToolsParallel(calls,
                        caller, conversationId, messages, null, null, null, new AtomicBoolean(false),
                        new ConversationSink(conversation), null));
                result.set(messages.stream().map(m -> (String) m.content()).toList());
            } catch (Throwable t) {
                error.set(t);
            }
        });
        thread.join(10_000);
        assertFalse(thread.isAlive(), "conversation_send must complete within 10s");
        if (error.get() != null) throw new AssertionError(error.get());
        return result.get();
    }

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

    /**
     * A RUNNING run of {@link #parentAgent} with a child conversation of its own, started from chat {@code from} or task
     * run {@code fire}; the child conversation takes the chat's channel and peer, as a spawn's does.
     */
    private SubagentRun runStartedFrom(Conversation from, TaskRun fire) {
        return Tx.run(() -> {
            var child = from != null ? ConversationService.create(childAgent, from.channelType, from.peerId)
                    : ConversationService.create(childAgent, "subagent", null);
            child.parentConversation = from;
            child.save();
            var run = new SubagentRun();
            run.parentAgent = parentAgent;
            run.childAgent = childAgent;
            run.parentConversation = from;
            run.parentTaskRun = fire;
            run.childConversation = child;
            run.status = SubagentRun.Status.RUNNING;
            run.save();
            return run;
        });
    }

    /** {@link #runBetween} for a run of {@link #parentAgent}'s. */
    private SubagentRun runOf(Agent child, Conversation from, Instant startedAt) {
        return runBetween(parentAgent, child, from, startedAt);
    }

    /** A RUNNING run of {@code parent}'s on agent {@code child}, started from web chat {@code from} at {@code startedAt}. */
    private static SubagentRun runBetween(Agent parent, Agent child, Conversation from, Instant startedAt) {
        return Tx.run(() -> {
            var conversation = ConversationService.create(child, "web", null);
            conversation.parentConversation = from;
            conversation.save();
            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = from;
            run.childConversation = conversation;
            run.startedAt = startedAt;
            run.status = SubagentRun.Status.RUNNING;
            run.save();
            return run;
        });
    }

    /** A finished fire of a task of {@link #parentAgent}, whose replies only its owner reads or not. */
    private TaskRun fire(boolean ownerReadsAlone) {
        return Tx.run(() -> {
            var task = new Task();
            task.agent = parentAgent;
            task.name = "send-fire-" + System.nanoTime();
            task.description = "a fire";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.initialStatusFor(Task.Type.IMMEDIATE);
            task.ownerReadsAlone = ownerReadsAlone;
            task.save();
            var run = new TaskRun();
            run.task = task;
            run.startedAt = Instant.now();
            run.status = TaskRun.Status.COMPLETED;
            run.completedAt = Instant.now();
            run.durationMs = 1L;
            run.save();
            return run;
        });
    }

    private static String sendTo(SubagentRun run, String message) {
        return "{\"target\":\"child\",\"runId\":\"" + run.id + "\",\"message\":\"" + message + "\"}";
    }

    private static String sendToRunWithoutATarget(SubagentRun run, String message) {
        return "{\"runId\":\"" + run.id + "\",\"message\":\"" + message + "\"}";
    }

    private static String childRefusal(SubagentRun run) {
        return "Error: others read this turn, so conversation_send reaches only a run started from its conversation "
                + "or task, and runId " + run.id + " was not.";
    }

    private static String parentRefusal(SubagentRun run) {
        return "Error: others read this turn, so conversation_send reaches a parent only from the conversation of "
                + "the run it is in, and this turn is not in runId " + run.id + "'s.";
    }

    private static List<String> contents(List<Message> messages) {
        return messages.stream().map(m -> m.content).toList();
    }

    private static List<Message> childMessagesFor(Conversation conv) {
        return Tx.run(() -> Message.find(
                "conversation = ?1 ORDER BY id ASC", conv).fetch());
    }

    private String invokeTool(Long callerAgentId, String argsJson) throws Exception {
        return invokeTool(callerAgentId, argsJson, true, null, null);
    }

    /** {@link #invokeTool(Long, String)} by {@code run}'s child, on the turn its spawn bound to the run. */
    private String invokeAsRun(SubagentRun run, String argsJson) throws Exception {
        return invokeTool(run.id, run.childAgent.id, argsJson, true, null, null);
    }

    /**
     * {@link #invokeTool(Long, String)} on a turn the binding owner did or did not send, inside conversation
     * {@code conversationId} or task run {@code taskRunId}; with neither, a task fire.
     */
    private String invokeTool(Long callerAgentId, String argsJson, boolean ownerInitiated, Long conversationId,
                              Long taskRunId) throws Exception {
        return invokeTool(null, callerAgentId, argsJson, ownerInitiated, conversationId, taskRunId);
    }

    /** {@link #invokeTool(Long, String, boolean, Long, Long)} on a turn bound to {@code runId}, or to no run when null. */
    private String invokeTool(Long runId, Long callerAgentId, String argsJson, boolean ownerInitiated,
                              Long conversationId, Long taskRunId) throws Exception {
        commitAndReopen();
        if (runId != null) SubagentRegistry.register(runId, new CompletableFuture<Void>());
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var caller = Tx.run(() -> (Agent) Agent.findById(callerAgentId));
                var tool = new ConversationSendTool();
                Supplier<String> call = () -> OwnerTagFixture.onTurn(ownerInitiated, conversationId,
                        () -> ToolContext.withScope(conversationId, taskRunId, () -> tool.execute(argsJson, caller)));
                resultRef.set(runId == null ? call.get() : SubagentRegistry.callAsRun(runId, call::get));
            } catch (Exception e) {
                errorRef.set(e);
            } finally {
                SubagentRegistry.unregister(runId);
            }
        });
        thread.join(10_000);
        assertFalse(thread.isAlive(), "conversation_send must complete within 10s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }

    /** {@code call} in a body that cannot throw a checked exception. */
    private static void unchecked(Callable<String> call) {
        try {
            call.call();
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
