import agents.ToolContext;
import agents.TurnCancellation;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mcp.McpElicitations;
import models.Agent;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.ConversationService;
import services.NotificationBus;
import services.Tx;
import services.WaitingQuestions;
import tools.JclawEditApprovals;
import tools.SubagentSpawnTool;
import utils.AppClock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;

/**
 * JF-715: each conversation row says how many questions wait on the operator in it, a coding run's request to edit
 * JClaw's own files or an MCP server's form alike, and when the soonest lapses, read from the server's state on every
 * read. The bus events announcing a question asked or closed go out once that state has changed, so a list read on one
 * draws the mark as it now stands.
 */
class ApiConversationsWaitingTest extends FunctionalTest {

    /** Never launched: every request here is declined, lapses or is stopped before a run could start. */
    private static final String HARNESS = "/nonexistent/jf715-harness";
    private static final Instant T0 = Instant.parse("2026-12-21T09:00:00Z");
    private static final String FORM = "{\"mode\":\"form\",\"message\":\"Your email?\",\"requestedSchema\":{\"type\":"
            + "\"object\",\"properties\":{\"email\":{\"type\":\"string\",\"format\":\"email\"}},\"required\":[\"email\"]}}";
    private static final Set<String> QUESTION_EVENTS = Set.of(JclawEditApprovals.BUS_ASKED, JclawEditApprovals.BUS_CLOSED,
            McpElicitations.BUS_ASKED, McpElicitations.BUS_CLOSED);
    private static final String NONE = "none";

    private long agentId;
    private long a;
    private long b;
    private final List<AtomicBoolean> turns = new ArrayList<>();
    private final List<Long> held = new ArrayList<>();
    /** Each question event for conversation {@code a}, with the mark {@link WaitingQuestions} gave as it went out. */
    private final List<String> heard = new CopyOnWriteArrayList<>();
    private Runnable unsubscribe = () -> {};

