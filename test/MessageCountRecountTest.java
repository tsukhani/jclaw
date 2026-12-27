import com.google.gson.JsonParser;
import jobs.MessageCountRecountJob;
import jobs.ShutdownJob;
import models.Agent;
import models.Config;
import models.Conversation;
import models.Message;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import tools.JclawEditRecords;
import utils.AotTraining;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/**
 * JF-1075: the boot recount sets each conversation's stored message count to its rows and leaves a right one alone, a
 * failure is logged without stopping the boot, and the list's sort by Messages follows the corrected counts. JF-1087:
 * a clean stop that owes no count marks the counts settled, and the next boot deletes the mark and skips the recount.
 */
class MessageCountRecountTest extends FunctionalTest {

    private static final String MARK = ConversationService.MESSAGE_COUNTS_SETTLED_KEY;

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        forgetTheSeal();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}"));
        // The recount reports every conversation in the JVM's database: settle any an earlier class left drifted.
        Tx.run(ConversationService::recountMessages);
    }

    @AfterEach
    void tearDown() {
        forgetTheSeal();
    }

    @Test
    void aCleanStopWithARowNotYetCountedLeavesNoMarkAndTheNextBootCountsIt() {
        long id = conversation(agent(), 1);
        record(id);
        assertEquals(List.of(1), stored(id), "the record waits for the conversation's next row");

        ConversationService.sealMessageCounts();
        assertNull(mark());

        var logged = EventLogger.captureForTest(() -> assertEquals(1, boot(), "recount queries run"));
        assertEquals(List.of("INFO Recounted the message counts of 1 conversation in <n> ms and corrected 1"),
                systemLines(logged));
        assertEquals(List.of(2), stored(id));
    }

    @Test
    void aSealWhileAnAppendHoldsTheRowsItTookAndItsTransactionIsOpenLeavesNoMark() {
        long id = conversation(agent(), 1);
        record(id);

        Tx.run(() -> {
            ConversationService.appendUserMessage(ConversationService.findById(id), "Request 2");
            var stop = Thread.ofVirtual().inheritInheritableThreadLocals(false)
                    .start(ConversationService::sealMessageCounts);
            stop.join();
            return null;
        });
        assertNull(mark());

        store(id, 1);
        assertEquals(1, boot(), "recount queries run");
        assertEquals(List.of(3), stored(id));
    }

    @Test
    void aRowCountedLaterThatCommitsAfterTheSealDeletesTheMark() {
        long id = conversation(agent(), 1);
        ConversationService.sealMessageCounts();
        assertEquals("true", mark());

        record(id);

        assertNull(mark());
        assertEquals(1, boot(), "recount queries run");
        assertEquals(List.of(2), stored(id));
    }

    @Test
    void anAppendThatRollsBackAfterTheSealPutsItsTakenRowsBackAndDeletesTheMark() {
        long id = conversation(agent(), 1);
        ConversationService.sealMessageCounts();
        record(id);
        // As if that row's delete of the mark had failed, so only the rollback's put-back can delete it.
        Tx.run(() -> ConfigService.set(MARK, "true"));

        assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            ConversationService.appendUserMessage(ConversationService.findById(id), "Request 2");
            throw new IllegalStateException("the turn failed");
        }));

        assertNull(mark());
        assertEquals(1, boot(), "recount queries run");
        assertEquals(List.of(2), stored(id));
    }

    @Test
    void aMarkWriteThatThrowsIsLoggedOnceAndTheStopGoesOnWithNoMark() {
        long id = conversation(agent(), 1);

        var logged = EventLogger.captureForTest(() -> ConversationService.sealMessageCountsForTest(() -> {
            throw new IllegalStateException("Database is already closed");
        }));

        assertEquals(List.of("WARN The message counts were not marked settled, so the next start recounts them: "
                + "java.lang.IllegalStateException: Database is already closed"), systemLines(logged));
        assertNull(mark());
        store(id, 4);
        assertEquals(1, boot(), "recount queries run");
        assertEquals(List.of(1), stored(id));
    }

    @Test
    void aCleanStopOwingNoCountMarksTheCountsSettledAndTheNextBootDeletesItInItsTransactionAndRecountsNothing() {
        long id = conversation(agent(), 1);
        ConversationService.sealMessageCounts();
        assertEquals("true", mark());
        store(id, 9);

        assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            assertEquals(0, boot(), "recount queries run");
            throw new IllegalStateException("the boot failed");
        }));
        assertEquals("true", mark(), "the delete rolls back with the job's transaction");

        var logged = EventLogger.captureForTest(() -> assertEquals(0, boot(), "recount queries run"));

        assertEquals(List.of("INFO The message counts were marked settled at the last stop, so none were recounted"),
                systemLines(logged));
        assertNull(mark());
        assertEquals(List.of(9), stored(id));
    }

    @Test
    void theStopSealsTheCountsAndTheBootRecountsOnlyThroughTheMark() {
        var stop = ArchitectureTest.APP_CLASSES.get(ShutdownJob.class).getMethod("doJob");
        var boot = ArchitectureTest.APP_CLASSES.get(MessageCountRecountJob.class).getMethod("doJob");

        assertEquals(List.of("sealMessageCounts"), stop.getMethodCallsFromSelf().stream()
                .filter(call -> call.getTargetOwner().isEquivalentTo(ConversationService.class))
                .map(call -> call.getTarget().getName()).toList());
        assertEquals(List.of("recountUnlessSettled"), boot.getMethodCallsFromSelf().stream()
                .filter(call -> call.getTargetOwner().isEquivalentTo(MessageCountRecountJob.class))
                .map(call -> call.getTarget().getName()).toList());
    }

    @Test
    void aMarkTheBootCannotReadOrDeleteIsLoggedAndTheCountsAreRecounted() {
        long id = conversation(agent(), 1);
        ConversationService.sealMessageCounts();
        store(id, 5);
        ConversationService.failMarkOperationsForTest(true);

        var logged = EventLogger.captureForTest(() -> assertEquals(1, boot(), "recount queries run"));

        assertEquals(List.of("WARN The mark that the message counts are settled was not read or deleted, so they are "
                        + "recounted: java.lang.IllegalStateException: the mark was not read (test)",
                "INFO Recounted the message counts of 1 conversation in <n> ms and corrected 1"), systemLines(logged));
        assertEquals(List.of(1), stored(id));
    }

    @Test
    void aMarkWriteThatCommitsAndThenThrowsIsStillDeletedByARowCountedLater() {
        long id = conversation(agent(), 1);

        ConversationService.sealMessageCountsForTest(() -> {
            SeparateTx.run(() -> ConfigService.set(MARK, "true"));
            throw new IllegalStateException("the commit was not acknowledged");
        });
        assertEquals("true", mark());

        record(id);

        assertNull(mark());
    }

    @Test
    void aSealAfterAnAppendCommittedTheRowsItTookMarksTheCountsSettledAndTheBootSkips() {
        long id = conversation(agent(), 1);
        record(id);
        Tx.run(() -> ConversationService.appendUserMessage(ConversationService.findById(id), "Request 2"));
        assertEquals(List.of(3), stored(id));

        ConversationService.sealMessageCounts();
        assertEquals("true", mark());

        assertEquals(0, boot(), "recount queries run");
        assertNull(mark());
        assertEquals(List.of(3), stored(id));
    }

    @Test
    void aSealInsideTheCallersTransactionWritesTheMarkInItsOwn() {
        conversation(agent(), 1);

        assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            ConversationService.sealMessageCounts();
            throw new IllegalStateException("the stop's job failed");
        }));

        assertEquals("true", mark());
    }

    @Test
    void aMergeAfterTheSealWhoseDeleteThrowsIsLoggedAndTheCallersRowStays() {
        long id = conversation(agent(), 1);
        ConversationService.sealMessageCounts();
        ConversationService.failMarkOperationsForTest(true);

        var logged = EventLogger.captureForTest(() -> record(id));

        assertEquals(List.of("WARN A message count is owed but the mark that the counts are settled was not removed, "
                + "so the next start may skip its recount: java.lang.IllegalStateException: the mark was not deleted "
                + "(test)"), systemLines(logged));
        assertEquals(2L, (long) Tx.run(() -> Message.count("conversation.id = ?1", id)));
        assertEquals("true", mark());
    }

    @Test
    void aMarkThatIsNotTrueIsDeletedAndTheBootRecounts() {
        long id = conversation(agent(), 1);
        Tx.run(() -> ConfigService.set(MARK, "false"));
        store(id, 6);

        assertEquals(1, boot(), "recount queries run");

        assertNull(mark());
        assertEquals(List.of(1), stored(id));
    }

    @Test
    void aDriftedCountIsSetToTheRowsAndASecondRecountChangesNothing() {
        long agentId = agent();
        long drifted = conversation(agentId, 3);
        long emptied = conversation(agentId, 0);
        long right = conversation(agentId, 2);
        store(drifted, 30);
        store(emptied, 5);

        assertEquals(2, Tx.run(ConversationService::recountMessages).corrected());
        assertEquals(List.of(3, 0, 2), stored(drifted, emptied, right));

        assertEquals(0, Tx.run(ConversationService::recountMessages).corrected());
        assertEquals(List.of(3, 0, 2), stored(drifted, emptied, right));
    }

    @Test
    void aRecountLogsTheConversationsItCheckedHowManyCountsItCorrectedAndHowLongItTook() {
        long agentId = agent();
        long drifted = conversation(agentId, 1);
        long emptied = conversation(agentId, 0);
        long right = conversation(agentId, 2);
        store(drifted, 9);
        store(emptied, 4);

        var logged = EventLogger.captureForTest(MessageCountRecountTest::bootRecount);

        assertEquals(List.of("INFO Recounted the message counts of 3 conversations in <n> ms and corrected 2"),
                systemLines(logged));
        assertEquals(List.of(1, 0, 2), stored(drifted, emptied, right));
    }

    @Test
    void aRecountThatFindsEveryCountRightLogsThatItCorrectedNone() {
        long agentId = agent();
        conversation(agentId, 1);
        conversation(agentId, 2);

        var logged = EventLogger.captureForTest(MessageCountRecountTest::bootRecount);

        assertEquals(List.of("INFO Recounted the message counts of 2 conversations in <n> ms and corrected 0"),
                systemLines(logged));
    }

    @Test
    void aRecountOfThousandsOfConversationsGroupsTheirDigits() {
        var logged = EventLogger.captureForTest(() -> MessageCountRecountJob.recount(
                () -> new ConversationService.MessageRecount(1835, 1160), false));

        assertEquals(List.of("INFO Recounted the message counts of 1,835 conversations in <n> ms and corrected 1,160"),
                systemLines(logged));
    }

    @Test
    void anAotTrainingRunSaysSoInTheLineOfASkipAndOfARecount() {
        long id = conversation(agent(), 1);
        ConversationService.sealMessageCounts();

        var skipped = EventLogger.captureForTest(() -> assertEquals(0, boot(true), "recount queries run"));
        store(id, 7);
        var recounted = EventLogger.captureForTest(() -> assertEquals(1, boot(true), "recount queries run"));

        assertEquals(List.of("INFO The message counts were marked settled at the last stop, so none were recounted "
                + "(AOT training run)"), systemLines(skipped));
        assertEquals(List.of("INFO Recounted the message counts of 1 conversation in <n> ms and corrected 1 "
                + "(AOT training run)"), systemLines(recounted));
    }

    @Test
    void theBootTellsTheRecountWhetherThisJvmIsTheAotTrainingRun() {
        var boot = ArchitectureTest.APP_CLASSES.get(MessageCountRecountJob.class).getMethod("doJob");

        assertEquals(List.of("thisJvm"), boot.getMethodCallsFromSelf().stream()
                .filter(call -> call.getTargetOwner().isEquivalentTo(AotTraining.class))
                .map(call -> call.getTarget().getName()).toList());
    }

    @Test
    void aRecountThatFailsIsLoggedAndTheBootGoesOn() {
        var logged = EventLogger.captureForTest(() -> MessageCountRecountJob.recount(() -> {
            throw new IllegalStateException("the database is unavailable");
        }, false));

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
        MessageCountRecountJob.recount(ConversationService::recountMessages, false);
    }

    private static int boot() {
        return boot(false);
    }

    /** The start job's step in a transaction, as the job runs it; how many recount queries it ran. */
    private static int boot(boolean trainingRun) {
        var recounts = new AtomicInteger();
        Tx.run(() -> MessageCountRecountJob.recountUnlessSettled(() -> {
            recounts.incrementAndGet();
            return ConversationService.recountMessages();
        }, trainingRun));
        return recounts.get();
    }

    /** What a restart forgets, and no mark: an earlier class can leave rows uncounted, and a test leaves the seal set. */
    private static void forgetTheSeal() {
        ConversationService.restartMessageCountsForTest();
        Tx.run(() -> ConfigService.delete(MARK));
    }

    /** The mark as stored, read past ConfigService's cache. */
    private static String mark() {
        return Tx.run(() -> {
            Config row = Config.findByKey(MARK);
            return row == null ? null : row.value;
        });
    }

    /** A row {@code conversationId}'s next row counts, saved as a request to edit JClaw's own files is. */
    private static void record(long conversationId) {
        assertNotNull(JclawEditRecords.insert(conversationId, new HashMap<>(Map.of("state", "pending", "task", "t"))));
    }

    private static long agent() {
        return Tx.run(() -> AgentService.create("recount-" + UUID.randomUUID().toString().substring(0, 8), "test",
                "test").id);
    }

    /** A web conversation of {@code agentId} holding {@code rows} user rows. */
    private static long conversation(long agentId, int rows) {
        return Tx.run(() -> {
            var conversation = ConversationService.create(Agent.findById(agentId), "web",
                    "admin-" + UUID.randomUUID());
            IntStream.rangeClosed(1, rows)
                    .forEach(i -> ConversationService.appendUserMessage(conversation, "Request " + i));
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

    /** Each system line as its level and message, with a recount's time in whole milliseconds shown as {@code <n>}. */
    private static List<String> systemLines(List<EventLogger.Captured> logged) {
        return logged.stream().filter(e -> "system".equals(e.category()))
                .map(e -> e.level() + " " + e.message().replaceFirst(" in \\d+ ms ", " in <n> ms ")).toList();
    }
}
