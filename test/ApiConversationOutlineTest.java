import channels.QuotedReply;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.TimezoneResolver;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * {@code GET /api/conversations/{id}/outline} (JF-232): the operator's prompts of a conversation, each with its row among
 * all its rows, its time and its first line, for the chat's outline. Every row hangs off an agent this class names with
 * a fresh token, so an earlier class's rows never reach an assertion.
 */
class ApiConversationOutlineTest extends FunctionalTest {

    private static final Instant BASE = Instant.parse("2026-12-04T01:02:03Z");

    @BeforeEach
    void seedPassword() {
        AuthFixture.seedAdminPassword("changeme");
        clearCookies();
    }

    @AfterEach
    void dropCookieJar() {
        clearCookies();
    }

    @Test
    void outlineListsTheOperatorsOwnPromptsWithTheirRowsLinesAndFiles() {
        var quote = QuotedReply.webBlock("assistant", "The webhook answers 404 since 1:58 am.");
        var seeded = seed(
                user("Why does the **Telegram** webhook 404?\nIt started after the renewal."),
                m -> m.role = MessageRole.ASSISTANT.value,
                m -> {
                    m.role = MessageRole.TOOL.value;
                    m.content = "{\"status\":404}";
                },
                user(quote + "\n\nThen rotate the token"),
                m -> {
                    user("An agent's message to this conversation").accept(m);
                    m.messageKind = "subagent_send";
                },
                m -> {
                    user("An inline child's own prompt").accept(m);
                    m.subagentRunId = 77L;
                },
                user(""),
                user("   \n  "),
                m -> {
                    m.role = MessageRole.SYSTEM.value;
                    m.messageKind = "subagent_announce";
                    m.content = "child finished";
                });
        Tx.run(() -> {
            Message filesOnly = Message.findById(seeded.messageIds().get(6));
            attach(filesOnly, "incident-timeline.png");
            attach(filesOnly, "guest-faq-notes.md");
        });

        var outline = outline(seeded.conversationId());

        assertEquals(9, outline.get("rows").getAsInt());
        assertEquals(Tx.run(() -> TimezoneResolver.appZone().getId()), outline.get("timezone").getAsString());
        var ids = seeded.messageIds();
        assertEquals(List.of(
                prompt(ids.get(0), 1, 0, "Why does the Telegram webhook 404?",
                        "Why does the Telegram webhook 404?\nIt started after the renewal.", List.of()),
                prompt(ids.get(3), 4, 3, "Then rotate the token", "Then rotate the token", List.of()),
                prompt(ids.get(6), 7, 6, "", "", List.of("incident-timeline.png", "guest-faq-notes.md"))),
                objects(outline.getAsJsonArray("prompts")));
    }

    @Test
    void outlineNamesTheZoneSetInSettings() {
        var before = Tx.run(() -> ConfigService.get(TimezoneResolver.APP_CONFIG_KEY));
        // Neither UTC nor +08, the zones the suite runs in, so the JVM's own zone cannot answer for it.
        ConfigService.set(TimezoneResolver.APP_CONFIG_KEY, "Pacific/Chatham");
        try {
            var seeded = seed(user("What time is it there?"));

            assertEquals("Pacific/Chatham", outline(seeded.conversationId()).get("timezone").getAsString());
        } finally {
            if (before == null) ConfigService.delete(TimezoneResolver.APP_CONFIG_KEY);
            else ConfigService.set(TimezoneResolver.APP_CONFIG_KEY, before);
        }
    }

    @Test
    void aQueuedPromptCarriesWhenItArrivedBesideWhenItRan() {
        var arrived = BASE.minusSeconds(95);
        var seeded = seed(user("Sent at once"), m -> {
            user("Waited behind the running reply").accept(m);
            m.receivedAt = arrived;
        });

        var prompts = objects(outline(seeded.conversationId()).getAsJsonArray("prompts"));

        var expected = prompt(seeded.messageIds().get(1), 2, 1, "Waited behind the running reply",
                "Waited behind the running reply", List.of());
        expected.addProperty("receivedAt", arrived.toString());
        assertEquals(List.of(prompt(seeded.messageIds().getFirst(), 1, 0, "Sent at once", "Sent at once", List.of()),
                expected), prompts);
    }

    @Test
    void aPromptIsReadUpToItsFirst8000CharactersAndCutWhereTheReadEnds() {
        // Blank lines collapse in the preview, so what lies past the read shows only by its absence.
        var atTheRead = "x" + "\n".repeat(7_999);
        var pastTheRead = atTheRead + "y";
        var seeded = seed(user(atTheRead), user(pastTheRead));

        var prompts = objects(outline(seeded.conversationId()).getAsJsonArray("prompts"));

        var ids = seeded.messageIds();
        assertEquals(List.of(prompt(ids.get(0), 1, 0, "x", "x", List.of()), prompt(ids.get(1), 2, 1, "x", "x…", List.of())),
                prompts);
    }

