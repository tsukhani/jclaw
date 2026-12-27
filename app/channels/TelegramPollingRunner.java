package channels;

import com.fasterxml.jackson.databind.ObjectMapper;
import models.Agent;
import models.TelegramBinding;
import org.jspecify.annotations.Nullable;
import org.telegram.telegrambots.longpolling.BotSession;
import org.telegram.telegrambots.longpolling.TelegramBotsLongPollingApplication;
import org.telegram.telegrambots.longpolling.interfaces.BackOff;
import org.telegram.telegrambots.longpolling.util.ExponentialBackOff;
import org.telegram.telegrambots.longpolling.util.LongPollingSingleThreadUpdateConsumer;
import org.telegram.telegrambots.longpolling.util.TelegramOkHttpClientFactory;
import org.telegram.telegrambots.meta.TelegramUrl;
import org.telegram.telegrambots.meta.api.methods.GetMe;
import org.telegram.telegrambots.meta.api.methods.updates.GetUpdates;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import services.EventLogger;
import services.Tx;
import utils.AppClock;
import utils.ChannelErrorTemplates;
import utils.ErrorRendering;
import utils.Strings;
import utils.VirtualThreads;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Multi-bot long-polling runner for JCLAW-89 per-user Telegram bindings. Owns a
 * single {@link TelegramBotsLongPollingApplication} and registers one polling
 * session per enabled POLLING-transport binding. {@link #reconcile()} is
 * idempotent: run it at startup (see {@code ChannelRunnerJob}) and after every
 * mutation to {@link TelegramBinding} (see {@code ApiTelegramBindingsController}).
 * {@link BotConnector} tries a registration that fails for a passing reason again.
 *
 * <p>Per-binding consumers carry the binding id so {@link #dispatch} knows which
 * binding received the update, without depending on the token-to-binding lookup
 * at callback time. The SDK's {@link LongPollingSingleThreadUpdateConsumer}
 * already fans updates through a shared executor — we just own the dispatch logic.
 */
public final class TelegramPollingRunner {

    private static final String LOG_CATEGORY = "channel";
    private static final String LOG_SOURCE = "telegram";

    /**
     * JCLAW-375: the {@code allowed_updates} list requested on every
     * {@code getUpdates} poll (see {@link #seedingGetUpdatesGenerator}). Telegram
     * EXCLUDES {@code message_reaction} from its default set, so reactions are
     * only delivered when the type is named explicitly. We enumerate exactly the
     * update types JClaw dispatches — {@code message} and {@code callback_query}
     * plus {@code edited_message} for
     * parity with the historical empty-list behavior — and add
     * {@code message_reaction} so the inbound reaction-notification path fires.
     */
    static final List<String> ALLOWED_UPDATES = List.of(
            "message", "edited_message", "callback_query", "message_reaction");

    private static final AtomicReference<TelegramBotsLongPollingApplication> APP = new AtomicReference<>();

    /** bindingId → active bot token. Used to detect token rotation on reconcile. */
    private static final ConcurrentHashMap<Long, String> ACTIVE = new ConcurrentHashMap<>();

    /**
     * JCLAW-429: bindingId → the {@link BotSession} returned by registerBot, so
     * unregister can shut down its per-session executor. The SDK's
     * {@code unregisterBot} only calls {@code BotSession.stop()} (cancels the
     * poll) and neither {@code stop()} nor {@code close()} shuts the
     * {@code ScheduledExecutorService} down — so without this every unregister
     * leaks a {@code pool-N-thread-1}.
     */
    private static final ConcurrentHashMap<Long, BotSession> SESSIONS = new ConcurrentHashMap<>();

    /** getUpdates long-poll timeout (seconds) requested on every poll (JCLAW-375). */
    static final int GET_UPDATES_TIMEOUT_SECONDS = 50;

    /** Longest the SDK may sleep between failed getUpdates polls. */
    static final long MAX_RETRY_WAIT_MILLIS = 60_000;

    /**
     * JCLAW-436: predicate answering "has Telegram permanently rejected this bot
     * token?" — getMe returning 401/403/404 (auth/not-found). The standalone
     * token health-probe ({@link #probeTokenHealth}) uses it to disable a binding
     * whose token is invalid/revoked. Injectable (volatile, publish-then-read) so
     * the probe's tests can stub it without dialing {@code api.telegram.org};
     * production uses {@link #tokenRejectedByTelegram}.
     */
    @SuppressWarnings("java:S3077") // volatile predicate: pure publish-then-read, no compound mutation
    private static volatile Predicate<String> tokenRejectedCheck =
            TelegramPollingRunner::tokenRejectedByTelegram;

    /** A registered bot, as its app and session, which a stop or a new start may have replaced by the time it is closed. */
    private record Registration(TelegramBotsLongPollingApplication app, @Nullable BotSession session, int offset) {}

    /** Registers each bot, and again by itself after a passing failure (JF-1547). */
    private static final BotConnector<Registration> CONNECTOR = new BotConnector<>("Telegram",
            "Failed to register binding %d", TelegramPollingRunner.class, new BotConnector.Link<>() {
                @Override
                public Registration open(BotConnector.Bot bot) throws Exception {
                    return register(bot);
                }

                @Override
                public void opened(BotConnector.Bot bot, Registration registration) {
                    ACTIVE.put(bot.bindingId(), bot.credential());
                    // JCLAW-429: keep the session so unregisterInternal can shut down its
                    // executor (the SDK never does). The in-memory test app returns null.
                    if (registration.session() != null) SESSIONS.put(bot.bindingId(), registration.session());
                    EventLogger.info(LOG_CATEGORY, null, LOG_SOURCE,
                            "Registered polling session for binding %d (offset seeded from %d)".formatted(
                                    bot.bindingId(), registration.offset()));
                }

                @Override
                public void discard(BotConnector.Bot bot, Registration registration) {
                    unregisterFromSdk(registration.app(), bot.bindingId(), bot.credential(), registration.session());
                }

                @Override
                public boolean isRefusal(Throwable failure) {
                    return TelegramReactionNotifier.ERR_NON_RECOVERABLE.equals(
                            TelegramReactionNotifier.classifyPollingError(failure));
                }

                @Override
                public String failureText(Throwable failure) {
                    return TelegramReactionNotifier.registrationFailureText(failure);
                }

                @Override
                public @Nullable String savedCredential(Long bindingId) {
                    return Tx.run(() -> {
                        TelegramBinding b = TelegramBinding.findById(bindingId);
                        return b != null && b.enabled && b.transport == ChannelTransport.POLLING ? b.botToken : null;
                    });
                }
            });

    private TelegramPollingRunner() {}

    /**
     * Reconcile the active set against the desired set derived from
     * {@link TelegramBinding#findAllEnabled()} filtered to POLLING transport:
     * start new bindings, stop removed/disabled ones, restart ones whose token
     * changed. Synchronized so concurrent admin saves don't race.
     */
    public static void reconcile() {
        reconcileUnless(EventLogger::isShuttingDown);
    }

    /** {@link #reconcile}, unless {@code stopping} says a stop has begun: checked under the lock {@link #stop}
     *  takes, so a boot start that loses the race to a stop starts nothing (JF-277). */
    public static synchronized void reconcileUnless(BooleanSupplier stopping) {
        if (stopping.getAsBoolean()) return;
        var desired = Tx.run(() ->
                TelegramBinding.findAllEnabledByTransport(ChannelTransport.POLLING));
        var desiredById = new HashMap<Long, TelegramBinding>();
        var credentials = new HashMap<Long, String>();
        for (var b : desired) {
            desiredById.put(b.id, b);
            if (b.botToken != null) credentials.put(b.id, b.botToken);
        }
        CONNECTOR.want(credentials);

        var app = APP.updateAndGet(existing -> existing != null
                ? existing : newPollingApp());

        // Stop active bindings that vanished or had their token rotated. Snapshot
        // the active map first so we can mutate it inside the loop.
        var activeSnapshot = new HashMap<>(ACTIVE);
        for (var entry : activeSnapshot.entrySet()) {
            Long bindingId = entry.getKey();
            String activeToken = entry.getValue();
            var target = desiredById.get(bindingId);
            if (target == null || !Objects.equals(target.botToken, activeToken)) {
                unregisterInternal(app, bindingId, activeToken);
            }
        }

        // Start any desired binding that isn't currently active, all at once: each registerBot makes a
        // deleteWebhook round trip. The SDK checks and records a token without a lock between, which is
        // safe because no two bindings share one: bot_token_lookup is unique and the binding API checks
        // the lookup under every key.
        var toStart = new ArrayList<Runnable>();
        var now = AppClock.now();
        for (var target : desired) {
            if (!ACTIVE.containsKey(target.id)) {
                toStart.add(() -> registerInternal(target, now));
            }
        }
        VirtualThreads.runAll("telegram-register", toStart);

        // No app.start() here — and there must not be one. JCLAW-431:
        // telegrambots 9.5.0 constructs TelegramBotsLongPollingApplication with
        // isAppRunning=true (the ctor does `new AtomicBoolean(true)`), so the app
        // is "running" from construction and registerBot auto-starts each
        // session's poller on registration. app.start() can therefore ONLY throw
        // "App is already running" — it never has anything to start — which
        // logged a spurious ERROR on every binding add/delete/rotation. We
        // deliberately leave the app instance in place
        // when the registration set drops to zero so a later reconcile reuses the
        // dispatcher without recreating threads; the next register's session
        // auto-starts the same way.
    }

    /**
     * The SDK app with its own defaults except the backoff: past 15 minutes of failed polls its
     * {@link ExponentialBackOff} sleeps 15 minutes per retry, leaving a bot silent that long after Telegram recovers.
     */
    static TelegramBotsLongPollingApplication newPollingApp() {
        return new TelegramBotsLongPollingApplication(ObjectMapper::new,
                new TelegramOkHttpClientFactory.DefaultOkHttpClientCreator(),
                Executors::newSingleThreadScheduledExecutor,
                () -> cappedBackOff(new ExponentialBackOff()));
    }

    /** {@code curve}, with no wait longer than {@link #MAX_RETRY_WAIT_MILLIS}. */
    static BackOff cappedBackOff(BackOff curve) {
        return new BackOff() {
            @Override
            public void reset() {
                curve.reset();
            }

            @Override
            public long nextBackOffMillis() {
                return Math.min(curve.nextBackOffMillis(), MAX_RETRY_WAIT_MILLIS);
            }
        };
    }

    /** Stop all active sessions. Safe to call at app shutdown. */
    public static synchronized void stop() {
        CONNECTOR.stop();
        var app = APP.getAndSet(null);
        if (app != null) {
            for (var entry : new HashMap<>(ACTIVE).entrySet()) {
                unregisterInternal(app, entry.getKey(), entry.getValue());
            }
            try {
                app.close();
                EventLogger.info(LOG_CATEGORY, null, LOG_SOURCE, "Long-polling app closed");
            } catch (Exception e) {
                EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                        "Polling app shutdown error: %s".formatted(e.getMessage()));
            }
        }
    }

    /** Test/admin introspection: set of binding ids with live polling sessions. */
    public static Set<Long> activeBindingIds() {
        return new HashSet<>(ACTIVE.keySet());
    }

    /**
     * Makes {@code call}, a setWebhook or deleteWebhook for the bot of {@code token}, and again once a registration retry
     * of that bot still under way has ended: its own deleteWebhook may reach Telegram last (JF-1547).
     */
    static boolean callDespiteRetry(String token, BooleanSupplier call) {
        return CONNECTOR.callDespiteRetry(token, call);
    }

    /** Why the binding's bot could not be registered, or null while it is registered or off. */
    public static @Nullable BotOffline offline(Long bindingId) {
        return CONNECTOR.offline(bindingId);
    }

    /** Test helper: is the SDK app currently running? */
    public static boolean isRunning() {
        var app = APP.get();
        return app != null && app.isRunning();
    }

    /**
     * Test-only injection seam (JCLAW-316). Installs {@code app} into the
     * {@link #APP} reference so {@link #reconcile} reuses it instead of
     * instantiating a real {@link TelegramBotsLongPollingApplication} that
     * would dial {@code api.telegram.org}. Pass {@code null} to clear.
     * Package-private — see {@code TelegramPollingRunnerTestHooks} for the
     * default-package bridge tests use.
     */
    static void setAppForTest(TelegramBotsLongPollingApplication app) {
        APP.set(app);
    }

    /**
     * Test-only state reset (JCLAW-316). Clears {@link #ACTIVE},
     * {@link #SESSIONS} and every retry, restores the real token-rejection probe, and nulls the
     * {@link #APP} reference so each test starts clean.
     */
    static void clearForTest() {
        CONNECTOR.stop();
        ACTIVE.clear();
        // JCLAW-429: drop the session map so each test starts clean.
        SESSIONS.clear();
        // JCLAW-436: restore the real getMe-backed token-rejection probe.
        tokenRejectedCheck = TelegramPollingRunner::tokenRejectedByTelegram;
        APP.set(null);
    }

    private static void registerInternal(TelegramBinding binding, Instant now) {
        var agentName = binding.agent != null ? binding.agent.name : "?";
        if (binding.botToken == null) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE, "Not polling binding %d: %s".formatted(binding.id,
                    TelegramBinding.unreadableBotToken(agentName)));
            return;
        }
        CONNECTOR.connect(new BotConnector.Bot(binding.id, agentName, binding.botToken), now);
    }

    private static Registration register(BotConnector.Bot bot) throws TelegramApiException {
        var app = APP.get();
        if (app == null) throw new IllegalStateException("Telegram polling has stopped");
        var bindingId = bot.bindingId();
        var token = bot.credential();
        try {
            // JCLAW-361: seed the getUpdates start offset from the durable
            // per-bot store and persist the high-water update id as we consume.
            // The SDK keeps the offset only in an in-memory AtomicInteger that
            // resets to 0 on restart, so without this a restart re-fetches and
            // re-dispatches every update Telegram still buffers.
            int persistedOffset = TelegramOffsetStore.load(token);
            LongPollingSingleThreadUpdateConsumer consumer = update -> {
                dispatch(bindingId, update);
                if (update.getUpdateId() != null) {
                    TelegramOffsetStore.persist(token, update.getUpdateId());
                }
            };
            return new Registration(app, app.registerBot(token, () -> TelegramUrl.DEFAULT_URL,
                    seedingGetUpdatesGenerator(persistedOffset), consumer), persistedOffset);
        } catch (Throwable t) {
            // Any failure, an Error included, drops the half-made registration; t goes on unchanged.
            forgetFailedRegistration(app, token);
            throw t;
        }
    }

    /**
     * The SDK records a session before its {@code deleteWebhook} call, so one that failed there would
     * refuse every later registration of the token as "Bot is already registered" until a restart.
     */
    private static void forgetFailedRegistration(TelegramBotsLongPollingApplication app, String token) {
        try {
            app.unregisterBot(token);
        } catch (Exception _) {
            // "Bot is not registered": the failure came before the SDK recorded the session.
        }
    }

    /**
     * {@code getUpdates} generator that seeds the start offset from
     * {@code persistedOffset} (JCLAW-361). Mirrors the SDK's
     * {@code DefaultGetUpdatesGenerator} (limit 100, timeout 50) but clamps the
     * requested offset to {@code max(sdkLastReceived, persistedOffset) + 1}.
     *
     * <p>The clamp is what makes seeding race-free and monotonic: the SDK passes
     * its in-memory {@code lastReceivedUpdate} (0 on a fresh session) on every
     * poll. On the first poll {@code max(0, persisted) + 1 == persisted + 1}, so
     * Telegram skips everything already consumed before the restart. Once the
     * session has advanced past {@code persistedOffset}, {@code max} picks the
     * SDK's own (now higher) value, so the persisted seed never rewinds a
     * running session.
     *
     * <p>JCLAW-375: {@code allowed_updates} is no longer empty. Telegram's
     * default (empty list) excludes {@code message_reaction}, so the inbound
     * reaction-notification handler in {@link #dispatch} would never fire.
     * Passing {@link #ALLOWED_UPDATES} opts the poller into reaction deliveries.
     */
    private static Function<Integer, GetUpdates> seedingGetUpdatesGenerator(int persistedOffset) {
        return sdkLastReceived -> GetUpdates.builder()
                .limit(100)
                .timeout(GET_UPDATES_TIMEOUT_SECONDS)
                .offset(Math.max(sdkLastReceived, persistedOffset) + 1)
                .allowedUpdates(new ArrayList<>(ALLOWED_UPDATES))
                .build();
    }

    private static void unregisterInternal(TelegramBotsLongPollingApplication app,
                                            Long bindingId, String token) {
        ACTIVE.remove(bindingId);
        unregisterFromSdk(app, bindingId, token, SESSIONS.remove(bindingId));
        TelegramChannel.evictToken(token);
        EventLogger.info(LOG_CATEGORY, null, LOG_SOURCE,
                "Unregistered polling session for binding %d".formatted(bindingId));
    }

    private static void unregisterFromSdk(TelegramBotsLongPollingApplication app, Long bindingId, @Nullable String token,
                                          @Nullable BotSession session) {
        try {
            if (token != null) app.unregisterBot(token);
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "Unregister failed for binding %d: %s".formatted(bindingId, e.getMessage()));
        }
        // JCLAW-429: the SDK's unregisterBot calls BotSession.stop() (cancels the
        // poll) but never shuts down the per-session ScheduledExecutorService — so
        // without this every unregister leaks a pool-N thread. shutdown()
        // (not shutdownNow) so an in-flight dispatch isn't interrupted mid-DB
        // write; stop() already canceled the poll, so the executor is idle.
        if (session != null) {
            try {
                session.getExecutor().shutdown();
            } catch (Exception e) {
                EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                        "Executor shutdown failed for binding %d: %s".formatted(bindingId, e.getMessage()));
            }
        }
    }

    // ===== JCLAW-436: standalone token health-probe =====

    /** A (binding id, bot token) pair snapshotted out of a transaction. */
    private record TokenTarget(Long id, String token) {}

    /**
     * JCLAW-436: probe every enabled POLLING binding's bot token against Telegram
     * and disable any the server permanently rejects (getMe 401/403/404 → the
     * token is invalid or revoked). For each rejected token we log an operator
     * alert, persist {@code enabled = false} so no future reconcile re-registers
     * it, and unregister its live polling session if one is active.
     *
     * <p>Driven by {@link jobs.TelegramTokenHealthJob} on a periodic cadence. It
     * replaces the old liveness watchdog, whose SDK-level rebuild logic never
     * actually fired in production (a registered {@code BotSession} always reports
     * {@code isRunning() == true}, so the staleness path was inert).
     *
     * <p>Must NOT throw: a probe failure cannot be allowed to crash the scheduled
     * job. The DB snapshot and each per-binding action are wrapped so one bad
     * binding (or a transient probe error) doesn't abort the rest.
     */
    public static void probeTokenHealth() {
        List<TokenTarget> targets;
        try {
            // Snapshot (id, token) pairs into a plain list inside the tx so no
            // JPA-managed entity escapes to the off-request probe thread.
            targets = Tx.run(() -> {
                var out = new ArrayList<TokenTarget>();
                for (var b : TelegramBinding.findAllEnabledByTransport(ChannelTransport.POLLING)) {
                    out.add(new TokenTarget(b.id, b.botToken));
                }
                return out;
            });
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "Token health probe could not load bindings: %s".formatted(e.getMessage()));
            return;
        }

        for (var target : targets) {
            try {
                if (target.token() == null || !tokenRejectedCheck.test(target.token())) continue;
                EventLogger.error(LOG_CATEGORY, null, LOG_SOURCE, ChannelErrorTemplates.render(
                        ChannelErrorTemplates.telegramTokenRejected(target.id()),
                        ErrorRendering.PLAIN, EventLogger.MESSAGE_MAX_CHARS));
                disableAndUnregisterRejected(target);
            } catch (Exception e) {
                // One bad binding must not abort the rest of the sweep.
                EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                        "Token health probe error for binding %d: %s".formatted(
                                target.id(), e.getMessage()));
            }
        }
    }

    /**
     * Persist {@code enabled = false} and tear down the live session for a
     * binding whose token Telegram rejected. Runs under the class monitor —
     * the same one {@link #reconcile()} and {@link #stop()} serialize on — so a
     * concurrent admin save can't race a half-applied disable: it either sees
     * the pre-disable registry and reconciles the row away afterward, or waits
     * for this to complete. Without the monitor the {@link #ACTIVE}/
     * {@link #SESSIONS} mutation here could interleave with a reconcile mid-flight.
     */
    private static synchronized void disableAndUnregisterRejected(TokenTarget target) {
        disableBindingForInvalidToken(target.id());
        CONNECTOR.forget(target.id());
        var app = APP.get();
        if (app != null && ACTIVE.containsKey(target.id())) {
            unregisterInternal(app, target.id(), target.token());
        }
    }

    /**
     * JCLAW-434: does Telegram reject {@code token} as permanently invalid? Calls
     * {@code getMe} and treats a 401/403/404 (auth / bot-not-found) as a
     * definitive rejection — a revoked or wrong token. A transient/network
     * failure is NOT a rejection (returns false) so a blip never disables a good
     * binding. Backs the default {@link #tokenRejectedCheck}; tests inject a stub.
     */
    private static boolean tokenRejectedByTelegram(String token) {
        if (token == null) return false;
        try {
            TelegramChannel.forToken(token).client()
                    .execute(GetMe.builder().build());
            return false; // Telegram accepted the token
        } catch (Exception e) {
            return TelegramReactionNotifier.ERR_NON_RECOVERABLE.equals(
                    TelegramReactionNotifier.classifyPollingError(e));
        }
    }

    /**
     * JCLAW-434: persist {@code enabled = false} for the binding whose token
     * Telegram rejected, so every future reconcile skips it instead of
     * re-registering a poller that can only 401. Runs in its own transaction (the
     * probe thread is outside one in prod); failures are logged, never thrown — a
     * disable that can't persist must not crash the health probe.
     */
    private static void disableBindingForInvalidToken(Long bindingId) {
        try {
            Tx.run(() -> {
                TelegramBinding b = TelegramBinding.<TelegramBinding>findById(bindingId);
                if (b != null) {
                    b.enabled = false;
                    b.save();
                }
                return null;
            });
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "Failed to disable binding %d after token rejection: %s".formatted(
                            bindingId, e.getMessage()));
        }
    }

    // ===== JCLAW-436 test seam (documented in TelegramPollingRunnerTestHooks) =====

    /**
     * JCLAW-434/436: override the token-rejection check so the health-probe tests
     * can drive the auto-disable path without dialing {@code api.telegram.org}.
     * Pass {@code null} to restore the real {@code getMe} probe.
     */
    static void setTokenRejectedCheckForTest(Predicate<String> p) {
        tokenRejectedCheck = (p != null) ? p : TelegramPollingRunner::tokenRejectedByTelegram;
    }

    /** Snapshot of binding state pulled inside the transaction, then read off-thread. */
    private record Ctx(String botToken, String telegramUserId, Agent agent, boolean enabled) {}

    /**
     * Per-update dispatch. Looks up the binding (re-read for freshness — the
     * admin may have disabled it between the registration and this callback),
     * verifies the sender matches {@link TelegramBinding#telegramUserId},
     * and hands the message off to the bound agent.
     */
    private static void dispatch(Long bindingId, Update update) {
        try {
            // JCLAW-109: parse inline-keyboard callbacks first so text-message
            // parsing stays uncluttered. parseCallback returns null for any
            // non-callback update, so we fall through to the message path below.
            var callback = TelegramChannel.parseCallback(update);
            // JCLAW-371: resolve the bot's own identity so parseUpdate can
            // detect an @mention / text_mention / /cmd@botname / reply-to-bot
            // addressing THIS bot — the group access gate in handleMessage
            // reads InboundMessage.botMentioned. We only need it for the
            // message path; callbacks stay owner-only and don't consult it.
            // JCLAW-375: an inbound message_reaction is neither a callback nor a
            // parseable message — surface it as a gated system event before the
            // non-message short-circuit below would drop it.
            TelegramReactionNotifier.ReactionDelta reaction =
                    callback == null ? TelegramReactionNotifier.parseReaction(update) : null;

            Ctx ctx = loadCtx(bindingId);
            if (ctx == null || !ctx.enabled() || ctx.agent() == null) {
                EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                        "Dropping update for missing/disabled binding %d".formatted(bindingId));
                return;
            }

            InboundMessage msg = null;
            if (callback == null && reaction == null) {
                // Resolve the bot's identity from the same Ctx snapshot owner/agent
                // derive from, rather than ACTIVE — keeps token/owner/agent consistent.
                var identity = TelegramBotIdentity.resolve(ctx.botToken());
                msg = TelegramChannel.parseUpdate(update, identity.username(), identity.userId());
            }
            if (callback == null && reaction == null && msg == null) return;

            if (callback != null) {
                handleCallback(bindingId, ctx, callback);
                return;
            }

            if (reaction != null) {
                handleReaction(ctx.agent(), ctx.botToken(), ctx.telegramUserId(), reaction);
                return;
            }

            // JCLAW-387 B1: detect a forward off the RAW update (the parsed
            // InboundMessage drops the forward fields) so handleMessage can route
            // a forward burst through the coalesce lane.
            handleMessage(bindingId, ctx,
                    Objects.requireNonNull(msg, "callback and reaction are both null, so msg was parsed above"),
                    TelegramReactionNotifier.isForward(update));
        } catch (Exception e) {
            EventLogger.error(LOG_CATEGORY, null, LOG_SOURCE,
                    "Polling update processing error for binding %d: %s".formatted(
                            bindingId, e.getMessage()));
        }
    }

    /**
     * Pull everything we need inside the transaction so the outbound send
     * path doesn't touch JPA-managed state on a non-request thread.
     */
    private static Ctx loadCtx(Long bindingId) {
        return Tx.run(() -> {
            TelegramBinding b = TelegramBinding.findById(bindingId);
            if (b == null) return null;
            // Force eager read of the agent's name/id to avoid detached-proxy
            // access later. @ManyToOne is EAGER by default but harmless to touch.
            if (b.agent != null) {
                var _ = b.agent.name;
            }
            return new Ctx(b.botToken, b.telegramUserId, b.agent, b.enabled);
        });
    }

    private static void handleCallback(Long bindingId, Ctx ctx, InboundCallback callback) {
        if (!TelegramAccessPolicy.callbackAllowed(ctx.telegramUserId().equals(callback.fromId()), callback.data())) {
            EventLogger.warn(LOG_CATEGORY, ctx.agent().name, LOG_SOURCE,
                    "Rejected callback from user %s: binding %d is bound to user %s".formatted(
                            callback.fromId(), bindingId, ctx.telegramUserId()));
            return;
        }
        TelegramCallbackDispatcher.dispatch(ctx.botToken(), ctx.agent(), callback);
    }

    private static void handleMessage(Long bindingId, Ctx ctx, InboundMessage msg,
                                      boolean isForward) {
        // JCLAW-371: DM owner-only; group/supergroup served only when the bot
        // was directly addressed (msg.botMentioned). See TelegramAccessPolicy.
        boolean ownerMatches = ctx.telegramUserId().equals(msg.fromId());
        if (!TelegramAccessPolicy.isAllowed(ownerMatches, msg.chatType(), msg.botMentioned(), ctx.agent().isMain())) {
            EventLogger.warn(LOG_CATEGORY, ctx.agent().name, LOG_SOURCE,
                    "Rejected inbound from %s (id=%s) in %s chat: binding %d (owner %s, mentioned=%s, main=%s)".formatted(
                            msg.fromUsername() != null ? msg.fromUsername() : "?",
                            msg.fromId(), msg.chatType(), bindingId, ctx.telegramUserId(),
                            msg.botMentioned(), ctx.agent().isMain()));
            return;
        }

        EventLogger.info(LOG_CATEGORY, ctx.agent().name, LOG_SOURCE,
                "Polling received from %s: %s".formatted(
                        msg.fromUsername() != null ? msg.fromUsername() : msg.fromId(),
                        Strings.truncate(msg.text(), 50)));

        // JCLAW-370: a DM keys off the binding owner (unchanged); a group/
        // supergroup keys off the chat id (one shared conversation per chat,
        // per forum topic) so every allowed member shares one transcript owned
        // by the binding's JClaw peer rather than fragmenting per-member.
        TelegramInboundTurn.receive("telegram-dispatch", bindingId, ctx.botToken(), ctx.telegramUserId(), ctx.agent(),
                msg, isForward);
    }

    /**
     * JCLAW-831: reaction handling moved to {@link TelegramReactionNotifier}. This
     * delegating shim is retained because {@link TelegramChannel}'s
     * {@code wasSentByBot} javadoc cross-references
     * {@code TelegramPollingRunner#handleReaction}; the poll loop's {@code dispatch}
     * calls through here.
     */
    public static void handleReaction(Agent agent, String botToken, String ownerTelegramUserId,
                                      TelegramReactionNotifier.ReactionDelta reaction) {
        TelegramReactionNotifier.handleReaction(agent, botToken, ownerTelegramUserId, reaction);
    }

}
