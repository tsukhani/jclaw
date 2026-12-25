package services.discovery;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import llm.AnthropicProvider;
import okhttp3.HttpUrl;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import play.Logger;
import services.EventLogger;
import utils.HttpFactories;
import utils.HttpKeys;
import utils.Strings;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The Anthropic Models API, {@code GET <baseUrl>/models}, for a provider of type {@code anthropic-compatible}
 * (JF-1464). Each model names its context window, its output limit and what it accepts, so those fill the model's
 * fields as the provider stated them; the API publishes no prices, which stay unknown.
 *
 * <p>A model that thinks and does not accept {@code thinking: {"type": "disabled"}}, as most 5.x models do not, is
 * recorded as always thinking, so a request with Think off asks it for its lowest effort rather than for a setting it
 * refuses. Its effort levels, lowest first, become its thinking levels.
 */
public final class AnthropicDiscoveryStrategy implements DiscoveryStrategy {

    private static final int PAGE_SIZE = 1_000;
    /** A host that keeps answering {@code has_more} would otherwise be read for ever. */
    private static final int MAX_PAGES = 20;
    private static final List<String> EFFORT_LEVELS = List.of("low", "medium", "high", "xhigh", "max");
    private static final String SUPPORTED = "supported";

    @Override
    public DiscoveryResult discover(String providerName, String baseUrl, String apiKey) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return new DiscoveryResult.Error(400, "Provider base URL is required for discovery");
        }
        var root = HttpUrl.parse(Strings.trimTrailingSlash(baseUrl) + "/models");
        if (root == null) return new DiscoveryResult.Error(400, "Provider base URL is not a URL");
        var models = new ArrayList<Map<String, Object>>();
        String after = null;
        try {
            for (int page = 0; page < MAX_PAGES; page++) {
                var url = root.newBuilder().addQueryParameter("limit", String.valueOf(PAGE_SIZE));
                if (after != null) url.addQueryParameter("after_id", after);
                var json = page(providerName, url.build(), apiKey);
                if (!addModels(json, models)) break;
                after = nextPageAfter(json);
                if (after == null) break;
            }
        } catch (RefusedPage e) {
            // JCLAW-778: status only, since the base URL an agent can set decides who writes the body.
            return new DiscoveryResult.Error(502, "Provider returned HTTP %d".formatted(e.status));
        } catch (JsonSyntaxException | IllegalStateException e) {
            Logger.warn("[discover/%s] invalid JSON: %s", providerName, e.getMessage());
            return new DiscoveryResult.Error(502, "Invalid JSON response from provider");
        } catch (Exception e) {
            Logger.warn("[discover/%s] connect/parse failed: %s", providerName, e.getMessage());
            return new DiscoveryResult.Error(502, "Failed to connect to provider: %s".formatted(e.getMessage()));
        }
        LeaderboardRanker.applyLeaderboardAndSort(providerName, models);
        return new DiscoveryResult.Ok(models);
    }

    /** Adds the models {@code page} lists to {@code models}; false when it lists none at all, which ends the catalog. */
    private static boolean addModels(JsonObject page, List<Map<String, Object>> models) {
        if (!page.has("data") || !page.get("data").isJsonArray()) return false;
        for (var el : page.getAsJsonArray("data")) {
            if (!el.isJsonObject()) continue;
            var model = modelOf(el.getAsJsonObject());
            if (model != null) models.add(model);
        }
        return true;
    }

    /** The id the next page starts after, or null when {@code page} is the last. */
    private static @Nullable String nextPageAfter(JsonObject page) {
        var hasMore = page.has("has_more") && page.get("has_more").getAsBoolean();
        return hasMore ? string(page, "last_id") : null;
    }

    /** A catalog page the provider answered with a status other than 200. */
    private static final class RefusedPage extends Exception {
        private final int status;

        RefusedPage(int status) {
            super("HTTP " + status, null, false, false);
            this.status = status;
        }
    }

    private static JsonObject page(String providerName, HttpUrl url, String apiKey) throws IOException, RefusedPage {
        var req = new Request.Builder()
                .url(url)
                .header(HttpKeys.AUTHORIZATION, HttpKeys.BEARER_PREFIX + apiKey)
                .header("anthropic-version", AnthropicProvider.API_VERSION)
                .header(HttpKeys.ACCEPT, HttpKeys.APPLICATION_JSON)
                .get()
                .build();
        var call = HttpFactories.llmSingleShotGuarded().newCall(req);
        call.timeout().timeout(DISCOVER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        try (var response = call.execute()) {
            var body = response.body().string();
            if (response.code() != 200) {
                // JCLAW-730: a provider's error body can echo the request, key included.
                EventLogger.warn("llm", "[discover/%s] upstream returned HTTP %d: %s"
                        .formatted(providerName, response.code(), Strings.redactAndTruncate(body, apiKey)));
                throw new RefusedPage(response.code());
            }
            return JsonParser.parseString(body).getAsJsonObject();
        }
    }

    /** One catalog entry as the model map discovery emits, or null when it names no model. */
    static @Nullable Map<String, Object> modelOf(JsonObject entry) {
        var id = string(entry, "id");
        if (id == null || id.isBlank()) return null;
        var name = string(entry, "display_name");
        var capabilities = entry.has("capabilities") && entry.get("capabilities").isJsonObject()
                ? entry.getAsJsonObject("capabilities") : null;
        var stated = capabilities != null;
        var thinking = stated && supported(capabilities, "thinking");
        var canStop = stated && supported(object(object(capabilities, "thinking"), "types"), "disabled");
        var info = new ModelCatalogParser.ModelInfo(id, name == null || name.isBlank() ? id : name,
                integer(entry, "max_input_tokens"), integer(entry, "max_tokens"),
                thinking, stated,
                thinking && !canStop, stated,
                stated && supported(capabilities, "image_input"), stated,
                false, false,
                false, false,
                true, false,
                -1, -1, -1, -1,
                false);
        var model = info.toMap();
        if (thinking) {
            var effort = object(capabilities, "effort");
            var levels = EFFORT_LEVELS.stream().filter(level -> supported(effort, level)).toList();
            if (!levels.isEmpty()) model.put("thinkingLevels", levels);
        }
        return model;
    }

    private static boolean supported(@Nullable JsonObject capabilities, String name) {
        var capability = object(capabilities, name);
        return capability != null && capability.has(SUPPORTED) && capability.get(SUPPORTED).isJsonPrimitive()
                && capability.get(SUPPORTED).getAsBoolean();
    }

    private static @Nullable JsonObject object(@Nullable JsonObject obj, String key) {
        if (obj == null) return null;
        var v = obj.get(key);
        return v != null && v.isJsonObject() ? v.getAsJsonObject() : null;
    }

    private static @Nullable String string(JsonObject obj, String key) {
        var v = obj.get(key);
        return v != null && v.isJsonPrimitive() ? v.getAsString() : null;
    }

    private static int integer(JsonObject obj, String key) {
        var v = obj.get(key);
        return v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber() ? v.getAsInt() : 0;
    }
}