    @Test
    void aQuotedReplyIsReadOnPastItsQuoteAt8000CharactersOfWordsAndCutWhereThatReadEnds() {
        var quote = QuotedReply.webBlock("assistant", "q".repeat(15_000));
        var head = quote + "\n\nThen rotate the token";
        // The read runs the header line, the longest a quote under it takes, the blank line after it and 8,000 more.
        int read = quote.indexOf('\n') + QuotedReply.MAX_QUOTE_CHARS + 2 + 8_000;
        var atTheRead = head + "\n".repeat(read - head.length() - 1) + "y";
        var pastTheRead = head + "\n".repeat(read - head.length()) + "y";
        var seeded = seed(user(atTheRead), user(pastTheRead));

        var prompts = objects(outline(seeded.conversationId()).getAsJsonArray("prompts"));

        var ids = seeded.messageIds();
        assertEquals(List.of(
                prompt(ids.get(0), 1, 0, "Then rotate the token", "Then rotate the token\n\ny", List.of()),
                prompt(ids.get(1), 2, 1, "Then rotate the token", "Then rotate the token…", List.of())), prompts);
    }

    @Test
    void aConversationWithNoRowsHasAnEmptyOutline() {
        var seeded = seed();

        var outline = outline(seeded.conversationId());

        assertEquals(0, outline.get("rows").getAsInt());
        assertEquals(new JsonArray(), outline.getAsJsonArray("prompts"));
    }

    @Test
    void aMissingConversationIsNotFound() {
        login();
        assertIsNotFound(GET("/api/conversations/999999999/outline"));
    }

    @Test
    void anAgentIsRefusedTheOperatorsOutline() {
        var seeded = seed(user("Only the operator reads this outline"));
        var request = newRequest();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
        request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(seeded.agentId())));

        var response = GET(request, "/api/conversations/" + seeded.conversationId() + "/outline");

        assertStatus(403, response);
    }

    private record Seeded(long agentId, long conversationId, List<Long> messageIds) {}

    private static Consumer<Message> user(String content) {
        return m -> {
            m.role = MessageRole.USER.value;
            m.content = content;
        };
    }

    /** One row per shape, each saved a second after the last, so its createdAt is {@code BASE} plus its index. */
    @SafeVarargs
    private static Seeded seed(Consumer<Message>... shapes) {
        return Tx.run(() -> {
            var agent = AgentService.create("jf232-" + UUID.randomUUID().toString().substring(0, 12), "openrouter",
                    "gpt-4.1");
            Conversation conversation = ConversationService.create(agent, "web", "outline");
            var ids = new ArrayList<Long>();
            for (int i = 0; i < shapes.length; i++) {
                var m = new Message();
                m.conversation = conversation;
                shapes[i].accept(m);
                AppClock.runWith(Clock.fixed(BASE.plusSeconds(i), ZoneOffset.UTC), m::save);
                ids.add(m.id);
            }
            return new Seeded(agent.id, conversation.id, ids);
        });
    }

    private static void attach(Message message, String name) {
        var a = new MessageAttachment();
        a.message = message;
        a.uuid = UUID.randomUUID().toString();
        a.originalFilename = name;
        a.storagePath = "attachments/" + a.uuid;
        a.mimeType = name.endsWith(".png") ? "image/png" : "text/markdown";
        a.sizeBytes = 42;
        a.kind = name.endsWith(".png") ? MessageAttachment.KIND_IMAGE : MessageAttachment.KIND_FILE;
        a.save();
    }

    private static JsonObject prompt(long id, int row, int second, String line, String text, List<String> files) {
        var o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("row", row);
        o.addProperty("createdAt", BASE.plusSeconds(second).toString());
        o.add("receivedAt", JsonNull.INSTANCE);
        o.addProperty("line", line);
        o.addProperty("text", text);
        var names = new JsonArray();
        files.forEach(names::add);
        o.add("attachments", names);
        return o;
    }

    private static List<JsonObject> objects(JsonArray array) {
        var out = new ArrayList<JsonObject>();
        array.forEach(e -> out.add(e.getAsJsonObject()));
        return out;
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}"));
    }

    private JsonObject outline(long conversationId) {
        login();
        var response = GET("/api/conversations/" + conversationId + "/outline");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }
}
