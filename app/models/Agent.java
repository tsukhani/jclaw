package models;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import org.hibernate.annotations.Cache;
import org.hibernate.annotations.CacheConcurrencyStrategy;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import play.db.jpa.JPA;

import java.util.List;

@Entity
@Table(name = "agent")
// JCLAW-205: Hibernate L2 cache via Caffeine. Agent is the most-looked-up
// entity in the chat path (Agent.findById / findByName, ~30 call sites);
// READ_WRITE strategy keeps strict consistency on save/delete via the
// SessionFactory's transactional cache invalidation. Hand-rolled service-
// layer caching of findById is now redundant — JCLAW-204 was downsized
// accordingly.
@Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
public class Agent extends TimestampedModel {

    public static final String MAIN_AGENT_NAME = "main";

    /** JCLAW-883: reserved-by-convention agent that eval sweeps run against. See {@link #isEvalTest()}. */
    public static final String EVALTEST_AGENT_NAME = "__evaltest__";

    @Column(nullable = false, unique = true)
    public String name;

    @Column(name = "model_provider", nullable = false)
    public String modelProvider;

    @Column(name = "model_id", nullable = false)
    public String modelId;

    /**
     * Operator-supplied short description of the agent's purpose, shown in the
     * edit form next to the name. Optional; capped at 255 chars so the column
     * stays within a varchar for any RDBMS and the UI never has to wrap a huge
     * blob. Null and blank are equivalent — the service layer collapses both
     * to null on save.
     */
    @Column
    public String description;

    @Column(nullable = false)
    public boolean enabled = true;

    /**
     * Whose switch-off a false {@link #enabled} is: true when JClaw's, for want of a configured model, which
     * {@link services.AgentService#syncEnabledStates} undoes once there is one; false when the operator's, which it
     * leaves alone. Null on a row older than this column, until
     * {@link services.AgentService#settleSwitchedOffAgents} sorts it at start.
     */
    @Column(name = "off_for_want_of_model")
    public Boolean offForWantOfModel;

    /**
     * JCLAW-465: per-agent content-compression enable. Nullable so rows created
     * before this column carry no explicit choice — those resolve via
     * {@link #compressionEffective()} to the role default (main agent on, custom
     * agents off). New agents get an explicit value at creation; the agent edit
     * form writes the operator's override.
     */
    @Column(name = "compression_enabled")
    public Boolean compressionEnabled;

    /**
     * JCLAW-463: per-agent, per-content-type compression sub-toggles, each gated
     * by the master {@link #compressionEnabled}. Nullable and resolving to ON
     * under an enabled master (operators opt a type OUT, not in) — see
     * {@link #compressionJsonEffective()} / {@link #compressionCodeEffective()}.
     */
    @Column(name = "compression_json")
    public Boolean compressionJson;

    @Column(name = "compression_code")
    public Boolean compressionCode;

    @Column(name = "compression_text")
    public Boolean compressionText;

    /**
     * JCLAW-464: per-agent text-compression aggressiveness (0–1) — the minimum
     * shrink the statistical text compressor must achieve to keep its rewrite.
     * Nullable, resolving to {@code TextCompressor.DEFAULT_TARGET_RATIO} (0.3) in
     * the pipeline. Held as a raw Double so the model carries no
     * services.compression dependency.
     */
    @Column(name = "compression_target_ratio")
    public Double compressionTargetRatio;

    /**
     * Reasoning-effort level for this agent, or {@code null} when reasoning is
     * disabled (or the model doesn't support it). Must be one of the values
     * advertised by the selected model's {@code thinkingLevels}; the API layer
     * is responsible for validating against the active provider/model pair —
     * this column just persists the operator's choice verbatim.
     */
    @Column(name = "thinking_mode")
    public String thinkingMode;

    /**
     * Optional parent agent (JCLAW-264). Set when this Agent was spawned as a
     * subagent of another Agent; null for top-level (operator-owned) agents,
     * which is the default for every row created before JCLAW-264. Subagent
     * spawning logic lives in JCLAW-265 — this column only carries the
     * hierarchy.
     */
    @ManyToOne
    @JoinColumn(name = "parent_agent_id")
    @OnDelete(action = OnDeleteAction.CASCADE)
    public Agent parentAgent;

