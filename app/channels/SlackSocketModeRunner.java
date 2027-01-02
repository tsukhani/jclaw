package channels;

import com.google.errorprone.annotations.MustBeClosed;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.slack.api.Slack;
import com.slack.api.socket_mode.SocketModeClient;
import com.slack.api.socket_mode.impl.SocketModeClientJavaWSImpl;
import models.SlackBinding;
import org.jspecify.annotations.Nullable;
import services.EventLogger;
import services.Tx;
import utils.AppClock;

import java.io.IOException;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * JCLAW-351: Slack Socket Mode transport. Each enabled {@code SOCKET}-transport binding
 * opens its own WebSocket to Slack with its own app-level token ({@code xapp-}), so a
 * bot can run with NO public Request URL (laptop / dev). Mirrors
 * {@link TelegramPollingRunner}: an idempotent {@link #reconcile()} (called at boot by
 * {@code ChannelRunnerJob} and on every binding CRUD) starts/stops/restarts per-binding
 * connections; {@link #stop()} closes them at shutdown.
 *
 * <p>Events arrive over the socket in the same shape as the Events API webhook, so both
 * dispatch through {@link SlackInbound}. The SDK owns the reconnection of an open connection
 * ({@code setAutoReconnectEnabled(true)}) for as long as it keeps trying, {@link BotConnector} the opening of one and
 * of another in place of one the SDK gave up (JF-1570); we track the live handle per binding.
 */
public final class SlackSocketModeRunner {

    private static final String LOG_CATEGORY = "channel";
    private static final String LOG_SOURCE = "slack";
    private static final String KEY_ENVELOPE_ID = "envelope_id";
    private static final String KEY_PAYLOAD = "payload";

    /** bindingId → active app token. Used to detect app-token rotation on reconcile. */
    private static final ConcurrentHashMap<Long, String> ACTIVE = new ConcurrentHashMap<>();
    /** bindingId → the live connection handle (the {@link SocketModeClient}, a Closeable). */
    private static final ConcurrentHashMap<Long, AutoCloseable> HANDLES = new ConcurrentHashMap<>();

    /**
     * The codes {@code apps.connections.open} refuses an app with that only the operator can clear
     * (https://docs.slack.dev/reference/methods/apps.connections.open). Any other failure is tried again.
     */
    private static final Set<String> REFUSALS = Set.of("access_denied", "accesslimited", "account_inactive",
            "deprecated_endpoint", "ekm_access_denied", "enterprise_is_restricted", "forbidden_team", "invalid_auth",
            "method_deprecated", "missing_scope", "no_permission", "not_allowed_token_type", "not_authed",
            "org_login_required", "team_access_not_granted", "token_expired", "token_revoked",
            "two_factor_setup_required");
    /** How the SDK's IllegalStateException ends for a refusal: {@code … (error: invalid_auth)}. */
    private static final Pattern REFUSAL_CODE = Pattern.compile("\\(error: (\\w+)\\)");

    /**
     * The SDK's client, which looks at its session every 5 s in a scheduled task. An {@code ok:false} answer to a
     * reconnect is an exception that ends the task, so the bot would stay offline for good (JF-1570;
     * slackapi/java-slack-sdk#833, still so in 1.61.0): hence this class, which says so.
     */
    private static final class Client extends SocketModeClientJavaWSImpl {

        /** Completes with what ended the SDK's reconnecting. */
        final CompletableFuture<Throwable> gaveUp = new CompletableFuture<>();
        private boolean closed;

        Client(Slack slack, String appToken) throws IOException, URISyntaxException {
            super(slack, appToken, slack.issueSocketModeUrl(appToken));
        }

        @Override
        public long maintainCurrentSession() {
            // Run here, on the SDK's thread. An Error, such as a thread that could not be started, ends its looks too.
            var look = new FutureTask<>(super::maintainCurrentSession);
            look.run();
            if (look.state() == Future.State.FAILED) gaveUp.complete(look.exceptionNow());
            // Throws after a failure, so the SDK does stop: JClaw's connection must not come beside one of the SDK's.
            return look.resultNow();
        }

        /** The SDK also reconnects when Slack asks it to, on another thread, which a close does not wait for. */
        @Override
        public synchronized void connect() {
            if (!closed) super.connect();
        }

        @Override
        public synchronized void disconnect() {
            closed = true;
            super.disconnect();
        }

        /** A close does nothing to a socket still connecting, so that one ends at the hello Slack greets it with. */
        @Override
        public synchronized void enqueueMessage(String message) {
            if (closed) super.disconnect();
            else super.enqueueMessage(message);
        }
    }

    /**
     * Opens each connection, and again by itself after a passing failure (JF-1547): the SDK reconnects a connection it
     * has, but gives up for good when the first call, for the socket's URL, fails.
     */
    private static final BotConnector<Client> CONNECTOR = new BotConnector<>("Slack",
            "Socket Mode connect failed for binding %d", SlackSocketModeRunner.class, new BotConnector.Link<>() {
                @Override
                @MustBeClosed
                public Client open(BotConnector.Bot bot) throws Exception {
                    return connect(bot);
                }

                @Override
                public void opened(BotConnector.Bot bot, Client client) {
                    HANDLES.put(bot.bindingId(), client);
                    ACTIVE.put(bot.bindingId(), bot.credential());
                    EventLogger.info(LOG_CATEGORY, bot.agentName(), LOG_SOURCE,
                            "Socket Mode connected for binding %s".formatted(bot.bindingId()));
                    // On a thread of its own: closing the client interrupts the one this runs on, and an interrupted
                    // thread that reads the database closes its file.
                    client.gaveUp.thenAccept(failure -> BotConnector.later("slack-reconnect", 0,
                            () -> replace(bot, client, failure)));
                }

                @Override
                public void discard(BotConnector.Bot bot, Client client) {
                    close(bot.bindingId(), client);
                }

                @Override
                public boolean isRefusal(Throwable failure) {
                    var code = REFUSAL_CODE.matcher(Objects.toString(failure.getMessage()));
                    return code.find() && REFUSALS.contains(code.group(1));
                }

                @Override
                public String failureText(Throwable failure) {
                    return BotConnector.rootText(failure);
                }

                @Override
                public @Nullable String savedCredential(Long bindingId) {
                    return Tx.run(() -> {
                        SlackBinding b = SlackBinding.findById(bindingId);
                        return b != null && b.enabled && b.transport == ChannelTransport.SOCKET ? b.appToken : null;
                    });
                }
            });

    private SlackSocketModeRunner() {}

    /**
     * Reconcile live connections against the desired set
     * ({@link SlackBinding#findAllEnabledByTransport} for {@code SOCKET}): close vanished /
     * disabled / app-token-rotated ones, open new ones. Synchronized so concurrent admin
     * saves don't race.
     */
    public static void reconcile() {
        reconcileUnless(EventLogger::isShuttingDown);
    }

    /** {@link #reconcile}, unless {@code stopping} says a stop has begun: checked under the lock {@link #stop}
     *  takes, so a boot start that loses the race to a stop starts nothing (JF-277). */
    public static synchronized void reconcileUnless(BooleanSupplier stopping) {
        if (stopping.getAsBoolean()) return;
        var desired = Tx.run(() -> SlackBinding.findAllEnabledByTransport(ChannelTransport.SOCKET));
        var desiredById = new HashMap<Long, SlackBinding>();
        var credentials = new HashMap<Long, String>();
        for (var b : desired) {
            desiredById.put(b.id, b);
            if (b.appToken != null) credentials.put(b.id, b.appToken);
        }
        CONNECTOR.want(credentials);

        for (var entry : new HashMap<>(ACTIVE).entrySet()) {
            Long bindingId = entry.getKey();
            String activeToken = entry.getValue();
            var target = desiredById.get(bindingId);
            if (target == null || !Objects.equals(target.appToken, activeToken)) {
                unregister(bindingId);
            }
        }
        var now = AppClock.now();
        for (var target : desired) {
            if (!ACTIVE.containsKey(target.id)) {
                register(target, now);
            }
        }
    }

    /** Close all live connections. Safe to call at app shutdown. */
    public static synchronized void stop() {
        CONNECTOR.stop();
        for (var bindingId : new HashSet<>(HANDLES.keySet())) {
            unregister(bindingId);
        }
    }

    /** Test/admin introspection: binding ids with a live socket connection. */
    public static Set<Long> activeBindingIds() {
        return new HashSet<>(ACTIVE.keySet());
    }

    /** Why the binding's bot could not be connected, or null while it is connected or off. */
    public static @Nullable BotOffline offline(Long bindingId) {
        return CONNECTOR.offline(bindingId);
    }

    private static void register(SlackBinding binding, Instant now) {
        if (binding.appToken == null || binding.appToken.isBlank()) {
            EventLogger.warn(LOG_CATEGORY, binding.agent != null ? binding.agent.name : null, LOG_SOURCE,
                    "Slack binding %s uses SOCKET transport but has no app token; skipping".formatted(binding.id));
            return;
        }
        CONNECTOR.connect(new BotConnector.Bot(binding.id, binding.agent != null ? binding.agent.name : "?",
                binding.appToken), now);
    }

    /** The SDK gave {@code client} up with {@code failure}: closes it and has its bot connected anew, unless a save or a
     *  stop got there first. */
    private static synchronized void replace(BotConnector.Bot bot, Client client, Throwable failure) {
        if (HANDLES.get(bot.bindingId()) != client || EventLogger.isShuttingDown()) return;
        unregister(bot.bindingId());
        CONNECTOR.lost(bot, failure);
    }

    /**
     * Open a {@link SocketModeClient} for the binding's app token over the lightweight
     * Java-WebSocket backend, wire the message listener, and connect. The
     * {@link SocketModeClient} is a {@link java.io.Closeable}, so it serves as the teardown
     * handle directly. The SDK owns reconnection ({@code setAutoReconnectEnabled}).
     */
    @MustBeClosed
    private static Client connect(BotConnector.Bot bot) throws IOException, URISyntaxException {
        var client = new Client(SlackChannel.sdk(bot.credential()), bot.credential());
        try {
            client.setAutoReconnectEnabled(true);
            client.addWebSocketMessageListener(message ->
                    routeMessage(bot.bindingId(), client::sendSocketModeResponse, message));
            client.connect();
            return client;
        } catch (Throwable t) {
            // Any failure, an Error included, closes the half-open client; t goes on unchanged.
            close(bot.bindingId(), client);
            throw t;
        }
    }

    private static void unregister(Long bindingId) {
        ACTIVE.remove(bindingId);
        var handle = HANDLES.remove(bindingId);
        if (handle != null) close(bindingId, handle);
    }

    private static void close(Long bindingId, AutoCloseable handle) {
        try {
            handle.close();
            EventLogger.info(LOG_CATEGORY, null, LOG_SOURCE,
                    "Socket Mode closed for binding %s".formatted(bindingId));
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "Socket Mode close error for binding %s: %s".formatted(bindingId, e.getMessage()));
        }
    }

    /**
     * Parse one raw Socket Mode frame, ack it (within Slack's 3 s window), and route it to
     * {@link SlackInbound}. {@code events_api} → the message pipeline (re-fetching the
     * binding for current owner/bot-id), {@code interactive} → approval resolution.
     * {@code hello} / {@code disconnect} carry no payload and are ignored (the SDK
     * reconnects on disconnect). Public + ack-sender-injected so it's testable
     * without a live {@link SocketModeClient}.
     */
    public static void routeMessage(Long bindingId, Consumer<String> ackSender, String message) {
        JsonObject envelope;
        try {
            envelope = JsonParser.parseString(message).getAsJsonObject();
        } catch (Exception _) {
            return; // non-JSON / unparseable frame
        }
        var type = envelope.has("type") ? envelope.get("type").getAsString() : "";
        boolean dispatchable = "events_api".equals(type) || "interactive".equals(type);
        if (dispatchable && envelope.has(KEY_ENVELOPE_ID)) {
            var ack = new JsonObject();
            ack.addProperty(KEY_ENVELOPE_ID, envelope.get(KEY_ENVELOPE_ID).getAsString());
            ackSender.accept(ack.toString());
        }
        if (!dispatchable || !envelope.has(KEY_PAYLOAD) || !envelope.get(KEY_PAYLOAD).isJsonObject()) {
            return; // hello / disconnect / payload-less frame
        }
        var payload = envelope.getAsJsonObject(KEY_PAYLOAD);
        if ("events_api".equals(type)) {
            var binding = Tx.run(() -> {
                SlackBinding b = SlackBinding.findById(bindingId);
                return (b == null || !b.enabled) ? null : b;
            });
            if (binding != null) {
                SlackInbound.dispatchEvent(binding, payload);
            }
        } else {
            SlackInbound.dispatchInteractive(payload);
        }
    }
}
