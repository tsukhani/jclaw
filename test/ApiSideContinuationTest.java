import agents.SideConversations;
import agents.SideConversations.Continuation;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Message;
import models.SessionCompaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConversationDeletionCascade;
import services.ConversationQueue;
import services.ConversationService;
import services.NotificationBus;
import services.SessionCompactor;
import services.SideThreads;
import services.Tx;
import utils.AppClock;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * JF-693 over HTTP: {@code POST /api/conversations/{id}/btw/{exchangeId}/side} continues a {@code /btw} exchange as a
 * side conversation that holds what a {@code /side} would copy, then that exchange's question and answer, and runs no
 * turn; the exchange stays in the thread marked with the side, the parent's Side list shows it, and a side deleted
 * leaves the exchange to be continued again.
 */
class ApiSideContinuationTest extends FunctionalTest {

    private static final String ASKED = "What did step two change?";
    private static final String ANSWERED = "It moved the data to the archive table.";
    private static final String QUESTION = "Which file are you editing right now?";
    private static final String ANSWER = "None yet. I'm still reading `bin/hooks/reload-nginx.sh`.";
    private final List<Long> conversations = new ArrayList<>();

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    @AfterEach
    void tearDown() {
        SideThreads.forget(conversations);
        SideConversations.forget(conversations);
    }

    @Test
    void continuingAnExchangeStartsASideHoldingTheParentsMessagesThenThatQuestionAndAnswerAndRunsNoTurn() {
        var chat = seed("no-such-provider");
        var parentBefore = transcript(chat.conversationId());
        var exchange = ask(chat.conversationId(), QUESTION, ANSWER, soon());

        var answer = json(continueAt(chat.conversationId(), exchange.id()));

        var sideId = sideOf(chat.conversationId());
        assertEquals(continuedJson(sideId, 20, exchangeJson(exchange, sideId)), answer);
        assertEquals(List.of("user " + ASKED, "assistant " + ANSWERED, "user " + QUESTION, "assistant " + ANSWER),
                transcript(sideId));
        assertEquals(List.of("user " + QUESTION + " @ " + exchange.askedAt(),
                        "assistant " + ANSWER + " @ " + exchange.askedAt()),
                datedAfterInherited(sideId),
                "the exchange keeps the time its question was asked");
        assertEquals(parentBefore, transcript(chat.conversationId()), "nothing was written into the parent");
        assertFalse(ConversationQueue.isBusy(sideId), "no turn started in the side");
        assertFalse(ConversationQueue.isBusy(chat.conversationId()), "no turn started in the parent");
        var view = json(GET("/api/conversations/" + sideId));
        assertEquals(parentJson(chat.conversationId(), ASKED), view.get("sideOf"));
        assertEquals(inheritedThrough(sideId), view.get("sideInheritedThrough").getAsLong());
        assertEquals(QUESTION, view.get("preview").getAsString());
        assertEquals(chat.agentId(), (long) Tx.run(() -> ConversationService.findById(sideId).agent.id));
        var listed = new JsonArray();
        listed.add(sideJson(sideId, QUESTION, "answered", exchange.askedAt().toString()));
        assertEquals(listed, jsonArray(GET("/api/conversations/" + chat.conversationId() + "/sides")));
        assertEquals(threadJson(20, exchangeJson(exchange, sideId)),
                json(GET("/api/conversations/" + chat.conversationId() + "/btw")),
                "the exchange stays in the thread, marked with its side");
    }

    @Test
    void theSidesFirstTurnSendsTheParentsMessagesThenTheContinuedExchangeThenItsPrompt() throws Exception {
        var requests = new CopyOnWriteArrayList<JsonObject>();
        try (var model = HeldModel.replying(request -> {
            requests.add(request);
            return completion("It was the reload hook.");
        })) {
            var chat = seed(model.provider);
            var exchange = ask(chat.conversationId(), QUESTION, ANSWER, soon());
            var sideId = continued(chat.conversationId(), exchange.id());

            var started = json(POST("/api/chat/turn", "application/json",
                    turnBody(chat.agentId(), sideId, "And which one changed last?")));
            awaitIdle(sideId);

            assertEquals("started", started.get("status").getAsString());
            assertEquals(1, requests.size());
            var sent = wire(requests.getFirst());
            assertEquals(List.of("user " + ASKED, "assistant " + ANSWERED, "user " + QUESTION, "assistant " + ANSWER,
                    "user And which one changed last?"), sent.subList(1, 6));
            var listed = new JsonArray();
            listed.add(sideJson(sideId, QUESTION, "answered", lastRowAt(sideId)));
            assertEquals(listed, jsonArray(GET("/api/conversations/" + chat.conversationId() + "/sides")));
        }
    }

