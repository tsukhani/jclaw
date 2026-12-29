import channels.TelegramChannel;
import channels.TelegramStreamingSink;
import channels.TelegramStreamingSinkTestHooks;
import models.TelegramBinding;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.telegram.telegrambots.meta.api.objects.ApiResponse;
import org.telegram.telegrambots.meta.api.objects.ResponseParameters;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.Tx;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/**
 * Unit tests for {@link TelegramStreamingSink}'s logic: image stripping, state
 * transitions, cap detection, sealed-idempotence. What a sink sends on the way
 * goes to a {@link MockTelegramServer}; {@code MockTelegramSinkIntegrationTest}
 * holds the edit loop's own tests.
 */
class TelegramStreamingSinkTest extends UnitTest {

    private static MockTelegramServer telegram;

    @BeforeAll
    static void startTelegram() throws Exception {
        telegram = new MockTelegramServer();
        telegram.start();
        TelegramChannel.installForTest("tok", telegram.telegramUrl());
    }

    /** The token stays on the closed server: a flush still on its way must not find the real Telegram instead. */
    @AfterAll
    static void stopTelegram() {
        telegram.close();
    }

    // === stripImageRefs — the live-preview image filter ===

    @Test
    void stripImageRefsRemovesMarkdownImages() {
        // Note: surrounding whitespace is preserved (single-pass regex over
        // the image token). Matches OpenClaw's behavior — the live preview
        // gets the text minus the image markup; seal-time delivery via the
        // planner is where images actually appear as media messages.
        assertEquals("before  after",
                TelegramStreamingSink.stripImageRefs("before ![](x.png) after"));
        assertEquals("Here: ",
                TelegramStreamingSink.stripImageRefs("Here: ![alt text](path/to/img.jpg)"));
    }

    @Test
    void stripImageRefsRemovesMultipleImages() {
        var input = "One ![a](1.png) two ![b](2.png) three";
        assertEquals("One  two  three",
                TelegramStreamingSink.stripImageRefs(input));
    }

    /**
     * Three "no images present" inputs all pass through stripImageRefs
     * unchanged: a plain markdown link, the workspace-file
     * [label](&lt;path&gt;) convention, and a string with bold/italic/code
     * but no image markup.
     */
    @ParameterizedTest(name = "stripImageRefsLeaves[{0}]Alone")
    @CsvSource(delimiter = '|', value = {
            "RegularLink      | See [the docs](https://example.com/docs) for more.",
            "FileReference    | Check [report.pdf](<workspace/report.pdf>) for details.",
            "NoImagesContent  | Plain text with **bold** and _italic_ and a `code` block."
    })
    void stripImageRefsLeavesNonImageContentAlone(String label, String input) {
        assertEquals(input, TelegramStreamingSink.stripImageRefs(input));
    }

    @Test
    void stripImageRefsHandlesNullAndEmpty() {
        assertEquals("", TelegramStreamingSink.stripImageRefs(null));
        assertEquals("", TelegramStreamingSink.stripImageRefs(""));
    }

    // === update / state transitions ===

    @Test
    void updateWithNullOrEmptyIsNoOp() {
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.update(null);
        sink.update("");
        // No flush scheduled → no placeholder sent → messageId stays null
        assertNull(TelegramStreamingSinkTestHooks.messageId(sink));
        assertFalse(TelegramStreamingSinkTestHooks.streamCapReached(sink));
        assertFalse(TelegramStreamingSinkTestHooks.sealed(sink));
    }

    @Test
    void updateBeyond4096CharsTripsStreamCap() {
        // Accumulating past the Telegram message cap stops live streaming.
        // seal() will then fall back to the planner path regardless of how
        // the final formatted response looks. This is the JCLAW-94 AC: "If
        // the response exceeds 4096 characters, streaming stops at the cap".
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.update("x".repeat(4097));
        assertTrue(TelegramStreamingSinkTestHooks.streamCapReached(sink),
                "4097-char update must flip the cap flag");
    }

    @Test
    void updateExactlyAtCapDoesNotTripFlag() {
        // Boundary: 4096 chars is the hard cap; at-or-below is fine.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.update("x".repeat(4096));
        assertFalse(TelegramStreamingSinkTestHooks.streamCapReached(sink),
                "4096-char update must stay within the cap");
    }

    @Test
    void updateIgnoredAfterCapReached() {
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.update("x".repeat(4097));
        assertTrue(TelegramStreamingSinkTestHooks.streamCapReached(sink));

        // Further updates must not change state — no retry, no reset.
        sink.update("more");
        assertTrue(TelegramStreamingSinkTestHooks.streamCapReached(sink),
                "cap is sticky: further updates must not clear it");
    }

    // === seal lifecycle ===

