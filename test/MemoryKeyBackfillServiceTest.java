import com.sun.net.httpserver.HttpServer;
import llm.ProviderRegistry;
import memory.JpaMemoryStore;
import memory.MemoryKeyBackfillService;
import memory.MemoryReembedService;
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

import java.net.InetSocketAddress;
import java.util.List;

/** JF-78: a memory counts as keyed once its key is in the index, which is when the row is re-embedded. */
class MemoryKeyBackfillServiceTest extends UnitTest {

    private static final String MARKER = "memory.jpa.vector.backfilledForModel";
    private static final String MODEL = "jf78-key-embedder";
    private static final String PROVIDER = "jf78-key-writer";
    private static final String TEA = "Mara drinks oolong tea every morning";
    private static final String BIKE = "Mara rides a red bicycle to work";

    private volatile String failing;
    private HttpServer model;
    private Agent agent;

    @BeforeEach
    void setup() throws Exception {
        LuceneTestIndex.openForTest();
        Fixtures.deleteDatabase();
        ConfigService.set(MemoryVectorSettings.KEY_MODEL, MODEL);
        ConfigService.set(MARKER, MODEL);
        JpaMemoryStore.setEmbedderForTest(text ->
                failing != null && text.startsWith(failing) ? null : new float[] {1f, 0f, 0f, 0f});
        MemoryStoreFactory.setForTest(new JpaMemoryStore(true, false));

        model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/", exchange -> LlmReplyFixture.send(exchange, """
                {"id":"r","model":"m","choices":[{"index":0,"message":{"role":"assistant",
                "content":"What does Mara like?"},"finish_reason":"stop"}]}"""));
        model.start();
        ConfigService.set("provider." + PROVIDER + ".baseUrl", "http://127.0.0.1:" + model.getAddress().getPort());
        ConfigService.set("provider." + PROVIDER + ".apiKey", "sk-test");
        ConfigService.set("provider." + PROVIDER + ".models", "[{\"id\":\"m\",\"name\":\"m\",\"contextWindow\":100000}]");
        ProviderRegistry.refresh();
        agent = Tx.run(() -> {
            var a = new Agent();
            a.name = "jf78-key-backfill";
            a.modelProvider = PROVIDER;
            a.modelId = "m";
            a.save();
            return a;
        });
    }

    @AfterEach
    void teardown() {
        model.stop(0);
        for (var key : List.of("baseUrl", "apiKey", "models")) ConfigService.delete("provider." + PROVIDER + "." + key);
        ProviderRegistry.refresh();
        ConfigService.delete(MemoryVectorSettings.KEY_MODEL);
        ConfigService.delete(MARKER);
        JpaMemoryStore.setEmbedderForTest(null);
        MemoryStoreFactory.reset();
        LuceneTestIndex.release();
    }

    private MemoryKeyBackfillService.Status backfill() {
        Tx.run(() -> {
            for (var text : List.of(TEA, BIKE)) {
                MemoryStoreFactory.get().storeDeferred(String.valueOf(agent.id), text, "fact", 0.6);
            }
        });
        assertTrue(MemoryKeyBackfillService.start(agent));
        AwaitFixture.await().until(() -> !MemoryKeyBackfillService.status().running());
        assertEquals(2L, Tx.run(() -> Memory.count("retrievalKey", "What does Mara like?")), "both keys are written");
        return MemoryKeyBackfillService.status();
    }

    @Test
    void everyMemoryWhoseKeyReachesTheIndexIsCountedAsKeyed() {
        var status = backfill();

        assertEquals(2, status.processed());
        assertEquals(2, status.keyed());
        assertTrue(MemoryReembedService.upToDate());
    }

    @Test
    void aMemoryWhoseReEmbedFailsIsNotCountedAsKeyedAndAsksForAReembed() {
        failing = BIKE;

        var status = backfill();

        assertEquals(2, status.processed());
        assertEquals(1, status.keyed());
        assertFalse(MemoryReembedService.upToDate());
    }
}
