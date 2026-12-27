import agents.ToolContext;
import agents.ToolRegistry;
import models.Agent;
import models.Conversation;
import models.Message;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.TimezoneResolver;
import services.Tx;
import services.search.DirectLuceneMessageSearchRepository;
import services.search.LuceneIndexer;
import services.search.MessageSearchTestHooks;
import services.search.SearchIndexRebuild;
import tools.ConversationSearchTool;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * JCLAW-1065: the tool's permission boundary is the point of the story, so these lean
 * on the negative cases. A caller reaches its own conversations and those of every
 * agent beneath it at any depth; it reaches no other agent's, and a subagent cannot
 * read upward to its parent.
 */
class ConversationSearchToolTest extends UnitTest {

    /** Message-body marker, deliberately absent from every query string. */
    private static final String BODY = "bodymarkerxyzzy";

    private ConversationSearchTool tool;

    @BeforeEach
    void setup() {
        LuceneTestIndex.openForTest();
        Fixtures.deleteDatabase();
        // MessageSearch returns an empty list until a repository is installed, and test
        // mode never initializes one — without this every search silently finds nothing
        // and the boundary assertions below would pass without exercising the boundary.
        MessageSearchTestHooks.setRepository(new DirectLuceneMessageSearchRepository());
        tool = new ConversationSearchTool();
    }

    @AfterEach
    void teardown() {
        MessageSearchTestHooks.setRepository(null);
        LuceneTestIndex.release();
    }

    private static Agent newAgent(String prefix, Agent parent) {
        var a = new Agent();
        a.name = prefix + "-" + System.nanoTime();
        a.modelProvider = "test-provider";
        a.modelId = "test-model";
        a.enabled = true;
        a.parentAgent = parent;
        a.save();
        return a;
    }

    /** A search on a turn its owner sends, or with no conversation, a fire of a task the operator made in web chat. */
    private static String search(ConversationSearchTool tool, Agent caller, String query) {
        return OwnerTagFixture.onTurn(true, ToolContext.conversationId(),
                () -> tool.execute("{\"query\":\"" + query + "\"}", caller));
    }

    /** {@code args} searched in conversation {@code conversationId}, or with none as a task fire. */
    private static String searchAs(boolean ownerInitiated, long agentId, Long conversationId, String args) {
        var caller = Tx.run(() -> Agent.<Agent>findById(agentId));
        return OwnerTagFixture.onTurn(ownerInitiated, conversationId, () -> ToolContext.withConversation(
                conversationId, () -> new ConversationSearchTool().execute(args, caller)));
    }

    private static List<String> sortedLines(String out) {
        var lines = new ArrayList<>(List.of(out.split("\n")));
        lines.sort(null);
        return lines;
    }

    @Test
    void findsAMessageInTheCallersOwnConversation() {
        var token = "convsearchowntoken";
        long agentId = Tx.run(() -> {
            var agent = newAgent("cs-own", null);
            var convo = ConversationService.create(agent, "web", "c-" + System.nanoTime());
            ConversationService.appendUserMessage(convo, BODY + " " + token);
            return agent.id;
        });

        var out = search(tool, Tx.run(() -> Agent.<Agent>findById(agentId)), token);

        assertTrue(out.contains(BODY), "the caller's own message must be returned, got: " + out);
    }

    @Test
    void aSecondAgentCannotSeeTheFirstAgentsConversation() {
        var token = "convsearchprivatetoken";
        long otherId = Tx.run(() -> {
            var owner = newAgent("cs-owner", null);
            var convo = ConversationService.create(owner, "web", "c-" + System.nanoTime());
            ConversationService.appendUserMessage(convo, BODY + " " + token);
            return newAgent("cs-other", null).id;
        });

        var out = search(tool, Tx.run(() -> Agent.<Agent>findById(otherId)), token);

        // Assert on the message body, not the token: the tool echoes the query back in
        // its no-match line, so a token check would pass even on a total leak.
        assertFalse(out.contains(BODY),
                "an unrelated agent must not receive another agent's conversation content, got: " + out);
    }

