import models.Agent;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import tools.DocumentsTool;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The order {@code tools.FsLocks} takes several files' locks in, which keeps two patches of the same files from a deadlock, and
 * that each tool changing a file takes its lock.
 */
class FsLocksTest extends UnitTest {

    private static final Path A = Path.of("tmp/fs-locks/a");
    private static final Path B = Path.of("tmp/fs-locks/b");

    @Test
    void aPatchWaitingForItsFirstFileInNameOrderHoldsNoneOfTheOthers() throws Exception {
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = inThread(() -> locked("withLock", Path.class, A, () -> {
            held.countDown();
            await(release);
            return "a";
        }));
        try {
            await(held);
            var patch = new CompletableFuture<Object>();
            var patching = Thread.ofPlatform().start(() -> patch.complete(
                    locked("runUnderFileLocks", List.class, List.of(B, A, B), () -> "a and b")));
            AwaitFixture.await().until(() -> patching.getState() == Thread.State.WAITING);

            assertEquals("b", inThread(() -> locked("withLock", Path.class, B, () -> "b")).get(5, TimeUnit.SECONDS));

            release.countDown();
            assertEquals("a and b", patch.get(5, TimeUnit.SECONDS));
            assertEquals("a", holder.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
    }

    /** The draft is one file to both tools, so an append through {@code documents} waits for a change of it under way (JF-64). */
    @Test
    void theDocumentsToolsAppendWaitsForTheFilesLock() throws Exception {
        var agent = new Agent();
        agent.name = "jf64-locks";
        var draft = Files.createDirectories(AgentService.workspacePath(agent.name)).toRealPath().resolve("draft.md");
        Files.writeString(draft, "one\n");
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = inThread(() -> locked("withLock", Path.class, draft, () -> {
            held.countDown();
            await(release);
            return "held";
        }));
        try {
            await(held);
            var answer = new CompletableFuture<Object>();
            var appending = Thread.ofPlatform().start(() -> answer.complete(new DocumentsTool().execute("""
                    {"action":"appendDocument","path":"draft.md","content":"two\\n"}""", agent)));
            AwaitFixture.await().until(() -> appending.getState() == Thread.State.WAITING || answer.isDone());
            assertFalse(answer.isDone(), "the append did not wait");
            assertEquals("one\n", Files.readString(draft));

            release.countDown();
            assertEquals("Appended 4 chars to draft.md (total 8 bytes). Call renderDocument when all chunks are added.",
                    answer.get(5, TimeUnit.SECONDS));
            assertEquals("one\ntwo\n", Files.readString(draft));
            assertEquals("held", holder.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            Files.deleteIfExists(draft);
        }
    }

    private static CompletableFuture<Object> inThread(Supplier<Object> body) {
        var done = new CompletableFuture<Object>();
        Thread.ofPlatform().start(() -> done.complete(body.get()));
        return done;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object locked(String method, Class<?> type, Object target, Supplier<Object> body) {
        try {
            var m = Class.forName("tools.FsLocks").getDeclaredMethod(method, type, Supplier.class);
            m.setAccessible(true);
            return m.invoke(null, target, body);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
