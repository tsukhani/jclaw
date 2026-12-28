package controllers;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import llm.PaymentModality;
import llm.ProviderLabels;
import llm.ProviderLocality;
import llm.ProviderRegistry;
import llm.ProviderType;
import memory.JpaMemoryStore;
import memory.MemoryVectorSettings;
import org.jspecify.annotations.Nullable;
import play.mvc.Controller;
import play.mvc.With;
import play.mvc.results.Result;
import services.ConfigService;
import services.ConversationService;
import services.LoadTestRunner;
import services.LocalProviderProbeSupport;
import services.ModelDiscoveryService;
import services.PricingRefreshService;
import services.ProviderModelLists;
import services.ProviderModelReferences;
import services.ProviderRemoval;
import services.discovery.DiscoveryResult;
import services.video.VideoInterpretationClient;
import services.video.VideoInterpretationRouter;
import utils.ApiResponses;
import utils.ErrorTemplate;
import utils.JsonArgs;
import utils.LlmErrorTemplates;
import utils.Strings;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.regex.Pattern;

import static controllers.AgentAccess.Level.OPEN;
import static utils.GsonHolder.GSON;

/**
 * Provider management endpoints — model discovery from provider APIs.
 */
@With(AuthCheck.class)
public class ApiProvidersController extends Controller {

    private static final Gson gson = GSON;
    private static final String PROVIDER_CONFIG_PREFIX = "provider.";
    // The providers are the instance's setup, and a probe or a discovery dials one with its key (JF-292).
    private static final String READ_PROVIDERS = "read the providers or their models";
    private static final String DIAL_PROVIDER = "probe a provider or discover its models";
    private static final String BASE_URL_SUFFIX = ".baseUrl";
    private static final String API_KEY_SUFFIX = ".apiKey";
    private static final String SUPPORTS_VISION = "supportsVision";
    /** The extra key on a {@code model_in_use} or {@code provider_in_use} 409 that lists what still names it. */
    private static final String KEY_REFERENCES = "references";

    public record DiscoverModelsResponse(List<Map<String, Object>> models, int count) {}

    /**
     * {@code removed}: each model removed because its provider stopped listing it, as "{@code <model> on <provider>}".
     * {@code ollamaModels} and {@code ollamaWarnings}: the model prices the read of ollama.com/pricing stored, and what it
     * saw (JF-1353).
     */
    public record RefreshPricesResponse(boolean skipped, int providersScanned, int modelsUpdated, List<String> warnings,
                                        List<String> removed, int ollamaModels, List<String> ollamaWarnings) {}

    /**
     * @param subscriptionStartedAt the day the subscription began, {@code YYYY-MM-DD}, or null when unset (JF-1353)
     * @param local effective locality — the operator's Remote/Local flag, {@code provider.<name>.local}
     *              (JCLAW-1102); the base URL is not consulted. Gates the memory embedding and
     *              reranker pickers.
     * @param displayName the name the web UI shows the provider by, {@code provider.<name>.displayName}, or null when
     *                    none is set (JF-1471)
     */
    public record ProviderInfo(String name,
                               String paymentModality,
                               BigDecimal subscriptionMonthlyUsd,
                               @Nullable String subscriptionStartedAt,
                               List<String> supportedModalities,
                               boolean local,
                               @Nullable String displayName) {}

    /** A model's canonical id paired with its human-readable display name. */
    public record ModelRef(String id, String name) {}

    public record ProviderModelsResponse(String provider, List<ModelRef> models, int count) {}

    public record AddModelResponse(String provider, ModelRef model, int count) {}

    /** Live reachability of a (typically local) provider's OpenAI-compatible endpoint. */
    public record ReachableResponse(String provider, boolean reachable, int modelCount,
                                    @Nullable String reason) {}

    /**
     * Result of embedding-probing one model (JCLAW-931). {@code dimensions} is the length
     * of the vector the model actually returned, and is 0 when {@code ok} is false.
     */
    public record EmbeddingProbeResponse(String provider, String model, boolean ok, int dimensions,
                                        @Nullable String error) {}

