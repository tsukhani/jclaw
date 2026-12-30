import channels.ChannelTransport;
import channels.TelegramChannel;
import channels.TelegramOffsetStore;
import channels.TelegramPollingRunner;
import channels.TelegramPollingRunnerTestHooks;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.TelegramBinding;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.telegram.telegrambots.longpolling.TelegramBotsLongPollingApplication;
import org.telegram.telegrambots.meta.TelegramUrl;
import play.Play;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.EventLogger;
import services.OperatorAlerts;
import services.TimezoneResolver;
import services.Tx;
import utils.AppClock;
import utils.CredentialCipher;

import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * JF-1547: a Telegram bot whose registration fails is tried again by itself, with no save and no restart. Every binding
 * is registered through the runner's own {@code reconcile}, as a boot and a save do it; only Telegram is stood in for.
 */
class TelegramRegistrationRetryTest extends FunctionalTest {

    private static final String FIRST_WAIT = "channels.reconnect.firstWaitMs";
    private static final String RESET = "connection reset by peer";

    @TempDir
    Path offsets;

    private final Map<String, AtomicInteger> tries = new ConcurrentHashMap<>();
    /** The executor of each session {@link #installSdk}'s app opened, which stops polling once it is shut down. */
    private final List<ScheduledExecutorService> sdkExecutors = new CopyOnWriteArrayList<>();
    private final HeldBotRetries retries = new HeldBotRetries();
    private InMemoryPollingApp telegram;
    private Object savedFirstWait;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        TelegramPollingRunnerTestHooks.clear();
        telegram = new InMemoryPollingApp();
        TelegramPollingRunnerTestHooks.setApp(telegram);
        System.setProperty(TelegramOffsetStore.OFFSET_PATH_PROPERTY, offsets.toString());
        savedFirstWait = Play.configuration.get(FIRST_WAIT);
        firstWait(50);
    }

    @AfterEach
    void teardown() {
        retries.release();
        TelegramPollingRunnerTestHooks.clear();
        telegram.shutdownExecutors();
        System.clearProperty(TelegramOffsetStore.OFFSET_PATH_PROPERTY);
        if (savedFirstWait == null) Play.configuration.remove(FIRST_WAIT);
        else Play.configuration.put(FIRST_WAIT, savedFirstWait);
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
    }

    @Test
    void aRegistrationThatFailsOnceAtBootIsRegisteredLaterWithNoSaveAndNoRestart() {
        retries.hold();
        var id = seed("retry-once", "801:tokOnce", true);
        failing(Map.of("801:tokOnce", 1));

        TelegramPollingRunner.reconcile();
        assertEquals(Set.of(), TelegramPollingRunner.activeBindingIds());

        retries.fire();
        assertEquals(Set.of(id), TelegramPollingRunner.activeBindingIds());
        assertEquals(Set.of("801:tokOnce"), telegram.registeredTokens());
        assertEquals(2, tries("801:tokOnce"));
    }

    @Test
    void aBotIsTriedAgainAfterEveryFailureUntilItWorks() {
        firstWait(1);
        var id = seed("retry-often", "802:tokOften", true);
        failing(Map.of("802:tokOften", 4));

        TelegramPollingRunner.reconcile();

        awaitActive(id);
        assertEquals(5, tries("802:tokOften"));
    }

    @Test
    void aBotWhoseThreadCouldNotBeStartedIsTriedAgain() {
        var id = seed("retry-error", "826:tokError", true);
        telegram.beforeRegister(token -> {
            if (counted(token) == 1) throw noThread();
        });

        TelegramPollingRunner.reconcile();

        awaitActive(id);
        assertEquals(2, tries("826:tokError"));
    }

    @Test
    void eachWaitIsAsLongAsTheLogSaysAndDoublesFrom15SecondsAndStopsGrowingAt5Minutes() {
        retries.hold();
        firstWait(15_000);
        var id = seed("retry-curve", "803:tokCurve", true);
        failing(Map.of("803:tokCurve", Integer.MAX_VALUE));

        var logged = registrationFailures(id, () -> {
            IntStream.range(0, 7).forEach(_ -> TelegramPollingRunner.reconcile());
        });

        var failure = "Failed to register binding " + id + ": " + RESET + " [recoverable: JClaw tries again in ";
        assertEquals(List.of(15, 30, 60, 120, 240, 300, 300).stream().map(s -> failure + s + " s]").toList(), logged);
        assertEquals(List.of(15_000L, 30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L), retries.waits());
    }

    // ===== A rejected token =====

    @Test
    void aTokenTelegramRejectsIsNotTriedAgainAndTheLogSaysSo() {
        var rejected = seed("retry-401", "804:tokRejected", true);
        var waiting = seed("retry-503", "805:tokBusy", true);
        installSdk(call -> switch (call) {
            case 1, 2 -> 503;
            default -> 200;
        }, 401);

        var ofWaiting = new ArrayList<String>();
        var ofRejected = registrationFailures(rejected, () -> ofWaiting.addAll(registrationFailures(waiting, () -> {
            TelegramPollingRunner.reconcile();
            // The other bot's second retry comes after the only one the rejected bot could have had.
            awaitActive(waiting);
        })));

        assertEquals(1, tries("804:tokRejected"));
        assertEquals(3, tries("805:tokBusy"));
        assertEquals(List.of("Failed to register binding " + rejected + ": Telegram answered 401 Unauthorized"
                + " [non-recoverable: JClaw does not try again; operator action required]"), ofRejected);
        assertEquals(Collections.nCopies(2, "Failed to register binding " + waiting
                + ": Telegram answered 503 Service Unavailable [recoverable: JClaw tries again in 0 s]"), ofWaiting);
        TelegramPollingRunner.stop();
    }

    // ===== A token that cannot be read =====

    @Test
    void aBindingWhoseTokenDoesNotDecryptIsSkippedWithAWarningAndTheOthersArePolled() {
        var before = seed("reads-before", "841:tokBefore", true);
        var unreadable = seed("reads-not", "842:tokUnreadable", true);
        var after = seed("reads-after", "843:tokAfter", true);
        makeTokenUnreadable(unreadable);

        var warnings = EventLogger.captureMatchingForTest(
                e -> e.message().startsWith("Not polling binding " + unreadable + ":"), _ -> TelegramPollingRunner.reconcile());

        assertEquals(Set.of(before, after), TelegramPollingRunner.activeBindingIds());
        assertEquals(Set.of("841:tokBefore", "843:tokAfter"), telegram.registeredTokens());
        assertEquals(List.of("Not polling binding " + unreadable + ": The Telegram bot token for agent 'reads-not' cannot be"
                        + " decrypted with this installation's secret; re-enter it in Channels → Telegram."),
                warnings.stream().map(EventLogger.Captured::message).toList());
    }

    // ===== What a wait gives up for =====

    @Test
    void aBindingDisabledWhileItWaitsIsNotRegistered() {
        assertNotRegisteredOnce(id -> {
            change(id, b -> b.enabled = false);
            TelegramPollingRunner.reconcile();
        });
    }

    @Test
    void aBindingDeletedWhileItWaitsIsNotRegistered() {
        assertNotRegisteredOnce(id -> {
            delete(id);
            TelegramPollingRunner.reconcile();
        });
    }

    @Test
    void aBindingDeletedOrDisabledWithoutAReconcileIsNotRegisteredEither() {
        assertNotRegisteredOnce(TelegramRegistrationRetryTest::delete);
        tries.clear();
        assertNotRegisteredOnce(id -> change(id, b -> b.enabled = false));
    }

    @Test
    void aBindingSwitchedToWebhooksWhileItWaitsIsNotPolled() {
        assertNotRegisteredOnce(id -> change(id, b -> b.transport = ChannelTransport.WEBHOOK));
    }

    @Test
    void aBindingTheTokenCheckTurnsOffWhileItWaitsIsNotRegistered() {
        TelegramPollingRunnerTestHooks.setTokenRejectedCheck(token -> token.startsWith("806:"));
        assertNotRegisteredOnce(_ -> TelegramPollingRunnerTestHooks.runTokenHealthProbe());
    }

    /** A save reconciles before its transaction commits, so a retry can come while the database still has the old row. */
    @Test
    void aRetryThatComesBeforeTheSaveItFollowsHasCommittedLooksAgainLater() {
        retries.hold();
        var id = seed("retry-uncommitted", "825:tokUncommitted", false);
        failing(Map.of("825:tokUncommitted", 1));

        Tx.run(() -> {
            TelegramBinding b = TelegramBinding.findById(id);
            b.enabled = true;
            b.save();
            TelegramPollingRunner.reconcile();
            retries.fire();
            assertEquals(1, tries("825:tokUncommitted"));
        });

        retries.fire();
        assertEquals(Set.of(id), TelegramPollingRunner.activeBindingIds());
        assertEquals(2, tries("825:tokUncommitted"));
    }

    /** {@code meanwhile} changes a binding that waits for its retry, whose wait then ends. */
    private void assertNotRegisteredOnce(Consumer<Long> meanwhile) {
        retries.hold();
        var nonce = System.nanoTime();
        var token = "806:tokGone" + nonce;
        var id = seed("retry-gone-" + nonce, token, true);
        failing(Map.of(token, 1));

        TelegramPollingRunner.reconcile();
        meanwhile.accept(id);

        retries.fire();
        assertEquals(Set.of(), TelegramPollingRunner.activeBindingIds());
        assertEquals(1, tries(token));
    }

    /** The binding stays on in the database and another app is there to register it, so only the stop can keep it out. */
    @Test
    void aStopDuringAWaitStartsNothing() {
        retries.hold();
        seed("retry-stop", "808:tokStop", true);
        failing(Map.of("808:tokStop", 1));
        TelegramPollingRunner.reconcile();

        TelegramPollingRunner.stop();

        var next = new InMemoryPollingApp();
        // Not try-with-resources: close() leaves the polling executors running, and shutdownExecutors() stops them.
        try {
            next.beforeRegister(this::counted);
            TelegramPollingRunnerTestHooks.setApp(next);

            retries.fire();
            assertEquals(1, tries("808:tokStop"));
            assertEquals(Set.of(), next.registeredTokens());
            assertEquals(Set.of(), TelegramPollingRunner.activeBindingIds());
        } finally {
            next.shutdownExecutors();
        }
    }

    /** JClaw marks itself as stopping before it stops the runners, and a retry can come due in between. */
    @Test
    void aRetryThatComesDueOnceJClawIsStoppingStartsNothing() {
        retries.hold();
        seed("retry-stopping", "829:tokStopping", true);
        failing(Map.of("829:tokStopping", 1));
        TelegramPollingRunner.reconcile();

        EventLogger.markShuttingDown();
        try {
            retries.fire();
        } finally {
            EventLogger.clear();
        }
        assertEquals(1, tries("829:tokStopping"));
        assertEquals(Set.of(), TelegramPollingRunner.activeBindingIds());
    }

    @Test
    void aSaveThatFailsDuringAWaitLeavesOnlyItsOwnRetryStanding() {
        retries.hold();
        seed("retry-one-chain", "839:tokOneChain", true);
        failing(Map.of("839:tokOneChain", Integer.MAX_VALUE));
        TelegramPollingRunner.reconcile();
        TelegramPollingRunner.reconcile();
        TelegramPollingRunner.reconcile();

        retries.fire();
        retries.fire();
        assertEquals(3, tries("839:tokOneChain"), "a replaced retry tried the bot");
        retries.fire();
        assertEquals(4, tries("839:tokOneChain"));
    }

    /** Deleting an agent reconciles nothing (JF-1287), so the row is looked for until some later save does. */
    @Test
    void aBindingDeletedWithoutAReconcileIsLookedForLessAndLessOften() {
        retries.hold();
        firstWait(15_000);
        var id = seed("retry-lookups", "840:tokLookups", true);
        telegram.beforeRegister(token -> {
            counted(token);
            delete(id);
            throw new IllegalStateException(RESET);
        });
        TelegramPollingRunner.reconcile();

        retries.fire();
        retries.fire();
        retries.fire();

        assertEquals(List.of(15_000L, 30_000L, 60_000L, 120_000L), retries.waits());
        assertEquals(1, tries("840:tokLookups"));
    }

    // ===== Races with a retry whose call to Telegram is under way =====

    @Test
    void aStopDuringARetryDoesNotWaitForItAndWhatItOpenedIsClosed() throws Exception {
        seed("race-stop", "810:tokRaceStop", true);
        try (var retry = heldRetry("810:tokRaceStop")) {
            finishesWhileHeld(TelegramPollingRunner::stop);

            retry.release();
            awaitDiscarded("810:tokRaceStop");
            assertEquals(Set.of(), TelegramPollingRunner.activeBindingIds());
        }
    }

    @Test
    void aRunnerStartedAnewDuringARetryRegistersTheBotItselfAndClosesWhatTheRetryOpened() throws Exception {
        var id = seed("race-restart", "828:tokRaceRestart", true);
        var anew = new InMemoryPollingApp();
        try (var retry = heldRetry("828:tokRaceRestart")) {
            finishesWhileHeld(TelegramPollingRunner::stop);
            TelegramPollingRunnerTestHooks.setApp(anew);
            finishesWhileHeld(TelegramPollingRunner::reconcile);
            assertEquals(Set.of(id), TelegramPollingRunner.activeBindingIds());

            retry.release();
            awaitDiscarded("828:tokRaceRestart");
            assertEquals(Set.of("828:tokRaceRestart"), anew.registeredTokens());
            assertFalse(anew.executorFor("828:tokRaceRestart").isShutdown());
        } finally {
            anew.shutdownExecutors();
        }
    }

    @Test
    void aBindingDisabledDuringItsRetryIsClosedAgainAndTheSaveDoesNotWait() throws Exception {
        var id = seed("race-disable", "811:tokRaceOff", true);
        try (var retry = heldRetry("811:tokRaceOff")) {
            change(id, b -> b.enabled = false);
            finishesWhileHeld(TelegramPollingRunner::reconcile);

            retry.release();
            awaitDiscarded("811:tokRaceOff");
            assertEquals(Set.of(), TelegramPollingRunner.activeBindingIds());
        }
    }

    @Test
    void aBindingTheTokenCheckTurnsOffDuringItsRetryIsClosedAgainAndNoLongerOffline() throws Exception {
        seed("race-token-check", "830:tokRaceCheck", true);
        login();
        try (var retry = heldRetry("830:tokRaceCheck")) {
            assertEquals(RESET, onlyBinding().getAsJsonObject("offline").get("reason").getAsString());
            TelegramPollingRunnerTestHooks.setTokenRejectedCheck("830:tokRaceCheck"::equals);
            finishesWhileHeld(TelegramPollingRunnerTestHooks::runTokenHealthProbe);
            assertEquals(JsonNull.INSTANCE, onlyBinding().get("offline"));

            retry.release();
            awaitDiscarded("830:tokRaceCheck");
            assertEquals(Set.of(), TelegramPollingRunner.activeBindingIds());
            assertEquals(JsonNull.INSTANCE, onlyBinding().get("offline"));
        }
    }

    @Test
    void aBindingTurnedOffAndOnAgainDuringItsRetryIsRegisteredOnce() throws Exception {
        var id = seed("race-toggle", "812:tokRaceToggle", true);
        try (var retry = heldRetry("812:tokRaceToggle")) {
            change(id, b -> b.enabled = false);
            finishesWhileHeld(TelegramPollingRunner::reconcile);
            change(id, b -> b.enabled = true);
            finishesWhileHeld(TelegramPollingRunner::reconcile);

            retry.release();
            awaitActive(id);
            assertEquals(2, tries("812:tokRaceToggle"), "the retry under way served both saves");
            assertEquals(Set.of("812:tokRaceToggle"), telegram.registeredTokens());
        }
    }

    @Test
    void aTokenChangedDuringARetryIsRegisteredAndTheOldTokensSessionIsClosed() throws Exception {
        var id = seed("race-rotate", "813:tokRaceOld", true);
        try (var retry = heldRetry("813:tokRaceOld")) {
            change(id, b -> b.botToken = "813:tokRaceNew");
            finishesWhileHeld(TelegramPollingRunner::reconcile);
            assertEquals(Set.of(id), TelegramPollingRunner.activeBindingIds());

            retry.release();
            awaitDiscarded("813:tokRaceOld");
            assertEquals(Set.of("813:tokRaceNew"), telegram.registeredTokens());
            assertEquals(Set.of(id), TelegramPollingRunner.activeBindingIds());
            assertFalse(telegram.executorFor("813:tokRaceNew").isShutdown());
        }
    }

    @Test
    void aBotMovedToAnotherBindingDuringItsRetryIsRegisteredForThatBinding() throws Exception {
        var id = seed("race-move-from", "814:tokRaceMoved", true);
        try (var retry = heldRetry("814:tokRaceMoved")) {
            delete(id);
            var moved = seed("race-move-to", "814:tokRaceMoved", true);
            finishesWhileHeld(TelegramPollingRunner::reconcile);
            assertEquals(Set.of(), TelegramPollingRunner.activeBindingIds());

            retry.release();
            awaitActive(moved);
            assertEquals(Set.of(moved), TelegramPollingRunner.activeBindingIds());
            assertEquals(Set.of("814:tokRaceMoved"), telegram.registeredTokens());
        }
    }

    @Test
    void aSaveDuringAWaitRegistersTheBotAtOnceAndItsRetryThenDoesNothing() {
        retries.hold();
        var id = seed("race-save", "815:tokSaved", true);
        failing(Map.of("815:tokSaved", 1));
        TelegramPollingRunner.reconcile();

        TelegramPollingRunner.reconcile();
        assertEquals(Set.of(id), TelegramPollingRunner.activeBindingIds());

        retries.fire();
        assertEquals(2, tries("815:tokSaved"));
        assertEquals(Set.of("815:tokSaved"), telegram.registeredTokens());
    }

    // ===== A switch to webhooks during a retry, whose first step is Telegram's deleteWebhook =====

    @Test
    void aBindingSwitchedToWebhooksDuringItsRetryKeepsItsWebhook() throws Exception {
        try (var race = new WebhookRace("831:tokHook", false)) {
            race.save(TO_WEBHOOKS);
            assertEquals(List.of(race.set(BASE)), race.calls);

            race.release();
            race.awaitCalls(race.set(BASE), DELETE, race.set(BASE));
            assertTrue(sdkExecutors.getLast().isShutdown(), "the retry's session still polls");
            assertEquals(Set.of(), TelegramPollingRunner.activeBindingIds());
            assertEquals(JsonNull.INSTANCE, onlyBinding().get("offline"));
        }
    }

    @Test
    void theWebhookSetAgainAfterARetryIsTheOneOfTheLastSave() throws Exception {
        try (var race = new WebhookRace("832:tokHookMoved", false)) {
            race.save(TO_WEBHOOKS);
            race.save("{\"webhookBaseUrl\":\"https://moved.example.com\"}");

            race.release();
            var moved = race.set("https://moved.example.com");
            race.awaitCalls(race.set(BASE), moved, DELETE, moved);
        }
    }

    @Test
    void aBindingTurnedOffAfterItsSwitchToWebhooksGetsNoWebhookFromTheRetryThatEnds() throws Exception {
        try (var race = new WebhookRace("833:tokHookOff", false)) {
            race.save(TO_WEBHOOKS);
            race.save("{\"enabled\":false}");

            race.release();
            race.awaitCalls(race.set(BASE), DELETE, DELETE, DELETE);
        }
    }

    /** Telegram has acted on the retry's deleteWebhook and only its answer is late, so the webhook set since still stands. */
    @Test
    void aBindingSwitchedToWebhooksAndBackDuringItsRetryIsPolledWithNoWebhookLeft() throws Exception {
        try (var race = new WebhookRace("834:tokHookBack", true)) {
            race.save(TO_WEBHOOKS);
            race.save(TO_POLLING);
            assertEquals(List.of(DELETE, race.set(BASE)), race.calls);

            race.release();
            race.awaitCalls(DELETE, race.set(BASE), DELETE);
            awaitActive(race.id);
        }
    }

    @Test
    void aBindingSwitchedBackToPollingWhileItsWebhookIsSetAgainIsPolledWithNoWebhookLeft() throws Exception {
        try (var race = new WebhookRace("835:tokHookLate", false)) {
            race.save(TO_WEBHOOKS);
            var answered = new CountDownLatch(1);
            race.mockTelegram.holdNext("setWebhook", answered);
            race.release();
            race.awaitCalls(race.set(BASE), DELETE, race.set(BASE));

            race.save(TO_POLLING);
            assertEquals(Set.of(), TelegramPollingRunner.activeBindingIds());
            answered.countDown();

            race.awaitCalls(race.set(BASE), DELETE, race.set(BASE), DELETE);
            awaitActive(race.id);
        }
    }

    @Test
    void aWebhookIsSetAgainThoughTheRunnerStoppedDuringTheRetry() throws Exception {
        try (var race = new WebhookRace("836:tokHookStop", false)) {
            race.save(TO_WEBHOOKS);
            finishesWhileHeld(TelegramPollingRunner::stop);

            race.release();
            race.awaitCalls(race.set(BASE), DELETE, race.set(BASE));
        }
    }

    @Test
    void aBindingWhoseWebhookCouldNotBeSetAgainIsStillPolledOnceItIsSwitchedBack() throws Exception {
        try (var race = new WebhookRace("838:tokHookBroken", false)) {
            race.save(TO_WEBHOOKS);
            TelegramChannel.installForTest("838:tokHookBroken", new TelegramUrl("http", "127.0.0.1", 1, false) {
                @Override
                public String getHost() {
                    throw noThread();
                }
            });

            var logged = EventLogger.captureMatchingForTest(e -> e.message().startsWith("Could not repeat "), seen -> {
                race.release();
                AwaitFixture.await().until(() -> !seen.isEmpty());
            });
            assertEquals(List.of("Could not repeat the last call for binding " + race.id
                            + ": unable to create native thread"),
                    logged.stream().map(EventLogger.Captured::message).toList());

            TelegramChannel.installForTest("838:tokHookBroken", race.mockTelegram.telegramUrl());
            race.save(TO_POLLING);
            awaitActive(race.id);
            race.awaitCalls(race.set(BASE), DELETE, DELETE);
        }
    }

    @Test
    void aRetryThatOutlivesAStopSetsNoWebhookOnABotTheNextStartPolls() throws Exception {
        try (var race = new WebhookRace("837:tokHookRestart", false)) {
            race.save(TO_WEBHOOKS);
            finishesWhileHeld(TelegramPollingRunner::stop);
            TelegramPollingRunnerTestHooks.setApp(telegram);
            race.save(TO_POLLING);
            assertEquals(Set.of(race.id), TelegramPollingRunner.activeBindingIds());

            race.release();
            race.awaitCalls(race.set(BASE), DELETE);
            AwaitFixture.await().during(Duration.ofMillis(300)).until(() -> race.calls.size() == 2);
            assertEquals(Set.of("837:tokHookRestart"), telegram.registeredTokens());
        }
    }

    // ===== What the operator sees =====

    @Test
    void theOperatorIsToldOnTheSecondFailureInARowAndOnceMoreWhenTheBotIsBack() {
        firstWait(300_000);
        seed("alerted", "817:tokAlert", true);
        failing(Map.of("817:tokAlert", 3));

        assertEquals(List.of(), alertsAt("2026-12-27T03:00:00Z", TelegramPollingRunner::reconcile));
        assertEquals(List.of(new OperatorAlerts.Sent("JClaw alert: the Telegram bot of agent 'alerted' has been offline"
                        + " since 2026-12-27 03:00 UTC: " + RESET + ". JClaw keeps trying to connect it.", true)),
                alertsAt("2026-12-27T03:01:00Z", TelegramPollingRunner::reconcile));
        assertEquals(List.of(), alertsAt("2026-12-27T03:02:00Z", TelegramPollingRunner::reconcile));
        assertEquals(List.of(new OperatorAlerts.Sent("JClaw: the Telegram bot of agent 'alerted' is online again. It had"
                        + " been offline since 2026-12-27 03:00 UTC.", true)),
                alertsAt("2026-12-27T03:05:00Z", TelegramPollingRunner::reconcile));
    }

    @Test
    void anOutageThatEndsBeforeItsSecondFailureSendsNothing() {
        firstWait(300_000);
        var id = seed("unalerted", "818:tokBlip", true);
        failing(Map.of("818:tokBlip", 1));

        assertEquals(List.of(), alertsAt("2026-12-27T03:00:00Z", () -> {
            TelegramPollingRunner.reconcile();
            TelegramPollingRunner.reconcile();
        }));
        assertEquals(Set.of(id), TelegramPollingRunner.activeBindingIds());
    }

    @Test
    void anOutageIsAnnouncedLateWhenADestinationIsSetDuringIt() {
        firstWait(300_000);
        seed("late", "819:tokLate", true);
        failing(Map.of("819:tokLate", Integer.MAX_VALUE));
        var failsTwice = (Runnable) () -> {
            TelegramPollingRunner.reconcile();
            TelegramPollingRunner.reconcile();
        };
        assertEquals(List.of(), OperatorAlerts.captureSentForTest(failsTwice));

        assertEquals(1, alertsAt("2026-12-27T03:00:00Z", failsTwice).size());
    }

    @Test
    void anAlertThatCannotBeSentLeavesTheRetryAndTheReconcileAlone() {
        var id = seed("alert-fails", "827:tokNoAlert", true);
        failing(Map.of("827:tokNoAlert", 3));
        OperatorAlerts.failDestinationReadsForTest(true);
        try {
            TelegramPollingRunner.reconcile();
            TelegramPollingRunner.reconcile();
            awaitActive(id);
        } finally {
            OperatorAlerts.failDestinationReadsForTest(false);
        }
        assertEquals(4, tries("827:tokNoAlert"));
    }

    @Test
    void anAnnouncedOutageTheOperatorEndsByTurningTheBindingOffSendsNothingMore() {
        firstWait(300_000);
        var id = seed("turned-off", "820:tokOff", true);
        failing(Map.of("820:tokOff", 2));
        assertEquals(1, alertsAt("2026-12-27T03:00:00Z", () -> {
            TelegramPollingRunner.reconcile();
            TelegramPollingRunner.reconcile();
        }).size());

        assertEquals(List.of(), alertsAt("2026-12-27T03:05:00Z", () -> {
            change(id, b -> b.enabled = false);
            TelegramPollingRunner.reconcile();
            change(id, b -> b.enabled = true);
            TelegramPollingRunner.reconcile();
        }));
        assertEquals(Set.of(id), TelegramPollingRunner.activeBindingIds());
    }

    @Test
    void aRejectedTokenIsReportedAtOnceAndOnlyOnce() {
        seed("rejected", "821:tokRejected", true);
        installSdk(_ -> 200, 401);

        assertEquals(List.of(new OperatorAlerts.Sent("JClaw alert: the Telegram bot of agent 'rejected' has been offline"
                        + " since 2026-12-27 03:00 UTC: Telegram answered 401 Unauthorized. JClaw does not try again:"
                        + " check the bot's settings on the Channels page.", true)),
                alertsAt("2026-12-27T03:00:00Z", () -> {
                    TelegramPollingRunner.reconcile();
                    TelegramPollingRunner.reconcile();
                }));
        TelegramPollingRunner.stop();
    }

    @Test
    void theBindingSaysSinceWhenAndWhyItsBotIsOfflineUntilItWorks() {
        firstWait(300_000);
        seed("card", "822:tokCard", true);
        failing(Map.of("822:tokCard", 2));
        login();

        assertEquals(JsonNull.INSTANCE, onlyBinding().get("offline"));

        at("2026-12-27T03:00:00Z", TelegramPollingRunner::reconcile);
        at("2026-12-27T03:01:00Z", TelegramPollingRunner::reconcile);
        assertEquals(JsonParser.parseString("{\"since\":\"2026-12-27T03:00:00Z\",\"reason\":\"" + RESET
                + "\",\"retrying\":true}"), onlyBinding().get("offline"));

        TelegramPollingRunner.reconcile();
        assertEquals(JsonNull.INSTANCE, onlyBinding().get("offline"));
    }

    /** Only the log line has a mask of its own, and a failed call's text can hold the address it went to, token included. */
    @Test
    void aTokenInTheReasonABotIsOfflineIsMaskedInTheAlertAndOnTheCard() {
        retries.hold();
        var token = "123456789:" + "AAEhBP0av18zrZ-abcdefghijklmnopqr_-";
        seed("masked", token, true);
        telegram.beforeRegister(_ -> {
            throw new IllegalStateException("Failed to connect to https://api.telegram.org/bot" + token + "/deleteWebhook");
        });
        login();

        var alerts = alertsAt("2026-12-27T03:00:00Z", () -> {
            TelegramPollingRunner.reconcile();
            TelegramPollingRunner.reconcile();
        });

        var reason = "Failed to connect to https://api.telegram.org/bot[redacted]/deleteWebhook";
        assertEquals(List.of(new OperatorAlerts.Sent("JClaw alert: the Telegram bot of agent 'masked' has been offline"
                + " since 2026-12-27 03:00 UTC: " + reason + ". JClaw keeps trying to connect it.", true)), alerts);
        assertEquals(JsonParser.parseString("{\"since\":\"2026-12-27T03:00:00Z\",\"reason\":\"" + reason
                + "\",\"retrying\":true}"), onlyBinding().get("offline"));
    }

    @Test
    void theBindingOfARejectedTokenSaysItIsNotTriedAgain() {
        seed("card-401", "823:tokCard401", true);
        installSdk(_ -> 200, 401);
        login();

        at("2026-12-27T03:00:00Z", TelegramPollingRunner::reconcile);

        assertEquals(JsonParser.parseString("{\"since\":\"2026-12-27T03:00:00Z\","
                + "\"reason\":\"Telegram answered 401\",\"retrying\":false}"), onlyBinding().get("offline"));
        TelegramPollingRunner.stop();
    }

    @Test
    void aBotWhoseServerNameDoesNotResolveSaysSo() {
        var id = seed("dns", "824:tokDns", true);
        firstWait(300_000);
        telegram.beforeRegister(_ -> {
            throw new IllegalStateException("Unable to execute deleteWebhook method",
                    new UnknownHostException("api.telegram.org"));
        });

        assertEquals(List.of("Failed to register binding " + id
                        + ": cannot resolve the host name api.telegram.org [recoverable: JClaw tries again in 300 s]"),
                registrationFailures(id, TelegramPollingRunner::reconcile));
    }

    /** Really an OutOfMemoryError, but JUnit ends the whole run on one that reaches it, as this does when nothing catches it. */
    private static Error noThread() {
        return new InternalError("unable to create native thread");
    }

    private static void login() {
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}"));
    }

    private static JsonObject onlyBinding() {
        var response = GET("/api/channels/telegram/bindings");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonArray().get(0).getAsJsonObject();
    }

    // ===== Fixtures =====

    private static void firstWait(int ms) {
        Play.configuration.setProperty(FIRST_WAIT, String.valueOf(ms));
    }

    /** Stores the binding's token as an install with another secret would have, which this one cannot decrypt. */
    private static void makeTokenUnreadable(Long id) {
        var elsewhere = CredentialCipher.of("fake-secret-of-another-installation", null);
        Tx.run(() -> JPA.em().createNativeQuery("UPDATE telegram_binding SET bot_token = ?1 WHERE id = ?2")
                .setParameter(1, elsewhere.encrypt("telegram_binding.bot_token", "842:tokElsewhere"))
                .setParameter(2, id).executeUpdate());
    }

    /** Each token's first {@code failures} registrations fail as a broken connection does. */
    private void failing(Map<String, Integer> failures) {
        telegram.beforeRegister(token -> {
            if (counted(token) <= failures.getOrDefault(token, 0)) throw new IllegalStateException(RESET);
        });
    }

    private int counted(String token) {
        return tries.computeIfAbsent(token, _ -> new AtomicInteger()).incrementAndGet();
    }

    private int tries(String token) {
        return tries.containsKey(token) ? tries.get(token).get() : 0;
    }

    /**
     * The real SDK over a stand-in for Telegram, which answers deleteWebhook for a token naming "Rejected" or "Card401"
     * with {@code rejectedStatus}, and for any other with {@code status} of the call's number.
     */
    private void installSdk(IntFunction<Integer> status, int rejectedStatus) {
        Interceptor answers = chain -> {
            var path = chain.request().url().encodedPath();
            var token = path.substring("/bot".length(), path.lastIndexOf('/'));
            var code = 200;
            // The SDK writes this one in lower case.
            var isPoll = path.endsWith("/getupdates");
            if (path.endsWith("/deleteWebhook")) {
                var call = counted(token);
                code = token.contains("Rejected") || token.contains("Card401") ? rejectedStatus : status.apply(call);
            }
            var body = isPoll ? "{\"ok\":true,\"result\":[]}" : "{\"ok\":true,\"result\":true}";
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code)
                    // HTTP/2 sends no reason phrase.
                    .message(token.contains("Card401") ? ""
                            : Map.of(200, "OK", 401, "Unauthorized", 503, "Service Unavailable").get(code))
                    .body(ResponseBody.create(body, MediaType.get("application/json"))).build();
        };
        TelegramPollingRunnerTestHooks.setApp(new TelegramBotsLongPollingApplication(ObjectMapper::new,
                () -> new OkHttpClient.Builder().addInterceptor(answers).build(), () -> {
                    var executor = Executors.newSingleThreadScheduledExecutor();
                    sdkExecutors.add(executor);
                    return executor;
                }));
    }

    /** A bot's first retry, held inside its call to Telegram until released. */
    private final class HeldRetry implements AutoCloseable {
        private final CountDownLatch arrived = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        void release() {
            released.countDown();
        }

        @Override
        public void close() {
            release();
        }
    }

    /** Registers the seeded binding of {@code token}, whose first try fails, and returns once its retry is under way. */
    private HeldRetry heldRetry(String token) throws InterruptedException {
        var held = new HeldRetry();
        telegram.beforeRegister(t -> {
            if (!t.equals(token)) return;
            switch (counted(token)) {
                case 1 -> throw new IllegalStateException(RESET);
                case 2 -> {
                    held.arrived.countDown();
                    AwaitFixture.await().until(() -> held.released.getCount() == 0);
                }
                default -> { }
            }
        });
        TelegramPollingRunner.reconcile();
        assertTrue(held.arrived.await(30, TimeUnit.SECONDS), "the failed registration was never tried again");
        return held;
    }

    private static final String BASE = "https://jclaw.example.com";
    private static final String TO_WEBHOOKS = "{\"transport\":\"WEBHOOK\",\"webhookBaseUrl\":\"" + BASE + "\"}";
    private static final String TO_POLLING = "{\"transport\":\"POLLING\"}";
    private static final String DELETE = "deleteWebhook";

    /**
     * A polling bot on the real SDK, its first retry held in deleteWebhook, and every webhook call Telegram has acted on,
     * in order, whether the SDK or JClaw sent it. {@code actsFirst}: Telegram acts on the held call at once and only its
     * answer is held; otherwise the call itself is.
     */
    private final class WebhookRace implements AutoCloseable {
        final MockTelegramServer mockTelegram = new MockTelegramServer();
        final List<String> calls = new CopyOnWriteArrayList<>();
        final Long id;
        private final String token;
        private final CountDownLatch released = new CountDownLatch(1);

        WebhookRace(String token, boolean actsFirst) throws Exception {
            this.token = token;
            mockTelegram.beforeAnswering(request -> {
                if (request.method().equalsIgnoreCase(DELETE)) calls.add(DELETE);
                if (request.method().equalsIgnoreCase("setWebhook")) calls.add("setWebhook " + webhookUrl(request.body()));
            });
            mockTelegram.start();
            TelegramChannel.installForTest(token, mockTelegram.telegramUrl());
            var arrived = new CountDownLatch(1);
            installSdk(call -> {
                if (call == 1) return 503;
                if (call > 2 || actsFirst) calls.add(DELETE);
                if (call == 2) {
                    arrived.countDown();
                    AwaitFixture.await().until(() -> released.getCount() == 0);
                    if (!actsFirst) calls.add(DELETE);
                }
                return 200;
            }, 401);
            id = seed("race-" + token.substring(0, 3), token, true);
            login();
            TelegramPollingRunner.reconcile();
            assertTrue(arrived.await(30, TimeUnit.SECONDS), "the failed registration was never tried again");
        }

        /** The SDK posts setWebhook as a form, whose only address is the webhook's. */
        private static String webhookUrl(String form) {
            var url = Pattern.compile("https://[\\w./-]+").matcher(form);
            return url.find() ? url.group() : "without an address";
        }

        void save(String json) {
            assertIsOk(PUT("/api/channels/telegram/bindings/" + id, "application/json", json));
        }

        String set(String base) {
            return "setWebhook " + base + "/api/webhooks/telegram/" + id;
        }

        void release() {
            released.countDown();
        }

        void awaitCalls(String... expected) {
            AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(expected), calls));
        }

        @Override
        public void close() {
            release();
            TelegramPollingRunner.stop();
            TelegramChannel.clearForTest(token);
            mockTelegram.close();
        }
    }

    /** {@code body} on another thread must end while the retry is still held: it may not wait for Telegram. */
    private static void finishesWhileHeld(Runnable body) throws Exception {
        CompletableFuture.runAsync(body).get(20, TimeUnit.SECONDS);
    }

    private void awaitDiscarded(String token) {
        AwaitFixture.await().untilAsserted(() -> {
            assertTrue(telegram.executorFor(token) != null && telegram.executorFor(token).isShutdown());
            assertFalse(telegram.registeredTokens().contains(token));
        });
    }

    private static void awaitActive(Long id) {
        AwaitFixture.await().untilAsserted(() -> assertTrue(TelegramPollingRunner.activeBindingIds().contains(id)));
    }

    /** The failed registrations of {@code id} logged on any thread while {@code body} runs. */
    private static List<String> registrationFailures(Long id, Runnable body) {
        return EventLogger.captureMatchingForTest(
                        e -> e.message().startsWith("Failed to register binding " + id + ":"), _ -> body.run())
                .stream().map(EventLogger.Captured::message).toList();
    }

    /** The alerts sent while {@code body} runs at {@code instant} with a destination set. */
    private static List<OperatorAlerts.Sent> alertsAt(String instant, Runnable body) {
        ConfigService.set(TimezoneResolver.APP_CONFIG_KEY, "UTC");
        ConfigService.set(OperatorAlerts.KEY, "web:" + Long.MAX_VALUE);
        try {
            return OperatorAlerts.captureSentForTest(() -> at(instant, body));
        } finally {
            ConfigService.delete(OperatorAlerts.KEY);
        }
    }

    private static void at(String instant, Runnable body) {
        AppClock.runWith(Clock.fixed(Instant.parse(instant), ZoneOffset.UTC), body);
    }

    private static void change(Long id, Consumer<TelegramBinding> edit) {
        Tx.run(() -> {
            TelegramBinding b = TelegramBinding.findById(id);
            edit.accept(b);
            b.save();
        });
    }

    private static void delete(Long id) {
        Tx.run(() -> {
            TelegramBinding b = TelegramBinding.findById(id);
            b.delete();
        });
    }

    private static Long seed(String agentName, String token, boolean enabled) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = agentName;
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();

            var b = new TelegramBinding();
            b.agent = agent;
            b.botToken = token;
            b.telegramUserId = "1";
            b.transport = ChannelTransport.POLLING;
            b.enabled = enabled;
            b.save();
            return b.id;
        });
    }
}
