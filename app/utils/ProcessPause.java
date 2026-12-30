package utils;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** Pauses processes for {@link ProcessTree}, through the system calls Java has no method for; does nothing on Windows. */
final class ProcessPause {

    private static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    private static final boolean MAC = OS.startsWith("mac");
    private static final int SIGSTOP = MAC ? 17 : 19;
    private static final int SIGCONT = MAC ? 19 : 18;
    private static final @Nullable MethodHandle KILL = MAC || OS.startsWith("linux")
            ? find("kill", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)) : null;

    /** macOS's {@code proc_pidinfo(pid, flavor, arg, buffer, size)}, null elsewhere. */
    private static final @Nullable MethodHandle PID_INFO = MAC
            ? find("proc_pidinfo", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)) : null;
    private static final int LIST_THREADS = 6;
    private static final int THREAD_INFO = 5;
    private static final int MAX_THREADS = 1024;
    private static final int THREAD_INFO_BYTES = 112;
    private static final int RUN_STATE_OFFSET = 24;
    private static final int RUNNING = 1;
    private static final int UNINTERRUPTIBLE = 4;

    private static final Duration POLL = Duration.ofNanos(200_000);
    private static final Duration HALT_LIMIT = Duration.ofMillis(500);
    private static final Duration FORK_LIMIT = Duration.ofMillis(50);
    private static final long SIGTERM_BIT = 1L << 14;

    private ProcessPause() {}

    /**
     * Returns once {@code processes} have halted, or after {@link #HALT_LIMIT}. SIGSTOP alone is not enough: macOS lets a
     * thread that is starting a process in the kernel finish that first, up to 24 ms later on a busy machine.
     */
    static void pause(List<ProcessHandle> processes) {
        processes.forEach(p -> signal(p, SIGSTOP));
        awaitHalt(processes);
    }

    /**
     * Pauses {@code processes} where a SIGTERM reaches each as soon as it goes on. Linux's C libraries block every signal
     * while they fork, so a process paused there would start one more before it ended.
     */
    static void pauseOutsideFork(List<ProcessHandle> processes) {
        pause(processes);
        if (MAC || KILL == null) return;
        // Bounded, since a program may block SIGTERM for good.
        long deadline = System.nanoTime() + FORK_LIMIT.toNanos();
        for (var forking = blockingSigterm(processes); !forking.isEmpty() && System.nanoTime() < deadline;
                forking = blockingSigterm(processes)) {
            resume(forking);
            // Paused again at once, it would never get to run out of the fork.
            rest();
            pause(forking);
        }
    }

    static void resume(List<ProcessHandle> processes) {
        processes.forEach(p -> signal(p, SIGCONT));
    }

    private static void signal(ProcessHandle process, int signal) {
        if (KILL == null || !process.isAlive()) return;
        try {
            // A refusal, as for another user's process, leaves it running: the kill that follows is refused too.
            var _ = (int) KILL.invokeExact((int) process.pid(), signal);
        } catch (Throwable e) {
            throw new IllegalStateException("kill(2) could not be called", e);
        }
    }

    private static void awaitHalt(List<ProcessHandle> processes) {
        if (KILL == null) return;
        long deadline = System.nanoTime() + HALT_LIMIT.toNanos();
        while (processes.stream().anyMatch(ProcessPause::runs) && System.nanoTime() < deadline) rest();
    }

    private static void rest() {
        try {
            Thread.sleep(POLL);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean runs(ProcessHandle process) {
        // T is stopped, Z and X have ended, and a process with no status has gone.
        return PID_INFO != null ? runsAThread(PID_INFO, (int) process.pid())
                : statusOf(process, "State:").filter(s -> !"TZX".contains(s.substring(0, 1))).isPresent();
    }

    private static List<ProcessHandle> blockingSigterm(List<ProcessHandle> processes) {
        return processes.stream()
                .filter(p -> statusOf(p, "SigBlk:").filter(m -> (Long.parseUnsignedLong(m, 16) & SIGTERM_BIT) != 0).isPresent())
                .toList();
    }

    /** A field of Linux's {@code /proc/<pid>/status}; empty once the process has gone. */
    private static Optional<String> statusOf(ProcessHandle process, String field) {
        try (var lines = Files.lines(Path.of("/proc", String.valueOf(process.pid()), "status"), StandardCharsets.ISO_8859_1)) {
            return lines.filter(l -> l.startsWith(field)).findFirst().map(l -> l.substring(field.length()).strip());
        } catch (IOException | UncheckedIOException _) {
            return Optional.empty();
        }
    }

    private static boolean runsAThread(MethodHandle pidInfo, int pid) {
        try (var arena = Arena.ofConfined()) {
            var threads = arena.allocate(ValueLayout.JAVA_LONG, MAX_THREADS);
            var info = arena.allocate(THREAD_INFO_BYTES, Long.BYTES);
            long listed = (int) pidInfo.invokeExact(pid, LIST_THREADS, 0L, threads, (int) threads.byteSize()) / Long.BYTES;
            for (long i = 0; i < listed; i++) {
                var read = (int) pidInfo.invokeExact(pid, THREAD_INFO, threads.getAtIndex(ValueLayout.JAVA_LONG, i), info,
                        THREAD_INFO_BYTES);
                int state = info.get(ValueLayout.JAVA_INT, RUN_STATE_OFFSET);
                if (read == THREAD_INFO_BYTES && (state == RUNNING || state == UNINTERRUPTIBLE)) return true;
            }
            return false;
        } catch (Throwable e) {
            throw new IllegalStateException("proc_pidinfo could not be called", e);
        }
    }

    private static MethodHandle find(String name, FunctionDescriptor signature) {
        var linker = Linker.nativeLinker();
        return linker.downcallHandle(linker.defaultLookup().findOrThrow(name), signature);
    }
}
