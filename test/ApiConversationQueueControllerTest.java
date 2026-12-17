import agents.DangerousActionGate;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.PendingInbound;
import models.SlackBinding;
import models.TelegramBinding;
import models.TelegramTopicBinding;
import models.WhatsAppBinding;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.Tx;
import utils.AppClock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Chat's Queue panel over HTTP (JF-228): the queue read it renders and every write it makes. */
class ApiConversationQueueControllerTest extends FunctionalTest {

    private final List<Long> used = new ArrayList<>();

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        var response = POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}");
        assertIsOk(response);
    }

    @AfterEach
    void forget() {
        used.forEach(ConversationQueue::forgetForTest);
        // The config cache outlives the rows Fixtures.deleteDatabase drops; delete() caches the absence.
        ConfigService.delete("app.timezone");
    }

    /** {@code modelProvider} names no configured provider: a request handed on fails before reaching any model. */
    private Conversation seed(String agentName, String channelType) {
        var convo = Tx.run(() -> {
            var agent = new Agent();
            agent.name = agentName;
            agent.modelProvider = "jf228-no-provider";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var c = new Conversation();
            c.agent = agent;
            c.channelType = channelType;
            c.peerId = "admin";
            c.save();
            return c;
        });
        used.add(convo.id);
        return convo;
    }

    /** {@code first} takes the conversation on a flag the test holds; the rest wait behind it in order. */
    private static AtomicBoolean busyWith(Conversation convo, String first, String... waiting) {
        var flag = new AtomicBoolean(false);
        assertTrue(ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, first), flag) >= 0);
        for (var text : waiting) ConversationQueue.tryAcquire(convo.id, queued(convo, text));
        return flag;
    }

    private static QueuedMessage queued(Conversation convo, String text) {
        return new QueuedMessage(text, convo.channelType, convo.peerId, convo.agent);
    }

    private static long id(Conversation convo, String text) {
        return ConversationQueue.snapshot(convo.id, convo.channelType).pending().stream()
                .filter(p -> p.text().equals(text)).findFirst().orElseThrow().id();
    }

    private static JsonObject read(Conversation convo) {
        var response = GET("/api/conversations/" + convo.id + "/queue");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private static List<String> line(Conversation convo) {
        var out = new ArrayList<String>();
        for (var item : read(convo).getAsJsonArray("pending")) {
            var o = item.getAsJsonObject();
            out.add(o.get("text").getAsString() + (o.get("paused").getAsBoolean() ? " (paused)" : ""));
        }
        return out;
    }

    private static String queuePath(Conversation convo) {
        return "/api/conversations/" + convo.id + "/queue";
    }

    private static String itemPath(Conversation convo, String text, String action) {
        return queuePath(convo) + "/" + id(convo, text) + (action.isEmpty() ? "" : "/" + action);
    }

    private static void assertBody(String expected, Http.Response response) {
        assertEquals(JsonParser.parseString(expected), JsonParser.parseString(getContent(response)));
    }

    private static void assertError(int status, String code, String message, Http.Response response) {
        assertStatus(status, response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(code, body.get("code").getAsString());
        assertEquals(message, body.get("message").getAsString());
    }

    private static final String GONE = "It's no longer waiting: it already ran or was canceled.";

    // ── The read ──

    @Test
    void theQueueReadNamesEachWaitingRequestWithItsPauseAndTimeAndMarksTheOneRunning() {
        var convo = seed("jf228-read", "web");
        ConfigService.set("app.timezone", "Asia/Kuala_Lumpur");
        var running = AppClock.callWith(Clock.fixed(Instant.parse("2026-12-05T07:38:48Z"), ZoneOffset.UTC),
                () -> busyWith(convo, "Add the timeline as a table", "Compare these two configs", "Then open a ticket"));
        ConversationQueue.setPaused(convo.id, id(convo, "Then open a ticket"), true);

        assertEquals(JsonParser.parseString("""
                {"busy":true,"queueSize":2,"stoppable":true,"stopDropsQueue":false,"pending":[
                  {"id":%d,"text":"Compare these two configs","attachmentNames":[],"position":1,"paused":false,
                   "queuedAt":"2026-12-05T07:38:48Z","batch":null,"fromChat":true,"senderName":null,"steer":null,"steerRefusal":null,"messageKind":null,"metadata":null},
                  {"id":%d,"text":"Then open a ticket","attachmentNames":[],"position":2,"paused":true,
                   "queuedAt":"2026-12-05T07:38:48Z","batch":null,"fromChat":true,"senderName":null,"steer":null,"steerRefusal":null,"messageKind":null,"metadata":null}],
                 "clears":0,
                 "running":{"turn":%d,"text":"Add the timeline as a table","attachmentNames":[],
                   "startedAt":"2026-12-05T07:38:48Z","startedBy":null},
                 "limit":20,"channel":"web","bot":null,"timezone":"Asia/Kuala_Lumpur","alwaysInterrupt":false,"answered":[],
                 "answeredClearsInMs":null,"interrupted":[]}
                """.formatted(id(convo, "Compare these two configs"), id(convo, "Then open a ticket"),
                ConversationQueue.ownerTurnOf(convo.id, running))), read(convo));
    }

    // ── Pause and resume ──

    @Test
    void pauseHoldsARequestBackAndResumeLetsItRunFromItsPlace() {
        var convo = seed("jf228-pause", "web");
        busyWith(convo, "A", "B", "C");

        assertBody("{\"result\":\"done\"}", POST(itemPath(convo, "B", "pause"), "application/json", "{}"));
        assertEquals(List.of("B (paused)", "C"), line(convo));

        assertBody("{\"result\":\"done\"}", POST(itemPath(convo, "B", "resume"), "application/json", "{}"));
        assertEquals(List.of("B", "C"), line(convo));
    }

    @Test
    void pausingOrResumingARequestThatNoLongerWaitsIs409() {
        var convo = seed("jf228-pause-gone", "web");
        busyWith(convo, "A", "B");
        var path = itemPath(convo, "B", "");
        ConversationQueue.cancel(convo.id, id(convo, "B"));

        assertError(409, "queue_item_gone", GONE, POST(path + "/pause", "application/json", "{}"));
        assertError(409, "queue_item_gone", GONE, POST(path + "/resume", "application/json", "{}"));
    }

    @Test
    void pauseAllAndResumeAllSayHowManyChanged() {
        var convo = seed("jf228-pause-all", "web");
        busyWith(convo, "A", "B", "C");
        ConversationQueue.setPaused(convo.id, id(convo, "B"), true);

        assertBody("{\"changed\":1}", POST(queuePath(convo) + "/pause", "application/json", "{}"));
        assertEquals(List.of("B (paused)", "C (paused)"), line(convo));
        assertBody("{\"changed\":0}", POST(queuePath(convo) + "/pause", "application/json", "{}"));

        assertBody("{\"changed\":2}", POST(queuePath(convo) + "/resume", "application/json", "{}"));
        assertEquals(List.of("B", "C"), line(convo));
    }

    // ── Move ──

    @Test
    void aMoveReordersTheLine() {
        var convo = seed("jf228-move", "web");
        busyWith(convo, "A", "B", "C", "D");
        var order = "[%d,%d,%d]".formatted(id(convo, "B"), id(convo, "C"), id(convo, "D"));

        assertBody("{\"result\":\"done\"}", POST(itemPath(convo, "D", "move"), "application/json",
                "{\"to\":0,\"order\":" + order + "}"));

        assertEquals(List.of("D", "B", "C"), line(convo));
    }

    @Test
    void aMoveAgainstALineThatChangedIs409AndMovesNothing() {
        var convo = seed("jf228-move-stale", "web");
        busyWith(convo, "A", "B", "C");
        var stale = "[%d,%d]".formatted(id(convo, "C"), id(convo, "B"));

        assertError(409, "queue_line_changed", "The waiting messages are no longer in the order the move named.",
                POST(itemPath(convo, "C", "move"), "application/json", "{\"to\":0,\"order\":" + stale + "}"));
        assertEquals(List.of("B", "C"), line(convo));
    }

    @Test
    void aMoveToTheLastPlaceIsTakenAndOnePastItIs400() {
        var convo = seed("jf228-move-limit", "web");
        busyWith(convo, "A", "B", "C");
        var order = "[%d,%d]".formatted(id(convo, "B"), id(convo, "C"));

        assertError(400, "invalid_request", "to must be from 0 to 1",
                POST(itemPath(convo, "B", "move"), "application/json", "{\"to\":2,\"order\":" + order + "}"));
        assertEquals(List.of("B", "C"), line(convo));
        assertBody("{\"result\":\"done\"}",
                POST(itemPath(convo, "B", "move"), "application/json", "{\"to\":1,\"order\":" + order + "}"));
        assertEquals(List.of("C", "B"), line(convo));
    }

    @Test
    void aMoveWithoutAPlaceOrALineIs400() {
        var convo = seed("jf228-move-malformed", "web");
        busyWith(convo, "A", "B");
        var path = itemPath(convo, "B", "move");

        assertError(400, "invalid_request", "A move needs to and order.", POST(path, "application/json", "{\"to\":0}"));
        assertError(400, "invalid_request", "A move needs to and order.",
                POST(path, "application/json", "{\"order\":[1]}"));
        assertError(400, "invalid_request", "order lists request ids.",
                POST(path, "application/json", "{\"to\":0,\"order\":[\"x\"]}"));
    }

    // ── Cancel and Clear all ──

    @Test
    void cancelRemovesOneRequestAndASecondCancelIs409() {
        var convo = seed("jf228-cancel", "web");
        var running = busyWith(convo, "A", "B", "C");
        var path = itemPath(convo, "B", "");

        assertBody("{\"result\":\"done\"}", DELETE(path));
        assertEquals(List.of("C"), line(convo));
        assertFalse(running.get(), "the running reply carries on");
        assertEquals(1, read(convo).get("clears").getAsInt());

        assertError(409, "queue_item_gone", GONE, DELETE(path));
    }

    @Test
    void clearAllCancelsEveryWaitingRequestAndSaysHowMany() {
        var convo = seed("jf228-clear", "web");
        var running = busyWith(convo, "A", "B", "C");
        ConversationQueue.setPaused(convo.id, id(convo, "C"), true);

        assertBody("{\"changed\":2}", DELETE(queuePath(convo)));
        assertEquals(List.of(), line(convo));
        assertFalse(running.get());
        assertBody("{\"changed\":0}", DELETE(queuePath(convo)));
    }

    // ── Run now ──

    @Test
    void runNowNamingTheTurnThatRunsStopsItAndTheRequestRunsFirstWithTheRestBehind() throws InterruptedException {
        var convo = seed("jf228-run-now", "web");
        var running = busyWith(convo, "A", "B", "C", "D");
        var turn = ConversationQueue.ownerTurnOf(convo.id, running);

        assertBody("{\"result\":\"stopped\"}",
                POST(itemPath(convo, "D", "run"), "application/json", "{\"turn\":" + turn + "}"));

        assertTrue(running.get(), "A was stopped as Stop stops it");
        awaitIdle(convo.id);
        assertEquals(List.of("D", "B", "C"), userRows(convo.id), "D ran first, then the others in their order");
    }

    @Test
    void runNowNamingATurnThatEndedStopsNothingAndPutsTheRequestFirst() {
        var convo = seed("jf228-run-now-ended", "web");
        var running = busyWith(convo, "A", "B", "C");

        assertBody("{\"result\":\"promoted\"}",
                POST(itemPath(convo, "C", "run"), "application/json", "{\"turn\":1}"));

        assertFalse(running.get());
        assertEquals(List.of("C", "B"), line(convo));
    }

    @Test
    void runNowOnARequestThatNoLongerWaitsIs409() {
        var convo = seed("jf228-run-now-gone", "web");
        busyWith(convo, "A", "B");
        var path = itemPath(convo, "B", "run");
        ConversationQueue.cancel(convo.id, id(convo, "B"));

        assertError(409, "queue_item_gone", GONE, POST(path, "application/json", "{}"));
    }

    // ── Which conversations ──

    @Test
    void aChannelConversationsQueueIsNotTheOperatorsToChange() {
        var convo = seed("jf228-telegram", "telegram");
        busyWith(convo, "A", "B");
        var message = "A telegram conversation's waiting messages are its senders'.";
        var item = itemPath(convo, "B", "");

        assertError(400, "invalid_request", message, POST(item + "/run", "application/json", "{}"));
        assertError(400, "invalid_request", message, POST(item + "/pause", "application/json", "{}"));
        assertError(400, "invalid_request", message, POST(item + "/resume", "application/json", "{}"));
        assertError(400, "invalid_request", message, POST(item + "/move", "application/json", "{}"));
        assertError(400, "invalid_request", message, DELETE(item));
        assertError(400, "invalid_request", message, POST(queuePath(convo) + "/pause", "application/json", "{}"));
        assertError(400, "invalid_request", message, POST(queuePath(convo) + "/resume", "application/json", "{}"));
        assertError(400, "invalid_request", message, DELETE(queuePath(convo)));
        assertEquals(List.of("B"), line(convo), "nothing changed");
        assertEquals("telegram", read(convo).get("channel").getAsString(), "the panel shows no controls for it");
    }

    // ── A Telegram, Slack or WhatsApp conversation's read-only view (JF-690) ──

    /** A member's message on a group chat's line: {@code sender} is the id the channel gives them. */
    private static QueuedMessage fromSender(Conversation convo, String sender, String text) {
        return new QueuedMessage(text, convo.channelType, convo.peerId, convo.agent, false, List.of(), null, false,
                sender);
    }

    private static QueuedMessage fromChat(Conversation convo, String text) {
        return new QueuedMessage(text, "web", "admin", convo.agent);
    }

    @Test
    void aTelegramConversationsReadNumbersEachMessageByTheReplyThatAnswersItAndMarksTheOperatorsOwn() {
        var convo = seed("jf690-read", "telegram");
        ConfigService.set("app.timezone", "Asia/Kuala_Lumpur");
        var at = Clock.fixed(Instant.parse("2026-12-05T07:36:10Z"), ZoneOffset.UTC);
        var running = AppClock.callWith(at, () -> {
            var flag = new AtomicBoolean(false);
            assertTrue(ConversationQueue.tryAcquireOwnership(convo.id,
                    fromSender(convo, "501", "Yes please, hold it under Mei Lin Tan"), flag) >= 0);
            for (var message : List.of(fromSender(convo, "501", "Hi, is the pool open on Sunday?"),
                    fromSender(convo, "501", "Also can we get a baby cot in the room"),
                    fromSender(convo, "502", "Can I move my booking to the 14th?"),
                    fromChat(convo, "Tell Mei Lin the pool closes at 9 pm on Sundays"))) {
                ConversationQueue.tryAcquire(convo.id, message);
            }
            return flag;
        });

        assertEquals(JsonParser.parseString("""
                {"busy":true,"queueSize":4,"stoppable":true,"stopDropsQueue":false,"pending":[
                  {"id":%d,"text":"Hi, is the pool open on Sunday?","attachmentNames":[],"position":1,"paused":false,
                   "queuedAt":"2026-12-05T07:36:10Z","batch":1,"fromChat":false,"senderName":null,"steer":null,"steerRefusal":null,"messageKind":null,"metadata":null},
                  {"id":%d,"text":"Also can we get a baby cot in the room","attachmentNames":[],"position":2,
                   "paused":false,"queuedAt":"2026-12-05T07:36:10Z","batch":1,"fromChat":false,"senderName":null,"steer":null,"steerRefusal":null,"messageKind":null,"metadata":null},
                  {"id":%d,"text":"Can I move my booking to the 14th?","attachmentNames":[],"position":3,"paused":false,
                   "queuedAt":"2026-12-05T07:36:10Z","batch":2,"fromChat":false,"senderName":null,"steer":null,"steerRefusal":null,"messageKind":null,"metadata":null},
                  {"id":%d,"text":"Tell Mei Lin the pool closes at 9 pm on Sundays","attachmentNames":[],"position":4,
                   "paused":false,"queuedAt":"2026-12-05T07:36:10Z","batch":3,"fromChat":true,"senderName":null,"steer":null,"steerRefusal":null,"messageKind":null,"metadata":null}],
                 "clears":0,
                 "running":{"turn":%d,"text":"Yes please, hold it under Mei Lin Tan","attachmentNames":[],
                   "startedAt":"2026-12-05T07:36:10Z","startedBy":null},
                 "limit":20,"channel":"telegram","bot":null,"timezone":"Asia/Kuala_Lumpur","alwaysInterrupt":false,"answered":[],
                 "answeredClearsInMs":null,"interrupted":[]}
                """.formatted(id(convo, "Hi, is the pool open on Sunday?"),
                id(convo, "Also can we get a baby cot in the room"), id(convo, "Can I move my booking to the 14th?"),
                id(convo, "Tell Mei Lin the pool closes at 9 pm on Sundays"),
                ConversationQueue.ownerTurnOf(convo.id, running))), read(convo));
    }

    // ── Who sent each message, and the bot they wait on (JF-889) ──

    /** Queued as a channel's inbound path queues it: under the sender its turn binds. */
    private static QueuedMessage sentBy(Conversation convo, String senderId, @Nullable String name, String text) {
        return DangerousActionGate.withSender(senderId, name,
                () -> new QueuedMessage(text, convo.channelType, convo.peerId, convo.agent));
    }

    private static void bindTelegram(Agent agent, String token, @Nullable String botUsername) {
        Tx.run(() -> {
            var b = new TelegramBinding();
            b.agent = Agent.findById(agent.id);
            b.botToken = token;
            b.telegramUserId = "7708412290";
            b.botUsername = botUsername;
            b.save();
        });
    }

    private static String pendingOf(long id, String text, int position, int batch, boolean fromChat,
                                    @Nullable String senderName) {
        return """
                {"id":%d,"text":"%s","attachmentNames":[],"position":%d,"paused":false,"queuedAt":"2026-12-05T07:36:10Z",
                 "batch":%d,"fromChat":%s,"senderName":%s,"steer":null,"steerRefusal":null,"messageKind":null,"metadata":null}
                """.formatted(id, text, position, batch, fromChat, senderName == null ? "null" : "\"" + senderName + "\"");
    }

    @Test
    void aTelegramConversationsReadNamesEachSenderAsTheChannelSentItAndTheBotItsBindingLearned() {
        var convo = seed("jf889-names", "telegram");
        bindTelegram(convo.agent, "889001:names-token", "HarbourBookingsBot");
        ConfigService.set("app.timezone", "Asia/Kuala_Lumpur");
        var running = AppClock.callWith(Clock.fixed(Instant.parse("2026-12-05T07:36:10Z"), ZoneOffset.UTC), () -> {
            var flag = new AtomicBoolean(false);
            assertTrue(ConversationQueue.tryAcquireOwnership(convo.id,
                    sentBy(convo, "501", "Mei Lin Tan", "Yes please, hold it under Mei Lin Tan"), flag) >= 0);
            for (var message : List.of(sentBy(convo, "501", "Mei Lin Tan", "Hi, is the pool open on Sunday?"),
                    sentBy(convo, "501", "Mei Lin Tan", "Also can we get a baby cot in the room"),
                    sentBy(convo, "502", "Arjun Nair", "Can I move my booking to the 14th?"),
                    fromChat(convo, "Tell Mei Lin the pool closes at 9 pm on Sundays"))) {
                ConversationQueue.tryAcquire(convo.id, message);
            }
            return flag;
        });

        assertEquals(JsonParser.parseString("""
                {"busy":true,"queueSize":4,"stoppable":true,"stopDropsQueue":false,"pending":[%s,%s,%s,%s],
                 "clears":0,
                 "running":{"turn":%d,"text":"Yes please, hold it under Mei Lin Tan","attachmentNames":[],
                   "startedAt":"2026-12-05T07:36:10Z","startedBy":null},
                 "limit":20,"channel":"telegram","bot":"HarbourBookingsBot","timezone":"Asia/Kuala_Lumpur",
                 "alwaysInterrupt":false,"answered":[],"answeredClearsInMs":null,"interrupted":[]}
                """.formatted(
                pendingOf(id(convo, "Hi, is the pool open on Sunday?"), "Hi, is the pool open on Sunday?", 1, 1,
                        false, "Mei Lin Tan"),
                pendingOf(id(convo, "Also can we get a baby cot in the room"), "Also can we get a baby cot in the room",
                        2, 1, false, "Mei Lin Tan"),
                pendingOf(id(convo, "Can I move my booking to the 14th?"), "Can I move my booking to the 14th?", 3, 2,
                        false, "Arjun Nair"),
                pendingOf(id(convo, "Tell Mei Lin the pool closes at 9 pm on Sundays"),
                        "Tell Mei Lin the pool closes at 9 pm on Sundays", 4, 3, true, null),
                ConversationQueue.ownerTurnOf(convo.id, running))), read(convo));
    }

    @Test
    void aSenderTheChannelNamedBlankAndABotItsBindingHasNotLearnedReadAsNull() {
        var convo = seed("jf889-unnamed", "telegram");
        bindTelegram(convo.agent, "889002:unnamed-token", null);
        busyWith(convo, "A");
        ConversationQueue.tryAcquire(convo.id, sentBy(convo, "503", "   ", "B"));
        ConversationQueue.tryAcquire(convo.id, sentBy(convo, "504", null, "C"));

        var body = read(convo);
        assertEquals(JsonNull.INSTANCE, body.get("bot"));
        var names = new ArrayList<JsonElement>();
        body.getAsJsonArray("pending").forEach(p -> names.add(p.getAsJsonObject().get("senderName")));
        assertEquals(List.of(JsonNull.INSTANCE, JsonNull.INSTANCE), names);
    }

    @Test
    void aMessageFromChatNamesNoSenderEvenWhenItsThreadCarriesOne() {
        var convo = seed("jf889-chat-under-sender", "telegram");
        busyWith(convo, "A");
        ConversationQueue.tryAcquire(convo.id,
                DangerousActionGate.withSender("501", "Mei Lin Tan", () -> fromChat(convo, "mine")));

        var item = read(convo).getAsJsonArray("pending").get(0).getAsJsonObject();
        assertEquals("mine", item.get("text").getAsString());
        assertEquals(JsonNull.INSTANCE, item.get("senderName"));
    }

    @Test
    void aMessageARestartRestoresKeepsItsSendersIdAndName() {
        var convo = seed("jf889-restore", "telegram");
        ConfigService.set("app.timezone", "Asia/Kuala_Lumpur");
        // Linux's clock carries nanoseconds and H2 keeps microseconds, rounding half up: seeding 600 ns past the clock
        // makes this Mac's in-memory times disagree with the stored ones as Jenkins's do.
        AppClock.callWith(Clock.offset(Clock.systemUTC(), Duration.ofNanos(600)), () -> {
            busyWith(convo, "Before the restart");
            ConversationQueue.tryAcquire(convo.id, sentBy(convo, "501", "Mei Lin Tan", "Hi, is the pool open on Sunday?"));
            ConversationQueue.tryAcquire(convo.id, sentBy(convo, "502", "Arjun Nair", "Can I move my booking to the 14th?"));
            return null;
        });
        var rows = Tx.run(() -> {
            List<PendingInbound> found = PendingInbound.find("conversation.id = ?1 ORDER BY id", convo.id).fetch();
            return found.stream().map(r -> List.of(r.senderId, r.senderName, r.createdAt.toString())).toList();
        });
        assertEquals(List.of(List.of("501", "Mei Lin Tan"), List.of("502", "Arjun Nair")),
                rows.stream().map(r -> r.subList(0, 2)).toList(), "each stored row keeps its sender's id and name");

        ConversationQueue.forgetForTest(convo.id);
        busyWith(convo, "Sent since the restart");
        var restored = Tx.run(() -> ConversationQueue.restoreLine(
                PendingInbound.find("conversation.id = ?1 ORDER BY id", convo.id).fetch()));
        assertEquals(List.of("501 Mei Lin Tan", "502 Arjun Nair"),
                restored.stream().map(r -> r.message().senderId() + " " + r.message().senderName()).toList());
        assertNull(ConversationQueue.tryAcquireRestoredLine(convo.id, "telegram", restored),
                "the turn since the restart holds the conversation, so the restored messages wait");

        var pending = read(convo).getAsJsonArray("pending");
        assertEquals(JsonParser.parseString("""
                [{"id":%d,"text":"Hi, is the pool open on Sunday?","attachmentNames":[],"position":1,"paused":false,
                  "queuedAt":"%s","batch":1,"fromChat":false,"senderName":"Mei Lin Tan","steer":null,"steerRefusal":null,
                  "messageKind":null,"metadata":null},
                 {"id":%d,"text":"Can I move my booking to the 14th?","attachmentNames":[],"position":2,"paused":false,
                  "queuedAt":"%s","batch":2,"fromChat":false,"senderName":"Arjun Nair","steer":null,"steerRefusal":null,
                  "messageKind":null,"metadata":null}]
                """.formatted(id(convo, "Hi, is the pool open on Sunday?"), rows.get(0).get(2),
                id(convo, "Can I move my booking to the 14th?"), rows.get(1).get(2))), pending);
    }

    @Test
    void aSlackConversationNamesTheBotByTheNameAuthTestGaveItsBinding() {
        var convo = seed("jf889-slack", "slack");
        Tx.run(() -> {
            var b = new SlackBinding();
            b.agent = Agent.findById(convo.agent.id);
            b.botToken = "jf889-slack-bot-token";
            b.signingSecret = "jf889-signing-secret";
            b.botName = "Harbour Bookings";
            b.save();
        });
        busyWith(convo, "A");
        ConversationQueue.tryAcquire(convo.id, sentBy(convo, "U501", "Mei Lin Tan", "Is breakfast included?"));

        var body = read(convo);
        assertEquals("Harbour Bookings", body.get("bot").getAsString());
        assertEquals("Mei Lin Tan",
                body.getAsJsonArray("pending").get(0).getAsJsonObject().get("senderName").getAsString());
    }

    @Test
    void aWhatsAppConversationNamesItsSenderButNoBotSinceWhatsAppGivesNoUsername() {
        var convo = seed("jf889-whatsapp", "whatsapp");
        Tx.run(() -> {
            var b = new WhatsAppBinding();
            b.agent = Agent.findById(convo.agent.id);
            b.phoneNumberId = "jf889-phone-number-id";
            b.verifiedName = "Harbour Hotel";
            b.save();
        });
        busyWith(convo, "A");
        ConversationQueue.tryAcquire(convo.id, sentBy(convo, "60123456789", "Mei Lin Tan", "Is breakfast included?"));

        var body = read(convo);
        assertEquals(JsonNull.INSTANCE, body.get("bot"));
        assertEquals("Mei Lin Tan",
                body.getAsJsonArray("pending").get(0).getAsJsonObject().get("senderName").getAsString());
    }

    @Test
    void aForumTopicRoutedToAnotherAgentNamesTheBotTheTopicBelongsTo() {
        var group = seed("jf889-topic-group", "telegram");
        bindTelegram(group.agent, "889003:group-token", "HarbourBookingsBot");
        var topic = seed("jf889-topic-agent", "telegram");
        // The override agent has a bot of its own, which this group's topic does not run on.
        bindTelegram(topic.agent, "889004:own-token", "ConciergeBot");
        Tx.run(() -> {
            var override = new TelegramTopicBinding();
            override.binding = TelegramBinding.findByAgent(Agent.findById(group.agent.id));
            override.chatId = "-1001234";
            override.threadId = 7;
            override.agent = Agent.findById(topic.agent.id);
            override.save();
            Conversation c = Conversation.findById(topic.id);
            c.peerId = "-1001234:topic:7";
            c.save();
        });
        var topicConvo = Tx.run(() -> Conversation.<Conversation>findById(topic.id));
        busyWith(topicConvo, "A", "B");

        assertEquals("HarbourBookingsBot", read(topicConvo).get("bot").getAsString());
    }

    @Test
    void aWebConversationNamesNoBotEvenWhenItsAgentHasATelegramBinding() {
        var convo = seed("jf889-web", "web");
        bindTelegram(convo.agent, "889005:web-agent-token", "HarbourBookingsBot");
        busyWith(convo, "A", "B");

        assertEquals(JsonNull.INSTANCE, read(convo).get("bot"));
    }

    @Test
    void cancelOnATelegramConversationTakesTheOperatorsOwnMessageAndASecondCancelIs409() {
        var convo = seed("jf690-cancel-own", "telegram");
        var running = busyWith(convo, "A", "B");
        ConversationQueue.tryAcquire(convo.id, fromChat(convo, "mine"));
        var path = itemPath(convo, "mine", "");

        assertBody("{\"result\":\"done\"}", DELETE(path));
        assertEquals(List.of("B"), line(convo));
        assertFalse(running.get(), "the running reply carries on");
        assertEquals(1, read(convo).get("clears").getAsInt());

        assertError(409, "queue_item_gone", GONE, DELETE(path));
    }

    @Test
    void cancelOnASendersMessageInAWhatsAppConversationIs400AndChangesNothing() {
        var convo = seed("jf690-cancel-guest", "whatsapp");
        busyWith(convo, "A", "B");
        ConversationQueue.tryAcquire(convo.id, fromChat(convo, "mine"));

        assertError(400, "invalid_request", "A whatsapp conversation's waiting messages are its senders'.",
                DELETE(itemPath(convo, "B", "")));
        assertEquals(List.of("B", "mine"), line(convo));
        assertEquals(0, read(convo).get("clears").getAsInt());
    }

    @Test
    void cancelOnAVoiceConversationIs400EvenForAMessageFromChat() {
        var convo = seed("jf690-cancel-voice", "voice");
        busyWith(convo, "A");
        ConversationQueue.tryAcquire(convo.id, fromChat(convo, "mine"));

        assertError(400, "invalid_request", "A voice conversation's waiting messages are its senders'.",
                DELETE(itemPath(convo, "mine", "")));
        assertEquals(List.of("mine"), line(convo));
        assertTrue(read(convo).getAsJsonArray("pending").get(0).getAsJsonObject().get("batch").isJsonNull(),
                "a voice line runs each message as its own turn");
    }

    @Test
    void theOperatorsOwnMessageOnASlackConversationCanBeCanceledButNotRunPausedOrMoved() {
        var convo = seed("jf690-own-controls", "slack");
        busyWith(convo, "A");
        ConversationQueue.tryAcquire(convo.id, fromChat(convo, "mine"));
        var item = itemPath(convo, "mine", "");
        var message = "A slack conversation's waiting messages are its senders'.";

        assertError(400, "invalid_request", message, POST(item + "/run", "application/json", "{}"));
        assertError(400, "invalid_request", message, POST(item + "/pause", "application/json", "{}"));
        assertError(400, "invalid_request", message,
                POST(item + "/move", "application/json", "{\"to\":0,\"order\":[]}"));
        assertEquals(List.of("mine"), line(convo));

        assertBody("{\"result\":\"done\"}", DELETE(item));
        assertEquals(List.of(), line(convo));
    }

    @Test
    void aRequestIdThatIsNoNumberIs400AndChangesNothing() {
        var convo = seed("jf228-bad-item", "web");
        busyWith(convo, "A", "B");
        var item = queuePath(convo) + "/abc";
        var message = "The request id is not a number.";

        assertError(400, "invalid_request", message, POST(item + "/run", "application/json", "{}"));
        assertError(400, "invalid_request", message, POST(item + "/pause", "application/json", "{}"));
        assertError(400, "invalid_request", message, POST(item + "/resume", "application/json", "{}"));
        assertError(400, "invalid_request", message,
                POST(item + "/move", "application/json", "{\"to\":0,\"order\":[]}"));
        assertError(400, "invalid_request", message, DELETE(item));
        assertEquals(List.of("B"), line(convo), "nothing changed");
    }

    @Test
    void anUnknownConversationIs404() {
        var queue = "/api/conversations/999999/queue";

        assertStatus(404, POST(queue + "/1/run", "application/json", "{}"));
        assertStatus(404, POST(queue + "/1/pause", "application/json", "{}"));
        assertStatus(404, POST(queue + "/1/resume", "application/json", "{}"));
        assertStatus(404, POST(queue + "/1/move", "application/json", "{\"to\":0,\"order\":[1]}"));
        assertStatus(404, DELETE(queue + "/1"));
        assertStatus(404, POST(queue + "/pause", "application/json", "{}"));
        assertStatus(404, POST(queue + "/resume", "application/json", "{}"));
        assertStatus(404, DELETE(queue));
    }

    // ── The limit a Chat send meets (D6) ──

    @Test
    void aChatSendWithTwentyWaitingIsRefusedAndQueuesNothing() {
        var convo = seed("jf228-limit", "web");
        busyWith(convo, "A");
        for (int i = 1; i <= 20; i++) ConversationQueue.tryAcquire(convo.id, queued(convo, "Msg " + i));
        var body = "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"one more\"}"
                .formatted(convo.agent.id, convo.id);

        assertError(409, "queue_full", "Not queued: 20 messages are waiting. Cancel or run one first.",
                POST("/api/chat/turn", "application/json", body));

        var pending = read(convo).getAsJsonArray("pending");
        assertEquals(20, pending.size());
        assertEquals("Msg 20", text(pending, 19));
    }

    @Test
    void aChatSendWithNineteenWaitingQueues() {
        var convo = seed("jf228-limit-under", "web");
        busyWith(convo, "A");
        for (int i = 1; i <= 19; i++) ConversationQueue.tryAcquire(convo.id, queued(convo, "Msg " + i));
        var body = "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"the twentieth\"}"
                .formatted(convo.agent.id, convo.id);

        var response = POST("/api/chat/turn", "application/json", body);

        assertIsOk(response);
        assertEquals("queued", JsonParser.parseString(getContent(response)).getAsJsonObject()
                .get("status").getAsString());
        assertEquals("the twentieth", text(read(convo).getAsJsonArray("pending"), 19));
    }

    @Test
    void aSynchronousChatSendWithTwentyWaitingIsRefusedAsTheTurnRouteRefusesIt() {
        var convo = seed("jf228-send-limit", "web");
        busyWith(convo, "A");
        for (int i = 1; i <= 20; i++) ConversationQueue.tryAcquire(convo.id, queued(convo, "Msg " + i));
        var body = "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"one more\"}"
                .formatted(convo.agent.id, convo.id);

        assertError(409, "queue_full", "Not queued: 20 messages are waiting. Cancel or run one first.",
                POST("/api/chat/send", "application/json", body));

        var pending = read(convo).getAsJsonArray("pending");
        assertEquals(20, pending.size());
        assertEquals("Msg 1", text(pending, 0), "nothing was dropped");
        assertEquals("Msg 20", text(pending, 19));
    }

    @Test
    void aSynchronousChatSendWithNineteenWaitingQueues() {
        var convo = seed("jf228-send-under", "web");
        busyWith(convo, "A");
        for (int i = 1; i <= 19; i++) ConversationQueue.tryAcquire(convo.id, queued(convo, "Msg " + i));
        var body = "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"the twentieth\"}"
                .formatted(convo.agent.id, convo.id);

        var response = POST("/api/chat/send", "application/json", body);

        assertIsOk(response);
        assertEquals("Your message has been queued and will be processed shortly.",
                JsonParser.parseString(getContent(response)).getAsJsonObject().get("response").getAsString());
        assertEquals("the twentieth", text(read(convo).getAsJsonArray("pending"), 19));
    }

    @Test
    void aStreamedChatSendWithTwentyWaitingEndsOnACompleteFrameSayingSoAndQueuesNothing() {
        var convo = seed("jf228-stream-limit", "web");
        busyWith(convo, "A");
        for (int i = 1; i <= 20; i++) ConversationQueue.tryAcquire(convo.id, queued(convo, "Msg " + i));
        var body = "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"one more\"}"
                .formatted(convo.agent.id, convo.id);

        var response = POST("/api/chat/stream", "application/json", body);

        assertIsOk(response);
        var frames = frames(getContent(response));
        assertEquals(List.of("init", "complete"), frames.stream().map(f -> f.get("type").getAsString()).toList());
        assertEquals(convo.id.longValue(), frames.getFirst().get("conversationId").getAsLong());
        assertEquals(JsonParser.parseString("""
                {"type":"complete","content":"Not queued: 20 messages are waiting. Cancel or run one first."}
                """), frames.getLast());
        var pending = read(convo).getAsJsonArray("pending");
        assertEquals(20, pending.size());
        assertEquals("Msg 1", text(pending, 0), "nothing was dropped");
        assertEquals("Msg 20", text(pending, 19));
    }

    @Test
    void aStreamedChatSendWithNineteenWaitingEndsOnTheQueuedFrame() {
        var convo = seed("jf228-stream-under", "web");
        busyWith(convo, "A");
        for (int i = 1; i <= 19; i++) ConversationQueue.tryAcquire(convo.id, queued(convo, "Msg " + i));
        var body = "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"the twentieth\"}"
                .formatted(convo.agent.id, convo.id);

        var response = POST("/api/chat/stream", "application/json", body);

        assertIsOk(response);
        assertEquals(JsonParser.parseString("""
                {"type":"complete","content":"Your message has been queued and will be processed shortly."}
                """), frames(getContent(response)).getLast());
        assertEquals("the twentieth", text(read(convo).getAsJsonArray("pending"), 19));
    }

    /** Each {@code data:} frame of an SSE body, in order. */
    private static List<JsonObject> frames(String sse) {
        var out = new ArrayList<JsonObject>();
        for (var event : sse.split("\n\n")) {
            for (var line : event.split("\n")) {
                if (line.startsWith("data: ")) out.add(JsonParser.parseString(line.substring(6)).getAsJsonObject());
            }
        }
        return out;
    }

    @Test
    void aChatSendIntoATelegramConversationWhereOnlyChatSendsWaitDropsTheOldestRatherThanBeRefused() {
        var convo = seed("jf228-channel-limit", "telegram");
        busyWith(convo, "from telegram");
        for (int i = 1; i <= 20; i++) {
            ConversationQueue.tryAcquire(convo.id, new QueuedMessage("Msg " + i, "web", "admin", convo.agent));
        }
        var body = "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"one more\"}"
                .formatted(convo.agent.id, convo.id);

        var response = POST("/api/chat/turn", "application/json", body);

        assertBody("{\"status\":\"queued\",\"conversationId\":%d,\"position\":20}".formatted(convo.id), response);
        var pending = read(convo).getAsJsonArray("pending");
        assertEquals(20, pending.size());
        assertEquals("Msg 2", text(pending, 0), "no Queue panel is offered here, so the oldest goes (JF-228 D6)");
        assertEquals("one more", text(pending, 19));
    }

    private static String text(JsonArray pending, int at) {
        return pending.get(at).getAsJsonObject().get("text").getAsString();
    }

    private static List<String> userRows(Long convId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 AND role = ?2 ORDER BY id", convId,
                    MessageRole.USER.value).fetch();
            return rows.stream().map(m -> m.content).toList();
        });
    }

    /** The requests a stop handed on run on their own thread; their writes must end before the next test. */
    private static void awaitIdle(Long convId) throws InterruptedException {
        for (int i = 0; i < 200 && ConversationQueue.isBusy(convId); i++) Thread.sleep(50);
        assertFalse(ConversationQueue.isBusy(convId), "the requests the stop handed on never finished");
    }
}