    /**
     * JCLAW-500: whether this agent may spawn subagents under the external ACP
     * harness ({@code runtime=acp}). The acp runtime launches an
     * operator-configured external process that runs OUTSIDE JClaw's per-agent
     * tool gating and workspace confinement, so it is a privileged capability:
     * the main agent always has it ({@link #isMain()} short-circuits the gate),
     * every other agent is denied unless an operator explicitly grants it.
     * {@code @ColumnDefault} keeps the ALTER safe on a populated table — existing
     * rows default to false. See {@code tools.SubagentAcpRunner#acpRuntimeError}.
     */
    @Column(name = "acp_allowed", nullable = false)
    @ColumnDefault("false")
    public boolean acpAllowed;

    /**
     * JCLAW-534: per-agent memory auto-capture enable. On by default for every
     * agent; an operator turns it off in the agent's Memory section to stop
     * capturing memories for that agent from then on. NOT NULL with a DDL default
     * keeps the ALTER safe on a populated table (same pattern as {@link #acpAllowed}).
     */
    @Column(name = "memory_autocapture_enabled", nullable = false)
    @ColumnDefault("true")
    public boolean memoryAutocaptureEnabled = true;

    /**
     * JF-1157: off, this agent's model is sent its pictures as if it had no vision, whatever its provider lists
     * ({@code agents.MediaSwitches}).
     */
    @Column(name = "vision_enabled", nullable = false)
    @ColumnDefault("true")
    public boolean visionEnabled = true;

    /**
     * JF-1157: off, a picture this agent's model does not view reaches it as a note, never as a caption, and is never
     * sent to the caption model.
     */
    @Column(name = "captions_enabled", nullable = false)
    @ColumnDefault("true")
    public boolean captionsEnabled = true;

    /**
     * JF-1159: off, this agent's model is sent its voice notes and audio files as if it had no audio, whatever its
     * provider lists.
     */
    @Column(name = "audio_enabled", nullable = false)
    @ColumnDefault("true")
    public boolean audioEnabled = true;

    /**
     * JF-1159: off, a voice note or audio file this agent's model does not hear reaches it as a note, never as a
     * transcript, and its conversations' audio is never sent to the transcription engine.
     */
    @Column(name = "transcription_enabled", nullable = false)
    @ColumnDefault("true")
    public boolean transcriptionEnabled = true;

    /** JF-1160: off, this agent's model is sent its videos as if it had no video, whatever its provider lists. */
    @Column(name = "video_enabled", nullable = false)
    @ColumnDefault("true")
    public boolean videoEnabled = true;

    /**
     * JF-1160: off, a video this agent's model does not take as such reaches it as a note, and neither the video nor
     * its frames go to the video model or the caption model for it.
     */
    @Column(name = "video_interpretation_enabled", nullable = false)
    @ColumnDefault("true")
    public boolean videoInterpretationEnabled = true;

    /**
     * JF-136: whether this agent's persona files were approved as they stood when approvals arrived. An agent
     * created since starts with its templates approved; one from before is seeded the first time JClaw reads them.
     */
    @Column(name = "persona_files_seeded", nullable = false)
    @ColumnDefault("false")
    public boolean personaFilesSeeded;

    /**
     * JCLAW-534: per-agent override for the model that runs memory extraction.
     * Null means "inherit the agent's default model" ({@link #modelProvider} /
     * {@link #modelId}); an operator sets these only to point extraction at a
     * different (e.g. cheaper) provider/model. Resolved via
     * {@link #autocaptureProviderEffective()} / {@link #autocaptureModelEffective()}.
     */
    @Column(name = "memory_autocapture_provider")
    public String memoryAutocaptureProvider;

    @Column(name = "memory_autocapture_model")
    public String memoryAutocaptureModel;

    /**
     * JF-239: the provider and model that write this agent's compaction summaries, ahead of the router's summarize
     * class and the turn's own model. Null, the default, means the summary is written as before (JF-160). Set together
     * or not at all; read through {@link #compactionModelOverridden()}.
     */
    @Column(name = "compaction_provider")
    public String compactionProvider;

    @Column(name = "compaction_model")
    public String compactionModel;

    /**
     * JCLAW-1190: the provider and model a turn moves to when this agent's primary is refused
     * by its circuit breaker. Both null — the default — means no fallback: the turn fails fast.
     * Set together; the model is the operator's choice on that provider, never the primary's id.
     */
    @Column(name = "fallback_provider")
    public String fallbackProvider;

    @Column(name = "fallback_model_id")
    public String fallbackModelId;