    @BeforeEach
    void setUp() {
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}"));
        // No run starts here, so the requests need no working sandbox on this host.
        ShellSandboxDefaults.resetUnconfined();
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, HARNESS);
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "generic");
        Tx.run(() -> {
            var agent = AgentService.create("waiting-" + UUID.randomUUID().toString().substring(0, 8), "test-provider",
                    "test-model");
            agent.acpAllowed = true;
            agent.save();
            agentId = agent.id;
            a = ConversationService.create(agent, "web", "admin").id;
            b = ConversationService.create(agent, "web", "admin").id;
        });
        unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (QUESTION_EVENTS.contains(type) && Objects.equals(data.get("conversationId"), a)) {
                heard.add(type + " " + mark(WaitingQuestions.in(a)));
            }
        });
    }

    @AfterEach
    void tearDown() {
        unsubscribe.run();
        // A question a failed test left waiting would hold its thread and stay in the registry for five minutes.
        turns.forEach(TurnCancellation::cancel);
        held.forEach(ConversationQueue::forgetForTest);
        ShellSandboxDefaults.reset();
        ConfigService.delete(SubagentSpawnTool.ACP_COMMAND_KEY);
        ConfigService.delete(SubagentSpawnTool.ACP_HARNESS_KEY);
        ConfigService.clearCache();
    }

    @Test
    void aSelfEditRequestMarksItsOwnRowAloneUntilTheOperatorDeclinesIt() throws Exception {
        var reply = selfEditIn(a, turn(), null);
        awaitMark(a, "1 until 2026-12-21T09:05:00Z");
        assertEquals(NONE, mark(listed(b)));
        assertEquals("1 until 2026-12-21T09:05:00Z", mark(single(a)), "the single read carries it as the list does");
        var id = only(GET("/api/subagents/jclaw-edits?conversationId=" + a));

        assertEquals(400, POST("/api/subagents/jclaw-edits/" + id, "application/json", "{\"action\":\"accept\"}")
                .status.intValue());
        assertEquals("1 until 2026-12-21T09:05:00Z", mark(listed(a)), "a refused answer leaves the question waiting");

        assertIsOk(POST("/api/subagents/jclaw-edits/" + id, "application/json", "{\"action\":\"decline\"}"));
        assertEquals("Error: the operator declined the coding run that would edit JClaw's own files, so none started.",
                reply.get(10, TimeUnit.SECONDS));
        assertEquals(NONE, mark(listed(a)));
        assertEquals(NONE, mark(single(a)));
        awaitHeard("codingrun.jclawedit 1 until 2026-12-21T09:05:00Z", "codingrun.jclawedit.closed none");
    }

    @Test
    void anMcpFormMarksItsOwnRowAloneUntilTheOperatorDeclinesIt() throws Exception {
        var answer = formIn(a, turn(), null);
        awaitMark(a, "1 until 2026-12-21T09:05:00Z");
        assertEquals(NONE, mark(listed(b)));
        var id = only(GET("/api/mcp-servers/elicitations?conversationId=" + a));

        assertEquals(400, POST("/api/mcp-servers/elicitations/" + id, "application/json",
                "{\"action\":\"accept\",\"content\":{}}").status.intValue());
        assertEquals("1 until 2026-12-21T09:05:00Z", mark(listed(a)), "a refused answer leaves the form waiting");

        assertIsOk(POST("/api/mcp-servers/elicitations/" + id, "application/json", "{\"action\":\"decline\"}"));
        assertEquals("{\"action\":\"decline\"}", answer.get(10, TimeUnit.SECONDS).response().toString());
        assertEquals(NONE, mark(listed(a)));
        awaitHeard("mcp.elicitation 1 until 2026-12-21T09:05:00Z", "mcp.elicitation.closed none");
    }

    @Test
    void bothKindsCountTogetherAndTheRowSaysWhenTheSoonestLapses() throws Exception {
        var turn = turn();
        var reply = selfEditIn(a, turn, Duration.ofMinutes(10));
        awaitMark(a, "1 until 2026-12-21T09:10:00Z");
        var answer = formIn(a, turn, null);
        awaitMark(a, "2 until 2026-12-21T09:05:00Z");
        assertEquals(NONE, mark(listed(b)));

        var form = only(GET("/api/mcp-servers/elicitations?conversationId=" + a));
        assertIsOk(POST("/api/mcp-servers/elicitations/" + form, "application/json",
                "{\"action\":\"accept\",\"content\":{\"email\":\"ops@example.com\"}}"));
        assertEquals("{\"action\":\"accept\",\"content\":{\"email\":\"ops@example.com\"}}",
                answer.get(10, TimeUnit.SECONDS).response().toString());
        assertEquals("1 until 2026-12-21T09:10:00Z", mark(listed(a)), "the request still waits, with its own deadline");

        var request = only(GET("/api/subagents/jclaw-edits?conversationId=" + a));
        assertIsOk(POST("/api/subagents/jclaw-edits/" + request, "application/json", "{\"action\":\"decline\"}"));
        reply.get(10, TimeUnit.SECONDS);
        assertEquals(NONE, mark(listed(a)));
        awaitHeard("codingrun.jclawedit 1 until 2026-12-21T09:10:00Z",
                "mcp.elicitation 2 until 2026-12-21T09:05:00Z",
                "mcp.elicitation.closed 1 until 2026-12-21T09:10:00Z",
                "codingrun.jclawedit.closed none");
    }

    @Test
    void aSelfEditRequestNobodyAnswersLosesItsMarkWhenItLapses() throws Exception {
        var reply = selfEditIn(a, turn(), Duration.ofMillis(300));
        assertEquals(JclawEditApprovals.lapsed(Duration.ofMillis(300)), reply.get(10, TimeUnit.SECONDS));
        assertEquals(NONE, mark(listed(a)));
        awaitHeard("codingrun.jclawedit 1 until 2026-12-21T09:00:00.300Z", "codingrun.jclawedit.closed none");
    }

    @Test
    void anMcpFormNobodyAnswersLosesItsMarkWhenItLapses() throws Exception {
        var answer = formIn(a, turn(), Duration.ofMillis(300));
        assertEquals("{\"action\":\"cancel\"}", answer.get(10, TimeUnit.SECONDS).response().toString());
        assertEquals(NONE, mark(listed(a)));
        awaitHeard("mcp.elicitation 1 until 2026-12-21T09:00:00.300Z", "mcp.elicitation.closed none");
    }

    @Test
    void stoppingTheTurnTakesTheMarkOffBothKinds() throws Exception {
        var turn = turn();
        var reply = selfEditIn(a, turn, null);
        awaitMark(a, "1 until 2026-12-21T09:05:00Z");
        var answer = formIn(a, turn, null);
        awaitMark(a, "2 until 2026-12-21T09:05:00Z");

        TurnCancellation.cancel(turn);
        assertEquals("Error: the turn ended (Stop, or the chat closed) before the operator answered the request to"
                + " edit JClaw's own files, so no coding run started.", reply.get(10, TimeUnit.SECONDS));
        assertEquals("{\"action\":\"cancel\"}", answer.get(10, TimeUnit.SECONDS).response().toString());
        assertEquals(NONE, mark(listed(a)));
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(4, heard.size(), heard.toString()));
        assertEquals(List.of("codingrun.jclawedit 1 until 2026-12-21T09:05:00Z",
                "mcp.elicitation 2 until 2026-12-21T09:05:00Z"), heard.subList(0, 2));
        // Stop closes each on a thread of its own, so the two closes and what each found come in no set order.
        assertEquals(Set.of(JclawEditApprovals.BUS_CLOSED, McpElicitations.BUS_CLOSED),
                Set.of(type(heard.get(2)), type(heard.get(3))));
    }

    @Test
    void aWaitingRowIsMarkedInItsLinkedGroupAndAmongTheUnlinkedRunningRows() throws Exception {
        var c = Tx.run(() -> ConversationService.create((Agent) Agent.findById(agentId), "web", "admin").id);
        assertIsOk(PUT("/api/conversations/" + a + "/links/" + b, "application/json", ""));
        holdAsATurnDoes(a);
        holdAsATurnDoes(c);
        var reply = selfEditIn(a, turn(), null);
        var answer = formIn(c, turn(), null);
        awaitMark(a, "1 until 2026-12-21T09:05:00Z");
        awaitMark(c, "1 until 2026-12-21T09:05:00Z");

        assertEquals(Map.of(a, "1 until 2026-12-21T09:05:00Z", b, NONE), groupMarks());
        assertEquals(Map.of(c, "1 until 2026-12-21T09:05:00Z"), marks("&active=true&linked=false"));
        assertEquals(Map.of(a, "1 until 2026-12-21T09:05:00Z", c, "1 until 2026-12-21T09:05:00Z"),
                marks("&active=true"));

        assertIsOk(POST("/api/subagents/jclaw-edits/" + only(GET("/api/subagents/jclaw-edits?conversationId=" + a)),
                "application/json", "{\"action\":\"decline\"}"));
        reply.get(10, TimeUnit.SECONDS);
        assertIsOk(POST("/api/mcp-servers/elicitations/" + only(GET("/api/mcp-servers/elicitations?conversationId=" + c)),
                "application/json", "{\"action\":\"decline\"}"));
        answer.get(10, TimeUnit.SECONDS);
        assertEquals(Map.of(a, NONE, b, NONE), groupMarks());
        assertEquals(Map.of(c, NONE), marks("&active=true&linked=false"));
    }

    // ==================== fixtures ====================

    /** Takes {@code conversationId} as a web-chat turn does for its length, so the Running reads list it. */
    private void holdAsATurnDoes(long conversationId) {
        held.add(conversationId);
        var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
        ConversationQueue.tryAcquireOwnership(conversationId, new QueuedMessage("hi", "web", "admin", agent), null);
    }

    /** Each row of this agent's list read with {@code filters}, by id, with its mark. */
    private Map<Long, String> marks(String filters) {
        var resp = GET("/api/conversations?agentId=" + agentId + "&limit=50" + filters);
        assertIsOk(resp);
        return JsonParser.parseString(getContent(resp)).getAsJsonArray().asList().stream()
                .map(JsonElement::getAsJsonObject)
                .collect(Collectors.toMap(row -> row.get("id").getAsLong(), ApiConversationsWaitingTest::mark));
    }

    /** The members of this agent's one linked group, by id, with their marks. */
    private Map<Long, String> groupMarks() {
        var resp = GET("/api/conversations/groups?agentId=" + agentId);
        assertIsOk(resp);
        var groups = JsonParser.parseString(getContent(resp)).getAsJsonArray();
        assertEquals(1, groups.size(), groups.toString());
        return groups.get(0).getAsJsonObject().getAsJsonArray("conversations").asList().stream()
                .map(JsonElement::getAsJsonObject)
                .collect(Collectors.toMap(row -> row.get("id").getAsLong(), ApiConversationsWaitingTest::mark));
    }

    private AtomicBoolean turn() {
        var flag = new AtomicBoolean();
        turns.add(flag);
        return flag;
    }

    /** {@code body} on a virtual thread on a web-chat turn of {@code conversationId} whose cancel flag is {@code turn}, at {@link #T0}. */
    private static <T> CompletableFuture<T> onTurn(long conversationId, AtomicBoolean turn, Supplier<T> body) {
        var out = new CompletableFuture<T>();
        Thread.ofVirtual().start(() -> {
            try {
                out.complete(AppClock.callWith(Clock.fixed(T0, ZoneOffset.UTC),
                        () -> ToolContext.withScope(conversationId, null, null, turn, body)));
            } catch (Throwable t) {
                out.completeExceptionally(t);
            }
        });
        return out;
    }

    /**
     * A coding run asking, through the tool the model calls, to edit JClaw's own files, with JClaw taken to run in
     * production, since the runner's DEV mode is refused; the request waits {@code wait}, or the instance's five minutes.
     */
    private CompletableFuture<String> selfEditIn(long conversationId, AtomicBoolean turn, @Nullable Duration wait) {
        var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
        Supplier<String> spawn = () -> new SubagentSpawnTool().execute(
                "{\"task\":\"rename the setting\",\"runtime\":\"acp\",\"editJclaw\":true}", agent);
        return onTurn(conversationId, turn, () -> JclawEditApprovals.callWithPlayModeForTest(Play.Mode.PROD,
                wait == null ? spawn : () -> JclawEditApprovals.callWithWaitForTest(wait, spawn)));
    }

    /** An MCP server's form put to the operator; it waits {@code wait}, or {@link McpElicitations#ANSWER_WAIT}. */
    private static CompletableFuture<McpElicitations.Answer> formIn(long conversationId, AtomicBoolean turn,
                                                                   @Nullable Duration wait) {
        Supplier<McpElicitations.Answer> ask = () -> McpElicitations.ask("jf715-server",
                JsonParser.parseString(FORM).getAsJsonObject(), McpElicitations.newWait());
        return onTurn(conversationId, turn, wait == null ? ask : () -> McpElicitations.callWithWaitForTest(wait, ask));
    }

    private void awaitMark(long conversationId, String expected) {
        await().pollInSameThread().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertEquals(expected, mark(listed(conversationId))));
    }

    /** The conversation's row as the list reads it. */
    private JsonObject listed(long conversationId) {
        var resp = GET("/api/conversations?agentId=" + agentId + "&limit=50");
        assertIsOk(resp);
        return JsonParser.parseString(getContent(resp)).getAsJsonArray().asList().stream()
                .map(JsonElement::getAsJsonObject)
                .filter(row -> row.get("id").getAsLong() == conversationId)
                .findFirst()
                .orElseThrow(() -> new AssertionError("conversation " + conversationId + " is not listed"));
    }

    private JsonObject single(long conversationId) {
        var resp = GET("/api/conversations/" + conversationId);
        assertIsOk(resp);
        return JsonParser.parseString(getContent(resp)).getAsJsonObject();
    }

    /** The row's mark: {@code none}, or how many wait and until when; a row with one field and not the other fails. */
    private static String mark(JsonObject row) {
        var count = row.get("questionsWaiting");
        var until = row.get("waitingUntil");
        if (count == null && until == null) return NONE;
        if (count == null || until == null) return "only one of the two fields: " + row;
        return count.getAsInt() + " until " + until.getAsString();
    }

    private static String mark(WaitingQuestions.@Nullable Waiting waiting) {
        return waiting == null ? NONE : waiting.count() + " until " + waiting.until();
    }

    private static String only(Http.Response pending) {
        assertIsOk(pending);
        var rows = JsonParser.parseString(getContent(pending)).getAsJsonArray();
        assertEquals(1, rows.size(), rows.toString());
        return rows.get(0).getAsJsonObject().get("id").getAsString();
    }

    private static String type(String heardLine) {
        return heardLine.substring(0, heardLine.indexOf(' '));
    }

    /** The question events heard for {@code a}, in order; a close a timer or Stop makes goes out on a thread of its own. */
    private void awaitHeard(String... expected) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(List.of(expected), heard));
    }
}
