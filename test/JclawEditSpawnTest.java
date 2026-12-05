import agents.DangerousActionGate;
import agents.ToolContext;
import agents.TurnCancellation;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mcp.McpElicitations;
import models.Agent;
import models.Conversation;
import models.Message;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.NotificationBus;
import services.SubagentRegistry;
import services.Tx;
import tools.HarnessSandbox;
import tools.JclawEditApprovals;
import tools.SubagentSpawnTool;
import utils.AppClock;
import utils.TestJvm;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-339: a coding run that edits JClaw's own files starts only once the operator approves it in the web chat, only a
 * turn of the operator's own web chat can ask, and the approved run starts in the checkout inside its sandbox.
 */
class JclawEditSpawnTest extends UnitTest {

    private static final Instant T0 = Instant.parse("2026-12-05T09:00:00Z");
    private static final String TASK = "fix the typo in the README";
    private static final String EDIT = "{\"task\":\"" + TASK + "\",\"runtime\":\"acp\",\"editJclaw\":true}";
    private static final String CANNOT_ASK = "Error: editJclaw needs the operator's approval in the web chat, and this"
            + " turn cannot ask for it: ";

    /** In the checkout, where an approved run may write on every platform; a temp folder is the sandbox's own. */
    private Path dir;
    private Path harness;
    private Path sentinel;

