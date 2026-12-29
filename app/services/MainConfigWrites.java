package services;

import agents.ContextWindowManager;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import llm.ProviderRegistry;
import llm.ProviderType;
import org.jspecify.annotations.Nullable;
import services.caption.CaptionRouter;
import tools.ChromeFinder;
import tools.DiarizeAudioTool;
import tools.HarnessModel;
import tools.HarnessModelBinding;
import tools.SubagentSpawnTool;
import utils.JsonArgs;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * The config keys the main agent may write, through {@code PATCH /api/config}, and the checks such a write passes
 * (JF-1002). Every other key stays on the operator-only {@code POST /api/config}: add none here that holds a credential,
 * a channel's setup or a security control.
 */
public final class MainConfigWrites {

    private MainConfigWrites() {}

    /**
     * A setting that picks a model by a provider key and a model key.
     *
     * @param needs the ability flag its model must carry on the provider's list, or null when any model will do
     */
    private record ModelSetting(String providerKey, String modelKey, @Nullable String needs) {}

    private static final ModelSetting CODING =
            new ModelSetting(SubagentSpawnTool.ACP_MODEL_PROVIDER_KEY, SubagentSpawnTool.ACP_MODEL_ID_KEY, null);
    private static final ModelSetting CAPTION = new ModelSetting("caption.provider", "caption.model", "supportsVision");
    private static final ModelSetting DIARIZATION =
            new ModelSetting(DiarizeAudioTool.PROVIDER_KEY, DiarizeAudioTool.MODEL_KEY, "supportsAudio");

    // Spelled out rather than read from ProviderModelReferences.settingPairs(), so a pair added there, for what blocks a
    // model's delete, never opens a write to main.
    private static final List<ModelSetting> MODEL_SETTINGS = List.of(
            new ModelSetting(ChromeFinder.PROVIDER_KEY, ChromeFinder.MODEL_KEY, null),
            new ModelSetting(SubagentSpawnTool.CFG_SUBAGENT_PROVIDER, SubagentSpawnTool.CFG_SUBAGENT_MODEL, null),
            CODING,
            CAPTION,
            new ModelSetting("skillsPromotion.provider", "skillsPromotion.model", null),
            DIARIZATION);

    private static final List<String> MODEL_KEYS = MODEL_SETTINGS.stream()
            .flatMap(s -> Stream.of(s.providerKey(), s.modelKey())).toList();

    /** The one caption provider with a model of its own for a blank {@code caption.model}. */
    private static final String CAPTION_PROVIDER_WITH_DEFAULT = "openrouter";

    /** Stands for the model where only the harness or the provider is in question. */
    private static final String ANY_MODEL = "any";

    // Held until the write commits, so two at once cannot leave one's provider beside the other's model.
    private static final ReentrantLock WRITING = new ReentrantLock();

    /** What {@link #write} did. */
    public sealed interface Outcome {}

    /**
     * Every change is stored.
     *
     * @param set     each key given a value, with it
     * @param cleared the keys whose row was deleted
     * @param notSet  the keys to clear that had no row, as a mistyped one has none
     */
    public record Written(Map<String, String> set, List<String> cleared, List<String> notSet) implements Outcome {}

    /** Nothing is stored: main may not write {@code keys}. */
    public record NotOpen(List<String> keys) implements Outcome {}

    /** Nothing is stored: {@code reason} says which value to correct. */
    public record Refused(String reason) implements Outcome {}

    /** The keys this writes, a {@code *} standing for the rest of a key. */
    public static List<String> openKeys() {
        return Stream.concat(MODEL_KEYS.stream(), Stream.of(ContextWindowManager.SAFETY_MULTIPLIER_PREFIX + "*")).toList();
    }

    private static boolean isOpen(String key) {
        return MODEL_KEYS.contains(key) || (isMultiplier(key) && !key.equals(ContextWindowManager.SAFETY_MULTIPLIER_PREFIX));
    }

    private static boolean isMultiplier(String key) {
        return key.startsWith(ContextWindowManager.SAFETY_MULTIPLIER_PREFIX);
    }

