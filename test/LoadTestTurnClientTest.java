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

/**
 * How one load-test client runs a turn on the chat page's path (JF-211): it subscribes to its conversation's stream
 * before its first turn, starts the turn with {@code POST /api/chat/turn} and reads the turn's end from the stream.
 * {@link FakeChatRoutes} stands in for the server at the HTTP boundary, so each turn sees exactly the answer and frames
 * under test.
 */
class LoadTestTurnClientTest extends UnitTest {

    private static final long CONVERSATION = 7;
    private static final String BODY = "{\"agentId\":1,\"message\":\"hi\",\"conversationId\":7}";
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

    private LoadTestTurnClient client(BiFunction<Long, Integer, FakeChatRoutes.Turn> script, Duration timeout) {
        return client(new FakeChatRoutes(script), timeout);
    }

    private LoadTestTurnClient client(FakeChatRoutes fake, Duration timeout) {
        routes = fake;
        return new LoadTestTurnClient(fake.client(), "http://127.0.0.1:1", "PLAY_SESSION=x", CONVERSATION, false,
                deadlines, timeout);
    }

    @Test
    void aStartedTurnIsTimedFromItsStreamToItsCompleteFrame() {
        var turn = FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.FIRST_TOKEN, FakeChatRoutes.TOKEN,
                FakeChatRoutes.COMPLETE).after(150);
        try (var client = client((_, _) -> turn, Duration.ofSeconds(10))) {
            var outcome = client.runTurn(BODY);

            assertTrue(outcome.completed(), outcome::toString);
            assertTrue(outcome.ttftMs() >= 150 && outcome.ttftMs() <= outcome.durationMs(), outcome::toString);
            assertEquals(List.of(SUBSCRIBE, START), routes.logged());
        }
    }

    @Test
    void eachTurnAfterTheFirstReadsTheSameSubscription() {
        try (var client = client((_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.TOKEN,
                FakeChatRoutes.COMPLETE), Duration.ofSeconds(10))) {
            for (int t = 0; t < 3; t++) assertTrue(client.runTurn(BODY).completed());

            assertEquals(List.of(SUBSCRIBE, START, START, START), routes.logged());
        }
    }

    @Test
    void aTurnThatQueuedIsReadWhenItDrains() {
        // A drained turn runs on the sync path, which sends its init and its end but no tokens.
        var turn = FakeChatRoutes.Turn.queued(300, FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE);
        try (var client = client((_, _) -> turn, Duration.ofSeconds(10))) {
            var outcome = client.runTurn(BODY);

            assertTrue(outcome.completed(), outcome::toString);
            assertEquals(-1, outcome.ttftMs(), outcome::toString);
            assertTrue(outcome.durationMs() >= 300, outcome::toString);
            assertEquals(List.of(SUBSCRIBE, START), routes.logged());
        }
    }

    @Test
    void aTurnEndingInAnErrorFrameFailsAndTheNextTurnReadsOnFromTheSameSubscription() {
        try (var client = client((_, n) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.TOKEN,
                n == 0 ? FakeChatRoutes.ERROR : FakeChatRoutes.COMPLETE), Duration.ofSeconds(10))) {
            var failed = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertFalse(failed.completed(), failed::toString);
            assertTrue(failed.ttftMs() >= 0, failed::toString);
            assertTrue(next.completed(), next::toString);
            assertEquals(List.of(SUBSCRIBE, START, START), routes.logged());
        }
    }

    @Test
    void aTurnEndingStoppedFails() {
        try (var client = client((_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.STOPPED),
                Duration.ofSeconds(10))) {
            var outcome = client.runTurn(BODY);

            assertFalse(outcome.completed(), outcome::toString);
            assertEquals(-1, outcome.ttftMs(), outcome::toString);
            assertEquals(List.of(SUBSCRIBE, START), routes.logged());
        }
    }

    @Test
    void aTurnPastItsDeadlineIsStoppedAndTheNextTurnSubscribesAfresh() {
        try (var client = client((_, n) -> n == 0 ? FakeChatRoutes.Turn.started(FakeChatRoutes.INIT)
                : FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE), Duration.ofMillis(300))) {
            var timedOut = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertFalse(timedOut.completed(), timedOut::toString);
            assertTrue(timedOut.durationMs() >= 300, timedOut::toString);
            assertTrue(next.completed(), next::toString);
            assertEquals(List.of(SUBSCRIBE, START, STOP, SUBSCRIBE, START), routes.logged());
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
            assertEquals(List.of(SUBSCRIBE, START, STOP, SUBSCRIBE, START), routes.logged());
        }
    }

    @Test
    void aRefusedStartFailsTheTurnAndLeavesTheSubscriptionAsItWas() {
        try (var client = client((_, n) -> n == 0
                ? FakeChatRoutes.Turn.answered(500, "{\"error\":\"internal_error\"}")
                : FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.COMPLETE), Duration.ofSeconds(10))) {
            var refused = client.runTurn(BODY);
            var next = client.runTurn(BODY);

            assertFalse(refused.completed(), refused::toString);
            assertTrue(next.completed(), next::toString);
            assertEquals(List.of(SUBSCRIBE, START, START), routes.logged());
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
            assertEquals(List.of(SUBSCRIBE, START, STOP, SUBSCRIBE, START), routes.logged());
        }
    }

    @Test
    void aCommandAnswerCompletesTheTurnWithNoFrames() {
        try (var client = client((_, _) -> FakeChatRoutes.Turn.answered(200,
                "{\"status\":\"command\",\"conversationId\":7,\"content\":\"Commands: /new\"}"), Duration.ofSeconds(10))) {
            var outcome = client.runTurn(BODY);

            assertTrue(outcome.completed(), outcome::toString);
            assertEquals(-1, outcome.ttftMs(), outcome::toString);
            assertEquals(List.of(SUBSCRIBE, START), routes.logged());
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
            assertEquals(List.of(SUBSCRIBE, SUBSCRIBE), routes.logged());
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
            assertEquals(List.of(SUBSCRIBE, START, START), routes.logged());
        } finally {
            holding.shutdownNow();
        }
    }
}
