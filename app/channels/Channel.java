package channels;

import models.Agent;
import services.EventLogger;
import utils.RetryScheduler;

import java.io.File;
import java.util.List;
import java.util.concurrent.ExecutionException;

/**
 * Contract for outbound message delivery to an external channel. Each implementation
 * handles its own API specifics (URL, auth headers, response parsing). The retry
 * logic is shared via the default {@link #sendWithRetry} method.
 *
 * <p>Implementations MUST NOT throw — failures are returned as {@link SendResult}.
 */
public interface Channel {

    /**
     * Result of a single delivery attempt. Returning the rate-limit hint as
     * a value instead of via per-thread state ensures correctness on
     * virtual-thread-per-task dispatch, where the writer and the reader of
     * the hint can live on different carriers (JCLAW-137).
     *
     * @param ok            true when the platform accepted the message
     * @param retryAfterMs  when the platform surfaced a rate-limit hint
     *                      (e.g. Telegram's {@code retry_after}, Slack's
     *                      {@code Retry-After} header), the number of
     *                      milliseconds {@link #sendWithRetry} should wait
     *                      before the next attempt; {@code 0} when no hint
     *                      was provided
     * @param permanent     true when a resend cannot succeed, so
     *                      {@link #sendWithRetry} does not attempt one
     */
    // Sonar java:S1845 flags OK/FAILED constants as case-clashing with the
    // record's `ok` component, but constant-instances-named-after-the-concept
    // is canonical Java idiom (cf. Optional.empty(), Collections.emptyList())
    // and is the form every call site already uses. Renaming would be net
    // negative for readability.
    @SuppressWarnings("java:S1845")
    record SendResult(boolean ok, long retryAfterMs, boolean permanent, List<String> messageIds) {
        public static final SendResult OK = new SendResult(true, 0L, false);
        public static final SendResult FAILED = new SendResult(false, 0L, false);
        /** Refused by a platform rule; the channel has already logged why. */
        public static final SendResult REJECTED = new SendResult(false, 0L, true);
        public static SendResult rateLimited(long retryAfterMs) {
            return new SendResult(false, retryAfterMs, false);
        }

        public SendResult(boolean ok, long retryAfterMs, boolean permanent) {
            this(ok, retryAfterMs, permanent, List.of());
        }

        /** A success carrying the platform's ids for what was sent (JCLAW-1295). */
        public static SendResult sent(List<String> messageIds) {
            return new SendResult(true, 0L, false, List.copyOf(messageIds));
        }
    }

    /** Short channel name for logging (e.g. "slack", "telegram", "whatsapp"). */
    String channelName();

    /**
     * Attempt a single delivery of {@code text} to {@code peerId}. Returns
     * {@link SendResult#OK} on success, {@link SendResult#FAILED} on generic
     * failure, {@link SendResult#REJECTED} when a platform rule refused it, or
     * {@link SendResult#rateLimited(long)} when the platform surfaced a back-off
     * hint. Must not throw — log warnings and return a failed result on transient
     * errors.
     */
    SendResult trySend(String peerId, String text);

    /**
     * Send a message with a single retry on failure. The delay between attempts
     * is taken from the prior {@link SendResult#retryAfterMs()} when non-zero,
     * or 1 s otherwise, capped at 60 s so a buggy platform response can't stall
     * an agent response indefinitely. A {@link SendResult#REJECTED} is not retried.
     *
     * <p>The retry is scheduled via {@link RetryScheduler} on a platform-thread
     * carrier so a virtual-thread caller (the agent dispatch path) unmounts
     * cleanly during the wait — avoiding JDK-8373224 FJP starvation that
     * direct {@code Thread.sleep} on many concurrent VTs would trigger.
     */
    default boolean sendWithRetry(String peerId, String text) {
        return sendWithRetryResult(peerId, text).ok();
    }

