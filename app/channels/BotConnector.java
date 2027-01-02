package channels;

import org.jspecify.annotations.Nullable;
import services.DependencyHealth;
import services.EventLogger;
import services.OperatorAlerts;
import utils.AppClock;
import utils.PlayConfig;
import utils.RetryScheduler;
import utils.SecretRedactor;
import utils.VirtualThreads;

import java.net.UnknownHostException;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.ObjLongConsumer;
import java.util.function.Supplier;

/**
 * Connects the bots of one channel runner, and tries one that fails for a passing reason again, by itself, until it
 * works, its binding no longer wants it or the runner stops (JF-1547). A runner reconciles only at boot and on a save,
 * so without this a bot whose one try met an outage stayed offline until someone saved a setting. A bot whose open
 * connection ended for good goes the same way, once its runner says so ({@link #lost}, JF-1570).
 *
 * <p>Every method but {@link #offline} and {@link #callDespiteRetry} is called under the runner's lock. A retry takes
 * that lock to start and to finish, never while it waits for the network, so neither a stop nor a save waits for one.
 * What it opened is kept only if the binding still wants it by then. {@link #wanted} says so, not the database: a save
 * reconciles before its transaction commits, so another thread would still read the row from before the save.
 *
 * @param <C> an open connection
 */
public final class BotConnector<C> {

    /** How long the first retry waits; each later one waits twice as long, up to {@link #LONGEST_WAIT_MS}. */
    static final String FIRST_WAIT_PROPERTY = "channels.reconnect.firstWaitMs";
    private static final int DEFAULT_FIRST_WAIT_MS = 15_000;
    private static final long LONGEST_WAIT_MS = 300_000;

    /** A binding's bot, by the credential that opens its connection. */
    record Bot(Long bindingId, String agentName, String credential) {}

    /** What differs between channels. */
    interface Link<C> {
        /** Opens the connection, or leaves nothing behind when it throws. Called without the runner's lock on a retry. */
        // Each channel's SDK throws checked exceptions of its own, and the runner retries any failure but a refusal.
        C open(Bot bot) throws Exception;

        void opened(Bot bot, C connection);

        /** Closes a connection nothing wants any more, whose runner may have stopped or started anew since. */
        void discard(Bot bot, C connection);

        /** Whether the channel refused the bot itself, which no retry clears. */
        boolean isRefusal(Throwable failure);

        String failureText(Throwable failure);

        /** The credential the binding has in the database, or null when it is gone, off or on another transport. */
        @Nullable String savedCredential(Long bindingId);
    }

    /** One try under way, told from another try of the same bot by its identity. */
    private static final class Attempt {
        final Bot bot;
        final Instant startedAt;
        /** The last {@link #callDespiteRetry} made during the try, until it is made again; guarded by the runner's lock. */
        @Nullable BooleanSupplier overlapped;

        Attempt(Bot bot, Instant startedAt) {
            this.bot = bot;
            this.startedAt = startedAt;
        }
    }

    /** A bot that is offline, replaced at each failure, so a retry scheduled for an earlier one finds it is stale. */
    private static final class Outage {
        final Bot bot;
        final BotOffline state;
        final int failures;
        /** How many retries found no such binding on in the database; guarded by the runner's lock. */
        int notSaved;
        boolean announced;

        Outage(Bot bot, BotOffline state, int failures, boolean announced) {
            this.bot = bot;
            this.state = state;
            this.failures = failures;
            this.announced = announced;
        }
    }

    private static final String LOG_CATEGORY = "channel";

    /** What {@link #holdRetriesForTest} was given; null outside a test. */
    private static final AtomicReference<@Nullable ObjLongConsumer<Runnable>> RETRIES_FOR_TEST = new AtomicReference<>();

    private final String channelName;
    private final String logSource;
    private final String connectFailure;
    private final Object lock;
    private final Link<C> link;

    /** bindingId → credential of every bot the runner wants connected. */
    private final Map<Long, String> wanted = new ConcurrentHashMap<>();
    /** By credential, because two connections of one bot are what must never be opened at once. */
    private final Map<String, Attempt> underWay = new ConcurrentHashMap<>();
    private final Map<Long, Outage> outages = new ConcurrentHashMap<>();

    /**
     * @param connectFailure the log line of a failed try, with a {@code %d} for its binding
     * @param lock what the runner's own methods synchronize on
     */
    BotConnector(String channelName, String connectFailure, Object lock, Link<C> link) {
        this.channelName = channelName;
        this.logSource = channelName.toLowerCase(Locale.ROOT);
        this.connectFailure = connectFailure;
        this.lock = lock;
        this.link = link;
    }

    /** From now on only {@code credentials}, by binding id, are wanted: the wait of any other bot is over. */
    void want(Map<Long, String> credentials) {
        wanted.keySet().retainAll(credentials.keySet());
        wanted.putAll(credentials);
        outages.values().removeIf(outage -> !isWanted(outage.bot));
    }