    @Test
    void aParentCanFindItsSubagentsConversation() {
        var token = "convsearchchildtoken";
        long parentId = Tx.run(() -> {
            var parent = newAgent("cs-parent", null);
            var child = newAgent("cs-child", parent);
            var pc = ConversationService.create(parent, "web", "p-" + System.nanoTime());
            var cc = ConversationService.create(child, "subagent", null);
            cc.parentConversation = pc;
            cc.save();
            ConversationService.appendUserMessage(cc, BODY + " " + token);

            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = pc;
            run.childConversation = cc;
            run.label = "run-label";
            run.status = SubagentRun.Status.COMPLETED;
            run.endedAt = Instant.now();
            run.save();
            return parent.id;
        });

        var out = search(tool, Tx.run(() -> Agent.<Agent>findById(parentId)), token);

        assertTrue(out.contains(BODY),
                "work delegated to a subagent is still the caller's own, got: " + out);
    }

    @Test
    void aSubagentCannotSeeItsParentsConversation() {
        var token = "convsearchparenttoken";
        long childId = Tx.run(() -> {
            var parent = newAgent("cs-pparent", null);
            var child = newAgent("cs-pchild", parent);
            var pc = ConversationService.create(parent, "web", "p-" + System.nanoTime());
            var cc = ConversationService.create(child, "subagent", null);
            cc.parentConversation = pc;
            cc.save();
            ConversationService.appendUserMessage(pc, BODY + " " + token);

            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = child;
            run.parentConversation = pc;
            run.childConversation = cc;
            run.label = "run-label";
            run.status = SubagentRun.Status.COMPLETED;
            run.endedAt = Instant.now();
            run.save();
            return child.id;
        });

        var out = search(tool, Tx.run(() -> Agent.<Agent>findById(childId)), token);

        assertFalse(out.contains(BODY),
                "the reach is parent-to-child only; a child must not read upward, got: " + out);
    }

    @Test
    void reachesAGrandchildSubagentsConversation() {
        var token = "convsearchgrandchildtoken";
        long rootId = Tx.run(() -> {
            var root = newAgent("cs-root", null);
            var mid = newAgent("cs-mid", root);
            var leaf = newAgent("cs-leaf", mid);
            var lc = ConversationService.create(leaf, "subagent", null);
            ConversationService.appendUserMessage(lc, BODY + " " + token);
            return root.id;
        });

        var out = search(tool, Tx.run(() -> Agent.<Agent>findById(rootId)), token);

        assertTrue(out.contains(BODY),
                "the subtree is transitive: a grandchild's conversation is still the "
                        + "caller's own work, got: " + out);
    }

    @Test
    void excludesTheConversationTheCallerIsCurrentlyIn() {
        // The caller's own question lands in this conversation and is indexed before the
        // tool runs, so without the exclusion "which conversation discussed X" answers
        // "the one you are in".
        var token = "convsearchcurrenttoken";
        var ids = Tx.run(() -> {
            var agent = newAgent("cs-cur", null);
            var older = ConversationService.create(agent, "web", "old-" + System.nanoTime());
            ConversationService.appendUserMessage(older, BODY + " " + token);
            var current = ConversationService.create(agent, "web", "cur-" + System.nanoTime());
            ConversationService.appendUserMessage(current, "asking about " + token);
            return List.of(agent.id, current.id, older.id);
        });
        var caller = Tx.run(() -> Agent.<Agent>findById(ids.getFirst()));

        var out = ToolContext.withConversation(ids.get(1), () -> search(tool, caller, token));

        assertFalse(out.contains("conversation " + ids.get(1)),
                "the current conversation must not be returned to itself, got: " + out);
        assertTrue(out.contains("conversation " + ids.get(2)),
                "the earlier conversation is what the caller is looking for, got: " + out);
    }

    // ─── the current conversation's messages out of view (JF-419) ──────────

    private static final Instant T0 = Instant.parse("2026-03-01T09:00:00Z");

