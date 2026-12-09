package services.discovery;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import play.Logger;
import utils.HttpFactories;
import utils.HttpKeys;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * llama-server (llama.cpp): the OpenAI-compatible {@code /v1/models} catalog, plus the
 * reasoning-effort levels the loaded model's chat template accepts, which llama-server
 * publishes in {@code GET /props} under {@code chat_template_caps} and answers any other
 * level with a 400 (JF-746). They become the model's {@code thinkingLevels}; when
 * {@code /props} is unreachable or names none, the catalog entry is left as the
 * OpenAI-compatible path describes it.
 */
public final class LlamaCppDiscoveryStrategy implements DiscoveryStrategy {

    private static final DiscoveryStrategy CATALOG = new OpenAiCompatDiscoveryStrategy();

    private static final String KEY_THINKING_LEVELS = "thinkingLevels";
    private static final String KEY_SUPPORTS_THINKING = "supportsThinking";
    private static final String KEY_THINKING_DETECTED_FROM_PROVIDER = "thinkingDetectedFromProvider";

    @Override
    public DiscoveryResult discover(String providerName, String baseUrl, String apiKey) {
        var result = CATALOG.discover(providerName, baseUrl, apiKey);
        // /props describes the one model the server has loaded. The count is taken after the non-chat filter, so a
        // router serving one chat model beside an embedding model is still asked; what it answers is JF-931's to find.
        if (!(result instanceof DiscoveryResult.Ok(var models)) || models.size() != 1) return result;
        var levels = fetchReasoningLevels(providerName, baseUrl, apiKey);
        if (levels != null) {
            var model = models.getFirst();
            model.put(KEY_SUPPORTS_THINKING, true);
            model.put(KEY_THINKING_DETECTED_FROM_PROVIDER, true);
            model.put(KEY_THINKING_LEVELS, levels);
        }
        return result;
    }

    /** The levels {@code /props} reports, or {@code null} when it cannot be read or reports none. */
    private static @Nullable List<String> fetchReasoningLevels(String providerName, String baseUrl, String apiKey) {
        try {
            var req = new Request.Builder()
                    .url(ModelCatalogParser.stripV1Suffix(baseUrl) + "/props")
                    // llama-server started with --api-key refuses /props without it.
                    .header(HttpKeys.AUTHORIZATION, HttpKeys.BEARER_PREFIX + apiKey)
                    .header(HttpKeys.ACCEPT, HttpKeys.APPLICATION_JSON)
                    .get()
                    .build();
            var call = HttpFactories.llmSingleShotGuarded().newCall(req);
            call.timeout().timeout(DISCOVER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            try (var response = call.execute()) {
                if (response.code() != 200) {
                    Logger.info("[discover/%s] /props answered HTTP %d; no reasoning levels read",
                            providerName, response.code());
                    return null;
                }
                return reasoningLevels(JsonParser.parseString(response.body().string()));
            }
        } catch (Exception e) {
            Logger.info("[discover/%s] /props unreadable (%s); no reasoning levels read",
                    providerName, e.getClass().getSimpleName());
            return null;
        }
    }

    private static @Nullable List<String> reasoningLevels(JsonElement props) {
        if (!props.isJsonObject()) return null;
        var caps = props.getAsJsonObject().get("chat_template_caps");
        if (caps == null || !caps.isJsonObject()) return null;
        var c = caps.getAsJsonObject();
        if (!isTrue(c, "supports_reasoning_effort")) return null;
        var listed = c.get("reasoning_effort_levels");
        if (listed == null || !listed.isJsonArray()) return null;
        var levels = new ArrayList<String>();
        for (var el : listed.getAsJsonArray()) {
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) continue;
            var level = el.getAsString().trim();
            if (!level.isEmpty()) levels.add(level);
        }
        return levels.isEmpty() ? null : List.copyOf(levels);
    }

    private static boolean isTrue(JsonObject obj, String key) {
        var v = obj.get(key);
        return v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean() && v.getAsBoolean();
    }
}
