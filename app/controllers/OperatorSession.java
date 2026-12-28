package controllers;

import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;
import org.jspecify.annotations.Nullable;
import play.libs.Codec;
import play.libs.Time;
import play.mvc.Scope;
import services.ConfigService;
import services.EventLogger;
import utils.AppClock;

import java.lang.reflect.Type;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BiConsumer;

import static utils.GsonHolder.GSON;

/**
 * What the operator's login cookie carries, and whether a cookie still signs them in. The login and the load test,
 * which signs a cookie of its own, both write it through {@link #stamp}: a claim one of them lacks is a 401 that
 * nothing logs, as the load test's was after JCLAW-1034.
 *
 * <p>Not a Controller: Play makes an action of every public static void method on one, so a call from another class
 * would answer a 302 in place of running it.
 */
public final class OperatorSession {

    private OperatorSession() {}

    /**
     * Generation counter for the admin credential (JCLAW-1034). A session cookie carries the
     * generation it was minted under and {@link AuthCheck} refuses one from an older
     * generation, which is what makes a password reset revoke sessions that already exist —
     * Play's cookies are stateless and otherwise stay valid forever.
     *
     * <p>Under the reserved {@code auth.} prefix, so it is neither readable nor writable
     * through the config API.
     */
    static final String CREDENTIAL_VERSION_KEY = "auth.credentialVersion";

    /** Session key holding the generation a cookie was minted under. */
    static final String SESSION_CREDENTIAL_VERSION = "cv";

    /**
     * Session ids revoked by an explicit sign-out (JCLAW-1159), as a JSON map of id to the
     * epoch-millis after which the entry may be forgotten.
     *
     * <p>Play re-issues the session cookie on every authenticated response, so a dashboard
     * request still in flight when the operator signs out restores the cookie the logout just
     * cleared when it completes 100ms later — the operator lands on the login page still
     * signed in. A stateless cookie cannot be recalled, but the id it was minted with can be
     * refused. Per session rather than a bump of {@link #CREDENTIAL_VERSION_KEY}: that would
     * sign out every session, right for a password change and wrong for one tab's sign-out.
     * Same reserved {@code auth.} prefix, so the config API can neither read nor edit it.
     */
    static final String REVOKED_SESSIONS_KEY = "auth.revokedSessions";

    /** Session key holding the id a cookie was minted with; what a sign-out revokes. */
    static final String SESSION_ID = "sid";

    private static final String AUTHENTICATED = "authenticated";

    private static final Type REVOKED_SESSIONS_TYPE = new TypeToken<Map<String, Long>>() {}.getType();

    /** The current credential generation; {@code "0"} before one has ever been recorded. */
    private static String credentialVersion() {
        return ConfigService.get(CREDENTIAL_VERSION_KEY, "0");
    }

    /** Puts a new login's claims in a cookie through {@code put}: every key {@link #rejection} reads, and the user name. */
    public static void stamp(BiConsumer<String, String> put, String username) {
        put.accept(AUTHENTICATED, "true");
        put.accept("username", username);
        put.accept(SESSION_CREDENTIAL_VERSION, credentialVersion());
        put.accept(SESSION_ID, Codec.UUID());
    }

    /** Why a session cookie is not a usable operator login. */
    enum Rejection {
        /** No login at all, or a cookie that never carried the flag. */
        NOT_AUTHENTICATED,
        /** Signature still valid, but minted before the last password change or reset. */
        CREDENTIALS_CHANGED,
        /** Signature and generation both current, but the operator signed this session out. */
        REVOKED
    }

    /**
     * Classify {@code session}, or {@code null} when it is a live operator login.
     *
     * <p>JCLAW-1121: every cookie read goes through here. Checking the flag without the
     * generation is what let a cookie from a superseded credential reach {@link ApiAuthController#resetPassword}
     * and wipe a newly set password — {@link AuthCheck} compared generations, the two readers
     * that cannot sit behind it did not. Callers render their own body; only the decision is
     * shared, because the three surfaces answer with different codes.
     */
    static @Nullable Rejection rejection(Scope.Session session) {
        if (!"true".equals(session.get(AUTHENTICATED))) {
            return Rejection.NOT_AUTHENTICATED;
        }
        if (!credentialVersion().equals(session.get(SESSION_CREDENTIAL_VERSION))) {
            return Rejection.CREDENTIALS_CHANGED;
        }
        var sid = session.get(SESSION_ID);
        // A cookie minted before ids existed never carried one; it is simply not a login.
        if (sid == null) return Rejection.NOT_AUTHENTICATED;
        if (revokedSessions().containsKey(sid)) return Rejection.REVOKED;
        return null;
    }

    /** The live revocation map — never null; empty when nothing is revoked or the row is unreadable. */
    private static Map<String, Long> revokedSessions() {
        var raw = ConfigService.get(REVOKED_SESSIONS_KEY);
        if (raw == null || raw.isBlank()) return new HashMap<>();
        try {
            Map<String, Long> revoked = GSON.fromJson(raw, REVOKED_SESSIONS_TYPE);
            return revoked != null ? revoked : new HashMap<>();
        }
        catch (JsonSyntaxException e) {
            // Failing closed would lock the operator out of a row the config API cannot reach.
            EventLogger.warn("auth", "Ignoring unreadable " + REVOKED_SESSIONS_KEY + ": " + e.getMessage());
            return new HashMap<>();
        }
    }

    /**
     * Refuse {@code sid} from now on. An entry lives exactly as long as a cookie can: one
     * that outlived the session it names is dead weight, one that expired first is a hole.
     */
    static synchronized void revoke(String sid) {
        var revoked = revokedSessions();
        long now = AppClock.now().toEpochMilli();
        revoked.values().removeIf(expiry -> expiry < now);
        revoked.put(sid, now + sessionLifetimeMillis());
        ConfigService.set(REVOKED_SESSIONS_KEY, GSON.toJson(revoked));
    }

    private static long sessionLifetimeMillis() {
        // No maxAge means a browser-session cookie with no fixed lifetime; a day bounds the
        // list without leaving a realistic window.
        if (Scope.COOKIE_EXPIRE == null) return Duration.ofDays(1).toMillis();
        return Time.parseDuration(Scope.COOKIE_EXPIRE) * 1000L;
    }

    /**
     * Advance the generation, invalidating every existing session cookie.
     *
     * <p>Called on first setup and on reset — the two points the credential actually changes.
     * Deliberately NOT called from the rehash-on-login path: that re-derives the same password
     * at a stronger work factor, and treating it as a change would sign the operator out on the
     * very login that performed it.
     */
    static void bumpCredentialVersion() {
        long next;
        try {
            next = Long.parseLong(credentialVersion()) + 1;
        }
        catch (NumberFormatException _) {
            next = 1;
        }
        ConfigService.set(CREDENTIAL_VERSION_KEY, String.valueOf(next));
    }
}