    @Test
    void onlyTheContinuedExchangeGoesAlongAndTheThreadKeepsEveryExchange() {
        var chat = seed("no-such-provider");
        var first = ask(chat.conversationId(), "How many guests wrote in overnight?", "Fourteen.", soon());
        var second = ask(chat.conversationId(), QUESTION, ANSWER, soon());

        var answer = json(continueAt(chat.conversationId(), second.id()));

        var sideId = sideOf(chat.conversationId());
        assertEquals(continuedJson(sideId, 20, exchangeJson(first, null), exchangeJson(second, sideId)), answer);
        assertEquals(List.of("user " + ASKED, "assistant " + ANSWERED, "user " + QUESTION, "assistant " + ANSWER),
                transcript(sideId));
    }

    @Test
    void continuingAnExchangeAgainAnswersTheSideItWasContinuedAsAndStartsNoOther() {
        var chat = seed("no-such-provider");
        var exchange = ask(chat.conversationId(), QUESTION, ANSWER, soon());
        var first = json(continueAt(chat.conversationId(), exchange.id()));

        var again = json(continueAt(chat.conversationId(), exchange.id()));

        var sideId = sideOf(chat.conversationId());
        assertEquals(continuedJson(sideId, 20, exchangeJson(exchange, sideId)), first);
        assertEquals(first, again);
    }