    /** Tries a wanted bot that is not connected, once, on this thread; {@code now} is when the reconcile began. */
    void connect(Bot bot, Instant now) {
        var attempt = begin(bot, now);
        if (attempt != null) finish(attempt, open(bot));
    }

    /** The connection of a wanted bot has ended for good with {@code failure}: the bot is tried again as one that failed. */
    void lost(Bot bot, Throwable failure) {
        failed(new Attempt(bot, AppClock.now()), failure);
    }

    /** The binding's bot is not wanted any more. */
    void forget(Long bindingId) {
        wanted.remove(bindingId);
        outages.remove(bindingId);
    }

    /** Ends every wait and disowns every try under way, which then closes what it opened. */
    void stop() {
        wanted.clear();
        outages.clear();
        underWay.clear();
    }

    /**
     * Makes {@code call}, which a try to connect the bot of {@code credential} undoes, as Telegram's deleteWebhook undoes
     * setWebhook. A retry still under way may reach the channel after it, so once that retry ends the call is made again,
     * the last one if there were several. If the bot is wanted connected again by then, it is tried anew instead.
     */
    boolean callDespiteRetry(String credential, BooleanSupplier call) {
        synchronized (lock) {
            var attempt = underWay.get(credential);
            if (attempt != null) attempt.overlapped = call;
        }
        return call.getAsBoolean();
    }

    /** The outage of the binding's bot, or null while it is connected, off or has yet to fail. */
    @Nullable BotOffline offline(Long bindingId) {
        var outage = outages.get(bindingId);
        return outage != null ? outage.state : null;
    }

    private boolean isWanted(Bot bot) {
        return bot.credential().equals(wanted.get(bot.bindingId()));
    }

    private @Nullable Attempt begin(Bot bot, Instant now) {
        var attempt = new Attempt(bot, now);
        var other = underWay.putIfAbsent(bot.credential(), attempt);
        if (other == null) return attempt;
        // A try under way for this very binding serves this one too. Another binding's, whose bot moved here since,
        // connects nothing for this one.
        if (!other.bot.bindingId().equals(bot.bindingId())) {
            failed(attempt, new IllegalStateException("another binding's try of the same bot is still under way"));
        }
        return null;
    }

    /** What a try came to: a connection, a failure, or neither when a call overlapped it. */
    private record Result<C>(@Nullable C connection, @Nullable Throwable failure) {
        boolean isVoid() {
            return connection == null && failure == null;
        }
    }

    // An Error, such as a thread that could not be started, is a failure too: thrown on, it would leave the bot marked
    // as under way, and neither a retry nor a save would try it again.
    @SuppressWarnings("java:S1181")
    private Result<C> open(Bot bot) {
        try {
            return new Result<>(link.open(bot), null);
        } catch (Throwable t) {
            return new Result<>(null, t);
        }
    }

    private void finish(Attempt attempt, Result<C> result) {
        var bot = attempt.bot;
        var keep = underWay.remove(bot.credential(), attempt) && isWanted(bot);
        if (result.connection() != null) {
            if (keep) online(bot, result.connection());
            else link.discard(bot, result.connection());
        } else if (keep && result.failure() != null) {
            failed(attempt, result.failure());
        }
    }

    private void online(Bot bot, C connection) {
        link.opened(bot, connection);
        var outage = outages.remove(bot.bindingId());
        if (outage != null && outage.announced) {
            alert(bot, () -> OperatorAlerts.onBotOnline(channelName, bot.agentName(), outage.state.since()));
        }
    }

    private void failed(Attempt attempt, Throwable failure) {
        var bot = attempt.bot;
        var earlier = outages.get(bot.bindingId());
        var failures = earlier != null ? earlier.failures + 1 : 1;
        var since = earlier != null ? earlier.state.since() : attempt.startedAt;
        var refused = link.isRefusal(failure);
        var reason = SecretRedactor.redact(link.failureText(failure));
        var outage = new Outage(bot, new BotOffline(since, reason, !refused), failures,
                earlier != null && earlier.announced);

        EventLogger.error(LOG_CATEGORY, null, logSource,
                "%s: %s [%s]".formatted(connectFailure.formatted(bot.bindingId()), reason, refused
                        ? "non-recoverable: JClaw does not try again; operator action required"
                        : "recoverable: JClaw tries again in %d s".formatted(waitMs(failures) / 1000)));
        outages.put(bot.bindingId(), outage);
        if (!refused) retryLater(outage);
        // One failure can be a blip, the rule DependencyHealth keeps for every other outage; a refusal is none.
        if (!outage.announced && (refused || failures >= DependencyHealth.FAILURES_TO_ANNOUNCE)) {
            alert(bot, () -> outage.announced =
                    OperatorAlerts.onBotOffline(channelName, bot.agentName(), since, reason, !refused));
        }
    }

