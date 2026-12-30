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
 * <p>A paired session that has ended tells the runner, which opens another in its place after a wait that grows from
 * session to session until one stays up ({@link BotConnector#waitMs}); a {@link #reconcile} does not wait (JF-45).
 *
 * <p>The latest pending QR string per binding is exposed via
 * {@link #pendingQr(Long)} so {@link controllers.WhatsAppQrController} can return it
 * to the pairing UI without reaching into a session.
 */
public final class WhatsAppCobaltRunner {

    private static final String LOG_CATEGORY = "channel";
    private static final String LOG_SOURCE = "whatsapp";

    /** bindingId → its session, live or {@link WhatsAppCobaltSession#isTerminated() ended} and waiting to be replaced. */
    private static final ConcurrentHashMap<Long, WhatsAppCobaltSession> HANDLES = new ConcurrentHashMap<>();
    /** bindingId → how many of its sessions have ended since one stayed up. */
    private static final ConcurrentHashMap<Long, Integer> ENDED = new ConcurrentHashMap<>();
    /** bindingId → why pairing stopped, for the panel; cleared when the binding gets or loses a session. */
    private static final ConcurrentHashMap<Long, String> PAIRING_PROBLEMS = new ConcurrentHashMap<>();

    private static final String NO_PAIRING_CODE = "WhatsApp sent no pairing code. Close this panel and pair again in a "
            + "few minutes; WhatsApp may be limiting new connections.";
    private static final String CODE_LAPSED = "The pairing code is no longer valid. Close this panel and pair again.";

    /** How long a send held for a session that is still connecting waits before it is given up (JF-278). */
    public static final Duration CONNECT_WAIT = Duration.ofMinutes(2);

    /** A held send. It and what runs if it is never sent each claim it first, so only one of them runs, and only once. */
    private record Held(Runnable send, AtomicBoolean claimed) {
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
        var held = new Held(send, new AtomicBoolean());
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
     * close sessions whose binding vanished or was disabled, open new ones, and
     * replace those that have ended.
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
            if (!hasLiveSession(target.id)) {
                register(target);
            }
        }
    }

    /** Close all live sessions. Safe to call at app shutdown. */
    public static synchronized void stop() {
        for (var bindingId : new HashSet<>(HANDLES.keySet())) {
            unregister(bindingId);
        }
        ENDED.clear();
        PAIRING_PROBLEMS.clear();
    }

    private static boolean hasLiveSession(Long bindingId) {
        var session = HANDLES.get(bindingId);
        return session != null && !session.isTerminated();
    }

    /** From a paired session that has ended: another takes its place after a wait, unless a save, a stop or a login gets
     *  there first. */
    static synchronized void sessionEnded(Long bindingId, WhatsAppCobaltSession session, String why) {
        if (HANDLES.get(bindingId) != session || EventLogger.isShuttingDown()) return;
        long waitMs = BotConnector.waitMs(ENDED.merge(bindingId, 1, Integer::sum));
        EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                "WhatsApp-Web session for binding %s ended: %s; JClaw opens a new one in %d s"
                        .formatted(bindingId, why, waitMs / 1000));
        replaceLater(bindingId, session, waitMs);
    }

    private static void replaceLater(Long bindingId, WhatsAppCobaltSession ended, long waitMs) {
        BotConnector.later("whatsapp-session-replace-" + bindingId, waitMs, () -> replace(bindingId, ended));
    }

    private static synchronized void replace(Long bindingId, WhatsAppCobaltSession ended) {
        if (HANDLES.get(bindingId) != ended || !ended.isTerminated() || EventLogger.isShuttingDown()) return;
        WhatsAppBinding binding;
        try {
            binding = Tx.run(() -> WhatsAppBinding.<WhatsAppBinding>findById(bindingId));
        } catch (RuntimeException e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "Could not read binding %s before opening its WhatsApp-Web session: %s"
                            .formatted(bindingId, e.getMessage()));
            replaceLater(bindingId, ended, BotConnector.waitMs(ENDED.merge(bindingId, 1, Integer::sum)));
            return;
        }
        if (binding != null && binding.enabled && binding.transport == WhatsAppTransport.WHATSAPP_WEB) register(binding);
        else unregister(bindingId);
    }

    /** From a look at a logged-in session's connection that found it up: its next end waits the shortest time again. */
    static void sessionStaysUp(Long bindingId, WhatsAppCobaltSession session) {
        if (HANDLES.get(bindingId) == session) ENDED.remove(bindingId);
    }

    /** Test/admin introspection: binding ids with a session, one that waits to be replaced included. */
    public static Set<Long> activeBindingIds() {
        return new HashSet<>(HANDLES.keySet());
    }

    /** The latest pending QR string for a binding (awaiting a scan), or null when
     *  none is pending (not yet generated, or the session closed). */
    public static @Nullable String pendingQr(Long bindingId) {
        var session = HANDLES.get(bindingId);
        return session != null ? session.pendingQr() : null;
    }

    /** Why the binding's pairing stopped, or null while it has not. */
    public static @Nullable String pairingProblem(Long bindingId) {
        return PAIRING_PROBLEMS.get(bindingId);
    }

    /**
     * From a session that has closed because its reconnect got no code either: the panel says so, and nothing retries
     * on its own until the panel's Pair, or the next {@link #reconcile}, starts a new attempt.
     */
    static void noPairingCode(Long bindingId, WhatsAppCobaltSession session) {
        pairingStopped(bindingId, session, NO_PAIRING_CODE);
    }

    /** {@link #noPairingCode}, from a session whose code nobody scanned before its connection ended. */
    static void pairingCodeLapsed(Long bindingId, WhatsAppCobaltSession session) {
        pairingStopped(bindingId, session, CODE_LAPSED);
    }

    private static synchronized void pairingStopped(Long bindingId, WhatsAppCobaltSession session, String problem) {
        if (!HANDLES.remove(bindingId, session)) return;
        ENDED.remove(bindingId);
        PAIRING_PROBLEMS.put(bindingId, problem);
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
                || hasLiveSession(binding.id)) {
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
        CompletableFuture<Void> writes;
        CompletableFuture<?> closing;
        // Both under the lock, or a replacement that read the binding before its delete could write again in between.
        synchronized (WhatsAppCobaltRunner.class) {
            writes = WhatsAppCobaltSession.stopWriting(bindingId);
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
     * Open (and connect) a session for {@code binding}, in place of the one that has ended if it has one. Mirrors
     * {@link SlackSocketModeRunner#register}.
     */
    public static void register(WhatsAppBinding binding) {
        var bindingId = binding.id;
        PAIRING_PROBLEMS.remove(bindingId);
        try {
            var session = new WhatsAppCobaltSession(bindingId);
            var ended = HANDLES.put(bindingId, session);
            var predecessor = ended != null ? ended.handOver() : null;
            // An already-paired binding (pairedJid persisted) resumes silently; a
            // fresh one shows a QR. Resume is attempted first; if there's no stored
            // session, the session falls back to a QR open itself.
            if (predecessor != null || (binding.pairedJid != null && !binding.pairedJid.isBlank())) {
                session.resume(binding, predecessor);
            } else {
                session.connect(binding);
            }
            EventLogger.info(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                    "WhatsApp-Web session %s for binding %s"
                            .formatted(ended != null ? "replaced" : "registered", bindingId));
        } catch (Exception e) {
            HANDLES.remove(bindingId);
            EventLogger.error(LOG_CATEGORY, agentName(binding), LOG_SOURCE,
                    "WhatsApp-Web register failed for binding %s: %s".formatted(bindingId, e.getMessage()));
        }
    }

    /** Returns the session's close, done once Cobalt has closed it. */
    private static CompletableFuture<?> unregister(Long bindingId) {
        ENDED.remove(bindingId);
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
