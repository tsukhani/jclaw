import agents.TurnCancellation;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.InterruptedRequest;
import models.Message;
import models.MessageRole;
import models.PendingInbound;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import play.db.jpa.JPA;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.AttachmentService;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Chat's Queue panel past JF-228 (JF-689): Always interrupt, the Interrupted subpanel a stop fills and the answered
 * requests the line keeps for a while, over HTTP and as the queue reads them.
 */
class ApiConversationQueueInterruptTest extends FunctionalTest {

    private final List<Long> used = new ArrayList<>();

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    @AfterEach
    void forget() {
        used.forEach(ConversationQueue::forgetForTest);
    }

    /** {@code modelProvider} names no configured provider: a request handed on fails before reaching any model. */
    private Conversation seed(String agentName, String channelType) {
        var convo = Tx.run(() -> {
            var agent = new Agent();
            agent.name = agentName;
            agent.modelProvider = "jf689-no-provider";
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

    private static AtomicBoolean busyWith(Conversation convo, String first, String... waiting) {
        var flag = new AtomicBoolean(false);
        assertTrue(ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, first), flag) >= 0);
        for (var text : waiting) ConversationQueue.tryAcquire(convo.id, queued(convo, text));
        return flag;
    }

    private static QueuedMessage queued(Conversation convo, String text) {
        return new QueuedMessage(text, convo.channelType, convo.peerId, convo.agent);
    }

    private static QueuedMessage queued(Conversation convo, String text, List<AttachmentService.Input> files) {
        return new QueuedMessage(text, convo.channelType, convo.peerId, convo.agent, files);
    }

    /** The running request's USER row, written as its turn writes it, so a stop leaves a marker under it. */
    private static long writeRequestRow(Conversation convo, String text) {
        long generation = ConversationQueue.currentGeneration(convo.id);
        assertTrue(ConversationQueue.startRequestWrite(convo.id, generation));
        long row = Tx.run(() -> ConversationService.appendUserMessage(Conversation.findById(convo.id), text).id);
        ConversationQueue.endRequestWrite(convo.id, generation, true);
        return row;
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

    /** Each listed interrupted request as "text, for …" or "text, stopped", newest first. */
    private static List<String> interrupted(Conversation convo) {
        var out = new ArrayList<String>();
        for (var item : read(convo).getAsJsonArray("interrupted")) {
            var o = item.getAsJsonObject();
            out.add(o.get("text").getAsString() + (o.get("interruptedFor").isJsonNull()
                    ? ", stopped" : ", for " + o.get("interruptedFor").getAsString()));
        }
        return out;
    }

    private static List<String> answered(JsonArray answered) {
        var out = new ArrayList<String>();
        for (var item : answered) out.add(item.getAsJsonObject().get("text").getAsString());
        return out;
    }

    private static long interruptedId(Conversation convo, String text) {
        return Tx.run(() -> {
            InterruptedRequest row = InterruptedRequest.find("conversation.id = ?1 AND text = ?2", convo.id, text).first();
            return row.id;
        });
    }

    private static String queuePath(Conversation convo) {
        return "/api/conversations/" + convo.id + "/queue";
    }

    private static String interruptedPath(Conversation convo, String text) {
        return queuePath(convo) + "/interrupted/" + interruptedId(convo, text);
    }

    private static void assertBody(String expected, Http.Response response) {
        assertIsOk(response);
        assertEquals(JsonParser.parseString(expected), JsonParser.parseString(getContent(response)));
    }

    private static void assertError(int status, String code, String message, Http.Response response) {
        assertStatus(status, response);
        var body = JsonParser.parseString(getContent(response)).getAsJsonObject();
        assertEquals(code, body.get("code").getAsString());
        assertEquals(message, body.get("message").getAsString());
    }

    private static List<String> userRows(Long convId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 AND role = ?2 ORDER BY id", convId,
                    MessageRole.USER.value).fetch();
            return rows.stream().map(m -> m.content).toList();
        });
    }

    private static long stopMarkerId(Long convId) {
        return Tx.run(() -> {
            Message marker = Message.find("conversation.id = ?1 AND messageKind = ?2", convId,
                    ConversationService.MESSAGE_KIND_STOP_MARKER).first();
            return marker.id;
        });
    }

    private static void awaitIdle(Long convId) throws InterruptedException {
        for (int i = 0; i < 200 && ConversationQueue.isBusy(convId); i++) Thread.sleep(50);
        assertFalse(ConversationQueue.isBusy(convId), "the requests the stop handed on never finished");
    }

    /** Ends the running turn as one that saved its reply ends. */
    private static void answer(Conversation convo) {
        assertTrue(ConversationQueue.commitReplyIfOwner(convo.id, ConversationQueue.currentGeneration(convo.id), null,
                () -> {}));
        ConversationQueue.drain(convo.id);
    }

    /**
     * The {@code conversation.busy} payloads published while {@code write} runs, once it has checked that the
     * conversation stream's queue cue, on which every open tab reads its queue again, went out once with each.
     */
    private static List<Map<String, Object>> cuedBy(Conversation convo, Supplier<Http.Response> write) {
        var response = new AtomicReference<Http.Response>();
        var busy = new AtomicReference<List<Map<String, Object>>>();
        var cues = StreamCues.heardWhile(convo.id, StreamCues.QUEUE,
                () -> busy.set(BusyAnnouncements.heardWhile(convo.id, () -> response.set(write.get()))));
        assertIsOk(response.get());
        assertEquals(StreamCues.times(busy.get().size(), StreamCues.QUEUE), cues,
                "one queue cue for each change: " + busy.get());
        return busy.get();
    }

    private static final String LISTED_NO_MORE = "It's no longer listed: it was queued again or dismissed.";
    private static final String ALWAYS_INTERRUPT_WEB_ONLY = "Always interrupt is offered only on web conversations.";
    private static final String HISTORY_WEB_ONLY = "Only a web conversation keeps answered and interrupted requests.";

    // ── Always interrupt (D9) ──

    @Test
    void alwaysInterruptIsKeptWithTheConversationAndEveryReadSaysSo() {
        var convo = seed("jf689-ai-toggle", "web");
        assertFalse(read(convo).get("alwaysInterrupt").getAsBoolean());

        assertBody("{\"alwaysInterrupt\":true}",
                POST(queuePath(convo) + "/always-interrupt", "application/json", "{\"on\":true}"));
        assertTrue(read(convo).get("alwaysInterrupt").getAsBoolean());
        assertTrue(Tx.run(() -> Conversation.<Conversation>findById(convo.id).alwaysInterrupt));

        assertBody("{\"alwaysInterrupt\":false}",
                POST(queuePath(convo) + "/always-interrupt", "application/json", "{\"on\":false}"));
        assertFalse(read(convo).get("alwaysInterrupt").getAsBoolean());
    }

    @Test
    void alwaysInterruptWithoutOnIs400AndChangesNothing() {
        var convo = seed("jf689-ai-no-on", "web");

        assertError(400, "invalid_request", "on must be true or false.",
                POST(queuePath(convo) + "/always-interrupt", "application/json", "{}"));

        assertFalse(read(convo).get("alwaysInterrupt").getAsBoolean());
    }

    @Test
    void turningAlwaysInterruptOnOrOffHasEveryOpenTabReadTheQueueAgain() {
        var convo = seed("jf689-ai-cue", "web");

        assertEquals(List.of(BusyAnnouncements.busy(convo.id, false)), cuedBy(convo,
                () -> POST(queuePath(convo) + "/always-interrupt", "application/json", "{\"on\":true}")));
        busyWith(convo, "A");
        assertEquals(List.of(BusyAnnouncements.busy(convo.id, true)), cuedBy(convo,
                () -> POST(queuePath(convo) + "/always-interrupt", "application/json", "{\"on\":false}")));
    }

    @Test
    void aChannelConversationIsOfferedNoAlwaysInterruptAndListsNoInterrupted() {
        var convo = seed("jf689-ai-channel", "telegram");

        assertError(400, "invalid_request", ALWAYS_INTERRUPT_WEB_ONLY,
                POST(queuePath(convo) + "/always-interrupt", "application/json", "{\"on\":true}"));
        assertError(400, "invalid_request", HISTORY_WEB_ONLY, DELETE(queuePath(convo) + "/answered"));
        assertError(400, "invalid_request", HISTORY_WEB_ONLY, DELETE(queuePath(convo) + "/interrupted"));
        assertError(400, "invalid_request", HISTORY_WEB_ONLY,
                POST(queuePath(convo) + "/interrupted/1/requeue", "application/json", "{}"));
        assertError(400, "invalid_request", HISTORY_WEB_ONLY, DELETE(queuePath(convo) + "/interrupted/1"));
        ConversationService.setAlwaysInterrupt(convo.id, true);
        busyWith(convo, "from telegram");
        ConversationQueue.stopOperatorTurn(convo.id, "telegram", false);

        var read = read(convo);
        assertFalse(read.get("alwaysInterrupt").getAsBoolean());
        assertEquals(0, read.getAsJsonArray("interrupted").size());
        assertEquals(0L, (long) Tx.run(() -> InterruptedRequest.count("conversation.id = ?1", convo.id)));
    }

    @Test
    void aVoiceConversationIsOfferedNoAlwaysInterruptAndItsStopListsNothing() {
        var convo = seed("jf689-ai-voice", "voice");

        assertError(400, "invalid_request", ALWAYS_INTERRUPT_WEB_ONLY,
                POST(queuePath(convo) + "/always-interrupt", "application/json", "{\"on\":true}"));
        busyWith(convo, "spoken");
        assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(convo.id, "voice", false));

        var read = read(convo);
        assertFalse(read.get("alwaysInterrupt").getAsBoolean());
        assertEquals(0, read.getAsJsonArray("interrupted").size());
        assertEquals(0L, (long) Tx.run(() -> InterruptedRequest.count("conversation.id = ?1", convo.id)));
    }

    @Test
    void aSendIntoATelegramConversationWaitsEvenWithAlwaysInterruptStoredOn() {
        var convo = seed("jf689-ai-channel-send", "telegram");
        var running = busyWith(convo, "from telegram");
        ConversationService.setAlwaysInterrupt(convo.id, true);
        var body = "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"C\"}".formatted(convo.agent.id, convo.id);

        assertIsOk(POST("/api/chat/send", "application/json", body));

        assertFalse(running.get(), "the running reply goes on");
        assertEquals(List.of("C"), line(convo));
        assertEquals(List.of(), interrupted(convo));
    }

    @Test
    void withAlwaysInterruptOnAChatSendStopsTheRunningReplyAndRunsNext() throws InterruptedException {
        var convo = seed("jf689-ai-send", "web");
        var running = busyWith(convo, "A", "B");
        ConversationService.setAlwaysInterrupt(convo.id, true);
        var body = "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"C\"}".formatted(convo.agent.id, convo.id);

        var response = POST("/api/chat/turn", "application/json", body);

        assertBody("{\"status\":\"interrupting\",\"conversationId\":%d}".formatted(convo.id), response);
        assertTrue(running.get(), "A was stopped as Send now stops it");
        assertEquals(List.of("A, for C"), interrupted(convo));
        awaitIdle(convo.id);
        assertEquals(List.of("C", "B"), userRows(convo.id), "C ran first, then B in its place");
        assertEquals(List.of("B", "C"), answered(read(convo).getAsJsonArray("answered")),
                "a drained turn saves the no-provider error as its reply (JF-679), so each was answered");
    }

    @Test
    void withAlwaysInterruptOnASendThroughTheApiStopsTheRunningReplyToo() throws InterruptedException {
        var convo = seed("jf689-ai-send-api", "web");
        var running = busyWith(convo, "A", "B");
        ConversationService.setAlwaysInterrupt(convo.id, true);
        var body = "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"C\"}".formatted(convo.agent.id, convo.id);

        assertIsOk(POST("/api/chat/send", "application/json", body));

        assertTrue(running.get(), "A was stopped as Send now stops it");
        assertEquals(List.of("A, for C"), interrupted(convo));
        awaitIdle(convo.id);
        assertEquals(List.of("C", "B"), userRows(convo.id), "C ran first, then B in its place");
    }

    @Test
    void withAlwaysInterruptOffAChatSendWaitsBehindTheRunningReply() {
        var convo = seed("jf689-ai-off", "web");
        var running = busyWith(convo, "A", "B");
        var body = "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"C\"}".formatted(convo.agent.id, convo.id);

        assertBody("{\"status\":\"queued\",\"conversationId\":%d,\"position\":2}".formatted(convo.id),
                POST("/api/chat/turn", "application/json", body));

        assertFalse(running.get());
        assertEquals(List.of("B", "C"), line(convo));
        assertEquals(List.of(), interrupted(convo));
    }

    @Test
    void withAlwaysInterruptOnASendWithNothingRunningStartsAsAnyOther() throws InterruptedException {
        var convo = seed("jf689-ai-idle", "web");
        ConversationService.setAlwaysInterrupt(convo.id, true);
        var body = "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"C\"}".formatted(convo.agent.id, convo.id);

        assertBody("{\"status\":\"started\",\"conversationId\":%d}".formatted(convo.id),
                POST("/api/chat/turn", "application/json", body));

        awaitIdle(convo.id);
        assertEquals(List.of("C"), userRows(convo.id));
        assertEquals(List.of(), interrupted(convo), "nothing ran, so nothing was stopped");
    }

    @Test
    void withAlwaysInterruptOnASendWithTwentyWaitingIsNotRefusedSinceItNeverWaits() throws InterruptedException {
        var convo = seed("jf689-ai-limit", "web");
        var running = busyWith(convo, "A");
        for (int i = 1; i <= 20; i++) ConversationQueue.tryAcquire(convo.id, queued(convo, "Msg " + i));
        ConversationQueue.setAllPaused(convo.id, true);
        ConversationService.setAlwaysInterrupt(convo.id, true);
        var body = "{\"agentId\": %d, \"conversationId\": %d, \"message\": \"now\"}".formatted(convo.agent.id, convo.id);

        assertBody("{\"status\":\"interrupting\",\"conversationId\":%d}".formatted(convo.id),
                POST("/api/chat/turn", "application/json", body));

        assertTrue(running.get());
        assertEquals(List.of("A, for now"), interrupted(convo));
        awaitIdle(convo.id);
    }

    // ── Interrupted (D1, D2, D3) ──

    @Test
    void runNowListsTheStoppedRequestAsInterruptedForTheOneItRanWithItsStopMarker() throws InterruptedException {
        var convo = seed("jf689-run-now", "web");
        var running = busyWith(convo, "A", "B");
        writeRequestRow(convo, "A");
        var turn = ConversationQueue.ownerTurnOf(convo.id, running);

        assertBody("{\"result\":\"stopped\"}", POST(queuePath(convo) + "/" + id(convo, "B") + "/run",
                "application/json", "{\"turn\":" + turn + "}"));

        InterruptedRequest row = Tx.run(() -> InterruptedRequest.find("conversation.id = ?1", convo.id).first());
        assertEquals(JsonParser.parseString("""
                [{"id":%d,"text":"A","attachmentNames":[],"interruptedFor":"B","interruptedAt":"%s","markerMessageId":%d}]
                """.formatted(row.id, row.interruptedAt, stopMarkerId(convo.id))), read(convo).get("interrupted"));
        awaitIdle(convo.id);
    }

    @Test
    void aPlainStopListsItsRequestAsStoppedNamingNoOther() {
        var convo = seed("jf689-stop", "web");
        var running = busyWith(convo, "A");
        writeRequestRow(convo, "A");
        var turn = ConversationQueue.ownerTurnOf(convo.id, running);

        assertBody("{\"stopped\":true}", POST("/api/conversations/" + convo.id + "/stop", "application/json",
                "{\"turn\":" + turn + "}"));

        var listed = read(convo).getAsJsonArray("interrupted").get(0).getAsJsonObject();
        assertEquals("A", listed.get("text").getAsString());
        assertTrue(listed.get("interruptedFor").isJsonNull());
        assertEquals(stopMarkerId(convo.id), listed.get("markerMessageId").getAsLong());
    }

    @Test
    void aRequestStoppedBeforeItsRowWasWrittenIsListedWithNoMarker() {
        var convo = seed("jf689-stop-unwritten", "web");
        busyWith(convo, "A");

        assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(convo.id, "web", true));

        var listed = read(convo).getAsJsonArray("interrupted").get(0).getAsJsonObject();
        assertEquals("A", listed.get("text").getAsString());
        assertTrue(listed.get("markerMessageId").isJsonNull());
    }

    @Test
    void aStopThatLandsAfterTheReplyWasSavedListsTheRequestAsAnsweredNotInterrupted() {
        var convo = seed("jf689-stop-answered", "web");
        busyWith(convo, "A");
        writeRequestRow(convo, "A");
        Tx.run(() -> ConversationService.appendAssistantMessage(Conversation.findById(convo.id), "the reply", null));

        ConversationQueue.stopOperatorTurn(convo.id, "web", true);

        var read = read(convo);
        assertEquals(0, read.getAsJsonArray("interrupted").size());
        assertEquals(List.of("A"), answered(read.getAsJsonArray("answered")));
    }

    @Test
    void queueAgainPutsItAtTheEndOfTheLineUnpaused() {
        var convo = seed("jf689-requeue", "web");
        busyWith(convo, "A", "B", "C");
        ConversationQueue.setAllPaused(convo.id, true);
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        busyWith(convo, "D");

        var path = interruptedPath(convo, "A") + "/requeue";

        var heard = cuedBy(convo, () -> {
            var response = POST(path, "application/json", "{}");
            assertBody("{\"result\":\"queued\"}", response);
            return response;
        });

        assertEquals(List.of(BusyAnnouncements.busy(convo.id, true)), heard, "every open tab reads the queue again");
        assertEquals(List.of("B (paused)", "C (paused)", "A"), line(convo));
        assertEquals(List.of(), interrupted(convo));
    }

    @Test
    void queueAgainWithNothingRunningStartsItAtOnce() throws InterruptedException {
        var convo = seed("jf689-requeue-start", "web");
        busyWith(convo, "A");
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);

        assertBody("{\"result\":\"started\"}",
                POST(interruptedPath(convo, "A") + "/requeue", "application/json", "{}"));

        awaitIdle(convo.id);
        assertEquals(List.of("A"), userRows(convo.id));
        assertEquals(List.of(), interrupted(convo));
    }

    @Test
    void queueAgainWithTwentyWaitingIs409AndKeepsItListed() {
        var convo = seed("jf689-requeue-full", "web");
        busyWith(convo, "A");
        for (int i = 1; i <= 20; i++) ConversationQueue.tryAcquire(convo.id, queued(convo, "Msg " + i));
        ConversationQueue.setAllPaused(convo.id, true);
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);

        assertError(409, "queue_full", "20 messages are waiting.",
                POST(interruptedPath(convo, "A") + "/requeue", "application/json", "{}"));

        assertEquals(List.of("A, stopped"), interrupted(convo));
        assertEquals(20, read(convo).getAsJsonArray("pending").size());
    }

    @Test
    void queueAgainWithNineteenWaitingQueuesIt() {
        var convo = seed("jf689-requeue-under", "web");
        busyWith(convo, "A");
        for (int i = 1; i <= 19; i++) ConversationQueue.tryAcquire(convo.id, queued(convo, "Msg " + i));
        ConversationQueue.setAllPaused(convo.id, true);
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        busyWith(convo, "running");

        assertBody("{\"result\":\"queued\"}",
                POST(interruptedPath(convo, "A") + "/requeue", "application/json", "{}"));

        var pending = read(convo).getAsJsonArray("pending");
        assertEquals(20, pending.size());
        assertEquals("A", pending.get(19).getAsJsonObject().get("text").getAsString());
    }

    @Test
    void queueAgainOnARequestNoLongerListedIs409() {
        var convo = seed("jf689-requeue-gone", "web");
        busyWith(convo, "A");
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        var path = interruptedPath(convo, "A");
        assertBody("{\"result\":\"done\"}", DELETE(path));

        assertError(409, "queue_item_gone", LISTED_NO_MORE, POST(path + "/requeue", "application/json", "{}"));
    }

    @Test
    void queueAgainThatCannotTakeItOffTheListIs500AndNeitherQueuesNorRunsIt() throws InterruptedException {
        var convo = seed("jf689-requeue-undeletable", "web");
        busyWith(convo, "A");
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        var path = interruptedPath(convo, "A") + "/requeue";
        // A row that references it makes its delete fail, as a database refusing the write would.
        Tx.run(() -> {
            JPA.em().createNativeQuery("CREATE TABLE jf689_hold (request_id BIGINT NOT NULL REFERENCES "
                    + "interrupted_request(id))").executeUpdate();
            JPA.em().createNativeQuery("INSERT INTO jf689_hold VALUES (?1)")
                    .setParameter(1, interruptedId(convo, "A")).executeUpdate();
        });
        try {
            assertError(500, "internal_error",
                    "It could not be taken off the Interrupted list, so it was not queued again.",
                    POST(path, "application/json", "{}"));

            assertEquals(List.of("A, stopped"), interrupted(convo));
            assertEquals(List.of(), line(convo));
            assertFalse(ConversationQueue.isBusy(convo.id), "nothing started");
            assertEquals(0L, (long) Tx.run(() -> PendingInbound.count("conversation.id = ?1", convo.id)));
        } finally {
            Tx.run(() -> JPA.em().createNativeQuery("DROP TABLE IF EXISTS jf689_hold").executeUpdate());
        }

        assertBody("{\"result\":\"started\"}", POST(path, "application/json", "{}"));
        awaitIdle(convo.id);
        assertEquals(List.of("A"), userRows(convo.id), "once it can leave the list, it runs once");
        assertEquals(List.of(), interrupted(convo));
    }

    @Test
    void dismissTakesItOffAndASecondDismissIs409() {
        var convo = seed("jf689-dismiss", "web");
        busyWith(convo, "A");
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        var path = interruptedPath(convo, "A");

        var heard = cuedBy(convo, () -> {
            var response = DELETE(path);
            assertBody("{\"result\":\"done\"}", response);
            return response;
        });

        assertEquals(List.of(BusyAnnouncements.busy(convo.id, false)), heard, "every open tab reads the queue again");
        assertEquals(List.of(), interrupted(convo));
        assertError(409, "queue_item_gone", LISTED_NO_MORE, DELETE(path));
    }

    @Test
    void clearDismissesEveryOneAndSaysHowMany() {
        var convo = seed("jf689-clear", "web");
        busyWith(convo, "A");
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        busyWith(convo, "B");
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        assertEquals(List.of("B, stopped", "A, stopped"), interrupted(convo));
        var path = queuePath(convo) + "/interrupted";

        var heard = cuedBy(convo, () -> {
            var response = DELETE(path);
            assertBody("{\"changed\":2}", response);
            return response;
        });

        assertEquals(List.of(BusyAnnouncements.busy(convo.id, false)), heard, "every open tab reads the queue again");
        assertEquals(List.of(), interrupted(convo));
        var none = cuedBy(convo, () -> {
            var response = DELETE(path);
            assertBody("{\"changed\":0}", response);
            return response;
        });
        assertEquals(List.of(), none, "nothing changed, so no tab is cued");
    }

    @Test
    void clearDeletesTheFilesNoTurnTook() throws IOException {
        var convo = seed("jf689-clear-files", "web");
        noUploads(convo.agent.name);
        var staged = stage(convo.agent.name, "12121212-1111-2222-3333-444444444444", "report.pdf");
        busyWith(convo, "with a file", List.of(staged.input()));
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        assertTrue(Files.exists(staged.file()), "listed, so its upload stays for Queue again");

        assertBody("{\"changed\":1}", DELETE(queuePath(convo) + "/interrupted"));

        assertFalse(Files.exists(staged.file()));
    }

    @Test
    void theStopPastTwentyDeletesTheFilesOfTheOneItDrops() throws IOException {
        var convo = seed("jf689-twenty-files", "web");
        noUploads(convo.agent.name);
        var staged = stage(convo.agent.name, "13131313-1111-2222-3333-444444444444", "first.pdf");
        busyWith(convo, "R1", List.of(staged.input()));
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        for (int i = 2; i <= 20; i++) {
            busyWith(convo, "R" + i);
            ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        }
        assertTrue(Files.exists(staged.file()), "R1 is still one of the last twenty");

        busyWith(convo, "R21");
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);

        assertFalse(Files.exists(staged.file()));
        var kept = new ArrayList<String>();
        for (int i = 21; i >= 2; i--) kept.add("R" + i + ", stopped");
        assertEquals(kept, interrupted(convo), "R1 went, and only R1");
    }

    @Test
    void theLastTwentyAreKeptAndTheOldestGoesFirst() {
        var convo = seed("jf689-twenty", "web");
        var expected = new ArrayList<String>();
        for (int i = 1; i <= 21; i++) {
            busyWith(convo, "R" + i);
            ConversationQueue.stopOperatorTurn(convo.id, "web", true);
            if (i == 20) assertEquals(20, interrupted(convo).size(), "twenty are all kept");
            expected.addFirst("R" + i + ", stopped");
        }

        assertEquals(expected.subList(0, 20), interrupted(convo), "R1 went when R21 came");
    }

    /** How a stop's drop of R1, the oldest of the twenty listed, goes. */
    enum R1Drop {
        /** R1 goes, with its staged files. */
        SUCCEEDS,
        /** R1 goes, but which staged files it was sent with cannot be read. */
        FILES_UNREADABLE,
        /** The database refuses R1's delete, so it stays listed. */
        DELETE_REFUSED
    }

    @ParameterizedTest(name = "handsOnTheNextRequest[r1Drop={0}]")
    @EnumSource(R1Drop.class)
    void aStopPastTwentyCancelsItsTurnAndRunsTheNextRequestHoweverDroppingTheOldestGoes(R1Drop drop)
            throws InterruptedException {
        var convo = seed("jf1019-hand-on", "web");
        long r1 = fillToTheLimit(convo, drop);
        var running = busyWith(convo, "A", "B");

        var stop = stopPastTwenty(convo, running, r1, drop);

        assertTrue(stop.cancelled(), "the stop ran the action that ends its turn's model call");
        assertEquals(warnings(convo, drop), stop.warnings());
        awaitIdle(convo.id);
        assertEquals(List.of("B"), userRows(convo.id), "B ran in A's place");
        assertEquals(listedAfter(drop), interrupted(convo));
    }

    @ParameterizedTest(name = "announcesIdle[r1Drop={0}]")
    @EnumSource(R1Drop.class)
    void aStopPastTwentyWithNothingQueuedCancelsItsTurnAndAnnouncesTheConversationIdleHoweverDroppingTheOldestGoes(
            R1Drop drop) {
        var convo = seed("jf1019-idle", "web");
        long r1 = fillToTheLimit(convo, drop);
        var running = busyWith(convo, "A");
        var stop = new AtomicReference<StopPastTwenty>();

        var heard = BusyAnnouncements.heardWhile(convo.id, () -> stop.set(stopPastTwenty(convo, running, r1, drop)));

        assertTrue(stop.get().cancelled(), "the stop ran the action that ends its turn's model call");
        assertEquals(warnings(convo, drop), stop.get().warnings());
        assertEquals(List.of(BusyAnnouncements.busy(convo.id, false)), heard, "every open tab reads it idle");
        assertFalse(ConversationQueue.isBusy(convo.id));
        assertEquals(listedAfter(drop), interrupted(convo));
    }

    @Test
    void dismissingARequestWhoseFilesCannotBeReadTakesItOffAndLogsItsFilesNotDeleted() {
        var convo = seed("jf1019-dismiss", "web");
        long r1 = InterruptedRequestsFixture.fillToTheLimit(convo, InterruptedRequestsFixture.UNREADABLE_FILES);

        var log = EventLogger.captureMatchingForTest(e -> convo.agent.name.equals(e.agentId()),
                _ -> assertBody("{\"result\":\"done\"}", DELETE(queuePath(convo) + "/interrupted/" + r1)));

        assertEquals(List.of("WARN queue " + convo.agent.name + " " + STAGED_NOT_DELETED), warningsIn(log, convo));
        assertEquals(listedAfter(R1Drop.SUCCEEDS).subList(1, 20), interrupted(convo), "R1 went, and only R1");
    }

    @Test
    void clearingAListHoldingARequestWhoseFilesCannotBeReadTakesEveryOneOffAndLogsItsFilesNotDeleted() {
        var convo = seed("jf1313-clear", "web");
        InterruptedRequestsFixture.fillToTheLimit(convo, InterruptedRequestsFixture.UNREADABLE_FILES);

        var log = EventLogger.captureMatchingForTest(e -> convo.agent.name.equals(e.agentId()),
                _ -> assertBody("{\"changed\":20}", DELETE(queuePath(convo) + "/interrupted")));

        assertEquals(List.of("WARN queue " + convo.agent.name + " " + STAGED_NOT_DELETED), warningsIn(log, convo));
        assertEquals(List.of(), interrupted(convo));
    }

    private static final String STAGED_NOT_DELETED = "Could not delete the staged files of a dismissed request: ";

    /** Whether the stopped turn's cancel action ran, and the warnings of the drop as {@link #warningsIn} reads them. */
    private record StopPastTwenty(boolean cancelled, List<String> warnings) {}

    /** {@link InterruptedRequestsFixture#fillToTheLimit}, R1 seeded for {@code drop}; returns R1's id. */
    private static long fillToTheLimit(Conversation convo, R1Drop drop) {
        return InterruptedRequestsFixture.fillToTheLimit(convo,
                drop == R1Drop.FILES_UNREADABLE ? InterruptedRequestsFixture.UNREADABLE_FILES : null);
    }

    private static StopPastTwenty stopPastTwenty(Conversation convo, AtomicBoolean flag, long r1, R1Drop drop) {
        var stop = new AtomicReference<StopPastTwenty>();
        Runnable run = () -> stop.set(stopPastTwenty(convo, flag));
        if (drop == R1Drop.DELETE_REFUSED) {
            InterruptedRequestsFixture.refusingTheDeleteOf(r1, run);
        } else {
            run.run();
        }
        return stop.get();
    }

    /**
     * The operator's Stop of the turn running on {@code flag}, which waits on its model call: that wait registers the
     * action that ends the call, and only a stop's cancel runs it (JF-894).
     */
    private static StopPastTwenty stopPastTwenty(Conversation convo, AtomicBoolean flag) {
        var cancelled = new CountDownLatch(1);
        try (var _ = TurnCancellation.register(flag, cancelled::countDown)) {
            var log = EventLogger.captureForTest(() -> assertEquals(ConversationQueue.OperatorStop.STOPPED,
                    ConversationQueue.stopOperatorTurn(convo.id, "web", true)));
            return new StopPastTwenty(cancelled.await(1, TimeUnit.SECONDS), warningsIn(log, convo));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /** Each warning that a drop of R1 failed, or its staged files were not deleted, as level, category, agent and prefix. */
    private static List<String> warningsIn(List<EventLogger.Captured> log, Conversation convo) {
        var prefixes = List.of(dropFailedPrefix(convo), STAGED_NOT_DELETED);
        return log.stream().flatMap(e -> prefixes.stream().filter(e.message()::startsWith)
                .map(prefix -> String.join(" ", e.level(), e.category(), e.agentId(), prefix))).toList();
    }

    private static String dropFailedPrefix(Conversation convo) {
        return "Dropping the interrupted requests of conversation %d past the last 20 failed, so they stay listed: "
                .formatted(convo.id);
    }

    private static List<String> warnings(Conversation convo, R1Drop drop) {
        return switch (drop) {
            case SUCCEEDS -> List.of();
            case FILES_UNREADABLE -> List.of("WARN queue " + convo.agent.name + " " + STAGED_NOT_DELETED);
            case DELETE_REFUSED -> List.of("WARN queue null " + dropFailedPrefix(convo));
        };
    }

    /** The list once A's stop listed A and dropped R1, or failed to, newest first. */
    private static List<String> listedAfter(R1Drop drop) {
        var expected = new ArrayList<String>();
        expected.add("A, stopped");
        for (int i = 20; i >= (drop == R1Drop.DELETE_REFUSED ? 1 : 2); i--) expected.add("R" + i + ", stopped");
        return expected;
    }

    @Test
    void aRestartKeepsTheInterruptedAndLosesTheAnswered() {
        var convo = seed("jf689-restart", "web");
        busyWith(convo, "A");
        answer(convo);
        busyWith(convo, "B");
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        assertEquals(List.of("A"), answered(read(convo).getAsJsonArray("answered")));

        ConversationQueue.forgetForTest(convo.id);

        var read = read(convo);
        assertEquals(0, read.getAsJsonArray("answered").size());
        assertEquals(List.of("B, stopped"), interrupted(convo));
    }

    @Test
    void deletingTheConversationDeletesItsInterruptedRequestsAndTheFilesNoTurnTook() throws IOException, InterruptedException {
        var convo = seed("jf689-delete", "web");
        noUploads(convo.agent.name);
        var staged = stage(convo.agent.name, "aaaaaaaa-1111-2222-3333-444444444444", "notes.txt");
        busyWith(convo, "A");
        ConversationQueue.tryAcquire(convo.id, queued(convo, "with a file", List.of(staged.input())));
        ConversationQueue.drain(convo.id);
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        assertEquals(List.of("with a file, stopped"), interrupted(convo));

        assertIsOk(DELETE("/api/conversations/" + convo.id));

        assertEquals(0L, (long) Tx.run(() -> InterruptedRequest.count("conversation.id = ?1", convo.id)));
        assertFalse(existsAfterTenSeconds(staged.file()), "the upload its turn never took went with it");
    }

    /** Whether {@code file} still exists once it is gone or ten seconds have passed, for files deleted off this thread. */
    private static boolean existsAfterTenSeconds(Path file) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (Files.exists(file) && System.nanoTime() < deadline) Thread.sleep(20);
        return Files.exists(file);
    }

    @Test
    void dismissDeletesTheFilesNoTurnTook() throws IOException {
        var convo = seed("jf689-dismiss-files", "web");
        noUploads(convo.agent.name);
        var staged = stage(convo.agent.name, "bbbbbbbb-1111-2222-3333-444444444444", "report.pdf");
        var other = stage(convo.agent.name, "cccccccc-1111-2222-3333-444444444444", "keep.pdf");
        busyWith(convo, "with a file", List.of(staged.input()));

        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        assertTrue(Files.exists(staged.file()), "listed, so its upload stays for Queue again");
        assertBody("{\"result\":\"done\"}", DELETE(interruptedPath(convo, "with a file")));

        assertFalse(Files.exists(staged.file()));
        assertTrue(Files.exists(other.file()), "another request's upload stays");
    }

    @Test
    void queueAgainStagesAgainTheFilesItsTurnHadAlreadyTaken() throws IOException {
        var convo = seed("jf689-requeue-files", "web");
        noUploads(convo.agent.name);
        var id = "dddddddd-1111-2222-3333-444444444444";
        var taken = AgentService.acquireWorkspacePath(convo.agent.name, "attachments/" + convo.id).resolve(id + ".txt");
        Files.createDirectories(taken.getParent());
        Files.writeString(taken, "the file");
        var input = new AttachmentService.Input(id, "notes.txt", "text/plain", 8, "file");
        busyWith(convo, "with a file", List.of(input));
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        busyWith(convo, "running");

        assertBody("{\"result\":\"queued\"}",
                POST(interruptedPath(convo, "with a file") + "/requeue", "application/json", "{}"));

        assertTrue(Files.exists(taken), "the stopped request's own row keeps its file");
        var stagedDir = AgentService.acquireWorkspacePath(convo.agent.name, "attachments/staging");
        List<Path> copies;
        try (Stream<Path> files = Files.list(stagedDir)) {
            copies = files.filter(p -> p.getFileName().toString().endsWith(".txt")).toList();
        }
        assertEquals(1, copies.size());
        assertEquals("the file", Files.readString(copies.getFirst()));
        var fresh = copies.getFirst().getFileName().toString().replace(".txt", "");
        var stored = Tx.run(() -> {
            PendingInbound row = PendingInbound.find("conversation.id = ?1", convo.id).first();
            return row.attachments;
        });
        assertEquals("[{\"attachmentId\":\"" + fresh + "\",\"originalFilename\":\"notes.txt\",\"mimeType\":\"text/plain\","
                + "\"sizeBytes\":8,\"kind\":\"file\"}]", stored);
        assertEquals(List.of("notes.txt"), names(read(convo).getAsJsonArray("pending").get(0).getAsJsonObject()));
    }

    @Test
    void queueAgainOfAClipWithSampledFramesAndATranscodeBesideItStagesTheClipsOwnBytes() throws IOException {
        var convo = seed("jf1041-requeue-clip", "web");
        noUploads(convo.agent.name);
        var id = "17171717-1111-2222-3333-444444444444";
        var clip = conversationFolder(convo).resolve(id + ".mp4");
        Files.createDirectories(clip.getParent());
        Files.writeString(clip, "the clip");
        Files.writeString(clip.resolveSibling(id + ".mp4.llm.mp3"), "the transcode");
        var frame = clip.resolveSibling(id + ".mp4.frames").resolve("2/0.jpg");
        Files.createDirectories(frame.getParent());
        Files.writeString(frame, "a frame");
        stopWithItsFiles(convo, new AttachmentService.Input(id, "clip.mp4", "video/mp4", 8, "video"));

        assertBody("{\"result\":\"queued\"}",
                POST(interruptedPath(convo, "with files") + "/requeue", "application/json", "{}"));

        var staged = stagedFiles(convo.agent.name);
        assertEquals(1, staged.size());
        assertTrue(staged.getFirst().endsWith(".mp4"), staged.getFirst());
        assertEquals("the clip", Files.readString(
                AgentService.acquireWorkspacePath(convo.agent.name, "attachments/staging").resolve(staged.getFirst())));
    }

    @Test
    void aRefusedQueueAgainDeletesTheCopiesItMadeAndKeepsTheFilesItWasSentWith() throws IOException {
        var convo = seed("jf689-requeue-full-files", "web");
        noUploads(convo.agent.name);
        var takenId = "14141414-1111-2222-3333-444444444444";
        var taken = conversationFolder(convo).resolve(takenId + ".txt");
        Files.createDirectories(taken.getParent());
        Files.writeString(taken, "the file");
        var staged = stage(convo.agent.name, "15151515-1111-2222-3333-444444444444", "still-staged.pdf");
        busyWith(convo, "with files",
                List.of(new AttachmentService.Input(takenId, "notes.txt", "text/plain", 8, "file"), staged.input()));
        for (int i = 1; i <= 20; i++) ConversationQueue.tryAcquire(convo.id, queued(convo, "Msg " + i));
        ConversationQueue.setAllPaused(convo.id, true);
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);

        assertError(409, "queue_full", "20 messages are waiting.",
                POST(interruptedPath(convo, "with files") + "/requeue", "application/json", "{}"));

        assertEquals(List.of("15151515-1111-2222-3333-444444444444.pdf"), stagedFiles(convo.agent.name),
                "the copy of notes.txt is deleted, and the upload still staged stays for the next Queue again");
        assertEquals("the file", Files.readString(taken));
        assertEquals(List.of("with files, stopped"), interrupted(convo));
    }

    @Test
    void queueAgainIsRefusedForALinkInTheConversationFolderAndStagesNothing() throws IOException {
        var convo = seed("jf689-requeue-link", "web");
        noUploads(convo.agent.name);
        Path secret = Files.createTempFile("jf689-secret", ".txt");
        try {
            Files.writeString(secret, "outside the workspace");
            var id = "16161616-1111-2222-3333-444444444444";
            var link = conversationFolder(convo).resolve(id + ".txt");
            Files.createDirectories(link.getParent());
            Files.createSymbolicLink(link, secret);
            stopWithItsFiles(convo, new AttachmentService.Input(id, "notes.txt", "text/plain", 8, "file"));

            assertError(422, "queue_file_missing", "Its file \u201cnotes.txt\u201d can no longer be found.",
                    POST(interruptedPath(convo, "with files") + "/requeue", "application/json", "{}"));

            assertEquals(List.of(), stagedFiles(convo.agent.name), "the file the link names is not copied in");
            assertEquals(List.of("with files, stopped"), interrupted(convo));
            assertEquals(List.of(), line(convo));
        } finally {
            Files.deleteIfExists(secret);
        }
    }

    @Test
    void queueAgainIsRefusedForAHardLinkInTheConversationFolderAndStagesNothing() throws IOException {
        var convo = seed("jf689-requeue-hard-link", "web");
        noUploads(convo.agent.name);
        var elsewhere = AgentService.acquireWorkspacePath(convo.agent.name, "jf689-elsewhere.txt");
        Files.createDirectories(elsewhere.getParent());
        Files.writeString(elsewhere, "another file");
        try {
            var id = "17171717-1111-2222-3333-444444444444";
            var link = conversationFolder(convo).resolve(id + ".txt");
            Files.createDirectories(link.getParent());
            Files.createLink(link, elsewhere);
            stopWithItsFiles(convo, new AttachmentService.Input(id, "notes.txt", "text/plain", 8, "file"));

            assertError(422, "queue_file_missing", "Its file \u201cnotes.txt\u201d can no longer be found.",
                    POST(interruptedPath(convo, "with files") + "/requeue", "application/json", "{}"));

            assertEquals(List.of(), stagedFiles(convo.agent.name), "a file that shares its inode is not copied in");
            assertEquals(List.of("with files, stopped"), interrupted(convo));
        } finally {
            Files.deleteIfExists(elsewhere);
        }
    }

    @Test
    void queueAgainWithOneFileGoneIsRefusedAndDeletesTheCopiesItMadeOfTheOthers() throws IOException {
        var convo = seed("jf689-requeue-file-gone", "web");
        noUploads(convo.agent.name);
        var takenId = "18181818-1111-2222-3333-444444444444";
        var taken = conversationFolder(convo).resolve(takenId + ".txt");
        Files.createDirectories(taken.getParent());
        Files.writeString(taken, "the file");
        stopWithItsFiles(convo, new AttachmentService.Input(takenId, "notes.txt", "text/plain", 8, "file"),
                new AttachmentService.Input("19191919-1111-2222-3333-444444444444", "gone.pdf", "application/pdf", 5,
                        "file"));

        assertError(422, "queue_file_missing", "Its file \u201cgone.pdf\u201d can no longer be found.",
                POST(interruptedPath(convo, "with files") + "/requeue", "application/json", "{}"));

        assertEquals(List.of(), stagedFiles(convo.agent.name), "the copy of notes.txt is deleted");
        assertEquals("the file", Files.readString(taken));
        assertEquals(List.of("with files, stopped"), interrupted(convo));
        assertEquals(List.of(), line(convo), "it never runs without a file it was sent with");
    }

    @Test
    void queueAgainWhoseCopyFailsPartwayIs500AndDeletesTheCopiesItMade() throws IOException {
        var convo = seed("jf689-requeue-copy-fails", "web");
        noUploads(convo.agent.name);
        var firstId = "20202020-1111-2222-3333-444444444444";
        var lockedId = "21212121-1111-2222-3333-444444444444";
        var first = conversationFolder(convo).resolve(firstId + ".txt");
        var locked = conversationFolder(convo).resolve(lockedId + ".txt");
        Files.createDirectories(first.getParent());
        Files.writeString(first, "the file");
        Files.writeString(locked, "unreadable");
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
        try {
            stopWithItsFiles(convo, new AttachmentService.Input(firstId, "notes.txt", "text/plain", 8, "file"),
                    new AttachmentService.Input(lockedId, "locked.txt", "text/plain", 10, "file"));

            assertError(500, "internal_error", "Its files could not be copied to send it again.",
                    POST(interruptedPath(convo, "with files") + "/requeue", "application/json", "{}"));

            assertEquals(List.of(), stagedFiles(convo.agent.name), "the copy of notes.txt is deleted");
            assertEquals(List.of("with files, stopped"), interrupted(convo));
            assertEquals(List.of(), line(convo));
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rw-------"));
        }
    }

    /** Stops a request sent with {@code files}, as "with files", and starts another, so a Queue again waits. */
    private static void stopWithItsFiles(Conversation convo, AttachmentService.Input... files) {
        busyWith(convo, "with files", List.of(files));
        ConversationQueue.stopOperatorTurn(convo.id, "web", true);
        busyWith(convo, "running");
    }

    private static Path conversationFolder(Conversation convo) {
        return AgentService.acquireWorkspacePath(convo.agent.name, "attachments/" + convo.id);
    }

    private static List<String> stagedFiles(String agentName) throws IOException {
        var dir = AgentService.acquireWorkspacePath(agentName, "attachments/staging");
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    private static List<String> names(JsonObject item) {
        var out = new ArrayList<String>();
        for (var name : item.getAsJsonArray("attachmentNames")) out.add(name.getAsString());
        return out;
    }

    private record Staged(AttachmentService.Input input, Path file) {}

    /** The agent's uploads as a fresh agent has none: an earlier run of this class in the checkout left its own. */
    private static void noUploads(String agentName) throws IOException {
        var dir = AgentService.acquireWorkspacePath(agentName, "attachments");
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (var p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    private static Staged stage(String agentName, String id, String name) throws IOException {
        var dir = AgentService.acquireWorkspacePath(agentName, "attachments/staging");
        Files.createDirectories(dir);
        var ext = name.substring(name.lastIndexOf('.'));
        var file = Files.writeString(dir.resolve(id + ext), "bytes");
        return new Staged(new AttachmentService.Input(id, name, "application/octet-stream", 5, "file"), file);
    }

    private static AtomicBoolean busyWith(Conversation convo, String first, List<AttachmentService.Input> files) {
        var flag = new AtomicBoolean(false);
        assertTrue(ConversationQueue.tryAcquireOwnership(convo.id, queued(convo, first, files), flag) >= 0);
        return flag;
    }

    // ── Answered (D4, D8) ──

    private static final Instant T0 = Instant.parse("2026-12-05T07:00:00Z");

    private static <T> T at(Instant when, Supplier<T> body) {
        return AppClock.callWith(Clock.fixed(when, ZoneOffset.UTC), body::get);
    }

    @Test
    void answeredRequestsStayWhileAnythingWaitsAndClearTenMinutesAfterTheLineEmpties() {
        var convo = seed("jf689-answered", "web");
        at(T0, () -> busyWith(convo, "A", "B"));
        at(T0, () -> ConversationQueue.setPaused(convo.id, id(convo, "B"), true));
        at(T0.plusSeconds(60), () -> {
            answer(convo);
            return null;
        });

        var during = at(T0.plusSeconds(1800), () -> ConversationQueue.snapshot(convo.id, "web"));
        assertEquals(1, during.answered().size());
        assertEquals("A", during.answered().getFirst().text());
        assertEquals("2026-12-05T07:01:00Z", during.answered().getFirst().answeredAt());
        assertNull(during.answeredClearsInMs(), "something still waits, so they stay");

        at(T0.plusSeconds(1860), () -> ConversationQueue.cancel(convo.id, id(convo, "B")));

        var emptied = at(T0.plusSeconds(1860), () -> ConversationQueue.snapshot(convo.id, "web"));
        assertEquals(600_000L, emptied.answeredClearsInMs());
        var before = at(T0.plusSeconds(1860 + 599), () -> ConversationQueue.snapshot(convo.id, "web"));
        assertEquals(1, before.answered().size());
        assertEquals(1_000L, before.answeredClearsInMs());
        var after = at(T0.plusSeconds(1860 + 600), () -> ConversationQueue.snapshot(convo.id, "web"));
        assertEquals(List.of(), after.answered());
        assertNull(after.answeredClearsInMs());
    }

    @Test
    void aTurnStartingTenMinutesAfterTheLineEmptiedListsNoneAnsweredBeforeThem() {
        var convo = seed("jf689-answered-late-turn", "web");
        at(T0, () -> busyWith(convo, "A"));
        at(T0.plusSeconds(60), () -> {
            answer(convo);
            return null;
        });

        at(T0.plusSeconds(60 + 600), () -> busyWith(convo, "B"));

        var during = at(T0.plusSeconds(60 + 610), () -> ConversationQueue.snapshot(convo.id, "web"));
        assertEquals(List.of(), during.answered(), "no read came in the ten minutes, yet A's time had run out");
        assertNull(during.answeredClearsInMs());
    }

    @Test
    void aTurnStartingInsideTheTenMinutesKeepsThemUntilTheLineEmptiesAgain() {
        var convo = seed("jf689-answered-early-turn", "web");
        at(T0, () -> busyWith(convo, "A"));
        at(T0.plusSeconds(60), () -> {
            answer(convo);
            return null;
        });

        at(T0.plusSeconds(60 + 599), () -> busyWith(convo, "B"));

        var during = at(T0.plusSeconds(60 + 1800), () -> ConversationQueue.snapshot(convo.id, "web"));
        assertEquals(List.of("A"), during.answered().stream().map(ConversationQueue.AnsweredView::text).toList(),
                "B runs, so A stays however long it takes");
        assertNull(during.answeredClearsInMs());
        at(T0.plusSeconds(60 + 1800), () -> {
            answer(convo);
            return null;
        });
        var emptied = at(T0.plusSeconds(60 + 1800 + 599), () -> ConversationQueue.snapshot(convo.id, "web"));
        assertEquals(List.of("B", "A"), emptied.answered().stream().map(ConversationQueue.AnsweredView::text).toList());
        assertEquals(1_000L, emptied.answeredClearsInMs(), "the ten minutes start again when B's turn empties the line");
    }

    @Test
    void aTurnThatEndsWithNoReplySavedIsNotListedAsAnswered() {
        var convo = seed("jf689-no-reply", "web");
        busyWith(convo, "A");
        ConversationQueue.drain(convo.id);
        assertEquals(List.of(), answered(read(convo).getAsJsonArray("answered")), "A's turn ended before any reply");

        busyWith(convo, "B");
        answer(convo);
        assertEquals(List.of("B"), answered(read(convo).getAsJsonArray("answered")));
    }

    @Test
    void removeAnsweredClearsThemAtOnce() {
        var convo = seed("jf689-remove-answered", "web");
        busyWith(convo, "A");
        answer(convo);
        assertEquals(List.of("A"), answered(read(convo).getAsJsonArray("answered")));
        var path = queuePath(convo) + "/answered";

        var heard = cuedBy(convo, () -> {
            var response = DELETE(path);
            assertBody("{\"changed\":1}", response);
            return response;
        });

        assertEquals(List.of(BusyAnnouncements.busy(convo.id, false)), heard, "every open tab reads the queue again");
        assertEquals(0, read(convo).getAsJsonArray("answered").size());
        var none = cuedBy(convo, () -> {
            var response = DELETE(path);
            assertBody("{\"changed\":0}", response);
            return response;
        });
        assertEquals(List.of(), none, "nothing changed, so no tab is cued");
    }

    @Test
    void atMostTwentyAnsweredAreKeptNewestFirst() {
        var convo = seed("jf689-answered-twenty", "web");
        var expected = new ArrayList<String>();
        for (int i = 1; i <= 21; i++) {
            busyWith(convo, "R" + i);
            answer(convo);
            if (i == 20) assertEquals(20, read(convo).getAsJsonArray("answered").size());
            expected.addFirst("R" + i);
        }

        assertEquals(expected.subList(0, 20), answered(read(convo).getAsJsonArray("answered")));
    }
}
