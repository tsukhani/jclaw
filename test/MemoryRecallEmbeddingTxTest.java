import agents.SystemPromptAssembler;
import memory.JpaMemoryStore;
import memory.MemoryStore;
import memory.MemoryStoreFactory;
import models.Agent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.Tx;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The three-argument recall, which embeds its query inside its caller's transaction, and the
 * store's refusal to embed a blank query.
 *
 * <p>An embedding is a blocking HTTP round-trip and must not run with a pooled DB connection
 * checked out (JCLAW-960), so a turn embeds its message before its recall transaction opens and
 * passes the embedding in: RecallBeforePrologueTest pins that on every turn path. The
 * three-argument form, which the operator introspection and eval endpoints call, owns no such
 * boundary and embeds inline.
 */
class MemoryRecallEmbeddingTxTest extends TransactionalUnitTest {

    private static final String FACT = "The operator keeps the NAS in the basement";
    private static final String QUERY = "where does the NAS live";

    /** Whether each embedder call ran inside a transaction, in call order. */
    private final List<Boolean> embedCalls = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setup() {
        LuceneTestIndex.openForTest();
        Fixtures.deleteDatabase();
        MemoryStoreFactory.reset();
        embedCalls.clear();
        JpaMemoryStore.setEmbedderForTest(_ -> {
            embedCalls.add(JPA.isInsideTransaction());
            return new float[] {1f, 0f, 0f, 0f};
        });
        MemoryStoreFactory.setForTest(new JpaMemoryStore(true, false));
    }

    @AfterEach
    void teardown() {
        JpaMemoryStore.setEmbedderForTest(null);
        MemoryStoreFactory.reset();
        LuceneTestIndex.release();
    }

    private String seedAgentWithMemory() {
        var a = new Agent();
        a.name = "recall-tx-" + System.nanoTime();
        a.modelProvider = "openrouter";
        a.modelId = "gpt-4.1";
        a.save();
        var id = String.valueOf(a.id);
        MemoryStoreFactory.get().store(id, FACT, "fact", 0.6);
        return id;
    }

    @Test
    void withoutAPrecomputedEmbeddingTheCallHappensInsideTheTransaction() {
        var agent = seedAgentWithMemory();

        embedCalls.clear();
        var result = Tx.run(() -> SystemPromptAssembler.recall(agent, QUERY, Set.of()));

        assertEquals(List.of(true), embedCalls, "one embedding call, inside the caller's transaction");
        assertEquals(List.of(FACT), result.selected().stream().map(MemoryStore.MemoryEntry::text).toList());
    }

    @Test
    void embedQueryIsANoOpWhenThereIsNothingToEmbed() {
        // Null flows through search() unchanged and degrades to the keyword leg, which is the
        // same result a missing provider would have produced anyway.
        assertNull(MemoryStoreFactory.get().embedQuery(null));
        assertNull(MemoryStoreFactory.get().embedQuery("   "));
        assertEquals(List.of(), embedCalls, "a blank query must not reach the provider");
    }
}
