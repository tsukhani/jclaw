import agents.SideQuestion;
import agents.ToolRegistry;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import models.Agent;
import models.Message;
import models.SideAnswerUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.ConversationQueue;
import services.NotificationBus;
import services.SideThreads;
import services.Tx;
import slash.Commands;
import utils.AppClock;
import utils.ErrorRendering;
import utils.LlmErrorTemplates;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JF-213 over HTTP: a {@code /btw} sent as a chat turn answers its exchange, or the failed-turn template in its parts,
 * and starts no turn, even beside a running one; {@code GET /api/conversations/{id}/btw} returns the thread for the
 * chat page's panel and {@code DELETE} clears it; the answer's tokens reach the cost dashboard under its
 * conversation's agent and channel, and {@code GET /api/conversations/{id}/btw/usage} lists them for the chat's cost
 * meter and the conversation page (JF-729).
 */
class ApiSideThreadTest extends FunctionalTest {

    private static final String ASK = "What does step two do?";
    private static final String NOOP = "noop_check";
    private static final String NOOP_RESULT = "checked";
    private final List<Long> conversations = new ArrayList<>();

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    @AfterEach
    void tearDown() {
        try {
            SideThreads.forget(conversations);
            Tx.run(() -> ConfigService.delete(SideThreads.LIMIT_KEY));
        } finally {
            ToolRegistryFixture.release();
        }
    }

