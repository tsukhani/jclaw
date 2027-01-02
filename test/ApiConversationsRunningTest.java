import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.ConversationService;
import services.SubagentRegistry;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The running state the Conversations page reads: each row says whether a turn owns the conversation now and since
 * when (JF-1189), and how much of its background work is going (JF-1193); the list's {@code active} filter splits the
 * conversations with either from the paged rest, and the filter delete skips them as the page's count does.
 */
class ApiConversationsRunningTest extends FunctionalTest {

    private static final Instant TOOK_AT = Instant.parse("2026-12-16T04:00:00Z");

    private Agent agent;
    private long running;
    private long idle;
    private long other;
    private final List<Long> created = new ArrayList<>();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\":\"admin\",\"password\":\"changeme\"}"));
        agent = Tx.run(() -> newAgent("running-list-agent"));
        running = Tx.run(() -> newConv(agent, "u-running", "running"));
        idle = Tx.run(() -> newConv(agent, "u-idle", "idle"));
        other = Tx.run(() -> newConv(agent, "u-other", "other"));
        // The queue is process-global and keyed by id: a state an earlier class left at one of these ids would read
        // as a turn running here.
        created.addAll(List.of(running, idle, other));
        created.forEach(ConversationQueue::forgetForTest);
    }

    @AfterEach
    void forgetQueues() {
        created.forEach(ConversationQueue::forgetForTest);
        created.clear();
    }

    @Test
    void aRowSaysATurnIsRunningInItAndWhenThatTurnTookIt() {
        var gen = takeAt(running, TOOK_AT);
        try {
            var row = row(running);
            assertTrue(row.get("running").getAsBoolean());
            assertEquals("2026-12-16T04:00:00Z", row.get("runningSince").getAsString());

            var idleRow = row(idle);
            assertFalse(idleRow.get("running").getAsBoolean());
            assertFalse(idleRow.has("runningSince"), idleRow.toString());
        } finally {
            ConversationQueue.releaseOwnership(running, gen);
        }
    }

    @Test
    void activeTrueListsOnlyTheConversationsATurnIsRunningIn() {
        var gen = takeAt(running, TOOK_AT);
        try {
            var resp = GET("/api/conversations?active=true");

            assertEquals(List.of(running), ids(resp));
            assertEquals("1", resp.getHeader("X-Total-Count"));
        } finally {
            ConversationQueue.releaseOwnership(running, gen);
        }
    }

    @Test
    void activeFalseLeavesThemOutOfThePageAndItsTotal() {
        var gen = takeAt(running, TOOK_AT);
        try {
            var resp = GET("/api/conversations?active=false");

            assertEquals(sorted(idle, other), sorted(ids(resp)));
            assertEquals("2", resp.getHeader("X-Total-Count"));
        } finally {
            ConversationQueue.releaseOwnership(running, gen);
        }
    }

    @Test
    void whileNothingRunsActiveTrueListsNothingAndActiveFalseEverything() {
        var none = GET("/api/conversations?active=true");
        assertEquals(List.of(), ids(none));
        assertEquals("0", none.getHeader("X-Total-Count"));

        var all = GET("/api/conversations?active=false");
        assertEquals(sorted(running, idle, other), sorted(ids(all)));
        assertEquals("3", all.getHeader("X-Total-Count"));
    }

    /** The chat sidebar and command palette send no active param and must keep every conversation. */
    @Test
    void theListWithoutTheActiveParamKeepsRunningConversations() {
        var gen = takeAt(running, TOOK_AT);
        try {
            assertEquals(sorted(running, idle, other), sorted(ids(GET("/api/conversations"))));
        } finally {
            ConversationQueue.releaseOwnership(running, gen);
        }
    }

    /** The page's three requests: Running, then Pinned and the paged list, each leaving out the running ones. */
    @Test
    void aPinnedConversationATurnIsRunningInIsListedAsRunningAndNotAsPinned() {
        assertIsOk(PUT("/api/conversations/" + running + "/pin", "application/json", ""));
        assertIsOk(PUT("/api/conversations/" + idle + "/pin", "application/json", ""));
        var gen = takeAt(running, TOOK_AT);
        try {
            assertEquals(List.of(running), ids(GET("/api/conversations?active=true")));
            assertEquals(List.of(idle), ids(GET("/api/conversations?pinned=true&active=false")));
            assertEquals(List.of(other), ids(GET("/api/conversations?pinned=false&active=false")));
        } finally {
            ConversationQueue.releaseOwnership(running, gen);
        }
    }

    @Test
    void aTurnEndingReturnsTheConversationToThePage() {
        var gen = takeAt(running, TOOK_AT);
        ConversationQueue.releaseOwnership(running, gen);

        assertEquals(List.of(), ids(GET("/api/conversations?active=true")));
        assertEquals(sorted(running, idle, other), sorted(ids(GET("/api/conversations?active=false"))));
        var row = row(running);
        assertFalse(row.get("running").getAsBoolean());
        assertFalse(row.has("runningSince"), row.toString());
    }

    /** A restart's notice holds the conversation as a turn would, with no turn whose start it could show. */
    @Test
    void aNoticeHoldIsRunningWithNoStartTime() {
        long gen = ConversationQueue.holdForNotice(running);
        try {
            var row = row(running);
            assertTrue(row.get("running").getAsBoolean());
            assertFalse(row.has("runningSince"), row.toString());
            assertEquals(List.of(running), ids(GET("/api/conversations?active=true")));
        } finally {
            ConversationQueue.handOn(running, gen);
        }
        assertFalse(row(running).get("running").getAsBoolean());
    }

    @Test
    void aTurnARestartWaitsForIsRunningWithNoStartTimeFromItsEndUntilTheRestart() {
        var gen = takeAt(running, TOOK_AT);
        assertNotNull(ConversationQueue.holdAtTurnEnd(running));
        ConversationQueue.drain(running, gen);
        try {
            var row = row(running);
            assertTrue(row.get("running").getAsBoolean());
            assertFalse(row.has("runningSince"), row.toString());
            assertEquals(List.of(running), ids(GET("/api/conversations?active=true")));
        } finally {
            ConversationQueue.releaseTurnEndHold(running);
        }
        assertFalse(row(running).get("running").getAsBoolean());
    }

    @Test
    void aLinkedGroupsRowsSayWhichMemberIsRunning() {
        assertIsOk(PUT("/api/conversations/" + running + "/links/" + idle, "application/json", ""));
        var gen = takeAt(running, TOOK_AT);
        try {
            var groups = JsonParser.parseString(getContent(GET("/api/conversations/groups"))).getAsJsonArray();
            assertEquals(1, groups.size(), groups.toString());
            var members = groups.get(0).getAsJsonObject().getAsJsonArray("conversations");
            var runningById = new TreeMap<Long, Boolean>();
            for (JsonElement m : members) {
                runningById.put(m.getAsJsonObject().get("id").getAsLong(),
                        m.getAsJsonObject().get("running").getAsBoolean());
            }
            assertEquals(Map.of(running, true, idle, false), runningById);
        } finally {
            ConversationQueue.releaseOwnership(running, gen);
        }
    }

    @Test
    void aRowCountsItsBackgroundWorkGoingAndActiveTrueListsItWithNoTurnRunning() {
        runningSubagentIn(idle);

        var row = row(idle);
        assertFalse(row.get("running").getAsBoolean());
        assertEquals(1, row.get("backgroundGoing").getAsInt());
        assertEquals(0, row(other).get("backgroundGoing").getAsInt());
        var active = GET("/api/conversations?active=true");
        assertEquals(List.of(idle), ids(active));
        assertEquals("1", active.getHeader("X-Total-Count"));
        assertEquals(sorted(running, other), sorted(ids(GET("/api/conversations?active=false"))));
    }

    @Test
    void aConversationWithATurnAndBackgroundWorkIsListedOnceWithBoth() {
        runningSubagentIn(running);
        runningSubagentIn(running);
        var gen = takeAt(running, TOOK_AT);
        try {
            var active = GET("/api/conversations?active=true");
            assertEquals(List.of(running), ids(active));
            var row = JsonParser.parseString(getContent(active)).getAsJsonArray().get(0).getAsJsonObject();
            assertTrue(row.get("running").getAsBoolean());
            assertEquals(2, row.get("backgroundGoing").getAsInt());
        } finally {
            ConversationQueue.releaseOwnership(running, gen);
        }
    }

    @Test
    void aRunTheChatsTurnWaitsForIsNotCountedAsBackgroundWork() {
        var held = runningSubagentIn(running);
        runningSubagentIn(running);
        var gen = takeAt(running, TOOK_AT);
        try (var _ = SubagentRegistry.turnWaitsFor(List.of(held))) {
            var row = row(running);
            assertTrue(row.get("running").getAsBoolean());
            assertEquals(1, row.get("backgroundGoing").getAsInt());
            assertEquals(List.of(running), ids(GET("/api/conversations?active=true")));
        } finally {
            ConversationQueue.releaseOwnership(running, gen);
        }
    }

    @Test
    void backgroundWorkEndingReturnsTheConversationToThePage() {
        var run = runningSubagentIn(idle);
        Tx.run(() -> {
            SubagentRun row = SubagentRun.findById(run);
            row.status = SubagentRun.Status.COMPLETED;
            row.endedAt = AppClock.now();
            row.save();
            return null;
        });

        assertEquals(List.of(), ids(GET("/api/conversations?active=true")));
        assertEquals(0, row(idle).get("backgroundGoing").getAsInt());
    }

    /** "Delete all N matching" quotes the paged list's total, which leaves running conversations out. */
    @Test
    void deleteByFilterSkipsAConversationATurnIsRunningIn() {
        var gen = takeAt(running, TOOK_AT);
        try {
            int deleted = Tx.run(() ->
                    ConversationService.deleteByFilter(null, null, null, null, null, null, null, null));

            assertEquals(2, deleted);
            assertEquals(List.of(running), Tx.run(() -> {
                List<Conversation> left = Conversation.findAll();
                return left.stream().map(c -> c.id).toList();
            }));
        } finally {
            ConversationQueue.releaseOwnership(running, gen);
        }
    }

    @Test
    void deleteByFilterSkipsAConversationWithBackgroundWorkGoing() {
        runningSubagentIn(idle);

        int deleted = Tx.run(() ->
                ConversationService.deleteByFilter(null, null, null, null, null, null, null, null));

        assertEquals(2, deleted);
        assertEquals(List.of(idle), Tx.run(() -> {
            List<Conversation> left = Conversation.findAll();
            return left.stream().map(c -> c.id).filter(created::contains).toList();
        }));
    }

    @Test
    void deleteByFilterTakesAConversationOnceItsTurnHasEnded() {
        var gen = takeAt(running, TOOK_AT);
        ConversationQueue.releaseOwnership(running, gen);

        int deleted = Tx.run(() ->
                ConversationService.deleteByFilter(null, null, null, null, null, null, null, null));

        assertEquals(3, deleted);
    }

    // ── helpers ───────────────────────────────────────────────────────

    /** A subagent run the agent started in {@code conversationId}, running; its child conversation is not listed. */
    private long runningSubagentIn(long conversationId) {
        return Tx.run(() -> {
            var helper = newAgent("running-list-helper-" + System.nanoTime());
            var run = new SubagentRun();
            run.parentAgent = Agent.findById(agent.id);
            run.childAgent = helper;
            run.parentConversation = Conversation.findById(conversationId);
            Conversation child = Conversation.findById(newConv(helper, "u-child", "child"));
            child.parentConversation = run.parentConversation;
            child.save();
            run.childConversation = child;
            run.startedAt = AppClock.now();
            run.save();
            return run.id;
        });
    }

    private long takeAt(long conversationId, Instant at) {
        return AppClock.callWith(Clock.fixed(at, ZoneOffset.UTC), () -> ConversationQueue.tryAcquireOwnership(
                conversationId, new QueuedMessage("hi", "web", "admin", agent), null));
    }

    private JsonObject row(long id) {
        var resp = GET("/api/conversations/" + id);
        assertIsOk(resp);
        return JsonParser.parseString(getContent(resp)).getAsJsonObject();
    }

    private static List<Long> ids(Http.Response resp) {
        assertIsOk(resp);
        JsonArray rows = JsonParser.parseString(getContent(resp)).getAsJsonArray();
        return rows.asList().stream().map(r -> r.getAsJsonObject().get("id").getAsLong()).toList();
    }

    private static List<Long> sorted(Long... ids) {
        return sorted(List.of(ids));
    }

    private static List<Long> sorted(List<Long> ids) {
        return ids.stream().sorted().toList();
    }

    private static Agent newAgent(String name) {
        var a = new Agent();
        a.name = name;
        a.modelProvider = "openrouter";
        a.modelId = "gpt-4.1";
        a.enabled = true;
        a.save();
        return a;
    }

    private static long newConv(Agent agent, String peer, String preview) {
        var c = ConversationService.create(agent, "web", peer);
        c.preview = preview;
        c.save();
        return c.id;
    }
}
