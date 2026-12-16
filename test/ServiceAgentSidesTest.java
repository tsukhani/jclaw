import agents.SideConversations;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Conversation;
import models.InterruptedRequest;
import models.Message;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationService;
import services.SideThreads;
import services.Tx;
import slash.Commands;
import utils.AppClock;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * JF-1168: a service agent has no owner, so it takes no {@code /btw} side question and no {@code /side} side
 * conversation, in any channel, and the side threads and side conversations it already has stay readable but take
 * nothing new: no message, no Continue, Include or reorder. Deleting them stays the operator's, as for any
 * conversation. Only the agent's own type counts, so a subagent of a service agent keeps both.
 */
class ServiceAgentSidesTest extends FunctionalTest {

    private static final String ASK = "What does step two do?";
    private static final String PROMPT = "Which bindings use tokens older than 90 days?";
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
        conversations.forEach(ConversationQueue::forgetForTest);
    }

    @Test
    void aBtwOrASideOnAServiceAgentsConversationSaysWhyAndCallsNoModel() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model.provider, true);

            var btw = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK)));
            var bareBtw = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/btw")));
            var side = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var bareSide = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side")));

            var refused = commandAnswer(chat.conversationId(), SideConversations.SERVICE_AGENT);
            assertEquals(List.of(refused, refused, refused, refused), List.of(btw, bareBtw, side, bareSide));
            assertEquals(0, model.calls.get(), "no model was called");
            assertEquals(List.of(), SideThreads.of(chat.conversationId()));
            assertEquals(List.of(), sideIds(chat.conversationId()));
            assertEquals(List.of(), transcript(chat.conversationId()));
        }
    }

    @Test
    void switchingAnAgentToServiceRefusesItsNextBtwAndSwitchingItBackAnswersItAgain() throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model.provider, false);

            var personal = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK)));
            assertIsOk(PUT("/api/agents/" + chat.agentId(), "application/json", "{\"serviceAgent\": true}"));
            var service = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK)));
            assertIsOk(PUT("/api/agents/" + chat.agentId(), "application/json", "{\"serviceAgent\": false}"));
            var personalAgain = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/btw " + ASK)));

            assertEquals(List.of(Commands.SIDE_ANSWER_LABEL + HeldModel.REPLY, SideConversations.SERVICE_AGENT,
                            Commands.SIDE_ANSWER_LABEL + HeldModel.REPLY),
                    List.of(content(personal), content(service), content(personalAgain)));
            assertEquals(2, model.calls.get(), "the two personal side questions, and nothing for the service one");
            assertEquals(2, SideThreads.of(chat.conversationId()).size());
        }
    }

    @Test
    void aChannelOwnersBtwAndSideOnAServiceAgentSayWhyAndAGuestIsRefusedAsBefore() {
        var telegram = Tx.run(() -> {
            var agent = AgentService.create("svc-channel-" + suffix(), "no-such-provider", "no-model");
            agent.serviceAgent = true;
            agent.save();
            return ConversationService.create(agent, "telegram", "4242");
        });
        conversations.add(telegram.id);
        var answers = new ArrayList<String>();
        for (var command : List.of(Commands.Command.BTW, Commands.Command.SIDE)) {
            for (boolean owner : List.of(true, false)) {
                var result = Tx.run(() -> {
                    Conversation current = ConversationService.findById(telegram.id);
                    return Commands.execute(command, current.agent, "telegram", "4242", current,
                            command == Commands.Command.BTW ? ASK : PROMPT, owner);
                });
                answers.add(command + (owner ? " owner: " : " guest: ") + result.responseText() + " saved="
                        + result.saved());
            }
        }

        assertEquals(List.of(
                "BTW owner: " + SideConversations.SERVICE_AGENT + " saved=false",
                "BTW guest: Only the operator can use this command. saved=false",
                "SIDE owner: " + SideConversations.SERVICE_AGENT + " saved=false",
                "SIDE guest: Only the operator can use this command. saved=false"), answers);
        assertEquals(List.of(), SideThreads.of(telegram.id));
        assertEquals(List.of(), transcript(telegram.id));
    }

    @Test
    void aSubagentOfAServiceAgentIsNotOneItselfSoItsBtwIsAnswered() throws Exception {
        try (var model = HeldModel.answering()) {
            var child = Tx.run(() -> {
                var parent = AgentService.create("svc-parent-" + suffix(), model.provider, HeldModel.MODEL);
                parent.serviceAgent = true;
                parent.save();
                var agent = AgentService.create("svc-child-" + suffix(), model.provider, HeldModel.MODEL);
                agent.enabled = true;
                agent.parentAgent = parent;
                agent.save();
                return new Seeded(agent.id, ConversationService.create(agent, "web", "admin").id);
            });
            conversations.add(child.conversationId());

            var answer = json(POST("/api/chat/turn", "application/json", turnBody(child, "/btw " + ASK)));

            assertEquals(Commands.SIDE_ANSWER_LABEL + HeldModel.REPLY, content(answer));
            assertEquals(1, model.calls.get());
        }
    }

    @Test
    void aServiceAgentsSideThreadStaysReadableAndDismissableButIsNotContinued() {
        var chat = seed("no-such-provider", true);
        var exchange = SideThreads.add(SideThreads.asking(chat.conversationId()), ASK, "It moves the data.",
                AppClock.now());
        assertNotNull(exchange);
        var path = "/api/conversations/" + chat.conversationId() + "/btw";

        var thread = json(GET(path));
        var continued = POST(path + "/" + exchange.id() + "/side", "application/json", "{}");
        var held = SideThreads.of(chat.conversationId());
        var dismissed = DELETE(path);

        var listed = new ArrayList<String>();
        thread.getAsJsonArray("exchanges").forEach(x -> listed.add(x.getAsJsonObject().get("question").getAsString()));
        assertEquals(List.of(ASK), listed, "the thread is read as before");
        assertRefused(continued);
        assertEquals(List.of(exchange), held, "the exchange was not marked continued");
        assertEquals(List.of(), sideIds(chat.conversationId()), "no side conversation was started");
        assertIsOk(dismissed);
        assertEquals(List.of(), SideThreads.of(chat.conversationId()), "dismissing stays the operator's");
    }

    @Test
    void aServiceAgentsSideListStaysReadableButIncludeIncludeAgainAndReorderAreRefused() {
        var chat = seed("no-such-provider", true);
        var parent = Tx.run(() -> ConversationService.findById(chat.conversationId()));
        long first = seedSide(parent, "First side", "user Look at the hooks.", "assistant They run in order.");
        long second = seedSide(parent, "Second side", "user Look at the logs.", "assistant They rotate daily.");
        long included = Tx.run(() -> ConversationService.appendUserMessage(Conversation.findById(parent.id),
                "From side conversation \u201cFirst side\u201d:\n\nThey run in order.", null, null,
                new Message.Kind(SideConversations.MESSAGE_KIND_INCLUDED, "{\"sideId\":" + first
                        + ",\"title\":\"First side\"}")).id);
        var sides = "/api/conversations/" + parent.id + "/sides";
        var before = jsonArray(GET(sides));
        var transcriptBefore = transcript(parent.id);

        var include = POST(sides + "/" + second + "/include", "application/json", "{}");
        var includeAgain = POST("/api/conversations/" + parent.id + "/messages/" + included + "/requeue",
                "application/json", "{}");
        var move = POST(sides + "/" + second + "/move", "application/json",
                "{\"to\": 0, \"order\": [" + first + ", " + second + "]}");

        assertRefused(include);
        assertRefused(includeAgain);
        assertRefused(move);
        assertEquals(List.of(second, first), ids(before), "the list is read as before, newest first");
        assertEquals(before, jsonArray(GET(sides)), "nothing in the list changed");
        assertEquals(transcriptBefore, transcript(parent.id), "nothing was queued or taken out");
        assertFalse(ConversationQueue.isBusy(parent.id), "no turn started");
    }

    @Test
    void aMessageIntoAServiceAgentsSideConversationIsRefusedOnEveryChatRouteWhileItsOwnConversationsStillRun()
            throws Exception {
        try (var model = HeldModel.answering()) {
            var chat = seed(model.provider, true);
            var parent = Tx.run(() -> ConversationService.findById(chat.conversationId()));
            long side = seedSide(parent, "A side", "user Look at the hooks.", "assistant They run in order.");
            var intoSide = new Seeded(chat.agentId(), side);
            var sideBefore = transcript(side);

            var turn = POST("/api/chat/turn", "application/json", turnBody(intoSide, "Go on."));
            var send = POST("/api/chat/send", "application/json", turnBody(intoSide, "Go on."));
            var stream = POST("/api/chat/stream", "application/json", turnBody(intoSide, "Go on."));
            var ownConversation = json(POST("/api/chat/send", "application/json", turnBody(chat, "Go on.")));

            assertRefused(turn);
            assertRefused(send);
            assertRefused(stream);
            assertEquals(sideBefore, transcript(side), "nothing was saved in the side conversation");
            assertEquals(HeldModel.REPLY, ownConversation.get("response").getAsString(),
                    "a service agent's own conversation runs as before");
            assertEquals(1, model.calls.get(), "only the own conversation's turn called the model");
        }
    }

    @Test
    void queueAgainInAServiceAgentsSideConversationIsRefusedAndKeepsItListed() {
        var chat = seed("no-such-provider", true);
        var parent = Tx.run(() -> ConversationService.findById(chat.conversationId()));
        long sideId = seedSide(parent, "A side");
        var side = Tx.run(() -> ConversationService.findById(sideId));
        assertTrue(ConversationQueue.tryAcquireOwnership(side.id,
                new ConversationQueue.QueuedMessage("Go on.", "web", "admin", side.agent), new AtomicBoolean()) >= 0);
        ConversationQueue.stopOperatorTurn(side.id, "web", true);
        long entry = interruptedIds(side.id).getFirst();

        var requeued = POST("/api/conversations/" + side.id + "/queue/interrupted/" + entry + "/requeue",
                "application/json", "{}");

        assertRefused(requeued);
        assertEquals(List.of(entry), interruptedIds(side.id));
        assertFalse(ConversationQueue.isBusy(side.id), "nothing was queued");
    }

    // --- helpers ---

    private record Seeded(long agentId, long conversationId) {}

    private Seeded seed(String provider, boolean serviceAgent) {
        var seeded = Tx.run(() -> {
            var agent = AgentService.create("svc-sides-" + suffix(), provider, HeldModel.MODEL);
            agent.enabled = true;
            agent.serviceAgent = serviceAgent;
            agent.save();
            return new Seeded(agent.id, ConversationService.create(agent, "web", "admin").id);
        });
        conversations.add(seeded.conversationId());
        return seeded;
    }

    /** A side of {@code parent} holding {@code rows} as "role text". */
    private long seedSide(Conversation parent, String title, String... rows) {
        long id = Tx.run(() -> {
            Conversation owner = Conversation.findById(parent.id);
            var side = ConversationService.create(owner.agent, "web", "admin");
            side.sideOfId = parent.id;
            side.preview = title;
            side.save();
            for (var row : rows) {
                var cut = row.indexOf(' ');
                if (row.startsWith("user ")) ConversationService.appendUserMessage(side, row.substring(cut + 1));
                else ConversationService.appendAssistantMessage(side, row.substring(cut + 1), null);
            }
            return side.id;
        });
        conversations.add(id);
        return id;
    }

    private static void assertRefused(Http.Response response) {
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(List.of("409", "sides_read_only", SideConversations.SERVICE_AGENT),
                List.of(String.valueOf(response.status), body.get("code").getAsString(),
                        body.get("message").getAsString()));
        var template = body.getAsJsonObject("template");
        assertEquals(List.of(
                        "Nothing was changed: a service agent's side questions and side conversations are read-only.",
                        "A service agent has no owner to ask them, so it takes no new ones, and those it has can be "
                                + "read but not changed.",
                        "true"),
                List.of(template.get("whatBroke").getAsString(), template.get("whatToCheck").getAsString(),
                        String.valueOf(template.get("howToRetry").isJsonNull())),
                "a refusal that nothing can lift offers no retry");
    }

    private static List<String> transcript(long conversationId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            var out = new ArrayList<String>();
            rows.forEach(m -> out.add(m.role + " " + m.content));
            return out;
        });
    }

    private static List<Long> interruptedIds(long conversationId) {
        return Tx.run(() -> {
            List<InterruptedRequest> rows = InterruptedRequest.find("conversation.id = ?1 ORDER BY id", conversationId)
                    .fetch();
            return rows.stream().map(r -> r.id).toList();
        });
    }

    private static List<Long> sideIds(long parentId) {
        return Tx.run(() -> {
            List<Conversation> sides = Conversation.find("sideOfId = ?1 ORDER BY id", parentId).fetch();
            return sides.stream().map(c -> c.id).toList();
        });
    }

    private static List<Long> ids(JsonArray rows) {
        var out = new ArrayList<Long>();
        rows.forEach(r -> out.add(r.getAsJsonObject().get("id").getAsLong()));
        return out;
    }

    private static String turnBody(Seeded chat, String message) {
        return "{\"agentId\": %d, \"conversationId\": %d, \"message\": %s}"
                .formatted(chat.agentId(), chat.conversationId(), new Gson().toJson(message));
    }

    private static JsonObject commandAnswer(long conversationId, String content) {
        var answer = new JsonObject();
        answer.addProperty("status", "command");
        answer.addProperty("conversationId", conversationId);
        answer.addProperty("content", content);
        answer.addProperty("saved", false);
        return answer;
    }

    private static String content(JsonObject answer) {
        return answer.get("content").getAsString();
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static JsonObject json(Http.Response response) {
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private static JsonArray jsonArray(Http.Response response) {
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonArray();
    }
}