    /** {@link #sendWithRetry}, returning the attempt that decided it, with any message ids it carries. */
    default SendResult sendWithRetryResult(String peerId, String text) {
        SendResult result = trySend(peerId, text);
        if (result.ok() || result.permanent()) return result;
        long delayMs = Math.min(result.retryAfterMs() > 0 ? result.retryAfterMs() : 1000L, 60_000L);
        try {
            // Untimed: a timed park is JDK-8373224, and a timeout here reported a slow retry that went on to succeed as a failure; the send's own HTTP timeouts bound the wait.
            var retried = RetryScheduler.schedule(() -> trySend(peerId, text), delayMs).get();
            if (retried.ok()) return retried;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return SendResult.FAILED;
        } catch (ExecutionException _) {
            // Fall through to the error-log branch below.
        }
        EventLogger.error("channel", null, channelName(),
                "Failed to send message to %s after retries".formatted(peerId));
        return SendResult.FAILED;
    }

    /**
     * JCLAW-141: generic cross-channel text send. This is the OCP send entry
     * point dispatch sites (e.g. {@code AgentRunner.dispatchToChannel}) call
     * instead of branching on the channel type. The default applies the
     * shared single-retry {@link #sendWithRetry} policy on top of {@link #trySend},
     * surfacing the outcome as a {@link SendResult}; implementations that need
     * channel-specific formatting or chunking (e.g. Telegram's markdown→HTML
     * planner path) override this. Must not throw.
     */
    default SendResult sendText(String peerId, String text) {
        var sent = sendWithRetryResult(peerId, text);
        return sent.ok() ? sent : SendResult.FAILED;
    }

    /**
     * JCLAW-141: agent-aware generic text send. The agent context lets a channel
     * resolve workspace-relative file links into native file uploads (Telegram's
     * outbound planner) and apply agent-scoped formatting. The default ignores
     * {@code agent} and delegates to {@link #sendText(String, String)}, so
     * channels without agent-specific behavior (Slack, WhatsApp, web) need no
     * override. Dispatch sites that hold an agent (queue-drain, webhook reply)
     * call this so the resolved channel — whatever its type — does the right
     * thing without the caller branching. Must not throw.
     */
    default SendResult sendText(String peerId, String text, Agent agent) {
        return sendText(peerId, text);
    }

    /** {@link #sendTextWhenConnected(String, String, Agent, Runnable, Runnable)} for a caller told only of a failure. */
    default void sendTextWhenConnected(String peerId, String text, Agent agent, Runnable undelivered) {
        sendTextWhenConnected(peerId, text, agent, () -> {}, undelivered);
    }

    /**
     * {@link #sendText(String, String, Agent)} for a message that may be sent while this channel is still connecting
     * at boot (JF-278): at once here, since most channels send through the provider's API; a channel that sends
     * through a live session holds it until the session is up. Exactly one of {@code delivered} and
     * {@code undelivered} runs, perhaps later and on another thread. Returns without waiting for a session.
     */
    default void sendTextWhenConnected(String peerId, String text, Agent agent, Runnable delivered,
                                       Runnable undelivered) {
        if (sendText(peerId, text, agent).ok()) {
            delivered.run();
        } else {
            undelivered.run();
        }
    }

    /**
     * JCLAW-141: generic cross-channel photo send. {@code caption} (null/blank to
     * omit) rides with the image. Channels without a native photo-upload path
     * return {@link SendResult#FAILED} via this default so a caller can detect
     * the no-op uniformly; channels that support it override. Must not
     * throw.
     */
    default SendResult sendPhoto(String peerId, File file, String caption) {
        return SendResult.FAILED;
    }

    /**
     * JCLAW-141: generic cross-channel document send. {@code caption} (null/blank
     * to omit) rides with the file. Channels without a native document-upload
     * path return {@link SendResult#FAILED} via this default; channels that
     * support it override. Must not throw.
     */
    default SendResult sendDocument(String peerId, File file, String caption) {
        return SendResult.FAILED;
    }

    /**
     * Show a transient "typing…" indicator to {@code peerId} while the agent answers
     * {@code inboundMessageId} (JCLAW-450). Default no-op — only the two WhatsApp
     * transports cue through this hook: WhatsApp-Web (Cobalt) pushes a {@code COMPOSING}
     * presence, and the Cloud API ties its indicator to the inbound message, marking it read.
     * Lets {@code WhatsAppStreamingSink} cue typing polymorphically with no transport
     * branch. Must not throw.
     */
    default void startTyping(String peerId, String inboundMessageId) {
        // no-op by default
    }
}
