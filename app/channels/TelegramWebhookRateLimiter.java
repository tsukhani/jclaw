package channels;

import java.util.concurrent.ConcurrentHashMap;

/**
 * M1 webhook ingress hardening: a simple, thread-safe, in-memory fixed-window
 * request counter keyed by {@code bindingId}. The webhook controller consults
 * this BEFORE the secret-token compare so a wrong-secret flood against one
 * binding is rejected with a cheap HTTP 429 rather than paying the
 * {@link java.security.MessageDigest} compares on every request.
 *
 * <p>Single-JVM by design — the limiter lives in process memory and resets on
 * restart. JClaw runs as one JVM, so a shared in-memory counter is the right
 * granularity; a distributed limiter would be over-engineering here.
 *
 * <p>Window semantics are a classic fixed window: each binding tracks a window
 * start timestamp and a count. When a request arrives after the window has
 * elapsed, the window rolls over (start reset to now, count reset to 1) and the
 * request is allowed. Within an active window, the count increments and the
 * request is rejected once it would exceed {@code max}. Fixed-window can admit
 * up to ~2x {@code max} across a window boundary; that burst tolerance is
 * acceptable for abuse-throttling (vs. precise quota enforcement).
 */
public final class TelegramWebhookRateLimiter {

    private TelegramWebhookRateLimiter() {}

    /** One binding's fixed window: when it opened, and the requests seen in it. */
    private record Window(long startMs, int count) {}

    private static final ConcurrentHashMap<Long, Window> windows = new ConcurrentHashMap<>();

    /**
     * Record a request for {@code bindingId} and report whether it is within
     * the limit. Returns {@code true} when the request is allowed, {@code false}
     * when the binding has exceeded {@code max} requests inside the current
     * {@code windowSeconds} window (the caller should reject with HTTP 429).
     *
     * <p>Each request is judged on the count it made itself: {@link ConcurrentHashMap#compute}
     * returns that count, where a counter read afterwards could hold a later request's.
     */
    public static boolean allow(long bindingId, int max, long windowSeconds) {
        long now = System.currentTimeMillis();
        long windowMs = windowSeconds * 1000L;
        return windows.compute(bindingId, (_, open) -> open == null || now - open.startMs() >= windowMs
                ? new Window(now, 1) : new Window(open.startMs(), open.count() + 1)).count() <= max;
    }

    /** Visible for tests: clear all per-binding counters so static state does
     *  not leak across test cases (call from {@code @BeforeEach}). */
    public static void resetForTest() {
        windows.clear();
    }
}
