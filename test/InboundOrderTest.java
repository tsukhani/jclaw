import channels.InboundOrder;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.EventLogger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * JF-1024: {@link InboundOrder} hands a chat's messages to its conversation in the order they arrived. A message's
 * hand-off starts only once the one before it from the same chat has been taken in, and other chats never wait.
 */
class InboundOrderTest extends UnitTest {

    private static final String WAITS = "INFO A message waits until the earlier one from its chat has reached the"
            + " conversation";

    private final InboundOrder lane = new InboundOrder(Duration.ofMinutes(1));
    private final List<String> entered = new CopyOnWriteArrayList<>();

    @Test
    void aChatsMessagesReachTheirConversationInTheOrderTheyArrived() throws Exception {
        var first = new CompletableFuture<Void>();
        var second = new CompletableFuture<Void>();
        lane.submit("telegram", "chat", "test-inbound", handOff("first", first));
        lane.submit("telegram", "chat", "test-inbound", handOff("second", second));
        lane.submit("telegram", "chat", "test-inbound", handOff("third", taken()));

        awaitEntered(List.of("first"));
        stillEntered(List.of("first"));
        first.complete(null);
        awaitEntered(List.of("first", "second"));
        stillEntered(List.of("first", "second"));
        second.complete(null);
        awaitEntered(List.of("first", "second", "third"));
    }

    @Test
    void aMessageWaitsWhileTheOneBeforeItIsStillBeingPrepared() throws Exception {
        var downloaded = new CountDownLatch(1);
        lane.submit("telegram", "chat", "test-inbound", () -> {
            entered.add("photo");
            await(downloaded);
            return taken();
        });
        lane.submit("telegram", "chat", "test-inbound", handOff("text", taken()));

        awaitEntered(List.of("photo"));
        stillEntered(List.of("photo"));
        downloaded.countDown();
        awaitEntered(List.of("photo", "text"));
    }

    @Test
    void anotherChatsMessageDoesNotWait() throws Exception {
        var first = new CompletableFuture<Void>();
        try {
            lane.submit("telegram", "chat-a", "test-inbound", handOff("telegram a", first));
            lane.submit("telegram", "chat-b", "test-inbound", handOff("telegram b", taken()));
            lane.submit("slack", "chat-a", "test-inbound", handOff("slack a", taken()));

            awaitEnteredInAnyOrder(List.of("slack a", "telegram a", "telegram b"));
        } finally {
            first.complete(null);
        }
    }

    @Test
    void aMessageWhoseHandOffThrowsLetsTheNextOneIn() throws Exception {
        lane.submit("telegram", "chat", "test-inbound", () -> {
            entered.add("first");
            throw new IllegalStateException("the binding's lookup failed");
        });
        lane.submit("telegram", "chat", "test-inbound", handOff("second", taken()));

        awaitEntered(List.of("first", "second"));
    }

    @Test
    void aMessageWhoseTurnFailsToStartLetsTheNextOneIn() throws Exception {
        var first = new CompletableFuture<Void>();
        lane.submit("telegram", "chat", "test-inbound", handOff("first", first));
        lane.submit("telegram", "chat", "test-inbound", handOff("second", taken()));

        awaitEntered(List.of("first"));
        first.completeExceptionally(new IllegalStateException("the turn died before it was taken in"));
        awaitEntered(List.of("first", "second"));
    }

    @Test
    void aMessageHeldBeforeItIsHandedOnKeepsThePlaceItTookOnArrival() throws Exception {
        var forward = lane.reserve("telegram", "chat");
        lane.submit("telegram", "chat", "test-inbound", handOff("question", taken()));

        stillEntered(List.of());
        forward.handOn("test-inbound", handOff("forward", taken()));
        awaitEntered(List.of("forward", "question"));
    }

