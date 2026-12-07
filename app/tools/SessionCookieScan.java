package tools;

import org.jspecify.annotations.Nullable;
import utils.SandboxHiddenRoots;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The fence's scan of the running processes for the cookie files they name ({@link HarnessSandbox#sessionCookieNames}),
 * each of its steps bounded (JF-826): the reads of one process until its {@code cmdline} names its program, its reads
 * after that, or the look at one named file's owner. Reading a process's {@code cmdline} or {@code environ} takes the lock on its
 * memory map, as {@code ps} does, and reading its {@code exe} waits on the file system its program is on, so a process
 * stuck holding that lock, or a program on a network mount that stopped answering, holds the read until it answers,
 * and no Java thread can be interrupted out of a read in the kernel.
 *
 * <p>So one thread makes every read of a scan, and a scan whose step has waited the limit is refused, naming what that
 * step reads; so is every scan asked for while it still waits, at once and on no new thread, since each would wait
 * on the same process. The fence then starts nothing: started without that process's cookies hidden, a command could
 * read them (the operator's ruling of 2026-12-08). The first scan after the read answers runs as any other.
 */
public final class SessionCookieScan {

    /**
     * How long one step of the scan may wait: about a thousand times a whole healthy scan, 2.4 to 5.9 ms at the median
     * over 300 to 400 processes (JF-782, measured in the dev image), and the bound the fence's bwrap probe already has
     * ({@code ExecutableProbeSupport}).
     */
    public static final Duration READ_LIMIT = Duration.ofSeconds(5);

    static final SessionCookieScan RUNNING = new SessionCookieScan(
            Objects.requireNonNull(SandboxHiddenRoots.lexical("/proc")), READ_LIMIT,
            Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name("fence-cookie-scan").factory());

    /** An idle reader ends after this, so a scan needs no closing. */
    private static final long READER_IDLE_SECONDS = 30;

    /** Times every scan's limit, and drops the watch of a scan that has answered. */
    private static final ScheduledThreadPoolExecutor LIMITS = limits();

    /** The step a scan is in, and since when, by {@link System#nanoTime}. */
    private record Reading(String what, long since) {}

    private final Path proc;
    private final long limitNanos;
    private final String limitText;
    private final ThreadPoolExecutor reader;
    private final AtomicReference<@Nullable Reading> reading = new AtomicReference<>();

    /**
     * A scan of {@code proc}, public so a test can aim it at a {@code proc} of its own, with a limit of its own.
     *
     * @param readers makes the scan's one reader, a platform thread: a read stuck in the kernel would hold a virtual
     *                thread's carrier with it
     */
    public SessionCookieScan(Path proc, Duration limit, ThreadFactory readers) {
        this.proc = proc;
        limitNanos = limit.toNanos();
        limitText = limit.toMillis() % 1000 == 0 ? limit.toSeconds() + " s" : limit.toMillis() + " ms";
        reader = new ThreadPoolExecutor(1, 1, READER_IDLE_SECONDS, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), readers);
        reader.allowCoreThreadTimeOut(true);
    }

    /**
     * The cookie files the running processes name, as {@link HarnessSandbox#sessionCookieNames} gives them.
     *
     * @throws HarnessSandbox.SandboxUnavailableException naming what a read of the scan has waited on for the limit
     */
    public List<String> names(long uid) {
        var result = new CompletableFuture<List<String>>();
        refuseOrWatch(result);
        if (!result.isDone()) reader.execute(() -> scan(result, uid));
        try {
            // Untimed: LIMITS times the wait on a platform thread, so no virtual thread parks timed (JDK-8373224).
            return result.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            throw e;
        }
    }

    private void scan(CompletableFuture<List<String>> result, long uid) {
        // Refused while it waited behind a stuck read: its caller has gone.
        if (result.isDone()) return;
        try {
            result.complete(HarnessSandbox.sessionCookieNames(proc, uid,
                    what -> reading.set(new Reading(what, System.nanoTime()))));
        } catch (RuntimeException e) {
            result.completeExceptionally(e);
        } finally {
            reading.set(null);
            // Where an Error ended the scan, its caller is refused rather than left waiting.
            result.completeExceptionally(new HarnessSandbox.SandboxUnavailableException(
                    "the fence's scan of the running processes ended without an answer"));
        }
    }

    /**
     * Refuses {@code result} where the step in progress has waited the limit, in whichever scan: the scan behind it would
     * read the same process. Otherwise looks again when that step would reach the limit.
     */
    private void refuseOrWatch(CompletableFuture<List<String>> result) {
        if (result.isDone()) return;
        var now = System.nanoTime();
        var current = reading.get();
        if (current != null && now - current.since() >= limitNanos) {
            result.completeExceptionally(new HarnessSandbox.FenceHeldUpException(("the fence's read of %s has not"
                    + " finished in %s, and it starts nothing until it knows which display cookies the running processes"
                    + " name").formatted(current.what(), limitText)));
            return;
        }
        var wait = current == null ? limitNanos : current.since() + limitNanos - now;
        var watch = LIMITS.schedule(() -> refuseOrWatch(result), wait, TimeUnit.NANOSECONDS);
        result.whenComplete((_, _) -> watch.cancel(false));
    }

    private static ScheduledThreadPoolExecutor limits() {
        var limits = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false)
                .name("fence-cookie-scan-limit").factory());
        limits.setRemoveOnCancelPolicy(true);
        limits.setKeepAliveTime(READER_IDLE_SECONDS, TimeUnit.SECONDS);
        limits.allowCoreThreadTimeOut(true);
        return limits;
    }
}