    /**
     * A service agent works for whoever is speaking rather than for one person: its workspace holds
     * no USER.md or BOOTSTRAP.md, and nothing adds them. Change it through
     * {@code AgentService.setServiceAgent}, which moves the files with it.
     */
    @Column(name = "service_agent", nullable = false)
    @ColumnDefault("false")
    public boolean serviceAgent;

    // Hibernate PersistentBag isn't Serializable, but JClaw never serializes
    // JPA entities off-heap (no session replication, no caching). The
    // Serializable on GenericModel is incidental — fields are JPA-tracked.
    @SuppressWarnings("java:S1948")
    @OneToMany(mappedBy = "agent", cascade = CascadeType.ALL, orphanRemoval = true)
    public List<AgentBinding> bindings;

    /**
     * Null-safe agent name for audit logs and channel routing: the agent's
     * {@code name}, or {@code null} when {@code agent} itself is null.
     * Centralizes the {@code agent != null ? agent.name : null} idiom (JCLAW-811).
     */
    public static String nameOf(Agent agent) {
        return agent != null ? agent.name : null;
    }

    public static Agent findByName(String name) {
        return Agent.find("name", name).first();
    }

    /** The names, in letter case as stored, that are {@code name} in any letter case: more than one on an older install. */
    public static List<String> namesInAnyCase(String name) {
        return JPA.em().createQuery("select a.name from Agent a where lower(a.name) = lower(:name) order by a.id", String.class)
                .setParameter("name", name).getResultList();
    }

    public boolean isMain() {
        return MAIN_AGENT_NAME.equalsIgnoreCase(name);
    }

    /**
     * JCLAW-883: the agent eval sweeps run against. Its tool surface is opt-in
     * for EVERY tool (see {@code ToolRegistry.computeDisabledTools}), so an
     * operator calibrates it to exactly what a suite needs and a sweep cannot
     * reach a tool nobody granted — enforced at execution by
     * {@code ToolRegistry.execute}, not merely omitted from the schema, because a
     * model that guesses a real tool name would otherwise run it.
     *
     * <p>Unlike the loadtest agents this is deliberately NOT in
     * {@code AgentNames.isReserved}: reserved rows are hidden from
     * every user-facing API, and calibrating this one in the agent editor is the
     * entire point. It is a conventional name with a safe default, not a hidden
     * internal row.
     */
    public boolean isEvalTest() {
        return EVALTEST_AGENT_NAME.equalsIgnoreCase(name);
    }

    /**
     * Whether this agent is a spawned subagent (has a parent). Subagents process
     * delegated work rather than the operator's direct input, so callers like
     * memory auto-capture (JCLAW-539) skip them — capturing there would flood
     * memory with facts not tied to the operator's own turns.
     */
    public boolean isSubagent() {
        return parentAgent != null;
    }

    /**
     * Effective compression-enabled state (JCLAW-465): the explicit per-agent
     * value when set, otherwise the role default — the main agent on, custom
     * agents off. The compression pipeline gates per agent through this.
     */
    public boolean compressionEffective() {
        return compressionEnabled != null ? compressionEnabled : isMain();
    }

    /**
     * Whether JSON compression is effective for this agent (JCLAW-463): the
     * master must be on AND the per-type sub-toggle not explicitly off (null
     * resolves to on under the master). Mirrored for each content type.
     */
    public boolean compressionJsonEffective() {
        return compressionEffective() && (compressionJson == null || compressionJson);
    }

    public boolean compressionCodeEffective() {
        return compressionEffective() && (compressionCode == null || compressionCode);
    }

    public boolean compressionTextEffective() {
        return compressionEffective() && (compressionText == null || compressionText);
    }

    /** JF-239: true when both halves of the compaction-model override are set. */
    public boolean compactionModelOverridden() {
        return compactionProvider != null && !compactionProvider.isBlank()
                && compactionModel != null && !compactionModel.isBlank();
    }

    /**
     * JCLAW-534: provider that runs memory extraction for this agent — the
     * explicit override when set, otherwise the agent's default provider.
     */
    public String autocaptureProviderEffective() {
        return memoryAutocaptureProvider != null && !memoryAutocaptureProvider.isBlank()
                ? memoryAutocaptureProvider : modelProvider;
    }

    /**
     * JCLAW-534: model that runs memory extraction for this agent — the explicit
     * override when set, otherwise the agent's default model.
     */
    public String autocaptureModelEffective() {
        return memoryAutocaptureModel != null && !memoryAutocaptureModel.isBlank()
                ? memoryAutocaptureModel : modelId;
    }
}
