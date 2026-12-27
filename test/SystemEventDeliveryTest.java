import channels.Channel.SendResult;
import channels.ChannelTransport;
import channels.SlackChannel;
import channels.SlackChannel.DeliveryOutcome;
import channels.SlackChannel.DeliverySender;
import channels.SlackWebApi;
import channels.SlackWebApi.ChannelResolution;
import channels.SlackWebApi.DmOpener;
import channels.TelegramChannel;
import channels.WhatsAppCobaltChannel;
import channels.WhatsAppCobaltChannel.TextSender;
import channels.WhatsAppCobaltRunner;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Message;
import models.SlackBinding;
import models.TelegramBinding;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.InboundRecoverySweep;
import services.InboundRecoverySweep.Told;
import services.NotificationBus;
import services.RestartService;
import services.SystemEventDelivery;
import services.SystemEventDelivery.Outcome;
import services.SystemEventDelivery.Result;
import services.SystemEvents;
import services.SystemEvents.Kind;
import services.SystemEvents.SystemEvent;
import services.Tx;
import services.UpgradeService;
import services.database.DatabaseService;
import utils.AppClock;
import utils.RestartNarrator;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * JF-351: once JClaw is back after a hand-off that stopped it, the operator's own direct messages, and the
 * conversation that asked, are told what stopped it, when it went down and came back, and how it ended. Each is marked
 * told once its own send succeeded, and a failed send is retried three times before it is given up.
 */
class SystemEventDeliveryTest extends UnitTest {

    private static final Instant HANDED_OFF = Instant.parse("2030-01-01T00:00:00Z");
    private static final Instant STOPPED = HANDED_OFF.plusSeconds(2);
    private static final Instant BACK = HANDED_OFF.plusSeconds(30);
    private static final ZoneId KUALA_LUMPUR = ZoneId.of("Asia/Kuala_Lumpur");
    private static final String SUCCEEDED = "The restart took 30 seconds in all and succeeded.";

    private record Sent(String chatId, String text) {}

    /** A WhatsApp Web send, as it reaches the binding's Cobalt socket. */
    private record WhatsAppSent(Long bindingId, String peerId, String text) {}

    private static final String UNDELIVERED =
            "The notice that JClaw is back was not delivered to the operator's direct message after 4 attempts";

    private static final Field SENDER_FIELD;
    private static final Field DM_OPENER_FIELD;
    private static final Field WHATSAPP_SENDER_FIELD;
    private static final Field HELD_FIELD;
    static {
        try {
            SENDER_FIELD = SlackChannel.class.getDeclaredField("deliverySender");
            SENDER_FIELD.setAccessible(true);
            DM_OPENER_FIELD = SlackWebApi.class.getDeclaredField("dmOpener");
            DM_OPENER_FIELD.setAccessible(true);
            WHATSAPP_SENDER_FIELD = WhatsAppCobaltChannel.class.getDeclaredField("textSender");
            WHATSAPP_SENDER_FIELD.setAccessible(true);
            HELD_FIELD = WhatsAppCobaltRunner.class.getDeclaredField("HELD");
            HELD_FIELD.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException(e);
        }
    }

