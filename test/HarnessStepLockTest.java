import models.Conversation;
import models.SubagentRun;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import services.AgentService;
import services.ConversationService;
import services.Tx;
import tools.HarnessEvent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * JF-1075: an inline coding run saves its steps into its parent's conversation from the run's own thread, while the
 * parent's turn can hold that conversation's row (JF-136). The step must not wait on it, and the conversation's next
 * row counts it.
 */
class HarnessStepLockTest extends TransactionalUnitTest {

    @Test
    void anInlineRunsStepWaitsOnNoLockTheParentsTurnHoldsAndTheNextRowCountsIt() throws Exception {
        var name = "step-lock-" + UUID.randomUUID().toString().substring(0, 8);
        var ids = SeparateTx.run(() -> {
            var agent = AgentService.create(name, "test", "test");
            var conversation = ConversationService.create(agent, "web", "tester");
            var run = new SubagentRun();
            run.parentAgent = agent;
            run.childAgent = agent;
            run.parentConversation = conversation;
            run.childConversation = conversation;
            run.runtime = "acp";
            run.save();
            return new long[] {conversation.id, run.id};
        });
        try {
            Conversation conversation = Tx.run(() -> ConversationService.findById(ids[0]));
            ConversationService.appendUserMessage(conversation, "Refactor the parser.");
            JPA.em().flush();

            var written = onAnotherThread(() -> step(ids[1], "Reading the lexer."));
            var t0 = System.nanoTime();
            written.get(30, TimeUnit.SECONDS);
            var waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(waited < 2_000, "the step waited " + waited + " ms on a lock the turn holds");

            ConversationService.appendAssistantMessage(conversation, "Done.", null);
            assertEquals(List.of(3, 3), storedAndRows(ids[0]));
        } finally {
            deleteDir(AgentService.workspacePath(name));
        }
    }

    private static Void step(long runId, String text) {
        try {
            var persist = Class.forName("tools.SubagentAcpRunner").getDeclaredMethod("persistHarnessStep",
                    Long.class, int.class, HarnessEvent.class);
            persist.setAccessible(true);
            persist.invoke(null, runId, 1, new HarnessEvent(HarnessEvent.Kind.STEP, text, null));
            return null;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The conversation's stored count and its rows, as this transaction reads them. */
    private static List<Integer> storedAndRows(long conversationId) {
        var em = JPA.em();
        int stored = em.createQuery("SELECT c.messageCount FROM Conversation c WHERE c.id = :id", Integer.class)
                .setParameter("id", conversationId).getSingleResult();
        long rows = em.createQuery("SELECT COUNT(m) FROM Message m WHERE m.conversation.id = :id", Long.class)
                .setParameter("id", conversationId).getSingleResult();
        return List.of(stored, (int) rows);
    }

    private static void deleteDir(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var files = Files.walk(dir)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    private static <T> CompletableFuture<T> onAnotherThread(Supplier<T> body) {
        var out = new CompletableFuture<T>();
        Thread.ofVirtual().start(() -> {
            try {
                out.complete(body.get());
            } catch (Throwable t) {
                out.completeExceptionally(t);
            }
        });
        return out;
    }
}
