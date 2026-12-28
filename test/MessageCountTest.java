import agents.ConversationSink;
import agents.SideConversations;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Message;
import models.SessionCompaction;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationService;
import services.Tx;
import tools.HarnessEvent;
import tools.JclawEditRecords;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * JF-1075: a conversation's Messages count is every row saved in it, the chat header's All saved messages, after each
 * append, copy, delete and rewind, whichever copy of the conversation saved last. The list API's row is what the
 * Messages column, its sort, the side panel and the CSV export show; the details API's is the details page's.
 */
class MessageCountTest extends FunctionalTest {

    private static final String TOOL_CALL =
            "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"noop\",\"arguments\":\"{}\"}}";
    private static final String TOOL_CALL_2 =
            "{\"id\":\"call_2\",\"type\":\"function\",\"function\":{\"name\":\"noop\",\"arguments\":\"{}\"}}";
    private static final String INCLUDED_LINE =
            "From side conversation \u201cFerries\u201d:\n\nThe ferries stop in October.";
    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");
    private static final Message.Kind INCLUDED = new Message.Kind(SideConversations.MESSAGE_KIND_INCLUDED,
            "{\"sideId\":77,\"title\":\"Ferries\",\"text\":\"The ferries stop in October.\"}");

    private final List<Long> used = new ArrayList<>();

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    @AfterEach
    void tearDown() {
        used.forEach(ConversationQueue::forgetForTest);
        SideConversations.forget(used);
    }

    @Test
    void deletingARowOrRewindingTheNewestRowsShowsTheRowsLeftInTheListAndTheDetails() {
        var chat = seed("test", "user List the tables.", "call " + TOOL_CALL, "tool 3 tables", "assistant Three.",
                "user Drop the empty one.", "assistant Dropped.");
        assertEquals(List.of(6, 6, 6), counts(chat));

        assertIsOk(DELETE("/api/conversations/" + chat.id + "/messages/" + chat.rows.get(2)));
        assertEquals(List.of(5, 5, 5), counts(chat), "the tool result deleted");

        // Chat's Regenerate deletes the rows from the request on, newest first.
        for (var row : chat.rows.subList(4, 6).reversed()) {
            assertIsOk(DELETE("/api/conversations/" + chat.id + "/messages/" + row));
        }
        assertEquals(List.of(3, 3, 3), counts(chat), "the last request and its reply rewound");
    }

    @Test
    void deletingARowWhileARecordIsUncountedLeavesTheCountAtTheRowsLeft() {
        var chat = seed("test", "user Edit your own files.", "assistant Sure.");
        assertNotNull(JclawEditRecords.insert(chat.id, new HashMap<>(Map.of("state", "pending", "task", "t"))));

        assertIsOk(DELETE("/api/conversations/" + chat.id + "/messages/" + chat.rows.get(1)));

        assertEquals(2, transcript(chat.id).size());
        assertEquals(List.of(2, 2, 2), counts(chat));
    }

