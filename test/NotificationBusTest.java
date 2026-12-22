import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.NotificationBus;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests for the in-memory pub/sub NotificationBus.
 * Pure in-memory — no DB needed.
 */
class NotificationBusTest extends UnitTest {

    private final java.util.List<Runnable> unsubscribers = new ArrayList<>();
    /** What a slow listener blocks on: the deadline interrupts it, and this frees it if that interrupt never comes. */
    private final CountDownLatch slowRelease = new CountDownLatch(1);

    @AfterEach
    void cleanup() {
        slowRelease.countDown();
        // Unsubscribe all listeners added during the test
        for (var unsub : unsubscribers) {
            unsub.run();
        }
        unsubscribers.clear();
    }

    private Runnable subscribe(java.util.function.Consumer<String> listener) {
        var unsub = NotificationBus.subscribe(listener);
        unsubscribers.add(unsub);
        return unsub;
    }

    /** {@code listener} on {@code type}'s events alone: every turn in the JVM publishes too, an earlier class's still finishing included. */
    private Runnable subscribe(String type, java.util.function.Consumer<String> listener) {
        return subscribe(msg -> {
            if (msg.contains("\"type\":\"" + type + "\"")) listener.accept(msg);
        });
    }

    // --- typed event listeners ---

    @Test
    void anEventListenerHearsEachEventBeforeThePublishReturnsAndOneThatThrowsStaysSubscribedAndReachesNoCaller() {
        var type = "test.typed-" + System.nanoTime();
        var thrown = new java.util.concurrent.atomic.AtomicInteger();
        var seen = new java.util.concurrent.CopyOnWriteArrayList<String>();
        unsubscribers.add(NotificationBus.subscribeEvents((t, d) -> {
            if (!t.equals(type)) return;
            thrown.incrementAndGet();
            throw new IllegalStateException("listener failure");
        }));
        unsubscribers.add(NotificationBus.subscribeEvents((t, d) -> {
            if (t.equals(type)) seen.add(d.get("runId").toString());
        }));

        NotificationBus.publishDetached(type, Map.of("runId", 7));
        NotificationBus.publishDetached(type, Map.of("runId", 8));

        Assertions.assertEquals(java.util.List.of("7", "8"), seen);
        Assertions.assertEquals(2, thrown.get(), "a listener that throws is kept");
    }

    @Test
    void anUnsubscribedEventListenerHearsNothingMore() {
        var type = "test.typed-" + System.nanoTime();
        var heard = new java.util.concurrent.atomic.AtomicInteger();
        var unsubscribe = NotificationBus.subscribeEvents((t, d) -> {
            if (t.equals(type)) heard.incrementAndGet();
        });

        NotificationBus.publishDetached(type, Map.of());
        unsubscribe.run();
        NotificationBus.publishDetached(type, Map.of());

        Assertions.assertEquals(1, heard.get());
    }

    @Test
    void anEventForTheListenersAloneReachesEachListenerBeforeItReturnsAndNoClient() {
        var type = "test.listeners-only-" + System.nanoTime();
        var heard = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var thrown = new java.util.concurrent.atomic.AtomicInteger();
        unsubscribers.add(NotificationBus.subscribeEvents((t, d) -> {
            if (!t.equals(type)) return;
            thrown.incrementAndGet();
            throw new IllegalStateException("listener failure");
        }));
        unsubscribers.add(NotificationBus.subscribeEvents((t, d) -> {
            if (t.equals(type)) heard.add(d.get("conversationId").toString());
        }));
        var sent = new java.util.concurrent.CopyOnWriteArrayList<String>();
        subscribe(type, sent::add);

        NotificationBus.publishToListeners(type, Map.of("conversationId", 41));
        NotificationBus.awaitDetachedForTest();

        Assertions.assertEquals(java.util.List.of("41"), heard);
        Assertions.assertEquals(1, thrown.get(), "a listener that throws reaches no caller");
        Assertions.assertEquals(java.util.List.of(), sent);
    }

    // --- the caller never waits on an SSE client ---

