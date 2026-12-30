import agents.AgentRunner.ToolCallEvent;
import agents.TurnBroadcast;
import agents.TurnFrames;
import com.google.gson.JsonParser;
import llm.LlmTypes.FunctionCall;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConversationTurnStream;
import services.EventLogger;
import services.Tx;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * JF-200: the per-conversation broadcaster. Every subscriber gets every frame of a turn in order, whatever thread
 * published it; a stalled subscriber delays no one and is dropped; a reconnect gets exactly what it missed, or a
 * resync when that is gone; and an idle conversation with no subscriber keeps nothing.
 */
class ConversationTurnStreamTest extends UnitTest {

    private static final String INIT = "{\"type\":\"init\",\"conversationId\":1}";
    private static final String STATUS = "{\"type\":\"status\",\"content\":\"Using tool: datetime\"}";
    private static final String COMPLETE = "{\"type\":\"complete\",\"content\":\"done\"}";
    private static final String ERROR = "{\"type\":\"error\",\"content\":\"failed\"}";
    private static final String STOPPED = "{\"type\":\"stopped\"}";
    private static final String RESYNC = "{\"type\":\"resync\"}";
    private static final String MARK = "{\"type\":\"status\",\"content\":\"next turn\"}";
    private static final String CAUGHT_UP = "data: {\"type\":\"caught_up\"}\n\n";
    private static final String ROWS_CUE = "data: {\"type\":\"rows\"}\n\n";
    private static final String QUEUE_CUE = "data: {\"type\":\"queue\"}\n\n";

    private static final Pattern EVENT = Pattern.compile("\\Aid: (\\d+)\ndata: ([^\n]*)\n\n\\z");

    @Test
    void everySubscriberGetsEveryFrameOfATurnInOrderUnderIdsThatOnlyIncrease() {
        long conversation = conversation();
        var first = new RecordingSink();
        var second = new RecordingSink();
        var unsubscribeFirst = ConversationTurnStream.subscribe(conversation, null, first);
        var unsubscribeSecond = ConversationTurnStream.subscribe(conversation, null, second);

        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publish(json(INIT));
        turn.publish(json(token("It ")));
        turn.publish(json(STATUS));
        turn.publish(json(token("is now.")));
        turn.end(json(COMPLETE));

        var heard = first.awaitData(COMPLETE);
        assertEquals(List.of(INIT, token("It "), STATUS, token("is now."), COMPLETE), data(heard));
        assertIncreasing(heard);
        assertEquals(heard, second.awaitData(COMPLETE));
        unsubscribeFirst.run();
        unsubscribeSecond.run();
        assertFalse(ConversationTurnStream.holdsState(conversation));
    }

    @Test
    void eachWriteIsOneWholeEventCarryingItsIdAndItsData() {
        long conversation = conversation();
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publish(json(INIT));
        turn.end(json(COMPLETE));

        var heard = sink.awaitData(COMPLETE);
        var raw = sink.raw();
        assertEquals(List.of("id: " + heard.getFirst().id() + "\ndata: " + INIT + "\n\n",
                "id: " + heard.get(1).id() + "\ndata: " + COMPLETE + "\n\n"), raw);
        unsubscribe.run();
    }

    @Test
    void aViewerThatAsksIsToldWhereTheKeptFramesEndAndTheLiveOnesBegin() {
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publish(json(INIT));
        turn.publish(json(STATUS));
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink, true);
        turn.end(json(COMPLETE));

