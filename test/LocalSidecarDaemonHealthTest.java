import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.UnitTest;
import services.LocalSidecarDaemon;
import services.UvProbe;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** JCLAW-637: the /health identity-parsing path. JCLAW-830: the single-flight /
 *  safe-publication concurrency contract of the daemon lifecycle. JCLAW-989: the
 *  startup-failure message that distinguishes a squatted port from a broken child. */
class LocalSidecarDaemonHealthTest extends UnitTest {

    /** A side-effect-free config: none of the spawn/health paths that would touch
     *  Play or a real process are exercised — only {@code singleFlight}/{@code stop}/
     *  {@code hasProcess}, which are pure lock + field bookkeeping. */
    private static LocalSidecarDaemon.Config testConfig() {
        return new LocalSidecarDaemon.Config(
                "sidecar/none", "data/none", "test.sidecar.jclaw830", 9999, 5,
                "test", "test-sidecar", "test sidecar", "test feature", "hint", RuntimeException::new);
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Holds the single-flight lock until every worker other than this one that has not yet had its turn waits for it,
     * so the workers overlap as far as they can. A timeout lands in {@code failed}: on a worker thread it would be lost.
     */
    private static void holdUntilTheRestWait(List<Thread> workers, Set<Thread> ran, AtomicReference<Throwable> failed) {
        var self = Thread.currentThread();
        try {
            AwaitFixture.await().pollInterval(Duration.ofMillis(1)).atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertEquals(List.of(), workers.stream()
                            .filter(t -> t != self && !ran.contains(t) && !waitingForALock(t))
                            .map(Thread::getName).toList(), "workers not yet waiting for the single-flight lock"));
        } catch (Throwable t) {
            failed.compareAndSet(null, t);
        }
    }

    /** Whether {@code thread} is parked on a {@link ReentrantLock}, as one waiting for single-flight's lock is. */
    private static boolean waitingForALock(Thread thread) {
        var blocker = LockSupport.getBlocker(thread);
        return blocker != null && blocker.getClass().getEnclosingClass() == ReentrantLock.class;
    }

    @Test
    void aSidecarIsNotSpawnedWithoutUvAndTheReasonNamesIt() throws Exception {
        int free;
        try (var socket = new ServerSocket(0)) {
            free = socket.getLocalPort();
        }
        var daemon = new LocalSidecarDaemon(new LocalSidecarDaemon.Config("sidecar/none", "data/none",
                "test.sidecar.withoutuv", free, 5, "test", "test-sidecar", "test sidecar", "test feature", "hint",
                IllegalStateException::new));
        UvProbe.setForTest(new UvProbe.ProbeResult(false, "not found"));
        try {
            var refused = assertThrows(IllegalStateException.class,
                    () -> daemon.ensureRunning(null, () -> fail("spawned without uv")));

            assertEquals("the test sidecar requires 'uv' on PATH: not found", refused.getMessage());
        } finally {
            UvProbe.setForTest(null);
        }
    }

    @Test
    void healthModel_parsesTheServedModel() {
        assertEquals("pyannote/speaker-diarization-community-1",
                LocalSidecarDaemon.healthModel(
                        "{\"status\":\"ok\",\"device\":\"mps\","
                        + "\"model\":\"pyannote/speaker-diarization-community-1\",\"loaded\":true}"));
    }

    @Test
    void healthModel_toleratesMissingFieldAndGarbage() {
        assertNull(LocalSidecarDaemon.healthModel("{\"status\":\"ok\"}"),
                "older sidecars without the field must not be treated as mismatched");
        assertNull(LocalSidecarDaemon.healthModel("not json"),
                "garbage must parse to null, never throw");
    }

