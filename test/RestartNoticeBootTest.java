import jobs.TelegramStreamingRecoveryJob;
import models.Agent;
import models.Message;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.ConfigService;
import services.ConversationService;
import services.RestartService;
import services.SystemEvents;
import services.Tx;
import utils.AppClock;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * JF-354, JF-351 end to end: the event a restart's hand-off records reaches the boot job, which tells the conversation
 * that asked, once, with how the restart went.
 */
class RestartNoticeBootTest extends FunctionalTest {

    private static final Instant JVM_START = Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime());
    private static final ZoneId ZONE = ZoneId.of("Asia/Kuala_Lumpur");

    @BeforeEach
    void setup() throws IOException {
        Fixtures.deleteDatabase();
        ConfigService.set("app.timezone", ZONE.getId());
        RestartService.spawnerForTest = _ -> { };
        Files.deleteIfExists(SystemEvents.file());
    }

    @AfterEach
    void clearSeams() throws IOException {
        RestartService.spawnerForTest = null;
        RestartService.resetHandOffForTest();
        ConfigService.delete("app.timezone");
        Files.deleteIfExists(SystemEvents.file());
        Files.deleteIfExists(RestartService.statusFile());
    }

    @Test
    void theBootJobTellsTheConversationThatAskedHowTheRestartWentAndASecondBootTellsNobody() throws Exception {
        // The previous run: its rows and its restart, both from before this JVM started.
        var before = JVM_START.minusSeconds(1);
        var conversationId = Tx.run(() -> {
            var agent = new Agent();
            agent.name = "jf354-boot-" + UUID.randomUUID().toString().substring(0, 8);
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var conversation = ConversationService.create(agent, "web", "admin");
            ConversationService.appendUserMessage(conversation, "restart JClaw");
            return conversation.id;
        });
        Tx.run(() -> {
            JPA.em().createNativeQuery("UPDATE message SET created_at = ?1 WHERE conversation_id = ?2")
                    .setParameter(1, before).setParameter(2, conversationId).executeUpdate();
            JPA.em().createNativeQuery("UPDATE conversation SET updated_at = ?1 WHERE id = ?2")
                    .setParameter(1, before).setParameter(2, conversationId).executeUpdate();
            return null;
        });
        AppClock.callWith(Clock.fixed(before, ZoneOffset.UTC), () -> RestartService.requestRestart("main", conversationId, Set.of()));
        Files.createDirectories(RestartService.statusFile().getParent());
        Files.writeString(RestartService.statusFile(), """
                {"startedAt":%d,"state":"done","finishedAt":%d,"phases":[]}""".formatted(
                before.getEpochSecond(), JVM_START.getEpochSecond()));

        var swept = AppClock.callWith(Clock.fixed(JVM_START, ZoneOffset.UTC), TelegramStreamingRecoveryJob::boot);
        assertNotNull(swept);
        var notice = swept.notice();
        assertNotNull(notice, "the boot sends the notice");
        assertTrue(notice.join(Duration.ofSeconds(15)), "the notice's thread ended");

        assertEquals(List.of("restart JClaw", "JClaw is back after the restart you asked for. It went down at "
                + local(before) + " and was back at " + local(JVM_START) + " (Asia/Kuala_Lumpur). The restart "
                + "took 1 second in all and succeeded."), contents(conversationId));
        var event = SystemEvents.allForTest().getFirst();
        assertEquals(JVM_START, event.deliveredAt());
        assertEquals(List.of(), SystemEvents.claim(Instant.MAX, JVM_START.toEpochMilli() + 1),
                "a second boot finds the event delivered");

        // A dev-mode reload runs the boot jobs again in this JVM.
        new TelegramStreamingRecoveryJob().doJob();

        assertEquals(2, contents(conversationId).size(), "the conversation is told once");
    }

    /** The operator's clock, with the date when the two instants fall on different days there. */
    private static String local(Instant at) {
        var sameDay = LocalDate.ofInstant(before(), ZONE).equals(LocalDate.ofInstant(JVM_START, ZONE));
        return DateTimeFormatter.ofPattern(sameDay ? "HH:mm:ss" : "yyyy-MM-dd HH:mm:ss").format(at.atZone(ZONE));
    }

    private static Instant before() {
        return JVM_START.minusSeconds(1);
    }

    private static List<String> contents(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            return messages.stream().map(m -> m.content).toList();
        });
    }
}
