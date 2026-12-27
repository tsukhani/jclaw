package services;

import com.google.gson.JsonArray;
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
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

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
    /** How the page states the hours {@link #offPeak} prices by, lower-cased with its spaces collapsed. */
    static final String PEAK_HOURS = "outside 12:00 and 18:00 utc on weekdays and all day on weekends";
    private static final String UNLISTED_SINCE = "unlistedSince";
    private static final String UNLISTED_READS = "unlistedReads";

    /** Prices per million tokens; null where the page gives none. */
    public record Rates(@Nullable Double input, @Nullable Double cachedInput, @Nullable Double output) {}

    /** A model's prices, and its off-peak ones where the page lists them. */
    public record ModelRates(Rates peak, @Nullable Rates offPeak) {}

    /** What one read of the page found: each model by its name on the page, in page order, and what looked wrong. */
    public record Page(Map<String, ModelRates> models, List<String> warnings) {}

    /** The stored table: each model's prices by its name on the page, and when the page was last read. */
    public record Table(Map<String, ModelRates> models, @Nullable Instant fetchedAt) {

        public Table {
            models = Map.copyOf(models);
        }

        /**
         * The prices for {@code modelId}, matched without regard to case: its own row; else the longest name on the page
         * it extends at a {@code :} or {@code -}, as a dated build such as {@code deepseek-v4.1-flash:1214} extends its
         * base model; else the base model before {@code :}. The page names some models with a tag
         * ({@code gpt-oss:120b}), so the whole id is tried first.
         */
        public @Nullable ModelRates lookup(String modelId) {
            var id = modelId.trim().toLowerCase(Locale.ROOT);
            var own = find(id);
            if (own != null) return own;
            String extended = null;
            for (var name : models.keySet()) {
                var page = name.toLowerCase(Locale.ROOT);
                if ((id.startsWith(page + ":") || id.startsWith(page + "-"))
                        && (extended == null || page.length() > extended.length())) {
                    extended = page;
                }
            }
            if (extended != null) return find(extended);
            var colon = id.indexOf(':');
            return colon > 0 ? find(id.substring(0, colon)) : null;
        }

        private @Nullable ModelRates find(String lowerCaseName) {
            return models.entrySet().stream().filter(e -> e.getKey().toLowerCase(Locale.ROOT).equals(lowerCaseName))
                    .findFirst().map(Map.Entry::getValue).orElse(null);
        }
    }

    /** What one refresh of the table did: how many models the read stored (0 when it stored none), and what it saw. */
    public record Refreshed(int models, List<String> warnings) {}

    /**
     * Whether a turn at {@code at} runs at off-peak prices: Ollama's peak is 12:00 to 18:00 UTC on weekdays, so the rest
     * of a weekday and all of a weekend are off-peak. {@link #parse} warns when the page states other hours.
     */
    public static boolean offPeak(Instant at) {
        var utc = at.atZone(ZoneOffset.UTC);
        var day = utc.getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) return true;
        var hour = utc.getHour();
        return hour < 12 || hour >= 18;
    }

    /**
     * Each model the page's price table lists. Its models are empty when the page has no table headed Model, Input,
     * Cached input and Output, so a redesigned page reads as nothing rather than as wrong prices. Warns on an off-peak
     * row with no peak row, and when the page lists off-peak prices but no longer states the hours {@link #offPeak} uses.
     */
    public static Page parse(String html) {
        var document = Jsoup.parse(html);
        var peak = new LinkedHashMap<String, Rates>();
        var offPeak = new LinkedHashMap<String, Rates>();
        var offPeakNames = new LinkedHashMap<String, String>();
        for (var table : document.select("table")) {
            if (!isPriceTable(table)) continue;
            for (var row : table.select("tbody tr")) {
                var cells = row.select("td");
                if (cells.size() < 4) continue;
                var name = cells.getFirst().text().trim();
                if (name.isEmpty()) continue;
                var rates = new Rates(price(cells.get(1)), price(cells.get(2)), price(cells.get(3)));
                if (name.toLowerCase(Locale.ROOT).endsWith(OFF_PEAK_SUFFIX)) {
                    var base = name.substring(0, name.length() - OFF_PEAK_SUFFIX.length()).trim();
                    offPeak.put(base.toLowerCase(Locale.ROOT), rates);
                    offPeakNames.put(base.toLowerCase(Locale.ROOT), base);
                } else {
                    peak.put(name, rates);
                }
            }
        }
        var models = new LinkedHashMap<String, ModelRates>();
        peak.forEach((name, rates) -> models.put(name, new ModelRates(rates, offPeak.remove(name.toLowerCase(Locale.ROOT)))));
        var warnings = new ArrayList<String>();
        offPeak.keySet().forEach(orphan -> warnings.add(("%s lists off-peak prices for %s but no other prices for it, so "
                + "they were left out").formatted(URL, offPeakNames.get(orphan))));
        var text = document.text().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (models.values().stream().anyMatch(m -> m.offPeak() != null) && !text.contains(PEAK_HOURS)) {
            warnings.add("%s no longer says off-peak prices apply %s, so turns may be priced at the wrong hours"
                    .formatted(URL, "outside 12:00 and 18:00 UTC on weekdays and all day on weekends"));
        }
        return new Page(models, warnings);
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
        var root = storedJson();
        if (root == null) return null;
        try {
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

    private static @Nullable JsonObject storedJson() {
        var raw = ConfigService.get(CONFIG_KEY);
        if (raw == null || raw.isBlank()) return null;
        try {
            var root = JsonParser.parseString(raw);
            return root.isJsonObject() && root.getAsJsonObject().get("models") instanceof JsonObject
                    ? root.getAsJsonObject() : null;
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
     * Store the table {@code html} holds, {@code null} meaning the page could not be fetched. Every model the page lists
     * gets its current prices; a stored model it leaves out keeps its prices until
     * {@link PricingRefreshService#RETIRE_AFTER_READS} reads spanning {@link PricingRefreshService#RETIRE_AFTER} have
     * missed it, the rule a provider's model list follows, and is then dropped. A page listing no model, or fewer than
     * half the stored ones, is taken for a broken page and keeps the table, so a redesign never wipes good prices; a
     * short list that comes back the same on as many reads over as long is a real shrink, and becomes the table.
     *
     * <p>Under a lock across the read, the edit and the write, so a manual refresh during the nightly one cannot lose
     * the other's missed-read counts.
     */
    public static Refreshed refresh(@Nullable String html) {
        REFRESH.lock();
        try {
            return refreshLocked(html);
        } finally {
            REFRESH.unlock();
        }
    }

    private static final ReentrantLock REFRESH = new ReentrantLock();

    private static Refreshed refreshLocked(@Nullable String html) {
        if (html == null) {
            return new Refreshed(0, List.of("Failed to fetch Ollama Cloud's prices from " + URL
                    + ", so the stored prices were kept"));
        }
        var page = parse(html);
        var listed = page.models();
        var root = storedJson();
        var stored = root != null ? root.getAsJsonObject("models") : new JsonObject();
        if (listed.isEmpty()) {
            return new Refreshed(0, List.of(URL + " listed no model prices, so the stored prices were kept"));
        }
        var now = AppClock.now();
        var warnings = new ArrayList<>(page.warnings());
        if (root != null && listed.size() * 2 < stored.size()) {
            var shrink = shortRead(root, listed, now);
            if (shrink == null) {
                return new Refreshed(0, List.of(("%s listed %d model prices, fewer than half the %d stored, so the "
                        + "stored prices were kept").formatted(URL, listed.size(), stored.size())));
            }
            warnings.add("%s listed the same %d model prices on %d reads since %s, so they replaced the %d stored"
                    .formatted(URL, listed.size(), shrink.reads(), shrink.since(), stored.size()));
            stored = new JsonObject();
        }
        var models = new JsonObject();
        listed.forEach((name, rates) -> models.add(name, modelJson(rates)));
        for (var e : stored.entrySet()) {
            if (containsIgnoringCase(listed, e.getKey()) || !e.getValue().isJsonObject()) continue;
            var model = e.getValue().getAsJsonObject().deepCopy();
            var since = instant(model.get(UNLISTED_SINCE));
            var missedSince = since != null ? since : now;
            var reads = (model.get(UNLISTED_READS) instanceof JsonElement r && r.isJsonPrimitive() ? r.getAsInt() : 0) + 1;
            if (reads >= PricingRefreshService.RETIRE_AFTER_READS
                    && Duration.between(missedSince, now).compareTo(PricingRefreshService.RETIRE_AFTER) >= 0) {
                warnings.add("%s is no longer on %s, so its prices were dropped".formatted(e.getKey(), URL));
                continue;
            }
            model.addProperty(UNLISTED_SINCE, missedSince.toString());
            model.addProperty(UNLISTED_READS, reads);
            models.add(e.getKey(), model);
        }
        var out = new JsonObject();
        out.addProperty("source", URL);
        out.addProperty("fetchedAt", now.toString());
        out.add("models", models);
        ConfigService.set(CONFIG_KEY, GsonHolder.GSON.toJson(out));
        return new Refreshed(listed.size(), warnings);
    }

    private static final String PENDING_SHORT = "pendingShort";

    /** A short list a read found, and how many reads since when have found the same one. */
    private record Shrink(Instant since, int reads) {}

    /**
     * Count a short read of {@code listed} against the short list {@code root} holds: the same names extend its count, and
     * other names start a new one. Returns the count once it reaches {@link PricingRefreshService#RETIRE_AFTER_READS} reads
     * spanning {@link PricingRefreshService#RETIRE_AFTER}, so the short list becomes the table; else stores the count with
     * the table unchanged and returns null.
     */
    private static @Nullable Shrink shortRead(JsonObject root, Map<String, ModelRates> listed, Instant now) {
        var names = new JsonArray();
        listed.keySet().stream().map(n -> n.toLowerCase(Locale.ROOT)).sorted().forEach(names::add);
        var pending = root.get(PENDING_SHORT) instanceof JsonObject p && names.equals(p.get("models")) ? p : null;
        var since = pending != null ? instant(pending.get("since")) : null;
        var first = since != null ? since : now;
        var reads = (pending != null && pending.get("reads") instanceof JsonElement r && r.isJsonPrimitive()
                ? r.getAsInt() : 0) + 1;
        if (reads >= PricingRefreshService.RETIRE_AFTER_READS
                && Duration.between(first, now).compareTo(PricingRefreshService.RETIRE_AFTER) >= 0) {
            return new Shrink(first, reads);
        }
        var counted = new JsonObject();
        counted.add("models", names);
        counted.addProperty("since", first.toString());
        counted.addProperty("reads", reads);
        var kept = root.deepCopy();
        kept.add(PENDING_SHORT, counted);
        ConfigService.set(CONFIG_KEY, GsonHolder.GSON.toJson(kept));
        return null;
    }

    private static boolean containsIgnoringCase(Map<String, ?> map, String key) {
        return map.keySet().stream().anyMatch(k -> k.equalsIgnoreCase(key));
    }

    private static JsonObject modelJson(ModelRates rates) {
        var model = ratesJson(rates.peak());
        var offPeak = rates.offPeak();
        if (offPeak != null) model.add("offPeak", ratesJson(offPeak));
        return model;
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
