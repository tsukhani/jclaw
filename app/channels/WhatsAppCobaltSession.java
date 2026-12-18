package channels;

import it.auties.whatsapp.api.DisconnectReason;
import it.auties.whatsapp.api.ErrorHandler;
import it.auties.whatsapp.api.QrHandler;
import it.auties.whatsapp.api.WebOptionsBuilder;
import it.auties.whatsapp.api.Whatsapp;
import it.auties.whatsapp.controller.ControllerSerializer;
import it.auties.whatsapp.model.info.ChatMessageInfo;
import it.auties.whatsapp.model.jid.Jid;
import models.WhatsAppBinding;
import org.jspecify.annotations.Nullable;
import play.Play;
import services.AtomicDirSwap;
import services.EventLogger;
import services.Tx;
import utils.PlayConfig;
import utils.RetryScheduler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Wraps ONE Cobalt {@link Whatsapp} (WhatsApp-Web / {@code it.auties.whatsapp})
 * instance for ONE {@link WhatsAppBinding} (JCLAW-448). One session per binding;
 * the {@link WhatsAppCobaltRunner} owns the live set and reconciles them, exactly
 * as {@link SlackSocketModeRunner} owns its {@code SocketModeClient}s.
 *
 * <p><b>Pairing / resume.</b> Cobalt persists a paired session under a protobuf
 * serializer ({@link ControllerSerializer#toProtobuf(Path)}). Each binding gets
 * its own directory ({@code <bindingId>/} under {@link #SESSION_ROOT_PROPERTY}) and a stable
 * {@link UUID} derived from the binding id, so the same binding always resumes the
 * same on-disk session:
 * <ul>
 *   <li>{@link #connect(WhatsAppBinding, Consumer)} — an UNPAIRED binding: builds
 *       {@code unregistered(QrHandler)} and feeds each emitted QR string to the
 *       supplied consumer (the runner stores it for {@code WhatsAppQrController}).</li>
 *   <li>{@link #resume(WhatsAppBinding, Consumer)} — an already-paired binding: builds
 *       {@code registered()} and reconnects without a QR.</li>
 * </ul>
 *
 * <p><b>Disconnect handling.</b> Cobalt owns transient reconnection internally; on
 * {@link DisconnectReason#LOGGED_OUT} we surface the binding as needing re-pair
 * (clear {@code pairedJid}); on {@link DisconnectReason#BANNED} we disable the
 * binding in a Tx so the runner stops trying to reconnect a banned number.
 *
 * <p><b>Inbound.</b> A new-chat-message listener parses via
 * {@link WhatsAppCobaltParser} and hands the result to the single shared seam
 * {@link WhatsAppInbound#dispatchMessage}. No business logic lives here. The live
 * {@link ChatMessageInfo} objects are cached (bounded) by message id so the
 * outbound channel ({@link WhatsAppCobaltChannel}) and media downloader
 * ({@link WhatsAppMediaDownloader}) can resolve a message back to its Cobalt object
 * for {@code downloadMedia} / {@code sendReaction}.
 */
public final class WhatsAppCobaltSession {

    private static final String LOG_CATEGORY = "channel";
    private static final String LOG_SOURCE = "whatsapp";

    /** The Play setting naming the root of the per-binding session folders; a relative one resolves against the
     *  application root, so the working directory never matters. */
    public static final String SESSION_ROOT_PROPERTY = "whatsapp.cobalt.sessionRoot";
    private static final String DEFAULT_SESSION_ROOT = "data/whatsapp-cobalt";

    /** The Play setting for how long an unpaired connection waits for a pairing code before its one reconnect. */
    public static final String PAIRING_TIMEOUT_PROPERTY = "whatsapp.cobalt.pairingTimeoutMs";
    private static final int DEFAULT_PAIRING_TIMEOUT_MS = 20_000;

    /** How long a reconnect or a binding's delete waits for Cobalt to finish closing the old connection. */
    private static final long CLOSE_WAIT_MS = 5_000;

    /** Bound only by {@link #callWithConnectionForTest}: what a session made inside it uses in place of Cobalt. */
    private static final ScopedValue<ConnectionForTest> CONNECTION_FOR_TEST = ScopedValue.newInstance();

    /** Stable namespace so a binding id maps to the same session UUID every run. */
    private static final UUID NAMESPACE =
            UUID.fromString("7f1d3c0a-0000-4000-8000-000000000001");

    /** Bound on the recent-message cache used to resolve a message id back to its
     *  live {@link ChatMessageInfo} (for media download / reactions). Inbound
     *  media is downloaded immediately after receipt, so a small window suffices. */
    static final int RECENT_MESSAGE_CACHE_SIZE = 256;

    private final Long bindingId;
    /** Read when the session is made, so a pairing retried on another thread still reaches the test's stand-in. */
    private final @Nullable ConnectionForTest connectionForTest;
    private volatile @Nullable Whatsapp whatsapp;
    private volatile @Nullable Jid pairedJid;
    /** The unpaired connection now open; a code from an earlier one is dropped. */
    private volatile @Nullable Attempt attempt;
    /** Set once the runner closes the session, so a reconnect already under way opens nothing. Guarded by this. */
    private boolean closed;

    /** One unpaired connection: whether it is the reconnect, and whether WhatsApp has sent it a code. */
    private static final class Attempt {
        final boolean retry;
        volatile boolean answered;

        Attempt(boolean retry) {
            this.retry = retry;
        }
    }

    /** message id → live Cobalt object, FIFO-bounded, access-synchronized. */
    private final Map<String, ChatMessageInfo> recentMessages =
            Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ChatMessageInfo> eldest) {
                    return size() > RECENT_MESSAGE_CACHE_SIZE;
                }
            });

    public WhatsAppCobaltSession(Long bindingId) {
        this.bindingId = bindingId;
        this.connectionForTest = CONNECTION_FOR_TEST.isBound() ? CONNECTION_FOR_TEST.get() : null;
    }

    /** What a test puts in place of an unpaired Cobalt connection, given what that connection would have been given. */
    @FunctionalInterface
    public interface ConnectionForTest {
        void connect(Pairing pairing);
    }

    /**
     * An unpaired connection's inputs: its session folder, the handler each pairing code goes to, the error handler
     * the builder sets, and the login Cobalt would report.
     */
    public record Pairing(Path sessionDir, QrHandler qrHandler, ErrorHandler errorHandler, Consumer<Jid> loggedIn) {}

    /**
     * Test-only: every session made inside {@code body} hands its unpaired connections to {@code connection} instead
     * of Cobalt, so no test reaches WhatsApp. Outside one, a session in test mode connects nowhere.
     */
    public static <T> T callWithConnectionForTest(ConnectionForTest connection, Supplier<T> body) {
        return ScopedValue.where(CONNECTION_FOR_TEST, connection).call(body::get);
    }

    public Long bindingId() {
        return bindingId;
    }

    /** True once Cobalt reports a live socket. */
    public boolean isConnected() {
        var wa = whatsapp;
        return wa != null && wa.isConnected();
    }

    /** The paired account's JID (the bot's own identity), or null before pairing. */
    public @Nullable Jid pairedJid() {
        return pairedJid;
    }

    /** This session's own JID for group mention-gating: the cached paired JID, or
     *  — on a resumed session whose logged-in event hasn't (re)fired — the JID the
     *  Cobalt store already holds. Null when neither is available (pre-pairing);
     *  the parser then treats group mentions as non-matching, the safe default. */
    private @Nullable Jid botJid() {
        if (pairedJid != null) return pairedJid;
        var wa = whatsapp;
        return wa != null ? wa.store().jid().orElse(null) : null;
    }

    /** The underlying Cobalt handle (for outbound send / media download). Null
     *  until connect/resume has built it. */
    public @Nullable Whatsapp whatsapp() {
        return whatsapp;
    }

    /** Resolve a previously-seen inbound message id back to its live Cobalt
     *  object, or null if it has aged out of the cache. */
    public @Nullable ChatMessageInfo recentMessage(String messageId) {
        if (messageId == null) return null;
        return recentMessages.get(messageId);
    }

    /**
     * Connect an UNPAIRED binding: show a QR. The session folder is emptied first, since Cobalt loads whatever keys it
     * finds there and then hangs with no code. Each pairing reference Cobalt emits is passed to {@code qrConsumer} (the
     * runner stores the latest for the QR endpoint). With no code within {@link #PAIRING_TIMEOUT_PROPERTY}, the session
     * reconnects once from an empty folder, and if that gets none either, it tells the runner, which closes it. On
     * successful login the paired JID is captured and persisted to {@code binding.pairedJid}.
     */
    public void connect(WhatsAppBinding binding, Consumer<String> qrConsumer) {
        if (skippedInTestMode(binding)) return;
        pair(binding, qrConsumer, false);
    }

    /**
     * Resume an already-paired binding without a QR. If Cobalt has no serialized
     * session on disk for this binding (e.g. the {@code pairedJid} is persisted but
     * the data dir was wiped), {@code registered()} is empty — we fall back to
     * {@link #connect} so a fresh QR surfaces and the operator can re-pair, rather
     * than silently doing nothing. {@code qrConsumer} receives that fallback QR.
     */
    public void resume(WhatsAppBinding binding, Consumer<String> qrConsumer) {
        if (skippedInTestMode(binding)) return;
        // A stand-in replaces only a connection from an empty folder, so under one a resume pairs anew.
        if (connectionForTest != null) {
            connect(binding, qrConsumer);
            return;
        }
        try {
            var registered = builder(binding).registered();
            if (registered.isEmpty()) {
                EventLogger.warn(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                        "No stored WhatsApp-Web session for binding %s; falling back to QR re-pair".formatted(bindingId));
                connect(binding, qrConsumer);
                return;
            }
            var wa = registered.get();
            wireListeners(wa);
            this.whatsapp = wa;
            wa.connect();
            EventLogger.info(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                    "WhatsApp-Web session resumed for binding %s".formatted(bindingId));
        } catch (Exception e) {
            EventLogger.error(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                    "WhatsApp-Web resume failed for binding %s: %s".formatted(bindingId, e.getMessage()));
        }
    }

    /** Close the socket without invalidating the stored session (so a later session's
     *  {@link #resume} reconnects), and open nothing more. Best-effort; never throws. Returns Cobalt's close, done
     *  once its socket is closed, or a completed future when there was nothing to close. */
    public CompletableFuture<?> disconnect() {
        Whatsapp wa;
        synchronized (this) {
            closed = true;
            attempt = null;
            wa = whatsapp;
            whatsapp = null;
        }
        recentMessages.clear();
        if (wa == null) return CompletableFuture.completedFuture(null);
        try {
            return wa.disconnect();
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "WhatsApp-Web disconnect error for binding %s: %s".formatted(bindingId, e.getMessage()));
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Removes a deleted binding's session folder once {@code closing}, its session's close, has finished. */
    static void removeSessionDir(Long bindingId, CompletableFuture<?> closing) {
        awaitClose(bindingId, closing);
        try {
            AtomicDirSwap.deleteRecursive(sessionDir(bindingId));
        } catch (IOException e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "WhatsApp-Web session folder of deleted binding %s not removed: %s".formatted(bindingId,
                            e.getMessage()));
        }
    }

    // --- internals ---

    private synchronized void pair(WhatsAppBinding binding, Consumer<String> qrConsumer, boolean retry) {
        if (closed) return;
        var current = new Attempt(retry);
        attempt = current;
        try {
            AtomicDirSwap.deleteRecursive(sessionDir());
            // The raw reference: QrHandler.toString's terminal drawing is too big for the panel's QR encoder.
            var qrHandler = QrHandler.toPlainString(qr -> {
                if (qr != null && attempt == current) {
                    current.answered = true;
                    qrConsumer.accept(qr);
                }
            });
            if (connectionForTest != null) {
                connectionForTest.connect(new Pairing(sessionDir(), qrHandler, errorHandler(binding), this::loggedInAs));
            } else {
                var wa = builder(binding).unregistered(qrHandler);
                wireListeners(wa);
                this.whatsapp = wa;
                wa.connect();
            }
            EventLogger.info(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                    "WhatsApp-Web pairing started for binding %s".formatted(bindingId));
            int timeoutMs = PlayConfig.intAtLeast(PAIRING_TIMEOUT_PROPERTY, 1, DEFAULT_PAIRING_TIMEOUT_MS);
            RetryScheduler.schedule(() -> {
                noCodeYet(binding, qrConsumer, current, timeoutMs);
                return null;
            }, timeoutMs);
        } catch (Exception e) {
            EventLogger.error(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                    "WhatsApp-Web connect failed for binding %s: %s".formatted(bindingId, e.getMessage()));
        }
    }

    /** On the scheduler once an attempt's wait is over: unless a code or a login came, reconnect once, then give up. */
    private void noCodeYet(WhatsAppBinding binding, Consumer<String> qrConsumer, Attempt waited, int timeoutMs) {
        if (attempt != waited || waited.answered || pairedJid != null) return;
        if (!waited.retry) {
            EventLogger.warn(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                    "WhatsApp sent no pairing code for binding %s in %s; reconnecting once from a fresh session"
                            .formatted(bindingId, timeoutMs % 1000 == 0 ? timeoutMs / 1000 + " s" : timeoutMs + " ms"));
            Thread.ofVirtual().name("whatsapp-pairing-retry-" + bindingId)
                    .start(() -> reconnect(binding, qrConsumer, waited));
        } else {
            EventLogger.warn(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                    "WhatsApp sent no pairing code for binding %s after a retry".formatted(bindingId));
            WhatsAppCobaltRunner.noPairingCode(bindingId, this);
        }
    }

    private void reconnect(WhatsAppBinding binding, Consumer<String> qrConsumer, Attempt silent) {
        Whatsapp old;
        synchronized (this) {
            if (closed || attempt != silent) return;
            old = whatsapp;
            whatsapp = null;
        }
        // Cobalt hands back the open instance for this session's UUID until its close has run, so wait for the close.
        if (old != null) awaitClose(bindingId, old.disconnect());
        pair(binding, qrConsumer, true);
    }

    /** Waits for Cobalt's close on an untimed join, which the JDK's own scheduler ends after {@link #CLOSE_WAIT_MS}. */
    private static void awaitClose(Long bindingId, CompletableFuture<?> closing) {
        try {
            closing.copy().orTimeout(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS).join();
        } catch (RuntimeException e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "WhatsApp-Web connection of binding %s did not finish closing: %s".formatted(bindingId, e));
        }
    }

    /** Logs each Cobalt error, then lets Cobalt's own default decide whether to reconnect, discard or log out. */
    private ErrorHandler errorHandler(WhatsAppBinding binding) {
        var cobaltDefault = ErrorHandler.toTerminal();
        var agent = agentName(binding);
        return (wa, location, error) -> {
            EventLogger.warn(LOG_CATEGORY, agent, LOG_SOURCE, "WhatsApp-Web error for binding %s at %s: %s"
                    .formatted(bindingId, location, error.getMessage()));
            return cobaltDefault.handleError(wa, location, error);
        };
    }

    /** In test mode with no stand-in bound, nothing connects: a test must never reach WhatsApp. */
    private boolean skippedInTestMode(WhatsAppBinding binding) {
        if (connectionForTest != null || !Play.runningInTestMode()) return false;
        EventLogger.info(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                "WhatsApp-Web connection for binding %s skipped in test mode".formatted(bindingId));
        return true;
    }

    /** Build the connection seed shared by connect/resume: a per-binding protobuf
     *  serializer + a stable session UUID. {@code webBuilder().newConnection(uuid)}
     *  yields a {@link it.auties.whatsapp.api.WebOptionsBuilder} the caller turns
     *  into a paired/unpaired {@link Whatsapp}. */
    private WebOptionsBuilder builder(WhatsAppBinding binding) {
        var serializer = ControllerSerializer.toProtobuf(sessionDir());
        return Whatsapp.webBuilder()
                .serializer(serializer)
                .newConnection(sessionUuid())
                .name(sessionName(binding))
                .errorHandler(errorHandler(binding));
    }

    private void wireListeners(Whatsapp wa) {
        wa.addLoggedInListener(_ -> onLoggedIn());
        wa.addNewChatMessageListener(this::onNewChatMessage);
        wa.addDisconnectedListener(this::onDisconnected);
    }

    private void onLoggedIn() {
        var wa = whatsapp;
        if (wa == null) return;
        var jid = wa.store().jid().orElse(null);
        if (jid != null) loggedInAs(jid);
    }

    private void loggedInAs(Jid jid) {
        this.pairedJid = jid;
        persistPairedJid(jid.toString());
        EventLogger.info(LOG_CATEGORY, null, LOG_SOURCE,
                "WhatsApp-Web paired for binding %s as %s".formatted(bindingId, jid));
        WhatsAppCobaltRunner.sessionConnected(bindingId);
    }

    /** Inbound seam: cache the live object, parse, hand to the shared dispatcher.
     *  Re-reads the binding in a Tx so the dispatcher works against a fresh row
     *  (owner/enabled may have changed since connect). */
    public void onNewChatMessage(ChatMessageInfo info) {
        try {
            if (info == null) return;
            // JCLAW-450: Cobalt syncs the paired account's OWN sent messages back as inbound
            // (fromMe=true, from=pairedJid); kept, the bot's reply re-enters the pipeline and
            // loops unbounded. Drop before caching.
            if (info.fromMe()) return;
            if (info.id() != null) {
                recentMessages.put(info.id(), info);
            }
            var msg = WhatsAppCobaltParser.parse(info, botJid());
            if (msg == null) return;
            var binding = Tx.run(() -> {
                WhatsAppBinding b = WhatsAppBinding.findById(bindingId);
                return (b == null || !b.enabled) ? null : b;
            });
            if (binding == null) return;
            WhatsAppInbound.dispatchMessage(binding, msg);
        } catch (Exception e) {
            EventLogger.error(LOG_CATEGORY, null, LOG_SOURCE,
                    "WhatsApp-Web inbound parse/dispatch error for binding %s: %s"
                            .formatted(bindingId, e.getMessage()));
        }
    }

    /**
     * React to a disconnect. Cobalt reconnects transient drops itself; we only
     * act on the terminal reasons:
     * <ul>
     *   <li>{@link DisconnectReason#LOGGED_OUT} — the session is invalid (the user
     *       unlinked the device). Clear {@code pairedJid} so the card shows
     *       "needs re-pair"; the runner's next reconcile re-opens with a QR.</li>
     *   <li>{@link DisconnectReason#BANNED} — the number was banned. Disable the
     *       binding so we stop hammering a dead account.</li>
     *   <li>{@link DisconnectReason#DISCONNECTED} / {@link DisconnectReason#RECONNECTING}
     *       — transient; log only, Cobalt handles it.</li>
     * </ul>
     */
    void onDisconnected(DisconnectReason reason) {
        switch (reason) {
            case LOGGED_OUT -> {
                this.pairedJid = null;
                persistPairedJid(null);
                EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                        "WhatsApp-Web binding %s logged out; awaiting re-pair".formatted(bindingId));
            }
            case BANNED -> {
                disableBinding();
                EventLogger.error(LOG_CATEGORY, null, LOG_SOURCE,
                        "WhatsApp-Web binding %s BANNED; disabled".formatted(bindingId));
            }
            case RECONNECTING, DISCONNECTED -> EventLogger.info(LOG_CATEGORY, null, LOG_SOURCE,
                    "WhatsApp-Web binding %s %s".formatted(bindingId, reason));
        }
    }

    private void persistPairedJid(@Nullable String jid) {
        try {
            Tx.run(() -> {
                WhatsAppBinding b = WhatsAppBinding.findById(bindingId);
                if (b != null) {
                    b.pairedJid = jid;
                    b.save();
                }
            });
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "Failed to persist pairedJid for binding %s: %s".formatted(bindingId, e.getMessage()));
        }
    }

    private void disableBinding() {
        try {
            Tx.run(() -> {
                WhatsAppBinding b = WhatsAppBinding.findById(bindingId);
                if (b != null) {
                    b.enabled = false;
                    b.save();
                }
            });
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "Failed to disable banned binding %s: %s".formatted(bindingId, e.getMessage()));
        }
    }

    /** Per-binding session directory under {@link #SESSION_ROOT_PROPERTY}. Public for the
     *  default-package test seam. */
    public Path sessionDir() {
        return sessionDir(bindingId);
    }

    static Path sessionDir(Long bindingId) {
        var root = Path.of(Play.configuration.getProperty(SESSION_ROOT_PROPERTY, DEFAULT_SESSION_ROOT));
        var base = root.isAbsolute() ? root
                : Play.applicationPath.toPath().resolve(root);
        return base.resolve(String.valueOf(bindingId));
    }

    /** Deterministic per-binding session UUID so resume always finds the same
     *  serialized store. Public for the default-package test seam. */
    public UUID sessionUuid() {
        return UUID.nameUUIDFromBytes(
                (NAMESPACE + ":" + bindingId).getBytes(StandardCharsets.UTF_8));
    }

    private String sessionName(WhatsAppBinding binding) {
        var agent = agentName(binding);
        return agent != null ? "JClaw-" + agent : "JClaw-" + bindingId;
    }

    private static @Nullable String agentName(WhatsAppBinding binding) {
        return binding != null && binding.agent != null ? binding.agent.name : null;
    }
}