    /**
     * Write every key of {@code changes}, or none: a string or number is the key's new value, and null or a blank
     * string clears it. The rows are committed by the time this returns.
     */
    public static Outcome write(JsonObject changes) {
        var closed = changes.keySet().stream().filter(key -> !isOpen(key)).toList();
        if (!closed.isEmpty()) return new NotOpen(closed);
        var values = new LinkedHashMap<String, String>();
        for (var change : changes.entrySet()) {
            var value = valueOf(change.getValue());
            if (value == null) return new Refused(change.getKey() + " must be a string or a number, or null to clear it.");
            values.put(change.getKey(), value);
        }
        WRITING.lock();
        try {
            return Tx.inOwnTransaction(() -> writeChecked(values));
        } finally {
            WRITING.unlock();
        }
    }

    /** The value {@code json} asks for, "" for one that clears the key, or null when it is no value a key takes. */
    private static @Nullable String valueOf(JsonElement json) {
        if (json.isJsonNull()) return "";
        return json.isJsonPrimitive() && !json.getAsJsonPrimitive().isBoolean() ? json.getAsString().strip() : null;
    }

    private static Outcome writeChecked(Map<String, String> values) {
        var rejection = rejectionFor(values);
        if (rejection != null) return new Refused(rejection);
        var set = new LinkedHashMap<String, String>();
        var cleared = new ArrayList<String>();
        var notSet = new ArrayList<String>();
        for (var change : values.entrySet()) {
            var key = change.getKey();
            var value = change.getValue();
            if (!value.isEmpty()) {
                var refused = ConfigService.setWithSideEffects(key, value);
                // Asked a moment ago and allowed, so only a throw, which rolls the earlier keys back, keeps all or none.
                if (refused != null) throw new IllegalStateException(refused);
                set.put(key, value);
            } else if (ConfigService.entry(key) == null) {
                notSet.add(key);
            } else {
                ConfigService.deleteWithSideEffects(key);
                cleared.add(key);
            }
        }
        return new Written(set, cleared, notSet);
    }

    private static @Nullable String rejectionFor(Map<String, String> values) {
        for (var setting : MODEL_SETTINGS) {
            if (!values.containsKey(setting.providerKey()) && !values.containsKey(setting.modelKey())) continue;
            var rejection = settingRejection(setting, after(values, setting.providerKey()), after(values, setting.modelKey()));
            if (rejection != null) return rejection;
        }
        for (var change : values.entrySet()) {
            if (change.getValue().isEmpty()) continue;
            var rejection = isMultiplier(change.getKey()) ? multiplierTargetRejection(change.getKey()) : null;
            if (rejection == null) rejection = ConfigService.rejectionFor(change.getKey(), change.getValue());
            if (rejection != null) return rejection;
        }
        return null;
    }

    /** What {@code key} holds once {@code values} is written, "" for nothing. */
    private static String after(Map<String, String> values, String key) {
        var value = values.containsKey(key) ? values.get(key) : ConfigService.get(key);
        return value == null ? "" : value.strip();
    }

    private static @Nullable String settingRejection(ModelSetting setting, String provider, String model) {
        if (provider.isEmpty() && model.isEmpty()) return null;
        if (setting == DIARIZATION && provider.equals(DiarizeAudioTool.PROVIDER_LOCAL)) return localDiarizerRejection(model);
        var rejection = setting == CODING ? harnessRejection(provider, model) : unusableProvider(setting, provider);
        if (rejection != null || (setting == CODING && provider.isEmpty())) return rejection;
        var hasDefaultModel = setting == CAPTION && provider.equals(CAPTION_PROVIDER_WITH_DEFAULT);
        if (provider.isEmpty() || (model.isEmpty() && !hasDefaultModel)) {
            return setting.providerKey() + " and " + setting.modelKey()
                    + " go together: send a value for both, or null for both to clear the setting.";
        }
        rejection = providerRejection(provider);
        return rejection != null || model.isEmpty() ? rejection : modelRejection(provider, model, setting);
    }

    private static @Nullable String localDiarizerRejection(String model) {
        return model.isEmpty() ? null : "The " + DiarizeAudioTool.PROVIDER_LOCAL + " diarizer takes no model: send "
                + DIARIZATION.modelKey() + " as null with it.";
    }