    /** JCLAW-830: two concurrent starters must produce exactly one spawn — the
     *  loser waits on the single-flight lock, then its own health re-check
     *  short-circuits it to a no-op (a double-spawn would poison the cooldown). */
    @Test
    void singleFlight_runsExactlyOneSpawnUnderConcurrentStarters() throws Exception {
        var daemon = new LocalSidecarDaemon(testConfig());
        var healthy = new AtomicBoolean(false);
        var spawns = new AtomicInteger(0);
        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        var starters = new ArrayList<Thread>();
        var holdFailed = new AtomicReference<Throwable>();

        Runnable starter = () -> {
            ready.countDown();
            awaitUninterruptibly(go);
            daemon.singleFlight(() -> {
                if (healthy.get()) return null;       // re-check: in-flight spawn already succeeded
                spawns.incrementAndGet();             // the single real spawn
                holdUntilTheRestWait(starters, Set.of(), holdFailed);
                healthy.set(true);
                return null;
            });
        };

        var t1 = Thread.ofPlatform().unstarted(starter);
        var t2 = Thread.ofPlatform().unstarted(starter);
        starters.addAll(List.of(t1, t2));
        t1.start();
        t2.start();
        assertTrue(ready.await(2, TimeUnit.SECONDS), "both starters reached the barrier");
        go.countDown();
        t1.join();
        t2.join();

        assertNull(holdFailed.get(), "the second starter waited for the lock while the first spawned");
        assertEquals(1, spawns.get(),
                "single-flight: the second concurrent starter must wait then no-op, not double-spawn");
    }

    /** JCLAW-830: the single-flight lock serializes spawn bodies — no two run at once. */
    @Test
    void singleFlight_actionsNeverOverlap() throws Exception {
        var daemon = new LocalSidecarDaemon(testConfig());
        var inside = new AtomicInteger(0);
        var maxConcurrent = new AtomicInteger(0);
        int n = 8;
        var ready = new CountDownLatch(n);
        var go = new CountDownLatch(1);
        var threads = new ArrayList<Thread>();
        Set<Thread> ran = ConcurrentHashMap.newKeySet();
        var holdFailed = new AtomicReference<Throwable>();

        for (int i = 0; i < n; i++) {
            threads.add(Thread.ofPlatform().unstarted(() -> {
                ready.countDown();
                awaitUninterruptibly(go);
                daemon.singleFlight(() -> {
                    int c = inside.incrementAndGet();
                    maxConcurrent.accumulateAndGet(c, Math::max);
                    holdUntilTheRestWait(threads, ran, holdFailed);
                    ran.add(Thread.currentThread());
                    inside.decrementAndGet();
                    return null;
                });
            }));
        }
        threads.forEach(Thread::start);
        assertTrue(ready.await(2, TimeUnit.SECONDS), "all workers reached the barrier");
        go.countDown();
        for (var t : threads) t.join();

        assertNull(holdFailed.get(), "each worker waited for the lock while another held it");
        assertEquals(1, maxConcurrent.get(),
                "single-flight must serialize: never two spawn bodies at once");
    }

    /** JCLAW-830: the core fix — {@code stop()} must not block behind an in-flight
     *  spawn holding the single-flight lock (it uses a separate short lock). */
    @Test
    void stop_doesNotStallBehindInFlightSpawn() throws Exception {
        var daemon = new LocalSidecarDaemon(testConfig());
        var inSpawn = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        var spawner = Thread.ofPlatform().start(() -> daemon.singleFlight(() -> {
            inSpawn.countDown();
            awaitUninterruptibly(release); // hold the single-flight lock (simulate a long health-await)
            return null;
        }));
        assertTrue(inSpawn.await(2, TimeUnit.SECONDS), "spawn entered the single-flight section");

        var stopper = Thread.ofPlatform().start(daemon::stop);
        stopper.join(1000); // stop() must return promptly, NOT wait for the spawner
        boolean stopReturned = !stopper.isAlive();

        release.countDown();
        spawner.join();
        stopper.join();

        assertTrue(stopReturned,
                "stop() must not stall behind an in-flight spawn holding the single-flight lock");
    }

    /** As {@link #testConfig()} but on a caller-chosen port, so the JCLAW-989 message
     *  tests can hold that port for the duration of the assertion. */
    private static LocalSidecarDaemon.Config configOnPort(int port) {
        return new LocalSidecarDaemon.Config(
                "sidecar/none", "data/none", "test.sidecar.jclaw989", port, 5,
                "test", "test-sidecar", "test sidecar", "test feature", "hint", RuntimeException::new);
    }

