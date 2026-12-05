import channels.ChannelTransport;
import channels.SlackChannel;
import channels.SlackChannel.DeliveryOutcome;
import channels.SlackChannel.DeliverySender;
import channels.SlackWebApi;
import channels.SlackWebApi.ChannelResolution;
import channels.SlackWebApi.DmOpener;
import channels.TelegramChannel;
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
import play.db.jpa.JPA;
import play.test.Fixtures;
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
import utils.AppClock;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * JF-351: once JClaw is back after a hand-off that stopped it, the operator's own direct messages, and the
 * conversation that asked, are told what stopped it, when it went down and came back, and how it ended.
 */
class SystemEventDeliveryTest extends TransactionalUnitTest {

    private static final Instant HANDED_OFF = Instant.parse("2030-01-01T00:00:00Z");
    private static final Instant STOPPED = HANDED_OFF.plusSeconds(2);
    private static final Instant BACK = HANDED_OFF.plusSeconds(30);
    private static final ZoneId KUALA_LUMPUR = ZoneId.of("Asia/Kuala_Lumpur");
    private static final String SUCCEEDED = "The restart succeeded.";

    private record Sent(String chatId, String text) {}

    private static final String UNDELIVERED = "The notice that JClaw is back was not delivered to the operator's direct message";

    private static final Field SENDER_FIELD;
    private static final Field DM_OPENER_FIELD;
    static {
        try {
            SENDER_FIELD = SlackChannel.class.getDeclaredField("deliverySender");
            SENDER_FIELD.setAccessible(true);
            DM_OPENER_FIELD = SlackWebApi.class.getDeclaredField("dmOpener");
            DM_OPENER_FIELD.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException(e);
        }
    }

