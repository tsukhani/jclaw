import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.LatencyMetricRecorder;
import services.LoadTestHarness;
import services.LoadTestRunner;
import utils.HttpFactories;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * How LoadTestRunner starts, reads and classifies a turn on each path. Only a turn that ends in a {@code complete} frame
 * succeeds: {@code /api/chat/stream} answers a failed turn with HTTP 200 and an error frame, and on the chat page's path
 * the turn's frames come on its conversation's stream. {@link FakeChatRoutes} stands in for the server so each run
 * sees exactly the frames under test, and records what the clients sent.
 */
class LoadTestRunnerTurnCountingTest extends UnitTest {

    private static final Pattern NUMBER = Pattern.compile("\\d+");

    private FakeChatRoutes routes;

    @AfterEach
    void tearDown() {
        LoadTestHarness.stop();
        LoadTestRunner.cleanupConversations();
        LatencyMetricRecorder.clear();
        if (routes != null) routes.closeAll();
    }

    /** Two workers of three turns each, after the run's one warmup turn. */
    private LoadTestRunner.Result run(LoadTestRunner.Path path, BiFunction<Long, Integer, FakeChatRoutes.Turn> script) {
        routes = new FakeChatRoutes(script);
        var req = new LoadTestRunner.Request(2, 3, false, new LoadTestHarness.Scenario(1, 200, 5),
                true, false, "loadtest-counting-canned", "m", null, List.of(), null, path);
        return HttpFactories.callWith(routes.client(), () -> {
            try {
                return LoadTestRunner.run(req);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** Each conversation the run used, with the requests that named it, in order. */
    private TreeMap<Long, List<String>> requestsByConversation() {
        var by = new TreeMap<Long, List<String>>();
        for (var line : routes.logged()) {
            // Each request the fake logs names one number first: its conversation.
            var conversation = NUMBER.matcher(line);
            assertTrue(conversation.find(), line);
            by.computeIfAbsent(Long.parseLong(conversation.group()), _ -> new ArrayList<>()).add(line);
        }
        return by;
    }

    private static String idle(long conversation) {
        return "GET /api/conversations/" + conversation + "/queue";
    }

    private static List<String> turnsOnTheTurnPath(long conversation, int turns) {
        var expected = new ArrayList<String>();
        IntStream.range(0, turns).forEach(t -> {
            expected.add(idle(conversation));
            if (t == 0) expected.add("GET /api/conversations/" + conversation + "/stream");
            expected.add("POST /api/chat/turn " + conversation);
        });
        return expected;
    }

    private static List<String> turnsOnTheStreamPath(long conversation, int turns) {
        var expected = new ArrayList<String>();
        IntStream.range(0, turns).forEach(_ -> {
            expected.add(idle(conversation));
            expected.add("POST /api/chat/stream " + conversation);
        });
        return expected;
    }

    @Test
    void onTheStreamPathATurnEndingInAnErrorFrameCountsAsAnError() {
        var r = run(LoadTestRunner.Path.STREAM, (_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT,
                FakeChatRoutes.ERROR));

        assertEquals(6, r.totalRequests(), r::toString);
        assertEquals(0, r.successCount(), r::toString);
        assertEquals(6, r.errorCount(), r::toString);
        assertEquals("the turn ended with an error frame: The provider refused the request.", r.firstFailure());
        // The warmup turn's frames are scripted as every turn's, so it fails first.
        assertEquals("the warmup turn", r.firstFailureIn());
        assertEquals(0, r.breakerRefusedCount(), r::toString);
        assertNotNull(r.turnBuckets());
        assertTrue(r.turnBuckets().stream().allMatch(b -> b.count() == 0),
                () -> "failed turns must stay out of the per-turn buckets: " + r.turnBuckets());
    }

    @Test
    void onTheStreamPathARefusedTurnReportsTheRequestAndItsStatus() {
        var r = run(LoadTestRunner.Path.STREAM, (_, _) -> FakeChatRoutes.Turn.answered(500,
                "{\"type\":\"error\",\"code\":\"internal_error\",\"message\":\"boom\"}"));

        assertEquals(6, r.errorCount(), r::toString);
        assertEquals("POST /api/chat/stream answered 500 internal_error", r.firstFailure());
        assertEquals("the warmup turn", r.firstFailureIn());
    }

    @Test
    void aFailureOnlyAMeasuredTurnMeetsIsReportedAsThatTurns() {
        // The warmup's conversation is made after the workers', so it holds the highest id.
        var warmup = new AtomicLong();
        var r = run(LoadTestRunner.Path.STREAM, (conversation, n) -> {
            warmup.accumulateAndGet(conversation, Math::max);
            return n == 1 && conversation < warmup.get()
                    ? FakeChatRoutes.Turn.answered(500, "{\"type\":\"error\",\"code\":\"internal_error\"}")
                    : FakeChatRoutes.Turn.started(FakeChatRoutes.INIT, FakeChatRoutes.TOKEN, FakeChatRoutes.COMPLETE);
        });

        assertEquals(4, r.successCount(), r::toString);
        assertEquals(2, r.errorCount(), r::toString);
        assertEquals("POST /api/chat/stream answered 500 internal_error", r.firstFailure());
        assertEquals("measured turn 2", r.firstFailureIn());
    }

    @Test
    void onTheStreamPathEveryTurnIsAChatStreamRequestNamingItsWorkersConversation() {
        var r = run(LoadTestRunner.Path.STREAM, (_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT,
                FakeChatRoutes.TOKEN, FakeChatRoutes.COMPLETE));

        assertEquals(LoadTestRunner.Path.STREAM, r.path());
        assertEquals(6, r.successCount(), r::toString);
        assertEquals(0, r.errorCount(), r::toString);
        assertNull(r.firstFailure(), r::toString);
        assertEquals(0, r.queuedCount(), r::toString);
        assertNotNull(r.turnBuckets());
        assertTrue(r.turnBuckets().stream().allMatch(b -> b.count() == 2 && b.ttftCount() == 2),
                () -> r.turnBuckets().toString());
        var byConversation = requestsByConversation();
        assertEquals(3, byConversation.size(), byConversation::toString);
        // The workers' conversations are made first, then the warmup's, which takes one turn.
        var ids = List.copyOf(byConversation.keySet());
        assertEquals(turnsOnTheStreamPath(ids.getFirst(), 3), byConversation.get(ids.getFirst()));
        assertEquals(turnsOnTheStreamPath(ids.get(1), 3), byConversation.get(ids.get(1)));
        assertEquals(turnsOnTheStreamPath(ids.get(2), 1), byConversation.get(ids.get(2)));
    }

    @Test
    void onTheStreamPathATurnIsTimedToItsCompleteFrameNotToTheCloseAfterIt() {
        var r = run(LoadTestRunner.Path.STREAM, (_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT,
                FakeChatRoutes.TOKEN, FakeChatRoutes.COMPLETE).heldAfterEnd(300));

        assertEquals(6, r.successCount(), r::toString);
        assertTrue(r.maxPerRequestMs() < 300, () -> "a turn ends at its complete frame on either path: " + r);
    }

    @Test
    void onTheTurnPathEveryTurnStartsThroughChatTurnAfterItsClientSubscribed() {
        var r = run(LoadTestRunner.Path.TURN, (_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT,
                FakeChatRoutes.FIRST_TOKEN, FakeChatRoutes.TOKEN, FakeChatRoutes.COMPLETE));
        assertNull(r.firstFailure(), r::toString);

        assertEquals(LoadTestRunner.Path.TURN, r.path());
        assertEquals(6, r.totalRequests(), r::toString);
        assertEquals(6, r.successCount(), r::toString);
        assertEquals(0, r.errorCount(), r::toString);
        assertEquals(0, r.queuedCount(), r::toString);
        assertNotNull(r.turnBuckets());
        assertTrue(r.turnBuckets().stream().allMatch(b -> b.count() == 2 && b.ttftCount() == 2),
                () -> r.turnBuckets().toString());
        var byConversation = requestsByConversation();
        assertEquals(3, byConversation.size(), byConversation::toString);
        // The workers' conversations are made first, then the warmup's, which takes one turn.
        var ids = List.copyOf(byConversation.keySet());
        assertEquals(turnsOnTheTurnPath(ids.getFirst(), 3), byConversation.get(ids.getFirst()));
        assertEquals(turnsOnTheTurnPath(ids.get(1), 3), byConversation.get(ids.get(1)));
        assertEquals(turnsOnTheTurnPath(ids.get(2), 1), byConversation.get(ids.get(2)));
    }

    @Test
    void onTheTurnPathATurnThatQueuedCountsOnceItDrainsIsTimedToItsOwnEndAndAddsNoTtft() {
        // Each start queues behind a turn that streams a token and ends; the drained turn then streams its own (JF-679)
        // and ends 50 ms later.
        var r = run(LoadTestRunner.Path.TURN, (_, _) -> FakeChatRoutes.Turn.queued(1,
                List.of(FakeChatRoutes.INIT, FakeChatRoutes.FIRST_TOKEN, FakeChatRoutes.COMPLETE), 50,
                FakeChatRoutes.INIT, FakeChatRoutes.FIRST_TOKEN, FakeChatRoutes.COMPLETE));

        assertEquals(6, r.successCount(), r::toString);
        assertEquals(0, r.errorCount(), r::toString);
        assertEquals(6, r.queuedCount(), r::toString);
        assertTrue(r.minPerRequestMs() >= 50, r::toString);
        assertNotNull(r.turnBuckets());
        assertTrue(r.turnBuckets().stream().allMatch(b -> b.count() == 2 && b.ttftCount() == 0),
                () -> "a queued turn's first token, timed from a start that waited in line, is no TTFT: "
                        + r.turnBuckets());
        assertEquals(0, r.clientTtftMeanMs(), r::toString);
        var byConversation = requestsByConversation();
        var ids = List.copyOf(byConversation.keySet());
        assertEquals(turnsOnTheTurnPath(ids.getFirst(), 3), byConversation.get(ids.getFirst()));
        assertEquals(turnsOnTheTurnPath(ids.get(1), 3), byConversation.get(ids.get(1)));
    }

    @Test
    void onTheTurnPathATurnWaitsForTheConversationTheTurnBeforeStillHoldsInsteadOfQueuing() {
        var r = run(LoadTestRunner.Path.TURN, (_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT,
                FakeChatRoutes.FIRST_TOKEN, FakeChatRoutes.COMPLETE).heldAfterEnd(300));

        assertEquals(6, r.successCount(), r::toString);
        assertEquals(0, r.queuedCount(), r::toString);
        assertEquals(0, routes.startsWhileBusy.get());
        assertNotNull(r.turnBuckets());
        assertTrue(r.turnBuckets().stream().allMatch(b -> b.count() == 2 && b.ttftCount() == 2),
                () -> r.turnBuckets().toString());
        assertTrue(r.maxPerRequestMs() < 300, () -> "the wait is outside the turn: " + r);
    }

    @Test
    void onTheTurnPathATurnEndingInAnErrorFrameCountsAsAnError() {
        var r = run(LoadTestRunner.Path.TURN, (_, _) -> FakeChatRoutes.Turn.started(FakeChatRoutes.INIT,
                FakeChatRoutes.ERROR));

        assertEquals(6, r.totalRequests(), r::toString);
        assertEquals("the turn ended with an error frame: The provider refused the request.", r.firstFailure());
        assertEquals("the warmup turn", r.firstFailureIn());
        assertEquals(0, r.successCount(), r::toString);
        assertEquals(6, r.errorCount(), r::toString);
        assertNotNull(r.turnBuckets());
        assertTrue(r.turnBuckets().stream().allMatch(b -> b.count() == 0), () -> r.turnBuckets().toString());
        assertEquals(0, r.clientDurationMeanMs(), r::toString);
    }
}
