package services.caption;

import com.google.gson.JsonObject;
import okhttp3.OkHttpClient;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * OpenRouter image-captioning client (JCLAW-212). Same wire shape as OpenAI plus OpenRouter's {@code reasoning}
 * object; binds the {@code provider.openrouter.*} config namespace and a cheap default vision model. Override the
 * model with the {@code caption.model} config key.
 *
 * <p>A caption asks for no reasoning: measured on 2026-12-16 (JF-1171), {@code enabled: false} is the only setting
 * deepseek-v4.1-flash honours, as {@code effort: minimal} still spent 182–400 tokens reasoning. Gemini 3.5 Flash Lite
 * and 3.6 Flash refuse it with HTTP 400 ("Reasoning is mandatory for this endpoint and cannot be disabled") and
 * reason 0 tokens at {@code minimal}, so a model refused once is asked at {@code minimal} from then on.
 */
public class OpenRouterImageCaptionClient extends OpenAiCompatibleImageCaptionClient {

    /** Caption models whose reasoning cannot be turned off: as many as {@code caption.model} has named this run. */
    private static final Set<String> REASONING_REQUIRED = ConcurrentHashMap.newKeySet();

    public OpenRouterImageCaptionClient() {
        super("openrouter", "google/gemini-2.5-flash");
    }

    /** Test seam — inject a MockWebServer-backed client. */
    public OpenRouterImageCaptionClient(OkHttpClient client) {
        super("openrouter", "google/gemini-2.5-flash", client);
    }

    @Override
    protected JsonObject reasoningFor(String model) {
        var reasoning = new JsonObject();
        if (REASONING_REQUIRED.contains(model)) reasoning.addProperty("effort", "minimal");
        else reasoning.addProperty("enabled", false);
        return reasoning;
    }

    @Override
    protected boolean refusedReasoningSetting(String model, int status, String error) {
        return status == 400 && error.contains("Reasoning is mandatory") && REASONING_REQUIRED.add(model);
    }
}
