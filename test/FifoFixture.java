import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A FIFO no one writes, as a command an agent runs can leave in its workspace, and a call that fails a test rather than
 * hanging its JVM when the code under test opens one: such an open waits for a writer in native code, which no
 * interrupt ends.
 */
public final class FifoFixture {

    /** A refusal comes back in milliseconds; an open of a FIFO no one writes never does. */
    public static final Duration WAIT = Duration.ofSeconds(10);

    private FifoFixture() {}

    public static Path make(Path path) throws IOException, InterruptedException {
        var mkfifo = new ProcessBuilder("mkfifo", path.toString()).redirectErrorStream(true).start();
        if (!mkfifo.waitFor(WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
            mkfifo.destroyForcibly();
            throw new IOException("mkfifo " + path + " did not finish in " + WAIT);
        }
        if (mkfifo.exitValue() != 0) {
            throw new IOException("mkfifo " + path + " failed: " + new String(mkfifo.getInputStream().readAllBytes()));
        }
        return path;
    }

    public static boolean isFifo(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther();
    }

    /**
     * What {@code call} returns or throws, run on a daemon thread and failing once it has run for {@link #WAIT}. A call
     * still waiting then is let go by opening {@code fifo} here, so it does not outlive the test holding a thread.
     */
    public static <T> T withoutWaitingOn(Path fifo, Callable<T> call) throws Exception {
        var outcome = new CompletableFuture<T>();
        var caller = Thread.ofPlatform().daemon().name("fifo-fixture-caller").start(() -> {
            try {
                outcome.complete(call.call());
            } catch (Throwable t) {
                outcome.completeExceptionally(t);
            }
        });
        try {
            return outcome.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception cause) throw cause;
            throw e;
        } catch (TimeoutException _) {
            // No cause: the fork's PlayJUnitExtension reports a failure's root cause, which would hide this message.
            throw new AssertionError("still waiting on the FIFO " + fifo + " after " + WAIT);
        } finally {
            if (caller.isAlive() && Files.exists(fifo, LinkOption.NOFOLLOW_LINKS) && isFifo(fifo)) {
                // Opened to read and write at once, a FIFO waits for no one, and lets an open waiting on it go on.
                try (var _ = FileChannel.open(fifo, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                    caller.join(WAIT);
                }
            }
        }
    }
}
