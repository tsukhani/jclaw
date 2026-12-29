import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonParser;
import jobs.ToolRegistrationJob;
import models.Agent;
import models.Conversation;
import models.SubagentRun;
import models.Task;
import models.TaskRun;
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
import tools.ConversationListTool;
import utils.AppClock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * JCLAW-326 tests: {@code conversation_list} tool.
 *
 * <p>Each test seeds a parent agent and a handful of {@link SubagentRun} rows
 * the tool reads back. Ownership scope is baked into the WHERE clause, so
 * the first test seeds runs across two parents and asserts only the caller's
 * rows surface.
 */
class ConversationListToolTest extends TransactionalUnitTest {

    private Agent parentAgent;
    private Agent otherParent;
    private Agent childAgentA;
    private Agent childAgentB;
    private Instant nextStart = Instant.parse("2026-12-01T00:00:00Z");

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ConfigService.clearCache();
        new ToolRegistrationJob().doJob();
        parentAgent = AgentService.create("p-list", "openrouter", "gpt-4.1");
        otherParent = AgentService.create("p-other-list", "openrouter", "gpt-4.1");
        childAgentA = AgentService.create("c-list-a", "openrouter", "gpt-4.1");
        childAgentB = AgentService.create("c-list-b", "openrouter", "gpt-4.1");
        childAgentA.parentAgent = parentAgent;
        childAgentA.save();
        childAgentB.parentAgent = parentAgent;
        childAgentB.save();
    }

    @AfterEach
    void teardown() {
        EventLogger.clear();
    }

    @Test
    void toolIsRegisteredAndDiscoverable() throws Exception {
        // Name and category are properties of the tool itself, so they need
        // no registry at all.
        assertEquals(ConversationListTool.TOOL_NAME, new ConversationListTool().name());
        assertEquals("System", new ConversationListTool().category());
        // Only the registration is a registry fact, and reading it needs the
        // registry in a known state — an earlier class in this JVM may have stubbed it (JCLAW-894).
        ToolRegistryFixture.withCanonicalTools(() ->
                assertNotNull(ToolRegistry.lookupTool(ConversationListTool.TOOL_NAME), "conversation_list must be registered by ToolRegistrationJob"));
    }

    @Test
    void joinsSubagentLifecycleSerializationGroup() {
        // JCLAW-326 race fix: a model that emits subagent_spawn + a
        // follow-up conversation_list in the same assistant message must
        // see the just-spawned row in the list. Without the shared group,
        // list races spawn's SubagentRun INSERT commit and returns
        // count=0 — observed in the JCLAW-326 smoke test.
        var tool = new ConversationListTool();
        assertEquals("subagent_lifecycle", tool.serializationGroup(),
                "conversation_list must share the subagent_lifecycle group");
    }

    @Test
    void listReturnsParentOwnedRunsOnly() throws Exception {
        seedRun(parentAgent, childAgentA, "mine-1", SubagentRun.Status.RUNNING);
        seedRun(parentAgent, childAgentA, "mine-2", SubagentRun.Status.COMPLETED);
        // Foreign run belonging to a different parent.
        seedRun(otherParent, childAgentA, "stranger", SubagentRun.Status.RUNNING);

        var json = invokeTool(parentAgent.id, "{}");
        var parsed = JsonParser.parseString(json).getAsJsonObject();
        assertEquals(2, parsed.get("count").getAsInt(),
                "only caller-owned runs must surface, got: " + json);
        assertFalse(parsed.get("has_more").getAsBoolean());
        var runs = parsed.getAsJsonArray("runs");
        for (int i = 0; i < runs.size(); i++) {
            var label = runs.get(i).getAsJsonObject().get("label").getAsString();
            assertTrue(label.startsWith("mine-"),
                    "no foreign-parent runs in result, got label: " + label);
        }
    }

    @Test
    void filterByStatus() throws Exception {
        seedRun(parentAgent, childAgentA, "active-1", SubagentRun.Status.RUNNING);
        seedRun(parentAgent, childAgentA, "active-2", SubagentRun.Status.RUNNING);
        seedRun(parentAgent, childAgentA, "done", SubagentRun.Status.COMPLETED);

        var json = invokeTool(parentAgent.id, "{\"status\":\"RUNNING\"}");
        var parsed = JsonParser.parseString(json).getAsJsonObject();
        assertEquals(2, parsed.get("count").getAsInt(), json);
        var runs = parsed.getAsJsonArray("runs");
        for (int i = 0; i < runs.size(); i++) {
            assertEquals("RUNNING",
                    runs.get(i).getAsJsonObject().get("status").getAsString());
        }
    }

    @Test
    void filterByLabelGlobMatchesPrefix() throws Exception {
        seedRun(parentAgent, childAgentA, "probe-alpha", SubagentRun.Status.RUNNING);
        seedRun(parentAgent, childAgentA, "probe-beta", SubagentRun.Status.RUNNING);
        seedRun(parentAgent, childAgentA, "other-label", SubagentRun.Status.RUNNING);

        var json = invokeTool(parentAgent.id, "{\"labelGlob\":\"probe-*\"}");
        var parsed = JsonParser.parseString(json).getAsJsonObject();
        assertEquals(2, parsed.get("count").getAsInt(),
                "glob must match only probe-* rows, got: " + json);
    }

    @Test
    void filterByLabelGlobEscapesLiteralPercent() throws Exception {
        // A row whose label literally contains `%` must not match a glob that
        // doesn't intend to wildcard.
        seedRun(parentAgent, childAgentA, "10%complete", SubagentRun.Status.RUNNING);
        seedRun(parentAgent, childAgentA, "matching", SubagentRun.Status.RUNNING);

        // labelGlob="match*" should match "matching" only — the literal % in
        // "10%complete" must not act as a wildcard.
        var json = invokeTool(parentAgent.id, "{\"labelGlob\":\"match*\"}");
        var parsed = JsonParser.parseString(json).getAsJsonObject();
        assertEquals(1, parsed.get("count").getAsInt(), json);
        assertEquals("matching",
                parsed.getAsJsonArray("runs").get(0).getAsJsonObject()
                        .get("label").getAsString());
    }

    @Test
    void aGlobsStarsBecomePercentSignsAndWhatLikeReadsSpeciallyIsEscapedInPlace() {
        assertEquals("%a\\%b\\_c\\\\d%", ConversationListTool.globToLike("*a%b_c\\d*"));
        assertEquals("", ConversationListTool.globToLike(""));
    }

    @Test
    void filterByAgentId() throws Exception {
        seedRun(parentAgent, childAgentA, "via-a", SubagentRun.Status.RUNNING);
        seedRun(parentAgent, childAgentB, "via-b", SubagentRun.Status.RUNNING);

        var json = invokeTool(parentAgent.id,
                "{\"agentId\":" + childAgentB.id + "}");
        var parsed = JsonParser.parseString(json).getAsJsonObject();
        assertEquals(1, parsed.get("count").getAsInt(), json);
        assertEquals("via-b",
                parsed.getAsJsonArray("runs").get(0).getAsJsonObject()
                        .get("label").getAsString());
    }

    @Test
    void paginationLimitAndOffset() throws Exception {
        // Five runs, ordered by startedAt DESC. labels carry the seeding index.
        IntStream.range(0, 5).forEach(i -> {
            var label = "row-" + i;
            // A minute apart, so ORDER BY startedAt DESC has no tie to break.
            var startedAt = nextStart;
            nextStart = nextStart.plusSeconds(60);
            AppClock.runWith(Clock.fixed(startedAt, ZoneOffset.UTC),
                    () -> seedRun(parentAgent, childAgentA, label, SubagentRun.Status.RUNNING));
        });
        // limit=2, offset=2 over 5 rows → returns rows 3,4 (counting from the
        // newest as 1); has_more=true (one more remains).
        var json = invokeTool(parentAgent.id, "{\"limit\":2,\"offset\":2}");
        var parsed = JsonParser.parseString(json).getAsJsonObject();
        assertEquals(2, parsed.get("count").getAsInt(), json);
        assertTrue(parsed.get("has_more").getAsBoolean(),
                "5 rows with limit=2, offset=2 leaves one beyond → has_more=true, got: " + json);
    }

    @Test
    void outcomePreviewTruncatedAt200Chars() throws Exception {
        var longOutcome = "x".repeat(500);
        Tx.run(() -> {
            var run = new SubagentRun();
            run.parentAgent = parentAgent;
            run.childAgent = childAgentA;
            run.parentConversation = ConversationService.create(parentAgent, "web", "u-trunc");
            run.childConversation = ConversationService.create(childAgentA, "subagent", null);
            run.label = "long";
            run.status = SubagentRun.Status.COMPLETED;
            run.endedAt = Instant.now();
            run.outcome = longOutcome;
            run.save();
        });
        var json = invokeTool(parentAgent.id, "{}");
        var parsed = JsonParser.parseString(json).getAsJsonObject();
        var preview = parsed.getAsJsonArray("runs").get(0).getAsJsonObject()
                .get("outcomePreview").getAsString();
        assertTrue(preview.length() <= ConversationListTool.OUTCOME_PREVIEW_MAX_CHARS,
                "preview must be ≤ 200 chars, got len: " + preview.length());
        assertTrue(preview.endsWith("..."),
                "truncated preview must carry the ellipsis marker, got: " + preview);
    }

    @Test
    void nullLabelRendersAsNull() throws Exception {
        Tx.run(() -> {
            var run = new SubagentRun();
            run.parentAgent = parentAgent;
            run.childAgent = childAgentA;
            run.parentConversation = ConversationService.create(parentAgent, "web", "u-nullbl");
            run.childConversation = ConversationService.create(childAgentA, "subagent", null);
            run.label = null;
            run.status = SubagentRun.Status.RUNNING;
            run.save();
        });
        var json = invokeTool(parentAgent.id, "{}");
        var parsed = JsonParser.parseString(json).getAsJsonObject();
        var row = parsed.getAsJsonArray("runs").get(0).getAsJsonObject();
        assertTrue(row.get("label").isJsonNull(),
                "null label must serialize as JSON null, got: " + json);
    }

    @Test
    void aRowCarriesItsIdsAsStringsAndAnOpenRunsEndAsNull() throws Exception {
        var running = seedRun(parentAgent, childAgentA, "row-shape", SubagentRun.Status.RUNNING);
        var json = invokeTool(parentAgent.id, "{}");
        var row = JsonParser.parseString(json).getAsJsonObject().getAsJsonArray("runs").get(0).getAsJsonObject();

        assertEquals(List.of("runId", "childConversationId", "childAgentId", "label", "status", "startedAt",
                "endedAt", "outcomePreview"), List.copyOf(row.keySet()));
        assertEquals(String.valueOf(running.id), row.get("runId").getAsString());
        assertEquals(String.valueOf(running.childConversation.id), row.get("childConversationId").getAsString());
        assertEquals(String.valueOf(childAgentA.id), row.get("childAgentId").getAsString());
        assertEquals("row-shape", row.get("label").getAsString());
        assertEquals("RUNNING", row.get("status").getAsString());
        var startedAt = Instant.parse(row.get("startedAt").getAsString());
        assertTrue(Duration.between(running.startedAt, startedAt).abs().toMillis() < 1, json);
        assertTrue(row.get("endedAt").isJsonNull(), json);
        assertTrue(row.get("outcomePreview").isJsonNull(), json);
    }

    // ──────── turns others read (JF-1057) ────────

    @Test
    void onAGuestsTurnOnlyTheRunsStartedFromTheirChatAreListed() throws Exception {
        var guestChat = ConversationService.create(parentAgent, "telegram", "4242");
        var ownersChat = ConversationService.create(parentAgent, "web", "u-owner");
        runStartedFrom(guestChat, null, "for-the-guest-1", SubagentRun.Status.COMPLETED);
        runStartedFrom(ownersChat, null, "for-the-owner", SubagentRun.Status.COMPLETED);
        runStartedFrom(null, fire(true), "of-the-owners-task", SubagentRun.Status.COMPLETED);
        runStartedFrom(guestChat, null, "for-the-guest-2", SubagentRun.Status.RUNNING);

        assertEquals("count 2, has_more false, [for-the-guest-2, for-the-guest-1]",
                page(invokeTool(parentAgent.id, "{}", false, guestChat.id, null)));
    }

    @Test
    void onAGuestsTurnAFilterNarrowsOnlyTheRunsStartedFromTheirChat() throws Exception {
        var guestChat = ConversationService.create(parentAgent, "telegram", "4242");
        var ownersChat = ConversationService.create(parentAgent, "web", "u-owner");
        runStartedFrom(guestChat, null, "for-the-guest-done", SubagentRun.Status.COMPLETED);
        runStartedFrom(ownersChat, null, "for-the-owner-running", SubagentRun.Status.RUNNING);
        runStartedFrom(guestChat, null, "for-the-guest-running", SubagentRun.Status.RUNNING);

        assertEquals("count 1, has_more false, [for-the-guest-running]",
                page(invokeTool(parentAgent.id, "{\"status\":\"RUNNING\"}", false, guestChat.id, null)));
    }

    @Test
    void onAGuestsTurnInAChatThatStartedNoRunNoneAreListed() throws Exception {
        var guestChat = ConversationService.create(parentAgent, "telegram", "4242");
        var ownersChat = ConversationService.create(parentAgent, "web", "u-owner");
        runStartedFrom(ownersChat, null, "for-the-owner", SubagentRun.Status.RUNNING);

        assertEquals("count 0, has_more false, []", page(invokeTool(parentAgent.id, "{}", false, guestChat.id, null)));
    }

    @Test
    void onAGuestsTurnAPageHoldingAllTheirRunsHasNoMore() throws Exception {
        var guestChat = ConversationService.create(parentAgent, "telegram", "4242");
        var ownersChat = ConversationService.create(parentAgent, "web", "u-owner");
        runStartedFrom(ownersChat, null, "for-the-owner-1", SubagentRun.Status.COMPLETED);
        runStartedFrom(guestChat, null, "for-the-guest-1", SubagentRun.Status.COMPLETED);
        runStartedFrom(guestChat, null, "for-the-guest-2", SubagentRun.Status.COMPLETED);
        runStartedFrom(ownersChat, null, "for-the-owner-2", SubagentRun.Status.COMPLETED);

        assertEquals("count 2, has_more false, [for-the-guest-2, for-the-guest-1]",
                page(invokeTool(parentAgent.id, "{\"limit\":2}", false, guestChat.id, null)));
    }

    @Test
    void onAGuestsTurnOneRunPastThePageHasMore() throws Exception {
        var guestChat = ConversationService.create(parentAgent, "telegram", "4242");
        var ownersChat = ConversationService.create(parentAgent, "web", "u-owner");
        runStartedFrom(guestChat, null, "for-the-guest-1", SubagentRun.Status.COMPLETED);
        runStartedFrom(ownersChat, null, "for-the-owner", SubagentRun.Status.COMPLETED);
        runStartedFrom(guestChat, null, "for-the-guest-2", SubagentRun.Status.COMPLETED);
        runStartedFrom(guestChat, null, "for-the-guest-3", SubagentRun.Status.COMPLETED);

        assertEquals("count 2, has_more true, [for-the-guest-3, for-the-guest-2]",
                page(invokeTool(parentAgent.id, "{\"limit\":2}", false, guestChat.id, null)));
        assertEquals("count 1, has_more false, [for-the-guest-1]",
                page(invokeTool(parentAgent.id, "{\"limit\":2,\"offset\":2}", false, guestChat.id, null)));
    }

    @Test
    void inAGroupTheOwnerSpeaksInOnlyTheGroupsRunsAreListed() throws Exception {
        var group = ConversationService.create(parentAgent, "telegram", "-100777");
        var ownersChat = ConversationService.create(parentAgent, "web", "u-owner");
        runStartedFrom(group, null, "for-the-group", SubagentRun.Status.COMPLETED);
        runStartedFrom(ownersChat, null, "for-the-owner", SubagentRun.Status.COMPLETED);

        assertEquals("count 1, has_more false, [for-the-group]",
                page(invokeTool(parentAgent.id, "{}", true, group.id, null)));
    }

    @Test
    void theOwnersOwnChatOnAChannelListsEveryRun() throws Exception {
        var ownerDm = ConversationService.create(parentAgent, "telegram", "4242");
        var ownersChat = ConversationService.create(parentAgent, "web", "u-owner");
        runStartedFrom(ownersChat, null, "for-the-owner", SubagentRun.Status.COMPLETED);
        runStartedFrom(null, fire(false), "of-a-task", SubagentRun.Status.COMPLETED);
        runStartedFrom(ownerDm, null, "from-the-dm", SubagentRun.Status.RUNNING);

        assertEquals("count 3, has_more false, [from-the-dm, of-a-task, for-the-owner]",
                page(invokeTool(parentAgent.id, "{}", true, ownerDm.id, null)));
    }

    @Test
    void aTaskOthersReadListsOnlyTheRunsOfItsOwnFire() throws Exception {
        var thisFire = fire(false);
        var ownersChat = ConversationService.create(parentAgent, "web", "u-owner");
        runStartedFrom(null, thisFire, "of-this-fire", SubagentRun.Status.COMPLETED);
        runStartedFrom(null, fire(false), "of-another-fire", SubagentRun.Status.COMPLETED);
        runStartedFrom(ownersChat, null, "for-the-owner", SubagentRun.Status.COMPLETED);

        assertEquals("count 1, has_more false, [of-this-fire]",
                page(invokeTool(parentAgent.id, "{}", false, null, thisFire.id)));
    }

    @Test
    void aTaskTheOwnerReadsAloneListsEveryRun() throws Exception {
        var ownersFire = fire(true);
        var ownersChat = ConversationService.create(parentAgent, "web", "u-owner");
        runStartedFrom(ownersChat, null, "for-the-owner", SubagentRun.Status.COMPLETED);
        runStartedFrom(null, fire(false), "of-another-fire", SubagentRun.Status.COMPLETED);

        assertEquals("count 2, has_more false, [of-another-fire, for-the-owner]",
                page(invokeTool(parentAgent.id, "{}", false, null, ownersFire.id)));
    }

    @Test
    void aTurnOthersReadInNoConversationOrTaskListsNone() throws Exception {
        var ownersChat = ConversationService.create(parentAgent, "web", "u-owner");
        runStartedFrom(ownersChat, null, "for-the-owner", SubagentRun.Status.COMPLETED);

        assertEquals("count 0, has_more false, []", page(invokeTool(parentAgent.id, "{}", false, null, null)));
    }

    // ──────── helpers ────────

    private SubagentRun seedRun(Agent parent, Agent child, String label,
                                 SubagentRun.Status status) {
        return Tx.run(() -> {
            var pc = ConversationService.create(parent, "web", "u-" + label);
            var cc = ConversationService.create(child, "subagent", null);
            cc.parentConversation = pc;
            cc.save();
            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = pc;
            run.childConversation = cc;
            run.label = label;
            run.status = status;
            if (status != SubagentRun.Status.RUNNING) {
                run.endedAt = Instant.now();
                run.outcome = "test outcome for " + label;
            }
            run.save();
            return run;
        });
    }

    /**
     * A run of {@link #parentAgent} labelled {@code label}, started from chat {@code from} or task run {@code fire}, each
     * one a minute after the last so the list's newest-first order is fixed.
     */
    private SubagentRun runStartedFrom(Conversation from, TaskRun fire, String label, SubagentRun.Status status) {
        var startedAt = nextStart;
        nextStart = nextStart.plusSeconds(60);
        return Tx.run(() -> {
            var child = ConversationService.create(childAgentA, "subagent", null);
            child.parentConversation = from;
            child.save();
            var run = new SubagentRun();
            run.parentAgent = parentAgent;
            run.childAgent = childAgentA;
            run.parentConversation = from;
            run.parentTaskRun = fire;
            run.childConversation = child;
            run.label = label;
            run.status = status;
            run.startedAt = startedAt;
            if (status != SubagentRun.Status.RUNNING) {
                run.endedAt = startedAt.plusSeconds(1);
                run.outcome = "outcome of " + label;
            }
            run.save();
            return run;
        });
    }

    /** A finished fire of a task of {@link #parentAgent}, whose replies only its owner reads or not. */
    private TaskRun fire(boolean ownerReadsAlone) {
        return Tx.run(() -> {
            var task = new Task();
            task.agent = parentAgent;
            task.name = "list-fire-" + System.nanoTime();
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

    /** A list result's {@code count}, {@code has_more} and run labels, in its order. */
    private static String page(String json) {
        var parsed = JsonParser.parseString(json).getAsJsonObject();
        var labels = new ArrayList<String>();
        parsed.getAsJsonArray("runs").forEach(run -> labels.add(run.getAsJsonObject().get("label").getAsString()));
        return "count " + parsed.get("count").getAsInt() + ", has_more " + parsed.get("has_more").getAsBoolean()
                + ", " + labels;
    }

    private String invokeTool(Long callerAgentId, String argsJson) throws Exception {
        return invokeTool(callerAgentId, argsJson, true, null, null);
    }

    /**
     * {@link #invokeTool(Long, String)} on a turn the binding owner did or did not send, inside conversation
     * {@code conversationId} or task run {@code taskRunId}; with neither, a task fire.
     */
    private String invokeTool(Long callerAgentId, String argsJson, boolean ownerInitiated, Long conversationId,
                              Long taskRunId) throws Exception {
        commitAndReopen();
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var caller = Tx.run(() -> (Agent) Agent.findById(callerAgentId));
                var tool = new ConversationListTool();
                resultRef.set(OwnerTagFixture.onTurn(ownerInitiated, conversationId, () -> ToolContext.withScope(
                        conversationId, taskRunId, () -> tool.execute(argsJson, caller))));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(10_000);
        assertFalse(thread.isAlive(), "conversation_list must complete within 10s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }

    private static void commitAndReopen() {
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }
}
