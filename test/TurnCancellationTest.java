import agents.ToolContext;
import agents.TurnCancellation;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** JCLAW-1385: the per-turn cancel-action registry every stop path runs. */
class TurnCancellationTest extends UnitTest {

    @Test
    void anActionRegisteredAfterTheCancelRunsAtOnce() throws Exception {
        var flag = new AtomicBoolean(false);
        TurnCancellation.cancel(flag);
        var ran = new CountDownLatch(1);
        try (var _ = TurnCancellation.register(flag, ran::countDown)) {
            assertTrue(ran.await(5, TimeUnit.SECONDS), "a late registration still runs");
        }
    }

    @Test
    void anActionWhoseScopeClosesRightAfterTheCancelStillRuns() throws Exception {
        var flag = new AtomicBoolean(false);
        var ran = new CountDownLatch(1);
        // A fire unwinds from the cancel and closes its scope before the action's thread has started.
        try (var _ = TurnCancellation.register(flag, ran::countDown)) {
            TurnCancellation.cancel(flag);
        }
        assertTrue(ran.await(5, TimeUnit.SECONDS), "the cancel claims the action before the scope can close it");
    }

    @Test
    void aDeregisteredActionNeverRuns() throws Exception {
        var flag = new AtomicBoolean(false);
        var ran = new AtomicInteger();
        try (var _ = TurnCancellation.register(flag, ran::incrementAndGet)) {
            // closed before any cancel
        }
        var control = new CountDownLatch(1);
        try (var _ = TurnCancellation.register(flag, control::countDown)) {
            TurnCancellation.cancel(flag);
            assertTrue(control.await(5, TimeUnit.SECONDS), "the still-registered action ran");
        }
        assertEquals(0, ran.get(), "the closed registration must not run");
        assertTrue(flag.get());
    }

    @Test
    void anActionRunsOnceAcrossRepeatedCancels() throws Exception {
        var flag = new AtomicBoolean(false);
        var ran = new AtomicInteger();
        var first = new CountDownLatch(1);
        try (var _ = TurnCancellation.register(flag, () -> {
            ran.incrementAndGet();
            first.countDown();
        })) {
            TurnCancellation.cancel(flag);
            TurnCancellation.cancel(flag);
            assertTrue(first.await(5, TimeUnit.SECONDS));
            // A second cancel finds nothing registered; give a stray run time to show up.
            var settle = new CountDownLatch(1);
            try (var _ = TurnCancellation.register(new AtomicBoolean(true), settle::countDown)) {
                assertTrue(settle.await(5, TimeUnit.SECONDS));
            }
        }
        assertEquals(1, ran.get());
    }

    @Test
    void aThrowingActionDoesNotStopTheOthers() throws Exception {
        var flag = new AtomicBoolean(false);
        var ran = new CountDownLatch(2);
        try (var _ = TurnCancellation.register(flag, ran::countDown);
             var _ = TurnCancellation.register(flag, () -> { throw new IllegalStateException("boom"); });
             var _ = TurnCancellation.register(flag, ran::countDown)) {
            TurnCancellation.cancel(flag);
            assertTrue(ran.await(5, TimeUnit.SECONDS), "both healthy actions ran despite the throw");
        }
    }

    @Test
    void actionsRunOffTheCancellingThread() throws Exception {
        var flag = new AtomicBoolean(false);
        var name = new java.util.concurrent.atomic.AtomicReference<String>();
        var ran = new CountDownLatch(1);
        try (var _ = TurnCancellation.register(flag, () -> {
            name.set(Thread.currentThread().getName());
            ran.countDown();
        })) {
            TurnCancellation.cancel(flag);
            assertTrue(ran.await(5, TimeUnit.SECONDS));
        }
        assertEquals("turn-cancel", name.get());
    }

