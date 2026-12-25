package tools;

import agents.AgentRunner;
import agents.DangerousActionGate;
import agents.MediaSwitches;
import agents.ToolContext;
import agents.ToolRegistry;
import llm.ProviderRegistry;
import llm.routing.ModelRouter;
import mcp.McpGrants;
import models.Agent;
import models.AgentToolConfig;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.SessionCompactor;
import services.SubagentRegistry;
import services.Tx;
import tools.SubagentSpawnTool.ChildSetupStep;
import tools.SubagentSpawnTool.SubagentModel;

import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * JCLAW-677: materialize the child {@link Agent} + child {@link Conversation}
 * and reconcile the tool/MCP grants for a spawn, extracted from
 * {@link SubagentSpawnTool}. Also owns the inherit-mode parent-context summary
 * pre-step and the session model resolution.
 */
final class SubagentChildBootstrap {

    private SubagentChildBootstrap() {}

    /** Result of bootstrapping the child rows. {@code error} non-null means the
     *  caller should bail and surface the message verbatim. */
    record Bootstrap(@Nullable Long childAgentId, @Nullable Long childConvId, @Nullable String childAgentName, @Nullable String error) {
        static Bootstrap ok(Long agentId, Long convId, String agentName) {
            return new Bootstrap(agentId, convId, agentName, null);
        }
        static Bootstrap fail(String msg) { return new Bootstrap(null, null, null, msg); }
    }

    /** Result of {@link #buildInheritSummary}: either the populated summary
     *  text (or null when fresh / nothing to summarize) plus an optional
     *  failure reason that maps to a deferred SUBAGENT_ERROR event. */
    record InheritSummary(@Nullable String text, @Nullable String errorReason) {
        static final InheritSummary NONE = new InheritSummary(null, null);
    }

    /**
     * JCLAW-268: inherit-mode pre-step. Snapshot the parent's recent messages
     * inside a short Tx, then call the LLM synchronously to produce the
     * summary outside of any Tx so the round-trip doesn't hold a DB
     * connection. On failure we degrade to fresh and surface the reason as a
     * deferred SUBAGENT_ERROR. Fresh-mode requests return {@link
     * InheritSummary#NONE} unconditionally.
     */
    static InheritSummary buildInheritSummary(Agent parentAgent, @Nullable Long parentConvId,
                                              @Nullable String context) {
        if (!SubagentSpawnTool.CONTEXT_INHERIT.equals(context)) return InheritSummary.NONE;
        if (parentConvId == null) return InheritSummary.NONE;
        try {
            var text = buildParentContextSummary(parentAgent, parentConvId);
            return new InheritSummary(text, null);
        } catch (Exception e) {
            return new InheritSummary(null,
                    "Parent-context summarization failed: " + e.getMessage());
        }
    }

    /**
     * Step 1+2 wrapper. Materializes child Agent + Conversation in one short
     * Tx so both rows commit before the SubagentRun row is opened.
     */
    static Bootstrap bootstrapChildInTx(Agent parentAgent, @Nullable Conversation parentConv,
                                        SubagentSpawnArgs parsed, InheritSummary summary) {
        final boolean inheritRequested = SubagentSpawnTool.CONTEXT_INHERIT.equals(parsed.context());
        // A task fire has no conversation to summarize, but the tool union reads only the two agents.
        final boolean applyInheritGrants = inheritRequested && (summary.text() != null || parentConv == null);
        final boolean inlineMode = SubagentSpawnTool.MODE_INLINE.equals(parsed.mode());
        try {
            return Tx.run(() -> bootstrapChild(
                    parentAgent, parentConv, parsed.requestedAgentId(),
                    parsed.label(), parsed.modelProvider(), parsed.modelId(),
                    applyInheritGrants, summary.text(), inlineMode));
        } catch (ChildSetupRefused e) {
            return Bootstrap.fail(SubagentSpawnTool.setupRefusal(e.action, e.failure));
        } catch (RuntimeException e) {
            // The transaction itself failed: its commit, a doomed transaction's rollback, or its connection.
            return Bootstrap.fail(SubagentSpawnTool.setupRefusal("set the child up", e));
        }
    }