    @Test
    void aDetachedPublishReturnsWhileAClientIsBlockedAndTheClientStaysSubscribedOnceItFrees() throws Exception {
        var type = "test.detached-" + System.nanoTime();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var received = new java.util.concurrent.CopyOnWriteArrayList<String>();
        subscribe(type, msg -> {
            entered.countDown();
            try {
                release.await();
                received.add(msg);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });

        try {
            NotificationBus.publishDetached(type, Map.of("n", 1));
            // Released only once the call is back: a call that waited would reach its deadline and drop the client.
            // The budget is well above the bus's own: an earlier test's blocked client can hold the dispatcher first.
            assertTrue(entered.await(30, java.util.concurrent.TimeUnit.SECONDS),
                    "the client is written to after the call returns");
            assertEquals(java.util.List.of(), received, "the call returned while the client's write was still blocked");
        } finally {
            release.countDown();
        }
        NotificationBus.publishDetached(type, Map.of("n", 2));
        NotificationBus.awaitDetachedForTest();

        assertEquals(java.util.List.of(event(type, 1), event(type, 2)), payloads(received));
    }

    @Test
    void aStalledClientIsDroppedWithoutHoldingTheCallerAndLaterEventsStillReachTheOthers() {
        var type = "test.detached-stalled-" + System.nanoTime();
        var healthy = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var stalled = new java.util.concurrent.CopyOnWriteArrayList<String>();
        // The deadline interrupts the stalled one; the latch frees it if that interrupt ever stops arriving.
        var unstall = new java.util.concurrent.CountDownLatch(1);
        subscribe(type, healthy::add);
        subscribe(type, msg -> {
            stalled.add(msg);
            try {
                unstall.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });

        long callerMs;
        try {
            long start = System.nanoTime();
            NotificationBus.publishDetached(type, Map.of("n", 1));
            NotificationBus.publishDetached(type, Map.of("n", 2));
            callerMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            NotificationBus.awaitDetachedForTest();
        } finally {
            unstall.countDown();
        }

        assertTrue(callerMs < NotificationBus.LISTENER_TIMEOUT_MS / 2,
                "the caller waited " + callerMs + " ms on a stalled client");
        assertEquals(java.util.List.of(event(type, 1), event(type, 2)), payloads(healthy));
        // Still subscribed, it would have been handed the second event while it sat on the first.
        assertEquals(java.util.List.of(event(type, 1)), payloads(stalled),
                "the stalled client is dropped as a synchronous publish drops it");
    }

    @Test
    void detachedPublishesReachAClientInTheOrderTheyWereMade() {
        var type = "test.detached-order-" + System.nanoTime();
        var received = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var overtaken = new AtomicReference<RuntimeException>();
        subscribe(type, msg -> {
            // The first write is slow, so a later event dispatched beside it would overtake it.
            if (msg.contains("\"n\":1}")) {
                var window = Duration.ofMillis(200);
                try {
                    AwaitFixture.await().during(window).atMost(window.plusSeconds(5))
                            .failFast("an event reached the client while its first write was still going",
                                    () -> !received.isEmpty())
                            .until(() -> true);
                } catch (RuntimeException e) {
                    overtaken.set(e);
                }
            }
            received.add(msg.substring(msg.indexOf("\"n\":") + 4, msg.indexOf('}')));
        });

        for (int n = 1; n <= 5; n++) NotificationBus.publishDetached(type, Map.of("n", n));
        NotificationBus.awaitDetachedForTest();

        assertNull(overtaken.get());
        assertEquals(java.util.List.of("1", "2", "3", "4", "5"), received);
    }

    // --- subscribe / unsubscribe lifecycle ---

    @Test
    void subscribeIncreasesListenerCount() {
        int before = NotificationBus.listenerCount();
        var unsub = subscribe(msg -> {});
        assertEquals(before + 1, NotificationBus.listenerCount());
        unsub.run();
        assertEquals(before, NotificationBus.listenerCount());
    }

    @Test
    void unsubscribeRemovesListener() {
        int before = NotificationBus.listenerCount();
        var unsub = subscribe(msg -> {});
        unsub.run();
        // Remove from our cleanup list too since already unsubscribed
        unsubscribers.remove(unsub);
        assertEquals(before, NotificationBus.listenerCount());
    }

    // --- publish delivers to subscribers ---

    @Test
    void publishDeliversToSubscriber() {
        var received = new java.util.concurrent.CopyOnWriteArrayList<String>();
        subscribe("test.event", received::add);

        NotificationBus.publishDetached("test.event", Map.of("key", "value"));
        NotificationBus.awaitDetachedForTest();

        assertEquals(1, received.size());
        assertTrue(received.getFirst().contains("test.event"));
        assertTrue(received.getFirst().contains("value"));
    }

    @Test
    void publishDeliversToMultipleSubscribers() {
        var received1 = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var received2 = new java.util.concurrent.CopyOnWriteArrayList<String>();
        subscribe("multi.event", received1::add);
        subscribe("multi.event", received2::add);

        NotificationBus.publishDetached("multi.event", Map.of("msg", "hello"));
        NotificationBus.awaitDetachedForTest();

        assertEquals(1, received1.size());
        assertEquals(1, received2.size());
    }

    @Test
    void publishFormatsAsSsePayload() {
        var received = new java.util.concurrent.CopyOnWriteArrayList<String>();
        subscribe("sse.test", received::add);

        NotificationBus.publishDetached("sse.test", Map.of("data", "payload"));
        NotificationBus.awaitDetachedForTest();

        var payload = received.getFirst();
        assertTrue(payload.startsWith("data: "), "SSE payload should start with 'data: '");
        assertTrue(payload.endsWith("\n\n"), "SSE payload should end with double newline");
    }

    // --- failed listener is auto-removed ---

    @Test
    void failedListenerIsAutoRemoved() {
        int before = NotificationBus.listenerCount();
        // Subscribe a listener that always throws
        NotificationBus.subscribe(msg -> { throw new RuntimeException("boom"); });

        // Publish to trigger the failure
        NotificationBus.publishDetached("fail.event", Map.of("x", "y"));
        NotificationBus.awaitDetachedForTest();

        // The failed listener should have been removed
        assertEquals(before, NotificationBus.listenerCount());
    }

    // --- listenerCount ---

    @Test
    void listenerCountReturnsCorrectCount() {
        int before = NotificationBus.listenerCount();
        var unsub1 = subscribe(msg -> {});
        var unsub2 = subscribe(msg -> {});

        assertEquals(before + 2, NotificationBus.listenerCount());

        unsub1.run();
        assertEquals(before + 1, NotificationBus.listenerCount());

        unsub2.run();
        assertEquals(before, NotificationBus.listenerCount());
        // Remove from cleanup since already unsubscribed
        unsubscribers.remove(unsub1);
        unsubscribers.remove(unsub2);
    }

    @Test
    void publishWithNoSubscribersDoesNotThrow() {
        // Should complete without error even if no subscribers exist
        Assertions.assertDoesNotThrow(() -> NotificationBus.publishDetached("orphan.event", Map.of("lonely", "true")));
    }

    // --- per-listener timeout: slow listener is auto-removed, fast listener still receives ---

    @Test
    void slowListenerIsRemovedAndFastListenerStillReceives() throws Exception {
        int before = NotificationBus.listenerCount();

        var received = new java.util.concurrent.CopyOnWriteArrayList<String>();
        // Fast listener: records ONLY this test's own event. NotificationBus is a
        // process-global static and other threads in the JVM can publish other
        // events into this still-subscribed listener during the ~LISTENER_TIMEOUT_MS
        // window the slow listener holds the fan-out open — filtering by the unique
        // published type isolates the assertion from that cross-talk (a `received::add`
        // recorded the stray event, failing line 163 with "expected 1 but was 2" on the
        // busier CI box). Tracked via @AfterEach cleanup.
        subscribe(msg -> { if (msg.contains("timeout.test")) received.add(msg); });

        // Slow listener: blocks past the per-listener timeout. Tracked too — even though
        // the fan-out will remove it, the unsubscribe handle is a safe no-op if already gone.
        var slowEntered = new java.util.concurrent.CountDownLatch(1);
        subscribe("timeout.test", msg -> {
            slowEntered.countDown();
            try {
                slowRelease.await();
            } catch (InterruptedException _) {
                // Future.cancel(true) interrupts us — expected.
                Thread.currentThread().interrupt();
            }
        });

        assertEquals(before + 2, NotificationBus.listenerCount(),
                "Both listeners should be subscribed before publish");

        var fanOutStart = System.currentTimeMillis();
        NotificationBus.publishDetached("timeout.test", Map.of("k", "v"));
        NotificationBus.awaitDetachedForTest();
        var fanOutElapsed = System.currentTimeMillis() - fanOutStart;

        // Fast listener received the event.
        assertEquals(1, received.size(), "Fast listener should have received the event");
        assertTrue(received.getFirst().contains("timeout.test"));

        // Slow listener was entered (i.e., dispatch happened) and removed after timeout.
        assertTrue(slowEntered.await(1, java.util.concurrent.TimeUnit.SECONDS),
                "Slow listener should have been invoked");

        // Slow listener should now be gone; fast listener remains.
        assertEquals(before + 1, NotificationBus.listenerCount(),
                "Slow listener should have been removed after exceeding the timeout");

        // The fan-out was bounded by the timeout, not by the slow listener's sleep.
        assertTrue(fanOutElapsed < NotificationBus.LISTENER_TIMEOUT_MS + 1_000L,
                "the fan-out should not block past the per-listener timeout (elapsed=" + fanOutElapsed + "ms)");
    }

    @Test
    void aListenerStillRunningAtTheDeadlineIsInterruptedOnceTheFanOutGivesUpOnIt() throws Exception {
        var type = "test.abort-" + System.nanoTime();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var ended = new java.util.concurrent.CountDownLatch(1);
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        subscribe(type, msg -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException _) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
            } finally {
                ended.countDown();
            }
        });

