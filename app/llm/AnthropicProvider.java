package llm;

import llm.LlmTypes.ChatRequest;
import llm.LlmTypes.ChunkDelta;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ProviderConfig;
import org.jspecify.annotations.Nullable;
import utils.HttpKeys;

import java.util.Map;
import java.util.Optional;

/**
 * A provider of type {@code anthropic-compatible} (JF-1464): every chat request travels the Anthropic Messages API,
 * {@link AnthropicMessagesWire}, and none falls back to chat completions, which such a host need not serve.
 */
public final class AnthropicProvider extends LlmProvider {

    /** The API version the requests are written for; it is the one that dropped {@code temperature}, which JClaw never sends. */
    public static final String API_VERSION = "2026-10-21";
    static final String VERSION_HEADER = "anthropic-version";

    private final AnthropicMessagesWire wire = new AnthropicMessagesWire(this);

    public AnthropicProvider(ProviderConfig config) {
        super(config);
    }

    @Override
    protected ChatWire wireFor(ChatRequest request) {
        return wire;
    }

    /** The key as a Bearer token, which the API documents first, beside the version every request must name. */
    @Override
    OkHttpLlmHttpDriver.Auth auth() {
        var key = config().apiKey();
        return new OkHttpLlmHttpDriver.Auth(
                Map.of(HttpKeys.AUTHORIZATION, HttpKeys.BEARER_PREFIX + key, VERSION_HEADER, API_VERSION), key);
    }

    @Override
    protected @Nullable String extractReasoningFromDelta(ChunkDelta delta) {
        return delta.reasoning();
    }

    @Override
    protected boolean refusedReasoningSetting(ChatRequest request, Throwable failure) {
        return AnthropicThinking.refused(request.model(), thinkingLevel(request), failure);
    }

    /** The effort JClaw asks of the model: the request's, else the level a model that always thinks needs, else none. */
    @Nullable String thinkingLevel(ChatRequest request) {
        var mode = request.thinkingMode();
        if (mode != null && !mode.isBlank()) return mode;
        return mandatoryThinkingLevel(request.model()).orElse(null);
    }

    /** Whether the catalog says {@code model} can think, the one case where turning thinking off needs saying. */
    boolean modelThinks(String model) {
        return modelInfo(model).filter(ModelInfo::supportsThinking).isPresent();
    }

    /**
     * The request's output cap, else the model's, else {@link AnthropicMessagesWire#DEFAULT_MAX_TOKENS}: the API
     * requires one, and reads 0 as a request to write the cache and answer nothing.
     */
    int maxTokensFor(ChatRequest request) {
        var asked = request.maxTokens();
        if (asked != null && asked > 0) return asked;
        return modelInfo(request.model()).map(ModelInfo::maxTokens).filter(cap -> cap > 0)
                .orElse(AnthropicMessagesWire.DEFAULT_MAX_TOKENS);
    }

    private Optional<ModelInfo> modelInfo(String model) {
        var models = config().models();
        if (models == null || model == null) return Optional.empty();
        return models.stream().filter(m -> model.equals(m.id())).findFirst();
    }
}
