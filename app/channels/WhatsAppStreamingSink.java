package channels;

import models.Agent;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import utils.ChannelErrorTemplates;
import utils.ErrorRendering;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link ChannelStreamingSink} for WhatsApp (JCLAW-446). WhatsApp has no live
 * message-edit / streaming API on either transport, so — unlike Telegram's
 * throttled edit-loop — this sink simply buffers and sends the reply once, at
 * {@link #seal(String)}. It is transport-blind: it holds a resolved
 * {@link Channel} (the Cloud-API {@link WhatsAppChannel} or the WhatsApp-Web
 * channel) and calls the generic {@link Channel#sendText(String, String, Agent)},
 * so no transport conditional lives here — polymorphism handles the difference.
 *
 * <p>Per-token {@link #update(String)} batches are ignored (there is nothing to
 * stream into); {@code seal} receives the complete text and delivers it. The
 * typing cue is one call per turn, wired per transport: the Cloud API's read
 * receipt plus typing indicator, WhatsApp-Web's {@code COMPOSING} presence (JCLAW-450).
 */
public final class WhatsAppStreamingSink implements ChannelStreamingSink {

    /** WhatsApp Cloud API's body cap for a text message. */
    private static final int WHATSAPP_MAX_CHARS = 4096;

    private static final String LOG_CATEGORY = "channel";

    private final Channel channel;
    private final String peerId;
    private final Agent agent;
    private final String inboundMessageId;
    private final AtomicBoolean sealed = new AtomicBoolean(false);
    private volatile @Nullable Thread typingCue;

    public WhatsAppStreamingSink(Channel channel, String peerId, Agent agent, String inboundMessageId) {
        this.channel = channel;
        this.peerId = peerId;
        this.agent = agent;
        this.inboundMessageId = inboundMessageId;
    }

    @Override
    public void startTypingHeartbeat() {
        if (channel == null) return;
        // Off-thread: the Cloud API cue is a Graph round trip the turn must not wait on.
        typingCue = Thread.ofVirtual().name("whatsapp-typing")
                .start(() -> channel.startTyping(peerId, inboundMessageId));
    }

    /** A cue that reached Meta after the reply would show "typing…" for its full 25 s. */
    private void awaitTypingCue() {
        var cue = typingCue;
        if (cue == null) return;
        try {
            cue.join();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void update(String token) {
        // WhatsApp can't stream a partial reply — the full text is delivered once
        // at seal(). Intentionally a no-op.
    }

    @Override
    public void seal(String fullText) {
        if (!sealed.compareAndSet(false, true)) return;
        if (fullText == null || fullText.isBlank()) return;
        if (channel == null) {
            EventLogger.warn(LOG_CATEGORY, agentName(), channelName(),
                    "No channel resolved for %s — reply dropped".formatted(peerId));
            return;
        }
        awaitTypingCue();
        channel.sendText(peerId, fullText, agent);
    }

    @Override
    public void errorFallback(Exception e) {
        if (!sealed.compareAndSet(false, true)) return;
        if (channel != null) {
            awaitTypingCue();
            // Plain: WhatsApp's formatting is its own dialect, so emit none.
            channel.sendText(peerId, ChannelErrorTemplates.render(
                    ChannelErrorTemplates.forChannelReader(), ErrorRendering.PLAIN,
                    WHATSAPP_MAX_CHARS), agent);
        }
        EventLogger.record("ERROR", LOG_CATEGORY, agentName(), channelName(),
                "Streaming error: " + (e != null ? e.getMessage() : "(null)"),
                ChannelErrorTemplates.operatorDetail(e));
    }

    @Override
    public void cancel() {
        // Quiesce: mark sealed so a late seal()/update() is a no-op. Nothing to
        // send: no stop is behind this cancel, which stop() handles.
        sealed.compareAndSet(false, true);
    }

    /** JF-197b: WhatsApp streamed nothing, so the person gets {@code notice} alone, when there is one. */
    @Override
    public boolean stop(@Nullable String notice) {
        if (!sealed.compareAndSet(false, true) || notice == null || channel == null) return false;
        awaitTypingCue();
        return channel.sendText(peerId, notice, agent).ok();
    }

    private String agentName() {
        return Agent.nameOf(agent);
    }

    private String channelName() {
        return channel != null ? channel.channelName() : "whatsapp";
    }
}
