import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.voice.SpeakingFloor;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Who speaks on one voice overlay (JF-704). {@code ChannelTurnStopTest} drives the floor through the overlay; here each
 * side's thread is the test's, so the order a reply and a turn reach the floor is set rather than raced.
 */
class SpeakingFloorTest extends UnitTest {

    private static final Duration SETTLE = Duration.ofMillis(300);
    private static final Set<Thread.State> PARKED_OR_ENDED =
            Set.of(Thread.State.WAITING, Thread.State.TIMED_WAITING, Thread.State.TERMINATED);

    private final SpeakingFloor floor = new SpeakingFloor();
    private final List<String> spoken = new CopyOnWriteArrayList<>();

    @Test
    void aReplySpokenAloneWaitsForATurnThatClaimedItsPlaceOnAnotherThreadUntilThatTurnCloses() throws Exception {
        try (var turn = floor.turn()) {
            join(Thread.ofVirtual().start(turn::claim));
            var reply = Thread.ofVirtual().start(() -> floor.alone(() -> spoken.add("reply")));
            assertHeldOff(reply, "the turn");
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
            turn.claim();
            turn.close();
            turn.claim();
            join(Thread.ofVirtual().start(() -> floor.alone(() -> spoken.add("reply"))));
        }

        assertEquals(List.of("reply"), spoken);
    }

    @Test
    void aPlaceGivenBackLetsAWaitingReplyThroughAndClaimedAgainHoldsTheNextReplyOff() throws Exception {
        try (var turn = floor.turn()) {
            turn.claim();
            var first = Thread.ofVirtual().start(() -> floor.alone(() -> spoken.add("first reply")));
            assertHeldOff(first, "the turn");

            join(Thread.ofVirtual().start(turn::release));
            join(first);
            join(Thread.ofVirtual().start(turn::claim));
            var second = Thread.ofVirtual().start(() -> floor.alone(() -> spoken.add("second reply")));
            assertHeldOff(second, "the turn that claimed its place again");
            spoken.add("turn");
            turn.close();
            join(second);
        }

        assertEquals(List.of("first reply", "turn", "second reply"), spoken);
    }

    @Test
    void givingBackAPlaceNeverClaimedLeavesAnotherTurnsPlaceHeld() throws Exception {
        try (var holding = floor.turn(); var queued = floor.turn()) {
            holding.claim();
            queued.release();
            var reply = Thread.ofVirtual().start(() -> floor.alone(() -> spoken.add("reply")));
            assertHeldOff(reply, "the turn holding its place");
            spoken.add("turn");
            holding.close();
            join(reply);
        }

        assertEquals(List.of("turn", "reply"), spoken);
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
        assertTrue(floor.heldAlone());
        try (var turn = floor.turn()) {
            turn.claim();
            var second = Thread.ofVirtual().start(() -> floor.alone(() -> spoken.add("second reply")));
            release.countDown();
            join(first);
            assertHeldOff(second, "the turn");
            assertFalse(floor.heldAlone());
            spoken.add("turn");
            turn.close();
            join(second);
        }

        assertEquals(List.of("first reply", "turn", "second reply"), spoken);
    }

    @Test
    void aPlaceHeldForAStopAsAReplyIsSpokenKeepsTheNextReplyWaitingUntilItIsGivenBack() throws Exception {
        var held = new AtomicReference<Runnable>();
        join(Thread.ofVirtual().start(() -> floor.alone(() -> {
            spoken.add("first reply");
            held.set(floor.hold());
        })));
        var second = Thread.ofVirtual().start(() -> floor.alone(() -> spoken.add("second reply")));
        assertHeldOff(second, "the stop");
        spoken.add("stop");
        held.get().run();
        join(second);

        assertEquals(List.of("first reply", "stop", "second reply"), spoken);
    }

    /**
     * After {@link #SETTLE}, {@code reply} has not spoken and is parked with no timeout. Still being held off is not
     * enough: a reply that gives up after longer than {@link #SETTLE}, and speaks over the operator, is too.
     */
    private void assertHeldOff(Thread reply, String holder) throws InterruptedException {
        reply.join(SETTLE);
        var state = AwaitFixture.await().until(reply::getState, PARKED_OR_ENDED::contains);
        assertEquals(Thread.State.WAITING, state,
                () -> "the reply does not wait for as long as " + holder + " holds the floor; spoken: " + spoken);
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
