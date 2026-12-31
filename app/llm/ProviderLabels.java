package llm;

import java.util.Map;

/**
 * The labels the providers a new install starts with ship with (JF-1471). The web UI, from its own copy in
 * {@code frontend/composables/useProviders.ts}, and Telegram, from this one, show them for a provider with no display
 * name; the server also reads them so that no display name can take one: {@code ProviderLabelsMirrorTest} fails when
 * the two copies differ.
 */
public final class ProviderLabels {

    public static final Map<String, String> BUILT_IN = Map.of(
            "ollama-cloud", "Ollama Cloud",
            "openrouter", "OpenRouter",
            "together", "TogetherAI",
            "ollama-local", "Ollama Local",
            "lm-studio", "LM Studio",
            "vllm", "vLLM",
            "llama-cpp", "llama.cpp");

    private ProviderLabels() {}
}
