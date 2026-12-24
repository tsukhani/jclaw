package llm;

import llm.LlmTypes.ProviderConfig;
import org.jspecify.annotations.Nullable;
import services.ConfigService;

import java.util.Arrays;
import java.util.Locale;

/**
 * The protocol a provider speaks, from {@code provider.<name>.type} (JF-1463). A type decides the client, the model
 * discovery and the residency pin, and implies nothing a provider's name would: {@code ollama-backup} of type
 * {@code openai-compatible} is an OpenAI-compatible provider. A provider with no type row keeps the older rule, a
 * substring of its name, which every built-in provider relies on, so none of them is seeded a type.
 */
public enum ProviderType {

    OPENAI_COMPATIBLE("openai-compatible"),
    OLLAMA("ollama"),
    ANTHROPIC_COMPATIBLE("anthropic-compatible");

    public static final String KEY_SUFFIX = ".type";

    private final String value;

    ProviderType(String value) {
        this.value = value;
    }

    /** The config value naming this type. */
    public String value() {
        return value;
    }

    /** The type {@code value} names, case ignored, or null when it names none. */
    public static @Nullable ProviderType parse(@Nullable String value) {
        if (value == null) return null;
        var wanted = value.trim().toLowerCase(Locale.ROOT);
        for (var type : values()) {
            if (type.value.equals(wanted)) return type;
        }
        return null;
    }

    /** The values a type row may hold, as a refusal names them: {@code a, b or c}. */
    public static String allowedValues() {
        var names = Arrays.stream(values()).map(ProviderType::value).toList();
        return String.join(", ", names.subList(0, names.size() - 1)) + " or " + names.getLast();
    }

    public static String key(String providerName) {
        return "provider." + providerName + KEY_SUFFIX;
    }

    /** The type {@code providerName}'s row declares, or null when it has none and its name decides. */
    public static @Nullable ProviderType declared(@Nullable String providerName) {
        if (providerName == null || providerName.isBlank()) return null;
        return parse(ConfigService.get(key(providerName)));
    }

    LlmProvider create(ProviderConfig config) {
        return switch (this) {
            case OPENAI_COMPATIBLE -> new OpenAiProvider(config);
            case OLLAMA -> new OllamaProvider(config);
            case ANTHROPIC_COMPATIBLE -> new AnthropicProvider(config);
        };
    }
}
