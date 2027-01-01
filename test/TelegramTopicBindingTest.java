import channels.ChannelTransport;
import channels.InboundMessage;
import channels.PendingAttachment;
import channels.TelegramBotIdentityTestHooks;
import channels.TelegramChannel;
import channels.TelegramFileDownloader;
import channels.TelegramInboundTurn;
import channels.TelegramModelCallback;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.MessageAttachment;
import models.TelegramBinding;
import models.TelegramTopicBinding;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.telegram.telegrambots.meta.api.objects.Update;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.AttachmentService;
import services.ConversationService;
import services.Tx;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * JCLAW-372: persistence and resolution of the per-topic agent override ({@link TelegramTopicBinding}) and
 * its resolver {@link TelegramBinding#resolveAgentForTopic(String, Integer)}. Seeds inside a {@link Tx},
 * then asserts through a fresh {@code Tx.run} read.
 *
 * <p>JF-43: the turn such a topic runs, through the poller and the webhook alike: whose workspace its files are
 * staged in and uploaded from, and where a message that gets no turn is answered.
 */
class TelegramTopicBindingTest extends FunctionalTest {

    private static final String TOKEN = "4301:jf43-topic-turn-token";
    private static final String SECRET = "jf43-webhook-secret";
    private static final String FORUM = "-100430";
    private static final int MAPPED_TOPIC = 7;
    private static final int UNMAPPED_TOPIC = 8;
    private static final byte[] PNG = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlE"
            + "QVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");
    private static final String PHOTO = """
            "caption":"@topic_bot what is this?",
            "caption_entities":[{"type":"mention","offset":0,"length":10}],
            "photo":[{"file_id":"P1","file_unique_id":"u1","width":1,"height":1}]""";
    private static final String QUESTION = """
            "text":"@topic_bot send me the report","entities":[{"type":"mention","offset":0,"length":10}]""";
    private static final String TOO_LARGE = "That file is too large — Telegram bots can only accept up to 20 MB.";
    private static final String NOT_DOWNLOADED = "Sorry, I couldn’t download your file from Telegram.";

    private MockTelegramServer mock;
    private Field downloadClient;
    private Object productionDownloadClient;

    // The bot's stand-in stays installed: a turn's typing pulse runs on a thread nothing tracks and can come after the
    // turn, when a cleared token would build the real client. No other class uses this token.
    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        mock = new MockTelegramServer();
        mock.start();
        mock.respondWith("getMe", 200, """
                {"ok":true,"result":{"id":4301,"is_bot":true,"first_name":"Topics","username":"topic_bot"}}""");
        TelegramChannel.installForTest(TOKEN, mock.telegramUrl());
        TelegramBotIdentityTestHooks.clear(TOKEN);
        // A file's bytes come from a client that refuses loopback, so its stand-in opens no socket.
        downloadClient = TelegramFileDownloader.class.getDeclaredField("DOWNLOAD_CLIENT");
        downloadClient.setAccessible(true);
        productionDownloadClient = downloadClient.get(null);
        downloadClient.set(null, new OkHttpClient.Builder().addInterceptor(chain -> new Response.Builder()
                .request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(ResponseBody.create(PNG, MediaType.get("application/octet-stream"))).build()).build());
    }

    @AfterEach
    void teardown() throws Exception {
        downloadClient.set(null, productionDownloadClient);
        mock.close();
    }

    @Test
    void topicOverridePersistsAndRoundTrips() {
        // An override row must survive a save and reload with its tuple and FK
        // agent intact — the data-model half of the story.
        var defaultAgent = createAgent("ttb-rt-default");
        var overrideAgent = createAgent("ttb-rt-override");
        var binding = Tx.run(() -> seedBinding(defaultAgent, "tok-rt", "10"));
        Tx.run(() -> seedTopic(binding, "-100123", 7, overrideAgent));

        var found = Tx.run(() ->
                TelegramTopicBinding.findByBindingAndTopic(binding, "-100123", 7));
        assertNotNull(found, "persisted topic override must round-trip");
        assertEquals("-100123", found.chatId);
        assertEquals(7, found.threadId);
        assertEquals(overrideAgent.id, found.agent.id);
        assertEquals(binding.id, found.binding.id);
    }

    @Test
    void resolveReturnsOverrideForMappedTopic() {
        // The mapped (chatId, threadId) routes to the override agent, not the
        // binding's default.
        var defaultAgent = createAgent("ttb-mapped-default");
        var overrideAgent = createAgent("ttb-mapped-override");
        var binding = Tx.run(() -> seedBinding(defaultAgent, "tok-mapped", "20"));
        Tx.run(() -> seedTopic(binding, "-100456", 42, overrideAgent));

        var resolved = Tx.run(() -> binding.resolveAgentForTopic("-100456", 42));
        assertNotNull(resolved, "mapped topic must resolve to an agent");
        assertEquals(overrideAgent.id, resolved.id,
                "mapped topic must resolve to the override agent");
    }

    @Test
    void resolveReturnsDefaultForUnmappedTopic() {
        // A topic with no override row falls back to the binding's default
        // agent — the "no row = default" convention.
        var defaultAgent = createAgent("ttb-unmapped-default");
        var overrideAgent = createAgent("ttb-unmapped-override");
        var binding = Tx.run(() -> seedBinding(defaultAgent, "tok-unmapped", "30"));
        Tx.run(() -> seedTopic(binding, "-100789", 1, overrideAgent));

        // Different thread id in the same chat → no matching override row.
        var resolved = Tx.run(() -> binding.resolveAgentForTopic("-100789", 99));
        assertNotNull(resolved, "unmapped topic must still resolve");
        assertEquals(defaultAgent.id, resolved.id,
                "unmapped topic must fall back to the binding's default agent");
    }

    @Test
    void resolveReturnsDefaultForNullThreadId() {
        // A non-topic message (null threadId) has no topic to override, so it
        // always resolves to the default — even when overrides exist on the chat.
        var defaultAgent = createAgent("ttb-null-default");
        var overrideAgent = createAgent("ttb-null-override");
        var binding = Tx.run(() -> seedBinding(defaultAgent, "tok-null", "40"));
        Tx.run(() -> seedTopic(binding, "-100321", 5, overrideAgent));

        var resolved = Tx.run(() -> binding.resolveAgentForTopic("-100321", null));
        assertNotNull(resolved, "non-topic message must still resolve");
        assertEquals(defaultAgent.id, resolved.id,
                "null threadId (non-topic) must resolve to the default agent");
    }

    // ── JF-43: the topic's agent reads and sends its own files, and a refusal goes to the topic ──

    @ParameterizedTest
    @EnumSource(value = ChannelTransport.class, names = {"POLLING", "WEBHOOK"})
    void aPhotoInAMappedTopicIsFiledWithTheTopicsAgentAndNotTheBindings(ChannelTransport transport) throws Exception {
        try (var model = HeldModel.answering()) {
            model.listing(HeldModel.Capability.VISION);
            var forum = seedForum(model, transport);
            reportFileSize(TelegramFileDownloader.MAX_FILE_BYTES);

            deliver(transport, forum.bindingId, inTopic(MAPPED_TOPIC, PHOTO));

            assertPhotoAnswered(forum.topicAgent, FORUM + ":topic:7", MAPPED_TOPIC);
            assertEquals(0L, conversationsOf(forum.bindingAgent));
            assertEquals(List.of(), stagedFiles(forum.bindingAgent));
        }
    }

    @ParameterizedTest
    @EnumSource(value = ChannelTransport.class, names = {"POLLING", "WEBHOOK"})
    void aPhotoInAnUnmappedTopicIsFiledWithTheBindingsAgent(ChannelTransport transport) throws Exception {
        try (var model = HeldModel.answering()) {
            model.listing(HeldModel.Capability.VISION);
            var forum = seedForum(model, transport);
            reportFileSize(PNG.length);

            deliver(transport, forum.bindingId, inTopic(UNMAPPED_TOPIC, PHOTO));

            assertPhotoAnswered(forum.bindingAgent, FORUM + ":topic:8", UNMAPPED_TOPIC);
            assertEquals(0L, conversationsOf(forum.topicAgent));
        }
    }

    @ParameterizedTest
    @EnumSource(value = ChannelTransport.class, names = {"POLLING", "WEBHOOK"})
    void aPhotoInAGroupWithNoTopicsIsFiledWithTheBindingsAgent(ChannelTransport transport) throws Exception {
        try (var model = HeldModel.answering()) {
            model.listing(HeldModel.Capability.VISION);
            var forum = seedForum(model, transport);
            reportFileSize(PNG.length);

            deliver(transport, forum.bindingId, inChat(FORUM, "supergroup", PHOTO));

            assertPhotoAnswered(forum.bindingAgent, FORUM, null);
            assertEquals(0L, conversationsOf(forum.topicAgent));
        }
    }

    @ParameterizedTest
    @EnumSource(value = ChannelTransport.class, names = {"POLLING", "WEBHOOK"})
    void aFileLinkedInAMappedTopicsReplyIsUploadedFromTheTopicsAgentsWorkspace(ChannelTransport transport)
            throws Exception {
        try (var model = HeldModel.replying(_ -> completion("[report](<report.txt>)"))) {
            var forum = seedForum(model, transport);

            deliver(transport, forum.bindingId, inTopic(MAPPED_TOPIC, QUESTION));

            var upload = uploadAnswering(forum.topicAgent);
            assertEquals("the topic agent's numbers", formField(upload, "report.txt"));
            assertEquals("7", formField(upload, "message_thread_id"));
        }
    }

    @ParameterizedTest
    @EnumSource(value = ChannelTransport.class, names = {"POLLING", "WEBHOOK"})
    void aFileLinkedInAGroupWithNoTopicsIsUploadedFromTheBindingsAgentsWorkspace(ChannelTransport transport)
            throws Exception {
        try (var model = HeldModel.replying(_ -> completion("[report](<report.txt>)"))) {
            var forum = seedForum(model, transport);

            deliver(transport, forum.bindingId, inChat(FORUM, "supergroup", QUESTION));

            var upload = uploadAnswering(forum.bindingAgent);
            assertEquals("the binding agent's numbers", formField(upload, "report.txt"));
            assertNull(formField(upload, "message_thread_id"));
        }
    }

    @ParameterizedTest
    @EnumSource(value = ChannelTransport.class, names = {"POLLING", "WEBHOOK"})
    void aFileOverTheLimitInATopicIsRefusedThereAsAReplyToItsMessage(ChannelTransport transport) throws Exception {
        try (var model = HeldModel.answering()) {
            var forum = seedForum(model, transport);
            reportFileSize(TelegramFileDownloader.MAX_FILE_BYTES + 1);

            deliver(transport, forum.bindingId, inTopic(MAPPED_TOPIC, PHOTO));

            assertSent(noticeInTopic(TOO_LARGE));
            assertEquals(0, model.calls.get());
        }
    }

    @ParameterizedTest
    @EnumSource(value = ChannelTransport.class, names = {"POLLING", "WEBHOOK"})
    void aFileOverTheLimitOutsideATopicIsRefusedInAPlainMessage(ChannelTransport transport) throws Exception {
        try (var model = HeldModel.answering()) {
            var forum = seedForum(model, transport);
            reportFileSize(TelegramFileDownloader.MAX_FILE_BYTES + 1);

            deliver(transport, forum.bindingId, inChat(FORUM, "supergroup", PHOTO));
            assertSent(plainNotice(FORUM, TOO_LARGE));

            deliver(transport, forum.bindingId, inChat("42", "private", PHOTO));
            assertSent(plainNotice(FORUM, TOO_LARGE), plainNotice("42", TOO_LARGE));
            assertEquals(0, model.calls.get());
        }
    }

    @Test
    void aFileThatCannotBeDownloadedInATopicIsAnsweredThere() throws Exception {
        try (var model = HeldModel.answering()) {
            var forum = seedForum(model, ChannelTransport.POLLING);
            mock.respondWith("getFile", 200, "{\"ok\":false,\"error_code\":400,\"description\":\"file is gone\"}");

            deliver(ChannelTransport.POLLING, forum.bindingId, inTopic(MAPPED_TOPIC, PHOTO));
            assertSent(noticeInTopic(NOT_DOWNLOADED));

            deliver(ChannelTransport.POLLING, forum.bindingId, inChat(FORUM, "supergroup", PHOTO));
            assertSent(noticeInTopic(NOT_DOWNLOADED), plainNotice(FORUM, NOT_DOWNLOADED));
        }
    }

    @Test
    void aTurnThatFailsInATopicIsAnsweredThere() {
        // With no agent to stage the photo for, the turn throws before it reaches the runner's own error reply.
        var failure = "Sorry, an error occurred processing your message.";

        TelegramInboundTurn.receive("telegram-dispatch", 430L, TOKEN, "42", null, photoFrom(MAPPED_TOPIC), false);
        assertSent(noticeInTopic(failure));

        TelegramInboundTurn.receive("telegram-dispatch", 430L, TOKEN, "42", null, photoFrom(null), false);
        assertSent(noticeInTopic(failure), plainNotice(FORUM, failure));
    }

    // ── JF-1808: the owner's press on a /model button, whose chat id outside a private chat is not the owner's ──

    @ParameterizedTest
    @EnumSource(value = ChannelTransport.class, names = {"POLLING", "WEBHOOK"})
    void theOwnersModelPressInATopicIsAnswered(ChannelTransport transport) throws Exception {
        try (var model = HeldModel.answering()) {
            var forum = seedForum(model, transport);

            deliver(transport, forum.bindingId, ownersPress("\"message_thread_id\":7,\"is_topic_message\":true,",
                    menuIn(FORUM + ":topic:7", forum.topicAgent)));

            assertMenuShown();
        }
    }

    @ParameterizedTest
    @EnumSource(value = ChannelTransport.class, names = {"POLLING", "WEBHOOK"})
    void theOwnersModelPressInAGroupWithNoTopicsIsAnswered(ChannelTransport transport) throws Exception {
        try (var model = HeldModel.answering()) {
            var forum = seedForum(model, transport);

            deliver(transport, forum.bindingId, ownersPress("", menuIn(FORUM, forum.bindingAgent)));

            assertMenuShown();
        }
    }

    /** The data on the button that opens the menu of the conversation {@code agent} holds under {@code peerId}. */
    private static String menuIn(String peerId, Agent agent) {
        return TelegramModelCallback.encodeBrowse(Tx.run(() ->
                ConversationService.findOrCreate(agent, "telegram", peerId, "supergroup")).id);
    }

    /** Owner 42's press on a button of the bot's message 4308 in the forum, {@code fields} naming its topic, if any. */
    private static String ownersPress(String fields, String data) {
        return """
                {"update_id":1,"callback_query":{"id":"press-1","chat_instance":"ci","data":"%s",
                  "from":{"id":42,"is_bot":false,"first_name":"Ada"},
                  "message":{"message_id":4308,"from":{"id":4301,"is_bot":true,"first_name":"Topics"},
                  "chat":{"id":%s,"type":"supergroup"},%s"date":2,"text":"Model Configuration"}}}"""
                .formatted(data, FORUM, fields);
    }

    /** Waits for message 4308 to become the menu, the last thing an accepted press does. */
    private void assertMenuShown() {
        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of("answercallbackquery", "editmessagetext"),
                mock.answered().stream().map(r -> r.method().toLowerCase(Locale.ROOT)).toList()));
        var edit = JsonParser.parseString(mock.answered().getLast().body()).getAsJsonObject();
        assertEquals(FORUM, edit.get("chat_id").getAsString());
        assertEquals(4308, edit.get("message_id").getAsInt());
        assertEquals("Current model: <code>" + HeldModel.MODEL + "</code>",
                edit.get("text").getAsString().lines().skip(2).findFirst().orElseThrow());
    }

    private record Forum(Long bindingId, Agent bindingAgent, Agent topicAgent) {}

    /** User 42's bot, whose forum topic {@link #MAPPED_TOPIC} runs on a second agent; each agent has a report.txt. */
    private static Forum seedForum(HeldModel model, ChannelTransport transport) {
        return Tx.run(() -> {
            var bindingAgent = answeringAgent("jf43-binding-", model);
            var topicAgent = answeringAgent("jf43-topic-", model);
            AgentService.writeWorkspaceFile(bindingAgent.name, "report.txt", "the binding agent's numbers");
            AgentService.writeWorkspaceFile(topicAgent.name, "report.txt", "the topic agent's numbers");
            var binding = seedBinding(bindingAgent, TOKEN, "42");
            binding.transport = transport;
            binding.webhookSecret = SECRET;
            binding.save();
            seedTopic(binding, FORUM, MAPPED_TOPIC, topicAgent);
            return new Forum(binding.id, bindingAgent, topicAgent);
        });
    }

    private static Agent answeringAgent(String prefix, HeldModel model) {
        var agent = AgentService.create(prefix + System.nanoTime(), model.provider, HeldModel.MODEL);
        agent.enabled = true;
        agent.save();
        return agent;
    }

    /** Hands {@code update} to the bot's binding as {@code transport} receives it. */
    private static void deliver(ChannelTransport transport, Long bindingId, String update) throws Exception {
        if (transport == ChannelTransport.WEBHOOK) {
            var request = newRequest();
            request.headers.put("x-telegram-bot-api-secret-token",
                    new Http.Header("x-telegram-bot-api-secret-token", SECRET));
            assertIsOk(POST(request, "/api/webhooks/telegram/" + bindingId, "application/json", update));
            return;
        }
        var dispatch = Class.forName("channels.TelegramPollingRunner").getDeclaredMethod("dispatch",
                Long.class, Update.class);
        dispatch.setAccessible(true);
        dispatch.invoke(null, bindingId, new ObjectMapper().readValue(update, Update.class));
    }

    /** Owner 42's message 4307 in topic {@code threadId} of the forum, {@code fields} giving what it carries. */
    private static String inTopic(int threadId, String fields) {
        return inChat(FORUM, "supergroup",
                "\"message_thread_id\":%d,\"is_topic_message\":true,".formatted(threadId) + fields);
    }

    /** Owner 42's message 4307 in a chat, outside any topic. */
    private static String inChat(String chatId, String chatType, String fields) {
        return """
                {"update_id":1,"message":{"message_id":4307,"from":{"id":42,"is_bot":false,"first_name":"Ada"},
                  "chat":{"id":%s,"type":"%s"},"date":2,%s}}""".formatted(chatId, chatType, fields);
    }

    private static InboundMessage photoFrom(Integer threadId) {
        return new InboundMessage(FORUM, "supergroup", "look", "42", "ada", "Ada", true,
                List.of(new PendingAttachment("P1", null, "image/png", PNG.length, MessageAttachment.KIND_IMAGE)),
                null, 4307, threadId, null, false, false);
    }

    /** Has Telegram report the photo as {@code bytes} long, whatever it then serves. */
    private void reportFileSize(long bytes) {
        mock.respondWith("getFile", 200, """
                {"ok":true,"result":{"file_id":"P1","file_unique_id":"u1","file_path":"photos/file_1.png",
                 "file_size":%d}}""".formatted(bytes));
    }

    private static String completion(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content);
    }

    /** Waits for the model's answer in {@code topic}, whose turn filed the photo in {@code agent}'s workspace. */
    private void assertPhotoAnswered(Agent agent, String peerId, Integer topic) {
        assertSent(new Sent(FORUM, topic, 4307, HeldModel.REPLY));
        long conversationId = Tx.run(() -> {
            Conversation answered = Conversation.find("agent = ?1 AND peerId = ?2", agent, peerId).first();
            return answered.id;
        });
        AwaitFixture.awaitIdle(conversationId);
        List<MessageAttachment> rows = Tx.run(() ->
                MessageAttachment.find("message.conversation.id = ?1", conversationId).fetch());
        assertEquals(1, rows.size());
        var filed = rows.getFirst();
        assertEquals(MessageAttachment.KIND_IMAGE, filed.kind);
        var file = Tx.run(() -> AttachmentService.resolveOnDisk(filed));
        assertTrue(file.startsWith(AgentService.workspacePath(agent.name)), file.toString());
        assertArrayEquals(PNG, readBytes(file));
        assertEquals(List.of(), stagedFiles(agent));
    }

    private static byte[] readBytes(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static long conversationsOf(Agent agent) {
        return Tx.run(() -> Conversation.count("agent = ?1", agent));
    }

    private static List<String> stagedFiles(Agent agent) {
        var names = AgentService.workspacePath(agent.name).resolve("attachments/staging").toFile().list();
        return names == null ? List.of() : Arrays.asList(names);
    }

    /** The body of the one file sent, whose bytes are its part {@code report}, once {@code agent}'s turn has ended. */
    private String uploadAnswering(Agent agent) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(1, mock.countRequests("sendDocument")));
        long conversationId = Tx.run(() -> {
            Conversation answered = Conversation.find("agent = ?1", agent).first();
            return answered.id;
        });
        AwaitFixture.awaitIdle(conversationId);
        return mock.requests().stream().filter(r -> r.method().equalsIgnoreCase("sendDocument"))
                .findFirst().orElseThrow().body();
    }

    /** What the multipart {@code body}'s part {@code name} holds, or null when it has none. */
    private static String formField(String body, String name) {
        var part = Pattern.compile("name=\"" + name + "\".*?\r\n\r\n(.*?)\r\n--", Pattern.DOTALL).matcher(body);
        return part.find() ? part.group(1) : null;
    }

    /** A message the bot sent: its topic, and the message it replies to, are null when it names none. */
    private record Sent(String chatId, Integer topic, Integer repliesTo, String text) {}

    private List<Sent> sentMessages() {
        return mock.requests().stream().filter(r -> r.method().equalsIgnoreCase("sendMessage")).map(r -> {
            var body = JsonParser.parseString(r.body()).getAsJsonObject();
            var reply = body.getAsJsonObject("reply_parameters");
            return new Sent(body.get("chat_id").getAsString(),
                    body.has("message_thread_id") ? body.get("message_thread_id").getAsInt() : null,
                    reply == null ? null : reply.get("message_id").getAsInt(), body.get("text").getAsString());
        }).toList();
    }

    /** Waits until the bot has sent as many messages as {@code notices} names, and requires them to be those. */
    private void assertSent(Sent... notices) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(notices.length, sentMessages().size()));
        assertEquals(List.of(notices), sentMessages());
    }

    private static Sent noticeInTopic(String text) {
        return new Sent(FORUM, MAPPED_TOPIC, 4307, text);
    }

    private static Sent plainNotice(String chatId, String text) {
        return new Sent(chatId, null, null, text);
    }

    private Agent createAgent(String name) {
        return Tx.run(() -> AgentService.create(name, "openrouter", "gpt-4.1"));
    }

    private static TelegramBinding seedBinding(Agent agent, String token, String tgUserId) {
        var b = new TelegramBinding();
        b.agent = agent;
        b.botToken = token;
        b.telegramUserId = tgUserId;
        b.enabled = true;
        b.save();
        return b;
    }

    private static void seedTopic(TelegramBinding binding, String chatId,
                                  Integer threadId, Agent agent) {
        var t = new TelegramTopicBinding();
        t.binding = binding;
        t.chatId = chatId;
        t.threadId = threadId;
        t.agent = agent;
        t.save();
    }
}