    private static ServerSocket boundLoopbackSocket() throws Exception {
        var s = new ServerSocket();
        s.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1);
        return s;
    }

    /** JCLAW-989: the probe the startup message depends on — it must not read as
     *  always-occupied, or every failure would blame a squatter. */
    @Test
    void portOccupied_distinguishesALiveListenerFromAFreePort() throws Exception {
        int port;
        try (var held = boundLoopbackSocket()) {
            port = held.getLocalPort();
            assertTrue(LocalSidecarDaemon.portOccupied(port), "a live listener must read as occupied");
        }
        assertFalse(LocalSidecarDaemon.portOccupied(port), "the port must read as free once released");
    }

    /** JCLAW-989: a child that died of EADDRINUSE must name the squatter. "check the logs"
     *  is unactionable there — the logs belong to the squatter's long-dead JVM. */
    @Test
    void startupExitMessage_namesTheHeldPortWhenSomethingElseHasIt() throws Exception {
        try (var held = boundLoopbackSocket()) {
            var msg = new LocalSidecarDaemon(configOnPort(held.getLocalPort())).startupExitMessage(1);
            assertTrue(msg.contains("already held"), msg);
            assertTrue(msg.contains(String.valueOf(held.getLocalPort())), msg);
        }
    }

    /** JCLAW-989: a child that died of its own startup error keeps the original message —
     *  the port is free, so there is no squatter to blame. */
    @Test
    void startupExitMessage_fallsBackToTheLogHintWhenThePortIsFree() throws Exception {
        int port;
        try (var s = boundLoopbackSocket()) {
            port = s.getLocalPort();
        }
        var msg = new LocalSidecarDaemon(configOnPort(port)).startupExitMessage(2);
        assertTrue(msg.endsWith("check the logs"), msg);
        assertFalse(msg.contains("already held"), msg);
    }

    // ---- JCLAW-990: reaping an ownerless sidecar that squats the configured port ----

    /** The absolute cache dir {@link #configOnPort} resolves to — the argv token that pins a
     *  match to this application and domain. */
    private static String testCacheDir() {
        return new File(Play.applicationPath, "data/none").getAbsolutePath();
    }

    private static String[] listenerArgv(int port, String cacheDir) {
        return new String[] {"serve.py", "--host", "127.0.0.1", "--port", String.valueOf(port),
                "--model", "asr", "--cache-dir", cacheDir, "--idle-timeout-min", "15"};
    }

    /** JCLAW-990: both real process shapes must match — the {@code uv run} launcher and the
     *  python listener it forks (argv observed on macOS 25.5 / JDK 25). */
    @Test
    void argvIdentifiesSidecar_matchesBothTheLauncherAndTheListener() {
        assertTrue(LocalSidecarDaemon.argvIdentifiesSidecar(
                listenerArgv(9529, "/app/data/asr-models"), 9529, "/app/data/asr-models"),
                "the forked python listener must match");
        assertTrue(LocalSidecarDaemon.argvIdentifiesSidecar(
                new String[] {"run", "serve.py", "--host", "127.0.0.1", "--port", "9529",
                        "--model", "asr", "--cache-dir", "/app/data/asr-models"},
                9529, "/app/data/asr-models"),
                "the uv launcher must match");
    }

    /** JCLAW-990: the safety-critical negative. Sidecar ports are fixed config that every
     *  clone shares, so a sibling clone can legitimately hold the same port — the cache
     *  directory is the only thing distinguishing it, and it must be decisive. */
    @Test
    void argvIdentifiesSidecar_refusesASiblingCloneOnTheSamePort() {
        assertFalse(LocalSidecarDaemon.argvIdentifiesSidecar(
                listenerArgv(9529, "/other-clone/data/asr-models"), 9529, "/app/data/asr-models"),
                "same port, different clone — must never match");
    }

    @Test
    void argvIdentifiesSidecar_refusesAnotherPortAndNonSidecarProcesses() {
        assertFalse(LocalSidecarDaemon.argvIdentifiesSidecar(
                listenerArgv(9530, "/app/data/asr-models"), 9529, "/app/data/asr-models"),
                "a sidecar on a different port is not ours to kill");
        assertFalse(LocalSidecarDaemon.argvIdentifiesSidecar(
                new String[] {"--port", "9529", "--cache-dir", "/app/data/asr-models"},
                9529, "/app/data/asr-models"),
                "without serve.py it is not a sidecar at all");
    }

    /** JCLAW-990: a process with a live parent belongs to that JVM — possibly a sibling
     *  worktree's — so it must never be reapable. */
    @Test
    void hasNoLiveOwner_isFalseForAProcessThisJvmOwns() throws Exception {
        var child = new ProcessBuilder("/bin/sh", "-c", "sleep 30; exit 0").start();
        try {
            assertFalse(LocalSidecarDaemon.hasNoLiveOwner(child.toHandle()),
                    "a child of the running JVM has a live owner and is never reapable");
        } finally {
            child.destroyForcibly();
        }
    }

    /** A listener that accepts then closes without replying — the JCLAW-989 wedge shape, so
     *  {@code isHealthy()} fails fast instead of burning the full read timeout. */
    private static ServerSocket wedgedListener() throws Exception {
        var socket = new ServerSocket();
        socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 4);
        Thread.ofVirtual().start(() -> {
            while (!socket.isClosed()) {
                try {
                    socket.accept().close();
                } catch (IOException _) {
                    return;
                }
            }
        });
        return socket;
    }

    /** Spawn a genuinely ownerless process carrying a sidecar's argv. The inner shell is
     *  backgrounded and the outer exits, so init adopts it; the command is compound because a
     *  shell given a single simple command exec's it and loses the argv that identifies it. */
    private static ProcessHandle spawnOwnerlessSidecar(int port, String cacheDir) throws Exception {
        new ProcessBuilder("/bin/sh", "-c",
                "/bin/sh -c 'sleep 60; exit 0' serve.py --port %d --cache-dir %s &"
                        .formatted(port, cacheDir)).start().waitFor();
        var found = new AtomicReference<ProcessHandle>();
        AwaitFixture.await().atMost(Duration.ofSeconds(6)).untilAsserted(() -> {
            // Require the child too: the shell forks it a moment after exec, and it stands in
            // for the python listener that actually holds the socket.
            found.set(matching(port, cacheDir)
                    .filter(h -> h.descendants().findAny().isPresent())
                    .findFirst().orElse(null));
            assertNotNull(found.get(), "ownerless sidecar fixture never appeared");
        });
        return found.get();
    }

    /** A kill is asynchronous; wait for it rather than racing it. */
    private static void awaitDead(ProcessHandle h, String message) {
        AwaitFixture.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertFalse(h.isAlive(), message));
    }

    private static Stream<ProcessHandle> matching(int port, String cacheDir) {
        return ProcessHandle.allProcesses().filter(h -> h.info().arguments()
                .map(args -> LocalSidecarDaemon.argvIdentifiesSidecar(args, port, cacheDir))
                .orElse(false));
    }

    /** JCLAW-990 AC1: an ownerless sidecar squatting the port is reaped, along with the
     *  descendant that actually holds the socket. */
    @Test
    void reapOrphanedSquatter_killsAnOwnerlessSidecarAndItsDescendants() throws Exception {
        var squatted = wedgedListener();
        int port = squatted.getLocalPort();
        var cacheDir = testCacheDir();
        ProcessHandle orphan = null;
        try {
            orphan = spawnOwnerlessSidecar(port, cacheDir);
            var descendants = orphan.descendants().toList();
            assertFalse(descendants.isEmpty(), "fixture must have a child standing in for the listener");

            assertTrue(new LocalSidecarDaemon(configOnPort(port)).reapOrphanedSquatter(),
                    "an ownerless, unresponsive sidecar on our port must be reaped");

            awaitDead(orphan, "the ownerless sidecar must be dead");
            for (var d : descendants) {
                awaitDead(d, "descendants hold the socket and must die too: pid " + d.pid());
            }
        } finally {
            if (orphan != null) orphan.destroyForcibly();
            matching(port, cacheDir).forEach(ProcessHandle::destroyForcibly);
            squatted.close();
        }
    }

    /** JCLAW-990 AC2/AC3: a port that answers /health is an adopted (JCLAW-637) or busy sidecar.
     *  Even with a matching ownerless process present, nothing may be killed. */
    @Test
    void reapOrphanedSquatter_neverTouchesAPortThatAnswersHealth() throws Exception {
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/health", exchange -> {
            var body = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        var cacheDir = testCacheDir();
        ProcessHandle orphan = null;
        try {
            orphan = spawnOwnerlessSidecar(port, cacheDir);

            assertFalse(new LocalSidecarDaemon(configOnPort(port)).reapOrphanedSquatter(),
                    "a port answering /health must never be reaped");
            assertTrue(orphan.isAlive(),
                    "the health gate, not the absence of a match, is what protects it");
        } finally {
            if (orphan != null) orphan.destroyForcibly();
            matching(port, cacheDir).forEach(ProcessHandle::destroyForcibly);
            server.stop(0);
        }
    }

    /** JCLAW-990: a free port means there is nothing to recover from — no process scan, no kill. */
    @Test
    void reapOrphanedSquatter_isANoopWhenThePortIsFree() throws Exception {
        int port;
        try (var s = boundLoopbackSocket()) {
            port = s.getLocalPort();
        }
        assertFalse(new LocalSidecarDaemon(configOnPort(port)).reapOrphanedSquatter(),
                "nothing is squatting a free port");
    }

    @Test
    void awaitHealthyForAModelWaitsPastAnotherModelsAnswerWithoutEvictingIt() throws Exception {
        assertEquals(List.of("/health old", "/health new"), requestsWhileAwaiting("new"));
    }

    @Test
    void awaitHealthyWithoutAModelTakesTheFirstAnswer() throws Exception {
        assertEquals(List.of("/health old"), requestsWhileAwaiting(null));
    }

    /** The shortest gap, since a busy machine can stretch any of them. */
    @Test
    void awaitHealthyAsksAStartingSidecarAgainInWellUnderASecond() throws Exception {
        var asked = new CopyOnWriteArrayList<Long>();
        awaitingHealth(null, exchange -> {
            asked.add(System.nanoTime());
            exchange.sendResponseHeaders(asked.size() < 5 ? 503 : 200, -1);
            exchange.close();
        });

        assertEquals(5, asked.size(), "asked until it answered, and no more");
        var shortestMs = IntStream.range(1, 5).mapToLong(i -> (asked.get(i) - asked.get(i - 1)) / 1_000_000).min().orElseThrow();
        assertTrue(shortestMs < 500, "asked again after " + shortestMs + " ms at the soonest");
    }

    /** What reaches a port whose sidecar reports "old" once and then "new", from when a start begins to wait for {@code expected}. */
    private static List<String> requestsWhileAwaiting(String expected) throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        awaitingHealth(expected, exchange -> {
            var model = requests.isEmpty() ? "old" : "new";
            requests.add(exchange.getRequestURI().getPath() + " " + model);
            answerServing(exchange, model);
        });
        return List.copyOf(requests);
    }

    private static void answerServing(HttpExchange exchange, String model) throws IOException {
        var body = "{\"status\":\"ok\",\"model\":\"%s\"}".formatted(model).getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, body.length);
        try (var out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    /** A start that waits for {@code expected}, with {@code sidecar} answering its port from when the wait begins. */
    private static void awaitingHealth(String expected, HttpHandler sidecar) throws Exception {
        var awaiting = new AtomicBoolean(false);
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            if (awaiting.get()) sidecar.handle(exchange);
            else answerServing(exchange, "new");
        });
        server.start();
        var daemon = new LocalSidecarDaemon(new LocalSidecarDaemon.Config(
                "sidecar/video", "data/none", "test.sidecar.jf1134", server.getAddress().getPort(), 30,
                "test", "test-sidecar", "test sidecar", "test feature", "hint", RuntimeException::new));
        try {
            LocalSidecarDaemon.callWithLaunchCommandForTest(List.of("/bin/sh", "-c", "sleep 30"),
                    () -> daemon.singleFlight(() -> {
                        daemon.spawn("new", null);
                        awaiting.set(true);
                        daemon.awaitHealthy(expected);
                        return null;
                    }));
        } finally {
            daemon.stop();
            server.stop(0);
        }
    }

    /** JCLAW-830: stop() on a daemon that never spawned is a safe, idempotent no-op. */
    @Test
    void stop_onIdleDaemonIsSafeNoop() {
        var daemon = new LocalSidecarDaemon(testConfig());
        daemon.stop();
        daemon.stop();
        assertFalse(daemon.hasProcess(), "no process handle after stop on an idle daemon");
    }
}