    @Test
    void sealMarksSinkSealedEvenWhenNoFinalResponse() {
        // Defensive: a null/empty final text still has to terminate the
        // sink cleanly (otherwise a later update would still try to flush).
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.seal(null);
        assertTrue(TelegramStreamingSinkTestHooks.sealed(sink),
                "seal(null) still flips the sealed flag");
    }

    @Test
    void sealIsIdempotent() {
        // Two completion callbacks firing shouldn't double-send the error
        // message. The CAS-gated sealed flag guarantees at-most-once seal.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.seal(null);
        // Second seal is a no-op — no exception, flag stays set.
        sink.seal("something else");
        assertTrue(TelegramStreamingSinkTestHooks.sealed(sink));
    }

    @Test
    void sealAfterCapGoesThroughPlannerPath() {
        // Preparation: trip the cap first. This sink never sent a
        // placeholder (messageId stayed null), so the planner path won't
        // try to delete anything — it'll just send the final response as
        // a fresh message via the per-binding TelegramChannel's sendTurn.
        //
        // We can't assert the Telegram API was called here without a mock,
        // so this test documents the precondition: the sink reaches
        // seal() in its "cap tripped, never flushed" state with messageId
        // still null.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.update("y".repeat(5000));
        assertTrue(TelegramStreamingSinkTestHooks.streamCapReached(sink));
        assertNull(TelegramStreamingSinkTestHooks.messageId(sink),
                "overflow before any flush must leave messageId null — "
                        + "seal will deliver via the planner, no placeholder to delete");
    }

    // === errorFallback lifecycle ===

    @Test
    void errorFallbackIsIdempotent() {
        // Two error callbacks shouldn't double-delete a placeholder or
        // double-send the user-facing error. Same CAS guarantee as seal.
        var sink = new TelegramStreamingSink("tok", "erring-chat", null);
        sink.errorFallback(new RuntimeException("first"));
        assertTrue(TelegramStreamingSinkTestHooks.sealed(sink));
        sink.errorFallback(new RuntimeException("second"));
        assertTrue(TelegramStreamingSinkTestHooks.sealed(sink));
        // No placeholder was ever sent, so there is none to delete.
        assertEquals(List.of("sendmessage"), telegram.requests().stream()
                .filter(r -> r.body().contains("erring-chat")).map(r -> r.method().toLowerCase()).toList(),
                "the error goes out once, and nothing else does");
    }

    @Test
    void sealAndErrorFallbackAreMutuallyExclusive() {
        // If seal wins the CAS, a subsequent error callback is a no-op
        // (and vice versa). Prevents duplicate error messages to the user
        // when the LLM layer fires both onComplete and onError (which
        // shouldn't happen but has in past edge cases).
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.seal(null);
        sink.errorFallback(new RuntimeException("late"));
        assertTrue(TelegramStreamingSinkTestHooks.sealed(sink),
                "sealed state holds against a trailing error callback");
    }

    // === JCLAW-95: flushInFlight re-entrance ===
    //
    // The reflection-based test that lived here was superseded by
    // MockTelegramSinkIntegrationTest.editInPlaceReentranceGuardPreventsSecondSendMessage
    // (JCLAW-96). The old test asserted state-unchanged after a planted-guard
    // flush, which passed whether or not the guard actually short-circuited —
    // an exception from the HTTP execute path would have left state
    // unchanged too. The wire-level version counts outbound requests on a
    // mock server, which is necessary-and-sufficient: if the guard were
    // removed, both concurrent flushes would land as real HTTP calls and
    // the assertion would fail.

    @Test
    void awaitInFlightFlushWakesImmediatelyOnFutureCompletion() throws Exception {
        // JCLAW-100: the old awaitInFlightFlush polled flushInFlight in a
        // 20 ms sleep loop. Replaced with a CompletableFuture the flush
        // completes on exit, so seal() wakes the instant the flush returns.
        // Simulate an in-flight flush, kick off an awaiter on another VT,
        // complete the future, and assert the awaiter returned in well under
        // the 2 s cap (not a multiple of the old 20 ms tick).
        var sink = new TelegramStreamingSink("tok", "chat", null);

        var flushInFlight = TelegramStreamingSink.class.getDeclaredField("flushInFlight");
        flushInFlight.setAccessible(true);
        var future = new CompletableFuture<Void>();
        flushInFlight.set(sink, future);

        var awaitMethod = TelegramStreamingSink.class.getDeclaredMethod("awaitInFlightFlush");
        awaitMethod.setAccessible(true);

        long startNs = System.nanoTime();
        var awaitThread = Thread.ofVirtual().start(() -> {
            try { awaitMethod.invoke(sink); }
            catch (Exception e) { throw new RuntimeException(e); }
        });

        // Complete the future only once the awaiter is parked in its timed get().
        AwaitFixture.await().pollInterval(Duration.ofMillis(1)).untilAsserted(() ->
                assertEquals(Thread.State.TIMED_WAITING, awaitThread.getState(), "the awaiter never parked"));
        future.complete(null);
        awaitThread.join(500);

        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        assertFalse(awaitThread.isAlive(), "awaitInFlightFlush should return after future completes");
        assertTrue(elapsedMs < 250,
                "awaitInFlightFlush should wake promptly on future completion (took " + elapsedMs + " ms)");
    }

