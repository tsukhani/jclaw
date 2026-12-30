package utils;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Consumer;

/**
 * Stops a program with everything it started (JF-1769). Each process is paused before its children are listed: one it
 * starts between a listing and the kill is on no list, and once its parent is gone nothing leads to it any more.
 */
public final class ProcessTree {

    private static final Duration POLL = Duration.ofMillis(2);

    private ProcessTree() {}

    /** Kills {@code root} and all it started, at once. */
    public static void kill(ProcessHandle root) {
        // Through the handles, here and below: Process.destroy also closes the program's input, which waits for a write
        // still under way, and that write ends only once every process holding the pipe is gone (JF-1612, JF-1625).
        paused(root, ProcessPause::pause).forEach(ProcessHandle::destroyForcibly);
    }

    /** Asks {@code root} and all it started to end, and kills what is left of them after {@code grace}. */
    public static void terminate(ProcessHandle root, Duration grace) {
        endWithin(askToEnd(root), grace);
    }

    /** Sends SIGTERM to {@code root} and all it started, and returns them for {@link #endWithin}. */
    public static List<ProcessHandle> askToEnd(ProcessHandle root) {
        var tree = paused(root, ProcessPause::pauseOutsideFork);
        // Sent before they go on, so it reaches each ahead of anything else it would run.
        tree.forEach(ProcessHandle::destroy);
        ProcessPause.resume(tree);
        return tree;
    }

    /** Returns once every process of {@code tree} has ended, killing after {@code grace} those left and all they started. */
    public static void endWithin(List<ProcessHandle> tree, Duration grace) {
        long deadline = System.nanoTime() + grace.toNanos();
        try {
            // Looked at, not awaited through onExit, which reports a process the JVM did not start itself 0.3 s late.
            while (tree.stream().anyMatch(ProcessHandle::isAlive) && System.nanoTime() < deadline) {
                Thread.sleep(POLL);
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        tree.forEach(ProcessTree::kill);
    }

    /** {@code root} and all it started, none of them running; empty once {@code root} has ended. */
    private static List<ProcessHandle> paused(ProcessHandle root, Consumer<List<ProcessHandle>> pause) {
        var paused = new LinkedHashSet<ProcessHandle>();
        // An ended root is not asked for its children, since its pid may by now be another process's.
        var found = root.isAlive() ? List.of(root) : List.<ProcessHandle>of();
        while (!found.isEmpty()) {
            pause.accept(found);
            paused.addAll(found);
            found = ProcessTable.descendants(root).stream().filter(p -> !paused.contains(p)).toList();
        }
        return List.copyOf(paused);
    }
}
