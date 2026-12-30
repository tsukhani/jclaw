import memory.JpaMemoryStore;
import memory.MemoryReembedService;
import memory.MemoryStore.MemoryEntry;
import memory.MemoryStoreFactory;
import memory.MemoryVectorSettings;
import models.Agent;
import models.Memory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConfigService;
import services.Tx;
import tools.MemoryTool;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * JF-78: a re-embed counts only the memories whose vector landed, says how many did not, and never trades good vectors
 * for an embedding model that is down. The pass runs on a thread of its own, so the rows it reads are committed.
 */
class MemoryReembedServiceTest extends UnitTest {

    private static final String MARKER = "memory.jpa.vector.backfilledForModel";
    private static final String MODEL = "jf78-embedder";
    private static final String AGAIN = " JClaw tries again at its next start, or press Re-embed now.";

    private static final String TEA = "Mara drinks oolong tea every morning";
    private static final String BIKE = "Mara rides a red bicycle to work";
    private static final String DISK = "The backup disk sits in the basement";
    /** Each memory's axis: its vector points along it, and so does its query's, which shares no word with the text. */
    private static final Map<String, Integer> AXIS = Map.of(TEA, 0, BIKE, 1, DISK, 2);
    private static final Map<String, Integer> QUERY_AXIS = Map.of("zonk", 0, "qux", 1, "flurble", 2);

    private volatile int dimensions = 4;
    private volatile boolean down;
    private volatile Consumer<String> onTry = _ -> { };
    private final Set<String> failing = ConcurrentHashMap.newKeySet();
    private final List<String> tried = new CopyOnWriteArrayList<>();
    private Agent agent;

    @BeforeEach
    void setup() {
        LuceneTestIndex.openForTest();
        Fixtures.deleteDatabase();
        ConfigService.set(MemoryVectorSettings.KEY_ENABLED, "true");
        ConfigService.set(MemoryVectorSettings.KEY_MODEL, MODEL);
        ConfigService.set(MARKER, MODEL);
        JpaMemoryStore.setEmbedderForTest(this::embed);
        MemoryStoreFactory.setForTest(new JpaMemoryStore(true, false));
        agent = Tx.run(() -> {
            var a = new Agent();
            a.name = "jf78-reembed";
            a.modelProvider = "openrouter";
            a.modelId = "gpt-4.1";
            a.save();
            return a;
        });
    }

    @AfterEach
    void teardown() {
        JpaMemoryStore.setEmbedderForTest(null);
        MemoryStoreFactory.reset();
        for (var key : List.of(MemoryVectorSettings.KEY_ENABLED, MemoryVectorSettings.KEY_MODEL, MARKER)) {
            ConfigService.delete(key);
        }
        LuceneTestIndex.release();
    }

    /** Queries always get their vector; any text that is neither a query nor a memory gets one while the model is up. */
    private float[] embed(String text) {
        var query = QUERY_AXIS.get(text);
        if (query != null) return axis(query);
        var row = AXIS.get(text);
        if (row == null) return down ? null : axis(0);
        tried.add(text);
        onTry.accept(text);
        return down || failing.contains(text) ? null : axis(row);
    }

    private float[] axis(int axis) {
        var vector = new float[dimensions];
        vector[axis] = 1f;
        return vector;
    }

    /** Stores {@code texts} in this order, each with its vector, and forgets that they were tried. */
    private void seed(String... texts) {
        var store = MemoryStoreFactory.get();
        for (var text : texts) {
            store.embedStored(Tx.run(() -> store.storeDeferred(String.valueOf(agent.id), text, "fact", 0.6)));
        }
        tried.clear();
    }

    /** The memories found by meaning alone, so those with a vector in the index. */
    private Set<String> withAVector() {
        return QUERY_AXIS.keySet().stream()
                .flatMap(query -> Tx.run(() -> MemoryStoreFactory.get().search(String.valueOf(agent.id), query, 5)).stream())
                .map(MemoryEntry::text).collect(Collectors.toUnmodifiableSet());
    }

    private static MemoryReembedService.Status pass(Supplier<String> start) {
        assertNull(start.get(), "the pass must start");
        AwaitFixture.await().until(() -> !MemoryReembedService.status().running());
        return MemoryReembedService.status();
    }

    @Test
    void aPassThatEmbedsEveryMemoryMarksThemUpToDate() {
        ConfigService.set(MARKER, "another-model");
        seed(TEA, BIKE, DISK);

        var status = pass(MemoryReembedService::start);

        assertNull(status.error());
        assertTrue(status.upToDate());
        assertEquals(3, status.processed());
        assertEquals(Set.of(TEA, BIKE, DISK), withAVector());
    }

    @Test
    void aPassInWhichEveryEmbedFailsSaysSoAndIsNotUpToDate() {
        seed(TEA, BIKE);
        failing.addAll(Set.of(TEA, BIKE));

        var status = pass(MemoryReembedService::start);

        assertEquals("2 of 2 memories could not be embedded." + AGAIN, status.error());
        assertFalse(status.upToDate());
    }

    @Test
    void aMemoryTheModelRefusesIsCountedAndTheOthersAreStillEmbedded() {
        seed(TEA, BIKE, DISK);
        failing.add(BIKE);

        var status = pass(MemoryReembedService::start);

        assertEquals("1 of 3 memories could not be embedded." + AGAIN, status.error());
        assertFalse(status.upToDate());
        assertEquals(List.of(TEA, BIKE, DISK), tried);
        assertEquals(Set.of(TEA, DISK), withAVector());
    }

