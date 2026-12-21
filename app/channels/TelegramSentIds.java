package channels;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * The ids of the messages a block sends, for a caller that records where they came from (JF-723): a Telegram reply
 * names the message it answers by id, and its text alone cannot tell a delivery from the bot's answer. Every send
 * reports its message through {@link TelegramSendContext#recordSent}.
 */
final class TelegramSentIds {

    private static final ScopedValue<TelegramSentIds> CURRENT = ScopedValue.newInstance();

    // A photo's document copy reports from a thread of its own.
    private final List<Integer> ids = new CopyOnWriteArrayList<>();

    <T> T call(Supplier<T> block) {
        return ScopedValue.where(CURRENT, this).call(block::get);
    }

    void run(Runnable block) {
        ScopedValue.where(CURRENT, this).run(block);
    }

    /** The ids reported so far, in the order Telegram answered their sends. */
    List<Integer> ids() {
        return List.copyOf(ids);
    }

    static void sent(@Nullable Integer messageId) {
        if (messageId != null && CURRENT.isBound()) CURRENT.get().ids.add(messageId);
    }

    /** {@code task}, reporting to the collector of the thread that hands it to another: a binding stays on its thread. */
    static Runnable carried(Runnable task) {
        if (!CURRENT.isBound()) return task;
        var collector = CURRENT.get();
        return () -> collector.run(task);
    }
}
