package services;

import llm.LlmTypes;
import llm.ProviderRegistry;
import llm.routing.ModelRouter;
import mcp.McpAllowlist;
import models.Agent;
import models.AgentToolConfig;
import models.PersonaFileVersion;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

public final class AgentService {

    private static final String LOG_CATEGORY = "agent";
    /** Prefix for the name-partitioned per-agent config keys ({@code agent.<name>.*}). */
    static final String AGENT_CONFIG_PREFIX = "agent.";

    private AgentService() {}

    /**
     * Does the agent's registered model (default, not conversation override)
     * declare {@code supportsVision}? Read by
     * {@link services.video.VideoUnderstandingDispatcher#strategyFor}, which
     * only tests call: a turn's dispatch reads the model its request goes to.
     * Returns {@code false} when the provider or model can't be resolved.
     *
     * @param agent the agent whose default model is being inspected
     * @return true when the agent's default model declares image-input support
     */
    public static boolean supportsVision(Agent agent) {
        if (agent == null) return false;
        return findModel(agent.modelProvider, agent.modelId)
                .map(LlmTypes.ModelInfo::supportsVision)
                .orElse(false);
    }

    /**
     * JCLAW-217: does the agent's default model accept native video input? Read by
     * {@link services.video.VideoUnderstandingDispatcher#strategyFor} alone, as
     * {@link #supportsVision} is. False when the model can't be resolved.
     */
    public static boolean supportsVideo(Agent agent) {
        if (agent == null) return false;
        return findModel(agent.modelProvider, agent.modelId)
                .map(LlmTypes.ModelInfo::supportsVideo)
                .orElse(false);
    }

    /**
     * Resolve a {@code provider:modelId} pair to its registered
     * {@link llm.LlmTypes.ModelInfo}. Empty when either id is null, the
     * provider isn't registered, or the model isn't in that provider's list.
     * Centralizes the {@code ProviderRegistry.get → models().stream().filter}
     * lookup shared by {@link #supportsVision}, {@link #normalizeThinkingMode},
     * and {@link #isProviderConfigured}.
     */
    private static Optional<LlmTypes.ModelInfo> findModel(String providerName, String modelId) {
        return ModelRouter.findModel(providerName, modelId);
    }

    /**
     * A top-level agent with its workspace written.
     *
     * @throws java.io.UncheckedIOException when the agent's workspace cannot be written, except main's, whose error is
     *         only logged; what the create wrote there is removed once its transaction rolls back
     */
    public static Agent create(String name, String modelProvider, String modelId) {
        return create(name, modelProvider, modelId, null, null, true);
    }

    /**
     * A top-level agent with its workspace written.
     *
     * @throws java.io.UncheckedIOException when the agent's workspace cannot be written, except main's, whose error is
     *         only logged; what the create wrote there is removed once its transaction rolls back
     */
    public static Agent create(String name, String modelProvider, String modelId, String thinkingMode) {
        return create(name, modelProvider, modelId, thinkingMode, null, true);
    }

    /**
     * A top-level agent with its workspace written.
     *
     * @throws java.io.UncheckedIOException when the agent's workspace cannot be written, except main's, whose error is
     *         only logged; what the create wrote there is removed once its transaction rolls back
     */
    public static Agent create(String name, String modelProvider, String modelId,
                                @Nullable String thinkingMode, @Nullable String description) {
        return create(name, modelProvider, modelId, thinkingMode, description, true);
    }

    /**
     * Six-argument variant with explicit control over workspace folder
     * materialization. {@link tools.SubagentChildBootstrap#bootstrapChild} passes
     * {@code createWorkspace=false} because subagents are delegates of their
     * parent agent — they inherit the parent's workspace via
     * {@link #workspacePath(String)}'s parent-chain walk and never need
     * their own on-disk SOUL / IDENTITY / USER / BOOTSTRAP / AGENT skeleton.
     * Operator-created agents (any caller from the admin UI or
     * {@link controllers.ApiAgentsController}) still get the full workspace
     * via the three other {@code create} overloads, which default
     * {@code createWorkspace=true}.
     *
     * @param name             agent name (unique within the deployment)
     * @param modelProvider    provider id the agent defaults to
     * @param modelId          model id the agent defaults to
     * @param thinkingMode     reasoning effort default; null clears the field
     * @param description      operator-supplied short description
     * @param createWorkspace  when true, materialize the workspace folder
     *                         (SOUL / IDENTITY / USER / BOOTSTRAP / AGENT
     *                         scaffolding); subagents pass false
     * @return the persisted Agent
     * @throws java.io.UncheckedIOException when {@code createWorkspace} is set and the agent's workspace cannot be
     *         written, except main's, whose error is only logged; what the create wrote there is removed once its
     *         transaction rolls back
     */
    public static Agent create(String name, String modelProvider, String modelId,
                                @Nullable String thinkingMode, @Nullable String description,
                                boolean createWorkspace) {
        return create(name, modelProvider, modelId, thinkingMode, description, createWorkspace, null);
    }

