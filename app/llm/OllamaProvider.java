package llm;

import com.google.gson.JsonObject;
import llm.LlmTypes.ChatRequest;
import llm.LlmTypes.ChunkDelta;
import llm.LlmTypes.ProviderConfig;
import org.jspecify.annotations.Nullable;
import services.ConfigService;

/**
 * Ollama provider (local and Ollama Cloud). Uses the OpenAI-compatible
 * {@code /v1/chat/completions} endpoint, or the daemon's native {@code /api/chat} when
 * {@code provider.<name>.useNativeApi} is on (JCLAW-1158, {@link OllamaNativeWire}) — same
 * request semantics, plus the per-request timings only the native response carries.
 *
 * Reasoning: sends {@code reasoning_effort} (accepted values: "low", "medium", "high").
 * Streaming: reads the {@code reasoning} string field from deltas.
 *
 * Known limitation (JCLAW-127): Gemini models hosted on Ollama Cloud cannot have
 * reasoning disabled. Google's API clamps {@code thinking_budget} to a non-zero
 * floor for Gemini 2.5 Pro / 3, and Ollama's OpenAI-compat shim does not document
 * a passthrough for Google-native fields. The frontend locks the Thinking toggle
 * off for the {@code ollama-cloud} + {@code gemini-*} combination to surface this
 * to the user rather than silently ignoring their preference.
 *
 * @see <a href="https://docs.ollama.com/capabilities/thinking">Ollama Thinking Docs</a>
 */
public final class OllamaProvider extends LlmProvider {

    /** Config key suffix of the native-transport toggle: {@code provider.<name>.useNativeApi}. */
    public static final String USE_NATIVE_API_SUFFIX = ".useNativeApi";

    private final ChatWire nativeWire = new OllamaNativeWire(this);

    public OllamaProvider(ProviderConfig config) {
        super(config);
    }

    /** {@code /api/chat} while {@code provider.<name>.useNativeApi} is true; the OpenAI-compatible wire otherwise. */
    @Override
    protected ChatWire wireFor(ChatRequest request) {
        return ConfigService.getBoolean("provider." + config.name() + USE_NATIVE_API_SUFFIX, false)
                ? nativeWire : super.wireFor(request);
    }

    @Override
    protected void addReasoningParams(JsonObject request, String thinkingMode) {
        // Ollama's /v1 endpoint accepts reasoning_effort with values: low, medium, high
        request.addProperty("reasoning_effort", thinkingMode);
    }

    @Override
    protected void disableReasoning(JsonObject request, String model) {
        // The OpenAI-compat /v1 endpoint accepts reasoning_effort: "none" as the
        // first-class "off" signal (confirmed in Ollama docs). We previously sent
        // {@code "think": false}, which is a native-API field the /v1 shim silently
        // ignores — so models that think by default (Kimi K2.5, Qwen 3.5, glm-5.1)
        // kept reasoning anyway. Still send {@code think: false} as a belt-and-braces
        // fallback in case the local shim forwards it to the native scheduler.
        request.addProperty("reasoning_effort", "none");
        request.addProperty("think", false);
    }

    @Override
    protected @Nullable String extractReasoningFromDelta(ChunkDelta delta) {
        // Ollama sends reasoning text as a simple "reasoning" string field on the delta
        return delta.reasoning();
    }

    @Override
    protected int extractReasoningTokens(JsonObject usageObj) {
        // Ollama may report reasoning_tokens at the top level
        return readUsageInt(usageObj, "reasoning_tokens");
    }

    @Override
    protected void applyCacheDirectives(JsonObject request, ChatRequest chatRequest) {
        // Ollama has no OpenAI/Anthropic-style prompt caching — just implicit KV-cache
        // reuse in the inference engine. The only client-visible knob is keep_alive, which
        // controls how long the model (and its KV cache) stays resident between requests.
        // Pass it as an extra top-level field; Ollama's OpenAI-compat shim forwards unknown
        // fields to the native scheduler.
        //
        // Keyed per provider, not globally: residency is a property of the daemon behind
        // this provider, so a self-hosted ollama-local and a hosted ollama-cloud have no
        // reason to share a value. Only ollama-local surfaces the knob in Settings today
        // (cloud residency is server-side and the field is inert there), but the key is
        // per-provider so a second local daemon can be tuned independently.
        //
        // The default matches Ollama's own OLLAMA_KEEP_ALIVE (5m) rather than overriding it.
        // A longer pin does improve prefix reuse on a warm model, but it is paid per model
        // — so with OLLAMA_MAX_LOADED_MODELS unset (unlimited), each one holds GPU memory
        // for the full window and they accumulate. On a local box that co-residency costs
        // more (eviction pressure, swap, contention with other Ollama clients sharing the
        // daemon) than the reuse it buys.
        request.addProperty("keep_alive", keepAlive());
    }

    /** The residency to ask of the daemon, {@code provider.<name>.keepAlive}; Ollama's own default when unset. */
    String keepAlive() {
        var keepAlive = ConfigService.get("provider." + config.name() + ".keepAlive");
        return keepAlive != null && !keepAlive.isBlank() ? keepAlive : "5m";
    }
}