    /**
     * A write that sets the child up threw, a database failure or any other. Thrown out of {@link #bootstrapChildInTx}'s
     * transaction, which a failed write dooms, and turned into the spawn's refusal once {@code Tx.run} has rolled it back
     * (JF-1094).
     */
    private static final class ChildSetupRefused extends RuntimeException {
        final String action;
        final RuntimeException failure;

        ChildSetupRefused(String action, RuntimeException failure) {
            super(failure);
            this.action = action;
            this.failure = failure;
        }
    }

    private static Bootstrap bootstrapChild(Agent parentAgent, @Nullable Conversation parentConv,
                                            @Nullable Long requestedAgentId,
                                            @Nullable String label,
                                            @Nullable String modelProviderOverride,
                                            @Nullable String modelIdOverride,
                                            boolean applyInheritGrants,
                                            @Nullable String parentContextSummary,
                                            boolean inlineMode) {
        var resolved = resolveChildAgent(parentAgent, requestedAgentId, label);
        if (resolved.error() != null) return Bootstrap.fail(resolved.error());
        var childAgent = resolved.resolvedAgent();

        // JCLAW-495: a freshly-cloned subagent is a delegate of its parent and
        // must inherit the parent's MCP server grants. MCP grouped tools are
        // default-disabled for non-main agents (ToolRegistry#addMcpDefaultDisabled)
        // and a new subagent has no explicit grant rows, so without this it sees
        // zero MCP tools even when the parent has them enabled — independent of
        // the fresh/inherit context choice. Scoped to freshly-created children so
        // an agent_spawn callee keeps its own configuration.
        if (requestedAgentId == null) {
            // JCLAW-500: bound the fresh clone's tool surface above by the
            // parent's restrictions before any inherit-mode widening below.
            runStep(ChildSetupStep.TOOL_RESTRICTIONS, () -> copyParentToolRestrictions(parentAgent, childAgent));
            runStep(ChildSetupStep.SHELL, () -> grantParentShell(parentAgent, childAgent));
            runStep(ChildSetupStep.MCP_TOOLS, () -> grantParentMcpGrants(parentAgent, childAgent));
        }

        // JCLAW-268: inherit-mode tool union. Snapshot the parent's enabled
        // tool set and flip every tool the parent has enabled but the child
        // currently has disabled (the browser row AgentService.create seeds
        // on non-main agents) to enabled. The
        // child's already-enabled tools stay enabled; "union" means the child
        // gets the broader of the two surfaces. Skipped in fresh mode AND in
        // the inherit-mode summarization-failure degradation path so the
        // failure-degraded spawn is also tool-conservative.
        if (applyInheritGrants) {
            runStep(ChildSetupStep.ENABLED_TOOLS, () -> unionParentToolGrants(parentAgent, childAgent));
        }

        var childConv = callStep(ChildSetupStep.CONVERSATION, () -> resolveChildConversation(childAgent, parentConv,
                modelProviderOverride, modelIdOverride,
                applyInheritGrants ? parentContextSummary : null, inlineMode, requestedAgentId != null));
        SubagentSpawnTool.doomChildSetupIfAskedForTest();

        return Bootstrap.ok(childAgent.id, childConv.id, childAgent.name);
    }

    private static void runStep(ChildSetupStep step, Runnable write) {
        callStep(step, () -> {
            write.run();
            return step;
        });
    }

    /**
     * Runs one of the child's setup writes, refusing the child when it throws, whatever the exception. Each write flushes
     * at once, so a database failure is raised here, inside its step, rather than at commit.
     *
     * @throws ChildSetupRefused when the write throws
     */
    private static <T> T callStep(ChildSetupStep step, Supplier<T> write) {
        try {
            SubagentSpawnTool.failChildSetupStepIfAskedForTest(step);
            return write.get();
        } catch (RuntimeException e) {
            throw new ChildSetupRefused(step.action, e);
        }
    }

    /** {@code error} non-null short-circuits {@link #bootstrapChild}. */
    private record ResolvedChildAgent(@Nullable Agent agent, @Nullable String error) {
        static ResolvedChildAgent ok(Agent a) { return new ResolvedChildAgent(a, null); }
        static ResolvedChildAgent fail(String msg) { return new ResolvedChildAgent(null, msg); }

