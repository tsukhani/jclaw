package channels;

import org.jspecify.annotations.Nullable;
import services.ConfigService;
import services.EventLogger;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * JCLAW-387 B1: forwarded-message coalescing lane. When a user forwards a
 * BURST of consecutive messages to the bot, Telegram delivers one Update per
 * forwarded message. Without coalescing JClaw runs N agent turns for a single
 * "forward these 5 messages" gesture — visibly wrong UX and N× the cost. This
 * buffer debounces a burst of consecutive forwards from the SAME sender into
 * ONE agent turn.
 *
 * <p>The map / scheduler / idle-timer / flush machinery lives in the shared
 * {@link IdleDebounceBuffer} (JCLAW-397); this lane supplies only the merge rule
 * and the eligibility signal below.
 *
 * <p>Detection lives at the dispatch site, not here: the parsed
 * {@link InboundMessage} doesn't carry the forward fields, so
 * the caller passes an explicit {@code isForward} boolean derived from
 * {@code message.getForwardOrigin()} / {@code getForwardDate()} on the raw SDK
 * {@code Message}. A non-forward message NEVER enters this buffer — it stays on
 * the existing text-reassembly / media-group path unchanged.
 *
 * <p>Keying: {@code (chatId, messageThreadId, fromId)} — same shape as the text
 * buffer — so two users forwarding concurrently into the same chat/topic don't
 * get their bursts interleaved. {@code fromId} here is the FORWARDING user (the
 * person operating the bot), which is exactly what {@code InboundMessage.fromId()}
 * already carries.
 *
 * <p>Merge: the first forward opens a bucket and starts an idle timer of
 * {@code telegram.inbound.forward-coalesce-window-ms} (default 1000). Each later
 * forward for the same key appends its text/caption (newline-separated, since
 * forwarded messages are distinct messages rather than one split blob) and
 * restarts the timer. On flush the buffered pieces concatenate into ONE merged
 * inbound that keeps the FIRST piece's metadata. Attachments are accumulated too,
 * so forwarding a mix of text + media in one burst still collapses to one turn.
 *
 * <p>Trade-off: a single forward (burst of one) pays one idle-window of latency
 * before dispatch. That is acceptable — a forward is a deliberate, non-latency-
 * sensitive gesture, and the alternative (dispatch-immediately-unless-second-
 * arrives) can't be done without buffering the first piece anyway. Normal typed
 * messages are unaffected: they never reach this buffer.
 */
public final class TelegramForwardCoalesceBuffer {

    /** Default {@code telegram.inbound.forward-coalesce-window-ms}: idle window
     *  after the last buffered forward before the merged inbound flushes. ~1 s
     *  comfortably covers the gap between the client's per-message forward sends
     *  while staying responsive for a single forward. */
    static final long DEFAULT_FORWARD_COALESCE_WINDOW_MS = 1000L;

    private static final String CFG_WINDOW_MS = TelegramSettings.FORWARD_COALESCE_WINDOW_MS;

    private static final class Bucket {
        final StringBuilder text = new StringBuilder();
        final List<PendingAttachment> attachments = new ArrayList<>();
        @Nullable InboundMessage firstMessage;
        // Every forward's text goes into the turn, so one of someone else's marks the whole burst (JF-717).
        boolean forwardsOutsideText;
    }

    private static final IdleDebounceBuffer<Bucket> BUFFER = new IdleDebounceBuffer<>(
            "telegram-forward-coalesce-flush", "Forward coalesce",
            Bucket::new,
            TelegramForwardCoalesceBuffer::accumulate,
            TelegramForwardCoalesceBuffer::merge,
            TelegramForwardCoalesceBuffer::forwardCoalesceWindowMs);

    private TelegramForwardCoalesceBuffer() {}

    /**
     * Buffer {@code incoming} (a forwarded message) for burst coalescing. The
     * first forward for a key opens a bucket and schedules the idle flush; later
     * forwards for the same key append and reset the timer. When the window
     * elapses the buffered pieces concatenate into one merged inbound (first
     * piece's metadata + joined text + accumulated attachments) and
     * the first piece's {@code dispatcher} runs once.
     *
     * <p>Callers MUST only route forwarded messages here (see the dispatch-site
     * {@code isForward} gate); non-forwarded messages belong on the text /
     * media-group path.
     */
    public static BufferOutcome add(InboundMessage incoming,
                                    Consumer<InboundMessage> dispatcher) {
        return BUFFER.offer(incoming.bufferKey(), incoming, dispatcher);
    }

    private static boolean accumulate(Bucket bucket, InboundMessage incoming, boolean freshBucket) {
        if (bucket.firstMessage == null) bucket.firstMessage = incoming;
        if (incoming.text() != null && !incoming.text().isEmpty()) {
            // Forwards are distinct messages, not one split blob — separate
            // them with a blank line so the agent reads them as a list.
            if (!bucket.text.isEmpty()) bucket.text.append("\n\n");
            bucket.text.append(incoming.text());
        }
        if (incoming.attachments() != null) bucket.attachments.addAll(incoming.attachments());
        bucket.forwardsOutsideText |= incoming.forwardsOutsideText();
        return true;
    }

    private static @Nullable InboundMessage merge(Bucket bucket) {
        var first = bucket.firstMessage;
        if (first == null) return null;
        // A forwarded album arrives here, not on the media-group lane, so the
        // merge must drop its media_group_id: a forward burst is not one album.
        var merged = first.coalesced(bucket.text.toString(), List.copyOf(bucket.attachments),
                bucket.forwardsOutsideText);
        EventLogger.info("channel", null, "telegram",
                "Forward coalesce buffer flushing burst as one inbound (%d chars, %d attachments)".formatted(
                        merged.text().length(), bucket.attachments.size()));
        return merged;
    }

    /** Visible for tests: flush immediately without waiting for the idle timer.
     *  Keyed by a representative message (same {@code (chatId, threadId,
     *  fromId)} as the buffered pieces). */
    public static void flushForTest(InboundMessage representative) {
        BUFFER.flushForTest(representative.bufferKey());
    }

    /** Visible for tests: clear all buffered state between test cases. */
    public static void resetForTest() {
        BUFFER.resetForTest();
    }

    /** Idle window in ms before a buffered forward burst flushes, read from
     *  {@code telegram.inbound.forward-coalesce-window-ms} (default 1000).
     *  Unparseable / unset values fall back to the default. */
    static long forwardCoalesceWindowMs() {
        return ConfigService.getLong(CFG_WINDOW_MS, DEFAULT_FORWARD_COALESCE_WINDOW_MS);
    }
}
