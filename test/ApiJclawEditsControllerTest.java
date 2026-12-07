import agents.ToolContext;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.Tx;
import tools.JclawEditApprovals;
import tools.JclawEditRecords;
import tools.SubagentSpawnTool;
import utils.AppClock;
import utils.TestJvm;

import java.nio.file.Files;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static utils.GsonHolder.GSON;

/** JF-339: the routes the chat page lists and answers a request to edit JClaw's own files through. */
class ApiJclawEditsControllerTest extends FunctionalTest {

    /** Never launched: every request here but the approved one's, which sets its own, is declined or left waiting. */
    private static final String HARNESS = "/nonexistent/jf339-harness";

    @BeforeEach
    void setUp() {
        AuthFixture.seedAdminPassword("changeme");
        // No run starts here, so the requests need no working sandbox on this host.
        ShellSandboxDefaults.resetUnconfined();
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, HARNESS);
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "generic");
    }

    @AfterEach
    void tearDown() {
        ShellSandboxDefaults.reset();
        ConfigService.delete(SubagentSpawnTool.ACP_COMMAND_KEY);
        ConfigService.delete(SubagentSpawnTool.ACP_HARNESS_KEY);
        ConfigService.clearCache();
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    private record Chat(long agentId, String agentName, long conversationId) {}

    private static Chat webChat() {
        return Tx.run(() -> {
            var agent = AgentService.create("jedit-api-" + UUID.randomUUID().toString().substring(0, 8), "test-provider",
                    "test-model");
            agent.acpAllowed = true;
            agent.save();
            return new Chat(agent.id, agent.name, ConversationService.create(agent, "web", "admin").id);
        });
    }

    /** {@code task} asked on a web-chat turn, with JClaw taken to run in production: the runner's DEV mode is refused. */
    private static CompletableFuture<String> askOnTurn(Chat chat, String task) {
        var out = new CompletableFuture<String>();
        Thread.ofVirtual().start(() -> {
            try {
                var agent = Tx.run(() -> (Agent) Agent.findById(chat.agentId()));
                out.complete(JclawEditApprovals.callWithPlayModeForTest(Play.Mode.PROD,
                        () -> ToolContext.withScope(chat.conversationId(), null, null, new AtomicBoolean(),
                                () -> new SubagentSpawnTool().execute(
                                        "{\"task\":\"" + task + "\",\"runtime\":\"acp\",\"editJclaw\":true}", agent))));
            } catch (Throwable t) {
                out.completeExceptionally(t);
            }
        });
        return out;
    }

    private Http.Response pendingIn(long conversationId) {
        return GET("/api/subagents/jclaw-edits?conversationId=" + conversationId);
    }

    private Http.Response answer(String id, String body) {
        return POST("/api/subagents/jclaw-edits/" + id, "application/json", body);
    }

    private static JsonObject body(Http.Response response) {
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private JsonArray awaitPending(long conversationId) throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            var listed = JsonParser.parseString(getContent(pendingIn(conversationId))).getAsJsonArray();
            if (!listed.isEmpty()) return listed;
            Thread.sleep(20);
        }
        throw new AssertionError("no request ever waited in conversation " + conversationId);
    }

    /** The conversation's messages as the chat page loads them. */
    private JsonArray messagesOf(long conversationId) {
        return JsonParser.parseString(getContent(GET("/api/conversations/" + conversationId + "/messages")))
                .getAsJsonArray();
    }

    @Test
    void theOperatorSeesTheWaitingRequestAndItsRecordAndDeclinesIt() throws Exception {
        login();
        var chat = webChat();
        var asked = AppClock.now();
        var reply = askOnTurn(chat, "rename the setting");
        var listed = awaitPending(chat.conversationId());
        var seen = AppClock.now();
        assertEquals(1, listed.size());
        var request = listed.get(0).getAsJsonObject();
        var waiting = JclawEditApprovals.pendingFor(chat.conversationId()).getFirst();
        assertEquals(GSON.toJsonTree(waiting.toMap()), request, "the route lists the request whole");
        var root = Play.applicationPath.toPath().toRealPath();
        assertEquals(chat.agentName(), request.get("agent").getAsString());
        assertEquals("rename the setting", request.get("task").getAsString());
        assertEquals("generic", request.get("harness").getAsString());
        assertEquals("jf339-harness", request.get("harnessName").getAsString());
        assertEquals(HARNESS, request.get("command").getAsString());
        assertEquals(root.toString(), request.get("checkout").getAsString());
        assertEquals(1, request.get("ordinal").getAsInt());
        var raisedAt = java.time.Instant.parse(request.get("raisedAt").getAsString());
        assertFalse(raisedAt.isBefore(asked) || raisedAt.isAfter(seen), "raised while the call ran");
        assertEquals(raisedAt.plusSeconds(300).toString(), request.get("expiresAt").getAsString(),
                "the instance's approval timeout, five minutes unless set");
        assertTrue(request.getAsJsonArray("writable").contains(GSON.toJsonTree(
                java.util.Map.of("name", "conf", "usedOutside", "JClaw reads it when it next starts"))), request.toString());

        var recordId = request.get("recordId").getAsLong();
        var records = messagesOf(chat.conversationId());
        assertEquals(1, records.size(), records.toString());
        var record = records.get(0).getAsJsonObject();
        assertEquals(recordId, record.get("id").getAsLong());
        assertEquals("system", record.get("role").getAsString());
        assertEquals(JclawEditRecords.KIND, record.get("messageKind").getAsString());
        assertEquals("pending", record.getAsJsonObject("metadata").get("state").getAsString());
        assertEquals(request.get("id"), record.getAsJsonObject("metadata").get("requestId"));
        assertEquals(request.get("expiresAt"), record.getAsJsonObject("metadata").get("deadline"));

        var declined = answer(request.get("id").getAsString(), "{\"action\":\"decline\"}");
        assertIsOk(declined);
        assertEquals(JsonParser.parseString("{\"status\":\"ok\",\"action\":\"decline\"}"), body(declined));
        assertEquals("Error: the operator declined the coding run that would edit JClaw's own files, so none started.",
                reply.get(10, TimeUnit.SECONDS));
        assertEquals("[]", getContent(pendingIn(chat.conversationId())));
        assertEquals("declined", messagesOf(chat.conversationId()).get(0).getAsJsonObject()
                .getAsJsonObject("metadata").get("state").getAsString());
        var again = answer(request.get("id").getAsString(), "{\"action\":\"approve\"}");
        assertEquals(404, again.status.intValue());
        assertEquals("This request is no longer waiting for an answer.", body(again).get("message").getAsString());
    }

    @Test
    void anApprovalIsAnsweredOkAndTheRunStartsWithItsRecordApproved() throws Exception {
        login();
        var dir = Files.createDirectories(Play.applicationPath.toPath()
                .resolve("tmp/test-jclaw-edit-api/" + TestJvm.number() + "/" + UUID.randomUUID())).toRealPath();
        try {
            var harness = Files.writeString(dir.resolve("harness.sh"), "#!/bin/sh\ncat >/dev/null 2>&1\necho edited\n");
            assertTrue(harness.toFile().setExecutable(true, false));
            ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
            var chat = webChat();
            var reply = askOnTurn(chat, "rename the setting");
            var id = awaitPending(chat.conversationId()).get(0).getAsJsonObject().get("id").getAsString();

            var approved = answer(id, "{\"action\":\"approve\"}");
            assertIsOk(approved);
            assertEquals(JsonParser.parseString("{\"status\":\"ok\",\"action\":\"approve\"}"), body(approved));
            var result = JsonParser.parseString(reply.get(30, TimeUnit.SECONDS)).getAsJsonObject();
            assertEquals("COMPLETED", result.get("status").getAsString(), result.toString());
            assertEquals("edited", result.get("reply").getAsString());
            assertEquals("[]", getContent(pendingIn(chat.conversationId())));
            var metadata = messagesOf(chat.conversationId()).get(0).getAsJsonObject().getAsJsonObject("metadata");
            assertEquals("approved", metadata.get("state").getAsString());
            assertEquals(result.get("run_id").getAsLong(), metadata.get("runId").getAsLong());
            assertEquals(404, answer(id, "{\"action\":\"decline\"}").status.intValue(), "the request is closed");
        } finally {
            try (var files = Files.walk(dir)) {
                for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    @Test
    void anApprovalAfterTheConversationReadOutsideContentIsAConflictAndStartsNothing() throws Exception {
        login();
        var chat = webChat();
        var reply = askOnTurn(chat, "rename the setting");
        var id = awaitPending(chat.conversationId()).get(0).getAsJsonObject().get("id").getAsString();
        ConversationService.noteReadOutsideContent(chat.conversationId());
        var refused = answer(id, "{\"action\":\"approve\"}");
        assertEquals(409, refused.status.intValue());
        assertEquals("conflict", body(refused).get("code").getAsString(), getContent(refused));
        assertEquals(JclawEditApprovals.TAINTED_ANSWER, body(refused).get("message").getAsString());
        assertTrue(reply.get(10, TimeUnit.SECONDS).startsWith("Error: the operator approved the coding run that edits"
                + " JClaw's own files, but this conversation read outside content"));
        assertEquals("[]", getContent(pendingIn(chat.conversationId())));
        var metadata = messagesOf(chat.conversationId()).get(0).getAsJsonObject().getAsJsonObject("metadata");
        assertEquals("not_asked", metadata.get("state").getAsString());
        assertEquals("outside_content", metadata.get("reason").getAsString());
        assertEquals(404, answer(id, "{\"action\":\"approve\"}").status.intValue(), "the request is closed");
    }

    @Test
    void anActionOtherThanApproveOrDeclineIsRefusedNamingTheFieldAndTheRequestKeepsWaiting() throws Exception {
        login();
        var chat = webChat();
        var reply = askOnTurn(chat, "rename the setting");
        var id = awaitPending(chat.conversationId()).get(0).getAsJsonObject().get("id").getAsString();
        for (var sent : List.of("{\"action\":\"accept\"}", "{\"action\":true}", "{}")) {
            var refused = answer(id, sent);
            assertEquals(400, refused.status.intValue(), sent);
            assertEquals("Field 'action' must be approve or decline", body(refused).get("message").getAsString(), sent);
            assertEquals("action", body(refused).get("field").getAsString(), sent);
        }
        assertFalse(reply.isDone());
        assertEquals(1, awaitPending(chat.conversationId()).size());
        assertIsOk(answer(id, "{\"action\":\"decline\"}"));
        reply.get(10, TimeUnit.SECONDS);
        assertEquals(List.of(), JclawEditApprovals.pendingFor(chat.conversationId()));
    }

    @Test
    void anUnknownRequestIsNotFoundAndTheListNeedsAConversation() {
        login();
        var gone = answer("no-such-request", "{\"action\":\"approve\"}");
        assertEquals(404, gone.status.intValue());
        assertEquals("This request is no longer waiting for an answer.", body(gone).get("message").getAsString());
        var noConversation = GET("/api/subagents/jclaw-edits");
        assertEquals(400, noConversation.status.intValue());
        assertEquals("Field 'conversationId' is required", body(noConversation).get("message").getAsString());
        assertEquals("conversationId", body(noConversation).get("field").getAsString());
        assertEquals("[]", getContent(pendingIn(webChat().conversationId())));
    }

    @Test
    void onlyTheOperatorsSessionSeesOrAnswersARequest() {
        assertEquals(401, pendingIn(1).status.intValue());
        assertEquals(401, answer("any", "{\"action\":\"approve\"}").status.intValue());
        for (var list : List.of(true, false)) {
            var request = newRequest();
            request.headers.put("authorization", new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
            var refused = list ? GET(request, "/api/subagents/jclaw-edits?conversationId=1")
                    : POST(request, "/api/subagents/jclaw-edits/any", "application/json", "{\"action\":\"approve\"}");
            assertEquals(403, refused.status.intValue());
            assertEquals("This endpoint is operator-only; an agent principal cannot call it.",
                    body(refused).get("message").getAsString());
        }
    }
}
