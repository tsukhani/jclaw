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
import utils.VirtualThreads;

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
 *   <li>{@link #connect(WhatsAppBinding)} — an UNPAIRED binding: builds
 *       {@code unregistered(QrHandler)} and keeps the latest QR string it emits as
 *       {@link #pendingQr()}, for {@code WhatsAppQrController}.</li>
 *   <li>{@link #resume(WhatsAppBinding, Whatsapp)} — an already-paired binding: builds
 *       {@code registered()} and reconnects without a QR.</li>
 * </ul>
 *
 * <p><b>When a session ends.</b> Cobalt 0.0.10 reconnects by itself after some drops, but gives up, telling no
 * listener, once a connect or reconnect fails or WhatsApp closes the connection, and the ends it does report all carry
 * the reason {@link DisconnectReason#DISCONNECTED}. So the session judges for itself (JF-45): from its connect's result,
 * from looks at the connection every {@link #CONNECTION_CHECK_PROPERTY}, and from Cobalt deleting the stored session, its
 * one sign that WhatsApp unlinked the device. A paired session that has ended is {@link #isTerminated()}, and the runner
 * opens another in its place; an unpaired one closes, and the panel's Pair starts the next.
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

    /** The Play setting for how often a session looks at its connection; one found down at two looks in a row has ended. */
    static final String CONNECTION_CHECK_PROPERTY = "whatsapp.cobalt.connectionCheckMs";
    private static final int DEFAULT_CONNECTION_CHECK_MS = 30_000;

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
    /** The account this session has logged in as, null until it has. */
    private volatile @Nullable Jid pairedJid;
    /** The unpaired connection now open, which every code for the binding counts for. */
    private volatile @Nullable Attempt attempt;
    private volatile @Nullable String pendingQr;
    private volatile boolean terminated;
    // The rest is guarded by this.
    /** Set once the runner closes the session, so a reconnect already under way opens nothing. */
    private boolean closed;
    /** Whether the session is a linked device's: it resumed a stored session, or has logged in. */
    private boolean linked;
    /** Set as the session's end begins, ahead of {@link #terminated}, which waits for the clearing up. */
    private boolean ending;
    private boolean watching;
    private boolean downAtLastLook;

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

    /** What a test puts in place of a binding's Cobalt connections. */
    @FunctionalInterface
    public interface ConnectionForTest {
        /** An unpaired connection, given what Cobalt's would have been given. Returns the Cobalt instance that stands for
         *  it, whose listeners the session wires, or null. */
        @Nullable Whatsapp connect(Pairing pairing);

        /** The instance Cobalt builds from the binding's stored session, or null when none is stored. */
        default @Nullable Whatsapp stored() {
            return null;
        }

        /** Connects an instance {@link #stored} gave, as {@link Whatsapp#connect} does: the result fails when the
         *  connection cannot be opened and completes once it logs in. */
        default CompletableFuture<Whatsapp> resume(Whatsapp whatsapp) {
            return new CompletableFuture<>();
        }
    }

    /**
     * An unpaired connection's inputs: its session folder, the handler each pairing code goes to, the error handler
     * the builder sets, and the login Cobalt would report.
     */
    public record Pairing(Path sessionDir, QrHandler qrHandler, ErrorHandler errorHandler, Consumer<Jid> loggedIn) {}

    /**
     * Test-only: every connection opened inside {@code body} goes to {@code connection} instead of Cobalt, and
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

    /** True once the session has ended and waits for the runner to put another in its place, unless Cobalt logs it in
     *  again first. */
    public boolean isTerminated() {
        return terminated;
    }

    /** The latest pairing code, or null when there is none to scan: a code is good only on the connection it came on. */
    @Nullable String pendingQr() {
        var wa = whatsapp;
        return wa == null || wa.isConnected() ? pendingQr : null;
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
     * finds there and then hangs with no code. The latest pairing reference Cobalt emits is {@link #pendingQr()}. With
     * no code within {@link #PAIRING_TIMEOUT_PROPERTY}, the session reconnects once, and if that gets none either, it
     * closes and tells the runner. On successful login the paired JID is captured and persisted to {@code
     * binding.pairedJid}. Cobalt hands a retry, or a later session's attempt, the instance it built first, with that
     * one's QR handler, listeners and keys, so the retry reuses the connection, and codes and logins reach whichever
     * session the runner holds for the binding, not the one that built it.
     */
    public void connect(WhatsAppBinding binding) {
        if (skippedInTestMode(binding)) return;
        pair(binding, false);
    }

    /**
     * Resume an already-paired binding without a QR, on {@code predecessor}, the instance of the session this one replaces,
     * or on one Cobalt builds from the stored session. A second instance beside a predecessor would leave two writing one
     * folder, the old keys over the new. If Cobalt has no serialized session on disk for this binding (e.g. the
     * {@code pairedJid} is persisted but the data dir was wiped), {@code registered()} is empty — we fall back to
     * {@link #connect} so a fresh QR surfaces and the operator can re-pair, rather than silently doing nothing.
     */
    public void resume(WhatsAppBinding binding, @Nullable Whatsapp predecessor) {
        if (skippedInTestMode(binding)) return;
        try {
            var standIn = standIn();
            var wa = predecessor;
            if (wa == null) wa = standIn != null ? standIn.stored() : builder(binding).registered().orElse(null);
            if (wa == null) {
                EventLogger.warn(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                        "No stored WhatsApp-Web session for binding %s; falling back to QR re-pair".formatted(bindingId));
                connect(binding);
                return;
            }
            wireListeners(bindingId, wa);
            synchronized (this) {
                linked = true;
                whatsapp = wa;
            }
            var connecting = standIn != null ? standIn.resume(wa) : wa.connect();
            EventLogger.info(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                    "WhatsApp-Web session resuming for binding %s".formatted(bindingId));
            connecting.whenComplete((_, failure) -> {
                if (failure != null) connectFailed(failure);
            });
            watch();
        } catch (Exception e) {
            connectFailed(e);
        }
    }

    /** Close the socket without invalidating the stored session (so a later session's
     *  {@link #resume} reconnects), and open nothing more. Best-effort; never throws. Returns Cobalt's close, done
     *  once its socket is closed, or a completed future when there was nothing to close. */
    public CompletableFuture<Void> disconnect() {
        return closeCobalt(handOver());
    }

    /** Ends this session's part for good and returns its Cobalt instance, still as it was, or null when it has none or the
     *  binding's next session must start from a new one. */
    synchronized @Nullable Whatsapp handOver() {
        closed = true;
        attempt = null;
        pendingQr = null;
        var wa = whatsapp;
        whatsapp = null;
        return wa;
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
            wa = handOver();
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
        if (current == null) return;
        current.answered = true;
        pendingQr = qr;
        watch();
    }

    /** Starts the looks at the connection, unless they are under way. */
    private synchronized void watch() {
        if (watching || closed || ending) return;
        watching = true;
        lookLater();
    }

    private void lookLater() {
        BotConnector.later("whatsapp-connection-check-" + bindingId,
                PlayConfig.intAtLeast(CONNECTION_CHECK_PROPERTY, 1, DEFAULT_CONNECTION_CHECK_MS), this::look);
    }

    /** Down at one look, the connection may be Cobalt's to bring back; down at the next as well, it is not coming back. */
    private void look() {
        boolean down = !isConnected();
        boolean lost;
        synchronized (this) {
            if (closed || ending) {
                watching = false;
                return;
            }
            lost = down && downAtLastLook;
            downAtLastLook = down;
            watching = !lost;
            if (watching) lookLater();
        }
        if (lost) lost();
        else if (!down && pairedJid != null) WhatsAppCobaltRunner.sessionStaysUp(bindingId, this);
    }

    private void lost() {
        boolean paired;
        Whatsapp left = null;
        synchronized (this) {
            if (closed || ending) return;
            paired = linked;
            if (!paired) {
                left = handOver();
            } else {
                ending = true;
                // One that never logged in may be stuck in its handshake, where Cobalt ignores every later connect.
                if (pairedJid == null) {
                    left = whatsapp;
                    whatsapp = null;
                }
            }
        }
        if (paired) {
            if (left != null) leaveBehind(left);
            ended("its connection was lost");
        } else {
            // Opens no other: a code nobody scans lapses each time, and each one costs WhatsApp a connection.
            WhatsAppCobaltRunner.pairingCodeLapsed(bindingId, this);
            closeCobalt(left);
        }
    }

    /** From a resume's connect, on Cobalt's thread. Cobalt does not try it again. */
    private void connectFailed(Throwable failure) {
        synchronized (this) {
            if (closed || ending) return;
            ending = true;
            terminated = true;
        }
        VirtualThreads.startUnbound("whatsapp-connect-failed-" + bindingId,
                () -> ended("it could not connect: " + BotConnector.rootText(failure)));
    }

    /**
     * WhatsApp unlinked the device, refused its keys or banned the number, on Cobalt's thread, which Cobalt may interrupt,
     * so the database is left to another. A pairing refused this way has its own retry and give-up, and a replacement for
     * each would never end.
     */
    private void unlinked() {
        Whatsapp wa;
        synchronized (this) {
            if (closed || ending || !linked) return;
            ending = true;
            wa = whatsapp;
            whatsapp = null;
        }
        VirtualThreads.startUnbound("whatsapp-unlinked-" + bindingId, () -> {
            if (wa != null) leaveBehind(wa);
            persistPairedJid(null);
            ended("WhatsApp unlinked the device or banned the number");
        });
    }

    private void ended(String why) {
        synchronized (this) {
            // Closed, or logged in again, since.
            if (closed || !ending) return;
            terminated = true;
        }
        WhatsAppCobaltRunner.sessionEnded(bindingId, this, why);
    }

    /** Makes the binding's next connection start from a new Cobalt instance: {@code wa} writes nothing more, and Cobalt
     *  forgets it, which it otherwise does only in its own disconnected listener, on a close it may never see. */
    private void leaveBehind(Whatsapp wa) {
        awaitClose(bindingId, stopWriting(bindingId));
        for (var listener : wa.store().listeners()) {
            listener.onDisconnected(DisconnectReason.DISCONNECTED);
        }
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
        wa.addLoggedInListener(w -> loggedIn(bindingId, w));
        wa.addNewChatMessageListener(info -> toCurrent(bindingId, s -> s.onNewChatMessage(info)));
        wa.addDisconnectedListener(reason -> toCurrent(bindingId, s -> s.onDisconnected(reason)));
    }

    /** Closes a connection that logs in once the binding has none or another: two of one device make WhatsApp close each
     *  in turn, and Cobalt reconnect it, without end. */
    private static void loggedIn(Long bindingId, Whatsapp wa) {
        var session = WhatsAppCobaltRunner.session(bindingId);
        if (session == null || !session.takesLoginOf(wa)) {
            var _ = wa.disconnect();
            return;
        }
        wa.store().jid().ifPresent(session::loggedInAs);
    }

    private synchronized boolean takesLoginOf(Whatsapp wa) {
        return !closed && (whatsapp == wa || (whatsapp == null && !ending));
    }

    private void loggedInAs(Jid jid) {
        synchronized (this) {
            pairedJid = jid;
            pendingQr = null;
            linked = true;
            ending = false;
            terminated = false;
            downAtLastLook = false;
            watch();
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
     * React to what Cobalt says of a disconnect. Cobalt 0.0.10 says {@link DisconnectReason#DISCONNECTED} of every one it
     * reports, whether it is reconnecting, WhatsApp unlinked the device or the connection is gone, so that reason only gets
     * a log line, and the looks at the connection decide. The others are for a Cobalt that gives them:
     * <ul>
     *   <li>{@link DisconnectReason#LOGGED_OUT} — the device was unlinked.</li>
     *   <li>{@link DisconnectReason#BANNED} — the number was banned. Disable the
     *       binding so we stop hammering a dead account.</li>
     * </ul>
     */
    void onDisconnected(DisconnectReason reason) {
        switch (reason) {
            case LOGGED_OUT -> unlinked();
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
        return SERIALIZERS.computeIfAbsent(bindingId, id -> new WhatsAppSessionSerializer(sessionDir(id),
                () -> toCurrent(id, WhatsAppCobaltSession::unlinked)));
    }

    /** Every Cobalt instance the binding has had so far writes nothing more for it; the result completes once their writes
     *  under way have finished. */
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