    /**
     * GET /api/providers — billing-shape projection of each configured
     * provider. Returns name, selected modality, subscription monthly
     * price, and the supported-modality set so the Settings UI knows
     * which choices to offer and the Chat Cost dashboard knows how to
     * partition spend.
     */
    @ApiResponse(responseCode = "200", content = @Content(array = @ArraySchema(schema = @Schema(implementation = ProviderInfo.class))))
    @Operation(summary = "List configured LLM providers")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): the providers are the instance's setup")
    public static void list() {
        RequestPrincipal.requireOperatorOrMain(READ_PROVIDERS);
        var infos = ProviderRegistry.listAll().stream()
                .filter(p -> !isInternalProvider(p.config().name()))
                .map(p -> {
                    var cfg = p.config();
                    var supported = PaymentModality.supportedFor(cfg.name()).stream()
                            .map(Enum::name)
                            .sorted()
                            .toList();
                    var started = cfg.subscriptionStartedAt();
                    return new ProviderInfo(
                            cfg.name(),
                            cfg.paymentModality().name(),
                            cfg.subscriptionMonthlyUsd(),
                            started != null ? started.toString() : null,
                            supported,
                            ProviderLocality.isLocal(cfg.name()),
                            displayNameOf(cfg.name()));
                })
                .toList();
        renderJSON(gson.toJson(infos));
    }

    /**
     * The body {@code POST /api/providers} takes: {@code name} alone makes a provider card with blank base URL and key,
     * and every other field is stored as the row of the same name, {@code provider.<name>.<field>}. {@code type} is
     * {@code openai-compatible} (the default) or {@code ollama}; {@code keepAlive} and {@code useNativeApi} go with
     * {@code ollama} only. {@code paymentModality} is {@code PER_TOKEN} or {@code SUBSCRIPTION}. {@code models} takes
     * the entries {@code POST /api/providers/{name}/models} takes, each written as that route writes it.
     */
    @SuppressWarnings("unused")
    public record CreateProviderRequest(String name,
                                        @Nullable String type,
                                        @Nullable String displayName,
                                        @Nullable String baseUrl,
                                        @Nullable String apiKey,
                                        @Nullable String leaderboardUrl,
                                        @Nullable String paymentModality,
                                        @Nullable Double subscriptionMonthlyUsd,
                                        @Nullable String subscriptionStartedAt,
                                        @Nullable String subscriptionMeasureFrom,
                                        @Nullable Boolean enabled,
                                        @Nullable Boolean local,
                                        @Nullable String keepAlive,
                                        @Nullable Boolean useNativeApi,
                                        @Nullable List<ModelInfoRequest> models) {}

    /**
     * @param registered whether the registry serves the provider now, which takes a base URL and a key
     * @param config     each row written, under its full key, a credential masked
     */
    public record CreateProviderResponse(String name, String type, boolean registered,
                                         Map<String, @Nullable String> config) {}

    /**
     * POST /api/providers — a new provider, its rows written together or not at all (JF-1463). A name any row
     * already uses is a 409, so this never points a stored key at another URL: changing a provider stays
     * {@code POST /api/config}'s, which only the operator may write.
     */
    @SuppressWarnings("java:S2259")
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = CreateProviderRequest.class)))
    @ApiResponse(responseCode = "201", content = @Content(schema = @Schema(implementation = CreateProviderResponse.class)))
    @Operation(summary = "Create an LLM provider: name, type (openai-compatible by default, or ollama), base URL, "
            + "key, billing and models; a name already in use is a 409")
    @AgentAccess(value = OPEN,
            reason = "adds a provider to every model picker: the operator and main only "
                    + "(RequestPrincipal.requireOperatorOrMain); a name in use is a 409, so no stored key is "
                    + "pointed at a new URL, and the baseUrl stays behind SsrfGuard")
    public static void create() {
        RequestPrincipal.requireOperatorOrMain("create a provider");
        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "A JSON object with 'name' is required");
            throw ApiResponses.unreachable();
        }
        var name = newProviderName(body);
        var type = newProviderType(body);
        var rows = newProviderRows(body, name, type);
        for (var row : rows.entrySet()) {
            var rejection = ConfigService.rejectionFor(row.getKey(), row.getValue());
            if (rejection == null) continue;
            // A 400 for the models, as POST /api/providers/{name}/models answers; a 403 for a row
            // POST /api/config would refuse, as that route answers.
            if (row.getKey().equals(ProviderModelLists.key(name))) {
                ApiResponses.error(400, ApiResponses.INVALID_REQUEST, rejection);
            }
            ApiResponses.error(403, ApiResponses.FORBIDDEN, rejection);
        }
        var prefix = PROVIDER_CONFIG_PREFIX + name + ".";
        boolean created = ProviderModelLists.locked(name, () -> ConfigService.setAllIfNoneUnder(prefix, rows));
        if (!created) {
            ApiResponses.error(409, ApiResponses.CONFLICT,
                    "Provider '%s' already exists; change it in Settings > LLM Providers".formatted(name));
        }
        // The registry otherwise re-reads the config only once a minute.
        ProviderRegistry.refreshNow();
        var shown = new LinkedHashMap<String, @Nullable String>();
        rows.forEach((key, value) -> shown.put(key, ConfigService.maskValue(key, value)));
        ModelChoiceLog.providerAdded(name, type, rows.getOrDefault(prefix + "baseUrl", ""), newProviderModels(body).asList()
                .stream().map(model -> JsonArgs.optString(model.getAsJsonObject(), KEY_ID, "").trim()).toList());
        response.status = 201;
        renderJSON(gson.toJson(new CreateProviderResponse(name, type.value(), ProviderRegistry.get(name) != null, shown)));
    }

    // A dot would split provider.<name>.<field> elsewhere than at the name, and an upper-case letter would make a
    // second card for a name the substring rules read case-blind.
    private static final Pattern PROVIDER_NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final String KEY_DISPLAY_NAME = "displayName";
    private static final List<String> NEW_PROVIDER_TEXT_FIELDS = List.of(
            KEY_DISPLAY_NAME, "leaderboardUrl", "subscriptionStartedAt", "subscriptionMeasureFrom", "keepAlive");
    private static final List<String> NEW_PROVIDER_FLAG_FIELDS = List.of("enabled", "local", "useNativeApi");
    private static final Set<String> OLLAMA_ONLY_FIELDS = Set.of("keepAlive", "useNativeApi");
    private static final Set<String> NEW_PROVIDER_FIELDS = Set.of("name", "type", "baseUrl", "apiKey", KEY_DISPLAY_NAME,
            "leaderboardUrl",
            "paymentModality", "subscriptionMonthlyUsd", "subscriptionStartedAt", "subscriptionMeasureFrom", "enabled",
            "local", "keepAlive", "useNativeApi", "models");

    private static String newProviderName(JsonObject body) {
        var name = body.has(KEY_NAME) && body.get(KEY_NAME).isJsonPrimitive() ? body.get(KEY_NAME).getAsString() : "";
        if (!PROVIDER_NAME.matcher(name).matches()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Field 'name' is required: lowercase letters, digits "
                    + "and hyphens, starting with a letter or digit, at most 64 characters");
        }
        refuseReservedName(name);
        return name;
    }

    private static void refuseReservedName(String name) {
        if (isInternalProvider(name) || ProviderRegistry.isImageOnly(name)) {
            ApiResponses.error(403, ApiResponses.FORBIDDEN,
                    "'%s' is reserved for a provider JClaw runs itself".formatted(name));
        }
    }

    /** {@code name}'s display name, or null when it has none and the web UI names it by its name. */
    private static @Nullable String displayNameOf(String name) {
        var stored = ConfigService.get(PROVIDER_CONFIG_PREFIX + name + ConfigService.PROVIDER_DISPLAY_NAME_SUFFIX);
        return stored == null || stored.isBlank() ? null : stored.trim();
    }

    /** The display name in force once a rename is done, or null when it was cleared. */
    public record DisplayNameResponse(String provider, @Nullable String displayName) {}

    /** {@code displayName} a string to set, or null or blank to clear the one set. */
    @SuppressWarnings("unused")
    public record DisplayNameRequest(@Nullable String displayName) {}

    /**
     * PUT /api/providers/{name}/display-name — the name the web UI shows a provider by (JF-1471). The provider's own
     * name, which routes, config keys and agent settings use, never changes; a null or blank display name clears the
     * one set, and the web UI names the provider as it did before.
     */
    @SuppressWarnings("java:S2259")
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = DisplayNameRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = DisplayNameResponse.class)))
    @Operation(summary = "Set or clear the name the web UI shows a provider by; the provider's own name stays as it is")
    @AgentAccess(value = OPEN,
            reason = "renames a provider in every model picker: the operator and main only "
                    + "(RequestPrincipal.requireOperatorOrMain); the provider's own name and settings stay as they are")
    public static void updateDisplayName(String name) {
        RequestPrincipal.requireOperatorOrMain("rename a provider");
        refuseReservedName(name);
        var prefix = PROVIDER_CONFIG_PREFIX + name + ".";
        if (ConfigService.entriesUnder(prefix).isEmpty()) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "Provider '%s' is not configured".formatted(name));
        }
        var body = JsonBodyReader.readJsonBody();
        if (body == null || !body.has(KEY_DISPLAY_NAME)) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "Field 'displayName' is required: the name to show, or null to clear it");
            throw ApiResponses.unreachable();
        }
        var given = body.get(KEY_DISPLAY_NAME);
        if (!given.isJsonNull() && !(given.isJsonPrimitive() && given.getAsJsonPrimitive().isString())) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Field 'displayName' must be a string or null");
        }
        var displayName = given.isJsonNull() ? "" : given.getAsString().trim();
        var key = prefix + KEY_DISPLAY_NAME;
        if (displayName.isEmpty()) {
            ConfigService.deleteWithSideEffects(key);
            renderJSON(gson.toJson(new DisplayNameResponse(name, null)));
        }
        var rejection = ConfigService.setWithSideEffects(key, displayName);
        if (rejection != null) ApiResponses.error(400, ApiResponses.INVALID_REQUEST, rejection);
        renderJSON(gson.toJson(new DisplayNameResponse(name, displayName)));
    }

    /** {@code clearedChats}: the conversations that had picked one of its models, now on their agent's. */
    public record DeleteProviderResponse(String removed, List<Long> clearedChats) {}

    /**
     * DELETE /api/providers/{name} — remove a provider the operator or main added, its key and models with it
     * (JF-1521). One JClaw ships with is a 403, since the next start would seed its rows again. A 409 lists what still
     * names the provider, as {@link #deleteModel}'s does.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = DeleteProviderResponse.class)))
    @Operation(summary = "Delete an added LLM provider with its key and models; a built-in one is a 403, and a 409 lists "
            + "the agents, live tasks and settings still on it; chats that picked it go back to their agent's model")
    @AgentAccess(value = OPEN,
            reason = "removes a provider every model picker shows: the operator and main only "
                    + "(RequestPrincipal.requireOperatorOrMain), refused for a built-in one and while an agent, a live "
                    + "task or a setting names it")
    public static void delete(String name) {
        RequestPrincipal.requireOperatorOrMain("delete a provider");
        refuseReservedName(name);
        if (ProviderLabels.BUILT_IN.containsKey(name)) {
            ApiResponses.error(403, ApiResponses.FORBIDDEN,
                    "'%s' is built into JClaw and cannot be deleted; switch it off in Settings > LLM Providers instead"
                            .formatted(name));
        }
        switch (ProviderRemoval.remove(name)) {
            case ProviderRemoval.Outcome.NotConfigured() ->
                    ApiResponses.error(404, ApiResponses.NOT_FOUND, "Provider '%s' is not configured".formatted(name));
            case ProviderRemoval.Outcome.InUse(var references) ->
                    ApiResponses.error(409, ApiResponses.PROVIDER_IN_USE, ("Provider '%s' is still in use: point each "
                            + "reference at another provider, then delete it").formatted(name), KEY_REFERENCES, references);
            case ProviderRemoval.Outcome.Removed(var clearedChats) -> {
                ModelChoiceLog.providerDeleted(name, clearedChats.size());
                renderJSON(gson.toJson(new DeleteProviderResponse(name, clearedChats)));
            }
        }
    }

    private static ProviderType newProviderType(JsonObject body) {
        if (!body.has("type") || body.get("type").isJsonNull()) return ProviderType.OPENAI_COMPATIBLE;
        var type = body.get("type").isJsonPrimitive() ? ProviderType.parse(body.get("type").getAsString()) : null;
        if (type == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "Field 'type' must be " + ProviderType.allowedValues());
            throw ApiResponses.unreachable();
        }
        return type;
    }

    /** The rows a create writes, each keyed {@code provider.<name>.<field>}, in the order the card lists them. */
    private static SequencedMap<String, String> newProviderRows(JsonObject body, String name, ProviderType type) {
        var unknown = body.keySet().stream().filter(f -> !NEW_PROVIDER_FIELDS.contains(f)).sorted().toList();
        if (!unknown.isEmpty()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Unknown field(s) %s; a provider takes %s"
                    .formatted(String.join(", ", unknown), String.join(", ", NEW_PROVIDER_FIELDS.stream().sorted().toList())));
        }
        if (type != ProviderType.OLLAMA && OLLAMA_ONLY_FIELDS.stream().anyMatch(body::has)) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "'keepAlive' and 'useNativeApi' are Ollama settings: send them with \"type\": \"ollama\"");
        }
        var prefix = PROVIDER_CONFIG_PREFIX + name + ".";
        var rows = new LinkedHashMap<String, String>();
        rows.put(ProviderType.key(name), type.value());
        rows.put(prefix + "baseUrl", newProviderText(body, "baseUrl"));
        rows.put(prefix + "apiKey", newProviderText(body, "apiKey"));
        for (var field : NEW_PROVIDER_TEXT_FIELDS) {
            var value = newProviderText(body, field);
            if (!value.isEmpty()) rows.put(prefix + field, value);
        }
        for (var field : NEW_PROVIDER_FLAG_FIELDS) {
            if (body.has(field) && !body.get(field).isJsonNull()) rows.put(prefix + field, newProviderFlag(body, field));
        }
        var modality = newProviderText(body, "paymentModality");
        if (!modality.isEmpty()) rows.put(prefix + "paymentModality", newProviderModality(modality));
        if (body.has("subscriptionMonthlyUsd") && !body.get("subscriptionMonthlyUsd").isJsonNull()) {
            rows.put(prefix + "subscriptionMonthlyUsd", newProviderFee(body));
        }
        rows.put(ProviderModelLists.key(name), gson.toJson(newProviderModels(body)));
        return rows;
    }

    private static String newProviderText(JsonObject body, String field) {
        if (!body.has(field) || body.get(field).isJsonNull()) return "";
        var el = body.get(field);
        if (!el.isJsonPrimitive() || el.getAsJsonPrimitive().isBoolean()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Field '%s' must be a string".formatted(field));
        }
        return el.getAsString().trim();
    }

    private static String newProviderFlag(JsonObject body, String field) {
        var el = body.get(field);
        var text = el.isJsonPrimitive() ? el.getAsString().trim() : "";
        if (!"true".equalsIgnoreCase(text) && !"false".equalsIgnoreCase(text)) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Field '%s' must be true or false".formatted(field));
        }
        return text.toLowerCase(Locale.ROOT);
    }

    private static String newProviderModality(String given) {
        var wanted = given.toUpperCase(Locale.ROOT).replace('-', '_');
        if (Arrays.stream(PaymentModality.values()).anyMatch(modality -> modality.name().equals(wanted))) return wanted;
        ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Field 'paymentModality' must be PER_TOKEN or SUBSCRIPTION");
        throw ApiResponses.unreachable();
    }

    private static String newProviderFee(JsonObject body) {
        var el = body.get("subscriptionMonthlyUsd");
        BigDecimal fee = null;
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) fee = el.getAsBigDecimal();
        if (fee == null || fee.signum() < 0) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "Field 'subscriptionMonthlyUsd' must be a number of US dollars, 0 or more");
            throw ApiResponses.unreachable();
        }
        return fee.toPlainString();
    }

    private static JsonArray newProviderModels(JsonObject body) {
        var models = new JsonArray();
        if (!body.has("models") || body.get("models").isJsonNull()) return models;
        if (!body.get("models").isJsonArray()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Field 'models' must be an array of models");
        }
        var ids = new HashSet<String>();
        for (var el : body.getAsJsonArray("models")) {
            var id = el.isJsonObject() ? JsonArgs.optString(el.getAsJsonObject(), KEY_ID, "").trim() : "";
            if (id.isEmpty()) {
                ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Every model in 'models' needs an 'id'");
            }
            if (!ids.add(id)) {
                ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Model '%s' appears twice in 'models'".formatted(id));
            }
            models.add(buildModelObject(el.getAsJsonObject(), id));
        }
        return models;
    }

    /**
     * POST /api/providers/{name}/discover-models
     * Fetches the model catalog from the provider's /models endpoint.
     * Returns normalized model info including auto-detected capabilities.
     */
    @SuppressWarnings("java:S2259")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = DiscoverModelsResponse.class)))
    @Operation(summary = "Discover a provider's available models from its live API")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): dials the provider with its key; "
            + "SsrfGuard bounds the dial")
    public static void discoverModels(String name) {
        RequestPrincipal.requireOperatorOrMain(DIAL_PROVIDER);
        var baseUrl = ConfigService.get(PROVIDER_CONFIG_PREFIX + name + BASE_URL_SUFFIX);
        var apiKey = ConfigService.get(PROVIDER_CONFIG_PREFIX + name + API_KEY_SUFFIX);

        if (baseUrl == null || baseUrl.isBlank()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Provider '%s' has no base URL configured".formatted(name));
            throw ApiResponses.unreachable();
        }
        if (apiKey == null || apiKey.isBlank()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Provider '%s' has no API key configured".formatted(name));
            throw ApiResponses.unreachable();
        }

        var result = ModelDiscoveryService.discover(name, baseUrl, apiKey);
        switch (result) {
            case DiscoveryResult.Ok(var models) ->
                    renderJSON(gson.toJson(new DiscoverModelsResponse(models, models.size())));
            case DiscoveryResult.Error(var statusCode, var message) ->
                    ApiResponses.errorWithTemplate(statusCode, ApiResponses.UPSTREAM_ERROR, message,
                            discoveryRemedy(name, statusCode, message));
        }
    }

    /**
     * GET /api/providers/{name}/reachable — a live liveness check of a provider's
     * OpenAI-compatible {@code /models} endpoint (a short GET with a 7s timeout).
     * Used by Settings → Video Interpretation to offer the vLLM option only when a
     * self-hosted vLLM is actually running and reachable, not merely configured.
     * Always 200 with {@code reachable=false} + a reason when down/unconfigured, so
     * the UI can render a "not reachable" hint rather than treating it as an error.
     */
    @SuppressWarnings("java:S2259") // null guard halts via Play's renderJSON() throwing — baseUrl is non-null at the probe call (same as discoverModels)
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ReachableResponse.class)))
    @Operation(summary = "Check whether a provider's endpoint is reachable right now")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): dials the provider")
    public static void reachable(String name) {
        RequestPrincipal.requireOperatorOrMain(DIAL_PROVIDER);
        var baseUrl = ConfigService.get(PROVIDER_CONFIG_PREFIX + name + BASE_URL_SUFFIX);
        if (baseUrl == null || baseUrl.isBlank()) {
            renderJSON(gson.toJson(new ReachableResponse(name, false, 0, "not configured")));
            throw ApiResponses.unreachable();
        }
        var r = LocalProviderProbeSupport.probeModels(Strings.trimTrailingSlash(baseUrl), name);
        renderJSON(gson.toJson(new ReachableResponse(name, r.available(), r.modelCount(), r.reason())));
    }

    /**
     * GET /api/providers/{name}/video-models — the provider's live catalog filtered to the models that
     * can drive its video-interpretation wire mode ({@link VideoInterpretationRouter#wireModeFor}),
     * projected to {@code id} + display name. Backs the Settings → Video Interpretation model picker.
     *
     * <p>A {@code NATIVE_VIDEO} provider (OpenRouter) needs true video input, so it filters
     * {@code supportsVideo}. A {@code MULTI_IMAGE} provider (vLLM, Ollama) interprets sampled frames as
     * images, so it filters {@code supportsVision} (which subsumes any {@code supportsVideo} model, since
     * a video-capable model is also vision-capable). An unrecognized provider keeps the legacy
     * {@code supportsVideo} filter. Lists models available from the provider rather than the operator's
     * manually-configured set (a dedicated model needn't be pre-added — the client calls it by id).
     * Unlike {@link #discoverModels} the API key is optional, so a self-hosted vLLM or Ollama with no
     * auth works.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ProviderModelsResponse.class)))
    @Operation(summary = "List a provider's video-capable models from its live API")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): the same discovery as discover-models")
    public static void videoModels(String name) {
        RequestPrincipal.requireOperatorOrMain(DIAL_PROVIDER);
        var baseUrl = ConfigService.get(PROVIDER_CONFIG_PREFIX + name + BASE_URL_SUFFIX);
        if (baseUrl == null || baseUrl.isBlank()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Provider '%s' has no base URL configured".formatted(name));
            throw ApiResponses.unreachable();
        }
        var apiKey = ConfigService.get(PROVIDER_CONFIG_PREFIX + name + API_KEY_SUFFIX);
        // Page-load read (Settings video-model dropdown) — cached; the explicit
        // POST /discover-models refresh still hits the provider live.
        var result = ModelDiscoveryService.discoverCached(name, baseUrl, apiKey == null ? "" : apiKey);
        // MULTI_IMAGE providers (vLLM, Ollama) interpret sampled frames, so any vision-capable model
        // qualifies; a NATIVE_VIDEO provider (OpenRouter) needs true video input; an unrecognized
        // provider keeps the legacy supportsVideo filter. A video-capable model is also vision-capable,
        // so the MULTI_IMAGE filter naturally subsumes any supportsVideo model.
        var multiImage = VideoInterpretationRouter.wireModeFor(name)
                .filter(mode -> mode == VideoInterpretationClient.WireMode.MULTI_IMAGE)
                .isPresent();
        switch (result) {
            case DiscoveryResult.Ok(var models) -> {
                var refs = new ArrayList<ModelRef>();
                for (var m : models) {
                    var id = String.valueOf(m.getOrDefault("id", ""));
                    if (id.isBlank()) continue;
                    var qualifies = multiImage
                            ? Boolean.TRUE.equals(m.get(SUPPORTS_VISION)) || Boolean.TRUE.equals(m.get("supportsVideo"))
                            : Boolean.TRUE.equals(m.get("supportsVideo"));
                    if (!qualifies) continue;
                    var displayName = String.valueOf(m.getOrDefault("name", ""));
                    refs.add(new ModelRef(id, displayName.isBlank() ? deriveName(id) : displayName));
                }
                renderJSON(gson.toJson(new ProviderModelsResponse(name, refs, refs.size())));
            }
            case DiscoveryResult.Error(var statusCode, var message) ->
                    ApiResponses.errorWithTemplate(statusCode, ApiResponses.UPSTREAM_ERROR, message,
                            discoveryRemedy(name, statusCode, message));
        }
    }


    /**
     * The remedy for a failed discovery probe, so a test-connection failure names the provider
     * and where to fix it rather than reporting "Provider returned HTTP 401" (JCLAW-1131 AC4).
     * The upstream status is the only classifier available here — discovery reads /models, so
     * there is no response body to parse the way the chat path does. A 400 never reached the
     * provider: discovery refused the base URL itself, and no retry changes that.
     */
    private static ErrorTemplate discoveryRemedy(String provider, int statusCode, String message) {
        if (statusCode == 400) return LlmErrorTemplates.baseUrlRefused(provider);
        var remedy = switch (upstreamStatusIn(message)) {
            case 401, 403 -> LlmErrorTemplates.Remedy.INVALID_KEY;
            case 429 -> LlmErrorTemplates.Remedy.RATE_LIMITED;
            default -> LlmErrorTemplates.Remedy.UNCLASSIFIED;
        };
        return LlmErrorTemplates.forFailure(
                new LlmErrorTemplates.Failure(remedy, provider, null, null, null));
    }

    /** The upstream status the strategy embedded in its message, or 0 when it named none. */
    private static int upstreamStatusIn(String message) {
        var m = UPSTREAM_STATUS.matcher(message);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    private static final Pattern UPSTREAM_STATUS = Pattern.compile("HTTP (\\d{3})");

    /**
     * GET /api/providers/{name}/models — the provider's operator-configured
     * model list, projected to {@code id} + human-readable {@code name}.
     *
     * <p>Distinct from {@link #discoverModels}: that endpoint fetches the
     * provider's <em>live catalog</em> from its API, whereas this returns the
     * subset the operator has saved under {@code provider.{name}.models}. It is
     * the read complement to {@link #addModel}.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ProviderModelsResponse.class)))
    @Operation(summary = "List a provider's configured models (id + display name)")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): the list is a config row")
    public static void models(String name) {
        RequestPrincipal.requireOperatorOrMain(READ_PROVIDERS);
        requireConfiguredProvider(name);
        var arr = ProviderModelLists.read(name);
        var refs = new ArrayList<ModelRef>();
        for (var el : arr) {
            if (!el.isJsonObject()) continue;
            var obj = el.getAsJsonObject();
            var id = JsonArgs.optString(obj, "id", "");
            if (id.isBlank()) continue;
            var displayName = JsonArgs.optString(obj, "name", "");
            refs.add(new ModelRef(id, displayName.isBlank() ? deriveName(id) : displayName));
        }
        renderJSON(gson.toJson(new ProviderModelsResponse(name, refs, refs.size())));
    }

    /**
     * POST /api/providers/{name}/models — append a model to the provider's
     * configured list by its {@code id}. Only {@code id} is required; {@code name}
     * defaults to the id's last path segment, and the other fields of
     * {@link ModelInfoRequest} are written as the Settings "add model" form writes
     * them ({@link #applyModelFields}). Rejects a duplicate id with 409, and a list
     * the config write rules refuse with 400 and their reason.
     */
    @SuppressWarnings("java:S2259")
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = ModelInfoRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = AddModelResponse.class)))
    @Operation(summary = "Add a model to a provider by id; a price sent is kept by the price refresh unless "
            + "priceSource is \"discovered\"; alwaysThinks or thinkingLevels need supportsThinking true")
    @AgentAccess(value = OPEN,
            reason = "extends a provider's model list, which every model picker shows: the operator and main only "
                    + "(RequestPrincipal.requireOperatorOrMain); the baseUrl it dials stays behind SsrfGuard")
    public static void addModel(String name) {
        RequestPrincipal.requireOperatorOrMain("add a model to a provider");
        requireConfiguredProvider(name);

        var body = JsonBodyReader.readJsonBody();
        if (body == null || !body.has("id") || body.get("id").isJsonNull()
                || body.get("id").getAsString().isBlank()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "Field 'id' is required");
            throw ApiResponses.unreachable();
        }
        var id = body.get("id").getAsString().trim();

        var entry = buildModelObject(body, id);
        var written = ProviderModelLists.update(name, models -> {
            // Again under the lock: a delete of the provider may have run since, and a model row alone is a card.
            requireConfiguredProvider(name);
            for (var el : models) {
                if (el.isJsonObject() && id.equals(JsonArgs.optString(el.getAsJsonObject(), KEY_ID, ""))) {
                    ApiResponses.error(409, ApiResponses.CONFLICT,
                            "Model '%s' already exists for provider '%s'".formatted(id, name));
                }
            }
            models.add(entry);
            return entry;
        });
        requireStored(written);

        ModelChoiceLog.modelAdded(name, id);
        renderJSON(gson.toJson(new AddModelResponse(name,
                new ModelRef(id, entry.get(KEY_NAME).getAsString()), written.models().size())));
    }

    /**
     * PUT /api/providers/{name}/models/{modelId} — change one model of the provider's
     * list. Only the fields the body names change, each written as {@link #addModel}
     * writes it, and every other key of the stored entry stays, fields the Settings
     * form does not know included. The id never changes: agents, tasks and settings
     * name a model by it.
     */
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = ModelInfoRequest.class)))
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = UpdateModelResponse.class)))
    @Operation(summary = "Change one of a provider's models by its id, written into the path as it is, slashes "
            + "included; only the fields sent change, a price sent as null is removed, a price sent is kept by the "
            + "price refresh unless priceSource is \"discovered\", and alwaysThinks or thinkingLevels need "
            + "supportsThinking true")
    @AgentAccess(value = OPEN,
            reason = "changes a model every model picker shows: the operator and main only "
                    + "(RequestPrincipal.requireOperatorOrMain); the list it writes passes the config write rules")
    public static void updateModel(String name, String modelId) {
        RequestPrincipal.requireOperatorOrMain("change a provider's model");
        requireConfiguredProvider(name);

        var body = JsonBodyReader.readJsonBody();
        if (body == null) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "The body must be a JSON object of the fields to change");
            throw ApiResponses.unreachable();
        }
        var bodyId = body.get(KEY_ID);
        if (bodyId != null && bodyId.isJsonPrimitive() && !modelId.equals(bodyId.getAsString().trim())) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST,
                    "A model's id cannot change: delete '%s' and add '%s' instead".formatted(modelId, bodyId.getAsString().trim()));
        }

        var written = ProviderModelLists.update(name, models -> {
            var index = requireListed(name, models, modelId);
            var entry = models.get(index).getAsJsonObject().deepCopy();
            applyModelFields(entry, body);
            models.set(index, entry);
            return entry;
        });
        requireStored(written);

        renderJSON(gson.toJson(new UpdateModelResponse(name, written.value(), written.models().size())));
    }

    /**
     * DELETE /api/providers/{name}/models/{modelId} — remove one model from the
     * provider's list. Refused with 409 while an agent, a live task or a setting
     * still names it ({@link ProviderModelReferences}); a chat whose saved model
     * choice names it goes back to its agent's model instead (operator decision on
     * JF-720), and the reply lists those chats.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = DeleteModelResponse.class)))
    @Operation(summary = "Remove one of a provider's models by its id, written into the path as it is, slashes "
            + "included; a 409 lists the agents, live tasks and settings still on it, and chats that picked it go back "
            + "to their agent's model")
    @AgentAccess(value = OPEN,
            reason = "removes a model every model picker shows: the operator and main only "
                    + "(RequestPrincipal.requireOperatorOrMain), refused while an agent, a live task or a setting names it")
    public static void deleteModel(String name, String modelId) {
        RequestPrincipal.requireOperatorOrMain("remove a provider's model");
        requireConfiguredProvider(name);

        var written = ProviderModelLists.update(name, models -> {
            var index = requireListed(name, models, modelId);
            var references = ProviderModelReferences.find(name, modelId);
            if (!references.isEmpty()) {
                ApiResponses.error(409, ApiResponses.MODEL_IN_USE, ("Model '%s' of provider '%s' is still in use: point "
                        + "each reference at another model, then delete it").formatted(modelId, name),
                        KEY_REFERENCES, references);
            }
            return models.remove(index);
        });
        requireStored(written);
        // After the write, so a write the config rules refuse leaves every chat's choice as it was.
        var clearedChats = ConversationService.clearModelOverridesNaming(name, modelId);

        renderJSON(gson.toJson(new DeleteModelResponse(name, modelId, written.models().size(), clearedChats)));
    }

    /**
     * The body of {@link #addModel} and {@link #updateModel}, documented for the OpenAPI schema. Add takes the id
     * from the body and fills what it leaves out; update takes the id from the path and changes only the fields sent.
     * A price that is null or negative is left unset, which update applies by removing it; {@code supportsTools} is
     * stored only as {@code false}, since unset reads as supported. {@code alwaysThinks} or a non-empty
     * {@code thinkingLevels} on a model that would not support thinking is refused with 400.
     *
     * <p>{@code priceSource} says whose prices the body carries: {@code "operator"}, the default, records each price
     * it sets as entered by the operator, which no price refresh replaces; {@code "discovered"}, sent for prices read
     * from the provider's model list, leaves them for the refresh to keep current (JF-1267). Any other value is
     * refused with 400.
     */
    @SuppressWarnings("unused")
    public record ModelInfoRequest(String id,
                                   String name,
                                   int contextWindow,
                                   int maxTokens,
                                   boolean supportsThinking,
                                   boolean alwaysThinks,
                                   List<String> thinkingLevels,
                                   boolean supportsVision,
                                   boolean supportsAudio,
                                   boolean supportsVideo,
                                   @Nullable Boolean supportsTools,
                                   @Nullable Double promptPrice,
                                   @Nullable Double completionPrice,
                                   @Nullable Double cachedReadPrice,
                                   @Nullable Double cacheWritePrice,
                                   @Nullable String priceSource) {}

    /** The stored entry after the change, every key it holds included. */
    public record UpdateModelResponse(String provider, JsonObject model, int count) {}

    /** {@code clearedChats}: the conversations whose saved model choice named the model, now on their agent's. */
    public record DeleteModelResponse(String provider, String removed, int count, List<Long> clearedChats) {}

    /** The index of {@code modelId} in {@code models}, or a 404 naming both. */
    private static int requireListed(String provider, JsonArray models, String modelId) {
        for (var i = 0; i < models.size(); i++) {
            var el = models.get(i);
            if (el.isJsonObject() && modelId.equals(JsonArgs.optString(el.getAsJsonObject(), KEY_ID, ""))) return i;
        }
        ApiResponses.error(404, ApiResponses.NOT_FOUND, "Provider '%s' lists no model '%s'".formatted(provider, modelId));
        throw ApiResponses.unreachable();
    }

    private static void requireStored(ProviderModelLists.Written<?> written) {
        var rejection = written.rejection();
        // A 400, as PUT /api/router/models/{taskClass} answers, so main tells a request to correct from a write it
        // may not make.
        if (rejection != null) ApiResponses.error(400, ApiResponses.INVALID_REQUEST, rejection);
    }

    /**
     * GET /api/providers/{name}/embedding-models — the provider's advertised catalog with
     * no capability filtering, for the memory embedding picker (JCLAW-932 follow-up).
     *
     * <p>Deliberately not {@code discover-models}: that path drops embedding, TTS and STT
     * models (JCLAW-183) so a chat agent cannot be bound to one, which removes exactly
     * the models this picker exists to choose from. Against a live ollama serving ten
     * models it returned nine, omitting the embedding model.
     *
     * <p>Always 200, with an empty list when the provider is unreachable — the caller
     * falls back to the stored catalog, and a picker aid should not surface as an error.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ProviderModelsResponse.class)))
    @Operation(summary = "List a provider's models unfiltered, for the embedding picker")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): the same discovery as discover-models")
    public static void embeddingModels(String name) {
        RequestPrincipal.requireOperatorOrMain(DIAL_PROVIDER);
        requireConfiguredProvider(name);
        var baseUrl = ConfigService.get(PROVIDER_CONFIG_PREFIX + name + BASE_URL_SUFFIX);
        // requireConfiguredProvider above 404s on a blank base URL, so this cannot be null.
        if (baseUrl == null) throw ApiResponses.unreachable();
        var apiKey = ConfigService.get(PROVIDER_CONFIG_PREFIX + name + API_KEY_SUFFIX);
        var refs = ModelDiscoveryService.listAllModelIds(Strings.trimTrailingSlash(baseUrl), apiKey).stream()
                .map(id -> new ModelRef(id, deriveName(id)))
                .toList();
        renderJSON(gson.toJson(new ProviderModelsResponse(name, refs, refs.size())));
    }

    /**
     * POST /api/providers/{name}/embedding-probe — ask the provider to embed a throwaway
     * string with {@code model}, and report whether it worked and at what dimension.
     *
     * <p>JCLAW-931: this is the only authoritative answer available. {@code ModelInfo}
     * carries no embedding flag and no dimension, and no OpenAI-compatible
     * {@code /v1/models}, LM Studio's included, marks which models serve embeddings — so calling the endpoint is
     * what distinguishes an embedding model from a chat model, and the returned vector's
     * length is what the dimension actually is rather than what someone typed.
     *
     * <p>Read-only with respect to memory: it calls the provider directly, so nothing is
     * written to the store, the Lucene index, or the store's embedding cache.
     */
    @ApiResponse(responseCode = "200")
    @Operation(summary = "Check whether a model serves embeddings, and at what dimension")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): asks the provider for an embedding; "
            + "SsrfGuard bounds the dial")
    public static void embeddingProbe(String name) {
        RequestPrincipal.requireOperatorOrMain(DIAL_PROVIDER);
        requireConfiguredProvider(name);
        var body = JsonBodyReader.readJsonBody();
        var model = body == null ? "" : JsonArgs.optString(body, "model", "");
        if (model.isBlank()) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "model is required");
        }
        // JCLAW-939: the probe is what accepts a model for vector memory, so a remote
        // provider has to fail here too — otherwise the panel reports a usable model that
        // the save would then reject. After existence and argument checks, so an unknown
        // provider still reads as 404 rather than as a policy refusal.
        if (!ProviderLocality.isLocal(name)) {
            ApiResponses.error(403, ApiResponses.FORBIDDEN,
                    "Provider '%s' is not local. Memory embeddings must use a provider on this "
                            .formatted(name) + "machine so memory text never leaves it.");
        }
        var provider = ProviderRegistry.get(name);
        if (provider == null) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND,
                    "Provider '%s' is not available".formatted(name));
            throw ApiResponses.unreachable();
        }
        try {
            var result = provider.embeddingsDetailed(model, EMBEDDING_PROBE_INPUT, null);
            var vector = result.vector();
            if (vector == null || vector.length == 0) {
                renderJSON(gson.toJson(new EmbeddingProbeResponse(name, model, false, 0,
                        "Provider returned no embedding for this model")));
            }
            if (substituted(model, result.servedModel())) {
                renderJSON(gson.toJson(new EmbeddingProbeResponse(name, model, false, 0,
                        "Provider served '%s' instead of '%s' — it ignores the requested model on this endpoint, so this selection would not be honored"
                                .formatted(result.servedModel(), model))));
            }
            // JCLAW-935: an oversized vector is discarded by LuceneIndexer.upsert with only
            // a warning, taking the document's keyword text with it, so a model accepted
            // here would silently remove memories from every recall path.
            if (!MemoryVectorSettings.dimensionsSupported(vector.length, JpaMemoryStore.isPostgresDialect())) {
                int max = MemoryVectorSettings.maxDimensions(JpaMemoryStore.isPostgresDialect());
                renderJSON(gson.toJson(new EmbeddingProbeResponse(name, model, false, vector.length,
                        "This model returns %d dimensions, above the %d the search index supports — memories embedded with it could not be indexed"
                                .formatted(vector.length, max))));
            }
            renderJSON(gson.toJson(new EmbeddingProbeResponse(name, model, true, vector.length, null)));
        } catch (Result r) {
            throw r;   // renderJSON above signals success by throwing — never swallow it
        } catch (Exception e) {
            // The provider's own message is the useful one: a chat-only model reports as
            // such rather than as a generic failure, and a quota or auth problem is named.
            renderJSON(gson.toJson(new EmbeddingProbeResponse(name, model, false, 0, e.getMessage())));
        }
    }

    /** Short and content-free: the probe pays for one embedding call on a metered provider. */
    private static final String EMBEDDING_PROBE_INPUT = "probe";

    /**
     * Whether the provider answered with a different model than the one requested.
     *
     * <p>Verified against LM Studio 2026-08-03: {@code /v1/embeddings} ignores the
     * requested model entirely and serves whichever embedding model is loaded, echoing
     * that name back — a chat model id and an invented one both return 200 with a valid
     * 768-dim vector. Without this check the probe would greenlight any string.
     *
     * <p>Lenient on shape, strict on identity: a provider that merely normalizes an id
     * (dropping a vendor prefix, say) still counts as a match, because one name contains
     * the other. A blank echo means the provider did not say, which cannot be treated as
     * a mismatch. Comparison is case-insensitive.
     */
    private static boolean substituted(String requested, String served) {
        if (served == null || served.isBlank()) return false;
        var a = requested.trim().toLowerCase(Locale.ROOT);
        var b = served.trim().toLowerCase(Locale.ROOT);
        return !a.contains(b) && !b.contains(a);
    }

    /**
     * Providers that exist for a harness, not for the operator to choose (JCLAW-936).
     *
     * <p>{@code loadtest-mock} is already declared a reserved name by
     * {@link LoadTestRunner#LOADTEST_PROVIDER} and its config keys are hidden from
     * {@code /api/config}, but this projection was never given the same treatment — so
     * it surfaced in every picker fed by {@code /api/providers}, including the Settings
     * provider list and the memory embedding picker.
     *
     * <p>Filtered by name rather than by {@code provider.<name>.enabled}: the harness
     * flips that flag to true for the duration of a run, so an enabled-based rule would
     * make the entry appear precisely while a load test is in flight. It is never an
     * operator choice in either state.
     *
     * <p>{@code ProviderRegistry} deliberately still sees it — the harness resolves the
     * provider through the registry, so hiding it there would break the load test rather
     * than tidy the UI.
     */
    private static boolean isInternalProvider(String name) {
        return LoadTestRunner.LOADTEST_PROVIDER.equalsIgnoreCase(name);
    }

    /** 404s unless {@code name} is a configured provider (has a base URL). */
    private static void requireConfiguredProvider(String name) {
        var baseUrl = ConfigService.get(PROVIDER_CONFIG_PREFIX + name + BASE_URL_SUFFIX);
        if (baseUrl == null || baseUrl.isBlank()) {
            ApiResponses.error(404, ApiResponses.NOT_FOUND, "Provider '%s' is not configured".formatted(name));
        }
    }

    private static final String KEY_ID = "id";
    private static final String KEY_NAME = "name";
    private static final String KEY_SUPPORTS_THINKING = "supportsThinking";
    private static final String KEY_ALWAYS_THINKS = "alwaysThinks";
    private static final String KEY_SUPPORTS_TOOLS = "supportsTools";
    private static final List<String> INT_FIELDS = List.of("contextWindow", "maxTokens");
    private static final List<String> FLAG_FIELDS =
            List.of(KEY_SUPPORTS_THINKING, KEY_ALWAYS_THINKS, SUPPORTS_VISION, "supportsAudio", "supportsVideo");
    private static final List<String> PRICE_FIELDS =
            List.of("promptPrice", "completionPrice", "cachedReadPrice", "cacheWritePrice");
    private static final String KEY_PRICE_SOURCE = "priceSource";
    private static final String PRICE_SOURCE_OPERATOR = "operator";
    private static final String PRICE_SOURCE_DISCOVERED = "discovered";

    /** A new entry: every field the Settings form always writes, at its default, then the body's fields. */
    private static JsonObject buildModelObject(JsonObject body, String id) {
        var m = new JsonObject();
        m.addProperty(KEY_ID, id);
        m.addProperty(KEY_NAME, deriveName(id));
        for (var field : INT_FIELDS) m.addProperty(field, 0);
        for (var field : FLAG_FIELDS) {
            if (!KEY_ALWAYS_THINKS.equals(field)) m.addProperty(field, false);
        }
        applyModelFields(m, body);
        return m;
    }

    /**
     * Write each model field {@code body} names onto {@code entry}, leaving every other key of the entry as it is. A
     * price left unset (null, negative or not a number) is removed rather than stored, so it never reaches the
     * cost-computation fallbacks.
     */
    private static void applyModelFields(JsonObject entry, JsonObject body) {
        if (body.has(KEY_NAME)) {
            var given = body.get(KEY_NAME).isJsonPrimitive() ? body.get(KEY_NAME).getAsString().trim() : "";
            entry.addProperty(KEY_NAME, given.isEmpty() ? deriveName(JsonArgs.optString(entry, KEY_ID, "")) : given);
        }
        for (var field : INT_FIELDS) {
            if (body.has(field)) entry.addProperty(field, JsonArgs.optInt(body, field, 0));
        }
        for (var field : FLAG_FIELDS) {
            if (body.has(field)) entry.addProperty(field, Boolean.TRUE.equals(JsonBodyReader.optBooleanOr400(body, field)));
        }
        if (body.has(KEY_THINKING_LEVELS)) {
            entry.remove(KEY_THINKING_LEVELS);
            addThinkingLevelsIfSet(entry, body);
        }
        if (body.has(KEY_SUPPORTS_TOOLS)) applySupportsTools(entry, body);
        var byOperator = pricesByOperator(body);
        for (var field : PRICE_FIELDS) {
            if (body.has(field)) {
                entry.remove(field);
                addPriceIfSet(entry, body, field);
                ProviderModelLists.markOperatorPrice(entry, field, byOperator && entry.has(field));
            }
        }
        // alwaysThinks implies supportsThinking, and a ladder means nothing without it. A request setting either on a
        // model that does not think is refused, so a caller is not answered 200 for a change it never got.
        if (!ProviderModelLists.flag(entry, KEY_SUPPORTS_THINKING)) {
            if (Boolean.TRUE.equals(JsonBodyReader.optBooleanOr400(body, KEY_ALWAYS_THINKS)) || namesALevel(body)) {
                ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "'alwaysThinks' and 'thinkingLevels' need a model "
                        + "that supports thinking: send \"supportsThinking\": true with them");
            }
            entry.remove(KEY_ALWAYS_THINKS);
            entry.remove(KEY_THINKING_LEVELS);
        } else if (!ProviderModelLists.flag(entry, KEY_ALWAYS_THINKS)) {
            entry.remove(KEY_ALWAYS_THINKS);
        }
    }

    private static void applySupportsTools(JsonObject entry, JsonObject body) {
        // Unset reads as supported (LlmTypes.ModelInfo#supportsTools), so the form stores the flag only to say no.
        if (Boolean.FALSE.equals(JsonBodyReader.optBooleanOr400(body, KEY_SUPPORTS_TOOLS))) {
            entry.addProperty(KEY_SUPPORTS_TOOLS, false);
        } else {
            entry.remove(KEY_SUPPORTS_TOOLS);
        }
    }

    /** Wire key for a model's advertised reasoning-effort ladder. */
    private static final String KEY_THINKING_LEVELS = "thinkingLevels";

    /**
     * Carry an explicit reasoning-effort ladder onto the saved model.
     *
     * <p>Ladders are not uniform: GLM-5.3 accepts low/high/max with no medium rung,
     * and out-of-enum values are answered HTTP 200 while silently falling back to
     * max — so an unlisted level is billed, not rejected.
     *
     * <p>Omitted when empty so the shared default, {@link llm.LlmTypes#DEFAULT_THINKING_LEVELS},
     * keeps applying.
     */
    private static void addThinkingLevelsIfSet(JsonObject out, JsonObject body) {
        if (!body.has(KEY_THINKING_LEVELS) || !body.get(KEY_THINKING_LEVELS).isJsonArray()) return;
        var levels = new JsonArray();
        for (var el : body.getAsJsonArray(KEY_THINKING_LEVELS)) {
            if (el == null || !el.isJsonPrimitive()) continue;
            var level = el.getAsString().trim();
            if (!level.isEmpty()) levels.add(level);
        }
        if (!levels.isEmpty()) out.add(KEY_THINKING_LEVELS, levels);
    }

    private static boolean namesALevel(JsonObject body) {
        var probe = new JsonObject();
        addThinkingLevelsIfSet(probe, body);
        return probe.has(KEY_THINKING_LEVELS);
    }

    /** Whether the prices {@code body} sets are the operator's: see {@link ModelInfoRequest}'s {@code priceSource}. */
    private static boolean pricesByOperator(JsonObject body) {
        var source = body.get(KEY_PRICE_SOURCE);
        if (source == null || source.isJsonNull()) return true;
        var value = source.isJsonPrimitive() ? source.getAsString() : "";
        if (PRICE_SOURCE_DISCOVERED.equals(value)) return false;
        if (!PRICE_SOURCE_OPERATOR.equals(value)) {
            ApiResponses.error(400, ApiResponses.INVALID_REQUEST, "'priceSource' must be \"%s\" or \"%s\""
                    .formatted(PRICE_SOURCE_OPERATOR, PRICE_SOURCE_DISCOVERED));
        }
        return true;
    }

    private static void addPriceIfSet(JsonObject out, JsonObject body, String key) {
        double v = optPrice(body, key);
        if (v >= 0) out.addProperty(key, v);
    }

    private static String deriveName(String id) {
        return id.contains("/") ? id.substring(id.lastIndexOf('/') + 1) : id;
    }

    private static double optPrice(JsonObject body, String key) {
        try {
            return body.has(key) && !body.get(key).isJsonNull() ? body.get(key).getAsDouble() : -1;
        } catch (NumberFormatException _) {
            return -1;
        }
    }

    /**
     * POST /api/providers/refresh-prices — manual trigger for the price
     * refresh. Calls {@link PricingRefreshService#refresh()}
     * synchronously so the operator gets immediate feedback rather than
     * waiting for the nightly job. Honors the same
     * {@code pricing.refresh.enabled} toggle as the scheduled job — when
     * the toggle is off the response indicates skipped status so the
     * Settings UI can surface "enable the toggle first" rather than
     * silently appearing to do nothing.
     */
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = RefreshPricesResponse.class)))
    @Operation(summary = "Refresh model prices now from each provider's model list and LiteLLM's, and Ollama Cloud's "
            + "published prices from ollama.com/pricing (synchronous); a price the operator entered is kept, and a model "
            + "its provider has not listed for three nights running is removed unless something still uses it")
    @AgentAccess(value = OPEN, reason = "the operator and main only (JF-292): reads each provider's model list with its "
            + "key, the LiteLLM price table and ollama.com/pricing from fixed URLs, and rewrites every provider's model "
            + "prices and the stored Ollama Cloud prices")
    public static void refreshPrices() {
        RequestPrincipal.requireOperatorOrMain("refresh the model prices");
        var result = PricingRefreshService.refresh();
        renderJSON(gson.toJson(new RefreshPricesResponse(
                result.skipped(),
                result.providersScanned(),
                result.modelsUpdated(),
                result.warnings(),
                result.removed(),
                result.ollamaModels(),
                result.ollamaWarnings())));
    }
}
