import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import services.ConversationService;
import services.Tx;
import tools.JclawEditRecords;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * JF-339: a request's record is written from its tool call's own thread, while the turn's transaction, as the
 * synchronous {@code /api/chat/send} route's does, holds the conversation row (JF-136). The write must not wait on it.
 */
class JclawEditRecordLockTest extends TransactionalUnitTest {

    @Test
    void aRecordWrittenFromAToolsThreadWaitsOnNoLockTheTurnHolds() throws Exception {
        var ids = SeparateTx.run(() -> {
            var agent = new Agent();
            agent.name = "jedit-lock-" + UUID.randomUUID().toString().substring(0, 8);
            agent.modelProvider = "test";
            agent.modelId = "test";
            agent.save();
            return new long[] {agent.id, ConversationService.create(agent, "web", "tester").id};
        });
        Conversation conversation = Tx.run(() -> ConversationService.findById(ids[1]));
        conversation.messageCount++;
        conversation.save();
        JPA.em().flush();

        var written = onAnotherThread(() -> {
            var id = JclawEditRecords.insert(ids[1], new HashMap<>(Map.of("state", "pending", "task", "t")));
            JclawEditRecords.update(ids[1], id, Map.of("state", "declined"));
            return id;
        });
        var t0 = System.nanoTime();
        var recordId = written.get(30, TimeUnit.SECONDS);
        var waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertNotNull(recordId, "the record was written");
        assertTrue(waited < 2_000, "the write waited " + waited + " ms on a lock the turn holds");
        assertEquals(Map.of("state", "declined", "task", "t"), onAnotherThread(() -> JclawEditRecords.read(recordId))
                .get(10, TimeUnit.SECONDS));
    }

    private static <T> CompletableFuture<T> onAnotherThread(java.util.function.Supplier<T> body) {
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
