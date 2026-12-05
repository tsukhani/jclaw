package channels;

import it.auties.whatsapp.api.Whatsapp;
import it.auties.whatsapp.model.contact.ContactStatus;
import it.auties.whatsapp.model.info.ChatMessageInfo;
import it.auties.whatsapp.model.jid.Jid;
import it.auties.whatsapp.model.message.standard.DocumentMessage;
import it.auties.whatsapp.model.message.standard.DocumentMessageSimpleBuilder;
import it.auties.whatsapp.model.message.standard.ImageMessage;
import it.auties.whatsapp.model.message.standard.ImageMessageSimpleBuilder;
import models.Agent;
import models.WhatsAppBinding;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import utils.HttpKeys;
import utils.TikaHolder;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Outbound {@link Channel} for a WhatsApp-Web (Cobalt) binding (JCLAW-450). The
 * WhatsApp-Web peer of the Cloud-API {@link WhatsAppChannel}: same
 * {@link Channel} contract — {@link #trySend}, {@link #sendPhoto},
 * {@link #sendDocument} — plus reactions and presence/typing.
 *
 * <p>It holds no socket of its own: the live {@link WhatsAppCobaltSession} is owned
 * by {@link WhatsAppCobaltRunner}, so this channel resolves the handle by binding
 * id on each call ({@link WhatsAppCobaltRunner#session}). A null/disconnected
 * session yields {@link SendResult#FAILED} (never throws) so a reply during a
 * reconnect degrades quietly, like the other channels.
 *
 * <p>{@code peerId} is the chat JID string — a 1:1 user JID for a DM, a
 * {@code @g.us} group JID for a group reply — already computed by
 * {@link WhatsAppInbound#conversationPeerId}. Cobalt's {@code sendMessage} takes a
 * {@link it.auties.whatsapp.model.jid.JidProvider}; we parse the peer string back
 * into a {@link Jid}.
 *
 * <p><b>Media outbound</b> (image/document) works via the PDFBox-backed
 * {@code com.aspose.words} shim (JCLAW-451): Cobalt's media builders link through
 * {@code it.auties.whatsapp.util.Medias}, which statically references
 * {@code com.aspose:aspose-words} (a commercial artifact JClaw excludes) only to
 * count document pages + render a thumbnail — the shim satisfies that link with the
 * PDFBox we already ship. {@link #buildImage}/{@link #buildDocument} still catch a
 * {@link LinkageError} defensively, so a hypothetical missing shim degrades to a
 * logged {@link SendResult#FAILED} rather than letting an {@link Error} escape the
 * send thread.
 */
public final class WhatsAppCobaltChannel implements Channel {

    private static final String LOG_CATEGORY = "channel";
    private static final String WHATSAPP = "whatsapp";

    /** Bound on a single outbound Cobalt call before we treat it as failed. */
    private static final long SEND_TIMEOUT_SECONDS = 30;

    /** One text send on a binding's live session, the Cobalt socket a test stands in for. */
    @FunctionalInterface
    public interface TextSender {
        SendResult send(Long bindingId, String peerId, String text);
    }

    static TextSender textSender = WhatsAppCobaltChannel::trySendLive;

    private final Long bindingId;

    private WhatsAppCobaltChannel(Long bindingId) {
        this.bindingId = bindingId;
    }

    /** The channel for {@code binding}'s live WhatsApp-Web session. Resolution of
     *  the actual socket is deferred to call time via the runner. */
    public static @Nullable WhatsAppCobaltChannel forBinding(WhatsAppBinding binding) {
        return binding == null ? null : new WhatsAppCobaltChannel(binding.id);
    }

    @Override
    public String channelName() {
        return WHATSAPP;
    }

    /** Converts the model's Markdown with {@link WhatsAppMarkdownFormatter}, then sends with the shared retry. */
    @Override
    public SendResult sendText(String peerId, String text) {
        if (text == null || text.isEmpty()) return SendResult.OK;
        var sent = sendWithRetryResult(peerId, WhatsAppMarkdownFormatter.format(text));
        return sent.ok() ? sent : SendResult.FAILED;
    }

    /** Held until the binding's session has logged in: at boot it is usually still reconnecting (JF-278). */
    @Override
    public void sendTextWhenConnected(String peerId, String text, Agent agent, Runnable delivered,
                                      Runnable undelivered) {
        WhatsAppCobaltRunner.whenConnected(bindingId, () -> {
            if (sendText(peerId, text, agent).ok()) {
                delivered.run();
            } else {
                undelivered.run();
            }
        }, undelivered);
    }

    @Override
    public SendResult trySend(String peerId, String text) {
        return textSender.send(bindingId, peerId, text);
    }

    private static SendResult trySendLive(Long bindingId, String peerId, String text) {
        var wa = liveSession(bindingId);
        if (wa == null) return SendResult.FAILED;
        var jid = toJid(peerId);
        if (jid == null) return SendResult.FAILED;
        try {
            var info = wa.sendMessage(jid, text).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            EventLogger.info(LOG_CATEGORY, null, WHATSAPP, "Message sent to %s".formatted(peerId));
            return info != null && info.id() != null ? SendResult.sent(List.of(info.id())) : SendResult.OK;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return SendResult.FAILED;
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, WHATSAPP, "Send failed: %s".formatted(e.getMessage()));
            return SendResult.FAILED;
        }
    }

    @Override
    public SendResult sendPhoto(String peerId, File file, String caption) {
        var wa = liveSession();
        if (wa == null) return SendResult.FAILED;
        var jid = toJid(peerId);
        if (jid == null) return SendResult.FAILED;
        try {
            var bytes = Files.readAllBytes(file.toPath());
            var image = buildImage(bytes, detectMime(file), blankToNull(caption));
            if (image == null) return SendResult.FAILED;
            wa.sendMessage(jid, image).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return SendResult.OK;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return SendResult.FAILED;
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, WHATSAPP, "sendPhoto failed: %s".formatted(e.getMessage()));
            return SendResult.FAILED;
        }
    }

    @Override
    public SendResult sendDocument(String peerId, File file, String caption) {
        var wa = liveSession();
        if (wa == null) return SendResult.FAILED;
        var jid = toJid(peerId);
        if (jid == null) return SendResult.FAILED;
        try {
            var bytes = Files.readAllBytes(file.toPath());
            var doc = buildDocument(bytes, file.getName(), detectMime(file), blankToNull(caption));
            if (doc == null) return SendResult.FAILED;
            wa.sendMessage(jid, doc).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return SendResult.OK;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return SendResult.FAILED;
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, WHATSAPP, "sendDocument failed: %s".formatted(e.getMessage()));
            return SendResult.FAILED;
        }
    }

    /** Build an outbound image message. The {@link LinkageError} catch is defensive: were
     *  the {@code com.aspose.words} shim (JCLAW-451) ever absent, Cobalt's media builder
     *  would fail to link, and we degrade to a logged null ({@link SendResult#FAILED})
     *  rather than let an {@link Error} escape the send. */
    private static @Nullable ImageMessage buildImage(
            byte[] bytes, String mime, @Nullable String caption) {
        try {
            return new ImageMessageSimpleBuilder()
                    .media(bytes).mimeType(mime).caption(caption).build();
        } catch (LinkageError e) {
            warnMediaUnavailable("image", e);
            return null;
        }
    }

    /** Build an outbound document message; same shim-backed media path + defensive
     *  linkage guard as {@link #buildImage}. */
    private static @Nullable DocumentMessage buildDocument(
            byte[] bytes, String fileName, String mime, @Nullable String title) {
        try {
            return new DocumentMessageSimpleBuilder()
                    .media(bytes).fileName(fileName).mimeType(mime).title(title).build();
        } catch (LinkageError e) {
            warnMediaUnavailable("document", e);
            return null;
        }
    }

    private static void warnMediaUnavailable(String kind, LinkageError e) {
        EventLogger.warn(LOG_CATEGORY, null, WHATSAPP,
                "WhatsApp-Web %s send failed to link the com.aspose.words shim (JCLAW-451) — media unavailable: %s"
                        .formatted(kind, e.getMessage()));
    }

    /**
     * Send an emoji reaction on an earlier message (JCLAW-450 outbound reactions).
     * Resolves the target message from the session's recent-message cache by id;
     * a blank emoji removes the reaction (Cobalt's {@code sendReaction(info, "")}
     * convention). Returns false (never throws) when the session/target isn't
     * available.
     */
    public boolean sendReaction(String targetMessageId, String emoji) {
        var session = WhatsAppCobaltRunner.session(bindingId);
        if (session == null) return false;
        var wa = session.whatsapp();
        ChatMessageInfo target = session.recentMessage(targetMessageId);
        if (wa == null || target == null) return false;
        try {
            wa.sendReaction(target, emoji == null ? "" : emoji)
                    .get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return true;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, WHATSAPP, "sendReaction failed: %s".formatted(e.getMessage()));
            return false;
        }
    }

    /**
     * Show the WhatsApp typing indicator ({@link ContactStatus#COMPOSING}) in a
     * chat. Best-effort: a failure to set presence must never break a reply, so
     * this swallows everything and returns void. Overrides the {@link Channel}
     * no-op default so {@code WhatsAppStreamingSink} cues it polymorphically.
     */
    @Override
    public void startTyping(String peerId, String inboundMessageId) {
        var wa = liveSession();
        if (wa == null) return;
        var jid = toJid(peerId);
        if (jid == null) return;
        try {
            wa.changePresence(jid, ContactStatus.COMPOSING);
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, WHATSAPP, "startTyping failed: %s".formatted(e.getMessage()));
        }
    }

    // --- internals ---

    /** The connected Cobalt handle for this binding, or null when no live,
     *  connected session exists. */
    private @Nullable Whatsapp liveSession() {
        return liveSession(bindingId);
    }

    private static @Nullable Whatsapp liveSession(Long bindingId) {
        var session = WhatsAppCobaltRunner.session(bindingId);
        if (session == null || !session.isConnected()) return null;
        return session.whatsapp();
    }

    private static @Nullable Jid toJid(String peerId) {
        if (peerId == null || peerId.isBlank()) return null;
        try {
            return Jid.of(peerId);
        } catch (Exception _) {
            return null;
        }
    }

    private static String detectMime(File file) {
        try {
            return TikaHolder.TIKA.detect(file);
        } catch (Exception _) {
            return HttpKeys.APPLICATION_OCTET_STREAM;
        }
    }

    private static @Nullable String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
