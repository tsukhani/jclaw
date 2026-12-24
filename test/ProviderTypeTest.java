import llm.AnthropicProvider;
import llm.LlmProvider;
import llm.LlmTypes.ProviderConfig;
import llm.OllamaProvider;
import llm.OpenAiProvider;
import llm.OpenRouterProvider;
import llm.PaymentModality;
import llm.ProviderType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import services.EmbeddingModelKeepAlive;
import services.EmbeddingModelKeepAlive.Strategy;
import services.ProviderModelLists;
import services.Tx;
import services.discovery.AnthropicDiscoveryStrategy;
import services.discovery.DiscoveryStrategy;
import services.discovery.LmStudioDiscoveryStrategy;
import services.discovery.OllamaDiscoveryStrategy;
import services.discovery.OpenAiCompatDiscoveryStrategy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

/**
 * {@code provider.<name>.type} (JF-1463): a declared protocol decides the client, the discovery and the residency
 * pin over anything the provider's name implies, and a provider with no type row keeps the name rule.
 */
class ProviderTypeTest extends UnitTest {

    private static final String LOCAL_URL = "http://localhost:11434/v1";
    private final List<String> minted = new ArrayList<>();

    @AfterEach
    void dropMintedRows() {
        for (var name : minted) {
            for (var row : ConfigService.entriesUnder("provider." + name + ".")) ConfigService.delete(row.key());
        }
    }

    private String mint(String stem) {
        var name = stem + "-" + UUID.randomUUID().toString().substring(0, 8);
        minted.add(name);
        return name;
    }

    private static ProviderConfig config(String name) {
        return new ProviderConfig(name, "https://llm.example.test/v1", "jf1463-test-key", List.of());
    }

    @Test
    void aTypeValueIsReadCaseBlindAndAnythingElseIsNoType() {
        assertEquals(ProviderType.OLLAMA, ProviderType.parse(" Ollama "));
        assertEquals(ProviderType.OPENAI_COMPATIBLE, ProviderType.parse("openai-compatible"));
        assertEquals(ProviderType.ANTHROPIC_COMPATIBLE, ProviderType.parse("anthropic-compatible"));
        assertNull(ProviderType.parse("anthropic"));
        assertNull(ProviderType.parse(""));
        assertNull(ProviderType.parse(null));
    }

    @Test
    void aWriteOfATypeNoClientAnswersToIsRefused() {
        assertEquals("provider.*.type must be openai-compatible, ollama or anthropic-compatible.",
                ConfigService.rejectionFor("provider.jf1463-any.type", "anthropic"));
        assertNull(ConfigService.rejectionFor("provider.jf1463-any.type", "ollama"));
        assertNull(ConfigService.rejectionFor("provider.jf1463-any.type", "OpenAI-Compatible"));
        assertNull(ConfigService.rejectionFor("provider.jf1463-any.type", ""));
    }

    @Test
    void theTypeChoosesTheClientOverTheName() {
        assertEquals(OpenAiProvider.class,
                LlmProvider.forConfig(config("ollama-backup"), ProviderType.OPENAI_COMPATIBLE).getClass());
        assertEquals(OllamaProvider.class, LlmProvider.forConfig(config("gpu-box"), ProviderType.OLLAMA).getClass());
        assertEquals(OpenAiProvider.class,
                LlmProvider.forConfig(config("openrouter"), ProviderType.OPENAI_COMPATIBLE).getClass());
        assertEquals(AnthropicProvider.class,
                LlmProvider.forConfig(config("claude-direct"), ProviderType.ANTHROPIC_COMPATIBLE).getClass());
    }

    @Test
    void withNoTypeTheNameStillChoosesTheClient() {
        assertEquals(OllamaProvider.class, LlmProvider.forConfig(config("ollama-cloud"), null).getClass());
        assertEquals(OpenRouterProvider.class, LlmProvider.forConfig(config("openrouter"), null).getClass());
        assertEquals(OpenAiProvider.class, LlmProvider.forConfig(config("groq"), null).getClass());
    }

    @Test
    void theOneArgumentFactoryReadsTheTypeRow() {
        var name = mint("gpu-box");
        Tx.run(() -> ConfigService.set(ProviderType.key(name), "ollama"));
        assertEquals(OllamaProvider.class, LlmProvider.forConfig(config(name)).getClass());

        var named = mint("ollama-backup");
        Tx.run(() -> ConfigService.set(ProviderType.key(named), "openai-compatible"));
        assertEquals(OpenAiProvider.class, LlmProvider.forConfig(config(named)).getClass());
    }