    private @Nullable Object originalSender;
    private @Nullable Object originalWhatsAppSender;
    private final List<String> slackSent = new CopyOnWriteArrayList<>();
    private volatile DeliveryOutcome slackOutcome = DeliveryOutcome.delivered();
    private final List<WhatsAppSent> whatsAppSent = new CopyOnWriteArrayList<>();
    private volatile SendResult whatsAppResult = SendResult.OK;
    private final List<Long> conversationIds = new ArrayList<>();

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        // An earlier class in this JVM may have published one.
        SystemEventDelivery.forgetPublishedForTest();
        ConfigService.set("app.timezone", KUALA_LUMPUR.getId());
        clearFiles();
        originalSender = SENDER_FIELD.get(null);
        SENDER_FIELD.set(null, (DeliverySender) (token, target, text) -> {
            slackSent.add(token + " -> " + target + ": " + text);
            return slackOutcome;
        });
        originalWhatsAppSender = WHATSAPP_SENDER_FIELD.get(null);
        WHATSAPP_SENDER_FIELD.set(null, (TextSender) (bindingId, peerId, text) -> {
            whatsAppSent.add(new WhatsAppSent(bindingId, peerId, text));
            return whatsAppResult;
        });
    }

    @AfterEach
    void teardown() throws Exception {
        SENDER_FIELD.set(null, originalSender);
        WHATSAPP_SENDER_FIELD.set(null, originalWhatsAppSender);
        SystemEventDelivery.pauseForTest = null;
        SystemEventDelivery.forgetPublishedForTest();
        conversationIds.forEach(ConversationQueue::forgetForTest);
        ConfigService.delete("app.timezone");
        clearFiles();
    }

    // --- what the notice says ---

    @Test
    void theNoticeSaysWhatStoppedJClawWhoAskedWhenItWentDownAndCameBackAndHowItEnded() {
        var restart = new SystemEvent("r", Kind.RESTART, HANDED_OFF, "main", 42L, null, STOPPED, null, List.of(),
                null, null);
        var succeeded = new Result(Outcome.SUCCEEDED, SUCCEEDED);

        assertEquals("JClaw is back after the restart you asked for. It went down at 08:00:02 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). The restart took 30 seconds in all and succeeded.",
                SystemEventDelivery.notice(restart, succeeded, BACK, KUALA_LUMPUR, true));
        assertEquals("JClaw is back after the restart agent main asked for. It went down at 08:00:02 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). The restart took 30 seconds in all and succeeded.",
                SystemEventDelivery.notice(restart, succeeded, BACK, KUALA_LUMPUR, false));
    }

    @Test
    void aNoticeThatCrossesMidnightGivesBothDatesAndNamesTheOperatorsOwnRequestAsTheirs() {
        var upgrade = new SystemEvent("u", Kind.UPGRADE, Instant.parse("2030-01-01T15:59:50Z"), null, null, "1.0.40",
                null, null, List.of(), null, null);

        assertEquals("JClaw is back after the upgrade you asked for. It went down at 2030-01-01 23:59:50 and was back "
                + "at 2030-01-02 00:00:20 (Asia/Kuala_Lumpur). Upgraded to 1.0.40.",
                SystemEventDelivery.notice(upgrade, new Result(Outcome.SUCCEEDED, "Upgraded to 1.0.40."),
                        Instant.parse("2030-01-01T16:00:20Z"), KUALA_LUMPUR, false));
    }

    @Test
    void eachDatabaseHandOffIsNamedForWhatItDid() {
        var result = new Result(Outcome.UNRECORDED, "No result was recorded for it.");

        assertEquals(List.of("JClaw is back after the database restore you asked for.",
                        "JClaw is back after the database repair you asked for.",
                        "JClaw is back after the database compaction you asked for."),
                List.of(Kind.RESTORE, Kind.REPAIR, Kind.COMPACT).stream()
                        .map(kind -> SystemEventDelivery.notice(new SystemEvent("d", kind, HANDED_OFF, null, null, null,
                                null, null, List.of(), null, null), result, BACK, ZoneOffset.UTC, false))
                        .map(notice -> notice.substring(0, notice.indexOf(" It went down")))
                        .toList());
    }

    // --- how the hand-off ended ---

    @Test
    void aRestartsResultIsWhatItsStatusFileSaysAndAnEarlierRestartsIsNone() throws IOException {
        var restart = event(Kind.RESTART);

        assertEquals(new Result(Outcome.UNRECORDED, "No result was recorded for it."),
                SystemEventDelivery.resultOf(restart, BACK), "no status file: a dev-mode restart writes none");
        writeRestartStatus(HANDED_OFF.minusSeconds(1), "done", "");
        assertEquals(new Result(Outcome.UNRECORDED, "No result was recorded for it."),
                SystemEventDelivery.resultOf(restart, BACK), "a restart that began before this hand-off is another's");
        writeRestartStatus(HANDED_OFF, "running", "");
        assertEquals(new Result(Outcome.PENDING, ""), SystemEventDelivery.resultOf(restart, BACK));
        writeRestartStatus(HANDED_OFF.plusSeconds(2), "done", "");
        assertEquals(new Result(Outcome.SUCCEEDED, "The restart succeeded."), SystemEventDelivery.resultOf(restart, BACK));
        writeRestartStatus(HANDED_OFF.plusSeconds(2), "failed", "JClaw did not answer within 120 s");
        assertEquals(new Result(Outcome.FAILED, "The restart failed: JClaw did not answer within 120 s."),
                SystemEventDelivery.resultOf(restart, BACK));
    }

    @Test
    void aRestartsTimeIsTheOneItsProgressReportAddsUpTo() throws IOException {
        var start = HANDED_OFF.getEpochSecond();
        write(RestartService.statusFile(), """
                {"startedAt":%d,"state":"done","reason":"","finishedAt":%d,"phases":[
                {"id":"stop","label":"Stopping JClaw","start":%d,"end":%d},
                {"id":"start","label":"Starting JClaw","start":%d,"end":%d}]}""".formatted(
                start, start + 15, start, start + 9, start + 9, start + 15));

        var report = RestartNarrator.readProgress(RestartService.statusFile(), start + 60).orElseThrow();
        assertEquals(List.of(9L, 6L), report.steps().stream().map(RestartNarrator.Step::seconds).toList());
        assertEquals(new Result(Outcome.SUCCEEDED, "The restart took 15 seconds in all and succeeded."),
                SystemEventDelivery.resultOf(event(Kind.RESTART), BACK));
    }

    @Test
    void aRestartWhoseRecordGivesNoTimeOnlySaysItSucceeded() throws IOException {
        var restart = event(Kind.RESTART);
        var start = HANDED_OFF.getEpochSecond();
        var sentences = new LinkedHashMap<Long, String>();
        for (var finishedAt : List.of(0L, start - 1, start, start + 1)) {
            write(RestartService.statusFile(), """
                    {"startedAt":%d,"state":"done","reason":"","finishedAt":%d,"phases":[]}""".formatted(start, finishedAt));
            sentences.put(finishedAt, SystemEventDelivery.resultOf(restart, BACK).text());
        }

        assertEquals(Map.of(0L, "The restart succeeded.", start - 1, "The restart succeeded.",
                start, "The restart succeeded.", start + 1, "The restart took 1 second in all and succeeded."), sentences);
    }

    @Test
    void aRestartThatBeganOnlyOnceJClawWasDownIsAnotherAndItsTimeIsNotGiven() throws IOException {
        var restart = new SystemEvent("r", Kind.RESTART, HANDED_OFF, "main", 42L, null, STOPPED, null, List.of(),
                null, null);

        writeRestartStatus(STOPPED, "done", "");
        assertEquals("The restart took 28 seconds in all and succeeded.", SystemEventDelivery.resultOf(restart, BACK).text());
        writeRestartStatus(STOPPED.plusSeconds(1), "done", "");
        assertEquals("The restart succeeded.", SystemEventDelivery.resultOf(restart, BACK).text());
    }

    @Test
    void anUpgradesResultIsWhatJclawShRecordedForThatUpgrade() throws IOException {
        var upgrade = event(Kind.UPGRADE);

        writeUpgradeStatus("done", "Upgraded to 1.0.40.", "2030-01-01T00:00:00Z");
        assertEquals(new Result(Outcome.SUCCEEDED, "Upgraded to 1.0.40."), SystemEventDelivery.resultOf(upgrade, BACK));
        writeUpgradeStatus("rolled-back", "Upgrade to 1.0.40 failed; rolled back to 1.0.39.", "2030-01-01T00:00:01Z");
        assertEquals(new Result(Outcome.FAILED, "Upgrade to 1.0.40 failed; rolled back to 1.0.39."),
                SystemEventDelivery.resultOf(upgrade, BACK));
        // "started": the new release has answered and the upgrade has yet to confirm it.
        for (var phase : List.of("starting", "started")) {
            writeUpgradeStatus(phase, "Starting 1.0.40…", "2030-01-01T00:00:01Z");
            assertEquals(new Result(Outcome.PENDING, ""), SystemEventDelivery.resultOf(upgrade, BACK), phase);
        }
        writeUpgradeStatus("done", "Upgraded to 1.0.39.", "2029-12-31T23:59:59Z");
        assertEquals(new Result(Outcome.UNRECORDED, "No result was recorded for it."),
                SystemEventDelivery.resultOf(upgrade, BACK), "an earlier upgrade's result");
    }

    @Test
    void aDatabaseHandOffsResultMustBeItsOwnOperation() throws IOException {
        writeDatabaseStatus("restore", "done", "Restored from jclaw-20291231T235900Z.zip");
        assertEquals(new Result(Outcome.SUCCEEDED, "Restored from jclaw-20291231T235900Z.zip."),
                SystemEventDelivery.resultOf(event(Kind.RESTORE), BACK));
        assertEquals(new Result(Outcome.UNRECORDED, "No result was recorded for it."),
                SystemEventDelivery.resultOf(event(Kind.REPAIR), BACK), "the restore's result is not the repair's");

        writeDatabaseStatus("compact", "failed",
                "Compaction failed; the database file is unchanged — see logs/database.log");
        assertEquals(new Result(Outcome.FAILED,
                        "Compaction failed; the database file is unchanged — see logs/database.log."),
                SystemEventDelivery.resultOf(event(Kind.COMPACT), BACK));

        writeDatabaseStatus("repair", "starting", "Starting JClaw…");
        assertEquals(new Result(Outcome.PENDING, ""), SystemEventDelivery.resultOf(event(Kind.REPAIR), BACK));
    }

    // --- where it goes ---

    @Test
    void theOperatorIsToldOnlyInTheOwnerDirectMessageOfEachEnabledBindingThatNamesOne() throws Exception {
        var token = "351-tg-" + UUID.randomUUID();
        var disabledToken = "351-tg-disabled-" + UUID.randomUUID();
        bindTelegram(agent("tg-owner"), token, "111", true);
        bindTelegram(agent("tg-disabled"), disabledToken, "333", false);
        bindSlack(agent("slack-owner"), "xoxb-351-owner", "U444");
        bindSlack(agent("slack-no-owner"), "xoxb-351-no-owner", null);
        var whatsAppOwner = agent("wa-owner");
        var pairedOnly = agent("wa-paired-only");
        var cloud = agent("wa-cloud");
        var ownerBinding = bindWhatsApp(whatsAppOwner, WhatsAppTransport.WHATSAPP_WEB, "+60 12-345 6789", null);
        // The paired account is the agent's own number.
        var pairedOnlyBinding = bindWhatsApp(pairedOnly, WhatsAppTransport.WHATSAPP_WEB, null, null);
        // An owner number left on a Cloud API binding is not read: its default target may be a customer.
        var cloudBinding = bindWhatsApp(cloud, WhatsAppTransport.CLOUD_API, "+60 19-888 7777", "60999000111");
        var whatsAppAgents = Set.of(whatsAppOwner.name, pairedOnly.name, cloud.name);
        var restart = recordAt(HANDED_OFF, Kind.RESTART, null, null);

        List<Sent> sent;
        List<Integer> heldAtDelivery;
        List<EventLogger.Captured> whatsAppEvents;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            TelegramChannel.installForTest(disabledToken, telegram.telegramUrl());
            var held = new ArrayList<Integer>();
            whatsAppEvents = EventLogger.captureMatchingForTest(
                    e -> e.agentId() != null && whatsAppAgents.contains(e.agentId()) && e.category().equals("restart"),
                    _ -> {
                        deliverAt(BACK, restart, null, null);
                        // Every send but WhatsApp Web's has run by now; those wait for their session to log in.
                        held.addAll(Stream.of(ownerBinding, pairedOnlyBinding, cloudBinding)
                                .map(binding -> heldSends(binding.id)).toList());
                        assertEquals(List.of(), whatsAppSent, "held until the WhatsApp Web session logs in");
                        List.of(ownerBinding, pairedOnlyBinding, cloudBinding)
                                .forEach(binding -> WhatsAppCobaltRunner.sessionConnected(binding.id));
                        awaitSize(whatsAppSent, held.stream().mapToInt(Integer::intValue).sum());
                    });
            heldAtDelivery = held;
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
            TelegramChannel.clearForTest(disabledToken);
        }

        var notice = "JClaw is back after the restart you asked for. It went down at 08:00:00 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). No result was recorded for it.";
        assertEquals(List.of(new Sent("111", notice)), sent);
        assertEquals(List.of("xoxb-351-owner -> U444: " + notice), slackSent);
        assertEquals(List.of(1, 0, 0), heldAtDelivery, "one send held, on the owner's binding");
        assertEquals(List.of(new WhatsAppSent(ownerBinding.id, "60123456789@s.whatsapp.net", notice)), whatsAppSent);
        assertEquals(List.of(), whatsAppEvents, "no WhatsApp send was refused or given up");
    }

    @Test
    void anOwnerDirectMessageTheChannelKeepsRefusingIsTriedFourTimesThenGivenUpForThatOwnerAlone() throws Exception {
        var slackAgent = agent("slack-refused");
        bindSlack(slackAgent, "xoxb-351-refused", "U444");
        var whatsAppAgent = agent("wa-refused");
        var binding = bindWhatsApp(whatsAppAgent, WhatsAppTransport.WHATSAPP_WEB, "+60 12-345 6789", null);
        var telegramAgent = agent("tg-told");
        var token = "351-tg-" + UUID.randomUUID();
        bindTelegram(telegramAgent, token, "111", true);
        slackOutcome = DeliveryOutcome.failed("channel_not_found");
        whatsAppResult = SendResult.REJECTED;
        SystemEventDelivery.pauseForTest = Duration.ofMillis(1);
        var restart = recordAt(HANDED_OFF, Kind.RESTART, null, null);
        var agents = Set.of(slackAgent.name, whatsAppAgent.name);

        List<EventLogger.Captured> undelivered;
        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            undelivered = EventLogger.captureMatchingForTest(
                    e -> e.agentId() != null && agents.contains(e.agentId()) && e.level().equals("WARN"),
                    seen -> {
                        deliverAt(BACK, restart, null, null);
                        // Each WhatsApp Web attempt waits for the session to log in again.
                        AwaitFixture.await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(5))
                                .untilAsserted(() -> {
                                    WhatsAppCobaltRunner.sessionConnected(binding.id);
                                    assertTrue(seen.size() >= 2, "both owners given up, saw " + seen);
                                });
                    });
            awaitDelivered(restart);
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        var notice = "JClaw is back after the restart you asked for. It went down at 08:00:00 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). No result was recorded for it.";
        assertEquals(List.of(new Sent("111", notice)), sent);
        assertEquals(Collections.nCopies(4, "xoxb-351-refused -> U444: " + notice), slackSent);
        assertEquals(Collections.nCopies(4, new WhatsAppSent(binding.id, "60123456789@s.whatsapp.net", notice)),
                whatsAppSent);
        assertEquals(Set.of("WARN slack " + slackAgent.name + " " + UNDELIVERED,
                "WARN whatsapp " + whatsAppAgent.name + " " + UNDELIVERED), Set.copyOf(described(undelivered)));
        assertEquals(2, undelivered.size(), "one warning for each owner given up");
        assertEquals(List.of("telegram:" + telegramAgent.id + ":111"), SystemEvents.allForTest().getFirst().deliveredTo(),
                "only the send that succeeded is marked");
    }

    @Test
    void aDirectMessageRefusedOnceIsSentAgainAndMarkedToldOnlyOnceItsSendSucceeded() throws Exception {
        var slackAgent = agent("slack-retried");
        bindSlack(slackAgent, "xoxb-351-retried", "U444");
        var telegramAgent = agent("tg-at-once");
        var token = "351-tg-" + UUID.randomUUID();
        bindTelegram(telegramAgent, token, "111", true);
        SystemEventDelivery.pauseForTest = Duration.ofMillis(1);
        var retrying = new CountDownLatch(1);
        var letItThrough = new CountDownLatch(1);
        SENDER_FIELD.set(null, (DeliverySender) (botToken, target, text) -> {
            slackSent.add(botToken + " -> " + target + ": " + text);
            if (slackSent.size() == 1) return DeliveryOutcome.failed("ratelimited");
            retrying.countDown();
            awaitLatch(letItThrough);
            return DeliveryOutcome.delivered();
        });
        var restart = recordAt(HANDED_OFF, Kind.RESTART, null, null);
        var telegramKey = "telegram:" + telegramAgent.id + ":111";

        SystemEvent whileRetrying;
        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            deliverAt(BACK, restart, null, null);
            awaitLatch(retrying);
            whileRetrying = SystemEvents.allForTest().getFirst();
            letItThrough.countDown();
            awaitDelivered(restart);
            sent = sentMessages(telegram);
        } finally {
            letItThrough.countDown();
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(telegramKey), whileRetrying.deliveredTo(), "the Slack send has not succeeded yet");
        assertNull(whileRetrying.deliveredAt(), "its delivery goes on while a send is retried");
        var notice = "JClaw is back after the restart you asked for. It went down at 08:00:00 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). No result was recorded for it.";
        assertEquals(List.of(new Sent("111", notice)), sent, "the Telegram owner is told once");
        assertEquals(Collections.nCopies(2, "xoxb-351-retried -> U444: " + notice), slackSent);
        assertEquals(List.of(telegramKey, "slack:" + slackAgent.id + ":U444"),
                SystemEvents.allForTest().getFirst().deliveredTo());
    }

    @Test
    void aSendThatSucceedsOnItsFourthAndLastAttemptIsToldAndNotGivenUp() throws Exception {
        var slackAgent = agent("slack-last");
        bindSlack(slackAgent, "xoxb-351-last", "U444");
        SystemEventDelivery.pauseForTest = Duration.ofMillis(1);
        SENDER_FIELD.set(null, (DeliverySender) (botToken, target, text) -> {
            slackSent.add(botToken + " -> " + target + ": " + text);
            return slackSent.size() < 4 ? DeliveryOutcome.failed("ratelimited") : DeliveryOutcome.delivered();
        });
        var restart = recordAt(HANDED_OFF, Kind.RESTART, null, null);

        var warned = EventLogger.captureMatchingForTest(
                e -> slackAgent.name.equals(e.agentId()) && e.level().equals("WARN"),
                _ -> {
                    deliverAt(BACK, restart, null, null);
                    awaitDelivered(restart);
                });

        assertEquals(4, slackSent.size());
        assertEquals(List.of(), described(warned));
        assertEquals(List.of("slack:" + slackAgent.id + ":U444"), SystemEvents.allForTest().getFirst().deliveredTo());
    }

    @Test
    void aBootThatTakesAnEventAnEarlierBootDiedDeliveringTellsOnlyWhoWasNotToldYet() throws Exception {
        var asking = agent("asker");
        var token = "351-tg-" + UUID.randomUUID();
        bindTelegram(asking, token, "111", true);
        var slackAgent = agent("slack-stuck");
        bindSlack(slackAgent, "xoxb-351-stuck", "U444");
        var web = conversation(asking, "web", "admin", "restart JClaw");
        recordAt(HANDED_OFF, Kind.RESTART, asking.name, web.id);
        SystemEvents.markStopped(STOPPED, HANDED_OFF);
        writeRestartStatus(HANDED_OFF, "done", "");
        // The first boot's Slack send never returns, as if that boot died before marking it.
        var stuck = new CountDownLatch(1);
        var firstSendReached = new CountDownLatch(1);
        SENDER_FIELD.set(null, (DeliverySender) (botToken, target, text) -> {
            slackSent.add(botToken + " -> " + target + ": " + text);
            if (slackSent.size() == 1) {
                firstSendReached.countDown();
                awaitLatch(stuck);
            }
            return DeliveryOutcome.delivered();
        });
        var later = BACK.plusSeconds(60);

        SystemEvent afterFirstBoot;
        List<Sent> sent;
        Thread first = null;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            var firstBoot = SystemEvents.claim(BACK, 1L).getFirst();
            var firstHold = hold(web);
            first = Thread.ofVirtual().start(() -> deliverAt(BACK, firstBoot, firstHold, null));
            awaitLatch(firstSendReached);
            AwaitFixture.awaitIdle(web.id);
            afterFirstBoot = SystemEvents.allForTest().getFirst();

            var secondBoot = SystemEvents.claim(later, 2L).getFirst();
            deliverAt(later, secondBoot, hold(web), null);
            AwaitFixture.awaitIdle(web.id);
            sent = sentMessages(telegram);
        } finally {
            stuck.countDown();
            // Its stuck send ends now, and it publishes after it: done before the next test reads what was published.
            if (first != null) assertTrue(first.join(Duration.ofSeconds(15)));
            TelegramChannel.clearForTest(token);
        }

        var askerNotice = "JClaw is back after the restart you asked for. It went down at 08:00:02 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). The restart took 30 seconds in all and succeeded.";
        var ownerNotice = "JClaw is back after the restart agent " + asking.name + " asked for. It went down at "
                + "08:00:02 and was back at %s (Asia/Kuala_Lumpur). The restart took 30 seconds in all and succeeded.";
        assertEquals(List.of("conversation:" + web.id, "telegram:" + asking.id + ":111"), afterFirstBoot.deliveredTo());
        assertNull(afterFirstBoot.deliveredAt());
        assertEquals(List.of("restart JClaw", askerNotice), contents(web), "the asker is not told again");
        assertEquals(List.of(new Sent("111", ownerNotice.formatted("08:00:30"))), sent,
                "the Telegram owner is not told again");
        assertEquals(List.of("xoxb-351-stuck -> U444: " + ownerNotice.formatted("08:00:30"),
                "xoxb-351-stuck -> U444: " + ownerNotice.formatted("08:01:30")), slackSent);
        var ended = SystemEvents.allForTest().getFirst();
        assertEquals(List.of("conversation:" + web.id, "telegram:" + asking.id + ":111", "slack:" + slackAgent.id
                + ":U444"), ended.deliveredTo());
        assertEquals(later, ended.deliveredAt());
    }

    @Test
    void aWhatsAppAskerIsToldInItsOwnConversationAndItsOwnerIsNotToldAgainThere() throws Exception {
        var asking = agent("wa-asker");
        var binding = bindWhatsApp(asking, WhatsAppTransport.WHATSAPP_WEB, "+60 12-345 6789", null);
        var asker = conversation(asking, "whatsapp", "60123456789@s.whatsapp.net", "restart JClaw");
        var restart = recordAt(HANDED_OFF, Kind.RESTART, asking.name, asker.id);
        writeRestartStatus(HANDED_OFF, "done", "");
        var held = hold(asker);

        deliverAt(BACK, restart, held, null);
        int heldAtDelivery = heldSends(binding.id);
        WhatsAppCobaltRunner.sessionConnected(binding.id);
        awaitSize(whatsAppSent, heldAtDelivery);
        AwaitFixture.awaitIdle(asker.id);

        var notice = "JClaw is back after the restart you asked for. It went down at 08:00:00 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). The restart took 30 seconds in all and succeeded.";
        assertEquals(1, heldAtDelivery, "the asker's notice alone, since its conversation is the owner's DM");
        assertEquals(List.of(new WhatsAppSent(binding.id, "60123456789@s.whatsapp.net", notice)), whatsAppSent);
        assertEquals(List.of("restart JClaw", notice), contents(asker));
    }

    @Test
    void theOwnersDirectMessageIsSkippedOnlyWhereTheAskerWasAlreadyTold() throws Exception {
        long agentId = 7L;
        var telegramAsker = new Told("telegram", "111", agentId);
        assertTrue(SystemEventDelivery.isToldAsker("telegram", "111", agentId, null, telegramAsker));
        assertFalse(SystemEventDelivery.isToldAsker("telegram", "111", 8L, null, telegramAsker), "another agent's bot");
        assertFalse(SystemEventDelivery.isToldAsker("telegram", "222", agentId, null, telegramAsker), "another chat");
        assertFalse(SystemEventDelivery.isToldAsker("telegram", "111", agentId, null, new Told("web", "111", agentId)));
        assertFalse(SystemEventDelivery.isToldAsker("telegram", "111", agentId, null, new Told("telegram", null, agentId)));

        var ownerJid = "60123456789@s.whatsapp.net";
        assertTrue(SystemEventDelivery.isToldAsker("whatsapp", ownerJid, agentId, null,
                new Told("whatsapp", ownerJid, agentId)));
        assertFalse(SystemEventDelivery.isToldAsker("whatsapp", ownerJid, agentId, null,
                new Told("whatsapp", "60123456789@g.us", agentId)), "a group is never the owner's DM");
        assertFalse(SystemEventDelivery.isToldAsker("whatsapp", ownerJid, agentId, null,
                new Told("whatsapp", "60123456780@s.whatsapp.net", agentId)));

        var original = DM_OPENER_FIELD.get(null);
        var opened = new CopyOnWriteArrayList<String>();
        try {
            // The DM channel Slack opens for the owner's user id; tokens are fresh because resolution is cached.
            DM_OPENER_FIELD.set(null, (DmOpener) (_, userId) -> {
                opened.add(userId);
                return new ChannelResolution("D0OWNERDM", null);
            });
            assertTrue(SystemEventDelivery.isToldAsker("slack", "U0OWNER44", agentId, "xoxb-351-" + UUID.randomUUID(),
                    new Told("slack", "D0OWNERDM", agentId)));
            assertFalse(SystemEventDelivery.isToldAsker("slack", "U0OWNER44", agentId, "xoxb-351-" + UUID.randomUUID(),
                    new Told("slack", "D0OTHERDM", agentId)), "another user's DM");
            assertFalse(SystemEventDelivery.isToldAsker("slack", "U0OWNER44", agentId, "xoxb-351-" + UUID.randomUUID(),
                    new Told("slack", "C0CHANNEL", agentId)), "a channel is never the owner's DM");
        } finally {
            DM_OPENER_FIELD.set(null, original);
        }
        assertEquals(List.of("U0OWNER44", "U0OWNER44"), opened, "a channel asker opens no DM to compare with");
    }

    @Test
    void aButtonRestartTellsEachOwnerButNoGuestOrGroupAndPublishesTheEvent() throws Exception {
        var telegramAgent = agent("tg");
        var token = "351-tg-" + UUID.randomUUID();
        bindTelegram(telegramAgent, token, "111", true);
        var guest = conversation(telegramAgent, "telegram", "222", "hello?");
        var group = conversation(telegramAgent, "telegram", "-100500", "anyone there?");
        bindSlack(agent("slack"), "xoxb-351-button", "U444");
        recordAt(HANDED_OFF, Kind.RESTART, null, null);
        SystemEvents.markStopped(STOPPED, HANDED_OFF);
        // As the boot claims it, with the time the shutdown stamped.
        var restart = SystemEvents.claim(BACK, 1L).getFirst();
        writeRestartStatus(HANDED_OFF, "done", "");
        var published = new CopyOnWriteArrayList<Map<String, Object>>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_SYSTEM_BACK.equals(type)) published.add(data);
        });

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            deliverAt(BACK, restart, null, null);
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
            unsubscribe.run();
        }

        var notice = "JClaw is back after the restart you asked for. It went down at 08:00:02 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). The restart took 30 seconds in all and succeeded.";
        assertEquals(List.of(new Sent("111", notice)), sent);
        assertEquals(List.of("xoxb-351-button -> U444: " + notice), slackSent);
        assertEquals(List.of("hello?"), contents(guest));
        assertEquals(List.of("anyone there?"), contents(group));
        var expected = new LinkedHashMap<String, Object>();
        expected.put("id", restart.id());
        expected.put("kind", "restart");
        expected.put("requestedBy", "the operator");
        expected.put("occurredAt", "2030-01-01T00:00:00Z");
        expected.put("downAt", "2030-01-01T00:00:02Z");
        expected.put("backAt", "2030-01-01T00:00:30Z");
        expected.put("outcome", "succeeded");
        expected.put("result", SUCCEEDED);
        expected.put("notice", notice);
        assertEquals(List.of(expected), published);
        assertEquals(BACK, SystemEvents.allForTest().getFirst().deliveredAt());
    }

    @Test
    void aTabThatConnectsWithinTenMinutesOfTheNoticeIsServedItAndOneThatConnectsLaterIsNot() throws Exception {
        assertNull(SystemEventDelivery.recentNotice(BACK), "nothing was published");
        var upgrade = recordAt(HANDED_OFF, Kind.UPGRADE, null, null, "1.0.40");
        writeUpgradeStatus("done", "Upgraded to 1.0.40.", "2030-01-01T00:00:01Z");
        var published = new CopyOnWriteArrayList<Map<String, Object>>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_SYSTEM_BACK.equals(type)) published.add(data);
        });

        try {
            deliverAt(BACK, upgrade, null, null);
        } finally {
            unsubscribe.run();
        }

        assertEquals(1, published.size());
        assertEquals(published.getFirst(), SystemEventDelivery.recentNotice(BACK.plus(Duration.ofMinutes(10))));
        assertNull(SystemEventDelivery.recentNotice(BACK.plus(Duration.ofMinutes(10)).plusMillis(1)));
    }

    @Test
    void theWebTabsNoticeIsOutWhileTheOperatorsDirectMessageIsStillBeingSent() throws Exception {
        var slackAgent = agent("slack");
        bindSlack(slackAgent, "xoxb-1195-slow", "U555");
        recordAt(HANDED_OFF, Kind.RESTART, null, null);
        SystemEvents.markStopped(STOPPED, HANDED_OFF);
        var restart = SystemEvents.claim(BACK, 1L).getFirst();
        writeRestartStatus(HANDED_OFF, "done", "");
        var sending = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        SENDER_FIELD.set(null, (DeliverySender) (token, target, text) -> {
            sending.countDown();
            try {
                release.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            slackSent.add(token + " -> " + target + ": " + text);
            return DeliveryOutcome.delivered();
        });
        var published = new CopyOnWriteArrayList<Map<String, Object>>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_SYSTEM_BACK.equals(type)) published.add(data);
        });

        List<Map<String, Object>> publishedWhileSending;
        @Nullable Map<String, Object> servedWhileSending;
        Thread sends = null;
        try {
            sends = startDeliveryAt(BACK, restart, null, null);
            assertTrue(sending.await(15, TimeUnit.SECONDS), "the direct message's send started");
            publishedWhileSending = List.copyOf(published);
            servedWhileSending = SystemEventDelivery.recentNotice(BACK);
        } finally {
            release.countDown();
            awaitEnded(sends);
            unsubscribe.run();
        }

        var notice = "JClaw is back after the restart you asked for. It went down at 08:00:02 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). The restart took 30 seconds in all and succeeded.";
        assertEquals(1, publishedWhileSending.size(), "system.back went out before the direct message was sent");
        assertEquals(notice, publishedWhileSending.getFirst().get("notice"));
        assertEquals(publishedWhileSending.getFirst(), servedWhileSending, "a tab connecting meanwhile is served it");
        assertEquals(publishedWhileSending, published, "it went out once");
        assertEquals(List.of("xoxb-1195-slow -> U555: " + notice), slackSent);
        assertEquals(List.of("slack:" + slackAgent.id + ":U555"), SystemEvents.allForTest().getFirst().deliveredTo());
    }

    @Test
    void anEventAlreadyToldIsNotToldAgain() throws Exception {
        var telegramAgent = agent("tg");
        var token = "351-tg-" + UUID.randomUUID();
        bindTelegram(telegramAgent, token, "111", true);
        var restart = recordAt(HANDED_OFF, Kind.RESTART, null, null);
        writeRestartStatus(HANDED_OFF, "failed", "the backend never answered");

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            deliverAt(BACK, restart, null, null);
            deliverAt(BACK.plusSeconds(60), restart, null, null);
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(new Sent("111", "JClaw is back after the restart you asked for. It went down at "
                + "08:00:00 and was back at 08:00:30 (Asia/Kuala_Lumpur). The restart failed: the backend never "
                + "answered.")), sent);
    }

    @Test
    void aHandOffWhoseJvmRanOnForOverAnHourTellsNobodyAndOneThatStoppedWithinTheHourIsTold() throws Exception {
        var telegramAgent = agent("tg");
        var token = "351-tg-" + UUID.randomUUID();
        bindTelegram(telegramAgent, token, "111", true);
        var later = HANDED_OFF.plus(Duration.ofMinutes(10));
        recordAt(HANDED_OFF, Kind.RESTART, null, null);
        SystemEvents.markStopped(HANDED_OFF.plus(Duration.ofHours(1)).plusSeconds(1), HANDED_OFF);
        recordAt(later, Kind.RESTART, null, null);
        SystemEvents.markStopped(later.plus(Duration.ofHours(1)), later);
        var stale = SystemEvents.allForTest().getFirst();
        var lastChance = SystemEvents.allForTest().get(1);

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            deliverAt(HANDED_OFF.plus(Duration.ofHours(2)), stale, null, null);
            deliverAt(later.plus(Duration.ofHours(1)).plusSeconds(30), lastChance, null, null);
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(new Sent("111", "JClaw is back after the restart you asked for. It went down at "
                + "09:10:00 and was back at 09:10:30 (Asia/Kuala_Lumpur). No result was recorded for it.")), sent);
        assertEquals(List.of(true, true), SystemEvents.allForTest().stream().map(e -> e.deliveredAt() != null).toList(),
                "the stale one is marked too, so no later boot tells it");
    }

    @Test
    void afterAHardStopAHandOffTheDatabaseOutlivedByOverAnHourTellsNobodyAndOneWithinTheHourIsTold() throws Exception {
        var telegramAgent = agent("tg");
        var token = "351-tg-" + UUID.randomUUID();
        bindTelegram(telegramAgent, token, "111", true);
        var later = HANDED_OFF.plus(Duration.ofMinutes(10));
        // Neither was stamped by a shutdown: a helper that failed left JClaw up, and a kill or power loss ended it.
        var stale = recordAt(HANDED_OFF, Kind.RESTART, null, null);
        var lastChance = recordAt(later, Kind.RESTART, null, null);

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            deliverAt(HANDED_OFF.plus(Duration.ofHours(2)), stale, null,
                    HANDED_OFF.plus(Duration.ofHours(1)).plusMillis(1));
            deliverAt(later.plus(Duration.ofHours(1)).plusSeconds(30), lastChance, null, later.plus(Duration.ofHours(1)));
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(new Sent("111", "JClaw is back after the restart you asked for. It went down at "
                + "08:10:00 and was back at 09:10:30 (Asia/Kuala_Lumpur). No result was recorded for it.")), sent);
        assertEquals(List.of(true, true), SystemEvents.allForTest().stream().map(e -> e.deliveredAt() != null).toList(),
                "the stale one is marked too, so no later boot tells it");
    }

    @Test
    void anUpgradesEventOnTheBusCarriesTheVersionItWentTo() throws Exception {
        var upgrade = recordAt(HANDED_OFF, Kind.UPGRADE, null, null, "1.0.40");
        writeUpgradeStatus("done", "Upgraded to 1.0.40.", "2030-01-01T00:00:01Z");
        var published = new CopyOnWriteArrayList<Map<String, Object>>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_SYSTEM_BACK.equals(type)) published.add(data);
        });

        try {
            deliverAt(BACK, upgrade, null, null);
        } finally {
            unsubscribe.run();
        }

        var expected = new LinkedHashMap<String, Object>();
        expected.put("id", upgrade.id());
        expected.put("kind", "upgrade");
        expected.put("requestedBy", "the operator");
        expected.put("detail", "1.0.40");
        expected.put("occurredAt", "2030-01-01T00:00:00Z");
        expected.put("downAt", "2030-01-01T00:00:00Z");
        expected.put("backAt", "2030-01-01T00:00:30Z");
        expected.put("outcome", "succeeded");
        expected.put("result", "Upgraded to 1.0.40.");
        expected.put("notice", "JClaw is back after the upgrade you asked for. It went down at 08:00:00 and was back "
                + "at 08:00:30 (Asia/Kuala_Lumpur). Upgraded to 1.0.40.");
        assertEquals(List.of(expected), published);
    }

    @Test
    void theNewestOfSeveralClaimedEventsIsToldAndTheOthersAreMarkedSuperseded() {
        var first = recordAt(HANDED_OFF, Kind.UPGRADE, null, null);
        var newest = recordAt(HANDED_OFF.plusSeconds(2), Kind.RESTART, "main", 42L);
        var second = recordAt(HANDED_OFF.plusSeconds(1), Kind.RESTART, null, null);

        var told = SystemEventDelivery.newest(SystemEvents.claim(HANDED_OFF.plusSeconds(10), 1L));

        assertEquals(newest.id(), told == null ? null : told.id());
        assertEquals(List.of(first.id() + " superseded by " + newest.id(), newest.id() + " pending",
                        second.id() + " superseded by " + newest.id()),
                SystemEvents.allForTest().stream().map(e -> e.id() + (e.deliveredAt() == null ? " pending"
                        : " superseded by " + e.supersededBy())).toList());
        assertNull(SystemEventDelivery.newest(List.of()));
    }

    @Test
    void anAskerIsHeldWhileTheResultIsPendingAndToldOnceJclawShRecordsIt() throws Exception {
        var asking = agent("asker");
        var web = conversation(asking, "web", "admin", "restart JClaw");
        var restart = recordAt(HANDED_OFF, Kind.RESTART, asking.name, web.id);
        writeRestartStatus(HANDED_OFF, "running", "");

        startDeliveryAt(BACK, restart, hold(web), null);

        assertTrue(ConversationQueue.isBusy(web.id), "the asker is held until its notice is sent");
        assertEquals(List.of("restart JClaw"), contents(web));

        writeRestartStatus(HANDED_OFF, "done", "");
        AwaitFixture.awaitIdle(web.id);

        assertEquals(List.of("restart JClaw", "JClaw is back after the restart you asked for. It went down at "
                + "08:00:00 and was back at 08:00:30 (Asia/Kuala_Lumpur). The restart took 30 seconds in all and succeeded."), contents(web));
    }

    @Test
    void aResultStillPendingWhenTheWaitRunsOutIsToldAsPendingAndTheAskerIsReleased() throws Exception {
        var asking = agent("asker");
        var web = conversation(asking, "web", "admin", "restart JClaw");
        var restart = recordAt(HANDED_OFF, Kind.RESTART, asking.name, web.id);
        writeRestartStatus(HANDED_OFF, "running", "");
        SystemEventDelivery.pauseForTest = Duration.ofMillis(1);
        var published = new CopyOnWriteArrayList<Map<String, Object>>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_SYSTEM_BACK.equals(type)) published.add(data);
        });

        try {
            startDeliveryAt(BACK, restart, hold(web), null);
            AwaitFixture.awaitIdle(web.id);
            awaitSize(published, 1);
        } finally {
            unsubscribe.run();
        }

        var notice = "JClaw is back after the restart you asked for. It went down at 08:00:00 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). Its result was still not recorded 3 minutes later.";
        assertEquals(List.of("restart JClaw", notice), contents(web));
        assertEquals(List.of("pending Its result was still not recorded 3 minutes later."),
                published.stream().map(data -> data.get("outcome") + " " + data.get("result")).toList());
    }

    @Test
    void anInterruptedWaitTellsTheAskerItsResultWasNotRecordedYetAndReleasesIt() throws Exception {
        var asking = agent("asker");
        var web = conversation(asking, "web", "admin", "restart JClaw");
        var restart = recordAt(HANDED_OFF, Kind.RESTART, asking.name, web.id);
        writeRestartStatus(HANDED_OFF, "running", "");

        var waiting = startDeliveryAt(BACK, restart, hold(web), null);
        assertNotNull(waiting);
        // Only while it sleeps between polls: the notice thread reads the database once the wait ends.
        AwaitFixture.await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(5))
                .untilAsserted(() -> assertEquals(Thread.State.TIMED_WAITING, waiting.getState()));
        waiting.interrupt();
        AwaitFixture.awaitIdle(web.id);

        assertEquals(List.of("restart JClaw", "JClaw is back after the restart you asked for. It went down at "
                + "08:00:00 and was back at 08:00:30 (Asia/Kuala_Lumpur). Its result was not recorded yet."),
                contents(web));
    }

    // --- off the boot's thread, which jclaw.sh kills if JClaw does not answer in time ---

    @Test
    void aKnownResultsNoticeGoesOutOnAThreadOfItsOwnSoASendThatBlocksDoesNotHoldTheBoot() throws Exception {
        var slackAgent = agent("slack-blocked");
        bindSlack(slackAgent, "xoxb-351-blocked", "U444");
        var restart = recordAt(HANDED_OFF, Kind.RESTART, null, null);
        writeRestartStatus(HANDED_OFF, "done", "");
        var sending = new CountDownLatch(1);
        var letItThrough = new CountDownLatch(1);
        SENDER_FIELD.set(null, (DeliverySender) (botToken, target, text) -> {
            slackSent.add(botToken + " -> " + target + ": " + text);
            sending.countDown();
            awaitLatch(letItThrough);
            return DeliveryOutcome.delivered();
        });

        var noticeThread = new AtomicReference<Thread>();
        boolean returnedWhileSending;
        SystemEvent whileSending;
        try {
            var booting = Thread.ofVirtual().start(() -> noticeThread.set(startDeliveryAt(BACK, restart, null, null)));
            awaitLatch(sending);
            returnedWhileSending = booting.join(Duration.ofSeconds(10));
            whileSending = SystemEvents.allForTest().getFirst();
        } finally {
            letItThrough.countDown();
        }
        assertTrue(returnedWhileSending, "deliver returned while the operator's send was still blocked");
        awaitEnded(noticeThread.get());

        var notice = "JClaw is back after the restart you asked for. It went down at 08:00:00 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). The restart took 30 seconds in all and succeeded.";
        assertEquals(List.of(), whileSending.deliveredTo(), "nobody is marked told before their send ends");
        assertNull(whileSending.deliveredAt());
        assertEquals(List.of("xoxb-351-blocked -> U444: " + notice), slackSent);
        var ended = SystemEvents.allForTest().getFirst();
        assertEquals(List.of("slack:" + slackAgent.id + ":U444"), ended.deliveredTo());
        assertEquals(BACK, ended.deliveredAt(), "marked delivered once the send ended");
    }

    @Test
    void theAskerStaysHeldUntilItsOwnSendEndsThoughDeliverHasReturned() throws Exception {
        var asking = agent("asker");
        var token = "351-tg-" + UUID.randomUUID();
        bindTelegram(asking, token, "111", true);
        var asker = conversation(asking, "telegram", "111", "restart JClaw");
        var restart = recordAt(HANDED_OFF, Kind.RESTART, asking.name, asker.id);
        writeRestartStatus(HANDED_OFF, "done", "");
        var letItThrough = new CountDownLatch(1);

        boolean heldWhileSending;
        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            telegram.holdNext("sendMessage", letItThrough);
            Thread noticeThread;
            try {
                noticeThread = startDeliveryAt(BACK, restart, hold(asker), null);
                heldWhileSending = ConversationQueue.isBusy(asker.id);
            } finally {
                letItThrough.countDown();
            }
            awaitEnded(noticeThread);
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        var notice = "JClaw is back after the restart you asked for. It went down at 08:00:00 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). The restart took 30 seconds in all and succeeded.";
        assertTrue(heldWhileSending, "the asker is held while its notice is sent");
        assertFalse(ConversationQueue.isBusy(asker.id), "its hold ends once its notice is told");
        assertEquals(List.of(new Sent("111", notice)), sent, "the owner's chat is the asker's, so told once");
        assertEquals(List.of("restart JClaw", notice), contents(asker));
    }

    @Test
    void theAskerOfAHandOffThatDidNotStopJClawGetsItsInterruptNoteOnAThreadOfItsOwn() throws Exception {
        var asking = agent("asker");
        var token = "351-tg-" + UUID.randomUUID();
        bindTelegram(asking, token, "111", true);
        var asker = conversation(asking, "telegram", "111", "restart JClaw");
        recordAt(HANDED_OFF, Kind.RESTART, asking.name, asker.id);
        SystemEvents.markStopped(HANDED_OFF.plus(Duration.ofHours(1)).plusSeconds(1), HANDED_OFF);
        var stale = SystemEvents.allForTest().getFirst();
        var back = HANDED_OFF.plus(Duration.ofHours(2));
        var letItThrough = new CountDownLatch(1);

        boolean heldWhileEditing;
        List<String> edited;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            telegram.holdNext("editMessageText", letItThrough);
            var held = hold(asker).withPlaceholder(new InboundRecoverySweep.Placeholder(token, "111", 351));
            Thread noticeThread;
            try {
                noticeThread = startDeliveryAt(back, stale, held, null);
                heldWhileEditing = ConversationQueue.isBusy(asker.id);
            } finally {
                letItThrough.countDown();
            }
            awaitEnded(noticeThread);
            edited = telegram.requests().stream()
                    .filter(r -> r.method().equalsIgnoreCase("editMessageText"))
                    .map(r -> JsonParser.parseString(r.body()).getAsJsonObject().get("text").getAsString())
                    .toList();
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertTrue(heldWhileEditing, "the asker is held until its note is sent");
        assertFalse(ConversationQueue.isBusy(asker.id), "its hold ends once the note is sent");
        assertEquals(List.of(InboundRecoverySweep.INTERRUPT_NOTE), edited);
        assertEquals(back, SystemEvents.allForTest().getFirst().deliveredAt(), "marked delivered with nobody told");
    }

    // --- a hand-off that failed before it stopped JClaw ---

    @Test
    void anUpgradeThatFailedBeforeItsStopTellsNobodyAndOneThatFailedAfterItIsTold() throws Exception {
        var telegramAgent = agent("tg");
        var token = "351-tg-" + UUID.randomUUID();
        bindTelegram(telegramAgent, token, "111", true);
        var stopped = HANDED_OFF.plus(Duration.ofMinutes(10));
        var download = recordAt(HANDED_OFF, Kind.UPGRADE, null, null, "1.0.40");
        // A CLI restart ten minutes after the download failed stopped this JVM, and its shutdown stamped the time.
        SystemEvents.markStopped(stopped, HANDED_OFF);
        var later = HANDED_OFF.plus(Duration.ofMinutes(20));
        var swap = recordAt(later, Kind.UPGRADE, null, null, "1.0.40");
        SystemEvents.markStopped(later.plusSeconds(5), later);
        var events = SystemEvents.allForTest();

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            writeUpgradeStatus("failed", "Download failed.", "2030-01-01T00:00:01Z");
            recordedAt(UpgradeService.statusFile(), stopped.minusMillis(1));
            deliverAt(stopped.plusSeconds(30), events.getFirst(), null, null);
            writeUpgradeStatus("failed", "Could not replace the install directory.", "2030-01-01T00:20:01Z");
            recordedAt(UpgradeService.statusFile(), later.plusSeconds(5));
            deliverAt(later.plusSeconds(60), events.get(1), null, null);
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(new Sent("111", "JClaw is back after the upgrade you asked for. It went down at "
                + "08:20:05 and was back at 08:21:00 (Asia/Kuala_Lumpur). Could not replace the install directory.")),
                sent);
        assertEquals(List.of(download.id() + " delivered", swap.id() + " delivered"), SystemEvents.allForTest().stream()
                .map(e -> e.id() + (e.deliveredAt() == null ? " pending" : " delivered")).toList(),
                "the untold one is marked too, so no later boot tells it");
    }

    @Test
    void afterAHardStopARestartWhoseHelperFailedBeforeTheLastMessageTellsNobodyAndOneThatFailedAfterIsTold()
            throws Exception {
        var telegramAgent = agent("tg");
        var token = "351-tg-" + UUID.randomUUID();
        bindTelegram(telegramAgent, token, "111", true);
        var neverStopped = recordAt(HANDED_OFF, Kind.RESTART, null, null);
        var stoppedIt = recordAt(HANDED_OFF.plus(Duration.ofMinutes(30)), Kind.RESTART, null, null);
        // No shutdown stamped either: the newest message stands in for when each run stopped.
        var lastMessageBefore = HANDED_OFF.plus(Duration.ofMinutes(20));
        var lastMessageAfter = stoppedIt.occurredAt().plusSeconds(2);

        List<Sent> sent;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            writeRestartStatus(HANDED_OFF, "failed", "JClaw did not stop");
            recordedAt(RestartService.statusFile(), lastMessageBefore.minusMillis(1));
            deliverAt(lastMessageBefore.plus(Duration.ofMinutes(5)), neverStopped, null, lastMessageBefore);
            writeRestartStatus(stoppedIt.occurredAt(), "failed", "JClaw did not start");
            recordedAt(RestartService.statusFile(), lastMessageAfter);
            deliverAt(lastMessageAfter.plus(Duration.ofMinutes(5)), stoppedIt, null, lastMessageAfter);
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
        }

        assertEquals(List.of(new Sent("111", "JClaw is back after the restart you asked for. It went down at "
                + "08:30:00 and was back at 08:35:02 (Asia/Kuala_Lumpur). The restart failed: JClaw did not start.")),
                sent);
        assertEquals(List.of(true, true), SystemEvents.allForTest().stream().map(e -> e.deliveredAt() != null).toList(),
                "the untold one is marked too, so no later boot tells it");
    }

    // --- how a repair that recovered only part of the file reads ---

    @Test
    void aRepairJclawShRecordsAsDoneButIncompleteIsAFailure() throws IOException {
        writeDatabaseStatus("repair", "done", "Repair incomplete — the damaged file is kept for another attempt");
        assertEquals(new Result(Outcome.FAILED, "Repair incomplete — the damaged file is kept for another attempt."),
                SystemEventDelivery.resultOf(event(Kind.REPAIR), BACK));

        writeDatabaseStatus("repair", "done", "Repair complete");
        assertEquals(new Result(Outcome.SUCCEEDED, "Repair complete."),
                SystemEventDelivery.resultOf(event(Kind.REPAIR), BACK));
    }

    @Test
    void jclawShRecordsAnIncompleteRepairWithTheMessageTheNoticeReads() throws IOException {
        var script = Files.readString(Play.applicationPath.toPath().resolve("jclaw.sh"));

        assertTrue(script.contains("db_status_json repair \"done\" \"Repair incomplete — the damaged file is kept for "
                + "another attempt\""), "jclaw.sh no longer records an incomplete repair as SystemEventDelivery reads it");
    }

    // --- helpers ---

    private static SystemEvent event(Kind kind) {
        return new SystemEvent(kind.subcommand(), kind, HANDED_OFF, null, null, null, null, null, List.of(), null,
                null);
    }

    private static SystemEvent recordAt(Instant at, Kind kind, @Nullable String agent, @Nullable Long conversationId) {
        return recordAt(at, kind, agent, conversationId, null);
    }

    private static SystemEvent recordAt(Instant at, Kind kind, @Nullable String agent, @Nullable Long conversationId,
                                        @Nullable String detail) {
        try {
            var event = AppClock.callWith(Clock.fixed(at, ZoneOffset.UTC),
                    () -> SystemEvents.record(kind, agent, conversationId, detail));
            assertNotNull(event);
            return event;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@link #startDeliveryAt}, returning once the thread it started has made each destination's first send. */
    private static void deliverAt(Instant back, SystemEvent event, InboundRecoverySweep.@Nullable HeldAsker asker,
                                  @Nullable Instant lastDbWrite) {
        awaitEnded(startDeliveryAt(back, event, asker, lastDbWrite));
    }

    /** As the boot delivers it at {@code back}: returns the thread the notice goes out on without waiting for it. */
    private static @Nullable Thread startDeliveryAt(Instant back, SystemEvent event,
                                                    InboundRecoverySweep.@Nullable HeldAsker asker,
                                                    @Nullable Instant lastDbWrite) {
        try {
            return AppClock.callWith(Clock.fixed(back, ZoneOffset.UTC),
                    () -> SystemEventDelivery.deliver(event, asker, lastDbWrite));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void awaitEnded(@Nullable Thread notice) {
        if (notice == null) return;
        try {
            assertTrue(notice.join(Duration.ofSeconds(15)), "the notice's thread ended");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Until the event's delivery has ended: each destination told or given up. */
    private static void awaitDelivered(SystemEvent event) {
        AwaitFixture.await().atMost(Duration.ofSeconds(15))
                .untilAsserted(() -> assertNull(SystemEvents.pending(event.id()), "the event's delivery ended"));
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(15, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void awaitSize(List<?> list, int size) {
        AwaitFixture.await().atMost(Duration.ofSeconds(15))
                .untilAsserted(() -> assertTrue(list.size() >= size, "wanted " + size + " sends, saw " + list));
    }

    /** The sends held for the binding's session to log in, each of which runs once when it does. */
    private static int heldSends(Long bindingId) {
        try {
            var held = (Map<?, ?>) HELD_FIELD.get(null);
            var queue = (Queue<?>) held.get(bindingId);
            return queue == null ? 0 : queue.size();
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> described(List<EventLogger.Captured> events) {
        return events.stream().map(e -> e.level() + " " + e.channel() + " " + e.agentId() + " " + e.message()).toList();
    }

    /** As the boot holds the asker before the notice goes out. */
    private static InboundRecoverySweep.HeldAsker hold(Conversation conversation) {
        long generation = ConversationQueue.holdForNotice(conversation.id);
        return new InboundRecoverySweep.HeldAsker(conversation.id, generation, HANDED_OFF.minus(Duration.ofHours(1)),
                HANDED_OFF.plusSeconds(10), null);
    }

    private Agent agent(String label) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = "jf351-" + label + "-" + UUID.randomUUID().toString().substring(0, 8);
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            return agent;
        });
    }

    private Conversation conversation(Agent agent, String channelType, String peerId, String userText) {
        var conversation = Tx.run(() -> {
            var created = ConversationService.create((Agent) Agent.findById(agent.id), channelType, peerId);
            ConversationService.appendUserMessage(created, userText);
            return created;
        });
        conversationIds.add(conversation.id);
        return conversation;
    }

    private static void bindTelegram(Agent agent, String token, String ownerUserId, boolean enabled) {
        Tx.run(() -> {
            var binding = new TelegramBinding();
            binding.agent = Agent.findById(agent.id);
            binding.botToken = token;
            binding.telegramUserId = ownerUserId;
            binding.transport = ChannelTransport.POLLING;
            binding.enabled = enabled;
            binding.save();
        });
    }

    private static void bindSlack(Agent agent, String token, @Nullable String ownerUserId) {
        Tx.run(() -> {
            var binding = new SlackBinding();
            binding.agent = Agent.findById(agent.id);
            binding.botToken = token;
            binding.signingSecret = "sec";
            binding.ownerUserId = ownerUserId;
            binding.enabled = true;
            binding.save();
        });
    }

    private static WhatsAppBinding bindWhatsApp(Agent agent, WhatsAppTransport transport, @Nullable String ownerNumber,
                                                @Nullable String defaultTarget) {
        return Tx.run(() -> {
            var binding = new WhatsAppBinding();
            binding.agent = Agent.findById(agent.id);
            binding.transport = transport;
            binding.ownerNumber = ownerNumber;
            binding.pairedJid = transport == WhatsAppTransport.WHATSAPP_WEB ? "60111222333@s.whatsapp.net" : null;
            binding.defaultTarget = defaultTarget;
            binding.enabled = true;
            binding.save();
            return binding;
        });
    }

    private static List<String> contents(Conversation conversation) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversation.id).fetch();
            return messages.stream().map(m -> m.content).toList();
        });
    }

    private static List<Sent> sentMessages(MockTelegramServer telegram) {
        return telegram.requests().stream()
                .filter(r -> r.method().equalsIgnoreCase("sendMessage"))
                .map(r -> JsonParser.parseString(r.body()).getAsJsonObject())
                .map(json -> new Sent(json.get("chat_id").getAsString(), json.get("text").getAsString()))
                .toList();
    }

    private static void writeRestartStatus(Instant startedAt, String state, String reason) throws IOException {
        write(RestartService.statusFile(), """
                {"startedAt":%d,"state":"%s","reason":"%s","finishedAt":%d,"phases":[]}""".formatted(
                startedAt.getEpochSecond(), state, reason, "running".equals(state) ? 0 : BACK.getEpochSecond()));
    }

    private static void writeUpgradeStatus(String phase, String message, String startedAt) throws IOException {
        write(UpgradeService.statusFile(), """
                {"phase":"%s","pct":0,"message":"%s","fromVersion":"1.0.39","toVersion":"1.0.40","startedAt":"%s"}"""
                .formatted(phase, message, startedAt));
    }

    private static void writeDatabaseStatus(String op, String phase, String message) throws IOException {
        write(DatabaseService.statusFile(), """
                {"op":"%s","phase":"%s","message":"%s","startedAt":"2030-01-01T00:00:00Z","backup":""}"""
                .formatted(op, phase, message));
    }

    private static void write(Path file, String json) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, json);
    }

    /** When jclaw.sh last wrote {@code file}, which says whether a failure came before the stop. */
    private static void recordedAt(Path file, Instant at) throws IOException {
        Files.setLastModifiedTime(file, FileTime.from(at));
    }

    private static void clearFiles() throws IOException {
        for (var file : List.of(SystemEvents.file(), RestartService.statusFile(), UpgradeService.statusFile(),
                DatabaseService.statusFile())) {
            Files.deleteIfExists(file);
        }
    }
}
