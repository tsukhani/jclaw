package services;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import models.Config;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import play.Logger;
import services.discovery.DiscoveryResult;
import services.discovery.ModelCatalogParser;
import utils.AppClock;
import utils.GsonHolder;
import utils.HttpFactories;
import utils.HttpKeys;
import utils.JsonArgs;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Keeps the prices on operator-configured models current, from each provider's own model list and from LiteLLM's
 * community-maintained {@code model_prices_and_context_window.json} (JCLAW-28 follow-up, JF-1267).
 *
 * <p>Two sources, because most direct provider APIs don't expose pricing in their {@code /v1/models} responses:
 * Anthropic, Google and Mistral direct all return bare model lists with no cost data. OpenRouter and Together AI are
 * the exceptions: they publish per-model pricing that {@link services.discovery.ModelCatalogParser#inferPrice} reads
 * (OpenRouter via {@code pricing.{prompt,completion}}, Together via {@code pricing.{input,output}}). A provider's own
 * price wins wherever its list gives one, and LiteLLM's hand-maintained catalog, the de-facto community source (Vercel
 * AI SDK, Helicone, Langfuse), covers the rest.
 *
 * <p>Two design constraints:
 *
 * <ol>
 *   <li><b>A price the operator entered is never replaced.</b> The model routes record which price fields the operator
 *       entered ({@link ProviderModelLists#OPERATOR_PRICES}); every other price, the ones discovery and earlier refreshes
 *       wrote included, is replaced with the current one. Discovery captured a price once, and before JF-1267 nothing
 *       ever updated it: on 2026-12-18 10 of the 20 OpenRouter models still listed carried a stale one.</li>
 *   <li><b>Off by default.</b> JClaw is meant for general
 *       public use; phoning home to GitHub on a schedule is the kind of
 *       deployment-posture change that should be opt-in. The {@code refresh()}
 *       entrypoint short-circuits when {@code pricing.refresh.enabled != "true"}.</li>
 * </ol>
 *
 * <p>Free / local providers (Ollama, LM Studio, loadtest-mock) are skipped —
 * LiteLLM doesn't price them and lookups would only produce miss-noise in
 * the logs. Ollama Cloud is skipped too, since LiteLLM lists it at $0: its published prices are read from its own page
 * instead ({@link OllamaCloudRates}).
 */
public final class PricingRefreshService {

    private PricingRefreshService() {}

    /** Canonical LiteLLM pricing manifest. Public, no auth, ~500KB. */
    public static final String LITELLM_URL =
            "https://raw.githubusercontent.com/BerriAI/litellm/main/model_prices_and_context_window.json";

    /** Network timeout for the catalog fetch. Generous; the file is occasionally slow on cold cache hits. */
    private static final int FETCH_TIMEOUT_SECONDS = 30;

    // Capability fields on the stored model JSON (JCLAW-1077).
    private static final String KEY_SUPPORTS_VISION = "supportsVision";
    private static final String KEY_SUPPORTS_AUDIO = "supportsAudio";
    private static final String KEY_SUPPORTS_THINKING = "supportsThinking";
    private static final String KEY_SUPPORTS_TOOLS = "supportsTools";

    private static final List<String> PRICE_FIELDS =
            List.of("promptPrice", "completionPrice", "cachedReadPrice", "cacheWritePrice");

    /** Where LiteLLM's manifest keeps each price, per token. */
    private static final Map<String, String> LITELLM_PRICE_KEYS = Map.of(
            "promptPrice", "input_cost_per_token",
            "completionPrice", "output_cost_per_token",
            "cachedReadPrice", "cache_read_input_token_cost",
            "cacheWritePrice", "cache_creation_input_token_cost");

    /**
     * Provider names this service does NOT consult LiteLLM for. Free-tier
     * and local providers don't have pricing the operator could refresh.
     * Ollama Cloud, which LiteLLM lists at $0, is priced by
     * {@link OllamaCloudRates} instead.
     * Enumerated rather than pattern-matched so adding a new provider is
     * an explicit decision.
     */
    private static final Set<String> SKIPPED_PROVIDERS = Set.of(
            "ollama-cloud", "ollama-local", "lm-studio", "vllm", "llama-cpp", "loadtest-mock"
    );

    /**
     * Outcome of a refresh run.
     *
     * @param skipped          true when the refresh toggle is off; the
     *                         controller surfaces this distinct from
     *                         "ran but updated nothing" so the
     *                         manual-trigger button can show a useful
     *                         message
     * @param providersScanned number of providers the run consulted
     * @param modelsUpdated    number of model rows whose pricing was
     *                         updated this run
     * @param warnings         human-readable per-provider issues to surface
     *                         in the UI
     * @param removed          each model removed because its provider stopped
     *                         listing it, as "{@code <model> on <provider>}"
     *                         (JF-1268)
     * @param ollamaModels     the model prices the read of ollama.com/pricing stored ({@link OllamaCloudRates}); 0 when
     *                         Ollama Cloud is not configured or the read stored none (JF-1353)
     * @param ollamaWarnings   what that read saw, apart from {@code warnings}, which are the model lists' and LiteLLM's
     */
    public record RefreshResult(
            boolean skipped,
            int providersScanned,
            int modelsUpdated,
            List<String> warnings,
            List<String> removed,
            int ollamaModels,
            List<String> ollamaWarnings
    ) {

        /** A run that removed no model. */
        public RefreshResult(boolean skipped, int providersScanned, int modelsUpdated, List<String> warnings) {
            this(skipped, providersScanned, modelsUpdated, warnings, List.of());
        }

        /** A run that did not read Ollama Cloud's prices. */
        public RefreshResult(boolean skipped, int providersScanned, int modelsUpdated, List<String> warnings,
                             List<String> removed) {
            this(skipped, providersScanned, modelsUpdated, warnings, removed, 0, List.of());
        }
    }

    /**
     * Top-level entrypoint: read the toggle, fetch the catalog, apply.
     *
     * <p>Returns a result summary even on the disabled / network-failure
     * paths so callers (the nightly job and the manual-trigger endpoint)
     * can render a coherent log line / response without throwing.
     */
    public static RefreshResult refresh() {
        var enabled = ConfigService.get("pricing.refresh.enabled");
        if (!"true".equalsIgnoreCase(enabled)) {
            return new RefreshResult(true, 0, 0, List.of());
        }
        var result = refreshWith(fetchLiteLlmCatalog());
        var ollama = OllamaCloudRates.refreshIfConfigured();
        return new RefreshResult(result.skipped(), result.providersScanned(), result.modelsUpdated(), result.warnings(),
                result.removed(), ollama.models(), ollama.warnings());
    }

    /**
     * One run against {@code liteLlm}, LiteLLM's manifest, or null when it could not be fetched: each provider's own
     * model list is read first, then every provider's prices are applied ({@link #applyPrices}). Public so a test runs
     * the whole refresh without the GitHub fetch.
     */
    public static RefreshResult refreshWith(@Nullable JsonObject liteLlm) {
        var warnings = new ArrayList<String>();
        if (liteLlm == null) warnings.add("Failed to fetch LiteLLM pricing catalog from " + LITELLM_URL);
        var lists = readProviderLists(warnings);
        var applied = applyPrices(liteLlm == null ? new JsonObject() : liteLlm, lists.prices());
        warnings.addAll(applied.warnings());
        var retired = retireUnlisted(lists.ids());
        warnings.addAll(retired.warnings());
        return new RefreshResult(false, applied.providersScanned(), applied.modelsUpdated(), warnings, retired.removed());
    }

    /** What one run read: each provider's prices, and every model id its list names, unfiltered. */
    private record ProviderLists(Map<String, ListedPrices> prices, Map<String, Set<String>> ids) {}

    /**
     * The prices a provider's own model list gives today, by model id and price field. A field the list gives no
     * price for is absent, so LiteLLM's price is used for it.
     */
    public record ListedPrices(Map<String, Map<String, Double>> byModel) {

        /** From {@link ModelDiscoveryService#discover}'s models, whose unlisted prices read -1. */
        public static ListedPrices of(List<Map<String, Object>> discovered) {
            var byModel = new HashMap<String, Map<String, Double>>();
            for (var model : discovered) {
                if (!(model.get("id") instanceof String id) || id.isBlank()) continue;
                var prices = new HashMap<String, Double>();
                for (var field : PRICE_FIELDS) {
                    if (model.get(field) instanceof Number price && price.doubleValue() >= 0) {
                        prices.put(field, price.doubleValue());
                    }
                }
                byModel.put(id, prices);
            }
            return new ListedPrices(byModel);
        }
    }

    /**
     * Read the model list of every refreshed provider that has a base URL and an API key. A list that cannot be read is
     * a warning, and that provider is left out, so this run only fills its missing prices and removes none of its models.
     *
     * <p>The ids that decide a removal come from the unfiltered list ({@link ModelDiscoveryService#listAllModelIds}):
     * discovery drops embedding, speech and other non-chat models, which an operator may still have configured.
     */
    private static ProviderLists readProviderLists(List<String> warnings) {
        var prices = new HashMap<String, ListedPrices>();
        var ids = new HashMap<String, Set<String>>();
        for (var name : refreshedProviders()) {
            var baseUrl = ConfigService.get("provider." + name + ".baseUrl");
            var apiKey = ConfigService.get("provider." + name + ".apiKey");
            if (baseUrl == null || baseUrl.isBlank() || apiKey == null || apiKey.isBlank()) continue;
            switch (ModelDiscoveryService.discover(name, baseUrl, apiKey)) {
                case DiscoveryResult.Ok(var models) -> {
                    prices.put(name, ListedPrices.of(models));
                    if (OpenRouterHosts.listsHosts(name)) OpenRouterHosts.warmAll(name);
                    var all = ModelDiscoveryService.listAllModelIds(baseUrl, apiKey);
                    if (all.isEmpty()) {
                        warnings.add(("%s: its full model list could not be read, so none of its models was checked "
                                + "for removal").formatted(name));
                    } else {
                        ids.put(name, Set.copyOf(all));
                    }
                }
                case DiscoveryResult.Error(_, var message) -> warnings.add(
                        "%s: its model list could not be read (%s), so only its missing prices were filled"
                                .formatted(name, message));
            }
        }
        return new ProviderLists(prices, ids);
    }

    /**
     * Keys a stored model carries while its provider's list leaves it out (JF-1268): when a read first missed it, how
     * many reads have, and whether the operator was told it is still in use. A read that lists it clears all three.
     */
    static final String UNLISTED_SINCE = "unlistedSince";
    static final String UNLISTED_READS = "unlistedReads";
    static final String UNLISTED_ALERTED = "unlistedAlerted";

    /**
     * Three reads spanning two days: three nights of the 03:00 refresh, which clicks of Refresh now on one evening can
     * never reach. An hour short of 48, so a night whose run fires a little earlier than the first still counts.
     */
    static final int RETIRE_AFTER_READS = 3;
    static final Duration RETIRE_AFTER = Duration.ofHours(47);

    /** What {@link #retireUnlisted} removed, as "{@code <model> on <provider>}", and the warnings it raised. */
    public record Retired(List<String> removed, List<String> warnings) {}

    /**
     * Count, against {@code listed}, each provider's full id list read this run, the stored models the list leaves out
     * (JF-1268), and remove a model once {@link #RETIRE_AFTER_READS} reads spanning {@link #RETIRE_AFTER} have missed
     * it. A model stays when its base model, the id before {@code :}, is listed, since a suffix such as {@code :floor}
     * routes the base model and is listed nowhere; and while an agent, a live task or a setting names it
     * ({@link ProviderModelReferences}), which the operator is alerted to once. A chat that had chosen a removed model
     * goes back to its agent's model, as the delete route does, and the operator is told. A provider with no list here,
     * or an empty one, is left as it is.
     */
    public static Retired retireUnlisted(Map<String, Set<String>> listed) {
        var removed = new ArrayList<String>();
        var warnings = new ArrayList<String>();
        var now = AppClock.now();
        for (var entry : listed.entrySet()) {
            var provider = entry.getKey();
            if (entry.getValue().isEmpty()) continue;
            Unlisted found;
            try {
                found = markUnlisted(provider, entry.getValue(), now);
            } catch (Exception e) {
                Logger.error(e, "Checking %s's unlisted models failed", provider);
                warnings.add(provider + ": " + e.getMessage());
                continue;
            }
            if (found.rejection() != null) {
                warnings.add("%s: its unlisted models were not updated: %s".formatted(provider, found.rejection()));
                continue;
            }
            for (var gone : found.removed()) {
                // After the write, as the delete route does, so a write the config rules refuse resets no chat.
                var chats = Tx.run(() -> ConversationService.clearModelOverridesNaming(provider, gone.id()));
                removed.add(gone.id() + " on " + provider);
                EventLogger.info(LOG_CATEGORY, ("Removed model %s from provider %s: its own model list has not listed it "
                        + "since %s").formatted(gone.id(), provider, gone.since()));
                if (!chats.isEmpty()) OperatorAlerts.onUnlistedModelRemoved(provider, gone.id(), gone.since(), chats.size());
            }
            for (var kept : found.inUse()) {
                warnings.add("%s: model %s is no longer listed but is still in use, so it was kept"
                        .formatted(provider, kept.id()));
                if (!kept.alert()) continue;
                EventLogger.warn(LOG_CATEGORY, ("Model %s of provider %s is no longer listed but is still in use by %d "
                        + "reference(s)").formatted(kept.id(), provider, kept.uses().size()));
                OperatorAlerts.onUnlistedModelInUse(provider, kept.id(), kept.since(), kept.uses());
            }
        }
        return new Retired(removed, warnings);
    }

    private static final String LOG_CATEGORY = "llm";

    private record Gone(String id, Instant since) {}

    private record InUse(String id, Instant since, List<ProviderModelReferences.Reference> uses, boolean alert) {}

    private record Unlisted(List<Gone> removed, List<InUse> inUse, @Nullable String rejection) {}

    private static Unlisted markUnlisted(String provider, Set<String> ids, Instant now) {
        return ProviderModelLists.locked(provider, () -> Tx.inOwnTransaction(() -> markUnlistedLocked(provider, ids, now)));
    }

    private static Unlisted markUnlistedLocked(String provider, Set<String> ids, Instant now) {
    var key = ProviderModelLists.key(provider);
    var raw = ConfigService.get(key);
    var models = raw == null || raw.isBlank() ? null : parseModelsArray(raw);
    var removed = new ArrayList<Gone>();
    var inUse = new ArrayList<InUse>();
    if (models == null) return new Unlisted(removed, inUse, null);
    boolean changed = false;
    for (var it = models.iterator(); it.hasNext(); ) {
        if (!(it.next() instanceof JsonObject model)) continue;
        var id = extractModelId(model);
        if (id == null) continue;
        if (listed(id, ids)) {
            changed |= clearUnlisted(model);
            continue;
        }
        var since = unlistedSince(model, now);
        var reads = JsonArgs.optInt(model, UNLISTED_READS, 0) + 1;
        model.addProperty(UNLISTED_SINCE, since.toString());
        model.addProperty(UNLISTED_READS, reads);
        changed = true;
        if (reads < RETIRE_AFTER_READS || Duration.between(since, now).compareTo(RETIRE_AFTER) < 0) continue;
        var uses = ProviderModelReferences.find(provider, id);
        if (uses.isEmpty()) {
            it.remove();
            removed.add(new Gone(id, since));
            continue;
        }
        var alert = !JsonArgs.optBool(model, UNLISTED_ALERTED);
        if (alert) model.addProperty(UNLISTED_ALERTED, true);
        inUse.add(new InUse(id, since, uses, alert));
    }
    if (!changed) return new Unlisted(removed, inUse, null);
    var rejection = ConfigService.setWithSideEffects(key, GsonHolder.GSON.toJson(models));
    return rejection == null ? new Unlisted(removed, inUse, null) : new Unlisted(List.of(), List.of(), rejection);
    }

    private static boolean listed(String id, Set<String> ids) {
        if (ids.contains(id)) return true;
        var colon = id.indexOf(':');
        return colon > 0 && ids.contains(id.substring(0, colon));
    }

    private static boolean clearUnlisted(JsonObject model) {
        boolean had = model.has(UNLISTED_SINCE) || model.has(UNLISTED_READS) || model.has(UNLISTED_ALERTED);
        model.remove(UNLISTED_SINCE);
        model.remove(UNLISTED_READS);
        model.remove(UNLISTED_ALERTED);
        return had;
    }

    private static Instant unlistedSince(JsonObject model, Instant now) {
        try {
            return model.has(UNLISTED_SINCE) ? Instant.parse(model.get(UNLISTED_SINCE).getAsString()) : now;
        } catch (RuntimeException _) {
            return now;
        }
    }

    /** The providers a refresh covers: each with a stored model list, bar {@link #SKIPPED_PROVIDERS}. */
    public static List<String> refreshedProviders() {
        var keys = Tx.run(() -> Config.find("key LIKE ?1", "provider.%.models").<Config>fetch()
                .stream()
                .map(c -> c.key)
                .toList());
        var names = new ArrayList<String>();
        for (var key : keys) {
            var parts = key.split("\\.");
            if (parts.length == 3 && !SKIPPED_PROVIDERS.contains(parts[1])) names.add(parts[1]);
        }
        return names;
    }

    /**
     * Fetch and parse LiteLLM's pricing manifest. Returns {@code null} on any
     * network or parse failure — caller treats null as "skip this run, try
     * again next schedule."
     */
    public static @Nullable JsonObject fetchLiteLlmCatalog() {
        try {
            var req = new Request.Builder()
                    .url(LITELLM_URL)
                    .header(HttpKeys.ACCEPT, HttpKeys.APPLICATION_JSON)
                    .get()
                    .build();
            var call = HttpFactories.general().newCall(req);
            call.timeout().timeout(FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            try (var response = call.execute()) {
                if (response.code() != 200) {
                    Logger.warn("LiteLLM pricing fetch failed: HTTP %s", response.code());
                    return null;
                }
                var body = response.body().string();
                return JsonParser.parseString(body).getAsJsonObject();
            }
        } catch (Exception e) {
            Logger.warn(e, "LiteLLM pricing fetch failed");
            return null;
        }
    }

    /**
     * Apply a parsed LiteLLM catalog to every operator-configured provider's
     * model list. Each {@code provider.{name}.models} config row is read,
     * iterated, fields filled where missing, and written back as a single
     * atomic upsert.
     *
     * <p>Visible for testing — pass a hand-built JsonObject mimicking
     * LiteLLM's shape to exercise the apply logic without network.
     */
    public static RefreshResult applyCatalog(JsonObject catalog) {
        return applyPrices(catalog, Map.of());
    }

    /**
     * Apply {@code catalog}, LiteLLM's manifest, and {@code listed}, the provider lists read this run, to every
     * refreshed provider's stored models.
     *
     * <p>A provider whose list was read has each price replaced by its current one, the list's where it gives one and
     * LiteLLM's otherwise, except a price the operator entered ({@link ProviderModelLists#OPERATOR_PRICES}) and the
     * prices of a model the list no longer has. A provider whose list was not read only has its missing prices filled
     * from LiteLLM: without its list there is no telling which prices it publishes itself, and one night on LiteLLM's
     * figures would replace them until the next.
     */
    public static RefreshResult applyPrices(JsonObject catalog, Map<String, ListedPrices> listed) {
        var warnings = new ArrayList<String>();
        int totalUpdated = 0;
        int scanned = 0;
        for (var providerName : refreshedProviders()) {
            scanned++;
            try {
                int updated = applyToProvider(providerName, catalog, listed.get(providerName));
                totalUpdated += updated;
                Logger.info("Price refresh: updated prices on %d model%s for %s",
                        updated, updated == 1 ? "" : "s", providerName);
            } catch (Exception e) {
                Logger.error(e, "Price refresh failed for provider %s", providerName);
                warnings.add(providerName + ": " + e.getMessage());
            }
        }
        return new RefreshResult(false, scanned, totalUpdated, warnings);
    }

    /**
     * Apply pricing to one provider's models config, writing it back if any field changed. Returns the count of models
     * whose prices changed.
     *
     * <p>In a transaction of its own, so one provider's failed write never dooms the refresh route's, nor the other
     * providers' writes with it (JF-1094).
     */
    private static int applyToProvider(String providerName, JsonObject catalog, @Nullable ListedPrices listed) {
        return ProviderModelLists.locked(providerName, () -> Tx.inOwnTransaction(() -> {
            var configKey = ProviderModelLists.key(providerName);
            var raw = ConfigService.get(configKey);
            if (raw == null || raw.isBlank()) return 0;

            JsonArray models = parseModelsArray(raw);
            if (models == null) return 0;

            int modelsUpdated = 0;
            for (var el : models) {
                if (applyToModel(el, catalog, listed)) modelsUpdated++;
            }

            if (modelsUpdated > 0) {
                ConfigService.set(configKey, GsonHolder.GSON.toJson(models));
            }
            return modelsUpdated;
        }));
    }

    private static @Nullable JsonArray parseModelsArray(String raw) {
        try {
            return JsonParser.parseString(raw).getAsJsonArray();
        } catch (Exception _) {
            return null;
        }
    }

    /** Returns true if any price or capability on the model changed. */
    private static boolean applyToModel(JsonElement el, JsonObject catalog, @Nullable ListedPrices listed) {
        if (!el.isJsonObject()) return false;
        var model = el.getAsJsonObject();
        var id = extractModelId(model);
        if (id == null) return false;

        boolean changed = false;

        // Prices use the strict lookup only. A price belongs to the host: the
        // same model costs different amounts on Together and Azure, so a
        // cross-host match would import a number that is simply wrong.
        var priced = lookupCatalog(catalog, id);
        var entered = ProviderModelLists.operatorPrices(model);
        // A model its provider's list no longer has keeps its prices: that host quotes none today, and LiteLLM's
        // would be another host's (deepseek/deepseek-r1, gone from OpenRouter, matched DeepSeek's own entry).
        var own = listed == null ? null : listed.byModel().get(id);
        for (var key : LITELLM_PRICE_KEYS.entrySet()) {
            var field = key.getKey();
            double litellm = priced == null ? -1 : extractPerMillion(priced, key.getValue());
            if (listed == null) {
                changed |= fillIfMissing(model, field, litellm);
            } else if (own != null && !entered.contains(field)) {
                changed |= replaceIfDifferent(model, field, own.getOrDefault(field, litellm));
            }
        }

        // Capabilities match more loosely, because a capability belongs to the
        // model rather than the host — Kimi-K3 calls tools whoever serves it.
        // The strict chain misses every Together model (LiteLLM keys them under
        // other hosts, lower-cased), which is why the fallback exists at all.
        var capable = priced != null ? priced : lookupCatalogByBareName(catalog, id);
        if (capable != null) changed |= fillCapabilities(model, capable);

        return changed;
    }

    /**
     * Fill capability flags from a LiteLLM entry (JCLAW-1077).
     *
     * <p>Upward only: a capability is written when absent or {@code false} and
     * never cleared. A third-party catalog may add to what a provider
     * reported, never contradict it.
     */
    private static boolean fillCapabilities(JsonObject model, JsonObject entry) {
        boolean changed = false;
        changed |= raiseFlag(model, KEY_SUPPORTS_VISION, entry, "supports_vision");
        changed |= raiseFlag(model, KEY_SUPPORTS_AUDIO, entry, "supports_audio_input");
        changed |= raiseFlag(model, KEY_SUPPORTS_THINKING, entry, "supports_reasoning");
        // Tools are the exception: an explicit value is authoritative either way.
        // A stored false is the operator's checkbox or a negative learned from a
        // real provider rejection (JCLAW-1076); neither is a community file's to
        // overrule. A stored true needs no help, and absent already behaves as
        // supported — so this only ever makes an implicit yes explicit.
        if (!model.has(KEY_SUPPORTS_TOOLS) && readFlag(entry, "supports_function_calling")) {
            model.addProperty(KEY_SUPPORTS_TOOLS, true);
            changed = true;
        }
        return changed;
    }

    /** Set {@code field} true when the catalog says so and the model doesn't already. */
    private static boolean raiseFlag(JsonObject model, String field, JsonObject entry, String catalogKey) {
        if (!readFlag(entry, catalogKey)) return false;
        if (model.has(field) && !model.get(field).isJsonNull()
                && model.get(field).getAsJsonPrimitive().isBoolean()
                && model.get(field).getAsBoolean()) {
            return false;
        }
        model.addProperty(field, true);
        return true;
    }

    /** LiteLLM leaves unknown capabilities as null rather than false, so absent means unknown. */
    private static boolean readFlag(JsonObject entry, String key) {
        return entry.has(key) && entry.get(key).isJsonPrimitive()
                && entry.get(key).getAsJsonPrimitive().isBoolean()
                && entry.get(key).getAsBoolean();
    }

    /**
     * Case-insensitive match on the bare model name, ignoring the host prefix
     * LiteLLM keys on ({@code azure_ai/kimi-k2.6} matches {@code moonshotai/Kimi-K2.6}).
     *
     * <p>Capability lookup only — see {@link #applyToModel} for why prices must
     * not use it. Entries are scanned rather than indexed: this runs nightly
     * over a few dozen configured models, so a map would cost more to build
     * than the scans it saves.
     */
    static @Nullable JsonObject lookupCatalogByBareName(JsonObject catalog, String id) {
        var bare = bareName(id);
        if (bare.isBlank()) return null;
        for (var e : catalog.entrySet()) {
            if (!e.getValue().isJsonObject()) continue;
            if (bare.equals(bareName(e.getKey()))) return e.getValue().getAsJsonObject();
        }
        return null;
    }

    private static String bareName(String key) {
        var last = key.contains("/") ? key.substring(key.lastIndexOf('/') + 1) : key;
        return last.toLowerCase();
    }

    private static @Nullable String extractModelId(JsonObject model) {
        if (!model.has("id") || model.get("id").isJsonNull()) return null;
        var id = model.get("id").getAsString();
        return (id == null || id.isBlank()) ? null : id;
    }

    /**
     * Look up a model id in LiteLLM's catalog, trying progressively looser
     * normalizations. Operators see provider-specific id shapes
     * ({@code openai/gpt-4o} via OpenRouter, {@code gpt-4o} direct,
     * {@code gpt-4o-2024-08-06} version-pinned); LiteLLM keys on the
     * canonical bare form.
     *
     * <p>Returns the matching entry's JsonObject, or {@code null} on miss.
     */
    public static @Nullable JsonObject lookupCatalog(JsonObject catalog, String id) {
        var candidates = new ArrayList<String>();
        candidates.add(id);
        // Strip provider prefix (e.g. "openai/gpt-4o" → "gpt-4o").
        if (id.contains("/")) {
            candidates.add(id.substring(id.lastIndexOf('/') + 1));
        }
        // Strip version-date suffix (e.g. "gpt-4o-2024-08-06" → "gpt-4o").
        candidates.add(stripVersionSuffix(id));
        if (id.contains("/")) {
            candidates.add(stripVersionSuffix(id.substring(id.lastIndexOf('/') + 1)));
        }
        // Strip Ollama-style :tag (e.g. "kimi-k2.5:latest" → "kimi-k2.5").
        if (id.contains(":")) {
            candidates.add(id.substring(0, id.indexOf(':')));
        }
        for (var c : candidates) {
            if (c == null || c.isBlank()) continue;
            if (catalog.has(c) && catalog.get(c).isJsonObject()) {
                return catalog.getAsJsonObject(c);
            }
        }
        return null;
    }

    /** Delegate to the canonical helper to keep one source of truth on id normalization. */
    private static String stripVersionSuffix(String id) {
        return ModelCatalogParser.stripVersionSuffix(id);
    }

    /** Read a per-token price from LiteLLM and convert to JClaw's per-million convention. */
    private static double extractPerMillion(JsonObject entry, String key) {
        if (!entry.has(key) || entry.get(key).isJsonNull()) return -1;
        try {
            return entry.get(key).getAsDouble() * 1_000_000;
        } catch (NumberFormatException _) {
            return -1;
        }
    }

    /** Set {@code field} to {@code current}, a price of -1 meaning none is known; true when the stored one differed. */
    private static boolean replaceIfDifferent(JsonObject model, String field, double current) {
        if (current < 0) return false;
        if (model.get(field) instanceof JsonPrimitive stored && stored.isNumber() && stored.getAsDouble() == current) {
            return false;
        }
        model.addProperty(field, current);
        return true;
    }

    /**
     * Fill a price field on the model JSON only if the existing value is absent or {@code -1}, as a provider whose own
     * list was not read gets. Returns true when a write happened — caller tallies this to know whether the provider's
     * models JSON needs to be persisted.
     */
    private static boolean fillIfMissing(JsonObject model, String field, double newValue) {
        if (newValue < 0) return false;
        if (model.has(field) && !model.get(field).isJsonNull()) {
            try {
                if (model.get(field).getAsDouble() != -1) return false;
            } catch (NumberFormatException _) { /* unparseable existing value → treat as missing */ }
        }
        model.addProperty(field, newValue);
        return true;
    }
}