    @Test
    void onCancelReachesTheScopesTurnFlagAndIsANoOpWithoutOne() throws Exception {
        var flag = new AtomicBoolean(false);
        var ran = new CountDownLatch(1);
        ToolContext.withScope(1L, null, null, flag, () -> {
            try (var _ = ToolContext.onCancel(ran::countDown)) {
                TurnCancellation.cancel(flag);
                assertTrue(ran.await(5, TimeUnit.SECONDS), "the scope's turn flag reached the action");
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return null;
        });

        var unflagged = new AtomicInteger();
        ToolContext.withScope(1L, null, null, () -> {
            try (var _ = ToolContext.onCancel(unflagged::incrementAndGet)) {
                // a scope with no turn flag: nothing can ever run this
            }
            return null;
        });
        try (var _ = ToolContext.onCancel(unflagged::incrementAndGet)) {
            // no scope at all
        }
        var control = new CountDownLatch(1);
        try (var _ = TurnCancellation.register(new AtomicBoolean(true), control::countDown)) {
            assertTrue(control.await(5, TimeUnit.SECONDS));
        }
        assertEquals(0, unflagged.get());
    }

    @Test
    void everyActionRunsAtOnceSoASlowOneHoldsNoOtherBack() throws Exception {
        var flag = new AtomicBoolean(false);
        var started = new CountDownLatch(3);
        var met = new CountDownLatch(3);
        Runnable waitForTheOthers = () -> {
            started.countDown();
            try {
                if (started.await(5, TimeUnit.SECONDS)) met.countDown();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        };
        try (var _ = TurnCancellation.register(flag, waitForTheOthers);
             var _ = TurnCancellation.register(flag, waitForTheOthers);
             var _ = TurnCancellation.register(flag, waitForTheOthers)) {
            TurnCancellation.cancel(flag);
            assertTrue(met.await(10, TimeUnit.SECONDS), "all three actions were running at the same time");
        }
    }

    /** What an action holds from its cancel, and each step of it in the order it came. */
    private static final class Hold {
        final List<String> steps = new CopyOnWriteArrayList<>();
        final CountDownLatch givenBack = new CountDownLatch(1);

        Runnable take() {
            steps.add("taken on " + Thread.currentThread().getName());
            return () -> {
                steps.add("given back");
                givenBack.countDown();
            };
        }

        void awaitGivenBack() throws InterruptedException {
            assertTrue(givenBack.await(10, TimeUnit.SECONDS), "the hold was never given back: " + steps);
        }
    }

    @Test
    void anActionsHoldIsTakenOnTheCancelingThreadAndGivenBackOnlyOnceTheActionHasEndedThoughItsScopeClosedFirst()
            throws Exception {
        var flag = new AtomicBoolean(false);
        var hold = new Hold();
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        try (var _ = TurnCancellation.register(flag, () -> {
            started.countDown();
            await(release);
            hold.steps.add("ended");
        }, hold::take)) {
            assertEquals(List.of(), hold.steps, "nothing is held before a cancel");
            TurnCancellation.cancel(flag);
            assertEquals(List.of(takenHere()), hold.steps, "held as the cancel returns");
        }
        assertTrue(started.await(10, TimeUnit.SECONDS), "the scope closed without waiting for its action");
        assertEquals(List.of(takenHere()), hold.steps, "still held while the action runs");
        release.countDown();
        hold.awaitGivenBack();

        assertEquals(List.of(takenHere(), "ended", "given back"), hold.steps);
    }

    @Test
    void anActionRegisteredAfterTheCancelTakesItsHoldBeforeItsScopeGoesOn() throws Exception {
        var hold = new Hold();
        var release = new CountDownLatch(1);
        try (var _ = TurnCancellation.register(new AtomicBoolean(true), () -> await(release), hold::take)) {
            assertEquals(List.of(takenHere()), hold.steps);
        } finally {
            release.countDown();
        }
        hold.awaitGivenBack();

        assertEquals(List.of(takenHere(), "given back"), hold.steps);
    }

    @Test
    void aThrowingActionGivesBackWhatItHolds() throws Exception {
        var flag = new AtomicBoolean(false);
        var hold = new Hold();
        try (var _ = TurnCancellation.register(flag, () -> { throw new IllegalStateException("boom"); }, hold::take)) {
            TurnCancellation.cancel(flag);
            hold.awaitGivenBack();
        }

        assertEquals(List.of(takenHere(), "given back"), hold.steps);
    }

    @Test
    void aCancelWhoseThreadsAreRefusedGivesBackWhatEveryActionHoldsAndRunsNone() {
        var flag = new AtomicBoolean(false);
        var ran = new AtomicInteger();
        var first = new Hold();
        var second = new Hold();
        try (var _ = TurnCancellation.register(flag, ran::incrementAndGet, first::take);
             var _ = TurnCancellation.register(flag, ran::incrementAndGet, second::take)) {
            assertThrows(OutOfMemoryError.class, () -> TurnCancellation.callWithThreadsRefusedForTest(() -> {
                TurnCancellation.cancel(flag);
                return null;
            }));
        }

        assertEquals(List.of(takenHere(), "given back"), first.steps);
        assertEquals(List.of(takenHere(), "given back"), second.steps);
        assertEquals(0, ran.get());
    }

    @Test
    void anActionWhoseScopeClosedBeforeTheCancelHoldsNothing() {
        var flag = new AtomicBoolean(false);
        var hold = new Hold();
        try (var _ = TurnCancellation.register(flag, () -> hold.steps.add("ran"), hold::take)) {
            // closed before any cancel
        }
        TurnCancellation.cancel(flag);

        assertEquals(List.of(), hold.steps);
    }

    @Test
    void anActionWhoseScopeClosesAsTheCancelClaimsItNeverRunsAndGivesBackWhatItHolds() {
        var flag = new AtomicBoolean(false);
        var hold = new Hold();
        var scope = new AtomicReference<TurnCancellation.Registration>();
        try (var registration = TurnCancellation.register(flag, () -> hold.steps.add("ran"), () -> {
            // By now the cancel has taken the registration out of the registry: only the claim can stop the action.
            scope.get().close();
            return hold.take();
        })) {
            scope.set(registration);
            TurnCancellation.cancel(flag);
        }

        assertEquals(List.of(takenHere(), "given back"), hold.steps);
    }

    private static String takenHere() {
        return "taken on " + Thread.currentThread().getName();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
