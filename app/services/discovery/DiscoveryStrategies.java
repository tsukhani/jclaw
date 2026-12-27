package services.discovery;

import java.util.Map;

/**
 * Held in a class of their own (initialization-on-demand idiom) so the subtype
 * constructors don't run during {@link DiscoveryStrategy}'s own initialization — the same
 * S2390 dodge {@code LlmProvider.FactoryHolder} uses.
 */
final class DiscoveryStrategies {
    static final DiscoveryStrategy OLLAMA = new OllamaDiscoveryStrategy();

    static final Map<String, DiscoveryStrategy> BY_NAME_SUBSTRING = Map.of(
            "ollama", OLLAMA,
            "lm-studio", new LmStudioDiscoveryStrategy(),
            "llama-cpp", new LlamaCppDiscoveryStrategy());

    static final DiscoveryStrategy OPENAI_COMPAT = new OpenAiCompatDiscoveryStrategy();
    static final DiscoveryStrategy ANTHROPIC = new AnthropicDiscoveryStrategy();

    private DiscoveryStrategies() {}
}
