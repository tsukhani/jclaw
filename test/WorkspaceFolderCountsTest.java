import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.WorkspaceFiles.Subtree;
import services.WorkspaceFolderCounts;
import utils.AppClock;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The counts behind a counted workspace listing: a folder's last count is served at once, one a minute
 * old is recounted behind the read, one walk at a time, and a change JClaw makes drops the counts it
 * touches. The walk here is a stub, so each test sees exactly which folders were walked and when.
 */
class WorkspaceFolderCountsTest extends UnitTest {

    private static final Instant T0 = Instant.parse("2026-12-23T00:00:00Z");
    private static final Duration MAX_AGE = Duration.ofSeconds(60);
    private static final Path ROOT = Path.of("/ws/main");

    /** Stub walk: answers each folder's programmed size, counting its walks; optionally holds a walk open. */
    private static final class StubWalk implements WorkspaceFolderCounts.Walk {
        final Map<Path, Long> sizes = new ConcurrentHashMap<>();
        final Map<Path, AtomicInteger> walks = new ConcurrentHashMap<>();
        final AtomicInteger running = new AtomicInteger();
        final AtomicInteger mostAtOnce = new AtomicInteger();
        volatile CountDownLatch hold = new CountDownLatch(0);
        volatile boolean fail;

        @Override
        public Subtree count(Path root, Path dir) throws IOException {
            mostAtOnce.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                walks.computeIfAbsent(dir, _ -> new AtomicInteger()).incrementAndGet();
                if (!hold.await(10, TimeUnit.SECONDS)) throw new IOException("held walk never released");
                if (fail) throw new IOException("walk failed");
                return new Subtree(sizes.getOrDefault(dir, 0L), 1_700_000_000_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            } finally {
                running.decrementAndGet();
            }
        }

        int walksOf(Path dir) {
            var n = walks.get(dir);
            return n == null ? 0 : n.get();
        }
    }

    private final StubWalk walk = new StubWalk();
    private final WorkspaceFolderCounts counts = new WorkspaceFolderCounts(walk, MAX_AGE, 100);

    @AfterEach
    void release() {
        walk.hold.countDown();
    }

    private long sizeAt(Instant at, Path dir) throws IOException {
        return AppClock.callWith(Clock.fixed(at, ZoneOffset.UTC), () -> counts.countOf(ROOT, dir)).size();
    }

    private static Path dir(String relative) {
        return ROOT.resolve(relative);
    }

    @Test
    void aFolderWithNoCountIsWalkedOnceThenServedFromItsCount() throws IOException {
        walk.sizes.put(dir("data"), 8L);

        assertEquals(8L, sizeAt(T0, dir("data")));
        walk.sizes.put(dir("data"), 99L);
        assertEquals(8L, sizeAt(T0.plusSeconds(59), dir("data")), "a count under a minute old is served as it is");

        assertEquals(1, walk.walksOf(dir("data")));
    }

    @Test
    void aCountAMinuteOldIsServedAndRecountedBehindTheRead() throws IOException {
        walk.sizes.put(dir("data"), 8L);
        sizeAt(T0, dir("data"));
        walk.sizes.put(dir("data"), 13L);

        assertEquals(8L, sizeAt(T0.plus(MAX_AGE), dir("data")), "the read does not wait for the recount");

        AwaitFixture.await().untilAsserted(() -> assertEquals(13L, sizeAt(T0.plus(MAX_AGE), dir("data"))));
        assertEquals(2, walk.walksOf(dir("data")));
    }

    @Test
    void recountsRunOneAtATimeAndAFolderAlreadyWaitingIsNotQueuedAgain() throws IOException {
        var folders = List.of(dir("a"), dir("b"), dir("c"));
        for (var folder : folders) sizeAt(T0, folder);
        walk.hold = new CountDownLatch(1);

        for (var folder : folders) sizeAt(T0.plus(MAX_AGE), folder);
        for (var folder : folders) sizeAt(T0.plus(MAX_AGE), folder);
        walk.hold.countDown();

        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(2, 2, 2),
                folders.stream().map(walk::walksOf).toList()));
        assertEquals(1, walk.mostAtOnce.get(), "one walk at a time");
    }

    @Test
    void forgetDropsTheCountsAtAboveAndBelowAPathAndKeepsTheRest() throws IOException {
        var folders = List.of(dir("a"), dir("a/b"), dir("a/b/c"), dir("ab"), dir("d"));
        for (var folder : folders) sizeAt(T0, folder);

        counts.forget(dir("a/b"));
        for (var folder : folders) sizeAt(T0.plusSeconds(1), folder);

        assertEquals(List.of(2, 2, 2, 1, 1), folders.stream().map(walk::walksOf).toList(),
                "a/b, the folder above it and the one under it are walked afresh; ab and d are not");
    }

    @Test
    void aWalkThatAChangeOverlapsKeepsNoCount() throws Exception {
        walk.sizes.put(dir("data"), 8L);
        walk.hold = new CountDownLatch(1);
        var reader = Thread.ofVirtual().start(() -> {
            try {
                sizeAt(T0, dir("data"));
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        AwaitFixture.await().untilAsserted(() -> assertEquals(1, walk.walksOf(dir("data"))));

        counts.forget(dir("data/new.txt"));
        walk.hold.countDown();
        reader.join();
        walk.sizes.put(dir("data"), 11L);

        assertEquals(11L, sizeAt(T0.plusSeconds(1), dir("data")), "the walk the change overlapped stored nothing");
        assertEquals(2, walk.walksOf(dir("data")));
    }

    @Test
    void aFailedRecountKeepsTheLastCountAndTheNextDueReadTriesAgain() throws IOException {
        walk.sizes.put(dir("data"), 8L);
        sizeAt(T0, dir("data"));
        walk.fail = true;

        assertEquals(8L, sizeAt(T0.plus(MAX_AGE), dir("data")));
        AwaitFixture.await().untilAsserted(() -> assertEquals(2, walk.walksOf(dir("data"))));
        assertEquals(8L, sizeAt(T0.plus(MAX_AGE), dir("data")), "the failed recount left the last count");

        // Size first: a recount seeing the recovery with the old size would stamp it at this time, never due again.
        walk.sizes.put(dir("data"), 13L);
        walk.fail = false;
        AwaitFixture.await().untilAsserted(() -> assertEquals(13L, sizeAt(T0.plus(MAX_AGE), dir("data"))));
    }

    @Test
    void aFailedFirstWalkFailsTheReadAndKeepsNoCount() {
        walk.fail = true;

        assertThrows(IOException.class, () -> sizeAt(T0, dir("data")));
        walk.fail = false;
        walk.sizes.put(dir("data"), 8L);

        assertDoesNotThrow(() -> assertEquals(8L, sizeAt(T0, dir("data"))));
        assertEquals(2, walk.walksOf(dir("data")));
    }
}
