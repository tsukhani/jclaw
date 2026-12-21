import jobs.OwnerNameMemoryRewriteJob;
import memory.JpaMemoryStore;
import memory.MemoryStoreFactory;
import models.Agent;
import models.Memory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.UnitTest;
import services.EventLogger;
import services.Tx;
import services.WorkspaceFiles;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * JF-1329: the owner-name rewrite renames and re-embeds nothing in the AOT cache's training run, which
 * {@code play aot-gen} stops as soon as it has started, and renames and re-embeds as before in a serving JVM.
 */
class OwnerNameMemoryRewriteJobTest extends UnitTest {

    private static final List<String> RECORDING_THE_CACHE =
            List.of("--enable-native-access=ALL-UNNAMED", "-XX:AOTCacheOutput=app.aot.new", "-Xmx2g");
    private static final List<String> RECORD_MODE = List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=app.aotconf");
    private static final List<String> SERVING = List.of("-XX:AOTCache=app.aot", "-Xmx2g");

    private static final String REMEMBERED = "The user prefers metric units.";

    private final List<String> embedded = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setup() {
        LuceneTestIndex.openForTest();
        Fixtures.deleteDatabase();
        JpaMemoryStore.setEmbedderForTest(text -> {
            embedded.add(text);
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

    @Test
    void aJvmRecordingTheCacheRenamesAndReEmbedsNothing() {
        var id = remember(ownedByAda("owner-rewrite-recording"), REMEMBERED);

        assertEquals(List.of(leftToTheRealStart()), runIn(RECORDING_THE_CACHE));
        assertEquals(REMEMBERED, textOf(id));
        assertEquals(List.of(), embedded);
    }

    @Test
    void aJvmInRecordModeRenamesAndReEmbedsNothing() {
        var id = remember(ownedByAda("owner-rewrite-record-mode"), REMEMBERED);

        assertEquals(List.of(leftToTheRealStart()), runIn(RECORD_MODE));
        assertEquals(REMEMBERED, textOf(id));
        assertEquals(List.of(), embedded);
    }

    @Test
    void aServingJvmRenamesTheMemoryAndReEmbedsIt() {
        var agent = ownedByAda("owner-rewrite-serving");
        var id = remember(agent, REMEMBERED);

        assertEquals(List.of(new EventLogger.Captured("INFO", "memory", agent.name, null,
                        "Wrote the owner's name, Ada Lovelace, in place of \"the user\" in 1 memories, "
                                + "and removed 0 that only stated the name", null)),
                runIn(SERVING));
        assertEquals("Ada Lovelace prefers metric units.", textOf(id));
        assertEquals(List.of("Ada Lovelace prefers metric units."), embedded);
    }

    private static EventLogger.Captured leftToTheRealStart() {
        return new EventLogger.Captured("INFO", "system", null, null,
                "AOT training run: OwnerNameMemoryRewriteJob left to the real start", null);
    }

    private static List<EventLogger.Captured> runIn(List<String> jvmArgs) {
        return EventLogger.captureForTest(() -> new OwnerNameMemoryRewriteJob().runIn(jvmArgs));
    }

    private static Agent ownedByAda(String name) {
        WorkspaceFiles.resetWorkspace(name);
        WorkspaceFiles.writeWorkspaceFile(name, "USER.md", "# User Information\n\nName: Ada Lovelace\n");
        return Tx.run(() -> {
            var a = new Agent();
            a.name = name;
            a.modelProvider = "openrouter";
            a.modelId = "gpt-4.1";
            a.save();
            return a;
        });
    }

    private static Long remember(Agent agent, String text) {
        return Tx.run(() -> Long.valueOf(
                MemoryStoreFactory.get().storeDeferred(String.valueOf(agent.id), text, "fact", 0.5)));
    }

    private static String textOf(Long id) {
        return Tx.run(() -> {
            Memory m = Memory.findById(id);
            return m.text;
        });
    }
}
