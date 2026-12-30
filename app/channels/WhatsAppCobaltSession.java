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
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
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

    /** Bound only by {@link #callWithConnectionForTest}: the stand-in, and the bindings it has stood in for. */
    private static final ScopedValue<StandIn> STAND_IN = ScopedValue.newInstance();
    /** bindingId → the stand-in of the {@link #callWithConnectionForTest} still running that first reached it, so a
     *  connection opened for that binding on another thread, as a request's or a retry's, reaches it too. */
    private static final Map<Long, ConnectionForTest> STAND_INS = new ConcurrentHashMap<>();

    /** bindingId → its session's serializer, one per binding for the process: Cobalt hands back its existing instance
     *  for a session id, which keeps the serializer it was first built with. */
    private static final Map<Long, WhatsAppSessionSerializer> SERIALIZERS = new ConcurrentHashMap<>();

    private record StandIn(ConnectionForTest connection, Set<Long> bindings) {}

    /** Cobalt instances whose listeners are on. Cobalt hands every connection for one session id the instance it built
     *  first, even after that one's close, so wiring each connection would run every listener once more per attempt. */
    private static final Set<Whatsapp> WIRED = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    /** Stable namespace so a binding id maps to the same session UUID every run. */
    private static final UUID NAMESPACE =
            UUID.fromString("7f1d3c0a-0000-4000-8000-000000000001");

    /** Bound on the recent-message cache used to resolve a message id back to its
     *  live {@link ChatMessageInfo} (for media download / reactions). Inbound
     *  media is downloaded immediately after receipt, so a small window suffices. */
    static final int RECENT_MESSAGE_CACHE_SIZE = 256;

    private final Long bindingId;
    private volatile @Nullable Whatsapp whatsapp;
    private volatile @Nullable Jid pairedJid;
    /** The unpaired connection now open, which every code for the binding counts for. */
    private volatile @Nullable Attempt attempt;
    /** Where the binding's codes go while an attempt is open: the runner's store for the QR endpoint. */
    private volatile @Nullable Consumer<String> qrConsumer;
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
    }

    /** What a test puts in place of an unpaired Cobalt connection, given what that connection would have been given. */
    @FunctionalInterface
    public interface ConnectionForTest {
        /** Returns the Cobalt instance that stands for the connection, whose listeners the session wires, or null. */
        @Nullable Whatsapp connect(Pairing pairing);
    }

    /**
     * An unpaired connection's inputs: its session folder, the handler each pairing code goes to, the error handler
     * the builder sets, and the login Cobalt would report.
     */
    public record Pairing(Path sessionDir, QrHandler qrHandler, ErrorHandler errorHandler, Consumer<Jid> loggedIn) {}

    /**
     * Test-only: every unpaired connection opened inside {@code body} goes to {@code connection} instead of Cobalt, and
     * so does every later one for the same binding until {@code body} returns, on any thread, as Cobalt's own instance
     * outlives the session that built it. Outside one, a session in test mode connects nowhere.
     */
    public static <T> T callWithConnectionForTest(ConnectionForTest connection, Supplier<T> body) {
        var standIn = new StandIn(connection, ConcurrentHashMap.newKeySet());
        try {
            return ScopedValue.where(STAND_IN, standIn).call(body::get);
        } finally {
            standIn.bindings().forEach(id -> STAND_INS.remove(id, connection));
        }
    }

    private @Nullable ConnectionForTest standIn() {
        if (!STAND_IN.isBound()) return STAND_INS.get(bindingId);
        var standIn = STAND_IN.get();
        standIn.bindings().add(bindingId);
        STAND_INS.put(bindingId, standIn.connection());
        return standIn.connection();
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
     * reconnects once, and if that gets none either, it closes and tells the runner. On successful login the paired
     * JID is captured and persisted to {@code binding.pairedJid}. Cobalt hands a retry, or a later session's attempt,
     * the instance it built first, with that one's QR handler, listeners and keys, so the retry reuses the connection,
     * and codes and logins reach whichever session the runner holds for the binding, not the one that built it.
     */
    public void connect(WhatsAppBinding binding, Consumer<String> qrConsumer) {
        if (skippedInTestMode(binding)) return;
        this.qrConsumer = qrConsumer;
        pair(binding, false);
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
        if (standIn() != null) {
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
            var wa = registered.orElseThrow();
            wireListeners(bindingId, wa);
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
    public CompletableFuture<Void> disconnect() {
        Whatsapp wa;
        synchronized (this) {
            closed = true;
            attempt = null;
            wa = whatsapp;
            whatsapp = null;
        }
        return closeCobalt(wa);
    }

    private CompletableFuture<Void> closeCobalt(@Nullable Whatsapp wa) {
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

    /** Removes a deleted binding's session folder once {@code closing}, its session's close, and {@code writes}, its
     *  writes under way, have finished. */
    static void removeSessionDir(Long bindingId, CompletableFuture<?> closing, CompletableFuture<Void> writes) {
        awaitClose(bindingId, CompletableFuture.allOf(closing, writes));
        try {
            AtomicDirSwap.deleteRecursive(sessionDir(bindingId));
        } catch (IOException e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "WhatsApp-Web session folder of deleted binding %s not removed: %s".formatted(bindingId,
                            e.getMessage()));
        }
    }

    // --- internals ---

    private synchronized void pair(WhatsAppBinding binding, boolean retry) {
        // A retry runs on a thread of its own, which a test's stand-in may no longer reach.
        if (closed || skippedInTestMode(binding)) return;
        var current = new Attempt(retry);
        attempt = current;
        try {
            AtomicDirSwap.deleteRecursive(sessionDir());
            var qrHandler = qrHandler(bindingId);
            var standIn = standIn();
            if (standIn != null) {
                var id = bindingId;
                var wa = standIn.connect(new Pairing(sessionDir(), qrHandler, errorHandler(binding),
                        jid -> toCurrent(id, s -> s.loggedInAs(jid))));
                if (wa != null) {
                    wireListeners(bindingId, wa);
                    this.whatsapp = wa;
                }
            } else {
                var wa = builder(binding).unregistered(qrHandler);
                wireListeners(bindingId, wa);
                this.whatsapp = wa;
                wa.connect();
            }
            EventLogger.info(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                    "WhatsApp-Web pairing started for binding %s".formatted(bindingId));
        } catch (Exception e) {
            EventLogger.error(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                    "WhatsApp-Web connect failed for binding %s: %s".formatted(bindingId, e.getMessage()));
        } finally {
            // Also after a failed connect, so it too reaches the retry and the give-up.
            int timeoutMs = PlayConfig.intAtLeast(PAIRING_TIMEOUT_PROPERTY, 1, DEFAULT_PAIRING_TIMEOUT_MS);
            RetryScheduler.schedule(() -> {
                noCodeYet(binding, current, timeoutMs);
                return null;
            }, timeoutMs).whenComplete((_, failure) -> {
                if (failure != null) {
                    EventLogger.error(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                            "WhatsApp-Web pairing wait failed for binding %s: %s".formatted(bindingId, failure));
                }
            });
        }
    }

    /**
     * On the scheduler once an attempt's wait is over: unless a code or a login came, reconnect once, then give up.
     * Both run on a virtual thread, as they wait on Cobalt and the runner while the scheduler's one thread serves all.
     */
    private void noCodeYet(WhatsAppBinding binding, Attempt waited, int timeoutMs) {
        if (attempt != waited || waited.answered || pairedJid != null) return;
        if (!waited.retry) {
            Thread.ofVirtual().name("whatsapp-pairing-retry-" + bindingId)
                    .start(() -> reconnect(binding, waited, timeoutMs));
        } else {
            Thread.ofVirtual().name("whatsapp-pairing-give-up-" + bindingId).start(() -> giveUp(binding, waited));
        }
    }

    /** Whether {@code waited} is still the open attempt, with no code and no login. Call holding this. */
    private boolean stillSilent(Attempt waited) {
        return !closed && attempt == waited && !waited.answered && pairedJid == null;
    }

    private void reconnect(WhatsAppBinding binding, Attempt silent, int timeoutMs) {
        Whatsapp old;
        synchronized (this) {
            if (!stillSilent(silent)) return;
            // No attempt is open while the silent connection closes, so a code it sends meanwhile counts for none.
            attempt = null;
            old = whatsapp;
            whatsapp = null;
        }
        EventLogger.warn(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                "WhatsApp sent no pairing code for binding %s in %s; reconnecting once"
                        .formatted(bindingId, timeoutMs % 1000 == 0 ? timeoutMs / 1000 + " s" : timeoutMs + " ms"));
        // Cobalt hands the retry this same instance, so its close finishes before the retry's connect reopens it.
        awaitClose(bindingId, closeCobalt(old));
        pair(binding, true);
    }

    private void giveUp(WhatsAppBinding binding, Attempt silent) {
        Whatsapp wa;
        synchronized (this) {
            if (!stillSilent(silent)) return;
            closed = true;
            attempt = null;
            wa = whatsapp;
            whatsapp = null;
        }
        EventLogger.warn(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                "WhatsApp sent no pairing code for binding %s after a retry".formatted(bindingId));
        WhatsAppCobaltRunner.noPairingCode(bindingId, this);
        closeCobalt(wa);
    }

    /** The raw reference: QrHandler.toString's terminal drawing is too big for the panel's QR encoder. Keyed by binding
     *  alone, as the instance that holds the handler outlives the session that made it. */
    private static QrHandler qrHandler(Long bindingId) {
        return QrHandler.toPlainString(qr -> {
            if (qr != null) toCurrent(bindingId, s -> s.codeArrived(qr));
        });
    }

    private synchronized void codeArrived(String qr) {
        var current = attempt;
        var consumer = qrConsumer;
        if (current == null || consumer == null) return;
        current.answered = true;
        consumer.accept(qr);
    }

    /** Runs {@code action} on the session the runner holds for the binding now, if any. */
    private static void toCurrent(Long bindingId, Consumer<WhatsAppCobaltSession> action) {
        var session = WhatsAppCobaltRunner.session(bindingId);
        if (session != null) action.accept(session);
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
        if (!Play.runningInTestMode() || standIn() != null) return false;
        EventLogger.info(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                "WhatsApp-Web connection for binding %s skipped in test mode".formatted(bindingId));
        return true;
    }

    /** Build the connection seed shared by connect/resume: a per-binding protobuf
     *  serializer + a stable session UUID. {@code webBuilder().newConnection(uuid)}
     *  yields a {@link it.auties.whatsapp.api.WebOptionsBuilder} the caller turns
     *  into a paired/unpaired {@link Whatsapp}. */
    private WebOptionsBuilder builder(WhatsAppBinding binding) {
        return Whatsapp.webBuilder()
                .serializer(serializer(bindingId))
                .newConnection(sessionUuid())
                .name(sessionName(binding))
                .errorHandler(errorHandler(binding));
    }

    /** Test-only: what {@link #connect} and {@link #resume} build a real connection from. Opens none, but making it
     *  writes the session's first keys to {@link #sessionDir()}. */
    public WebOptionsBuilder builderForTest(WhatsAppBinding binding) {
        return builder(binding);
    }

    private static void wireListeners(Long bindingId, Whatsapp wa) {
        if (!WIRED.add(wa)) return;
        wa.addLoggedInListener(w -> toCurrent(bindingId, s -> s.onLoggedIn(w)));
        wa.addNewChatMessageListener(info -> toCurrent(bindingId, s -> s.onNewChatMessage(info)));
        wa.addDisconnectedListener(reason -> toCurrent(bindingId, s -> s.onDisconnected(reason)));
    }

    private void onLoggedIn(Whatsapp wa) {
        var jid = wa.store().jid().orElse(null);
        if (jid != null) loggedInAs(jid);
    }

    private void loggedInAs(Jid jid) {
        synchronized (this) {
            this.pairedJid = jid;
        }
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
     *       "needs re-pair". The session stays in the runner's handles, so no reconcile re-opens it:
     *       disabling and re-enabling the binding, or a restart, pairs again.</li>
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
            // Cobalt's enum, so a bump can add a reason, which a statement without default would ignore in silence.
            default -> EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "WhatsApp-Web binding %s disconnected for a reason JClaw does not handle: %s".formatted(bindingId, reason));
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
        // A blank root would resolve to the application root itself, whose <id> folder pair() deletes.
        var configured = Play.configuration.getProperty(SESSION_ROOT_PROPERTY);
        var root = Path.of(configured == null || configured.isBlank() ? DEFAULT_SESSION_ROOT : configured.trim());
        var base = root.isAbsolute() ? root
                : Play.applicationPath.toPath().resolve(root);
        return base.resolve(String.valueOf(bindingId));
    }

    /** The serializer Cobalt writes a binding's session through. Public for the default-package test seam. */
    public static ControllerSerializer serializer(Long bindingId) {
        return SERIALIZERS.computeIfAbsent(bindingId, id -> new WhatsAppSessionSerializer(sessionDir(id)));
    }

    /** After a binding's delete: Cobalt writes nothing more for it; the result completes once its writes under way
     *  have finished. */
    static CompletableFuture<Void> stopWriting(Long bindingId) {
        var serializer = SERIALIZERS.remove(bindingId);
        return serializer == null ? CompletableFuture.completedFuture(null) : serializer.stopWriting();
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