        /** Valid only once {@link #error()} has been checked null — {@code fail()} resolves no agent. */
        Agent resolvedAgent() {
            if (agent == null) throw new IllegalStateException("child agent unresolved: " + error);
            return agent;
        }
    }

    /**
     * Resolve the child {@link Agent}: either look up an existing row by
     * {@code requestedAgentId} or clone the parent into a fresh subagent
     * row. The {@code parent_agent_id} FK is only set on freshly-created
     * rows (see in-method commentary for the rationale).
     *
     * @throws ChildSetupRefused when the fresh row, or anything its creation writes, fails
     */
    private static ResolvedChildAgent resolveChildAgent(Agent parentAgent,
                                                        @Nullable Long requestedAgentId, @Nullable String label) {
        if (requestedAgentId != null) {
            Agent existing = Agent.findById(requestedAgentId);
            if (existing == null) {
                return ResolvedChildAgent.fail(
                        "Error: agent %d not found.".formatted(requestedAgentId));
            }
            // Don't mutate Agent.parent_agent_id on a pre-existing row. The
            // lineage of *this* run is already recorded on the SubagentRun
            // (parentAgentId + childAgentId), and stamping parent_agent_id
            // on the Agent row permanently demotes an operator-created
            // top-level agent into a subagent: it disappears from the
            // Agents page (ApiAgentsController.list filters parentAgent !=
            // null) and the operator can't recreate one with the same
            // name because Agent.name carries a global UNIQUE constraint.
            // For freshly-created child agents (else branch) the FK is
            // still set because those rows are genuinely subagents.
            return ResolvedChildAgent.ok(existing);
        }
        // Clone the parent's runtime config (provider, model, thinkingMode)
        // into a fresh row so the child is its own auditable identity.
        // JCLAW-269: child Agent ALWAYS inherits the parent's defaults; the
        // per-spawn modelProvider/modelId override (when supplied) lands on
        // the child Conversation, not on this row.
        var name = buildChildAgentName(parentAgent.name);
        Agent created;
        try {
            // Subagents are delegates of the parent — they inherit the
            // parent's on-disk workspace via AgentService.workspacePath's
            // parent-chain walk and never need their own SOUL / IDENTITY /
            // USER / BOOTSTRAP / AGENT skeleton. The createWorkspace=false
            // arg suppresses the directory + markdown stubs that the
            // operator-facing create paths still produce. Subagent tool
            // calls resolve to the parent's workspace transparently.
            created = AgentService.create(name,
                    parentAgent.modelProvider, parentAgent.modelId,
                    parentAgent.thinkingMode,
                    label != null && !label.isBlank()
                            ? label
                            : "Subagent of " + parentAgent.name,
                    /* createWorkspace */ false,
                    parentAgent);
            // A copy that saw pictures or had audio transcribed against its parent's switches would lift them (JF-1157).
            MediaSwitches.of(parentAgent).setOn(created);
            created.save();
        } catch (RuntimeException e) {
            throw new ChildSetupRefused("create child agent", e);
        }
        return ResolvedChildAgent.ok(created);
    }

