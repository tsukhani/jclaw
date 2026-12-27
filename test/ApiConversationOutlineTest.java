import channels.QuotedReply;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import models.Agent;
import models.Conversation;
import models.ConversationTopic;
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
import services.ConversationOutline;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTopics;
import services.TimezoneResolver;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/**
 * {@code GET /api/conversations/{id}/outline} (JF-232): the operator's prompts of a conversation, each with its row among
 * all its rows, its time and its first line, for the chat's outline. Every row hangs off an agent this class names with
 * a fresh token, so an earlier class's rows never reach an assertion.
 */
class ApiConversationOutlineTest extends FunctionalTest {

    private static final Instant BASE = Instant.parse("2026-12-04T01:02:03Z");

    private final List<Long> conversations = new ArrayList<>();

    @BeforeEach
    void seedPassword() {
        AuthFixture.seedAdminPassword("changeme");
        clearCookies();
    }

    @AfterEach
    void dropCookieJar() {
        clearCookies();
    }

    // A read that shows the outline marks the conversation shown and may start a summary, kept in ConversationTopics.
    @AfterEach
    void forgetTheOutlines() throws Exception {
        for (var id : conversations) {
            awaitSummary(id);
            ConversationTopics.forget(id);
        }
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
        var ids = seeded.messageIds();
        assertEquals((long) ids.getLast(), outline.get("lastId").getAsLong());
        assertEquals(Tx.run(() -> TimezoneResolver.browserId(TimezoneResolver.appZone())), outline.get("timezone").getAsString());
        assertEquals(List.of(
                prompt(ids.getFirst(), 1, 0, "Why does the Telegram webhook 404?",
                        "Why does the Telegram webhook 404?\nIt started after the renewal.", List.of()),
                prompt(ids.get(3), 4, 3, "Then rotate the token", "Then rotate the token", List.of()),
                prompt(ids.get(6), 7, 6, "", "", List.of("incident-timeline.png", "guest-faq-notes.md"))),
                objects(outline.getAsJsonArray("prompts")));
    }

    @Test
    void aRequestSteeredIntoTheRunningReplyIsListedInTheOperatorsWordsWhereItJoined() {
        var queuedAt = BASE.minusSeconds(40);
        var seeded = seed(
                user("Check the three nginx configs, then summarise them."),
                m -> {
                    m.role = MessageRole.ASSISTANT.value;
                    m.toolCalls = "{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}}";
                },
                m -> {
                    m.role = MessageRole.TOOL.value;
                    m.content = "three files";
                },
                steered(ConversationQueue.SteerForm.ASK, "Is **staging** among them?", queuedAt),
                steered(ConversationQueue.SteerForm.REDIRECT, "Only staging, skip production.", queuedAt),
                assistant("Staging is fine."));

        var prompts = objects(outline(seeded.conversationId()).getAsJsonArray("prompts"));

        var ids = seeded.messageIds();
        var ask = prompt(ids.get(3), 4, 3, "Is staging among them?", "Is staging among them?", List.of());
        ask.addProperty("receivedAt", queuedAt.toString());
        var redirect = prompt(ids.get(4), 5, 4, "Only staging, skip production.", "Only staging, skip production.",
                List.of());
        redirect.addProperty("receivedAt", queuedAt.toString());
        assertEquals(List.of(prompt(ids.getFirst(), 1, 0, "Check the three nginx configs, then summarise them.",
                "Check the three nginx configs, then summarise them.", List.of()), ask, redirect), prompts);
    }

    @Test
    void anAskSteeredInIsReadUpToItsFirst8000CharactersOfWordsAndCutWhereTheReadEnds() {
        var atTheRead = "x" + "\n".repeat(7_999);
        var seeded = seed(user("Check the configs"), steered(ConversationQueue.SteerForm.ASK, atTheRead, null),
                steered(ConversationQueue.SteerForm.ASK, atTheRead + "y", null));

        var prompts = objects(outline(seeded.conversationId()).getAsJsonArray("prompts"));

        var ids = seeded.messageIds();
        assertEquals(List.of(prompt(ids.getFirst(), 1, 0, "Check the configs", "Check the configs", List.of()),
                prompt(ids.get(1), 2, 1, "x", "x", List.of()), prompt(ids.get(2), 3, 2, "x", "x…", List.of())), prompts);
    }

