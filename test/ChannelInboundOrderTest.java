import channels.ChannelTransport;
import channels.InboundMessage;
import channels.InboundOrder;
import channels.SlackChannel;
import channels.SlackInbound;
import channels.TelegramChannel;
import channels.TelegramInboundTurn;
import channels.WhatsAppInbound;
import channels.WhatsAppInboundMessage;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.SlackBinding;
import models.TelegramBinding;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.chat.Chat;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.messageorigin.MessageOriginHiddenUser;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import utils.CircuitBreakers;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

/**
 * JF-1024: two messages from one chat that arrive together reach its conversation in the order they were sent, on
 * every channel whose transport can deliver them together, and another chat's message never waits on them.
 *
 * <p>The first message is held as a slow attachment download holds it, by occupying its chat's place in
 * {@link InboundOrder} with its own hand-off. The second comes through the channel's real entry. A WhatsApp or Slack
 * turn would send to the provider's servers, so their bindings are disabled and their hand-offs end before any turn.
 */
class ChannelInboundOrderTest extends UnitTest {

    /** How long each wait gives its outcome: for a queue check, far inside the lane's 2-minute bound. */
    private static final Duration WAIT = Duration.ofSeconds(15);
    private static final String WAITS = "INFO A message waits until the earlier one from its chat has reached the"
            + " conversation";
    private static final String OWNER = "1024";
    private static final String MODEL = "inbound-order-model";
    private static final String TASK = "Pick a fruit and write a haiku about it.";
    private static final String FOLLOW_UP = "Is that fruit sweet? Answer yes or no.";
    private static final String TASK_REPLY = "Mango, and its haiku.";
    private static final String FOLLOW_UP_REPLY = "Yes.";
    private static final String SIDE_QUESTION = "what does a haiku count?";
    private static final String SIDE_ANSWER = "Syllables.";
    private static final String FORWARDED = "Forwarded note: the team meeting moved to Thursday.";
    private static final String FORWARDED_TOO = "Forwarded note: bring the quarterly figures.";
    private static final String QUESTION = "Which day is the meeting? One word.";
    private static final String FORWARD_REPLY = "Got the forward.";
    private static final String QUESTION_REPLY = "The meeting is on Thursday.";
    private static final String PASTE = "PASTE-START " + "x".repeat(4_000);
    private static final String PASTE_FOLLOW_UP = "Was that paste short or long?";
    private static final String PASTE_FOLLOW_UP_REPLY = "It was long.";
    private static final String GET_ME = "{\"ok\":true,\"result\":{\"id\":4242,\"is_bot\":true,"
            + "\"first_name\":\"Clawdia\",\"username\":\"inbound_order_bot\"}}";