    @Test
    void aReembedWhileTheModelIsDownLeavesTheStoredVectorsAlone() {
        seed(TEA, BIKE);
        down = true;

        var status = pass(MemoryReembedService::start);

        assertEquals("The embedding model returned no vector for a test text, so the stored memories were left as they were.",
                status.error());
        assertTrue(status.upToDate(), "every memory still has the vector it had");
        assertEquals(Set.of(TEA, BIKE), withAVector());
    }

    @Test
    void aModelThatGoesDownDuringAPassEndsIt() {
        seed(TEA, BIKE, DISK);
        onTry = text -> down = BIKE.equals(text);

        var status = pass(MemoryReembedService::start);

        assertEquals(List.of(TEA, BIKE), tried, "no memory is tried once the model is known to be down");
        assertEquals("2 of 3 memories could not be embedded." + AGAIN, status.error());
        assertFalse(status.upToDate());
        assertEquals(Set.of(TEA), withAVector());
    }

    @Test
    void aMemoryDeletedDuringAPassIsNoFailure() {
        seed(TEA, BIKE);
        onTry = text -> {
            if (TEA.equals(text)) Tx.run(() -> Memory.find("text", BIKE).<Memory>first().deleteWithLineage());
        };

        var status = pass(MemoryReembedService::start);

        assertNull(status.error());
        assertTrue(status.upToDate());
        assertEquals(List.of(TEA), tried);
    }

    @Test
    void aMemoryThatFailsWhileAPassRunsKeepsItFromBeingUpToDate() {
        seed(TEA);
        onTry = _ -> MemoryReembedService.invalidateBackfillMarker();

        var status = pass(MemoryReembedService::start);

        assertEquals("A memory saved during the run could not be embedded." + AGAIN, status.error());
        assertFalse(status.upToDate());
    }

    // ─── The pass a start makes ───

    @Test
    void theNextStartEmbedsWhatFailedAndMarksTheMemoriesUpToDate() {
        seed(TEA, BIKE);
        failing.add(DISK);
        seed(DISK);
        MemoryReembedService.invalidateBackfillMarker();
        failing.clear();

        var status = pass(MemoryReembedService::resume);

        assertNull(status.error());
        assertTrue(status.upToDate());
        assertEquals(Set.of(TEA, BIKE, DISK), withAVector());
    }

    @Test
    void aStartThatFillsAGapDropsNoVectorItCannotReplace() {
        seed(TEA, BIKE, DISK);
        MemoryReembedService.invalidateBackfillMarker();
        failing.addAll(Set.of(TEA, BIKE));

        var status = pass(MemoryReembedService::resume);

        assertEquals("2 of 3 memories could not be embedded." + AGAIN, status.error());
        assertFalse(status.upToDate());
        assertEquals(Set.of(TEA, BIKE, DISK), withAVector());
    }

    @Test
    void theStartAfterARebuildThatFellShortFillsInPlaceToo() {
        seed(TEA, BIKE);
        failing.add(BIKE);
        assertEquals("1 of 2 memories could not be embedded." + AGAIN, pass(MemoryReembedService::start).error());
        failing.add(TEA);

        assertEquals("2 of 2 memories could not be embedded." + AGAIN, pass(MemoryReembedService::resume).error());

        assertEquals(Set.of(TEA), withAVector());
    }

    @Test
    void aStartWhileTheModelIsStillDownTriesOneMemoryAndStops() {
        seed(TEA, BIKE, DISK);
        MemoryReembedService.invalidateBackfillMarker();
        down = true;

        var status = pass(MemoryReembedService::resume);

        assertEquals(List.of(TEA), tried);
        assertEquals("3 of 3 memories could not be embedded." + AGAIN, status.error());
        assertFalse(status.upToDate());
        assertEquals(Set.of(TEA, BIKE, DISK), withAVector());
    }

    @Test
    void theStartAfterAModelSwitchReplacesTheOldModelsVectors() {
        seed(TEA, BIKE);
        ConfigService.set(MARKER, "another-model");
        dimensions = 3;

        var status = pass(MemoryReembedService::resume);

        assertNull(status.error(), "an index holding the old model's 4 dimensions refuses the new model's 3");
        assertTrue(status.upToDate());
        assertEquals(Set.of(TEA, BIKE), withAVector());
    }

    @Test
    void theStartAfterAModelSwitchLeavesTheMemoriesAloneWhileTheNewModelIsDown() {
        seed(TEA, BIKE);
        ConfigService.set(MARKER, "another-model");
        down = true;

        var status = pass(MemoryReembedService::resume);

        assertEquals("The embedding model returned no vector for a test text, so the stored memories were left as they were.",
                status.error());
        assertFalse(status.upToDate());
        assertEquals(Set.of(TEA, BIKE), withAVector());
    }

    // ─── The memory tool ───

    @Test
    void rememberingAMemoryWhileTheModelIsDownAsksForAReembed() {
        down = true;

        assertEquals("Remembered [fact]: " + TEA, remember(TEA));

        assertFalse(MemoryReembedService.upToDate());
    }

    @Test
    void rememberingAMemoryThatIsEmbeddedStaysUpToDate() {
        assertEquals("Remembered [fact]: " + TEA, remember(TEA));

        assertTrue(MemoryReembedService.upToDate());
        assertEquals(Set.of(TEA), withAVector());
    }

    private String remember(String text) {
        return new MemoryTool().execute(
                "{\"action\":\"store\",\"category\":\"fact\",\"text\":\"%s\"}".formatted(text), agent);
    }
}
