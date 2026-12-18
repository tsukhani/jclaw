package channels;

import models.TelegramBinding;
import org.jspecify.annotations.Nullable;
import org.telegram.telegrambots.meta.api.methods.GetMe;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.User;
import services.EventLogger;
import services.Tx;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves a Telegram bot's own identity — numeric user id and {@code @}-handle
 * — so the inbound parse path ({@link TelegramChannel#parseUpdate(Update, String, Long)})
 * can decide whether a {@code mention} / {@code text_mention} / {@code /cmd@botname}
 * addresses <i>this</i> bot (JCLAW-371, activating JCLAW-367's identity-aware parse).
 *
 * <p>The user id is free: Telegram bot tokens are shaped {@code <bot_id>:<hash>},
 * so the numeric prefix before the first {@code ':'} is the bot's user id — no API
 * call needed. The username is only knowable from a {@code getMe} call, which we
 * issue once per token through {@link TelegramChannel#forToken(String)}'s client
 * and cache (resolved identities live in {@link #CACHE} keyed by token). On any
 * {@code getMe} failure (bad/revoked token, network blip) we fall back to
 * {@code (userId from token, username = null)} so mention-by-handle simply stays
 * dormant for that token rather than aborting the inbound turn — a reply-to-bot
 * mention (matched by id) still works. Because {@code resolve} runs once per
 * inbound update, a failure is held for {@link #FAILURE_BACKOFF_MS} so a revoked
 * token costs one blocking {@code getMe} per minute rather than one per message.
 */
public final class TelegramBotIdentity {

    private static final String LOG_CATEGORY = "channel";
    private static final String LOG_SOURCE = "telegram";

    private static final ConcurrentHashMap<String, Identity> CACHE = new ConcurrentHashMap<>();

    /** Short enough that mention-by-handle recovers on its own after a blip. */
    private static final long FAILURE_BACKOFF_MS = 60_000L;

    /** Token → epoch-ms before which a failed {@code getMe} must not be retried. */
    private static final ConcurrentHashMap<String, Long> RETRY_AFTER = new ConcurrentHashMap<>();

    /**
     * Resolved bot identity.
     *
     * @param userId   the bot's numeric Telegram user id, derived from the token
     *                 prefix; null only when the token has no numeric prefix
     * @param username the bot's {@code @}-handle (without the leading {@code @}),
     *                 or null when {@code getMe} failed or returned no username
     */
    public record Identity(@Nullable Long userId, @Nullable String username) {}

    private TelegramBotIdentity() {}

    /**
     * Resolve (and cache) the {@link Identity} for {@code botToken}. The username
     * is fetched via {@code getMe} on first call for a token and reused thereafter;
     * the user id is parsed from the token with no API call. Never throws — a
     * {@code getMe} failure degrades to {@code (userId, null)} and suppresses the
     * next attempt for {@link #FAILURE_BACKOFF_MS}.
     */
    public static Identity resolve(String botToken) {
        if (botToken == null || botToken.isBlank()) return new Identity(null, null);
        Identity cached = CACHE.get(botToken);
        if (cached != null) return cached;
        Long retryAfter = RETRY_AFTER.get(botToken);
        if (retryAfter != null && System.currentTimeMillis() < retryAfter) {
            return new Identity(userIdFromToken(botToken), null);
        }
        // Resolve OUTSIDE computeIfAbsent: resolveUncached makes a blocking getMe HTTP
        // call, which must not run while holding a ConcurrentHashMap bin lock.
        Identity fresh = resolveUncached(botToken);
        // Only cache a fully-resolved identity permanently. A null username means getMe
        // failed (bots always have a username), so hold it for the backoff window only —
        // a blip must not permanently disable mention-by-handle for this token.
        var username = fresh.username();
        if (username == null) {
            RETRY_AFTER.put(botToken, System.currentTimeMillis() + FAILURE_BACKOFF_MS);
            return fresh;
        }
        Identity prior = CACHE.putIfAbsent(botToken, fresh);
        if (prior != null) return prior;
        recordUsername(botToken, username);
        return fresh;
    }

    /**
     * Keep the username on the token's binding, where the Queue panel reads it (JF-889): on the {@code getMe} this class
     * already makes once per token, until {@link #forget}. Best effort in a transaction of its own, so a failure costs
     * the inbound turn nothing.
     */
    private static void recordUsername(String botToken, String username) {
        try {
            Tx.inOwnTransaction(() -> {
                var binding = TelegramBinding.findByBotToken(botToken);
                if (binding != null && !username.equals(binding.botUsername)) {
                    binding.botUsername = username;
                    binding.save();
                }
            });
        } catch (RuntimeException e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "Bot username not stored on its binding: %s".formatted(e.getMessage()));
        }
    }

    /**
     * Drop what {@code botToken} resolved to, and its failure backoff, so the next resolve asks {@code getMe} again and
     * names the binding that holds the token now. A binding created with the token, or switched to it, calls this: the
     * cache outlives a deleted binding, and a resolve it answers stores no name.
     */
    public static void forget(@Nullable String botToken) {
        if (botToken == null) return;
        CACHE.remove(botToken);
        RETRY_AFTER.remove(botToken);
    }

    /** Test-only: {@link #forget}. */
    static void clearForTest(String botToken) {
        forget(botToken);
    }

    private static Identity resolveUncached(String botToken) {
        return new Identity(userIdFromToken(botToken), fetchUsername(botToken));
    }

    /** Numeric prefix before the first {@code ':'} in a {@code <bot_id>:<hash>} token, or null. */
    private static @Nullable Long userIdFromToken(String botToken) {
        int colon = botToken.indexOf(':');
        if (colon <= 0) return null;
        try {
            return Long.parseLong(botToken.substring(0, colon));
        } catch (NumberFormatException _) {
            return null;
        }
    }

    /** {@code getMe} the bot's username; null on any failure (logged at warn). */
    private static @Nullable String fetchUsername(String botToken) {
        try {
            User me = TelegramChannel.forToken(botToken).client()
                    .execute(GetMe.builder().build());
            return me != null ? me.getUserName() : null;
        } catch (Exception e) {
            EventLogger.warn(LOG_CATEGORY, null, LOG_SOURCE,
                    "getMe failed resolving bot username: %s".formatted(e.getMessage()));
            return null;
        }
    }
}
