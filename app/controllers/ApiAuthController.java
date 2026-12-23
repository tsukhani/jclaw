package controllers;

import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.jspecify.annotations.Nullable;
import play.Play;
import play.libs.Codec;
import play.libs.Time;
import play.mvc.Controller;
import play.mvc.Scope;
import play.mvc.Util;
import services.BreachedPasswordChecker;
import services.ConfigService;
import services.EventLogger;
import services.Tx;
import utils.ApiErrorTemplates;
import utils.ApiResponses;
import utils.AppClock;
import utils.PasswordHasher;
import utils.PlayConfig;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static controllers.AgentAccess.Level.OPERATOR_ONLY;
import static utils.GsonHolder.GSON;

/**
 * Admin authentication.
 *
 * <p>The admin password lives in the Config table under
 * {@link #PASSWORD_HASH_KEY}, hashed via {@link PasswordHasher}. If the row
 * is absent, the application is either freshly installed or the operator
 * deliberately cleared it — both cases surface the same "setup password"
 * flow in the frontend.
 *
 * <p>The {@code jclaw.admin.username} config in application.conf is the
 * login username; no password is read from there.
 */
public class ApiAuthController extends Controller {

    private static final Gson gson = GSON;
    public static final String PASSWORD_HASH_KEY = "auth.admin.passwordHash";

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

    private static final Type REVOKED_SESSIONS_TYPE = new TypeToken<Map<String, Long>>() {}.getType();

    /** The current credential generation; {@code "0"} before one has ever been recorded. */
    static String credentialVersion() {
        return ConfigService.get(CREDENTIAL_VERSION_KEY, "0");
    }

    /**
     * Stamp the current credential generation and a fresh session id into a hand-built
     * session map, for the one caller that mints a cookie without going through
     * {@link #login} — the load-test harness, which signs its own {@code PLAY_SESSION} with
     * the application secret.
     *
     * <p>JCLAW-1034 began rejecting cookies whose generation does not match, which silently
     * 401'd every harness request; the harness had no test coverage, so nothing caught it.
     * JCLAW-1159 added the id, which a cookie must carry to be admitted at all. Exposed as a
     * stamping method rather than by widening the keys and accessors, so a caller cannot
     * pair the wrong key with the wrong value.
     *
     * <p>{@code @Util} is load-bearing: Play enhances every public static method on a
     * Controller into an action, so without it a call from outside this class returns an
     * HTTP 302 redirect instead of running the method — which surfaces as the load test
     * failing with "HTTP 302" and no other clue.
     */
    @Util
    public static void stampSessionClaims(Map<String, String> sessionData) {
        sessionData.put(SESSION_CREDENTIAL_VERSION, credentialVersion());
        sessionData.put(SESSION_ID, Codec.UUID());
    }

    /** Why a session cookie is not a usable operator login. */
    enum SessionRejection {
        /** No login at all, or a cookie that never carried the flag. */
        NOT_AUTHENTICATED,
        /** Signature still valid, but minted before the last password change or reset. */
        CREDENTIALS_CHANGED,
        /** Signature and generation both current, but the operator signed this session out. */
        REVOKED
    }

    /**
     * Classify the current session cookie, or {@code null} when it is a live operator login.
     *
     * <p>JCLAW-1121: every cookie read goes through here. Checking the flag without the
     * generation is what let a cookie from a superseded credential reach {@link #resetPassword}
     * and wipe a newly set password — {@link AuthCheck} compared generations, the two readers
     * that cannot sit behind it did not. Callers render their own body; only the decision is
     * shared, because the three surfaces answer with different codes.
     */
    static @Nullable SessionRejection sessionRejection() {
        if (!"true".equals(session.get("authenticated"))) {
            return SessionRejection.NOT_AUTHENTICATED;
        }
        if (!credentialVersion().equals(session.get(SESSION_CREDENTIAL_VERSION))) {
            return SessionRejection.CREDENTIALS_CHANGED;
        }
        var sid = session.get(SESSION_ID);
        // A cookie minted before ids existed never carried one; it is simply not a login.
        if (sid == null) return SessionRejection.NOT_AUTHENTICATED;
        if (revokedSessions().containsKey(sid)) return SessionRejection.REVOKED;
        return null;
    }

