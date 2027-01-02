import channels.ChannelTransport;
import channels.SlackSocketModeRunner;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.SlackBinding;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.EventLogger;
import services.OperatorAlerts;
import services.Tx;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JF-1547: a Slack bot whose Socket Mode connection cannot be opened is tried again by itself. The SDK's first call,
 * {@code apps.connections.open}, goes to a stand-in; the socket's address it then hands out answers nothing, which the
 * SDK leaves to its own reconnection. JF-1570: so is a connected bot whose SDK has stopped reconnecting; the address it
 * is handed is {@link SlackSocketStandIn}'s.
 */
class SlackConnectionRetryTest extends FunctionalTest {

    private static final String FIRST_WAIT = "channels.reconnect.firstWaitMs";
    private static final String OPEN = "apps.connections.open";
    private static final String OPENED = "{\"ok\":true,\"url\":\"ws://127.0.0.1:1/\"}";

    private final HeldBotRetries retries = new HeldBotRetries();
    private SlackWebApiStandIn slack;
    private SlackSocketStandIn socket;
    private Object savedFirstWait;
    private String appToken;

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        SlackSocketModeRunner.stop();
        slack = new SlackWebApiStandIn();
        appToken = slack.install("xapp" + "-jf1547-" + System.nanoTime());
        socket = new SlackSocketStandIn();
        socket.holdLooks(appToken);
        savedFirstWait = Play.configuration.get(FIRST_WAIT);
        firstWait(50);
    }

    @AfterEach
    void teardown() throws Exception {
        retries.release();
        SlackSocketModeRunner.stop();
        slack.close();
        socket.close();
        if (savedFirstWait == null) Play.configuration.remove(FIRST_WAIT);
        else Play.configuration.put(FIRST_WAIT, savedFirstWait);
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
    }

    @Test
    void aConnectionThatFailsAtBootIsOpenedLaterWithNoSaveAndNoRestart() {
        retries.hold();
        var id = seed("slack-retry");
        failingWith("internal_error", 3);

        SlackSocketModeRunner.reconcile();
        retries.fire();
        retries.fire();
        assertEquals(Set.of(), SlackSocketModeRunner.activeBindingIds());

        retries.fire();
        assertEquals(Set.of(id), SlackSocketModeRunner.activeBindingIds());
        assertEquals(4, opens());
    }

    @Test
    void aTokenSlackRefusesIsNotTriedAgainAndTheBindingSaysSo() {
        retries.hold();
        var id = seed("slack-refused");
        failingWith("invalid_auth", Integer.MAX_VALUE);

        var logged = EventLogger.captureForTest(SlackSocketModeRunner::reconcile);

        assertEquals(1, opens());
        assertEquals(List.of(), retries.waits(), "a retry was asked for");
        var reason = "Failed to connect to the Socket Mode endpoint URL (error: invalid_auth)";
        assertEquals(List.of("Socket Mode connect failed for binding " + id + ": " + reason
                        + " [non-recoverable: JClaw does not try again; operator action required]"),
                logged.stream().map(EventLogger.Captured::message)
                        .filter(m -> m.startsWith("Socket Mode connect failed")).toList());
        var offline = onlyBinding().getAsJsonObject("offline");
        assertEquals(reason, offline.get("reason").getAsString());
        assertFalse(offline.get("retrying").getAsBoolean());
    }

    @Test
    void theBindingAndTheOperatorAreToldWhileItIsTriedAgain() {
        firstWait(300_000);
        seed("slack-told");
        failingWith("ratelimited", 2);
        assertEquals(JsonNull.INSTANCE, onlyBinding().get("offline"));

        var sent = alertsSent(() -> {
            SlackSocketModeRunner.reconcile();
            SlackSocketModeRunner.reconcile();
        });

        var reason = "Failed to connect to the Socket Mode endpoint URL (error: ratelimited)";
        var offline = onlyBinding().getAsJsonObject("offline");
        assertEquals(reason, offline.get("reason").getAsString());
        assertTrue(offline.get("retrying").getAsBoolean());
        assertEquals(1, sent.size());
        assertTrue(sent.getFirst().text().startsWith("JClaw alert: the Slack bot of agent 'slack-told' has been offline since "),
                sent.getFirst().text());
        assertTrue(sent.getFirst().text().endsWith(": " + reason + ". JClaw keeps trying to connect it."),
                sent.getFirst().text());

        var recovered = alertsSent(SlackSocketModeRunner::reconcile);
        assertEquals(1, recovered.size());
        assertTrue(recovered.getFirst().text().startsWith("JClaw: the Slack bot of agent 'slack-told' is online again."),
                recovered.getFirst().text());
        assertEquals(JsonNull.INSTANCE, onlyBinding().get("offline"));
    }

    @Test
    void aBindingTurnedOffWhileItWaitsIsNotConnected() {
        retries.hold();
        var id = seed("slack-off");
        failingWith("internal_error", 1);
        SlackSocketModeRunner.reconcile();

        setEnabled(id, false);

        retries.fire();
        assertEquals(1, opens());
        assertEquals(Set.of(), SlackSocketModeRunner.activeBindingIds());
    }

    @Test
    void aStopDuringAWaitStartsNothing() {
        retries.hold();
        seed("slack-stop-wait");
        failingWith("internal_error", 1);
        SlackSocketModeRunner.reconcile();

        SlackSocketModeRunner.stop();

        retries.fire();
        assertEquals(1, opens());
        assertEquals(Set.of(), SlackSocketModeRunner.activeBindingIds());
    }

    @Test
    void aStopDuringARetryDoesNotWaitForItAndTheConnectionItOpenedIsClosed() {
        var id = seed("slack-stop");
        var held = new CountDownLatch(1);
        var underWay = new CountDownLatch(1);
        failingWith("internal_error", 1, () -> {
            underWay.countDown();
            AwaitFixture.await().until(() -> held.getCount() == 0);
        });

        var logged = EventLogger.captureMatchingForTest(
                e -> e.message().equals("Socket Mode closed for binding " + id), seen -> {
                    SlackSocketModeRunner.reconcile();
                    try {
                        assertTrue(underWay.await(30, TimeUnit.SECONDS), "the failed connection was never tried again");
                        CompletableFuture.runAsync(SlackSocketModeRunner::stop).get(20, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    } finally {
                        held.countDown();
                    }
                    AwaitFixture.await().untilAsserted(() -> assertEquals(1, seen.size()));
                });

        assertEquals(1, logged.size());
        assertEquals(Set.of(), SlackSocketModeRunner.activeBindingIds());
    }

    @Test
    void aConnectedBotWhoseReconnectSlackAnswersWithAnErrorCodeIsConnectedAgainWithNoSaveAndNoRestart() {
        var id = connected("slack-dropped");

        dropAndReconnect(refusal("internal_error"));

        socket.awaitConnected(2);
        AwaitFixture.await().untilAsserted(() ->
                assertEquals(Set.of(id), SlackSocketModeRunner.activeBindingIds()));
        assertEquals(3, opens());
        socket.awaitOpen(1);
    }

    /** As when no thread can be started for the new connection: the SDK's looks end at an Error too. */
    @Test
    void aConnectedBotWhoseReconnectEndsInAnErrorIsConnectedAgainAndItsCardSaysWhyItWasOffline() throws Exception {
        retries.hold();
        var id = connected("slack-dropped-error");
        socket.failNextReconnectWith(appToken, new OutOfMemoryError("unable to create native thread"));

        dropAndReconnect(socket.address());
        endTheLostConnection();

        assertEquals(List.of(0L, 50L), retries.waits());
        assertEquals(Set.of(), SlackSocketModeRunner.activeBindingIds());
        var offline = onlyBinding().getAsJsonObject("offline");
        assertEquals("unable to create native thread", offline.get("reason").getAsString());
        assertTrue(offline.get("retrying").getAsBoolean());

        retries.fire();
        socket.awaitConnected(2);
        assertEquals(Set.of(id), SlackSocketModeRunner.activeBindingIds());
        assertEquals(JsonNull.INSTANCE, onlyBinding().get("offline"));
        assertEquals(3, opens());
        socket.awaitOpen(1);
    }

    @Test
    void theCardSaysADroppedBotIsOfflineUntilItIsConnectedAgain() {
        retries.hold();
        var id = connected("slack-dropped-card");
        assertEquals(JsonNull.INSTANCE, onlyBinding().get("offline"));

        var closed = EventLogger.captureMatchingForTest(
                e -> e.message().equals("Socket Mode closed for binding " + id), _ -> {
                    dropAndReconnect(refusal("ratelimited"));
                    endTheLostConnection();
                });

        assertEquals(1, closed.size(), "the SDK's own client was not closed");
        assertEquals(Set.of(), SlackSocketModeRunner.activeBindingIds());
        assertEquals(List.of(0L, 50L), retries.waits());
        var offline = onlyBinding().getAsJsonObject("offline");
        assertEquals("Failed to connect to the Socket Mode endpoint URL (error: ratelimited)",
                offline.get("reason").getAsString());
        assertTrue(offline.get("retrying").getAsBoolean());

        retries.fire();
        assertEquals(Set.of(id), SlackSocketModeRunner.activeBindingIds());
        assertEquals(JsonNull.INSTANCE, onlyBinding().get("offline"));
    }

    @Test
    void aBotWhoseTokenWasRevokedWhileConnectedIsNotTriedAgainAndItsCardAndTheOperatorAreTold() {
        retries.hold();
        connected("slack-revoked");

        var sent = alertsSent(() -> {
            dropAndReconnect(refusal("token_revoked"));
            endTheLostConnection();
        });

        assertEquals(List.of(0L), retries.waits(), "a retry was asked for");
        assertEquals(2, opens());
        assertEquals(Set.of(), SlackSocketModeRunner.activeBindingIds());
        var reason = "Failed to connect to the Socket Mode endpoint URL (error: token_revoked)";
        var offline = onlyBinding().getAsJsonObject("offline");
        assertEquals(reason, offline.get("reason").getAsString());
        assertFalse(offline.get("retrying").getAsBoolean());
        assertEquals(1, sent.size());
        assertTrue(sent.getFirst().text().endsWith(": " + reason
                + ". JClaw does not try again: check the bot's settings on the Channels page."), sent.getFirst().text());
    }

    @Test
    void noSecondConnectionIsOpenedWhenTheSdkReconnectsByItself() {
        retries.hold();
        var id = connected("slack-sdk-reconnects");

        dropAndReconnect(socket.address());
        socket.awaitConnected(2);
        socket.look();
        socket.awaitLooksSurvived(2);

        assertEquals(List.of(), retries.waits());
        assertEquals(2, opens());
        assertEquals(Set.of(id), SlackSocketModeRunner.activeBindingIds());
        socket.awaitOpen(1);
    }

    @Test
    void aFailedReconnectTheSdkTriesAgainIsLeftToTheSdk() {
        retries.hold();
        var id = connected("slack-sdk-keeps-trying");

        slack.rateLimitingNext(OPEN, 1);
        dropAndReconnect(socket.address());
        socket.awaitLooksSurvived(1);

        assertEquals(List.of(), retries.waits());
        assertEquals(2, opens());
        assertEquals(Set.of(id), SlackSocketModeRunner.activeBindingIds());
    }

    /** The SDK reconnects from two threads: its look, and the one that reads Slack's request to reconnect. */
    @Test
    void aReconnectStillUnderWayWhenTheSdkGivesUpLeavesNoSecondConnection() {
        retries.hold();
        var id = connected("slack-two-reconnects");
        var held = new CountDownLatch(1);
        var calls = new AtomicInteger();
        slack.answering(OPEN, _ -> switch (calls.incrementAndGet()) {
            case 1 -> {
                AwaitFixture.await().until(() -> held.getCount() == 0);
                yield socket.address();
            }
            case 2 -> refusal("internal_error");
            default -> socket.address();
        });

        try {
            socket.askToReconnect();
            AwaitFixture.await().untilAsserted(() -> assertEquals(1, calls.get(), "reconnects under way"));
            socket.drop();
            socket.look();
            endTheLostConnection();
        } finally {
            held.countDown();
        }
        socket.awaitMessagesHandled();
        retries.fire();

        assertEquals(Set.of(id), SlackSocketModeRunner.activeBindingIds());
        assertEquals(4, opens());
        socket.awaitConnected(2);
        socket.awaitOpened(2);
        socket.awaitOpen(1);
        SlackSocketModeRunner.stop();
        socket.awaitOpen(0);
    }

    /** The SDK's WebSocket library ignores a close that comes before the socket is connected. */
    @Test
    void aConnectionStillBeingMadeWhenItsBotIsStoppedIsClosedOnceItIsMade() throws Exception {
        slack.answering(OPEN, socket.address());
        seed("slack-connecting");
        var held = socket.holdNextConnection(appToken);
        SlackSocketModeRunner.reconcile();

        SlackSocketModeRunner.stop();
        held.countDown();

        socket.awaitOpened(1);
        socket.awaitOpen(0);
        assertEquals(Set.of(), SlackSocketModeRunner.activeBindingIds());
    }

    /** JClaw marks itself as stopping before it stops the runners, and the SDK can give a bot up in between. */
    @Test
    void aBotTheSdkGivesUpOnceJClawIsStoppingIsLeftToTheStop() {
        retries.hold();
        var id = connected("slack-dropped-stopping");
        dropAndReconnect(refusal("internal_error"));
        awaitTheSdkGivesUp();

        EventLogger.markShuttingDown();
        try {
            retries.fire();
        } finally {
            EventLogger.clear();
        }

        assertEquals(List.of(0L), retries.waits(), "a retry was asked for");
        assertEquals(Set.of(id), SlackSocketModeRunner.activeBindingIds());
        assertEquals(JsonNull.INSTANCE, onlyBinding().get("offline"));
    }

    @Test
    void aDroppedBotTurnedOffMeanwhileIsNotConnectedAgain() {
        retries.hold();
        var id = connected("slack-dropped-off");
        dropAndReconnect(refusal("internal_error"));
        awaitTheSdkGivesUp();

        setEnabled(id, false);
        SlackSocketModeRunner.reconcile();
        retries.fire();

        assertEquals(List.of(0L), retries.waits());
        assertEquals(2, opens());
        assertEquals(Set.of(), SlackSocketModeRunner.activeBindingIds());
        assertEquals(JsonNull.INSTANCE, onlyBinding().get("offline"));
    }

    @Test
    void aConnectionASaveOpenedInPlaceOfADroppedOneIsKept() {
        retries.hold();
        var id = connected("slack-dropped-saved");
        dropAndReconnect(refusal("internal_error"));
        awaitTheSdkGivesUp();

        setEnabled(id, false);
        SlackSocketModeRunner.reconcile();
        setEnabled(id, true);
        SlackSocketModeRunner.reconcile();
        socket.awaitConnected(2);
        retries.fire();

        assertEquals(List.of(0L), retries.waits());
        assertEquals(3, opens());
        assertEquals(Set.of(id), SlackSocketModeRunner.activeBindingIds());
        assertEquals(JsonNull.INSTANCE, onlyBinding().get("offline"));
        socket.awaitOpen(1);
    }

    /** A bot connected to {@link #socket}, which every later connection is sent to as well. */
    private Long connected(String agentName) {
        slack.answering(OPEN, socket.address());
        var id = seed(agentName);
        SlackSocketModeRunner.reconcile();
        socket.awaitConnected(1);
        return id;
    }

    /** Slack drops the bot, and gives {@code answer} to the one reconnect the SDK then tries. */
    private void dropAndReconnect(String answer) {
        var calls = new AtomicInteger();
        slack.answering(OPEN, _ -> calls.incrementAndGet() == 1 ? answer : socket.address());
        socket.drop();
        socket.look();
    }

    /** Until the end of the connection is held like a retry, with no wait, and the SDK looks at it no more. */
    private void awaitTheSdkGivesUp() {
        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(0L), retries.waits()));
        socket.awaitLastLook();
    }

    private void endTheLostConnection() {
        awaitTheSdkGivesUp();
        retries.fire();
    }

    private static void setEnabled(Long id, boolean enabled) {
        Tx.run(() -> {
            SlackBinding b = SlackBinding.findById(id);
            b.enabled = enabled;
            b.save();
        });
    }

    private static void firstWait(int ms) {
        Play.configuration.setProperty(FIRST_WAIT, String.valueOf(ms));
    }

    private void failingWith(String error, int failures) {
        failingWith(error, failures, () -> { });
    }

    /** Slack refuses the first {@code failures} connections with {@code error}, then runs {@code beforeOpening} and opens. */
    private void failingWith(String error, int failures, Runnable beforeOpening) {
        var calls = new AtomicInteger();
        slack.beforeAnswer(method -> {
            if (!method.equals(OPEN)) return;
            var fails = calls.incrementAndGet() <= failures;
            slack.answering(OPEN, fails ? refusal(error) : OPENED);
            if (!fails) beforeOpening.run();
        });
    }

    private static String refusal(String error) {
        return "{\"ok\":false,\"error\":\"" + error + "\"}";
    }

    private int opens() {
        return Collections.frequency(slack.methods(), OPEN);
    }

    private static List<OperatorAlerts.Sent> alertsSent(Runnable body) {
        ConfigService.set(OperatorAlerts.KEY, "web:" + Long.MAX_VALUE);
        try {
            return OperatorAlerts.captureSentForTest(body);
        } finally {
            ConfigService.delete(OperatorAlerts.KEY);
        }
    }

    private static JsonObject onlyBinding() {
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}"));
        var response = GET("/api/channels/slack/bindings");
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonArray().get(0).getAsJsonObject();
    }

    private Long seed(String agentName) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = agentName;
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();

            var b = new SlackBinding();
            b.agent = agent;
            b.botToken = "xoxb" + "-jf1547-" + System.nanoTime();
            b.appToken = appToken;
            b.signingSecret = "jf1547-signing-secret";
            b.transport = ChannelTransport.SOCKET;
            b.enabled = true;
            b.save();
            return b.id;
        });
    }
}
