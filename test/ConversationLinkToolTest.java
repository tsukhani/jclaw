import agents.DangerousActionGate;
import agents.ToolContext;
import agents.ToolRegistry;
import models.Agent;
import models.Conversation;
import models.ConversationLink;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConversationLinks;
import services.ConversationService;
import services.ConversationTags;
import services.TimezoneResolver;
import services.Tx;
import tools.ConversationLinkTool;
import tools.ConversationTagTool;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code conversation_link} (JF-1030): each action, the default to the conversation the tool runs in, the link rules,
 * {@code find}'s match and cap, and the reach the operator set on 2026-12-14: the caller's own conversations and its
 * subagent tree's, the main agent included, with any other conversation not found, never linked and never described;
 * and on a turn others read, no action at all.
 */
class ConversationLinkToolTest extends UnitTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

    private final ConversationLinkTool tool = new ConversationLinkTool();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
    }

    // ── link, unlink, list ────────────────────────────────────────────

    @Test
    void linkJoinsTheConversationTheToolRunsInToTheOther() {
        var s = Tx.run(() -> {
            var agent = newAgent("link-add");
            return new Seed(agent, conv(agent, "alpha", 1), conv(agent, "beta", 2));
        });

        var out = in(s.c(0), s.agentId(), "{\"action\":\"link\",\"otherConversationId\":" + s.c(1) + "}");

        assertEquals("Conversation " + s.c(0) + " \"alpha\" and conversation " + s.c(1) + " \"beta\" are linked.\n"
                + "Conversation " + s.c(0) + " \"alpha\" is linked to 1:\n"
                + "- conversation " + s.c(1) + " \"beta\" | agent " + s.agentName() + " | web | last active " + stamp(2),
                out);
        assertEquals(1L, linkRows());
    }

    @Test
    void unlinkFromTheOtherSideRemovesTheLinkAndListSaysThereAreNone() {
        var s = Tx.run(() -> {
            var agent = newAgent("link-remove");
            var seed = new Seed(agent, conv(agent, "alpha", 1), conv(agent, "beta", 2));
            link(seed.c(0), seed.c(1));
            return seed;
        });

        var out = in(null, s.agentId(), "{\"action\":\"unlink\",\"conversationId\":" + s.c(1)
                + ",\"otherConversationId\":" + s.c(0) + "}");

        assertEquals("Conversation " + s.c(1) + " \"beta\" and conversation " + s.c(0) + " \"alpha\" are not linked.\n"
                + "Conversation " + s.c(1) + " \"beta\" has no links.", out);
        assertEquals("Conversation " + s.c(0) + " \"alpha\" has no links.",
                in(s.c(0), s.agentId(), "{\"action\":\"list\"}"));
        assertEquals(0L, linkRows());
    }

    @Test
    void linkingALinkedPairAndUnlinkingAnUnlinkedOneChangeNothing() {
        var s = Tx.run(() -> {
            var agent = newAgent("link-noop");
            var seed = new Seed(agent, conv(agent, "a", 1), conv(agent, "b", 2), conv(agent, "c", 3));
            link(seed.c(0), seed.c(1));
            return seed;
        });

        in(s.c(1), s.agentId(), "{\"action\":\"link\",\"otherConversationId\":" + s.c(0) + "}");
        var out = in(s.c(0), s.agentId(), "{\"action\":\"unlink\",\"otherConversationId\":" + s.c(2) + "}");

        assertEquals("Conversation " + s.c(0) + " \"a\" and conversation " + s.c(2) + " \"c\" are not linked.\n"
                + "Conversation " + s.c(0) + " \"a\" is linked to 1:\n"
                + "- conversation " + s.c(1) + " \"b\" | agent " + s.agentName() + " | web | last active " + stamp(2),
                out);
        assertEquals(1L, linkRows());
    }

    @Test
    void listMarksASideConversationsLinkAndUnlinkCannotRemoveIt() {
        var s = Tx.run(() -> {
            var agent = newAgent("link-side");
            var seed = new Seed(agent, conv(agent, "origin", 1), conv(agent, "side", 5), conv(agent, "other", 3));
            setSideOf(seed.c(1), seed.c(0));
            link(seed.c(0), seed.c(2));
            return seed;
        });

        assertEquals("Conversation " + s.c(0) + " \"origin\" is linked to 2:\n"
                        + "- conversation " + s.c(1) + " \"side\" | agent " + s.agentName() + " | web | last active "
                        + stamp(5) + " | side conversation link, cannot be removed\n"
                        + "- conversation " + s.c(2) + " \"other\" | agent " + s.agentName() + " | web | last active "
                        + stamp(3),
                in(s.c(0), s.agentId(), "{\"action\":\"list\"}"));
        assertEquals("Error: A side conversation stays linked to the conversation it started from; that link cannot "
                + "be removed.", in(s.c(1), s.agentId(), "{\"action\":\"unlink\",\"otherConversationId\":" + s.c(0) + "}"));
    }

    @Test
    void theLinkRulesAndMissingArgumentsAreRefusedWithNothingWritten() {
        var s = Tx.run(() -> {
            var agent = newAgent("link-refuse");
            var seed = new Seed(agent, conv(agent, "alpha", 1));
            var child = ConversationService.create(agent, "subagent", null);
            child.parentConversation = Conversation.findById(seed.c(0));
            child.save();
            return new Seed(agent, seed.c(0), child.id);
        });

        assertEquals("Error: A conversation cannot link to itself.",
                in(s.c(0), s.agentId(), "{\"action\":\"link\",\"otherConversationId\":" + s.c(0) + "}"));
        assertEquals("Error: Only the conversations the Conversations page lists link, not a subagent's.",
                in(s.c(0), s.agentId(), "{\"action\":\"link\",\"otherConversationId\":" + s.c(1) + "}"));
        assertEquals("Error: 'otherConversationId' is required to link.",
                in(s.c(0), s.agentId(), "{\"action\":\"link\"}"));
        assertEquals("Error: 'otherConversationId' is required to unlink.",
                in(s.c(0), s.agentId(), "{\"action\":\"unlink\"}"));
        assertEquals("Error: 'conversationId' is required outside a conversation.",
                in(null, s.agentId(), "{\"action\":\"list\"}"));
        assertEquals("Error: 'action' must be link, unlink, list or find.",
                in(s.c(0), s.agentId(), "{\"action\":\"merge\"}"));
        assertEquals(0L, linkRows());
    }

    // ── find ──────────────────────────────────────────────────────────

    @Test
    void findMatchesNamesIgnoringCaseNewestFirstWithTheirTags() {
        var s = Tx.run(() -> {
            var agent = newAgent("link-find");
            var seed = new Seed(agent, conv(agent, "Budget 2026", 1), conv(agent, "budget review", 4),
                    conv(agent, "Launch", 9));
            ConversationTags.add(Conversation.findById(seed.c(0)), List.of("finance", "q3"));
            return seed;
        });

        assertEquals("2 conversations' names hold \"BUDGET\":\n"
                        + "- conversation " + s.c(1) + " \"budget review\" | agent " + s.agentName()
                        + " | web | last active " + stamp(4) + "\n"
                        + "- conversation " + s.c(0) + " \"Budget 2026\" | agent " + s.agentName()
                        + " | web | last active " + stamp(1) + " | tags: finance, q3",
                in(s.c(2), s.agentId(), "{\"action\":\"find\",\"query\":\" BUDGET \"}"));
    }

    @Test
    void findTakesTheQueryLiterallyNotAsAPattern() {
        var s = Tx.run(() -> {
            var agent = newAgent("link-literal");
            return new Seed(agent, conv(agent, "50% off", 1), conv(agent, "plain", 2));
        });

        assertEquals("1 conversation's name holds \"%\":\n"
                        + "- conversation " + s.c(0) + " \"50% off\" | agent " + s.agentName() + " | web | last active "
                        + stamp(1),
                in(null, s.agentId(), "{\"action\":\"find\",\"query\":\"%\"}"));
        assertEquals("No conversation's name holds \"_\".", in(null, s.agentId(), "{\"action\":\"find\",\"query\":\"_\"}"));
        assertEquals("Error: 'query' is required to find.", in(null, s.agentId(), "{\"action\":\"find\",\"query\":\" \"}"));
    }

    @Test
    void findAnswersTwentyAndSaysWhenThereAreMore() {
        var s = Tx.run(() -> {
            var agent = newAgent("link-cap");
            var ids = new ArrayList<Long>();
            for (int i = 1; i <= ConversationLinkTool.FIND_LIMIT; i++) ids.add(conv(agent, "match " + i, i));
            return new Seed(agent, ids.stream().mapToLong(Long::longValue).toArray());
        });
        var twenty = new ArrayList<Object>(List.of("20 conversations' names hold \"match\":"));
        for (int i = ConversationLinkTool.FIND_LIMIT - 1; i >= 0; i--) twenty.add(s.c(i));

        assertEquals(twenty, headerAndIds(in(null, s.agentId(), "{\"action\":\"find\",\"query\":\"match\"}")));

        long newest = Tx.run(() -> conv(Agent.findById(s.agentId()), "match 21", 21));
        var more = new ArrayList<Object>(List.of(
                "More than 20 conversations' names hold \"match\"; the 20 most recently active:", newest));
        for (int i = ConversationLinkTool.FIND_LIMIT - 1; i >= 1; i--) more.add(s.c(i));

        assertEquals(more, headerAndIds(in(null, s.agentId(), "{\"action\":\"find\",\"query\":\"match\"}")));
    }

    // ── reach ─────────────────────────────────────────────────────────

    @Test
    void anotherAgentsConversationIsNotFoundNeverLinkedAndNeverFound() {
        var s = Tx.run(() -> {
            var caller = newAgent("link-caller");
            var alien = newAgent("link-alien");
            return new Seed(caller, conv(caller, "shared topic mine", 1), conv(alien, "shared topic theirs", 2));
        });
        var notFound = "Error: conversation " + s.c(1) + " not found.";

        assertEquals(notFound, in(s.c(0), s.agentId(), "{\"action\":\"link\",\"otherConversationId\":" + s.c(1) + "}"));
        assertEquals(notFound, in(null, s.agentId(), "{\"action\":\"list\",\"conversationId\":" + s.c(1) + "}"));
        assertEquals("1 conversation's name holds \"shared topic\":\n"
                        + "- conversation " + s.c(0) + " \"shared topic mine\" | agent " + s.agentName()
                        + " | web | last active " + stamp(1),
                in(s.c(0), s.agentId(), "{\"action\":\"find\",\"query\":\"shared topic\"}"));
        assertEquals(0L, linkRows());
    }

    @Test
    void aLinkTheOperatorMadeToAnotherAgentsConversationIsNotDescribed() {
        var s = Tx.run(() -> {
            var caller = newAgent("link-hidden");
            var alien = newAgent("link-hidden-alien");
            var seed = new Seed(caller, conv(caller, "mine", 1), conv(alien, "theirs", 2));
            link(seed.c(0), seed.c(1));
            return seed;
        });

        assertEquals("Conversation " + s.c(0) + " \"mine\" has no links.", in(s.c(0), s.agentId(), "{\"action\":\"list\"}"));
        assertEquals("Error: conversation " + s.c(1) + " not found.",
                in(s.c(0), s.agentId(), "{\"action\":\"unlink\",\"otherConversationId\":" + s.c(1) + "}"));
        assertEquals(1L, linkRows());
    }

    @Test
    void theMainAgentLinksTwoOfItsOwnButNoOtherAgentsConversation() {
        var s = Tx.run(() -> {
            var main = ConversationTagToolTest.mainAgent();
            var other = newAgent("link-other");
            return new Seed(main, conv(main, "ops one", 1), conv(main, "ops two", 2), conv(other, "ops theirs", 3));
        });

        assertEquals("Conversation " + s.c(0) + " \"ops one\" and conversation " + s.c(1) + " \"ops two\" are linked.\n"
                        + "Conversation " + s.c(0) + " \"ops one\" is linked to 1:\n"
                        + "- conversation " + s.c(1) + " \"ops two\" | agent main | web | last active " + stamp(2),
                in(s.c(0), s.agentId(), "{\"action\":\"link\",\"otherConversationId\":" + s.c(1) + "}"));
        assertEquals("Error: conversation " + s.c(2) + " not found.",
                in(s.c(0), s.agentId(), "{\"action\":\"link\",\"otherConversationId\":" + s.c(2) + "}"));
        assertEquals(List.of("2 conversations' names hold \"ops\":", s.c(1), s.c(0)),
                headerAndIds(in(s.c(0), s.agentId(), "{\"action\":\"find\",\"query\":\"ops\"}")));
        assertEquals(1L, linkRows());
    }

    // ── turns others read (the operator's ruling of 2026-12-14) ──────

    @Test
    void onAGuestsTurnNoActionRunsAndNothingIsLinked() {
        var s = Tx.run(() -> {
            var agent = newAgent("link-guest");
            return new Seed(agent, conv(agent, "alpha", 1), conv(agent, "beta", 2), telegramConv(agent, "4242"));
        });
        var refused = "Error: conversation_link is available only on a turn the owner reads alone.";

        assertEquals(List.of(refused, refused, refused, refused, refused), List.of(
                asGuest(s.c(2), s.agentId(), "{\"action\":\"link\",\"otherConversationId\":" + s.c(0) + "}"),
                asGuest(s.c(2), s.agentId(), "{\"action\":\"link\",\"conversationId\":" + s.c(0)
                        + ",\"otherConversationId\":" + s.c(1) + "}"),
                asGuest(s.c(2), s.agentId(), "{\"action\":\"list\",\"conversationId\":" + s.c(0) + "}"),
                asGuest(s.c(2), s.agentId(), "{\"action\":\"find\",\"query\":\"alpha\"}"),
                asGuest(null, s.agentId(), "{\"action\":\"find\",\"query\":\"alpha\"}")));
        assertEquals(0L, linkRows());
    }

    @Test
    void theOwnersOwnChatOnAChannelLinks() {
        var s = Tx.run(() -> {
            var agent = newAgent("link-owner-dm");
            return new Seed(agent, conv(agent, "alpha", 1), conv(agent, "beta", 2), telegramConv(agent, "4242"));
        });

        var out = in(s.c(2), s.agentId(), "{\"action\":\"link\",\"conversationId\":" + s.c(0)
                + ",\"otherConversationId\":" + s.c(1) + "}");

        assertEquals("Conversation " + s.c(0) + " \"alpha\" and conversation " + s.c(1) + " \"beta\" are linked.\n"
                + "Conversation " + s.c(0) + " \"alpha\" is linked to 1:\n"
                + "- conversation " + s.c(1) + " \"beta\" | agent " + s.agentName() + " | web | last active " + stamp(2),
                out);
        assertEquals(1L, linkRows());
    }

    @Test
    void aTurnOthersReadIsNotOfferedLinkButKeepsTag() {
        var main = Tx.run(ConversationTagToolTest::mainAgent);

        var guest = Tx.run(() -> ToolRegistry.turnDisabled(main, null, false, false));
        var owner = Tx.run(() -> ToolRegistry.turnDisabled(main, null, true, false));

        assertEquals(List.of(true, false), List.of(guest.contains(ConversationLinkTool.TOOL_NAME),
                guest.contains(ConversationTagTool.TOOL_NAME)));
        assertNull(owner);
    }

    // ── helpers ───────────────────────────────────────────────────────

    /** An agent and the ids of the conversations seeded for it, in order. */
    private record Seed(long agentId, String agentName, long[] ids) {
        Seed(Agent agent, long... ids) {
            this(agent.id, agent.name, ids);
        }

        long c(int i) {
            return ids[i];
        }
    }

    /**
     * Runs the tool as {@code agentId} on a turn its owner sends, inside conversation {@code currentId} when it is not
     * null, and otherwise as a task fire that owner reads alone.
     */
    private String in(Long currentId, long agentId, String args) {
        return run(true, currentId, agentId, args);
    }

    /** {@link #in} on a turn the binding owner did not send: a guest's, or a task a guest's turn made. */
    private String asGuest(Long currentId, long agentId, String args) {
        return run(false, currentId, agentId, args);
    }

    private String run(boolean ownerInitiated, Long currentId, long agentId, String args) {
        Agent caller = Tx.run(() -> Agent.<Agent>findById(agentId));
        return DangerousActionGate.withOwnerInitiated(ownerInitiated,
                () -> ToolContext.withConversation(currentId, () -> tool.execute(args, caller)));
    }

    private static long telegramConv(Agent agent, String peer) {
        return ConversationService.create(agent, "telegram", peer).id;
    }

    /** {@code find}'s header line, then each listed conversation's id. */
    private static List<Object> headerAndIds(String out) {
        var lines = out.split("\n");
        var result = new ArrayList<Object>();
        result.add(lines[0]);
        for (int i = 1; i < lines.length; i++) {
            result.add(Long.parseLong(lines[i].substring("- conversation ".length()).split(" ")[0]));
        }
        return result;
    }

    private static long linkRows() {
        return Tx.run(() -> ConversationLink.count());
    }

    private static void link(long a, long b) {
        ConversationLinks.link(Conversation.findById(a), Conversation.findById(b));
    }

    /** Hour {@code hour} after {@link #T0} as the tool renders it: the operator's wall clock, the zone named. */
    private static String stamp(int hour) {
        var zone = TimezoneResolver.appZone();
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(T0.plusSeconds(hour * 3600L).atZone(zone))
                + " (" + zone.getId() + ")";
    }

    private static Agent newAgent(String prefix) {
        var a = new Agent();
        a.name = prefix + "-" + System.nanoTime();
        a.modelProvider = "test-provider";
        a.modelId = "test-model";
        a.enabled = true;
        a.save();
        return a;
    }

    /** A web conversation named {@code name}, last active at hour {@code updated}. */
    private static long conv(Agent agent, String name, int updated) {
        var c = ConversationService.create(agent, "web", "peer-" + System.nanoTime());
        c.preview = name;
        c.save();
        JPA.em().createQuery("UPDATE Conversation c SET c.updatedAt = :updated WHERE c.id = :id")
                .setParameter("updated", T0.plusSeconds(updated * 3600L))
                .setParameter("id", c.id)
                .executeUpdate();
        return c.id;
    }

    private static void setSideOf(long side, long origin) {
        JPA.em().createQuery("UPDATE Conversation c SET c.sideOfId = :origin WHERE c.id = :id")
                .setParameter("origin", origin)
                .setParameter("id", side)
                .executeUpdate();
    }
}
