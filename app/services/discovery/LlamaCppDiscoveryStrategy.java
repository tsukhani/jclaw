package services.discovery;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import okhttp3.HttpUrl;
import okhttp3.Request;
import play.Logger;
import utils.HttpFactories;
import utils.HttpKeys;
import utils.TaskScope;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * llama-server (llama.cpp): the OpenAI-compatible {@code /v1/models} catalog, plus the
 * reasoning-effort levels a model's chat template accepts, which llama-server
 * publishes in {@code GET /props} under {@code chat_template_caps} and answers any other
 * level with a 400 (JF-746). They become the model's {@code thinkingLevels}; a model
 * whose {@code /props} is unreachable or names none is left as the OpenAI-compatible
 * path describes it. A server in router mode, which serves several models, is asked for
 * each model it has in memory and never made to load one (JF-931).
 */
public final class LlamaCppDiscoveryStrategy implements DiscoveryStrategy {

    private static final String KEY_THINKING_LEVELS = "thinkingLevels";
    private static final String KEY_SUPPORTS_THINKING = "supportsThinking";
    private static final String KEY_THINKING_DETECTED_FROM_PROVIDER = "thinkingDetectedFromProvider";
    private static final String FIELD_STATUS = "status";

    /** The statuses in which a router answers for a model; one asleep answers {@code /props} without waking. */
    private static final Set<String> ANSWERING = Set.of("loaded", "sleeping");

    /** A discovered model and the read of its levels. */
    private record Asked(Map<String, Object> model, Future<List<String>> levels) {}

    @Override
    public DiscoveryResult discover(String providerName, String baseUrl, String apiKey) {
        var catalog = OpenAiCompatDiscoveryStrategy.fetchCatalog(providerName, baseUrl, apiKey);
        if (catalog.result() instanceof DiscoveryResult.Ok(var models)) {
            addReasoningLevels(providerName, apiKey, models, propsUrls(baseUrl, catalog.entries()));
        }
        return catalog.result();
    }

    /**
     * The {@code /props} address of each listed model that can be asked for its own levels. Only a router's entry
     * carries a status, and a router's plain {@code /props} describes no model; without a status, several entries
     * leave open which one {@code /props} would describe.
     */
    private static Map<String, HttpUrl> propsUrls(String baseUrl, List<JsonObject> entries) {
        var props = HttpUrl.get(ModelCatalogParser.stripV1Suffix(baseUrl) + "/props");
        if (entries.size() == 1 && !entries.getFirst().has(FIELD_STATUS)) {
            return Map.of(idOf(entries.getFirst()), props);
        }
        return entries.stream().filter(LlamaCppDiscoveryStrategy::answersWithoutLoading)
                .map(LlamaCppDiscoveryStrategy::idOf).distinct()
                .collect(Collectors.toMap(id -> id, id -> props.newBuilder()
                        .addQueryParameter("model", id)
                        // The router may have unloaded it since it listed it, and by default would load it again.
                        .addQueryParameter("autoload", "false")
                        .build()));
    }

    private static String idOf(JsonObject entry) {
        return ModelCatalogParser.getString(entry, ModelCatalogParser.KEY_ID, "");
    }

    private static boolean answersWithoutLoading(JsonObject entry) {
        return entry.get(FIELD_STATUS) instanceof JsonObject status
                && status.get("value") instanceof JsonPrimitive value && ANSWERING.contains(value.getAsString());
    }

    private static void addReasoningLevels(String providerName, String apiKey, List<Map<String, Object>> models,
                                           Map<String, HttpUrl> propsUrls) {
        try (var scope = new TaskScope<List<String>>()) {
            var asked = new ArrayList<Asked>();
            for (var model : models) {
                var url = propsUrls.get((String) model.get(ModelCatalogParser.KEY_ID));
                if (url == null) continue;
                asked.add(new Asked(model, scope.fork(() -> fetchReasoningLevels(providerName, url, apiKey))));
            }
            scope.join();
            for (var ask : asked) {
                var levels = ask.levels().resultNow();
                if (levels.isEmpty()) continue;
                ask.model().put(KEY_SUPPORTS_THINKING, true);
                ask.model().put(KEY_THINKING_DETECTED_FROM_PROVIDER, true);
                ask.model().put(KEY_THINKING_LEVELS, levels);
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            Logger.warn(e, "[discover/%s] reading reasoning levels failed", providerName);
        }
    }

    /** The levels {@code /props} reports, or none when it cannot be read or reports none. */
    private static List<String> fetchReasoningLevels(String providerName, HttpUrl url, String apiKey) {
        try {
            var req = new Request.Builder()
                    .url(url)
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
                    return List.of();
                }
                return reasoningLevels(JsonParser.parseString(response.body().string()));
            }
        } catch (Exception e) {
            Logger.info("[discover/%s] /props unreadable (%s); no reasoning levels read",
                    providerName, e.getClass().getSimpleName());
            return List.of();
        }
    }

    private static List<String> reasoningLevels(JsonElement props) {
        if (!props.isJsonObject()) return List.of();
        var caps = props.getAsJsonObject().get("chat_template_caps");
        if (caps == null || !caps.isJsonObject()) return List.of();
        var c = caps.getAsJsonObject();
        if (!isTrue(c, "supports_reasoning_effort")) return List.of();
        var listed = c.get("reasoning_effort_levels");
        if (listed == null || !listed.isJsonArray()) return List.of();
        var levels = new ArrayList<String>();
        for (var el : listed.getAsJsonArray()) {
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) continue;
            var level = el.getAsString().trim();
            if (!level.isEmpty()) levels.add(level);
        }
        return List.copyOf(levels);
    }

    private static boolean isTrue(JsonObject obj, String key) {
        var v = obj.get(key);
        return v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean() && v.getAsBoolean();
    }
}
