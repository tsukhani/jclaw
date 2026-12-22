package services;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.ProviderRegistry;
import okhttp3.Request;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jspecify.annotations.Nullable;
import play.Logger;
import utils.AppClock;
import utils.GsonHolder;
import utils.HttpFactories;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Ollama Cloud's published per-model prices, read from ollama.com/pricing's table by the price refresh (JF-1353).
 * LiteLLM lists Ollama Cloud at $0, so Chat Cost reads these instead to tell whether the subscription is worth its fee.
 *
 * <p>The page lists each model's input, cached-input and output price per million tokens, and a second "(Off-Peak)" row
 * for a model that costs less outside peak hours ({@link #offPeak}). A "-" is a price the page does not give, stored as
 * null, never 0.
 */
public final class OllamaCloudRates {

    private OllamaCloudRates() {}

    public static final String PROVIDER = "ollama-cloud";
    public static final String URL = "https://ollama.com/pricing";
    public static final String CONFIG_KEY = "pricing.ollamaCloud.rates";

    private static final int FETCH_TIMEOUT_SECONDS = 30;
    private static final String OFF_PEAK_SUFFIX = "(off-peak)";

    /** Prices per million tokens; null where the page gives none. */
    public record Rates(@Nullable Double input, @Nullable Double cachedInput, @Nullable Double output) {}

    /** A model's prices, and its off-peak ones where the page lists them. */
    public record ModelRates(Rates peak, @Nullable Rates offPeak) {}

    /** The stored table: each model's prices by its name on the page, and when the page was read. */
    public record Table(Map<String, ModelRates> models, @Nullable Instant fetchedAt) {

        public Table {
            models = Map.copyOf(models);
        }

        /**
         * The prices for {@code modelId}, matched without regard to case: its own row, else its base model's, the id
         * before {@code :}, since Ollama serves a dated build such as {@code deepseek-v4.1-flash:1214} at the base
         * model's price. The page names some models with a tag ({@code gpt-oss:120b}), so the whole id is tried first.
         */
        public @Nullable ModelRates lookup(String modelId) {
            var own = find(modelId);
            if (own != null) return own;
            var colon = modelId.indexOf(':');
            return colon > 0 ? find(modelId.substring(0, colon)) : null;
        }

        private @Nullable ModelRates find(String name) {
            var wanted = name.trim().toLowerCase(Locale.ROOT);
            for (var e : models.entrySet()) {
                if (e.getKey().toLowerCase(Locale.ROOT).equals(wanted)) return e.getValue();
            }
            return null;
        }
    }

    /** What one refresh of the table did. */
    public record Refreshed(int models, List<String> warnings) {}

    /**
     * Whether a turn at {@code at} runs at off-peak prices: Ollama's peak is 12:00 to 18:00 UTC on weekdays, so the rest
     * of a weekday and all of a weekend are off-peak.
     */
    public static boolean offPeak(Instant at) {
        var utc = at.atZone(ZoneOffset.UTC);
        var day = utc.getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) return true;
        var hour = utc.getHour();
        return hour < 12 || hour >= 18;
    }

    /**
     * Each model the page's price table lists, by name, in page order. Empty when the page has no table headed Model,
     * Input, Cached input and Output, so a redesigned page reads as nothing rather than as wrong prices.
     */
    public static Map<String, ModelRates> parse(String html) {
        var peak = new LinkedHashMap<String, Rates>();
        var offPeak = new LinkedHashMap<String, Rates>();
        for (var table : Jsoup.parse(html).select("table")) {
            if (!isPriceTable(table)) continue;
            for (var row : table.select("tbody tr")) {
                var cells = row.select("td");
                if (cells.size() < 4) continue;
                var name = cells.get(0).text().trim();
                if (name.isEmpty()) continue;
                var rates = new Rates(price(cells.get(1)), price(cells.get(2)), price(cells.get(3)));
                if (name.toLowerCase(Locale.ROOT).endsWith(OFF_PEAK_SUFFIX)) {
                    offPeak.put(name.substring(0, name.length() - OFF_PEAK_SUFFIX.length()).trim(), rates);
                } else {
                    peak.put(name, rates);
                }
            }
        }
        var out = new LinkedHashMap<String, ModelRates>();
        peak.forEach((name, rates) -> out.put(name, new ModelRates(rates, offPeak.get(name))));
        return out;
    }

    private static boolean isPriceTable(Element table) {
        var headers = table.select("thead th").stream()
                .map(th -> th.text().trim().toLowerCase(Locale.ROOT))
                .toList();
        return headers.equals(List.of("model", "input", "cached input", "output"));
    }

    private static @Nullable Double price(Element cell) {
        var text = cell.text().trim().replace("$", "").replace(",", "");
        if (text.isEmpty() || text.equals("-")) return null;
        try {
            var value = Double.parseDouble(text);
            return Double.isFinite(value) && value >= 0 ? value : null;
        } catch (NumberFormatException _) {
            return null;
        }
    }

    /** The stored table, or null when no refresh has stored one or the stored row does not parse. */
    public static @Nullable Table stored() {
        var raw = ConfigService.get(CONFIG_KEY);
        if (raw == null || raw.isBlank()) return null;
        try {
            var root = JsonParser.parseString(raw).getAsJsonObject();
            var models = new LinkedHashMap<String, ModelRates>();
            for (var e : root.getAsJsonObject("models").entrySet()) {
                var model = e.getValue().getAsJsonObject();
                var offPeak = model.get("offPeak");
                models.put(e.getKey(), new ModelRates(rates(model),
                        offPeak != null && offPeak.isJsonObject() ? rates(offPeak.getAsJsonObject()) : null));
            }
            return new Table(models, instant(root.get("fetchedAt")));
        } catch (RuntimeException _) {
            return null;
        }
    }

    private static Rates rates(JsonObject o) {
        return new Rates(number(o.get("input")), number(o.get("cachedInput")), number(o.get("output")));
    }

    private static @Nullable Double number(@Nullable JsonElement e) {
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber() ? e.getAsDouble() : null;
    }

    private static @Nullable Instant instant(@Nullable JsonElement e) {
        if (e == null || !e.isJsonPrimitive()) return null;
        try {
            return Instant.parse(e.getAsString());
        } catch (DateTimeParseException _) {
            return null;
        }
    }

    /**
     * Fetch the page and store its table when Ollama Cloud is configured; a no-op otherwise, so an install that does not
     * use it never calls ollama.com.
     */
    public static Refreshed refreshIfConfigured() {
        if (ProviderRegistry.get(PROVIDER) == null) return new Refreshed(0, List.of());
        return refresh(fetchPage());
    }

    /**
     * Store the table {@code html} holds, {@code null} meaning the page could not be fetched. A page that lists no
     * model, or fewer models than are stored, keeps the stored table: a redesign or a partial page would otherwise
     * replace good prices with none, and every turn on a model it dropped would read as unpriced.
     */
    public static Refreshed refresh(@Nullable String html) {
        if (html == null) {
            return new Refreshed(0, List.of("Failed to fetch Ollama Cloud's prices from " + URL
                    + ", so the stored prices were kept"));
        }
        var parsed = parse(html);
        if (parsed.isEmpty()) {
            return new Refreshed(0, List.of(URL + " listed no model prices, so the stored prices were kept"));
        }
        var current = stored();
        var storedCount = current == null ? 0 : current.models().size();
        if (parsed.size() < storedCount) {
            return new Refreshed(0, List.of(("%s listed %d model prices, fewer than the %d stored, so the stored prices "
                    + "were kept").formatted(URL, parsed.size(), storedCount)));
        }
        ConfigService.set(CONFIG_KEY, toJson(parsed, AppClock.now()));
        return new Refreshed(parsed.size(), List.of());
    }

    private static String toJson(Map<String, ModelRates> models, Instant fetchedAt) {
        var root = new JsonObject();
        root.addProperty("source", URL);
        root.addProperty("fetchedAt", fetchedAt.toString());
        var byModel = new JsonObject();
        models.forEach((name, rates) -> {
            var model = ratesJson(rates.peak());
            if (rates.offPeak() != null) model.add("offPeak", ratesJson(rates.offPeak()));
            byModel.add(name, model);
        });
        root.add("models", byModel);
        return GsonHolder.GSON.toJson(root);
    }

    private static JsonObject ratesJson(Rates rates) {
        var o = new JsonObject();
        o.addProperty("input", rates.input());
        o.addProperty("cachedInput", rates.cachedInput());
        o.addProperty("output", rates.output());
        return o;
    }

    /** The page's HTML, or null on any network failure or non-200 answer. */
    public static @Nullable String fetchPage() {
        try {
            var call = HttpFactories.general().newCall(new Request.Builder().url(URL).get().build());
            call.timeout().timeout(FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            try (var response = call.execute()) {
                if (response.code() != 200) {
                    Logger.warn("Ollama Cloud pricing fetch failed: HTTP %s", response.code());
                    return null;
                }
                return response.body().string();
            }
        } catch (Exception e) {
            Logger.warn(e, "Ollama Cloud pricing fetch failed");
            return null;
        }
    }
}