    @Test
    void continuesOfOneExchangeAtOnceStartOneSide() throws Exception {
        var chat = seed("no-such-provider");
        var exchange = ask(chat.conversationId(), QUESTION, ANSWER, soon());
        var parent = Tx.run(() -> ConversationService.findById(chat.conversationId()));
        Agent agent = parent.agent;
        int callers = 6;
        var go = new CountDownLatch(1);
        var results = new ArrayList<Future<Continuation>>();
        try (var pool = Executors.newFixedThreadPool(callers)) {
            for (int i = 0; i < callers; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    return SideConversations.continueExchange(agent, parent, exchange.id());
                }));
            }
            go.countDown();
            var sideId = -1L;
            for (var result : results) {
                var continuation = result.get(30, TimeUnit.SECONDS);
                if (sideId < 0 && continuation instanceof Continuation.Continued(var id)) sideId = id;
                assertEquals(new Continuation.Continued(sideId), continuation);
            }
            assertEquals(List.of(sideId), sideIds(chat.conversationId()));
            conversations.add(sideId);
        }
    }

    @Test
    void anExchangeTheThreadNoLongerKeepsIsRefusedAndStartsNoSide() {
        var chat = seed("no-such-provider");
        var exchange = ask(chat.conversationId(), QUESTION, ANSWER, soon());
        assertIsOk(DELETE("/api/conversations/" + chat.conversationId() + "/btw"));

        var dismissed = continueAt(chat.conversationId(), exchange.id());
        var unknown = continueAt(chat.conversationId(), exchange.id() + 1_000);

        assertRefused(dismissed, 404, "not_found", SideConversations.NOT_HELD);
        assertRefused(unknown, 404, "not_found", SideConversations.NOT_HELD);
        assertEquals(List.of(), sideIds(chat.conversationId()));
    }

    @Test
    void aConversationThatDidNotStartInChatIsRefusedAndStartsNoSide() {
        var chat = seedOn("telegram", "no-such-provider");
        var exchange = ask(chat.conversationId(), QUESTION, ANSWER, soon());

        var refused = continueAt(chat.conversationId(), exchange.id());

        assertRefused(refused, 409, "conflict", SideConversations.NOT_CHATS_OWN);
        assertEquals(List.of(), sideIds(chat.conversationId()));
        assertEquals(threadJson(20, exchangeJson(exchange, null)),
                json(GET("/api/conversations/" + chat.conversationId() + "/btw")), "the exchange is not marked");
    }

    @Test
    void aConversationThatDoesNotExistIsRefusedAsDeleted() {
        assertRefused(continueAt(Long.MAX_VALUE, 1), 404, "not_found", SideConversations.GONE);
        assertRefused(POST("/api/conversations/abc/btw/1/side", "application/json", "{}"), 404, "not_found",
                SideConversations.GONE);
    }

    @Test
    void anExchangeIdThatIsNotANumberIsRefusedAsNotKeptAndStartsNoSide() {
        var chat = seed("no-such-provider");
        ask(chat.conversationId(), QUESTION, ANSWER, soon());

        var refused = POST("/api/conversations/" + chat.conversationId() + "/btw/abc/side", "application/json", "{}");

        assertRefused(refused, 404, "not_found", SideConversations.NOT_HELD);
        assertEquals(List.of(), sideIds(chat.conversationId()));
    }

    @Test
    void aParentDeletedBeforeTheForkStartsNoSide() {
        var chat = seed("no-such-provider");
        var parent = Tx.run(() -> ConversationService.findById(chat.conversationId()));
        Agent agent = parent.agent;
        Tx.run(() -> ConversationDeletionCascade.deleteByIds(List.of(chat.conversationId())));
        // Asked after the delete forgot the thread: the thread outlives the row only in this race.
        var exchange = ask(chat.conversationId(), QUESTION, ANSWER, soon());

        var continuation = SideConversations.continueExchange(agent, parent, exchange.id());

        assertEquals(new Continuation.Refused(SideConversations.Refusal.GONE), continuation);
        assertEquals(List.of(), sideIds(chat.conversationId()));
    }

    @Test
    void theContinuedExchangeFollowsAParentRowSavedAfterItsQuestionWasAsked() {
        var chat = seed("no-such-provider");
        var askedFirst = Tx.run(() -> {
            Message last = Message.find("conversation.id = ?1 ORDER BY id DESC", chat.conversationId()).first();
            return last.createdAt.minus(1, ChronoUnit.MINUTES);
        });
        var exchange = ask(chat.conversationId(), QUESTION, ANSWER, askedFirst);

        var sideId = continued(chat.conversationId(), exchange.id());

        var after = Tx.run(() -> Message.<Message>findById(inheritedThrough(sideId)).createdAt).plusMillis(1);
        assertEquals(List.of("user " + QUESTION + " @ " + after, "assistant " + ANSWER + " @ " + after),
                datedAfterInherited(sideId));
        assertEquals(List.of("user " + ASKED, "assistant " + ANSWERED, "user " + QUESTION, "assistant " + ANSWER),
                loaded(sideId), "a turn of the side reads the exchange after the inherited rows");
    }

    @Test
    void anExchangeAskedTheMomentTheNewestParentRowWasSavedIsDatedAfterIt() {
        var chat = seed("no-such-provider");
        var newest = Tx.run(() -> {
            Message last = Message.find("conversation.id = ?1 ORDER BY id DESC", chat.conversationId()).first();
            return last.createdAt;
        });
        var exchange = ask(chat.conversationId(), QUESTION, ANSWER, newest);

        var sideId = continued(chat.conversationId(), exchange.id());

        var after = newest.plusMillis(1);
        assertEquals(List.of("user " + QUESTION + " @ " + after, "assistant " + ANSWER + " @ " + after),
                datedAfterInherited(sideId), "no floor on the exchange can share a time with an inherited row");
    }

    @Test
    void aSideOfACompactedParentContinuingAnExchangeAskedBeforeItsQuotedWordsQuotesWhatTheParentQuotes() {
        var chat = seed("no-such-provider");
        var summarizedAskAt = compactAll(chat.conversationId());
        var exchange = ask(chat.conversationId(), QUESTION, ANSWER, summarizedAskAt.minus(1, ChronoUnit.MINUTES));
        var parentQuotes = quoted(chat.conversationId());
        assertEquals(List.of(ASKED + " @ " + summarizedAskAt), parentQuotes,
                "the parent's next turn quotes the user's summarized words");

        var sideId = continued(chat.conversationId(), exchange.id());

        assertEquals(parentQuotes, quoted(sideId));
        assertEquals(List.of("user " + QUESTION, "assistant " + ANSWER), loaded(sideId));
    }

    @Test
    void aSideOfACompactedParentWithNoRowPastItsFloorStillReadsTheContinuedExchange() {
        var chat = seed("no-such-provider");
        compactAll(chat.conversationId());
        var exchange = ask(chat.conversationId(), QUESTION, ANSWER, AppClock.now().plusMillis(2));
        assertEquals(List.of(), loaded(chat.conversationId()), "the parent's next turn reads only its summary");

        var sideId = continued(chat.conversationId(), exchange.id());

        assertEquals(List.of("user " + QUESTION, "assistant " + ANSWER), loaded(sideId));
    }

    @Test
    void continuingWhileTheParentsReplyRunsCopiesNothingOfThatReplyAndLeavesItRunning() throws Exception {
        var running = "Summarize the incident for the owners.";
        try (var model = new HeldModel((held, exchange, _) -> {
            held.awaitRelease();
            LlmReplyFixture.send(exchange, completion("The summary."));
        })) {
            var chat = seed(model.provider);
            assertEquals("started", json(POST("/api/chat/turn", "application/json",
                    turnBody(chat.agentId(), chat.conversationId(), running))).get("status").getAsString());
            assertTrue(model.called.await(30, TimeUnit.SECONDS), "the parent's turn never called the model");
            var exchange = ask(chat.conversationId(), QUESTION, ANSWER, soon());

            var sideId = continued(chat.conversationId(), exchange.id());
            boolean parentStillRunning = ConversationQueue.isBusy(chat.conversationId());
            model.release();
            awaitIdle(chat.conversationId());

            assertTrue(parentStillRunning, "the parent's reply was still running after the side started");
            assertEquals(List.of("user " + ASKED, "assistant " + ANSWERED, "user " + QUESTION, "assistant " + ANSWER),
                    transcript(sideId));
            assertEquals(List.of("user " + ASKED, "assistant " + ANSWERED, "user " + running,
                    "assistant The summary."), transcript(chat.conversationId()));
        }
    }

    @Test
    void deletingTheSideUnmarksTheExchangeSoItCanBeContinuedAgain() {
        var chat = seed("no-such-provider");
        var exchange = ask(chat.conversationId(), QUESTION, ANSWER, soon());
        var firstSide = continued(chat.conversationId(), exchange.id());
        var published = new CopyOnWriteArrayList<String>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (type.equals(NotificationBus.BUS_CONVERSATION_BTW)) published.add(type + " " + data);
        });
        try {
            assertIsOk(DELETE("/api/conversations/" + firstSide));
        } finally {
            unsubscribe.run();
        }

        assertEquals(threadJson(20, exchangeJson(exchange, null)),
                json(GET("/api/conversations/" + chat.conversationId() + "/btw")));
        assertEquals(List.of(NotificationBus.BUS_CONVERSATION_BTW + " {conversationId=" + chat.conversationId() + "}"),
                published);
        var secondSide = continued(chat.conversationId(), exchange.id());
        assertNotEquals(firstSide, secondSide);
        assertEquals(List.of(secondSide), sideIds(chat.conversationId()));
    }

    @Test
    void continuingTellsTheParentsPagesToRereadTheirThreadThenTheirSideList() {
        var chat = seed("no-such-provider");
        var exchange = ask(chat.conversationId(), QUESTION, ANSWER, soon());
        var published = new CopyOnWriteArrayList<String>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (type.equals(NotificationBus.BUS_CONVERSATION_BTW) || type.equals(NotificationBus.BUS_CONVERSATION_SIDES)) {
                published.add(type + " " + data);
            }
        });
        try {
            continued(chat.conversationId(), exchange.id());
        } finally {
            unsubscribe.run();
        }

        assertEquals(List.of(NotificationBus.BUS_CONVERSATION_BTW + " {conversationId=" + chat.conversationId() + "}",
                NotificationBus.BUS_CONVERSATION_SIDES + " {conversationId=" + chat.conversationId() + "}"), published);
    }

    // --- helpers ---

    private record Seeded(long agentId, long conversationId) {}

    private Seeded seed(String provider) {
        return seedOn("web", provider);
    }

    /** An agent on {@code provider} and its conversation on {@code channel} holding one exchange. */
    private Seeded seedOn(String channel, String provider) {
        var seeded = Tx.run(() -> {
            var agent = AgentService.create("continue-agent-" + UUID.randomUUID().toString().substring(0, 8),
                    provider, HeldModel.MODEL);
            agent.enabled = true;
            agent.save();
            var conversation = ConversationService.create(agent, channel, "admin");
            ConversationService.appendUserMessage(conversation, ASKED);
            ConversationService.appendAssistantMessage(conversation, ANSWERED, null,
                    "{\"prompt\":120,\"completion\":9,\"total\":129}", null);
            return new Seeded(agent.id, conversation.id);
        });
        conversations.add(seeded.conversationId());
        return seeded;
    }

    /**
     * A moment past every row seeded so far, in whole milliseconds as the database keeps it, and already past when
     * returned, as a question's time always is: a row written after it is dated after it.
     */
    private static Instant soon() {
        var soon = AppClock.now().plusMillis(5).truncatedTo(ChronoUnit.MILLIS);
        while (!AppClock.now().isAfter(soon)) LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        return soon;
    }

    private static SideThreads.Exchange ask(long conversationId, String question, String answer, Instant askedAt) {
        var exchange = SideThreads.add(SideThreads.asking(conversationId), question, answer, askedAt);
        assertNotNull(exchange);
        return exchange;
    }

    private static play.mvc.Http.Response continueAt(long conversationId, long exchangeId) {
        return POST("/api/conversations/" + conversationId + "/btw/" + exchangeId + "/side", "application/json", "{}");
    }

    private long continued(long conversationId, long exchangeId) {
        var sideId = json(continueAt(conversationId, exchangeId)).get("sideId").getAsLong();
        conversations.add(sideId);
        return sideId;
    }

    private long sideOf(long parentId) {
        var ids = sideIds(parentId);
        assertEquals(1, ids.size(), "one side started");
        conversations.addAll(ids);
        return ids.getFirst();
    }

    private static List<Long> sideIds(long parentId) {
        return Tx.run(() -> {
            List<Conversation> rows = Conversation.find("sideOfId = ?1 ORDER BY id", parentId).fetch();
            return rows.stream().map(c -> c.id).toList();
        });
    }

    /**
     * Summarizes every row of {@code conversationId} into one segment with its floor past them, as a compaction that
     * kept nothing would, and gives the time of its first row, the user's question.
     */
    private static Instant compactAll(long conversationId) {
        return Tx.run(() -> {
            Conversation conversation = Conversation.findById(conversationId);
            List<Message> rows = Message.find("conversation = ?1 ORDER BY id", conversation).fetch();
            var segment = new SessionCompaction();
            segment.conversation = conversation;
            segment.turnCount = 1;
            segment.summaryTokens = 10;
            segment.model = "summary-model";
            segment.summary = "They asked about step two, which moved the data to the archive table.";
            segment.coversFrom = rows.getFirst().createdAt;
            segment.coversTo = rows.getLast().createdAt;
            segment.save();
            conversation.compactionSince = rows.getLast().createdAt.plusMillis(1);
            conversation.save();
            return rows.getFirst().createdAt;
        });
    }

    /** The summarized user messages a turn of {@code conversationId} quotes, as "text @ the time it is dated". */
    private static List<String> quoted(long conversationId) {
        return Tx.run(() -> SessionCompactor.quotedUserMessages(ConversationService.findById(conversationId),
                        new SessionCompactor.UserQuote(1_000, 0)).stream()
                .map(m -> m.content + " @ " + m.createdAt).toList());
    }

    private static long inheritedThrough(long sideId) {
        return Tx.run(() -> Conversation.<Conversation>findById(sideId).sideInheritedThrough);
    }

    /** The side's own rows, past the inherited ones, as "role text @ the time it is dated", in the order they sort. */
    private static List<String> datedAfterInherited(long sideId) {
        return Tx.run(() -> {
            Conversation side = Conversation.findById(sideId);
            List<Message> rows = Message.find("conversation = ?1 AND id > ?2 ORDER BY createdAt, id", side,
                    side.sideInheritedThrough).fetch();
            return rows.stream().map(m -> m.role + " " + m.content + " @ " + m.createdAt).toList();
        });
    }

    private static String lastRowAt(long conversationId) {
        return Tx.run(() -> {
            Message last = Message.find("conversation.id = ?1 ORDER BY createdAt DESC, id DESC", conversationId).first();
            return last.createdAt.toString();
        });
    }

    /** The rows a turn of {@code conversationId} loads, as "role text". */
    private static List<String> loaded(long conversationId) {
        return Tx.run(() -> ConversationService.loadRecentMessages(ConversationService.findById(conversationId)).stream()
                .map(m -> m.role + " " + (m.content == null ? "" : m.content)).toList());
    }

    private static List<String> transcript(long conversationId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 ORDER BY createdAt, id", conversationId).fetch();
            return rows.stream().map(m -> m.role + " " + (m.content == null ? "" : m.content)).toList();
        });
    }

    private static void assertRefused(play.mvc.Http.Response response, int status, String code, String message) {
        assertStatus(status, response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals("error", body.get("type").getAsString());
        assertEquals(code, body.get("code").getAsString());
        assertEquals(message, body.get("message").getAsString());
    }

    private static JsonObject exchangeJson(SideThreads.Exchange exchange, Long sideId) {
        var json = new JsonObject();
        json.addProperty("id", exchange.id());
        json.addProperty("question", exchange.question());
        json.addProperty("answer", exchange.answer());
        json.addProperty("askedAt", exchange.askedAt().toString());
        if (sideId == null) json.add("sideId", JsonNull.INSTANCE);
        else json.addProperty("sideId", sideId);
        return json;
    }

    private static JsonObject threadJson(int limit, JsonObject... exchanges) {
        var thread = new JsonObject();
        thread.addProperty("limit", limit);
        var list = new JsonArray();
        for (var exchange : exchanges) list.add(exchange);
        thread.add("exchanges", list);
        return thread;
    }

    private static JsonObject continuedJson(long sideId, int limit, JsonObject... exchanges) {
        var continued = new JsonObject();
        continued.addProperty("sideId", sideId);
        continued.add("thread", threadJson(limit, exchanges));
        return continued;
    }

    private static JsonObject sideJson(long id, String title, String state, String at) {
        var side = new JsonObject();
        side.addProperty("id", id);
        side.addProperty("title", title);
        side.addProperty("state", state);
        side.addProperty("at", at);
        side.add("reason", JsonNull.INSTANCE);
        return side;
    }

    private static JsonObject parentJson(long id, String title) {
        var parent = new JsonObject();
        parent.addProperty("id", id);
        parent.addProperty("title", title);
        parent.addProperty("deleted", false);
        return parent;
    }

    private static String turnBody(long agentId, long conversationId, String message) {
        return "{\"agentId\": %d, \"conversationId\": %d, \"message\": %s}"
                .formatted(agentId, conversationId, new com.google.gson.Gson().toJson(message));
    }

    private JsonObject json(play.mvc.Http.Response response) {
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private JsonArray jsonArray(play.mvc.Http.Response response) {
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonArray();
    }

    private static String completion(String content) {
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", content);
        var choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("message", message);
        choice.addProperty("finish_reason", "stop");
        var choices = new JsonArray();
        choices.add(choice);
        var completion = new JsonObject();
        completion.add("choices", choices);
        return completion.toString();
    }

    /** Each message the request carried, as its role and text. */
    private static List<String> wire(JsonObject request) {
        var out = new ArrayList<String>();
        for (var element : request.getAsJsonArray("messages")) {
            var message = element.getAsJsonObject();
            var content = message.get("content");
            out.add(message.get("role").getAsString() + " "
                    + (content == null || content instanceof JsonNull ? "" : content.isJsonPrimitive()
                    ? content.getAsString() : content.toString()));
        }
        return out;
    }

    private static void awaitIdle(long conversationId) throws InterruptedException {
        for (int i = 0; i < 200 && ConversationQueue.isBusy(conversationId); i++) Thread.sleep(50);
        assertFalse(ConversationQueue.isBusy(conversationId), "the turn never ended");
    }
}
