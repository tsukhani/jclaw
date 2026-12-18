package services;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import services.discovery.DiscoveryStrategy;
import utils.HttpFactories;
import utils.HttpKeys;
import utils.SsrfGuard;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * The hosts OpenRouter routes a model to, each at its own price, and which of them served a turn (JF-1269).
 *
 * <p>OpenRouter's listed price for a model is one host's, while its default routing weighs price against speed and
 * reliability, so a turn often runs on a pricier host. A turn's {@code cost_details} say what the host charged, and the
 * model's host list ({@code /models/<id>/endpoints}) what each host charges, so the turn's costs name the host. Lists are
 * fetched in the background and kept for a day: a turn never waits on one.
 */
public final class OpenRouterHosts {

    /** One host serving a model, at prices per million tokens; -1 where it lists none. */
    public record Host(String name, String tag, double promptPrice, double completionPrice, double cachedReadPrice,
                       double cacheWritePrice) {

        public String label() {
            return name + " (" + tag + ")";
        }

        /** A host that lists no cache price charges cached tokens as any other input. */
        public double effectiveCachedReadPrice() {
            return cachedReadPrice >= 0 ? cachedReadPrice : promptPrice;
        }

        public double effectiveCacheWritePrice() {
            return cacheWritePrice >= 0 ? cacheWritePrice : promptPrice;
        }
    }

    /** A cost within this share of a host's prices times the tokens, or within {@link #TOLERANCE_USD}, is that host's. */
    static final double TOLERANCE = 0.005;
    static final double TOLERANCE_USD = 1e-9;

