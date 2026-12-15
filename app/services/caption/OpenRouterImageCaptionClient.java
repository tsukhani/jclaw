package services.caption;

import com.google.gson.JsonObject;
import llm.OpenRouterReasoning;
import okhttp3.OkHttpClient;

/**
 * OpenRouter image-captioning client (JCLAW-212). Same wire shape as OpenAI plus OpenRouter's {@code reasoning}
 * object; binds the {@code provider.openrouter.*} config namespace and a cheap default vision model. Override the
 * model with the {@code caption.model} config key.
 *
 * <p>A caption asks for no reasoning as a Think-off chat turn does ({@link OpenRouterReasoning}), so a model either
 * refuses to stop reasoning is asked at {@code minimal} by both.
 */
public class OpenRouterImageCaptionClient extends OpenAiCompatibleImageCaptionClient {

    public OpenRouterImageCaptionClient() {
        super("openrouter", "google/gemini-2.5-flash");
    }

    /** Test seam — inject a MockWebServer-backed client. */
    public OpenRouterImageCaptionClient(OkHttpClient client) {
        super("openrouter", "google/gemini-2.5-flash", client);
    }

    @Override
    protected JsonObject reasoningFor(String model) {
        return OpenRouterReasoning.off(model);
    }

    @Override
    protected boolean refusedReasoningSetting(String model, int status, String error) {
        return OpenRouterReasoning.refusedOff(model, status, error);
    }
}
