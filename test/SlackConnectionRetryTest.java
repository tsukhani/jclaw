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

import java.time.Duration;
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
 * SDK leaves to its own reconnection.
 */
class SlackConnectionRetryTest extends FunctionalTest {

    private static final String FIRST_WAIT = "channels.reconnect.firstWaitMs";
    private static final String OPEN = "apps.connections.open";
    private static final String OPENED = "{\"ok\":true,\"url\":\"ws://127.0.0.1:1/\"}";

    private SlackWebApiStandIn slack;
    private Object savedFirstWait;
    private String appToken;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        SlackSocketModeRunner.stop();
        slack = new SlackWebApiStandIn();
        appToken = slack.install("xapp" + "-jf1547-" + System.nanoTime());
        savedFirstWait = Play.configuration.get(FIRST_WAIT);
        firstWait(50);
    }

    @AfterEach
    void teardown() throws Exception {
        SlackSocketModeRunner.stop();
        slack.close();
        if (savedFirstWait == null) Play.configuration.remove(FIRST_WAIT);
        else Play.configuration.put(FIRST_WAIT, savedFirstWait);
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
    }

    @Test
    void aConnectionThatFailsAtBootIsOpenedLaterWithNoSaveAndNoRestart() {
        var id = seed("slack-retry");
        failingWith("internal_error", 3);

        SlackSocketModeRunner.reconcile();
        assertEquals(Set.of(), SlackSocketModeRunner.activeBindingIds());

        awaitActive(id);
        assertEquals(4, opens());
    }

    @Test
    void aTokenSlackRefusesIsNotTriedAgainAndTheBindingSaysSo() {
        var id = seed("slack-refused");
        failingWith("invalid_auth", Integer.MAX_VALUE);

        var logged = EventLogger.captureForTest(() -> {
            SlackSocketModeRunner.reconcile();
            // Its retry, had it one, would come 50 ms later.
            AwaitFixture.await().during(Duration.ofMillis(500)).until(() -> opens() == 1);
        });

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
        var id = seed("slack-off");
        firstWait(200);
        failingWith("internal_error", 1);
        SlackSocketModeRunner.reconcile();

        Tx.run(() -> {
            SlackBinding b = SlackBinding.findById(id);
            b.enabled = false;
            b.save();
        });

        AwaitFixture.await().during(Duration.ofMillis(600)).until(() -> opens() == 1);
        assertEquals(Set.of(), SlackSocketModeRunner.activeBindingIds());
    }

    @Test
    void aStopDuringAWaitStartsNothing() {
        firstWait(200);
        seed("slack-stop-wait");
        failingWith("internal_error", 1);
        SlackSocketModeRunner.reconcile();

        SlackSocketModeRunner.stop();

        AwaitFixture.await().during(Duration.ofMillis(800)).until(() -> opens() == 1);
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
            slack.answering(OPEN, fails ? "{\"ok\":false,\"error\":\"" + error + "\"}" : OPENED);
            if (!fails) beforeOpening.run();
        });
    }

    private int opens() {
        return Collections.frequency(slack.methods(), OPEN);
    }

    private static void awaitActive(Long id) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(Set.of(id), SlackSocketModeRunner.activeBindingIds()));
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
