package services.discovery;


import llm.ProviderType;
import org.jspecify.annotations.Nullable;

import java.util.Map;

/**
 * One model-catalog discovery protocol. Mirrors the {@code llm.LlmProvider}
 * hierarchy: a sealed set of implementations behind a declarative provider-name
 * registry, so adding a protocol is a new subtype plus one {@link RegistryHolder}
 * entry rather than an edit to {@code ModelDiscoveryService.discover}.
 */
public sealed interface DiscoveryStrategy
        permits OllamaDiscoveryStrategy, LmStudioDiscoveryStrategy, LlamaCppDiscoveryStrategy, OpenAiCompatDiscoveryStrategy,
        AnthropicDiscoveryStrategy {

    int DISCOVER_TIMEOUT_SECONDS = 15;

    /**
     * Fetch a provider's model catalog and normalize it to the shared model-map shape.
     *
     * @param providerName configured provider name; leaderboard config is keyed on it
     * @param baseUrl      provider base URL, already SSRF-screened by the caller
     * @param apiKey       provider credential; may be null for unauthenticated local backends
     * @return the discovered models, or a {@link DiscoveryResult.Error}
     */
    DiscoveryResult discover(String providerName, String baseUrl, String apiKey);

    /**
     * Held in a nested class (initialization-on-demand idiom) so the subtype
     * constructors don't run during this interface's own initialization — the same
     * S2390 dodge {@code LlmProvider.FactoryHolder} uses.
     */
    final class RegistryHolder {
        static final DiscoveryStrategy OLLAMA = new OllamaDiscoveryStrategy();

        static final Map<String, DiscoveryStrategy> BY_NAME_SUBSTRING = Map.of(
                "ollama", OLLAMA,
                "lm-studio", new LmStudioDiscoveryStrategy(),
                "llama-cpp", new LlamaCppDiscoveryStrategy());

        static final DiscoveryStrategy OPENAI_COMPAT = new OpenAiCompatDiscoveryStrategy();
        static final DiscoveryStrategy ANTHROPIC = new AnthropicDiscoveryStrategy();

        private RegistryHolder() {}
    }

    /**
     * Resolve the protocol for a provider name by substring match (so
     * {@code ollama-cloud} and {@code ollama-local} both land on the native Ollama
     * path), falling back to the OpenAI-compatible endpoint for anything unclaimed.
     */
    static DiscoveryStrategy forProvider(String providerName) {
        return forProvider(providerName, null);
    }

    /**
     * The protocol {@code type} names, or, with no type, the one {@code providerName} selects by substring
     * (JF-1463): a declared type gets that protocol's discovery and nothing its name would add, so an
     * {@code openai-compatible} provider named {@code lm-studio-2} reads the plain {@code /models}.
     */
    static DiscoveryStrategy forProvider(@Nullable String providerName, @Nullable ProviderType type) {
        if (type != null) {
            return switch (type) {
                case OLLAMA -> RegistryHolder.OLLAMA;
                case OPENAI_COMPATIBLE -> RegistryHolder.OPENAI_COMPAT;
                case ANTHROPIC_COMPATIBLE -> RegistryHolder.ANTHROPIC;
            };
        }
        var lower = providerName == null ? "" : providerName.toLowerCase();
        return RegistryHolder.BY_NAME_SUBSTRING.entrySet().stream().filter(entry -> lower.contains(entry.getKey()))
                .findFirst().map(Map.Entry::getValue).orElse(RegistryHolder.OPENAI_COMPAT);
    }
}
