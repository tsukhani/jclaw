import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.InactivityTimer;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/** JCLAW-1204: the chat stream's inactivity budget counts silence, not elapsed time. */
class InactivityTimerTest extends UnitTest {

    @Test
    void touchesInsideTheBudgetKeepItAliveAndSilenceFiresItOnce() {
        var fired = new AtomicInteger();
        var timer = InactivityTimer.start(Duration.ofMillis(400), Duration.ofMillis(10), fired::incrementAndGet);
        // 1.2 s of activity, three times the budget, a touch at each 50 ms poll: never fires.
        AwaitFixture.await().pollInterval(Duration.ofMillis(50)).during(Duration.ofMillis(1200))
                .atMost(Duration.ofSeconds(5))
                .failFast("activity inside the budget expired the timer", () -> fired.get() > 0)
                .untilAsserted(() -> {
                    timer.touch();
                    assertEquals(0, fired.get(), "activity inside the budget must not expire the timer");
                });
        assertFalse(timer.fired());
        // Then silence.
        AwaitFixture.await().untilAsserted(() -> assertEquals(1, fired.get(), "silence past the budget fires it"));
        assertTrue(timer.fired());
        timer.touch();
        // Past the 400 ms a re-armed timer would take to fire again.
        AwaitFixture.await().during(Duration.ofMillis(600)).atMost(Duration.ofSeconds(5))
                .failFast("a fired timer fired again", () -> fired.get() > 1)
                .untilAsserted(() -> assertEquals(1, fired.get(), "a fired timer stays fired"));
    }

    @Test
    void cancelStopsItForGood() {
        var fired = new AtomicInteger();
        var timer = InactivityTimer.start(Duration.ofMillis(200), Duration.ofMillis(10), fired::incrementAndGet);
        timer.cancel();
        AwaitFixture.await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
                .failFast("a canceled timer fired", () -> fired.get() > 0)
                .untilAsserted(() -> assertEquals(0, fired.get(), "a canceled timer never fires"));
        timer.touch();
        AwaitFixture.await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
                .failFast("a touch re-armed a canceled timer", () -> fired.get() > 0)
                .untilAsserted(() -> assertEquals(0, fired.get(), "a canceled timer cannot be re-armed"));
    }
}