    private static final Cache<String, List<Host>> HOSTS = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofDays(1))
            .maximumSize(512)
            .build();

    /** A list that could not be read is not asked for again within the hour, so each turn does not retry it. */
    private static final Cache<String, Boolean> UNREADABLE = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofHours(1))
            .maximumSize(512)
            .build();

    private static final Set<String> FETCHING = ConcurrentHashMap.newKeySet();

    private OpenRouterHosts() {}

    /** Whether {@code provider} is reached through OpenRouter, whose API lists each model's hosts. */
    public static boolean listsHosts(String provider) {
        var baseUrl = ConfigService.get("provider." + provider + ".baseUrl");
        return baseUrl != null && baseUrl.contains("openrouter.ai");
    }

    public static @Nullable List<Host> cached(String provider, String modelId) {
        return HOSTS.getIfPresent(key(provider, modelId));
    }

    /** Fetch {@code modelId}'s hosts on a virtual thread, unless a fetch of them runs or failed within the hour. */
    public static void warm(String provider, String modelId) {
        var key = key(provider, modelId);
        if (UNREADABLE.getIfPresent(key) != null || !FETCHING.add(key)) return;
        Thread.ofVirtual().name("openrouter-hosts").inheritInheritableThreadLocals(false).start(() -> {
            try {
                fetch(provider, modelId);
            } finally {
                FETCHING.remove(key);
            }
        });
    }

    /** {@link #warm} every model stored for {@code provider}. */
    public static void warmAll(String provider) {
        for (var element : ProviderModelLists.read(provider)) {
            if (element instanceof JsonObject model && model.get("id") instanceof JsonElement id && id.isJsonPrimitive()) {
                warm(provider, id.getAsString());
            }
        }
    }

    /**
     * Read {@code modelId}'s host list now and keep it. An id with a suffix ({@code :floor}) that OpenRouter lists no
     * hosts for is read as its base model, which the suffix only routes. Empty when no list could be read.
     */
    public static List<Host> fetch(String provider, String modelId) {
        var key = key(provider, modelId);
        var baseUrl = ConfigService.get("provider." + provider + ".baseUrl");
        if (baseUrl == null || baseUrl.isBlank()) return List.of();
        var apiKey = ConfigService.get("provider." + provider + ".apiKey");
        var hosts = read(baseUrl, apiKey, modelId);
        var colon = modelId.indexOf(':');
        if (hosts == null && colon > 0) hosts = read(baseUrl, apiKey, modelId.substring(0, colon));
        if (hosts == null) {
            UNREADABLE.put(key, Boolean.TRUE);
            return List.of();
        }
        UNREADABLE.invalidate(key);
        HOSTS.put(key, hosts);
        return hosts;
    }

    private static @Nullable List<Host> read(String baseUrl, @Nullable String apiKey, String modelId) {
        try {
            SsrfGuard.assertProviderUrlSafe(baseUrl);
            var base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
            var request = new Request.Builder()
                    .url(base + "/models/" + modelId + "/endpoints")
                    .header(HttpKeys.ACCEPT, HttpKeys.APPLICATION_JSON)
                    .get();
            if (apiKey != null && !apiKey.isBlank()) request.header(HttpKeys.AUTHORIZATION, HttpKeys.BEARER_PREFIX + apiKey);
            var call = HttpFactories.llmSingleShotGuarded().newCall(request.build());
            call.timeout().timeout(DiscoveryStrategy.DISCOVER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            try (var response = call.execute()) {
                if (response.code() == 404) return null;
                if (response.code() != 200) {
                    EventLogger.warn("llm", "Reading the hosts of model %s answered HTTP %d".formatted(modelId, response.code()));
                    return null;
                }
                return parse(JsonParser.parseString(response.body().string()));
            }
        } catch (Exception e) {
            EventLogger.warn("llm", "Reading the hosts of model %s failed: %s".formatted(modelId, e.getMessage()));
            return null;
        }
    }

    /** The hosts in OpenRouter's answer, {@code data.endpoints}, whose prices are dollars per token as strings. */
    public static List<Host> parse(JsonElement body) {
        var out = new ArrayList<Host>();
        if (!(body instanceof JsonObject root) || !(root.get("data") instanceof JsonObject data)
                || !(data.get("endpoints") instanceof JsonArray endpoints)) {
            return out;
        }
        for (var element : endpoints) {
            if (!(element instanceof JsonObject endpoint) || !(endpoint.get("pricing") instanceof JsonObject pricing)) continue;
            out.add(new Host(text(endpoint, "provider_name"), text(endpoint, "tag"), perMillion(pricing, "prompt"),
                    perMillion(pricing, "completion"), perMillion(pricing, "input_cache_read"),
                    perMillion(pricing, "input_cache_write")));
        }
        return out;
    }

    /**
     * The hosts whose prices reproduce {@code promptCost} and {@code completionCost}, OpenRouter's upstream costs for
     * these tokens, each within {@link #TOLERANCE} or {@link #TOLERANCE_USD}. Several hosts can charge the same.
     */
    public static List<Host> match(List<Host> hosts, long uncached, long cachedRead, long cacheWrite, long completion,
                                   double promptCost, double completionCost) {
        var out = new ArrayList<Host>();
        for (var host : hosts) {
            if (host.promptPrice() < 0 || host.completionPrice() < 0) continue;
            double prompt = (uncached * host.promptPrice() + cachedRead * host.effectiveCachedReadPrice()
                    + cacheWrite * host.effectiveCacheWritePrice()) / 1_000_000;
            double reply = completion * host.completionPrice() / 1_000_000;
            if (close(prompt, promptCost) && close(reply, completionCost)) out.add(host);
        }
        return out;
    }

    private static boolean close(double expected, double actual) {
        return Math.abs(expected - actual) <= Math.max(TOLERANCE_USD, TOLERANCE * Math.abs(actual));
    }

    private static String text(JsonObject object, String key) {
        var value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private static double perMillion(JsonObject pricing, String key) {
        var value = pricing.get(key);
        if (value == null || !value.isJsonPrimitive()) return -1;
        try {
            var perToken = Double.parseDouble(value.getAsString());
            return perToken < 0 ? -1 : perToken * 1_000_000;
        } catch (NumberFormatException _) {
            return -1;
        }
    }

    private static String key(String provider, String modelId) {
        return provider + "|" + modelId;
    }
}
