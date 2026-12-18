import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.ToolCapabilityMemo;
import models.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.PricingRefreshService;
import services.ProviderModelLists;
import services.Tx;
import services.decision.BasetenDecision;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Each change runs inside {@code Tx.run}, as a request's or a job's does, so its write is still uncommitted when the
 * lock passes to the next change: that one must read it all the same.
 */
class ProviderModelListsTest extends UnitTest {

    private static final String PROVIDER = "jf720-lists";
    /** Long enough that every change started together reads the list before any of them writes it. */
    private static final long HOLD_MS = 300;

    private final ExecutorService pool = Executors.newFixedThreadPool(8);

    @BeforeEach
    void setUp() {
        ToolCapabilityMemo.clearForTest();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        pool.shutdown();
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS));
        ConfigService.delete(ProviderModelLists.key(PROVIDER));
        ConfigService.delete(ProviderModelLists.key(BasetenDecision.PROVIDER));
        ToolCapabilityMemo.clearForTest();
    }

    @Test
    void parallelDeletesEachRemoveTheirOwnEntryAndLoseNoneOfTheOthers() throws Exception {
        var ids = List.of("jf720-0", "jf720-1", "jf720-2", "jf720-3", "jf720-4", "jf720-5", "jf720-6", "jf720-7");
        var seeded = new JsonArray();
        for (var id : ids) seeded.add(entry(id));
        ConfigService.set(ProviderModelLists.key(PROVIDER), seeded.toString());

        var start = new CountDownLatch(1);
        var deletes = new ArrayList<Future<ProviderModelLists.Written<JsonElement>>>();
        for (var id : ids) {
            deletes.add(pool.submit(() -> {
                start.await();
                return Tx.run(() -> ProviderModelLists.update(PROVIDER, models -> {
                    hold(HOLD_MS / 10);
                    return remove(models, id);
                }));
            }));
        }
        start.countDown();

        var removed = new ArrayList<String>();
        for (var delete : deletes) {
            var written = delete.get();
            assertNull(written.rejection());
            removed.add(written.value().getAsJsonObject().get("id").getAsString());
        }
        assertEquals(ids, removed);
        assertEquals(new JsonArray(), stored(PROVIDER));
    }

    @Test
    void aPriceRefreshDuringADeleteFillsPricesOnTheListTheDeleteLeft() throws Exception {
        seed("[" + entry("jf720-alpha") + "," + entry("jf720-beta") + "]");
        var holding = new CountDownLatch(1);
        var delete = pool.submit(() -> Tx.run(() -> ProviderModelLists.update(PROVIDER, models -> {
            holding.countDown();
            hold(HOLD_MS);
            return remove(models, "jf720-alpha");
        })));
        holding.await();

        // Per-token prices a binary double holds exactly, so the per-million value compares exactly.
        var catalog = JsonParser.parseString("""
                {"jf720-beta": {"input_cost_per_token": 9.5367431640625E-7, "output_cost_per_token": 1.9073486328125E-6}}
                """).getAsJsonObject();
        var refresh = PricingRefreshService.applyCatalog(catalog);

        assertNull(delete.get().rejection());
        assertEquals(1, refresh.modelsUpdated());
        assertEquals(JsonParser.parseString("""
                [{"id": "jf720-beta", "name": "jf720-beta", "promptPrice": 0.95367431640625,
                  "completionPrice": 1.9073486328125}]
                """), stored(PROVIDER));
    }

    @Test
    void aToolRefusalLearnedDuringADeleteSurvivesTheDelete() throws Exception {
        seed("[" + entry("jf720-alpha") + "," + entry("jf720-beta") + "]");
        var holding = new CountDownLatch(1);
        var delete = pool.submit(() -> Tx.run(() -> ProviderModelLists.update(PROVIDER, models -> {
            holding.countDown();
            hold(HOLD_MS);
            return remove(models, "jf720-alpha");
        })));
        holding.await();

        ToolCapabilityMemo.record(PROVIDER, "jf720-beta");

        assertNull(delete.get().rejection());
        assertEquals(JsonParser.parseString("""
                [{"id": "jf720-beta", "name": "jf720-beta", "supportsTools": false}]
                """), stored(PROVIDER));
    }

    @Test
    void aChangeThatThrowsStoresNothingAndTheNextChangeStillRuns() throws Exception {
        var seeded = "[" + entry("jf720-alpha") + "]";
        seed(seeded);

        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() ->
                ProviderModelLists.update(PROVIDER, models -> {
                    models.remove(0);
                    throw new IllegalStateException("refused by the change");
                })));
        assertEquals("refused by the change", thrown.getMessage());
        assertEquals(JsonParser.parseString(seeded), stored(PROVIDER));

        // From another thread: the lock is reentrant, so only another thread shows the first change released it.
        var next = pool.submit(() -> Tx.run(() ->
                ProviderModelLists.update(PROVIDER, models -> remove(models, "jf720-alpha"))));
        assertNull(next.get(30, TimeUnit.SECONDS).rejection());
        assertEquals(new JsonArray(), stored(PROVIDER));
    }

    @Test
    void aWriteTheConfigRulesRefuseIsReportedAndStoresNothing() {
        // A list saved before the name was reserved: set() runs no write rule.
        var seeded = "[" + entry("jf720-alpha") + "]";
        ConfigService.set(ProviderModelLists.key(BasetenDecision.PROVIDER), seeded);

        var written = Tx.run(() -> ProviderModelLists.update(BasetenDecision.PROVIDER,
                models -> remove(models, "jf720-alpha")));

        assertEquals("The provider name 'baseten-decision' is reserved for the model router's Baseten classifier.",
                written.rejection());
        assertEquals(JsonParser.parseString(seeded), stored(BasetenDecision.PROVIDER));
    }

    @Test
    void anUnsetListReadsAsEmptyAndTheChangeIsStored() {
        var written = Tx.run(() -> ProviderModelLists.update(PROVIDER, models -> {
            var before = models.size();
            models.add(entry("jf720-alpha"));
            return before;
        }));

        assertEquals(0, written.value());
        assertNull(written.rejection());
        var expected = JsonParser.parseString("[" + entry("jf720-alpha") + "]");
        assertEquals(expected, written.models());
        assertEquals(expected, stored(PROVIDER));
    }

    @Test
    void aStoredValueThatIsNotAJsonArrayReadsAsEmpty() {
        ConfigService.set(ProviderModelLists.key(PROVIDER), entry("jf720-alpha").toString());
        assertEquals(new JsonArray(), ProviderModelLists.read(PROVIDER));

        ConfigService.set(ProviderModelLists.key(PROVIDER), "not json [");
        assertEquals(new JsonArray(), ProviderModelLists.read(PROVIDER));
    }

    private static JsonObject entry(String id) {
        var entry = new JsonObject();
        entry.addProperty("id", id);
        entry.addProperty("name", id);
        return entry;
    }

    private static void seed(String json) {
        ConfigService.set(ProviderModelLists.key(PROVIDER), json);
    }

    private static JsonElement remove(JsonArray models, String id) {
        for (var i = 0; i < models.size(); i++) {
            if (id.equals(models.get(i).getAsJsonObject().get("id").getAsString())) return models.remove(i);
        }
        throw new AssertionError(id + " is not in " + models);
    }

    /** The committed row, not the config cache: what a restart reads back. */
    private static JsonElement stored(String provider) {
        return JsonParser.parseString(Tx.run(() -> Config.findByKey(ProviderModelLists.key(provider)).value));
    }

    private static void hold(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aPriceMarkedAsTheOperatorsIsListedOnceAndTheListGoesWithItsLastField() {
        var model = JsonParser.parseString("""
                {"id":"m","operatorPrices":["promptPrice",7,null]}""").getAsJsonObject();

        ProviderModelLists.markOperatorPrice(model, "completionPrice", true);
        ProviderModelLists.markOperatorPrice(model, "completionPrice", true);
        assertEquals(JsonParser.parseString("""
                {"id":"m","operatorPrices":["completionPrice","promptPrice"]}"""), model);

        ProviderModelLists.markOperatorPrice(model, "completionPrice", false);
        ProviderModelLists.markOperatorPrice(model, "promptPrice", false);
        assertEquals(JsonParser.parseString("{\"id\":\"m\"}"), model);

        ProviderModelLists.markOperatorPrice(model, "cacheWritePrice", false);
        assertEquals(JsonParser.parseString("{\"id\":\"m\"}"), model);
    }
}