    /**
     * Resolve the child {@link Conversation}: inline mode reuses the
     * parent's row, session mode creates a fresh row stamped with the
     * per-spawn model override and inherited parent-context summary.
     *
     * <p>Per-spawn model override + inherited parent-context blob only apply
     * to session mode: they live on the *child* Conversation row, and in
     * inline mode that "child" is the parent itself — writing them there
     * would clobber the parent's effective model and context for the rest
     * of the parent's turns. Inline-mode children effectively run with the
     * parent's settings (same model, same prompt assembly); the model
     * override and parent-context summary parameters are no-ops in this
     * mode by design.
     */
    private static Conversation resolveChildConversation(Agent childAgent,
                                                         @Nullable Conversation parentConv,
                                                         @Nullable String modelProviderOverride,
                                                         @Nullable String modelIdOverride,
                                                         @Nullable String parentContextSummary,
                                                         boolean inlineMode, boolean ownModel) {
        // JCLAW-267: inline mode reuses the parent Conversation as the child's
        // run target — the SubagentRun row points its childConversation FK at
        // the same row as parentConversation, and AgentRunner persists the
        // child's messages back into the parent transcript stamped with the
        // SubagentRun id (via the ConversationService ThreadLocal marker).
        // No new Conversation row is created. Session mode keeps the existing
        // JCLAW-265 behavior: fresh child Conversation, separate transcript,
        // visible as its own row in the sidebar.
        if (inlineMode && parentConv != null) {
            return parentConv;
        }
        // JCLAW-327 AC-5: the child Conversation inherits the parent's
        // channelType + peerId. Two reasons. (a) The new {@link MessageTool}
        // infers its default delivery channel + target from the calling
        // agent's active Conversation; without inheritance, a subagent
        // spawned inside a Telegram thread would default to
        // channelType="subagent" and have nowhere to push progress
        // updates. (b) The /conversations + /subagents UIs filter by
        // {@code parentConversation IS NULL}, so subagent children stay
        // hidden from the main listings regardless of channelType — no UI
        // regression. {@code SUBAGENT_CHANNEL} is the EventLogger category,
        // and a task-started child's channel when its fire has no origin.
        // A task-started child has no chat to take a channel from, so it takes the fire's origin
        // and DangerousActionGate judges its tool calls as it judges the fire's, bar the owner-only tools,
        // which follow this chat (ownerReadsAlone).
        var childConv = parentConv != null
                ? ConversationService.create(childAgent, parentConv.channelType, parentConv.peerId)
                : ConversationService.create(childAgent, taskFireChannel(), null);
        childConv.parentConversation = parentConv;
        // JCLAW-269 / JCLAW-422: persist the resolved model on the child
        // Conversation so AgentRunner's ModelOverrideResolver picks it up for
        // this run, and so the JCLAW-28 cost dashboard's
        // COALESCE(c.modelProviderOverride, c.agent.modelProvider) attributes
        // spend to the actually-used model. The resolver tracks the model the
        // operator is ACTUALLY using (the parent conversation's override),
        // not just the agent's base — see resolveSubagentModel.
        // In a task fire the parent is the fire: its model is the task's pin and its tools the task's list.
        var inherited = parentConv != null ? parentConv : AgentRunner.taskFireParent(ToolContext.taskRunId());
        // The list rides down with every child, or a fenced task would leave its fence by delegating.
        if (inherited != null) childConv.enabledToolNames = inherited.enabledToolNames;
        // A fire's guest-of-main ruling covers only the chats it started (DangerousActionGate.guestTurnOfMain).
        childConv.fireTaskRunId = parentConv != null ? parentConv.fireTaskRunId : DangerousActionGate.boundFireTaskRunId();
        // An agent_spawn callee is the operator's agent, configured with the model its work needs.
        var resolved = ownModel ? new SubagentModel(childAgent.modelProvider, childAgent.modelId)
                : resolveSubagentModel(inherited, childAgent, modelProviderOverride, modelIdOverride);
        // Only stamp an override when the resolved model DIFFERS from the child
        // agent's base — the plain inherit case keeps a null override (matches
        // prior behavior and the cost dashboard's COALESCE(override, base)).
        if (!Objects.equals(resolved.provider(), childAgent.modelProvider)
                || !Objects.equals(resolved.modelId(), childAgent.modelId)) {
            childConv.modelProviderOverride = resolved.provider();
            childConv.modelIdOverride = resolved.modelId();
        }
        // JCLAW-268: stamp the inherited parent-context summary on the child
        // Conversation. AgentRunner re-injects this into the child's system
        // prompt every turn via SessionCompactor.appendParentContextToPrompt.
        // Null in fresh mode, in the summarization-failure degradation path,
        // and when the parent had no usable history — all of which leave
        // the column null and turn the injection into a no-op.
        if (parentContextSummary != null && !parentContextSummary.isBlank()) {
            childConv.parentContext = parentContextSummary;
        }
        childConv.save();
        // JF-719: the task and any inherited summary are the spawning turn's words, so the child holds what it had read.
        if (ToolContext.readOutsideBeforeCall()) ConversationService.markReadOutsideContent(childConv.id);
        return childConv;
    }