    @Test
    void aBtwSentAsATurnAnswersItsExchangeSavesNothingAndStartsNoTurn() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model);

            var answer = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK)));

            var exchange = SideThreads.of(chat.conversationId()).getFirst();
            var expected = new JsonObject();
            expected.addProperty("status", "command");
            expected.addProperty("conversationId", chat.conversationId());
            expected.addProperty("content", Commands.SIDE_ANSWER_LABEL + HeldModel.REPLY);
            expected.addProperty("saved", false);
            expected.add("btw", exchangeJson(exchange.id(), ASK, HeldModel.REPLY, exchange.askedAt().toString()));
            assertEquals(expected, answer);
            assertEquals(1, model.calls.get(), "one call, the side answer's");
            assertEquals(List.of(), transcript(chat.conversationId()));
            assertFalse(ConversationQueue.isBusy(chat.conversationId()), "no turn started");
        }
    }

    @Test
    void aBtwWhileATurnRunsIsAnsweredAtOnceAndTheTurnsNextCallIsSentAsItWouldHaveBeen() throws Exception {
        var side = "Step two moves the data.";
        var requests = new CopyOnWriteArrayList<JsonObject>();
        var turnCalls = new AtomicInteger();
        ToolRegistryFixture.publishForTest(List.of(noop()));
        // The turn's first call is held until the side question is answered, and asks for a tool, so its second
        // call is sent after the side exchange exists.
        try (var model = new HeldModel((held, exchange, request) -> {
            requests.add(request);
            if (lastContent(request).startsWith(SideQuestion.QUESTION_PREFIX)) {
                LlmReplyFixture.send(exchange, completion(side));
                return;
            }
            if (turnCalls.incrementAndGet() == 1) {
                held.awaitRelease();
                LlmReplyFixture.send(exchange, toolCall());
                return;
            }
            LlmReplyFixture.send(exchange, HeldModel.replyCompletion());
        })) {
            var chat = seed(model);
            var started = json(POST("/api/chat/turn", "application/json", turnBody(chat, "What comes next?")));
            assertEquals("started", started.get("status").getAsString());
            assertTrue(model.called.await(30, TimeUnit.SECONDS), "the turn never called the model");

            var answer = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK)));
            boolean busyMeanwhile = ConversationQueue.isBusy(chat.conversationId());
            model.release();
            awaitIdle(chat.conversationId());

            assertEquals(Commands.SIDE_ANSWER_LABEL + side, answer.get("content").getAsString());
            assertEquals(side, answer.getAsJsonObject("btw").get("answer").getAsString());
            assertTrue(busyMeanwhile, "the turn was still running when the side answer came back");
            var turnRequests = requests.stream()
                    .filter(r -> !lastContent(r).startsWith(SideQuestion.QUESTION_PREFIX)).toList();
            assertEquals(2, turnRequests.size());
            var first = wire(turnRequests.getFirst());
            var expected = new ArrayList<>(first);
            expected.addAll(List.of("assistant ", "tool " + NOOP_RESULT));
            assertEquals(expected, wire(turnRequests.get(1)));
            assertEquals("user What comes next?", first.get(first.size() - 2), "the clock follows it");
            assertEquals(List.of("user What comes next?", "assistant ", "tool " + NOOP_RESULT,
                    "assistant " + HeldModel.REPLY), transcript(chat.conversationId()));
        }
    }

    @Test
    void aBtwWhoseModelCallFailsAnswersTheFailedTurnTemplateInItsPartsAndNeverTheProvidersMessage() throws Exception {
        var detail = "upstream-request-" + UUID.randomUUID().toString().substring(0, 8);
        try (var model = new HeldModel((_, exchange, _) -> refuse(exchange, detail))) {
            var chat = seed(model);

            var answer = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK)));

            var template = LlmErrorTemplates.forFailure(new LlmErrorTemplates.Failure(
                    LlmErrorTemplates.Remedy.UNCLASSIFIED, model.provider, HeldModel.MODEL, null, null));
            var failure = new JsonObject();
            failure.addProperty("code", template.code());
            failure.addProperty("whatBroke", template.whatBroke());
            failure.addProperty("whatToCheck", template.whatToCheck());
            failure.addProperty("howToRetry", template.howToRetry());
            var expected = new JsonObject();
            expected.addProperty("status", "command");
            expected.addProperty("conversationId", chat.conversationId());
            expected.addProperty("content", ErrorRendering.RICH.render(template));
            expected.addProperty("saved", false);
            expected.add("btwFailure", failure);
            assertEquals(expected, answer);
            assertFalse(answer.toString().contains(detail), answer.toString());
            assertEquals(List.of(), SideThreads.of(chat.conversationId()));
            assertEquals(List.of(), transcript(chat.conversationId()));
        }
    }

    @Test
    void aBtwThatGoesUnansweredForAReasonOfItsOwnAnswersThatReasonWithNoFailureParts() {
        var seeded = Tx.run(() -> {
            var agent = services.AgentService.create("btw-route-agent-" + UUID.randomUUID().toString().substring(0, 8),
                    "no-such-provider-" + UUID.randomUUID().toString().substring(0, 8), HeldModel.MODEL);
            agent.enabled = true;
            agent.save();
            return new Seeded(agent.id, services.ConversationService.create(agent, "web", "admin").id);
        });
        conversations.add(seeded.conversationId());

        var answer = json(POST("/api/chat/turn", "application/json", turnBody(seeded, "/btw " + ASK)));

        var expected = new JsonObject();
        expected.addProperty("status", "command");
        expected.addProperty("conversationId", seeded.conversationId());
        expected.addProperty("content", SideQuestion.NO_PROVIDER);
        expected.addProperty("saved", false);
        assertEquals(expected, answer);
    }

    @Test
    void dismissingTheThreadClearsItOnEveryPageAndLeavesTheConversationAlone() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model);
            assertEquals("started", json(POST("/api/chat/turn", "application/json", turnBody(chat, "Hello")))
                    .get("status").getAsString());
            awaitIdle(chat.conversationId());
            POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK));
            POST("/api/chat/turn", "application/json", turnBody(chat, "/btw When does it run?"));
            var transcriptBefore = transcript(chat.conversationId());

            var heard = new CopyOnWriteArrayList<Object>();
            var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
                if (NotificationBus.BUS_CONVERSATION_BTW.equals(type)) heard.add(data.get("conversationId"));
            });
            String dismissed;
            try {
                var response = DELETE("/api/conversations/" + chat.conversationId() + "/btw");
                assertIsOk(response);
                dismissed = getContent(response);
            } finally {
                unsubscribe.run();
            }

            assertEquals("{\"limit\":20,\"exchanges\":[]}", dismissed);
            assertEquals("{\"limit\":20,\"exchanges\":[]}",
                    getContent(GET("/api/conversations/" + chat.conversationId() + "/btw")));
            assertEquals(List.of(chat.conversationId()), heard);
            assertEquals(List.of("user Hello", "assistant " + HeldModel.REPLY), transcriptBefore);
            assertEquals(transcriptBefore, transcript(chat.conversationId()));
        }
    }

    @Test
    void dismissingTheThreadOfAConversationThatIsNotThereAnswers404() {
        assertEquals(404, DELETE("/api/conversations/987654321/btw").status.intValue());
    }

    @Test
    void theThreadRouteListsTheExchangesOldestFirstWithTheLimit() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model);
            POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK));
            POST("/api/chat/turn", "application/json", turnBody(chat, "/btw When does it run?"));

            var thread = json(GET("/api/conversations/" + chat.conversationId() + "/btw"));

            var held = SideThreads.of(chat.conversationId());
            var exchanges = new JsonArray();
            exchanges.add(exchangeJson(held.get(0).id(), ASK, HeldModel.REPLY, held.get(0).askedAt().toString()));
            exchanges.add(exchangeJson(held.get(1).id(), "When does it run?", HeldModel.REPLY,
                    held.get(1).askedAt().toString()));
            var expected = new JsonObject();
            expected.addProperty("limit", 20);
            expected.add("exchanges", exchanges);
            assertEquals(expected, thread);
        }
    }

    @Test
    void theThreadRouteAnswersAnEmptyThreadWithTheConfiguredLimit() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model);
            assertIsOk(POST("/api/config", "application/json", "{\"key\":\"chat.btw.threadLimit\",\"value\":\"5\"}"));

            var thread = getContent(GET("/api/conversations/" + chat.conversationId() + "/btw"));

            assertEquals("{\"limit\":5,\"exchanges\":[]}", thread);
        }
    }

    @Test
    void settingsRefuseALimitOfZeroOrAboveFiftyAndKeepTheOneBefore() {
        assertIsOk(POST("/api/config", "application/json", "{\"key\":\"chat.btw.threadLimit\",\"value\":\"7\"}"));

        var above = POST("/api/config", "application/json", "{\"key\":\"chat.btw.threadLimit\",\"value\":\"51\"}");
        var zero = POST("/api/config", "application/json", "{\"key\":\"chat.btw.threadLimit\",\"value\":\"0\"}");

        assertEquals(403, above.status.intValue());
        assertEquals(403, zero.status.intValue());
        assertEquals("7", Tx.run(() -> ConfigService.get(SideThreads.LIMIT_KEY)));
    }

    @Test
    void theThreadRouteAnswers404ForAConversationThatIsNotThere() {
        assertEquals(404, GET("/api/conversations/987654321/btw").status.intValue());
    }

    @Test
    void aSideAnswersCostComesBackUnderItsConversationsAgentAndChannelAndOnlyThere() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model);
            var other = seed(model);
            POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK));
            POST("/api/chat/turn", "application/json", turnBody(other, "/btw " + ASK));

            var rows = json(GET("/api/metrics/cost?agentId=" + chat.agentId())).getAsJsonArray("rows");
            var theirs = json(GET("/api/metrics/cost?agentId=" + other.agentId())).getAsJsonArray("rows");
            var onWeb = json(GET("/api/metrics/cost?agentId=" + chat.agentId() + "&channelType=web"))
                    .getAsJsonArray("rows");
            var onTelegram = json(GET("/api/metrics/cost?agentId=" + chat.agentId() + "&channelType=telegram"))
                    .getAsJsonArray("rows");
            var onTasks = json(GET("/api/metrics/cost?agentId=" + chat.agentId() + "&channelType=task"))
                    .getAsJsonArray("rows");

            assertEquals(1, rows.size());
            var row = rows.get(0).getAsJsonObject();
            assertEquals(chat.agentId(), row.get("agentId").getAsLong());
            assertEquals("web", row.get("channelType").getAsString());
            assertEquals(model.provider, row.get("modelProvider").getAsString());
            var usage = JsonParser.parseString(row.get("usageJson").getAsString()).getAsJsonObject();
            assertEquals(120, usage.get("prompt").getAsInt());
            assertEquals(4, usage.get("completion").getAsInt());
            assertEquals(HeldModel.MODEL, usage.get("modelId").getAsString());
            assertEquals(rows, onWeb);
            assertEquals(new JsonArray(), onTelegram);
            assertEquals(new JsonArray(), onTasks);
            assertEquals(1, theirs.size(), "the other agent's side answer is its own: " + theirs);
            assertEquals(other.agentId(), theirs.get(0).getAsJsonObject().get("agentId").getAsLong());
        }
    }

    @Test
    void aSideAnswerOlderThanTheCostWindowIsLeftOutOfTheCostRows() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model);
            var old = "{\"prompt\":300,\"completion\":9,\"total\":309}";
            var fresh = "{\"prompt\":120,\"completion\":4,\"total\":124}";
            AppClock.callWith(Clock.offset(Clock.systemUTC(), Duration.ofDays(-40)),
                    () -> saveSideAnswerUsage(chat.conversationId(), old));
            saveSideAnswerUsage(chat.conversationId(), fresh);
            var dayAhead = AppClock.now().plus(Duration.ofDays(1));

            var inWindow = json(GET("/api/metrics/cost?agentId=" + chat.agentId())).getAsJsonArray("rows");
            var sinceAhead = json(GET("/api/metrics/cost?agentId=" + chat.agentId() + "&since=" + dayAhead))
                    .getAsJsonArray("rows");

            assertEquals(List.of(fresh), usageJsons(inWindow), "the default window is the last 30 days");
            assertEquals(List.of(), usageJsons(sinceAhead));
        }
    }

    @Test
    void eachConversationsUsageRouteListsItsOwnSideAnswersAndNoneOfAnotherConversationOfTheAgent() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model);
            var second = Tx.run(() -> new Seeded(chat.agentId(),
                    services.ConversationService.create(Agent.findById(chat.agentId()), "web", "admin").id));
            conversations.add(second.conversationId());
            POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK));
            POST("/api/chat/turn", "application/json", turnBody(second, "/btw When does it run?"));

            var firstUsage = jsonArray(GET("/api/conversations/" + chat.conversationId() + "/btw/usage"));
            var secondUsage = jsonArray(GET("/api/conversations/" + second.conversationId() + "/btw/usage"));

            assertEquals(List.of(1, 1), List.of(firstUsage.size(), secondUsage.size()));
            assertEquals(List.of(savedSideAnswerUsage(chat.conversationId()),
                    savedSideAnswerUsage(second.conversationId())), List.of(firstUsage, secondUsage));
        }
    }

    @Test
    void theUsageRouteListsEachSideAnswersTokensOldestFirstAndTheRepliesRouteOnlyTheReplies() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model);
            assertEquals("started", json(POST("/api/chat/turn", "application/json", turnBody(chat, "Hello")))
                    .get("status").getAsString());
            awaitIdle(chat.conversationId());
            POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK));
            POST("/api/chat/turn", "application/json", turnBody(chat, "/btw When does it run?"));

            var sideAnswers = jsonArray(GET("/api/conversations/" + chat.conversationId() + "/btw/usage"));
            var replies = jsonArray(GET("/api/conversations/" + chat.conversationId() + "/usage"));

            assertEquals(savedSideAnswerUsage(chat.conversationId()), sideAnswers);
            assertEquals(2, sideAnswers.size());
            assertTrue(sideAnswers.get(0).getAsJsonObject().get("id").getAsLong()
                    < sideAnswers.get(1).getAsJsonObject().get("id").getAsLong(), "oldest first: " + sideAnswers);
            for (var row : sideAnswers) {
                var usage = row.getAsJsonObject().getAsJsonObject("usage");
                assertEquals(120, usage.get("prompt").getAsInt());
                assertEquals(4, usage.get("completion").getAsInt());
                assertEquals(model.provider, usage.get("modelProvider").getAsString());
                assertEquals(HeldModel.MODEL, usage.get("modelId").getAsString());
            }
            assertEquals(savedReplyUsage(chat.conversationId()), replies);
            assertEquals(1, replies.size(), "the reply's alone: " + replies);
        }
    }

    @Test
    void dismissingTheSideAnswersLeavesTheTokensTheyCostInTheUsageRoute() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model);
            POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK));

            assertIsOk(DELETE("/api/conversations/" + chat.conversationId() + "/btw"));

            var sideAnswers = jsonArray(GET("/api/conversations/" + chat.conversationId() + "/btw/usage"));
            assertEquals(1, sideAnswers.size());
            assertEquals(savedSideAnswerUsage(chat.conversationId()), sideAnswers);
        }
    }

    @Test
    void theUsageRouteAnswersAnEmptyListForAConversationWithNoSideAnswer() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model);

            assertEquals("[]", getContent(GET("/api/conversations/" + chat.conversationId() + "/btw/usage")));
        }
    }

    @Test
    void aSideAnswerTheFallbackGaveComesBackPricedOnTheFallbacksModel() throws Exception {
        try (var model = HeldModel.priced(1.0, 2.0, (_, exchange, _) -> refuse(exchange, "overloaded"));
             var fallback = HeldModel.priced(3.0, 6.0,
                     (_, exchange, _) -> LlmReplyFixture.send(exchange, HeldModel.replyCompletion()))) {
            var chat = seed(model);
            Tx.run(() -> {
                Agent agent = Agent.findById(chat.agentId());
                agent.fallbackProvider = fallback.provider;
                agent.fallbackModelId = HeldModel.OTHER_MODEL;
                agent.save();
            });

            var answer = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK)));

            assertEquals(HeldModel.REPLY, answer.getAsJsonObject("btw").get("answer").getAsString());
            var sideAnswers = jsonArray(GET("/api/conversations/" + chat.conversationId() + "/btw/usage"));
            assertEquals(1, sideAnswers.size());
            var usage = sideAnswers.get(0).getAsJsonObject().getAsJsonObject("usage");
            assertEquals(fallback.provider, usage.get("modelProvider").getAsString());
            assertEquals(HeldModel.OTHER_MODEL, usage.get("modelId").getAsString());
            assertEquals(3.0, usage.get("promptPrice").getAsDouble(), 0.0);
            assertEquals(6.0, usage.get("completionPrice").getAsDouble(), 0.0);
        }
    }

    @Test
    void theUsageRouteAnswers404ForAConversationThatIsNotThere() {
        assertEquals(404, GET("/api/conversations/987654321/btw/usage").status.intValue());
    }

    // --- helpers ---

    private record Seeded(long agentId, long conversationId) {}

    private Seeded seed(HeldModel model) {
        var seeded = Tx.run(() -> {
            var agent = services.AgentService.create("btw-route-agent-" + UUID.randomUUID().toString().substring(0, 8),
                    model.provider, HeldModel.MODEL);
            agent.enabled = true;
            agent.save();
            var conversation = services.ConversationService.create(agent, "web", "admin");
            return new Seeded(agent.id, conversation.id);
        });
        conversations.add(seeded.conversationId());
        return seeded;
    }

    /** Refuses the call as a provider does, with {@code detail} in the error body only the event log may show. */
    private static void refuse(HttpExchange exchange, String detail) throws IOException {
        var body = ("{\"error\":{\"message\":\"model overloaded, request " + detail
                + "\",\"type\":\"invalid_request\"}}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(400, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static String turnBody(Seeded chat, String message) {
        return "{\"agentId\": %d, \"conversationId\": %d, \"message\": %s}"
                .formatted(chat.agentId(), chat.conversationId(), new com.google.gson.Gson().toJson(message));
    }

    private static JsonObject exchangeJson(long id, String question, String answer, String askedAt) {
        var exchange = new JsonObject();
        exchange.addProperty("id", id);
        exchange.addProperty("question", question);
        exchange.addProperty("answer", answer);
        exchange.addProperty("askedAt", askedAt);
        exchange.add("sideId", com.google.gson.JsonNull.INSTANCE);
        return exchange;
    }

    private JsonArray jsonArray(play.mvc.Http.Response response) {
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonArray();
    }

    /** Each side answer's saved usage as the route should list it: its row's id and its usage, oldest first. */
    private static JsonArray savedSideAnswerUsage(long conversationId) {
        return Tx.run(() -> {
            List<SideAnswerUsage> rows = SideAnswerUsage.find("conversation.id = ?1 ORDER BY id", conversationId)
                    .fetch();
            var out = new JsonArray();
            rows.forEach(u -> out.add(usageRow(u.id, u.usageJson)));
            return out;
        });
    }

    private static Void saveSideAnswerUsage(long conversationId, String usageJson) {
        return Tx.run(() -> {
            var usage = new SideAnswerUsage();
            usage.conversation = models.Conversation.findById(conversationId);
            usage.usageJson = usageJson;
            usage.save();
            return null;
        });
    }

    private static List<String> usageJsons(JsonArray costRows) {
        var out = new ArrayList<String>();
        costRows.forEach(r -> out.add(r.getAsJsonObject().get("usageJson").getAsString()));
        return out;
    }

    private static JsonArray savedReplyUsage(long conversationId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 AND usageJson IS NOT NULL ORDER BY id",
                    conversationId).fetch();
            var out = new JsonArray();
            rows.forEach(m -> out.add(usageRow(m.id, m.usageJson)));
            return out;
        });
    }

    private static JsonObject usageRow(long id, String usageJson) {
        var row = new JsonObject();
        row.addProperty("id", id);
        row.add("usage", JsonParser.parseString(usageJson));
        return row;
    }

    private JsonObject json(play.mvc.Http.Response response) {
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private static String lastContent(JsonObject request) {
        var messages = request.getAsJsonArray("messages");
        var content = messages.get(messages.size() - 1).getAsJsonObject().get("content");
        return content != null && content.isJsonPrimitive() ? content.getAsString() : "";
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

    private static String toolCall() {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_1","type":"function","function":{"name":"%s","arguments":"{}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":120,"completion_tokens":5,"total_tokens":125}}""".formatted(NOOP);
    }

    private static ToolRegistry.Tool noop() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return NOOP; }
            @Override public String description() { return "Does nothing, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                return NOOP_RESULT;
            }
        };
    }

    /** Each message the request carried, as its role and text. */
    private static List<String> wire(JsonObject request) {
        var out = new ArrayList<String>();
        for (var element : request.getAsJsonArray("messages")) {
            var message = element.getAsJsonObject();
            var content = message.get("content");
            out.add(message.get("role").getAsString() + " "
                    + (content == null || content.isJsonNull() ? "" : content.isJsonPrimitive()
                    ? content.getAsString() : content.toString()));
        }
        return out;
    }

    private static void awaitIdle(long conversationId) throws InterruptedException {
        for (int i = 0; i < 200 && ConversationQueue.isBusy(conversationId); i++) Thread.sleep(50);
        assertFalse(ConversationQueue.isBusy(conversationId), "the turn never ended");
    }

    private static List<String> transcript(long conversationId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            return rows.stream().map(m -> m.role + " " + (m.content == null ? "" : m.content)).toList();
        });
    }
}
