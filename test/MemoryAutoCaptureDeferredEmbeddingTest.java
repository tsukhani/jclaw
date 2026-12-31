import memory.JpaMemoryStore;
import memory.MemoryAutoCapture;
import memory.MemoryReembedService;
import memory.MemoryStoreFactory;
import memory.MemoryVectorSettings;
import models.Agent;
import models.Memory;
import models.MemoryEmbeddingGap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import services.ConfigService;
import services.EventLogger;
import utils.CircuitBreaker;

import java.util.List;
import java.util.Map;

/**
 * JCLAW-807-follow-up: the auto-capture apply phase must persist the survivor rows
 * inside its write tx but generate + write their (blocking) vector embeddings
 * AFTER that tx commits — so a pooled DB connection is never pinned across the
 * embedding HTTP round-trip. This drives {@link MemoryAutoCapture#capture} through
 * a real vector-enabled {@link JpaMemoryStore} (Lucene HNSW backend, canned
 * embeddings via the {@code setEmbedderForTest} seam) pinned behind
 * {@link MemoryStoreFactory}, and asserts the row is both persisted AND ultimately
 * embedded — proof the deferred post-commit pass ran. The store pinned behind the
 * JVM-global {@code MemoryStoreFactory} is reset after each test, so no later test
 * observes it.
 */
class MemoryAutoCaptureDeferredEmbeddingTest extends TransactionalUnitTest {

    private static final String FACT = "The user relocated to Lisbon in March 2026";
    /** Zero lexical overlap with FACT — only a written vector can recall via it. */
    private static final String KNN_QUERY = "zonk qux flurble widgets";

    private static final String MARKER = "memory.jpa.vector.backfilledForModel";
    private static final String TWO_FACTS = """
            {"memories":[
              {"text":"Mara drinks oolong tea every morning","category":"fact","importance":0.6},
              {"text":"The backup disk sits in the basement","category":"fact","importance":0.6}]}
            """;

    private static final Map<String, float[]> EMBEDDINGS = Map.of(
            FACT, new float[] {1f, 0f, 0f, 0f},
            KNN_QUERY, new float[] {0.95f, 0.05f, 0f, 0f});

    @BeforeEach
    void setup() {
        LuceneTestIndex.openForTest();
        Fixtures.deleteDatabase();
        MemoryStoreFactory.reset();
        JpaMemoryStore.setEmbedderForTest(EMBEDDINGS::get);
        // Vector-enabled Lucene-dialect store (the switch itself stays off) so capture()
        // exercises the deferred embedding path end to end.
        ConfigService.set(MemoryVectorSettings.KEY_MODEL, "jf78-embedder");
        MemoryStoreFactory.setForTest(new JpaMemoryStore(true, false));
        ConfigService.set(MARKER, "jf78-embedder");
    }

    @AfterEach
    void teardown() {
        JpaMemoryStore.setEmbedderForTest(null);
        MemoryStoreFactory.reset();
        ConfigService.delete(MemoryVectorSettings.KEY_MODEL);
        ConfigService.delete(MARKER);
        LuceneTestIndex.release();
    }

    private CircuitBreaker freshBreaker() {
        return new CircuitBreaker(20, 0.5, 5, 30_000L);
    }

    /** Create a real agent — memories carry a real FK (JCLAW-537). */
    private String agentId(String name) {
        var a = new Agent();
        a.name = name;
        a.modelProvider = "openrouter";
        a.modelId = "gpt-4.1";
        a.save();
        return String.valueOf(a.id);
    }

    @Test
    void captureStoresTheRowAndEmbedsItAfterTheWriteTx() {
        var agent = agentId("cap-defer");
        MemoryAutoCapture.Extractor extractor = _ ->
                "{\"memories\":[{\"text\":\"" + FACT + "\",\"category\":\"fact\",\"importance\":0.6}]}";

        var result = MemoryAutoCapture.capture(agent, "cap-defer",
                "I just moved to Lisbon in March for a new role", "Noted your move.",
                extractor, freshBreaker());

        assertEquals(1, result.captured(), "the survivor row must be persisted");
        var store = MemoryStoreFactory.get();
        assertEquals(1, store.list(agent).size());
        // KNN_QUERY has zero lexical overlap with FACT, so recall via it can only come
        // from a written vector — proof the post-commit embedding pass ran (the embedding
        // was neither skipped nor left deferred).
        var recalled = store.search(agent, KNN_QUERY, 5);
        assertFalse(recalled.isEmpty(), "the deferred embedding pass must ultimately write the vector");
        assertEquals(FACT, recalled.getFirst().text());
    }

    /** What capturing {@link #TWO_FACTS} logs about its embeddings. */
    private List<String> embeddingWarnings(String agentName) {
        var agent = agentId(agentName);
        var events = EventLogger.captureForTest(() -> assertEquals(2, MemoryAutoCapture.capture(agent, agentName,
                "I drink oolong tea each morning, and my backup disk is in the basement", "Noted.",
                _ -> TWO_FACTS, freshBreaker()).captured()));
        return events.stream().filter(e -> "WARN".equals(e.level())).map(EventLogger.Captured::message)
                .filter(message -> message.startsWith("Auto-capture")).toList();
    }

    @Test
    void aCaptureWhoseEmbedsFailWarnsWithTheRealCountAndAsksForAReembed() {
        JpaMemoryStore.setEmbedderForTest(_ -> null);

        assertEquals(List.of("Auto-capture stored 2 memory(ies) but embedded only 0"), embeddingWarnings("cap-down"));
        assertFalse(MemoryReembedService.upToDate());
    }

    @Test
    void aCaptureWhoseEmbedsAllLandWarnsOfNothingAndStaysUpToDate() {
        JpaMemoryStore.setEmbedderForTest(text -> new float[] {text.contains("tea") ? 1f : 0f, 1f, 0f, 0f});

        assertEquals(List.of(), embeddingWarnings("cap-up"));
        assertTrue(MemoryReembedService.upToDate());
    }

    @Test
    void aCaptureWithVectorMemoryOffWarnsOfNothingAndLeavesItsMemoriesDue() {
        MemoryStoreFactory.setForTest(new JpaMemoryStore(false, false));

        assertEquals(List.of(), embeddingWarnings("cap-off"));
        assertFalse(MemoryReembedService.upToDate());
        assertEquals(2, Memory.countEmbeddingGap(MemoryEmbeddingGap.DUE));
    }
}
