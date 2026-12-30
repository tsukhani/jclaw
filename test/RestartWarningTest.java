import com.tngtech.archunit.core.domain.JavaCall;
import jobs.ShutdownJob;
import models.Conversation;
import models.Message;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.RestartService;
import services.RestartWarning;
import services.SystemEvents;
import services.Tx;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * JF-1766: every chat still writing a reply is told that JClaw is going down, in its own chat, and none holds the
 * restart back. {@code ChannelTurnStopTest} pins the same on real web and Telegram turns.
 */
class RestartWarningTest extends UnitTest {

    private static final String ASK = "Where to?";
    private static final String WARNED = "assistant: The system is restarting, so this reply stops here. "
            + "Please send your message again in a minute.";
    private static final String STOPPED = "assistant: The system is shutting down, so this reply stops here. "
            + "Please send your message again later.";

    private final List<RestartService.Plan> spawned = new CopyOnWriteArrayList<>();
    private final List<Long> chats = new ArrayList<>();

    @AfterEach
    void clearSeams() throws IOException {
        RestartService.spawnerForTest = null;
        RestartService.resetHandOffForTest();
        chats.forEach(ConversationQueue::forgetForTest);
        Files.deleteIfExists(SystemEvents.file());
        Files.deleteIfExists(RestartService.restartFile("web-chats-warned"));
    }

    @Test
    void aChatThatStartsReplyingWhileMainsRestartWaitsIsWarnedAndDoesNotHoldItBack() throws Exception {
        RestartService.spawnerForTest = spawned::add;
        long asker = chat("web");
        var askingTurn = reply(asker, new AtomicBoolean(), null);
        RestartService.requestRestart("main", asker);
        long other = chat("web");
        var cut = new AtomicBoolean();
        reply(other, cut, null);

        ConversationQueue.releaseOwnership(asker, askingTurn);

        awaitSpawn();
        assertTrue(cut.get(), "its turn is told to stop");
        assertEquals(List.of("user: " + ASK, WARNED), rows(other));
        assertEquals(List.of("user: " + ASK), rows(asker), "the notice after the restart tells the one that asked");
    }

    @Test
    void aChatWhoseChannelRefusesTheWarningOrNeverAnswersIsLeftForTheNoteAndTheRestartGoesAhead() throws Exception {
        RestartService.spawnerForTest = spawned::add;
        long refused = chat("telegram");
        long silent = chat("slack");
        long told = chat("whatsapp");
        var never = new CountDownLatch(1);
        var sent = new CopyOnWriteArrayList<String>();
        reply(refused, new AtomicBoolean(), _ -> false);
        reply(silent, new AtomicBoolean(), _ -> {
            try {
                never.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return false;
        });
        reply(told, new AtomicBoolean(), sent::add);
        try {
            RestartService.requestRestart(null, null);

            assertEquals(1, spawned.size());
            assertEquals(List.of("user: " + ASK), rows(refused), "unanswered, so the next boot's sweep sends its note");
            assertEquals(List.of("user: " + ASK), rows(silent), "unanswered, so the next boot's sweep sends its note");
            assertEquals(List.of("user: " + ASK, WARNED), rows(told));
            assertEquals(List.of(RestartWarning.RESTARTING), sent);
        } finally {
            never.countDown();
        }
    }

    @Test
    void aWarningAChannelDeliversOnlyAfterTheLimitIsKeptSoTheNextStartTellsNobodyTwice() throws Exception {
        RestartService.spawnerForTest = spawned::add;
        long slow = chat("telegram");
        var delivered = new CountDownLatch(1);
        reply(slow, new AtomicBoolean(), _ -> {
            try {
                delivered.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return true;
        });
        try {
            RestartService.requestRestart(null, null);
            assertEquals(List.of("user: " + ASK), rows(slow), "not told within the limit");
        } finally {
            delivered.countDown();
        }

        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of("user: " + ASK, WARNED), rows(slow)));
    }

    @Test
    void aDatabaseCommandWarnsTheChatsTooSinceItStopsJClawAsARestartDoes() throws Exception {
        RestartService.spawnerForTest = spawned::add;
        long chat = chat("web");
        reply(chat, new AtomicBoolean(), null);

        RestartService.requestMaintenance("compact", List.of("--yes"));

        assertEquals(1, spawned.size());
        assertEquals(List.of("user: " + ASK, WARNED), rows(chat));
    }

    @Test
    void aRefusedRestartWarnsNoChat() throws Exception {
        RestartService.spawnerForTest = spawned::add;
        RestartService.requestRestart(null, null);
        long chat = chat("web");
        var turn = reply(chat, new AtomicBoolean(), null);
        try {
            assertThrows(IllegalStateException.class, () -> RestartService.requestRestart(null, null));

            assertEquals(1, spawned.size());
            assertEquals(List.of("user: " + ASK), rows(chat));
        } finally {
            ConversationQueue.releaseOwnership(chat, turn);
        }
    }

    @Test
    void aHelperThatCannotStartLetsTheWarnedChatsGo() {
        RestartService.spawnerForTest = _ -> {
            throw new IllegalStateException("the helper did not start");
        };
        long chat = chat("web");
        reply(chat, new AtomicBoolean(), null);

        assertThrows(IllegalStateException.class, () -> RestartService.requestRestart(null, null));

        assertFalse(ConversationQueue.isBusy(chat), "JClaw stays up, so the chat answers its next message");
    }