        var raw = sink.awaitRaw(4);
        assertEquals(List.of(INIT, STATUS), data(List.of(parse(raw.getFirst()), parse(raw.get(1)))));
        assertEquals(CAUGHT_UP, raw.get(2), "no id, so the client's last id still names the last kept frame");
        assertEquals(COMPLETE, parse(raw.get(3)).data());
        assertEquals(4, sink.raw().size());
        unsubscribe.run();
    }

    @Test
    void aViewerThatAsksWithNoTurnRunningIsToldAtOnceThatWhatFollowsIsLive() {
        long conversation = conversation();
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink, true);
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publish(json(INIT));
        turn.end(json(COMPLETE));

        var raw = sink.awaitRaw(3);
        assertEquals(CAUGHT_UP, raw.getFirst());
        assertEquals(List.of(INIT, COMPLETE), data(List.of(parse(raw.get(1)), parse(raw.get(2)))));
        unsubscribe.run();
    }

    @Test
    void aViewerThatAsksAfterALastIdIsToldOnceTheFramesItMissedAreIn() {
        long conversation = conversation();
        var ids = new RecordingSink();
        var unsubscribeIds = ConversationTurnStream.subscribe(conversation, null, ids);
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publish(json(INIT));
        turn.publish(json(STATUS));
        var seen = ids.awaitData(STATUS);

        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, seen.getFirst().id(), sink, true);
        turn.end(json(COMPLETE));

        var raw = sink.awaitRaw(3);
        assertEquals("id: " + seen.get(1).id() + "\ndata: " + STATUS + "\n\n", raw.getFirst());
        assertEquals(CAUGHT_UP, raw.get(1));
        assertEquals(COMPLETE, parse(raw.get(2)).data());
        unsubscribe.run();
        unsubscribeIds.run();
    }

    @Test
    void aCueReachesEveryViewerAtOnceWithNoIdLineAndIsNotReplayedToAReconnect() {
        long conversation = conversation();
        var watching = new RecordingSink(true);
        var unsubscribeWatching = ConversationTurnStream.subscribe(conversation, null, watching);
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publish(json(INIT));
        ConversationTurnStream.rowsSaved(conversation);
        ConversationTurnStream.queueChanged(conversation);

        var raw = watching.awaitRaw(3);
        var init = parse(raw.getFirst());
        assertEquals(INIT, init.data());
        assertEquals(List.of(ROWS_CUE, QUEUE_CUE), raw.subList(1, 3));

        var reconnect = new RecordingSink(true);
        var unsubscribeReconnect = ConversationTurnStream.subscribe(conversation, init.id(), reconnect, true);
        turn.end(json(COMPLETE));
        var resumed = reconnect.awaitRaw(2);
        assertEquals(CAUGHT_UP, resumed.getFirst(), "the cues are not kept, so nothing after init is missed");
        assertEquals(COMPLETE, parse(resumed.get(1)).data());
        assertEquals(2, reconnect.raw().size());
        unsubscribeReconnect.run();
        unsubscribeWatching.run();
    }

    @Test
    void aCueReachesAViewerBetweenTurns() {
        long conversation = conversation();
        var sink = new RecordingSink(true);
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink, true);

        ConversationTurnStream.queueChanged(conversation);
        ConversationTurnStream.rowsSaved(conversation);

        assertEquals(List.of(CAUGHT_UP, QUEUE_CUE, ROWS_CUE), sink.awaitRaw(3));
        unsubscribe.run();
        assertFalse(ConversationTurnStream.holdsState(conversation));
    }

    @Test
    void aCueToAConversationNoViewFollowsLeavesNoState() {
        long conversation = conversation();

        var heard = StreamCues.heardWhile(conversation, StreamCues.QUEUE, () -> {
            ConversationTurnStream.queueChanged(conversation);
            ConversationTurnStream.rowsSaved(conversation);
        });

        assertEquals(List.of(StreamCues.QUEUE), heard);
        assertFalse(ConversationTurnStream.holdsState(conversation));
    }

    @Test
    void aRowsCueWaitsForTheCommitAndARollbackSendsNone() {
        long conversation = conversation();
        var heldUntilCommit = new ArrayList<List<String>>();

        var committed = StreamCues.heardWhile(conversation, StreamCues.ROWS, () -> Tx.run(() -> {
            ConversationTurnStream.rowsSaved(conversation);
            heldUntilCommit.add(StreamCues.heardWhile(conversation, StreamCues.ROWS, () -> {}));
        }));
        var rolledBack = StreamCues.heardWhile(conversation, StreamCues.ROWS, () -> assertThrows(
                IllegalStateException.class, () -> Tx.run((Runnable) () -> {
                    ConversationTurnStream.rowsSaved(conversation);
                    throw new IllegalStateException("rolled back");
                })));

        assertEquals(List.of(List.of()), heldUntilCommit);
        assertEquals(List.of(StreamCues.ROWS), committed);
        assertEquals(List.of(), rolledBack);
    }

    @Test
    void framesFromThreeConcurrentPublishersReachEverySubscriberInIdOrder() throws Exception {
        long conversation = conversation();
        var first = new RecordingSink();
        var second = new RecordingSink();
        var unsubscribeFirst = ConversationTurnStream.subscribe(conversation, null, first);
        var unsubscribeSecond = ConversationTurnStream.subscribe(conversation, null, second);
        var turn = ConversationTurnStream.begin(conversation, generation());
        int perThread = 500;
        var go = new CountDownLatch(1);
        var publishers = new ArrayList<Thread>();
        IntStream.range(0, 3).forEach(t -> {
            int publisher = t;
            publishers.add(Thread.ofPlatform().start(() -> {
                awaitQuietly(go);
                IntStream.range(0, perThread).forEach(i ->
                        turn.publish(json("{\"t\":" + publisher + ",\"i\":" + i + "}")));
            }));
        });
        go.countDown();
        for (var publisher : publishers) publisher.join(10_000);
        turn.end(json(COMPLETE));

        var heard = first.awaitData(COMPLETE);
        assertEquals(3 * perThread + 1, heard.size());
        assertIncreasing(heard);
        var next = new int[3];
        for (var event : heard.subList(0, heard.size() - 1)) {
            var frame = JsonParser.parseString(event.data()).getAsJsonObject();
            int publisher = frame.get("t").getAsInt();
            assertEquals(next[publisher]++, frame.get("i").getAsInt(), "publisher " + publisher + " out of order");
        }
        assertEquals(heard, second.awaitData(COMPLETE));
        unsubscribeFirst.run();
        unsubscribeSecond.run();
    }

    @Test
    void aStalledSubscriberDelaysNoPublishAndIsDroppedOnceItsQueueFills() throws Exception {
        long conversation = conversation();
        var release = new CountDownLatch(1);
        var stalled = new StallingSink(release);
        var healthy = new RecordingSink();
        var unsubscribeStalled = ConversationTurnStream.subscribe(conversation, null, stalled);
        var unsubscribeHealthy = ConversationTurnStream.subscribe(conversation, null, healthy);
        var turn = ConversationTurnStream.begin(conversation, generation());
        int frames = ConversationTurnStream.MAX_QUEUED_FRAMES + 50;

        long slowestNs = 0;
        try {
            for (int i = 0; i < frames; i++) {
                long started = System.nanoTime();
                turn.publish(json(token("t" + i)));
                slowestNs = Math.max(slowestNs, System.nanoTime() - started);
                // The stall holds its first frame, and the healthy writer is never left a full queue behind just
                // because the scheduler ran the publishing loop first.
                if (i == 0) assertTrue(stalled.stalled.await(5, TimeUnit.SECONDS));
                assertEquals(1, stalled.returned.getCount(), "publish " + i + " returned with the stalled write still blocked");
                if (i % 1_024 == 1_023) healthy.awaitCount(i + 1);
            }
            turn.end(json(COMPLETE));

            // A wide bound: the structural check above is the claim, this only catches a publish that waits at all.
            assertTrue(TimeUnit.NANOSECONDS.toMillis(slowestNs) < 1_000,
                    "the slowest publish took " + TimeUnit.NANOSECONDS.toMillis(slowestNs) + " ms");
            assertTrue(stalled.closed.await(5, TimeUnit.SECONDS), "the stalled subscriber's stream must be closed");
            var heard = healthy.awaitData(COMPLETE);
            assertEquals(frames + 1, heard.size(), "the healthy subscriber misses nothing");
            assertEquals(token("t0"), heard.getFirst().data());
            assertEquals(token("t" + (frames - 1)), heard.get(frames - 1).data());
            assertEquals(1, ConversationTurnStream.subscriberCount(conversation), "only the healthy one is left");
        } finally {
            release.countDown();
        }
        var writer = stalled.writer.get();
        writer.join(5_000);
        assertFalse(writer.isAlive(), "the stalled writer ends at the pill once its write returns");
        assertEquals(1, stalled.writes.get(), "nothing queued behind the stall is written after the drop");
        unsubscribeStalled.run();
        unsubscribeHealthy.run();
        assertFalse(ConversationTurnStream.holdsState(conversation));
    }

    @Test
    void aStalledSubscriberIsDroppedOnceItsQueuedBytesPassTheCapLongBeforeItsFrameCap() throws Exception {
        long conversation = conversation();
        var release = new CountDownLatch(1);
        var stalled = new StallingSink(release);
        var healthy = new RecordingSink();
        var unsubscribeStalled = ConversationTurnStream.subscribe(conversation, null, stalled);
        var unsubscribeHealthy = ConversationTurnStream.subscribe(conversation, null, healthy);
        var turn = ConversationTurnStream.begin(conversation, generation());
        var mebibyte = "x".repeat(1024 * 1024);
        int frames = (int) (ConversationTurnStream.MAX_QUEUED_BYTES / (1024 * 1024)) + 2;
        try {
            for (int i = 0; i < frames; i++) {
                turn.publish(json(token(i + mebibyte)));
                if (i == 0) assertTrue(stalled.stalled.await(5, TimeUnit.SECONDS));
                healthy.awaitCount(i + 1);
            }
            assertTrue(stalled.closed.await(5, TimeUnit.SECONDS), "the stalled subscriber's stream must be closed");
            assertEquals(1, ConversationTurnStream.subscriberCount(conversation), "only the healthy one is left");
            turn.end(json(COMPLETE));
            assertEquals(frames + 1, healthy.awaitData(COMPLETE).size());
        } finally {
            release.countDown();
        }
        unsubscribeStalled.run();
        unsubscribeHealthy.run();
    }

    @Test
    void droppingAStalledSubscriberLogsOneWarningNamingItsConversation() throws Exception {
        long conversation = conversation();
        var release = new CountDownLatch(1);
        var stalled = new StallingSink(release);
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, stalled);
        var turn = ConversationTurnStream.begin(conversation, generation());
        try {
            turn.publish(json(token("held")));
            assertTrue(stalled.stalled.await(5, TimeUnit.SECONDS));
            var filling = EventLogger.captureForTest(() -> {
                IntStream.range(0, ConversationTurnStream.MAX_QUEUED_FRAMES).forEach(i ->
                        turn.publish(json(token("q" + i))));
            });
            var dropping = EventLogger.captureForTest(() -> turn.publish(json(token("one too many"))));

            assertEquals(List.of(), filling, "a full queue alone is no drop");
            assertEquals(List.of(new EventLogger.Captured("WARN", "turn-stream", null, null,
                    "Closed 1 stream(s) of conversation " + conversation + " that fell too far behind its turn", null)),
                    dropping);
            assertTrue(stalled.closed.await(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            turn.end(json(COMPLETE));
        }
        unsubscribe.run();
    }

    @Test
    void aSubscriberOpeningMidTurnGetsTheTurnSoFarThenLive() {
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publish(json(INIT));
        turn.publish(json(token("a")));
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        turn.publish(json(token("b")));
        turn.end(json(COMPLETE));

        var heard = sink.awaitData(COMPLETE);
        assertEquals(List.of(INIT, token("a"), token("b"), COMPLETE), data(heard));
        assertIncreasing(heard);
        unsubscribe.run();
    }

    @Test
    void aReconnectInsideTheTurnGetsEveryLaterFrameOnce() {
        long conversation = conversation();
        var watching = new RecordingSink();
        var unsubscribeWatching = ConversationTurnStream.subscribe(conversation, null, watching);
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publish(json(INIT));
        turn.publish(json(token("a")));
        turn.publish(json(token("b")));
        var seen = watching.awaitData(token("b"));

        var reconnected = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, seen.get(1).id(), reconnected);
        turn.publish(json(token("c")));
        turn.end(json(COMPLETE));

        var all = watching.awaitData(COMPLETE);
        assertEquals(all.subList(2, 5), reconnected.awaitData(COMPLETE));
        unsubscribe.run();
        unsubscribeWatching.run();
    }

    @Test
    void aReconnectFromBeforeTheTurnGetsAResyncThenTheTurnsFramesWhileOneFromItsStartGetsNone() {
        long conversation = conversation();
        var watching = new RecordingSink();
        var unsubscribeWatching = ConversationTurnStream.subscribe(conversation, null, watching);
        var earlier = ConversationTurnStream.begin(conversation, generation());
        earlier.publish(json(INIT));
        earlier.end(json(COMPLETE));
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publish(json(INIT));
        var seen = watching.awaitData(COMPLETE);

        var stale = new RecordingSink();
        var unsubscribeStale = ConversationTurnStream.subscribe(conversation, seen.getFirst().id(), stale);
        var current = new RecordingSink();
        var unsubscribeCurrent = ConversationTurnStream.subscribe(conversation, seen.get(1).id(), current);
        turn.end(json(ERROR));

        var resynced = stale.awaitData(ERROR);
        assertEquals(List.of(RESYNC, INIT, ERROR), data(resynced));
        assertEquals(seen.get(1).id(), resynced.getFirst().id(), "the resync carries the id the kept frames follow");
        assertIncreasing(resynced);
        assertEquals(List.of(INIT, ERROR), data(current.awaitData(ERROR)), "the earlier turn's terminal was its last frame");
        unsubscribeStale.run();
        unsubscribeCurrent.run();
        unsubscribeWatching.run();
    }

    @Test
    void aLastIdAnotherConversationIssuedInsideThisOnesRangeResyncs() {
        long watched = conversation();
        long other = conversation();
        var watching = new RecordingSink();
        var watchingOther = new RecordingSink();
        var unsubscribeWatching = ConversationTurnStream.subscribe(watched, null, watching);
        var unsubscribeOther = ConversationTurnStream.subscribe(other, null, watchingOther);
        var turn = ConversationTurnStream.begin(watched, generation());
        var otherTurn = ConversationTurnStream.begin(other, generation());
        turn.publish(json(INIT));
        otherTurn.publish(json(INIT));
        turn.publish(json(token("a")));
        var seen = watching.awaitData(token("a"));
        long foreign = watchingOther.awaitData(INIT).getFirst().id();
        assertTrue(seen.getFirst().id() < foreign && foreign < seen.get(1).id(), "test precondition: inside the range");

        var confused = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(watched, foreign, confused);

        assertEquals(List.of(RESYNC, INIT, token("a")), data(confused.awaitData(token("a"))));
        turn.end(json(COMPLETE));
        otherTurn.end(json(COMPLETE));
        unsubscribe.run();
        unsubscribeWatching.run();
        unsubscribeOther.run();
    }

    @Test
    void aLastIdAboveTheLastIssuedResyncs() {
        long conversation = conversation();
        var watching = new RecordingSink();
        var unsubscribeWatching = ConversationTurnStream.subscribe(conversation, null, watching);
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publish(json(INIT));
        long last = watching.awaitData(INIT).getFirst().id();

        var ahead = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, last + 1, ahead);

        assertEquals(List.of(RESYNC, INIT), data(ahead.awaitData(INIT)));
        turn.end(json(COMPLETE));
        unsubscribe.run();
        unsubscribeWatching.run();
    }

    @Test
    void aReplayPastItsFrameCapResyncsUnlessTheClientSawTheLastFrameItDropped() {
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        int frames = ConversationTurnStream.MAX_REPLAY_FRAMES + 10;
        IntStream.range(0, frames).forEach(i -> turn.publish(json(token("t" + i))));
        String last = token("t" + (frames - 1));

        var opened = new RecordingSink();
        var unsubscribeOpened = ConversationTurnStream.subscribe(conversation, null, opened);
        var heard = opened.awaitData(last);
        assertEquals(ConversationTurnStream.MAX_REPLAY_FRAMES + 1, heard.size());
        assertEquals(RESYNC, heard.getFirst().data());
        assertEquals(token("t10"), heard.get(1).data(), "the oldest frames went first");
        long lastDropped = heard.getFirst().id();

        var sawIt = new RecordingSink();
        var unsubscribeSawIt = ConversationTurnStream.subscribe(conversation, lastDropped, sawIt);
        var resumed = sawIt.awaitData(last);
        assertEquals(heard.subList(1, heard.size()), resumed, "nothing it missed was dropped");

        var missedIt = new RecordingSink();
        var unsubscribeMissedIt = ConversationTurnStream.subscribe(conversation, lastDropped - 1, missedIt);
        assertEquals(RESYNC, missedIt.awaitData(last).getFirst().data());

        turn.end(json(COMPLETE));
        unsubscribeOpened.run();
        unsubscribeSawIt.run();
        unsubscribeMissedIt.run();
    }

    @Test
    void aReplayPastItsByteCapKeepsTheNewestFrame() {
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publish(json(INIT));
        var big = token("x".repeat((int) ConversationTurnStream.MAX_REPLAY_BYTES));
        turn.publish(json(big));

        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        assertEquals(List.of(RESYNC, big), data(sink.awaitData(big)));
        turn.end(json(COMPLETE));
        unsubscribe.run();
    }

    @Test
    void anIdleConversationSendsNothingUntilATurnStarts() {
        long conversation = conversation();
        var earlier = ConversationTurnStream.begin(conversation, generation());
        earlier.publish(json(INIT));
        var watching = new RecordingSink();
        var unsubscribeWatching = ConversationTurnStream.subscribe(conversation, null, watching);
        earlier.end(json(COMPLETE));
        var seen = watching.awaitData(COMPLETE);

        var fresh = new RecordingSink();
        var unsubscribeFresh = ConversationTurnStream.subscribe(conversation, null, fresh);
        var upToDate = new RecordingSink();
        var unsubscribeUpToDate = ConversationTurnStream.subscribe(conversation, seen.get(1).id(), upToDate);
        var missedTheEnd = new RecordingSink();
        var unsubscribeMissed = ConversationTurnStream.subscribe(conversation, seen.getFirst().id(), missedTheEnd);
        var next = ConversationTurnStream.begin(conversation, generation());
        next.publish(json(MARK));
        next.end(json(COMPLETE));

        assertEquals(List.of(MARK, COMPLETE), data(fresh.awaitData(COMPLETE)));
        assertEquals(List.of(MARK, COMPLETE), data(upToDate.awaitData(COMPLETE)));
        assertEquals(List.of(RESYNC, MARK, COMPLETE), data(missedTheEnd.awaitData(COMPLETE)),
                "the ended turn's frames are gone, so a client that missed its terminal resyncs");
        unsubscribeFresh.run();
        unsubscribeUpToDate.run();
        unsubscribeMissed.run();
        unsubscribeWatching.run();
    }

    @Test
    void aTurnThatEndsWithNoSubscriberLeavesNoStateAndOneWithASubscriberLeavesItUntilItGoes() {
        long conversation = conversation();
        assertNull(ConversationTurnStream.current(conversation));
        var turn = ConversationTurnStream.begin(conversation, generation());
        assertSame(turn, ConversationTurnStream.current(conversation));
        turn.publish(json(INIT));
        turn.end(json(COMPLETE));
        assertNull(ConversationTurnStream.current(conversation));
        assertFalse(ConversationTurnStream.holdsState(conversation));

        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, new RecordingSink());
        ConversationTurnStream.begin(conversation, generation()).end(json(COMPLETE));
        assertTrue(ConversationTurnStream.holdsState(conversation), "its subscriber keeps it");
        unsubscribe.run();
        assertFalse(ConversationTurnStream.holdsState(conversation));
        unsubscribe.run();
        assertFalse(ConversationTurnStream.holdsState(conversation), "a second unsubscribe changes nothing");
    }

    @Test
    void framesAfterATurnsTerminalAreDropped() {
        long conversation = conversation();
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publish(json(INIT));
        turn.end(json(COMPLETE));
        turn.publish(json(token("late")));
        turn.end(json(ERROR));
        turn.stop();
        assertFalse(turn.isOpen());
        var next = ConversationTurnStream.begin(conversation, generation());
        next.end(json(MARK));

        assertEquals(List.of(INIT, COMPLETE, MARK), data(sink.awaitData(MARK)));
        unsubscribe.run();
    }

    @Test
    void aStoppedTurnDropsTheTokensThatArriveAfterTheStop() {
        long conversation = conversation();
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publish(json(INIT));
        turn.publish(json(token("before")));
        turn.stop();
        turn.publish(json(token("after")));
        turn.end(json(COMPLETE));
        var next = ConversationTurnStream.begin(conversation, generation());
        next.end(json(MARK));

        assertEquals(List.of(INIT, token("before"), STOPPED, MARK), data(sink.awaitData(MARK)));
        unsubscribe.run();
    }

    @Test
    void aTurnStillOpenWhenTheNextBeginsEndsAsStoppedFirst() {
        long conversation = conversation();
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        var stopped = ConversationTurnStream.begin(conversation, generation());
        stopped.publish(json(token("old")));
        var next = ConversationTurnStream.begin(conversation, generation());
        stopped.publish(json(token("late")));
        stopped.end(json(COMPLETE));
        next.publish(json(INIT));
        next.end(json(MARK));

        assertFalse(stopped.isOpen());
        assertEquals(List.of(token("old"), STOPPED, INIT, MARK), data(sink.awaitData(MARK)));
        unsubscribe.run();
    }

    @Test
    void aStopEndsTheTurnThatAcquiredAtItsGenerationAndNoOther() {
        long conversation = conversation();
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        long acquired = generation();
        var turn = ConversationTurnStream.begin(conversation, acquired);
        turn.publish(json(INIT));

        ConversationTurnStream.stop(conversation, acquired - 1);
        assertTrue(turn.isOpen(), "a stop of another generation leaves the turn alone");
        ConversationTurnStream.stop(conversation, acquired);

        assertFalse(turn.isOpen());
        assertEquals(List.of(INIT, STOPPED), data(sink.awaitData(STOPPED)));
        unsubscribe.run();
    }

    @Test
    void aStoppedTurnsLateFramesCannotEndItsSuccessor() {
        long conversation = conversation();
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        long stoppedAt = generation();
        var stopped = ConversationTurnStream.begin(conversation, stoppedAt);
        stopped.publish(json(INIT));
        ConversationTurnStream.stop(conversation, stoppedAt);
        var successor = ConversationTurnStream.begin(conversation, generation());

        stopped.publish(json(token("late")));
        stopped.end(json(COMPLETE));
        stopped.stop();
        ConversationTurnStream.stop(conversation, stoppedAt);

        assertTrue(successor.isOpen());
        assertSame(successor, ConversationTurnStream.current(conversation));
        successor.end(json(MARK));
        assertEquals(List.of(INIT, STOPPED, MARK), data(sink.awaitData(MARK)));
        unsubscribe.run();
    }

    @Test
    void aTurnThatBeginsAfterANewerOnePublishesNothingAndLeavesItOpen() {
        long conversation = conversation();
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        long released = generation();
        var successor = ConversationTurnStream.begin(conversation, generation());

        var late = ConversationTurnStream.begin(conversation, released);
        late.publish(json(INIT));
        late.end(json(COMPLETE));

        assertFalse(late.isOpen());
        assertSame(successor, ConversationTurnStream.current(conversation));
        successor.end(json(MARK));
        var lateAfterTheEnd = ConversationTurnStream.begin(conversation, released);
        assertFalse(lateAfterTheEnd.isOpen(), "the channel remembers the newest generation while it is kept");
        assertNull(ConversationTurnStream.current(conversation));
        assertEquals(List.of(MARK), data(sink.awaitData(MARK)));
        unsubscribe.run();
    }

    @Test
    void theWriterInheritsNoInheritableThreadLocal() throws Exception {
        long conversation = conversation();
        var sender = new InheritableThreadLocal<String>();
        var seenSender = new AtomicReference<String>("unset");
        var seenVirtual = new AtomicReference<Boolean>();
        var written = new CountDownLatch(1);
        var sink = new ConversationTurnStream.Sink() {
            @Override
            public void write(byte[] event) {
                seenSender.set(sender.get());
                seenVirtual.set(Thread.currentThread().isVirtual());
                written.countDown();
            }

            @Override
            public void close() {
                // nothing to close
            }
        };
        Runnable unsubscribe;
        sender.set("the guest's turn");
        try {
            unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        } finally {
            sender.remove();
        }
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.end(json(COMPLETE));

        assertTrue(written.await(5, TimeUnit.SECONDS));
        assertNull(seenSender.get());
        assertEquals(Boolean.TRUE, seenVirtual.get());
        unsubscribe.run();
    }

    // --- JF-217: what a stop keeps of a turn's own output ---

    private static final ToolCallEvent SAVED_CALL =
            new ToolCallEvent("c1", "datetime", "clock", "{}", "noon", null, null, List.of());

    @Test
    void aStopReadsTheTurnsOwnTextSinceItsLastCommitAndOnlyItsTerminalFollows() {
        long conversation = conversation();
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        long generation = generation();
        var broadcast = TurnBroadcast.owning(conversation, generation);
        broadcast.token("Checking. ");
        broadcast.reasoning("Which clock?");
        ConversationTurnStream.turnCommitted(conversation, generation);
        broadcast.toolCall(SAVED_CALL);
        broadcast.token("It is ");
        broadcast.token("noon");

        var shown = new ConversationTurnStream.Unsaved("It is noon", "Which clock?");
        assertEquals(shown, ConversationTurnStream.holdForStop(conversation, generation));
        broadcast.token(" sharp");
        broadcast.status("Using tool: datetime");
        ConversationTurnStream.stop(conversation, generation);

        assertEquals(List.of("token", "reasoning", "tool_call", "token", "token", "stopped"),
                data(sink.awaitData(STOPPED)).stream().map(ConversationTurnStreamTest::type).toList());
        assertEquals(shown, broadcast.unsaved(), "the ended turn still says what it showed, for its own marker");
        unsubscribe.run();
    }

    @Test
    void onlyACommitOfTheTurnsOwnGenerationClearsItsTextAndAToolCallFrameNever() {
        long conversation = conversation();
        long generation = generation();
        var broadcast = TurnBroadcast.owning(conversation, generation);
        broadcast.token("Mine");
        broadcast.reasoning("Why");

        ConversationTurnStream.turnCommitted(conversation, generation - 1);
        broadcast.toolCall(SAVED_CALL);
        assertEquals(new ConversationTurnStream.Unsaved("Mine", "Why"), broadcast.unsaved());

        ConversationTurnStream.turnCommitted(conversation, generation);
        assertEquals(new ConversationTurnStream.Unsaved("", "Why"), broadcast.unsaved(),
                "a committed round saves its text, while its reasoning only a reply row would hold");
        broadcast.complete("Mine");
    }

    @Test
    void aStopReadsTheRoundUnderWayUntilTheTurnsOwnCommitSavesIt() {
        long conversation = conversation();
        long generation = generation();
        var broadcast = TurnBroadcast.owning(conversation, generation);

        var calls = List.of(new FunctionCall("send_email", "{\"to\":\"priya@example.com\"}"));
        ConversationTurnStream.roundStarted(conversation, generation - 1, calls);
        assertEquals(ConversationTurnStream.Unsaved.NONE, broadcast.unsaved(), "another turn's round is not this one's");
        ConversationTurnStream.roundStarted(conversation, generation, calls);
        assertEquals(new ConversationTurnStream.Unsaved("", "", calls), broadcast.unsaved());
        ConversationTurnStream.turnCommitted(conversation, generation);
        assertEquals(ConversationTurnStream.Unsaved.NONE, broadcast.unsaved());

        broadcast.complete("Sent");
    }

    @Test
    void aStopOfAnotherGenerationReadsNothingAndHoldsNothing() {
        long conversation = conversation();
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        long generation = generation();
        var broadcast = TurnBroadcast.owning(conversation, generation);
        broadcast.token("Mine");

        assertEquals(ConversationTurnStream.Unsaved.NONE, ConversationTurnStream.holdForStop(conversation, generation - 1));
        broadcast.token(" still");
        broadcast.complete("Mine still");

        assertEquals(List.of("token", "token", "complete"),
                data(sink.awaitData(complete("Mine still"))).stream().map(ConversationTurnStreamTest::type).toList());
        unsubscribe.run();
    }

    @Test
    void aJoiningBroadcastsTokensAndCallsLeaveTheTurnsOwnOutputAlone() {
        long conversation = conversation();
        var broadcast = TurnBroadcast.owning(conversation, generation());
        broadcast.token("Mine");
        var relay = TurnBroadcast.joining(conversation);
        relay.token(" and a run's");
        relay.reasoning("a run's thought");
        relay.toolCall(SAVED_CALL);

        assertEquals(new ConversationTurnStream.Unsaved("Mine", ""), broadcast.unsaved());
        assertEquals(ConversationTurnStream.Unsaved.NONE, relay.unsaved());
        broadcast.complete("Mine");
    }

    // --- JF-202: the replay rebuilds a long turn ---

    @Test
    void aFreshViewerOfALongTurnGetsItsInitThenItsMergedTextThenLiveWithNoResync() {
        long conversation = conversation();
        var broadcast = TurnBroadcast.owning(conversation, generation());
        broadcast.init(new Agent(), row(conversation));
        broadcast.token("It ");
        var text = new StringBuilder();
        IntStream.range(0, 10_000).forEach(i -> {
            broadcast.token("w" + i + " ");
            text.append('w').append(i).append(' ');
        });

        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        broadcast.token("live");
        broadcast.complete("done");

        var heard = data(sink.awaitData(complete("done")));
        assertEquals(5, heard.size(), "init, the first token, the merged text, the live token, the end: " + heard.size());
        assertEquals("init", type(heard.getFirst()));
        assertEquals("It ", JsonParser.parseString(heard.get(1)).getAsJsonObject().get("content").getAsString());
        assertEquals(delta(TurnFrames.Chunk.TOKEN, text.toString()), heard.get(2));
        assertEquals(delta(TurnFrames.Chunk.TOKEN, "live"), heard.get(3));
        unsubscribe.run();
    }

    @Test
    void aSubscriberWatchingLiveGetsEveryDeltaOfALongTurn() {
        long conversation = conversation();
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        var broadcast = TurnBroadcast.owning(conversation, generation());
        broadcast.token("It ");
        for (int i = 0; i < 10_000; i++) {
            broadcast.token("w" + i + " ");
            if (i % 1_000 == 999) sink.awaitCount(i + 2);
        }
        broadcast.complete("done");

        var heard = data(sink.awaitData(complete("done")));
        assertEquals(10_002, heard.size());
        assertEquals(delta(TurnFrames.Chunk.TOKEN, "w0 "), heard.get(1));
        assertEquals(delta(TurnFrames.Chunk.TOKEN, "w9999 "), heard.get(10_000));
        unsubscribe.run();
    }

    @Test
    void theReplayMergesADeltaOnlyIntoTheFrameBeforeItOfItsOwnKindAndNeverIntoInitOrTheFirstToken() {
        long conversation = conversation();
        var broadcast = TurnBroadcast.owning(conversation, generation());
        broadcast.init(new Agent(), row(conversation));
        broadcast.token("a");
        broadcast.token("b");
        broadcast.token("c");
        broadcast.reasoning("r");
        broadcast.reasoning("s");
        broadcast.status("Using tool: datetime");
        broadcast.token("d");
        broadcast.token("e");

        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        broadcast.complete("done");

        var heard = data(sink.awaitData(complete("done")));
        assertEquals(List.of("init", "token", "token", "reasoning", "status", "token", "complete"),
                heard.stream().map(ConversationTurnStreamTest::type).toList());
        assertEquals("a", JsonParser.parseString(heard.get(1)).getAsJsonObject().get("content").getAsString());
        assertEquals(List.of(delta(TurnFrames.Chunk.TOKEN, "bc"), delta(TurnFrames.Chunk.REASONING, "rs"),
                status("Using tool: datetime"), delta(TurnFrames.Chunk.TOKEN, "de")), heard.subList(2, 6));
        unsubscribe.run();
    }

    @Test
    void aLastIdMergedIntoALaterFrameResyncsThenGetsTheKeptFramesWhileTheMergedFramesOwnIdGetsNone() {
        long conversation = conversation();
        var watching = new RecordingSink();
        var unsubscribeWatching = ConversationTurnStream.subscribe(conversation, null, watching);
        var broadcast = TurnBroadcast.owning(conversation, generation());
        broadcast.init(new Agent(), row(conversation));
        broadcast.token("a");
        broadcast.token("b");
        broadcast.token("c");
        var live = watching.awaitData(delta(TurnFrames.Chunk.TOKEN, "c"));

        var merged = new RecordingSink();
        var unsubscribeMerged = ConversationTurnStream.subscribe(conversation, live.get(2).id(), merged);
        var upToDate = new RecordingSink();
        var unsubscribeUpToDate = ConversationTurnStream.subscribe(conversation, live.get(3).id(), upToDate);
        broadcast.complete("done");

        var resynced = merged.awaitData(complete("done"));
        assertEquals(List.of(RESYNC, live.getFirst().data(), live.get(1).data(), delta(TurnFrames.Chunk.TOKEN, "bc"),
                complete("done")), data(resynced));
        assertIncreasing(resynced);
        assertEquals(live.get(3).id(), resynced.get(3).id(), "the merged frame carries the id of the last delta in it");
        assertEquals(List.of(complete("done")), data(upToDate.awaitData(complete("done"))));
        unsubscribeMerged.run();
        unsubscribeUpToDate.run();
        unsubscribeWatching.run();
    }

    @Test
    void initOutlivesTheReplayCapAndTheResyncSitsWhereTheDroppedFramesWere() {
        long conversation = conversation();
        var broadcast = TurnBroadcast.owning(conversation, generation());
        broadcast.init(new Agent(), row(conversation));
        int frames = ConversationTurnStream.MAX_REPLAY_FRAMES + 10;
        IntStream.range(0, frames).forEach(i -> broadcast.status("s" + i));
        var last = status("s" + (frames - 1));

        var opened = new RecordingSink();
        var unsubscribeOpened = ConversationTurnStream.subscribe(conversation, null, opened);
        var heard = opened.awaitData(last);

        assertEquals(ConversationTurnStream.MAX_REPLAY_FRAMES + 1, heard.size(), "init, the resync, and every frame kept");
        assertEquals("init", type(heard.getFirst().data()));
        assertEquals(RESYNC, heard.get(1).data());
        assertEquals(status("s11"), heard.get(2).data(), "the oldest frames after init went first");
        assertIncreasing(heard);
        var fromInit = new RecordingSink();
        var unsubscribeFromInit = ConversationTurnStream.subscribe(conversation, heard.getFirst().id(), fromInit);
        assertEquals(heard, fromInit.awaitData(last), "a client that saw only init missed the dropped frames");
        var fromResync = new RecordingSink();
        var unsubscribeFromResync = ConversationTurnStream.subscribe(conversation, heard.get(1).id(), fromResync);
        assertEquals(heard.subList(2, heard.size()), fromResync.awaitData(last), "one that saw the resync missed nothing kept");
        broadcast.complete("done");
        unsubscribeOpened.run();
        unsubscribeFromInit.run();
        unsubscribeFromResync.run();
    }

    @Test
    void aMergedRunJustUnderTheReplayCapIsKeptWholeForAFreshViewer() {
        long conversation = conversation();
        var broadcast = TurnBroadcast.owning(conversation, generation());
        broadcast.init(new Agent(), row(conversation));
        broadcast.token("It ");
        var text = new StringBuilder();
        IntStream.range(0, 2_000).forEach(i -> {
            broadcast.token(thousandBytes(i));
            text.append(thousandBytes(i));
        });

        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        broadcast.complete("done");

        var heard = data(sink.awaitData(complete("done")));
        var caughtUp = heard.subList(0, heard.size() - 1);
        assertEquals("init", type(caughtUp.getFirst()));
        assertEquals("It ", content(caughtUp.get(1)), "the first token is kept as it came");
        assertEquals(List.of("token"), caughtUp.subList(2, caughtUp.size()).stream()
                .map(ConversationTurnStreamTest::type).distinct().toList(), "no resync, only the run's text");
        assertEquals(text.toString(), String.join("", caughtUp.subList(2, caughtUp.size()).stream()
                .map(ConversationTurnStreamTest::content).toList()), "the whole run, in order");
        unsubscribe.run();
    }

    @Test
    void aMergedRunPastTheReplayCapKeepsItsNewestTextUnderTheCapAfterInitAndAResync() {
        long conversation = conversation();
        var broadcast = TurnBroadcast.owning(conversation, generation());
        broadcast.init(new Agent(), row(conversation));
        broadcast.token("It ");
        var text = new StringBuilder();
        IntStream.range(0, 2_600).forEach(i -> {
            broadcast.token(thousandBytes(i));
            text.append(thousandBytes(i));
        });

        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        broadcast.complete("done");

        var heard = data(sink.awaitData(complete("done")));
        var caughtUp = heard.subList(0, heard.size() - 1);
        assertEquals("init", type(caughtUp.getFirst()));
        assertEquals(RESYNC, caughtUp.get(1));
        var kept = caughtUp.subList(2, caughtUp.size());
        assertEquals(List.of("token"), kept.stream().map(ConversationTurnStreamTest::type).distinct().toList());
        var keptText = String.join("", kept.stream().map(ConversationTurnStreamTest::content).toList());
        assertTrue(text.toString().endsWith(keptText), "what is kept is the run's newest text");
        assertTrue(keptText.length() > ConversationTurnStream.MAX_REPLAY_BYTES / 2,
                "most of the cap still holds text: " + keptText.length());
        long replayed = caughtUp.getFirst().length() + kept.stream().mapToLong(String::length).sum();
        assertTrue(replayed <= ConversationTurnStream.MAX_REPLAY_BYTES, "the replay is held under its cap: " + replayed);
        unsubscribe.run();
    }

    @Test
    void aTerminalObserverHearsEachTurnsEndOnceOnThePublishingThreadUntilItIsRemoved() throws Exception {
        long conversation = conversation();
        var heard = new CopyOnWriteArrayList<String>();
        var remove = ConversationTurnStream.observeTerminalFramesForTest((id, frame) -> {
            if (id == conversation) {
                heard.add(Thread.currentThread().getName() + " " + new String(frame, StandardCharsets.UTF_8));
            }
        });
        try {
            var completed = ConversationTurnStream.begin(conversation, generation());
            completed.publish(json(STATUS));
            var publisher = Thread.ofPlatform().name("terminal-publisher").start(() -> completed.end(json(COMPLETE)));
            publisher.join(10_000);
            completed.end(json(ERROR));
            long stopped = generation();
            ConversationTurnStream.begin(conversation, stopped);
            ConversationTurnStream.stop(conversation, stopped);
        } finally {
            remove.run();
        }
        ConversationTurnStream.begin(conversation, generation()).end(json(COMPLETE));

        assertEquals(List.of("terminal-publisher " + COMPLETE, Thread.currentThread().getName() + " " + STOPPED), heard);
    }

    // --- the process-wide replay budget (JF-209) ---

    @Test
    void theReplayKeptAcrossConversationsStaysWithinTheBudgetByEvictingTheOldestFramesFirst() {
        int frameBytes = 64 * 1024;
        int perConversation = (int) (ConversationTurnStream.MAX_REPLAY_BYTES / frameBytes) - 1;
        // Twice the budget, so even a budget full of an earlier class's frames, which are older, cannot spare the first.
        int conversations = (int) (2 * ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES / ((long) perConversation * frameBytes)) + 1;
        var ids = new ArrayList<Long>();
        var turns = new ArrayList<ConversationTurnStream.Turn>();
        try {
            IntStream.range(0, conversations).forEach(c -> {
                long conversation = conversation();
                var turn = ConversationTurnStream.begin(conversation, generation());
                ids.add(conversation);
                turns.add(turn);
                turn.publishInit(json(INIT));
                var frame = sized(status("c" + c), frameBytes);
                IntStream.range(0, perConversation).forEach(_ -> turn.publish(frame));
                assertTrue(ConversationTurnStream.replayBytes() <= ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES,
                        "held " + ConversationTurnStream.replayBytes() + " after conversation " + c);
            });
            assertTrue(ConversationTurnStream.replayBytes() > ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES - frameBytes,
                    "only what the budget needed went: " + ConversationTurnStream.replayBytes());

            var kept = new ArrayList<Integer>();
            IntStream.range(0, conversations).forEach(c -> {
                var heard = data(caughtUp(ids.get(c)));
                assertEquals(INIT, heard.getFirst(), "conversation " + c + " keeps its init whatever goes");
                var frames = heard.stream().filter(f -> !INIT.equals(f) && !RESYNC.equals(f)).toList();
                assertEquals(perConversation != frames.size(), heard.contains(RESYNC),
                        "conversation " + c + " resyncs exactly when it lost a frame: " + frames.size());
                kept.add(frames.size());
            });
            assertEquals(0, kept.getFirst(), "the first conversation's frames, the oldest, went: " + kept);
            assertEquals(perConversation, kept.getLast(), "the newest conversation kept every frame: " + kept);
            IntStream.range(1, conversations)
                    .forEach(c -> assertTrue(kept.get(c - 1) == 0 || kept.get(c) == perConversation,
                            "frames go oldest first, across conversations: " + kept));
        } finally {
            for (var turn : turns) turn.end(json(COMPLETE));
        }
    }

    @Test
    void manyConcurrentTurnsWithNoSubscriberNeverHoldMoreReplayThanTheBudget() throws Exception {
        long before = ConversationTurnStream.replayBytes();
        int publishers = 8;
        int perPublisher = 8;
        int framesEach = 48;
        var turns = new CopyOnWriteArrayList<ConversationTurnStream.Turn>();
        var running = new AtomicBoolean(true);
        var most = new AtomicLong();
        var sampler = Thread.ofPlatform().start(() -> {
            while (running.get()) most.accumulateAndGet(ConversationTurnStream.replayBytes(), Math::max);
        });
        var go = new CountDownLatch(1);
        var threads = new ArrayList<Thread>();
        try {
            IntStream.range(0, publishers).forEach(p -> {
                int publisher = p;
                threads.add(Thread.ofPlatform().start(() -> {
                    awaitQuietly(go);
                    var mine = new ArrayList<ConversationTurnStream.Turn>();
                    IntStream.range(0, perPublisher).forEach(_ -> {
                        var turn = ConversationTurnStream.begin(conversation(), generation());
                        turn.publishInit(json(INIT));
                        mine.add(turn);
                        turns.add(turn);
                    });
                    var frame = sized(status("p" + publisher), 64 * 1024);
                    var delta = "y".repeat(8 * 1024);
                    IntStream.range(0, framesEach).forEach(_ -> {
                        for (var turn : mine) {
                            turn.publish(frame);
                            turn.publishDelta(TurnFrames.Chunk.TOKEN, delta, TurnFrames.chunk(TurnFrames.Chunk.TOKEN, delta), false);
                        }
                    });
                }));
            });
            go.countDown();
            for (var thread : threads) thread.join(60_000);
        } finally {
            running.set(false);
            sampler.join(10_000);
            for (var turn : turns) turn.end(json(COMPLETE));
        }

        assertEquals(publishers * perPublisher, turns.size(), "test precondition: every turn ran");
        assertTrue(most.get() > ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES / 2,
                "test precondition: the turns pressed on the budget: " + most.get());
        assertTrue(most.get() <= ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES, "the most ever held: " + most.get());
        assertTrue(ConversationTurnStream.replayBytes() <= before,
                "the ended turns gave back all they held: " + ConversationTurnStream.replayBytes() + " > " + before);
    }

    @Test
    void theReplayCountsEachKeptFrameAndAMergedDeltaByItsTextAndGivesItAllBackWhenTheTurnEnds() {
        long before = ConversationTurnStream.replayBytes();
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publishInit(json(INIT));
        turn.publish(json(STATUS));
        var first = TurnFrames.chunk(TurnFrames.Chunk.TOKEN, "It ");
        turn.publishDelta(TurnFrames.Chunk.TOKEN, "It ", first, false);
        turn.publishDelta(TurnFrames.Chunk.TOKEN, "is", TurnFrames.chunk(TurnFrames.Chunk.TOKEN, "is"), false);

        assertEquals(first.length + "is".length(), delta(TurnFrames.Chunk.TOKEN, "It is").length(),
                "test precondition: the merged frame is as long as the first plus the second's text");
        assertEquals(before + INIT.length() + STATUS.length() + delta(TurnFrames.Chunk.TOKEN, "It is").length(),
                ConversationTurnStream.replayBytes());
        turn.end(json(COMPLETE));
        assertEquals(before, ConversationTurnStream.replayBytes());
    }

    // --- a model call's deltas taken back while no view can have them (JF-678) ---

    @Test
    void aCallsDeltasNoViewSawAreTakenBackSoAViewOpenedLaterGetsOnlyWhatCameBeforeTheCall() {
        long before = ConversationTurnStream.replayBytes();
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publishInit(json(INIT));
        ownDelta(turn, TurnFrames.Chunk.TOKEN, "Before. ");
        var mark = turn.markCall();
        ownDelta(turn, TurnFrames.Chunk.TOKEN, "Lost ");
        ownDelta(turn, TurnFrames.Chunk.REASONING, "Lost why");
        ownDelta(turn, TurnFrames.Chunk.TOKEN, "text");

        assertTrue(turn.takeBack(mark));

        assertEquals(List.of(INIT, delta(TurnFrames.Chunk.TOKEN, "Before. ")), data(caughtUp(conversation)));
        assertEquals(new ConversationTurnStream.Unsaved("Before. ", ""), turn.unsaved());
        assertEquals(before + INIT.length() + delta(TurnFrames.Chunk.TOKEN, "Before. ").length(),
                ConversationTurnStream.replayBytes(), "the taken-back frames gave back their room");
        ownDelta(turn, TurnFrames.Chunk.TOKEN, "After.");
        assertEquals(List.of(INIT, delta(TurnFrames.Chunk.TOKEN, "Before. "), delta(TurnFrames.Chunk.TOKEN, "After.")),
                data(caughtUp(conversation)), "the next delta does not merge into a frame kept before the call");
        assertEquals(new ConversationTurnStream.Unsaved("Before. After.", ""), turn.unsaved());
        turn.end(json(COMPLETE));
        assertEquals(before, ConversationTurnStream.replayBytes());
    }

    @Test
    void aCallsDeltasAreTakenBackAgainAfterEachRetryFromTheSameMark() {
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publishInit(json(INIT));
        var mark = turn.markCall();
        ownDelta(turn, TurnFrames.Chunk.TOKEN, "First try");
        assertTrue(turn.takeBack(mark));
        ownDelta(turn, TurnFrames.Chunk.TOKEN, "Second try");

        assertTrue(turn.takeBack(mark));

        assertEquals(List.of(INIT), data(caughtUp(conversation)));
        assertEquals(ConversationTurnStream.Unsaved.NONE, turn.unsaved());
        turn.end(json(COMPLETE));
    }

    @Test
    void aCallsDeltasStandWhenAViewWasOpenAsTheCallBegan() {
        long conversation = conversation();
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publishInit(json(INIT));
        var mark = turn.markCall();
        ownDelta(turn, TurnFrames.Chunk.TOKEN, "Seen");
        sink.awaitData(delta(TurnFrames.Chunk.TOKEN, "Seen"));
        unsubscribe.run();

        assertFalse(turn.takeBack(mark));

        assertEquals(List.of(INIT, delta(TurnFrames.Chunk.TOKEN, "Seen")), data(caughtUp(conversation)));
        assertEquals(new ConversationTurnStream.Unsaved("Seen", ""), turn.unsaved());
        turn.end(json(COMPLETE));
    }

    @Test
    void aCallsDeltasStandWhenAViewOpenedAndClosedWhileTheCallRan() {
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publishInit(json(INIT));
        var mark = turn.markCall();
        ownDelta(turn, TurnFrames.Chunk.TOKEN, "Caught up on");
        caughtUp(conversation);

        assertFalse(turn.takeBack(mark), "the view that came and went was sent the delta in its catch-up");

        assertEquals(List.of(INIT, delta(TurnFrames.Chunk.TOKEN, "Caught up on")), data(caughtUp(conversation)));
        turn.end(json(COMPLETE));
    }

    @Test
    void aCallsDeltasStandWhenAFrameNotTheTurnsOwnReplyWentOutWhileTheCallRan() {
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publishInit(json(INIT));
        var mark = turn.markCall();
        ownDelta(turn, TurnFrames.Chunk.TOKEN, "Own");
        turn.publish(json(STATUS));
        turn.publishDelta(TurnFrames.Chunk.TOKEN, " relayed", TurnFrames.chunk(TurnFrames.Chunk.TOKEN, " relayed"), false);

        assertFalse(turn.takeBack(mark), "a coding run's relay published into the turn during the call");

        assertEquals(List.of(INIT, delta(TurnFrames.Chunk.TOKEN, "Own"), STATUS,
                delta(TurnFrames.Chunk.TOKEN, " relayed")), data(caughtUp(conversation)));
        assertEquals(new ConversationTurnStream.Unsaved("Own", ""), turn.unsaved());
        turn.end(json(COMPLETE));
    }

    @Test
    void aCallsDeltasAreTakenBackWhenTheOnlyOtherFramesCameBeforeTheCall() {
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publishInit(json(INIT));
        turn.publish(json(STATUS));
        var mark = turn.markCall();
        ownDelta(turn, TurnFrames.Chunk.TOKEN, "Lost");

        assertTrue(turn.takeBack(mark));

        assertEquals(List.of(INIT, STATUS), data(caughtUp(conversation)));
        assertEquals(ConversationTurnStream.Unsaved.NONE, turn.unsaved());
        turn.end(json(COMPLETE));
    }

    @Test
    void aStoppingTurnsDeltasStandForItsStopMarker() {
        long conversation = conversation();
        long generation = generation();
        var turn = ConversationTurnStream.begin(conversation, generation);
        turn.publishInit(json(INIT));
        var mark = turn.markCall();
        ownDelta(turn, TurnFrames.Chunk.TOKEN, "Half");

        assertEquals(new ConversationTurnStream.Unsaved("Half", ""),
                ConversationTurnStream.holdForStop(conversation, generation));
        assertFalse(turn.takeBack(mark));

        ConversationTurnStream.stop(conversation, generation);
        assertFalse(turn.takeBack(mark), "an ended turn has nothing to take back");
        assertEquals(new ConversationTurnStream.Unsaved("Half", ""), turn.unsaved());
    }

    @Test
    void aTakenBackFirstTokenLeavesTheTurnsNextTokenItsFirst() {
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publishInit(json(INIT));
        var mark = turn.markCall();
        assertTrue(turn.claimFirstToken());
        turn.publishFirstToken(json(token("Gone")), "Gone");

        assertTrue(turn.takeBack(mark));

        assertTrue(turn.claimFirstToken(), "the token that was first is gone, so the next one is");
        var later = turn.markCall();
        turn.publishFirstToken(json(token("Kept")), "Kept");
        assertTrue(turn.takeBack(later));
        assertFalse(turn.claimFirstToken(), "a token claimed first before the call stays first");
        turn.end(json(COMPLETE));
    }

    private static void ownDelta(ConversationTurnStream.Turn turn, TurnFrames.Chunk kind, String content) {
        turn.publishDelta(kind, content, TurnFrames.chunk(kind, content), true);
    }

    @Test
    void aFrameAHeldStopDropsGivesBackTheReplayRoomItReserved() {
        long before = ConversationTurnStream.replayBytes();
        long conversation = conversation();
        long generation = generation();
        var turn = ConversationTurnStream.begin(conversation, generation);
        turn.publishInit(json(INIT));
        ConversationTurnStream.holdForStop(conversation, generation);

        turn.publish(json(STATUS));
        turn.publishDelta(TurnFrames.Chunk.TOKEN, "late", TurnFrames.chunk(TurnFrames.Chunk.TOKEN, "late"), true);

        assertEquals(before + INIT.length(), ConversationTurnStream.replayBytes());
        ConversationTurnStream.stop(conversation, generation);
        assertEquals(before, ConversationTurnStream.replayBytes());
    }

    @Test
    void aFrameLargerThanTheWholeBudgetIsNotKeptAndCostsNoOtherConversationItsFrames() throws Exception {
        long other = conversation();
        var otherTurn = ConversationTurnStream.begin(other, generation());
        otherTurn.publishInit(json(INIT));
        otherTurn.publish(json(STATUS));
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publishInit(json(INIT));
        turn.publish(json(MARK));
        var huge = sized(status("huge"), (int) ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES + 1);
        // Compared in place: the frame is 64 MiB, and a test JVM holds only so many copies of it.
        var liveData = new CopyOnWriteArrayList<String>();
        var liveHeardHuge = new CountDownLatch(3);
        var liveHeard = new CountDownLatch(4);
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, new ConversationTurnStream.Sink() {
            @Override
            public void write(byte[] event) {
                int data = indexOf(event, (byte) '\n') + 1 + "data: ".length();
                boolean whole = event.length - data - 2 == huge.length
                        && Arrays.equals(event, data, event.length - 2, huge, 0, huge.length);
                liveData.add(whole ? "the huge frame" : parse(new String(event, StandardCharsets.UTF_8)).data());
                liveHeardHuge.countDown();
                liveHeard.countDown();
            }

            @Override
            public void close() {
                // nothing to release
            }
        });
        try {
            long before = ConversationTurnStream.replayBytes();
            turn.publish(huge);
            // Queued behind it, any frame would pass the subscriber's queue cap and drop it.
            assertTrue(liveHeardHuge.await(10, TimeUnit.SECONDS), "the live subscriber heard " + liveData);
            turn.publish(json(STATUS));

            assertTrue(liveHeard.await(10, TimeUnit.SECONDS), "the live subscriber heard " + liveData);
            assertEquals(List.of(INIT, MARK, "the huge frame", STATUS), liveData, "a live subscriber still gets it");
            assertEquals(List.of(INIT, RESYNC, STATUS), data(caughtUp(conversation)),
                    "a late one resyncs past it and what came before it");
            assertEquals(List.of(INIT, STATUS), data(caughtUp(other)), "another conversation keeps its frames");
            assertEquals(before - MARK.length() + STATUS.length(), ConversationTurnStream.replayBytes(),
                    "the frame took no room, and what it cost its own replay went");
        } finally {
            unsubscribe.run();
            turn.end(json(COMPLETE));
            otherTurn.end(json(COMPLETE));
        }
    }

    @Test
    void aFrameThatFillsTheBudgetToTheByteEvictsNothingAndOneByteMoreEvictsTheOldestFrame() {
        evictEveryKeptFrame();
        long other = conversation();
        var otherTurn = ConversationTurnStream.begin(other, generation());
        otherTurn.publishInit(json(INIT));
        otherTurn.publish(json(STATUS));
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        try {
            turn.publishInit(json(INIT));
            turn.publish(sized(status("fill"), (int) (ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES
                    - ConversationTurnStream.replayBytes())));

            assertEquals(ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES, ConversationTurnStream.replayBytes());
            assertEquals(List.of(INIT, STATUS), data(caughtUp(other)), "a frame that fits to the byte evicts nothing");
        } finally {
            turn.end(json(COMPLETE));
        }

        long next = conversation();
        var nextTurn = ConversationTurnStream.begin(next, generation());
        try {
            nextTurn.publishInit(json(INIT));
            nextTurn.publish(sized(status("fill"), (int) (ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES
                    - ConversationTurnStream.replayBytes() + 1)));

            assertEquals(ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES - STATUS.length() + 1,
                    ConversationTurnStream.replayBytes(), "the frame is kept in the room the oldest one left");
            assertEquals(List.of(INIT, RESYNC), data(caughtUp(other)), "one byte over, the oldest frame went");
        } finally {
            nextTurn.end(json(COMPLETE));
            otherTurn.end(json(COMPLETE));
        }
    }

    @Test
    void aFrameThatFindsOnlyInitsHeldIsNotKeptAndALateViewerResyncsPastIt() {
        evictEveryKeptFrame();
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        try {
            turn.publishInit(json(INIT));
            long held = ConversationTurnStream.replayBytes();
            turn.publish(sized(status("over"), (int) (ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES - held + 1)));

            assertEquals(held, ConversationTurnStream.replayBytes(), "the frame took no room");
            turn.publish(json(STATUS));
            assertEquals(List.of(INIT, RESYNC, STATUS), data(caughtUp(conversation)),
                    "a late viewer resyncs past the frame it cannot have, then gets the next one");
            assertEquals(held + STATUS.length(), ConversationTurnStream.replayBytes());
        } finally {
            turn.end(json(COMPLETE));
        }
    }

    @Test
    void anInitThatFindsNoRoomIsNotKeptSoALateViewerStartsAtAResync() {
        evictEveryKeptFrame();
        long full = conversation();
        var fullTurn = ConversationTurnStream.begin(full, generation());
        long conversation = conversation();
        var turn = ConversationTurnStream.begin(conversation, generation());
        try {
            fullTurn.publishInit(sized(status("init"), (int) (ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES
                    - ConversationTurnStream.replayBytes())));
            assertEquals(ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES, ConversationTurnStream.replayBytes(),
                    "test precondition: an init, which nothing evicts, fills the budget");

            turn.publishInit(json(INIT));

            assertEquals(ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES, ConversationTurnStream.replayBytes(),
                    "the init took no room");
            assertEquals(List.of(RESYNC), data(caughtUp(conversation)), "a late viewer reloads the conversation's rows");
            fullTurn.end(json(COMPLETE));
            turn.publish(json(STATUS));
            assertEquals(List.of(RESYNC, STATUS), data(caughtUp(conversation)), "and gets what the turn keeps once there is room");
        } finally {
            fullTurn.end(json(COMPLETE));
            turn.end(json(COMPLETE));
        }
    }

    // --- forget and shutdown (JF-209) ---

    @Test
    void forgettingAConversationClosesEveryStreamEndsItsTurnAndLeavesNoState() throws Exception {
        long before = ConversationTurnStream.replayBytes();
        long conversation = conversation();
        var first = new RecordingSink();
        var second = new RecordingSink();
        ConversationTurnStream.subscribe(conversation, null, first);
        ConversationTurnStream.subscribe(conversation, null, second);
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publishInit(json(INIT));
        first.awaitData(INIT);
        second.awaitData(INIT);

        ConversationTurnStream.forget(conversation);

        assertTrue(first.closed.await(5, TimeUnit.SECONDS), "the first stream closed");
        assertTrue(second.closed.await(5, TimeUnit.SECONDS), "the second stream closed");
        assertFalse(turn.isOpen());
        assertNull(ConversationTurnStream.current(conversation));
        assertFalse(ConversationTurnStream.holdsState(conversation));
        assertEquals(before, ConversationTurnStream.replayBytes());
        turn.publish(json(STATUS));
        turn.end(json(COMPLETE));
        assertFalse(ConversationTurnStream.holdsState(conversation), "the forgotten turn publishes nothing more");
        assertEquals(List.of(INIT), data(first.raw().stream().map(ConversationTurnStreamTest::parse).toList()),
                "the stream got nothing after it closed");
    }

    @Test
    void forgettingAConversationWithOnlyAStreamClosesItAndOneWithNothingIsANoOp() throws Exception {
        long watched = conversation();
        var sink = new RecordingSink();
        ConversationTurnStream.subscribe(watched, null, sink);
        long untouched = conversation();

        ConversationTurnStream.forget(watched);
        ConversationTurnStream.forget(untouched);

        assertTrue(sink.closed.await(5, TimeUnit.SECONDS));
        assertFalse(ConversationTurnStream.holdsState(watched));
        assertFalse(ConversationTurnStream.holdsState(untouched));
        var next = ConversationTurnStream.begin(untouched, generation());
        assertSame(next, ConversationTurnStream.current(untouched), "a later turn there begins as on any conversation");
        next.end(json(COMPLETE));
    }

    @Test
    void shutdownClosesEveryStreamAndEndsEveryWriterWhereverItStands() throws Exception {
        long conversation = conversation();
        var idle = new RecordingSink();
        var release = new CountDownLatch(1);
        var stalled = new StallingSink(release);
        var unsubscribeIdle = ConversationTurnStream.subscribe(conversation, null, idle);
        var unsubscribeStalled = ConversationTurnStream.subscribe(conversation, null, stalled);
        var turn = ConversationTurnStream.begin(conversation, generation());
        try {
            turn.publishInit(json(INIT));
            idle.awaitData(INIT);
            assertTrue(stalled.stalled.await(5, TimeUnit.SECONDS), "test precondition: one writer is mid-write");
            turn.publish(json(STATUS));
            idle.awaitData(STATUS);

            ConversationTurnStream.shutdownForTest(conversation);

            assertTrue(idle.closed.await(5, TimeUnit.SECONDS), "the idle stream closed");
            assertTrue(stalled.closed.await(5, TimeUnit.SECONDS), "the stalled stream closed while its write was blocked");
            assertEquals(0, ConversationTurnStream.subscriberCount(conversation));
            var idleWriter = idle.writer.get();
            idleWriter.join(5_000);
            assertFalse(idleWriter.isAlive(), "the idle writer ended at its pill");
            // Stands in for the closed socket failing the write blocked on it.
            release.countDown();
            stalled.writer.get().join(5_000);
            assertFalse(stalled.writer.get().isAlive(), "the stalled writer ended once its write returned");
            assertEquals(1, stalled.writes.get(), "and wrote none of the frames queued behind it");
            turn.publish(json(MARK));
            assertEquals(List.of(INIT, STATUS), data(idle.awaitData(STATUS)));
            assertEquals(2, idle.raw().size(), "no frame reaches a stream after shutdown");
        } finally {
            release.countDown();
            turn.end(json(COMPLETE));
            unsubscribeIdle.run();
            unsubscribeStalled.run();
        }
        assertFalse(ConversationTurnStream.holdsState(conversation));
    }

    @Test
    void shutdownLeavesTheTurnRunningAndALaterStreamGetsIt() {
        long conversation = conversation();
        var before = new RecordingSink();
        ConversationTurnStream.subscribe(conversation, null, before);
        var turn = ConversationTurnStream.begin(conversation, generation());
        turn.publishInit(json(INIT));

        ConversationTurnStream.shutdownForTest(conversation);

        assertTrue(turn.isOpen(), "shutdown closes streams, not turns");
        var after = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, after);
        turn.end(json(COMPLETE));
        assertEquals(List.of(INIT, COMPLETE), data(after.awaitData(COMPLETE)));
        unsubscribe.run();
        assertFalse(ConversationTurnStream.holdsState(conversation));
    }

    // --- helpers ---

    /** {@code frame} padded, inside its content, to exactly {@code bytes} bytes of JSON. */
    private static byte[] sized(String frame, int bytes) {
        var head = frame.substring(0, frame.length() - 2);
        var json = new byte[bytes];
        var start = head.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(start, 0, json, 0, start.length);
        Arrays.fill(json, start.length, bytes - 2, (byte) 'x');
        json[bytes - 2] = '"';
        json[bytes - 1] = '}';
        return json;
    }

    /**
     * Evict every frame any conversation's replay keeps, an earlier class's included, so each frame a test keeps after
     * this is the only one there to evict: a frame of the whole budget evicts them all, whether or not it then fits.
     */
    private static void evictEveryKeptFrame() {
        var sweep = ConversationTurnStream.begin(conversation(), generation());
        sweep.publish(sized(status("sweep"), (int) ConversationTurnStream.MAX_TOTAL_REPLAY_BYTES));
        sweep.end(json(COMPLETE));
    }

    /**
     * What a subscriber opening now with no last id gets: the turn's kept frames. The turn must keep its {@code init},
     * or have lost a frame, so there is a first write, and publish nothing while this reads.
     */
    private static List<Event> caughtUp(long conversation) {
        var sink = new RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(conversation, null, sink);
        try {
            // The writer waits on its queue only once it has written every catch-up frame. Polled every 1 ms, not
            // the fixture's 10, since many tests wait for a catch-up.
            AwaitFixture.await().pollInterval(Duration.ofMillis(1)).untilAsserted(() -> {
                var writer = sink.writer.get();
                assertNotNull(writer, "the catch-up never started");
                assertEquals(Thread.State.WAITING, writer.getState(), "the catch-up never finished: " + sink.raw().size());
            });
            return sink.raw().stream().map(ConversationTurnStreamTest::parse).toList();
        } finally {
            unsubscribe.run();
        }
    }

    private static int indexOf(byte[] bytes, byte b) {
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == b) return i;
        }
        return -1;
    }

    /** A delta of 1,000 ASCII bytes that names its place in the run. */
    private static String thousandBytes(int i) {
        return "%06d".formatted(i) + "x".repeat(994);
    }

    private static String content(String frame) {
        return JsonParser.parseString(frame).getAsJsonObject().get("content").getAsString();
    }

    private static Conversation row(long conversationId) {
        var conversation = new Conversation();
        conversation.id = conversationId;
        return conversation;
    }

    private static String delta(TurnFrames.Chunk kind, String content) {
        return new String(TurnFrames.chunk(kind, content), StandardCharsets.UTF_8);
    }

    private static String complete(String content) {
        return new String(TurnFrames.json(TurnFrames.complete(content)), StandardCharsets.UTF_8);
    }

    private static String status(String content) {
        return new String(TurnFrames.json(TurnFrames.status(content)), StandardCharsets.UTF_8);
    }

    private static String type(String frame) {
        return JsonParser.parseString(frame).getAsJsonObject().get("type").getAsString();
    }

    record Event(long id, String data) {}

    private static final AtomicLong GENERATIONS = new AtomicLong();

    /** A queue generation newer than any this class has begun a turn with. */
    static long generation() {
        return GENERATIONS.incrementAndGet();
    }

    private static long conversation() {
        // Far above any row id, so no other class's conversation shares the state.
        return ThreadLocalRandom.current().nextLong(1L << 50, 1L << 52);
    }

    private static String token(String content) {
        return "{\"type\":\"token\",\"content\":\"" + content + "\"}";
    }

    private static byte[] json(String frame) {
        return frame.getBytes(StandardCharsets.UTF_8);
    }

    static List<String> data(List<Event> events) {
        return events.stream().map(Event::data).toList();
    }

    private static void assertIncreasing(List<Event> events) {
        IntStream.range(1, events.size()).forEach(i -> assertTrue(events.get(i).id() > events.get(i - 1).id(),
                "id " + events.get(i).id() + " follows " + events.get(i - 1).id()));
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    static Event parse(String raw) {
        var matcher = EVENT.matcher(raw);
        assertTrue(matcher.matches(), "not one whole event: " + raw.substring(0, Math.min(200, raw.length())));
        return new Event(Long.parseLong(matcher.group(1)), matcher.group(2));
    }

    /** Records every event; {@link #awaitData} waits for the frame that ends what a test expects. */
    static final class RecordingSink implements ConversationTurnStream.Sink {
        private static final Pattern CUE = Pattern.compile("\\Adata: \\{\"type\":\"(rows|queue)\"\\}\n\n\\z");

        private final List<String> raw = new ArrayList<>(); // guarded by this
        private final List<String> cues = new ArrayList<>(); // guarded by this
        private final boolean keepsCues;
        final AtomicReference<Thread> writer = new AtomicReference<>();
        final CountDownLatch closed = new CountDownLatch(1);

        RecordingSink() {
            this(false);
        }

        /**
         * @param keepsCues whether a {@code rows} or {@code queue} cue is recorded among the other writes; otherwise it
         *                  is set apart in {@link #cues}, since a queue cue goes out on every acquire and release, and a
         *                  test about a turn's frames would have to step over each
         */
        RecordingSink(boolean keepsCues) {
            this.keepsCues = keepsCues;
        }

        @Override
        public synchronized void write(byte[] event) {
            writer.set(Thread.currentThread());
            var written = new String(event, StandardCharsets.UTF_8);
            if (!keepsCues && CUE.matcher(written).matches()) cues.add(written);
            else raw.add(written);
            notifyAll();
        }

        synchronized List<String> cues() {
            return List.copyOf(cues);
        }

        @Override
        public void close() {
            closed.countDown();
        }

        synchronized List<String> raw() {
            return List.copyOf(raw);
        }

        /** The first {@code count} writes as they came, an event without an id among them. */
        synchronized List<String> awaitRaw(int count) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            try {
                while (raw.size() < count) {
                    long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (remainingMs <= 0) throw new AssertionError("heard " + raw.size() + " of " + count + " write(s): " + raw);
                    wait(remainingMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return List.copyOf(raw.subList(0, count));
        }

        /** The events up to and including the first whose data is {@code last}. */
        synchronized List<Event> awaitData(String last) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            var events = new ArrayList<Event>();
            try {
                while (true) {
                    while (events.size() < raw.size()) {
                        var event = parse(raw.get(events.size()));
                        events.add(event);
                        if (event.data().equals(last)) return List.copyOf(events);
                    }
                    long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (remainingMs <= 0) throw new AssertionError("never heard " + last + " after " + raw.size() + " event(s)");
                    wait(remainingMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }

        /** Every event written so far, once {@code done} holds for them. */
        synchronized List<Event> awaitUntil(Predicate<List<Event>> done, String what) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            var events = new ArrayList<Event>();
            try {
                while (true) {
                    while (events.size() < raw.size()) events.add(parse(raw.get(events.size())));
                    if (done.test(events)) return List.copyOf(events);
                    long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (remainingMs <= 0) throw new AssertionError("never " + what + "; heard " + data(events));
                    wait(remainingMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }

        /** Wait until at least {@code count} events have been written. */
        synchronized void awaitCount(int count) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            try {
                while (raw.size() < count) {
                    long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (remainingMs <= 0) throw new AssertionError("only " + raw.size() + " of " + count + " event(s)");
                    wait(remainingMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    /** A client whose socket stops taking bytes: its first write blocks until the test lets it go. */
    static final class StallingSink implements ConversationTurnStream.Sink {
        final CountDownLatch release;
        final CountDownLatch stalled = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        /** Counted down once the stalled write returns, so a test can tell the writer is still blocked. */
        final CountDownLatch returned = new CountDownLatch(1);
        final AtomicInteger writes = new AtomicInteger();
        final AtomicReference<Thread> writer = new AtomicReference<>();

        StallingSink(CountDownLatch release) {
            this.release = release;
        }

        @Override
        public void write(byte[] event) {
            writer.set(Thread.currentThread());
            writes.incrementAndGet();
            stalled.countDown();
            awaitQuietly(release);
            returned.countDown();
        }

        @Override
        public void close() {
            closed.countDown();
        }
    }
}
