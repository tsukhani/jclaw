import controllers.LoginRateLimiter;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.util.stream.IntStream;

/**
 * JCLAW-741: unit coverage for the failed-login throttle. The throttle is
 * process-global and keeps what earlier tests in the JVM recorded, so every case
 * keys on a distinctive, test-private IP string and never touches global state it
 * does not own — no clear(), no assertion on another key's count (mirrors
 * SubagentRegistryStateTest).
 */
class LoginRateLimiterTest extends UnitTest {

    @Test
    void allowsAnUnknownSource() {
        assertTrue(LoginRateLimiter.allow("test-unknown-1", 3, 60));
    }

    @Test
    void locksOutAfterMaxFailures() {
        String ip = "test-lockout-1";
        IntStream.range(0, 3).forEach(i -> {
            assertTrue(LoginRateLimiter.allow(ip, 3, 60), "attempt " + i + " should be allowed");
            LoginRateLimiter.recordFailure(ip, 60);
        });
        assertFalse(LoginRateLimiter.allow(ip, 3, 60), "should be locked out after 3 failures");
    }

    @Test
    void successClearsTheCounter() {
        String ip = "test-success-1";
        IntStream.range(0, 5).forEach(_ -> LoginRateLimiter.recordFailure(ip, 60));
        assertFalse(LoginRateLimiter.allow(ip, 3, 60));
        LoginRateLimiter.recordSuccess(ip);
        assertTrue(LoginRateLimiter.allow(ip, 3, 60), "a successful login must reset the source");
    }

    @Test
    void staleWindowNeverLocksOut() {
        // windowSeconds=0 → every check sees an already-elapsed window, so
        // failures roll over instead of accumulating. Exercises the rollover
        // branch deterministically without sleeping.
        String ip = "test-stale-1";
        IntStream.range(0, 10).forEach(_ -> LoginRateLimiter.recordFailure(ip, 0));
        assertTrue(LoginRateLimiter.allow(ip, 3, 0));
    }

    @Test
    void sourcesAreIndependent() {
        String a = "test-indep-a";
        String b = "test-indep-b";
        IntStream.range(0, 3).forEach(_ -> LoginRateLimiter.recordFailure(a, 60));
        assertFalse(LoginRateLimiter.allow(a, 3, 60));
        assertTrue(LoginRateLimiter.allow(b, 3, 60), "one locked-out source must not affect another");
    }
}
