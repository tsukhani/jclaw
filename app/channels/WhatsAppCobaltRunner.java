package channels;

import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import services.Tx;
import utils.RetryScheduler;

import java.time.Duration;
import java.util.HashSet;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * WhatsApp-Web (Cobalt) connection runner (JCLAW-449). The direct analog of
 * {@link SlackSocketModeRunner}: an idempotent {@link #reconcile()} (called at boot
 * by {@code ChannelRunnerJob} and after every binding CRUD) opens a
 * {@link WhatsAppCobaltSession} for each enabled {@code WHATSAPP_WEB} binding and
 * closes the sessions whose binding vanished or was disabled; {@link #stop()} closes
 * them all at shutdown.
 *
 * <p>Unlike Slack's app-token model there's no per-binding secret to rotate on —
 * a WhatsApp-Web binding is identified solely by its id and pairs lazily via QR —
 * so the ACTIVE set is keyed on binding id alone. A binding the runner has never
 * seen is opened with {@link WhatsAppCobaltSession#resume} when it has a
 * {@code pairedJid}, else {@link WhatsAppCobaltSession#connect} (QR pairing);
 * resume falls back to a QR when nothing is on disk.
 *
 * <p>The latest pending QR string per binding is exposed via
 * {@link #pendingQr(Long)} so {@link controllers.WhatsAppQrController} can return it
 * to the pairing UI without reaching into a session.
 */
public final class WhatsAppCobaltRunner {

    private static final String LOG_CATEGORY = "channel";
    private static final String LOG_SOURCE = "whatsapp";

    /** bindingId → live session. The presence of a key means "active". */
    private static final ConcurrentHashMap<Long, WhatsAppCobaltSession> HANDLES = new ConcurrentHashMap<>();
    /** bindingId → latest QR string awaiting a scan (cleared when the session closes). */
    private static final ConcurrentHashMap<Long, String> PENDING_QR = new ConcurrentHashMap<>();
    /** bindingId → why pairing stopped without a code, for the panel; cleared with {@link #PENDING_QR}. */
    private static final ConcurrentHashMap<Long, String> PAIRING_PROBLEMS = new ConcurrentHashMap<>();

    private static final String NO_PAIRING_CODE = "WhatsApp sent no pairing code. Close this panel and pair again in a "
            + "few minutes; WhatsApp may be limiting new connections.";

    /** How long a send held for a session that is still connecting waits before it is given up (JF-278). */
    public static final Duration CONNECT_WAIT = Duration.ofMinutes(2);

    /** A held send and what runs if it is never sent; whichever claims it first runs, and only once. */
    private record Held(Runnable send, Runnable expire, AtomicBoolean claimed) {
        boolean claim() {
            return claimed.compareAndSet(false, true);
        }
    }

    /** bindingId → sends waiting for that binding's session to log in. */
    private static final ConcurrentHashMap<Long, Queue<Held>> HELD = new ConcurrentHashMap<>();

    /** {@link #whenConnected(Long, Runnable, Runnable, Duration)} with {@link #CONNECT_WAIT}. */
    public static void whenConnected(Long bindingId, Runnable send, Runnable expire) {
        whenConnected(bindingId, send, expire, CONNECT_WAIT);
    }

    /**
     * Runs {@code send} once the binding's session is connected: now if it is, otherwise when the session logs in,
     * on a thread of its own. If that does not happen within {@code wait}, {@code expire} runs instead. Returns at
     * once, so a boot that holds a send is not slowed by it.
     */
    public static void whenConnected(Long bindingId, Runnable send, Runnable expire, Duration wait) {
        if (connected(bindingId)) {
            send.run();
            return;
        }
        var held = new Held(send, expire, new AtomicBoolean());
        HELD.computeIfAbsent(bindingId, _ -> new ConcurrentLinkedQueue<>()).add(held);
        RetryScheduler.schedule(() -> {
            if (held.claim()) {
                var queue = HELD.get(bindingId);
                if (queue != null) queue.remove(held);
                expire.run();
            }
            return null;
        }, wait.toMillis());
        // A login between the check above and the add would otherwise leave this send to expire.
        if (connected(bindingId)) sessionConnected(bindingId);
    }

    /** From the session's logged-in listener: starts every send held for the binding. */
    public static void sessionConnected(Long bindingId) {
        var queue = HELD.get(bindingId);
        if (queue == null) return;
        for (Held held; (held = queue.poll()) != null; ) {
            if (held.claim()) Thread.ofVirtual().name("whatsapp-held-send-" + bindingId).start(held.send());
        }
    }

    private static boolean connected(Long bindingId) {
        var session = HANDLES.get(bindingId);
        return session != null && session.isConnected();
    }

    private WhatsAppCobaltRunner() {}

    /**
     * Reconcile live sessions against the desired set
     * ({@link WhatsAppBinding#findAllEnabledByTransport} for {@code WHATSAPP_WEB}):
     * close sessions whose binding vanished or was disabled, open new ones.
     * Synchronized so concurrent admin saves don't race, exactly like
     * {@link SlackSocketModeRunner#reconcile()}.
     */
    public static void reconcile() {
        reconcileUnless(EventLogger::isShuttingDown);
    }

    /** {@link #reconcile}, unless {@code stopping} says a stop has begun: checked under the lock {@link #stop}
     *  takes, so a boot start that loses the race to a stop starts nothing (JF-277). */
    public static synchronized void reconcileUnless(BooleanSupplier stopping) {
        if (stopping.getAsBoolean()) return;
        var desired = Tx.run(() -> WhatsAppBinding.findAllEnabledByTransport(WhatsAppTransport.WHATSAPP_WEB));
        var desiredIds = desired.stream().map(b -> b.id).collect(Collectors.toUnmodifiableSet());
        // A given-up binding has no session for unregister to find.
        PAIRING_PROBLEMS.keySet().retainAll(desiredIds);

        for (var bindingId : new HashSet<>(HANDLES.keySet())) {
            if (!desiredIds.contains(bindingId)) {
                unregister(bindingId);
            }
        }
        for (var target : desired) {
            if (!HANDLES.containsKey(target.id)) {
                register(target);
            }
        }
    }

    /** Close all live sessions. Safe to call at app shutdown. */
    public static synchronized void stop() {
        for (var bindingId : new HashSet<>(HANDLES.keySet())) {
            unregister(bindingId);
        }
        PENDING_QR.clear();
        PAIRING_PROBLEMS.clear();
    }

    /** Test/admin introspection: binding ids with a live session. */
    public static Set<Long> activeBindingIds() {
        return new HashSet<>(HANDLES.keySet());
    }

    /** The latest pending QR string for a binding (awaiting a scan), or null when
     *  none is pending (not yet generated, or the session closed). */
    public static @Nullable String pendingQr(Long bindingId) {
        return PENDING_QR.get(bindingId);
    }

    /** Why the binding's pairing stopped without a code, or null while none has. */
    public static @Nullable String pairingProblem(Long bindingId) {
        return PAIRING_PROBLEMS.get(bindingId);
    }

    /**
     * From a session that has closed because its reconnect got no code either: the panel says so, and nothing retries
     * on its own until the panel's Pair, or the next {@link #reconcile}, starts a new attempt.
     */
    static synchronized void noPairingCode(Long bindingId, WhatsAppCobaltSession session) {
        if (!HANDLES.remove(bindingId, session)) return;
        PENDING_QR.remove(bindingId);
        PAIRING_PROBLEMS.put(bindingId, NO_PAIRING_CODE);
    }

    /**
     * The panel's Pair: starts a new attempt for an enabled WhatsApp-Web binding that has no live session and is
     * unpaired, or whose pairing gave up (a paired one whose resume fell back to pairing), and returns whether it
     * started one. A binding with a live session is left alone, so opening the panel during an attempt never stacks a
     * second connection on it.
     */
    public static synchronized boolean pairAgain(WhatsAppBinding binding) {
        boolean paired = binding.pairedJid != null && !binding.pairedJid.isBlank();
        if (EventLogger.isShuttingDown()
                || binding.transport != WhatsAppTransport.WHATSAPP_WEB
                || !binding.enabled
                || (paired && !PAIRING_PROBLEMS.containsKey(binding.id))
                || HANDLES.containsKey(binding.id)) {
            return false;
        }
        register(binding);
        return true;
    }

    /**
     * After a binding's delete: stops Cobalt writing its session, closes the session and, once the close and the
     * writes under way have finished, removes its session folder, so a deleted binding's linked-device keys do not
     * stay on disk.
     */
    public static void deleted(Long bindingId) {
        var writes = WhatsAppCobaltSession.stopWriting(bindingId);
        CompletableFuture<?> closing;
        synchronized (WhatsAppCobaltRunner.class) {
            closing = unregister(bindingId);
        }
        WhatsAppCobaltSession.removeSessionDir(bindingId, closing, writes);
    }

    /** True when a live session exists for the binding and reports a connected
     *  socket — i.e. paired and online. */
    public static boolean isPaired(Long bindingId) {
        var session = HANDLES.get(bindingId);
        return session != null && session.isConnected() && session.pairedJid() != null;
    }

    /**
     * The live session for a binding, or null if none is active. Used by
     * {@link WhatsAppCobaltChannel} to resolve the Cobalt handle for outbound send
     * and by {@link WhatsAppMediaDownloader} to pull inbound media bytes.
     */
    public static @Nullable WhatsAppCobaltSession session(Long bindingId) {
        return bindingId == null ? null : HANDLES.get(bindingId);
    }

    /**
     * Open (and connect) a session for {@code binding}. A QR consumer feeds the
     * latest pairing QR into {@link #PENDING_QR}; {@link #unregister} clears it;
     * once paired, callers check {@link #isPaired} first. Mirrors
     * {@link SlackSocketModeRunner#register}.
     */
    public static void register(WhatsAppBinding binding) {
        var bindingId = binding.id;
        PAIRING_PROBLEMS.remove(bindingId);
        try {
            var session = new WhatsAppCobaltSession(bindingId);
            HANDLES.put(bindingId, session);
            // An already-paired binding (pairedJid persisted) resumes silently; a
            // fresh one shows a QR. Resume is attempted first; if there's no stored
            // session, the session falls back to a QR open itself.
            Consumer<String> qrConsumer = qr -> PENDING_QR.put(bindingId, qr);
            if (binding.pairedJid != null && !binding.pairedJid.isBlank()) {
                session.resume(binding, qrConsumer);
            } else {
                session.connect(binding, qrConsumer);
            }
            EventLogger.info(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                    "WhatsApp-Web session registered for binding %s".formatted(bindingId));
        } catch (Exception e) {
            HANDLES.remove(bindingId);
            EventLogger.error(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                    "WhatsApp-Web register failed for binding %s: %s".formatted(bindingId, e.getMessage()));
        }
    }

    /** Returns the session's close, done once Cobalt has closed it. */
    private static CompletableFuture<?> unregister(Long bindingId) {
        PENDING_QR.remove(bindingId);
        PAIRING_PROBLEMS.remove(bindingId);
        var session = HANDLES.remove(bindingId);
        if (session == null) return CompletableFuture.completedFuture(null);
        try {
            var closing = session.disconnect();
            EventLogger.info(LOG_CATEGORY, null, LOG_SOURCE,
                    "WhatsApp-Web session closed for binding %s".formatted(bindingId));
            return closing;
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "WhatsApp-Web close error for binding %s: %s".formatted(bindingId, e.getMessage()));
            return CompletableFuture.completedFuture(null);
        }
    }

    private static @Nullable String agentName(WhatsAppBinding binding) {
        return binding != null && binding.agent != null ? binding.agent.name : null;
    }
}
