import agents.AgentRunner.ToolCallEvent;
import agents.ConversationSink;
import agents.TurnBroadcast;
import agents.TurnCancellation;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Message;
import models.PendingInbound;
import org.awaitility.core.ConditionFactory;
import org.awaitility.core.ConditionTimeoutException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AttachmentService.Input;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.ConversationQueue.Restored;
import services.ConversationService;
import services.ConversationTurnStream;
import services.ConversationTurnStream.Turn;
import services.ConversationTurnStream.Unsaved;
import services.EventLogger;
import services.EventLogger.Captured;
import services.InterruptedRequests;
import services.NotificationBus;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

class ConversationQueueTest extends TransactionalUnitTest {

    private static final Message.Kind COPY = new Message.Kind("side_answer", "{}");

    private Agent agent;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        agent = new Agent();
        agent.name = "queue-test-agent";
        agent.modelProvider = "openrouter";
        agent.modelId = "gpt-4.1";
        agent.save();
    }

    @Test
    void secondMessageIsQueued() {
        var msg1 = new QueuedMessage("First", "web", "admin", agent);
        var msg2 = new QueuedMessage("Second", "web", "admin", agent);

        assertTrue(ConversationQueue.tryAcquire(1001L, msg1));
        assertFalse(ConversationQueue.tryAcquire(1001L, msg2), "Second message should be queued");
        assertEquals(1, ConversationQueue.getQueueSize(1001L));

        ConversationQueue.drain(1001L);
        ConversationQueue.drain(1001L);
    }

    @Test
    void isBusyReflectsProcessingState() {
        assertFalse(ConversationQueue.isBusy(1003L));

        var msg = new QueuedMessage("Test", "web", "admin", agent);
        ConversationQueue.tryAcquire(1003L, msg);
        assertTrue(ConversationQueue.isBusy(1003L));

        ConversationQueue.drain(1003L);
        assertFalse(ConversationQueue.isBusy(1003L));
    }

    @Test
    void formatCollectedMessagesSingleMessage() {
        var messages = List.of(new QueuedMessage("Hello", "web", "admin", agent));
        var formatted = ConversationQueue.formatCollectedMessages(messages);
        assertEquals("Hello", formatted);
    }

    @Test
    void formatCollectedMessagesMultipleMessages() {
        var messages = List.of(
                new QueuedMessage("First", "web", "admin", agent),
                new QueuedMessage("Second", "web", "admin", agent)
        );
        var formatted = ConversationQueue.formatCollectedMessages(messages);
        assertEquals("[Queued messages while agent was busy]\n\n---\nMessage 1:\nFirst\n\n---\nMessage 2:\nSecond\n",
                formatted);
    }

    @Test
    void aChannelQueueAtItsCapDropsTheOldest() {
        var msg1 = new QueuedMessage("Acquired", "telegram", "peer", agent);
        ConversationQueue.tryAcquire(1004L, msg1);

        // Fill queue to cap (20)
        IntStream.range(0, 20).forEach(i -> ConversationQueue.tryAcquire(1004L,
                new QueuedMessage("Msg " + i, "telegram", "peer", agent)));
        assertEquals(20, ConversationQueue.getQueueSize(1004L));

        // One more should drop the oldest
        ConversationQueue.tryAcquire(1004L,
                new QueuedMessage("Overflow", "telegram", "peer", agent));
        assertEquals(20, ConversationQueue.getQueueSize(1004L));

        var next = ConversationQueue.drain(1004L);
        // First in queue should be "Msg 1" (Msg 0 was dropped)
        assertEquals("Msg 1", next.getFirst().text());

        while (!ConversationQueue.drain(1004L).isEmpty()) {}
    }

    @Test
    void concurrentAcquireSerializes() throws Exception {
        int threadCount = 10;
        var latch = new CountDownLatch(threadCount);
        var acquiredCount = new AtomicInteger(0);
        var queuedCount = new AtomicInteger(0);

        IntStream.range(0, threadCount).forEach(i -> {
            final int idx = i;
            Thread.ofVirtual().start(() -> {
                var msg = new QueuedMessage("Thread " + idx, "web", "admin", agent);
                if (ConversationQueue.tryAcquire(1005L, msg)) {
                    acquiredCount.incrementAndGet();
                } else {
                    queuedCount.incrementAndGet();
                }
                latch.countDown();
            });
        });

        assertTrue(latch.await(10, TimeUnit.SECONDS));
        assertEquals(1, acquiredCount.get(), "Exactly one thread should acquire");
        assertEquals(threadCount - 1, queuedCount.get(), "Rest should be queued");

        ConversationQueue.drain(1005L);
        while (!ConversationQueue.drain(1005L).isEmpty()) {}
    }

    @Test
    void getQueueSizeReturnsZeroForUnknownConversation() {
        assertEquals(0, ConversationQueue.getQueueSize(9999L));
    }

    @Test
    void concurrentArrivalsAndDrainsDoNotCorruptTheLine() throws Exception {
        // Arrivals and drains on one conversation at once. Before the fix, the unsynchronized
        // state.pending.clear() could corrupt the deque.

        int iterations = 50;
        var corrupted = new AtomicBoolean(false);

        for (int iter = 0; iter < iterations; iter++) {
            long convId = 2000L + iter;
            var msg1 = new QueuedMessage("First", "web", "admin", agent);
            ConversationQueue.tryAcquire(convId, msg1);

            IntStream.range(0, 5).forEach(i -> ConversationQueue.tryAcquire(convId,
                    new QueuedMessage("Queued " + i, "web", "admin", agent)));

            int threadCount = 4;
            var barrier = new CyclicBarrier(threadCount);
            var latch = new CountDownLatch(threadCount);

            IntStream.range(0, threadCount).forEach(t -> {
                final int idx = t;
                Thread.ofVirtual().start(() -> {
                    try {
                        barrier.await();
                        if (idx % 2 == 0) {
                            ConversationQueue.tryAcquire(convId,
                                    new QueuedMessage("Interrupt " + idx, "web", "admin", agent));
                        } else {
                            ConversationQueue.drain(convId);
                        }
                    } catch (Exception _) {
                        corrupted.set(true);
                    } finally {
                        latch.countDown();
                    }
                });
            });

            assertTrue(latch.await(10, TimeUnit.SECONDS));
            ConversationQueue.drain(convId);
            while (!ConversationQueue.drain(convId).isEmpty()) {}
        }

        assertFalse(corrupted.get(), "ArrayDeque should not throw from concurrent access");
    }

    @Test
    void chatSendsRacingPastTheLimitLeaveExactlyTheLimitWaitingAndTheRestRefused() throws Exception {
        long convId = 3000L;
        try {
            ConversationQueue.tryAcquire(convId, new QueuedMessage("First", "web", "admin", agent));

            int extra = 5;
            int threadCount = ConversationQueue.MAX_QUEUE_SIZE + extra;
            var barrier = new CyclicBarrier(threadCount + 1); // +1 for the reader thread
            var latch = new CountDownLatch(threadCount + 1);
            var sizeError = new AtomicBoolean(false);
            var refused = new AtomicInteger();

            IntStream.range(0, threadCount).forEach(i -> {
                final int idx = i;
                Thread.ofVirtual().start(() -> {
                    try {
                        barrier.await();
                        if (ConversationQueue.tryAcquireOwnership(convId,
                                new QueuedMessage("Thread " + idx, "web", "admin", agent), null)
                                == ConversationQueue.QUEUE_FULL) {
                            refused.incrementAndGet();
                        }
                    } catch (Exception _) {
                    } finally {
                        latch.countDown();
                    }
                });
            });

            // Reader thread: repeatedly read size — should never throw or return negative
            Thread.ofVirtual().start(() -> {
                try {
                    barrier.await();
                    IntStream.range(0, 100).forEach(_ -> {
                        int size = ConversationQueue.getQueueSize(convId);
                        if (size < 0) {
                            sizeError.set(true);
                        }
                    });
                } catch (Exception _) {
                    sizeError.set(true);
                } finally {
                    latch.countDown();
                }
            });

            assertTrue(latch.await(10, TimeUnit.SECONDS));
            assertFalse(sizeError.get(), "getQueueSize() should never return a negative value or throw");

            var waiting = texts(QueueSnapshots.waiting(convId));
            assertEquals(ConversationQueue.MAX_QUEUE_SIZE, ConversationQueue.getQueueSize(convId));
            assertEquals(ConversationQueue.MAX_QUEUE_SIZE, new HashSet<>(waiting).size(), "no send waits twice: " + waiting);
            assertTrue(IntStream.range(0, threadCount).mapToObj(i -> "Thread " + i).collect(Collectors.toUnmodifiableSet())
                    .containsAll(waiting), "each waiting text was sent: " + waiting);
            assertEquals(extra, refused.get(), "every send past the limit was refused");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    // --- What runs next follows the conversation's channel (JF-245) ---

    private QueuedMessage from(String text, String channel, String sender, boolean owner) {
        return new QueuedMessage(text, channel, "peer", agent, false, List.of(), null, owner, sender);
    }

    @Test
    void aSendersWaitingMessagesOnTelegramRunTogetherAsOneTurn() {
        long convId = committedConversation("telegram");
        assertTrue(ConversationQueue.tryAcquire(convId, from("First", "telegram", "u1", false)));
        assertFalse(ConversationQueue.tryAcquire(convId, from("Second", "telegram", "u1", false)));
        assertFalse(ConversationQueue.tryAcquire(convId, from("Third", "telegram", "u1", false)));
        assertFalse(ConversationQueue.tryAcquire(convId, from("Fourth", "telegram", "u1", false)));

        assertEquals(List.of("Second", "Third", "Fourth"), texts(ConversationQueue.drain(convId)));
        assertEquals(List.of(), ConversationQueue.drain(convId), "the batch emptied the line and released it");
    }

    @Test
    void waitingMessagesOnSlackAndWhatsAppRunTogetherToo() {
        for (var channel : List.of("slack", "whatsapp")) {
            long convId = committedConversation(channel);
            ConversationQueue.tryAcquire(convId, from("First", channel, "u1", false));
            ConversationQueue.tryAcquire(convId, from("Second", channel, "u1", false));
            ConversationQueue.tryAcquire(convId, from("Third", channel, "u1", false));

            assertEquals(List.of("Second", "Third"), texts(ConversationQueue.drain(convId)), channel);
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void eachMembersRunOfMessagesInAGroupIsItsOwnTurnInArrivalOrder() {
        long convId = committedConversation("telegram");
        ConversationQueue.tryAcquire(convId, from("running", "telegram", "u0", false));
        for (var m : List.of(new String[]{"a1", "u1"}, new String[]{"a2", "u1"}, new String[]{"b1", "u2"},
                new String[]{"a3", "u1"})) {
            ConversationQueue.tryAcquire(convId, from(m[0], "telegram", m[1], false));
        }

        assertEquals(List.of("a1", "a2"), texts(ConversationQueue.drain(convId)));
        assertEquals(List.of("b1"), texts(ConversationQueue.drain(convId)));
        assertEquals(List.of("a3"), texts(ConversationQueue.drain(convId)));
        assertEquals(List.of(), ConversationQueue.drain(convId));
    }

    @Test
    void anOwnersMessageFromChatNeverJoinsAChannelSendersBatch() {
        long convId = committedConversation("telegram");
        ConversationQueue.tryAcquire(convId, from("running", "telegram", "u1", false));
        ConversationQueue.tryAcquire(convId, from("customer 1", "telegram", "u1", false));
        ConversationQueue.tryAcquire(convId, from("operator", "web", null, true));
        ConversationQueue.tryAcquire(convId, from("customer 2", "telegram", "u1", false));

        assertEquals(List.of("customer 1"), texts(ConversationQueue.drain(convId)));
        var operator = ConversationQueue.drain(convId);
        assertEquals(List.of("operator"), texts(operator));
        assertEquals(List.of("customer 2"), texts(ConversationQueue.drain(convId)));
    }

    @Test
    void anOwnersAndAGuestsMessageFromOneSenderIdAreNotBatched() {
        long convId = committedConversation("telegram");
        ConversationQueue.tryAcquire(convId, from("running", "telegram", "u1", true));
        ConversationQueue.tryAcquire(convId, from("owner", "telegram", "u1", true));
        ConversationQueue.tryAcquire(convId, from("guest", "telegram", "u1", false));

        assertEquals(List.of("owner"), texts(ConversationQueue.drain(convId)));
        assertEquals(List.of("guest"), texts(ConversationQueue.drain(convId)));
    }

    @Test
    void waitingMessagesInChatEachRunAsTheirOwnTurnInTheOrderSent() {
        long convId = 5040L;
        ConversationQueue.tryAcquire(convId, from("First", "web", null, true));
        ConversationQueue.tryAcquire(convId, from("Second", "web", null, true));
        ConversationQueue.tryAcquire(convId, from("Third", "web", null, true));

        assertEquals(List.of("Second"), texts(ConversationQueue.drain(convId)));
        assertEquals(List.of("Third"), texts(ConversationQueue.drain(convId)));
        assertEquals(List.of(), ConversationQueue.drain(convId));
    }

    @Test
    void waitingMessagesInVoiceEachRunAsTheirOwnTurn() {
        long convId = 5050L;
        ConversationQueue.tryAcquire(convId, from("First", "voice", null, true));
        ConversationQueue.tryAcquire(convId, from("Second", "voice", null, true));
        ConversationQueue.tryAcquire(convId, from("Third", "voice", null, true));

        assertEquals(List.of("Second"), texts(ConversationQueue.drain(convId)));
        assertEquals(List.of("Third"), texts(ConversationQueue.drain(convId)));
    }

    @Test
    void aWaitingSubagentResultRunsAloneAndIsNotFoldedIntoASendersBatch() {
        long convId = committedConversation("telegram");
        ConversationQueue.tryAcquire(convId, from("running", "telegram", "u1", false));
        ConversationQueue.tryAcquire(convId, from("one", "telegram", "u1", false));
        ConversationQueue.tryAcquire(convId, new QueuedMessage("[subagent result]", "telegram", "peer", agent, true));
        ConversationQueue.tryAcquire(convId, from("two", "telegram", "u1", false));

        assertEquals(List.of("one"), texts(ConversationQueue.drain(convId)));
        assertEquals(List.of("[subagent result]"), texts(ConversationQueue.drain(convId)));
        assertEquals(List.of("two"), texts(ConversationQueue.drain(convId)));
    }

    @Test
    void aBatchKeepsOwnershipSoANewArrivalQueuesBehindIt() {
        long convId = committedConversation("telegram");
        try {
            ConversationQueue.tryAcquire(convId, from("A", "telegram", "u1", false));
            ConversationQueue.tryAcquire(convId, from("B", "telegram", "u1", false));
            ConversationQueue.tryAcquire(convId, from("C", "telegram", "u1", false));

            assertEquals(2, ConversationQueue.drain(convId).size());
            assertFalse(ConversationQueue.tryAcquire(convId, from("D", "telegram", "u1", false)));
        } finally {
            while (!ConversationQueue.drain(convId).isEmpty()) {}
            ConversationQueue.releaseOwnership(convId);
        }
    }

    /** {@code first}'s turn, its request and its reply saved: it keeps the conversation only to send that reply. */
    private static void sendingItsSavedReply(long convId, QueuedMessage first) {
        long generation = ConversationQueue.tryAcquireOwnership(convId, first, null);
        assertTrue(ConversationQueue.startRequestWrite(convId, generation));
        ConversationQueue.endRequestWrite(convId, generation, true);
        assertTrue(ConversationQueue.commitReplyIfOwner(convId, generation, null, () -> { }));
    }

    /** {@code message} arrives where a new message stops the running reply to its own sender, whose turn runs. */
    private static void arrivesOnItsSendersTurn(long convId, QueuedMessage message) {
        assertEquals(ConversationQueue.INTERRUPTING,
                ConversationQueue.tryAcquireOwnership(convId, "telegram", message, null, null, false, true));
    }

    @Test
    void twoMessagesSentWhileTheirSendersSavedReplyIsStillGoingOutRunInTheOrderSent() {
        long convId = committedConversation("telegram");
        sendingItsSavedReply(convId, from("asked", "telegram", "u1", false));

        arrivesOnItsSendersTurn(convId, from("M1", "telegram", "u1", false));
        arrivesOnItsSendersTurn(convId, from("M2", "telegram", "u1", false));

        assertEquals(List.of("M1", "M2"), texts(ConversationQueue.drain(convId)));
        assertEquals(List.of(), ConversationQueue.drain(convId));
    }

    @Test
    void theMessagesOfTheSenderBeingAnsweredGoAheadOfAnotherMembersInTheOrderSent() {
        long convId = committedConversation("telegram");
        sendingItsSavedReply(convId, from("asked", "telegram", "u1", false));
        ConversationQueue.tryAcquire(convId, from("X", "telegram", "u2", false));

        arrivesOnItsSendersTurn(convId, from("M1", "telegram", "u1", false));
        arrivesOnItsSendersTurn(convId, from("M2", "telegram", "u1", false));

        assertEquals(List.of("M1", "M2", "X"), texts(QueueSnapshots.waiting(convId)));
        assertEquals(List.of("M1", "M2"), texts(ConversationQueue.drain(convId)));
        assertEquals(List.of("X"), texts(ConversationQueue.drain(convId)));
        assertEquals(List.of(), ConversationQueue.drain(convId));
    }

    @Test
    void aPausedMessageAtTheFrontIsNoPartOfItsSendersRunSoTheirNewMessagesGoAheadOfIt() {
        long convId = committedConversation("telegram");
        try {
            sendingItsSavedReply(convId, from("asked", "telegram", "u1", false));
            ConversationQueue.tryAcquire(convId, from("held back", "telegram", "u1", false));
            ConversationQueue.setAllPaused(convId, true);

            arrivesOnItsSendersTurn(convId, from("M1", "telegram", "u1", false));
            arrivesOnItsSendersTurn(convId, from("M2", "telegram", "u1", false));

            assertEquals(List.of("M1", "M2", "held back"), texts(QueueSnapshots.waiting(convId)));
            assertEquals(List.of("M1", "M2"), texts(ConversationQueue.drain(convId)));
            assertEquals(List.of(), ConversationQueue.drain(convId), "the paused message stays held back");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aMessageArrivingWhileAReplyRunsNeverCancelsIt() {
        long convId = 5100L;
        try {
            ConversationQueue.tryAcquire(convId, from("In-flight", "web", null, true));
            var gen = ConversationQueue.currentGeneration(convId);
            var running = ConversationQueue.ownerCancel(convId, gen);

            ConversationQueue.tryAcquire(convId, from("Barge-in", "web", null, true));

            assertFalse(running.get(), "the running reply was not told to stop");
            assertSame(running, ConversationQueue.ownerCancel(convId, gen), "and still runs on the flag it was given");
            assertFalse(ConversationQueue.cancellationFlag(convId).get(), "nor was the conversation's shared flag set");
            assertEquals(List.of("Barge-in"), texts(ConversationQueue.drain(convId)));
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void theTwentyFirstWaitingChatMessageIsRefusedAndTheOldestStays() {
        long convId = 5110L;
        try {
            ConversationQueue.tryAcquire(convId, from("running", "web", null, true));
            IntStream.rangeClosed(1, 21)
                    .forEach(i -> ConversationQueue.tryAcquire(convId, from("m" + i, "web", null, true)));

            assertEquals(20, ConversationQueue.getQueueSize(convId));
            assertEquals(List.of("m1"), texts(ConversationQueue.drain(convId)));
            assertEquals("m20", QueueSnapshots.waiting(convId).getLast().text(),
                    "m21 was refused (JF-228 D6)");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void theMessagesWaitingInChatAreListedInOrderAndOneClearDropsThemAll() {
        long convId = 18006L;
        try {
            var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), null);
            for (var text : List.of("B", "C", "D")) {
                ConversationQueue.tryAcquire(convId, new QueuedMessage(text, "web", "admin", agent));
            }

            assertEquals(List.of("B", "C", "D"), texts(QueueSnapshots.waiting(convId)));
            assertEquals(3, ConversationQueue.clearWaiting(convId, null, null));
            assertEquals(List.of(), ConversationQueue.drain(convId, gen), "nothing is left to run");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aQueuedMessageKeepsItsAttachmentsThroughTheDrain() {
        var photo = new Input("att-15140", "photo.jpg", "image/jpeg", 10, "IMAGE");
        long convId = committedConversation("telegram");
        assertTrue(ConversationQueue.tryAcquire(convId, new QueuedMessage("owner", "telegram", "p", agent)));
        assertFalse(ConversationQueue.tryAcquire(convId,
                new QueuedMessage("with photo", "telegram", "p", agent, List.of(photo))));

        assertEquals(List.of(photo), ConversationQueue.drain(convId).getFirst().attachments());
        assertTrue(ConversationQueue.drain(convId).isEmpty());
    }

    @Test
    void aMessageQueuedWithoutAttachmentsCarriesNone() {
        assertEquals(List.of(), new QueuedMessage("plain", "telegram", "p", agent).attachments());
        assertEquals(List.of(), new QueuedMessage("resume", "telegram", "p", agent, true).attachments());
        assertEquals(List.of(), new QueuedMessage("text only", "telegram", "p", agent,
                (List<Input>) null).attachments());
    }

    // ── JCLAW-117: atomic ownership transfer on drain ──

    @Test
    void drainKeepsProcessingTrueWhenReturningWork() {
        // The core invariant the fix establishes: when drain returns a
        // non-empty list, processing stays true. This prevents a new
        // inbound tryAcquire from slipping in before the caller re-runs.
        long convId = 7001L;
        ConversationQueue.tryAcquire(convId, new QueuedMessage("A", "web", "admin", agent));
        ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));

        var drained = ConversationQueue.drain(convId);
        assertEquals(1, drained.size(), "drain returns queued B");

        // A new inbound message MUST see processing=true and get queued.
        var acquired = ConversationQueue.tryAcquire(convId,
                new QueuedMessage("C", "web", "admin", agent));
        assertFalse(acquired,
                "processing must still be true after drain returned work; C must queue behind B");

        // Release so C is picked up on the next drain cycle.
        ConversationQueue.releaseOwnership(convId);
        var next = ConversationQueue.drain(convId);
        assertEquals(1, next.size(), "C is next after B");
        assertEquals("C", next.getFirst().text());
        ConversationQueue.releaseOwnership(convId);
    }

    @Test
    void drainReleasesOwnershipWhenPendingEmpty() {
        // When there's nothing to drain, processing flips to false so the
        // next message can be processed directly.
        long convId = 7002L;
        ConversationQueue.tryAcquire(convId, new QueuedMessage("A", "web", "admin", agent));

        var drained = ConversationQueue.drain(convId);
        assertTrue(drained.isEmpty(), "no pending → empty drain");

        // Next inbound must be able to acquire.
        var acquired = ConversationQueue.tryAcquire(convId,
                new QueuedMessage("B", "web", "admin", agent));
        assertTrue(acquired, "empty drain released ownership so B can acquire");
        ConversationQueue.releaseOwnership(convId);
    }

    // ── JCLAW-286: idle eviction ──

    @Test
    void evictIdleRemovesQuiescentStateAfterThreshold() {
        // A conversation that has been touched but is fully idle (no pending,
        // not processing, not canceled) and whose lastActivityMs is older
        // than the threshold must be evicted by evictIdle.
        long convId = 8001L;
        ConversationQueue.tryAcquire(convId, new QueuedMessage("A", "web", "admin", agent));
        ConversationQueue.releaseOwnership(convId); // pending empty, processing false

        var beforeBusy = ConversationQueue.isBusy(convId);
        assertFalse(beforeBusy, "preconditions: state quiescent before eviction");
        var before = ConversationQueue.cancellationFlag(convId);
        assertSame(before, ConversationQueue.cancellationFlag(convId), "preconditions: the queue holds the state");

        // A threshold of 0 makes any idle state stale, so no wait ages it; evictIdleSkipsRecentlyActiveState covers a
        // fresh one.
        ConversationQueue.evictIdle(0);
        assertNotSame(before, ConversationQueue.cancellationFlag(convId), "this conversation's state left the queue");

        // After eviction, a fresh tryAcquire must succeed (no leftover state).
        var reacquired = ConversationQueue.tryAcquire(convId,
                new QueuedMessage("B", "web", "admin", agent));
        assertTrue(reacquired, "post-eviction tryAcquire acquires cleanly");
        ConversationQueue.releaseOwnership(convId);
    }

    @Test
    void evictIdleSkipsRecentlyActiveState() {
        // A state whose lastActivityMs is fresh (just touched) must NOT be
        // evicted even if it is quiescent — the eviction window protects
        // entries that are likely to be reused imminently.
        long convId = 8002L;
        ConversationQueue.tryAcquire(convId, new QueuedMessage("A", "web", "admin", agent));
        ConversationQueue.releaseOwnership(convId); // quiescent but fresh

        // Threshold of 60s; the state was touched milliseconds ago, so the
        // sweep must skip it.
        var evicted = ConversationQueue.evictIdle(60_000);
        assertEquals(0, evicted, "recently-touched state must survive eviction");

        // State is still present: a follow-up tryAcquire still works.
        var acquired = ConversationQueue.tryAcquire(convId,
                new QueuedMessage("B", "web", "admin", agent));
        assertTrue(acquired);
        ConversationQueue.releaseOwnership(convId);
    }

    @Test
    void evictIdleSkipsProcessingState() {
        // Even if the activity timestamp is older than the threshold, an
        // in-flight processing state must NOT be evicted — eviction is
        // contingent on processing == false. We can't assert evicted==0
        // because earlier tests in the class leave quiescent states behind;
        // the load-bearing invariant is that THIS conversation's busy state
        // survives the sweep.
        long convId = 8003L;
        ConversationQueue.tryAcquire(convId, new QueuedMessage("A", "web", "admin", agent));
        // Leave processing=true (no drain/release).

        // A threshold of 0 finds every state stale, so only processing keeps this one.
        ConversationQueue.evictIdle(0);
        assertTrue(ConversationQueue.isBusy(convId),
                "processing state must survive eviction sweep");

        // And a follow-up tryAcquire must still queue behind the in-flight run.
        var acquired = ConversationQueue.tryAcquire(convId,
                new QueuedMessage("B", "web", "admin", agent));
        assertFalse(acquired, "subsequent message queues — state was not evicted");

        ConversationQueue.drain(convId);
        ConversationQueue.releaseOwnership(convId);
    }

    @Test
    void evictIdleKeepsAStateWhoseSharedFlagIsSetUntilADrainRenewsIt() {
        long convId = 8004L;
        try {
            ConversationQueue.tryAcquire(convId, new QueuedMessage("A", "telegram", "peer", agent));
            var shared = ConversationQueue.cancellationFlag(convId);
            shared.set(true);
            // A release, unlike a drain, leaves the set flag in place.
            ConversationQueue.releaseOwnership(convId);

            // A threshold of 0 finds every idle state stale, so only the flag keeps this one.
            ConversationQueue.evictIdle(0);
            assertSame(shared, ConversationQueue.cancellationFlag(convId), "a state whose flag is set survives the sweep");

            ConversationQueue.drain(convId);
            var renewed = ConversationQueue.cancellationFlag(convId);
            assertNotSame(shared, renewed, "the drain renews the set flag");
            assertFalse(renewed.get());

            ConversationQueue.evictIdle(0);
            assertNotSame(renewed, ConversationQueue.cancellationFlag(convId), "with its flag renewed, the state goes");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void evictIdleKeepsAStateWhosePausedRequestsWaitWithNoTurnRunning() {
        long convId = 8005L;
        try {
            var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), null);
            ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));
            ConversationQueue.setPaused(convId, ConversationQueue.snapshot(convId, "web").pending().getFirst().id(), true);
            assertEquals(List.of(), ConversationQueue.drain(convId, gen), "test precondition: a paused request never runs");
            assertFalse(ConversationQueue.isBusy(convId), "test precondition: no turn runs");
            assertFalse(ConversationQueue.cancellationFlag(convId).get(), "test precondition: the shared flag is unset");

            // A threshold of 0 finds every idle state stale, so only the paused request keeps this one.
            ConversationQueue.evictIdle(0);

            assertEquals(List.of("B"), texts(QueueSnapshots.waiting(convId)), "the paused request still waits");
            assertEquals(1, ConversationQueue.getQueueSize(convId));
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    // ── JF-1233: a sweep that takes the state between a caller's map read and its lock ──

    @Test
    void aMessageWhoseStateASweepTookBeforeItsLockStillOwnsTheConversation() {
        long convId = 8006L;
        try {
            long gen = ConversationQueue.callWithBeforeLockHookForTest(evictOnce(convId, () -> { }),
                    () -> ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent),
                            null));

            assertTrue(gen >= 0, "A acquires");
            assertTrue(ConversationQueue.isBusy(convId), "A's turn holds the conversation the queue knows");
            assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convId,
                    new QueuedMessage("B", "web", "admin", agent), null), "B waits behind A");
            assertEquals(1, ConversationQueue.getQueueSize(convId));
            assertEquals(List.of("B"), texts(ConversationQueue.drain(convId, gen)));
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aNoticeHoldWhoseStateASweepTookBeforeItsLockStillHoldsTheConversation() {
        long convId = 8007L;
        try {
            long held = ConversationQueue.callWithBeforeLockHookForTest(evictOnce(convId, () -> { }),
                    () -> ConversationQueue.holdForNotice(convId));

            assertTrue(held >= 0, "the hold takes the conversation");
            assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convId,
                    new QueuedMessage("B", "web", "admin", agent), null), "B waits behind the hold");
            assertEquals(List.of("B"), texts(QueueSnapshots.waiting(convId)), "in the line the queue knows");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aRestoredLineWhoseStateASweepTookBeforeItsLockStillOwnsTheConversation() {
        long convId = 8008L;
        var restored = new QueuedMessage("R", "web", "admin", agent);
        try {
            var started = ConversationQueue.callWithBeforeLockHookForTest(evictOnce(convId, () -> { }),
                    () -> ConversationQueue.tryAcquireRestoredLine(convId, "web",
                            List.of(new Restored(restored, false, Instant.parse("2026-12-17T09:00:00Z")))));

            assertNotNull(started, "R acquires");
            assertSame(restored, started.message());
            assertTrue(started.generation() >= 0);
            assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convId,
                    new QueuedMessage("B", "web", "admin", agent), null), "B waits behind R");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aRestoredLineOfPausedRequestsWhoseStateASweepTookBeforeItsLockStillWaits() {
        long convId = 8011L;
        var restored = new QueuedMessage("R", "web", "admin", agent);
        try {
            var started = ConversationQueue.callWithBeforeLockHookForTest(evictOnce(convId, () -> { }),
                    () -> ConversationQueue.tryAcquireRestoredLine(convId, "web",
                            List.of(new Restored(restored, true, Instant.parse("2026-12-17T09:00:00Z")))));

            assertNull(started, "a paused request never starts by itself");
            assertEquals(List.of(new ConversationQueue.WaitingRequest(restored, true)),
                    ConversationQueue.waitingLine(convId, null, null, null), "R waits, paused, in the queue's line");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aRequestQueuedAgainAfterASweepTookItsStateWaitsBehindTheTurnThatTookTheConversationSince() {
        // Negative, so a run handed the conversation finds no row and releases it without running a turn (JF-238).
        long convId = -8009L;
        var bGeneration = new AtomicLong(ConversationQueue.NOT_ACQUIRED);
        var takes = new AtomicInteger();
        try {
            var requeued = ConversationQueue.callWithBeforeLockHookForTest(
                    evictOnce(convId, () -> bGeneration.set(ConversationQueue.tryAcquireOwnership(convId,
                            new QueuedMessage("B", "web", "admin", agent), null))),
                    () -> ConversationQueue.queueAgain(convId, new QueuedMessage("Q", "web", "admin", agent), () -> {
                        takes.incrementAndGet();
                        return true;
                    }));

            assertTrue(bGeneration.get() >= 0, "test precondition: B took the conversation the sweep emptied");
            assertEquals(InterruptedRequests.Requeue.QUEUED, requeued, "Q waits behind B, not running beside it");
            assertEquals(1, takes.get(), "Q is taken off the Interrupted list once");
            assertEquals(1, ConversationQueue.getQueueSize(convId));
            assertEquals(List.of("Q"), texts(ConversationQueue.drain(convId, bGeneration.get())), "Q runs after B");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aStopReachesTheTurnWhoseStateASweepTookBeforeItsLock() {
        long convId = 8012L;
        var aCancel = new AtomicBoolean();
        try {
            long gen = ConversationQueue.callWithBeforeLockHookForTest(evictOnce(convId, () -> { }),
                    () -> ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent),
                            aCancel));
            assertTrue(gen >= 0, "test precondition: A acquires");

            assertTrue(ConversationQueue.stop(convId), "a Stop finds A's turn");
            assertTrue(aCancel.get(), "and sets A's own flag");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aSweepLeavesTheBusyStateADeleteAndAnAcquirePutInPlaceOfTheOneItRead() {
        long convId = 8010L;
        var bGeneration = new AtomicLong(ConversationQueue.NOT_ACQUIRED);
        var fired = new AtomicBoolean();
        try {
            ConversationQueue.releaseOwnership(convId, ConversationQueue.tryAcquireOwnership(convId,
                    new QueuedMessage("A", "web", "admin", agent), null));
            ConversationQueue.callWithSweepHookForTest(id -> {
                // Once: the sweep may read B's state in turn, which must not delete it again.
                if (!id.equals(convId) || !fired.compareAndSet(false, true)) return;
                ConversationQueue.forgetDeleted(List.of(convId));
                bGeneration.set(ConversationQueue.tryAcquireOwnership(convId,
                        new QueuedMessage("B", "web", "admin", agent), null));
            }, () -> ConversationQueue.evictIdle(0));

            assertTrue(bGeneration.get() >= 0, "test precondition: B took the conversation the delete emptied");
            assertTrue(ConversationQueue.isBusy(convId), "B's turn still holds the conversation");
            assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convId,
                    new QueuedMessage("C", "web", "admin", agent), null), "C waits behind B");
            assertEquals(List.of("C"), texts(ConversationQueue.drain(convId, bGeneration.get())));
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aCopyWaitingInTheLineThatReplacedTheOneASweepTookBeforeTheReadsLockIsHeld() {
        long convId = 8013L;
        try {
            assertTrue(holdsAfterASweep(convId, () -> {
                ConversationQueue.tryAcquire(convId, new QueuedMessage("A", "web", "admin", agent));
                ConversationQueue.tryAcquire(convId, copyMessage());
            }, () -> false), "the copy waits behind A, though no row holds it");
            assertEquals(List.of("copy"), texts(QueueSnapshots.waiting(convId)));
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aSavedCopyIsHeldThoughQueueAgainTakesItWhileTheReadFollowsTheLineThatReplacedTheSweptOne() throws Exception {
        long convId = 8014L;
        var saved = new AtomicBoolean(true);
        var requeue = new FutureTask<>(() -> ConversationQueue.queueAgain(convId, copyMessage(),
                () -> saved.compareAndSet(true, false)));
        var requeuer = Thread.ofVirtual().unstarted(requeue);
        try {
            assertTrue(holdsAfterASweep(convId,
                    () -> ConversationQueue.tryAcquire(convId, new QueuedMessage("A", "web", "admin", agent)),
                    () -> {
                        requeuer.start();
                        AwaitFixture.await().until(
                                () -> requeue.isDone() || requeuer.getState() == Thread.State.BLOCKED);
                        return saved.get();
                    }), "Queue again waits for the read of the rows, so the copy is still in one");
            assertEquals(InterruptedRequests.Requeue.QUEUED, requeue.get(10, TimeUnit.SECONDS));
            assertEquals(List.of("copy"), texts(QueueSnapshots.waiting(convId)), "then takes it from there to the line");
            assertFalse(saved.get());
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void noCopyIsHeldWhenNeitherTheLineThatReplacedTheSweptOneNorARowHasOne() {
        long convId = 8015L;
        try {
            assertFalse(holdsAfterASweep(convId, () -> {
                ConversationQueue.tryAcquire(convId, new QueuedMessage("A", "web", "admin", agent));
                ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));
            }, () -> false));
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void theRowsAloneDecideWhetherACopyIsHeldWhenNoLineReplacedTheOneASweepTook() {
        long convId = 8016L;
        try {
            assertTrue(holdsAfterASweep(convId, () -> { }, () -> true));
            assertFalse(holdsAfterASweep(convId, () -> { }, () -> false));
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    /**
     * What {@link ConversationQueue#holds} answers for {@link #COPY} when the idle sweep takes the line it read before
     * it locks it, and {@code then} runs before that lock.
     */
    private boolean holdsAfterASweep(long convId, Runnable then, BooleanSupplier saved) {
        ConversationQueue.releaseOwnership(convId, ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("idle", "web", "admin", agent), null));
        var swept = new AtomicBoolean();
        boolean held = ConversationQueue.callWithReadHookForTest(evictOnce(convId, () -> {
            swept.set(true);
            then.run();
        }), () -> ConversationQueue.holds(convId, COPY::equals, saved));
        assertTrue(swept.get(), "test precondition: the sweep ran between the read and its lock");
        return held;
    }

    private QueuedMessage copyMessage() {
        return new QueuedMessage("copy", "web", "admin", agent, false, List.of(), null, false, null, null, null, COPY);
    }

    /**
     * The hook an acquire or a {@link ConversationQueue#holds} runs between its map read and its lock: the first time
     * only, the idle sweep takes the state it read, then {@code then} runs.
     */
    private static Runnable evictOnce(long convId, Runnable then) {
        var fired = new AtomicBoolean();
        return () -> {
            if (!fired.compareAndSet(false, true)) return;
            var flag = ConversationQueue.cancellationFlag(convId);
            ConversationQueue.evictIdle(0);
            assertNotSame(flag, ConversationQueue.cancellationFlag(convId),
                    "test precondition: the sweep took the state");
            then.run();
        };
    }

    @Test
    void fifoOrderSurvivesRaceBetweenDrainAndInboundMessage() {
        // Regression for JCLAW-117: without atomic ownership transfer, a
        // message arriving between drain()'s pop and the caller's re-run
        // could overtake the drained message. With the fix, this test
        // observes strict FIFO: A finishes → drain pops B → C arrives
        // mid-window → C queues BEHIND B, not in front.
        long convId = 7005L;

        // A is "in flight" — processing=true, B is pending.
        ConversationQueue.tryAcquire(convId, new QueuedMessage("A", "web", "admin", agent));
        ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));

        // Drain pops B but keeps ownership.
        var firstDrain = ConversationQueue.drain(convId);
        assertEquals("B", firstDrain.getFirst().text());

        // C arrives right now — must queue, not overtake B.
        var cAcquired = ConversationQueue.tryAcquire(convId,
                new QueuedMessage("C", "web", "admin", agent));
        assertFalse(cAcquired, "C must not overtake B — ownership held");

        // Simulate B's run completing: release, then drain again picks up C.
        ConversationQueue.releaseOwnership(convId);
        var secondDrain = ConversationQueue.drain(convId);
        assertEquals(1, secondDrain.size());
        assertEquals("C", secondDrain.getFirst().text(),
                "C runs after B — FIFO order preserved across the race window");

        ConversationQueue.releaseOwnership(convId);
    }

    // ── GH-12: operator stop and the ownership generation fence ──

    @Test
    void stopReleasesABusyConversationAndCancelsItsOwner() {
        long convId = 12001L;
        var ownerCancel = new AtomicBoolean(false);
        var gen = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("A", "web", "admin", agent), ownerCancel);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, gen);

        assertTrue(ConversationQueue.stop(convId));

        assertFalse(ConversationQueue.isBusy(convId), "with nothing queued, stop releases ownership at once");
        assertTrue(ownerCancel.get(), "stop flips the stopped turn's own cancel flag");
        assertFalse(ConversationQueue.cancellationFlag(convId).get(),
                "the shared cancellation flag is untouched");
    }

    @Test
    void stopOnAnIdleConversationChangesNothing() {
        long convId = 12002L;
        assertFalse(ConversationQueue.stop(convId), "unknown conversation");
        var gen = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("A", "web", "admin", agent), null);
        ConversationQueue.releaseOwnership(convId, gen);

        assertFalse(ConversationQueue.stop(convId), "idle conversation");
        assertEquals(gen, ConversationQueue.currentGeneration(convId), "generation unchanged");
        assertTrue(ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent)));
        ConversationQueue.releaseOwnership(convId);
    }

    @Test
    void aStoppedTurnsLateReleaseLeavesTheNewOwnerAlone() {
        long convId = 12003L;
        var stale = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("A", "web", "admin", agent), new AtomicBoolean());
        ConversationQueue.stop(convId);

        var fresh = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("B", "web", "admin", agent), new AtomicBoolean());
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, fresh, "a send right after stop acquires");
        ConversationQueue.tryAcquire(convId, new QueuedMessage("C", "web", "admin", agent));

        assertTrue(ConversationQueue.drain(convId, stale).isEmpty(), "stale drain returns nothing");
        ConversationQueue.releaseOwnership(convId, stale);
        assertTrue(ConversationQueue.isBusy(convId), "the new owner still owns the conversation");
        assertEquals(1, ConversationQueue.getQueueSize(convId), "the new owner's pending queue is untouched");

        var next = ConversationQueue.drain(convId, fresh);
        assertEquals("C", next.getFirst().text(), "the current generation still drains FIFO");
        assertTrue(ConversationQueue.drain(convId, fresh).isEmpty(), "and releases once empty");
        assertFalse(ConversationQueue.isBusy(convId));
    }

    @Test
    void stopEndsAnOwnerThatPassedNoCancelFlagOnTheOneItWasGiven() {
        long convId = 12005L;
        var gen = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("A", "web", "admin", agent), null);

        assertTrue(ConversationQueue.stop(convId), "every owner holds a flag the stop can set (JF-197)");
        assertFalse(ConversationQueue.isBusy(convId), "the conversation is released");
        assertNotEquals(gen, ConversationQueue.currentGeneration(convId), "the stopped owner's generation is stale");
        assertTrue(ConversationQueue.drain(convId, gen).isEmpty(), "its late drain runs nothing");
    }

    @Test
    void aCurrentGenerationReleaseStillReleases() {
        long convId = 12004L;
        var gen = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("A", "web", "admin", agent), null);
        ConversationQueue.releaseOwnership(convId, gen);
        assertFalse(ConversationQueue.isBusy(convId));
    }

    @Test
    void stopEndsARunThatTookOverThroughADrainOnAFlagOfItsOwn() {
        long convId = 12006L;
        var streamed = new AtomicBoolean(false);
        var gen = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("A", "web", "admin", agent), streamed);
        ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));
        assertEquals(1, ConversationQueue.drain(convId, gen).size(), "B takes over through the drain");

        assertTrue(ConversationQueue.stop(convId), "the drained run holds a flag of its own");

        assertFalse(streamed.get(), "the finished turn's flag is not the drained run's");
        assertFalse(ConversationQueue.isBusy(convId), "the drained run lost the conversation");
        assertTrue(ConversationQueue.drain(convId, gen).isEmpty(), "the drained run's late drain runs nothing");
        assertFalse(ConversationQueue.isBusy(convId));
    }

    @Test
    void stopEndsARestoredMessagesRunAndTheRestoredOnesBehindItRunInOrder() {
        long convId = -12013L;
        try {
            // Three members' messages, so the drain hands them on one at a time rather than as one sender's batch.
            var gen = QueueSnapshots.restore(convId, "telegram", List.of(from("R1", "telegram", "m1", false),
                    from("R2", "telegram", "m2", false), from("R3", "telegram", "m3", false)));
            assertNotEquals(ConversationQueue.NOT_ACQUIRED, gen, "test precondition: R1 takes the conversation");

            assertTrue(ConversationQueue.stop(convId), "a restored message's run holds a flag of its own");

            // R2's run finds no conversation behind this id and only releases it, so R3 stays where it waits.
            assertEquals(List.of("R3"), texts(QueueSnapshots.waiting(convId)), "R2 took the conversation");
            assertTrue(ConversationQueue.drain(convId, gen).isEmpty(), "the stopped run's late drain runs nothing");
        } finally {
            forgetOnceReleased(convId);
        }
    }

    @Test
    void aDrainedRunReadsTheFlagAStopSetsAndASetOneOnceItHasLostTheConversation() {
        long convId = 12014L;
        long unknown = 12015L;
        var finished = new AtomicBoolean(false);
        var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), finished);
        ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));
        assertEquals(1, ConversationQueue.drain(convId, gen).size(), "test precondition: B takes over");

        var drained = ConversationQueue.ownerCancel(convId, gen);
        assertFalse(drained.get(), "the drained run starts unstopped");
        assertNotSame(finished, drained, "the finished turn's flag is not the drained run's");

        assertTrue(ConversationQueue.stop(convId));
        assertTrue(drained.get(), "the stop set the flag the drained run read");
        assertFalse(finished.get(), "and left the finished turn's alone");
        assertTrue(ConversationQueue.ownerCancel(convId, gen).get(),
                "a drained run that reads its flag after the stop finds it set");
        ConversationQueue.forgetForTest(unknown);
        assertTrue(ConversationQueue.ownerCancel(unknown, gen).get(), "a conversation the queue holds nothing for");
    }

    // ── JCLAW-1385: the write fence a stopped turn's late commits hit ──

    @Test
    void theOwnerCommitPasses() {
        long convId = 13001L;
        var flag = new AtomicBoolean(false);
        var gen = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("A", "web", "admin", agent), flag);
        var ran = new AtomicBoolean(false);
        assertTrue(ConversationQueue.commitIfOwner(convId, gen, flag, () -> ran.set(true)));
        assertTrue(ran.get());
        ConversationQueue.releaseOwnership(convId, gen);
    }

    @Test
    void aStaleGenerationCommitIsDroppedAndTheNewOwnersPasses() {
        long convId = 13002L;
        var stale = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("A", "web", "admin", agent), new AtomicBoolean());
        ConversationQueue.stop(convId);
        var fresh = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("B", "web", "admin", agent), new AtomicBoolean());

        var ran = new AtomicInteger();
        assertFalse(ConversationQueue.commitIfOwner(convId, stale, null, ran::incrementAndGet));
        assertEquals(0, ran.get(), "a dropped commit runs nothing");
        assertTrue(ConversationQueue.commitIfOwner(convId, fresh, null, ran::incrementAndGet));
        assertEquals(1, ran.get());
        ConversationQueue.releaseOwnership(convId, fresh);
    }

    @Test
    void aCommitWithItsTurnFlagSetIsDropped() {
        long convId = 13003L;
        var flag = new AtomicBoolean(false);
        var gen = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("A", "web", "admin", agent), flag);
        flag.set(true);
        var ran = new AtomicBoolean(false);
        assertFalse(ConversationQueue.commitIfOwner(convId, gen, flag, () -> ran.set(true)),
                "an SSE disconnect leaves the generation alone, so the flag alone must drop it");
        assertFalse(ran.get());
        ConversationQueue.releaseOwnership(convId, gen);
    }

    @Test
    void aCommitAfterStopWithNoNewOwnerIsDropped() {
        long convId = 13004L;
        var gen = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("A", "web", "admin", agent), new AtomicBoolean());
        assertTrue(ConversationQueue.stop(convId));
        var ran = new AtomicBoolean(false);
        assertFalse(ConversationQueue.commitIfOwner(convId, gen, null, () -> ran.set(true)));
        assertFalse(ran.get());
        assertFalse(ConversationQueue.commitIfOwner(99_999_013L, 1, null, () -> ran.set(true)),
                "an unknown conversation has no owner to commit for");
    }

    @Test
    void stopWaitsForACommitAlreadyInsideTheFence() throws Exception {
        long convId = 13005L;
        var flag = new AtomicBoolean(false);
        var gen = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("A", "web", "admin", agent), flag);
        var inside = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var committed = new CompletableFuture<Boolean>();
        Thread.ofVirtual().start(() -> committed.complete(ConversationQueue.commitIfOwner(convId, gen, flag, () -> {
            inside.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        })));
        assertTrue(inside.await(10, TimeUnit.SECONDS));

        var stopped = new CompletableFuture<Boolean>();
        Thread.ofVirtual().start(() -> stopped.complete(ConversationQueue.stop(convId)));
        AwaitFixture.await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(5))
                .failFast("stop returned while a commit held the fence", stopped::isDone)
                .untilAsserted(() -> assertFalse(stopped.isDone(), "stop must block while a commit holds the fence"));

        release.countDown();
        assertTrue(committed.get(10, TimeUnit.SECONDS), "the in-flight commit lands");
        assertTrue(stopped.get(10, TimeUnit.SECONDS), "and stop returns true once it has");
        assertFalse(ConversationQueue.commitIfOwner(convId, gen, flag, () -> {}), "later writes drop");
    }

    @Test
    void stoppingAChannelTurnLeavesTheNextTurnUncancelled() {
        long convId = 13006L;
        var first = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("warm", "telegram", "peer", agent), null);
        ConversationQueue.releaseOwnership(convId, first);

        // A channel turn's own flag is the conversation's, as ChannelInboundDispatcher passes it.
        var stoppedFlag = ConversationQueue.cancellationFlag(convId);
        ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "telegram", "peer", agent), stoppedFlag);
        assertTrue(ConversationQueue.stop(convId));

        var nextFlag = ConversationQueue.cancellationFlag(convId);
        assertFalse(nextFlag.get(), "the next channel turn must not start canceled");
        var gen = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("B", "telegram", "peer", agent), nextFlag);
        assertTrue(ConversationQueue.commitIfOwner(convId, gen, nextFlag, () -> {}), "the next turn's rows land");
        assertTrue(stoppedFlag.get(), "the stopped turn stays stopped");
        ConversationQueue.releaseOwnership(convId, gen);
    }

    // ── JCLAW-1385: every cancel site runs the turn's registered actions ──

    @Test
    void stopRunsTheOwnersRegisteredCancelActions() throws Exception {
        long convId = 14001L;
        var flag = new AtomicBoolean(false);
        ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), flag);
        var ran = new CountDownLatch(1);
        try (var _ = TurnCancellation.register(flag, ran::countDown)) {
            assertTrue(ConversationQueue.stop(convId));
            assertTrue(ran.await(5, TimeUnit.SECONDS), "stop ran the turn's cancel action");
        }
    }

    @Test
    void stoppingAChannelTurnRunsActionsRegisteredOnTheConversationFlag() throws Exception {
        long convId = -14002L;
        try {
            ConversationQueue.releaseOwnership(convId, ConversationQueue.tryAcquireOwnership(convId,
                    new QueuedMessage("warm", "telegram", "peer", agent), null));
            // A channel turn's own flag is the conversation's, as ChannelInboundDispatcher passes it.
            var shared = ConversationQueue.cancellationFlag(convId);
            ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "telegram", "peer", agent), shared);
            var ran = new CountDownLatch(1);
            try (var _ = TurnCancellation.register(shared, ran::countDown)) {
                assertEquals(ConversationQueue.OperatorStop.STOPPED,
                        ConversationQueue.stopOperatorTurn(convId, "telegram", false));
                assertTrue(ran.await(5, TimeUnit.SECONDS), "/stop ran the turn's cancel action");
            }
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aFencedSinkKeepsDiscardingAfterOneRefusedCommit() {
        var conv = ConversationService.create(agent, "web", "sticky");
        var flag = new AtomicBoolean(true);
        var gen = ConversationQueue.tryAcquireOwnership(conv.id, new QueuedMessage("A", "web", "admin", agent), flag);
        var sink = new ConversationSink(conv, gen, flag);

        assertFalse(sink.commit(() -> sink.appendUserMessage("refused", null)));
        flag.set(false);
        assertTrue(ConversationQueue.commitIfOwner(conv.id, gen, flag, () -> {}), "ownership would allow it now");
        assertFalse(sink.commit(() -> sink.appendAssistantMessage("still dropped", null, null, null, false)),
                "discard mode is sticky");

        assertEquals(2, sink.droppedRows());
        assertEquals(0L, Message.count("conversation.id = ?1", conv.id));
        ConversationQueue.releaseOwnership(conv.id, gen);
    }

    @Test
    void aHandOffLeavesACanceledChannelTurnsFlagSetSoItsLateWritesDrop() {
        long convId = committedConversation("telegram");
        ConversationQueue.drain(convId, ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("earlier", "telegram", "peer", agent), null));
        // A channel turn's own flag is the conversation's shared flag, read before it acquires.
        var shared = ConversationQueue.cancellationFlag(convId);
        var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "telegram", "peer", agent), shared);
        ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "telegram", "peer", agent));
        // Set through the flag itself: a stop renews the conversation's flag at once, leaving the drain none to renew.
        shared.set(true);

        assertEquals(1, ConversationQueue.drain(convId, gen).size(), "B takes over through the drain");

        assertTrue(shared.get(), "the canceled turn's flag stays set");
        assertNotSame(shared, ConversationQueue.cancellationFlag(convId));
        assertFalse(ConversationQueue.cancellationFlag(convId).get(), "the next turn starts with a fresh flag");
        var wrote = new AtomicBoolean(false);
        assertFalse(ConversationQueue.commitIfOwner(convId, gen, shared, () -> wrote.set(true)));
        assertFalse(wrote.get(), "the canceled turn's late write does not land beside B");
        ConversationQueue.drain(convId, gen);
    }

    @Test
    void stopAfterTheTurnReleasedLeavesTheNextTurnUncancelled() {
        long convId = 12011L;
        var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "telegram", "peer", agent), null);
        ConversationQueue.drain(convId, gen);
        var next = ConversationQueue.cancellationFlag(convId);

        assertEquals(ConversationQueue.OperatorStop.IDLE,
                ConversationQueue.stopOperatorTurn(convId, "telegram", false));

        assertSame(next, ConversationQueue.cancellationFlag(convId), "the stop leaves the next turn's flag in place");
        assertFalse(next.get(), "a /stop that lands after the release does not cancel the next message's turn");
    }

    @Test
    void aWriteUnderACancelledTurnFlagDoesNotRun() {
        long convId = 12012L;
        var turn = new AtomicBoolean(false);
        var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), turn);
        var ran = new AtomicInteger();

        assertTrue(ConversationQueue.commitUnlessCancelled(convId, turn, ran::incrementAndGet));
        turn.set(true);
        assertFalse(ConversationQueue.commitUnlessCancelled(convId, turn, ran::incrementAndGet));

        assertEquals(1, ran.get(), "only the write before the stop ran");
        ConversationQueue.drain(convId, gen);
    }

    // ── JCLAW-1388: a stopped turn leaves a stop marker under its unanswered request ──

    private Conversation conversationWithRequest(String peer) {
        var conv = ConversationService.create(agent, "web", peer);
        ConversationService.appendUserMessage(conv, "run the long command");
        return conv;
    }

    private static final Unsaved NOTHING_SHOWN =
            Unsaved.NONE;

    private static long markers(Long convId) {
        return Message.count("conversation.id = ?1 AND messageKind = ?2",
                convId, ConversationService.MESSAGE_KIND_STOP_MARKER);
    }

    private static List<Message> rows(Long convId) {
        return Message.find("conversation.id = ?1 ORDER BY createdAt, id", convId).fetch();
    }

    @Test
    void stopWritesOneMarkerUnderTheUnansweredRequest() {
        var conv = conversationWithRequest("marker-stop");
        ConversationQueue.tryAcquireOwnership(conv.id, new QueuedMessage("A", "web", "admin", agent),
                new AtomicBoolean());

        assertTrue(ConversationQueue.stop(conv.id));

        var all = rows(conv.id);
        assertEquals(2, all.size());
        var marker = all.get(1);
        assertEquals("assistant", marker.role);
        assertEquals("stop_marker", marker.messageKind);
        assertEquals("(Stopped by the user before replying.)", marker.content);
    }

    @Test
    void aStopThatFindsNoRunningTurnWritesNoMarker() {
        var conv = conversationWithRequest("marker-idle");
        var gen = ConversationQueue.tryAcquireOwnership(conv.id, new QueuedMessage("A", "web", "admin", agent),
                new AtomicBoolean());
        ConversationQueue.releaseOwnership(conv.id, gen);

        assertFalse(ConversationQueue.stop(conv.id));
        assertEquals(0, markers(conv.id));
    }

    @Test
    void noMarkerAfterASavedReply() {
        var conv = conversationWithRequest("marker-answered");
        ConversationService.appendAssistantMessage(conv, "the reply", null);
        ConversationQueue.tryAcquireOwnership(conv.id, new QueuedMessage("A", "web", "admin", agent),
                new AtomicBoolean());

        assertTrue(ConversationQueue.stop(conv.id));
        assertEquals(0, markers(conv.id));
    }

    @Test
    void aMarkerFollowsToolRoundsWithNoReply() {
        var conv = conversationWithRequest("marker-tools");
        ConversationService.appendAssistantMessage(conv, "Let me run that.",
                "[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}}]");
        ConversationService.appendToolResult(conv, "c1", "partial output");

        assertTrue(ConversationService.appendStopMarkerIfUnanswered(conv.id, NOTHING_SHOWN),
                "a tool-call row is not a reply");
        assertEquals(1, markers(conv.id));
        assertEquals("stop_marker", rows(conv.id).getLast().messageKind);
    }

    @Test
    void noMarkerWhenTheNewestRequestIsAlreadyAnswered() {
        var conv = conversationWithRequest("marker-earlier");
        ConversationService.appendAssistantMessage(conv, "earlier reply", null);

        assertFalse(ConversationService.appendStopMarkerIfUnanswered(conv.id, NOTHING_SHOWN),
                "a stop before the new request was saved finds only the answered one");
        assertEquals(0, markers(conv.id));
    }

    @Test
    void aRepeatedMarkerWriteLeavesOneRow() {
        var conv = conversationWithRequest("marker-repeat");

        assertTrue(ConversationService.appendStopMarkerIfUnanswered(conv.id, NOTHING_SHOWN));
        assertFalse(ConversationService.appendStopMarkerIfUnanswered(conv.id, NOTHING_SHOWN));
        assertEquals(1, markers(conv.id));
    }

    @Test
    void theTurnSideMarkerWriteIsRefusedAfterStop() {
        var conv = conversationWithRequest("marker-fence");
        var flag = new AtomicBoolean();
        var gen = ConversationQueue.tryAcquireOwnership(conv.id, new QueuedMessage("A", "web", "admin", agent), flag);
        assertTrue(ConversationQueue.stop(conv.id));

        assertFalse(ConversationQueue.writeStopMarkerIfOwner(conv.id, gen, NOTHING_SHOWN), "stale generation");
        assertEquals(1, markers(conv.id), "only stop's own marker");
    }

    @Test
    void theTurnSideMarkerWriteIgnoresTheTurnsSetFlag() {
        var conv = conversationWithRequest("marker-own-cancel");
        var flag = new AtomicBoolean();
        var gen = ConversationQueue.tryAcquireOwnership(conv.id, new QueuedMessage("A", "web", "admin", agent), flag);
        flag.set(true);

        assertTrue(ConversationQueue.writeStopMarkerIfOwner(conv.id, gen, NOTHING_SHOWN));
        assertEquals(1, markers(conv.id));
        ConversationQueue.releaseOwnership(conv.id, gen);
    }

    @Test
    void aMarkerWriteThatThrowsStillReleasesAndStopStillReportsTrue() {
        var conv = conversationWithRequest("marker-throws");
        var em = JPA.em();
        em.getTransaction().commit();
        var gen = ConversationQueue.tryAcquireOwnership(conv.id, new QueuedMessage("A", "web", "admin", agent),
                new AtomicBoolean());
        var stopped = new boolean[1];
        List<Captured> logged;
        try {
            // The thread's JPA context stays bound with no transaction open, so Tx.run joins it,
            // the read succeeds and the marker's flush fails with TransactionRequiredException.
            logged = EventLogger.captureForTest(() -> stopped[0] = ConversationQueue.stop(conv.id));
        } finally {
            em.getTransaction().begin();
        }

        assertTrue(stopped[0], "a failed marker write does not undo the stop");
        assertFalse(ConversationQueue.isBusy(conv.id), "ownership was released");
        assertNotEquals(gen, ConversationQueue.currentGeneration(conv.id));
        em.clear();
        assertEquals(0, markers(conv.id), "no marker reached the database");
        var prefix = "Stop marker not written for conversation " + conv.id + ":";
        assertEquals(1L, logged.stream().filter(e -> e.category().equals("queue") && e.message().startsWith(prefix))
                .count(), "the failure is logged");
    }

    @Test
    void aRequestMoreThanFiftyRowsBackStillGetsAMarker() {
        var conv = conversationWithRequest("marker-long-loop");
        IntStream.range(0, 40).forEach(i -> {
            ConversationService.appendAssistantMessage(conv, "round " + i,
                    "[{\"id\":\"c" + i + "\",\"type\":\"function\",\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}}]");
            ConversationService.appendToolResult(conv, "c" + i, "output " + i);
        });

        assertTrue(ConversationService.appendStopMarkerIfUnanswered(conv.id, NOTHING_SHOWN),
                "80 tool rows after the request, n=" + rows(conv.id).size());
        assertEquals("stop_marker", rows(conv.id).getLast().messageKind);
    }

    @Test
    void anInlineSubagentsRowsAreNotTheParentsReply() {
        var conv = conversationWithRequest("marker-inline");
        ConversationService.withSubagentRunIdMarker(424242L, () -> {
            ConversationService.appendAssistantMessage(conv, "Spawning subagent: research — dig", null);
            ConversationService.appendUserMessage(conv, "dig");
            ConversationService.appendAssistantMessage(conv, "the child's reply", null);
            return null;
        });

        assertTrue(ConversationService.appendStopMarkerIfUnanswered(conv.id, NOTHING_SHOWN),
                "inline child rows neither answer nor replace the parent's request");
        assertEquals(1, markers(conv.id));
    }

    // ── what a stop keeps of the text a turn streamed (JF-217) ──

    private static final String NOTE = ConversationService.STOPPED_REPLY_NOTE;

    private static final String ROUND_CALLS =
            "[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"datetime\",\"arguments\":\"{}\"}}]";

    /** A streamed turn owning a conversation: its broadcast, and the fenced sink its rows commit through. */
    private record StreamedTurn(TurnBroadcast broadcast, ConversationSink sink) {
        /** Commit one tool round, its text on its call's row, as {@code ParallelToolExecutor} does. */
        boolean commitRound(@Nullable String roundText) {
            return sink.commit(() -> {
                sink.appendAssistantMessage(null, ROUND_CALLS, List.of(), roundText);
                sink.appendToolResult("c1", "noon");
            });
        }
    }

    /** The turn that acquires {@code conv} now, as a streamed turn on {@code channel} does. */
    private StreamedTurn streamedTurn(Conversation conv, String channel) {
        var flag = new AtomicBoolean();
        var gen = ConversationQueue.tryAcquireOwnership(conv.id, new QueuedMessage("A", channel, "admin", agent), flag);
        return new StreamedTurn(TurnBroadcast.owning(conv.id, gen, flag),
                new ConversationSink(conv, gen, flag));
    }

    private static ToolCallEvent savedRound() {
        return new ToolCallEvent("c1", "datetime", "clock", "{}", "noon", null, null, List.of());
    }

    /** Each row as {@code role [round text]: content}. */
    private static List<String> transcript(Long convId) {
        return rows(convId).stream()
                .map(m -> m.role + (m.roundText == null ? "" : " [" + m.roundText + "]") + ": " + m.content)
                .toList();
    }

    @Test
    void aStopKeepsOnlyTheTextStreamedSinceTheTurnsLastCommittedRound() {
        var conv = conversationWithRequest("kept-rounds");
        var turn = streamedTurn(conv, "web");
        turn.broadcast().token("Let me check the clock.");
        assertTrue(turn.commitRound("Let me check the clock."));
        turn.broadcast().toolCall(savedRound());
        turn.broadcast().token("It is ");
        turn.broadcast().token("noon, give or take");

        assertTrue(ConversationQueue.stop(conv.id));

        assertEquals(List.of("user: run the long command", "assistant [Let me check the clock.]: null", "tool: noon",
                "assistant: It is noon, give or take\n\n" + NOTE), transcript(conv.id));
        assertEquals("stop_marker", rows(conv.id).getLast().messageKind);
    }

    @Test
    void aStopKeepsTheTurnsReasoningWithItsText() {
        var conv = conversationWithRequest("kept-reasoning");
        var turn = streamedTurn(conv, "web");
        turn.broadcast().reasoning("Which clock? ");
        assertTrue(turn.commitRound(null));
        turn.broadcast().toolCall(savedRound());
        turn.broadcast().reasoning("The server's.");
        turn.broadcast().token("Noon");

        assertTrue(ConversationQueue.stop(conv.id));

        var marker = rows(conv.id).getLast();
        assertEquals("Noon\n\n" + NOTE, marker.content);
        assertEquals("Which clock? The server's.", marker.reasoning);
    }

    @Test
    void oneStreamedCharacterIsKeptAndTrailingWhitespaceGoes() {
        var conv = conversationWithRequest("kept-one");
        var turn = streamedTurn(conv, "web").broadcast();
        turn.token("A");
        turn.token(" \n\n");

        assertTrue(ConversationQueue.stop(conv.id));

        assertEquals("A\n\n" + NOTE, rows(conv.id).getLast().content);
    }

    @Test
    void whitespaceAloneLeavesTheBareMarker() {
        var conv = conversationWithRequest("kept-blank");
        var turn = streamedTurn(conv, "web").broadcast();
        turn.token("\n\n ");

        assertTrue(ConversationQueue.stop(conv.id));

        var marker = rows(conv.id).getLast();
        assertEquals(ConversationService.STOP_MARKER_CONTENT, marker.content);
        assertNull(marker.reasoning);
    }

    @Test
    void aStopAfterARoundsCallsWentOutLeavesTheBareMarker() {
        var conv = conversationWithRequest("kept-after-round");
        var turn = streamedTurn(conv, "web");
        turn.broadcast().token("Let me check the clock.");
        assertTrue(turn.commitRound("Let me check the clock."));
        turn.broadcast().toolCall(savedRound());

        assertTrue(ConversationQueue.stop(conv.id));

        assertEquals("assistant: " + ConversationService.STOP_MARKER_CONTENT, transcript(conv.id).getLast());
    }

    @Test
    void aStopBetweenARoundsCommitAndItsCallFramesLeavesTheBareMarker() {
        var conv = conversationWithRequest("kept-committed-round");
        var turn = streamedTurn(conv, "web");
        turn.broadcast().token("Let me check the clock.");
        assertTrue(turn.commitRound("Let me check the clock."));

        assertTrue(ConversationQueue.stop(conv.id));
        turn.broadcast().toolCall(savedRound());

        assertEquals(List.of("user: run the long command", "assistant [Let me check the clock.]: null", "tool: noon",
                "assistant: " + ConversationService.STOP_MARKER_CONTENT), transcript(conv.id),
                "the round's text is on its call's row once, not again on the marker");
    }

    @Test
    void anInlineChildsCommitLeavesTheParentsStreamedTextForItsMarker() {
        var conv = conversationWithRequest("kept-inline-child");
        var turn = streamedTurn(conv, "web");
        turn.broadcast().token("Let me ask a subagent.");
        var child = ConversationSink.insideParentTurn(conv, true, ConversationQueue.currentGeneration(conv.id),
                null);
        assertTrue(child.commit(() -> ConversationService.withSubagentRunIdMarker(424243L, () -> {
            child.appendAssistantMessage("the child's reply", null);
            return null;
        })));

        assertTrue(ConversationQueue.stop(conv.id));

        assertEquals(List.of("user: run the long command", "assistant: the child's reply",
                "assistant: Let me ask a subagent.\n\n" + NOTE), transcript(conv.id));
    }

    @Test
    void aRoundTheStopRefusedLeavesItsTextOnTheMarkerAlone() {
        var conv = conversationWithRequest("kept-refused-round");
        var turn = streamedTurn(conv, "web");
        turn.broadcast().token("Let me check the clock.");

        assertTrue(ConversationQueue.stop(conv.id));

        assertFalse(turn.commitRound("Let me check the clock."));
        assertEquals(List.of("user: run the long command", "assistant: Let me check the clock.\n\n" + NOTE),
                transcript(conv.id));
    }

    /** The marker a stop writes on a web conversation whose turn showed {@code reply} and saved none of it. */
    private String markerFor(String peer, String reply) {
        var conv = conversationWithRequest(peer);
        assertTrue(ConversationService.appendStopMarkerIfUnanswered(conv.id,
                new Unsaved(reply, "")));
        return rows(conv.id).getLast().content;
    }

    @Test
    void aReplyStoppedInsideACodeFenceHasItClosedBeforeTheNote() {
        assertEquals("Here:\n\n```java\nint x = 1;\n```\n\n" + NOTE, markerFor("fence-open", "Here:\n\n```java\nint x = 1;\n"));
        assertEquals("```\n```\n\n" + NOTE, markerFor("fence-bare", "```"));
    }

    @Test
    void aReplyWhoseFencesAllClosedKeepsItsText() {
        assertEquals("```\ncode\n```\nAfter\n\n" + NOTE, markerFor("fence-closed", "```\ncode\n```\nAfter"));
        assertEquals("Use `` ``` `` inline\n\n" + NOTE, markerFor("fence-inline", "Use `` ``` `` inline"));
    }

    /** Trying each shorter fence in turn took 2.5 s for 20,000 backticks. */
    @Test
    void aLineOfBackticksNoFencePatternMatchesIsReadOnce() {
        var line = "`".repeat(50_000) + "\rx";
        assertEquals(line + "\n\n" + NOTE, markerFor("fence-run", line));
    }

    @Test
    void aFenceClosesOnlyOnItsOwnCharacterAtLeastAsLong() {
        assertEquals("````md\n```\n~~~\n````\n\n" + NOTE, markerFor("fence-long", "````md\n```\n~~~"));
        assertEquals("~~~\nx\n```\n~~~\n\n" + NOTE, markerFor("fence-tilde", "~~~\nx\n```"));
    }

    @Test
    void aChannelConversationsMarkerKeepsNoStreamedTextOrReasoning() {
        var conv = ConversationService.create(agent, "telegram", "kept-channel");
        ConversationService.appendUserMessage(conv, "run the long command");
        var turn = streamedTurn(conv, "telegram").broadcast();
        turn.reasoning("Thinking.");
        turn.token("Half an answer");

        assertTrue(ConversationQueue.stop(conv.id));

        var marker = rows(conv.id).getLast();
        assertEquals(ConversationService.STOP_MARKER_CONTENT, marker.content);
        assertNull(marker.reasoning);
    }

    @Test
    void aJoiningBroadcastsTextIsNotTheTurnsReply() {
        var conv = conversationWithRequest("kept-joining");
        var turn = streamedTurn(conv, "web").broadcast();
        turn.token("Mine");
        var relay = TurnBroadcast.joining(conv.id);
        relay.token(" and a coding run's");
        relay.toolCall(savedRound());

        assertTrue(ConversationQueue.stop(conv.id));

        assertEquals("Mine\n\n" + NOTE, rows(conv.id).getLast().content);
    }

    @Test
    void theTurnSideMarkerKeepsWhatItsOwnBroadcastStreamed() {
        var conv = conversationWithRequest("kept-turn-side");
        var flag = new AtomicBoolean();
        var gen = ConversationQueue.tryAcquireOwnership(conv.id, new QueuedMessage("A", "web", "admin", agent), flag);
        var turn = TurnBroadcast.owning(conv.id, gen, flag);
        turn.token("Half an answer");
        flag.set(true);
        turn.token(" never shown");

        assertTrue(ConversationQueue.writeStopMarkerIfOwner(conv.id, gen, turn.unsaved()));

        assertEquals("Half an answer\n\n" + NOTE, rows(conv.id).getLast().content);
        ConversationQueue.releaseOwnership(conv.id, gen);
    }

    // ── the operator's stop and the queue snapshot (JF-202) ──

    @Test
    void anOperatorStopFindsAConversationWithNoTurnIdle() {
        long unknown = 17001L;
        long released = 17002L;
        try {
            var gen = ConversationQueue.tryAcquireOwnership(released, new QueuedMessage("A", "web", "admin", agent),
                    new AtomicBoolean());
            ConversationQueue.releaseOwnership(released, gen);

            assertEquals(ConversationQueue.OperatorStop.IDLE, ConversationQueue.stopOperatorTurn(unknown, "web"));
            assertEquals(ConversationQueue.OperatorStop.IDLE, ConversationQueue.stopOperatorTurn(released, "web"));
        } finally {
            ConversationQueue.forgetForTest(unknown);
            ConversationQueue.forgetForTest(released);
        }
    }

    @Test
    void anOperatorStopEndsAWebTurnThatPassedNoCancelFlagAndKeepsItsQueueInOrder() {
        long convId = -17003L;
        try {
            var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), null);
            var flag = ConversationQueue.ownerCancel(convId, gen);
            ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));
            ConversationQueue.tryAcquire(convId, new QueuedMessage("C", "web", "admin", agent));

            assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(convId, "web"));

            assertTrue(flag.get(), "A was told to stop");
            // B's run finds no conversation behind this id and only releases it, so C stays where it waits.
            assertEquals(List.of("C"), texts(QueueSnapshots.waiting(convId)), "B took the conversation");
        } finally {
            forgetOnceReleased(convId);
        }
    }

    @Test
    void anOperatorStopEndsADrainedChannelTurnSendingItsChannelTheNoticeAndHandsTheConversationOn() {
        // No conversation holds this id, so B's and C's stored copies fail too: a real one would run C's turn.
        long convId = -17009L;
        try {
            var gen = ConversationQueue.tryAcquireOwnership(convId,
                    new QueuedMessage("A", "telegram", "peer", agent), null);
            ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "telegram", "peer", agent));
            assertEquals(1, ConversationQueue.drain(convId, gen).size(), "test precondition: B takes over");
            var drained = ConversationQueue.ownerCancel(convId, gen);
            ConversationQueue.tryAcquire(convId, new QueuedMessage("C", "telegram", "peer", agent));

            var heard = BusyAnnouncements.heardWhile(convId, () -> assertEquals(ConversationQueue.OperatorStop.STOPPED,
                    ConversationQueue.stopOperatorTurn(convId, "telegram")));

            assertTrue(drained.get(), "the drained turn was told to stop");
            assertEquals(ConversationQueue.ChannelStop.SENT, ConversationQueue.channelStop(drained),
                    "the stop sent the notice where the drained reply goes, so the turn sends none");
            // C takes the conversation once the notice is sent, off the stop's thread.
            awaitQueue().untilAsserted(() -> assertEquals(0, ConversationQueue.getQueueSize(convId),
                    "C took the conversation"));
            assertEquals(BusyAnnouncements.busy(convId, true), heard.getFirst(), "the conversation stayed busy with C: " + heard);
            assertSame(drained, ConversationQueue.ownerCancel(convId, gen),
                    "a run the stop overtook reads the flag the stop set");
        } finally {
            forgetOnceReleased(convId);
        }
    }

    @Test
    void aStopNoticeThatFailsToSendStillHandsTheConversationOnAndIsLogged() {
        long convId = -17020L;
        var a = new AtomicBoolean();
        try {
            var warned = stopWithANoticeSentTo(convId, a, _ -> {
                throw new IllegalStateException("telegram down");
            });

            assertStoppedAndHandedToB(convId, a);
            assertEquals(List.of("Stop notice for conversation " + convId + " not sent: telegram down"), warned);
        } finally {
            forgetOnceReleased(convId);
        }
    }

    @Test
    void aStopNoticeThatThrowsAnErrorStillHandsTheConversationOnAndLogsNoFailedSend() {
        long convId = -17021L;
        var a = new AtomicBoolean();
        try {
            var warned = stopWithANoticeSentTo(convId, a, _ -> {
                throw new AssertionError("telegram down");
            });

            assertStoppedAndHandedToB(convId, a);
            assertEquals(List.of(), warned);
        } finally {
            forgetOnceReleased(convId);
        }
    }

    /**
     * Stops A, a Telegram turn on {@code flag} whose stop notice goes to {@code notice}, with B and C, each from a member
     * of its own, waiting behind it, and waits until the conversation is let go. No conversation holds {@code convId},
     * so B's run finds none and only releases it, leaving C waiting.
     *
     * @return the queue WARNs logged for the conversation meanwhile
     */
    private List<String> stopWithANoticeSentTo(long convId, AtomicBoolean flag, Consumer<String> notice) {
        ConversationQueue.tryAcquireOwnership(convId, "telegram", from("A", "telegram", "mA", false), flag, text -> {
            notice.accept(text);
            return true;
        });
        ConversationQueue.tryAcquire(convId, from("B", "telegram", "mB", false));
        ConversationQueue.tryAcquire(convId, from("C", "telegram", "mC", false));
        return EventLogger.captureMatchingForTest(e -> e.category().equals("queue") && e.level().equals("WARN")
                && e.message().contains("conversation " + convId), _ -> {
                    assertEquals(ConversationQueue.OperatorStop.STOPPED,
                            ConversationQueue.stopOperatorTurn(convId, "telegram"));
                    awaitQueue().untilAsserted(() -> assertFalse(ConversationQueue.isBusy(convId),
                            "the stop's notice thread never let the conversation go"));
                }).stream().map(EventLogger.Captured::message).toList();
    }

    private static void assertStoppedAndHandedToB(long convId, AtomicBoolean a) {
        assertTrue(a.get(), "A was told to stop");
        assertEquals(ConversationQueue.ChannelStop.SENT, ConversationQueue.channelStop(a),
                "the stop took the notice on itself, so A's end sends none");
        assertEquals(List.of("C"), texts(QueueSnapshots.waiting(convId)), "B took the conversation");
        assertFalse(ConversationQueue.isBusy(convId), "and its run released it");
    }

    @Test
    void aStopSentOnTheChannelOwesItNothingAndAWebStopOwesNoChannelAnything() {
        long channel = 17004L;
        long web = 17010L;
        var channelFlag = new AtomicBoolean();
        var webFlag = new AtomicBoolean();
        try {
            ConversationQueue.tryAcquireOwnership(channel, new QueuedMessage("A", "telegram", "peer", agent),
                    channelFlag);
            ConversationQueue.tryAcquireOwnership(web, new QueuedMessage("A", "web", "admin", agent), webFlag);

            assertEquals(ConversationQueue.OperatorStop.STOPPED,
                    ConversationQueue.stopOperatorTurn(channel, "telegram", false));
            assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(web, "web"));

            assertTrue(channelFlag.get());
            assertEquals(ConversationQueue.ChannelStop.SILENT, ConversationQueue.channelStop(channelFlag));
            assertFalse(ConversationQueue.isBusy(channel));
            assertTrue(webFlag.get());
            assertNull(ConversationQueue.channelStop(webFlag));
            assertNull(ConversationQueue.channelStop(new AtomicBoolean(true)), "no stop set this flag");
        } finally {
            ConversationQueue.forgetForTest(channel);
            ConversationQueue.forgetForTest(web);
        }
    }

    @Test
    void anOperatorStopEndsAVoiceTurnDroppingItsQueuedUtteranceAndLeavesAnAppConversationsTurnRunning() {
        long voice = 17011L;
        long app = 17012L;
        var voiceFlag = new AtomicBoolean();
        var appFlag = new AtomicBoolean();
        try {
            ConversationQueue.tryAcquireOwnership(voice, new QueuedMessage("A", "voice", "admin", agent), voiceFlag);
            ConversationQueue.tryAcquire(voice, new QueuedMessage("B", "voice", "admin", agent));
            ConversationQueue.tryAcquireOwnership(app, new QueuedMessage("A", "app", "app-user", agent), appFlag);

            var heard = BusyAnnouncements.heardWhile(voice, () -> assertEquals(ConversationQueue.OperatorStop.STOPPED,
                    ConversationQueue.stopOperatorTurn(voice, "voice")));
            assertEquals(ConversationQueue.OperatorStop.UNSTOPPABLE, ConversationQueue.stopOperatorTurn(app, "app"));

            assertTrue(voiceFlag.get());
            assertNull(ConversationQueue.channelStop(voiceFlag), "the voice overlay ends its own turn");
            assertEquals(List.of(BusyAnnouncements.busy(voice, false)), heard, "B was dropped, not handed the conversation");
            assertEquals(0, ConversationQueue.getQueueSize(voice));
            assertFalse(ConversationQueue.isBusy(voice));
            assertFalse(appFlag.get());
            assertTrue(ConversationQueue.isBusy(app));
        } finally {
            ConversationQueue.forgetForTest(voice);
            ConversationQueue.forgetForTest(app);
        }
    }

    @Test
    void anOperatorStopEndsAWebTurnHoldingItsOwnFlagAndHandsTheConversationToTheMessageQueuedFirst() {
        long convId = -17005L;
        var flag = new AtomicBoolean();
        try {
            ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), flag);
            ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));
            ConversationQueue.tryAcquire(convId, new QueuedMessage("C", "web", "admin", agent));
            ConversationQueue.tryAcquire(convId, new QueuedMessage("D", "web", "admin", agent));

            assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(convId, "web"));

            assertTrue(flag.get());
            assertEquals(List.of("C", "D"), texts(QueueSnapshots.waiting(convId)), "B took the conversation");
        } finally {
            forgetOnceReleased(convId);
        }
    }

    @Test
    void anOperatorStopEndsTheTurnOnItsStreamAsStoppedBeforeItReturns() {
        // The chat page ends the turn on the stop's answer, so the stopped frame must already be published by then.
        long convId = 17008L;
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(convId, null, sink);
        Turn turn = null;
        try {
            var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent),
                    new AtomicBoolean());
            turn = ConversationTurnStream.begin(convId, gen);

            assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(convId, "web"));

            assertNull(ConversationTurnStream.current(convId), "the turn ended on the stream before the return");
            assertEquals(List.of("{\"type\":\"stopped\"}"),
                    ConversationTurnStreamTest.data(sink.awaitData("{\"type\":\"stopped\"}")));
        } finally {
            // Ends the turn when an assertion above failed before it did.
            if (turn != null) turn.stop();
            unsubscribe.run();
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aTurnAnOperatorStopEndedPublishesNoSecondStoppedFrameWhenItsRunnerStopsItToo() {
        long convId = 17019L;
        var sink = new ConversationTurnStreamTest.RecordingSink();
        var unsubscribe = ConversationTurnStream.subscribe(convId, null, sink);
        Turn turn = null;
        try {
            var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent),
                    new AtomicBoolean());
            turn = ConversationTurnStream.begin(convId, gen);
            assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(convId, "web"));

            turn.stop();

            // A subscriber hears frames in order, written off this thread: once a later turn's frame lands, a second
            // stopped frame would have landed before it.
            ConversationTurnStream.begin(convId, gen + 1).end("{\"type\":\"complete\"}".getBytes(StandardCharsets.UTF_8));
            assertEquals(List.of("{\"type\":\"stopped\"}", "{\"type\":\"complete\"}"),
                    ConversationTurnStreamTest.data(sink.awaitData("{\"type\":\"complete\"}")));
        } finally {
            if (turn != null) turn.stop();
            unsubscribe.run();
            ConversationQueue.forgetForTest(convId);
        }
    }

    // ── a Stop names the turn the page shows (JF-226) ──

    @Test
    void everyTurnThatOwnsTheConversationHasAnIdOfItsOwnDrainedAndRestoredOnesIncluded() {
        long convId = 17013L;
        long restoredId = 17014L;
        try {
            var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), null);
            var a = ConversationQueue.ownerTurn(convId, gen);
            ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));
            ConversationQueue.tryAcquire(convId, new QueuedMessage("C", "web", "admin", agent));
            assertEquals("B", ConversationQueue.drain(convId, gen).getFirst().text());
            var b = ConversationQueue.ownerTurn(convId, gen);
            assertEquals("C", ConversationQueue.drain(convId, gen).getFirst().text());
            var c = ConversationQueue.ownerTurn(convId, gen);
            var restoredGen = QueueSnapshots.restore(restoredId, "web",
                    List.of(new QueuedMessage("R", "web", "admin", agent)));
            var r = ConversationQueue.ownerTurn(restoredId, restoredGen);
            assertEquals(List.of(), ConversationQueue.drain(convId, gen));

            var ids = Arrays.asList(a, b, c, r);
            assertFalse(ids.contains(null), "every owner has an id: " + ids);
            assertEquals(4, new HashSet<>(ids).size(), "no two owners share one: " + ids);
            assertNull(ConversationQueue.ownerTurn(convId, gen), "a released conversation has no owner");
            assertNull(ConversationQueue.ownerTurn(restoredId, restoredGen - 1), "nor a generation that is not its own");
            assertNull(ConversationQueue.ownerTurn(17099L, 1), "nor a conversation with no queue");
        } finally {
            ConversationQueue.forgetForTest(convId);
            ConversationQueue.forgetForTest(restoredId);
        }
    }

    @Test
    void theTurnRunningOnAFlagIsFoundByItWhileItOwnsTheConversationAndNotAfter() {
        long convId = 17018L;
        try {
            var flag = new AtomicBoolean();
            var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "voice", "admin", agent), flag);
            var a = ConversationQueue.ownerTurn(convId, gen);
            assertNotNull(a, "test precondition: A owns the conversation");
            var queuedFlag = new AtomicBoolean();
            assertEquals(ConversationQueue.NOT_ACQUIRED, ConversationQueue.tryAcquireOwnership(convId,
                    new QueuedMessage("B", "voice", "admin", agent), queuedFlag), "test precondition: B queues");

            assertEquals(a, ConversationQueue.ownerTurnOf(convId, flag));
            assertNull(ConversationQueue.ownerTurnOf(convId, queuedFlag), "a queued message's flag owns nothing");
            assertNull(ConversationQueue.ownerTurnOf(convId, new AtomicBoolean()), "nor a flag no turn was given");
            assertNull(ConversationQueue.ownerTurnOf(17099L, flag), "nor any flag on a conversation with no queue");

            assertEquals("B", ConversationQueue.drain(convId, gen).getFirst().text());
            assertNull(ConversationQueue.ownerTurnOf(convId, flag), "A handed the conversation on");
            assertNull(ConversationQueue.ownerTurnOf(convId, queuedFlag), "B runs drained, on a flag of the queue's");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aStopNamingADrainedTurnThatHandedTheConversationOnChangesNothingAndTheNextRunsOn() {
        // No conversation holds this id, so A's, B's and C's stored copies fail too: a real one would run C's turn.
        long convId = -17015L;
        Turn running = null;
        try {
            // Each from its own member, so each drain hands on one turn rather than one sender's batch.
            var gen = ConversationQueue.tryAcquireOwnership(convId, from("X", "telegram", "mX", false), null);
            ConversationQueue.tryAcquire(convId, from("A", "telegram", "mA", false));
            ConversationQueue.tryAcquire(convId, from("B", "telegram", "mB", false));
            ConversationQueue.tryAcquire(convId, from("C", "telegram", "mC", false));
            assertEquals("A", ConversationQueue.drain(convId, gen).getFirst().text());
            var a = ConversationQueue.ownerTurn(convId, gen);
            assertEquals("B", ConversationQueue.drain(convId, gen).getFirst().text());
            var b = ConversationQueue.ownerTurn(convId, gen);
            var bFlag = ConversationQueue.ownerCancel(convId, gen);
            running = ConversationTurnStream.begin(convId, gen);

            var heard = BusyAnnouncements.heardWhile(convId, () -> assertEquals(ConversationQueue.OperatorStop.IDLE,
                    ConversationQueue.stopOperatorTurn(convId, "telegram", true, a)));

            assertFalse(bFlag.get(), "B was not told to stop");
            assertNull(ConversationQueue.channelStop(bFlag), "B's channel is owed no notice");
            assertEquals(List.of(), heard, "the conversation stayed busy with B");
            assertEquals(b, ConversationQueue.ownerTurn(convId, gen), "B still owns it, at its generation");
            assertEquals(1, ConversationQueue.getQueueSize(convId), "C still waits");
            assertTrue(running.isOpen(), "B's turn goes on for its watchers");
            assertEquals(ConversationQueue.OperatorStop.STOPPED,
                    ConversationQueue.stopOperatorTurn(convId, "telegram", true, b), "a stop naming B stops it");
            assertTrue(bFlag.get());
        } finally {
            if (running != null) running.stop();
            forgetOnceReleased(convId);
        }
    }

    @Test
    void aStopNamingTheRunningWebTurnStopsItAndKeepsItsQueueAsAStopNamingNoneDoes() {
        long named = -17016L;
        long unnamed = -17017L;
        var namedFlag = new AtomicBoolean();
        var unnamedFlag = new AtomicBoolean();
        try {
            var gen = ConversationQueue.tryAcquireOwnership(named, new QueuedMessage("A", "web", "admin", agent),
                    namedFlag);
            ConversationQueue.tryAcquireOwnership(unnamed, new QueuedMessage("A", "web", "admin", agent), unnamedFlag);
            for (var conv : List.of(named, unnamed)) {
                ConversationQueue.tryAcquire(conv, new QueuedMessage("B", "web", "admin", agent));
                ConversationQueue.tryAcquire(conv, new QueuedMessage("C", "web", "admin", agent));
            }

            assertEquals(ConversationQueue.OperatorStop.STOPPED, ConversationQueue.stopOperatorTurn(named, "web", true,
                    ConversationQueue.ownerTurn(named, gen)));
            assertEquals(ConversationQueue.OperatorStop.STOPPED,
                    ConversationQueue.stopOperatorTurn(unnamed, "web", true, null));

            for (var conv : List.of(named, unnamed)) {
                assertEquals(List.of("C"), texts(QueueSnapshots.waiting(conv)), "B took the conversation");
            }
            assertTrue(namedFlag.get());
            assertTrue(unnamedFlag.get());
        } finally {
            forgetOnceReleased(named);
            forgetOnceReleased(unnamed);
        }
    }

    @Test
    void whileAStopsNoticeIsSentNoTurnOwnsTheConversationSoANamedStopFindsItIdle() throws Exception {
        long convId = 17018L;
        var sending = new CountDownLatch(1);
        var sent = new CountDownLatch(1);
        try {
            var gen = ConversationQueue.tryAcquireOwnership(convId, "telegram",
                    new QueuedMessage("A", "telegram", "peer", agent), new AtomicBoolean(), _ -> {
                        sending.countDown();
                        try {
                            sent.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException _) {
                            Thread.currentThread().interrupt();
                        }
                        return true;
                    });
            var a = ConversationQueue.ownerTurn(convId, gen);
            assertEquals(ConversationQueue.OperatorStop.STOPPED,
                    ConversationQueue.stopOperatorTurn(convId, "telegram", true, a));
            assertTrue(sending.await(10, TimeUnit.SECONDS), "test precondition: the notice is being sent");

            assertTrue(ConversationQueue.isBusy(convId), "test precondition: the notice owns the conversation");
            assertNull(ConversationQueue.ownerTurn(convId, ConversationQueue.currentGeneration(convId)));
            assertEquals(ConversationQueue.OperatorStop.IDLE,
                    ConversationQueue.stopOperatorTurn(convId, "telegram", true, a));
        } finally {
            sent.countDown();
            forgetOnceReleased(convId);
        }
    }

    @Test
    void aSnapshotTakesBusySizeStoppableAndTheShownMessagesTogether() {
        long convId = 17006L;
        var report = new Input("att-1", "report.pdf", "application/pdf", 10, "file");
        var photo = new Input("att-2", null, "image/png", 20, "image");
        try {
            ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent),
                    new AtomicBoolean());
            ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent, List.of(report, photo)));
            ConversationQueue.tryAcquire(convId, new QueuedMessage("[subagent result]", "web", "admin", agent, true));
            ConversationQueue.tryAcquire(convId, new QueuedMessage("C", "web", "admin", agent));

            var pending = List.of(QueueSnapshots.view("B", List.of("report.pdf", "image"), 1),
                    QueueSnapshots.view("C", List.of(), 3));
            assertEquals(QueueSnapshots.snapshot(true, 3, true, false, pending, 0),
                    QueueSnapshots.read(convId, "web"));
            assertEquals(QueueSnapshots.snapshot(true, 3, true, false, pending, 0),
                    QueueSnapshots.read(convId, "telegram"));
            assertEquals(QueueSnapshots.snapshot(true, 3, true, true, pending, 0),
                    QueueSnapshots.read(convId, "voice"));
            assertEquals(QueueSnapshots.snapshot(true, 3, false, false, pending, 0),
                    QueueSnapshots.read(convId, "app"));
            assertEquals(QueueSnapshots.snapshot(false, 0, false, false, List.of(), 0),
                    QueueSnapshots.read(17007L, "web"));
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void onlyAVoiceStopDropsTheQueue() {
        assertTrue(ConversationQueue.stopDropsQueue("voice"));
        for (var channel : Arrays.asList("web", "telegram", "slack", "whatsapp", "app", null)) {
            assertFalse(ConversationQueue.stopDropsQueue(channel), "a stop on " + channel + " keeps the queue");
        }
    }

    // ── /queue lists and clears the waiting messages (JF-227) ──

    @Test
    void theWaitingMessagesAreListedInArrivalOrderWithoutTheSubagentResultAmongThem() {
        long convId = 18001L;
        try {
            ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), null);
            ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));
            ConversationQueue.tryAcquire(convId, new QueuedMessage("[subagent result]", "web", "admin", agent, true));
            ConversationQueue.tryAcquire(convId, new QueuedMessage("C", "web", "admin", agent));

            assertEquals(List.of("B", "C"), texts(QueueSnapshots.waiting(convId)));
            assertEquals(3, ConversationQueue.getQueueSize(convId), "listing changes nothing");
            assertEquals(List.of(), QueueSnapshots.waiting(18099L), "a conversation the queue holds nothing for");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    // --- a sender waiting on its queued message, as the voice overlay does (JF-702) ---

    @Test
    void aWaitedOnMessageRunsOnItsSendersFlagAndRepliesToItOnceHandedOver() {
        long convId = 70201L;
        var first = new Sender();
        var second = new Sender();
        try {
            var gen = ConversationQueue.tryAcquireOwnership(convId, first.says("A", agent), first.flag);
            assertFalse(first.waiter.queued(), "a message that acquires streams its own reply");
            assertEquals(ConversationQueue.NOT_ACQUIRED,
                    ConversationQueue.tryAcquireOwnership(convId, second.says("B", agent), second.flag));
            assertTrue(second.waiter.queued(), "a message that waits is answered through its waiter");
            assertNull(ConversationQueue.ownerTurnOf(convId, second.flag), "it does not own the conversation yet");

            var next = ConversationQueue.drain(convId, gen);

            assertEquals(List.of("B"), texts(next));
            assertSame(second.flag, ConversationQueue.ownerCancel(convId, gen), "its turn runs on its sender's flag");
            assertNotNull(ConversationQueue.ownerTurnOf(convId, second.flag), "so the sender's stop finds it running");
            assertFalse(ConversationQueue.dropWaiting(convId, second.flag), "and it is no longer waiting to be dropped");
            var reply = ConversationQueue.replyTarget(next.getFirst());
            assertNotNull(reply);
            assertTrue(reply.test("It is now."));
            assertEquals(List.of("It is now."), second.replies);
            assertFalse(second.flag.get());
            assertEquals(0, second.ends.get(), "its turn has not ended");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void dropWaitingDropsOnlyItsSendersMessageCancelsItEndsItOnceAndCountsAsAClear() {
        long convId = 70202L;
        var sender = new Sender();
        try {
            var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), null);
            ConversationQueue.tryAcquire(convId, sender.says("B", agent));
            ConversationQueue.tryAcquire(convId, new QueuedMessage("C", "web", "admin", agent));
            assertFalse(ConversationQueue.dropWaiting(convId, new AtomicBoolean()), "no message waits on that flag");
            assertFalse(ConversationQueue.dropWaiting(70203L, sender.flag), "a conversation the queue holds nothing for");

            var dropped = new boolean[1];
            var heard = BusyAnnouncements.heardWhile(convId, () -> dropped[0] = ConversationQueue.dropWaiting(convId, sender.flag));

            assertTrue(dropped[0]);
            assertEquals(List.of(BusyAnnouncements.busy(convId, true)), heard, "every open tab re-reads the queue");
            assertEquals(List.of("C"), texts(QueueSnapshots.waiting(convId)));
            assertEquals(1, ConversationQueue.snapshot(convId, "web").clears(), "the chat drops its Queued row at once");
            assertTrue(sender.flag.get(), "the sender's turn is canceled");
            assertEquals(1, sender.ends.get());
            assertFalse(ConversationQueue.dropWaiting(convId, sender.flag), "nothing is left waiting on it");
            sender.waiter.ended();
            assertEquals(1, sender.ends.get(), "the sender is told the message ended once");
            assertEquals(List.of(), sender.replies);
            assertEquals(gen, ConversationQueue.currentGeneration(convId), "the running turn keeps the conversation");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void theOverflowThatPushesOutAWaitedOnMessageCancelsItAndEndsIt() {
        long convId = 70204L;
        var sender = new Sender();
        // Chat sends into the overlay's voice conversation: only a web conversation refuses the 21st (JF-228 D6).
        Consumer<QueuedMessage> arrives = m -> ConversationQueue.tryAcquireOwnership(convId, "voice", m, null, null);
        try {
            arrives.accept(new QueuedMessage("A", "web", "admin", agent));
            arrives.accept(sender.says("oldest", agent));
            IntStream.range(1, 20).forEach(i -> arrives.accept(new QueuedMessage("Msg " + i, "web", "admin", agent)));
            assertEquals(20, ConversationQueue.getQueueSize(convId), "test precondition: the queue is full");
            assertFalse(sender.flag.get(), "a full queue drops nothing");
            assertEquals(0, sender.ends.get());

            arrives.accept(new QueuedMessage("Overflow", "web", "admin", agent));

            assertEquals(20, ConversationQueue.getQueueSize(convId));
            assertEquals("Msg 1", QueueSnapshots.waiting(convId).getFirst().text());
            assertTrue(sender.flag.get(), "the sender's turn is canceled");
            assertEquals(1, sender.ends.get());
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    /** A sender waiting on its message: the replies it is sent, and how often it is told the message ended. */
    private static final class Sender {
        final AtomicBoolean flag = new AtomicBoolean();
        final List<String> replies = new CopyOnWriteArrayList<>();
        final AtomicInteger ends = new AtomicInteger();
        final ConversationQueue.Waiter waiter = new ConversationQueue.Waiter(flag, replies::add, ends::incrementAndGet);

        QueuedMessage says(String text, Agent agent) {
            return new QueuedMessage(text, "voice", "admin#702", agent, false, List.of(), waiter);
        }
    }

    @Test
    void aClearDropsTheWaitingMessagesLeavesTheSubagentResultAndTheRunningTurnAndTellsEveryTab() {
        long convId = 18002L;
        var flag = new AtomicBoolean();
        try {
            var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), flag);
            ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));
            ConversationQueue.tryAcquire(convId, new QueuedMessage("[subagent result]", "web", "admin", agent, true));
            ConversationQueue.tryAcquire(convId, new QueuedMessage("C", "web", "admin", agent));

            var dropped = new int[1];
            var heard = BusyAnnouncements.heardWhile(convId, () -> dropped[0] = ConversationQueue.clearWaiting(convId, null, null));

            assertEquals(2, dropped[0]);
            assertEquals(List.of(BusyAnnouncements.busy(convId, true)), heard, "every open tab re-reads the queue");
            assertEquals(List.of(), QueueSnapshots.waiting(convId));
            assertFalse(flag.get(), "the running turn was not told to stop");
            assertEquals(gen, ConversationQueue.currentGeneration(convId), "and still owns the conversation");
            var next = ConversationQueue.drain(convId, gen);
            assertEquals(List.of("[subagent result]"), texts(next), "the subagent result still wakes the agent");
            assertTrue(next.getFirst().skipUserAppend());
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aClearWithNothingWaitingDropsNothingAndAnnouncesNothing() {
        long convId = 18003L;
        long unknown = 18004L;
        try {
            var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), null);
            ConversationQueue.tryAcquire(convId, new QueuedMessage("[subagent result]", "web", "admin", agent, true));

            var heard = BusyAnnouncements.heardWhile(convId, () -> assertEquals(0, ConversationQueue.clearWaiting(convId, null, null)));

            assertEquals(List.of(), heard);
            assertEquals(1, ConversationQueue.getQueueSize(convId), "the subagent result keeps its place");
            assertEquals(0, ConversationQueue.clearWaiting(unknown, null, null), "a conversation the queue holds nothing for");
            assertEquals(1, ConversationQueue.drain(convId, gen).size(), "test precondition: the result takes over");
            assertEquals(0, ConversationQueue.clearWaiting(convId, null, null), "nothing is left waiting");
        } finally {
            ConversationQueue.forgetForTest(convId);
            ConversationQueue.forgetForTest(unknown);
        }
    }

    @Test
    void aClearOfTheOneMessageWaitingLetsTheRunningTurnEndWithNothingAfterIt() {
        long convId = 18005L;
        try {
            var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), null);
            ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));

            assertEquals(1, ConversationQueue.clearWaiting(convId, null, null));

            assertTrue(ConversationQueue.isBusy(convId), "A still runs");
            assertEquals(List.of(), ConversationQueue.drain(convId, gen), "A's end runs nothing");
            assertFalse(ConversationQueue.isBusy(convId));
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aClearDeletesTheStoredRowsOfTheChannelMessagesItDrops() {
        long convId = committedConversation("telegram");
        try {
            ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "telegram", "peer", agent), null);
            ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "telegram", "peer", agent));
            ConversationQueue.tryAcquire(convId, new QueuedMessage("C", "telegram", "peer", agent));
            assertEquals(2L, PendingInbound.count("conversation.id = ?1", convId),
                    "test precondition: the queued channel messages are stored");

            assertEquals(2, ConversationQueue.clearWaiting(convId, null, null));

            assertEquals(0L, PendingInbound.count("conversation.id = ?1", convId),
                    "a restart finds none of them to run");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aStoredMessageQueuedInACallersTransactionThatRollsBackKeepsItsRow() {
        long convId = committedConversation("telegram");
        try {
            ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "telegram", "peer", agent), null);
            ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "telegram", "peer", agent));
            JPA.em().getTransaction().rollback();
            JPA.em().getTransaction().begin();

            assertEquals(List.of("B"), storedTexts(convId), "a restart still finds B to run");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void aStoredMessageWhoseRowCannotBeWrittenWaitsUnstoredLogsTheInsertsFailureAndLeavesTheCallersTransactionAlone() {
        long convId = committedConversation("telegram");
        var ghost = new Agent();
        // No agent row holds this id, so the row's foreign key fails the insert.
        ghost.id = Long.MAX_VALUE;
        ghost.name = "ghost-agent";
        try {
            ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "telegram", "peer", agent), null);
            var logged = EventLogger.captureForTest(
                    () -> ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "telegram", "peer", ghost)));
            var later = new Agent();
            later.name = "written-after-the-failed-insert";
            later.modelProvider = "openrouter";
            later.modelId = "gpt-4.1";
            later.save();
            JPA.em().getTransaction().commit();
            JPA.em().getTransaction().begin();

            var direct = assertThrows(RuntimeException.class, () -> SeparateTx.run(() -> {
                var row = new PendingInbound();
                row.conversation = JPA.em().getReference(Conversation.class, convId);
                row.agent = JPA.em().getReference(Agent.class, ghost.id);
                row.channelType = "telegram";
                row.peerId = "peer";
                row.text = "B";
                row.save();
                return row.id;
            }));
            assertEquals(List.of("Queued message for conversation %d not stored; a restart drops it: %s"
                            .formatted(convId, direct.getMessage())),
                    logged.stream().filter(e -> e.category().equals("queue") && e.level().equals("WARN"))
                            .map(EventLogger.Captured::message).toList());
            assertEquals(1, ConversationQueue.getQueueSize(convId), "B still waits, unstored");
            assertEquals(List.of(), storedTexts(convId));
            assertEquals(1L, SeparateTx.run(() -> Agent.count("name = ?1", "written-after-the-failed-insert")),
                    "the caller's transaction still commits");
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    @Test
    void theSnapshotCountsEachClearThatDroppedAMessageAndNoOther() {
        long convId = 18007L;
        try {
            ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), null);
            ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));
            assertEquals(QueueSnapshots.snapshot(true, 1, true, false,
                            List.of(QueueSnapshots.view("B", List.of(), 1)), 0),
                    QueueSnapshots.read(convId, "web"));

            assertEquals(1, ConversationQueue.clearWaiting(convId, null, null));
            assertEquals(QueueSnapshots.snapshot(true, 0, true, false, List.of(), 1),
                    QueueSnapshots.read(convId, "web"));

            assertEquals(0, ConversationQueue.clearWaiting(convId, null, null));
            ConversationQueue.tryAcquire(convId, new QueuedMessage("[subagent result]", "web", "admin", agent, true));
            assertEquals(0, ConversationQueue.clearWaiting(convId, null, null));
            assertEquals(QueueSnapshots.snapshot(true, 1, true, false, List.of(), 1),
                    QueueSnapshots.read(convId, "web"), "a clear that dropped nothing is not counted");

            ConversationQueue.tryAcquire(convId, new QueuedMessage("C", "web", "admin", agent));
            assertEquals(1, ConversationQueue.clearWaiting(convId, null, null));
            assertEquals(QueueSnapshots.snapshot(true, 1, true, false, List.of(), 2),
                    QueueSnapshots.read(convId, "web"));
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    // ── conversation.busy: each idle↔busy transition is announced once ──

    @Test
    void aTurnTakingAnIdleConversationAnnouncesItBusy() {
        long convId = 16001L;
        var gen = new long[1];
        var heard = BusyAnnouncements.heardWhile(convId, () -> gen[0] = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("A", "web", "admin", agent), null));

        assertEquals(List.of(BusyAnnouncements.busy(convId, true)), heard);
        ConversationQueue.releaseOwnership(convId, gen[0]);
    }

    @Test
    void aMessageQueuedBehindARunningTurnAnnouncesTheConversationBusy() {
        // The outline's listener reads this; every open tab re-reads its queue on the stream's queue cue sent with it
        // (JF-208).
        long convId = 16002L;
        var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), null);

        var heard = BusyAnnouncements.heardWhile(convId, () -> assertFalse(ConversationQueue.tryAcquire(convId,
                new QueuedMessage("B", "web", "admin", agent))));

        assertEquals(List.of(BusyAnnouncements.busy(convId, true)), heard);
        ConversationQueue.drain(convId, gen);
        ConversationQueue.drain(convId, gen);
    }

    @Test
    void aDrainThatHandsTheConversationToAQueuedMessageAnnouncesNothing() {
        long convId = 16003L;
        var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), null);
        ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent));

        var heard = BusyAnnouncements.heardWhile(convId,
                () -> assertEquals("B", ConversationQueue.drain(convId, gen).getFirst().text()));

        assertEquals(List.of(), heard);
        assertTrue(ConversationQueue.isBusy(convId));
        ConversationQueue.drain(convId, gen);
    }

    @Test
    void aDrainThatFindsNothingQueuedAnnouncesTheConversationIdle() {
        long convId = 16004L;
        var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), null);

        var heard = BusyAnnouncements.heardWhile(convId, () -> assertEquals(List.of(), ConversationQueue.drain(convId, gen)));

        assertEquals(List.of(BusyAnnouncements.busy(convId, false)), heard);
    }

    @Test
    void aReleaseAnnouncesIdleOnceAndAReleaseOfAnIdleConversationNothing() {
        long convId = 16005L;
        var gen = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent), null);

        var heard = BusyAnnouncements.heardWhile(convId, () -> {
            ConversationQueue.releaseOwnership(convId, gen);
            ConversationQueue.releaseOwnership(convId, gen);
            ConversationQueue.drain(convId, gen);
        });

        assertEquals(List.of(BusyAnnouncements.busy(convId, false)), heard);
    }

    @Test
    void aStaleGenerationsDrainAndReleaseAnnounceNothing() {
        long convId = 16006L;
        var stale = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("A", "web", "admin", agent),
                new AtomicBoolean());
        ConversationQueue.stop(convId);
        var fresh = ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("B", "web", "admin", agent), null);

        var heard = BusyAnnouncements.heardWhile(convId, () -> {
            ConversationQueue.drain(convId, stale);
            ConversationQueue.releaseOwnership(convId, stale);
        });

        assertEquals(List.of(), heard);
        assertTrue(ConversationQueue.isBusy(convId), "the new owner keeps the conversation");
        ConversationQueue.releaseOwnership(convId, fresh);
    }

    @Test
    void aStopAnnouncesTheConversationIdleAndARefusedStopNothing() {
        long convId = 16007L;
        var appTurn = ConversationQueue.tryAcquireOwnership(convId,
                new QueuedMessage("A", "app", "app-user", agent), null);
        var refused = BusyAnnouncements.heardWhile(convId, () -> assertEquals(ConversationQueue.OperatorStop.UNSTOPPABLE,
                ConversationQueue.stopOperatorTurn(convId, "app")));
        ConversationQueue.releaseOwnership(convId, appTurn);
        ConversationQueue.tryAcquireOwnership(convId, new QueuedMessage("B", "web", "admin", agent),
                new AtomicBoolean());

        var stopped = BusyAnnouncements.heardWhile(convId, () -> assertTrue(ConversationQueue.stop(convId)));

        assertEquals(List.of(), refused);
        assertEquals(List.of(BusyAnnouncements.busy(convId, false)), stopped);
    }

    @Test
    void aRestoredMessageThatTakesTheConversationAnnouncesItBusyAndOneThatQueuesNothing() {
        long idle = 16008L;
        long held = 16009L;
        var heldGen = ConversationQueue.tryAcquireOwnership(held, new QueuedMessage("A", "web", "admin", agent), null);
        var restored = List.of(new QueuedMessage("R", "telegram", "peer", agent));
        var gen = new long[1];

        var heardIdle = BusyAnnouncements.heardWhile(idle, () -> gen[0] = QueueSnapshots.restore(idle, "telegram", restored));
        var heardHeld = BusyAnnouncements.heardWhile(held, () -> assertEquals(ConversationQueue.NOT_ACQUIRED,
                QueueSnapshots.restore(held, "telegram", restored)));

        assertEquals(List.of(BusyAnnouncements.busy(idle, true)), heardIdle);
        assertEquals(List.of(), heardHeld);
        ConversationQueue.releaseOwnership(idle, gen[0]);
        ConversationQueue.drain(held, heldGen);
        ConversationQueue.drain(held, heldGen);
    }

    @Test
    void theBusyChangeReachesTheOutlinesListenerAndEveryEventClientInOrder() {
        // The Conversations page reads which conversations are running again on it (JF-1189).
        long convId = 16010L;
        var lines = new CopyOnWriteArrayList<String>();
        var unsubscribe = NotificationBus.subscribe(line -> {
            if (line.contains("\"conversationId\":" + convId + ",") || line.contains("\"conversationId\":" + convId + "}")) {
                lines.add(line);
            }
        });
        List<Map<String, Object>> heard;
        try {
            heard = BusyAnnouncements.heardWhile(convId, () -> {
                long gen = ConversationQueue.tryAcquireOwnership(convId,
                        new QueuedMessage("A", "web", "admin", agent), null);
                ConversationQueue.releaseOwnership(convId, gen);
            });
            NotificationBus.awaitDetachedForTest();
        } finally {
            unsubscribe.run();
        }

        assertEquals(List.of(BusyAnnouncements.busy(convId, true), BusyAnnouncements.busy(convId, false)), heard);
        var events = lines.stream().map(line -> {
            assertTrue(line.startsWith("data: ") && line.endsWith("\n\n"), line);
            var event = JsonParser.parseString(line.substring(6).strip()).getAsJsonObject();
            var data = event.getAsJsonObject("data");
            return event.get("type").getAsString() + " " + data.get("conversationId").getAsLong() + " "
                    + data.get("busy").getAsBoolean();
        }).toList();
        assertEquals(List.of("conversation.busy " + convId + " true", "conversation.busy " + convId + " false"),
                events);
    }

    @Test
    void busyIdsHoldsTheConversationsATurnOrANoticeHoldOwnsAndNoneReleased() {
        long turn = 16012L;
        long hold = 16013L;
        long released = 16014L;
        var mine = Set.of(turn, hold, released);
        var turnGen = ConversationQueue.tryAcquireOwnership(turn, new QueuedMessage("A", "web", "admin", agent), null);
        var holdGen = ConversationQueue.holdForNotice(hold);
        ConversationQueue.releaseOwnership(released,
                ConversationQueue.tryAcquireOwnership(released, new QueuedMessage("B", "web", "admin", agent), null));
        try {
            var busy = ConversationQueue.busyIds().stream().filter(mine::contains).sorted().toList();

            assertEquals(List.of(turn, hold), busy);
        } finally {
            ConversationQueue.releaseOwnership(turn, turnGen);
            ConversationQueue.handOn(hold, holdGen);
        }
        assertEquals(List.of(), ConversationQueue.busyIds().stream().filter(mine::contains).toList());
    }

    @Test
    void aMessageQueuedBehindABusyTurnCuesTheConversationsViewsToReadTheQueueOnce() {
        long convId = 16011L;
        assertTrue(ConversationQueue.tryAcquire(convId, new QueuedMessage("A", "web", "admin", agent)));
        try {
            var cues = StreamCues.heardWhile(convId, StreamCues.QUEUE, () -> assertFalse(
                    ConversationQueue.tryAcquire(convId, new QueuedMessage("B", "web", "admin", agent))));

            assertEquals(List.of(StreamCues.QUEUE), cues);
        } finally {
            ConversationQueue.drain(convId);
            ConversationQueue.drain(convId);
        }
    }

    private static List<String> storedTexts(long convId) {
        return SeparateTx.run(() -> JPA.em()
                .createQuery("SELECT p.text FROM PendingInbound p WHERE p.conversation.id = :id ORDER BY p.id",
                        String.class)
                .setParameter("id", convId).getResultList());
    }

    private static List<String> texts(List<QueuedMessage> messages) {
        return messages.stream().map(QueuedMessage::text).toList();
    }

    /**
     * A conversation the queue can store a channel message for: it writes the row on a thread of its own, in its own
     * transaction, which sees only what this test has committed, the agent included.
     */
    private long committedConversation(String channel) {
        var conv = ConversationService.create(agent, channel, "peer");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return conv.id;
    }

    /**
     * Forgets {@code convId} once a stop's hand-on or notice, each a thread of its own, has let it go, so neither runs
     * on into the next test. A test that hands the conversation on uses a negative id, which no conversation row holds,
     * so the hand-on's run releases it without running a turn (JF-238). It gives up after 10 s rather than fail: it runs
     * in a {@code finally}, where its failure would replace the test's own.
     */
    private static void forgetOnceReleased(long convId) {
        try {
            awaitQueue().atMost(Duration.ofSeconds(10)).until(() -> !ConversationQueue.isBusy(convId));
        } catch (ConditionTimeoutException _) {
            // The test's own assertions say whether the conversation was let go; this only clears it for the next test.
        } finally {
            ConversationQueue.forgetForTest(convId);
        }
    }

    /**
     * {@link AwaitFixture#await()}, leaving other threads' uncaught throwables alone: a stop notice that throws an
     * {@code Error} ends its thread with it by design, after letting the conversation go, which Awaitility would
     * otherwise report as this wait's failure.
     */
    private static ConditionFactory awaitQueue() {
        return AwaitFixture.await().dontCatchUncaughtExceptions();
    }
}