    /** The live revocation map — never null; empty when nothing is revoked or the row is unreadable. */
    private static Map<String, Long> revokedSessions() {
        var raw = ConfigService.get(REVOKED_SESSIONS_KEY);
        if (raw == null || raw.isBlank()) return new HashMap<>();
        try {
            Map<String, Long> revoked = gson.fromJson(raw, REVOKED_SESSIONS_TYPE);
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
    private static synchronized void revokeSession(String sid) {
        var revoked = revokedSessions();
        long now = AppClock.now().toEpochMilli();
        revoked.values().removeIf(expiry -> expiry < now);
        revoked.put(sid, now + sessionLifetimeMillis());
        ConfigService.set(REVOKED_SESSIONS_KEY, gson.toJson(revoked));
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
    private static void bumpCredentialVersion() {
        long next;
        try {
            next = Long.parseLong(credentialVersion()) + 1;
        }
        catch (NumberFormatException _) {
            next = 1;
        }
        ConfigService.set(CREDENTIAL_VERSION_KEY, String.valueOf(next));
    }

    // JCLAW-741: password policy (length over complexity, NIST 800-63B) — a
    // minimum length and a sane maximum that bounds per-attempt PBKDF2 cost,
    // no composition rules. The floor is enforced here (authoritative); the
    // frontend strength meter is advisory above it.
    private static final int MIN_PASSWORD_LENGTH = 12;
    private static final int MAX_PASSWORD_LENGTH = 128;

    // JCLAW-741: failed-login throttle tunables (application.conf overridable).
    private static final String CFG_LOGIN_MAX_FAILURES = "auth.login.rate-limit.max-failures";
    private static final String CFG_LOGIN_WINDOW_SECONDS = "auth.login.rate-limit.window-seconds";
    private static final int DEFAULT_LOGIN_MAX_FAILURES = 10;
    private static final long DEFAULT_LOGIN_WINDOW_SECONDS = 300L;


    public record AuthStatusResponse(boolean passwordSet) {}

    public record SetupRequest(String password) {}

    public record SetupOkResponse(String status) {}

    public record LoginRequest(String username, String password) {}

    public record LoginResponse(String status, String username) {}

    public record LogoutResponse(String status) {}

    public record ResetPasswordResponse(String status) {}

    private static final String AUTH_REQUIRED = "Authentication required";

    /** GET /api/auth/status — unauthenticated. Returns whether a password
     *  has been set, so the login/setup routing decision lives client-side. */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = AuthStatusResponse.class)))
    @AgentAccess(OPERATOR_ONLY)
    public static void status() {
        renderJSON(gson.toJson(new AuthStatusResponse(passwordSet())));
    }

    /** Whether an admin password is set: none on a fresh install, nor after {@code jclaw.sh reset} clears it. */
    public static boolean passwordSet() {
        var hash = ConfigService.get(PASSWORD_HASH_KEY);
        return hash != null && !hash.isBlank();
    }

