import agents.ConversationSink;
import models.Conversation;
import models.Message;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.ConversationService;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Which commits of a turn's sink cue a conversation's views to read rows (JF-208): a turn's own commits never do, since
 * its frames on the conversation stream carry them and a view reads its rows when it ends; an inline child writing into
 * a conversation nothing owns does, once each commit commits, since no turn's frames carry those rows.
 */
class ConversationSinkCueTest extends TransactionalUnitTest {

    @Test
    void theOwningTurnsCommitsCueNoRows() {
        var conversation = seed("cue-owning");

        var heard = StreamCues.heardWhile(conversation.id, StreamCues.ROWS, () -> onItsOwnThread(() -> {
            var gen = acquire(conversation);
            try {
                var sink = ConversationSink.owningTurn(conversation, true, gen, null, List.of());
                assertTrue(sink.commit(() -> sink.appendAssistantMessage("round one", null)));
                assertTrue(sink.commitReply(() -> sink.appendAssistantMessage("the reply", null)));
            } finally {
                ConversationQueue.releaseOwnership(conversation.id, gen);
            }
        }));

        assertEquals(List.of(), heard, "the turn's frames carry its rows");
        assertEquals(2L, rowsIn(conversation.id));
    }

    @Test
    void anUnfencedOwningTurnsCommitsCueNoRows() {
        var conversation = seed("cue-owning-unfenced");

        var heard = StreamCues.heardWhile(conversation.id, StreamCues.ROWS, () -> onItsOwnThread(() -> {
            var sink = ConversationSink.owningTurn(conversation, false, 0, null, List.of());
            assertTrue(sink.commit(() -> sink.appendAssistantMessage("first", null)));
            assertTrue(sink.commit(() -> sink.appendAssistantMessage("second", null)));
        }));

        assertEquals(List.of(), heard);
        assertEquals(2L, rowsIn(conversation.id));
    }

    @Test
    void theStreamedTurnsSinkCuesNoRows() {
        var conversation = seed("cue-streamed");

        var heard = StreamCues.heardWhile(conversation.id, StreamCues.ROWS, () -> onItsOwnThread(() -> {
            var gen = acquire(conversation);
            try {
                var sink = new ConversationSink(conversation, gen, new AtomicBoolean());
                assertTrue(sink.commit(() -> sink.appendAssistantMessage("streamed", null)));
            } finally {
                ConversationQueue.releaseOwnership(conversation.id, gen);
            }
        }));

        assertEquals(List.of(), heard);
        assertEquals(1L, rowsIn(conversation.id));
    }

    @Test
    void anInlineChildInsideItsParentsTurnCuesNoRows() {
        var conversation = seed("cue-inline-owned");

        var heard = StreamCues.heardWhile(conversation.id, StreamCues.ROWS, () -> onItsOwnThread(() -> {
            var gen = acquire(conversation);
            try {
                var child = ConversationSink.insideParentTurn(conversation, true, gen, null);
                assertTrue(child.commit(() -> child.appendAssistantMessage("child", null)));
            } finally {
                ConversationQueue.releaseOwnership(conversation.id, gen);
            }
        }));

        assertEquals(List.of(), heard, "the parent's turn ends on the stream, and a view reads the rows then");
        assertEquals(1L, rowsIn(conversation.id));
    }

    @Test
    void anInlineChildInAConversationNothingOwnsCuesRowsForEachCommit() {
        var conversation = seed("cue-inline-unowned");

        var heard = StreamCues.heardWhile(conversation.id, StreamCues.ROWS, () -> onItsOwnThread(() -> {
            var child = ConversationSink.insideParentTurn(conversation, false, 0, null);
            assertTrue(child.commit(() -> child.appendAssistantMessage("first", null)));
            assertTrue(child.commit(() -> child.appendAssistantMessage("second", null)));
        }));

        assertEquals(StreamCues.times(2, StreamCues.ROWS), heard);
        assertEquals(2L, rowsIn(conversation.id));
    }

    @Test
    void anInlineChildsCommitInsideAnOpenTransactionCuesRowsOnlyOnceTheTransactionCommits() {
        var conversation = seed("cue-inline-in-tx");
        var beforeCommit = new AtomicReference<List<String>>();

        var heard = StreamCues.heardWhile(conversation.id, StreamCues.ROWS, () -> {
            var child = ConversationSink.insideParentTurn(conversation, false, 0, null);
            beforeCommit.set(StreamCues.heardWhile(conversation.id, StreamCues.ROWS,
                    () -> assertTrue(child.commit(() -> child.appendAssistantMessage("inside", null)))));
            JPA.em().getTransaction().commit();
            JPA.em().getTransaction().begin();
        });

        assertEquals(List.of(), beforeCommit.get(), "a row a view cannot read yet is not cued");
        assertEquals(List.of(StreamCues.ROWS), heard);
    }

    @Test
    void anInlineChildsCommitWhoseTransactionRollsBackCuesNothing() {
        var conversation = seed("cue-inline-rollback");

        var heard = StreamCues.heardWhile(conversation.id, StreamCues.ROWS, () -> {
            var child = ConversationSink.insideParentTurn(conversation, false, 0, null);
            assertTrue(child.commit(() -> child.appendAssistantMessage("rolled back", null)));
            JPA.em().getTransaction().rollback();
            JPA.em().clear();
            JPA.em().getTransaction().begin();
        });

        assertEquals(List.of(), heard);
        assertEquals(0L, rowsIn(conversation.id));
    }

    private static long acquire(Conversation conversation) {
        long gen = ConversationQueue.tryAcquireOwnership(conversation.id,
                new QueuedMessage("go", "web", "admin", conversation.agent), null);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, gen, "test precondition: the conversation is idle");
        return gen;
    }

    private static Conversation seed(String name) {
        var unique = name + "-" + UUID.randomUUID().toString().substring(0, 8);
        return SeparateTx.run(() -> ConversationService.create(
                AgentService.create(unique, "cue-provider", "cue-model", null, null, false), "web", "admin"));
    }

    private static long rowsIn(Long conversationId) {
        return SeparateTx.run(() -> Message.count("conversation.id = ?1", conversationId));
    }

    /** On a thread with no transaction, as a turn's is, so each commit commits on its own. */
    private static void onItsOwnThread(Runnable block) {
        var err = new AtomicReference<Throwable>();
        var t = Thread.ofPlatform().start(() -> {
            try {
                block.run();
            } catch (Throwable ex) {
                err.set(ex);
            }
        });
        try {
            t.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        if (err.get() != null) throw new IllegalStateException(err.get());
    }
}