    /** A user message written {@code minutes} after {@link #T0}. */
    private static Message writtenAt(Conversation convo, int minutes, String content) {
        var m = ConversationService.appendUserMessage(convo, content);
        m.createdAt = T0.plusSeconds(60L * minutes);
        // createdAt is updatable = false, so only a bulk update can date the row.
        JPA.em().createQuery("UPDATE Message m SET m.createdAt = :at WHERE m.id = :id")
                .setParameter("at", m.createdAt).setParameter("id", m.id).executeUpdate();
        return m;
    }

    /** The tool's line for {@code m}. */
    private static String line(Message m) {
        return line(m, m.content);
    }

    /** The tool's line for {@code m}, quoting {@code text}. */
    private static String line(Message m, String text) {
        var zone = TimezoneResolver.appZone();
        return "- conversation %d | %s (%s) | user: %s".formatted(m.conversation.id,
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(m.createdAt.atZone(zone)), zone.getId(), text);
    }

    private static String matches(String query, Message... rows) {
        return "%d match(es) for \"%s\":%n%s".formatted(rows.length, query,
                String.join("\n", Arrays.stream(rows).map(ConversationSearchToolTest::line).toList()));
    }

    /** The caller, the conversation it searches from, and the answers the test accepts. */
    private record CurrentRows(long agentId, long conversationId, List<String> expected) {}

    private static String searchIn(CurrentRows rows, String args) {
        var caller = Tx.run(() -> Agent.<Agent>findById(rows.agentId()));
        return ToolContext.withConversation(rows.conversationId(), () -> new ConversationSearchTool().execute(args, caller));
    }

    @Test
    void findsTheCurrentConversationsMessagesFromBeforeItsCompactionFloorAndNoneAfter() {
        var token = "convsearchfloortoken";
        var rows = Tx.run(() -> {
            var agent = newAgent("cs-floor", null);
            var current = ConversationService.create(agent, "web", "cur-" + System.nanoTime());
            var summarized = writtenAt(current, 0, "summarized " + token);
            writtenAt(current, 20, "still in view " + token);
            current.compactionSince = T0.plusSeconds(60L * 10);
            current.save();
            var stranger = newAgent("cs-floor-other", null);
            writtenAt(ConversationService.create(stranger, "web", "x-" + System.nanoTime()), 0, "theirs " + token);
            return new CurrentRows(agent.id, current.id, List.of(matches(token, summarized)));
        });

        assertEquals(rows.expected().getFirst(), searchIn(rows, "{\"query\":\"" + token + "\"}"));
    }

    @Test
    void aResetAfterTheCompactionFloorMovesTheLineToTheReset() {
        var token = "convsearchresettoken";
        var rows = Tx.run(() -> {
            var agent = newAgent("cs-reset", null);
            var current = ConversationService.create(agent, "web", "cur-" + System.nanoTime());
            var summarized = writtenAt(current, 0, "summarized " + token);
            var beforeReset = writtenAt(current, 20, "before the reset " + token);
            writtenAt(current, 40, "after the reset " + token);
            current.compactionSince = T0.plusSeconds(60L * 10);
            current.contextSince = T0.plusSeconds(60L * 30);
            current.save();
            return new CurrentRows(agent.id, current.id, List.of(matches(token, beforeReset, summarized),
                    matches(token, summarized, beforeReset)));
        });

        var out = searchIn(rows, "{\"query\":\"" + token + "\"}");

        assertTrue(rows.expected().contains(out), () -> "both rows before the reset, in Lucene's order, got: " + out);
    }

    @Test
    void aMessageAtTheFloorIsStillInViewAndNotReturned() {
        var token = "convsearchedgetoken";
        var rows = Tx.run(() -> {
            var agent = newAgent("cs-edge", null);
            var current = ConversationService.create(agent, "web", "cur-" + System.nanoTime());
            var before = writtenAt(current, 9, "a minute before " + token);
            writtenAt(current, 10, "at the floor " + token);
            current.compactionSince = T0.plusSeconds(60L * 10);
            current.save();
            return new CurrentRows(agent.id, current.id, List.of(matches(token, before)));
        });

        assertEquals(rows.expected().getFirst(), searchIn(rows, "{\"query\":\"" + token + "\"}"));
    }

