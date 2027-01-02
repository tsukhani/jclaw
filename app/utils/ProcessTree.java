package utils;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Stops a program with everything it started (JF-1769). Each process is paused before its children are listed: one it
 * starts between a listing and the kill is on no list, and once its parent is gone nothing leads to it any more.
 */
public final class ProcessTree {

    private static final Duration POLL = Duration.ofMillis(2);

    /** Docker's command line, its plugins such as {@code docker-compose}, and Podman, which some systems install as Docker. */
    private static final Pattern CONTAINER_CLIENT = Pattern.compile("(?:.*/)?(?:docker(?:-[^/]+)?|podman)");
    /** A container took 0.1 to 0.5 s to end once its client was asked (JF-1804). */
    private static final Duration CONTAINER_GRACE = Duration.ofSeconds(2);
    /** Docker drops a request that comes between a container's creation and its start; on a third, its client ends alone. */
    private static final Duration ASKED_AGAIN_AFTER = Duration.ofMillis(300);

    /** The stops under way, by what each was given: a second one of the same would ask its clients a third time. */
    private static final Map<List<ProcessHandle>, CompletableFuture<Void>> STOPS = new ConcurrentHashMap<>();

    private ProcessTree() {}

    /** Kills {@code root} and all it started, at once. */
    public static void kill(ProcessHandle root) {
        // Through the handles, here and below: Process.destroy also closes the program's input, which waits for a write
        // still under way, and that write ends only once every process holding the pipe is gone (JF-1612, JF-1625).
        paused(root, ProcessPause::pause).forEach(ProcessHandle::destroyForcibly);
    }

    /**
     * {@link #kill}, but with the containers that {@code root} and all it started run through a client: Docker's service
     * runs those, so they outlive a killed client, and one asked to end has the service end them (JF-1804). Returns at
     * once. All but the clients stay paused until the clients have ended: a program let go could start the container
     * again, or end with something it started on no list, and a client nobody reads any more can end before it has told
     * the service.
     *
     * @return completes once all are gone, which they are on return when none is a client; the stop of {@code root} under
     *         way, if there is one
     */
    public static CompletableFuture<Void> stop(ProcessHandle root) {
        return stopOnce(List.of(root), () -> paused(root, ProcessPause::pause));
    }

    /** The clients of containers among {@code root} and all it started; none once {@code root} has ended. */
    public static List<ProcessHandle> containerClients(ProcessHandle root) {
        if (!root.isAlive()) return List.of();
        return withDescendants(root).filter(ProcessTree::isContainerClient).toList();
    }

    /** Has the containers of those of {@code clients} still running ended, and returns as {@link #stop} does. */
    public static CompletableFuture<Void> endContainers(List<ProcessHandle> clients) {
        return stopOnce(clients, () -> clients.stream().filter(ProcessTree::isContainerClient).toList());
    }

    /** Returns once every {@link #stop} under way is done: what one has paused would stay so if JClaw exited before. */
    public static void awaitStops() {
        CompletableFuture.allOf(STOPS.values().toArray(CompletableFuture[]::new)).join();
    }

    private static CompletableFuture<Void> stopOnce(List<ProcessHandle> given, Supplier<List<ProcessHandle>> processes) {
        var stop = new CompletableFuture<Void>();
        var underWay = STOPS.putIfAbsent(given, stop);
        if (underWay != null) return underWay;
        stop.whenComplete((_, _) -> STOPS.remove(given));
        try {
            var tree = processes.get();
            var clients = tree.stream().filter(ProcessTree::isContainerClient).toList();
            if (clients.isEmpty()) {
                tree.forEach(ProcessHandle::destroyForcibly);
                stop.complete(null);
            } else {
                endContainers(clients, tree, stop);
            }
        } catch (RuntimeException e) {
            stop.completeExceptionally(e);
            throw e;
        }
        return stop;
    }

    private static void endContainers(List<ProcessHandle> clients, List<ProcessHandle> tree, CompletableFuture<Void> stop) {
        clients.forEach(ProcessHandle::destroy);
        // With what they started: a client reaches a Docker on another host through an ssh of its own.
        ProcessPause.resume(clients.stream().flatMap(ProcessTree::withDescendants).toList());
        Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name("container-stop").start(() -> {
            try {
                BooleanSupplier running = () -> clients.stream().anyMatch(ProcessTree::isContainerClient);
                waitWhile(running, ASKED_AGAIN_AFTER);
                clients.forEach(ProcessHandle::destroy);
                waitWhile(running, CONTAINER_GRACE.minus(ASKED_AGAIN_AFTER));
                tree.forEach(ProcessTree::kill);
            } finally {
                stop.complete(null);
            }
        });
    }

    /** False once it has ended: Linux lists it until its paused parent goes on, but without its command. */
    private static boolean isContainerClient(ProcessHandle process) {
        return process.info().command().filter(c -> CONTAINER_CLIENT.matcher(c).matches()).isPresent();
    }

    private static Stream<ProcessHandle> withDescendants(ProcessHandle root) {
        return Stream.concat(Stream.of(root), ProcessTable.descendants(root).stream());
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
        waitWhile(() -> tree.stream().anyMatch(ProcessHandle::isAlive), grace);
        tree.forEach(ProcessTree::kill);
    }

    /** Looks at the processes rather than await their {@code onExit}, which is 0.3 s late for one the JVM did not start. */
    private static void waitWhile(BooleanSupplier running, Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        try {
            while (running.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(POLL);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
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