    /**
     * Seven-argument variant that stamps the parent link before the agent's MCP
     * grants are decided.
     *
     * <p>The link has to be set here rather than by the caller afterwards: a
     * subagent inherits its parent's grants and nothing more, and an agent that
     * becomes a subagent one statement after it was granted every tool on every
     * connected server has already spent a window over-granted — a window a
     * failure in between makes permanent.
     *
     * @param parentAgent spawning agent for a subagent, null for a top-level one
     * @throws java.io.UncheckedIOException when {@code createWorkspace} is set and the agent's workspace cannot be
     *         written, except main's, whose error is only logged; what the create wrote there is removed once its
     *         transaction rolls back
     */
    public static Agent create(String name, String modelProvider, String modelId,
                                @Nullable String thinkingMode, @Nullable String description,
                                boolean createWorkspace, @Nullable Agent parentAgent) {
        return create(name, modelProvider, modelId, thinkingMode, description, createWorkspace, parentAgent, false);
    }

    /**
     * Creates a top-level service agent: its workspace is seeded without USER.md and BOOTSTRAP.md.
     *
     * @throws java.io.UncheckedIOException when the agent's workspace cannot be written; what the create wrote there
     *         is removed once its transaction rolls back
     */
    public static Agent createServiceAgent(String name, String modelProvider, String modelId,
                                           @Nullable String thinkingMode, @Nullable String description) {
        return create(name, modelProvider, modelId, thinkingMode, description, true, null, true);
    }

    private static Agent create(String name, String modelProvider, String modelId,
                                @Nullable String thinkingMode, @Nullable String description,
                                boolean createWorkspace, @Nullable Agent parentAgent, boolean serviceAgent) {
        var agent = new Agent();
        agent.parentAgent = parentAgent;
        agent.serviceAgent = serviceAgent;
        agent.name = name;
        agent.modelProvider = modelProvider;
        agent.modelId = modelId;
        agent.description = normalizeDescription(description);
        // The main agent is a structural singleton and MUST always be enabled — its
        // presence is load-bearing for tier-3 routing fallback, LLM sanitization, and
        // the web chat default selection. Provider misconfiguration will surface as
        // a runtime error at call time, not as a silent disabled state.
        agent.enabled = agent.isMain() || isProviderConfigured(modelProvider, modelId);
        agent.offForWantOfModel = !agent.enabled;
        agent.thinkingMode = normalizeThinkingMode(thinkingMode, modelProvider, modelId);
        // JCLAW-465: content compression defaults on for the main agent, off for
        // custom agents.
        agent.compressionEnabled = agent.isMain();
        // Its templates are approved as the workspace writes them, so there is nothing older to seed (JF-136).
        agent.personaFilesSeeded = true;
        agent.save();

        if (createWorkspace) {
            // Boot creates main, where a disk error must not stop the boot, so main's is only logged.
            if (agent.isMain()) WorkspaceFiles.createWorkspace(name);
            else WorkspaceFiles.createWorkspaceForNewAgent(name);
        }

        // Disable browser tool for non-main agents (security)
        if (!agent.isMain()) {
            var browserConfig = new AgentToolConfig();
            browserConfig.agent = agent;
            browserConfig.toolName = "browser";
            browserConfig.enabled = false;
            browserConfig.save();

        }

        // JCLAW-32: backfill MCP allowlist grants for currently-connected
        // servers. JCLAW-31's broadcast happens on connect; without this,
        // an agent created post-connect would silently see zero MCP tools.
        // A subagent copies its parent's grants instead — it is a delegate, so
        // every-tool-on-every-server would let it reach servers the parent was
        // denied. Not caught: a failed grant fails the creation, as the database
        // error behind one dooms the caller's transaction anyway (JF-1094).
        if (agent.isSubagent()) {
            McpAllowlist.inheritFromParent(agent);
        } else {
            McpAllowlist.backfillForAgent(agent);
        }

        EventLogger.info(LOG_CATEGORY, name, null, "Agent '%s' created (provider: %s, model: %s)"
                .formatted(name, modelProvider, modelId));
        return agent;
    }