    // === JCLAW-106: delivery-failure notifier rate limiter ===

    @Test
    void tryFireNotifierReturnsFalseForNullConversationId() {
        // Test sinks constructed without a conversation (the two
        // non-full constructors) pass null. We have no key to rate-limit
        // against, so the notifier must decline to fire rather than
        // accidentally sending a "your delivery failed" message from a
        // sink that has no user context.
        TelegramStreamingSinkTestHooks.clearNotifierRateLimiter();
        assertFalse(TelegramStreamingSink.tryFireNotifier(null),
                "null conversationId must decline to fire");
    }

    @Test
    void tryFireNotifierFiresOnceThenRateLimits() {
        TelegramStreamingSinkTestHooks.clearNotifierRateLimiter();
        // First call within the window: fires.
        assertTrue(TelegramStreamingSink.tryFireNotifier(12345L),
                "first call for a fresh conversation must fire");
        // Second call within the 60s window: suppressed.
        assertFalse(TelegramStreamingSink.tryFireNotifier(12345L),
                "second call within the 60s window must suppress");
    }

    @Test
    void tryFireNotifierIsolatedPerConversation() {
        // One conversation's rate limit shouldn't block another's. This
        // matters during a Telegram outage: every affected chat should
        // still get its first notification, even if they fail
        // simultaneously.
        TelegramStreamingSinkTestHooks.clearNotifierRateLimiter();
        assertTrue(TelegramStreamingSink.tryFireNotifier(111L));
        assertTrue(TelegramStreamingSink.tryFireNotifier(222L));
        assertTrue(TelegramStreamingSink.tryFireNotifier(333L));
    }

    @Test
    void tryFireNotifierReFiresAfterRateWindow() throws Exception {
        // Simulate time passing: we can't actually wait 61s in a unit
        // test, so we backdate the last-fired timestamp via reflection.
        // A genuine concern this guards against: a bug that sets the
        // timestamp but never lets it age out would manifest as a
        // conversation that can only ever fire once per JVM lifetime.
        TelegramStreamingSinkTestHooks.clearNotifierRateLimiter();
        assertTrue(TelegramStreamingSink.tryFireNotifier(999L));

        var mapField = TelegramStreamingSink.class
                .getDeclaredField("LAST_NOTIFIER_FIRE_MS");
        mapField.setAccessible(true);
        @SuppressWarnings("unchecked")
        var map = (ConcurrentHashMap<Long, Long>)
                mapField.get(null);
        // Backdate to 61s ago so the window has elapsed.
        map.put(999L, System.currentTimeMillis() - 61_000);

        assertTrue(TelegramStreamingSink.tryFireNotifier(999L),
                "should fire again once the rate window has elapsed");
    }

    @Test
    void tryFireNotifierExplicitCooldownIsHonored() {
        // The explicit-cooldown overload rate-limits against the passed window,
        // not the config default — so a per-binding cooldown is respected.
        TelegramStreamingSinkTestHooks.clearNotifierRateLimiter();
        assertTrue(TelegramStreamingSink.tryFireNotifier(424242L, 60_000L),
                "first call must fire");
        assertFalse(TelegramStreamingSink.tryFireNotifier(424242L, 60_000L),
                "second call within the explicit window must suppress");
    }

    // === JCLAW-378: per-binding notifier policy + cooldown overrides ===

    @Test
    void effectiveNotifierSilent_bindingOverrideWins() {
        // Global default = reply (not silent); a binding override of silent wins.
        ConfigService.delete("telegram.notifier.policy");
        String token = "jclaw378-silent-" + System.nanoTime();
        try {
            seedBindingNotifierOverride(token, "silent", null);
            assertTrue(TelegramStreamingSink.effectiveNotifierSilent(token),
                    "binding errorReplyPolicy=silent must win over config default reply");
        } finally {
            deleteBinding(token);
        }
    }

    @Test
    void effectiveNotifierSilent_overrideForcesReplyOverSilentConfig() {
        // Config says silent, but a binding override of reply forces the reply on.
        ConfigService.set("telegram.notifier.policy", "silent");
        String token = "jclaw378-reply-" + System.nanoTime();
        try {
            seedBindingNotifierOverride(token, "reply", null);
            assertFalse(TelegramStreamingSink.effectiveNotifierSilent(token),
                    "binding errorReplyPolicy=reply must override a silent config default");
        } finally {
            deleteBinding(token);
            ConfigService.delete("telegram.notifier.policy");
        }
    }

