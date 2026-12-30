import memory.JpaMemoryStore;
import memory.MemoryForgetLog;
import memory.MemoryStoreFactory;
import models.Agent;
import models.Memory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import tools.MemoryTool;

import java.util.List;
import java.util.Map;

/** What the memory tool does with a stored memory that means the same in other words, with vector memory on. */
class MemoryToolSemanticMatchTest extends TransactionalUnitTest {

    private static final String STORED = "The user relocated to Lisbon in March 2026";
    /** Shares no content word with {@link #STORED}, so only the vectors can match the two. */
    private static final String SAME_MEANING = "Portugal's capital became home this spring";
    private static final String OTHER_FACT = "Espresso is the preferred morning drink";

    private static final Map<String, float[]> EMBEDDINGS = Map.of(
            STORED, new float[] {1f, 0f, 0f, 0f},
            SAME_MEANING, new float[] {0.95f, 0.05f, 0f, 0f},
            OTHER_FACT, new float[] {0f, 1f, 0f, 0f});

    private final MemoryTool tool = new MemoryTool();
    private Agent agent;

    @BeforeEach
    void setup() {
        LuceneTestIndex.openForTest();
        Fixtures.deleteDatabase();
        MemoryForgetLog.clearForTest();
        JpaMemoryStore.setEmbedderForTest(EMBEDDINGS::get);
        MemoryStoreFactory.setForTest(new JpaMemoryStore(true, false));
        agent = new Agent();
        agent.name = "memtool-meaning";
        agent.modelProvider = "openrouter";
        agent.modelId = "gpt-4.1";
        agent.save();
        store(STORED);
    }

    @AfterEach
    void teardown() {
        JpaMemoryStore.setEmbedderForTest(null);
        MemoryStoreFactory.reset();
        MemoryForgetLog.clearForTest();
        LuceneTestIndex.release();
    }

    private String store(String text) {
        return tool.execute("{\"action\":\"store\",\"text\":\"%s\"}".formatted(text), agent);
    }

    private static List<String> remembered() {
        return Memory.find("order by id").<Memory>fetch().stream().map(m -> m.text).toList();
    }

    @Test
    void aStoreWithoutQuestionsFindsTheMemoryThatMeansTheSame() {
        assertEquals("Already remembered: \"" + STORED + "\"", store(SAME_MEANING));

        assertEquals(List.of(STORED), remembered());
    }

    @Test
    void aStoreWithoutQuestionsKeepsAFactOfAnotherMeaning() {
        assertEquals("Remembered [core]: " + OTHER_FACT, store(OTHER_FACT));

        assertEquals(List.of(STORED, OTHER_FACT), remembered());
    }

    @Test
    void aForgetOffersAMemoryThatOnlyMeansTheSameAndRemovesNothing() {
        var reply = tool.execute("{\"action\":\"forget\",\"query\":\"%s\"}".formatted(SAME_MEANING), agent);

        assertEquals("Nothing stored matches \"" + SAME_MEANING + "\" closely enough to forget outright, but these look "
                + "related. Say which to remove:\n- " + STORED + "\n", reply);
        assertEquals(List.of(STORED), remembered());
    }
}