    public static Agent update(Agent agent, String name, String modelProvider, String modelId,
                                boolean enabled) {
        return update(agent, name, modelProvider, modelId, enabled, agent.thinkingMode,
                agent.description);
    }

    public static Agent update(Agent agent, String name, String modelProvider, String modelId,
                                boolean enabled, String thinkingMode) {
        return update(agent, name, modelProvider, modelId, enabled, thinkingMode,
                agent.description);
    }

    public static Agent update(Agent agent, String name, String modelProvider, String modelId,
                                boolean enabled, @Nullable String thinkingMode,
                                @Nullable String description) {
        // JCLAW-533: an agent's workspace directory and its agent.<name>.* config
        // keys are partitioned by the mutable name, so a rename must migrate them
        // (mirroring what delete() cleans up) or they orphan — and a reused name
        // would inherit the previous agent's files. Capture the old name and, for a
        // root agent, its workspace path BEFORE the rename. Subagents share their
        // root's workspace (resolveWorkspaceOwnerName walks to the root), so only
        // root agents own a directory to move.
        var oldName = agent.name;
        boolean nameChanged = !oldName.equals(name);
        boolean rootAgent = agent.parentAgent == null;
        Path workspaceSrc = (nameChanged && rootAgent) ? WorkspaceFiles.workspaceEntry(oldName) : null;

        agent.name = name;
        agent.modelProvider = modelProvider;
        agent.modelId = modelId;
        agent.description = normalizeDescription(description);
        // The main agent cannot be disabled — see the invariant note in create().
        // The caller's `enabled` argument is ignored for the main agent; a UI that
        // tries to toggle it off is either a bug or a pre-guard bypass, and the API
        // layer additionally rejects such requests with 409 in ApiAgentsController.
        // The agent form sends the stored value with every save, so an off that was JClaw's already is no choice of the
        // operator's: the agent comes back with the model it lacked (JF-1674).
        boolean wantedOn = enabled || (!agent.enabled && Boolean.TRUE.equals(agent.offForWantOfModel));
        agent.enabled = agent.isMain() || (wantedOn && isProviderConfigured(modelProvider, modelId));
        agent.offForWantOfModel = wantedOn && !agent.enabled;
        agent.thinkingMode = normalizeThinkingMode(thinkingMode, modelProvider, modelId);
        agent.save();

        if (nameChanged) {
            renameAgentConfigKeys(oldName, name);
            // Moved last: a failure throws, rolling back the rename + config re-key
            // (same request transaction) rather than leaving a stranded directory.
            if (rootAgent) {
                WorkspaceFiles.moveWorkspaceDirectory(workspaceSrc, WorkspaceFiles.workspaceEntry(name));
            }
        }
        return agent;
    }

    /**
     * Switches an agent between personal and service. Its workspace follows when the change commits: a
     * service agent's USER.md and BOOTSTRAP.md are deleted, a personal agent gains whichever it lacks.
     */
    public static void setServiceAgent(Agent agent, boolean serviceAgent) {
        if (agent.serviceAgent == serviceAgent) return;
        agent.serviceAgent = serviceAgent;
        agent.save();
        WorkspaceFiles.syncOwnerFiles(agent.name);
        EventLogger.info(LOG_CATEGORY, agent.name, null, "Agent '%s' is now a %s agent"
                .formatted(agent.name, serviceAgent ? "service" : "personal"));
    }

    /**
     * JCLAW-533: re-key the name-partitioned {@code agent.<name>.*} config rows
     * when an agent is renamed, so per-agent settings (shell allowlist, queue
     * mode, …) follow the agent instead of stranding under the old name.
     */
    private static void renameAgentConfigKeys(String oldName, String newName) {
        ConfigService.renamePrefix(AGENT_CONFIG_PREFIX + oldName + ".", AGENT_CONFIG_PREFIX + newName + ".");
    }

    /**
     * Normalize a user-supplied description: null or blank becomes null, anything
     * longer than 255 chars is truncated. The server mirrors the client-side
     * {@code maxlength="255"} so a direct API caller can't sneak past.
     */
    private static @Nullable String normalizeDescription(@Nullable String description) {
        if (description == null) return null;
        var trimmed = description.strip();
        if (trimmed.isEmpty()) return null;
        return trimmed.length() > 255 ? trimmed.substring(0, 255) : trimmed;
    }

