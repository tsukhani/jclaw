import agents.DangerousActionGate;
import agents.ToolContext;
import agents.ToolRegistry;
import jobs.DefaultConfigJob;
import models.Agent;
import models.Conversation;
import models.ConversationTag;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConversationService;
import services.ConversationTags;
import services.Tx;
import tools.ConversationLinkTool;
import tools.ConversationTagTool;

import java.util.List;

/**
 * {@code conversation_tag} (JF-1030): each action, the default to the conversation the tool runs in, the tag rules, and
 * the reach the operator set on 2026-12-14: the caller's own conversations and its subagent tree's, the main agent
 * included, with any other conversation answered as not found and left untouched; on a turn others read, the
 * conversation in progress alone.
 */
class ConversationTagToolTest extends UnitTest {

    private final ConversationTagTool tool = new ConversationTagTool();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
    }

    // ── the actions ───────────────────────────────────────────────────

    @Test
    void addTagsTheConversationTheToolRunsIn() {
        var seeded = Tx.run(() -> {
            var agent = newAgent("tag-add", null);
            return new long[]{agent.id, conv(agent, "alpha")};
        });

        var out = in(seeded[1], seeded[0], "{\"action\":\"add\",\"tags\":[\"Launch  Plan\",\"q3\"]}");

        assertEquals("Conversation " + seeded[1] + " \"alpha\" has 2 tags: launch plan, q3.", out);
        assertEquals(List.of("launch plan", "q3"), tagsOf(seeded[1]));
    }

    @Test
    void oneStringIsOneTag() {
        var seeded = Tx.run(() -> {
            var agent = newAgent("tag-string", null);
            return new long[]{agent.id, conv(agent, "alpha")};
        });

        var out = in(seeded[1], seeded[0], "{\"action\":\"add\",\"tags\":\"Urgent\"}");

        assertEquals("Conversation " + seeded[1] + " \"alpha\" has 1 tag: urgent.", out);
    }

    @Test
    void addingATagItHasChangesNothing() {
        var seeded = Tx.run(() -> {
            var agent = newAgent("tag-again", null);
            long id = conv(agent, "alpha");
            ConversationTags.add(Conversation.findById(id), List.of("q3"));
            return new long[]{agent.id, id};
        });

        var out = in(seeded[1], seeded[0], "{\"action\":\"add\",\"tags\":[\"Q3\"]}");

        assertEquals("Conversation " + seeded[1] + " \"alpha\" has 1 tag: q3.", out);
        assertEquals(1L, (long) Tx.run(() -> ConversationTag.count()));
    }

    @Test
    void removeTakesTagsOffANamedConversationAndOneItLacksChangesNothing() {
        var seeded = Tx.run(() -> {
            var agent = newAgent("tag-remove", null);
            long here = conv(agent, "here");
            long there = conv(agent, "there");
            ConversationTags.add(Conversation.findById(there), List.of("q3", "launch"));
            return new long[]{agent.id, here, there};
        });

        var out = in(seeded[1], seeded[0],
                "{\"action\":\"remove\",\"conversationId\":" + seeded[2] + ",\"tags\":[\"Q3\",\"never-there\"]}");

        assertEquals("Conversation " + seeded[2] + " \"there\" has 1 tag: launch.", out);
        assertEquals(List.of("launch"), tagsOf(seeded[2]));
    }

    @Test
    void listReadsTheTagsAndSaysWhenThereAreNone() {
        var seeded = Tx.run(() -> {
            var agent = newAgent("tag-list", null);
            long bare = conv(agent, "bare");
            long tagged = conv(agent, "");
            ConversationTags.add(Conversation.findById(tagged), List.of("b", "a"));
            return new long[]{agent.id, bare, tagged};
        });

        assertEquals("Conversation " + seeded[1] + " \"bare\" has no tags.",
                in(seeded[1], seeded[0], "{\"action\":\"list\"}"));
        assertEquals("Conversation " + seeded[2] + " (no name) has 2 tags: a, b.",
                in(seeded[1], seeded[0], "{\"action\":\"list\",\"conversationId\":" + seeded[2] + "}"));
    }

    // ── refusals ──────────────────────────────────────────────────────

    @Test
    void aBrokenTagRuleIsAnsweredAndNothingIsWritten() {
        var seeded = Tx.run(() -> {
            var agent = newAgent("tag-rule", null);
            return new long[]{agent.id, conv(agent, "alpha")};
        });
        var fortyOne = "x".repeat(41);

        assertEquals("Error: A tag is at most 40 characters: \"" + fortyOne + "\" has 41.",
                in(seeded[1], seeded[0], "{\"action\":\"add\",\"tags\":[\"ok\",\"" + fortyOne + "\"]}"));
        assertEquals("Error: A tag cannot contain a comma: \"a,b\".",
                in(seeded[1], seeded[0], "{\"action\":\"add\",\"tags\":[\"a,b\"]}"));
        assertEquals(List.of(), tagsOf(seeded[1]));
    }

    @Test
    void addAndRemoveNeedAtLeastOneTagAsStrings() {
        var seeded = Tx.run(() -> {
            var agent = newAgent("tag-args", null);
            return new long[]{agent.id, conv(agent, "alpha")};
        });
        var refusal = "Error: 'tags' must be an array of one or more strings.";

        assertEquals(refusal, in(seeded[1], seeded[0], "{\"action\":\"add\"}"));
        assertEquals(refusal, in(seeded[1], seeded[0], "{\"action\":\"add\",\"tags\":[]}"));
        assertEquals(refusal, in(seeded[1], seeded[0], "{\"action\":\"remove\",\"tags\":[{\"tag\":\"a\"}]}"));
        assertEquals(List.of(), tagsOf(seeded[1]));
    }

    @Test
    void anUnknownActionIsRefused() {
        var seeded = Tx.run(() -> {
            var agent = newAgent("tag-action", null);
            return new long[]{agent.id, conv(agent, "alpha")};
        });

        assertEquals("Error: 'action' must be add, remove or list.",
                in(seeded[1], seeded[0], "{\"action\":\"replace\",\"tags\":[\"a\"]}"));
        assertEquals("Error: 'action' must be add, remove or list.", in(seeded[1], seeded[0], "{}"));
    }

    @Test
    void outsideAConversationTheIdIsRequiredAndMustBeAnId() {
        long agentId = Tx.run(() -> newAgent("tag-outside", null).id);

        assertEquals("Error: 'conversationId' is required outside a conversation.",
                in(null, agentId, "{\"action\":\"list\"}"));
        assertEquals("Error: 'conversationId' must be a conversation id.",
                in(null, agentId, "{\"action\":\"list\",\"conversationId\":\"forty\"}"));
        assertEquals("Error: conversation 999999 not found.",
                in(null, agentId, "{\"action\":\"list\",\"conversationId\":999999}"));
    }

    @Test
    void aSubagentsConversationTakesNoTags() {
        var seeded = Tx.run(() -> {
            var parent = newAgent("tag-parent", null);
            var child = newAgent("tag-child", parent);
            long parentConv = conv(parent, "parent");
            var childConv = ConversationService.create(child, "subagent", null);
            childConv.parentConversation = Conversation.findById(parentConv);
            childConv.save();
            return new long[]{parent.id, parentConv, childConv.id};
        });

        assertEquals("Error: Only the conversations the Conversations page lists take tags, not a subagent's.",
                in(seeded[1], seeded[0], "{\"action\":\"add\",\"conversationId\":" + seeded[2] + ",\"tags\":[\"a\"]}"));
        assertEquals(List.of(), tagsOf(seeded[2]));
    }

    // ── reach ─────────────────────────────────────────────────────────

    @Test
    void anotherAgentsConversationIsNotFoundAndLeftAlone() {
        var seeded = Tx.run(() -> {
            var caller = newAgent("tag-caller", null);
            var alien = newAgent("tag-alien", null);
            long mine = conv(caller, "mine");
            long theirs = conv(alien, "theirs");
            ConversationTags.add(Conversation.findById(theirs), List.of("secret"));
            return new long[]{caller.id, mine, theirs};
        });
        var notFound = "Error: conversation " + seeded[2] + " not found.";

        assertEquals(notFound, in(seeded[1], seeded[0], "{\"action\":\"list\",\"conversationId\":" + seeded[2] + "}"));
        assertEquals(notFound, in(seeded[1], seeded[0],
                "{\"action\":\"add\",\"conversationId\":" + seeded[2] + ",\"tags\":[\"mine-now\"]}"));
        assertEquals(notFound, in(seeded[1], seeded[0],
                "{\"action\":\"remove\",\"conversationId\":" + seeded[2] + ",\"tags\":[\"secret\"]}"));
        assertEquals(List.of("secret"), tagsOf(seeded[2]));
    }

    @Test
    void theMainAgentReachesOnlyItsOwnConversationsToo() {
        var seeded = Tx.run(() -> {
            var main = mainAgent();
            var other = newAgent("tag-other", null);
            return new long[]{main.id, conv(main, "main's"), conv(other, "other's")};
        });

        assertEquals("Conversation " + seeded[1] + " \"main's\" has 1 tag: ops.",
                in(seeded[1], seeded[0], "{\"action\":\"add\",\"tags\":[\"ops\"]}"));
        assertEquals("Error: conversation " + seeded[2] + " not found.", in(seeded[1], seeded[0],
                "{\"action\":\"add\",\"conversationId\":" + seeded[2] + ",\"tags\":[\"ops\"]}"));
        assertEquals(List.of(), tagsOf(seeded[2]));
    }

    @Test
    void aParentReachesItsSubagentsConversationsButASubagentNotItsParents() {
        var seeded = Tx.run(() -> {
            var parent = newAgent("tag-tree-parent", null);
            var child = newAgent("tag-tree-child", parent);
            return new long[]{parent.id, child.id, conv(parent, "parent's"), conv(child, "child's")};
        });

        assertEquals("Conversation " + seeded[3] + " \"child's\" has 1 tag: delegated.", in(null, seeded[0],
                "{\"action\":\"add\",\"conversationId\":" + seeded[3] + ",\"tags\":[\"delegated\"]}"));
        assertEquals("Error: conversation " + seeded[2] + " not found.", in(null, seeded[1],
                "{\"action\":\"add\",\"conversationId\":" + seeded[2] + ",\"tags\":[\"upward\"]}"));
        assertEquals(List.of(), tagsOf(seeded[2]));
    }

    // ── defaults ──────────────────────────────────────────────────────

    @Test
    void bothToolsAreOnForTheMainAgentAndOptInForEveryOther() {
        var ids = Tx.run(() -> new long[]{mainAgent().id, newAgent("tag-defaults", null).id});
        ToolRegistry.clearDisabledToolsCache();

        var mainDisabled = Tx.run(() -> ToolRegistry.loadDisabledTools(Agent.findById(ids[0])));
        var otherDisabled = Tx.run(() -> ToolRegistry.loadDisabledTools(Agent.findById(ids[1])));

        assertEquals(List.of(false, false), List.of(mainDisabled.contains(ConversationTagTool.TOOL_NAME),
                mainDisabled.contains(ConversationLinkTool.TOOL_NAME)));
        assertEquals(List.of(true, true), List.of(otherDisabled.contains(ConversationTagTool.TOOL_NAME),
                otherDisabled.contains(ConversationLinkTool.TOOL_NAME)));
    }

    // ── turns others read (the operator's ruling of 2026-12-14) ──────

    @Test
    void onAGuestsTurnItTagsTheConversationInProgressAndFindsNoOther() {
        var seeded = Tx.run(() -> {
            var agent = newAgent("tag-guest", null);
            long owners = conv(agent, "owner's plans");
            ConversationTags.add(Conversation.findById(owners), List.of("private"));
            return new long[]{agent.id, owners, conv(agent, "guest's", "telegram", "4242")};
        });
        long agentId = seeded[0];
        long owners = seeded[1];
        long guests = seeded[2];

        assertEquals("Conversation " + guests + " \"guest's\" has 1 tag: follow up.",
                asGuest(guests, agentId, "{\"action\":\"add\",\"tags\":[\"follow up\"]}"));
        assertEquals("Error: conversation " + owners + " not found.",
                asGuest(guests, agentId, "{\"action\":\"list\",\"conversationId\":" + owners + "}"));
        assertEquals("Error: conversation " + owners + " not found.",
                asGuest(guests, agentId, "{\"action\":\"remove\",\"tags\":[\"private\"],\"conversationId\":"
                        + owners + "}"));
        assertEquals(List.of("private"), tagsOf(owners));
    }

    @Test
    void theOwnersOwnChatOnAChannelReachesEveryConversation() {
        var seeded = Tx.run(() -> {
            var agent = newAgent("tag-owner-dm", null);
            long web = conv(agent, "web");
            ConversationTags.add(Conversation.findById(web), List.of("budget"));
            return new long[]{agent.id, web, conv(agent, "owner's dm", "telegram", "4242")};
        });

        assertEquals("Conversation " + seeded[1] + " \"web\" has 1 tag: budget.",
                in(seeded[2], seeded[0], "{\"action\":\"list\",\"conversationId\":" + seeded[1] + "}"));
    }

    @Test
    void inAGroupTheOwnerSpeaksInItReachesOnlyTheGroupsConversation() {
        var seeded = Tx.run(() -> {
            var agent = newAgent("tag-group", null);
            return new long[]{agent.id, conv(agent, "web"), conv(agent, "team", "telegram", "-100777")};
        });

        assertEquals("Error: conversation " + seeded[1] + " not found.",
                in(seeded[2], seeded[0], "{\"action\":\"add\",\"tags\":[\"x\"],\"conversationId\":"
                        + seeded[1] + "}"));
        assertEquals("Conversation " + seeded[2] + " \"team\" has 1 tag: x.",
                in(seeded[2], seeded[0], "{\"action\":\"add\",\"tags\":[\"x\"]}"));
        assertEquals(List.of(), tagsOf(seeded[1]));
    }

    @Test
    void aTaskOthersReadTagsNothing() {
        var seeded = Tx.run(() -> {
            var agent = newAgent("tag-guest-fire", null);
            return new long[]{agent.id, conv(agent, "web")};
        });
        var refused = "Error: others read this task's replies, so conversation_tag reaches only the conversation in "
                + "progress, and a task runs in none.";

        assertEquals(refused, asGuest(null, seeded[0], "{\"action\":\"add\",\"tags\":[\"x\"],\"conversationId\":"
                + seeded[1] + "}"));
        assertEquals(refused, asGuest(null, seeded[0], "{\"action\":\"list\",\"conversationId\":" + seeded[1] + "}"));
        assertEquals(List.of(), tagsOf(seeded[1]));
    }

    // ── helpers ───────────────────────────────────────────────────────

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

    private static List<String> tagsOf(long conversationId) {
        return Tx.run(() -> ConversationTags.of(conversationId));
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

    /** The main agent {@code Fixtures.deleteDatabase()} wiped, brought back as boot provisions it. */
    static Agent mainAgent() {
        try {
            var seed = DefaultConfigJob.class.getDeclaredMethod("seedDefaultAgent");
            seed.setAccessible(true);
            seed.invoke(new DefaultConfigJob());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return Agent.findByName(Agent.MAIN_AGENT_NAME);
    }

    private static long conv(Agent agent, String name) {
        return conv(agent, name, "web", "peer-" + System.nanoTime());
    }

    private static long conv(Agent agent, String name, String channel, String peer) {
        var c = ConversationService.create(agent, channel, peer);
        c.preview = name;
        c.save();
        return c.id;
    }
}