    @Test
    void anAskSteeredInWhoseWordsAreLostIsListedByWhatTheModelWasSent() {
        var framed = ConversationQueue.SteerForm.ASK.content("Is staging among them?");
        var seeded = seed(user("Check the configs"), m -> {
            steered(ConversationQueue.SteerForm.ASK, "Is staging among them?", null).accept(m);
            m.metadata = "{\"text\":";
        });

        var prompts = objects(outline(seeded.conversationId()).getAsJsonArray("prompts"));

        assertEquals(prompt(seeded.messageIds().get(1), 2, 1, ConversationOutline.line(framed),
                ConversationOutline.preview(framed), List.of()), prompts.get(1));
    }

    @Test
    void aSideConversationsIncludedAnswerIsNoPromptWhetherQueuedOrSteeredIntoAReply() {
        var seeded = seed(
                user("Check the three nginx configs, then summarise them."),
                included(null, "Ferries", "The ferries stop in October."),
                included(ConversationQueue.SteerForm.REDIRECT, "Certbot", "Only the deploy hook reloads nginx."),
                included(ConversationQueue.SteerForm.ASK, "Staging", "Staging serves from the old pool."),
                assistant("Noted."),
                user("Then rotate the token"));

        var outline = outline(seeded.conversationId());

        var ids = seeded.messageIds();
        assertEquals(6, outline.get("rows").getAsInt());
        assertEquals(List.of(prompt(ids.getFirst(), 1, 0, "Check the three nginx configs, then summarise them.",
                        "Check the three nginx configs, then summarise them.", List.of()),
                prompt(ids.get(5), 6, 5, "Then rotate the token", "Then rotate the token", List.of())),
                objects(outline.getAsJsonArray("prompts")));
    }

    /**
     * A side conversation's answer the operator included (JF-692): queued, its row of the included kind holding the line
     * naming the side; steered in as {@code form}, of the steer's kind; either way with the side in its metadata.
     */
    private static Consumer<Message> included(ConversationQueue.SteerForm form, String title, String answer) {
        return m -> {
            var framed = "From side conversation \u201c" + title + "\u201d:\n\n" + answer;
            m.role = MessageRole.USER.value;
            m.content = form == null ? framed : form.content(framed);
            m.messageKind = form == null ? "side_answer" : form.messageKind;
            var metadata = new JsonObject();
            metadata.addProperty("sideId", 4242);
            metadata.addProperty("title", title);
            metadata.addProperty("text", answer);
            m.metadata = metadata.toString();
        };
    }