    /**
     * JCLAW-422: resolve the model a session subagent runs on. Precedence:
     * <ol>
     *   <li>explicit per-spawn override ({@code modelProvider}/{@code modelId} args);</li>
     *   <li>operator-configured subagent default (Settings → Subagents:
     *       {@code subagent.modelProvider}/{@code subagent.modelId}) — pin every
     *       fan-out to e.g. a cheaper model;</li>
     *   <li>the parent conversation's EFFECTIVE model — its mid-chat override if
     *       the operator switched models, else the spawning agent's base. This is
     *       the fix: subagents track the model you're ACTUALLY using, not just the
     *       agent's base (a chat switched to Qwen used to spawn children onto the
     *       agent's stale lm-studio base).</li>
     * </ol>
     */
    static SubagentModel resolveSubagentModel(@Nullable Conversation parentConv, Agent childAgent,
                                              @Nullable String overrideProvider, @Nullable String overrideId) {
        if (SubagentSpawnTool.notBlank(overrideProvider) && SubagentSpawnTool.notBlank(overrideId)) {
            return new SubagentModel(overrideProvider, overrideId);
        }
        var cfgProvider = ConfigService.get(SubagentSpawnTool.CFG_SUBAGENT_PROVIDER);
        var cfgModel = ConfigService.get(SubagentSpawnTool.CFG_SUBAGENT_MODEL);
        if (SubagentSpawnTool.notBlank(cfgProvider) && SubagentSpawnTool.notBlank(cfgModel)) {
            return new SubagentModel(cfgProvider, cfgModel);
        }
        var provider = parentConv != null && SubagentSpawnTool.notBlank(parentConv.modelProviderOverride)
                ? parentConv.modelProviderOverride : childAgent.modelProvider;
        var modelId = parentConv != null && SubagentSpawnTool.notBlank(parentConv.modelIdOverride)
                ? parentConv.modelIdOverride : childAgent.modelId;
        return new SubagentModel(provider, modelId);
    }

    /**
     * JCLAW-268: snapshot-into-child-Agent's-tool-config implementation of the
     * "union of parent's enabled tools and child's configured tools" AC.
     *
     * <p>Picks the snapshot approach over a per-Conversation overlay because
     * (a) the child Agent is already per-spawn under JCLAW-265's create-or-
     * reuse flow, so there's no risk of stale grants leaking into an
     * unrelated future spawn, and (b) the existing
     * {@link ToolRegistry#loadDisabledTools} fast path already reads from
     * {@code AgentToolConfig} on every turn — no new overlay codepath to
     * teach.
     *
     * <p>Mechanics:
     * <ol>
     *   <li>Compute the parent's effective enabled-tool set (every registered
     *       tool minus the parent's disabled set).</li>
     *   <li>Walk the child's existing {@code AgentToolConfig} rows. For any
     *       row whose {@code toolName} is in the parent's enabled set and
     *       currently has {@code enabled=false} on the child (the
     *       {@link AgentService#create} default-disable row for {@code browser}
     *       on non-main agents), flip it to
     *       {@code enabled=true}.</li>
     * </ol>
     *
     * <p>Tools the child doesn't have an explicit row for are already
     * enabled by default — no row needed. We never write a brand-new
     * {@code enabled=true} row for a tool that's already default-enabled;
     * that would only bloat the table.
     *
     * <p>Toolset-restriction caveat: the AC references "JCLAW-252 patterns"
     * for an additional restriction layer on top of the union. That ticket
     * does not exist in this codebase.
     */
    private static void unionParentToolGrants(Agent parentAgent, Agent childAgent) {
        var parentDisabled = ToolRegistry.loadDisabledTools(parentAgent);
        var allRegistered = ToolRegistry.listTools();
        // Parent's enabled set: every registered tool not in the parent's
        // disabled set. Avoids materializing the full registry as a set just
        // to negate the disabled set.
        var childRows = AgentToolConfig.findByAgent(childAgent);
        boolean anyFlipped = false;
        for (var row : childRows) {
            // Skip rows the parent doesn't grant, rows already enabled, or
            // stale rows referencing a removed tool — flipping a stale row
            // would be lying about the registry's current shape.
            if (!row.enabled
                    && !parentDisabled.contains(row.handle())
                    && isStillRegistered(allRegistered, row.handle())) {
                row.enabled = true;
                row.save();
                anyFlipped = true;
            }
        }
        if (anyFlipped) {
            // Mirror the existing {@link controllers.ApiToolsController} write
            // path: cached disabled-set is invalidated after every toggle so
            // the very next AgentRunner turn for this child sees the freshly
            // flipped grants.
            ToolRegistry.invalidateDisabledToolsCache(childAgent);
        }
    }