    /** POST /api/auth/setup — unauthenticated but only accepted when no
     *  password has been set yet. Body: {@code {"password":"..."}}.
     *  Returning 409 when a password already exists closes a race where a
     *  second actor could overwrite the first install's credentials. */
    @SuppressWarnings("java:S2259")
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = SetupRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SetupOkResponse.class)))
    @AgentAccess(value = OPERATOR_ONLY,
            reason = "creates the admin password before one exists -- account takeover")
    public static void setup() {
        // JCLAW-764 / AD-1 (defense-in-depth, VulnHunter follow-up): setup() is
        // unauthenticated and not behind @With(AuthCheck.class), so the provenance gate
        // never runs here. It is currently safe only because it 409s once a password
        // exists (below); gate it too — consistently with resetPassword/logout — so its
        // safety no longer depends on that precondition surviving a future refactor. An
        // app-originated caller must never reach the credential-bootstrap path.
        if (AppOriginGate.isBlocked()) {
            ApiResponses.error(403, ApiResponses.APP_SCOPE, "App-originated request may not set up the password");
        }
        // JCLAW-1025: the credential bootstrap binds to whoever arrives first, so an attacker
        // racing a fresh instance only needs to keep trying. Share the login throttle, keyed on
        // the socket peer, and count each rejected attempt below — an unset instance is the one
        // state where repetition is worth anything.
        String clientIp = request.remoteAddress != null ? request.remoteAddress : "unknown";
        if (!LoginRateLimiter.allow(clientIp, loginMaxFailures(), loginWindowSeconds())) {
            EventLogger.warn("auth", "Setup throttled for %s (too many recent attempts)".formatted(clientIp));
            ApiResponses.error(429, ApiResponses.TOO_MANY_ATTEMPTS, "Too many setup attempts. Try again later.");
        }
        var existing = ConfigService.get(PASSWORD_HASH_KEY);
        if (existing != null && !existing.isBlank()) {
            LoginRateLimiter.recordFailure(clientIp, loginWindowSeconds());
            ApiResponses.error(409, ApiResponses.ALREADY_SET, "Password is already set");
        }
        // JCLAW-674: only a malformed body maps to 400 (JsonBodyReader);
        // ConfigService.set / PasswordHasher.hash stay outside any catch so a
        // genuine infra failure surfaces as Play's 500, not a misleading 400.
        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        var password = JsonBodyReader.optString(body, "password", false);
        if (password == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        if (password.length() < MIN_PASSWORD_LENGTH) {
            ApiResponses.errorWithTemplate(400, ApiResponses.PASSWORD_TOO_SHORT,
                    "Password must be at least %d characters".formatted(MIN_PASSWORD_LENGTH),
                    ApiErrorTemplates.passwordTooShort(MIN_PASSWORD_LENGTH));
        }
        if (password.length() > MAX_PASSWORD_LENGTH) {
            ApiResponses.errorWithTemplate(400, ApiResponses.PASSWORD_TOO_LONG,
                    "Password must be at most %d characters".formatted(MAX_PASSWORD_LENGTH),
                    ApiErrorTemplates.passwordTooLong(MAX_PASSWORD_LENGTH));
        }
        // JCLAW-741: reject passwords found in a known breach. Never blocks on
        // the network — a slow/unreachable HIBP lookup degrades to the offline
        // list (see BreachedPasswordChecker).
        if (BreachedPasswordChecker.isBreached(password)) {
            ApiResponses.error(400, ApiResponses.PASSWORD_BREACHED,
                    "This password appears in a known data breach. Choose a different one.");
        }
        // JCLAW-782: the check above is a fast, friendly reject; the write itself
        // must be atomic so two setup() calls that both pass the check can't both
        // land a hash (last-writer-wins). setIfAbsent inserts only if the key is
        // still absent, so a losing concurrent bootstrap gets the same 409.
        if (!ConfigService.setIfAbsent(PASSWORD_HASH_KEY, PasswordHasher.hash(password))) {
            LoginRateLimiter.recordFailure(clientIp, loginWindowSeconds());
            ApiResponses.error(409, ApiResponses.ALREADY_SET, "Password is already set");
        }
        bumpCredentialVersion();
        LoginRateLimiter.recordSuccess(clientIp);
        EventLogger.info("auth", "Admin password set for the first time");
        renderJSON(gson.toJson(new SetupOkResponse("ok")));
    }

    @SuppressWarnings("java:S2259")
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = LoginRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = LoginResponse.class)))
    @AgentAccess(value = OPERATOR_ONLY, reason = "mints an operator session")
    public static void login() {
        // Before the throttle, so a sandboxed view cannot spend the operator's failed-login budget.
        AuthCheck.refuseOpaqueOrCrossSite();
        // JCLAW-741: throttle brute-force / PBKDF2 CPU-exhaustion before any
        // work. Keyed on the socket peer; a source with too many recent
        // failures is rejected with 429 without touching the DB or the
        // 600k-iteration verify. A stale lock-out window auto-clears.
        // request.remoteAddress is null in the functional-test harness (Netty
        // always populates it in production). Coalesce so the throttle's
        // ConcurrentHashMap key is never null.
        String clientIp = request.remoteAddress != null ? request.remoteAddress : "unknown";
        if (!LoginRateLimiter.allow(clientIp, loginMaxFailures(), loginWindowSeconds())) {
            EventLogger.warn("auth", "Login throttled for %s (too many failed attempts)".formatted(clientIp));
            ApiResponses.error(429, ApiResponses.TOO_MANY_ATTEMPTS, "Too many login attempts. Try again later.");
        }

        // JCLAW-674: same migration as setup() — malformed body → 400 via
        // JsonBodyReader; ConfigService.get / PasswordHasher.verify run outside
        // any catch so a genuine infra failure surfaces as 500, not a
        // misleading 400.
        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }
        var username = JsonBodyReader.optString(body, "username", false);
        var password = JsonBodyReader.optString(body, "password", false);
        if (username == null || password == null) {
            badRequest();
            throw ApiResponses.unreachable();
        }

        var expectedUser = Play.configuration.getProperty("jclaw.admin.username", "admin");
        var storedHash = ConfigService.get(PASSWORD_HASH_KEY);

        if (storedHash == null || storedHash.isBlank()) {
            // Fresh install (or post-reset) — clients should route to
            // /setup-password via /api/auth/status. Surface the same
            // 401 as an invalid login so a curler can't tell whether
            // any account exists.
            ApiResponses.error(401, ApiResponses.INVALID_CREDENTIALS, "Invalid credentials");
        }

        if (constantTimeEquals(expectedUser, username)
                && PasswordHasher.verify(password, storedHash)) {
            LoginRateLimiter.recordSuccess(clientIp);
            session.put("authenticated", "true");
            session.put("username", username);
            session.put(SESSION_CREDENTIAL_VERSION, credentialVersion());
            session.put(SESSION_ID, Codec.UUID());
            // JCLAW-731: transparent rehash-on-login. We hold the plaintext and
            // the verify just succeeded, so upgrade a hash written at an older,
            // weaker PBKDF2 work factor to the current one. Best-effort — a
            // ConfigService hiccup must never fail an otherwise-valid login.
            if (PasswordHasher.needsRehash(storedHash)) {
                try {
                    var rehashed = PasswordHasher.hash(password);
                    // Its own transaction: a write failing in the login's would doom it, answering 500 and dropping
                    // the new session (JF-1084).
                    Tx.inOwnTransaction(() -> ConfigService.set(PASSWORD_HASH_KEY, rehashed));
                    EventLogger.info("auth", "Upgraded admin password hash to the current work factor");
                }
                catch (Exception e) {
                    EventLogger.warn("auth", "Password-hash upgrade failed (login still succeeds): " + e.getMessage());
                }
            }
            EventLogger.info("auth", "Admin login successful");
            renderJSON(gson.toJson(new LoginResponse("ok", username)));
        }
        else {
            LoginRateLimiter.recordFailure(clientIp, loginWindowSeconds());
            EventLogger.warn("auth", "Admin login failed for username: %s".formatted(username));
            ApiResponses.error(401, ApiResponses.INVALID_CREDENTIALS, "Invalid credentials");
        }
    }

    private static int loginMaxFailures() {
        return PlayConfig.intOr(CFG_LOGIN_MAX_FAILURES, DEFAULT_LOGIN_MAX_FAILURES);
    }

    private static long loginWindowSeconds() {
        return PlayConfig.intOr(CFG_LOGIN_WINDOW_SECONDS, (int) DEFAULT_LOGIN_WINDOW_SECONDS);
    }

    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = LogoutResponse.class)))
    @AgentAccess(value = OPERATOR_ONLY, reason = "clears the operator's own session")
    public static void logout() {
        // JCLAW-764 / AD-1: same rationale as resetPassword — an app-originated
        // caller must not be able to log the operator out via the ambient cookie.
        if (AppOriginGate.isBlocked()) {
            ApiResponses.error(403, ApiResponses.APP_SCOPE, "App-originated request may not log the operator out");
        }
        AuthCheck.refuseOpaqueOrCrossSite();
        // The clear below loses to any in-flight response that re-issues the cookie; the id does not.
        var sid = session.get(SESSION_ID);
        if (sid != null) revokeSession(sid);
        session.clear();
        EventLogger.info("auth", "Admin logged out");
        renderJSON(gson.toJson(new LogoutResponse("ok")));
    }

    /**
     * POST /api/auth/reset-password — authenticated. Wipes the stored hash
     * and clears the current session so the user is immediately signed out.
     * Next access routes through the /setup-password flow via the frontend
     * middleware's {@code checkPasswordSet()} gate.
     *
     * <p>This is deliberately not the same shape as {@link #setup} — setup
     * is first-install (unauthenticated, 409s if already set); reset is
     * "I'm the current admin, I want to start over" (authenticated, always
     * succeeds). Separate endpoints keep the authentication-required gate
     * on reset and the no-auth gate on setup from getting tangled.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ResetPasswordResponse.class)))
    @AgentAccess(value = OPERATOR_ONLY, reason = "wipes the stored admin hash and signs the operator out")
    public static void resetPassword() {
        // JCLAW-764 / AD-1: this endpoint is session-sensitive but not behind
        // @With(AuthCheck.class) (setup/login must stay unauthenticated), so the
        // AuthCheck provenance gate never runs here. A same-origin app rides the
        // operator cookie — block an app-originated call before it can wipe the
        // admin credential.
        if (AppOriginGate.isBlocked()) {
            ApiResponses.error(403, ApiResponses.APP_SCOPE, "App-originated request may not reset the password");
        }
        AuthCheck.refuseOpaqueOrCrossSite();
        switch (sessionRejection()) {
            case null -> { /* live operator session */ }
            case CREDENTIALS_CHANGED -> {
                session.clear();
                ApiResponses.error(401, ApiResponses.CREDENTIALS_CHANGED, AUTH_REQUIRED);
            }
            case REVOKED -> {
                session.clear();
                ApiResponses.error(401, ApiResponses.SESSION_REVOKED, AUTH_REQUIRED);
            }
            case NOT_AUTHENTICATED ->
                    ApiResponses.error(401, ApiResponses.AUTHENTICATION_REQUIRED, AUTH_REQUIRED);
        }
        ConfigService.delete(PASSWORD_HASH_KEY);
        bumpCredentialVersion();
        session.clear();
        EventLogger.info("auth", "Admin password reset — every other session signed out too");
        renderJSON(gson.toJson(new ResetPasswordResponse("ok")));
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}