    @Test
    void aHelperThatEndsWithJClawStillUpLetsTheChatsGoFreesTheNextRestartAndLeavesNoEvent() throws Exception {
        RestartService.spawnerForTest = spawned::add;
        long asker = chat("web");
        long other = chat("web");
        var askingTurn = reply(asker, new AtomicBoolean(), null);
        reply(other, new AtomicBoolean(), null);
        var helperEnds = new CompletableFuture<Void>();
        // The asker's turn is over once the wait is asked for, so the hand-off is made on this thread, inside the seam.
        ConversationQueue.releaseOwnership(asker, askingTurn);
        RestartService.callWithHelperExitForTest(helperEnds, () -> RestartService.requestRestart("main", asker));
        assertTrue(ConversationQueue.isBusy(other), "held while the restart is under way");
        assertEquals(1, SystemEvents.allForTest().size());

        var errors = EventLogger.captureMatchingForTest(
                e -> "restart".equals(e.category()) && "ERROR".equals(e.level()), seen -> {
                    helperEnds.complete(null);
                    AwaitFixture.await().untilAsserted(() -> assertEquals(1, seen.size()));
                });

        assertEquals(List.of("jclaw.sh ended without stopping JClaw, which stays up. See logs/restart.log"),
                errors.stream().map(EventLogger.Captured::message).toList());
        assertFalse(ConversationQueue.isBusy(other), "the chat answers its next message");
        assertEquals(List.of(), SystemEvents.allForTest(), "no later boot tells anyone about a restart that never ran");
        RestartService.requestRestart(null, null);
        assertEquals(2, spawned.size());
    }

    @Test
    void aStopNothingInJClawAskedForWarnsWithoutPromisingARestart() {
        long web = chat("web");
        long telegram = chat("telegram");
        var sent = new CopyOnWriteArrayList<String>();
        reply(web, new AtomicBoolean(), null);
        reply(telegram, new AtomicBoolean(), sent::add);

        RestartWarning.asJClawStops();

        assertEquals(List.of("user: " + ASK, STOPPED), rows(web));
        assertEquals(List.of("user: " + ASK, STOPPED), rows(telegram));
        assertEquals(List.of(RestartWarning.STOPPING), sent);
    }

    @Test
    void theStopARestartLeadsToWarnsOnlyWhatStartedReplyingSinceAndNotTheChatThatAsked() throws Exception {
        RestartService.spawnerForTest = spawned::add;
        long asker = chat("web");
        long warned = chat("web");
        reply(warned, new AtomicBoolean(), null);
        RestartService.requestRestart("main", asker);
        long late = chat("web");
        reply(late, new AtomicBoolean(), null);
        reply(asker, new AtomicBoolean(), null);

        RestartWarning.asJClawStops();

        assertEquals(List.of("user: " + ASK, WARNED), rows(late));
        assertEquals(List.of("user: " + ASK, WARNED), rows(warned), "told once");
        assertEquals(List.of("user: " + ASK), rows(asker), "the notice after the restart tells the one that asked");
    }

    @Test
    void anUpgradesStopSaysItIsARestart() {
        SystemEvents.record(SystemEvents.Kind.UPGRADE, null, null, "v9.9.9");
        long chat = chat("web");
        reply(chat, new AtomicBoolean(), null);

        RestartWarning.asJClawStops();

        assertEquals(List.of("user: " + ASK, WARNED), rows(chat));
    }

    @Test
    void jclawsStopWarnsTheChatsBeforeItStopsAnyPartOfItself() {
        // doJob itself never runs in a test: it marks the whole test JVM as shutting down.
        var calls = ArchitectureTest.APP_CLASSES.get(ShutdownJob.class).getMethod("doJob").getMethodCallsFromSelf()
                .stream().sorted(Comparator.comparingInt(JavaCall::getLineNumber))
                .map(call -> call.getTarget().getName()).toList();

        assertTrue(calls.contains("asJClawStops"), calls::toString);
        assertTrue(calls.indexOf("asJClawStops") < calls.indexOf("start"), calls::toString);
    }

    private void awaitSpawn() {
        AwaitFixture.await().untilAsserted(() -> assertEquals(1, spawned.size()));
    }

    /** A saved chat of a new agent on {@code channel}, holding one request with no reply. */
    private long chat(String channel) {
        long id = Tx.run(() -> {
            var agent = AgentService.create("jf1766-" + UUID.randomUUID().toString().substring(0, 8), "openrouter",
                    "gpt-4.1");
            var chat = ConversationService.create(agent, channel, "peer-" + UUID.randomUUID());
            ConversationService.appendUserMessage(chat, ASK);
            return chat.id;
        });
        ConversationQueue.forgetForTest(id);
        chats.add(id);
        return id;
    }

    /** Has a turn on {@code cancel} answer {@code chat}, its stop's notice going to {@code notice}; its generation. */
    private static long reply(long chat, AtomicBoolean cancel, @Nullable Predicate<String> notice) {
        Conversation c = Tx.run(() -> {
            Conversation found = Conversation.findById(chat);
            var _ = found.agent.name;
            return found;
        });
        var generation = ConversationQueue.tryAcquireOwnership(chat, c.channelType,
                new ConversationQueue.QueuedMessage(ASK, c.channelType, c.peerId, c.agent), cancel, notice);
        assertTrue(generation >= 0, "the turn owns the conversation");
        return generation;
    }

    /** What {@code chat} holds, as role and text. */
    private static List<String> rows(long chat) {
        return Tx.run(() -> Message.find("conversation.id = ?1 ORDER BY id", chat).<Message>fetch().stream()
                .map(m -> m.role + ": " + m.content).toList());
    }
}
