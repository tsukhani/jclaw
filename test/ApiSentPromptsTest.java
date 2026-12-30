import channels.QuotedReply;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.ConversationQueue.SteerForm;
import services.ConversationService;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/**
 * {@code GET /api/conversations/{id}/prompts} (JF-1740): the messages the operator sent in a conversation, whole and the
 * newest first, which the chat's message box brings back.
 */
class ApiSentPromptsTest extends FunctionalTest {

    private static final Instant BASE = Instant.parse("2026-12-04T01:02:03Z");

    private final List<Long> queues = new ArrayList<>();

    @BeforeEach
    void login() {
        AuthFixture.seedAdminPassword("changeme");
        clearCookies();
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}"));
    }

    @AfterEach
    void forgetTheQueues() {
        queues.forEach(ConversationQueue::forgetForTest);
        clearCookies();
    }

    @Test
    void theOperatorsMessagesComeWholeAndTheNewestFirst() {
        var paste = "Why does **this** fail?\n\n```\n" + "x".repeat(20_000) + "\n```";
        var conversation = seed("web",
                user(paste),
                row(MessageRole.ASSISTANT, "It moved."),
                row(MessageRole.TOOL, "{\"status\":404}"),
                user(QuotedReply.webBlock("assistant", "It moved.") + "\n\nThen rotate the token"));

        assertEquals(List.of(sent("Then rotate the token", 3), sent(paste, 0)), prompts(conversation));
    }

    @Test
    void rowsTheOperatorDidNotWriteAndThoseWithFilesAloneAreLeftOut() {
        var conversation = seed("web",
                user("Check the configs"),
                m -> {
                    user("An agent's message to this conversation").accept(m);
                    m.messageKind = "subagent_send";
                },
                m -> {
                    user("An inline child's own prompt").accept(m);
                    m.subagentRunId = 77L;
                },
                m -> {
                    user("From side conversation: the ferries stop in October.").accept(m);
                    m.messageKind = "side_answer";
                    m.metadata = "{\"sideId\":5,\"title\":\"Ferries\",\"text\":\"The ferries stop in October.\"}";
                },
                m -> {
                    user("From side conversation: the ferries stop in October.").accept(m);
                    m.messageKind = SteerForm.REDIRECT.messageKind;
                    m.metadata = "{\"sideId\":5,\"title\":\"Ferries\",\"text\":\"The ferries stop in October.\"}";
                },
                user(""),
                user(" \n "));

        assertEquals(List.of(sent("Check the configs", 0)), prompts(conversation));
    }

    @Test
    void aSteeredMessageComesInTheOperatorsWordsAtTheTimeItWasSent() {
        var conversation = seed("web", user("Check the configs"), m -> {
            user(SteerForm.ASK.content("Is staging among them?")).accept(m);
            m.messageKind = SteerForm.ASK.messageKind;
            m.metadata = "{\"text\":\"Is staging among them?\"}";
            m.receivedAt = BASE.minusSeconds(40);
        });

        assertEquals(List.of(sent("Is staging among them?", -40), sent("Check the configs", 0)), prompts(conversation));
    }

    @Test
    void onlyTheNewestHundredAreListed() {
        var conversation = seed("web", numbered(100));
        assertEquals(IntStream.range(0, 100).mapToObj(i -> sent("Message " + (99 - i), 99 - i)).toList(),
                prompts(conversation));

        var longer = seed("web", numbered(101));
        var listed = prompts(longer);
        assertEquals(100, listed.size());
        assertEquals(sent("Message 100", 100), listed.getFirst());
        assertEquals(sent("Message 1", 1), listed.getLast());
    }

    @Test
    void theOperatorsWaitingMessagesComeAheadOfTheSavedOnesAndCountTowardTheHundred() {
        var conversation = seed("web", numbered(100));
        occupy(conversation, "web");
        waits(conversation, new QueuedMessage("First in line", "web", "admin", conversation.agent));
        waits(conversation, new QueuedMessage("Last in line", "web", "admin", conversation.agent));
        waits(conversation, new QueuedMessage("The ferries stop in October.", "web", "admin", conversation.agent, false,
                List.of(), null, true, null, null, null, new Message.Kind("side_answer", "{\"sideId\":5}")));

        var listed = prompts(conversation).stream().map(p -> p.get("text").getAsString()).toList();

        assertEquals(100, listed.size());
        assertEquals(List.of("Last in line", "First in line", "Message 99"), listed.subList(0, 3));
        assertEquals("Message 2", listed.getLast());
    }

    @Test
    void aMessageAChannelsSenderHasWaitingIsNotTheOperators() {
        var conversation = seed("telegram", user("Good morning"));
        occupy(conversation, "telegram");
        waits(conversation, new QueuedMessage("A sender's message", "telegram", "peer", conversation.agent));

        assertEquals(List.of(sent("Good morning", 0)), prompts(conversation));
    }

    @Test
    void aConversationWithNoMessagesHasNoneToBringBack() {
        assertEquals(List.of(), prompts(seed("web")));
    }

    @Test
    void theAnswerIsKeptOutOfTheBrowsersCache() {
        var response = GET("/api/conversations/" + seed("web", user("Hello")).id + "/prompts");
        assertEquals("no-store", response.getHeader("Cache-Control"));
    }

    @Test
    void aMissingConversationIsNotFound() {
        assertIsNotFound(GET("/api/conversations/999999999/prompts"));
    }

    @Test
    void anAgentIsRefused() {
        var conversation = seed("web", user("Only the operator reads this"));
        clearCookies();
        var request = newRequest();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
        request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(conversation.agent.id)));

        assertStatus(403, GET(request, "/api/conversations/" + conversation.id + "/prompts"));
    }

    private static Consumer<Message> user(String content) {
        return row(MessageRole.USER, content);
    }

    private static Consumer<Message> row(MessageRole role, String content) {
        return m -> {
            m.role = role.value;
            m.content = content;
        };
    }

    @SuppressWarnings("unchecked")
    private static Consumer<Message>[] numbered(int n) {
        return IntStream.range(0, n).mapToObj(i -> user("Message " + i)).toArray(Consumer[]::new);
    }

    /** One row per shape, each saved a second after the last, so its createdAt is {@code BASE} plus its index. */
    @SafeVarargs
    private static Conversation seed(String channel, Consumer<Message>... shapes) {
        return Tx.run(() -> {
            Agent agent = AgentService.create("jf1740-" + UUID.randomUUID().toString().substring(0, 12), "openrouter",
                    "gpt-4.1");
            var conversation = ConversationService.create(agent, channel, "jf1740");
            IntStream.range(0, shapes.length).forEach(i -> {
                var m = new Message();
                m.conversation = conversation;
                shapes[i].accept(m);
                AppClock.runWith(Clock.fixed(BASE.plusSeconds(i), ZoneOffset.UTC), m::save);
            });
            return conversation;
        });
    }

    /** A turn the test holds, so what is sent next waits. */
    private void occupy(Conversation conversation, String channel) {
        queues.add(conversation.id);
        assertTrue(ConversationQueue.tryAcquireOwnership(conversation.id,
                new QueuedMessage("Running", channel, "admin", conversation.agent), new AtomicBoolean()) >= 0);
    }

    private static void waits(Conversation conversation, QueuedMessage message) {
        assertFalse(ConversationQueue.tryAcquire(conversation.id, message));
    }

    private static JsonObject sent(String text, int second) {
        var o = new JsonObject();
        o.addProperty("text", text);
        o.addProperty("sentAt", BASE.plusSeconds(second).toString());
        return o;
    }

    private static List<JsonObject> prompts(Conversation conversation) {
        var response = GET("/api/conversations/" + conversation.id + "/prompts");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonArray().asList().stream()
                .map(e -> e.getAsJsonObject()).toList();
    }
}