    @Test
    void effectiveNotifierSilent_nullOverrideFallsBackToConfig() {
        ConfigService.set("telegram.notifier.policy", "silent");
        String token = "jclaw378-silent-fallback-" + System.nanoTime();
        try {
            seedBindingNotifierOverride(token, null, null);
            assertTrue(TelegramStreamingSink.effectiveNotifierSilent(token),
                    "null override falls back to silent config default");
        } finally {
            deleteBinding(token);
            ConfigService.delete("telegram.notifier.policy");
        }
    }

    @Test
    void effectiveNotifierCooldownMs_bindingOverrideWins() {
        ConfigService.set("telegram.notifier.cooldownMs", "60000");
        String token = "jclaw378-cooldown-" + System.nanoTime();
        try {
            seedBindingNotifierOverride(token, null, 12_345L);
            assertEquals(12_345L, TelegramStreamingSink.effectiveNotifierCooldownMs(token),
                    "binding cooldown override must win over config default");
        } finally {
            deleteBinding(token);
            ConfigService.delete("telegram.notifier.cooldownMs");
        }
    }

    @Test
    void effectiveNotifierCooldownMs_nullOverrideFallsBackToConfig() {
        ConfigService.set("telegram.notifier.cooldownMs", "77777");
        String token = "jclaw378-cooldown-fallback-" + System.nanoTime();
        try {
            seedBindingNotifierOverride(token, null, null);
            assertEquals(77_777L, TelegramStreamingSink.effectiveNotifierCooldownMs(token),
                    "null cooldown override falls back to config default");
        } finally {
            deleteBinding(token);
            ConfigService.delete("telegram.notifier.cooldownMs");
        }
    }

    @Test
    void effectiveNotifierCooldownMs_noBindingFallsBackToConfigDefault() {
        // No config value and no binding → the hardcoded 60s default.
        ConfigService.delete("telegram.notifier.cooldownMs");
        assertEquals(60_000L, TelegramStreamingSink.effectiveNotifierCooldownMs(
                "jclaw378-cooldown-none-" + System.nanoTime()));
    }

    @Test
    void effectiveNotifierCooldownMs_reportsARejectedConfigValueRatherThanSwallowingIt() {
        // JCLAW-1136: a typo or a non-positive cooldown fell back to the 60s default with nothing
        // said. The report gate is spent only if the reader went through it.
        var key = "telegram.notifier.cooldownMs";
        try {
            for (var rejected : new String[] {"30s-jclaw1136", "-5"}) {
                ConfigService.set(key, rejected);
                assertEquals(60_000L, TelegramStreamingSink.effectiveNotifierCooldownMs(
                        "jclaw1136-cooldown-none-" + System.nanoTime()));
                assertNull(ConfigService.parseFailureReport(key, rejected,
                        "a positive whole number", "60000"), "must report " + rejected);
            }
        } finally {
            ConfigService.delete(key);
        }
    }

    private static void seedBindingNotifierOverride(String token, String errPolicy, Long cooldownMs) {
        Tx.run(() -> {
            var agent = AgentService.create(
                    "jclaw378-sink-agent-" + System.nanoTime(), "openrouter", "gpt-4.1");
            var b = new TelegramBinding();
            b.agent = agent;
            b.botToken = token;
            b.telegramUserId = "9";
            b.errorReplyPolicy = errPolicy;
            b.notifierCooldownMs = cooldownMs;
            b.save();
        });
    }

    private static void deleteBinding(String token) {
        Tx.run(() -> {
            var b = TelegramBinding.findByBotToken(token);
            if (b != null) b.delete();
        });
    }

    // === JCLAW-100: adaptive throttle ratchet ===

    @Test
    void throttleStartsAtMinimum() {
        var sink = new TelegramStreamingSink("tok", "chat", null);
        assertEquals(250L, TelegramStreamingSinkTestHooks.currentThrottleMs(sink),
                "fresh sink should start at the 250 ms minimum");
    }

    @Test
    void throttleRatchetsUpOn429RetryAfter() {
        var sink = new TelegramStreamingSink("tok", "chat", null);
        // 250 → 500 → 750 → 1000 → 1000 (capped).
        long[] expected = { 500, 750, 1000, 1000 };
        IntStream.range(0, 4).forEach(i -> {
            sink.recordFlushFailure(buildTelegram429(1));
            assertEquals(expected[i], TelegramStreamingSinkTestHooks.currentThrottleMs(sink),
                    "step " + (i + 1) + " after 429");
        });
    }

    @Test
    void throttleStaysUnchangedOnNon429Failure() {
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.recordFlushFailure(new RuntimeException("connection reset"));
        assertEquals(250L, TelegramStreamingSinkTestHooks.currentThrottleMs(sink),
                "non-rate-limit failure must not touch the cadence");
    }

