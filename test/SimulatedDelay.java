import java.time.Duration;

/**
 * A delay a test double really takes: work it simulates whose length the code under test reads on the wall clock or
 * {@code System.nanoTime}, where no latch or fake clock reaches. Waiting for an outcome goes through
 * {@link AwaitFixture}, never here.
 */
public final class SimulatedDelay {
    private SimulatedDelay() {}

    /**
     * Sleeps {@code millis}. The one sleep test code may hold, so Sonar's S2925 still flags any other; each caller says
     * in a comment why its delay must be real.
     */
    @SuppressWarnings("java:S2925")
    public static void of(long millis) throws InterruptedException {
        Thread.sleep(Duration.ofMillis(millis));
    }
}
