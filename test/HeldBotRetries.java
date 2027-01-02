import channels.BotConnector;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Keeps the retries of Telegram and Slack bots, the end of a Slack connection its SDK gave up, which waits 0 ms, and the
 * looks at a WhatsApp-Web connection and its replacements, from the scheduler, so a test ends each wait itself: on a
 * busy host a real one, however long, can end before the test has made the change its retry must find.
 */
public final class HeldBotRetries {

    private final Queue<Runnable> held = new ConcurrentLinkedQueue<>();
    private final List<Long> waits = new CopyOnWriteArrayList<>();
    private Runnable putSchedulerBack = () -> { };

    /** From now on a retry waits for {@link #fire} rather than for the time to pass; one held earlier is dropped. */
    public void hold() {
        held.clear();
        putSchedulerBack = BotConnector.holdRetriesForTest((retry, waitMs) -> {
            held.add(retry);
            waits.add(waitMs);
        });
    }

    /** Ends the wait of the oldest retry held, and returns once it has run, on a thread of its own as the scheduler would have it. */
    public void fire() {
        CompletableFuture.runAsync(held.remove()).orTimeout(30, TimeUnit.SECONDS).join();
    }

    /** The milliseconds each retry ever held would have waited, in order. */
    public List<Long> waits() {
        return List.copyOf(waits);
    }

    /** Puts the scheduler back, for the teardown of every test of a class that holds retries in one. */
    public void release() {
        putSchedulerBack.run();
    }
}