    @Test
    void sendingAnIncludedAnswerAgainTakesItsRowsOffTheCountAndItsTurnPutsItsOwnOn() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model.provider, "user Is the hook fixed?", "assistant Not yet.");
            var included = Tx.run(() -> ConversationService.appendUserMessage(ConversationService.findById(chat.id),
                    INCLUDED_LINE, null, null, INCLUDED).id);
            Tx.run(() -> ConversationService.appendAssistantMessage(ConversationService.findById(chat.id), "Noted.",
                    null));
            assertEquals(List.of(4, 4, 4), counts(chat));

            var requeued = POST("/api/conversations/" + chat.id + "/messages/" + included + "/requeue",
                    "application/json", "{}");
            assertIsOk(requeued);
            assertEquals("{\"result\":\"started\"}", getContent(requeued));
            AwaitFixture.awaitIdle(chat.id);

            assertEquals(List.of("user Is the hook fixed?", "assistant Not yet.", "user " + INCLUDED_LINE,
                    "assistant " + HeldModel.REPLY), transcript(chat.id));
            assertEquals(List.of(4, 4, 4), counts(chat));
        }
    }

    @Test
    void aTurnsToolRoundsAreCountedThoughEachRoundSavesWithItsOwnCopyOfTheConversation() {
        var chat = seed("test");
        var sink = new ConversationSink(Tx.run(() -> ConversationService.findById(chat.id)));

        Tx.run(() -> sink.appendUserMessage("Move the archive rows.", null));
        Tx.run(() -> {
            sink.appendAssistantMessage(null, TOOL_CALL, List.of(), null);
            sink.appendToolResult("call_1", "3 tables", null);
        });
        Tx.run(() -> {
            sink.appendAssistantMessage(null, TOOL_CALL_2, List.of(), "Now the rows.");
            sink.appendToolResult("call_2", "moved", null);
        });
        Tx.run(() -> sink.appendAssistantMessage("Moved them.", null));

        assertEquals(List.of(6, 6, 6), counts(chat));
    }

    @Test
    void twoCopiesOfTheConversationThatBothAppendAndSaveLeaveTheCountExact() throws Exception {
        var chat = seed("test", "user Is the hook fixed?");

        withCopyLoadedBefore(chat.id,
                () -> Tx.run(() -> ConversationService.appendAssistantMessage(ConversationService.findById(chat.id),
                        "Not yet.", null)),
                early -> ConversationService.appendUserMessage(early, "Fix it."));

        assertEquals(3, transcript(chat.id).size());
        assertEquals(List.of(3, 3, 3), counts(chat));
    }

    @Test
    void aSubagentAnnounceSavedBesideATurnsEarlierCopyOfTheConversationIsCounted() throws Exception {
        var chat = seed("test", "user Look into the hook.");

        withCopyLoadedBefore(chat.id, () -> Tx.run(() -> announce(chat.id)),
                early -> ConversationService.appendAssistantMessage(early, "A subagent is on it.", null));

        assertEquals(List.of("user Look into the hook.", "system Subagent completed (hook check): The deploy hook.",
                "assistant A subagent is on it."), transcript(chat.id));
        assertEquals(List.of(3, 3, 3), counts(chat));
    }

    @Test
    void aSideCountsEveryRowItCopiedAndEveryRowItsTurnSaved() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model.provider, "user List the tables.", "call " + TOOL_CALL, "tool 3 tables",
                    "assistant Three.");

            var sideId = side(chat, "Which one is largest?");

            assertEquals(List.of("user List the tables.", "assistant ", "tool 3 tables", "assistant Three.",
                    "user Which one is largest?", "assistant " + HeldModel.REPLY), transcript(sideId));
            assertEquals(List.of(6, 6, 6), counts(new Seeded(chat.agentId, sideId, List.of())));
            assertEquals(List.of(4, 4, 4), counts(chat));
        }
    }

    @Test
    void aSideOfACompactedParentCountsTheQuotedRowsItCopiedAndItsTurnsRows() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model.provider, "user List the tables.", "assistant Three tables.");
            compactAll(chat.id);

            var sideId = side(chat, "Which one is largest?");

            assertEquals(List.of("user List the tables.", "user Which one is largest?",
                    "assistant " + HeldModel.REPLY), transcript(sideId));
            assertEquals(List.of(3, 3, 3), counts(new Seeded(chat.agentId, sideId, List.of())));
        }
    }

    @Test
    void requestsRepliesAndAnnouncesMoveTheLastActivityAndAToolRoundAloneDoesNot() {
        var older = AppClock.callWith(at(0), () -> seed("test", "user Is the hook fixed?"));
        long newer = AppClock.callWith(at(1), () -> Tx.run(() -> {
            var conversation = ConversationService.create(Agent.findById(older.agentId), "web", "admin");
            ConversationService.appendUserMessage(conversation, "Plan the release.");
            return conversation.id;
        }));
        used.add(newer);

        AppClock.runWith(at(10), () -> Tx.run(() -> {
            var conversation = ConversationService.findById(older.id);
            ConversationService.appendAssistantMessage(conversation, null, TOOL_CALL);
            ConversationService.appendToolResult(conversation, "call_1", "3 tables");
        }));
        assertEquals(List.of(seen(newer, 1), seen(older.id, 0)), activity(older.agentId), "a tool round");

        AppClock.runWith(at(20), () -> Tx.run(
                () -> ConversationService.appendUserMessage(ConversationService.findById(older.id), "Fix it.")));
        assertEquals(List.of(seen(older.id, 20), seen(newer, 1)), activity(older.agentId), "a request");

        AppClock.runWith(at(30), () -> Tx.run(() -> ConversationService.appendAssistantMessage(
                ConversationService.findById(newer), "The release is planned.", null)));
        assertEquals(List.of(seen(newer, 30), seen(older.id, 20)), activity(older.agentId), "a reply");

        AppClock.runWith(at(40), () -> Tx.run(() -> announce(older.id)));
        assertEquals(List.of(seen(older.id, 40), seen(newer, 30)), activity(older.agentId), "an announce");
    }

    @Test
    void aRecordWrittenOffTheTurnsRowLockIsCountedByTheConversationsNextRow() {
        var chat = seed("test", "user Edit your own files.");

        var record = JclawEditRecords.insert(chat.id, new HashMap<>(Map.of("state", "pending", "task", "t")));
        assertNotNull(record);
        Tx.run(() -> ConversationService.appendAssistantMessage(ConversationService.findById(chat.id),
                "Waiting for your approval.", null));

        assertEquals(3, transcript(chat.id).size());
        assertEquals(List.of(3, 3, 3), counts(chat));
    }

    @Test
    void aRecordsRowTakenByAnAppendThatRollsBackIsCountedByTheNextAppendThatCommits() {
        var chat = seed("test", "user Edit your own files.");
        assertNotNull(JclawEditRecords.insert(chat.id, new HashMap<>(Map.of("state", "pending", "task", "t"))));

        assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            ConversationService.appendAssistantMessage(ConversationService.findById(chat.id), "Waiting.", null);
            throw new IllegalStateException("the turn failed");
        }));
        Tx.run(() -> ConversationService.appendAssistantMessage(ConversationService.findById(chat.id),
                "Waiting for your approval.", null));

        assertEquals(3, transcript(chat.id).size());
        assertEquals(List.of(3, 3, 3), counts(chat));
    }

    @Test
    void aRecordWhoseTransactionRollsBackAddsNothingToTheCount() {
        var chat = seed("test", "user Edit your own files.");

        assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            JclawEditRecords.insert(chat.id, new HashMap<>(Map.of("state", "pending", "task", "t")));
            throw new IllegalStateException("the turn failed");
        }));
        Tx.run(() -> ConversationService.appendAssistantMessage(ConversationService.findById(chat.id),
                "Nothing to approve.", null));

        assertEquals(2, transcript(chat.id).size());
        assertEquals(List.of(2, 2, 2), counts(chat));
    }

    @Test
    void aCodingRunsStepIsCountedAtOnceInItsOwnConversationAndByTheNextRowInItsParents() throws Exception {
        var parent = seed("test", "user Refactor the parser.");
        var child = seed("test");
        long ownRun = run(parent, child);
        long inlineRun = run(parent, parent);

        step(ownRun, 1, "Reading the parser.");
        step(inlineRun, 1, "Reading the lexer.");
        assertEquals(List.of(1, 1, 1), counts(child), "a run's own conversation counts its step at once");
        Tx.run(() -> ConversationService.appendAssistantMessage(ConversationService.findById(parent.id), "Done.",
                null));

        assertEquals(List.of(3, 3, 3), counts(parent));
    }

    private record Seeded(long agentId, long id, List<Long> rows) {}

    /** An agent on {@code provider} and its web conversation holding {@code rows}, each "role text". */
    private Seeded seed(String provider, String... rows) {
        var seeded = Tx.run(() -> {
            var agent = AgentService.create("message-count-" + UUID.randomUUID().toString().substring(0, 8), provider,
                    HeldModel.MODEL);
            agent.enabled = true;
            agent.save();
            var conversation = ConversationService.create(agent, "web", "admin");
            var ids = new ArrayList<Long>();
            for (var row : rows) {
                var cut = row.indexOf(' ');
                var text = row.substring(cut + 1);
                var message = switch (row.substring(0, cut)) {
                    case "user" -> ConversationService.appendUserMessage(conversation, text);
                    case "assistant" -> ConversationService.appendAssistantMessage(conversation, text, null);
                    case "call" -> ConversationService.appendAssistantMessage(conversation, null, text);
                    case "tool" -> ConversationService.appendToolResult(conversation, "call_1", text);
                    default -> throw new IllegalArgumentException(row);
                };
                ids.add(message.id);
            }
            return new Seeded(agent.id, conversation.id, ids);
        });
        used.add(seeded.id);
        return seeded;
    }

    /** The list API row's count, the details API's, and the header's All saved messages, for {@code chat}. */
    private static List<Integer> counts(Seeded chat) {
        var listed = JsonParser.parseString(
                getContent(GET("/api/conversations?agentId=" + chat.agentId + "&limit=100"))).getAsJsonArray();
        JsonObject row = null;
        for (var e : listed) {
            if (e.getAsJsonObject().get("id").getAsLong() == chat.id) row = e.getAsJsonObject();
        }
        assertNotNull(row, "the list shows conversation " + chat.id + ": " + listed);
        var details = JsonParser.parseString(getContent(GET("/api/conversations/" + chat.id))).getAsJsonObject();
        return List.of(row.get("messageCount").getAsInt(), details.get("messageCount").getAsInt(),
                details.get("messageRowCount").getAsInt());
    }

    /** Starts a side of {@code chat} with {@code question} and waits for its turn; the side's id. */
    private long side(Seeded chat, String question) {
        assertIsOk(POST("/api/chat/turn", "application/json",
                "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"/side %s\"}"
                        .formatted(chat.agentId, chat.id, question)));
        var sideId = Tx.run(() -> {
            List<Conversation> sides = Conversation.find("sideOfId = ?1", chat.id).fetch();
            assertEquals(1, sides.size(), "one side started");
            return sides.getFirst().id;
        });
        used.add(sideId);
        AwaitFixture.awaitIdle(sideId);
        return sideId;
    }

    /** Summarizes every row of {@code conversationId} into one segment with its floor past them, a compaction. */
    private static void compactAll(long conversationId) {
        Tx.run(() -> {
            Conversation conversation = Conversation.findById(conversationId);
            List<Message> rows = Message.find("conversation = ?1 ORDER BY id", conversation).fetch();
            var segment = new SessionCompaction();
            segment.conversation = conversation;
            segment.turnCount = 1;
            segment.summaryTokens = 10;
            segment.model = "summary-model";
            segment.summary = "They asked which tables there are; there are three.";
            segment.coversFrom = rows.getFirst().createdAt;
            segment.coversTo = rows.getLast().createdAt;
            segment.save();
            conversation.compactionSince = rows.getLast().createdAt.plusMillis(1);
            conversation.save();
        });
    }

    private static Clock at(int minutes) {
        return Clock.fixed(T0.plus(minutes, ChronoUnit.MINUTES), ZoneOffset.UTC);
    }

    private static String seen(long id, int minutes) {
        return id + " @ " + T0.plus(minutes, ChronoUnit.MINUTES);
    }

    /** The list API's rows of {@code agentId} in its default order, each as its id and last activity. */
    private static List<String> activity(long agentId) {
        var listed = JsonParser.parseString(getContent(GET("/api/conversations?agentId=" + agentId)))
                .getAsJsonArray();
        var out = new ArrayList<String>();
        for (var e : listed) {
            var row = e.getAsJsonObject();
            out.add(row.get("id").getAsLong() + " @ " + row.get("updatedAt").getAsString());
        }
        return out;
    }

    /**
     * Loads conversation {@code id} in a transaction on a thread of its own, runs {@code meanwhile} once it has, then
     * has {@code then} write with that copy, loaded before {@code meanwhile}'s rows, and commits.
     */
    private static void withCopyLoadedBefore(long id, Runnable meanwhile, Consumer<Conversation> then)
            throws Exception {
        var loaded = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        var done = new CompletableFuture<Void>();
        Thread.ofPlatform().start(() -> {
            try {
                Tx.run(() -> {
                    var early = ConversationService.findById(id);
                    loaded.countDown();
                    assertTrue(go.await(30, TimeUnit.SECONDS));
                    then.accept(early);
                    return null;
                });
                done.complete(null);
            } catch (Throwable t) {
                done.completeExceptionally(t);
            }
        });
        assertTrue(loaded.await(30, TimeUnit.SECONDS), "the early copy was loaded");
        try {
            meanwhile.run();
        } finally {
            go.countDown();
        }
        done.get(30, TimeUnit.SECONDS);
    }

    /** A subagent's announce of its finished run into {@code conversationId}, as one that wakes no turn posts it. */
    private static void announce(long conversationId) {
        try {
            var body = Class.forName("tools.SubagentResponses$AnnounceBody");
            var route = Class.forName("tools.SubagentResponses$AnnounceRoute");
            var newBody = body.getDeclaredConstructor(SubagentRun.Status.class, String.class, boolean.class, boolean.class);
            newBody.setAccessible(true);
            var post = Class.forName("tools.SubagentResponses").getDeclaredMethod("postAnnounceMessage", Long.class,
                    Long.class, String.class, body, Long.class, boolean.class, route);
            post.setAccessible(true);
            var card = Arrays.stream(route.getEnumConstants()).filter(r -> r.toString().equals("CARD")).findFirst().orElseThrow();
            post.invoke(null, conversationId, 1L, "hook check",
                    newBody.newInstance(SubagentRun.Status.COMPLETED, "The deploy hook.", false, false), null, false, card);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A coding run of {@code parent}'s agent writing into {@code into}: its own conversation, or its parent's. */
    private static long run(Seeded parent, Seeded into) {
        return Tx.run(() -> {
            var run = new SubagentRun();
            run.parentAgent = Agent.findById(parent.agentId);
            run.childAgent = Agent.findById(into.agentId);
            run.parentConversation = Conversation.findById(parent.id);
            run.childConversation = Conversation.findById(into.id);
            run.runtime = "acp";
            run.save();
            return run.id;
        });
    }

    private static void step(long runId, int seq, String text) throws ReflectiveOperationException {
        var persist = Class.forName("tools.SubagentAcpRunner").getDeclaredMethod("persistHarnessStep", Long.class,
                int.class, HarnessEvent.class);
        persist.setAccessible(true);
        persist.invoke(null, runId, seq, new HarnessEvent(HarnessEvent.Kind.STEP, text, null));
    }

    private static List<String> transcript(long conversationId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            return rows.stream().map(m -> m.role + " " + (m.content == null ? "" : m.content)).toList();
        });
    }
}