    @Test
    void findsTheCurrentConversationsMessagesOlderThanTheHistoryLimitLoads() {
        CompactionDefaults.reset();
        try {
            var token = "convsearchlimittoken";
            var rows = Tx.run(() -> {
                var agent = newAgent("cs-limit", null);
                var current = ConversationService.create(agent, "web", "cur-" + System.nanoTime());
                var oldest = writtenAt(current, 0, "oldest " + token);
                writtenAt(current, 1, "middle " + token);
                writtenAt(current, 2, "newest " + token);
                return new CurrentRows(agent.id, current.id, List.of(matches(token, oldest)));
            });
            var query = "{\"query\":\"" + token + "\"}";

            ConfigService.set(ConversationService.KEY_GLOBAL_MAX, "3");
            assertEquals("No messages matched \"" + token + "\".", searchIn(rows, query),
                    "a limit that loads all three rows leaves none out of view");

            ConfigService.set(ConversationService.KEY_GLOBAL_MAX, "2");
            assertEquals(rows.expected().getFirst(), searchIn(rows, query), "a limit of two leaves the oldest out");
        } finally {
            CompactionDefaults.reset();
        }
    }

    @Test
    void includeCurrentSearchesTheWholeConversationYouAreInButNoOtherAgents() {
        var token = "convsearchincludetoken";
        var rows = Tx.run(() -> {
            var agent = newAgent("cs-include", null);
            var current = ConversationService.create(agent, "web", "cur-" + System.nanoTime());
            var inView = writtenAt(current, 0, "still in view " + token);
            var stranger = newAgent("cs-include-other", null);
            writtenAt(ConversationService.create(stranger, "web", "x-" + System.nanoTime()), 0, "theirs " + token);
            return new CurrentRows(agent.id, current.id, List.of(matches(token, inView)));
        });

        assertEquals(rows.expected().getFirst(),
                searchIn(rows, "{\"query\":\"" + token + "\",\"includeCurrent\":true}"));
        assertEquals("No messages matched \"" + token + "\".",
                searchIn(rows, "{\"query\":\"" + token + "\",\"includeCurrent\":false}"));
    }

    @Test
    void anIncludeCurrentThatIsNoBooleanSearchesAsIfLeftOut() {
        var token = "convsearchmalformedtoken";
        var rows = Tx.run(() -> {
            var agent = newAgent("cs-malformed", null);
            var current = ConversationService.create(agent, "web", "cur-" + System.nanoTime());
            writtenAt(current, 0, "still in view " + token);
            return new CurrentRows(agent.id, current.id, List.of());
        });

        assertEquals("No messages matched \"" + token + "\".",
                searchIn(rows, "{\"query\":\"" + token + "\",\"includeCurrent\":{\"on\":true}}"));
    }

    @Test
    void anAskIsQuotedByTheOperatorsWordsItMatchedNotByItsFraming() {
        var words = "Which runner does it use?";
        var rows = Tx.run(() -> {
            var agent = newAgent("cs-ask", null);
            var convo = ConversationService.create(agent, "web", "c-" + System.nanoTime());
            var asked = ConversationService.appendSteeredMessage(convo, new ConversationQueue.Steered(
                    words, ConversationQueue.SteerForm.ASK, Instant.now(), null));
            asked.createdAt = T0;
            JPA.em().createQuery("UPDATE Message m SET m.createdAt = :at WHERE m.id = :id")
                    .setParameter("at", T0).setParameter("id", asked.id).executeUpdate();
            var expected = "1 match(es) for \"runner\":%n%s".formatted(line(asked, words));
            return new CurrentRows(agent.id, ConversationService.create(agent, "web", "cur-" + System.nanoTime()).id,
                    List.of(expected));
        });

        assertEquals(rows.expected().getFirst(), searchIn(rows, "{\"query\":\"runner\"}"));
        assertEquals("No messages matched \"operator\".", searchIn(rows, "{\"query\":\"operator\"}"));
    }