    /** Why {@code setting} cannot run on {@code provider}, whatever the model, or null when it can or none is named. */
    private static @Nullable String unusableProvider(ModelSetting setting, String provider) {
        if (setting == CAPTION && !provider.isEmpty() && !CaptionRouter.dispatches(provider)) {
            return setting.providerKey() + " takes openrouter or ollama-local: no other provider captions images.";
        }
        if (setting == DIARIZATION && ProviderType.declared(provider) == ProviderType.ANTHROPIC_COMPATIBLE) {
            return setting.providerKey() + " takes no provider of type " + ProviderType.ANTHROPIC_COMPATIBLE.value() + ", as '"
                    + provider + "' is: the recording is sent as an OpenAI-compatible chat request.";
        }
        return null;
    }

    /**
     * Why the configured coding harness cannot take {@code provider} and {@code model}. A spawn refuses what this does,
     * so a pair saved past it would stop every coding run that names no model of its own.
     */
    private static @Nullable String harnessRejection(String provider, String model) {
        var harness = HarnessModelBinding.configuredHarness();
        var acpAvailable = AcpCapabilityCatalog.stdioAcpLaunchCommand(harness) != null;
        var both = CODING.providerKey() + " and " + CODING.modelKey();
        var noModel = HarnessModelBinding.rejection(harness, new HarnessModel(null, null, null, ANY_MODEL), acpAvailable);
        if (noModel != null) return noModel + " Here, only null for both " + both + " is accepted, which clears the setting.";
        if (provider.isEmpty()) {
            // A spawn takes the model alone here too, but then no provider's list could show a mistyped one.
            return HarnessModelBinding.takesProvider(harness) ? "With the " + harness + " harness, send " + both
                    + " together, since a model is checked against its provider's list, or null for both to clear the setting."
                    : HarnessModelBinding.rejection(harness, new HarnessModel(null, null, null, model), acpAvailable);
        }
        var noProvider = HarnessModelBinding.rejection(harness,
                new HarnessModel(provider, null, null, ANY_MODEL), acpAvailable);
        if (noProvider != null) return noProvider + " Here, send " + CODING.providerKey() + " as null with the model.";
        return HarnessModelBinding.rejection(harness, new HarnessModel(provider, null, null, model), acpAvailable);
    }

    // A multiplier for a model its provider does not list applies to nothing, which is how the stale ones came about.
    private static @Nullable String multiplierTargetRejection(String key) {
        if (key.equals(ContextWindowManager.SAFETY_MULTIPLIER_KEY)) return null;
        var target = key.substring(ContextWindowManager.SAFETY_MULTIPLIER_PREFIX.length()).split("\\.", 2);
        var rejection = providerRejection(target[0]);
        return rejection != null || target.length == 1 ? rejection : modelRejection(target[0], target[1], null);
    }

    private static @Nullable String providerRejection(String provider) {
        return ProviderRegistry.get(provider) != null ? null
                : "Provider '" + provider + "' is not configured. GET /api/providers lists the ones that are.";
    }

    // The stored list, not the registry's copy, which can be a minute old.
    private static @Nullable String modelRejection(String provider, String model, @Nullable ModelSetting setting) {
        var listed = ProviderModelLists.read(provider).asList().stream()
                .filter(JsonElement::isJsonObject).map(JsonElement::getAsJsonObject)
                .filter(entry -> model.equals(JsonArgs.optString(entry, "id")))
                .findFirst();
        if (listed.isEmpty()) {
            return "Provider '" + provider + "' lists no model '" + model + "'. GET /api/providers/" + provider
                    + "/models lists the ones it has.";
        }
        if (setting == null || setting.needs() == null
                || JsonArgs.optBool(listed.orElseThrow(), setting.needs())) return null;
        return setting.modelKey() + " needs a model marked " + setting.needs() + ", and '" + model + "' of provider '"
                + provider + "' is not. If it has that ability, mark it first with PUT /api/providers/" + provider
                + "/models/" + model + ".";
    }
}
