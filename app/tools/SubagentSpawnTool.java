package tools;

import agents.AgentRunner;
import agents.DangerousActionGate;
import agents.ToolAction;
import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.AgentService;
import services.ConfigService;
import services.ConversationDeletionCascade;
import services.ConversationService;
import services.EventLogger;
import services.SubagentRegistry;
import services.Tx;
import utils.GsonHolder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * JCLAW-265: synchronous spawn of a child agent as a subagent.
 *
 * <p>The parent calls this tool with a {@code task} (the instruction the child
 * should carry out). The tool materializes a fresh child {@link Agent} and a
 * fresh child {@link Conversation} both wired to the parent via the JCLAW-264
 * self-FKs, records a {@link SubagentRun} row (RUNNING + startedAt), invokes
 * {@link AgentRunner#run} synchronously, then updates the audit row with the
 * terminal status, outcome, and ended_at. {@link EventLogger#recordSubagentSpawn}
 * fires immediately after the audit row is persisted (so the {@code run_id} in
 * the payload is real); {@link EventLogger#recordSubagentComplete} or
 * {@link EventLogger#recordSubagentError} fires on terminal outcomes.
 *
 * <p>Scope: the {@code mode} parameter selects the run shape (JCLAW-267).
 * Session mode (default) creates a fresh child Conversation and runs the
 * child there — its history persists independently, and the parent's chat lists
 * it under Running work. Inline mode reuses the parent Conversation
 * as the child's run target; AgentRunner persists the child's messages back
 * into the parent transcript stamped with the SubagentRun id so the chat UI
 * folds them into a nested-turn collapsible block. Both modes return the
 * child's final reply to the calling LLM identically.
 * The {@code context} parameter accepts {@code "fresh"} (default) or
 * {@code "inherit"} (JCLAW-268). Fresh gives the child only its configured
 * system prompt and an empty history. Inherit additionally (a) summarizes the
 * parent's recent turns via a synchronous LLM call (hard-capped at
 * {@link services.SessionCompactor#PARENT_CONTEXT_MAX_CHARS} characters), stamps the
 * result on the child Conversation, and re-injects it into the child's system
 * prompt each turn via
 * {@link services.SessionCompactor#appendParentContextToPrompt}, and (b) unions the
 * parent's enabled tools into the child Agent's tool config so the child can
 * use the same tool surface the parent had — at-spawn snapshot, matching the
 * per-spawn child Agent lifetime JCLAW-265 established.
 *
 * <p>If the inherit-mode summarization LLM call fails or returns blank, the
 * spawn degrades silently to fresh-mode behavior and emits a
 * {@code SUBAGENT_ERROR} event capturing the reason; the child still spawns,
 * still gets the tool-union grant, and still runs. The reverse (skip the
 * spawn outright) would be a worse failure mode for resilience.
 *
 * <p>The parent's tool registration provides the child's tool surface: the
 * child Agent row is cloned from the parent so it inherits the same provider,
 * model, and tool-config policies as the parent (operator-toggleable on the
 * child's own agent row going forward).
 *
 * <p><b>Timeout enforcement.</b> {@link SubagentSyncRunner#awaitFuture} times a
 * synchronous child out once it has been idle longer than {@code runTimeoutSeconds}
 * or has run past the wall-clock ceiling, and stops it cooperatively through
 * {@link services.SubagentRegistry#requestStop}, never by interrupting its thread.
 *
 * <p>JCLAW-677: this class is the stable public facade + LLM tool contract.
 * The implementation lives in cohesive package-private collaborators in this
 * package: {@link SubagentSpawnArgs} (parsing), {@link SubagentLimits}
 * (recursion caps), {@link SubagentChildBootstrap} (child rows +
 * grants), {@link SubagentRunStore} (audit rows), {@link SubagentSyncRunner}
 * and {@link SubagentAsyncRunner} (dispatch), {@link SubagentResponses}
 * (transcript shaping), {@link SubagentChatBridge} (chat SSE bridge),
 * {@link SubagentAcpRunner} (external harness), and
 * {@link SubagentHarnessPermissions} (rpc permission arbitration).
 */
public class SubagentSpawnTool implements ToolRegistry.Tool {

    public static final String TOOL_NAME = "subagent_spawn";

    static final String DEFAULT_MODE = "session";
    /** JCLAW-666: codingSlug's fallback when a task normalizes to nothing —
     *  a distinct concept from DEFAULT_MODE despite the shared string. */
    private static final String SLUG_FALLBACK = "session";
    static final String MODE_SESSION = "session";
    static final String MODE_INLINE = "inline";
    /** JCLAW-809: canonical set of accepted spawn modes — the single source of
     *  truth for {@link #modeRejection} so the single-spawn ({@code SubagentSpawnArgs.parse})
     *  and batch ({@link #executeBatch}) paths validate identically. Mirrors the
     *  {@link #ALLOWED_CONTEXTS} home so both allowed-value sets live on the facade. */
    static final Set<String> ALLOWED_MODES = Set.of(MODE_SESSION, MODE_INLINE);
    static final String DEFAULT_CONTEXT = "fresh";
    static final String CONTEXT_FRESH = "fresh";
    static final String CONTEXT_INHERIT = "inherit";
    static final String STOPPED_BEFORE_START = "Error: The turn was stopped before the subagent started; no subagent ran.";
    static final String INSIDE_TRANSACTION = "Error: The subagent cannot start from this turn: the turn runs inside an "
            + "uncommitted database transaction, so the subagent could not read its own records. This is a JClaw "
            + "defect, not a problem with the request; no subagent ran.";
    static final Set<String> ALLOWED_CONTEXTS = Set.of(CONTEXT_FRESH, CONTEXT_INHERIT);

    /** Channel value stamped on subagent conversations. Not a real transport —
     *  {@link models.ChannelType#fromValue} returns null, so dispatchers no-op
     *  and the row exists purely as the child's audit-trail container. */
    public static final String SUBAGENT_CHANNEL = "subagent";

    /** The outcome of a run killed because the turn that started or awaited it was stopped. */
    public static final String PARENT_STOPPED_REASON = "Killed because the parent turn was stopped";

    static final String FIELD_NOTE = "note";
    static final String INLINE_RAN_AS_SESSION =
            "mode=\"inline\" ran as mode=\"session\": this turn has no conversation to embed the child into.";
    static final String ASYNC_RAN_IN_FOREGROUND =
            "async ran in the foreground: this chat is a group or a guest's, where a background result would "
                    + "reach it unedited. Relay the reply yourself; there is nothing to collect with subagent_yield. "
                    + "To run several children in parallel here, pass them as one tasks[] batch.";
    static final String ASYNC_RAN_IN_FOREGROUND_IN_SUBAGENT =
            "async ran in the foreground: nobody reads a background result in a subagent's turn. Relay the reply "
                    + "yourself; there is nothing to collect with subagent_yield. To run several children in parallel "
                    + "here, pass them as one tasks[] batch.";

    static final String FIELD_STATUS = "status";
    static final String FIELD_LABEL = "label";
    // JCLAW-S1192: request-arg and response-field key constants.
    private static final String ARG_TASKS = "tasks";
    /** No longer an argument: a call naming it is refused with {@link #AGENT_ID_REFUSED}. */
    static final String ARG_AGENT_ID = "agentId";
    static final String AGENT_ID_REFUSED = "Error: subagent_spawn no longer takes agentId: it spawns only helper "
            + "copies of the calling agent. To hand a task to another agent, call agent_spawn with that agent's name.";
    static final String MODEL_REFUSED = "Error: only the main agent picks a subagent's model. Leave modelProvider and "
            + "modelId out, and the helper runs on your own model.";
    static final String SPAWN_REFUSED = "Subagent spawn refused: ";
    static final String ARG_CONTEXT = "context";
    static final String ARG_RUN_TIMEOUT_SECONDS = "runTimeoutSeconds";
    static final String ARG_RUNTIME = "runtime";
    /** The {@code runtime} value that hands the child to the external coding harness, and what its run row records. */
    public static final String RUNTIME_ACP = "acp";
    static final String ARG_FOLDER = "folder";
    static final String ARG_EFFORT = "effort";
    /** JF-339: {@code true} asks for a coding run that edits JClaw's own files, which waits for the operator. */
    public static final String ARG_EDIT_JCLAW = "editJclaw";
    static final String FIELD_RUN_ID = "run_id";
    static final String FIELD_CONVERSATION_ID = "conversation_id";
    static final String FIELD_REPLY = "reply";
    static final String FIELD_ERROR = "error";
    /** JCLAW-662 bus-event key — camelCase, consumed by the frontend
     *  (d.runId / CodingRunMonitor envelope.runId). NOT the
     *  snake_case FIELD_RUN_ID of the spawn-response payload. */
    static final String BUS_RUN_ID = "runId";
    static final String GOT_LITERAL = " (got '";
    static final String FIELD_TRUNCATED = "truncated";

    /**
     * Default value for the per-spawn {@code runTimeoutSeconds} arg.
     * JCLAW-424: this is now an IDLE (inactivity) budget, not total wall-clock —
     * a run times out only after this many seconds with NO activity (no LLM
     * round / tool call); active work resets the clock. The absolute total
     * runtime is bounded separately by {@link #MAX_WALLCLOCK_KEY}.
     */
    public static final int DEFAULT_TIMEOUT_SECONDS = 300;

    /**
     * JCLAW-424: operator-controlled absolute wall-clock ceiling on a single
     * subagent run, independent of activity — the runaway guard the idle budget
     * (which an active child never trips) cannot provide. NOT settable by the
     * spawning LLM. {@code 0} disables the ceiling (idle budget only). Seeded by
     * {@link jobs.DefaultConfigJob}; Settings has no row for it, so it is changed through the Config API.
     */
    public static final String MAX_WALLCLOCK_KEY = "subagent.maxWallClockSeconds";
    public static final int DEFAULT_MAX_WALLCLOCK_SECONDS = 1800;

    /**
     * JCLAW-270: hard cap on the reply-field length in async-spawn announce
     * messages. The full reply is always available by navigating to the
     * child conversation (the announce card surfaces a "View full" link);
     * the inline preview is bounded so a runaway child can't blow up the
     * parent's transcript or the chat UI's render budget.
     */
    static final int ANNOUNCE_REPLY_MAX_CHARS = 4000;

    /** {@link models.Message#messageKind} value stamped on async-spawn announce rows. */
    public static final String MESSAGE_KIND_ANNOUNCE = "subagent_announce";

    /** JCLAW-662: {@link models.Message#messageKind} value stamped on the child-Conversation
     *  rows that persist a coding-harness run's streamed steps, so
     *  {@link controllers.ApiSubagentRunsController#steps} can replay only the
     *  transcript rows and skip any other child-conversation messages. */
    public static final String MESSAGE_KIND_CODINGRUN_STEP = "codingrun_step";

    /**
     * JCLAW-266: recursion caps, defaulted for a single-operator install —
     * single level of delegation (top-level Agent spawns one tier of
     * subagents, no grandchildren) and a small fan-out so one parent can't
     * saturate the executor with concurrent children.
     *
     * <p>Depth = count of {@link Agent#parentAgent} links walking from the
     * spawning agent back to a root. {@code depthLimit=1} means
     * "only top-level agents (parentAgent == null) can spawn"; a child
     * would itself be at depth 1, hit the limit, and be refused. An
     * {@code agent_spawn} callee is a top-level agent, so its own subagents
     * count from 0, and this cap never refuses a hand-off itself.
     *
     * <p>Breadth = count of {@link SubagentRun} rows whose
     * {@code parentAgent} is the spawning agent and {@code status = RUNNING}.
     * Per direct parent — not the whole subtree.
     */
    public static final int DEFAULT_DEPTH_LIMIT = 1;
    public static final int DEFAULT_BREADTH_LIMIT = 5;
    /** Config-DB keys (seeded by {@link jobs.DefaultConfigJob}, editable from
     *  the Settings page's Subagents section). Names match the JCLAW-266 AC
     *  verbatim. */
    public static final String DEPTH_LIMIT_KEY = "subagent.maxDepth";
    public static final String BREADTH_LIMIT_KEY = "subagent.maxChildrenPerParent";

    /** JCLAW-812: operator-configurable global default for the per-spawn
     *  {@code runTimeoutSeconds} arg (Settings → Subagents). A spawn that omits
     *  the arg falls back to this; a call-site value still overrides. DB-backed,
     *  so it applies without a restart. */
    public static final String DEFAULT_RUN_TIMEOUT_KEY = "subagent.defaultRunTimeoutSeconds";

    /** Effective default idle budget for a spawn that omits {@code runTimeoutSeconds}:
     *  the configured {@link #DEFAULT_RUN_TIMEOUT_KEY}, coerced to
     *  {@link #DEFAULT_TIMEOUT_SECONDS} when unset or non-positive (a run always
     *  needs a positive idle budget; total runtime is capped by {@link #MAX_WALLCLOCK_KEY}). */
    public static int defaultRunTimeoutSeconds() {
        int n = ConfigService.getInt(DEFAULT_RUN_TIMEOUT_KEY, DEFAULT_TIMEOUT_SECONDS);
        return n > 0 ? n : DEFAULT_TIMEOUT_SECONDS;
    }

    public static final String CFG_SUBAGENT_PROVIDER = "subagent.modelProvider";
    public static final String CFG_SUBAGENT_MODEL = "subagent.modelId";

    /** JCLAW-499: config key for the operator-configured external agent harness
     *  command (e.g. {@code claude -p} or {@code codex exec}). The command is NOT
     *  model-supplied — runtime=acp runs this configured command, so a subagent
     *  can't be steered into executing arbitrary shell. */
    public static final String ACP_COMMAND_KEY = "subagent.acp.command";
    /** JCLAW-670: operator override for the adapter's default permission flags
     *  (whitespace-split; literal "none" = no flags at all). */
    public static final String ACP_PERMISSION_ARGS_KEY = "subagent.acp.permissionArgs";

    /** JCLAW-659: which harness adapter drives the acp runtime — an id in
     *  {@code SubagentAcpRunner.ACP_HARNESS_IDS}. Operator-configured
     *  (Config DB), not model-supplied; selects the {@link HarnessAdapter} that
     *  knows how to launch and parse that CLI. */
    public static final String ACP_HARNESS_KEY = "subagent.acp.harness";
    /** JCLAW-659: how the acp runtime talks to the harness — {@code batch}
     *  (one-shot task-in / output-out, the current behavior and default),
     *  {@code json} (parse a streamed line protocol into {@link HarnessEvent}s),
     *  or {@code rpc} (a bidirectional session). Operator-configured. */
    public static final String ACP_MODE_KEY = "subagent.acp.mode";
    /** JCLAW-659: default harness id when {@link #ACP_HARNESS_KEY} is unset. */
    public static final String DEFAULT_ACP_HARNESS = "generic";
    /** JCLAW-659: default mode when {@link #ACP_MODE_KEY} is unset. */
    public static final String DEFAULT_ACP_MODE = "batch";
    /** The values {@link #ACP_MODE_KEY} accepts, lower-case. */
    public static final Set<String> ACP_MODES = Set.of(DEFAULT_ACP_MODE, "json", "rpc");

    /** The refusal for a write of {@code value} to {@link #ACP_MODE_KEY}, or null when it is blank or a known mode. */
    public static @Nullable String modeRejectionFor(@Nullable String value) {
        if (value == null || value.isBlank() || ACP_MODES.contains(value.strip().toLowerCase(Locale.ROOT))) {
            return null;
        }
        return ACP_MODE_KEY + " must be 'batch', 'json' or 'rpc'; blank means batch.";
    }

    /** JCLAW-657 (finding A): the directory coding-run folders are created in, one per
     *  run ({@link services.CodingRunFolders}). Operator-configured (Config DB); when
     *  unset, the child agent's own workspace, so a real harness — whose file writes are
     *  OUTSIDE JClaw's tool/workspace confinement — starts there rather than in the
     *  backend's CWD (the repo root). */
    public static final String ACP_WORKDIR_KEY = "subagent.acp.workdir";

    /** Settings default for the provider/model an acp harness runs with instead of its own
     *  default. A spawn's {@link #ARG_MODEL_PROVIDER}/{@link #ARG_MODEL_ID} wins over it; both
     *  unset means the harness keeps its own model. Bound per harness by {@link HarnessModelBinding}. */
    public static final String ACP_MODEL_PROVIDER_KEY = "subagent.acp.modelProvider";
    public static final String ACP_MODEL_ID_KEY = "subagent.acp.modelId";
    static final String ARG_MODEL_PROVIDER = "modelProvider";
    static final String ARG_MODEL_ID = "modelId";

    @Override
    public String name() { return TOOL_NAME; }

    @Override
    public String category() { return "System"; }

    @Override
    public String icon() { return "users"; }

    @Override
    public String shortDescription() {
        return "Delegate a task to a child subagent that runs in its own conversation and returns its final reply.";
    }

    @Override
    public List<ToolAction> actions() {
        return List.of(
                new ToolAction("spawn",
                        "Run a task on a child subagent synchronously and return its final reply"));
    }

    @Override
    public String description() {
        // Only the Task-vs-subagent routing rule has no parameter of its own to live on;
        // every optional argument is described on its parameter, not repeated here.
        return """
                Spawn a child subagent to carry out a task on your behalf. The child runs \
                in its own fresh conversation and you receive its final assistant reply. \
                Use this when a task is well-scoped and benefits from an isolated context \
                (long research, separate tool surface, exploratory work). \
                Fires ONCE per call — there is no schedule/interval parameter. For \
                anything recurring or scheduled ("every 30 seconds", "every minute", \
                "every day at 9am"), even if the operator describes it as a \
                "subagent", use `task_manager`'s createTask action instead — that \
                is the abstraction that carries cron/interval and can invoke an agent \
                on each fire.""";
    }

    @Override
    public String summary() {
        return "Spawn a child subagent to run a task and return its final reply.";
    }

    @Override
    public Map<String, Object> parameters() {
        var props = new LinkedHashMap<String, Object>();
        props.put("task", Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION, "Instruction for the child subagent (required unless you pass 'tasks' for a batch)"));
        // executeBatch takes a plain string as a task too, but the schema offers the object alone: only an object can
        // name files, and no tool here asks a provider to handle a union of types.
        props.put(ARG_TASKS, Map.of(SchemaKeys.TYPE, SchemaKeys.ARRAY,
                SchemaKeys.ITEMS, Map.of(SchemaKeys.TYPE, SchemaKeys.OBJECT,
                        SchemaKeys.PROPERTIES, Map.of(
                                "task", Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                                        SchemaKeys.DESCRIPTION, "Instruction for this child"),
                                FIELD_LABEL, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                                        SchemaKeys.DESCRIPTION, "Optional short display name for this child"),
                                SubagentAttachments.ARG_ATTACHMENTS, Map.of(SchemaKeys.TYPE, SchemaKeys.ARRAY,
                                        SchemaKeys.ITEMS, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING),
                                        SchemaKeys.DESCRIPTION, "Optional files for this child alone, in place of the "
                                                + "shared 'attachments'")),
                        SchemaKeys.REQUIRED, List.of("task")),
                SchemaKeys.DESCRIPTION,
                "BATCH FAN-OUT: an array of {task, label, attachments} objects to run as async subagents "
                        + "IN PARALLEL from one call (provide this INSTEAD of 'task'). Returns {run_ids:[...]} "
                        + "immediately; collect them all with ONE subagent_yield using runIds (or "
                        + "all=true). Session mode only."));
        props.put(FIELD_LABEL, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION, "Optional short display name for the spawn"));
        props.put(SubagentAttachments.ARG_ATTACHMENTS, Map.of(SchemaKeys.TYPE, SchemaKeys.ARRAY,
                SchemaKeys.ITEMS, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING),
                SchemaKeys.DESCRIPTION,
                "Images, audio or video the child must see or hear itself: a path or a description in 'task' gives it no "
                        + "picture. Each entry is an attachment of this conversation, by its id or its attachments/... "
                        + "path, or the path of a file in your workspace. If one cannot be delivered, no child starts. "
                        + "With 'tasks' every child gets them, except one whose object has its own 'attachments', which "
                        + "gets only those. Only with mode=\"session\" and runtime=\"native\"."));
        props.put("mode", Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION,
                "Spawn mode: \"session\" (default) creates a child Conversation that "
                        + "the operator sees under Running work in the parent's chat, or "
                        + "\"inline\" to run the child within the parent's conversation "
                        + "as a collapsible nested-turn block. A task fire has no conversation, "
                        + "so there \"inline\" runs as \"session\"."));
        props.put(ARG_MODEL_PROVIDER, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION,
                "Main agent only: optional provider override for the child (a configured JClaw provider name). With "
                        + "runtime=\"acp\" the coding harness is pointed at that provider's endpoint — "
                        + "claude and codex accept this; pi, gemini and opencode take modelId only."));
        props.put(ARG_MODEL_ID, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION,
                "Main agent only: optional model id override for the child. With runtime=\"acp\" it replaces the "
                        + "harness's own default model (alone, the harness keeps its own endpoint and "
                        + "login); it also overrides the operator's Settings default for the harness."));
        props.put(ARG_CONTEXT, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION,
                "Context inheritance mode: \"fresh\" (default) for an empty child history, "
                        + "or \"inherit\" to summarize the parent's recent turns into the "
                        + "child's system prompt and grant the child the union of the parent's "
                        + "enabled tools and its own."));
        props.put(ARG_RUN_TIMEOUT_SECONDS, Map.of(SchemaKeys.TYPE, SchemaKeys.INTEGER,
                SchemaKeys.DESCRIPTION,
                "Idle budget: seconds of inactivity (no LLM round/tool call) before the run times out; "
                        + "active work resets it, so it need not cover total runtime (default "
                        + defaultRunTimeoutSeconds() + ")"));
        props.put("async", Map.of(SchemaKeys.TYPE, SchemaKeys.BOOLEAN,
                SchemaKeys.DESCRIPTION,
                "When true (default false), return the child's run id immediately so you can "
                        + "spawn more or do other work, then collect with subagent_yield (runIds or all=true "
                        + "returns each child's whole reply). In a chat only "
                        + "its owner reads (web chat, or the owner's private chat), a child no yield is waiting on "
                        + "when it ends posts a completion card "
                        + "to your conversation and the result is also sent to the chat's channel; in a group or "
                        + "a guest's chat the child runs in the foreground and you relay its result (a tasks[] batch "
                        + "still runs in parallel there), and in a subagent's own turn it runs in the foreground "
                        + "too. In a task "
                        + "fire you block-await the result with subagent_yield. Only with mode=\"session\"."));
        props.put(ARG_RUNTIME, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION,
                "Child runtime: \"native\" (default) runs a JClaw subagent, or \"acp\" runs the "
                        + "operator-configured external agent harness (e.g. a Codex/Claude/Gemini CLI) "
                        + "with your task on stdin, capturing its output as the reply. Composes with "
                        + "sync, async, and batch."));
        props.put(ARG_FOLDER, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION,
                "With runtime=\"acp\" only: the name of the folder the coding harness works in. Name an "
                        + "existing folder to continue a project there; a new name creates it. Omit it "
                        + "for a fresh folder named from the task. One folder name, never a path."));
        props.put(ARG_EFFORT, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION,
                "With runtime=\"acp\" only: how hard the harness's model thinks: low, medium, high, xhigh or max, or "
                        + "app for the level the operator set for building apps. Omit it to keep the harness's own."));
        props.put(ARG_EDIT_JCLAW, Map.of(SchemaKeys.TYPE, SchemaKeys.BOOLEAN,
                SchemaKeys.DESCRIPTION,
                "With runtime=\"acp\", only when the operator asks you to change JClaw itself: true runs the "
                        + "harness in JClaw's own folder, once the operator approves it in the web chat, and only "
                        + "where that folder is a git checkout, never on an installed bundle. Where acp.sandbox in "
                        + "Settings > Coding is not Every run, the run works on JClaw as a developer does, in a "
                        + "worktree with tests and commits, and reaches everything but JClaw's secret folders. With "
                        + "acp.sandbox on Every run, a fence hides JClaw's secret folders, .git and .claude and keeps "
                        + "lib/, precompiled/ and ignored files read-only, so its changes stay uncommitted. Tell the "
                        + "operator this when they ask to edit JClaw."));
        return Map.of(
                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                SchemaKeys.PROPERTIES, props,
                // task XOR tasks — validated at runtime (single vs batch path).
                SchemaKeys.REQUIRED, List.of()
        );
    }

    /** Touches DB rows that other tool invocations might race; safer to keep
     *  serial within a single parent turn. */
    @Override
    public boolean parallelSafe() { return false; }

    /** Subagent-lifecycle group: shared with {@link SubagentYieldTool} so
     *  the {@link agents.ParallelToolExecutor} cannot dispatch yield's findById
     *  before spawn's SubagentRun INSERT commits. Without this, a model that
     *  emits both tool calls in one assistant message (guessing the runId
     *  from prior history) races on the row visibility — the symptom is
     *  subagent_yield returning "no SubagentRun found for runId X" for a
     *  freshly-spawned async run. */
    @Override
    public String serializationGroup() { return "subagent_lifecycle"; }

    /** JF-339: a call asking to edit JClaw's own files waits minutes on the operator, and only its own result needs
     *  that wait, so it queues behind nothing and holds up no other spawn or yield. Its run's row does not exist
     *  before the operator approves, so no yield of the same batch can name it. */
    @Override
    public @Nullable String serializationGroup(String argsJson) {
        return asksToEditJclaw(argsJson) ? null : serializationGroup();
    }

    /**
     * JF-339: a call asking to edit JClaw's own files must find its conversation untainted when it raises its request,
     * and the executor marks a call's conversation before running it; {@link #spawnOne} marks the run's reply instead.
     * Any other spawn returns another agent's reply, which is outside content.
     */
    @Override
    public boolean readsOutsideContent(String argsJson, Agent agent) {
        return !asksToEditJclaw(argsJson);
    }

    private static boolean asksToEditJclaw(String argsJson) {
        // Every spawn of a tool round passes here, and a parse costs about 0.4 µs where a scan costs a few ns.
        if (!argsJson.contains(ARG_EDIT_JCLAW)) return false;
        try {
            return JsonParser.parseString(argsJson) instanceof JsonObject args && SubagentAcpRunner.asksToEditJclaw(args);
        } catch (JsonParseException _) {
            // Malformed arguments fail in execute.
            return false;
        }
    }

    @Override
    public String execute(String argsJson, Agent parentAgent) {
        var args = JsonParser.parseString(argsJson).getAsJsonObject();
        if (namesAgentId(args)) return AGENT_ID_REFUSED;
        if (!parentAgent.isMain() && !MODEL_CHOICE_FOR_TEST.isBound() && namesAModel(args)) return MODEL_REFUSED;
        // JCLAW-498: batch fan-out — a tasks[] array spawns N async children in
        // parallel; the single-child flow below handles a scalar task.
        if (args.has(ARG_TASKS) && !args.get(ARG_TASKS).isJsonNull()) {
            return executeBatch(args, parentAgent);
        }
        var requested = SubagentSpawnArgs.parse(args);
        if (requested.error() != null) return requested.error();
        return spawnOne(args, parentAgent, requested, SPAWN_REFUSED, Map.of(), null);
    }

    private static final ScopedValue<Boolean> MODEL_CHOICE_FOR_TEST = ScopedValue.newInstance();

    /**
     * Test seam (JF-286): a parent other than {@code main} may name a model while {@code body} runs on this thread, so
     * the tests of how an override reaches a child can drive it without seeding {@code main}. {@code CapabilityRulesTest}
     * fails the build if anything in {@code app/} calls it.
     */
    public static <T> T callWithModelChoiceForTest(Supplier<T> body) {
        return ScopedValue.where(MODEL_CHOICE_FOR_TEST, Boolean.TRUE).call(body::get);
    }

    /**
     * Test seam (JF-762): each wake of a parent for its run's announce, made on this thread while {@code body} runs,
     * throws {@code failure} before it reads the parent's conversation, as a database that fails that read would, so
     * only the waker's own catch can release the notice. {@code CapabilityRulesTest} fails the build if anything in
     * {@code app/} calls it.
     */
    public static <T> T callWithFailingWakeForTest(RuntimeException failure, Supplier<T> body) {
        return ScopedValue.where(SubagentResponses.WAKE_FAILURE_FOR_TEST, failure).call(body::get);
    }

    private static final ScopedValue<Runnable> BEFORE_PARENT_WAKE_FOR_TEST = ScopedValue.newInstance();

    /**
     * Test seam (JF-805): run {@code body} with {@code beforeWake} run each time a run that ends on this thread is about
     * to wake its parent, once the parent's conversation was found, so a test can delete that conversation in between.
     * {@code CapabilityRulesTest} fails the build if {@code app/} calls it.
     */
    public static void runWithParentWakeHookForTest(Runnable beforeWake, Runnable body) {
        ScopedValue.where(BEFORE_PARENT_WAKE_FOR_TEST, beforeWake).run(body);
    }

    static void runParentWakeHookIfBoundForTest() {
        if (BEFORE_PARENT_WAKE_FOR_TEST.isBound()) BEFORE_PARENT_WAKE_FOR_TEST.get().run();
    }

    /** A write that sets a child up once its agent exists; {@code action} is how the child's refusal names it. */
    public enum ChildSetupStep {
        TOOL_RESTRICTIONS("copy the parent's tool restrictions to the child agent"),
        SHELL("grant the child agent its parent's shell"),
        MCP_TOOLS("grant the child agent its parent's MCP tools"),
        ENABLED_TOOLS("give the child agent its parent's enabled tools"),
        CONVERSATION("create the child conversation"),
        RUN("record the child's run");

        final String action;

        ChildSetupStep(String action) {
            this.action = action;
        }
    }

    /** The spawn's refusal of a child whose setup failed to do {@code action}. */
    static String setupRefusal(String action, RuntimeException failure) {
        var why = failure.getMessage();
        return "Error: failed to " + action + ": " + (why != null ? why : failure.getClass().getName());
    }

    private record StepFailures(ChildSetupStep step, int children) {}

    private static final AtomicReference<@Nullable StepFailures> stepFailuresForTest = new AtomicReference<>();
    private static final AtomicInteger setupsToDoomForTest = new AtomicInteger();
    private static final AtomicInteger discardsToFailForTest = new AtomicInteger();

    /**
     * Test seam (JF-1215): the next {@code children} children to reach {@code step} fail it inside the database ahead of
     * its write, as when the database cannot be written; a null step or 0 fails none. Process-wide, so it reaches a
     * spawn made on a thread of its own.
     */
    public static void failChildSetupStepForTest(@Nullable ChildSetupStep step, int children) {
        stepFailuresForTest.set(step == null || children <= 0 ? null : new StepFailures(step, children));
    }

    private static @Nullable StepFailures afterOneFailure(@Nullable StepFailures asked, ChildSetupStep step) {
        if (asked == null || asked.step() != step) return asked;
        return asked.children() > 1 ? new StepFailures(step, asked.children() - 1) : null;
    }

    /** Called inside the step's transaction, so the failure dooms it as a real one would. */
    static void failChildSetupStepIfAskedForTest(ChildSetupStep step) {
        var asked = stepFailuresForTest.get();
        if (asked == null || asked.step() != step) return;
        var before = stepFailuresForTest.getAndUpdate(f -> afterOneFailure(f, step));
        if (before != null && before.step() == step) failInDatabaseForTest();
    }

    /**
     * Test seam (JF-1215): the next {@code children} children's setup transactions catch a database error outside every
     * step, as code that swallows one would, so each is doomed and rolls back when it ends; 0 dooms none.
     */
    public static void doomChildSetupForTest(int children) {
        setupsToDoomForTest.set(children);
    }

    static void doomChildSetupIfAskedForTest() {
        if (!takeOneForTest(setupsToDoomForTest)) return;
        try {
            failInDatabaseForTest();
        } catch (RuntimeException _) {
            // Swallowed, as the code this stands in for would.
        }
    }

    /**
     * Test seam (JF-1215): the next {@code children} deletes of what a spawn whose run failed to record had made fail
     * inside the database ahead of the delete; 0 fails none.
     */
    public static void failChildDiscardForTest(int children) {
        discardsToFailForTest.set(children);
    }

    private static boolean takeOneForTest(AtomicInteger count) {
        return count.get() > 0 && count.getAndUpdate(n -> Math.max(0, n - 1)) > 0;
    }

    private static void failInDatabaseForTest() {
        JPA.em().createNativeQuery("SELECT * FROM child_setup_unwritable_in_test").getResultList();
    }

    /** JF-286: whether the call picks a model, at the top level or in a {@code tasks[]} object; a null names none. */
    private static boolean namesAModel(JsonObject args) {
        if (namesValue(args, ARG_MODEL_PROVIDER) || namesValue(args, ARG_MODEL_ID)) return true;
        var tasks = args.get(ARG_TASKS);
        if (tasks == null || !tasks.isJsonArray()) return false;
        return tasks.getAsJsonArray().asList().stream()
                .anyMatch(el -> el.isJsonObject() && (namesValue(el.getAsJsonObject(), ARG_MODEL_PROVIDER)
                        || namesValue(el.getAsJsonObject(), ARG_MODEL_ID)));
    }

    private static boolean namesValue(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull();
    }

    /** Whether the call names {@code agentId} at the top level or in a {@code tasks[]} object, whatever its value. */
    private static boolean namesAgentId(JsonObject args) {
        if (args.has(ARG_AGENT_ID)) return true;
        var tasks = args.get(ARG_TASKS);
        if (tasks == null || !tasks.isJsonArray()) return false;
        return tasks.getAsJsonArray().asList().stream()
                .anyMatch(el -> el.isJsonObject() && el.getAsJsonObject().has(ARG_AGENT_ID));
    }

    /**
     * One child, from the recursion caps to its result: the pipeline {@code subagent_spawn}'s single spawn and
     * {@code agent_spawn}'s hand-off share. A cap refusal reads {@code refusalPrefix} followed by the reason, and a
     * synchronous result carries {@code resultExtras} after its own fields. {@code handOffs} is the counter of the
     * hand-off tree the child joins, null for a subagent.
     */
    static String spawnOne(JsonObject args, Agent parentAgent, SubagentSpawnArgs requested, String refusalPrefix,
                           Map<String, Object> resultExtras, @Nullable AtomicInteger handOffs) {
        // Not refused: the fire gets the same reply either way, and an unattended run that loses a
        // round to an error can lose the run with it.
        final boolean inlineRanAsSession = ToolContext.noParentChat() && MODE_INLINE.equals(requested.resolvedMode());
        final var parsed = inlineRanAsSession ? requested.asSession() : requested;
        var attachments = SubagentAttachments.named(args);
        if (attachments.error() != null) return attachments.error();
        var undeliverable = SubagentAttachments.refusal(attachments.files(), parsed.resolvedMode(),
                SubagentAcpRunner.isAcpRuntime(args));
        if (undeliverable != null) return undeliverable;
        var editsJclaw = SubagentAcpRunner.asksToEditJclaw(args);
        var refused = refusalBeforeSpawn(args, parentAgent, parsed, editsJclaw, refusalPrefix);
        if (refused != null) return refused;

        // Resolve the parent conversation: the calling turn's own, else the
        // agent's most recent (DeliveryResolver.operatingConversation);
        // the lookup is wrapped in a Tx to dodge detached-entity issues on
        // VT-dispatched tool calls.
        var parentAgentId = parentAgent.id;
        // A task fire or an eval capture runs in no conversation: a fire's runs record the task run, a
        // capture's record neither, and never a chat picked by recency.
        var parentTaskRunId = ToolContext.taskRunId();
        var noParentChat = ToolContext.noParentChat();
        var parentConv = noParentChat ? null
                : Tx.run(() -> SubagentChildBootstrap.resolveParentConversation(parentAgentId));
        if (parentConv == null && !noParentChat) {
            return "Error: Could not resolve a parent conversation for agent '%s'."
                    .formatted(parentAgent.name);
        }
        final var parentConvIdFinal = parentConv == null ? null : parentConv.id;
        // JF-339: asked before any row is written, so a decline, a lapse or Stop leaves nothing behind. The checks
        // above run again on approval: the turn's other calls ran while the operator read the request.
        JclawEditApprovals.Approval approval = null;
        if (editsJclaw) {
            switch (JclawEditApprovals.ask(parentAgent, parsed.resolvedTask())) {
                case JclawEditApprovals.NotStarted(var text) -> { return text; }
                case JclawEditApprovals.Approval approved -> approval = approved;
            }
            var failed = approval.recheck(parentAgent, args);
            if (failed != null) return failed;
        }

        var staged = SubagentAttachments.stage(parentAgent, parsed.resolvedTask(), attachments.files());
        if (staged.error() != null) return staged.error();
        var message = staged.message();
        ChildSetup.@Nullable Ready ready = null;
        try {
            switch (setUpChild(args, parentAgent, parentConv, parentTaskRunId, parsed, approval)) {
                case ChildSetup.NotStarted(var text) -> { return text; }
                case ChildSetup.Ready written -> ready = written;
            }
        } finally {
            if (ready == null) message.discardFiles();
        }
        var runId = ready.runId();

        final boolean inlineMode = MODE_INLINE.equals(parsed.resolvedMode());
        if (inlineMode && parentConvIdFinal != null
                && !SubagentResponses.writeInlineStartMarker(parentConvIdFinal, runId, parsed.label(), parsed.resolvedTask())) {
            SubagentRegistry.kill(runId, PARENT_STOPPED_REASON);
            return STOPPED_BEFORE_START;
        }

        boolean acpBridged = SubagentAcpRunner.isAcpRuntime(args);
        var spawn = new Spawn(runId, ready.child(), parentAgent.name, parsed, message, acpBridged, handOffs);
        if (parsed.asyncRequested()) return dispatchAsync(spawn, parentConv);
        var note = inlineRanAsSession ? INLINE_RAN_AS_SESSION : null;
        return runSyncSpawn(spawn, parentConvIdFinal, note, resultExtras);
    }

    /**
     * Why {@link #spawnOne} starts no child, decided before it writes anything; null when it may go on. A cap refusal
     * reads {@code refusalPrefix} followed by the reason.
     */
    private static @Nullable String refusalBeforeSpawn(JsonObject args, Agent parentAgent, SubagentSpawnArgs parsed,
                                                       boolean editsJclaw, String refusalPrefix) {
        // JCLAW-499: validate the runtime (native | acp) before any DB work.
        var acpError = SubagentAcpRunner.acpRuntimeError(args, parentAgent);
        if (acpError != null) return acpError;
        if (editsJclaw) {
            var unasked = JclawEditApprovals.refusalHere(parentAgent, parsed.resolvedTask());
            if (unasked != null) return unasked;
        }

        // JCLAW-266: enforce recursion caps before touching the DB. Both checks
        // run inside a Tx so the ancestor walk and the RUNNING-row count see a
        // consistent snapshot. On refusal we emit SUBAGENT_LIMIT_EXCEEDED and
        // return a plain-text error — no SubagentRun row, no child Agent, no
        // child Conversation gets written.
        var refusal = Tx.run(() -> SubagentLimits.enforceRecursionLimits(parentAgent));
        if (refusal != null) {
            EventLogger.recordSubagentLimitExceeded(parentAgent.name, refusal);
            return refusalPrefix + refusal;
        }
        if (insideTransaction(parentAgent)) return INSIDE_TRANSACTION;
        return null;
    }

    /** What {@link #setUpChild} came to: the child's rows written, or the tool's text when none are. */
    private sealed interface ChildSetup {
        record Ready(SubagentChildBootstrap.Bootstrap child, Long runId) implements ChildSetup {}

        record NotStarted(String text) implements ChildSetup {}
    }

    /**
     * Writes the child's agent, conversation and run row, logs the spawn and registers an acp run's harness command.
     * An {@code approval} to edit JClaw's own files learns whether the run row was written.
     */
    private static ChildSetup setUpChild(JsonObject args, Agent parentAgent, @Nullable Conversation parentConv,
                                         @Nullable Long parentTaskRunId, SubagentSpawnArgs parsed,
                                         JclawEditApprovals.@Nullable Approval approval) {
        var parentConvId = parentConv == null ? null : parentConv.id;
        SubagentChildBootstrap.Bootstrap bootstrap;
        Long runId;
        @Nullable String summaryError;
        try {
            var summary = SubagentChildBootstrap.buildInheritSummary(parentAgent, parentConvId, parsed.resolvedContext());
            // The summary can be a model call: a turn stopped meanwhile starts no child and writes no rows.
            if (ToolContext.cancelled()) {
                if (approval != null) approval.failed("the turn was stopped before the run started");
                return new ChildSetup.NotStarted(STOPPED_BEFORE_START);
            }
            bootstrap = SubagentChildBootstrap.bootstrapChildInTx(parentAgent, parentConv, parsed, summary);
            if (bootstrap.error() != null) {
                if (approval != null) approval.failed("JClaw could not set the run up");
                return new ChildSetup.NotStarted(bootstrap.error());
            }
            // Step 3: insert the SubagentRun audit row (RUNNING + startedAt). It commits at once, and is
            // visible to the thread we hand the run to, only because insideTransaction refused a caller
            // holding a transaction: its Tx.run would join that one.
            var recorded = recordRun(args, parentAgent, parentConvId, parentTaskRunId, parsed, bootstrap, approval);
            if (!(recorded instanceof ChildSetup.Ready ready)) return recorded;
            runId = ready.runId();
            if (approval != null) {
                approval.started(runId);
                // The harness's reply is outside content, which readsOutsideContent left unmarked for this call. Marked
                // before the run can start, so no failure once it has run leaves the conversation free to ask again.
                if (parentConvId != null) ConversationService.noteReadOutsideContent(parentConvId);
            }
            summaryError = summary.errorReason();
        } catch (RuntimeException e) {
            if (approval != null) approval.failed("JClaw could not set the run up");
            throw e;
        }
        var childAgentName = bootstrap.childAgentName();
        var runIdStr = String.valueOf(runId);
        EventLogger.recordSubagentSpawn(
                parentAgent.name, childAgentName,
                runIdStr, parsed.resolvedMode(), parsed.resolvedContext());

        // JCLAW-499: register the external-harness command for this run when
        // runtime=acp (validated in refusalBeforeSpawn); executeChildRun consumes it.
        if (SubagentAcpRunner.isAcpRuntime(args)) {
            var launch = SubagentAcpRunner.resolveAcpLaunch(args);
            SubagentAcpRunner.ACP_RUNS.put(runId,
                    approval != null ? launch.approvedToEditJclaw(approval.fence()) : launch);
        }

        // JCLAW-268: surface inherit-mode summarization failure as a SUBAGENT_ERROR
        // immediately after spawn. The child still runs (degraded to fresh-mode
        // semantics for the parent-context blob; tool-union grant is also
        // skipped, see bootstrapChild). The spawn-time event makes the
        // degradation auditable; the terminal event below covers the run
        // itself once it finishes.
        if (summaryError != null) {
            EventLogger.recordSubagentError(
                    parentAgent.name, childAgentName,
                    runIdStr, parsed.resolvedMode(), parsed.resolvedContext(), summaryError);
        }
        return new ChildSetup.Ready(bootstrap, runId);
    }

    /** A child whose run row is written, on its way to running. */
    private record Spawn(Long runId, SubagentChildBootstrap.Bootstrap child, String parentAgentName,
                         SubagentSpawnArgs parsed, ChildMessage message, boolean acpBridged,
                         @Nullable AtomicInteger handOffs) {}

    /**
     * JCLAW-270: an async request dispatches the run to a background VT and returns at once with
     * {run_id, conversation_id, status: RUNNING}; the VT runs the same AgentRunner.run as the synchronous
     * path and posts an announce into the parent conversation when it ends. Async + inline was rejected up
     * top, so this is always session mode, and a request that cannot get a background run runs in the
     * foreground with a note saying why.
     */
    private static String dispatchAsync(Spawn spawn, @Nullable Conversation parentConv) {
        var runId = spawn.runId();
        var child = spawn.child();
        var parentAgentName = spawn.parentAgentName();
        var parsed = spawn.parsed();
        var runIdStr = String.valueOf(runId);
        // JCLAW-497: a task fire has no persistent conversation to resume into,
        // so the announce/resume model can't deliver there. Use a block-await
        // handoff instead — dispatch the child (parallel) and let subagent_yield
        // collect its result inline. Chat keeps the announce/resume path.
        if (parentConv == null) {
            return SubagentAsyncRunner.launchAsyncSpawnForTask(runId, child.childAgentId(), child.childConvId(),
                    parentAgentName, parsed, spawn.message(), runIdStr);
        }
        // JF-168: nothing resumes a subagent's turn, so a background result there would reach no one.
        if (SubagentRegistry.inSubagentTurn()) {
            return runSyncSpawn(spawn, parentConv.id, ASYNC_RAN_IN_FOREGROUND_IN_SUBAGENT, Map.of());
        }
        // JCLAW-1604: an announce reaches the chat unedited, so only a chat the owner reads alone gets one.
        if (DangerousActionGate.ownerReadsAlone(parentConv)) {
            return SubagentAsyncRunner.launchAsyncSpawn(runId, child.childAgentId(), child.childConvId(), parentConv.id,
                    parentAgentName, parsed, spawn.message(), runIdStr);
        }
        return runSyncSpawn(spawn, parentConv.id, ASYNC_RAN_IN_FOREGROUND, Map.of());
    }

    private static String runSyncSpawn(Spawn spawn, @Nullable Long parentConvId, @Nullable String note,
                                       Map<String, Object> resultExtras) {
        var runId = spawn.runId();
        var child = spawn.child();
        var parsed = spawn.parsed();
        var acpBridged = spawn.acpBridged();
        var runIdStr = String.valueOf(runId);
        var childConvId = child.childConvId();
        final boolean inlineMode = MODE_INLINE.equals(parsed.resolvedMode());
        // Step 4: synchronous AgentRunner.run on a VT so we can enforce the
        // idle and ceiling budgets.
        // JCLAW-661: for an acp coding run, bridge the turn that spawned it to this
        // run so the harness's live steps stream into it: through its chat stream
        // tab's callbacks when one holds it, else straight to the conversation's
        // watchers (JF-202). Always unbind in the finally so a finished run can't
        // leak callbacks.
        if (acpBridged) SubagentChatBridge.bindChatCallbacksToRun(runId);
        SyncRunOutcome runOutcome;
        try {
            runOutcome = SubagentSyncRunner.runChildSynchronously(runId, child.childAgentId(), childConvId,
                    spawn.message(), parsed.timeoutSeconds(), inlineMode, spawn.handOffs());
        } finally {
            if (acpBridged) SubagentChatBridge.clearRunCallbacks(runId);
        }

        // Step 5: write the terminal SubagentRun update in its own short Tx.
        if (!runOutcome.killedByOperator()) {
            SubagentRunStore.persistTerminalRun(runId, runOutcome.terminalStatus(), runOutcome.terminalOutcome());
        }

        // JCLAW-267: inline-mode boundary-end marker. Skipped on kill (see
        // writeInlineEndMarker javadoc for the double-render rationale).
        if (inlineMode && parentConvId != null && !runOutcome.killedByOperator()) {
            SubagentResponses.writeInlineEndMarker(parentConvId, runId, runOutcome.terminalStatus(),
                    runOutcome.reply(), runOutcome.replyTruncated());
        }

        // Step 6: emit the terminal lifecycle event. JCLAW-291: kill path
        // already emitted SUBAGENT_KILL — don't duplicate as SUBAGENT_ERROR.
        if (!runOutcome.killedByOperator()) {
            SubagentResponses.emitTerminalEvent(spawn.parentAgentName(), child.childAgentName(), runIdStr,
                    parsed.resolvedMode(), parsed.resolvedContext(),
                    runOutcome.terminalStatus(), runOutcome.errorReason());
        }

        // Tool return — the LLM will see this JSON string.
        var payload = new LinkedHashMap<String, Object>();
        payload.put(FIELD_RUN_ID, runIdStr);
        payload.put(FIELD_CONVERSATION_ID, String.valueOf(childConvId));
        payload.put(FIELD_REPLY, runOutcome.reply());
        payload.put(FIELD_STATUS, runOutcome.terminalStatus().name());
        var failure = runOutcome.failure();
        if (failure != null) payload.put(FIELD_ERROR, failure);
        if (note != null) payload.put(FIELD_NOTE, note);
        // JCLAW-291: hint to the parent LLM that the child's reply was cut
        // off — useful when the parent decides whether to re-summarize or
        // to surface the truncation to the user.
        if (runOutcome.replyTruncated()) payload.put(FIELD_TRUNCATED, Boolean.TRUE);
        payload.putAll(resultExtras);
        return GsonHolder.GSON.toJson(payload, Map.class);
    }

    /**
     * JCLAW-498: batch async fan-out. Spawn one async child per entry in
     * {@code tasks[]} concurrently (each on its own VT), returning the run_ids
     * immediately so the parent can keep working and later collect them all with
     * one subagent_yield (runIds / all). Works in chat and task fires alike — the
     * children are detached (no announce/resume), collected via block-await.
     */
    private static String executeBatch(JsonObject args, Agent parentAgent) {
        var tasksEl = args.get(ARG_TASKS);
        if (!tasksEl.isJsonArray() || tasksEl.getAsJsonArray().isEmpty()) {
            return "Error: 'tasks' must be a non-empty array of task strings or {task, label, attachments} objects.";
        }
        // Batch is inherently async + session-scoped; inline has no batch semantics.
        var rawMode = SubagentSpawnArgs.optString(args, "mode");
        var mode = (rawMode == null || rawMode.isBlank()) ? DEFAULT_MODE : rawMode.toLowerCase(Locale.ROOT);
        // JCLAW-809: enforce the same ALLOWED_MODES check the single-spawn path
        // applies, so a mode typo is rejected here instead of silently accepted.
        var rejection = modeRejection(rawMode, mode);
        if (rejection != null) return rejection;
        if (MODE_INLINE.equals(mode)) {
            return "Error: batch 'tasks' is only compatible with mode=\"session\" (inline embeds a single child into the parent transcript).";
        }
        var rawContext = SubagentSpawnArgs.optString(args, ARG_CONTEXT);
        var context = (rawContext == null || rawContext.isBlank()) ? DEFAULT_CONTEXT : rawContext.toLowerCase(Locale.ROOT);
        if (!ALLOWED_CONTEXTS.contains(context)) {
            return "Error: 'context' must be one of " + ALLOWED_CONTEXTS + ".";
        }
        var timeoutSeconds = SubagentSpawnArgs.timeoutSeconds(args);
        // JCLAW-499: runtime validation (native | acp) + resolved harness command,
        // applied to every child of the fan-out.
        var acpError = SubagentAcpRunner.acpRuntimeError(args, parentAgent);
        if (acpError != null) return acpError;
        if (SubagentAcpRunner.asksToEditJclaw(args)) {
            return "Error: '" + ARG_EDIT_JCLAW + "' asks the operator about one coding run, so pass a single 'task', "
                    + "not 'tasks'.";
        }
        final var acpLaunch = SubagentAcpRunner.isAcpRuntime(args) ? SubagentAcpRunner.resolveAcpLaunch(args) : null;

        var shared = SubagentAttachments.named(args);
        if (shared.error() != null) return shared.error();
        var specs = new ArrayList<BatchTaskSpec>();
        for (var el : tasksEl.getAsJsonArray()) {
            if (el.isJsonPrimitive()) {
                var t = el.getAsString();
                if (t.isBlank()) return "Error: each 'tasks' entry must be a non-blank task.";
                specs.add(new BatchTaskSpec(t, null, shared.files()));
            } else if (el.isJsonObject()) {
                var o = el.getAsJsonObject();
                var t = SubagentSpawnArgs.optString(o, "task");
                if (t == null || t.isBlank()) return "Error: each 'tasks' object must have a non-blank 'task'.";
                var own = namesValue(o, SubagentAttachments.ARG_ATTACHMENTS) ? SubagentAttachments.named(o) : shared;
                if (own.error() != null) return own.error();
                specs.add(new BatchTaskSpec(t, SubagentSpawnArgs.optString(o, FIELD_LABEL), own.files()));
            } else {
                return "Error: each 'tasks' entry must be a string or an object.";
            }
        }

        for (var spec : specs) {
            var undeliverable = SubagentAttachments.refusal(spec.attachments(), mode, acpLaunch != null);
            if (undeliverable != null) return undeliverable;
        }

        // Breadth cap for the whole fan-out (running + N must fit).
        final int n = specs.size();
        var refusal = Tx.run(() -> SubagentLimits.enforceRecursionLimits(parentAgent, n));
        if (refusal != null) {
            EventLogger.recordSubagentLimitExceeded(parentAgent.name, refusal);
            return SPAWN_REFUSED + refusal;
        }
        if (insideTransaction(parentAgent)) return INSIDE_TRANSACTION;

        final var parentAgentId = parentAgent.id;
        final var parentTaskRunId = ToolContext.taskRunId();
        final var noParentChat = ToolContext.noParentChat();
        var parentConv = noParentChat ? null
                : Tx.run(() -> SubagentChildBootstrap.resolveParentConversation(parentAgentId));
        if (parentConv == null && !noParentChat) {
            return "Error: Could not resolve a parent conversation for agent '%s'.".formatted(parentAgent.name);
        }
        // All of them before any child starts: one that cannot be delivered refuses the whole call, as a bad 'task' does.
        var children = new ArrayList<BatchChild>();
        for (var spec : specs) {
            var staged = SubagentAttachments.stage(parentAgent, spec.task(), spec.attachments());
            if (staged.error() != null) {
                children.forEach(child -> child.message().discardFiles());
                return staged.error();
            }
            children.add(new BatchChild(staged.message(), spec.label()));
        }
        final var parentConvIdFinal = parentConv == null ? null : parentConv.id;
        final var scopeKey = SubagentAsyncRunner.currentScopeKey();
        final var fMode = mode;
        final var fContext = context;
        final var fTimeout = timeoutSeconds;

        // JCLAW-503: every child of the fan-out shares the same parent conversation
        // and context, so the inherit parent-context summary is identical for all of
        // them. Compute it ONCE here instead of re-running the summarizer LLM call per
        // child inside the loop. NONE in fresh mode (no LLM call); a summarization
        // failure degrades the whole batch to fresh, consistently.
        var summary = SubagentChildBootstrap.buildInheritSummary(parentAgent, parentConvIdFinal, fContext);

        var runIds = new ArrayList<String>();
        var failures = new LinkedHashMap<String, String>();
        for (var child : children) {
            var message = child.message();
            var perArgs = SubagentSpawnArgs.batchChild(args, message.task(), child.label(),
                    fMode, fContext, fTimeout);
            var bootstrap = SubagentChildBootstrap.bootstrapChildInTx(parentAgent, parentConv, perArgs, summary);
            var setupError = bootstrap.error();
            if (setupError != null) {
                // JCLAW-823: don't silently drop a child whose bootstrap failed.
                // Record the reason against its task so the parent LLM sees which
                // spawns were skipped and why, and emit an auditable event per skip
                // (no child/run id yet — bootstrap never got that far).
                skipChild(failures, message, parentAgent.name, null, fMode, fContext, setupError);
                continue; // the rest of the fan-out still runs
            }
            Long runId;
            try {
                runId = SubagentRunStore.insertSubagentRun(parentAgentId, bootstrap.childAgentId(),
                        parentConvIdFinal, parentTaskRunId, bootstrap.childConvId(), child.label(), acpLaunch != null);
            } catch (SubagentRunStore.RunNotRecorded e) {
                discardChild(parentAgent.name, bootstrap, true, parentConvIdFinal);
                skipChild(failures, message, parentAgent.name, bootstrap.childAgentName(), fMode, fContext,
                        setupRefusal(ChildSetupStep.RUN.action, e.failure));
                continue;
            }
            EventLogger.recordSubagentSpawn(parentAgent.name, bootstrap.childAgentName(),
                    String.valueOf(runId), fMode, fContext);
            if (acpLaunch != null) {
                SubagentAcpRunner.ACP_RUNS.put(runId, acpLaunch);
            }
            SubagentAsyncRunner.dispatchDetachedAsync(runId, bootstrap.childAgentId(), bootstrap.childConvId(),
                    parentAgent.name, fMode, fContext, fTimeout, message, scopeKey);
            runIds.add(String.valueOf(runId));
        }
        var payload = new LinkedHashMap<String, Object>();
        payload.put("run_ids", runIds);
        payload.put("count", runIds.size());
        payload.put(FIELD_STATUS, SubagentRun.Status.RUNNING.name());
        // JCLAW-823: surface bootstrap-skipped children (task -> reason) so the
        // parent LLM can retry or report them instead of assuming all N launched.
        if (!failures.isEmpty()) {
            payload.put("skipped", failures);
            payload.put("skipped_count", failures.size());
        }
        payload.put("hint", "children run in parallel; collect them all with one subagent_yield using runIds (or all=true)");
        return GsonHolder.GSON.toJson(payload, Map.class);
    }

    private static void skipChild(Map<String, String> failures, ChildMessage message, String parentAgentName,
                                  @Nullable String childAgentName, String mode, String context, String reason) {
        message.discardFiles();
        failures.put(message.task(), reason);
        EventLogger.recordSubagentError(parentAgentName, childAgentName, null, mode, context, reason);
    }

    /** The child's run row, or, when its transaction fails, the refusal once the child's other rows are discarded. */
    private static ChildSetup recordRun(JsonObject args, Agent parentAgent, @Nullable Long parentConvId,
                                        @Nullable Long parentTaskRunId, SubagentSpawnArgs parsed,
                                        SubagentChildBootstrap.Bootstrap bootstrap,
                                        JclawEditApprovals.@Nullable Approval approval) {
        try {
            return new ChildSetup.Ready(bootstrap, SubagentRunStore.insertSubagentRun(parentAgent.id,
                    bootstrap.childAgentId(), parentConvId, parentTaskRunId, bootstrap.childConvId(), parsed.label(),
                    SubagentAcpRunner.isAcpRuntime(args)));
        } catch (SubagentRunStore.RunNotRecorded e) {
            discardChild(parentAgent.name, bootstrap, parsed.requestedAgentId() == null, parentConvId);
            if (approval != null) approval.failed("JClaw could not set the run up");
            return new ChildSetup.NotStarted(setupRefusal(ChildSetupStep.RUN.action, e.failure));
        }
    }

    /**
     * Deletes, in a transaction of its own, what a spawn whose run row failed to record had committed: the child agent
     * it created ({@code agentIsNew}), whose cascade takes the child's conversation, or for an {@code agent_spawn}
     * hand-off only the hand-off conversation, never the operator's agent. A failed delete is logged and leaves them.
     */
    private static void discardChild(String parentAgentName, SubagentChildBootstrap.Bootstrap child, boolean agentIsNew,
                                     @Nullable Long parentConvId) {
        var agentId = child.childAgentId();
        var convId = child.childConvId();
        try {
            Tx.run(() -> {
                if (takeOneForTest(discardsToFailForTest)) failInDatabaseForTest();
                if (agentIsNew) {
                    Agent agent = agentId == null ? null : Agent.findById(agentId);
                    if (agent != null && agent.parentAgent != null) AgentService.delete(agent);
                } else if (convId != null && !convId.equals(parentConvId)) {
                    // An inline run's conversation is the parent chat, which stays (subagents.md).
                    ConversationDeletionCascade.deleteByIds(List.of(convId));
                }
            });
        } catch (RuntimeException e) {
            var left = agentIsNew ? "Child agent '%s' (id %s)".formatted(child.childAgentName(), agentId)
                    : "Hand-off conversation %s with agent '%s'".formatted(convId, child.childAgentName());
            EventLogger.warn(SUBAGENT_CHANNEL, parentAgentName, null,
                    left + " stays: its run failed to record, and deleting it failed: " + e.getMessage());
        }
    }

    /** True, with a warning, when the calling thread holds a transaction: the spawn's rows would join it, and
     *  the child's thread cannot read them before it commits (JF-163). */
    private static boolean insideTransaction(Agent parentAgent) {
        if (!JPA.isInsideTransaction()) return false;
        EventLogger.warn(SUBAGENT_CHANNEL, parentAgent.name, null,
                "Refused subagent_spawn: this turn runs inside an uncommitted database transaction, which a subagent "
                        + "on another thread cannot read. Whatever runs the turn must not hold a transaction across it.");
        return true;
    }

    /** JCLAW-498: one entry of a batch fan-out. */
    private record BatchTaskSpec(String task, @Nullable String label, List<String> attachments) {}

    /** A {@link BatchTaskSpec} with its files staged, on its way to being set up. */
    private record BatchChild(ChildMessage message, @Nullable String label) {}

    /**
     * JCLAW-809: reject a spawn mode that is not in {@link #ALLOWED_MODES},
     * returning the rejection message (identical in format to the single-spawn
     * {@code SubagentSpawnArgs.parse} path) or {@code null} when the normalized
     * mode is allowed. {@code requestedMode} is the raw arg, used only for the
     * {@code (got '…')} suffix. Extracted so the single-spawn and batch paths
     * cannot diverge on which modes they accept.
     */
    static @Nullable String modeRejection(@Nullable String requestedMode, String normalizedMode) {
        if (!ALLOWED_MODES.contains(normalizedMode)) {
            return "Error: 'mode' must be one of " + ALLOWED_MODES
                    + GOT_LITERAL + requestedMode + "').";
        }
        return null;
    }

    /** Result of the synchronous child run + idle await. Public for
     *  {@code SubagentSpawnToolTest} (default package), which inspects the
     *  terminal status from {@link #awaitFuture}. */
    public record SyncRunOutcome(
            String reply, SubagentRun.Status terminalStatus,
            String terminalOutcome, @Nullable String errorReason,
            boolean killedByOperator, boolean replyTruncated) {

        /** Why the run did not complete, for the parent's tool result; null when it completed. */
        public @Nullable String failure() {
            return terminalStatus == SubagentRun.Status.COMPLETED ? null : terminalOutcome;
        }
    }

    /** Resolved (provider, modelId) pair for a spawned subagent. */
    public record SubagentModel(@Nullable String provider, @Nullable String modelId) {}

    /**
     * JCLAW-422: resolve the model a session subagent runs on. Public facade
     * delegator over {@link SubagentChildBootstrap#resolveSubagentModel} for
     * {@code SubagentSpawnToolTest}.
     */
    public static SubagentModel resolveSubagentModel(@Nullable Conversation parentConv, Agent childAgent,
                                                     String overrideProvider, String overrideId) {
        return SubagentChildBootstrap.resolveSubagentModel(parentConv, childAgent, overrideProvider, overrideId);
    }

    /**
     * JCLAW-424: await the child future on an IDLE-timeout model. Public facade
     * delegator over {@link SubagentSyncRunner#awaitFuture} for
     * {@code SubagentSpawnToolTest} (default package).
     */
    public static SyncRunOutcome awaitFuture(
            CompletableFuture<AgentRunner.RunResult> future,
            int idleBudgetSeconds, int ceilingSeconds, Long runId) {
        return SubagentSyncRunner.awaitFuture(future, idleBudgetSeconds, ceilingSeconds, runId);
    }

    /**
     * Test seam: how long a run that spent a budget gets to stop; null puts the shipped 3 s back. Process-wide, since an
     * async run is awaited on a thread of its own.
     */
    public static void setStopGraceForTest(@Nullable Duration grace) {
        SubagentSyncRunner.setStopGraceForTest(grace);
    }

    /**
     * JCLAW-270: async-spawn body. Public facade delegator over
     * {@link SubagentAsyncRunner#runAsyncAndAnnounce}; kept on the facade because
     * {@code SubagentSpawnToolTest} and {@code SubagentYieldToolTest} drive it
     * directly.
     */
    public static void runAsyncAndAnnounce(Long runId, Long childAgentId, Long childConvId,
                                           Long parentConvId, String parentAgentName,
                                           String mode, String context, String label,
                                           int timeoutSeconds, String task) {
        SubagentAsyncRunner.runAsyncAndAnnounce(runId, childAgentId, childConvId, parentConvId,
                parentAgentName, mode, context, label, timeoutSeconds, task);
    }

    /**
     * JCLAW-497: block-await ONE async subagent's outcome. Facade delegator for
     * {@link SubagentYieldTool}.
     */
    public static String awaitAsyncOutcome(Long runId) {
        return SubagentAsyncRunner.awaitAsyncOutcome(runId);
    }

    /**
     * JCLAW-498: block-await MANY async subagents. Facade delegator for
     * {@link SubagentYieldTool}.
     */
    public static String awaitAsyncOutcomes(List<Long> runIds) {
        return SubagentAsyncRunner.awaitAsyncOutcomes(runIds);
    }

    /** JCLAW-498: the outstanding async-child runIds for the current scope. Facade
     *  delegator for {@link SubagentYieldTool} (all=true). */
    public static List<Long> outstandingForCurrentScope() {
        return SubagentAsyncRunner.outstandingForCurrentScope();
    }

    /** JCLAW-661: register the open chat turn's streaming callbacks under its
     *  conversation id. Facade delegator for {@link controllers.ApiChatController}. */
    public static void registerChatCallbacks(@Nullable Long conversationId, AgentRunner.@Nullable StreamingCallbacks cb) {
        SubagentChatBridge.registerChatCallbacks(conversationId, cb);
    }

    /** JCLAW-661: drop the chat-turn callbacks for a conversation (turn closed).
     *  Facade delegator for {@link controllers.ApiChatController}. */
    public static void unregisterChatCallbacks(@Nullable Long conversationId, AgentRunner.@Nullable StreamingCallbacks cb) {
        SubagentChatBridge.unregisterChatCallbacks(conversationId, cb);
    }

    /** Test seam: the chat-turn callbacks registered for {@code conversationId}, or null. */
    public static AgentRunner.@Nullable StreamingCallbacks chatCallbacksForTest(Long conversationId) {
        return SubagentChatBridge.chatCallbacks(conversationId);
    }

    /** Test seam: {@link SubagentChatBridge#relayActivity} at the test's own interval. */
    public static Future<?> relayActivityForTest(List<Long> runIds, Duration every) {
        return SubagentChatBridge.relayActivity(runIds, every);
    }

    /**
     * JCLAW-670: append the permission flags — the operator's
     * {@link #ACP_PERMISSION_ARGS_KEY} when set ({@code none} = none at all),
     * the adapter's conservative {@code defaultPermissionArgs()} otherwise.
     */
    public static List<String> withPermissionArgs(HarnessAdapter adapter, List<String> argv) {
        var configured = ConfigService.get(ACP_PERMISSION_ARGS_KEY);
        List<String> extra;
        if (configured != null && !configured.isBlank()) {
            extra = "none".equalsIgnoreCase(configured.strip())
                    ? List.of()
                    : List.of(configured.strip().split("\\s+"));
        } else {
            extra = adapter.defaultPermissionArgs();
        }
        if (extra.isEmpty()) return argv;
        var out = new ArrayList<String>(argv.size() + extra.size());
        out.addAll(argv);
        out.addAll(extra);
        return List.copyOf(out);
    }

    /** JCLAW-666: deterministic filename-safe session slug from the task text —
     *  lowercased, non-alphanumerics collapsed to single dashes, bounded, with
     *  a fixed fallback for tasks that normalize to nothing. */
    public static String codingSlug(String task) {
        if (task == null) return SLUG_FALLBACK;
        var normalized = task.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        var slug = trimDashes(normalized);
        if (slug.length() > 40) {
            slug = trimDashes(slug.substring(0, 40));
        }
        return slug.isEmpty() ? SLUG_FALLBACK : slug;
    }

    /** Strip leading/trailing '-' — a linear char-index trim (no regex, so no
     *  ReDoS surface). */
    private static String trimDashes(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && s.charAt(start) == '-') start++;
        while (end > start && s.charAt(end - 1) == '-') end--;
        return s.substring(start, end);
    }

    /** Shared blank-check used by the spawn collaborators. */
    static boolean notBlank(@Nullable String s) {
        return s != null && !s.isBlank();
    }
}