    @Test
    void rendersTimestampsInTheOperatorsZoneNotUtc() {
        var token = "convsearchclocktoken";
        long agentId = Tx.run(() -> {
            var agent = newAgent("cs-clock", null);
            var convo = ConversationService.create(agent, "web", "c-" + System.nanoTime());
            ConversationService.appendUserMessage(convo, BODY + " " + token);
            return agent.id;
        });

        var out = search(tool, Tx.run(() -> Agent.<Agent>findById(agentId)), token);

        var zone = TimezoneResolver.appZone();
        var expected = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                .format(Instant.now().atZone(zone)) + " (" + zone.getId() + ")";
        assertTrue(out.contains(expected),
                "timestamp must read as the operator's wall clock with its offset ("
                        + expected + "), got: " + out);
        assertFalse(out.contains("T") && out.contains("Z"),
                "a raw UTC instant must not leak into the result line, got: " + out);
    }

    @Test
    void isOptInForNonMainAgents() {
        long agentId = Tx.run(() -> newAgent("cs-optin", null).id);
        ToolRegistry.clearDisabledToolsCache();

        assertTrue(Tx.run(() -> ToolRegistry.loadDisabledTools(Agent.findById(agentId)))
                        .contains(ConversationSearchTool.TOOL_NAME),
                "a non-main agent must be granted conversation_search explicitly");
    }

    // ─── turns others read (JF-1033) ───────────────────────────────────────

    @Test
    void onAGuestsTurnItSearchesOnlyTheConversationInProgress() {
        var token = "convsearchguesttoken";
        var query = "{\"query\":\"" + token + "\"}";
        var seeded = Tx.run(() -> {
            var agent = newAgent("cs-guest", null);
            var guest = ConversationService.create(agent, "telegram", "4242");
            var summarized = writtenAt(guest, 0, "the guest asked " + token);
            var inView = writtenAt(guest, 20, "still in view " + token);
            guest.compactionSince = T0.plusSeconds(60L * 10);
            guest.save();
            writtenAt(ConversationService.create(agent, "web", "web-" + System.nanoTime()), 5, "the owner's plan " + token);
            return List.of(agent.id, guest.id, matches(token, summarized), matches(token, summarized, inView));
        });
        long agentId = (Long) seeded.getFirst();
        long guestId = (Long) seeded.get(1);

        assertEquals(seeded.get(2), searchAs(false, agentId, guestId, query));
        assertEquals(sortedLines((String) seeded.get(3)), sortedLines(searchAs(false, agentId, guestId,
                "{\"query\":\"" + token + "\",\"includeCurrent\":true}")));
    }

    @Test
    void theOwnersOwnChatOnAChannelSearchesEveryConversation() {
        var token = "convsearchownerdmtoken";
        var seeded = Tx.run(() -> {
            var agent = newAgent("cs-owner-dm", null);
            var dm = ConversationService.create(agent, "telegram", "4242");
            var web = writtenAt(ConversationService.create(agent, "web", "web-" + System.nanoTime()), 5,
                    "the owner's plan " + token);
            return List.of(agent.id, dm.id, matches(token, web));
        });

        assertEquals(seeded.get(2), searchAs(true, (Long) seeded.getFirst(), (Long) seeded.get(1),
                "{\"query\":\"" + token + "\"}"));
    }

    @Test
    void inAGroupTheOwnerSpeaksInItSearchesOnlyTheGroupsConversation() {
        var token = "convsearchgrouptoken";
        var seeded = Tx.run(() -> {
            var agent = newAgent("cs-group", null);
            var group = ConversationService.create(agent, "telegram", "-100777");
            writtenAt(ConversationService.create(agent, "web", "web-" + System.nanoTime()), 5, "the owner's plan " + token);
            return List.of(agent.id, group.id);
        });

        assertEquals("No messages matched \"" + token + "\".",
                searchAs(true, seeded.getFirst(), seeded.get(1), "{\"query\":\"" + token + "\"}"));
    }

