import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.voice.SpeakingFloor;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Who speaks on one voice overlay (JF-704). {@code ChannelTurnStopTest} drives the floor through the overlay; here each
 * side's thread is the test's, so the order a reply and a turn reach the floor is set rather than raced.
 */
class SpeakingFloorTest extends UnitTest {

    private static final Duration SETTLE = Duration.ofMillis(300);

    private final SpeakingFloor floor = new SpeakingFloor();
    private final List<String> spoken = new CopyOnWriteArrayList<>();

    @Test
    void aReplySpokenAloneWaitsForATurnThatClaimedItsPlaceOnAnotherThreadUntilThatTurnCloses() throws Exception {
        try (var turn = floor.turn()) {
            join(Thread.ofVirtual().start(turn::claim));
            var reply = Thread.ofVirtual().start(() -> floor.alone(() -> spoken.add("reply")));
            reply.join(SETTLE);
            assertTrue(reply.isAlive(), "the reply went ahead of the turn: " + spoken);
            spoken.add("turn");
            turn.close();
            join(reply);
        }

        assertEquals(List.of("turn", "reply"), spoken);
    }

    @Test
    void aTurnThatClaimedNoPlaceKeepsNoReplyWaiting() throws Exception {
        try (var _ = floor.turn()) {
            join(Thread.ofVirtual().start(() -> floor.alone(() -> spoken.add("reply"))));
        }

        assertEquals(List.of("reply"), spoken);
    }

    @Test
    void aClaimMadeOnceItsTurnHasClosedHoldsNoPlace() throws Exception {
        try (var turn = floor.turn()) {
            turn.close();
            turn.claim();
            join(Thread.ofVirtual().start(() -> floor.alone(() -> spoken.add("reply"))));
        }

        assertEquals(List.of("reply"), spoken);
    }

    @Test
    void aTurnTakingItsPlaceWhileAReplyIsSpokenAloneSpeaksOnceTheReplyHasEnded() throws Exception {
        var speaking = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var reply = Thread.ofVirtual().start(() -> floor.alone(() -> {
            speaking.countDown();
            await(release);
            spoken.add("reply");
        }));
        assertTrue(speaking.await(10, TimeUnit.SECONDS), "test precondition: the reply holds the floor");
        assertTrue(floor.heldAlone());
        var turn = Thread.ofVirtual().start(() -> {
            try (var place = floor.turn()) {
                place.take();
                spoken.add("turn");
            }
        });
        turn.join(SETTLE);
        assertTrue(turn.isAlive(), "the turn spoke over the reply: " + spoken);

        release.countDown();
        join(reply);
        join(turn);

        assertEquals(List.of("reply", "turn"), spoken);
        assertFalse(floor.heldAlone());
    }

    @Test
    void aReplyAskedForWhileAnotherIsSpokenWaitsForATurnThatClaimedItsPlaceInBetween() throws Exception {
        var speaking = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = Thread.ofVirtual().start(() -> floor.alone(() -> {
            speaking.countDown();
            await(release);
            spoken.add("first reply");
        }));
        assertTrue(speaking.await(10, TimeUnit.SECONDS), "test precondition: the first reply holds the floor");
        try (var turn = floor.turn()) {
            turn.claim();
            var second = Thread.ofVirtual().start(() -> floor.alone(() -> spoken.add("second reply")));
            release.countDown();
            join(first);
            second.join(SETTLE);
            assertTrue(second.isAlive(), "the second reply went ahead of the turn: " + spoken);
            turn.take();
            spoken.add("turn");
            turn.close();
            join(second);
        }

        assertEquals(List.of("first reply", "turn", "second reply"), spoken);
    }

    private static void join(Thread thread) throws InterruptedException {
        thread.join(Duration.ofSeconds(10));
        assertFalse(thread.isAlive(), "the floor never let " + thread + " through");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
