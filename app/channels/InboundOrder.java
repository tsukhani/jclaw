package channels;

import org.jspecify.annotations.Nullable;
import services.EventLogger;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Hands each chat's inbound messages to its conversation in the order they arrived (JF-1024). Each message is handed
 * on from a thread of its own, as before, but a chat's message starts only once the one before it has been taken in:
 * its turn started, it queued behind the running one, or a command answered it. A follow-up sent a moment after a task
 * then queues behind the task instead of taking the turn from it, and a text sent after a photo waits for the photo's
 * download. Different chats never wait on each other.
 *
 * <p>A message waits at most {@code bound} for the one before it, then goes ahead, so one stuck hand-off cannot
 * silence its chat; a {@code /compact} that runs longer is the case expected to reach it.
 */
public final class InboundOrder {

    private static final String CATEGORY = "channel";
    private static final InboundOrder SHARED = new InboundOrder(Duration.ofMinutes(2));
    private static final ScopedValue<Runnable> TAKE_IN = ScopedValue.newInstance();

    /** Each chat's latest message, completed once it has been taken in; removed once no later message follows it. */
    private final ConcurrentHashMap<String, CompletableFuture<Void>> lastInChat = new ConcurrentHashMap<>();
    private final long boundMillis;

    public InboundOrder(Duration bound) {
        this.boundMillis = bound.toMillis();
    }

    /** The order every channel's inbound messages share. */
    public static InboundOrder shared() {
        return SHARED;
    }

    /**
     * Run {@code handOff} on a new thread named {@code threadName} once the message {@code chat} sent before it has
     * been taken in. Calls for one chat must come in the order its messages arrived.
     *
     * @param handOff hands the message to its conversation, returning what completes once it has been taken in
     */
    public void submit(String channel, String chat, String threadName,
                       Supplier<? extends CompletionStage<?>> handOff) {
        var key = channel + ':' + chat;
        var takenIn = new CompletableFuture<Void>();
        var ahead = lastInChat.put(key, takenIn);
        if (ahead != null && !ahead.isDone()) {
            EventLogger.info(CATEGORY, null, channel,
                    "A message waits until the earlier one from its chat has reached the conversation");
        }
        Thread.ofVirtual().name(threadName).start(() -> handOff(channel, key, ahead, takenIn, handOff));
    }

    /**
     * Count the message whose hand-off runs on this thread as taken in now, before its hand-off returns: for one whose
     * remaining work has no place in its conversation's order, such as a {@code /btw}'s side answer. Does nothing on a
     * thread no hand-off runs on.
     */
    public static void takenIn() {
        if (TAKE_IN.isBound()) TAKE_IN.get().run();
    }

    private void handOff(String channel, String key, @Nullable CompletableFuture<Void> ahead,
                         CompletableFuture<Void> takenIn, Supplier<? extends CompletionStage<?>> handOff) {
        @Nullable CompletionStage<?> admission = null;
        try {
            if (ahead != null && !waitFor(ahead)) {
                EventLogger.warn(CATEGORY, null, channel, ("A message waited %s s for the earlier one from its chat to"
                        + " reach the conversation, and went ahead of it").formatted(
                        BigDecimal.valueOf(boundMillis, 3).stripTrailingZeros().toPlainString()));
            }
            admission = ScopedValue.where(TAKE_IN, () -> settle(key, takenIn)).call(handOff::get);
        } finally {
            if (admission == null) settle(key, takenIn);
            else admission.whenComplete((_, _) -> settle(key, takenIn));
        }
    }

    /** Whether {@code ahead} was taken in within the bound. The bound's timer runs off this thread, which waits untimed. */
    private boolean waitFor(CompletableFuture<Void> ahead) {
        try {
            ahead.copy().orTimeout(boundMillis, TimeUnit.MILLISECONDS).join();
            return true;
        } catch (CompletionException _) {
            return false;
        }
    }

    private void settle(String key, CompletableFuture<Void> takenIn) {
        takenIn.complete(null);
        lastInChat.remove(key, takenIn);
    }
}
