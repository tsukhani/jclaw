import memory.MemoryStoreFactory;
import memory.MemoryVectorSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.search.LuceneIndexer;


/**
 * JCLAW-930: the vector settings come from the config store, and changing one rebuilds
 * the memory-store singleton.
 */
class MemoryVectorSettingsTest extends UnitTest {

    @BeforeEach
    void setup() {
        resetSettings();
    }

    @AfterEach
    void teardown() {
        resetSettings();
    }

    private static void resetSettings() {
        for (var k : new String[] {MemoryVectorSettings.KEY_ENABLED, MemoryVectorSettings.KEY_PROVIDER,
                MemoryVectorSettings.KEY_MODEL, MemoryVectorSettings.KEY_DIMENSIONS}) {
            ConfigService.delete(k);
        }
        MemoryStoreFactory.reset();
    }

    @Test
    void defaultsLeaveVectorMemoryOff() {
        assertFalse(MemoryVectorSettings.enabled(),
                "a fresh install has no embedding provider — vector memory must default off");
        assertEquals("", MemoryVectorSettings.provider(),
                "blank provider means fall back to the registry primary");
        assertEquals("", MemoryVectorSettings.model(), "no embedding model is assumed");
        assertEquals(0, MemoryVectorSettings.dimensions(), "no dimension is assumed before a probe records one");
    }

    @Test
    void vectorMemoryStaysOffUntilAModelIsPicked() {
        ConfigService.set(MemoryVectorSettings.KEY_ENABLED, "true");
        assertTrue(MemoryVectorSettings.switchedOn());
        assertFalse(MemoryVectorSettings.enabled(), "switched on with no model, there is nothing to embed with");

        ConfigService.set(MemoryVectorSettings.KEY_MODEL, " ");
        assertFalse(MemoryVectorSettings.enabled(), "a blank model is no model");

        ConfigService.set(MemoryVectorSettings.KEY_MODEL, "nomic-embed-text");
        assertTrue(MemoryVectorSettings.enabled());

        ConfigService.set(MemoryVectorSettings.KEY_ENABLED, "false");
        assertFalse(MemoryVectorSettings.switchedOn());
        assertFalse(MemoryVectorSettings.enabled(), "a model alone does not switch it on");
    }

    @Test
    void settingsAreReadFromTheConfigStore() {
        ConfigService.set(MemoryVectorSettings.KEY_ENABLED, "true");
        ConfigService.set(MemoryVectorSettings.KEY_PROVIDER, "lm-studio");
        ConfigService.set(MemoryVectorSettings.KEY_MODEL, "some-embed-model");
        ConfigService.set(MemoryVectorSettings.KEY_DIMENSIONS, "768");

        assertEquals(true, MemoryVectorSettings.enabled());
        assertEquals("lm-studio", MemoryVectorSettings.provider());
        assertEquals("some-embed-model", MemoryVectorSettings.model());
        assertEquals(768, MemoryVectorSettings.dimensions());
    }

    @Test
    void changingAVectorSettingRebuildsTheStoreSingleton() {
        var before = MemoryStoreFactory.get();
        assertSame(before, MemoryStoreFactory.get(), "the factory caches, or this test proves nothing");

        ConfigService.setWithSideEffects(MemoryVectorSettings.KEY_MODEL, "a-different-model");

        assertNotSame(before, MemoryStoreFactory.get(),
                "the store caches settings in final fields, so a stale singleton would serve the old model forever");
    }

    @Test
    void clearingAVectorSettingAlsoRebuildsTheStoreSingleton() {
        ConfigService.set(MemoryVectorSettings.KEY_MODEL, "a-model");
        var before = MemoryStoreFactory.get();

        ConfigService.deleteWithSideEffects(MemoryVectorSettings.KEY_MODEL);

        assertNotSame(before, MemoryStoreFactory.get(),
                "clearing a key changes the effective setting exactly as writing one does");
    }

    // --- JCLAW-935: the vector backend's dimension ceiling ---

    @Test
    void luceneRejectsDimensionsAboveItsCodecLimit() {
        int max = LuceneIndexer.maxVectorDimensions();

        assertTrue(MemoryVectorSettings.dimensionsSupported(max, false),
                "a model exactly at the limit must remain usable");
        assertFalse(MemoryVectorSettings.dimensionsSupported(max + 1, false));
        // Common embedding models exceed lucene-core 10.6.1's 1024, so an ordinary pick is
        // unusable on the default backend — the case that makes this guard worth having.
        assertFalse(MemoryVectorSettings.dimensionsSupported(1536, false),
                "1536 exceeds the Lucene limit; accepting it would silently drop documents");
        assertTrue(MemoryVectorSettings.dimensionsSupported(768, false),
                "the nomic-embed-text dimension in use today must not be caught by the guard");
    }

    @Test
    void postgresIsNotConstrainedByTheLuceneLimit() {
        // pgvector's ceiling is far higher and has not been verified against a live
        // Postgres, so no limit is asserted for that backend rather than guessing one.
        assertEquals(0, MemoryVectorSettings.maxDimensions(true));
        assertTrue(MemoryVectorSettings.dimensionsSupported(1536, true));
        assertTrue(MemoryVectorSettings.dimensionsSupported(3072, true));
    }

    @Test
    void unrelatedConfigKeysDoNotRebuildTheStore() {
        var before = MemoryStoreFactory.get();

        ConfigService.setWithSideEffects("memory.recall.limit", "7");

        assertSame(before, MemoryStoreFactory.get(),
                "only the vector settings are cached in the store — rebuilding on every config write "
                        + "would re-run pgvector provisioning on unrelated saves");
    }
}