    /**
     * Validate a requested thinking mode against the model's advertised levels.
     * Null/blank clears the setting. Unknown levels for a non-thinking model
     * collapse to null (silent drop — the model can't reason anyway). Unknown
     * levels for a thinking model also collapse to null rather than 500-ing,
     * which protects against stale frontend state after a model swap.
     */
    private static @Nullable String normalizeThinkingMode(@Nullable String requested, String modelProvider, String modelId) {
        if (requested == null || requested.isBlank()) return null;
        var model = findModel(modelProvider, modelId).orElse(null);
        if (model == null) return null;
        var levels = model.effectiveThinkingLevels();
        return levels.contains(requested) ? requested : null;
    }

    /** True when {@code providerName} is a registered provider whose model list contains {@code modelId}. */
    public static boolean isProviderConfigured(String providerName, String modelId) {
        return findModel(providerName, modelId).isPresent();
    }

    /**
     * Snapshot of every currently-configured {@code providerName:modelId} pair.
     * Bulk-check helper for endpoints that need to mark many agents at once
     * (e.g. {@code GET /api/agents}). Each call to
     * {@link #isProviderConfigured} on a single agent is O(M) in the
     * provider's model list; with N agents that is O(N*M) per request, and
     * the registry is a static cache so the cost is pure CPU. Building this
     * set once and doing O(1) hash lookups per agent collapses the overall
     * cost back to O(N+M).
     */
    public static Set<String> configuredModelKeys() {
        var keys = ProviderRegistry.listAll().stream()
                .flatMap(p -> p.config().models().stream().map(m -> p.config().name() + ":" + m.id()))
                .collect(Collectors.toCollection(HashSet::new));
        if (ModelRouter.isAvailable()) keys.add(ModelRouter.PROVIDER + ":" + ModelRouter.MODEL_ID);
        return keys;
    }

    /**
     * Syncs the enabled state of all agents based on current provider configuration.
     * An agent with neither its provider+model nor its fallback provider+model configured gets disabled, and
     * enabled again once one is; one the operator switched off stays off (JF-1674). The fallback counts because a turn whose provider is gone runs on it
     * ({@link llm.FallbackTurn}). The main agent is exempt — it is always enabled regardless of provider state.
     */
    public static void syncEnabledStates() {
        ProviderRegistry.refresh();
        List<Agent> agents = listAll();
        var configuredKeys = configuredModelKeys();

        var toEnable = new ArrayList<Long>();
        var toDisable = new ArrayList<Long>();

        for (var agent : agents) {
            if (agent.isMain()) {
                if (!agent.enabled) toEnable.add(agent.id);
                continue;
            }
            var hasModel = hasConfiguredModel(agent, configuredKeys);
            if (agent.enabled && !hasModel) {
                toDisable.add(agent.id);
            } else if (!agent.enabled && hasModel && Boolean.TRUE.equals(agent.offForWantOfModel)) {
                toEnable.add(agent.id);
            }
        }

        if (toEnable.isEmpty() && toDisable.isEmpty()) return;
        var em = JPA.em();
        if (!toEnable.isEmpty()) {
            em.createQuery("UPDATE Agent SET enabled = true, offForWantOfModel = false WHERE id IN :ids")
                    .setParameter("ids", toEnable).executeUpdate();
        }
        if (!toDisable.isEmpty()) {
            em.createQuery("UPDATE Agent SET enabled = false, offForWantOfModel = true WHERE id IN :ids")
                    .setParameter("ids", toDisable).executeUpdate();
        }
        // JPQL UPDATE bypasses Hibernate's entity cache — clear stale entries
        // so subsequent findByName/findById calls see the updated values.
        em.clear();
    }

    private static boolean hasConfiguredModel(Agent agent, Set<String> configuredKeys) {
        return configuredKeys.contains(agent.modelProvider + ":" + agent.modelId)
                || configuredKeys.contains(agent.fallbackProvider + ":" + agent.fallbackModelId);
    }

