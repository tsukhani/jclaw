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
import tools.SubagentSpawnTool;
import utils.TestJvm;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** JF-339: the routes the chat page lists and answers a request to edit JClaw's own files through. */
class ApiJclawEditsControllerTest extends FunctionalTest {

    /** Never launched: every request here is declined or left waiting. */
    private static final String HARNESS = "/nonexistent/jf339-harness";

    @BeforeEach
    void setUp() {
        AuthFixture.seedAdminPassword("changeme");
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, HARNESS);
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "generic");
    }

    @AfterEach
    void tearDown() {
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

    private static CompletableFuture<String> askOnTurn(Chat chat, String task) {
        var out = new CompletableFuture<String>();
        Thread.ofVirtual().start(() -> {
            try {
                var agent = Tx.run(() -> (Agent) Agent.findById(chat.agentId()));
                out.complete(ToolContext.withScope(chat.conversationId(), null, null, new AtomicBoolean(),
                        () -> new SubagentSpawnTool().execute(
                                "{\"task\":\"" + task + "\",\"runtime\":\"acp\",\"editJclaw\":true}", agent)));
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

    @Test
    void theOperatorSeesTheWaitingRequestAndDeclinesIt() throws Exception {
        login();
        var chat = webChat();
        var asked = utils.AppClock.now();
        var reply = askOnTurn(chat, "rename the setting");
        var listed = awaitPending(chat.conversationId());
        var seen = utils.AppClock.now();
        assertEquals(1, listed.size());
        var request = listed.get(0).getAsJsonObject();
        var id = request.get("id").getAsString();
        var root = Play.applicationPath.toPath().toRealPath();
        var jvm = TestJvm.number();
        var expected = new JsonObject();
        expected.addProperty("id", id);
        expected.addProperty("conversationId", chat.conversationId());
        expected.addProperty("agent", chat.agentName());
        expected.addProperty("task", "rename the setting");
        expected.addProperty("harness", "generic");
        expected.addProperty("command", HARNESS);
        var writable = new JsonArray();
        writable.add(root.toString());
        expected.add("writable", writable);
        var exceptions = new JsonArray();
        for (var p : List.of("certs", "data", "logs", "tmp/test-skill-kept/" + jvm, "workspace-test/" + jvm + "/.skill-staging")) {
            exceptions.add(root.resolve(p).toString());
        }
        expected.add("exceptions", exceptions);
        var expiresAt = java.time.Instant.parse(request.get("expiresAt").getAsString());
        assertFalse(expiresAt.isBefore(asked.plus(JclawEditApprovals.ANSWER_WAIT)), "five minutes from the ask");
        assertFalse(expiresAt.isAfter(seen.plus(JclawEditApprovals.ANSWER_WAIT)), "five minutes from the ask");
        expected.add("expiresAt", request.get("expiresAt"));
        assertEquals(expected, request);

        var declined = answer(id, "{\"action\":\"decline\"}");
        assertIsOk(declined);
        assertEquals(JsonParser.parseString("{\"status\":\"ok\",\"action\":\"decline\"}"), body(declined));
        assertEquals("Error: the operator declined the coding run that would edit JClaw's own files, so none started.",
                reply.get(10, TimeUnit.SECONDS));
        assertEquals("[]", getContent(pendingIn(chat.conversationId())));
        var again = answer(id, "{\"action\":\"approve\"}");
        assertEquals(404, again.status.intValue());
        assertEquals("This request is no longer waiting for an answer.", body(again).get("message").getAsString());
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