    private final MockTelegramServer telegram = startedTelegram();
    private HttpServer llmServer;
    /** Several at once: a held call must not keep the next one from being answered. */
    private final ExecutorService llmThreads = Executors.newCachedThreadPool();
    private String provider;
    private Long agentId;
    private final String token = "jf1024-" + System.nanoTime();
    private Long bindingId;
    private final List<String> modelRequests = new CopyOnWriteArrayList<>();
    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicBoolean firstTaken = new AtomicBoolean();
    private final CountDownLatch held = new CountDownLatch(1);

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.canonicalForTest();
        provider = "inbound-order-" + UUID.randomUUID().toString().substring(0, 8);
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", this::answer);
        llmServer.setExecutor(llmThreads);
        llmServer.start();
        var baseUrl = "http://127.0.0.1:" + llmServer.getAddress().getPort();
        Tx.run(() -> {
            ConfigService.set("provider." + provider + ".baseUrl", baseUrl);
            ConfigService.set("provider." + provider + ".apiKey", "sk-test");
            ConfigService.set("provider." + provider + ".models",
                    "[{\"id\":\"" + MODEL + "\",\"name\":\"Inbound order\",\"contextWindow\":100000,\"maxTokens\":4096}]");
            return null;
        });
        // refresh() returns at once while another thread's refresh runs, and that one may predate this commit.
        AwaitFixture.await().untilAsserted(() -> {
            ProviderRegistry.refresh();
            assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        });
        agentId = Tx.run(() -> {
            var agent = AgentService.create(provider, provider, MODEL);
            agent.enabled = true;
            agent.save();
            return agent.id;
        });
        bindingId = Tx.run(() -> {
            var binding = new TelegramBinding();
            binding.agent = Agent.findById(agentId);
            binding.botToken = token;
            binding.telegramUserId = OWNER;
            binding.transport = ChannelTransport.POLLING;
            binding.enabled = true;
            binding.save();
            return binding.id;
        });
        // Never cleared: a turn's typing pulse and the notice of a queued message can come after the test, when a
        // cleared token would build the real client.
        TelegramChannel.installForTest(token, telegram.telegramUrl());
    }

    @AfterEach
    void tearDown() {
        try {
            held.countDown();
            release.countDown();
            if (llmServer != null) llmServer.stop(0);
            llmThreads.shutdown();
            Tx.run(() -> {
                for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                    ConfigService.delete("provider." + provider + suffix);
                }
                return null;
            });
            ProviderRegistry.refresh();
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
        } finally {
            Tx.run(() -> {
                TelegramBinding b = TelegramBinding.findById(bindingId);
                if (b != null) b.delete();
                return null;
            });
            telegram.close();
            ToolRegistryFixture.release();
        }
    }

    // --- Telegram: the turn each message runs, and the order its replies reach the chat ---

    @Test
    void aTelegramFollowUpWaitsForTheTaskSentBeforeItAndIsAnsweredAfterIt() throws Exception {
        ownersChatWaits();
        var chat = "jf1024-" + System.nanoTime();
        var task = telegramMessage(chat, "private", TASK, 1);
        InboundOrder.shared().submit("telegram", TelegramInboundTurn.chatKey(bindingId, task), "test-task", () -> {
            await(held);
            return TelegramInboundTurn.run(bindingId, token, OWNER, agent(), task);
        });

        var events = EventLogger.captureForTest(() -> receive(telegramMessage(chat, "private", FOLLOW_UP, 2)));
        held.countDown();

        assertTrue(reached.await(15, TimeUnit.SECONDS), "the first turn never reached the model");
        assertTrue(modelRequests.getFirst().contains(TASK) && !modelRequests.getFirst().contains(FOLLOW_UP),
                "the task must run as the turn, without the follow-up: " + modelRequests.getFirst());
        var conversationId = Tx.run(() -> ConversationService.find(agent(), "telegram", OWNER).id);
        awaitQueued(conversationId, "the follow-up must wait in the conversation's queue behind the task");
        release.countDown();

        awaitSent("both replies must reach the chat: ", TASK_REPLY, FOLLOW_UP_REPLY);
        assertTrue(sentIndex(TASK_REPLY) < sentIndex(FOLLOW_UP_REPLY),
                "the task's reply must reach the chat before the follow-up's: " + telegram.requests());
        assertEquals(List.of(WAITS), lines(events));
        awaitIdle(conversationId, "the follow-up's turn must end");
    }

    @Test
    void anotherTelegramChatsMessageStartsItsTurnWhileTheFirstChatsMessageIsHeld() throws Exception {
        var heldChat = telegramMessage("jf1024-held-" + System.nanoTime(), "private", TASK, 1);
        InboundOrder.shared().submit("telegram", TelegramInboundTurn.chatKey(bindingId, heldChat), "test-held",
                () -> {
                    await(held);
                    return CompletableFuture.completedFuture(null);
                });

        var group = "-1001024" + System.nanoTime() % 1000;
        var events = EventLogger.captureForTest(() -> receive(telegramMessage(group, "group", FOLLOW_UP, 2)));

        assertTrue(reached.await(15, TimeUnit.SECONDS), "the other chat's turn must start while the first is held");
        assertTrue(modelRequests.getFirst().contains(FOLLOW_UP), modelRequests.getFirst());
        assertEquals(List.of(), lines(events));
        release.countDown();
        awaitSent("the reply must reach the chat: ", FOLLOW_UP_REPLY);
        var conversationId = Tx.run(() -> ConversationService.find(agent(), "telegram", group).id);
        awaitIdle(conversationId, "the other chat's turn must end");
    }

    @Test
    void aTelegramMessageSentAfterASideQuestionDoesNotWaitForItsAnswer() throws Exception {
        var chat = "jf1024-btw-" + System.nanoTime();
        Tx.run(() -> ConversationService.findOrCreate(agent(), "telegram", OWNER, "private"));

        receive(telegramMessage(chat, "private", "/btw " + SIDE_QUESTION, 1));
        assertTrue(reached.await(15, TimeUnit.SECONDS), "the side question never reached the model");
        var events = EventLogger.captureForTest(() -> receive(telegramMessage(chat, "private", TASK, 2)));

        AwaitFixture.await().atMost(WAIT).untilAsserted(() -> assertEquals(2, modelRequests.size(),
                () -> "the next message's turn must start while the side answer is still awaited: " + modelRequests));
        assertTrue(modelRequests.get(1).contains(TASK), modelRequests.get(1));
        assertEquals(List.of(), lines(events));
        release.countDown();
        awaitSent("both answers must reach the chat: ", SIDE_ANSWER, TASK_REPLY);
        var conversationId = Tx.run(() -> ConversationService.find(agent(), "telegram", OWNER).id);
        awaitIdle(conversationId, "the message's turn must end");
    }

    @Test
    void aTelegramQuestionSentRightAfterAForwardWaitsForTheForwardAndIsAnsweredAfterIt() throws Exception {
        assertAQuestionSentRightAfterIsAnsweredAfter(FORWARDED);
    }

    @Test
    void aTelegramQuestionSentRightAfterABurstOfForwardsWaitsForTheWholeBurstAndNoLonger() throws Exception {
        assertAQuestionSentRightAfterIsAnsweredAfter(FORWARDED, FORWARDED_TOO);
    }

    @Test
    void aShortTextSentRightAfterALongPasteGoesIntoThePastesTurnAndHoldsUpNoLaterMessage() throws Exception {
        ownersChatWaits();
        telegram.respondWith("getMe", 200, GET_ME);
        pollerDispatch(update(1, PASTE, false));
        var tail = EventLogger.captureForTest(() -> pollerDispatch(update(2, PASTE_FOLLOW_UP, false)));

        assertTrue(reached.await(15, TimeUnit.SECONDS), "the paste's turn never reached the model");
        var turn = modelRequests.getFirst();
        assertTrue(turn.indexOf("PASTE-START") >= 0 && turn.indexOf("PASTE-START") < turn.indexOf(PASTE_FOLLOW_UP),
                "a short text sent while the paste is held is its tail, merged after it into one turn");
        assertEquals(List.of("INFO Polling received from ada: " + PASTE_FOLLOW_UP), lines(tail));
        var conversationId = Tx.run(() -> ConversationService.find(agent(), "telegram", OWNER).id);
        pollerDispatch(update(3, TASK, false));
        awaitQueued(conversationId, "a message sent once the paste's turn has started must queue behind it at once");
        release.countDown();

        awaitSent("both replies must reach the chat: ", PASTE_FOLLOW_UP_REPLY, TASK_REPLY);
        assertTrue(sentIndex(PASTE_FOLLOW_UP_REPLY) < sentIndex(TASK_REPLY), telegram.requests().toString());
        awaitIdle(conversationId, "the later message's turn must end");
    }

    /**
     * Through the poller's own entry: Telegram's forward buffer holds {@code forwards} until the burst ends, and a
     * question sent at once must wait for the burst's turn. The queue check's 15 s is far inside the lane's 2-minute
     * bound, so a forward that joined the burst but kept its own place fails it.
     */
    private void assertAQuestionSentRightAfterIsAnsweredAfter(String... forwards) throws Exception {
        ownersChatWaits();
        telegram.respondWith("getMe", 200, GET_ME);
        IntStream.range(0, forwards.length).forEach(i -> pollerDispatch(update(i + 1, forwards[i], true)));
        var events = EventLogger.captureForTest(() -> pollerDispatch(update(forwards.length + 1, QUESTION, false)));

        assertTrue(reached.await(15, TimeUnit.SECONDS), "the first turn never reached the model");
        var turn = modelRequests.getFirst();
        assertTrue(Arrays.stream(forwards).allMatch(turn::contains) && !turn.contains(QUESTION),
                "the forwards must run as one turn, without the question: "
                        + turn.substring(0, Math.min(400, turn.length())));
        var conversationId = Tx.run(() -> ConversationService.find(agent(), "telegram", OWNER).id);
        awaitQueued(conversationId, "the question must wait in the conversation's queue behind the forwards");
        release.countDown();

        awaitSent("both replies must reach the chat: ", FORWARD_REPLY, QUESTION_REPLY);
        assertTrue(sentIndex(FORWARD_REPLY) < sentIndex(QUESTION_REPLY),
                "the forwards' reply must reach the chat first: " + telegram.requests());
        assertEquals(List.of("INFO Polling received from ada: " + QUESTION, WAITS), lines(events));
        awaitIdle(conversationId, "the question's turn must end");
    }

    // --- WhatsApp and Slack: the message is handed on in its chat's place ---

    @Test
    void aWhatsAppMessageWaitsForTheOneBeforeItFromTheSameChatAndAnotherChatsDoesNot() {
        var binding = whatsAppBinding();
        var sender = "1555" + (System.nanoTime() % 10_000_000) + "@s.whatsapp.net";
        var other = "1666" + (System.nanoTime() % 10_000_000) + "@s.whatsapp.net";
        try {
            InboundOrder.shared().submit("whatsapp", WhatsAppInbound.chatKey(binding.id, whatsAppMessage(sender)),
                    "test-held", () -> {
                        await(held);
                        return CompletableFuture.completedFuture(null);
                    });

            var sameChat = EventLogger.captureForTest(
                    () -> WhatsAppInbound.dispatchMessage(binding, whatsAppMessage(sender)));
            var otherChat = EventLogger.captureForTest(
                    () -> WhatsAppInbound.dispatchMessage(binding, whatsAppMessage(other)));

            assertEquals(List.of("INFO Message received from " + sender + " in " + sender, WAITS), lines(sameChat));
            assertEquals(List.of("INFO Message received from " + other + " in " + other), lines(otherChat));
        } finally {
            held.countDown();
            Tx.run(() -> {
                WhatsAppBinding b = WhatsAppBinding.findById(binding.id);
                if (b != null) b.delete();
                return null;
            });
        }
    }

    @Test
    void aSlackMessageWaitsForTheOneBeforeItFromTheSameChannelAndAnotherChannelsDoesNot() {
        var binding = slackBinding();
        var channel = "D1024" + System.nanoTime();
        var otherChannel = "D2048" + System.nanoTime();
        try (var _ = SlackUserInfoFixture.namingNoOne()) {
            var first = slackEvent(channel, "1.0001");
            InboundOrder.shared().submit("slack", SlackInbound.chatKey(binding.id,
                    SlackChannel.parseEvent(first, binding.botUserId)), "test-held", () -> {
                        await(held);
                        return CompletableFuture.completedFuture(null);
                    });

            var sameChannel = EventLogger.captureForTest(
                    () -> SlackInbound.dispatchEvent(binding, slackEvent(channel, "1.0002")));
            var otherChannelEvents = EventLogger.captureForTest(
                    () -> SlackInbound.dispatchEvent(binding, slackEvent(otherChannel, "1.0003")));

            assertEquals(List.of("INFO Message received from U1024 in " + channel, WAITS), lines(sameChannel));
            assertEquals(List.of("INFO Message received from U1024 in " + otherChannel), lines(otherChannelEvents));
        } finally {
            held.countDown();
            Tx.run(() -> {
                SlackBinding b = SlackBinding.findById(binding.id);
                if (b != null) b.delete();
                return null;
            });
        }
    }

    // --- fixtures ---

    private static MockTelegramServer startedTelegram() {
        try {
            var server = new MockTelegramServer();
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private Agent agent() {
        return Tx.run(() -> Agent.findById(agentId));
    }

    /**
     * These pin the order the owner's messages reach their conversation in, so the second must wait behind the first's
     * turn: a Telegram message from the same sender would stop that turn instead (JF-1399).
     */
    private void ownersChatWaits() {
        var conversationId = Tx.run(() -> ConversationService.findOrCreate(agent(), "telegram", OWNER, "private").id);
        ConversationService.setNewMessageInterrupts(conversationId, false);
    }

    private static InboundMessage telegramMessage(String chatId, String chatType, String text, int messageId) {
        return new InboundMessage(chatId, chatType, text, OWNER, "ada", "Ada", true, List.of(), null, messageId,
                null, null, false, false);
    }

    private void receive(InboundMessage message) {
        TelegramInboundTurn.receive("telegram-dispatch", bindingId, token, OWNER, agent(), message, false);
    }

    private void pollerDispatch(Update update) {
        try {
            Method dispatch = Class.forName("channels.TelegramPollingRunner").getDeclaredMethod("dispatch",
                    Long.class, Update.class);
            dispatch.setAccessible(true);
            dispatch.invoke(null, bindingId, update);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A message from the owner in their DM with the bot, as the Bot API delivers it. */
    private static Update update(int messageId, String text, boolean forwarded) {
        var message = new Message();
        message.setMessageId(messageId);
        message.setChat(Chat.builder().id(Long.parseLong(OWNER)).type("private").build());
        message.setFrom(User.builder().id(Long.parseLong(OWNER)).isBot(false).firstName("Ada").userName("ada").build());
        message.setDate(1_765_000_000 + messageId);
        message.setText(text);
        if (forwarded) {
            message.setForwardOrigin(MessageOriginHiddenUser.builder().type("hidden_user").date(1_700_000_000)
                    .senderUserName("Bea").build());
        }
        var update = new Update();
        update.setUpdateId(messageId);
        update.setMessage(message);
        return update;
    }

    /** Disabled, so its hand-off ends before a turn: a turn's reply would go to Meta's servers. */
    private WhatsAppBinding whatsAppBinding() {
        return Tx.run(() -> {
            var b = new WhatsAppBinding();
            b.transport = WhatsAppTransport.CLOUD_API;
            b.agent = Agent.findById(agentId);
            b.enabled = false;
            b.save();
            return b;
        });
    }

    private static WhatsAppInboundMessage whatsAppMessage(String from) {
        return new WhatsAppInboundMessage("jf1024-" + System.nanoTime(), from, from,
                WhatsAppInboundMessage.CHAT_DIRECT, null, WhatsAppInboundMessage.MessageType.TEXT, "hi", null, null,
                List.of(), false, null, null);
    }

    /** Disabled, so its hand-off ends before a turn: a turn's reply would go to Slack's servers. */
    private SlackBinding slackBinding() {
        return Tx.run(() -> {
            var b = new SlackBinding();
            b.agent = Agent.findById(agentId);
            b.botToken = "jf1024-bot-token-" + System.nanoTime();
            b.signingSecret = "jf1024-signing-secret";
            b.transport = ChannelTransport.HTTP;
            b.webhookBaseUrl = "https://example.com";
            b.ownerUserId = "U1024";
            b.botUserId = "B1024";
            b.enabled = false;
            b.save();
            return b;
        });
    }

    private static JsonObject slackEvent(String channel, String ts) {
        var event = new JsonObject();
        event.addProperty("type", "message");
        event.addProperty("channel", channel);
        event.addProperty("channel_type", "im");
        event.addProperty("user", "U1024");
        event.addProperty("text", "hi " + ts);
        event.addProperty("ts", ts + System.nanoTime());
        var payload = new JsonObject();
        payload.addProperty("type", "event_callback");
        payload.add("event", event);
        return payload;
    }

    private int sentIndex(String text) {
        var requests = telegram.requests();
        for (var i = 0; i < requests.size(); i++) {
            if (requests.get(i).body().contains(text)) return i;
        }
        return -1;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) throw new AssertionError("the test never released the latch");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void awaitQueued(Long conversationId, String what) {
        AwaitFixture.await().atMost(WAIT).untilAsserted(() ->
                assertEquals(1, ConversationQueue.getQueueSize(conversationId), what));
    }

    /** Waits until every one of {@code replies} has reached the chat. */
    private void awaitSent(String what, String... replies) {
        AwaitFixture.await().atMost(WAIT).untilAsserted(() -> assertEquals(List.of(),
                Arrays.stream(replies).filter(reply -> sentIndex(reply) < 0).toList(),
                () -> what + telegram.requests()));
    }

    /** {@link AwaitFixture#awaitIdle}, and until nothing waits in the conversation's queue. */
    private static void awaitIdle(Long conversationId, String what) {
        AwaitFixture.await().atMost(WAIT).untilAsserted(() -> {
            assertFalse(ConversationQueue.isBusy(conversationId), what);
            assertEquals(0, ConversationQueue.getQueueSize(conversationId), what);
        });
    }

    private static List<String> lines(List<EventLogger.Captured> events) {
        return events.stream().map(e -> e.level() + " " + e.message()).toList();
    }

    /** Holds the first call until the test opens {@code release}; answers each message by what it asks. */
    private void answer(HttpExchange exchange) throws IOException {
        var request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        modelRequests.add(request);
        if (firstTaken.compareAndSet(false, true)) {
            reached.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
        // A later message's request carries the earlier ones as history, so its marker is checked first.
        String reply;
        if (request.contains(FOLLOW_UP)) reply = FOLLOW_UP_REPLY;
        else if (request.contains(QUESTION)) reply = QUESTION_REPLY;
        else if (request.contains(TASK)) reply = TASK_REPLY;
        else if (request.contains(PASTE_FOLLOW_UP)) reply = PASTE_FOLLOW_UP_REPLY;
        else if (request.contains(FORWARDED)) reply = FORWARD_REPLY;
        else reply = request.contains(SIDE_QUESTION) ? SIDE_ANSWER : TASK_REPLY;
        LlmReplyFixture.send(exchange, completion(reply));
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
        var usage = new JsonObject();
        usage.addProperty("prompt_tokens", 10);
        usage.addProperty("completion_tokens", 5);
        var root = new JsonObject();
        root.add("choices", choices);
        root.add("usage", usage);
        return root.toString();
    }
}