        try {
            NotificationBus.publishDetached(type, Map.of("n", 1));
            NotificationBus.awaitDetachedForTest();
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "the listener never started");
            assertTrue(ended.await(5, java.util.concurrent.TimeUnit.SECONDS),
                    "the listener was still running 5 s after the fan-out gave up on it");
        } finally {
            release.countDown();
        }
        assertTrue(interrupted.get(), "the late listener ended because it was interrupted, not because it was released");
    }

    // --- concurrent fan-out: many slow listeners do NOT serialize it ---

    @Test
    void manySlowListenersDoNotSerializeTheFanOut() throws Exception {
        int before = NotificationBus.listenerCount();

        // One healthy listener that records ONLY this test's own event — must still be
        // delivered. Filtering by the unique published type isolates the assertion from
        // cross-talk: NotificationBus is a process-global static and other threads in
        // the JVM can publish other events into this still-subscribed listener during
        // the ~LISTENER_TIMEOUT_MS window the slow listeners hold the fan-out open (same
        // flake as slowListenerIsRemovedAndFastListenerStillReceives — "expected 1 but
        // was 2" on the busier CI box).
        var received = new java.util.concurrent.CopyOnWriteArrayList<String>();
        subscribe(msg -> { if (msg.contains("concurrent.test")) received.add(msg); });

        // Time one slow listener, then six, and compare the two. The contract is "bounded
        // to a single shared deadline no matter how many", which is a ratio: a per-future
        // budget on a fixed 2-thread pool blocks for ceil(N/2) x LISTENER_TIMEOUT_MS, so
        // six listeners cost ~3x one, while a shared deadline costs ~1x.
        //
        // This was an absolute bound — elapsed < 2 x LISTENER_TIMEOUT_MS — and it could not
        // tell a slow machine from a serializing publisher. A full-suite run measured
        // 8005 ms, sitting between the healthy ~3 s and the ~9 s failure it exists to catch,
        // and the number alone said nothing about which had happened. Load inflates both
        // measurements together, so their ratio survives it where a constant does not.
        long oneSlow = publishPastTheTimeout(1, "concurrent.baseline", null);

        int slowCount = 6;
        var allEntered = new java.util.concurrent.CountDownLatch(slowCount);
        long manySlow = publishPastTheTimeout(slowCount, "concurrent.test", allEntered);

        // Healthy listener was delivered to despite the crowd of slow ones.
        assertEquals(1, received.size(), "Healthy listener should have received the event");
        assertTrue(received.getFirst().contains("concurrent.test"));

        // Every slow listener was actually dispatched concurrently (not queued behind a
        // small worker count): all entered their bodies. This alone does not prove the
        // deadline is shared — a per-listener budget would let all six enter and still
        // block for the sum — which is why the comparison below stays.
        assertTrue(allEntered.await(NotificationBus.LISTENER_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS),
                "All slow listeners should have been dispatched concurrently");

        assertTrue(manySlow < oneSlow * 3 / 2,
                "the fan-out must not serialize behind slow listeners: %d listeners took %d ms against %d ms for one"
                        .formatted(slowCount, manySlow, oneSlow));

        // All slow listeners timed out and were removed; the healthy one remains.
        assertEquals(before + 1, NotificationBus.listenerCount(),
                "All slow listeners should have been removed after exceeding the timeout");
    }

    /**
     * Subscribe {@code count} listeners that each stall past the timeout, publish
     * {@code event}, and return how long its fan-out took. They all time out and
     * are removed, so the bus is left as it was found and the call can be repeated.
     *
     * @param entered counted down by each listener on entry, or {@code null} to skip
     */
    private long publishPastTheTimeout(int count, String event,
                                       java.util.concurrent.CountDownLatch entered) {
        for (int i = 0; i < count; i++) {
            subscribe(event, msg -> {
                if (entered != null) entered.countDown();
                try {
                    slowRelease.await();
                } catch (InterruptedException _) {
                    // Future.cancel(true) interrupts us — expected.
                    Thread.currentThread().interrupt();
                }
            });
        }
        var start = System.currentTimeMillis();
        NotificationBus.publishDetached(event, Map.of("k", "v"));
        NotificationBus.awaitDetachedForTest();
        return System.currentTimeMillis() - start;
    }

    private static com.google.gson.JsonElement event(String type, int n) {
        return com.google.gson.JsonParser.parseString("{\"type\":\"" + type + "\",\"data\":{\"n\":" + n + "}}");
    }

    /** Each SSE line's event, parsed: the order of its keys is not fixed. */
    private static java.util.List<com.google.gson.JsonElement> payloads(java.util.List<String> lines) {
        return lines.stream().map(line -> {
            assertTrue(line.startsWith("data: ") && line.endsWith("\n\n"), line);
            return com.google.gson.JsonParser.parseString(line.substring("data: ".length()).strip());
        }).toList();
    }
}