    /** An alert whose destination cannot be read must not fail the boot, the save or the retry it reports on. */
    private void alert(Bot bot, Runnable send) {
        try {
            send.run();
        } catch (RuntimeException e) {
            EventLogger.warn(LOG_CATEGORY, null, logSource, "Operator not told about binding %d: %s"
                    .formatted(bot.bindingId(), e.getMessage()));
        }
    }

    /** How long the {@code retry}th retry in a row waits, counted from 1. */
    static long waitMs(int retry) {
        long first = PlayConfig.intAtLeast(FIRST_WAIT_PROPERTY, 1, DEFAULT_FIRST_WAIT_MS);
        return Math.min(first << Math.min(retry - 1, 20), LONGEST_WAIT_MS);
    }

    /**
     * Test-only: gives {@code held} everything {@link #later} is asked to run and the milliseconds it would wait, in place
     * of the scheduler, so a test reads the waits and runs a retry when it chooses (JF-1613). Process-wide, since a retry
     * that fails asks for the next one on a thread of its own. Returns the handle that puts the scheduler back.
     */
    public static Runnable holdRetriesForTest(ObjLongConsumer<Runnable> held) {
        RETRIES_FOR_TEST.set(held);
        return () -> RETRIES_FOR_TEST.set(null);
    }

    private void retryLater(Outage outage) {
        later("bot-reconnect", waitMs(outage.failures + outage.notSaved), () -> retry(outage));
    }

    /** Runs {@code task} in {@code waitMs}, on a thread of its own, as the scheduler's one thread serves every retry in
     *  JClaw. */
    static void later(String threadName, long waitMs, Runnable task) {
        var held = RETRIES_FOR_TEST.get();
        if (held != null) {
            held.accept(task, waitMs);
            return;
        }
        RetryScheduler.schedule(() -> VirtualThreads.startUnbound(threadName, task), waitMs);
    }

    private void retry(Outage outage) {
        var bot = outage.bot;
        Attempt attempt;
        synchronized (lock) {
            if (outages.get(bot.bindingId()) != outage || EventLogger.isShuttingDown()) return;
            if (!isSaved(bot)) {
                // Either a save that has yet to commit, which a look or two later finds, or a delete that never
                // reconciled, which is looked for until some later save: waiting longer each time keeps that cheap.
                outage.notSaved++;
                retryLater(outage);
                return;
            }
            attempt = begin(bot, AppClock.now());
        }
        if (attempt == null) return;
        var next = settle(attempt, open(bot));
        while (next != null) next = settle(attempt, next.get());
    }

    /**
     * Ends a retry that came to {@code result}, or returns what must reach the channel first, to be done without the
     * lock. The bot stays under way until then, so nothing else is sent for it meanwhile but a save's own call.
     */
    private @Nullable Supplier<Result<C>> settle(Attempt attempt, Result<C> result) {
        var bot = attempt.bot;
        synchronized (lock) {
            var overlapped = attempt.overlapped;
            attempt.overlapped = null;
            if (overlapped == null && !result.isVoid()) {
                finish(attempt, result);
                return null;
            }
            if (result.connection() != null) link.discard(bot, result.connection());
            if (!isWanted(bot)) {
                if (overlapped != null) return () -> callAgain(bot, overlapped);
            } else if (underWay.get(bot.credential()) == attempt) {
                return () -> open(bot);
            }
            underWay.remove(bot.credential(), attempt);
            return null;
        }
    }

    @SuppressWarnings("java:S1181") // As in open.
    private Result<C> callAgain(Bot bot, BooleanSupplier call) {
        try {
            var _ = call.getAsBoolean();
        } catch (Throwable t) {
            EventLogger.warn(LOG_CATEGORY, null, logSource, "Could not repeat the last call for binding %d: %s"
                    .formatted(bot.bindingId(), t.getMessage()));
        }
        return new Result<>(null, null);
    }

    private boolean isSaved(Bot bot) {
        try {
            return bot.credential().equals(link.savedCredential(bot.bindingId()));
        } catch (RuntimeException e) {
            EventLogger.warn(LOG_CATEGORY, null, logSource,
                    "Could not read binding %d before connecting it again: %s".formatted(bot.bindingId(), e.getMessage()));
            return false;
        }
    }

    /** What the bottom of {@code failure}'s chain says: an SDK's own message only names the call that failed. */
    static String rootText(Throwable failure) {
        var root = EventLogger.rootCause(failure);
        var message = root.getMessage();
        if (message == null || message.isBlank()) return root.getClass().getSimpleName();
        return root instanceof UnknownHostException ? "cannot resolve the host name " + message : message;
    }
}
