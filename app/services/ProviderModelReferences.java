package services;

import llm.ProviderRegistry;
import llm.routing.RouterPolicy;
import llm.routing.TaskClass;
import memory.MemoryReranker;
import memory.MemoryVectorSettings;
import models.Agent;
import models.Task;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import tools.ChromeFinder;
import tools.DiarizeAudioTool;
import tools.SubagentSpawnTool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What still names one of a provider's models, so taking it off the provider's list would leave that name pointing at
 * nothing (JF-720). An agent whose primary and fallback both leave the list is switched off
 * ({@link AgentService#syncEnabledStates}), so these are repointed first, never cleared. A chat's saved model choice
 * is not among them: removing the model clears those ({@link ConversationService#clearModelOverridesNaming}).
 */
public final class ProviderModelReferences {

    private ProviderModelReferences() {}

    /**
     * One thing still on the model. For an agent or a task, {@code field} is the field to repoint through its API; a
     * setting is named by its config key alone.
     */
    public record Reference(String kind, String id, @Nullable String name, @Nullable String field) {}

    // The provider/model setting pairs whose Settings picker draws from the provider's saved list. The memory
    // embedding and reranker pairs stay out: their pickers read the live catalog first, and refusing a delete over
    // them would push the caller to change the embedding model, which re-embeds every memory.
    // DependencyHealth also counts each pair set as a use of its provider, named by its SETTING_FEATURES.
    static final List<Map.Entry<String, String>> SETTINGS = List.of(
            Map.entry(SubagentSpawnTool.CFG_SUBAGENT_PROVIDER, SubagentSpawnTool.CFG_SUBAGENT_MODEL),
            Map.entry(SubagentSpawnTool.ACP_MODEL_PROVIDER_KEY, SubagentSpawnTool.ACP_MODEL_ID_KEY),
            Map.entry("caption.provider", "caption.model"),
            Map.entry(ChromeFinder.PROVIDER_KEY, ChromeFinder.MODEL_KEY),
            Map.entry("skillsPromotion.provider", "skillsPromotion.model"),
            Map.entry(DiarizeAudioTool.PROVIDER_KEY, DiarizeAudioTool.MODEL_KEY));

    /** The provider/model setting pairs, provider key first. */
    public static List<Map.Entry<String, String>> settingPairs() {
        return SETTINGS;
    }

    // A completed, canceled or failed task fires again only once someone revives it.
    static final Set<Task.Status> LIVE =
            Set.of(Task.Status.PENDING, Task.Status.ACTIVE, Task.Status.RUNNING, Task.Status.LOST);

    /** Every agent slot, live task and setting naming {@code provider}'s {@code modelId}, in that order. */
    public static List<Reference> find(String provider, String modelId) {
        return named(provider, modelId);
    }

    /**
     * Every agent slot, live task and setting naming {@code provider}, whichever its model, for a provider that is to
     * go (JF-1521). Beyond {@link #find}'s, that is the primary pin, and memory embeddings and reranking while on:
     * without their provider they stop.
     */
    public static List<Reference> findAny(String provider) {
        var out = named(provider, null);
        addProviderSetting(ProviderRegistry.PRIMARY_PROVIDER_KEY, provider, out);
        if (MemoryVectorSettings.enabled()) addProviderSetting(MemoryVectorSettings.KEY_PROVIDER, provider, out);
        if (ConfigService.getBoolean(MemoryReranker.KEY_ENABLED, false)) {
            addProviderSetting(MemoryReranker.KEY_PROVIDER, provider, out);
        }
        return out;
    }

    private static void addProviderSetting(String key, String provider, List<Reference> out) {
        if (names(ConfigService.get(key), null, provider, null)) out.add(setting(key));
    }

    /** {@code modelId} null takes any model of the provider, here and in {@link #names}. */
    private static List<Reference> named(String provider, @Nullable String modelId) {
        var out = new ArrayList<Reference>();
        addAgents(provider, modelId, out);
        addTasks(provider, modelId, out);
        addSettings(provider, modelId, out);
        return out;
    }

    private static void addAgents(String provider, @Nullable String modelId, List<Reference> out) {
        var agents = JPA.em().createQuery("SELECT a FROM Agent a WHERE "
                        + "a.modelProvider = :p OR a.fallbackProvider = :p OR a.compactionProvider = :p "
                        + "OR a.memoryAutocaptureProvider = :p ORDER BY a.id", Agent.class)
                .setParameter("p", provider).getResultList();
        for (var agent : agents) {
            var id = String.valueOf(agent.id);
            if (names(agent.modelProvider, agent.modelId, provider, modelId)) {
                out.add(new Reference("agent", id, agent.name, "modelId"));
            }
            if (names(agent.fallbackProvider, agent.fallbackModelId, provider, modelId)) {
                out.add(new Reference("agent", id, agent.name, "fallbackModelId"));
            }
            if (names(agent.compactionProvider, agent.compactionModel, provider, modelId)) {
                out.add(new Reference("agent", id, agent.name, "compactionModel"));
            }
            if (names(agent.memoryAutocaptureProvider, agent.memoryAutocaptureModel, provider, modelId)) {
                out.add(new Reference("agent", id, agent.name, "memoryAutocaptureModel"));
            }
        }
    }

    private static void addTasks(String provider, @Nullable String modelId, List<Reference> out) {
        var tasks = JPA.em().createQuery("SELECT t FROM Task t WHERE t.modelProvider = :p "
                        + "AND t.status IN :live ORDER BY t.id", Task.class)
                .setParameter("p", provider).setParameter("live", LIVE).getResultList();
        for (var task : tasks) {
            if (!names(task.modelProvider, task.modelId, provider, modelId)) continue;
            out.add(new Reference("task", String.valueOf(task.id), task.name, "modelId"));
        }
    }

    private static void addSettings(String provider, @Nullable String modelId, List<Reference> out) {
        for (var pair : SETTINGS) {
            if (names(ConfigService.get(pair.getKey()), ConfigService.get(pair.getValue()), provider, modelId)) {
                out.add(setting(pair.getValue()));
            }
        }
        var policy = RouterPolicy.load();
        var classifier = policy.classifier();
        if (classifier != null && names(classifier.provider(), classifier.model(), provider, modelId)) {
            out.add(setting(RouterPolicy.CLASSIFIER_MODEL));
        }
        for (var taskClass : TaskClass.values()) {
            if (policy.classes().getOrDefault(taskClass, List.of()).stream()
                    .anyMatch(candidate -> names(candidate.provider(), candidate.model(), provider, modelId))) {
                out.add(setting(RouterPolicy.modelsKey(taskClass)));
            }
        }
    }

    private static Reference setting(String key) {
        return new Reference("setting", key, null, null);
    }

    private static boolean names(@Nullable String slotProvider, @Nullable String slotModelId, String provider,
                                 @Nullable String modelId) {
        return provider.equals(slotProvider == null ? null : slotProvider.strip())
                && (modelId == null || modelId.equals(slotModelId == null ? null : slotModelId.strip()));
    }
}
