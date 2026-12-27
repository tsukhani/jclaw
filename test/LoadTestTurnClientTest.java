import com.google.errorprone.annotations.MustBeClosed;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.LoadTestTurnClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.stream.IntStream;

/**
 * How one load-test client runs a turn on the chat page's path (JF-211): once its conversation is idle it subscribes to
 * the conversation's stream, before its first turn, starts the turn with {@code POST /api/chat/turn} and reads the
 * turn's end from the stream. {@link FakeChatRoutes} stands in for the server at the HTTP boundary, so each turn sees
 * exactly the answer and frames under test.
 */
class LoadTestTurnClientTest extends UnitTest {

    private static final long CONVERSATION = 7;
    private static final String BODY = "{\"agentId\":1,\"message\":\"hi\",\"conversationId\":7}";
    private static final String IDLE = "GET /api/conversations/7/queue";
    private static final String SUBSCRIBE = "GET /api/conversations/7/stream";
    private static final String START = "POST /api/chat/turn 7";
    private static final String STOP = "POST /api/conversations/7/stop";

    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1);
    private FakeChatRoutes routes;

    @AfterEach
    void tearDown() {
        deadlines.shutdownNow();
        if (routes != null) routes.closeAll();
    }

    @MustBeClosed
    private LoadTestTurnClient client(BiFunction<Long, Integer, FakeChatRoutes.Turn> script, Duration timeout) {
        return client(new FakeChatRoutes(script), timeout);
    }

    @MustBeClosed
    private LoadTestTurnClient client(FakeChatRoutes fake, Duration timeout) {
        routes = fake;
        return new LoadTestTurnClient(fake.client(), "http://127.0.0.1:1", "PLAY_SESSION=x", CONVERSATION, false,
                deadlines, timeout);
    }

    /** The requests sent, with each run of polls for an idle conversation as one: how many depends on timing. */
    private List<String> sent() {
        var collapsed = new ArrayList<String>();
        for (var line : routes.logged()) {
            if (line.equals(IDLE) && !collapsed.isEmpty() && collapsed.getLast().equals(IDLE)) continue;
            collapsed.add(line);
        }
        return collapsed;
    }

    @Test
    void aStartedTurnIsTimedFromItsStreamToItsCompleteFrame() {
        var turn = FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.FIRST_TOKEN, FakeChatRoutes.TOKEN,
                FakeChatRoutes.COMPLETE).after(150);
        try (var client = client((_, _) -> turn, Duration.ofSeconds(10))) {
            var outcome = client.runTurn(BODY);

            assertTrue(outcome.completed(), outcome::toString);
            assertFalse(outcome.queued(), outcome::toString);
            assertTrue(outcome.ttftMs() >= 150 && outcome.ttftMs() <= outcome.durationMs(), outcome::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void eachTurnAfterTheFirstReadsTheSameSubscription() {
        try (var client = client((_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.TOKEN,
                FakeChatRoutes.COMPLETE), Duration.ofSeconds(10))) {
            IntStream.range(0, 3).forEach(_ -> assertTrue(client.runTurn(BODY).completed()));

            assertEquals(List.of(IDLE, SUBSCRIBE, START, IDLE, START, IDLE, START), sent());
        }
    }

    /** The rest of a turn that began before the start and holds the conversation: it streams, then ends. */
    private static final List<String> TURN_41_ENDING = List.of(FakeChatRoutes.initOf(41), FakeChatRoutes.FIRST_TOKEN,
            FakeChatRoutes.COMPLETE);

    @Test
    void aTurnThatQueuedIsReadFromItsOwnFramesWhenItDrains() {
        // The turn ahead's token comes at once; the drained turn streams its own 300 ms later (JF-679).
        var turn = FakeChatRoutes.Turn.queued(1, TURN_41_ENDING, 300, FakeChatRoutes.initOf(42),
                FakeChatRoutes.FIRST_TOKEN, FakeChatRoutes.COMPLETE);
        try (var client = client((_, _) -> turn, Duration.ofSeconds(10))) {
            var outcome = client.runTurn(BODY);

            assertTrue(outcome.completed(), outcome::toString);
            assertTrue(outcome.queued(), outcome::toString);
            assertTrue(outcome.ttftMs() >= 300 && outcome.ttftMs() <= outcome.durationMs(),
                    () -> "its own token, not the turn ahead's: " + outcome);
            assertTrue(outcome.durationMs() >= 300 && outcome.durationMs() < 10_000, outcome::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aTurnThatQueuedLeavesNoneOfItsFramesForTheNextTurn() {
        try (var client = client((_, n) -> n == 0
                ? FakeChatRoutes.Turn.queued(1, TURN_41_ENDING, 200, FakeChatRoutes.initOf(42), FakeChatRoutes.COMPLETE)
                : FakeChatRoutes.Turn.started(FakeChatRoutes.initOf(43), FakeChatRoutes.FIRST_TOKEN,
                        FakeChatRoutes.COMPLETE).after(150), Duration.ofSeconds(10))) {
            var queued = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertTrue(queued.completed(), queued::toString);
            assertTrue(queued.queued(), queued::toString);
            assertEquals(-1, queued.ttftMs(), () -> "the token was the turn ahead's: " + queued);
            assertTrue(queued.durationMs() >= 200 && queued.durationMs() < 10_000, queued::toString);
            assertTrue(next.completed(), next::toString);
            assertFalse(next.queued(), next::toString);
            assertTrue(next.ttftMs() >= 150 && next.ttftMs() <= next.durationMs(), next::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START, IDLE, START), sent());
        }
    }

    @Test
    void aTurnQueuedSecondInLineIsReadOnceBothTurnsAheadOfItHaveEnded() {
        var ahead = new ArrayList<>(TURN_41_ENDING);
        ahead.addAll(List.of(FakeChatRoutes.initOf(42), FakeChatRoutes.TOKEN, FakeChatRoutes.ERROR));
        var turn = FakeChatRoutes.Turn.queued(2, ahead, 200, FakeChatRoutes.initOf(43), FakeChatRoutes.COMPLETE);
        try (var client = client((_, _) -> turn, Duration.ofSeconds(10))) {
            var outcome = client.runTurn(BODY);

            assertTrue(outcome.completed(), () -> "the error ended the turn ahead of it: " + outcome);
            assertTrue(outcome.queued(), outcome::toString);
            assertEquals(-1, outcome.ttftMs(), outcome::toString);
            assertTrue(outcome.durationMs() >= 200 && outcome.durationMs() < 10_000, outcome::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aQueuedTurnThatFailsBeforeItsInitFailsAtItsOwnErrorFrame() {
        var turn = FakeChatRoutes.Turn.queued(1, TURN_41_ENDING, 200, FakeChatRoutes.ERROR);
        try (var client = client((_, _) -> turn, Duration.ofSeconds(10))) {
            var outcome = client.runTurn(BODY);

            assertFalse(outcome.completed(), outcome::toString);
            assertTrue(outcome.queued(), outcome::toString);
            assertEquals(-1, outcome.ttftMs(), outcome::toString);
            assertTrue(outcome.durationMs() >= 200 && outcome.durationMs() < 10_000, () -> "not its deadline: " + outcome);
            assertEquals(List.of(IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aQueuedTurnPastItsDeadlineBeforeItDrainsStopsWhatHoldsTheConversationNotByTheTurnAheadsId() {
        // Not turn 41's id: the queued turn may hold the conversation by the time the stop lands, and would run on.
        var turn = FakeChatRoutes.Turn.queued(1, List.of(FakeChatRoutes.initOf(41), FakeChatRoutes.FIRST_TOKEN), 0);
        try (var client = client((_, n) -> n == 0 ? turn
                : FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE), Duration.ofMillis(300))) {
            var timedOut = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertFalse(timedOut.completed(), timedOut::toString);
            assertTrue(timedOut.queued(), timedOut::toString);
            assertEquals(-1, timedOut.ttftMs(), () -> "the token was the turn ahead's: " + timedOut);
            assertTrue(timedOut.durationMs() >= 300, timedOut::toString);
            assertTrue(next.completed(), next::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START, STOP, IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aQueuedTurnPastItsDeadlineAfterItsInitIsStoppedByItsOwnTurn() {
        var turn = FakeChatRoutes.Turn.queued(1, TURN_41_ENDING, 0, FakeChatRoutes.initOf(42));
        try (var client = client((_, n) -> n == 0 ? turn
                : FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE), Duration.ofMillis(300))) {
            var timedOut = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertFalse(timedOut.completed(), timedOut::toString);
            assertTrue(timedOut.queued(), timedOut::toString);
            assertTrue(next.completed(), next::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START, STOP + " turn 42", IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aTurnWhoseConversationIsStillHeldPastItsLimitFailsUnstartedAndTheNextSubscribesAfresh() {
        try (var client = client((_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE),
                Duration.ofMillis(300))) {
            assertTrue(client.runTurn(BODY).completed());
            routes.hold(CONVERSATION);
            var held = client.runTurn(BODY);
            routes.release(CONVERSATION);
            var next = client.runTurn(BODY);

            assertFalse(held.completed(), held::toString);
            assertEquals("the conversation was still busy after 300 ms", held.failure());
            assertEquals(-1, held.ttftMs(), held::toString);
            assertTrue(held.durationMs() >= 300, held::toString);
            assertTrue(next.completed(), next::toString);
            assertEquals(0, routes.startsWhileBusy.get());
            assertEquals(List.of(IDLE, SUBSCRIBE, START, IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aTurnWhoseConversationCannotBeSeenIdleFailsUnstartedWithoutAskingAgain() {
        try (var client = client((_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE),
                Duration.ofSeconds(10))) {
            routes.answerQueueWith(500, "{\"error\":\"internal_error\"}");
            var refused = client.runTurn(BODY);
            routes.answerQueueWith(200, "{\"queueSize\":0}");
            var unnamed = client.runTurn(BODY);
            routes.answerQueueWith(200, "not json");
            var malformed = client.runTurn(BODY);
            routes.answerQueueWith(0, "");
            var next = client.runTurn(BODY);

            for (var failed : List.of(refused, unnamed, malformed)) {
                assertFalse(failed.completed(), failed::toString);
                assertEquals(-1, failed.ttftMs(), failed::toString);
            }
            assertEquals(IDLE + " answered 500 internal_error", refused.failure());
            assertEquals(IDLE + " answered 200 without busy", unnamed.failure());
            assertEquals(IDLE + " answered 200 with an answer it could not read", malformed.failure());
            assertTrue(next.completed(), next::toString);
            assertNull(next.failure());
            assertEquals(List.of(IDLE, IDLE, IDLE, IDLE, SUBSCRIBE, START), routes.logged());
        }
    }

    @Test
    void aTurnTheServerRefusesForWantOfAnAdminPasswordSaysSoAndStartsNothing() {
        try (var client = client((_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE),
                Duration.ofSeconds(10))) {
            // The body ApiResponses.error writes for AuthCheck's refusal.
            routes.answerQueueWith(401,
                    "{\"type\":\"error\",\"code\":\"password_unset\",\"message\":\"Authentication required\"}");
            var refused = client.runTurn(BODY);

            assertFalse(refused.completed(), refused::toString);
            assertEquals(IDLE + " answered 401 password_unset", refused.failure());
            assertEquals(List.of(IDLE), routes.logged());
        }
    }

    @Test
    void aTurnWhoseConversationStreamIsRefusedSaysWhichRequestAndStartsNothing() {
        try (var client = client(new FakeChatRoutes((_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT,
                FakeChatRoutes.COMPLETE), 403), Duration.ofSeconds(10))) {
            var refused = client.runTurn(BODY);

            assertFalse(refused.completed(), refused::toString);
            assertEquals(SUBSCRIBE + " answered 403", refused.failure());
            assertEquals(List.of(IDLE, SUBSCRIBE), sent());
        }
    }

    @Test
    void aTurnEndingInAnErrorFrameFailsAndTheNextTurnReadsOnFromTheSameSubscription() {
        try (var client = client((_, n) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.TOKEN,
                n == 0 ? FakeChatRoutes.ERROR : FakeChatRoutes.COMPLETE), Duration.ofSeconds(10))) {
            var failed = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertFalse(failed.completed(), failed::toString);
            assertEquals("the turn ended with an error frame: The provider refused the request.", failed.failure());
            assertTrue(failed.ttftMs() >= 0, failed::toString);
            assertTrue(next.completed(), next::toString);
            assertNull(next.failure());
            assertEquals(List.of(IDLE, SUBSCRIBE, START, IDLE, START), sent());
        }
    }

    @Test
    void anErrorFramesTextIsQuotedOnOneLineWithoutControlCharactersAndCutPastTwoHundredCharacters() {
        var frames = List.of(
                "{\"type\":\"error\",\"content\":\"Red \\u001b[31malert\\u001b[0m\\nsecond line\"}",
                "{\"type\":\"error\",\"content\":\"" + "x".repeat(200) + "\"}",
                "{\"type\":\"error\",\"content\":\"" + "y".repeat(201) + "\"}");
        try (var client = client((_, n) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, frames.get(n)),
                Duration.ofSeconds(10))) {
            var escaped = client.runTurn(BODY);
            var whole = client.runTurn(BODY);
            var cut = client.runTurn(BODY);

            // A provider's reply can carry a terminal escape, which jclaw.sh loadtest would print to the operator.
            assertEquals("the turn ended with an error frame: Red [31malert [0m second line", escaped.failure());
            assertEquals("the turn ended with an error frame: " + "x".repeat(200), whole.failure());
            assertEquals("the turn ended with an error frame: " + "y".repeat(200) + "...", cut.failure());
        }
    }

    @Test
    void aTurnEndingStoppedFails() {
        try (var client = client((_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.STOPPED),
                Duration.ofSeconds(10))) {
            var outcome = client.runTurn(BODY);

            assertFalse(outcome.completed(), outcome::toString);
            assertEquals("the turn ended with a stopped frame", outcome.failure());
            assertEquals(-1, outcome.ttftMs(), outcome::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aTurnPastItsDeadlineIsStoppedAndTheNextTurnSubscribesAfresh() {
        try (var client = client((_, n) -> n == 0 ? FakeChatRoutes.Turn.started(FakeChatRoutes.INIT)
                : FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE), Duration.ofMillis(300))) {
            var timedOut = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertFalse(timedOut.completed(), timedOut::toString);
            assertEquals("no terminal frame within 300 ms", timedOut.failure());
            assertTrue(timedOut.durationMs() >= 300, timedOut::toString);
            assertTrue(next.completed(), next::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START, STOP, IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aStreamThatClosesMidTurnFailsTheTurnWhichIsStoppedAndTheStreamReopened() {
        try (var client = client((_, n) -> n == 0
                ? FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.TOKEN).thenClose()
                : FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE), Duration.ofSeconds(10))) {
            var dropped = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertFalse(dropped.completed(), dropped::toString);
            assertTrue(dropped.ttftMs() >= 0, dropped::toString);
            assertTrue(next.completed(), next::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START, STOP, IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aRefusedStartFailsTheTurnAndTheNextTurnSubscribesAfresh() {
        try (var client = client((_, n) -> n == 0
                ? FakeChatRoutes.Turn.answered(500, "{\"error\":\"internal_error\"}")
                : FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE), Duration.ofSeconds(10))) {
            var refused = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertFalse(refused.completed(), refused::toString);
            assertEquals("POST /api/chat/turn answered 500 internal_error", refused.failure());
            assertTrue(next.completed(), next::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START, IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aStartRefusedAfterItsTurnBeganLeavesNoneOfThatTurnsFramesForTheNextTurn() {
        try (var client = client((_, n) -> n == 0
                ? FakeChatRoutes.Turn.refusedAfterBeginning(500, 100, FakeChatRoutes.INIT, FakeChatRoutes.ERROR)
                : FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.FIRST_TOKEN, FakeChatRoutes.COMPLETE),
                Duration.ofSeconds(10))) {
            var refused = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertFalse(refused.completed(), refused::toString);
            assertTrue(next.completed(), next::toString);
            assertTrue(next.ttftMs() >= 0 && next.ttftMs() <= next.durationMs(), next::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START, IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void theNextTurnStartsOnlyOnceTheTurnBeforeLetsGoOfTheConversationAndIsTimedFromThere() {
        // The server's chat-turn path publishes a turn's terminal frame before it releases the conversation.
        try (var client = client((_, n) -> n == 0
                ? FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.FIRST_TOKEN, FakeChatRoutes.COMPLETE)
                        .heldAfterEnd(300)
                : FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.FIRST_TOKEN, FakeChatRoutes.COMPLETE),
                Duration.ofSeconds(10))) {
            var first = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertTrue(first.completed(), first::toString);
            assertTrue(next.completed(), next::toString);
            assertFalse(next.queued(), next::toString);
            assertTrue(next.ttftMs() >= 0, next::toString);
            assertTrue(next.durationMs() < 300, () -> "the wait for the conversation is outside the turn: " + next);
            assertEquals(0, routes.startsWhileBusy.get());
            assertTrue(routes.busyAnswers.get() >= 1, () -> String.valueOf(routes.busyAnswers.get()));
            assertEquals(List.of(IDLE, SUBSCRIBE, START, IDLE, START), sent());
        }
    }

    @Test
    void aTurnPastItsDeadlineAfterItsInitIsStoppedByTheTurnItsInitNamed() {
        try (var client = client((_, n) -> n == 0 ? FakeChatRoutes.Turn.started(FakeChatRoutes.initOf(41))
                : FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE), Duration.ofMillis(300))) {
            var timedOut = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertFalse(timedOut.completed(), timedOut::toString);
            assertTrue(next.completed(), next::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START, STOP + " turn 41", IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aStreamClosedBetweenTurnsIsReopenedWithoutFailingTheNextTurn() throws InterruptedException {
        try (var client = client((_, n) -> n == 0
                ? FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE).thenClose()
                : FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE), Duration.ofSeconds(10))) {
            assertTrue(client.runTurn(BODY).completed());
            // The client's reader closes its end once it has read the close the server sent after the complete frame.
            assertTrue(routes.clientClosedAStream.await(5, TimeUnit.SECONDS));
            var next = client.runTurn(BODY);

            assertTrue(next.completed(), next::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START, IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aStartThatGetsNoAnswerIsStoppedAndTheStreamReopened() {
        try (var client = client((_, n) -> n == 0 ? FakeChatRoutes.Turn.unanswered()
                : FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE), Duration.ofSeconds(10))) {
            var lost = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertFalse(lost.completed(), lost::toString);
            assertTrue(next.completed(), next::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START, STOP, IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aCommandAnswerCompletesTheTurnWithNoFrames() {
        try (var client = client((_, _) -> FakeChatRoutes.Turn.answered(200,
                "{\"status\":\"command\",\"conversationId\":7,\"content\":\"Commands: /new\"}"), Duration.ofSeconds(10))) {
            var outcome = client.runTurn(BODY);

            assertTrue(outcome.completed(), outcome::toString);
            assertEquals(-1, outcome.ttftMs(), outcome::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START), sent());
        }
    }

    @Test
    void aStreamTheServerRefusesFailsTheTurnWithoutStartingIt() {
        var refusing = new FakeChatRoutes((_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.COMPLETE), 401);
        try (var client = client(refusing, Duration.ofSeconds(10))) {
            var first = client.runTurn(BODY);
            var second = client.runTurn(BODY);

            assertFalse(first.completed(), first::toString);
            assertFalse(second.completed(), second::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, IDLE, SUBSCRIBE), sent());
        }
    }

    @Test
    void aDeadlineThatFiresAsItsTurnEndsDoesNotFailTheNextTurn() {
        var held = new ArrayList<Runnable>();
        var holding = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
                held.add(command);
                return super.schedule(() -> { }, 1, TimeUnit.DAYS);
            }
        };
        var fake = new FakeChatRoutes((_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.TOKEN,
                FakeChatRoutes.COMPLETE));
        routes = fake;
        try (var client = new LoadTestTurnClient(fake.client(), "http://127.0.0.1:1", "PLAY_SESSION=x", CONVERSATION,
                false, holding, Duration.ofSeconds(10))) {
            assertTrue(client.runTurn(BODY).completed());
            held.getFirst().run();

            var next = client.runTurn(BODY);

            assertTrue(next.completed(), next::toString);
            assertEquals(List.of(IDLE, SUBSCRIBE, START, IDLE, START), sent());
        } finally {
            holding.shutdownNow();
        }
    }
}