    /**
     * JF-288: {@code exec} is opt-in for every agent but main, and a helper copy is not main, so a fresh copy
     * would lose the shell its parent works with. A copy carries its parent's shell: it is granted exactly when
     * the parent has it, and it runs confined as the parent's root is ({@link ShellExecTool}).
     */
    private static void grantParentShell(Agent parentAgent, Agent childAgent) {
        if (ToolRegistry.loadDisabledTools(parentAgent).contains(ToolRegistry.EXEC_TOOL)) return;
        if (!ToolRegistry.loadDisabledTools(childAgent).contains(ToolRegistry.EXEC_TOOL)) return;
        var row = McpGrants.find(childAgent, ToolRegistry.EXEC_TOOL);
        if (row == null) row = McpGrants.newRow(childAgent, ToolRegistry.EXEC_TOOL);
        row.enabled = true;
        row.save();
        ToolRegistry.invalidateDisabledToolsCache(childAgent);
    }

    /**
     * JCLAW-495: grant a freshly-cloned subagent the parent's enabled MCP server
     * handles. MCP grouped tools are default-disabled for non-main agents
     * ({@link ToolRegistry#loadDisabledTools}); a delegate subagent needs the
     * same MCP surface as its parent to carry out delegated work, so write an
     * explicit enabled {@link AgentToolConfig} row for every MCP handle the
     * parent grants but the child (by default) does not. Mirrors the operator
     * opt-in write path (a single row keyed by the {@code mcp_<group>} handle).
     * Unlike {@link #unionParentToolGrants}, this <em>creates</em> rows — the
     * child has none for MCP tools (they are disabled-by-default, not by an
     * explicit row), so there is nothing to flip.
     */
    private static void grantParentMcpGrants(Agent parentAgent, Agent childAgent) {
        var parentDisabled = ToolRegistry.loadDisabledTools(parentAgent);
        var childDisabled = ToolRegistry.loadDisabledTools(childAgent);
        var toGrant = ToolRegistry.listTools().stream()
                .filter(t -> t.group() != null)                     // MCP-grouped tools only
                .filter(t -> !parentDisabled.contains(t.name()))    // parent doesn't grant it
                .filter(t -> childDisabled.contains(t.name()))      // child already has it
                .toList();
        if (!toGrant.isEmpty()) {
            McpGrants.grantAll(childAgent, toGrant);
            ToolRegistry.invalidateDisabledToolsCache(childAgent);
        }
    }

    /**
     * JCLAW-500 (Change 1): copy the parent's explicit tool DENY-rows onto a
     * freshly-cloned child so the child's capability set is bounded above by
     * the parent's. {@link AgentService#create} seeds only the non-main
     * {@code browser} row; it
     * does not carry the parent's custom restrictions, so without this a child
     * cloned from a restricted custom agent reverts to the broader non-main
     * baseline and ends up MORE capable than its parent. We copy only the
     * parent's {@code enabled=false} rows (the restrictions) and leave the
     * child's own non-main defaults intact, giving
     * {@code child_disabled = parent_disabled ∪ non-main-default}.
     *
     * <p>Ordering: this runs before {@link #grantParentMcpGrants} and
     * {@link #unionParentToolGrants}. Those only ever widen the child toward
     * the parent's ENABLED set, and {@code unionParentToolGrants} explicitly
     * skips any tool in the parent's disabled set, so the deny-rows copied
     * here survive both. Scoped to freshly-cloned children — an
     * {@code agent_spawn} callee is an existing agent that carries its own
     * rows.
     */
    private static void copyParentToolRestrictions(Agent parentAgent, @Nullable Agent childAgent) {
        var childByName = new HashMap<String, AgentToolConfig>();
        for (var r : AgentToolConfig.findByAgent(childAgent)) childByName.put(r.handle(), r);
        boolean any = false;
        for (var pr : AgentToolConfig.findByAgent(parentAgent)) {
            if (pr.enabled) continue;                       // copy restrictions only
            var existing = childByName.get(pr.handle());
            if (existing == null) {
                var row = new AgentToolConfig();
                row.agent = childAgent;
                row.toolName = pr.toolName;
                row.mcpServer = pr.mcpServer;
                row.mcpAction = pr.mcpAction;
                row.enabled = false;
                row.save();
                any = true;
            } else if (existing.enabled) {
                existing.enabled = false;
                existing.save();
                any = true;
            }
        }
        if (any) ToolRegistry.invalidateDisabledToolsCache(childAgent);
    }

