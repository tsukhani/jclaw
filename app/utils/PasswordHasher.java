package utils;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import play.Play;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Password hashing via JDK-native PBKDF2 with HMAC-SHA256.
 *
 * <p>The on-disk format is a single colon-separated string so the hash fits
 * into a single {@code ConfigService} value without extra columns:
 * {@code pbkdf2-sha256:<iterations>:<base64-salt>:<base64-hash>}.
 *
 * <p>Iteration count is pinned at {@link #ITERATIONS} — 600,000, the OWASP-2023
 * work factor for PBKDF2-HMAC-SHA256 (JCLAW-731 raised it from 150,000) — and
 * at {@link #TEST_ITERATIONS} only while Play runs in test mode.
 * {@link #verify} reads the count from the stored string rather than the
 * constant, so hashes written at any earlier factor still authenticate — no
 * forced reset. Login re-hashes an older hash on the next successful verify
 * ({@link #needsRehash}).
 *
 * <p>Why PBKDF2 instead of BCrypt: no new dependency needed, JDK ships the
 * algorithm, and the threat model is "single-user self-hosted app" — the
 * password file never crosses a network boundary, so the marginal benefit
 * of BCrypt's memory-hardness doesn't justify pulling in a library.
 */
public final class PasswordHasher {

    private PasswordHasher() {}

    private static final String ALGORITHM = "PBKDF2WithHmacSHA256";
    private static final int ITERATIONS = 600_000;
    // A constant, not a setting, so nothing can lower the production count. The suite hashes the
    // admin password before ~2,300 tests and logs in after most; at 600,000 those two hashes were
    // 35-59% of each API controller test class's wall time (JF-965).
    private static final int TEST_ITERATIONS = 1_000;
    private static final int SALT_BYTES = 16;
    private static final int HASH_BITS = 256;
    private static final String PREFIX = "pbkdf2-sha256";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The work factor a new hash is written at, in test mode or out of it. */
    public static int iterations(boolean testMode) {
        return testMode ? TEST_ITERATIONS : ITERATIONS;
    }

    private static int currentIterations() {
        return iterations(Play.runningInTestMode());
    }

    /** Hash a password for storage. Returns a self-describing string
     *  suitable for direct storage in ConfigService. */
    public static @NonNull String hash(@NonNull String plaintext) {
        int iterations = currentIterations();
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        byte[] hash = pbkdf2(plaintext.toCharArray(), salt, iterations, HASH_BITS);
        var b64 = Base64.getEncoder().withoutPadding();
        return "%s:%d:%s:%s".formatted(
                PREFIX, iterations,
                b64.encodeToString(salt),
                b64.encodeToString(hash));
    }

    /** Constant-time verify a plaintext against a stored hash string.
     *  Returns false on any parse error rather than throwing — callers
     *  treat a malformed stored hash as "password unset". */
    public static boolean verify(@Nullable String plaintext, @Nullable String stored) {
        if (plaintext == null || stored == null) return false;
        var parts = stored.split(":");
        if (parts.length != 4 || !PREFIX.equals(parts[0])) return false;
        try {
            int iterations = Integer.parseInt(parts[1]);
            var b64 = Base64.getDecoder();
            byte[] salt = b64.decode(parts[2]);
            byte[] expected = b64.decode(parts[3]);
            byte[] actual = pbkdf2(plaintext.toCharArray(), salt, iterations, expected.length * 8);
            return MessageDigest.isEqual(expected, actual);
        }
        catch (Exception _) {
            return false;
        }
    }

    /** Whether {@code stored} was written at a weaker work factor than the
     *  current {@link #iterations(boolean)} and should be transparently re-hashed on
     *  the next successful login. False for a blank or malformed hash — there
     *  is nothing safe to upgrade. */
    public static boolean needsRehash(@Nullable String stored) {
        if (stored == null) return false;
        var parts = stored.split(":");
        if (parts.length != 4 || !PREFIX.equals(parts[0])) return false;
        try {
            return Integer.parseInt(parts[1]) < currentIterations();
        }
        catch (NumberFormatException _) {
            return false;
        }
    }

    private static byte[] pbkdf2(char[] password, byte[] salt, int iterations, int keyBits) {
        try {
            var spec = new PBEKeySpec(password, salt, iterations, keyBits);
            var skf = SecretKeyFactory.getInstance(ALGORITHM);
            return skf.generateSecret(spec).getEncoded();
        }
        catch (Exception e) {
            throw new IllegalStateException("PBKDF2 unavailable — JDK install broken?", e);
        }
    }

}
