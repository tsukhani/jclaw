package controllers;

import llm.ProviderType;
import llm.routing.RouterPolicy;
import llm.routing.TaskClass;
import models.Agent;
import models.Conversation;
import okhttp3.HttpUrl;
import org.jspecify.annotations.Nullable;
import services.ConfigService;
import services.EventLogger;
import services.ProviderModelReferences;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Logs' line for each change of which provider and model does a job, naming who made it (JF-1516). The main agent may
 * add a provider and pick it without asking, so this line is the operator's record of where a conversation or a
 * recording goes. A {@code Map} here holds each choice by its name, "" for none.
 */
final class ModelChoiceLog {

    private static final String CATEGORY = "model_choice";
    // EventLogger cuts a message at 500 characters, which a longer list would fill.
    private static final int MAX_LISTED = 6;

    private ModelChoiceLog() {}

    /** Of {@code baseUrl} only the host and port are logged: the rest can carry a credential. */
    static void providerAdded(String name, ProviderType type, String baseUrl, List<String> modelIds) {
        log("Provider '%s' added by %s: %s %s, %s".formatted(name, who(), type.value(), addressIn(HttpUrl.parse(baseUrl)),
                modelIds.isEmpty() ? "no models" : "models " + listed(modelIds)));
    }

    private static String addressIn(@Nullable HttpUrl url) {
        if (url == null) return "with no address";
        return "at " + url.host() + (url.port() == HttpUrl.defaultPort(url.scheme()) ? "" : ":" + url.port());
    }

    static void providerDeleted(String name, int clearedChats) {
        log("Provider '%s' deleted by %s%s".formatted(name, who(), clearedChats == 0 ? ""
                : "; chats that had picked it and are now on their agent's model: " + clearedChats));
    }

    static void modelAdded(String provider, String modelId) {
        log("Model '%s' added to provider '%s' by %s".formatted(modelId, provider, who()));
    }

    static Map<String, String> of(Agent agent) {
        var choices = new LinkedHashMap<String, String>();
        choices.put("model", named(agent.modelProvider, agent.modelId));
        choices.put("fallback model", named(agent.fallbackProvider, agent.fallbackModelId));
        choices.put("compaction model", named(agent.compactionProvider, agent.compactionModel));
        choices.put("memory model", named(agent.memoryAutocaptureProvider, agent.memoryAutocaptureModel));
        return choices;
    }

    /** {@code before} is {@link #of(Agent)} ahead of the change, or empty for an agent just created. */
    static void changed(Agent agent, Map<String, String> before) {
        changed("Agent '" + agent.name + "' ", before, of(agent));
    }

    static Map<String, String> of(Conversation conversation) {
        return Map.of("model", named(conversation.modelProviderOverride, conversation.modelIdOverride));
    }

    static void changed(Conversation conversation, Map<String, String> before) {
        changed("Conversation %d of agent '%s' ".formatted(conversation.id, conversation.agent.name), before, of(conversation));
    }

    /** The settings and router lists that {@code keys} belong to; a key that picks no model adds nothing. */
    static Map<String, String> ofSettings(Collection<String> keys) {
        var choices = new LinkedHashMap<String, String>();
        Stream.concat(ProviderModelReferences.settingPairs().stream(),
                Stream.of(Map.entry(RouterPolicy.CLASSIFIER_PROVIDER, RouterPolicy.CLASSIFIER_MODEL))).forEach(pair -> {
            if (!keys.contains(pair.getKey()) && !keys.contains(pair.getValue())) return;
            choices.put("'" + pair.getKey().substring(0, pair.getKey().lastIndexOf('.')) + "'",
                    named(ConfigService.get(pair.getKey()), ConfigService.get(pair.getValue())));
        });
        for (var taskClass : TaskClass.values()) {
            var key = RouterPolicy.modelsKey(taskClass);
            if (keys.contains(key)) {
                choices.put("'" + key + "'", listed(RouterPolicy.load().classes().getOrDefault(taskClass, List.of()).stream()
                        .map(c -> named(c.provider(), c.model())).toList()));
            }
        }
        return choices;
    }

    /** {@code before} is {@link #ofSettings} of the same keys ahead of the write. */
    static void settingsChanged(Collection<String> keys, Map<String, String> before) {
        changed("Setting ", before, ofSettings(keys));
    }

    static boolean isModelSetting(String key) {
        return !ofSettings(Set.of(key)).isEmpty();
    }

    private static void changed(String subject, Map<String, String> before, Map<String, String> after) {
        after.forEach((choice, now) -> {
            var was = before.getOrDefault(choice, "");
            if (now.equals(was)) return;
            var ofOneSet = now.isEmpty() ? "cleared" : "changed";
            var verb = was.isEmpty() ? "set" : ofOneSet;
            log(subject + choice + " " + verb + " by " + who() + (now.isEmpty() ? "" : " to " + now)
                    + (was.isEmpty() ? "" : " (was " + was + ")"));
        });
    }

    private static String named(@Nullable String provider, @Nullable String modelId) {
        return Stream.of(provider, modelId).filter(half -> half != null && !half.isBlank())
                .collect(Collectors.joining(" / "));
    }

    private static String listed(List<String> names) {
        var shown = String.join(", ", names.subList(0, Math.min(names.size(), MAX_LISTED)));
        return names.size() > MAX_LISTED ? shown + ", +" + (names.size() - MAX_LISTED) + " more" : shown;
    }

    private static String who() {
        if (!RequestPrincipal.isAgentOriginated()) return "the operator";
        var caller = RequestPrincipal.callingAgent();
        return caller == null ? "an unidentified agent" : "agent '" + caller.name + "'";
    }

    private static void log(String message) {
        var caller = RequestPrincipal.callingAgent();
        EventLogger.info(CATEGORY, caller == null ? null : caller.name, null, message);
    }
}