    /** A request the operator steered into the running reply, saved as the turn saves one (JF-205). */
    private static Consumer<Message> steered(ConversationQueue.SteerForm form, String words, Instant queuedAt) {
        return m -> {
            m.role = MessageRole.USER.value;
            m.content = form.content(words);
            m.messageKind = form.messageKind;
            var metadata = new JsonObject();
            metadata.addProperty("text", words);
            m.metadata = metadata.toString();
            m.receivedAt = queuedAt;
        };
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
        assertEquals(List.of(prompt(ids.getFirst(), 1, 0, "x", "x", List.of()), prompt(ids.get(1), 2, 1, "x", "x…", List.of())),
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
                prompt(ids.getFirst(), 1, 0, "Then rotate the token", "Then rotate the token\n\ny", List.of()),
                prompt(ids.get(1), 2, 1, "Then rotate the token", "Then rotate the token…", List.of())), prompts);
    }

    @Test
    void aConversationWithNoRowsHasAnEmptyOutline() {
        var seeded = seed();

        var outline = outline(seeded.conversationId());

        assertEquals(0, outline.get("rows").getAsInt());
        assertEquals(0L, outline.get("lastId").getAsLong());
        assertEquals(new JsonArray(), outline.getAsJsonArray("prompts"));
    }

    @Test
    void topicsListTheirHeadingAndRowsAndLatestHoldsWhatFollows() {
        // One exchange under Latest is no part to summarize, so the outline reads as stored.
        var seeded = seed(user("Why does the webhook 404?"), assistant("nginx dropped the location."),
                user("Rotate the token"), assistant("Rotated."), user("Add the timeline as a table"), assistant("Added."));
        var ids = seeded.messageIds();
        long first = addTopic(seeded.conversationId(), "Telegram webhook 404s after the renewal", ids.get(1));
        long second = addTopic(seeded.conversationId(), "Rotating the bot token", ids.get(3));

        var outline = outline(seeded.conversationId());

        assertEquals(json(topic(first, "Telegram webhook 404s after the renewal", 1, 2, ids.getFirst(), ids.get(1)),
                topic(second, "Rotating the bot token", 3, 4, ids.get(2), ids.get(3))), outline.getAsJsonArray("topics"));
        assertFalse(outline.get("summarizing").getAsBoolean());
        assertEquals(JsonNull.INSTANCE, outline.get("unavailable"));
        assertEquals(List.of(1, 3, 5), rows(outline));
    }

    @Test
    void aDeletedMessageMovesTheRangesAndATopicLeftWithNoRowsGoes() {
        var seeded = seed(user("First"), assistant("one"), user("Second"), assistant("two"), user("Third"),
                assistant("three"), user("Latest"));
        var ids = seeded.messageIds();
        long first = addTopic(seeded.conversationId(), "The first topic", ids.get(1));
        addTopic(seeded.conversationId(), "The second topic", ids.get(3));
        long third = addTopic(seeded.conversationId(), "The third topic", ids.get(5));
        login();

        for (var gone : List.of(ids.get(1), ids.get(2), ids.get(3))) {
            assertIsOk(DELETE("/api/conversations/" + seeded.conversationId() + "/messages/" + gone));
        }
        var outline = outline(seeded.conversationId());

        assertEquals(4, outline.get("rows").getAsInt());
        assertEquals(json(topic(first, "The first topic", 1, 1, ids.getFirst(), ids.getFirst()),
                topic(third, "The third topic", 2, 3, ids.get(4), ids.get(5))), outline.getAsJsonArray("topics"));
        assertEquals(List.of(1, 2, 4), rows(outline));
    }

    @Test
    void anOutlineNotShownStartsNoSummary() throws Exception {
        try (var stub = new TopicModelStub()) {
            var seeded = seedFor(withCompactionModel(stub), exchanges(5));

            var outline = outline(seeded.conversationId());

            assertFalse(outline.get("summarizing").getAsBoolean());
            assertEquals(new JsonArray(), outline.getAsJsonArray("topics"));
            assertEquals(0, stub.requests(stub.compaction).size());
        }
    }

    @Test
    void aShownOutlineStartsTheDuePartAndSaysASummaryRunsUntilItsTopicIsThere() throws Exception {
        try (var stub = new TopicModelStub()) {
            var seeded = seedFor(withCompactionModel(stub), exchanges(5));
            stub.hold();
            try {
                var asked = shownOutline(seeded.conversationId());

                assertTrue(asked.get("summarizing").getAsBoolean());
                assertEquals(new JsonArray(), asked.getAsJsonArray("topics"));
                assertEquals(5, asked.getAsJsonArray("prompts").size());
            } finally {
                stub.release();
                awaitSummary(seeded.conversationId());
            }

            var answered = shownOutline(seeded.conversationId());

            assertFalse(answered.get("summarizing").getAsBoolean());
            var stored = Tx.run(() -> ((ConversationTopic) ConversationTopic.find("conversation.id = ?1",
                    seeded.conversationId()).first()).id);
            assertEquals(json(topic(stored, "A topic", 1, 10, seeded.messageIds().getFirst(), seeded.messageIds().getLast())),
                    answered.getAsJsonArray("topics"));
            assertEquals(1, stub.requests(stub.compaction).size());
        }
    }

    @Test
    void anUnavailableModelIsNamedWhileThePromptsStayUnderLatest() throws Exception {
        try (var stub = new TopicModelStub()) {
            var seeded = seedFor(withCompactionModel(stub), exchanges(5));
            stub.fail(stub.compaction, 400);
            stub.fail(stub.own, 400);
            shownOutline(seeded.conversationId());
            awaitSummary(seeded.conversationId());

            var outline = shownOutline(seeded.conversationId());

            assertEquals("compaction_and_agent", outline.get("unavailable").getAsString());
            assertFalse(outline.get("summarizing").getAsBoolean());
            assertEquals(new JsonArray(), outline.getAsJsonArray("topics"));
            assertEquals(5, outline.getAsJsonArray("prompts").size());
        }
    }

    @Test
    void aReadNamingTheOutlinesTagIsAnsweredNotModifiedWithNoBody() {
        var id = seed(user("Why does the webhook 404?"), assistant("It moved.")).conversationId();
        login();
        var first = GET("/api/conversations/" + id + "/outline");
        assertIsOk(first);
        var tag = first.getHeader("ETag");
        assertEquals("no-store", first.getHeader("Cache-Control"));

        for (var asked : List.of(tag, "W/" + tag, "\"elsewhere\", " + tag, "*")) {
            var again = conditional(id, asked);
            assertStatus(304, again);
            assertEquals("", getContent(again));
            assertEquals(tag, again.getHeader("ETag"));
        }
        var other = conditional(id, "\"elsewhere\"");
        assertIsOk(other);
        assertEquals(getContent(first), getContent(other));
        assertEquals(tag, other.getHeader("ETag"));
    }

    @Test
    void everyChangeTheOutlineShowsGivesItANewTag() {
        var before = Tx.run(() -> ConfigService.get(TimezoneResolver.APP_CONFIG_KEY));
        var seeded = seed(user("Why does the webhook 404?"), assistant("It moved."));
        var id = seeded.conversationId();
        var prompt = seeded.messageIds().getFirst();
        login();
        var tag = GET("/api/conversations/" + id + "/outline").getHeader("ETag");
        try {
            long added = Tx.run(() -> {
                var m = new Message();
                m.conversation = Conversation.findById(id);
                user("And the token?").accept(m);
                m.save();
                return m.id;
            });
            var read = changed(id, tag);
            assertEquals(3, read.outline().get("rows").getAsInt());
            assertEquals(added, read.outline().get("lastId").getAsLong());

            Tx.run(() -> attach(Message.findById(prompt), "trace.png"));
            read = changed(id, read.tag());
            assertEquals("[\"trace.png\"]", read.outline().getAsJsonArray("prompts").get(0).getAsJsonObject()
                    .getAsJsonArray("attachments").toString());

            long topic = addTopic(id, "Webhook 404s", seeded.messageIds().getLast());
            read = changed(id, read.tag());
            assertEquals(json(topic(topic, "Webhook 404s", 1, 2, prompt, seeded.messageIds().getLast())),
                    read.outline().getAsJsonArray("topics"));

            Tx.run(() -> Message.delete("id = ?1", added));
            read = changed(id, read.tag());
            assertEquals(2, read.outline().get("rows").getAsInt());

            ConfigService.set(TimezoneResolver.APP_CONFIG_KEY, "Pacific/Chatham");
            read = changed(id, read.tag());
            assertEquals("Pacific/Chatham", read.outline().get("timezone").getAsString());

            assertStatus(304, conditional(id, read.tag()));
        } finally {
            if (before == null) ConfigService.delete(TimezoneResolver.APP_CONFIG_KEY);
            else ConfigService.set(TimezoneResolver.APP_CONFIG_KEY, before);
        }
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

    private static Consumer<Message> assistant(String content) {
        return m -> {
            m.role = MessageRole.ASSISTANT.value;
            m.content = content;
        };
    }

    /** {@code n} prompt and reply pairs. */
    @SuppressWarnings("unchecked")
    private static Consumer<Message>[] exchanges(int n) {
        var out = new ArrayList<Consumer<Message>>();
        IntStream.rangeClosed(1, n).forEach(i -> {
            out.add(user("Prompt " + i));
            out.add(assistant("Reply " + i));
        });
        return out.toArray(new Consumer[0]);
    }

    private static Consumer<Agent> withCompactionModel(TopicModelStub stub) {
        return a -> {
            a.modelProvider = stub.own;
            a.modelId = stub.model(stub.own);
            a.compactionProvider = stub.compaction;
            a.compactionModel = stub.model(stub.compaction);
        };
    }

    /** One row per shape, each saved a second after the last, so its createdAt is {@code BASE} plus its index. */
    @SafeVarargs
    private final Seeded seed(Consumer<Message>... shapes) {
        return seedFor(_ -> {}, shapes);
    }

    @SafeVarargs
    private final Seeded seedFor(Consumer<Agent> agentShape, Consumer<Message>... shapes) {
        var seeded = Tx.run(() -> {
            var agent = AgentService.create("jf232-" + UUID.randomUUID().toString().substring(0, 12), "openrouter",
                    "gpt-4.1");
            agentShape.accept(agent);
            agent.save();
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
        conversations.add(seeded.conversationId());
        return seeded;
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

    private static long addTopic(long conversationId, String heading, long throughMessageId) {
        return Tx.run(() -> {
            var t = new ConversationTopic();
            t.conversation = Conversation.findById(conversationId);
            t.heading = heading;
            t.throughMessageId = throughMessageId;
            t.model = "openrouter/gpt-4.1";
            t.save();
            return t.id;
        });
    }

    private static JsonObject topic(long id, String heading, int from, int to, long firstId, long lastId) {
        var o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("heading", heading);
        o.addProperty("from", from);
        o.addProperty("to", to);
        o.addProperty("firstId", firstId);
        o.addProperty("lastId", lastId);
        return o;
    }

    private static JsonArray json(JsonObject... items) {
        var out = new JsonArray();
        for (var item : items) out.add(item);
        return out;
    }

    private static List<Integer> rows(JsonObject outline) {
        var out = new ArrayList<Integer>();
        outline.getAsJsonArray("prompts").forEach(p -> out.add(p.getAsJsonObject().get("row").getAsInt()));
        return out;
    }

    private static void awaitSummary(long conversationId) throws Exception {
        var running = ConversationTopics.runningForTest(conversationId);
        if (running != null) running.get(30, TimeUnit.SECONDS);
    }

    private static List<JsonObject> objects(JsonArray array) {
        var out = new ArrayList<JsonObject>();
        array.forEach(e -> out.add(e.getAsJsonObject()));
        return out;
    }

    private void login() {
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}"));
    }

    private JsonObject shownOutline(long conversationId) {
        login();
        var response = GET("/api/conversations/" + conversationId + "/outline?shown=true");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private record Read(String tag, JsonObject outline) {}

    /** A read naming {@code tag}, which must find the outline changed: its new tag and its outline. */
    private Read changed(long conversationId, String tag) {
        var response = conditional(conversationId, tag);
        assertIsOk(response);
        var next = response.getHeader("ETag");
        assertNotEquals(tag, next);
        return new Read(next, JsonParser.parseString(getContent(response)).getAsJsonObject());
    }

    private Http.Response conditional(long conversationId, String ifNoneMatch) {
        var request = newRequest();
        request.headers.put("if-none-match", new Http.Header("if-none-match", ifNoneMatch));
        return GET(request, "/api/conversations/" + conversationId + "/outline");
    }

    private JsonObject outline(long conversationId) {
        login();
        var response = GET("/api/conversations/" + conversationId + "/outline");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }
}
