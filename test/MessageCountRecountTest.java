import com.google.gson.JsonParser;
import jobs.MessageCountRecountJob;
import models.Conversation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * JF-1075: the boot recount sets each conversation's stored message count to its rows and leaves a right one alone, a
 * failure is logged without stopping the boot, and the list's sort by Messages follows the corrected counts.
 */
class MessageCountRecountTest extends FunctionalTest {

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}"));
        // The recount reports every conversation in the JVM's database: settle any an earlier class left drifted.
        Tx.run(ConversationService::recountMessages);
    }

    @Test
    void aDriftedCountIsSetToTheRowsAndASecondRecountChangesNothing() {
        long agentId = agent();
        long drifted = conversation(agentId, 3);
        long emptied = conversation(agentId, 0);
        long right = conversation(agentId, 2);
        store(drifted, 30);
        store(emptied, 5);

        assertEquals(2, (int) Tx.run(ConversationService::recountMessages));
        assertEquals(List.of(3, 0, 2), stored(drifted, emptied, right));

        assertEquals(0, (int) Tx.run(ConversationService::recountMessages));
        assertEquals(List.of(3, 0, 2), stored(drifted, emptied, right));
    }

    @Test
    void theBootRecountLogsHowManyCountsItCorrected() {
        long drifted = conversation(agent(), 1);
        store(drifted, 9);

        var logged = EventLogger.captureForTest(MessageCountRecountTest::bootRecount);

        assertEquals(List.of("INFO Corrected the message count of 1 conversation(s)"), systemLines(logged));
        assertEquals(List.of(1), stored(drifted));
        assertEquals(List.of(), systemLines(EventLogger.captureForTest(MessageCountRecountTest::bootRecount)),
                "nothing left to correct");
    }

    @Test
    void aRecountThatFailsIsLoggedAndTheBootGoesOn() {
        var logged = EventLogger.captureForTest(() -> MessageCountRecountJob.recount(() -> {
            throw new IllegalStateException("the database is unavailable");
        }));

        assertEquals(List.of("WARN Message count recount failed: the database is unavailable"), systemLines(logged));
    }

    @Test
    void theStartJobLeavesEveryCountAloneInTestMode() {
        long drifted = conversation(agent(), 1);
        store(drifted, 9);

        new MessageCountRecountJob().doJob();

        assertEquals(List.of(9), stored(drifted));
    }

    @Test
    void sortingByMessagesOrdersByTheCorrectedCounts() {
        long agentId = agent();
        long few = conversation(agentId, 1);
        long many = conversation(agentId, 3);
        store(few, 50);
        store(many, 2);
        Tx.run(ConversationService::recountMessages);

        assertEquals(List.of(List.of(few, 1L), List.of(many, 3L)), sorted(agentId, "asc"));
        assertEquals(List.of(List.of(many, 3L), List.of(few, 1L)), sorted(agentId, "desc"));
    }

    private static void bootRecount() {
        MessageCountRecountJob.recount(ConversationService::recountMessages);
    }

    private static long agent() {
        return Tx.run(() -> AgentService.create("recount-" + UUID.randomUUID().toString().substring(0, 8), "test",
                "test").id);
    }

    /** A web conversation of {@code agentId} holding {@code rows} user rows. */
    private static long conversation(long agentId, int rows) {
        return Tx.run(() -> {
            var conversation = ConversationService.create(models.Agent.findById(agentId), "web",
                    "admin-" + UUID.randomUUID());
            for (int i = 1; i <= rows; i++) ConversationService.appendUserMessage(conversation, "Request " + i);
            return conversation.id;
        });
    }

    /** Stores {@code count} as conversation {@code id}'s count, as a count saved before JF-1075 could have drifted. */
    private static void store(long id, int count) {
        Tx.run(() -> JPA.em().createQuery("UPDATE Conversation c SET c.messageCount = :n WHERE c.id = :id")
                .setParameter("n", count).setParameter("id", id).executeUpdate());
    }

    private static List<Integer> stored(long... ids) {
        return Tx.run(() -> {
            var out = new ArrayList<Integer>();
            for (var id : ids) out.add(Conversation.<Conversation>findById(id).messageCount);
            return out;
        });
    }

    /** The list's rows of {@code agentId} sorted by Messages, each as its id and count. */
    private static List<List<Long>> sorted(long agentId, String dir) {
        var listed = JsonParser.parseString(getContent(GET("/api/conversations?agentId=" + agentId
                + "&sort=messageCount&dir=" + dir))).getAsJsonArray();
        var out = new ArrayList<List<Long>>();
        for (var e : listed) {
            var row = e.getAsJsonObject();
            out.add(List.of(row.get("id").getAsLong(), row.get("messageCount").getAsLong()));
        }
        return out;
    }

    private static List<String> systemLines(List<EventLogger.Captured> logged) {
        return logged.stream().filter(e -> "system".equals(e.category())).map(e -> e.level() + " " + e.message())
                .toList();
    }
}