    private @Nullable Object originalSender;
    private final List<String> slackSent = new CopyOnWriteArrayList<>();
    private final List<Long> conversationIds = new ArrayList<>();

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        ConfigService.set("app.timezone", KUALA_LUMPUR.getId());
        clearFiles();
        originalSender = SENDER_FIELD.get(null);
        SENDER_FIELD.set(null, (DeliverySender) (token, target, text) -> {
            slackSent.add(token + " -> " + target + ": " + text);
            return DeliveryOutcome.delivered();
        });
    }

    @AfterEach
    void teardown() throws Exception {
        SENDER_FIELD.set(null, originalSender);
        conversationIds.forEach(ConversationQueue::forgetForTest);
        ConfigService.delete("app.timezone");
        clearFiles();
    }

    // --- what the notice says ---

    @Test
    void theNoticeSaysWhatStoppedJClawWhoAskedWhenItWentDownAndCameBackAndHowItEnded() {
        var restart = new SystemEvent("r", Kind.RESTART, HANDED_OFF, "main", 42L, null, STOPPED, null, null);
        var succeeded = new Result(Outcome.SUCCEEDED, SUCCEEDED);

        assertEquals("JClaw is back after the restart you asked for. It went down at 08:00:02 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). The restart succeeded.",
                SystemEventDelivery.notice(restart, succeeded, BACK, KUALA_LUMPUR, true));
        assertEquals("JClaw is back after the restart agent main asked for. It went down at 08:00:02 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). The restart succeeded.",
                SystemEventDelivery.notice(restart, succeeded, BACK, KUALA_LUMPUR, false));
    }

    @Test
    void aNoticeThatCrossesMidnightGivesBothDatesAndNamesTheOperatorsOwnRequestAsTheirs() {
        var upgrade = new SystemEvent("u", Kind.UPGRADE, Instant.parse("2030-01-01T15:59:50Z"), null, null, "1.0.40",
                null, null, null);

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
                                null, null, null), result, BACK, ZoneOffset.UTC, false))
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
        assertEquals(new Result(Outcome.SUCCEEDED, SUCCEEDED), SystemEventDelivery.resultOf(restart, BACK));
        writeRestartStatus(HANDED_OFF.plusSeconds(2), "failed", "JClaw did not answer within 120 s");
        assertEquals(new Result(Outcome.FAILED, "The restart failed: JClaw did not answer within 120 s."),
                SystemEventDelivery.resultOf(restart, BACK));
    }

    @Test
    void anUpgradesResultIsWhatJclawShRecordedForThatUpgrade() throws IOException {
        var upgrade = event(Kind.UPGRADE);

        writeUpgradeStatus("done", "Upgraded to 1.0.40.", "2030-01-01T00:00:00Z");
        assertEquals(new Result(Outcome.SUCCEEDED, "Upgraded to 1.0.40."), SystemEventDelivery.resultOf(upgrade, BACK));
        writeUpgradeStatus("rolled-back", "Upgrade to 1.0.40 failed; rolled back to 1.0.39.", "2030-01-01T00:00:01Z");
        assertEquals(new Result(Outcome.FAILED, "Upgrade to 1.0.40 failed; rolled back to 1.0.39."),
                SystemEventDelivery.resultOf(upgrade, BACK));
        writeUpgradeStatus("starting", "Starting 1.0.40…", "2030-01-01T00:00:01Z");
        assertEquals(new Result(Outcome.PENDING, ""), SystemEventDelivery.resultOf(upgrade, BACK));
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
        var whatsAppBindings = List.of(
                bindWhatsApp(whatsAppOwner, WhatsAppTransport.WHATSAPP_WEB, "+60 12-345 6789", null),
                // The paired account is the agent's own number, and a Cloud API default target may be a customer.
                bindWhatsApp(pairedOnly, WhatsAppTransport.WHATSAPP_WEB, null, null),
                bindWhatsApp(cloud, WhatsAppTransport.CLOUD_API, null, "60999000111"));
        var whatsAppAgents = Set.of(whatsAppOwner.name, pairedOnly.name, cloud.name);
        var restart = recordAt(HANDED_OFF, Kind.RESTART, null, null);

        List<Sent> sent;
        List<EventLogger.Captured> whatsAppUndelivered;
        try (var telegram = new MockTelegramServer()) {
            telegram.start();
            TelegramChannel.installForTest(token, telegram.telegramUrl());
            TelegramChannel.installForTest(disabledToken, telegram.telegramUrl());
            whatsAppUndelivered = EventLogger.captureMatchingForTest(
                    e -> e.agentId() != null && whatsAppAgents.contains(e.agentId()) && e.category().equals("restart"),
                    seen -> {
                        deliverAt(BACK, restart, null, null);
                        assertEquals(List.of(), List.copyOf(seen), "held until the WhatsApp Web session logs in");
                        // No socket stands behind the session, so the owner's send runs and is reported undelivered.
                        whatsAppBindings.forEach(binding -> WhatsAppCobaltRunner.sessionConnected(binding.id));
                        awaitAtLeastOne(seen);
                    });
            sent = sentMessages(telegram);
        } finally {
            TelegramChannel.clearForTest(token);
            TelegramChannel.clearForTest(disabledToken);
        }

        var notice = "JClaw is back after the restart you asked for. It went down at 08:00:00 and was back at "
                + "08:00:30 (Asia/Kuala_Lumpur). No result was recorded for it.";
        assertEquals(List.of(new Sent("111", notice)), sent);
        assertEquals(List.of("xoxb-351-owner -> U444: " + notice), slackSent);
        assertEquals(List.of("WARN whatsapp " + whatsAppOwner.name + " " + UNDELIVERED),
                whatsAppUndelivered.stream().map(e -> e.level() + " " + e.channel() + " " + e.agentId() + " "
                        + e.message()).toList());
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
            DM_OPENER_FIELD.set(null, (DmOpener) (botToken, userId) -> {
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
                + "08:00:30 (Asia/Kuala_Lumpur). The restart succeeded.";
        assertEquals(List.of(new Sent("111", notice)), sent);
        assertEquals(List.of("xoxb-351-button -> U444: " + notice), slackSent);
        assertEquals(List.of("hello?"), contents(guest));
        assertEquals(List.of("anyone there?"), contents(group));
        var expected = new LinkedHashMap<String, Object>();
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
        var stale = SystemEvents.allForTest().get(0);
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
        assertEquals(List.of(first.id() + " delivered", newest.id() + " pending", second.id() + " delivered"),
                SystemEvents.allForTest().stream().map(e -> e.id() + (e.deliveredAt() == null ? " pending" : " delivered"))
                        .toList());
        assertNull(SystemEventDelivery.newest(List.of()));
    }

    @Test
    void anAskerIsHeldWhileTheResultIsPendingAndToldOnceJclawShRecordsIt() throws Exception {
        var asking = agent("asker");
        var web = conversation(asking, "web", "admin", "restart JClaw");
        // The notice is sent from a thread of its own, which reads only what is committed.
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var restart = recordAt(HANDED_OFF, Kind.RESTART, asking.name, web.id);
        writeRestartStatus(HANDED_OFF, "running", "");
        long generation = ConversationQueue.holdForNotice(web.id);
        var held = new InboundRecoverySweep.HeldAsker(web.id, generation, HANDED_OFF.minus(Duration.ofHours(1)),
                HANDED_OFF.plusSeconds(10), null);

        deliverAt(BACK, restart, held, null);

        assertTrue(ConversationQueue.isBusy(web.id), "the asker is held until its notice is sent");
        assertEquals(List.of("restart JClaw"), contents(web));

        writeRestartStatus(HANDED_OFF, "done", "");
        awaitNotBusy(web);

        assertEquals(List.of("restart JClaw", "JClaw is back after the restart you asked for. It went down at "
                + "08:00:00 and was back at 08:00:30 (Asia/Kuala_Lumpur). The restart succeeded."), contents(web));
    }

    // --- helpers ---

    private static SystemEvent event(Kind kind) {
        return new SystemEvent(kind.subcommand(), kind, HANDED_OFF, null, null, null, null, null, null);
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

    private static void deliverAt(Instant back, SystemEvent event, InboundRecoverySweep.@Nullable HeldAsker asker,
                                  @Nullable Instant lastDbWrite) {
        try {
            AppClock.callWith(Clock.fixed(back, ZoneOffset.UTC), () -> {
                SystemEventDelivery.deliver(event, asker, lastDbWrite);
                return null;
            });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void awaitAtLeastOne(List<EventLogger.Captured> seen) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        try {
            while (seen.isEmpty() && System.nanoTime() < deadline) Thread.sleep(20);
            // A second send, which only a regression makes, starts beside the first.
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private Agent agent(String label) {
        var agent = new Agent();
        agent.name = "jf351-" + label + "-" + UUID.randomUUID().toString().substring(0, 8);
        agent.modelProvider = "openrouter";
        agent.modelId = "gpt-4.1";
        agent.enabled = true;
        agent.save();
        return agent;
    }

    private Conversation conversation(Agent agent, String channelType, String peerId, String userText) {
        var conversation = ConversationService.create(agent, channelType, peerId);
        ConversationService.appendUserMessage(conversation, userText);
        conversationIds.add(conversation.id);
        return conversation;
    }

    private static void bindTelegram(Agent agent, String token, String ownerUserId, boolean enabled) {
        var binding = new TelegramBinding();
        binding.agent = agent;
        binding.botToken = token;
        binding.telegramUserId = ownerUserId;
        binding.transport = ChannelTransport.POLLING;
        binding.enabled = enabled;
        binding.save();
    }

    private static void bindSlack(Agent agent, String token, @Nullable String ownerUserId) {
        var binding = new SlackBinding();
        binding.agent = agent;
        binding.botToken = token;
        binding.signingSecret = "sec";
        binding.ownerUserId = ownerUserId;
        binding.enabled = true;
        binding.save();
    }

    private static WhatsAppBinding bindWhatsApp(Agent agent, WhatsAppTransport transport, @Nullable String ownerNumber,
                                                @Nullable String defaultTarget) {
        var binding = new WhatsAppBinding();
        binding.agent = agent;
        binding.transport = transport;
        binding.ownerNumber = ownerNumber;
        binding.pairedJid = transport == WhatsAppTransport.WHATSAPP_WEB ? "60111222333@s.whatsapp.net" : null;
        binding.defaultTarget = defaultTarget;
        binding.enabled = true;
        binding.save();
        return binding;
    }

    private static List<String> contents(Conversation conversation) {
        JPA.em().clear();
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

    private static void awaitNotBusy(Conversation conversation) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (ConversationQueue.isBusy(conversation.id) && System.nanoTime() < deadline) Thread.sleep(50);
        assertFalse(ConversationQueue.isBusy(conversation.id), "the hold ends once the notice is sent");
    }

    private static void writeRestartStatus(Instant startedAt, String state, String reason) throws IOException {
        write(RestartService.statusFile(), """
                {"startedAt":%d,"state":"%s","reason":"%s","finishedAt":%d,"phases":[]}""".formatted(
                startedAt.getEpochSecond(), state, reason, "running".equals(state) ? 0 : BACK.getEpochSecond()));
    }

    private static void writeUpgradeStatus(String phase, String message, String startedAt) throws IOException {
        write(RestartService.restartFile("upgrade-status.json"), """
                {"phase":"%s","pct":0,"message":"%s","fromVersion":"1.0.39","toVersion":"1.0.40","startedAt":"%s"}"""
                .formatted(phase, message, startedAt));
    }

    private static void writeDatabaseStatus(String op, String phase, String message) throws IOException {
        write(RestartService.restartFile("database-status.json"), """
                {"op":"%s","phase":"%s","message":"%s","startedAt":"2030-01-01T00:00:00Z","backup":""}"""
                .formatted(op, phase, message));
    }

    private static void write(Path file, String json) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, json);
    }

    private static void clearFiles() throws IOException {
        for (var file : List.of(SystemEvents.file(), RestartService.statusFile(),
                RestartService.restartFile("upgrade-status.json"), RestartService.restartFile("database-status.json"))) {
            Files.deleteIfExists(file);
        }
    }
}
