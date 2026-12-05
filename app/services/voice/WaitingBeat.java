package services.voice;

import com.google.errorprone.annotations.MustBeClosed;

import java.lang.ScopedValue.CallableOp;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * A frame for the voice overlay at a fixed interval while its utterance waits behind a turn it did not start, and while
 * the drained run that answers it works, since that reply arrives whole once saved (JF-702). The overlay cancels a turn
 * that sends it no frame for 60 s ({@code THINKING_STALL_MS} in {@code useVoiceMode.ts}), and that cancel drops a
 * waiting utterance unsaved.
 */
public final class WaitingBeat implements AutoCloseable {

    /** Half the overlay's 60 s watchdog, so a beat that runs late still lands inside it. */
    private static final Duration INTERVAL = Duration.ofSeconds(30);

    private static final ScopedValue<Duration> INTERVAL_FOR_TEST = ScopedValue.newInstance();

    // One daemon platform thread: a timed wait on a virtual thread is the JDK-8373224 trap.
    private static final ScheduledExecutorService BEATS = Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r, "voice-waiting-beat");
        t.setDaemon(true);
        return t;
    });

    private final Object lock;
    private final AtomicBoolean over;
    private final ScheduledFuture<?> ticks;

    private WaitingBeat(Object lock, AtomicBoolean over, ScheduledFuture<?> ticks) {
        this.lock = lock;
        this.over = over;
        this.ticks = ticks;
    }

    /**
     * Run {@code beat} every interval while {@code due} holds, until closed. Both are judged under {@code lock}, the
     * socket's write lock, so no beat follows a frame sent once {@code due} turned false, or once this closed.
     */
    @MustBeClosed
    public static WaitingBeat every(Object lock, BooleanSupplier due, Runnable beat) {
        long ms = INTERVAL_FOR_TEST.orElse(INTERVAL).toMillis();
        var over = new AtomicBoolean();
        var ticks = BEATS.scheduleWithFixedDelay(() -> {
            synchronized (lock) {
                if (!over.get() && due.getAsBoolean()) beat.run();
            }
        }, ms, ms, TimeUnit.MILLISECONDS);
        return new WaitingBeat(lock, over, ticks);
    }

    @Override
    public void close() {
        synchronized (lock) {
            over.set(true);
        }
        ticks.cancel(false);
    }

    /**
     * Test seam: a beat started on this thread inside {@code body} runs every {@code interval} rather than every 30 s.
     * {@code CapabilityRulesTest} fails the build if anything in {@code app/} calls it.
     */
    public static <T, X extends Throwable> T callWithIntervalForTest(Duration interval, CallableOp<T, X> body)
            throws X {
        return ScopedValue.where(INTERVAL_FOR_TEST, interval).call(body);
    }
}