    @BeforeEach
    void setUp() throws Exception {
        ConfigService.clearCache();
        new jobs.ToolRegistrationJob().doJob();
        DangerousActionGate.clearGrantsForTest();
        ShellSandboxDefaults.reset();
        dir = Files.createDirectories(Play.applicationPath.toPath()
                .resolve("tmp/test-jclaw-edit/" + TestJvm.number() + "/" + UUID.randomUUID())).toRealPath();
        sentinel = dir.resolve("harness-ran");
        harness = dir.resolve("harness.sh");
        Files.writeString(harness, "#!/bin/sh\ncat >/dev/null 2>&1\ntouch " + sentinel + "\npwd -P\n");
        assertTrue(harness.toFile().setExecutable(true, false));
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "generic");
        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "batch");
    }

    @AfterEach
    void tearDown() throws Exception {
        for (var key : List.of(SubagentSpawnTool.ACP_COMMAND_KEY, SubagentSpawnTool.ACP_HARNESS_KEY,
                SubagentSpawnTool.ACP_MODE_KEY, DangerousActionGate.CFG_OFF_CHANNEL_POLICY)) {
            ConfigService.delete(key);
        }
        ConfigService.clearCache();
        DangerousActionGate.clearGrantsForTest();
        ShellSandboxDefaults.reset();
        try (var files = Files.walk(dir)) {
            for (var p : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    // ==================== fixtures ====================

    private record Chat(long agentId, String agentName, long conversationId) {}

    private static Chat chat(String channel) {
        return Tx.run(() -> {
            var agent = AgentService.create("jedit-" + UUID.randomUUID().toString().substring(0, 8), "test-provider",
                    "test-model");
            agent.acpAllowed = true;
            agent.save();
            var conversation = ConversationService.create(agent, channel, channel.equals("web") ? "admin" : "peer-1");
            return new Chat(agent.id, agent.name, conversation.id);
        });
    }

    /** A copy {@code parent}'s spawn made, chatting in a web conversation of its own. */
    private static Chat childOf(Chat parent) {
        return Tx.run(() -> {
            var child = AgentService.create("jedit-child-" + UUID.randomUUID().toString().substring(0, 8),
                    "test-provider", "test-model");
            child.acpAllowed = true;
            child.parentAgent = Agent.findById(parent.agentId());
            child.save();
            return new Chat(child.id, child.name, ConversationService.create(child, "web", "admin").id);
        });
    }

    /** {@code argsJson} spawned from a virtual thread, inside {@code scope}, with the clock fixed at {@link #T0}. */
    private static CompletableFuture<String> spawn(Chat chat, String argsJson, Scope scope) {
        var out = new CompletableFuture<String>();
        Thread.ofVirtual().start(() -> {
            try {
                var agent = Tx.run(() -> (Agent) Agent.findById(chat.agentId()));
                out.complete(AppClock.callWith(Clock.fixed(T0, ZoneOffset.UTC),
                        () -> scope.around(() -> new SubagentSpawnTool().execute(argsJson, agent))));
            } catch (Throwable t) {
                out.completeExceptionally(t);
            }
        });
        return out;
    }

    @FunctionalInterface
    private interface Scope {
        String around(Supplier<String> body);
    }

    /** A turn of {@code chat}'s conversation whose cancel flag is {@code stop}, as a chat turn's tool call runs. */
    private static Scope turn(Chat chat, AtomicBoolean stop) {
        return body -> ToolContext.withScope(chat.conversationId(), null, null, stop, body);
    }

    private static CompletableFuture<String> spawnOnTurn(Chat chat, AtomicBoolean stop, String argsJson) {
        return spawn(chat, argsJson, turn(chat, stop));
    }

    private static JclawEditApprovals.Request awaitRequest(long conversationId) throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            var pending = JclawEditApprovals.pendingFor(conversationId);
            if (!pending.isEmpty()) return pending.getFirst();
            Thread.sleep(10);
        }
        throw new AssertionError("no request ever waited in conversation " + conversationId);
    }

    private static long runsStartedBy(Chat chat) {
        return Tx.run(() -> SubagentRun.count("parentAgent.id = ?1", chat.agentId()));
    }

    /** The checkout's real path, worked out apart from the fence the code under test builds. */
    private static Path checkout() throws Exception {
        return Play.applicationPath.toPath().toRealPath();
    }

    private void assertNothingStarted(Chat chat) {
        assertEquals(0L, runsStartedBy(chat), "no run row");
        assertEquals(List.of(), JclawEditApprovals.pendingFor(chat.conversationId()), "no request left waiting");
        assertFalse(Files.exists(sentinel), "the harness never launched");
    }

    private static JsonObject event(String frame) {
        assertTrue(frame.startsWith("data: ") && frame.endsWith("\n\n"), frame);
        return JsonParser.parseString(frame.substring("data: ".length()).strip()).getAsJsonObject();
    }

    // ==================== the operator answers on a web-chat turn ====================

    @Test
    void aWebChatTurnAsksAndTheRequestNamesTheTaskTheHarnessAndTheFoldersItMayWrite() throws Exception {
        var chat = chat("web");
        var reply = spawnOnTurn(chat, new AtomicBoolean(), EDIT);
        var request = awaitRequest(chat.conversationId());
        var root = checkout();
        var jvm = TestJvm.number();
        assertEquals(new JclawEditApprovals.Request(request.id(), chat.conversationId(), chat.agentName(), TASK,
                "generic", harness.toString(), List.of(root.toString()),
                List.of(root.resolve("certs").toString(), root.resolve("data").toString(), root.resolve("logs").toString(),
                        root.resolve("tmp/test-skill-kept/" + jvm).toString(),
                        root.resolve("workspace-test/" + jvm + "/.skill-staging").toString()),
                "2026-12-05T09:05:00Z"), request);
        assertFalse(reply.isDone(), "the spawn waits for the operator");
        assertEquals(0L, runsStartedBy(chat), "nothing is written before the operator answers");
        assertFalse(Files.exists(sentinel), "the harness waits for the operator");
        assertEquals(new JclawEditApprovals.Outcome.Answered("decline"), JclawEditApprovals.resolve(request.id(), "decline"));
        assertEquals("Error: the operator declined the coding run that would edit JClaw's own files, so none started.",
                reply.get(10, TimeUnit.SECONDS));
        assertNothingStarted(chat);
        assertEquals(new JclawEditApprovals.Outcome.NotPending(), JclawEditApprovals.resolve(request.id(), "approve"),
                "a declined request takes no second answer");
    }

    @Test
    void anActionOtherThanApproveOrDeclineIsRefusedAndTheRequestKeepsWaiting() throws Exception {
        var chat = chat("web");
        var reply = spawnOnTurn(chat, new AtomicBoolean(), EDIT);
        var request = awaitRequest(chat.conversationId());
        for (var action : new String[] {"accept", "APPROVE", "", null}) {
            assertEquals(new JclawEditApprovals.Outcome.Refused("Field 'action' must be approve or decline"),
                    JclawEditApprovals.resolve(request.id(), action), String.valueOf(action));
        }
        assertEquals(List.of(request), JclawEditApprovals.pendingFor(chat.conversationId()));
        assertFalse(reply.isDone());
        JclawEditApprovals.resolve(request.id(), "decline");
        reply.get(10, TimeUnit.SECONDS);
        assertNothingStarted(chat);
    }

    @Test
    void anApprovedRunStartsInTheCheckoutInsideItsSandbox() throws Exception {
        var ready = HarnessSandbox.availability();
        assumeTrue(ready.available(), "no sandbox on this host: " + ready.reason());
        var chat = chat("web");
        var reply = spawnOnTurn(chat, new AtomicBoolean(), EDIT);
        var request = awaitRequest(chat.conversationId());
        assertEquals(new JclawEditApprovals.Outcome.Answered("approve"), JclawEditApprovals.resolve(request.id(), "approve"));

        var result = JsonParser.parseString(reply.get(30, TimeUnit.SECONDS)).getAsJsonObject();
        var root = checkout();
        assertEquals("COMPLETED", result.get("status").getAsString(), result.toString());
        assertEquals(root.toString(), result.get("reply").getAsString(), "the harness works in the checkout");
        assertTrue(Files.exists(sentinel), "the harness wrote inside the checkout");
        var runId = Long.parseLong(result.get("run_id").getAsString());
        var steps = Tx.run(() -> {
            SubagentRun run = SubagentRun.findById(runId);
            assertEquals(root.toString(), run.workdir);
            var out = new ArrayList<String>();
            List<Message> rows = Message.find("conversation.id = ?1 and messageKind = ?2 order by id",
                    run.childConversation.id, SubagentSpawnTool.MESSAGE_KIND_CODINGRUN_STEP).fetch();
            for (var m : rows) out.add(m.content);
            return out;
        });
        var jvm = TestJvm.number();
        assertEquals("editing JClaw's own files, as the operator approved: writes " + root + " except "
                + String.join(", ", root.resolve("certs").toString(), root.resolve("data").toString(),
                root.resolve("logs").toString(), root.resolve("tmp/test-skill-kept/" + jvm).toString(),
                root.resolve("workspace-test/" + jvm + "/.skill-staging").toString()), steps.getFirst());
        assertEquals(List.of(), JclawEditApprovals.pendingFor(chat.conversationId()));
    }

    @Test
    void anApprovedRunWhereNoSandboxStartsFailsAndLaunchesNothing() throws Exception {
        HarnessSandbox.setCustomAgentOverrideForTest(
                HarnessSandbox.CustomAgentOverride.unavailable("no sandbox on this host (test)"));
        var chat = chat("web");
        var reply = spawnOnTurn(chat, new AtomicBoolean(), EDIT);
        JclawEditApprovals.resolve(awaitRequest(chat.conversationId()).id(), "approve");
        var result = JsonParser.parseString(reply.get(30, TimeUnit.SECONDS)).getAsJsonObject();
        assertEquals("FAILED", result.get("status").getAsString(), result.toString());
        assertEquals("no sandbox on this host (test)", result.get("error").getAsString(), result.toString());
        assertFalse(Files.exists(sentinel), "the harness never launched unconfined");
    }

    @Test
    void anUnansweredRequestLapsesAndStartsNothing() throws Exception {
        var chat = chat("web");
        var events = new CopyOnWriteArrayList<String>();
        var unsubscribe = NotificationBus.subscribe(e -> {
            if (e.contains("codingrun.jclawedit") && e.contains("\"conversationId\":" + chat.conversationId() + ",")) {
                events.add(e);
            }
        });
        try {
            var reply = spawn(chat, EDIT, body -> JclawEditApprovals.callWithWaitForTest(Duration.ofMillis(300),
                    () -> turn(chat, new AtomicBoolean()).around(body)));
            assertEquals("Error: the operator did not answer the request to edit JClaw's own files within 300 ms, so no"
                    + " coding run started.", reply.get(10, TimeUnit.SECONDS));
            assertNothingStarted(chat);
            NotificationBus.awaitDetachedForTest();
            assertEquals(2, events.size(), String.valueOf(events));
            var asked = event(events.get(0));
            var id = asked.getAsJsonObject("data").get("id").getAsString();
            var root = checkout();
            var jvm = TestJvm.number();
            var expected = new JsonObject();
            expected.addProperty("type", "codingrun.jclawedit");
            var data = new JsonObject();
            data.addProperty("id", id);
            data.addProperty("conversationId", chat.conversationId());
            data.addProperty("agent", chat.agentName());
            data.addProperty("task", TASK);
            data.addProperty("harness", "generic");
            data.addProperty("command", harness.toString());
            var writable = new com.google.gson.JsonArray();
            writable.add(root.toString());
            data.add("writable", writable);
            var exceptions = new com.google.gson.JsonArray();
            for (var p : List.of("certs", "data", "logs", "tmp/test-skill-kept/" + jvm, "workspace-test/" + jvm + "/.skill-staging")) {
                exceptions.add(root.resolve(p).toString());
            }
            data.add("exceptions", exceptions);
            data.addProperty("expiresAt", "2026-12-05T09:00:00.300Z");
            expected.add("data", data);
            assertEquals(expected, asked);
            assertEquals(JsonParser.parseString("{\"type\":\"codingrun.jclawedit.closed\",\"data\":{\"id\":\"" + id
                    + "\",\"conversationId\":" + chat.conversationId() + ",\"action\":\"lapse\"}}"), event(events.get(1)));
        } finally {
            unsubscribe.run();
        }
    }

    @Test
    void stopEndsAWaitingRequestAtOnceAndStartsNothing() throws Exception {
        var chat = chat("web");
        var stop = new AtomicBoolean();
        var reply = spawnOnTurn(chat, stop, EDIT);
        awaitRequest(chat.conversationId());
        var t0 = System.nanoTime();
        TurnCancellation.cancel(stop);
        assertEquals("Error: the turn ended (Stop, or the chat closed) before the operator answered the request to edit"
                + " JClaw's own files, so no coding run started.", reply.get(10, TimeUnit.SECONDS));
        assertTrue(System.nanoTime() - t0 < Duration.ofSeconds(5).toNanos(), "Stop does not wait out the request");
        assertNothingStarted(chat);
    }

    @Test
    void neitherTheOffChannelPolicyNorAStandingGrantAnswersTheRequest() throws Exception {
        for (var policy : List.of("allow", "deny", "ask")) {
            ConfigService.set(DangerousActionGate.CFG_OFF_CHANNEL_POLICY, policy);
            var chat = chat("web");
            DangerousActionGate.grantSessionForTest(chat.agentId(), SubagentSpawnTool.TOOL_NAME);
            var reply = spawnOnTurn(chat, new AtomicBoolean(), EDIT);
            var request = awaitRequest(chat.conversationId());
            assertFalse(reply.isDone(), policy + ": still waiting for the operator");
            JclawEditApprovals.resolve(request.id(), "decline");
            assertEquals("Error: the operator declined the coding run that would edit JClaw's own files, so none"
                    + " started.", reply.get(10, TimeUnit.SECONDS), policy);
            assertNothingStarted(chat);
        }
    }

    // ==================== nothing infers it ====================

    @Test
    void falseOrNoEditJclawAsksNothingAndRunsInTheAgentsOwnFolder() throws Exception {
        for (var args : List.of("{\"task\":\"" + TASK + "\",\"runtime\":\"acp\",\"editJclaw\":false}",
                "{\"task\":\"" + TASK + "\",\"runtime\":\"acp\"}")) {
            var chat = chat("web");
            var result = JsonParser.parseString(spawnOnTurn(chat, new AtomicBoolean(), args).get(30, TimeUnit.SECONDS))
                    .getAsJsonObject();
            assertEquals(AgentService.workspacePath(chat.agentName()).resolve("coding/fix-the-typo-in-the-readme")
                    .toRealPath().toString(), result.get("reply").getAsString(), args);
            assertEquals(List.of(), JclawEditApprovals.pendingFor(chat.conversationId()), args);
            Files.deleteIfExists(sentinel);
        }
    }

    @Test
    void editJclawGivenAsTextIsRefused() throws Exception {
        var chat = chat("web");
        var reply = spawnOnTurn(chat, new AtomicBoolean(),
                "{\"task\":\"" + TASK + "\",\"runtime\":\"acp\",\"editJclaw\":\"true\"}").get(30, TimeUnit.SECONDS);
        assertEquals("Error: 'editJclaw' must be true or false.", reply);
        assertNothingStarted(chat);
    }

    @Test
    void editJclawNeedsRuntimeAcpAndNoFolder() throws Exception {
        var chat = chat("web");
        assertEquals("Error: 'editJclaw' asks for a coding run that edits JClaw's own files, so it needs runtime=\"acp\".",
                spawnOnTurn(chat, new AtomicBoolean(), "{\"task\":\"" + TASK + "\",\"editJclaw\":true}")
                        .get(30, TimeUnit.SECONDS));
        assertEquals("Error: a coding run that edits JClaw's own files works in JClaw's own folder, so leave 'folder'"
                        + " out.", spawnOnTurn(chat, new AtomicBoolean(),
                        "{\"task\":\"" + TASK + "\",\"runtime\":\"acp\",\"folder\":\"site\",\"editJclaw\":true}")
                .get(30, TimeUnit.SECONDS));
        assertNothingStarted(chat);
    }

    @Test
    void aBatchCannotAskToEditJclaw() throws Exception {
        var chat = chat("web");
        assertEquals("Error: 'editJclaw' asks the operator about one coding run, so pass a single 'task', not 'tasks'.",
                spawnOnTurn(chat, new AtomicBoolean(), "{\"tasks\":[\"a\",\"b\"],\"runtime\":\"acp\",\"editJclaw\":true}")
                        .get(30, TimeUnit.SECONDS));
        assertNothingStarted(chat);
    }

    // ==================== each turn that cannot ask ====================

    private void assertCannotAsk(Chat chat, Scope scope, String why) throws Exception {
        assertEquals(CANNOT_ASK + why + ". No coding run started.", spawn(chat, EDIT, scope).get(30, TimeUnit.SECONDS));
        assertNothingStarted(chat);
    }

    @Test
    void aTasksRunCannotAsk() throws Exception {
        var chat = chat("web");
        assertCannotAsk(chat, body -> ToolContext.withScope(null, null, null, new AtomicBoolean(), body),
                "it is a task's run");
        assertCannotAsk(chat, body -> ToolContext.withScope(null, 424_242L, null, new AtomicBoolean(), body),
                "it is a task's run");
    }

    @Test
    void aSubagentCannotAsk() throws Exception {
        var parent = chat("web");
        assertCannotAsk(parent, body -> {
            var out = new String[1];
            SubagentRegistry.runAs(new SubagentRegistry.RunScope(-1L, new AtomicBoolean()),
                    () -> out[0] = turn(parent, new AtomicBoolean()).around(body));
            return out[0];
        }, "it is a subagent's turn");
        var copy = childOf(parent);
        assertCannotAsk(copy, turn(copy, new AtomicBoolean()), "it is a subagent's turn");
    }

    @Test
    void aGuestsWhatsAppChatCannotAsk() throws Exception {
        var chat = chat("whatsapp");
        assertCannotAsk(chat, turn(chat, new AtomicBoolean()), "it is not a turn of the operator's own web chat");
    }

    @Test
    void theOperatorsOwnTelegramChatCannotAskSinceTheApprovalIsInTheWebChat() throws Exception {
        var chat = chat("telegram");
        assertCannotAsk(chat, body -> DangerousActionGate.withOwnerInitiated(true,
                () -> turn(chat, new AtomicBoolean()).around(body)), "it is not a turn of the operator's own web chat");
    }

    @Test
    void aTurnNoOneWatchesCannotAsk() throws Exception {
        var chat = chat("web");
        var flag = new AtomicBoolean();
        assertCannotAsk(chat, body -> McpElicitations.unwatched(flag,
                () -> ToolContext.withScope(chat.conversationId(), null, null, flag, body)),
                "no one watches it, so no one could answer");
        assertCannotAsk(chat, body -> ToolContext.withScope(chat.conversationId(), null, body),
                "no one watches it, so no one could answer");
    }

    @Test
    void aConversationThatReadOutsideContentCannotAsk() throws Exception {
        var chat = chat("web");
        ConversationService.markReadOutsideContent(chat.conversationId());
        assertCannotAsk(chat, turn(chat, new AtomicBoolean()),
                "this conversation has read outside content, which could have written the request");
    }

    @Test
    void aSubagentsChildConversationCannotAsk() throws Exception {
        var parent = chat("web");
        var child = Tx.run(() -> {
            Conversation parentConversation = Conversation.findById(parent.conversationId());
            var c = ConversationService.create(parentConversation.agent, "web", "admin");
            c.parentConversation = parentConversation;
            c.save();
            return new Chat(parent.agentId(), parent.agentName(), c.id);
        });
        assertCannotAsk(child, turn(child, new AtomicBoolean()), "it is not a turn of the operator's own web chat");
    }
}
