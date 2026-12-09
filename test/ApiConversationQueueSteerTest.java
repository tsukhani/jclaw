import agents.BackgroundCompletion;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AttachmentService;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.TaskRunReports;
import services.Tx;
import services.scrape.ScrapeJobService;
import tools.SubagentSpawnTool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Chat's Steer (JF-205) over HTTP: what {@code POST .../queue/{itemId}/steer} answers for each form and each refusal,
 * and what the Queue panel's read then says about the request.
 */
class ApiConversationQueueSteerTest extends FunctionalTest {

    private static final String RUNNING = "Draft the release notes for v1.1";
    private static final String WAITING = "Use the changelog from main, not the branch";
    private static final String GONE = "It's no longer waiting: it already ran or was canceled.";
    private static final String NO_TURN = "No reply is running, or another one runs now: nothing was steered.";
    private static final String NOT_YOURS =
            "The running reply didn't start from you, so it can't take your message. It runs as its own turn.";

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
    private Conversation seed(String channelType) {
        var convo = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "jf205-" + channelType;
            agent.modelProvider = "jf205-no-provider";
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

    /** {@code running} takes the conversation on a flag the test holds; {@code waiting} waits behind it. */
    private static long busyWith(Conversation convo, QueuedMessage running, QueuedMessage waiting) {
        var flag = new AtomicBoolean(false);
        assertTrue(ConversationQueue.tryAcquireOwnership(convo.id, running, flag) >= 0);
        assertFalse(ConversationQueue.tryAcquire(convo.id, waiting));
        return ConversationQueue.snapshot(convo.id, convo.channelType).running().turn();
    }

    /**
     * A request with {@code ownerInitiated=false}, a guest's trust (JF-148): this test's thread binds no owner, and nor
     * does any web path, so a Chat or voice send carries the same. A turn and a request both made here trust alike;
     * only {@link #ownersRequest} differs from them.
     */
    private static QueuedMessage guestsRequest(Conversation convo, String text) {
        return new QueuedMessage(text, convo.channelType, convo.peerId, convo.agent);
    }

    /**
     * A request with {@code ownerInitiated=true}, the owner's trust, as a Telegram or Slack owner's message the queue's
     * drain binds carries; it differs from {@link #guestsRequest}'s.
     */
    private static QueuedMessage ownersRequest(Conversation convo, String text) {
        return new QueuedMessage(text, convo.channelType, convo.peerId, convo.agent, false, List.of(), null, true,
                null);
    }

    private static String steerPath(Conversation convo) {
        long item = ConversationQueue.snapshot(convo.id, convo.channelType).pending().getFirst().id();
        return "/api/conversations/" + convo.id + "/queue/" + item + "/steer";
    }

    private static Http.Response steer(Conversation convo, String body) {
        return POST(steerPath(convo), "application/json", body);
    }

    /** The waiting request as the Queue panel reads it: its text, its steer and why a Steer would be refused. */
    private static String item(Conversation convo) {
        var response = GET("/api/conversations/" + convo.id + "/queue");
        assertIsOk(response);
        var pending = JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("pending");
        if (pending.isEmpty()) return "(none)";
        var o = pending.get(0).getAsJsonObject();
        return o.get("text").getAsString() + " | steer=" + text(o, "steer") + " | refusal=" + text(o, "steerRefusal")
                + (o.get("paused").getAsBoolean() ? " | paused" : "");
    }

    private static String text(JsonObject o, String field) {
        return o.get(field).isJsonNull() ? "null" : o.get(field).getAsString();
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

    // ── Each form ──

    @Test
    void aRedirectIntoTheNamedTurnIsMarkedAndTheReadSaysSo() {
        var convo = seed("web");
        long turn = busyWith(convo, guestsRequest(convo, RUNNING), guestsRequest(convo, WAITING));
        assertEquals(WAITING + " | steer=null | refusal=null", item(convo));

        assertBody("{\"result\":\"steered\"}", steer(convo, "{\"form\":\"redirect\",\"turn\":" + turn + "}"));

        assertEquals(WAITING + " | steer=redirect | refusal=null", item(convo));
    }

    @Test
    void anAskIsMarkedAndAPausedRequestSteeredIsResumed() {
        var convo = seed("web");
        long turn = busyWith(convo, guestsRequest(convo, RUNNING), guestsRequest(convo, WAITING));
        long item = ConversationQueue.snapshot(convo.id, "web").pending().getFirst().id();
        ConversationQueue.setPaused(convo.id, item, true);
        assertEquals(WAITING + " | steer=null | refusal=null | paused", item(convo));

        assertBody("{\"result\":\"steered\"}", steer(convo, "{\"form\":\"ask\",\"turn\":" + turn + "}"));

        assertEquals(WAITING + " | steer=ask | refusal=null", item(convo));
    }

    @Test
    void steeringAgainChangesTheForm() {
        var convo = seed("web");
        busyWith(convo, guestsRequest(convo, RUNNING), guestsRequest(convo, WAITING));
        assertBody("{\"result\":\"steered\"}", steer(convo, "{\"form\":\"ask\"}"));

        assertBody("{\"result\":\"steered\"}", steer(convo, "{\"form\":\"redirect\"}"));

        assertEquals(WAITING + " | steer=redirect | refusal=null", item(convo));
    }

    // ── After the turn's last model call (D17) ──

    @Test
    void aSteerAfterTheReplyIsSavedIsMissedAndTheRequestStaysInLine() {
        var convo = seed("web");
        var flag = new AtomicBoolean(false);
        long generation = ConversationQueue.tryAcquireOwnership(convo.id, guestsRequest(convo, RUNNING), flag);
        assertFalse(ConversationQueue.tryAcquire(convo.id, guestsRequest(convo, WAITING)));
        assertTrue(ConversationQueue.commitReplyIfOwner(convo.id, generation, flag, () -> {}));

        assertBody("{\"result\":\"missed\"}", steer(convo, "{\"form\":\"redirect\"}"));

        assertEquals(WAITING + " | steer=missed | refusal=null", item(convo));
        assertEquals(List.of(), ConversationQueue.takeSteered(convo.id, flag, _ -> true),
                "a turn that saved its reply takes nothing at a boundary");
    }

    @Test
    void aSteerMarkedBeforeTheReplyIsSavedReadsAsMissedOnceItIs() {
        var convo = seed("web");
        var flag = new AtomicBoolean(false);
        long generation = ConversationQueue.tryAcquireOwnership(convo.id, guestsRequest(convo, RUNNING), flag);
        assertFalse(ConversationQueue.tryAcquire(convo.id, guestsRequest(convo, WAITING)));
        assertBody("{\"result\":\"steered\"}", steer(convo, "{\"form\":\"ask\"}"));

        assertTrue(ConversationQueue.commitReplyIfOwner(convo.id, generation, flag, () -> {}));

        assertEquals(WAITING + " | steer=missed | refusal=null", item(convo));
    }

    @Test
    void whenAnotherTurnStartsTheMissedSteerClearsAndSteerIsOfferedAgain() {
        var convo = seed("web");
        var flag = new AtomicBoolean(false);
        long generation = ConversationQueue.tryAcquireOwnership(convo.id, guestsRequest(convo, RUNNING), flag);
        assertFalse(ConversationQueue.tryAcquire(convo.id, guestsRequest(convo, "Next up")));
        assertFalse(ConversationQueue.tryAcquire(convo.id, guestsRequest(convo, WAITING)));
        long steered = ConversationQueue.snapshot(convo.id, "web").pending().get(1).id();
        assertEquals(ConversationQueue.SteerResult.MARKED,
                ConversationQueue.steer(convo.id, steered, ConversationQueue.SteerForm.ASK, null));
        assertTrue(ConversationQueue.commitReplyIfOwner(convo.id, generation, flag, () -> {}));

        var next = ConversationQueue.drain(convo.id, generation);

        assertEquals(List.of("Next up"), next.stream().map(QueuedMessage::text).toList());
        assertEquals(WAITING + " | steer=null | refusal=null", item(convo));
    }

    // ── Refused ──

    @Test
    void aSteerForATurnThatEndedIsRefusedAndChangesNothing() {
        var convo = seed("web");
        long turn = busyWith(convo, guestsRequest(convo, RUNNING), guestsRequest(convo, WAITING));

        assertError(409, "steer_no_turn", NO_TURN, steer(convo, "{\"form\":\"ask\",\"turn\":" + (turn + 1) + "}"));

        assertEquals(WAITING + " | steer=null | refusal=null", item(convo));
    }

    @Test
    void aSteerWithNothingRunningIsRefused() {
        var convo = seed("web");
        long turn = busyWith(convo, guestsRequest(convo, RUNNING), guestsRequest(convo, WAITING));
        long item = ConversationQueue.snapshot(convo.id, "web").pending().getFirst().id();
        ConversationQueue.setPaused(convo.id, item, true);
        long generation = ConversationQueue.currentGeneration(convo.id);
        assertEquals(List.of(), ConversationQueue.drain(convo.id, generation), "test precondition: nothing runs");

        assertError(409, "steer_no_turn", NO_TURN, steer(convo, "{\"form\":\"redirect\",\"turn\":" + turn + "}"));

        assertEquals(WAITING + " | steer=null | refusal=null | paused", item(convo));
    }

    @Test
    void aRequestWithAttachmentsIsRefusedAndTheReadSaysWhyBeforeTheClick() {
        var convo = seed("web");
        var files = List.of(new AttachmentService.Input("staged-1", "floor-plan.pdf", "application/pdf", 1024L, "file"));
        busyWith(convo, guestsRequest(convo, RUNNING),
                new QueuedMessage(WAITING, convo.channelType, convo.peerId, convo.agent, files));
        assertEquals(WAITING + " | steer=null | refusal=attachments", item(convo));

        assertError(422, "steer_attachments", "A message with attachments can't join a running reply.",
                steer(convo, "{\"form\":\"redirect\"}"));

        assertEquals(WAITING + " | steer=null | refusal=attachments", item(convo));
    }

    @Test
    void aSteerIntoATurnWhoseTrustDiffersIsRefusedAndTheRequestRunsAsItsOwnTurn() {
        var convo = seed("web");
        var flag = new AtomicBoolean(false);
        long generation = ConversationQueue.tryAcquireOwnership(convo.id, ownersRequest(convo, RUNNING), flag);
        assertFalse(ConversationQueue.tryAcquire(convo.id, guestsRequest(convo, WAITING)));
        assertEquals(WAITING + " | steer=null | refusal=not_yours", item(convo));

        assertError(409, "steer_not_yours", NOT_YOURS, steer(convo, "{\"form\":\"ask\"}"));

        assertEquals(WAITING + " | steer=null | refusal=not_yours", item(convo));
        var next = ConversationQueue.drain(convo.id, generation);
        assertEquals(List.of(WAITING), next.stream().map(QueuedMessage::text).toList(), "it runs as its own turn");
    }

    @Test
    void aSteerIntoASubagentResultsTurnIsRefused() {
        var convo = seed("web");
        var wake = new QueuedMessage("[subagent result] the report is ready", convo.channelType, convo.peerId,
                convo.agent, true, List.of());
        busyWith(convo, wake, guestsRequest(convo, WAITING));

        assertError(409, "steer_not_yours", NOT_YOURS, steer(convo, "{\"form\":\"redirect\"}"));
    }

    @Test
    void aSubagentResultWaitingToWakeTheAgentIsNeverSteeredAndKeepsItsPlace() throws Exception {
        var convo = seed("web");
        Long notice = Tx.run(() -> BackgroundCompletion.post(Conversation.findById(convo.id),
                "Subagent completed (report)", SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE,
                "{\"label\":\"Draft the report\",\"status\":\"COMPLETED\"}").id);
        try {
            var flag = new AtomicBoolean(false);
            assertTrue(ConversationQueue.tryAcquireOwnership(convo.id, guestsRequest(convo, RUNNING), flag) >= 0);
            assertFalse(ConversationQueue.tryAcquire(convo.id,
                    QueuedMessage.wake(convo.channelType, convo.peerId, convo.agent, notice)));
            assertFalse(ConversationQueue.tryAcquire(convo.id, guestsRequest(convo, WAITING)));
            var line = lineIds(convo);
            assertEquals(2, line.size(), "test precondition: the wake waits ahead of the request");

            assertError(409, "queue_item_gone", GONE, POST("/api/conversations/" + convo.id + "/queue/"
                    + line.getFirst() + "/steer", "application/json", "{\"form\":\"redirect\"}"));

            assertEquals(List.of(), ConversationQueue.takeSteered(convo.id, flag, _ -> {
                throw new AssertionError("the boundary wrote with nothing steered");
            }));
            assertEquals(line, lineIds(convo), "the wake keeps its place, ahead of the request");
            assertEquals(WAITING + " | steer=null | refusal=null", item(convo));
        } finally {
            BackgroundCompletion.release(convo.id, notice);
        }
    }

    @Test
    void aRequestNoLongerWaitingIsGone() {
        var convo = seed("web");
        busyWith(convo, guestsRequest(convo, RUNNING), guestsRequest(convo, WAITING));
        var path = steerPath(convo);
        long item = ConversationQueue.snapshot(convo.id, "web").pending().getFirst().id();
        assertEquals(ConversationQueue.ItemChange.DONE, ConversationQueue.cancel(convo.id, item));

        assertError(409, "queue_item_gone", GONE, POST(path, "application/json", "{\"form\":\"ask\"}"));
    }

    @Test
    void aFormOtherThanRedirectOrAskIsRefused() {
        var convo = seed("web");
        busyWith(convo, guestsRequest(convo, RUNNING), guestsRequest(convo, WAITING));

        assertError(400, "invalid_request", "form must be redirect or ask.", steer(convo, "{\"form\":\"interrupt\"}"));
        assertError(400, "invalid_request", "form must be redirect or ask.", steer(convo, "{}"));

        assertEquals(WAITING + " | steer=null | refusal=null", item(convo));
    }

    @Test
    void aTelegramConversationOffersNoSteer() {
        var convo = seed("telegram");
        busyWith(convo, guestsRequest(convo, RUNNING), guestsRequest(convo, WAITING));

        assertError(400, "invalid_request", "A telegram conversation's waiting messages are its senders'.",
                steer(convo, "{\"form\":\"ask\"}"));

        assertEquals(WAITING + " | steer=null | refusal=null", item(convo));
    }

    @Test
    void aSteerIntoATurnBeingStoppedIsRefusedSinceItCouldNeverJoin() {
        var convo = seed("web");
        var flag = new AtomicBoolean(false);
        assertTrue(ConversationQueue.tryAcquireOwnership(convo.id, guestsRequest(convo, RUNNING), flag) >= 0);
        assertFalse(ConversationQueue.tryAcquire(convo.id, guestsRequest(convo, WAITING)));
        long turn = ConversationQueue.snapshot(convo.id, "web").running().turn();
        flag.set(true);

        assertError(409, "steer_no_turn", NO_TURN, steer(convo, "{\"form\":\"redirect\",\"turn\":" + turn + "}"));

        assertEquals(WAITING + " | steer=null | refusal=null", item(convo));
    }

    @Test
    void aSteerForAReplyThatEndedWhileOneThatWouldRefuseItRunsSaysWhyAndChangesNothing() {
        var convo = seed("web");
        var wake = new QueuedMessage("", convo.channelType, convo.peerId, convo.agent, true, List.of());
        long running = busyWith(convo, wake, guestsRequest(convo, WAITING));

        assertError(409, "steer_not_yours", NOT_YOURS,
                steer(convo, "{\"form\":\"ask\",\"turn\":" + (running - 1) + "}"));

        assertEquals(WAITING + " | steer=null | refusal=not_yours", item(convo));
    }

    @Test
    void pausingASteeredRequestWithdrawsItsSteerSoNoBoundaryTakesIt() {
        var convo = seed("web");
        var flag = new AtomicBoolean(false);
        assertTrue(ConversationQueue.tryAcquireOwnership(convo.id, guestsRequest(convo, RUNNING), flag) >= 0);
        assertFalse(ConversationQueue.tryAcquire(convo.id, guestsRequest(convo, WAITING)));
        assertBody("{\"result\":\"steered\"}", steer(convo, "{\"form\":\"redirect\"}"));
        long item = ConversationQueue.snapshot(convo.id, "web").pending().getFirst().id();

        assertEquals(ConversationQueue.ItemChange.DONE, ConversationQueue.setPaused(convo.id, item, true));

        assertEquals(WAITING + " | steer=null | refusal=null | paused", item(convo));
        assertEquals(List.of(), ConversationQueue.takeSteered(convo.id, flag, _ -> true));
        assertEquals(WAITING + " | steer=null | refusal=null | paused", item(convo));
    }

    @Test
    void pauseAllWithdrawsEverySteer() {
        var convo = seed("web");
        var flag = new AtomicBoolean(false);
        assertTrue(ConversationQueue.tryAcquireOwnership(convo.id, guestsRequest(convo, RUNNING), flag) >= 0);
        assertFalse(ConversationQueue.tryAcquire(convo.id, guestsRequest(convo, WAITING)));
        assertBody("{\"result\":\"steered\"}", steer(convo, "{\"form\":\"ask\"}"));

        assertEquals(1, ConversationQueue.setAllPaused(convo.id, true));

        assertEquals(WAITING + " | steer=null | refusal=null | paused", item(convo));
        assertEquals(List.of(), ConversationQueue.takeSteered(convo.id, flag, _ -> true));
    }

    @Test
    void aBoundaryWithNothingSteeredTakesNothingAndWritesNothing() {
        var convo = seed("web");
        var flag = new AtomicBoolean(false);
        assertTrue(ConversationQueue.tryAcquireOwnership(convo.id, guestsRequest(convo, RUNNING), flag) >= 0);
        assertFalse(ConversationQueue.tryAcquire(convo.id, guestsRequest(convo, WAITING)));
        int clears = ConversationQueue.snapshot(convo.id, "web").clears();

        var heard = BusyAnnouncements.heardWhile(convo.id, () -> assertEquals(List.of(),
                ConversationQueue.takeSteered(convo.id, flag, _ -> {
                    throw new AssertionError("the boundary wrote with nothing steered");
                })));

        assertEquals(List.of(), heard, "no tab is told to read the line again");
        assertEquals(clears, ConversationQueue.snapshot(convo.id, "web").clears());
        assertEquals(WAITING + " | steer=null | refusal=null", item(convo));
    }

    // ── Who started the running reply (M1-13) ──

    @Test
    void theReadNamesTheTaskWhoseResultTheRunningReplyAnswers() {
        var convo = seed("web");
        Long notice = Tx.run(() -> BackgroundCompletion.post(Conversation.findById(convo.id), "The digest ran.",
                TaskRunReports.MESSAGE_KIND_RESULT, "{\"taskName\":\"Hourly occupancy digest\",\"runId\":7}").id);
        try {
            busyWith(convo, QueuedMessage.wake("web", convo.peerId, convo.agent, notice), guestsRequest(convo, WAITING));

            var running = running(convo);
            assertTrue(running.get("text").isJsonNull());
            assertEquals(JsonParser.parseString("{\"kind\":\"task\",\"name\":\"Hourly occupancy digest\"}"),
                    running.get("startedBy"));
        } finally {
            BackgroundCompletion.release(convo.id, notice);
        }
    }

    @Test
    void theOperatorsOwnRunningRequestNamesNoOneElse() {
        var convo = seed("web");
        busyWith(convo, guestsRequest(convo, RUNNING), guestsRequest(convo, WAITING));

        var running = running(convo);
        assertEquals(RUNNING, running.get("text").getAsString());
        assertTrue(running.get("startedBy").isJsonNull());
    }

    @Test
    void eachKindOfNoticeNamesWhatStartedItsWorkAndANoticeWithNoNameNamesNone() {
        var convo = seed("web");
        var notices = Tx.run(() -> {
            Conversation c = Conversation.findById(convo.id);
            return List.of(
                    BackgroundCompletion.post(c, "Subagent completed (report)", SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE,
                            "{\"label\":\"Draft the report\",\"status\":\"COMPLETED\"}").id,
                    BackgroundCompletion.post(c, "Background scrape job 3 finished", ScrapeJobService.MESSAGE_KIND_COMPLETE,
                            "{\"jobId\":3,\"url\":\"https://example.com/docs\"}").id,
                    BackgroundCompletion.post(c, "Subagent completed (subagent run)",
                            SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE, "{\"label\":\"\"}").id);
        });
        try {
            assertEquals(List.of(new BackgroundCompletion.Origin("subagent", "Draft the report"),
                            new BackgroundCompletion.Origin("scrape", "https://example.com/docs"),
                            new BackgroundCompletion.Origin("subagent", null)),
                    notices.stream().map(BackgroundCompletion::originOf).toList());
        } finally {
            notices.forEach(id -> BackgroundCompletion.release(convo.id, id));
        }
    }

    /** Every waiting message's id in run order, a wake's among them, which the Queue panel's read leaves out. */
    private static List<Long> lineIds(Conversation convo) throws ReflectiveOperationException {
        var queues = ConversationQueue.class.getDeclaredField("queues");
        queues.setAccessible(true);
        var state = ((Map<?, ?>) queues.get(null)).get(convo.id);
        var pending = state.getClass().getDeclaredField("pending");
        pending.setAccessible(true);
        var ids = new ArrayList<Long>();
        synchronized (state) {
            for (var waiting : (List<?>) pending.get(state)) {
                var id = waiting.getClass().getDeclaredField("id");
                id.setAccessible(true);
                ids.add(id.getLong(waiting));
            }
        }
        return ids;
    }

    private static JsonObject running(Conversation convo) {
        var response = GET("/api/conversations/" + convo.id + "/queue");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonObject("running");
    }
}