    @Test
    void aMessageMergedIntoAnEarlierOneIsTakenInWithIt() throws Exception {
        var album = new CompletableFuture<Void>();
        var firstPhoto = lane.reserve("telegram", "chat");
        lane.reserve("telegram", "chat").merged();
        lane.submit("telegram", "chat", "test-inbound", handOff("question", taken()));

        stillEntered(List.of());
        firstPhoto.handOn("test-inbound", handOff("album", album));
        awaitEntered(List.of("album"));
        stillEntered(List.of("album"));
        album.complete(null);
        awaitEntered(List.of("album", "question"));
    }

    @Test
    void aMessageMergedWithNothingAheadOfItHoldsNoOneUp() throws Exception {
        lane.reserve("telegram", "chat").merged();
        var next = EventLogger.captureForTest(
                () -> lane.submit("telegram", "chat", "test-inbound", handOff("next", taken())));

        awaitEntered(List.of("next"));
        assertEquals(List.of(), lines(next));
    }

    @Test
    void aMessageArrivingBehindOneNotYetTakenInSaysItWaits() throws Exception {
        var first = new CompletableFuture<Void>();
        var alone = EventLogger.captureForTest(
                () -> lane.submit("telegram", "chat", "test-inbound", handOff("first", first)));
        var behind = EventLogger.captureForTest(
                () -> lane.submit("telegram", "chat", "test-inbound", handOff("second", taken())));
        first.complete(null);
        awaitEntered(List.of("first", "second"));

        assertEquals(List.of(), lines(alone));
        assertEquals(List.of(WAITS), lines(behind));
        assertEquals(List.of("telegram"), behind.stream().map(EventLogger.Captured::channel).toList());
    }

    @Test
    void aMessageHeldPastTheBoundGoesAheadAndSaysSo() throws Exception {
        var bounded = new InboundOrder(Duration.ofMillis(400));
        var stuck = new CompletableFuture<Void>();
        var warned = EventLogger.captureMatchingForTest(
                e -> "WARN".equals(e.level()) && "whatsapp".equals(e.channel()), events -> {
            bounded.submit("whatsapp", "chat", "test-inbound", handOff("first", stuck));
            bounded.submit("whatsapp", "chat", "test-inbound", handOff("second", taken()));
            try {
                awaitEntered(List.of("first"));
                stillEntered(List.of("first"), 150);
                awaitEntered(List.of("first", "second"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        });
        stuck.complete(null);

        assertEquals(List.of("WARN A message waited 0.4 s for the earlier one from its chat to reach the"
                + " conversation, and went ahead of it"), lines(warned));
        assertEquals(List.of("whatsapp"), warned.stream().map(EventLogger.Captured::channel).toList());
    }

    private Supplier<CompletionStage<?>> handOff(String name, CompletionStage<?> takenIn) {
        return () -> {
            entered.add(name);
            return takenIn;
        };
    }

    private static CompletionStage<?> taken() {
        return CompletableFuture.completedFuture(null);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) throw new AssertionError("the test never released the latch");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private void awaitEntered(List<String> expected) throws InterruptedException {
        for (var i = 0; i < 250 && entered.size() < expected.size(); i++) Thread.sleep(20);
        assertEquals(expected, List.copyOf(entered));
    }

    private void awaitEnteredInAnyOrder(List<String> expected) throws InterruptedException {
        for (var i = 0; i < 250 && entered.size() < expected.size(); i++) Thread.sleep(20);
        var sorted = new ArrayList<>(entered);
        sorted.sort(null);
        assertEquals(expected, sorted);
    }

    /** That nothing more enters while the test holds what is ahead of it. */
    private void stillEntered(List<String> expected) throws InterruptedException {
        stillEntered(expected, 300);
    }

    private void stillEntered(List<String> expected, long millis) throws InterruptedException {
        Thread.sleep(millis);
        assertEquals(expected, List.copyOf(entered));
    }

    private static List<String> lines(List<EventLogger.Captured> events) {
        return events.stream().map(e -> e.level() + " " + e.message()).toList();
    }
}
