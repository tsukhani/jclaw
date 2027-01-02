import memory.JpaMemoryStore;
import memory.MemoryReembedService;
import memory.MemoryStore.EmbedOutcome;
import memory.MemoryStore.MemoryEntry;
import memory.MemoryStoreFactory;
import memory.MemoryVectorSettings;
import models.Agent;
import models.Memory;
import models.MemoryEmbeddingGap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.ConfigService;
import services.Tx;
import services.search.DirectLuceneMessageSearchRepository;
import services.search.LuceneIndexer;
import services.search.SearchIndexRebuild;
import services.search.SearchIndexState;
import tools.MemoryTool;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * JF-78: a re-embed counts only the memories whose vector landed, says how many did not, and never trades good vectors
 * for an embedding model that is down. JF-1793: the next start tries only the memories that failed, and one the model
 * refuses is counted apart and left alone. The pass runs on a thread of its own, so the rows it reads are committed.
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
    /** The texts the model gives no vector for while it embeds the others. */
    private final Set<String> failing = ConcurrentHashMap.newKeySet();
    /** The texts whose vector has a size the index does not take, so it is made and not saved. */
    private final Set<String> unsaved = ConcurrentHashMap.newKeySet();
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
        if (unsaved.contains(text)) return new float[] {1f, 0f};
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

    private List<String> foundByWords(String query) {
        return Tx.run(() -> new JpaMemoryStore(false, false).search(String.valueOf(agent.id), query, 5)).stream()
                .map(MemoryEntry::text).toList();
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
    void aMemoryTheModelRefusesIsCountedApartAndLeavesNothingForTheNextStart() {
        seed(TEA, BIKE, DISK);
        failing.add(BIKE);

        var status = pass(MemoryReembedService::start);

        assertNull(status.error());
        assertTrue(status.upToDate(), "a start embeds only while the memories are not up to date");
        assertEquals(1, status.refused());
        assertEquals(List.of(TEA, BIKE, BIKE, DISK), tried);
        assertEquals(Set.of(TEA, DISK), withAVector());
        assertEquals(List.of(BIKE), foundByWords("bicycle"));
    }

    @Test
    void aMemoryRefusedOnceAndThenEmbeddedIsNotRefused() {
        seed(TEA, BIKE);
        failing.add(TEA);
        onTry = text -> {
            if (tried.size() == 2) failing.clear();
        };

        var status = pass(MemoryReembedService::start);

        assertEquals(List.of(TEA, TEA, BIKE), tried);
        assertTrue(status.upToDate());
        assertEquals(0, status.refused());
        assertEquals(Set.of(TEA, BIKE), withAVector());
    }

    @Test
    void aVectorThatCannotBeSavedIsNoRefusalAndStaysDue() {
        seed(TEA, BIKE, DISK);
        unsaved.add(BIKE);

        var status = pass(MemoryReembedService::start);

        assertEquals("1 of 3 memories could not be embedded." + AGAIN, status.error());
        assertFalse(status.upToDate());
        assertEquals(0, status.refused());
        assertEquals(List.of(TEA, BIKE, DISK), tried);
        assertEquals(Set.of(TEA, DISK), withAVector());

        unsaved.clear();
        tried.clear();
        assertTrue(pass(MemoryReembedService::resume).upToDate());
        assertEquals(List.of(BIKE), tried);
    }

    // ─── A refused memory gets another try ───

    @Test
    void reembedNowTriesARefusedMemoryAgain() {
        refuseBike();

        var status = pass(MemoryReembedService::start);

        assertEquals(0, status.refused());
        assertEquals(Set.of(TEA, BIKE), withAVector());
    }

    @Test
    void anotherModelTriesARefusedMemoryAgain() {
        refuseBike();
        ConfigService.set(MARKER, "another-model");
        assertEquals(0, MemoryReembedService.status().refused(), "the other model refused it, not this one");

        var status = pass(MemoryReembedService::resume);

        assertEquals(0, status.refused());
        assertEquals(Set.of(TEA, BIKE), withAVector());
    }

    @Test
    void aRefusedMemoryWhoseTextChangesIsNoLongerRefused() {
        refuseBike();
        var id = Tx.run(() -> {
            Memory memory = Memory.find("text", BIKE).first();
            memory.text = DISK;
            memory.save();
            return memory.id;
        });

        assertEquals(EmbedOutcome.EMBEDDED, MemoryStoreFactory.get().embedStored(String.valueOf(id)));

        assertEquals(0, MemoryReembedService.status().refused());
        assertEquals(Set.of(TEA, DISK), withAVector());
    }

    /** Leaves TEA with its vector and BIKE refused, by a model that has since learned to embed it. */
    private void refuseBike() {
        seed(TEA, BIKE);
        failing.add(BIKE);
        assertEquals(1, pass(MemoryReembedService::start).refused());
        failing.clear();
    }

    @Test
    void savingAMemoryReadEarlierKeepsWhatItsVectorLacks() {
        seed(TEA);
        Tx.run(() -> {
            Memory read = Memory.find("text", TEA).first();
            SeparateTx.run(() -> Memory.setEmbeddingGap(read.id, MemoryEmbeddingGap.DUE));
            read.importance = 0.9;
            read.save();
        });

        assertEquals(1L, Tx.run(() -> Memory.countEmbeddingGap(MemoryEmbeddingGap.DUE)));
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
    void aMemorySavedDuringAPassWithoutItsVectorIsTheOneTheNextStartTries() {
        seed(TEA);
        onTry = text -> {
            if (!TEA.equals(text)) return;
            failing.add(BIKE);
            remember(BIKE);
        };

        var status = pass(MemoryReembedService::start);

        assertEquals("A memory saved during the run could not be embedded." + AGAIN, status.error());
        assertFalse(status.upToDate());

        failing.clear();
        tried.clear();
        assertTrue(pass(MemoryReembedService::resume).upToDate());
        assertEquals(List.of(BIKE), tried);
    }

    @Test
    void vectorsLostWhileAPassRunsMakeTheNextStartTryEveryMemory() {
        seed(TEA, BIKE);
        onTry = _ -> MemoryReembedService.invalidateBackfillMarker();

        var status = pass(MemoryReembedService::start);

        assertEquals("Some memories may have lost their vectors during the run." + AGAIN, status.error());
        assertFalse(status.upToDate());

        onTry = _ -> { };
        tried.clear();
        assertTrue(pass(MemoryReembedService::resume).upToDate());
        assertEquals(List.of(TEA, BIKE), tried);
    }

    // ─── The pass a start makes ───

    @Test
    void theStartAfterAnOutageTriesOnlyWhatTheRunDidNotReach() {
        seed(TEA, BIKE, DISK);
        onTry = text -> down = BIKE.equals(text);
        pass(MemoryReembedService::start);
        onTry = _ -> { };
        down = false;
        tried.clear();

        var status = pass(MemoryReembedService::resume);

        assertEquals(List.of(BIKE, DISK), tried);
        assertTrue(status.upToDate());
        assertEquals(Set.of(TEA, BIKE, DISK), withAVector());
    }

    @Test
    void aStartDuringAnOutageAddsNoMemoryToTheDueOnes() {
        failing.addAll(Set.of(TEA, DISK));
        seed(TEA, BIKE, DISK);
        MemoryReembedService.memoriesAreDue();
        down = true;

        assertEquals("2 of 2 memories could not be embedded." + AGAIN, pass(MemoryReembedService::resume).error());
        assertEquals(List.of(TEA), tried);

        down = false;
        failing.clear();
        tried.clear();
        assertTrue(pass(MemoryReembedService::resume).upToDate());
        assertEquals(List.of(TEA, DISK), tried);
    }

    @Test
    void theFirstStartAfterAnUpgradeThatFindsAnUnfinishedPassTriesEveryMemoryInPlace() {
        seed(TEA, BIKE);
        ConfigService.set(MARKER, "incomplete:" + MODEL);
        unsaved.add(BIKE);

        assertEquals("1 of 2 memories could not be embedded." + AGAIN, pass(MemoryReembedService::resume).error());
        assertEquals(List.of(TEA, BIKE), tried);
        assertEquals(Set.of(TEA, BIKE), withAVector(), "a vector that is not replaced is not dropped");

        tried.clear();
        assertEquals("1 of 1 memories could not be embedded." + AGAIN, pass(MemoryReembedService::resume).error());
        assertEquals(List.of(BIKE), tried);
    }

    @Test
    void aPassThatFindsVectorMemoryOffLeavesTheMemoriesDue() {
        seed(TEA);
        ConfigService.set(MARKER, "incomplete:" + MODEL);
        MemoryStoreFactory.setForTest(new JpaMemoryStore(false, false));

        assertEquals("1 of 1 memories could not be embedded." + AGAIN, pass(MemoryReembedService::resume).error());

        assertFalse(MemoryReembedService.upToDate());
        assertEquals(0, MemoryReembedService.status().refused());
    }

    /** The repair writes the memories' text over their documents, so every vector is made again (JF-1849). */
    @Test
    void anIndexAFailedWriteClosedGetsEveryMemorysVectorBackWithoutARestart() throws Exception {
        seed(TEA, BIKE);
        new DirectLuceneMessageSearchRepository().init();
        LuceneFaults.failAWrite(LuceneIndexer.Scope.MEMORY, () -> seed(DISK));

        LuceneFaults.tick();
        AwaitFixture.await().untilAsserted(() -> assertEquals(Set.of(TEA, BIKE, DISK), withAVector()));
        AwaitFixture.await().until(MemoryReembedService::upToDate);

        assertEquals(List.of(DISK), foundByWords("basement"));
    }

    /** The pass may have gone by memories whose vectors the repair then lost, so another follows it. */
    @Test
    void anIndexRepairedDuringAPassGetsItsVectorsOnceThatPassHasEnded() throws Exception {
        seed(TEA, BIKE, DISK);
        new DirectLuceneMessageSearchRepository().init();
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        onTry = text -> {
            if (!text.equals(DISK) || release.getCount() == 0) return;
            reached.countDown();
            try {
                assertTrue(release.await(30, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        };
        assertNull(MemoryReembedService.start());
        assertTrue(reached.await(30, TimeUnit.SECONDS));
        LuceneFaults.failAWrite(LuceneIndexer.Scope.MEMORY, () -> { });
        SearchIndexRebuild.callWithBackfillPagesForTest(10, (_, _) -> { }, () -> {
            LuceneFaults.tick();
            return null;
        });
        AwaitFixture.await().until(() -> SearchIndexRebuild.state().phase() == SearchIndexState.Phase.FINISHED);
        assertTrue(MemoryReembedService.status().running());
        release.countDown();
        AwaitFixture.await().until(() -> !MemoryReembedService.status().running());
        assertFalse(MemoryReembedService.upToDate());

        LuceneFaults.tick();

        AwaitFixture.await().until(MemoryReembedService::upToDate);
        assertEquals(Set.of(TEA, BIKE, DISK), withAVector());
    }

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
    void theNextStartTriesOnlyTheMemoryThatFailed() {
        seed(TEA, BIKE);
        down = true;
        remember(DISK);
        down = false;
        tried.clear();

        var status = pass(MemoryReembedService::resume);

        assertEquals(List.of(DISK), tried);
        assertNull(status.error());
        assertTrue(status.upToDate());
        assertEquals(Set.of(TEA, BIKE, DISK), withAVector());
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

    // ─── JF-1798: memories saved while the model that embedded the others is not in use ───

    /** Applies the two settings as Settings does, which gives JClaw a new store. */
    private static void pick(boolean on, String model) {
        ConfigService.set(MemoryVectorSettings.KEY_ENABLED, String.valueOf(on));
        ConfigService.set(MemoryVectorSettings.KEY_MODEL, model);
        MemoryStoreFactory.setForTest(new JpaMemoryStore(MemoryVectorSettings.enabled(), false));
    }

    /** Saves BIKE under these settings, goes back to the first ones, and checks that only BIKE is then embedded. */
    private void bikeSavedUnder(boolean on, String model) {
        seed(TEA);
        pick(on, model);
        remember(BIKE);
        pick(true, MODEL);
        tried.clear();

        assertFalse(MemoryReembedService.upToDate(), "a memory without this model's vector is due");
        var status = pass(MemoryReembedService::resume);

        assertEquals(List.of(BIKE), tried);
        assertTrue(status.upToDate());
        assertEquals(Set.of(TEA, BIKE), withAVector());
    }

    @Test
    void aMemorySavedWhileVectorMemoryIsOffIsEmbeddedOnceItIsOnAgain() {
        bikeSavedUnder(false, MODEL);
    }

    @Test
    void aMemorySavedWhileNoModelIsPickedIsEmbeddedOnceTheModelIsBack() {
        bikeSavedUnder(true, "");
    }

    @Test
    void aMemoryEmbeddedByAnotherModelIsEmbeddedAgainOnceTheModelIsBack() {
        bikeSavedUnder(true, "another-model");
    }

    @Test
    void aMemoryAnotherModelCouldNotEmbedIsEmbeddedOnceTheModelIsBack() {
        onTry = _ -> {
            if (MODEL.equals(MemoryVectorSettings.model())) failing.clear();
            else failing.add(BIKE);
        };

        bikeSavedUnder(true, "another-model");
    }

    @Test
    void aMemorySavedDuringALoadTestIsEmbeddedAfterIt() {
        seed(TEA);
        MemoryVectorSettings.setTransientOverride(false);
        try {
            MemoryStoreFactory.setForTest(new JpaMemoryStore(MemoryVectorSettings.enabled(), false));
            remember(BIKE);
        } finally {
            MemoryVectorSettings.setTransientOverride(null);
        }
        pick(true, MODEL);

        assertTrue(pass(MemoryReembedService::resume).upToDate());
        assertEquals(List.of(BIKE), tried);
    }

    @Test
    void anIndexRebuiltWhileAnotherModelIsPickedMakesTheFirstModelTryEveryMemory() {
        seed(TEA, BIKE);
        pick(true, "another-model");
        MemoryReembedService.invalidateBackfillMarker();
        pick(true, MODEL);

        assertFalse(MemoryReembedService.upToDate());
        assertTrue(pass(MemoryReembedService::resume).upToDate());
        assertEquals(List.of(TEA, BIKE), tried);
    }

    @Test
    void keepingTheOtherModelEmbedsEveryMemoryWithIt() {
        seed(TEA);
        pick(true, "another-model");
        remember(BIKE);
        tried.clear();

        var status = pass(MemoryReembedService::resume);

        assertEquals(List.of(TEA, BIKE), tried);
        assertTrue(status.upToDate());
        assertEquals(0L, Tx.run(() -> Memory.countEmbeddingGap(MemoryEmbeddingGap.DUE)));
    }

    @Test
    void anInstallThatNeverPickedAModelMarksNothing() {
        ConfigService.delete(MARKER);
        pick(false, "");

        remember(TEA);

        assertNull(ConfigService.get(MARKER));
        assertEquals(0L, Tx.run(() -> Memory.countEmbeddingGap(MemoryEmbeddingGap.DUE)));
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