    /**
     * Sorts the agents that were off before {@link Agent#offForWantOfModel} existed: one whose model is configured was
     * switched off by the operator, since any provider save would have switched it on. It must run before anything
     * changes the provider configuration, which is what tells the two apart.
     */
    public static void settleSwitchedOffAgents() {
        List<Agent> unsorted = Agent.find("enabled = false AND offForWantOfModel IS NULL").fetch();
        if (unsorted.isEmpty()) return;
        ProviderRegistry.refresh();
        var configuredKeys = configuredModelKeys();
        for (var agent : unsorted) {
            agent.offForWantOfModel = !hasConfiguredModel(agent, configuredKeys);
            agent.save();
        }
    }

    /**
     * {@code rootId} plus every agent transitively beneath it in the subagent tree, walked breadth-first because
     * JPQL has no recursive query. Subagent trees are shallow, so this costs one query
     * per level — and a cycle cannot spin it, since an id already seen is never re-queued.
     */
    public static List<Long> subtreeIds(Long rootId) {
        var all = new LinkedHashSet<Long>();
        all.add(rootId);
        var frontier = List.of(rootId);
        while (!frontier.isEmpty()) {
            var children = JPA.em().createQuery("SELECT a.id FROM Agent a WHERE a.parentAgent.id IN :ids", Long.class)
                    .setParameter("ids", frontier)
                    .getResultList();
            frontier = children.stream().filter(all::add).toList();
        }
        return List.copyOf(all);
    }

    /**
     * Delete an agent and its entire sub-agent subtree. Thin delegate to
     * {@link AgentDeletionCascade#delete} (JCLAW-728) — retained here as the
     * stable entry point for the many external callers. The cascade collaborator
     * owns the cross-subsystem teardown (memory, string-keyed config, Lucene
     * docs, workspace dirs) plus the single cascading DB delete.
     *
     * @param agent the agent to delete (must have a persisted id)
     */
    public static void delete(Agent agent) {
        AgentDeletionCascade.delete(agent);
    }

    public static List<Agent> listAll() {
        return Agent.findAll();
    }

    /** Play's {@code Model.findById} returns null for a missing row, so this can too
     *  (JCLAW-1160). */
    public static @Nullable Agent findById(Long id) {
        return Agent.findById(id);
    }

    /** Play's {@code Model.findById} returns null for a missing row, so this can too
     *  (JCLAW-1160). */
    public static @Nullable Agent findByName(String name) {
        return Agent.findByName(name);
    }

    // --- Workspace management ---
    // The path-security + file-I/O implementation lives in WorkspaceFiles (JCLAW-728);
    // these are the stable agent-domain entry points the rest of the app calls.

    public static Path workspaceRoot() {
        return WorkspaceFiles.workspaceRoot();
    }

    public static Path workspacePath(String agentName) {
        return WorkspaceFiles.workspacePath(agentName);
    }

    public static @Nullable Path resolveContained(Path root, String relativePath) {
        return WorkspaceFiles.resolveContained(root, relativePath);
    }

    public static Path acquireContained(Path root, String relativePath) {
        return WorkspaceFiles.acquireContained(root, relativePath);
    }

    public static @Nullable Path resolveWorkspacePath(String agentName, String relativePath) {
        return WorkspaceFiles.resolveWorkspacePath(agentName, relativePath);
    }

    public static Path acquireWorkspacePath(String agentName, String relativePath) {
        return WorkspaceFiles.acquireWorkspacePath(agentName, relativePath);
    }

    public static void createWorkspace(String agentName) {
        WorkspaceFiles.createWorkspace(agentName);
    }

    public static void resetWorkspace(String agentName) {
        WorkspaceFiles.resetWorkspace(agentName);
    }

    public static @Nullable String readWorkspaceFile(String agentName, String filename) {
        return WorkspaceFiles.readWorkspaceFile(agentName, filename);
    }

    public static void writeWorkspaceFile(String agentName, String filename, String content) {
        WorkspaceFiles.writeWorkspaceFile(agentName, filename, content);
    }

    /** The operator's save: a persona file written here is approved as the operator's (JF-136). */
    public static void writeWorkspaceFileAsOperator(String agentName, String filename, String content) {
        WorkspaceFiles.writeWorkspaceFile(agentName, filename, content, PersonaFileVersion.Source.OPERATOR);
    }

    /** A file a tool writes for the agent, which approves nothing (see {@link WorkspaceFiles#writeAgentFile}). */
    public static void writeAgentFile(String agentName, String filename, String content) {
        WorkspaceFiles.writeAgentFile(agentName, filename, content);
    }

}