    private static boolean isStillRegistered(List<ToolRegistry.Tool> registered, String toolName) {
        for (var t : registered) {
            if (t.name().equals(toolName)) return true;
        }
        return false;
    }

    /**
     * JCLAW-268: synchronously build the parent-context summary. Snapshots
     * the parent's recent messages inside a Tx, then calls the LLM outside
     * any Tx so the chat round-trip doesn't hold a DB connection. Returns
     * {@code null} when there's nothing useful to summarize (no recent
     * messages, model returned blank) — the caller treats that as "skip
     * silently, no error". Any other failure (provider unconfigured, LLM
     * error, network) throws and the caller emits SUBAGENT_ERROR.
     */
    private static @Nullable String buildParentContextSummary(Agent parentAgent, Long parentConvId) throws Exception {
        var snapshot = Tx.run(() -> {
            var conv = Conversation.<Conversation>findById(parentConvId);
            return SessionCompactor.snapshotParentMessages(conv);
        });
        if (snapshot == null || snapshot.isEmpty()) return null;

        var target = ModelRouter.concrete(parentAgent.modelProvider, parentAgent.modelId);
        var provider = target != null ? ProviderRegistry.get(target.provider()) : null;
        if (target == null || provider == null) {
            throw new IllegalStateException(
                    "Parent provider '" + parentAgent.modelProvider + "' is not configured");
        }
        final var maxOutput = ConfigService.getInt("subagent.parentContextMaxTokens", 4096);
        final var modelId = target.modelId();
        SessionCompactor.Summarizer summarizer = sumMsgs -> {
            var resp = provider.chat(modelId, sumMsgs, List.of(), maxOutput, null, null);
            return SessionCompactor.firstChoiceText(resp);
        };
        return SessionCompactor.summarizeParentForSubagent(snapshot, summarizer);
    }

    /** Unique child agent name: parent + short token. Agent.name has a unique
     *  constraint; we keep the parent prefix so the workspace folder is easy to
     *  locate when debugging. */
    private static String buildChildAgentName(String parentName) {
        var suffix = Long.toString(System.nanoTime(), 36);
        return parentName + "-sub-" + suffix;
    }

    private static String taskFireChannel() {
        var origin = DangerousActionGate.effectiveOrigin(null);
        return origin != null ? origin : SubagentSpawnTool.SUBAGENT_CHANNEL;
    }

    static @Nullable Conversation resolveParentConversation(Long parentAgentId) {
        var parent = (Agent) Agent.findById(parentAgentId);
        if (parent == null) return null;
        // The spawning turn's own conversation, else the most recently updated one. A subagent
        // calling spawn nests under its own child conversation, which is itself an existing
        // Conversation row, so no special case is needed. A turn with no parent chat (ToolContext.noParentChat) never reaches here.
        var calling = DeliveryResolver.callingConversation(parent);
        if (calling.isPresent()) return calling.get();
        var host = inlineHostConversation(parent);
        return host != null ? host : DeliveryResolver.operatingConversation(parent).orElse(null);
    }

    /**
     * The conversation an inline child runs in, which is its parent agent's: the child has none of its own, so
     * without this its own spawn finds no parent conversation.
     */
    private static @Nullable Conversation inlineHostConversation(Agent child) {
        var id = ToolContext.conversationId();
        if (id == null || child.parentAgent == null || !SubagentRegistry.inSubagentTurn()) return null;
        var conv = (Conversation) Conversation.findById(id);
        return conv != null && conv.agent != null && Objects.equals(conv.agent.id, child.parentAgent.id) ? conv : null;
    }
}
