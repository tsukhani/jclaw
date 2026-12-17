import llm.ProviderRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * A price the operator never entered reads as unknown on a remote provider and as free on one declared local (JF-1228),
 * cache prices included (JF-1231).
 * Unknown is -1, which a turn's usage records as no price, so Chat Cost shows "—" rather than counting the turn as free.
 */
class ProviderRegistryUnenteredPriceTest extends UnitTest {

    private final List<String> keys = new ArrayList<>();

    @AfterEach
    void removeProviders() {
        keys.forEach(ConfigService::delete);
        ProviderRegistry.refresh();
    }

    private String provider(String models, boolean declaredLocal) {
        var name = "jf1228-" + UUID.randomUUID().toString().substring(0, 8);
        set("provider." + name + ".baseUrl", "http://127.0.0.1:1/v1");
        set("provider." + name + ".apiKey", "test-key");
        set("provider." + name + ".models", models);
        if (declaredLocal) set("provider." + name + ".local", "true");
        ProviderRegistry.refresh();
        return name;
    }

    private void set(String key, String value) {
        ConfigService.set(key, value);
        keys.add(key);
    }

    private static List<Double> prices(String provider, int model) {
        var m = ProviderRegistry.get(provider).config().models().get(model);
        return List.of(m.promptPrice(), m.completionPrice());
    }

    private static List<Double> cachePrices(String provider, int model) {
        var m = ProviderRegistry.get(provider).config().models().get(model);
        return List.of(m.cachedReadPrice(), m.cacheWritePrice());
    }

    @Test
    void aRemoteModelWithNoPriceEnteredReadsAsUnknown() {
        var name = provider("[{\"id\":\"openrouter/auto\",\"name\":\"Auto Router\",\"contextWindow\":2000000}]", false);

        assertEquals(List.of(-1.0, -1.0), prices(name, 0));
    }

    @Test
    void aLocalModelWithNoPriceEnteredReadsAsFree() {
        var name = provider("[{\"id\":\"qwen4-35b-a3b\",\"name\":\"Qwen\",\"contextWindow\":131072}]", true);

        assertEquals(List.of(0.0, 0.0), prices(name, 0));
    }

    @Test
    void aPriceEnteredIsUsedAsEnteredOnEitherKindOfProvider() {
        var remote = provider("[{\"id\":\"free-model\",\"promptPrice\":0,\"completionPrice\":0},"
                + "{\"id\":\"paid-model\",\"promptPrice\":3,\"completionPrice\":15},"
                + "{\"id\":\"half-priced\",\"promptPrice\":2}]", false);
        var local = provider("[{\"id\":\"metered\",\"promptPrice\":1.5,\"completionPrice\":2}]", true);

        assertEquals(List.of(0.0, 0.0), prices(remote, 0));
        assertEquals(List.of(3.0, 15.0), prices(remote, 1));
        assertEquals(List.of(2.0, -1.0), prices(remote, 2));
        assertEquals(List.of(1.5, 2.0), prices(local, 0));
    }

    @Test
    void anExplicitNullPriceIsUnknownOnARemoteProvider() {
        var name = provider("[{\"id\":\"m\",\"promptPrice\":null,\"completionPrice\":null}]", false);

        assertEquals(List.of(-1.0, -1.0), prices(name, 0));
    }

    @Test
    void malformedModelsGiveAProviderWithNoModels() {
        var name = provider("{\"not\":\"an array\"}", false);

        assertEquals(List.of(), ProviderRegistry.get(name).config().models());
    }

    @Test
    void aRemoteModelWithNoCachePriceEnteredReadsItAsUnknown() {
        var name = provider("[{\"id\":\"paid\",\"promptPrice\":3,\"completionPrice\":15}]", false);

        assertEquals(List.of(-1.0, -1.0), cachePrices(name, 0));
    }

    @Test
    void aLocalModelWithNoCachePriceEnteredReadsItAsFree() {
        var name = provider("[{\"id\":\"qwen4-35b-a3b\"}]", true);

        assertEquals(List.of(0.0, 0.0), cachePrices(name, 0));
    }

    @Test
    void aCachePriceEnteredIsUsedAsEnteredAndANullOneIsUnknownOnARemoteProvider() {
        var name = provider("[{\"id\":\"a\",\"promptPrice\":3,\"completionPrice\":15,\"cachedReadPrice\":0.3,\"cacheWritePrice\":0},"
                + "{\"id\":\"b\",\"promptPrice\":3,\"completionPrice\":15,\"cachedReadPrice\":null,\"cacheWritePrice\":3.75}]", false);

        assertEquals(List.of(0.3, 0.0), cachePrices(name, 0));
        assertEquals(List.of(-1.0, 3.75), cachePrices(name, 1));
    }
}
