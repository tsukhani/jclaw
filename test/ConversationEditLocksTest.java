import models.Agent;
import models.Conversation;
import models.ConversationLink;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConversationLinks;
import services.ConversationService;
import services.ConversationTags;
import services.Tx;

import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * Two edits of one conversation in flight, as an agent's parallel tool calls or a tool call beside the operator's page
 * make them (JF-1028, JF-1029, JF-1030): the row lock makes the second wait for the first to commit and read what it
 * wrote, so neither passes the tag cap the other filled nor stores a link the other is storing.
 */
class ConversationEditLocksTest extends UnitTest {

    private final ExecutorService pool = Executors.newFixedThreadPool(2);

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        pool.shutdown();
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS));
    }

    @Test
    void aTagAddedWhileAnotherFillsTheCapIsRefused() throws Exception {
        var nineteen = IntStream.range(0, ConversationTags.MAX_PER_CONVERSATION - 1).mapToObj(i -> "t" + (char) ('a' + i))
                .toList();
        long id = Tx.run(() -> {
            var c = conversation("locks-tags");
            ConversationTags.add(c, nineteen);
            return c.id;
        });
        var holding = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = pool.submit(() -> Tx.run(() -> {
            var stored = ConversationTags.add(Conversation.findById(id), List.of("first"));
            holding.countDown();
            hold(release);
            return stored.size();
        }));
        holding.await();

        var secondThread = new AtomicReference<Thread>();
        var second = pool.submit(() -> {
            secondThread.set(Thread.currentThread());
            return Tx.run(() -> ConversationTags.add(Conversation.findById(id), List.of("second")));
        });
        releaseOnceWaiting(secondThread, second, release);

        assertEquals(20, first.get());
        var refused = assertThrows(ExecutionException.class, second::get);
        assertEquals("A conversation holds at most 20 tags; this would give it 21.",
                ((ConversationTags.TagRuleException) refused.getCause()).rule());
        var expected = new TreeSet<>(nineteen);
        expected.add("first");
        assertEquals(List.copyOf(expected), Tx.run(() -> ConversationTags.of(id)));
    }

    @Test
    void twoLinksOfOnePairInFlightStoreOneRow() throws Exception {
        long[] ids = Tx.run(() -> new long[]{conversation("locks-a").id, conversation("locks-b").id});
        var holding = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = pool.submit(() -> Tx.run(() -> {
            ConversationLinks.link(Conversation.findById(ids[0]), Conversation.findById(ids[1]));
            holding.countDown();
            hold(release);
        }));
        holding.await();

        var secondThread = new AtomicReference<Thread>();
        var second = pool.submit(() -> {
            secondThread.set(Thread.currentThread());
            Tx.run(() -> ConversationLinks.link(Conversation.findById(ids[1]), Conversation.findById(ids[0])));
        });
        releaseOnceWaiting(secondThread, second, release);

        first.get();
        second.get();
        assertEquals(1L, (long) Tx.run(() -> ConversationLink.count()));
    }

    private static Conversation conversation(String prefix) {
        var agent = new Agent();
        agent.name = prefix + "-" + System.nanoTime();
        agent.modelProvider = "test-provider";
        agent.modelId = "test-model";
        agent.enabled = true;
        agent.save();
        return ConversationService.create(agent, "web", "peer-" + System.nanoTime());
    }

    /** Keeps the first edit's transaction open until {@code release}. */
    private static void hold(CountDownLatch release) {
        try {
            if (!release.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("never released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Lets the first edit commit once the second waits on its row lock inside H2, so the second reads what the first wrote. */
    private static void releaseOnceWaiting(AtomicReference<Thread> second, Future<?> secondEdit, CountDownLatch release) {
        try {
            AwaitFixture.await()
                    .failFast("the second edit finished without waiting on the first's lock", secondEdit::isDone)
                    .untilAsserted(() -> assertTrue(second.get() != null && waitingInsideH2(second.get()),
                            "the second edit never waited on the first's lock"));
        } finally {
            release.countDown();
        }
    }

    private static boolean waitingInsideH2(Thread t) {
        var state = t.getState();
        return (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING)
                && Arrays.stream(t.getStackTrace()).anyMatch(f -> f.getClassName().startsWith("org.h2."));
    }
}
