import controllers.ApiAuthController;
import models.ApiToken;
import services.ConfigService;
import services.InternalApiTokenService;
import services.Tx;
import utils.PasswordHasher;
import utils.TokenHasher;

/**
 * Test-only helper — seed a known admin password hash into the Config table
 * so FunctionalTests that exercise the login flow can use a predictable
 * plaintext. Each write commits before it returns, so the HTTP request under
 * test sees it.
 */
public final class AuthFixture {

    private AuthFixture() {}

    public static void seedAdminPassword(String plaintext) {
        var hash = PasswordHasher.hash(plaintext);
        commit(() -> ConfigService.set(ApiAuthController.PASSWORD_HASH_KEY, hash));
    }

    /** Counterpart to {@link #seedAdminPassword} — commits the delete, so tests that exercise the
     *  "password unset" flow see an empty Config row from the HTTP-handler side. */
    public static void clearAdminPassword() {
        commit(() -> ConfigService.delete(ApiAuthController.PASSWORD_HASH_KEY));
    }

    /** Mint a dedicated bearer token row and commit it, returning the plaintext.
     *
     *  <p>Deliberately does NOT go through {@link InternalApiTokenService#token()}:
     *  that caches the plaintext in a static field and only re-verifies the
     *  backing row on a cache miss. play1 runs test classes concurrently and
     *  several call {@code Fixtures.deleteDatabase()}, so the cached token can
     *  outlive its row and authenticate against nothing. Minting our own row
     *  keeps the fixture self-contained.
     *
     *  <p>Committed before it returns, as {@link #seedAdminPassword} is. */
    public static String seedBearerToken() {
        var plaintext = TokenHasher.mint();
        commit(() -> {
            var row = new ApiToken();
            row.ownerUsername = InternalApiTokenService.SYSTEM_OWNER;
            row.secretHash = TokenHasher.hash(plaintext);
            row.save();
        });
        return plaintext;
    }

    private static void commit(Runnable block) {
        Tx.run(block);
        ConfigService.clearCache();
    }
}
