package utils;

import io.opentelemetry.context.Context;

import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/** Whether the JVM has begun shutting down, which nothing in Play says until it stops the application. */
public final class JvmShutdown {

    // Never started: registered and removed again only to ask the JVM whether its hooks are running.
    private static final Thread PROBE = Thread.ofPlatform().unstarted(() -> {});

    private static final String STOPPING = "JClaw is stopping";

    private JvmShutdown() {}

    /**
     * True from the moment the JVM starts its shutdown hooks, before any of them runs: where the fork
     * leaves H2's in place (see conf/application.conf), it closes the database then, while Play's is
     * still draining HTTP (JF-23). Read from the
     * {@link IllegalStateException} that {@link Runtime#addShutdownHook} documents for that state, so
     * nothing is registered for good and a dev reload leaks no hook.
     */
    public static synchronized boolean inProgress() {
        try {
            Runtime.getRuntime().addShutdownHook(PROBE);
            Runtime.getRuntime().removeShutdownHook(PROBE);
            return false;
        } catch (IllegalStateException _) {
            return true;
        }
    }

    /**
     * The answer to {@code question}, waited for only until the JVM begins to stop. Play's stop waits for every open
     * request before it tells the application anything, so a request asks a device that may never answer through here
     * (JF-1554). The question runs on a thread of its own, which the stop leaves behind: interrupting it could close
     * the database's file, and nothing else ends a name lookup. So it must only read.
     *
     * @throws IOException the question's own, or one saying that JClaw is stopping; an unchecked fault passes as it is
     */
    public static <T> T untilStop(Callable<T> question) throws IOException {
        var asked = new FutureTask<>(question);
        var giveUp = Thread.ofPlatform().unstarted(() -> asked.cancel(false));
        try {
            Runtime.getRuntime().addShutdownHook(giveUp);
        } catch (IllegalStateException _) {
            throw new IOException(STOPPING);
        }
        try {
            Thread.ofVirtual().name("until-stop").start(Context.current().wrap(asked));
            return asked.get();
        } catch (CancellationException _) {
            throw new IOException(STOPPING);
        } catch (ExecutionException e) {
            switch (e.getCause()) {
                case IOException failure -> throw failure;
                case RuntimeException fault -> throw fault;
                case Error fault -> throw fault;
                case null, default -> throw new IOException(e.getCause());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(giveUp);
            } catch (IllegalStateException _) {
                // The stop has begun, and the hook with it.
            }
        }
    }
}
