import agents.BackgroundCompletion;
import models.Agent;
import models.Conversation;
import models.Message;
import models.PendingInbound;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationQueue.ItemChange;
import services.ConversationQueue.QueuedMessage;
import services.ConversationQueue.Restored;
import services.ConversationQueue.RunNow;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.Tx;
import services.scrape.ScrapeJobService;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/**
 * Chat's Queue panel on the server's line (JF-228): pause, resume, move, cancel and Run now, the limit of 20 a Chat send
 * meets, and the order and pauses a restart keeps. Conversations behind ids 22800 and up exist only in the queue, so a
 * request handed on finds no conversation and its run only releases it. Their requests carry an agent with no id,
 * which the queue stores no row for; a test that seeds a conversation queues under the saved agent, so its rows are
 * stored.
 */
class ConversationQueueLineTest extends UnitTest {

    private Agent agent;
    /** What {@link #web} and {@link #telegram} requests carry: {@link #agent} once the test seeds a conversation. */
    private Agent requestAgent;
    private final List<Long> used = new ArrayList<>();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        agent = Tx.run(() -> {
            var a = new Agent();
            a.name = "queue-line-agent";
            a.modelProvider = "openrouter";
            a.modelId = "gpt-4.1";
            a.save();
            return a;
        });
        requestAgent = new Agent();
        requestAgent.name = agent.name;
    }

    @AfterEach
    void forget() {
        used.forEach(ConversationQueue::forgetForTest);
    }

    private long conversation(long id) {
        used.add(id);
        return id;
    }

    private QueuedMessage web(String text) {
        return new QueuedMessage(text, "web", "admin", requestAgent);
    }

    private QueuedMessage telegram(String text) {
        return new QueuedMessage(text, "telegram", "4242", requestAgent);
    }

    /** A member's message in a Telegram chat; {@link #telegram} names no sender. */
    private QueuedMessage telegramFrom(String text, String sender) {
        return new QueuedMessage(text, "telegram", "4242", requestAgent, false, List.of(), null, false, sender);
    }

    /** {@code first} takes the conversation on a flag the test holds; the rest queue behind it in order. */
    private AtomicBoolean busyWith(long convId, String first, String... queued) {
        var flag = new AtomicBoolean(false);
        assertTrue(ConversationQueue.tryAcquireOwnership(convId, web(first), flag) >= 0);
        for (var text : queued) {
            assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convId, web(text), null));
        }
        return flag;
    }

    private static List<String> line(long convId) {
        return ConversationQueue.snapshot(convId, "web").pending().stream()
                .map(p -> p.text() + (p.paused() ? " (paused)" : "")).toList();
    }

    private static long id(long convId, String text) {
        return ConversationQueue.snapshot(convId, "web").pending().stream().filter(p -> p.text().equals(text))
                .findFirst().orElseThrow().id();
    }

    private static List<Long> ids(long convId) {
        return ConversationQueue.snapshot(convId, "web").pending().stream()
                .map(ConversationQueue.PendingView::id).toList();
    }

    private static List<String> texts(List<QueuedMessage> messages) {
        return messages.stream().map(QueuedMessage::text).toList();
    }

    private static List<Map<String, Object>> heard(long convId, Runnable write) {
        return BusyAnnouncements.heardWhile(convId, write);
    }

    private static List<Map<String, Object>> busy(long convId, boolean busy) {
        return List.of(BusyAnnouncements.busy(convId, busy));
    }

    /** A request handed on runs on a thread of its own, which finds no conversation and releases it. */
    private static void awaitReleased(long convId) {
        AwaitFixture.awaitIdle(convId);
    }

    /** {@code first} runs; then every request in {@code waiting} is paused and the turn ends, leaving them idle. */
    private long idleWithPaused(long convId, String first, String... waiting) {
        busyWith(convId, first, waiting);
        long gen = ConversationQueue.currentGeneration(convId);
        ConversationQueue.setAllPaused(convId, true);
        assertEquals(List.of(), ConversationQueue.drain(convId, gen), "test precondition: nothing runs");
        assertFalse(ConversationQueue.isBusy(convId));
        return gen;
    }

    // ── Pause and resume (Decided 6) ──

    @Test
    void aPausedRequestIsSkippedAndTheLineRunsOnThroughTheUnpausedOnes() {
        long convId = conversation(22800L);
        busyWith(convId, "A", "B", "C", "D");
        long gen = ConversationQueue.currentGeneration(convId);

        assertEquals(ItemChange.DONE, ConversationQueue.setPaused(convId, id(convId, "B"), true));

        assertEquals(List.of("C"), texts(ConversationQueue.drain(convId, gen)));
        assertEquals(List.of("D"), texts(ConversationQueue.drain(convId, gen)));
        assertEquals(List.of(), ConversationQueue.drain(convId, gen), "only a paused request is left");
        assertFalse(ConversationQueue.isBusy(convId), "a paused request never runs by itself");
        assertEquals(List.of("B (paused)"), line(convId));
    }

    @Test
    void aResumedRequestRunsFromThePlaceItKept() {
        long convId = conversation(22801L);
        busyWith(convId, "A", "B", "C", "D");
        long gen = ConversationQueue.currentGeneration(convId);
        ConversationQueue.setPaused(convId, id(convId, "B"), true);
        assertEquals(List.of("C"), texts(ConversationQueue.drain(convId, gen)));

        assertEquals(ItemChange.DONE, ConversationQueue.setPaused(convId, id(convId, "B"), false));

        assertEquals(List.of("B", "D"), line(convId), "B is ahead of D, where it waited before its pause");
        assertEquals(List.of("B"), texts(ConversationQueue.drain(convId, gen)));
    }

    @Test
    void aRequestResumedWhileNothingRunsStartsAtOnce() {
        long convId = conversation(22802L);
        busyWith(convId, "A", "B", "C");
        long gen = ConversationQueue.currentGeneration(convId);
        ConversationQueue.setAllPaused(convId, true);
        assertEquals(List.of(), ConversationQueue.drain(convId, gen));
        assertFalse(ConversationQueue.isBusy(convId));
        long c = id(convId, "C");

        var change = new ItemChange[1];
        var resumed = heard(convId, () -> change[0] = ConversationQueue.setPaused(convId, c, false));

        assertEquals(ItemChange.DONE, change[0]);
        assertEquals(BusyAnnouncements.busy(convId, true), resumed.getFirst(), "C took the conversation: " + resumed);
        assertEquals(List.of("B (paused)"), line(convId), "C was handed a turn; B stays paused");
        awaitReleased(convId);
    }

    @Test
    void pauseAllPausesEveryWaitingRequestAndResumeAllResumesThem() {
        long convId = conversation(22803L);
        busyWith(convId, "A", "B", "C");
        ConversationQueue.setPaused(convId, id(convId, "B"), true);

        assertEquals(1, ConversationQueue.setAllPaused(convId, true), "only C changed");
        assertEquals(List.of("B (paused)", "C (paused)"), line(convId));
        assertEquals(0, ConversationQueue.setAllPaused(convId, true), "nothing left to pause");

        assertEquals(2, ConversationQueue.setAllPaused(convId, false));
        assertEquals(List.of("B", "C"), line(convId));
        assertTrue(ConversationQueue.isBusy(convId), "A still runs");
    }

    @Test
    void pausingARequestThatNoLongerWaitsChangesNothing() {
        long convId = conversation(22804L);
        busyWith(convId, "A", "B");
        long b = id(convId, "B");
        ConversationQueue.drain(convId, ConversationQueue.currentGeneration(convId));

        assertEquals(ItemChange.GONE, ConversationQueue.setPaused(convId, b, true));
        assertEquals(ItemChange.GONE, ConversationQueue.setPaused(conversation(22805L), b, true), "an unknown queue");
        assertEquals(0, ConversationQueue.setAllPaused(conversation(22806L), true));
    }

    // ── Move (Decided 7) ──

    @Test
    void aMoveReordersTheRequestsAndAWaitingAnnounceKeepsItsPlace() {
        long convId = conversation(22807L);
        busyWith(convId, "A", "B");
        ConversationQueue.tryAcquire(convId, new QueuedMessage("", "web", "admin", agent, true));
        ConversationQueue.tryAcquire(convId, web("C"));
        ConversationQueue.tryAcquire(convId, web("D"));

        assertEquals(ItemChange.DONE, ConversationQueue.move(convId, id(convId, "D"), 0, ids(convId)));

        var views = ConversationQueue.snapshot(convId, "web").pending();
        assertEquals(List.of("D", "B", "C"), views.stream().map(ConversationQueue.PendingView::text).toList());
        assertEquals(List.of(1, 3, 4), views.stream().map(ConversationQueue.PendingView::position).toList(),
                "the announce still waits second");
    }

    @Test
    void aMoveReachesTheLastPlaceAndNoFurther() {
        long convId = conversation(22808L);
        busyWith(convId, "A", "B", "C", "D");

        assertEquals(ItemChange.DONE, ConversationQueue.move(convId, id(convId, "B"), 2, ids(convId)));
        assertEquals(List.of("C", "D", "B"), line(convId));

        var seen = ids(convId);
        long c = id(convId, "C");
        assertThrows(IllegalArgumentException.class, () -> ConversationQueue.move(convId, c, 3, seen));
        assertThrows(IllegalArgumentException.class, () -> ConversationQueue.move(convId, c, -1, seen));
        assertEquals(List.of("C", "D", "B"), line(convId));
    }

    @Test
    void aMoveAgainstALineAnotherTabChangedMovesNothing() {
        long convId = conversation(22809L);
        busyWith(convId, "A", "B", "C");
        var seen = ids(convId);
        ConversationQueue.tryAcquire(convId, web("D"));

        assertEquals(ItemChange.LINE_CHANGED, ConversationQueue.move(convId, id(convId, "C"), 0, seen));
        assertEquals(List.of("B", "C", "D"), line(convId));
        assertEquals(ItemChange.LINE_CHANGED, ConversationQueue.move(convId, id(convId, "C"), 0, seen.reversed()));
        assertEquals(ItemChange.GONE, ConversationQueue.move(convId, 1L, 0, ids(convId)));
    }

    // ── Cancel (Decided 8) ──

    @Test
    void cancelRemovesOneRequestAndTheRunningReplyCarriesOn() {
        long convId = conversation(22810L);
        var running = busyWith(convId, "A", "B", "C");
        long b = id(convId, "B");

        assertEquals(ItemChange.DONE, ConversationQueue.cancel(convId, b));

        assertEquals(List.of("C"), line(convId));
        assertFalse(running.get(), "A was not stopped");
        assertTrue(ConversationQueue.isBusy(convId));
        assertEquals(1, ConversationQueue.snapshot(convId, "web").clears(), "the page drops B at once");
        assertEquals(ItemChange.GONE, ConversationQueue.cancel(convId, b));
    }

    @Test
    void cancelDeletesTheStoredRowSoARestartCannotRunIt() {
        var convo = seedWeb();
        used.add(convo.id);
        busyWith(convo.id, "A", "B", "C");

        ConversationQueue.cancel(convo.id, id(convo.id, "B"));

        assertEquals(List.of("C"), storedTexts(convo.id));
    }

    @Test
    void clearAllRemovesEveryWaitingRequestPausedOnesIncluded() {
        long convId = conversation(22811L);
        var running = busyWith(convId, "A", "B", "C");
        ConversationQueue.setPaused(convId, id(convId, "B"), true);

        assertEquals(2, ConversationQueue.clearWaiting(convId, null, null));

        assertEquals(List.of(), line(convId));
        assertFalse(running.get());
    }

    // ── Run now (Decided 3, D7, Notes 1) ──

    @Test
    void runNowStopsTheNamedTurnAndTheRequestRunsNextWithTheRestInOrderBehindIt() {
        long convId = conversation(22812L);
        var running = busyWith(convId, "A", "B", "C", "D");
        var turn = ConversationQueue.ownerTurnOf(convId, running);

        long d = id(convId, "D");
        var result = new RunNow[1];
        var logged = EventLogger.captureForTest(() -> result[0] = ConversationQueue.runNow(convId, "web", d, turn));

        assertEquals(RunNow.STOPPED, result[0]);
        assertTrue(running.get(), "A's turn was stopped, as Stop stops it");
        assertEquals(List.of("B", "C"), line(convId), "D was handed the conversation; nothing was dropped");
        assertEquals(List.of(new EventLogger.Captured("INFO", "queue", "queue-line-agent", "web",
                        "Run now stopped the turn in conversation 22812 to run a waiting request next", null)),
                logged.stream().filter(e -> e.category().equals("queue")).toList());
    }

    @Test
    void runNowThatStopsNothingLogsNoStop() {
        long convId = conversation(22845L);
        busyWith(convId, "A", "B", "C");
        long c = id(convId, "C");

        var logged = EventLogger.captureForTest(() -> assertEquals(RunNow.PROMOTED,
                ConversationQueue.runNow(convId, "web", c, null)));

        assertEquals(List.of(), logged.stream().filter(e -> e.category().equals("queue")).toList());
    }

    @Test
    void runNowNamingATurnThatEndedStopsNothingAndPutsTheRequestFirst() {
        long convId = conversation(22813L);
        var ended = busyWith(convId, "A", "B", "C", "D");
        var turn = ConversationQueue.ownerTurnOf(convId, ended);
        long gen = ConversationQueue.currentGeneration(convId);
        assertEquals(List.of("B"), texts(ConversationQueue.drain(convId, gen)));
        var bRuns = ConversationQueue.ownerCancel(convId, gen);

        assertEquals(RunNow.PROMOTED, ConversationQueue.runNow(convId, "web", id(convId, "D"), turn));

        assertFalse(bRuns.get(), "B's turn is not the one named");
        assertEquals(List.of("D", "C"), line(convId));
        assertEquals(List.of("D"), texts(ConversationQueue.drain(convId, gen)));
    }

    @Test
    void runNowOnAPausedRequestClearsItsPause() {
        long convId = conversation(22814L);
        busyWith(convId, "A", "B", "C");
        ConversationQueue.setPaused(convId, id(convId, "C"), true);

        assertEquals(RunNow.PROMOTED, ConversationQueue.runNow(convId, "web", id(convId, "C"), null));

        assertEquals(List.of("C", "B"), line(convId));
    }

    @Test
    void runNowWhileNothingRunsStartsTheRequestAtOnce() {
        long convId = conversation(22815L);
        busyWith(convId, "A", "B", "C");
        long gen = ConversationQueue.currentGeneration(convId);
        ConversationQueue.setAllPaused(convId, true);
        ConversationQueue.drain(convId, gen);
        long c = id(convId, "C");

        var result = new RunNow[1];
        var started = heard(convId, () -> result[0] = ConversationQueue.runNow(convId, "web", c, 42L));

        assertEquals(RunNow.STARTED, result[0]);
        assertEquals(BusyAnnouncements.busy(convId, true), started.getFirst(), "C took the conversation: " + started);
        assertEquals(List.of("B (paused)"), line(convId));
        awaitReleased(convId);
    }

    @Test
    void runNowOnARequestThatNoLongerWaitsChangesNothing() {
        long convId = conversation(22816L);
        var running = busyWith(convId, "A", "B");
        var turn = ConversationQueue.ownerTurnOf(convId, running);

        assertEquals(RunNow.GONE, ConversationQueue.runNow(convId, "web", 7L, turn));
        assertFalse(running.get());
        assertEquals(RunNow.GONE, ConversationQueue.runNow(conversation(22817L), "web", 7L, turn));
    }

    // ── Stop with paused requests waiting ──

    @Test
    void aStopRunsTheNextUnpausedRequestAndKeepsThePausedOnes() {
        long convId = conversation(22818L);
        busyWith(convId, "A", "B", "C");
        ConversationQueue.setPaused(convId, id(convId, "B"), true);

        assertTrue(ConversationQueue.stop(convId));

        assertEquals(List.of("B (paused)"), line(convId), "C took the conversation; B was kept, not dropped");
    }

    @Test
    void aStopWithOnlyPausedRequestsWaitingReleasesTheConversationAndKeepsThem() {
        long convId = conversation(22819L);
        busyWith(convId, "A", "B");
        ConversationQueue.setPaused(convId, id(convId, "B"), true);

        assertTrue(ConversationQueue.stop(convId));

        assertFalse(ConversationQueue.isBusy(convId));
        assertEquals(List.of("B (paused)"), line(convId));
        assertNull(ConversationQueue.snapshot(convId, "web").running());
    }

    // ── Every tab in step (Notes 5): each write has every tab open on the conversation read the queue again ──

    @Test
    void aPauseOrResumeWhileATurnRunsTellsEveryTabTheConversationIsBusy() {
        long convId = conversation(22830L);
        busyWith(convId, "A", "B", "C");
        long b = id(convId, "B");

        assertEquals(busy(convId, true), heard(convId, () -> ConversationQueue.setPaused(convId, b, true)));
        assertEquals(busy(convId, true), heard(convId, () -> ConversationQueue.setPaused(convId, b, false)));
        assertEquals(List.of(), heard(convId, () -> ConversationQueue.setPaused(convId, 7L, true)), "gone: nothing to say");
    }

    @Test
    void aPauseWhileNothingRunsSaysIdleAndAResumeThatStartsTheRequestSaysBusyFirst() {
        long convId = conversation(22831L);
        idleWithPaused(convId, "A", "B");
        long b = id(convId, "B");

        assertEquals(busy(convId, false), heard(convId, () -> ConversationQueue.setPaused(convId, b, true)));
        var resumed = heard(convId, () -> ConversationQueue.setPaused(convId, b, false));
        assertEquals(BusyAnnouncements.busy(convId, true), resumed.getFirst(), "B took the conversation: " + resumed);
        awaitReleased(convId);
    }

    @Test
    void pauseAllAndResumeAllTellEveryTabAndOneThatChangesNothingSaysNothing() {
        long convId = conversation(22832L);
        busyWith(convId, "A", "B", "C");

        assertEquals(busy(convId, true), heard(convId, () -> ConversationQueue.setAllPaused(convId, true)));
        assertEquals(List.of(), heard(convId, () -> ConversationQueue.setAllPaused(convId, true)));
        assertEquals(busy(convId, true), heard(convId, () -> ConversationQueue.setAllPaused(convId, false)));
    }

    @Test
    void aMoveTellsEveryTabAndARefusedOneSaysNothing() {
        long convId = conversation(22833L);
        busyWith(convId, "A", "B", "C");
        var seen = ids(convId);
        long c = id(convId, "C");

        assertEquals(busy(convId, true), heard(convId, () -> ConversationQueue.move(convId, c, 0, seen)));
        assertEquals(List.of(), heard(convId, () -> ConversationQueue.move(convId, c, 1, seen)), "the line changed");
        assertEquals(List.of(), heard(convId, () -> ConversationQueue.move(convId, 7L, 0, ids(convId))), "gone");
    }

    @Test
    void aCancelTellsEveryTabWhetherATurnRunsAndAGoneOneSaysNothing() {
        long running = conversation(22834L);
        busyWith(running, "A", "B");
        long b = id(running, "B");
        assertEquals(busy(running, true), heard(running, () -> ConversationQueue.cancel(running, b)));
        assertEquals(List.of(), heard(running, () -> ConversationQueue.cancel(running, b)));

        long idle = conversation(22835L);
        idleWithPaused(idle, "A", "B");
        long paused = id(idle, "B");
        assertEquals(busy(idle, false), heard(idle, () -> ConversationQueue.cancel(idle, paused)));
    }

    @Test
    void runNowTellsEveryTabTheConversationIsBusyInEachOutcome() {
        long promoted = conversation(22836L);
        busyWith(promoted, "A", "B", "C");
        long c = id(promoted, "C");
        assertEquals(busy(promoted, true), heard(promoted, () -> ConversationQueue.runNow(promoted, "web", c, null)));
        assertEquals(List.of(), heard(promoted, () -> ConversationQueue.runNow(promoted, "web", 7L, null)), "gone");

        long started = conversation(22837L);
        idleWithPaused(started, "A", "B");
        long b = id(started, "B");
        var heardStarted = heard(started, () -> ConversationQueue.runNow(started, "web", b, 42L));
        assertEquals(BusyAnnouncements.busy(started, true), heardStarted.getFirst(), "B started: " + heardStarted);
        awaitReleased(started);

        long stopped = conversation(22838L);
        var flag = busyWith(stopped, "A", "B", "C");
        var turn = ConversationQueue.ownerTurnOf(stopped, flag);
        long d = id(stopped, "C");
        var heardStopped = heard(stopped, () -> ConversationQueue.runNow(stopped, "web", d, turn));
        assertEquals(BusyAnnouncements.busy(stopped, true), heardStopped.getFirst(), "C took over: " + heardStopped);
    }

    @Test
    void runNowThatStopsATurnSaysBusyBeforeTheRequestItHandsOnCanSayIdle() {
        long convId = conversation(22850L);
        var flag = busyWith(convId, "A", "B", "C");
        var turn = ConversationQueue.ownerTurnOf(convId, flag);
        long c = id(convId, "C");
        var stopper = Thread.currentThread();
        var handedReleased = new CountDownLatch(1);
        var heard = new CopyOnWriteArrayList<Map<String, Object>>();
        // The stopping thread is held up as it announces, as on a loaded host, for up to the second the request it
        // handed on takes to end on a thread of its own and say so.
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (!NotificationBus.BUS_CONVERSATION_BUSY.equals(type) || !Long.valueOf(convId).equals(data.get("conversationId"))) return;
            if (Thread.currentThread() == stopper) {
                try {
                    handedReleased.await(1, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            heard.add(data);
            if (Thread.currentThread() != stopper) handedReleased.countDown();
        });
        try {
            assertEquals(RunNow.STOPPED, ConversationQueue.runNow(convId, "web", c, turn));
            awaitReleased(convId);
        } finally {
            unsubscribe.run();
        }

        assertEquals(List.of(BusyAnnouncements.busy(convId, true), BusyAnnouncements.busy(convId, false)), heard);
    }

    @Test
    void clearAllOverPausedRequestsWithNothingRunningTellsEveryTabTheConversationIsIdle() {
        long convId = conversation(22839L);
        idleWithPaused(convId, "A", "B", "C");

        var dropped = new int[1];
        assertEquals(busy(convId, false), heard(convId, () -> dropped[0] = ConversationQueue.clearWaiting(convId, null, null)));
        assertEquals(2, dropped[0]);
    }

    // ── What the panel reads ──

    @Test
    void theSnapshotMarksTheRequestTheTurnAnswersAndEachWaitingOnesPause() {
        long convId = conversation(22820L);
        var running = AppClock.callWith(Clock.fixed(Instant.parse("2026-12-05T07:38:48Z"), ZoneOffset.UTC),
                () -> busyWith(convId, "Add the timeline as a table", "Compare these", "Then open a ticket"));
        ConversationQueue.setPaused(convId, id(convId, "Then open a ticket"), true);

        var snapshot = ConversationQueue.snapshot(convId, "web");

        var now = snapshot.running();
        assertNotNull(now);
        assertEquals(ConversationQueue.ownerTurnOf(convId, running), now.turn());
        assertEquals("Add the timeline as a table", now.text());
        assertEquals(List.of(), now.attachmentNames());
        assertEquals("2026-12-05T07:38:48Z", now.startedAt());
        assertEquals(20, snapshot.limit());
        assertEquals(List.of(false, true), snapshot.pending().stream().map(ConversationQueue.PendingView::paused).toList());
        assertEquals(List.of(1, 2), snapshot.pending().stream().map(ConversationQueue.PendingView::position).toList());
    }

    // ── The limit of 20 (D6) ──

    @Test
    void theTwentiethChatSendQueuesAndTheTwentyFirstIsRefusedDroppingNothing() {
        long convId = conversation(22821L);
        busyWith(convId, "A");
        IntStream.range(1, 20).forEach(i -> ConversationQueue.tryAcquire(convId, web("Msg " + i)));
        ConversationQueue.setPaused(convId, id(convId, "Msg 1"), true);

        assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convId, web("Msg 20"), null),
                "the twentieth waits");
        assertEquals(ConversationQueue.QUEUE_FULL, ConversationQueue.tryAcquireOwnership(convId, web("Msg 21"), null),
                "a paused request counts toward the limit");

        assertEquals(20, ConversationQueue.getQueueSize(convId));
        assertEquals("Msg 1 (paused)", line(convId).getFirst(), "nothing was dropped");
        assertEquals("Msg 20", line(convId).getLast());
    }

    @Test
    void aCanceledRequestFreesItsPlace() {
        long convId = conversation(22822L);
        busyWith(convId, "A");
        IntStream.rangeClosed(1, 20).forEach(i -> ConversationQueue.tryAcquire(convId, web("Msg " + i)));
        ConversationQueue.cancel(convId, id(convId, "Msg 7"));

        assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convId, web("Msg 21"), null));
    }

    @Test
    void aSubagentResultArrivingAtTheLimitWaitsAndDropsNoRequest() {
        long convId = conversation(22823L);
        busyWith(convId, "A");
        IntStream.rangeClosed(1, 20).forEach(i -> ConversationQueue.tryAcquire(convId, web("Msg " + i)));

        assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("", "web", "admin", agent, true), null));

        assertEquals(21, ConversationQueue.getQueueSize(convId));
        assertEquals(20, line(convId).size());
        assertEquals("Msg 1", line(convId).getFirst());
    }

    @Test
    void aWebConversationsFullLineDropsNoRequestForAMessageFromAnotherChannel() {
        long convId = conversation(22824L);
        busyWith(convId, "A");
        IntStream.rangeClosed(1, 20).forEach(i -> ConversationQueue.tryAcquire(convId, web("Msg " + i)));
        ConversationQueue.setPaused(convId, id(convId, "Msg 1"), true);

        assertEquals(ConversationQueue.NOT_ACQUIRED,
                ConversationQueue.tryAcquireOwnership(convId, "web", telegram("From elsewhere"), null, null));

        var shown = line(convId);
        assertEquals(21, shown.size());
        assertEquals("Msg 1 (paused)", shown.getFirst(), "the request the operator paused stays");
        assertEquals("From elsewhere", shown.getLast());
    }

    @Test
    void aResultArrivingAtAChannelConversationsFullLineDropsItsOldestMessage() {
        long convId = conversation(22849L);
        assertTrue(ConversationQueue.tryAcquireOwnership(convId, telegram("T0"), new AtomicBoolean()) >= 0);
        IntStream.rangeClosed(1, 20).forEach(i -> ConversationQueue.tryAcquire(convId, telegram("T" + i)));

        assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("", "telegram", "4242", agent, true), null));

        assertEquals(20, ConversationQueue.getQueueSize(convId), "the line stays at the limit");
        var shown = line(convId);
        assertEquals(19, shown.size());
        assertEquals("T2", shown.getFirst(), "T1 was dropped, as JF-245 drops a channel conversation's oldest");
    }

    @Test
    void aChatSendIntoAChannelConversationsFullLineDropsItsOldestMessageRatherThanBeRefused() {
        long convId = conversation(22840L);
        assertTrue(ConversationQueue.tryAcquireOwnership(convId, telegram("T0"), new AtomicBoolean()) >= 0);
        IntStream.rangeClosed(1, 20).forEach(i -> ConversationQueue.tryAcquire(convId, telegram("T" + i)));

        assertEquals(ConversationQueue.NOT_ACQUIRED, fromChat(convId, "telegram", "From Chat"),
                "the Queue panel is not offered here, so a refusal would leave only /queue clear");

        var shown = line(convId);
        assertEquals(20, shown.size());
        assertEquals("T2", shown.getFirst(), "T1 was dropped, as JF-245 drops a channel's oldest");
        assertEquals("From Chat", shown.getLast());
    }

    @Test
    void aChatSendIntoATelegramConversationWhereOnlyChatSendsWaitDropsTheOldestRatherThanBeRefused() {
        long convId = conversation(22843L);
        assertTrue(ConversationQueue.tryAcquireOwnership(convId, telegram("T0"), new AtomicBoolean()) >= 0);
        IntStream.rangeClosed(1, 19)
                .forEach(i -> assertEquals(ConversationQueue.NOT_ACQUIRED, fromChat(convId, "telegram", "Msg " + i)));

        assertEquals(ConversationQueue.NOT_ACQUIRED, fromChat(convId, "telegram", "Msg 20"), "the twentieth waits");
        assertEquals(List.of("Msg 1", "Msg 20"), List.of(line(convId).getFirst(), line(convId).getLast()),
                "nothing was dropped at the limit");
        assertEquals(ConversationQueue.NOT_ACQUIRED, fromChat(convId, "telegram", "Msg 21"),
                "a refusal would leave only /queue clear, since no Queue panel is offered here");

        var shown = line(convId);
        assertEquals(20, shown.size());
        assertEquals("Msg 2", shown.getFirst(), "Msg 1 was dropped, as JF-245 drops a channel conversation's oldest");
        assertEquals("Msg 21", shown.getLast());
    }

    @Test
    void aChannelConversationsFullLineDropsItsOldestMessageNeverTheResultTheAgentWaitsOn() {
        long convId = conversation(22846L);
        assertTrue(ConversationQueue.tryAcquireOwnership(convId, telegram("T0"), new AtomicBoolean()) >= 0);
        assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("", "telegram", "4242", agent, true), null));
        IntStream.rangeClosed(1, 19).forEach(i -> ConversationQueue.tryAcquire(convId, telegram("T" + i)));

        assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convId, telegram("T20"), null));

        assertEquals(20, ConversationQueue.getQueueSize(convId), "the result still waits to wake the agent");
        var shown = line(convId);
        assertEquals(19, shown.size());
        assertEquals("T2", shown.getFirst(), "T1 was dropped, the oldest message");
        assertEquals("T20", shown.getLast());
    }

    @Test
    void aChannelConversationsFullLineDropsAWakeAheadOfAMessageAndSendsItsResultOn() throws InterruptedException {
        var convo = seed("telegram");
        used.add(convo.id);
        assertTrue(ConversationQueue.tryAcquireOwnership(convo.id, telegram("T0"), new AtomicBoolean()) >= 0);
        Long notice = Tx.run(() -> BackgroundCompletion.post(Conversation.findById(convo.id),
                "Scrape job 7 finished: 6 of 6 pages read.", ScrapeJobService.MESSAGE_KIND_COMPLETE, "{}").id);
        var sentOn = new CountDownLatch(1);
        BackgroundCompletion.whenUnread(notice, sentOn::countDown);
        assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convo.id, "telegram",
                QueuedMessage.wake(convo, agent, notice), null, null));
        IntStream.rangeClosed(1, 19).forEach(i -> ConversationQueue.tryAcquire(convo.id, telegram("T" + i)));
        assertEquals(20, ConversationQueue.getQueueSize(convo.id), "test precondition: the wake and nineteen wait");

        assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convo.id, telegram("T20"), null));

        assertEquals(20, ConversationQueue.getQueueSize(convo.id));
        var shown = line(convo.id);
        assertEquals(20, shown.size(), "no message was dropped");
        assertEquals(List.of("T1", "T20"), List.of(shown.getFirst(), shown.getLast()));
        assertTrue(sentOn.await(5, TimeUnit.SECONDS), "the dropped wake's result is sent on");
        assertEquals(Set.of(), BackgroundCompletion.untaken(convo.id));
    }

    /** The operator's send from Chat into a conversation of {@code channel}, as the chat page's turn route queues it. */
    private long fromChat(long convId, String channel, String text) {
        return ConversationQueue.tryAcquireOwnership(convId, channel, web(text), null, null);
    }

    // ── A restart keeps the order and the pauses (D5) ──

    @Test
    void aRestartRestoresTheLineInTheOrderTheOperatorLeftItWithItsPauses() {
        var convo = seedWeb();
        used.add(convo.id);
        busyWith(convo.id, "A", "B", "C", "D");
        ConversationQueue.move(convo.id, id(convo.id, "D"), 0, ids(convo.id));
        ConversationQueue.setPaused(convo.id, id(convo.id, "D"), true);
        ConversationQueue.tryAcquire(convo.id, web("E"));
        assertEquals(List.of("B 1", "C 2", "D 0 paused", "E null"), stored(convo.id),
                "E arrived after the last write, so it has no place stored and is restored behind the rest");

        ConversationQueue.forgetForTest(convo.id);
        var restored = Tx.run(() -> ConversationQueue.restoreLine(rowsOf(convo.id)));
        var started = ConversationQueue.tryAcquireRestoredLine(convo.id, "web", restored);

        assertNotNull(started);
        assertEquals("B", started.message().text(), "the first unpaused request runs; D stays held back");
        assertEquals(List.of("D (paused)", "C", "E"), line(convo.id));
    }

    @Test
    void aRestartAfterOnlyAMoveRestoresTheMovedOrder() {
        var convo = seedWeb();
        used.add(convo.id);
        busyWith(convo.id, "A", "B", "C", "D", "E");
        assertEquals(ItemChange.DONE, ConversationQueue.move(convo.id, id(convo.id, "E"), 1, ids(convo.id)));
        assertEquals(List.of("B 0", "C 2", "D 3", "E 1"), stored(convo.id));

        ConversationQueue.forgetForTest(convo.id);
        var restored = Tx.run(() -> ConversationQueue.restoreLine(rowsOf(convo.id)));
        var started = ConversationQueue.tryAcquireRestoredLine(convo.id, "web", restored);

        assertNotNull(started);
        assertEquals("B", started.message().text());
        assertEquals(List.of("E", "C", "D"), line(convo.id), "E kept the second place it was moved to, not its arrival");
    }

    @Test
    void aRestartAfterARunNowThatPromotedTheRequestRunsItFirst() {
        var convo = seedWeb();
        used.add(convo.id);
        var ended = busyWith(convo.id, "A", "B", "C", "D");
        var turn = ConversationQueue.ownerTurnOf(convo.id, ended);
        long gen = ConversationQueue.currentGeneration(convo.id);
        var handed = ConversationQueue.drain(convo.id, gen);
        assertEquals(List.of("B"), texts(handed));
        // B's run consumes its stored row when it saves B's USER row (ConversationSink); no run happens here.
        ConversationQueue.discardPending(ConversationQueue.pendingIdsOf(handed));
        assertEquals(RunNow.PROMOTED, ConversationQueue.runNow(convo.id, "web", id(convo.id, "D"), turn));
        assertEquals(List.of("C 1", "D 0"), stored(convo.id));

        ConversationQueue.forgetForTest(convo.id);
        var restored = Tx.run(() -> ConversationQueue.restoreLine(rowsOf(convo.id)));
        var started = ConversationQueue.tryAcquireRestoredLine(convo.id, "web", restored);

        assertNotNull(started);
        assertEquals("D", started.message().text(), "Run now's front place outlived the restart");
        assertEquals(List.of("C"), line(convo.id));
    }

    @Test
    void aRestartRestoresTheMessagesSentWhileTheirSendersReplyWentOutInTheOrderSent() {
        var convo = seed("telegram");
        used.add(convo.id);
        long generation = ConversationQueue.tryAcquireOwnership(convo.id, telegramFrom("asked", "u1"), null);
        assertTrue(ConversationQueue.startRequestWrite(convo.id, generation));
        ConversationQueue.endRequestWrite(convo.id, generation, true);
        assertTrue(ConversationQueue.commitReplyIfOwner(convo.id, generation, null, () -> { }));
        ConversationQueue.tryAcquire(convo.id, telegramFrom("X", "u2"));
        for (var text : List.of("M1", "M2")) {
            assertEquals(ConversationQueue.INTERRUPTING, ConversationQueue.tryAcquireOwnership(convo.id, "telegram",
                    telegramFrom(text, "u1"), null, null, false, true));
        }
        assertEquals(List.of("X 2", "M1 0", "M2 1"), stored(convo.id));

        ConversationQueue.forgetForTest(convo.id);
        var restored = Tx.run(() -> ConversationQueue.restoreLine(rowsOf(convo.id)));
        var started = ConversationQueue.tryAcquireRestoredLine(convo.id, "telegram", restored);

        assertNotNull(started);
        assertEquals("M1", started.message().text());
        assertEquals(List.of("M2", "X"), line(convo.id));
    }

    @Test
    void aRestartWithEveryRequestPausedRunsNothing() {
        var convo = seedWeb();
        used.add(convo.id);
        busyWith(convo.id, "A", "B", "C");
        ConversationQueue.setAllPaused(convo.id, true);
        assertEquals(List.of("B 0 paused", "C 1 paused"), stored(convo.id));

        ConversationQueue.forgetForTest(convo.id);
        var restored = Tx.run(() -> ConversationQueue.restoreLine(rowsOf(convo.id)));

        assertNull(ConversationQueue.tryAcquireRestoredLine(convo.id, "web", restored));
        assertFalse(ConversationQueue.isBusy(convo.id));
        assertEquals(List.of("B (paused)", "C (paused)"), line(convo.id));
    }

    @Test
    void aRestartOverTheLimitKeepsEveryChatRequestAPausedOneIncluded() {
        long convId = conversation(22841L);
        busyWith(convId, "Sent since the restart", "Waiting since the restart");
        var queuedAt = Instant.parse("2026-12-05T07:39:05Z");
        var restored = new ArrayList<Restored>();
        restored.add(new Restored(web("R1"), true, queuedAt));
        IntStream.rangeClosed(2, 20).forEach(i -> restored.add(new Restored(web("R" + i), false, queuedAt)));

        assertNull(ConversationQueue.tryAcquireRestoredLine(convId, "web", restored), "a turn holds the conversation");

        var shown = line(convId);
        assertEquals(21, shown.size(), "over the limit until the operator runs or cancels one (D6)");
        assertEquals("R1 (paused)", shown.getFirst());
        assertEquals("Waiting since the restart", shown.getLast());
    }

    @Test
    void aRestartOverTheLimitDropsAChannelConversationsOldestMessages() {
        long convId = conversation(22842L);
        assertTrue(ConversationQueue.tryAcquireOwnership(convId, telegram("T0"), new AtomicBoolean()) >= 0);
        ConversationQueue.tryAcquire(convId, telegram("Since the restart"));
        var queuedAt = Instant.parse("2026-12-05T07:39:05Z");
        var restored = new ArrayList<Restored>();
        IntStream.rangeClosed(1, 20).forEach(i -> restored.add(new Restored(telegram("R" + i), false, queuedAt)));

        assertNull(ConversationQueue.tryAcquireRestoredLine(convId, "telegram", restored));

        var shown = line(convId);
        assertEquals(20, shown.size());
        assertEquals("R2", shown.getFirst());
        assertEquals("Since the restart", shown.getLast());
    }

    @Test
    void aRestartOverTheLimitDropsTheOldestOfATelegramConversationsChatSends() {
        long convId = conversation(22844L);
        assertTrue(ConversationQueue.tryAcquireOwnership(convId, telegram("T0"), new AtomicBoolean()) >= 0);
        ConversationQueue.tryAcquire(convId, web("Since the restart"));
        var queuedAt = Instant.parse("2026-12-05T07:39:05Z");
        var restored = new ArrayList<Restored>();
        IntStream.rangeClosed(1, 20).forEach(i -> restored.add(new Restored(web("R" + i), false, queuedAt)));

        assertNull(ConversationQueue.tryAcquireRestoredLine(convId, "telegram", restored));

        var shown = line(convId);
        assertEquals(20, shown.size(), "no Queue panel is offered there, so nothing would ever shorten the line");
        assertEquals("R2", shown.getFirst());
        assertEquals("Since the restart", shown.getLast());
    }

    @Test
    void aPauseTheDatabaseCannotStoreStillHoldsTheRequestBackAndIsLoggedRatherThanThrown() throws Exception {
        var convo = seedWeb();
        used.add(convo.id);
        busyWith(convo.id, "A", "B", "C");
        long b = id(convo.id, "B");
        // A transaction holding B's stored row makes the store's update wait out H2's lock timeout and fail.
        var holding = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = Thread.ofPlatform().start(() -> Tx.run(() -> {
            JPA.em().createQuery("UPDATE PendingInbound p SET p.queueOrder = 7 WHERE p.id = :id")
                    .setParameter("id", rowsOf(convo.id).getFirst().id).executeUpdate();
            holding.countDown();
            awaitUninterruptibly(release);
        }));
        assertTrue(holding.await(10, TimeUnit.SECONDS), "test precondition: the row is held");
        var change = new ItemChange[1];
        List<EventLogger.Captured> logged;
        try {
            logged = EventLogger.captureForTest(() -> change[0] = ConversationQueue.setPaused(convo.id, b, true));
        } finally {
            release.countDown();
            holder.join();
        }

        assertEquals(ItemChange.DONE, change[0]);
        assertEquals(List.of("B (paused)", "C"), line(convo.id), "the line changed though its store did not");
        var warnings = logged.stream().filter(e -> e.category().equals("queue")).toList();
        assertEquals(1, warnings.size(), "one warning: " + warnings);
        assertEquals("WARN", warnings.getFirst().level());
        var prefix = "Queue order of conversation %d not stored; a restart restores the order before: "
                .formatted(convo.id);
        assertTrue(warnings.getFirst().message().startsWith(prefix), warnings.getFirst().message());
        assertEquals(List.of(false, false), Tx.run(() -> rowsOf(convo.id).stream().map(r -> r.paused).toList()),
                "nothing was stored: a restart restores B unpaused");
    }

    @Test
    void aDroppedRequestsRowsTheDatabaseCannotDeleteAreLoggedAndTheTurnsOwnRowsCommit() {
        var convo = seedWeb();
        used.add(convo.id);
        busyWith(convo.id, "A", "B");
        var pendingIds = Tx.run(() -> rowsOf(convo.id).stream().map(r -> r.id).toList());
        assertEquals(1, pendingIds.size(), "test precondition: B's row is stored");
        var databaseFailure = assertThrows(RuntimeException.class, () -> Tx.run(() -> JPA.em()
                .createNativeQuery("SELECT * FROM pending_inbound_undeletable_in_test").getResultList())).getMessage();

        List<EventLogger.Captured> logged;
        ConversationQueue.failDiscardsForTest(true);
        try {
            // As a turn's transaction does when a stop refused its request row: it has saved rows of its own.
            logged = EventLogger.captureForTest(() -> Tx.run(() -> {
                ConversationService.appendUserMessage(ConversationService.findById(convo.id), "Saved by the turn");
                ConversationQueue.discardPending(pendingIds);
            }));
        } finally {
            ConversationQueue.failDiscardsForTest(false);
        }

        assertEquals(List.of("WARN queue Stored message(s) " + pendingIds + " not deleted; a restart re-queues them: "
                + databaseFailure), logged.stream().map(e -> e.level() + " " + e.category() + " " + e.message()).toList());
        assertEquals(1L, (long) Tx.run(() -> Message.count("conversation.id = ?1 AND content = ?2", convo.id,
                "Saved by the turn")), "the failed delete left the turn's transaction to commit");
        assertEquals(List.of("B"), storedTexts(convo.id), "a restart re-queues the dropped request");
    }

    @Test
    void aDroppedRequestsRowsDeletedInsideACallersTransactionStayDeletedWhenItRollsBack() {
        var convo = seedWeb();
        used.add(convo.id);
        busyWith(convo.id, "A", "B");
        var pendingIds = Tx.run(() -> rowsOf(convo.id).stream().map(r -> r.id).toList());
        assertEquals(1, pendingIds.size(), "test precondition: B's row is stored");

        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            ConversationQueue.discardPending(pendingIds);
            throw new IllegalStateException("the turn failed after the stop");
        }));

        assertEquals("the turn failed after the stop", thrown.getMessage());
        assertEquals(List.of(), storedTexts(convo.id), "a restart cannot re-queue the dropped request");
    }

    @Test
    void aStoreWaitingOnTheDatabaseHoldsUpNoReadOfTheLineAndLandsOnceTheRowIsFree() throws Exception {
        var convo = seedWeb();
        used.add(convo.id);
        busyWith(convo.id, "A", "B", "C");
        long b = id(convo.id, "B");
        var holding = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = Thread.ofPlatform().start(() -> Tx.run(() -> {
            JPA.em().createQuery("UPDATE PendingInbound p SET p.queueOrder = 7 WHERE p.id = :id")
                    .setParameter("id", rowsOf(convo.id).getFirst().id).executeUpdate();
            holding.countDown();
            awaitUninterruptibly(release);
        }));
        assertTrue(holding.await(10, TimeUnit.SECONDS), "test precondition: the row is held");
        var pausing = new Thread[1];
        var shown = new ArrayList<List<String>>();
        var notStored = "Queue order of conversation %d not stored".formatted(convo.id);
        List<EventLogger.Captured> failedWhileHeld;
        try {
            failedWhileHeld = EventLogger.captureMatchingForTest(e -> e.message().startsWith(notStored), _ -> {
                pausing[0] = Thread.ofPlatform().start(() -> ConversationQueue.setPaused(convo.id, b, true));
                // Were the store made under the line's lock, this read would wait out H2's lock timeout behind it.
                AwaitFixture.await().untilAsserted(() -> {
                    shown.add(line(convo.id));
                    assertTrue(shown.getLast().contains("B (paused)"), "the pause never showed in the line: " + shown);
                });
            });
        } finally {
            release.countDown();
            holder.join();
        }
        pausing[0].join();

        assertEquals(List.of("B (paused)", "C"), shown.getLast());
        assertEquals(List.of(), failedWhileHeld, "the line was read while its store still waited on the row");
        assertEquals(List.of(true, false), Tx.run(() -> rowsOf(convo.id).stream().map(r -> r.paused).toList()),
                "the store landed once the row was free");
    }

    @Test
    void aPauseWhoseStoreWaitsOnTheDatabaseTellsEveryTabFirst() throws Exception {
        var convo = seedWeb();
        used.add(convo.id);
        busyWith(convo.id, "A", "B", "C");
        long b = id(convo.id, "B");

        var change = new ItemChange[1];
        cuedWhileTheStoreWaits(convo.id, () -> change[0] = ConversationQueue.setPaused(convo.id, b, true));

        assertEquals(ItemChange.DONE, change[0]);
        assertEquals(List.of("B 0 paused", "C 1"), stored(convo.id), "the store landed once the row was free");
    }

    @Test
    void aRunNowWhoseStoreWaitsOnTheDatabaseTellsEveryTabFirst() throws Exception {
        var convo = seedWeb();
        used.add(convo.id);
        busyWith(convo.id, "A", "B", "C");
        long c = id(convo.id, "C");

        var outcome = new RunNow[1];
        cuedWhileTheStoreWaits(convo.id, () -> outcome[0] = ConversationQueue.runNow(convo.id, "web", c, null));

        assertEquals(RunNow.PROMOTED, outcome[0]);
        assertEquals(List.of("B 1", "C 0"), stored(convo.id), "the store landed once the row was free");
    }

    /**
     * Runs {@code write} while another transaction holds the conversation's first stored row, and asserts every tab is
     * told of it before its store gets the row: the store exists only for a restart, so it holds up nothing else.
     */
    private static void cuedWhileTheStoreWaits(Long convId, Runnable write) throws Exception {
        var holding = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = Thread.ofPlatform().start(() -> Tx.run(() -> {
            JPA.em().createQuery("UPDATE PendingInbound p SET p.queueOrder = 7 WHERE p.id = :id")
                    .setParameter("id", rowsOf(convId).getFirst().id).executeUpdate();
            holding.countDown();
            awaitUninterruptibly(release);
        }));
        assertTrue(holding.await(10, TimeUnit.SECONDS), "test precondition: the row is held");
        var cued = new CountDownLatch(1);
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_BUSY.equals(type) && convId.equals(data.get("conversationId"))) {
                cued.countDown();
            }
        });
        var writing = new Thread[1];
        var notStored = "Queue order of conversation %d not stored".formatted(convId);
        List<EventLogger.Captured> failedWhileHeld;
        try {
            failedWhileHeld = EventLogger.captureMatchingForTest(e -> e.message().startsWith(notStored), _ -> {
                writing[0] = Thread.ofPlatform().start(write);
                try {
                    assertTrue(cued.await(5, TimeUnit.SECONDS), "no tab was told while the store waited on the row");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            });
        } finally {
            release.countDown();
            holder.join();
            unsubscribe.run();
        }
        writing[0].join();
        assertEquals(List.of(), failedWhileHeld, "the tabs were told while the store still waited, not after it gave up");
    }

    @Test
    void aStoreOvertakenByANewerOneLandsNothingSoARestartRestoresTheNewerLine() throws Exception {
        var convo = seedWeb();
        used.add(convo.id);
        busyWith(convo.id, "A", "B", "C");
        long b = id(convo.id, "B");
        long c = id(convo.id, "C");
        // The pause's thread is held in its cue to the tabs, after it took its line and before it stores it.
        var older = new Thread[1];
        var held = new CountDownLatch(1);
        var newerStored = new CountDownLatch(1);
        var unsubscribe = NotificationBus.subscribeEvents((_, _) -> {
            if (Thread.currentThread() != older[0]) return;
            held.countDown();
            awaitUninterruptibly(newerStored);
        });
        try {
            older[0] = Thread.ofPlatform().unstarted(() -> ConversationQueue.setPaused(convo.id, b, true));
            older[0].start();
            assertTrue(held.await(10, TimeUnit.SECONDS), "test precondition: the pause took its line");

            assertEquals(ItemChange.DONE, ConversationQueue.setPaused(convo.id, b, false));
            assertEquals(ItemChange.DONE, ConversationQueue.move(convo.id, c, 0, List.of(b, c)));
            assertEquals(List.of("B 1", "C 0"), stored(convo.id), "test precondition: the newer line landed");
        } finally {
            newerStored.countDown();
            older[0].join();
            unsubscribe.run();
        }

        assertEquals(List.of("B 1", "C 0"), stored(convo.id), "the pause's older line, B paused ahead of C, never landed");
        ConversationQueue.forgetForTest(convo.id);
        var restored = Tx.run(() -> ConversationQueue.restoreLine(rowsOf(convo.id)));
        var started = ConversationQueue.tryAcquireRestoredLine(convo.id, "web", restored);
        assertNotNull(started);
        assertEquals("C", started.message().text());
        assertEquals(List.of("B"), line(convo.id));
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // ── A deleted conversation ──

    @Test
    void deletingAConversationDropsWhatItsQueueHeldPausedRequestsIncluded() {
        var convo = seedWeb();
        used.add(convo.id);
        idleWithPaused(convo.id, "A", "B", "C");

        Tx.run(() -> ConversationService.deleteByIds(List.of(convo.id)));

        assertEquals(new ConversationQueue.Snapshot(false, 0, false, false, List.of(), 0, null, 20, List.of(), null),
                ConversationQueue.snapshot(convo.id, "web"), "the queue holds nothing for it");
    }

    @Test
    void deletingAConversationWhileATurnRunsDropsItsWaitingRequestsAndTheTurnEndsWithNothingAfterIt() {
        var convo = seedWeb();
        used.add(convo.id);
        busyWith(convo.id, "A", "B", "C");
        long gen = ConversationQueue.currentGeneration(convo.id);
        ConversationQueue.setPaused(convo.id, id(convo.id, "B"), true);

        Tx.run(() -> ConversationService.deleteByIds(List.of(convo.id)));

        assertEquals(List.of(), line(convo.id));
        assertEquals(List.of(), ConversationQueue.drain(convo.id, gen));
        assertFalse(ConversationQueue.isBusy(convo.id));
    }

    @Test
    void deletingAConversationEndsTheTurnOfASenderWaitingOnItsMessageWithoutStoppingIt() {
        var convo = seed("voice");
        used.add(convo.id);
        var flag = new AtomicBoolean();
        var replies = new ArrayList<String>();
        var ends = new AtomicInteger();
        var waiter = new ConversationQueue.Waiter(flag, replies::add, ends::incrementAndGet);
        assertTrue(ConversationQueue.tryAcquireOwnership(convo.id, new QueuedMessage("A", "voice", "admin", agent),
                null) >= 0);
        assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convo.id,
                new QueuedMessage("Said meanwhile", "voice", "admin", agent, false, List.of(), waiter), null));
        assertEquals(0, ends.get(), "test precondition: the utterance waits");

        Tx.run(() -> ConversationService.deleteByIds(List.of(convo.id)));

        assertEquals(1, ends.get(), "the overlay listens again rather than wait on a reply that never comes");
        assertFalse(flag.get(), "nothing stopped its turn: the conversation went");
        assertEquals(List.of(), replies);
        assertEquals(List.of(), line(convo.id));
    }

    @Test
    void deletingAConversationReleasesTheNoticeAWakeWaitingThereWasToRead() throws InterruptedException {
        var convo = seedWeb();
        used.add(convo.id);
        busyWith(convo.id, "A");
        Long notice = Tx.run(() -> BackgroundCompletion.post(Conversation.findById(convo.id),
                "Scrape job 7 finished: 6 of 6 pages read.", ScrapeJobService.MESSAGE_KIND_COMPLETE, "{}").id);
        var sentOn = new CountDownLatch(1);
        BackgroundCompletion.whenUnread(notice, sentOn::countDown);
        assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convo.id, "web",
                QueuedMessage.wake(convo, agent, notice), null, null));
        assertEquals(Set.of(notice), BackgroundCompletion.untaken(convo.id), "test precondition: the notice is held");

        Tx.run(() -> ConversationService.deleteByIds(List.of(convo.id)));

        assertTrue(sentOn.await(5, TimeUnit.SECONDS), "the notice no turn will read is sent on, as a drain sends it");
        assertEquals(Set.of(), BackgroundCompletion.untaken(convo.id));
        assertEquals(0, ConversationQueue.getQueueSize(convo.id));
    }

    @Test
    void deletingAnAgentDropsWhatItsConversationsQueuesHeldPausedRequestsIncluded() {
        var idle = seedWeb();
        var running = seedWeb();
        used.add(idle.id);
        used.add(running.id);
        idleWithPaused(idle.id, "A", "B", "C");
        busyWith(running.id, "D", "E", "F");
        long gen = ConversationQueue.currentGeneration(running.id);
        ConversationQueue.setPaused(running.id, id(running.id, "E"), true);

        Tx.run(() -> AgentService.delete(Agent.findById(agent.id)));

        assertEquals(new ConversationQueue.Snapshot(false, 0, false, false, List.of(), 0, null, 20, List.of(), null),
                ConversationQueue.snapshot(idle.id, "web"), "the queue holds nothing for the idle one");
        assertEquals(List.of(), line(running.id), "nor anything waiting in the one whose turn runs");
        assertEquals(List.of(), ConversationQueue.drain(running.id, gen), "its turn ends with nothing after it");
        assertEquals(new ConversationQueue.Snapshot(false, 0, false, false, List.of(), 0, null, 20, List.of(), null),
                ConversationQueue.snapshot(running.id, "web"));
    }

    private Conversation seedWeb() {
        return seed("web");
    }

    private Conversation seed(String channelType) {
        requestAgent = agent;
        return Tx.run(() -> {
            var convo = new Conversation();
            convo.agent = Agent.findById(agent.id);
            convo.channelType = channelType;
            convo.peerId = "admin";
            convo.save();
            return convo;
        });
    }

    private static List<PendingInbound> rowsOf(Long convId) {
        return PendingInbound.find("conversation.id = ?1 ORDER BY id", convId).fetch();
    }

    /** Each stored row in the order it arrived: its text, its stored place, and whether it is paused. */
    private static List<String> stored(Long convId) {
        return Tx.run(() -> rowsOf(convId).stream()
                .map(r -> r.text + " " + r.queueOrder + (r.paused ? " paused" : "")).toList());
    }

    private static List<String> storedTexts(Long convId) {
        return Tx.run(() -> rowsOf(convId).stream().map(r -> r.text).toList());
    }
}
