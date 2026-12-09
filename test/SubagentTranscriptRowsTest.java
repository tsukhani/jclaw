import agents.ConversationSink;
import models.Agent;
import models.Conversation;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.ConversationService;
import services.ConversationTurnStream;
import services.NotificationBus;
import services.Tx;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The bus event a subagent's transcript panel reads on (JF-208): each commit in the own conversation of a run still
 * running, and each row saved there outside its turn, publishes {@code subagentrun.rows} once it commits; an ended
 * run's, an inline run's, a coding run's and any other conversation's publish nothing. The panel reads on the bus,
 * which a tab holds anyway, rather than holding a stream of the child conversation for as long as the run lasts.
 */
class SubagentTranscriptRowsTest extends UnitTest {

    private static final String ROWS = NotificationBus.BUS_SUBAGENT_RUN_ROWS;

    private final List<Map<String, Object>> heard = new CopyOnWriteArrayList<>();
    private final List<Long> watched = new CopyOnWriteArrayList<>();
    private final List<Long> runs = new ArrayList<>();
    private Runnable unsubscribe = () -> {};

    private record Seed(Long parentAgentId, Long childAgentId, Conversation parent, Conversation child) {}

    @BeforeEach
    void listen() {
        // The bus carries every thread's events, an earlier class's still finishing included.
        unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (ROWS.equals(type) && watched.contains(data.get("childConversationId"))) heard.add(data);
        });
    }

    @AfterEach
    void endRunsAndStopListening() throws Exception {
        unsubscribe.run();
        for (var runId : runs) store("persistTerminalRun",
                new Class<?>[]{Long.class, SubagentRun.Status.class, String.class}, runId, SubagentRun.Status.COMPLETED,
                "done");
    }

    @Test
    void eachCommitOfTheChildsTurnTellsItsTranscriptOnceItCommits() throws Exception {
        var seed = seed("commits");
        long runId = start(seed, false);

        var gen = acquire(seed.child());
        try {
            var sink = ConversationSink.owningTurn(seed.child(), true, gen, null, List.of());
            assertTrue(sink.commit(() -> sink.appendAssistantMessage("round one", null)));
            assertTrue(sink.commit(() -> sink.appendAssistantMessage("round two", null)));
            assertTrue(sink.commitReply(() -> sink.appendAssistantMessage("the reply", null)));
        } finally {
            ConversationQueue.releaseOwnership(seed.child().id, gen);
        }

        assertEquals(List.of(rows(runId, seed), rows(runId, seed), rows(runId, seed)), heard);
    }

    @Test
    void aRowSavedInTheChildOutsideItsTurnTellsItsTranscriptOnlyOnceItCommits() throws Exception {
        var seed = seed("outside");
        long runId = start(seed, false);
        var beforeCommit = new ArrayList<Map<String, Object>>();

        Tx.run(() -> {
            ConversationTurnStream.rowsSaved(seed.child().id);
            beforeCommit.addAll(heard);
        });

        assertEquals(List.of(), beforeCommit, "a row the panel cannot read yet is not announced");
        assertEquals(List.of(rows(runId, seed)), heard);
    }

    @Test
    void aCommitTheTurnLostTellsNothing() throws Exception {
        var seed = seed("refused");
        start(seed, false);

        var gen = acquire(seed.child());
        ConversationQueue.releaseOwnership(seed.child().id, gen);
        var sink = ConversationSink.owningTurn(seed.child(), true, gen, null, List.of());
        assertFalse(sink.commit(() -> sink.appendAssistantMessage("too late", null)));

        assertEquals(List.of(), heard);
    }

    @Test
    void onceTheRunHasEndedItsConversationTellsNothing() throws Exception {
        var seed = seed("ended");
        long runId = start(seed, false);
        ConversationTurnStream.rowsSaved(seed.child().id);

        store("persistTerminalRun", new Class<?>[]{Long.class, SubagentRun.Status.class, String.class},
                runId, SubagentRun.Status.COMPLETED, "done");
        ConversationTurnStream.rowsSaved(seed.child().id);

        assertEquals(List.of(rows(runId, seed)), heard);
    }

    @Test
    void theParentsConversationTellsNothing() throws Exception {
        var seed = seed("parent");
        start(seed, false);
        watched.add(seed.parent().id);

        ConversationTurnStream.rowsSaved(seed.parent().id);

        assertEquals(List.of(), heard);
    }

    @Test
    void anInlineRunWritingIntoItsParentsConversationTellsNothing() throws Exception {
        var seed = seed("inline");
        insert(seed, seed.parent().id, false);
        watched.add(seed.parent().id);

        ConversationTurnStream.rowsSaved(seed.parent().id);

        assertEquals(List.of(), heard, "the parent's own views follow that conversation");
    }

    @Test
    void aCodingRunsConversationTellsNothing() throws Exception {
        var seed = seed("coding");
        start(seed, true);

        ConversationTurnStream.rowsSaved(seed.child().id);

        assertEquals(List.of(), heard, "a coding run's panel reads its steps");
    }

    private Map<String, Object> rows(long runId, Seed seed) {
        return Map.of("runId", runId, "childConversationId", seed.child().id);
    }

    private long start(Seed seed, boolean coding) throws Exception {
        watched.add(seed.child().id);
        return insert(seed, seed.child().id, coding);
    }

    private long insert(Seed seed, Long childConvId, boolean coding) throws Exception {
        var runId = (Long) store("insertSubagentRun",
                new Class<?>[]{Long.class, Long.class, Long.class, Long.class, Long.class, String.class, boolean.class},
                seed.parentAgentId(), seed.childAgentId(), seed.parent().id, null, childConvId, "rows", coding);
        runs.add(runId);
        return runId;
    }

    private static long acquire(Conversation conversation) {
        long gen = ConversationQueue.tryAcquireOwnership(conversation.id,
                new QueuedMessage("go", "web", "admin", conversation.agent), null);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, gen, "test precondition: the conversation is idle");
        return gen;
    }

    private static Seed seed(String tag) {
        var nonce = tag + System.nanoTime();
        return Tx.run(() -> {
            Agent parent = AgentService.create("rows-p-" + nonce, "openrouter", "gpt-4.1");
            Agent child = AgentService.create("rows-c-" + nonce, "openrouter", "gpt-4.1");
            return new Seed(parent.id, child.id, ConversationService.create(parent, "web", "admin"),
                    ConversationService.create(child, "web", "admin"));
        });
    }

    // SubagentRunStore is package-private in tools; SubagentRunEventsTest reaches it the same way.
    private static Object store(String name, Class<?>[] types, Object... args) throws Exception {
        var method = Class.forName("tools.SubagentRunStore").getDeclaredMethod(name, types);
        method.setAccessible(true);
        try {
            return method.invoke(null, args);
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }
    }
}