    @Test
    void aTaskOthersReadSearchesNothing() {
        var token = "convsearchguestfiretoken";
        long agentId = Tx.run(() -> {
            var agent = newAgent("cs-guest-fire", null);
            writtenAt(ConversationService.create(agent, "web", "web-" + System.nanoTime()), 5, "the owner's plan " + token);
            return agent.id;
        });

        assertEquals("Error: others read this task's replies, so conversation_search searches only the conversation "
                + "in progress, and a task runs in none.", searchAs(false, agentId, null, "{\"query\":\"" + token + "\"}"));
    }

    @Test
    void aHelperStartedFromTheWebChatSearchesEveryConversationOfItsAgent() {
        var token = "convsearchhelperwebtoken";
        var seeded = Tx.run(() -> {
            var parent = newAgent("cs-helper-web-parent", null);
            var helper = newAgent("cs-helper-web", parent);
            var webChat = ConversationService.create(parent, "web", "web-" + System.nanoTime());
            var earlier = writtenAt(helperConversation(helper, webChat), 0, "an earlier finding " + token);
            return List.of(helper.id, helperConversation(helper, webChat).id, matches(token, earlier));
        });

        assertEquals(seeded.get(2), searchAs(false, (Long) seeded.getFirst(), (Long) seeded.get(1),
                "{\"query\":\"" + token + "\"}"));
    }

    @Test
    void aHelperStartedFromAGuestsChatSearchesOnlyItsOwnConversation() {
        var token = "convsearchhelperguesttoken";
        var seeded = Tx.run(() -> {
            var parent = newAgent("cs-helper-guest-parent", null);
            var helper = newAgent("cs-helper-guest", parent);
            var guestChat = ConversationService.create(parent, "telegram", "4242");
            writtenAt(helperConversation(helper, guestChat), 0, "an earlier finding " + token);
            return List.of(helper.id, helperConversation(helper, guestChat).id);
        });

        assertEquals("No messages matched \"" + token + "\".",
                searchAs(false, seeded.getFirst(), seeded.get(1), "{\"query\":\"" + token + "\"}"));
    }

    /** JF-900: an agent that finds nothing in an index still filling must not tell its operator that it was never said. */
    @Test
    void aSearchWhileTheIndexIsRebuiltSaysMatchesCanBeMissing() throws Exception {
        var token = "convsearchrebuildtoken";
        var seeded = Tx.run(() -> {
            var agent = newAgent("cs-rebuild", null);
            var convo = ConversationService.create(agent, "web", "c-" + System.nanoTime());
            var first = writtenAt(convo, 0, "the first " + token);
            var second = writtenAt(convo, 1, "the second " + token);
            return List.of(agent.id, matches(token, second), matches(token, first, second));
        });
        LuceneIndexer.wipeForTest();
        var caller = Tx.run(() -> Agent.<Agent>findById((Long) seeded.getFirst()));
        var rebuilding = """


                The search index is still being rebuilt, so matches can be missing here. Search again later before \
                you say that something does not exist.""";
        var during = new ArrayList<String>();

        SearchIndexRebuild.callWithBackfillPagesForTest(1, (scope, _) -> {
            if (scope == LuceneIndexer.Scope.CONVERSATION_MESSAGE) during.add(search(tool, caller, token));
        }, () -> {
            new DirectLuceneMessageSearchRepository().init();
            return null;
        });
        SearchIndexRebuild.rebuildHereForTest();

        assertEquals(List.of("No messages matched \"" + token + "\"." + rebuilding, seeded.get(1) + rebuilding),
                during.subList(0, 2));
        assertEquals(sortedLines((String) seeded.get(2)), sortedLines(search(tool, caller, token)), "in either order");
    }

    /** A helper's conversation as {@code SubagentChildBootstrap} makes it: the parent chat's channel and peer. */
    private static Conversation helperConversation(Agent helper, Conversation parentChat) {
        var c = ConversationService.create(helper, parentChat.channelType, parentChat.peerId);
        c.parentConversation = parentChat;
        c.save();
        return c;
    }
}