    @Test
    void theTypeChoosesTheDiscoveryOverTheName() {
        assertInstanceOf(OpenAiCompatDiscoveryStrategy.class,
                DiscoveryStrategy.forProvider("ollama-backup", ProviderType.OPENAI_COMPATIBLE));
        assertInstanceOf(OpenAiCompatDiscoveryStrategy.class,
                DiscoveryStrategy.forProvider("lm-studio-2", ProviderType.OPENAI_COMPATIBLE));
        assertInstanceOf(OllamaDiscoveryStrategy.class, DiscoveryStrategy.forProvider("gpu-box", ProviderType.OLLAMA));
        assertInstanceOf(AnthropicDiscoveryStrategy.class,
                DiscoveryStrategy.forProvider("ollama-claude", ProviderType.ANTHROPIC_COMPATIBLE));
        assertInstanceOf(LmStudioDiscoveryStrategy.class, DiscoveryStrategy.forProvider("lm-studio-2", null));
    }

    @Test
    void theTypeChoosesTheResidencyPinOverTheName() {
        assertEquals(Strategy.NONE,
                EmbeddingModelKeepAlive.strategyFor("ollama-backup", ProviderType.OPENAI_COMPATIBLE, LOCAL_URL, false));
        assertEquals(Strategy.NONE,
                EmbeddingModelKeepAlive.strategyFor("lm-studio-2", ProviderType.OPENAI_COMPATIBLE, LOCAL_URL, false));
        assertEquals(Strategy.OLLAMA_KEEP_ALIVE,
                EmbeddingModelKeepAlive.strategyFor("gpu-box", ProviderType.OLLAMA, LOCAL_URL, false));
        assertEquals(Strategy.NONE,
                EmbeddingModelKeepAlive.strategyFor("ollama-claude", ProviderType.ANTHROPIC_COMPATIBLE, LOCAL_URL, false));
        assertEquals(Strategy.OLLAMA_KEEP_ALIVE,
                EmbeddingModelKeepAlive.strategyFor("ollama-local", null, LOCAL_URL, false));
        // A hosted provider is never pinned, whatever its type.
        assertEquals(Strategy.NONE,
                EmbeddingModelKeepAlive.strategyFor("gpu-box", ProviderType.OLLAMA, "https://llm.example.test/v1", false));
    }

    @Test
    void anUnlistedProviderBillsEitherWayUnlessDeclaredLocal() {
        var remote = mint("jf1463-remote");
        assertEquals(Set.of(PaymentModality.PER_TOKEN, PaymentModality.SUBSCRIPTION), PaymentModality.supportedFor(remote));
        assertEquals(PaymentModality.PER_TOKEN, PaymentModality.defaultFor(remote));

        var local = mint("jf1463-local");
        Tx.run(() -> ConfigService.set("provider." + local + ".local", "true"));
        assertEquals(Set.of(), PaymentModality.supportedFor(local));

        assertEquals(Set.of(PaymentModality.PER_TOKEN), PaymentModality.supportedFor("openrouter"));
        assertEquals(Set.of(PaymentModality.SUBSCRIPTION), PaymentModality.supportedFor("ollama-cloud"));
    }

    @Test
    void rowsAreStoredOnlyWhileNoKeyUnderThePrefixExists() {
        var name = mint("jf1463-prefix");
        var prefix = "provider." + name + ".";
        Tx.run(() -> ConfigService.set(prefix + "apiKey", "kept"));

        var rows = new LinkedHashMap<String, String>();
        rows.put(prefix + "type", "openai-compatible");
        rows.put(prefix + "apiKey", "replaced");

        assertFalse(ConfigService.setAllIfNoneUnder(prefix, rows));
        assertEquals(List.of(prefix + "apiKey=kept"), stored(prefix));
    }

    @Test
    void ofTwoCreatesOfOneNameAtOnceExactlyOneStoresItsRows() throws Exception {
        var name = mint("jf1463-race");
        var prefix = "provider." + name + ".";
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var outcomes = new ArrayList<CompletableFuture<Boolean>>();
            for (var who : List.of("first", "second")) {
                var rows = new LinkedHashMap<String, String>();
                rows.put(prefix + "type", "openai-compatible");
                rows.put(prefix + "baseUrl", "https://" + who + ".example.test/v1");
                outcomes.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    return ProviderModelLists.locked(name, () -> ConfigService.setAllIfNoneUnder(prefix, rows));
                }, pool));
            }
            start.countDown();
            var won = outcomes.stream().map(CompletableFuture::join).filter(Boolean::booleanValue).count();
            assertEquals(1, won);
        }
        var urls = stored(prefix).stream().filter(row -> row.startsWith(prefix + "baseUrl=")).toList();
        assertEquals(1, urls.size(), "one writer's base URL, not both: " + urls);
        assertEquals(2, stored(prefix).size());
    }

    private static List<String> stored(String prefix) {
        return ConfigService.entriesUnder(prefix).stream().map(row -> row.key() + "=" + row.value()).sorted().toList();
    }
}