    @Test
    void throttleStaysUnchangedOn429WithoutRetryAfter() {
        // A TelegramApiRequestException without parameters (or with a
        // zero/missing retry_after) is not a trustworthy rate-limit signal —
        // treat it as a generic failure and leave the cadence alone.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        var ex = new TelegramApiRequestException(
                "rate-ish but no params");
        sink.recordFlushFailure(ex);
        assertEquals(250L, TelegramStreamingSinkTestHooks.currentThrottleMs(sink));
    }

    /**
     * Build a {@code TelegramApiRequestException} with a populated
     * {@code ResponseParameters} carrying the supplied retry-after — the
     * shape the SDK produces when Telegram's Bot API returns a 429 with a
     * {@code retry_after} field in its JSON body.
     */
    private static TelegramApiRequestException
            buildTelegram429(int retryAfterSec) {
        var params = new ResponseParameters();
        params.setRetryAfter(retryAfterSec);
        var apiResponse = new ApiResponse<Object>(
                false, 429, "Too Many Requests", params, null);
        return new TelegramApiRequestException(
                "Too Many Requests", apiResponse);
    }

    @Test
    void awaitInFlightFlushReturnsImmediatelyWhenIdle() throws Exception {
        // When no flush is in progress (flushInFlight == null), seal() must
        // fall through without any wait at all.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        // Field is null by default; no setup needed.

        var awaitMethod = TelegramStreamingSink.class.getDeclaredMethod("awaitInFlightFlush");
        awaitMethod.setAccessible(true);

        long startNs = System.nanoTime();
        awaitMethod.invoke(sink);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        assertTrue(elapsedMs < 50,
                "awaitInFlightFlush on idle sink should be near-instant (took " + elapsedMs + " ms)");
    }

    // === JCLAW-98: typing heartbeat lifecycle ===

    @Test
    void typingHeartbeatStartsAndIsCancelledBySeal() {
        // startTypingHeartbeat must schedule the indicator; seal() must
        // cancel it so no further sendChatAction calls fire after the
        // response is delivered.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.startTypingHeartbeat();
        assertTrue(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink),
                "startTypingHeartbeat must schedule the heartbeat");

        sink.seal("");
        assertFalse(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink),
                "seal must cancel the typing heartbeat");
    }

    @Test
    void typingHeartbeatCancelledByCancel() {
        // /stop fires ConversationQueue.cancellationFlag, the streaming thread
        // early-returns out of runStreaming, and runStreaming routes through
        // sink.cancel() (wired as onCancel). cancel() must stop the heartbeat
        // so the Telegram client doesn't keep showing "typing..." forever.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.startTypingHeartbeat();
        assertTrue(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink));

        sink.cancel();
        assertFalse(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink),
                "cancel must stop the typing heartbeat");
        assertTrue(TelegramStreamingSinkTestHooks.sealed(sink),
                "cancel must mark the sink sealed so late update() calls no-op");
    }

    @Test
    void cancelIsIdempotent() {
        // Multiple checkCancelled checkpoints fire onCancel each time; cancel()
        // must therefore tolerate repeated invocation without exploding or
        // re-arming any state.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.startTypingHeartbeat();

        sink.cancel();
        sink.cancel(); // second call must be a no-op, not throw
        assertFalse(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink));
    }

    @Test
    void cancelAfterSealIsNoOp() {
        // A sink that finished naturally (seal) and then gets a late
        // cancel signal must not be re-sealed or otherwise disturbed.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.startTypingHeartbeat();
        sink.seal("");
        assertTrue(TelegramStreamingSinkTestHooks.sealed(sink));

        sink.cancel(); // must be a no-op since sealed.compareAndSet returns false
        assertTrue(TelegramStreamingSinkTestHooks.sealed(sink));
        assertFalse(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink));
    }

    @Test
    void typingHeartbeatCancelledByErrorFallback() {
        // Error path must also cancel — the error message send will
        // replace the typing indicator, so leaving the heartbeat running
        // would produce stale "typing" pulses after the user already sees
        // the error reply.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.startTypingHeartbeat();
        assertTrue(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink));

        sink.errorFallback(new RuntimeException("boom"));
        assertFalse(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink),
                "errorFallback must cancel the typing heartbeat");
    }

    // === JCLAW-342: typing heartbeat robustness (TTL + 401 circuit-breaker) ===

    @Test
    void typingHeartbeatSelfStopsAtTtl() {
        // With a zero TTL the heartbeat must self-cancel on its first tick even
        // though seal()/cancel() never fire — the safety net for a turn that
        // hangs without ever sealing.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        TelegramStreamingSinkTestHooks.setTypingHeartbeatMaxMs(sink, 0);
        sink.startTypingHeartbeat();

        AwaitFixture.await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                assertFalse(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink),
                        "heartbeat must self-stop once the TTL elapses, even without seal()"));
    }

    @Test
    void typingHeartbeatStopsAfterConsecutive401s() {
        // A revoked/invalid token 401s on every sendChatAction; after
        // TYPING_AUTH_FAILURE_LIMIT consecutive 401s the heartbeat must stop for
        // the turn instead of spamming every ~4s. chatId=null makes the real
        // heartbeat tick a SKIPPED no-op, so the counter seam is deterministic.
        var sink = new TelegramStreamingSink("tok", null, null);
        sink.startTypingHeartbeat();
        assertTrue(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink));

        IntStream.range(0, TelegramStreamingSink.TYPING_AUTH_FAILURE_LIMIT)
                .forEach(_ -> sink.recordTypingOutcome(TelegramChannel.TypingActionOutcome.UNAUTHORIZED));
        assertFalse(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink),
                "consecutive 401s must stop the heartbeat for the turn");
    }

    @Test
    void successfulTypingSendResets401Counter() {
        // A SENT outcome between 401s resets the consecutive counter, so
        // isolated/transient 401s never trip the breaker. chatId=null keeps the
        // real tick a SKIPPED no-op (deterministic).
        var sink = new TelegramStreamingSink("tok", null, null);
        sink.startTypingHeartbeat();

        int belowLimit = TelegramStreamingSink.TYPING_AUTH_FAILURE_LIMIT - 1;
        IntStream.range(0, belowLimit)
                .forEach(_ -> sink.recordTypingOutcome(TelegramChannel.TypingActionOutcome.UNAUTHORIZED));
        sink.recordTypingOutcome(TelegramChannel.TypingActionOutcome.SENT); // resets the run
        IntStream.range(0, belowLimit)
                .forEach(_ -> sink.recordTypingOutcome(TelegramChannel.TypingActionOutcome.UNAUTHORIZED));
        assertTrue(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink),
                "a SENT reset between 401 bursts must keep the breaker below its limit");
    }

    @Test
    void typingHeartbeatCancelledByFirstUpdate() {
        // The first visible-content update means the placeholder is about
        // to land and replace the indicator. Stop the heartbeat so we
        // don't waste API calls during the subsequent edit-loop.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.startTypingHeartbeat();
        assertTrue(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink));

        sink.update("first tokens");
        assertFalse(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink),
                "update must cancel the typing heartbeat on first call");
    }

    @Test
    void typingHeartbeatDoubleStartIsNoOp() {
        // Idempotence: calling startTypingHeartbeat twice must not
        // orphan the first scheduled future or produce two competing
        // heartbeats.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.startTypingHeartbeat();
        var firstActive = TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink);
        sink.startTypingHeartbeat();  // no-op
        assertTrue(firstActive && TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink),
                "second startTypingHeartbeat must be a no-op with the first still running");

        sink.seal("");
    }

    @Test
    void typingHeartbeatNotStartedAfterSeal() {
        // If something triggers startTypingHeartbeat after seal has
        // completed, it must be a no-op — the conversation is already
        // over, no need to show "typing".
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.seal("");
        sink.startTypingHeartbeat();
        assertFalse(TelegramStreamingSinkTestHooks.typingHeartbeatActive(sink),
                "startTypingHeartbeat must no-op when sink is already sealed");
    }

    // === JCLAW-325: residual coverage ===

    @Test
    void recordFlushFailureIsSilentOnMessageNotModified() {
        // Line 720: the benign "message is not modified" branch — return
        // without warning, leave throttle untouched.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        var ex = new TelegramApiRequestException(
                "[400] Bad Request: message is not modified");
        sink.recordFlushFailure(ex);
        assertEquals(250L, TelegramStreamingSinkTestHooks.currentThrottleMs(sink),
                "the no-modify branch must NOT touch the cadence");
    }

    @Test
    void shutdownAndReinitializeAllowsContinuedUse() {
        // Lines 134-135 / 145-146: ShutdownJob path. After shutdown(),
        // the next scheduler() call must transparently recreate the executor
        // so the rest of the JVM lifetime (or the rest of the test suite)
        // can still flush. Drive it indirectly through update() which routes
        // into scheduleFlushLocked → scheduler().
        TelegramStreamingSink.shutdown();
        var sink = new TelegramStreamingSink("tok", "chat", null);
        // update with a non-empty chunk goes through scheduleFlushLocked
        // which calls scheduler(). If the re-init were broken, this would
        // NPE or refuse to schedule.
        Assertions.assertDoesNotThrow(() -> sink.update("hello after shutdown"));
        // And a follow-up shutdown must remain idempotent / safe.
        Assertions.assertDoesNotThrow(TelegramStreamingSink::shutdown);
    }

    @Test
    void sealNullFinalResponseTreatedAsEmptyString() {
        // Line 384: seal(null) normalizes to "". With messageId=null and no
        // streamCap, the planner branch fires; we just confirm sealed=true
        // and no exception.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        Assertions.assertDoesNotThrow(() -> sink.seal(null));
        assertTrue(TelegramStreamingSinkTestHooks.sealed(sink));
    }

    @Test
    void containsMediaOrFileRefsDetectsImageMarkdownAndWorkspaceFiles() throws Exception {
        // Indirectly exercise containsMediaOrFileRefs via seal(). For the
        // image-md path we'd hit the planner; for plain text without media
        // we'd hit the happy-path editMessage. We assert the sealed flag
        // and the absence of exceptions on each, and that the cap-tripped
        // sink takes the planner branch (already covered) vs a non-media
        // sink that never sent a placeholder — also planner branch.
        //
        // The classifier lives behind a private static method; exercise it
        // via reflection to make sure both content shapes match.
        var m = TelegramStreamingSink.class.getDeclaredMethod(
                "containsMediaOrFileRefs", String.class);
        m.setAccessible(true);
        assertEquals(Boolean.TRUE, m.invoke(null, "before ![alt](u.png) after"));
        assertEquals(Boolean.TRUE, m.invoke(null, "see [pdf](<workspace/r.pdf>)"));
        assertEquals(Boolean.FALSE, m.invoke(null, "plain prose only"));
        assertEquals(Boolean.FALSE, m.invoke(null, (Object) null));
    }

    @Test
    void awaitInFlightFlushBoundedByCapWhenFutureNeverCompletes() throws Exception {
        // Line 743-746: the TimeoutException defensive cap. Plant a future
        // that never completes and assert seal's caller wakes within (just
        // over) 2 s rather than hanging.
        var sink = new TelegramStreamingSink("tok", "chat", null);

        var flushInFlight = TelegramStreamingSink.class.getDeclaredField("flushInFlight");
        flushInFlight.setAccessible(true);
        flushInFlight.set(sink, new CompletableFuture<Void>());

        var awaitMethod = TelegramStreamingSink.class.getDeclaredMethod("awaitInFlightFlush");
        awaitMethod.setAccessible(true);

        long startNs = System.nanoTime();
        awaitMethod.invoke(sink);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        // SEAL_INFLIGHT_WAIT_MS = 2000 — give a bit of slack for CI jitter.
        assertTrue(elapsedMs >= 1900,
                "awaitInFlightFlush must wait close to the 2 s cap (took " + elapsedMs + " ms)");
        assertTrue(elapsedMs < 3500,
                "awaitInFlightFlush must NOT exceed the cap meaningfully (took " + elapsedMs + " ms)");
    }

    // === Per-chat throttle isolation (AC) ===

    @Test
    void perChatThrottleStateIsolated() {
        // AC: two chats with independent ratchets do not cross-contaminate.
        // Each sink owns its own currentThrottleMs.
        var sinkA = new TelegramStreamingSink("tok", "chat-A", null);
        var sinkB = new TelegramStreamingSink("tok", "chat-B", null);

        var ex = new TelegramApiRequestException(
                "Too Many Requests");
        // Build a 429 with retry_after=1 for sinkA only.
        var params = new ResponseParameters();
        params.setRetryAfter(1);
        var apiResponse = new ApiResponse<Object>(
                false, 429, "Too Many Requests", params, null);
        var tare = new TelegramApiRequestException(
                "Too Many Requests", apiResponse);

        sinkA.recordFlushFailure(tare);
        assertEquals(500L, TelegramStreamingSinkTestHooks.currentThrottleMs(sinkA),
                "sinkA ratchets to 500 after one 429");
        assertEquals(250L, TelegramStreamingSinkTestHooks.currentThrottleMs(sinkB),
                "sinkB stays at the floor — sinks don't share ratchet state");
        // Silence unused-var (the basic exception is just there to document
        // shape parity with the throttle test that lives above).
        assertNotNull(ex);
    }

    // === Sealed-sink rejection (AC) ===

    @Test
    void postSealUpdatesAreDroppedSilently() {
        // AC: post-seal updates dropped silently. After seal flips the flag,
        // update() returns at the sealed-check without touching
        // pending, scheduling, or messageId. No exception, no state change.
        var sink = new TelegramStreamingSink("tok", "chat", null);
        sink.seal("");
        assertTrue(TelegramStreamingSinkTestHooks.sealed(sink));
        sink.update("late tokens");
        assertNull(TelegramStreamingSinkTestHooks.messageId(sink),
                "post-seal update must NOT trigger a placeholder send");
        assertFalse(TelegramStreamingSinkTestHooks.streamCapReached(sink),
                "post-seal update must NOT mutate streamCapReached");
    }

    // === JCLAW-369: reply target + topic thread carried through the sink ===

    @Test
    void legacyConstructorsDefaultReplyTargetAndThreadToNull() {
        // AC4: existing call sites (the three pre-369 constructors) leave both
        // new fields null → today's behavior (no reply, no topic).
        var threeArg = new TelegramStreamingSink("tok", "chat", null);
        assertNull(TelegramStreamingSinkTestHooks.replyToMessageId(threeArg),
                "3-arg constructor must default replyToMessageId to null");
        assertNull(TelegramStreamingSinkTestHooks.messageThreadId(threeArg),
                "3-arg constructor must default messageThreadId to null");

        var fourArg = new TelegramStreamingSink("tok", "chat", null, 1L);
        assertNull(TelegramStreamingSinkTestHooks.replyToMessageId(fourArg));
        assertNull(TelegramStreamingSinkTestHooks.messageThreadId(fourArg));

        var fiveArg = new TelegramStreamingSink("tok", "chat", null, 1L, "supergroup");
        assertNull(TelegramStreamingSinkTestHooks.replyToMessageId(fiveArg));
        assertNull(TelegramStreamingSinkTestHooks.messageThreadId(fiveArg));
    }

    @Test
    void fullConstructorRoundTripsReplyTargetAndThread() {
        // The JCLAW-369 constructor stores the inbound reply target + topic so
        // the placeholder send, planner send, and typing heartbeat can carry
        // them. The parent wires these in after merge.
        var sink = new TelegramStreamingSink("tok", "chat", null, 99L, "supergroup", 1234, 56);
        assertEquals(1234, TelegramStreamingSinkTestHooks.replyToMessageId(sink).intValue(),
                "constructor must round-trip replyToMessageId");
        assertEquals(56, TelegramStreamingSinkTestHooks.messageThreadId(sink).intValue(),
                "constructor must round-trip messageThreadId");
    }

    // === D2: link-preview suppression on streaming placeholder + edits ===
    //
    // Both sendPlaceholder() and editMessage() build their Telegram requests
    // through streamingLinkPreviewOptions(), which gates on the public
    // TelegramChannel.suppressLinkPreview() accessor (config key
    // telegram.linkPreview). The streaming sink's network seams aren't mocked
    // in these unit tests, so we assert directly on the options-builder helper
    // — the same object the builders attach via .linkPreviewOptions(...).
    // Toggling is via ConfigService, mirroring the notifier-policy
    // tests above.

    @Test
    void streamingLinkPreviewOptionsDisabledWhenSuppressionOn() {
        var prior = ConfigService.get("telegram.linkPreview");
        ConfigService.set("telegram.linkPreview", "off");
        try {
            var opts = TelegramStreamingSink.streamingLinkPreviewOptions();
            assertNotNull(opts,
                    "telegram.linkPreview=off must yield non-null LinkPreviewOptions "
                            + "for the placeholder send + every streaming edit");
            assertEquals(Boolean.TRUE, opts.getIsDisabled(),
                    "the streaming options must carry is_disabled=true so live "
                            + "drafts render no URL preview card");
        } finally {
            restoreLinkPreview(prior);
        }
    }

    @Test
    void streamingLinkPreviewOptionsNullWhenSuppressionOff() {
        var prior = ConfigService.get("telegram.linkPreview");
        // "on" is the explicit preview-on value; also covers the default branch.
        ConfigService.set("telegram.linkPreview", "on");
        try {
            assertNull(TelegramStreamingSink.streamingLinkPreviewOptions(),
                    "telegram.linkPreview=on must leave Telegram's default "
                            + "preview-on behavior (null options) on streaming sends");
        } finally {
            restoreLinkPreview(prior);
        }
    }

    private static void restoreLinkPreview(String prior) {
        if (prior == null) {
            ConfigService.delete("telegram.linkPreview");
        } else {
            ConfigService.set("telegram.linkPreview", prior);
        }
    }
    /**
     * JCLAW-1162: {@code scheduler()} re-creates the executor after {@link
     * TelegramStreamingSink#shutdown()} clears it, via a compare-and-set. The losing
     * branch used to re-read the reference without retrying, so a shutdown landing
     * between the read and the CAS handed the caller a null — which its three call
     * sites dereference immediately, two while holding the sink's state lock.
     */
    @Test
    void schedulerSurvivesAConcurrentShutdown() throws Exception {
        int threads = 8;
        var start = new CountDownLatch(1);
        var nulls = new AtomicInteger();
        var pool = Executors.newFixedThreadPool(threads);
        try {
            var done = new ArrayList<Future<?>>();
            IntStream.range(0, threads).forEach(t -> {
                boolean shutdowner = t % 2 == 0;
                done.add(pool.submit(() -> {
                    start.await();
                    IntStream.range(0, 2_000).forEach(_ -> {
                        if (shutdowner) {
                            TelegramStreamingSink.shutdown();
                        } else if (TelegramStreamingSinkTestHooks.scheduler() == null) {
                            nulls.incrementAndGet();
                        }
                    });
                    return null;
                }));
            });
            start.countDown();
            for (var f : done) f.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            TelegramStreamingSink.shutdown();
        }
        assertEquals(0, nulls.get(),
                "scheduler() must never hand a caller null; a lost compare-and-set has to retry");
    }

}
