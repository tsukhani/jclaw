import channels.TelegramWebhookRateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/**
 * Unit tests for {@link TelegramWebhookRateLimiter} (M1 webhook ingress
 * hardening). Verifies the fixed-window counter allows under the limit, blocks
 * over it within the window, and recovers once the window elapses.
 * {@code resetForTest()} clears static state between cases.
 */
class TelegramWebhookRateLimiterTest extends UnitTest {

    @BeforeEach
    void reset() {
        TelegramWebhookRateLimiter.resetForTest();
    }

    @Test
    void allowsRequestsUpToTheLimit() {
        long binding = 1L;
        IntStream.rangeClosed(1, 5).forEach(i -> assertTrue(TelegramWebhookRateLimiter.allow(binding, 5, 60),
                "request " + i + " of 5 must be allowed within the window"));
    }

    @Test
    void blocksOnceTheLimitIsExceededWithinTheWindow() {
        long binding = 2L;
        IntStream.range(0, 3).forEach(_ -> assertTrue(TelegramWebhookRateLimiter.allow(binding, 3, 60)));
        assertFalse(TelegramWebhookRateLimiter.allow(binding, 3, 60),
                "the 4th request in a max=3 window must be rejected");
        assertFalse(TelegramWebhookRateLimiter.allow(binding, 3, 60),
                "further requests within the same window stay rejected");
    }

    @Test
    void distinctBindingsHaveIndependentCounters() {
        assertTrue(TelegramWebhookRateLimiter.allow(10L, 1, 60));
        assertFalse(TelegramWebhookRateLimiter.allow(10L, 1, 60),
                "binding 10 is over its max of 1");
        assertTrue(TelegramWebhookRateLimiter.allow(11L, 1, 60),
                "binding 11 has its own independent window");
    }

    @Test
    void windowRolloverAllowsAgain() {
        long binding = 3L;
        long openedNs = System.nanoTime();
        // window of 1 second, max 1: first allowed, second blocked.
        assertTrue(TelegramWebhookRateLimiter.allow(binding, 1, 1));
        assertFalse(TelegramWebhookRateLimiter.allow(binding, 1, 1),
                "second request in the same 1s window is blocked");

        // A refused request leaves the window's start alone, so asking until one is allowed finds the rollover.
        AwaitFixture.await().atMost(Duration.ofSeconds(5)).until(() -> TelegramWebhookRateLimiter.allow(binding, 1, 1));
        long rolledOverMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - openedNs);

        // allow() reads System.currentTimeMillis, which can sit a few ms off nanoTime (whole ms, NTP slew).
        assertTrue(rolledOverMs >= 990, "the counter rolled over " + rolledOverMs + " ms into its 1 s window");
    }
}
