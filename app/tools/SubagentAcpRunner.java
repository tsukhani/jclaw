package tools;

import agents.AgentRunner;
import agents.DangerousActionGate;
import com.agentclientprotocol.sdk.client.AcpClient;
import com.agentclientprotocol.sdk.client.AcpSyncClient;
import com.agentclientprotocol.sdk.client.transport.AgentParameters;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import llm.ProviderRegistry;
import mcp.LoosenedServerPrograms;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import services.AcpCapabilityCatalog;
import services.CodingRunFolders;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.SubagentRegistry;
import services.Tx;
import services.WorkspaceFiles;
import utils.ChannelOriginTrust;
import utils.GsonHolder;
import utils.ProcessTree;
import utils.RetryScheduler;
import utils.SubprocessEnv;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * JCLAW-677 / JCLAW-499: external-harness ({@code runtime=acp}) integration.
 * Runtime validation, the per-run harness command registry, channel-approval
 * gating, workdir resolution, and the batch / streaming / rpc launch +
 * line-parse machinery. The native {@link AgentRunner} path also flows through
 * {@link #executeChildRun}.
 */
final class SubagentAcpRunner {

    private static final String NO_OUTPUT = "(no output)";
    private static final String ACP_EXIT_MSG = "ACP harness exited %d: %s";
    private static final Duration EXIT_AFTER_FAILED_WRITE = Duration.ofSeconds(2);
    private static final int ACP_MAX_OUTPUT_BYTES = 400_000;

    /** Under the shortest idle limit a spawn can ask for, one second. */
    private static final long BATCH_ACTIVITY_MS = 500;
    private static final String ACP_UNREADABLE_MSG = "JClaw could not read the coding harness's output: ";
    private static final String ACP_OVERRUN_MSG =
            "ACP harness printed more than %,d bytes and was killed.".formatted(ACP_MAX_OUTPUT_BYTES);
    private static final String ACP_CUT_NOTE =
            "\n\n[Output truncated: the harness printed more than %1$,d bytes, and only the first %1$,d are kept.]"
                    .formatted(ACP_MAX_OUTPUT_BYTES);

    // Recognized harness ids. "pi"/"claude" have dedicated streaming adapters;
    // the others are valid ids without a dedicated adapter yet and run via the
    // batch/generic path until a bespoke adapter lands. An id outside this set
    // refuses the spawn (JCLAW-659). "generic" is the default.
    private static final Set<String> ACP_HARNESS_IDS =
            Set.of("pi", "claude", "codex", "gemini", "opencode", "antigravity",
                    SubagentSpawnTool.DEFAULT_ACP_HARNESS);

    /** JCLAW-499: the per-spawn external-harness launch for a run, set when
     *  runtime=acp, consumed once by {@link #executeChildRun}. */
    static final ConcurrentHashMap<Long, AcpLaunch> ACP_RUNS = new ConcurrentHashMap<>();

    /** What a {@code runtime=acp} spawn resolved at validation time: the operator's harness
     *  command, when one applies the provider/model the harness is pinned to and the effort level it
     *  runs at, and, for a run the operator approved to edit JClaw's own files (JF-339), the fence
     *  the request showed them. */
    record AcpLaunch(List<String> command, @Nullable HarnessModel model, @Nullable String effort, @Nullable String folder,
                     HarnessSandbox.@Nullable JclawEditFence approvedFence) {

        /** This launch once the operator has approved {@code fence} in the web chat; nothing else sets one. */
        AcpLaunch approvedToEditJclaw(HarnessSandbox.JclawEditFence fence) {
            return new AcpLaunch(command, model, effort, folder, fence);
        }
    }

    /** A harness's start: its argv, and the whole environment the process starts with. */
    record Launch(List<String> argv, Map<String, String> environment) {}

    /**
     * Where a run's harness works, and the sandbox it starts in: for a run the operator approved to edit JClaw's own
     * files, {@link HarnessSandbox#wrapJclawEdit} around the checkout, or {@link HarnessSandbox#wrapCodingRunFence} in
     * it where the approved fence is a developer's (JF-1248); for one {@code subagent.acp.sandbox} confines, that sandbox
     * around its own folder; and for any other, {@link HarnessSandbox#wrapCodingRunFence}, never unconfined (JF-1241).
     *
     * @param folder      the folder, by its path before any link in it was followed too ({@link CodingRunFolders#asNamed})
     * @param runnerFiles where the run's runners keep their caches while a loosened MCP server's are locked: a folder in
     *                    its own that goes when it ends ({@link CodingRunFolders#runCaches}), or for a developer's run in
     *                    the checkout, its agent's workspace, so none lands there.
     *                    Asked only then, since it throws where JClaw refuses that workspace
     * @param opened      the run's own folder, or null for an approved edit, which works in the checkout
     */
    private record Workplace(HarnessSandbox.RunFolder folder, HarnessSandbox.@Nullable JclawEditFence jclawEdit,
                             Supplier<Path> runnerFiles, CodingRunFolders.@Nullable Folder opened) {

        File dir() {
            return folder.dir();
        }

        /**
         * {@code argv} in this run's sandbox, with the secret-filtered host environment and {@code environment} on top.
         * A refused run keeps no folder that was made for it (JF-1545).
         *
         * @throws HarnessSandbox.SandboxUnavailableException when the run's sandbox cannot start here
         * @throws WorkspaceFiles.WorkspaceRefusedException   when its runners' caches would go in a workspace JClaw refuses
         */
        Launch confine(List<String> argv, HarnessAdapter adapter, Long runId, @Nullable Map<String, String> environment) {
            try {
                return confined(argv, adapter, runId, environment);
            } catch (HarnessSandbox.SandboxUnavailableException e) {
                if (opened != null && opened.removeMade()) recordWorkdir(runId, null);
                throw e;
            }
        }

        /** Once the run has ended, however it did: its caches are no use to a later one, which gets its own (JF-1854). */
        void removeCaches(Long runId) {
            if (opened != null) CodingRunFolders.removeRunCaches(opened.dir(), runId);
        }

        private Launch confined(List<String> argv, HarnessAdapter adapter, Long runId,
                                @Nullable Map<String, String> environment) {
            var whole = new LinkedHashMap<>(SubprocessEnv.filteredHostEnv());
            if (environment != null) whole.putAll(environment);
            if (jclawEdit != null && !jclawEdit.developer()) {
                return new Launch(HarnessSandbox.wrapJclawEdit(argv, jclawEdit, adapter.sandboxAllowances()), whole);
            }
            if (jclawEdit == null) {
                var trusted = sandboxTrustedOrigin(runId);
                if (HarnessSandbox.confines(HarnessSandbox.ACP_SANDBOX_KEY, trusted)) {
                    return new Launch(HarnessSandbox.wrapCodingRun(argv, folder, adapter, trusted), whole);
                }
            }
            var programs = LoosenedServerPrograms.current();
            // The fence locks the operator's caches a loosened MCP server starts from, so the run's runners get their own.
            if (programs.ownCaches()) whole.putAll(ShellExecTool.fencedRunnerFiles(runnerFiles.get()));
            var fenced = HarnessSandbox.wrapCodingRunFence(argv, WorkspaceFiles.workspaceRoot().toFile(), whole, programs);
            return new Launch(fenced.argv(), fenced.environment());
        }

        /** JCLAW-709: a coding run is "trusted" for sandbox purposes only when its origin is
         *  the operator's own web chat or voice mode — the same boundary {@link #enforceChannelApproval}
         *  uses. JCLAW-1021: a parentless run records no origin, and an unrecorded origin is
         *  not the operator, so the untrusted-only sandbox mode
         *  ({@code subagent.acp.sandbox=untrusted}) confines it too. */
        private static boolean sandboxTrustedOrigin(Long runId) {
            return ChannelOriginTrust.isOperatorOrigin(
                    DangerousActionGate.effectiveOrigin(parentConversationId(runId)));
        }
    }

    /** Reply text a run has streamed since its last non-token event. Tokens reach the chat
     *  one by one (Rail A); the monitor and the transcript get the block as one {@code
     *  token} event when a non-token event or the run's end closes it (JCLAW-662 replay
     *  otherwise held one row per token — 73 rows for a two-line reply). */
    private static final ConcurrentHashMap<Long, TokenBlock> PENDING_TOKENS = new ConcurrentHashMap<>();

    private static final class TokenBlock {
        private final int firstSeq;
        private final StringBuilder text = new StringBuilder();

        private TokenBlock(int firstSeq) {
            this.firstSeq = firstSeq;
        }
    }

    /** JCLAW-659: harness-id → adapter registry: {@code pi} (streaming JSONL), {@code claude}
     *  (streaming NDJSON) and {@code generic} (line-tail). */
    private static final Map<String, HarnessAdapter> HARNESS_ADAPTERS = new ConcurrentHashMap<>();

    static {
        registerAdapter("pi", new PiAdapter());
        registerAdapter("claude", new ClaudeAdapter());
        registerAdapter(SubagentSpawnTool.DEFAULT_ACP_HARNESS, new GenericAdapter());
    }

    private SubagentAcpRunner() {}

    /** JCLAW-660: folds a harness event stream into a single reply — a RESULT
     *  frame wins, else concatenated TOKEN output, else the STEP log. */
    private static final class ReplyAccumulator {
        private final StringBuilder tokens = new StringBuilder();
        private final StringBuilder steps = new StringBuilder();
        private @Nullable String resultText;

        void fold(HarnessEvent ev) {
            switch (ev.kind()) {
                case TOKEN -> tokens.append(ev.text());
                case RESULT -> resultText = ev.text();
                case STEP -> {
                    if (!steps.isEmpty()) steps.append('\n');
                    steps.append(ev.text());
                }
                case TOOL_CALL, THOUGHT, ERROR -> { /* dispatched, but not part of the reply */ }
            }
        }

        String reply() {
            if (resultText != null && !resultText.isBlank()) return resultText;
            if (!tokens.isEmpty()) return tokens.toString();
            return steps.toString();
        }
    }

    /** JCLAW-659: register a harness adapter under a harness id (see
     *  {@link #ACP_HARNESS_IDS}). Only the static block above calls it. */
    static void registerAdapter(String id, HarnessAdapter adapter) {
        HARNESS_ADAPTERS.put(id, adapter);
    }

    /**
     * JCLAW-669: a coding-harness run whose ORIGIN is an unsafe channel (anything
     * but web chat) must be operator-approved before the process launches — an
     * inbound Telegram/Slack message can prompt-inject an agent into spawning
     * arbitrary code execution. Web spawns pass untouched (the pi -p / claude -p
     * uninterrupted contract); Telegram/Slack route through DangerousActionGate;
     * other channels follow tool.approval.offChannelPolicy. Throws on denial.
     *
     * <p>JCLAW-1021: a run with no parent conversation is unrecorded, not trusted, so it
     * goes through the gate as well — which resolves it against the task-fire origin
     * bound by {@link agents.DangerousActionGate#withFireOrigin} when there is one.
     */
    private static void enforceChannelApproval(Long runId, Agent childAgent, String task) {
        // effectiveOrigin, not the parent conversation's channelType directly: a run a task fire
        // starts has no parent conversation, and the fire's origin is what has to judge it.
        var originChannel = DangerousActionGate.effectiveOrigin(parentConversationId(runId));
        if (ChannelOriginTrust.isOperatorOrigin(originChannel)) return;
        var decision = DangerousActionGate.guardHarnessPermission(
                childAgent, parentConversationId(runId), "coding_harness_run", task);
        var approved = decision == DangerousActionGate.Decision.PROCEED;
        dispatchHarnessEvent(runId, new HarnessEvent(
                approved ? HarnessEvent.Kind.STEP : HarnessEvent.Kind.ERROR,
                "channel approval (%s): coding run %s".formatted(
                        originChannel, approved ? "approved" : "denied"),
                null), 0);
        if (!approved) {
            throw new IllegalStateException(
                    ("coding harness run denied: origin channel '%s' requires operator "
                            + "approval and it was not granted").formatted(originChannel));
        }
    }

    /**
     * JCLAW-499: run the child body — the configured external harness
     * ({@code runtime:"acp"}) when an ACP command was registered for this run,
     * otherwise the native {@link AgentRunner}. Shared by the sync and detached
     * dispatch paths so ACP composes with sync, async, and batch fan-out.
     */
    static AgentRunner.RunResult executeChildRun(Long runId, Agent childAgent,
                                                 Conversation childConv, ChildMessage message, boolean inlineMode) {
        var task = message.task();
        var launch = ACP_RUNS.remove(runId);
        if (launch != null) {
            try {
                return runHarness(runId, childAgent, task, launch);
            } catch (RuntimeException e) {
                // JClaw ended the harness because it is itself stopping: the run is left for the next boot to mark, as no
                // turn is to start on a failure now.
                if (EventLogger.isShuttingDown()) new CompletableFuture<Void>().join();
                throw e;
            }
        }
        if (inlineMode) {
            // JCLAW-267: inline runs in the parent Conversation (queue owned), with
            // a ThreadLocal marker stamping every Message AgentRunner persists.
            return ConversationService.withSubagentRunIdMarker(runId,
                    () -> AgentRunner.runInParentConversation(childAgent, childConv, task));
        }
        var result = AgentRunner.run(childAgent, childConv, task, message.files());
        // Stopped before the turn saved its message, it left the files where they were staged.
        if (result.stopped()) message.discardFiles();
        return result;
    }

    private static AgentRunner.RunResult runHarness(Long runId, Agent childAgent, String task, AcpLaunch launch) {
        var harnessId = resolveHarnessId();
        // JCLAW-669: gate an unsafe-origin run before the process launches (see
        // enforceChannelApproval for the per-channel policy).
        enforceChannelApproval(runId, childAgent, task);
        // Stage 2: if the configured harness speaks real ACP (natively or via
        // a detected adapter) over stdio, drive it over the protocol via the
        // acp-core SDK instead of the stdin/stdout wrapper — real streaming +
        // mid-run permission prompts through the gate. Harnesses without a stdio
        // ACP launch fall through to the batch/streaming path below.
        var acpLaunch = AcpCapabilityCatalog.stdioAcpLaunchCommand(harnessId);
        // JCLAW-657 (finding A): scope the harness's cwd to a configured
        // workdir or the child agent's workspace instead of the backend's
        // CWD. This ORGANIZES output; it does not confine the process —
        // containment is JCLAW-669/671 and JF-1241 (channel gating, sandboxing, the coding-run fence).
        // The one run that works in the checkout is one the operator approved
        // to edit JClaw's own files (JF-339), behind the fence they approved or a stricter one.
        var approved = launch.approvedFence();
        var place = approved != null ? jclawEditPlace(runId, approved, childAgent)
                : resolveAcpWorkdir(runId, childAgent, task, launch.folder(),
                        stateOpenedAtStart(() -> acpLaunch != null));
        recordWorkdir(runId, place.dir());
        try {
            return runIn(place, runId, childAgent, task, launch, harnessId, acpLaunch);
        } finally {
            place.removeCaches(runId);
        }
    }

    private static AgentRunner.RunResult runIn(Workplace place, Long runId, Agent childAgent, String task,
                                               AcpLaunch launch, String harnessId, @Nullable String acpLaunch) {
        var acpCommand = launch.command();
        var model = launch.model();
        // The override is bound differently per launch path (see HarnessModelBinding);
        // one transcript step records which model the run actually asked for. Seq -1
        // keeps it ahead of the seq-0 channel-approval step in the monitor's order.
        if (model != null) {
            dispatchHarnessEvent(runId, new HarnessEvent(HarnessEvent.Kind.STEP,
                    HarnessModelBinding.describe(harnessId, model, acpLaunch != null), null), -1);
        }
        var env = HarnessPermissionMode.env(harnessId,
                model == null ? Map.of() : HarnessModelBinding.env(harnessId, model), HarnessSandbox.runsAsRoot());
        var effort = launch.effort();
        var effortArgs = HarnessEffort.launchArgs(harnessId, effort, acpLaunch != null);
        // Over ACP a harness given no launch argument is asked through its session instead.
        if (effort != null && (acpLaunch == null || !effortArgs.isEmpty())) {
            dispatchHarnessEvent(runId, new HarnessEvent(HarnessEvent.Kind.STEP,
                    HarnessEffort.describeLaunch(harnessId, effort, effortArgs), null), -1);
        }
        if (acpLaunch != null) {
            return runAcpSdk(runId, acpLaunch, effortArgs, task, childAgent, place, launch, env);
        }
        var harnessArgs = concat(HarnessPermissionMode.wrapperArgs(harnessId,
                model == null ? List.of() : HarnessModelBinding.wrapperArgs(harnessId, model)), effortArgs);
        if (HarnessPermissionMode.acpMode(harnessId) != null) {
            dispatchHarnessEvent(runId, new HarnessEvent(HarnessEvent.Kind.STEP, "harness permission mode "
                    + HarnessPermissionMode.CLAUDE_MODE + " (--permission-mode)", null), -1);
        }
        // JCLAW-660: batch stays one-shot; json/rpc stream the harness output
        // line-by-line through the selected adapter.
        var mode = resolveAcpMode();
        if (SubagentSpawnTool.DEFAULT_ACP_MODE.equals(mode)) {
            return runAcpBatch(runId, concat(acpCommand, harnessArgs), task, place, env);
        }
        var adapter = resolveAdapter();
        if (adapter == null) {
            // No adapter registered for the configured harness — degrade to the
            // one-shot batch path rather than fail the run.
            return runAcpBatch(runId, concat(acpCommand, harnessArgs), task, place, env);
        }
        // JCLAW-665: rpc mode against a harness that advertises a bidirectional
        // session routes the harness's mid-run permission requests through the
        // operator approval gate (decision written back on stdin). Strictly
        // capability-gated: any non-bidirectional harness — or json mode — falls
        // back to one-way streaming.
        if ("rpc".equals(mode) && adapter.capabilities().bidirectional()) {
            return runAcpRpc(runId, acpCommand, task, adapter, childAgent, place, harnessArgs, env);
        }
        return runAcpStreaming(acpCommand, task, runId, adapter, place, harnessArgs, env);
    }

    /**
     * JCLAW-657 (finding A), JCLAW-666: resolve the directory the acp harness process runs in —
     * this run's own folder under the parent {@link CodingRunFolders} resolves (the operator's
     * {@link SubagentSpawnTool#ACP_WORKDIR_KEY}, else the child agent's workspace), so a real
     * coding harness, whose file writes are outside JClaw's tool confinement, starts there rather
     * than in the backend's CWD. A spawn that names {@code folder} continues in that one.
     * A folder that cannot be resolved or created fails the run: the harness never falls back
     * to the server's own directory, which on a source install is the JClaw checkout.
     * A run whose sandbox or fence would refuse where the folder leads is refused before it is made.
     */
    private static Workplace resolveAcpWorkdir(Long runId, Agent childAgent, String task, @Nullable String folder,
                                               List<String> state) {
        var name = folder == null || folder.isBlank() ? null : folder.strip();
        var agentName = childAgent == null ? null : childAgent.name;
        var parent = CodingRunFolders.parent(agentName);
        if (parent == null) throw new IllegalStateException("no folder is configured for the coding run to work in");
        var confined = HarnessSandbox.confines(HarnessSandbox.ACP_SANDBOX_KEY, Workplace.sandboxTrustedOrigin(runId));
        try {
            var run = CodingRunFolders.open(parent, task, name, dir -> {
                if (confined) HarnessSandbox.refuseBeforeFolderIsMade(runFolder(agentName, name, dir), state);
                else HarnessSandbox.refuseFolderTheFenceCloses(dir, WorkspaceFiles.workspaceRoot().toFile());
            });
            if (name != null) {
                // Seq -2 keeps it ahead of the model-override and channel-approval steps.
                dispatchHarnessEvent(runId, new HarnessEvent(HarnessEvent.Kind.STEP,
                        (run.existing() ? "continuing in " : "new folder ") + run.dir(), null), -2);
            }
            return new Workplace(runFolder(agentName, name, run.dir()), null,
                    () -> CodingRunFolders.runCaches(run.dir(), runId), run);
        } catch (IOException e) {
            throw new IllegalStateException(name != null
                    ? "coding folder '%s' could not be opened: %s".formatted(name, e.getMessage())
                    : "no folder could be created for the coding run under '%s' (%s); check acp.workdir in Settings, Coding"
                            .formatted(parent, e.getMessage()), e);
        }
    }

    private static HarnessSandbox.RunFolder runFolder(@Nullable String agentName, @Nullable String name, Path dir) {
        return new HarnessSandbox.RunFolder(dir.toFile(), CodingRunFolders.asNamed(agentName, name, dir),
                agentName == null ? null : WorkspaceFiles.workspacePathAsNamed(agentName));
    }

    /**
     * JF-339: an approved edit of JClaw's own files works in the checkout itself, so the harness reads the project as
     * it is, and its transcript opens with what the operator approved it to write. Its fence is the checkout's as it is
     * now, never looser than the {@code approved} one the request showed ({@link HarnessSandbox.JclawEditFence#launching}).
     */
    private static Workplace jclawEditPlace(Long runId, HarnessSandbox.JclawEditFence approved, Agent childAgent) {
        var fence = HarnessSandbox.JclawEditFence.launching(approved);
        var readOnly = fence.unchanged().stream().filter(p -> Files.exists(p, LinkOption.NOFOLLOW_LINKS))
                .map(Path::toString).toList();
        var hidden = fence.hiddenInside().stream().map(Path::toString).toList();
        var lead = fence.developer()
                ? "working on JClaw as a developer does, as the operator approved, in "
                : "editing JClaw's own files, as the operator approved: writes ";
        // Seq -2: ahead of the model-override and channel-approval steps, where a folder step goes.
        dispatchHarnessEvent(runId, new HarnessEvent(HarnessEvent.Kind.STEP,
                lead + fence.checkout()
                        + (hidden.isEmpty() ? "" : "; hidden: " + String.join(", ", hidden))
                        + (readOnly.isEmpty() ? "" : "; read only: " + String.join(", ", readOnly))
                        + (fence.developer() ? "" : "; changes stay uncommitted for the operator"), null), -2);
        var agentName = childAgent.name;
        // Behind a link JClaw refuses, another agent's commands could change what the run starts from the caches there.
        return new Workplace(new HarnessSandbox.RunFolder(fence.checkout().toFile(), fence.checkout(), null), fence,
                () -> WorkspaceFiles.workspacePath(agentName), null);
    }

    /** JCLAW-666: persist the resolved session directory on the run row so the
     *  operator and the CodingRunMonitor can find the coding artifacts (they
     *  live in the workspace, not in MessageAttachment), or that it has none. Best-effort. */
    private static void recordWorkdir(Long runId, @Nullable File workdir) {
        if (runId == null) return;
        try {
            Tx.run(() -> {
                SubagentRun run = SubagentRun.findById(runId);
                if (run != null) {
                    run.workdir = workdir == null ? null : workdir.getAbsolutePath();
                    run.save();
                }
                return null;
            });
        } catch (RuntimeException e) {
            EventLogger.warn(SubagentSpawnTool.SUBAGENT_CHANNEL, null, null,
                    "could not record acp workdir on run %d: %s".formatted(runId, e.getMessage()));
        }
    }

    /**
     * JCLAW-499: run an external agent harness (Codex / Claude / Gemini CLI, …)
     * one-shot ({@code subagent.acp.mode=batch}): launch the operator-configured
     * command, deliver {@code task} on stdin, and capture stdout as the child reply,
     * cut at {@link #ACP_MAX_OUTPUT_BYTES} with a note that says so. Bounded by the
     * wall-clock ceiling alone — a runaway harness is force-killed there, since
     * {@link #countAsActivity} keeps the idle limit off a program that shows nothing
     * until it ends. A non-zero exit raises with the harness's stderr so the spawn
     * records a FAILED outcome.
     */
    private static AgentRunner.RunResult runAcpBatch(Long runId, List<String> command, String task,
                                                     Workplace place, Map<String, String> env) {
        Process proc = null;
        try {
            // JCLAW-672: batch mode has no streaming adapter; sandbox with the
            // generic (no HOME allowances) profile when enabled. JCLAW-709: pass
            // the origin trust so the untrusted-only mode can confine this run.
            // JCLAW-779: the inherited host secrets are stripped; the model-override env wins.
            var launch = place.confine(command, new GenericAdapter(), runId, env);
            var pb = new ProcessBuilder(launch.argv());
            pb.directory(place.dir());
            pb.environment().clear();
            pb.environment().putAll(launch.environment());
            proc = pb.start();
            // JCLAW-664: track the live process so SubagentRegistry.kill (and the
            // idle/ceiling timeout via requestStop) can force-terminate it and its
            // descendants instead of leaving it orphaned.
            SubagentRegistry.registerProcess(runId, proc);
            var out = drainAsync(proc.getInputStream());
            var err = drainAsync(proc.getErrorStream());
            writeTask(proc, task, false);
            // Not before: a program that never reads its task is not working, and stays the idle limit's to stop.
            countAsActivity(proc, runId);
            int ceiling = ConfigService.getInt(SubagentSpawnTool.MAX_WALLCLOCK_KEY,
                    SubagentSpawnTool.DEFAULT_MAX_WALLCLOCK_SECONDS);
            boolean done;
            if (ceiling <= 0) {
                proc.waitFor();   // no ceiling configured — wait until the harness exits
                done = true;
            } else {
                done = proc.waitFor(Duration.ofSeconds(ceiling));
            }
            if (!done) {
                ProcessTree.stop(proc.toHandle());
                throw new IllegalStateException("ACP harness exceeded the %ds ceiling and was killed.".formatted(ceiling));
            }
            return finishAcpRun(proc, out, err);
        } catch (InterruptedException e) {
            // proc is non-null here: InterruptedException only comes from waitFor(),
            // which runs after ProcessBuilder.start() above has already succeeded.
            ProcessTree.stop(proc.toHandle());
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted awaiting the ACP harness.", e);
        } catch (IOException | ExecutionException | TimeoutException e) {
            if (proc != null) ProcessTree.stop(proc.toHandle());
            throw new IllegalStateException("ACP harness failed: " + e.getMessage(), e);
        } finally {
            SubagentRegistry.unregisterProcess(runId);
        }
    }

    /** Resets the run's idle clock for as long as {@code proc} runs, as a running shell command does. */
    private static void countAsActivity(Process proc, Long runId) {
        if (!proc.isAlive()) return;
        SubagentRegistry.touch(runId);
        RetryScheduler.schedule(() -> {
            countAsActivity(proc, runId);
            return null;
        }, BATCH_ACTIVITY_MS);
    }

    /**
     * JCLAW-660: run an external harness in streaming mode ({@code
     * subagent.acp.mode=json|rpc}). Launch the argv the {@code adapter} builds,
     * deliver {@code task} on stdin when the adapter left it out of the argv, then
     * read stdout LINE BY LINE — each line is parsed into a {@link HarnessEvent}
     * and fanned out via {@link #dispatchHarnessEvent} while the reply text
     * accumulates. Unlike {@link #runAcpBatch}, which cuts the reply, a run whose stdout
     * reaches {@link #ACP_MAX_OUTPUT_BYTES} is killed. A non-zero exit raises with the
     * harness's stderr so the spawn records a FAILED outcome.
     */
    private static AgentRunner.RunResult runAcpStreaming(List<String> command, String task,
                                                         Long runId, HarnessAdapter adapter, Workplace place,
                                                         List<String> harnessArgs, Map<String, String> env) {
        var argv = concat(SubagentSpawnTool.withPermissionArgs(adapter, adapter.launchArgs(command, task)), harnessArgs);
        // The adapter delivers the task on stdin unless it placed it in the argv.
        boolean taskOnStdin = !argv.contains(task);
        Process proc = null;
        try {
            // JCLAW-779: the inherited host secrets are stripped; the model-override env wins.
            var launch = place.confine(argv, adapter, runId, env);
            var pb = new ProcessBuilder(launch.argv());
            pb.directory(place.dir());
            pb.environment().clear();
            pb.environment().putAll(launch.environment());
            proc = pb.start();
            // JCLAW-664: track the live process so SubagentRegistry.kill and the
            // idle/ceiling timeout (via requestStop) can force-terminate it and
            // its descendants — the harness has no cooperative checkpoint.
            SubagentRegistry.registerProcess(runId, proc);
            var err = drainAsync(proc.getErrorStream());
            var reply = streamStdout(proc, runId, adapter, null);
            writeTask(proc, taskOnStdin ? task : "", false);
            // JCLAW-664: the idle + wall-clock budgets are enforced by the outer
            // awaitFuture — each streamed line resets the idle clock (touch(), see
            // streamStdout), and on idle/ceiling expiry stopChildOnTimeout calls
            // requestStop, which destroys this process and records TIMEOUT with the
            // partial transcript. So wait unbounded here: a timeout or a kill
            // destroys the process, which unblocks this waitFor.
            proc.waitFor();
            return finishAcpRun(proc, reply, err);
        } catch (InterruptedException e) {
            // proc is non-null here: InterruptedException only comes from waitFor(),
            // which runs after ProcessBuilder.start() above has already succeeded.
            ProcessTree.stop(proc.toHandle());
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted awaiting the ACP harness.", e);
        } catch (IOException | ExecutionException | TimeoutException e) {
            if (proc != null) ProcessTree.stop(proc.toHandle());
            throw new IllegalStateException("ACP harness failed: " + e.getMessage(), e);
        } finally {
            SubagentRegistry.unregisterProcess(runId);
        }
    }

    /**
     * JCLAW-665: run an external harness in bidirectional rpc mode ({@code
     * subagent.acp.mode=rpc}) against an adapter that advertises {@code
     * capabilities().bidirectional()}. Same launch + line-streaming machinery as
     * {@link #runAcpStreaming}, with one addition: stdin is kept OPEN for the whole
     * run, and each parsed line is inspected for a permission-request frame (see
     * {@link SubagentHarnessPermissions#detectPermission}). A detected request is
     * routed through {@link agents.DangerousActionGate#guardHarnessPermission} for
     * operator approval and the approve/deny decision is written back to the
     * harness on stdin — a denial cleanly aborts just that action, leaving the run
     * itself alive (no {@code destroyForcibly}). Non-bidirectional harnesses never
     * reach here; {@link #executeChildRun} falls them back to one-way
     * {@link #runAcpStreaming}.
     */
    private static AgentRunner.RunResult runAcpRpc(Long runId, List<String> command, String task,
                                                   HarnessAdapter adapter, Agent childAgent, Workplace place,
                                                   List<String> harnessArgs, Map<String, String> env) {
        var argv = concat(SubagentSpawnTool.withPermissionArgs(adapter, adapter.launchArgs(command, task)), harnessArgs);
        boolean taskOnStdin = !argv.contains(task);
        // Route approval prompts to the PARENT conversation, so a
        // Telegram/Slack prompt reaches the operator where they're watching.
        var conversationId = parentConversationId(runId);
        Process proc = null;
        OutputStream stdin = null;
        try {
            // JCLAW-779: the inherited host secrets are stripped; the model-override env wins.
            var launch = place.confine(argv, adapter, runId, env);
            var pb = new ProcessBuilder(launch.argv());
            pb.directory(place.dir());
            pb.environment().clear();
            pb.environment().putAll(launch.environment());
            proc = pb.start();
            // JCLAW-664: track the live process so the kill / idle-timeout paths can
            // force-terminate it and its descendants.
            SubagentRegistry.registerProcess(runId, proc);
            // JCLAW-665: unlike batch/streaming (which close stdin right after the
            // task), rpc keeps it OPEN so permission decisions can be written back
            // mid-run. Not a try-with-resources — closed in the finally.
            stdin = proc.getOutputStream();
            var err = drainAsync(proc.getErrorStream());
            if (taskOnStdin) writeTask(proc, task + "\n", true);
            final var stdinRef = stdin;
            var reply = streamStdout(proc, runId, adapter,
                    ev -> SubagentHarnessPermissions.arbitratePermission(ev, stdinRef, runId, childAgent, conversationId));
            // See runAcpStreaming: the outer awaitFuture enforces the idle/ceiling
            // budgets and force-kills on expiry, which unblocks this waitFor.
            proc.waitFor();
            return finishAcpRun(proc, reply, err);
        } catch (InterruptedException e) {
            // proc is non-null here: InterruptedException only comes from waitFor(),
            // which runs after ProcessBuilder.start() above has already succeeded.
            ProcessTree.stop(proc.toHandle());
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted awaiting the ACP harness.", e);
        } catch (IOException | ExecutionException | TimeoutException e) {
            if (proc != null) ProcessTree.stop(proc.toHandle());
            throw new IllegalStateException("ACP harness failed: " + e.getMessage(), e);
        } finally {
            SubagentHarnessPermissions.closeQuietly(stdin);
            SubagentRegistry.unregisterProcess(runId);
        }
    }

    /**
     * Stage 2: drive an ACP-capable harness over the real Agent Client Protocol
     * via the {@code acp-core} SDK, instead of the one-shot stdin/stdout wrapper.
     * The SDK's stdio transport owns the (sandboxed) subprocess and speaks
     * JSON-RPC over its pipes; we map its {@code session/update} stream onto the
     * run rails ({@link #dispatchHarnessEvent}), route its {@code
     * session/request_permission} requests through {@link
     * agents.DangerousActionGate}, and decline fs/terminal capabilities so the
     * harness keeps its own {@link HarnessSandbox}-wrapped filesystem access.
     * Kill/timeout stops the harness with all it started and closes the client
     * (registered as a {@link SubagentRegistry#registerCloser closer}), which
     * unblocks the blocking {@code prompt()}.
     */
    private static AgentRunner.RunResult runAcpSdk(Long runId, String acpCommand, List<String> effortArgs, String task,
                                                   Agent childAgent, Workplace place,
                                                   AcpLaunch asked, Map<String, String> env) {
        var model = asked.model();
        var conversationId = parentConversationId(runId);
        var acc = new ReplyAccumulator();
        var thoughts = new AcpThoughtCoalescer();
        var seq = new AtomicInteger(1);   // seq 0 is the channel-approval step (when gated)
        var harnessId = resolveHarnessId();

        // Sandbox the launch command, then hand it to the SDK's stdio transport.
        // No adapter registered for the configured harness: sandbox with the generic
        // (no HOME allowances) profile, as the batch path does.
        var sandboxAdapter = resolveAdapter();
        var launchArgv = concat(concat(List.of(acpCommand.strip().split("\\s+")),
                model == null ? List.of() : HarnessModelBinding.acpArgs(harnessId, model)), effortArgs);
        var launch = place.confine(launchArgv, sandboxAdapter != null ? sandboxAdapter : new GenericAdapter(), runId,
                env);
        var argv = launch.argv();
        var params = AgentParameters.builder(argv.getFirst()).args(argv.subList(1, argv.size()))
                .env(launch.environment()).build();

        var transport = new AcpHarnessTransport(params);
        // No promptTimeout: SubagentSyncRunner.awaitFuture's idle and wall-clock budget bounds the
        // turn and closes this client through the registered closer.
        var client = AcpClient.sync(transport)
                .clientCapabilities(new AcpSchema.ClientCapabilities())   // decline fs + terminal
                .sessionUpdateHandler(n -> {
                    SubagentRegistry.touch(runId);   // harness activity resets the idle clock
                    synchronized (acc) {   // keep seq + dispatch + fold ordered; the coalescer rides the same lock
                        for (var ev : thoughts.accept(n.update())) {
                            dispatchHarnessEvent(runId, ev, seq.getAndIncrement());
                            acc.fold(ev);
                        }
                    }
                })
                .requestPermissionHandler(req -> {
                    SubagentRegistry.touch(runId);   // operator deliberation isn't idle
                    var decision = DangerousActionGate.guardHarnessPermission(childAgent, conversationId,
                            AcpEventMapper.permissionToolName(req), AcpEventMapper.permissionArgsJson(req));
                    return AcpEventMapper.permissionResponse(req, decision);
                })
                .build();

        SubagentRegistry.registerCloser(runId, () -> {
            try {
                transport.killHarness();
            } finally {
                client.close();
            }
        });
        try (client) {
            client.initialize();
            var session = HarnessThinking.newSession(client, harnessId, place.dir().getAbsolutePath());
            if (model != null) {
                var note = selectSessionModel(client, session, harnessId, model.modelId());
                synchronized (acc) {
                    dispatchHarnessEvent(runId, new HarnessEvent(HarnessEvent.Kind.STEP, note, null), seq.getAndIncrement());
                }
            }
            var mode = HarnessPermissionMode.acpMode(harnessId);
            if (mode != null) {
                var note = HarnessPermissionMode.apply(client, session, mode);
                synchronized (acc) {
                    dispatchHarnessEvent(runId, new HarnessEvent(HarnessEvent.Kind.STEP, note, null), seq.getAndIncrement());
                }
            }
            var effort = asked.effort();
            if (effort != null && effortArgs.isEmpty()) {
                var note = HarnessEffort.apply(client, session, effort);
                synchronized (acc) {
                    dispatchHarnessEvent(runId, new HarnessEvent(HarnessEvent.Kind.STEP, note, null), seq.getAndIncrement());
                }
            }
            client.prompt(new AcpSchema.PromptRequest(session.sessionId(),
                    List.of(new AcpSchema.TextContent(task))));
            String reply;
            synchronized (acc) {
                for (var ev : thoughts.flush()) {   // reasoning the turn ended on, with no later update to close it
                    dispatchHarnessEvent(runId, ev, seq.getAndIncrement());
                    acc.fold(ev);
                }
                flushTokens(runId);   // the reply block the turn ended on
                reply = acc.reply();
            }
            return new AgentRunner.RunResult(reply.isBlank() ? NO_OUTPUT : reply, null);
        } catch (RuntimeException e) {
            throw new IllegalStateException("ACP harness failed: " + e.getMessage(), e);
        } finally {
            flushTokens(runId);   // a failed or killed turn keeps whatever reply it had streamed
            SubagentRegistry.unregisterCloser(runId);
        }
    }

    /**
     * Pin the ACP session to the requested model through the protocol (the session's
     * {@code model} config option, set with {@code session/set_config_option}) when the
     * harness lists it; a model the harness does not list — a custom endpoint's model under
     * claude-agent-acp, say — is left to the launch env and flags already applied. A harness
     * that lists the model but refuses to switch fails the run, as does opencode where it does not
     * offer the model ({@link #opencodeModel}): proceeding would silently run on the wrong model.
     */
    private static String selectSessionModel(AcpSyncClient client, AcpSchema.NewSessionResponse session,
                                             String harnessId, String modelId) {
        var option = AcpEventMapper.modelOption(session.configOptions());
        var values = option == null ? List.<String>of()
                : option.options().allOptions().stream().map(AcpSchema.SessionConfigSelectOption::value).toList();
        var value = "opencode".equals(harnessId) ? opencodeModel(values, modelId)
                : values.stream().filter(modelId::equals).findFirst().orElse(null);
        if (option == null || value == null) {
            return "harness did not list model " + modelId + " (current: "
                    + (option == null ? "unknown" : option.currentValue()) + "); relying on the launch env and flags";
        }
        try {
            client.setSessionConfigOption(
                    AcpSchema.SetSessionConfigOptionRequest.select(session.sessionId(), option.id(), value));
        } catch (RuntimeException e) {
            throw new IllegalStateException("harness refused model " + modelId + ": " + e.getMessage(), e);
        }
        return "harness switched to model " + value + " (session/set_config_option)";
    }

    /**
     * The one of opencode's {@code provider/model} values {@code modelId} names, in full or without its provider.
     *
     * @throws IllegalStateException where none or several match: opencode's launch carries no model, so the task would
     *         run on its default one, or on the account of a provider nobody chose
     */
    private static String opencodeModel(List<String> values, String modelId) {
        if (values.contains(modelId)) return modelId;
        var matches = values.stream().filter(v -> v.endsWith("/" + modelId)).distinct().toList();
        if (matches.size() == 1) return matches.getFirst();
        throw new IllegalStateException(matches.isEmpty()
                ? "opencode does not offer model " + modelId + "; name one that `opencode models` lists"
                : "opencode offers model " + modelId + " from more than one provider; name one in full: "
                        + String.join(", ", matches));
    }

    private static List<String> concat(List<String> head, List<String> tail) {
        if (tail.isEmpty()) return head;
        var out = new ArrayList<String>(head.size() + tail.size());
        out.addAll(head);
        out.addAll(tail);
        return List.copyOf(out);
    }

    /**
     * Writes {@code text} to the harness's stdin, once its output is being read: a harness that fills a pipe nobody
     * reads never gets to its task. A write to a harness that has exited fails, but its exit code and stderr say why it
     * stopped, as a sandbox's refusal does, so that is left to {@link #finishAcpRun} (JF-1612).
     */
    private static void writeTask(Process proc, String text, boolean keepOpen) throws IOException, InterruptedException {
        var stdin = proc.getOutputStream();
        try {
            stdin.write(text.getBytes(StandardCharsets.UTF_8));
            stdin.flush();
            if (!keepOpen) stdin.close();
        } catch (IOException e) {
            // Its end of the pipe closes a moment before the exit shows.
            if (!proc.waitFor(EXIT_AFTER_FAILED_WRITE)) throw e;
        }
    }

    /**
     * JCLAW-729: the exit-check the batch / streaming / rpc launch paths share.
     * Read the process's exit code and captured stdout; on a non-zero exit raise
     * {@link IllegalStateException} carrying the harness's stderr (falling back to
     * stdout, then {@value #NO_OUTPUT}) so the spawn records a FAILED outcome; on a
     * clean exit return the trimmed stdout as the child reply. The 10-second
     * {@code .get} reads surface the same checked exceptions the callers already
     * translate in their catch blocks.
     */
    private static AgentRunner.RunResult finishAcpRun(Process proc, CompletableFuture<String> stdout,
                                                      CompletableFuture<String> stderr)
            throws InterruptedException, ExecutionException, TimeoutException {
        int exit = proc.exitValue();
        String out;
        try {
            out = stdout.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            // The exit code would only name JClaw's own kill.
            if (e.getCause() instanceof IllegalStateException overrun) throw overrun;
            throw e;
        }
        if (exit != 0) {
            String err = stderr.get(10, TimeUnit.SECONDS);
            String detail;
            if (!err.isBlank()) {
                detail = err.strip();
            } else if (!out.isBlank()) {
                detail = out.strip();
            } else {
                detail = NO_OUTPUT;
            }
            throw new IllegalStateException(ACP_EXIT_MSG.formatted(exit, detail));
        }
        return new AgentRunner.RunResult(out.strip(), null);
    }

    private static @Nullable Long parentConversationId(Long runId) {
        if (runId == null) return null;
        return Tx.run(() -> {
            var run = (SubagentRun) SubagentRun.findById(runId);
            return run != null && run.parentConversation != null ? run.parentConversation.id : null;
        });
    }

    /**
     * JCLAW-660: read harness stdout line-by-line on a VT — parse each line into a
     * {@link HarnessEvent}, dispatch it, and accumulate the reply. The process is
     * force-killed (never {@link Thread#interrupt interrupted}, since the reader
     * may touch the DB via {@link #dispatchHarnessEvent}) once cumulative output
     * crosses {@link #ACP_MAX_OUTPUT_BYTES}. The reply prefers a {@code result}
     * event, else concatenated {@code token} text, else newline-joined {@code
     * step} lines (the generic line-tail case). A run stopped at the cap completes
     * the future with the failure {@link #finishAcpRun} throws.
     */
    private static CompletableFuture<String> streamStdout(Process proc, Long runId,
                                                          HarnessAdapter adapter,
                                                          @Nullable Consumer<HarnessEvent> permissionArbiter) {
        var f = new CompletableFuture<String>();
        Thread.ofVirtual().start(() -> {
            var acc = new ReplyAccumulator();
            long bytes = 0;
            int seq = 1;   // seq 0 is the JCLAW-669 channel-approval step (when gated)
            try (var reader = proc.inputReader(StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    // JCLAW-664: each streamed line is activity — reset the idle clock.
                    SubagentRegistry.touch(runId);
                    bytes += line.getBytes(StandardCharsets.UTF_8).length + 1L;
                    var ev = adapter.parse(line);
                    // A null event is the adapter dropping a noise/duplicate line.
                    if (ev != null) {
                        // JCLAW-665: rpc permission requests route to the gate first.
                        if (permissionArbiter != null) permissionArbiter.accept(ev);
                        dispatchHarnessEvent(runId, ev, seq++);
                        acc.fold(ev);
                    }
                    if (bytes >= ACP_MAX_OUTPUT_BYTES) {
                        stopWhileRead(proc);
                        flushTokens(runId);
                        f.completeExceptionally(new IllegalStateException(ACP_OVERRUN_MSG));
                        return;
                    }
                }
            } catch (IOException _) {
                // EOF, force-kill, or overrun closed the stream — complete with what we have.
            } catch (RuntimeException e) {
                // Nobody reads the harness from here on, so left alone the run would only end at its idle limit.
                try {
                    stopWhileRead(proc);
                    flushTokens(runId);
                } finally {
                    f.completeExceptionally(new IllegalStateException(ACP_UNREADABLE_MSG + e.getMessage(), e));
                }
                return;
            }
            String reply = acc.reply();
            flushTokens(runId);   // the reply block the stream ended on
            f.complete(reply);
        });
        return f;
    }

    /**
     * Waits: a container's client can share this output. One stopped as its container starts is asked again, but ends at
     * the container's first line once nobody reads it: without the wait, that left 16 containers of 50 (JF-1804).
     */
    private static void stopWhileRead(Process proc) {
        ProcessTree.stop(proc.toHandle()).join();
    }

    /**
     * JCLAW-660/662: fan a parsed {@link HarnessEvent} out to the run's rails —
     * (a) publish it live on the {@link NotificationBus} so a connected monitor
     * sees it immediately, and (b) persist it as a child-Conversation
     * {@link Message} row so a client that reconnects mid-run can replay the
     * steps it missed via {@link controllers.ApiSubagentRunsController#steps}.
     */
    private static void dispatchHarnessEvent(Long runId, HarnessEvent ev, int seq) {
        SubagentRegistry.noteThinking(runId, ev.kind() == HarnessEvent.Kind.THOUGHT);
        if (ev.kind() == HarnessEvent.Kind.TOKEN) {
            PENDING_TOKENS.computeIfAbsent(runId, _ -> new TokenBlock(seq)).text.append(ev.text());
            streamToChat(runId, ev);
            return;
        }
        flushTokens(runId);
        publishAndPersist(runId, ev, seq);
        streamToChat(runId, ev);
    }

    /** Close the run's pending reply block: one bus event and one row, at the block's first seq. */
    private static void flushTokens(Long runId) {
        var block = PENDING_TOKENS.remove(runId);
        if (block == null || block.text.isEmpty()) return;
        publishAndPersist(runId, new HarnessEvent(HarnessEvent.Kind.TOKEN, block.text.toString(), null), block.firstSeq);
    }

    private static void publishAndPersist(Long runId, HarnessEvent ev, int seq) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put(SubagentSpawnTool.BUS_RUN_ID, runId);
        // Every connected chat page hears this event; the page shows the run only in this conversation.
        var startedFrom = persistHarnessStep(runId, seq, ev);
        if (startedFrom != null) payload.put("conversationId", startedFrom);
        payload.put("seq", seq);
        payload.put("kind", ev.kind().wire);
        payload.put("text", ev.text());
        NotificationBus.publishDetached(NotificationBus.BUS_CODINGRUN_STEP, payload);
    }

    /**
     * JCLAW-661: Rail A — when a chat turn is watching this run, map the harness
     * event onto its live SSE callbacks: {@code token} → onToken, {@code tool_call}
     * → onToolCall, everything else (step / error / result) → onStatus. Never fires
     * onComplete/onError — those belong to the chat turn's own lifecycle, not the
     * run's. Best-effort: a write to an already-closed SSE throws, and swallowing it
     * here keeps the harness reader VT (which touches the DB and must never be
     * interrupted) and Rail B intact; the turn's own onComplete/onError unregisters
     * the callbacks.
     */
    private static void streamToChat(Long runId, HarnessEvent ev) {
        var cb = SubagentChatBridge.callbacksFor(runId);
        if (cb == null) return;
        try {
            switch (ev.kind()) {
                case TOKEN -> cb.onToken().accept(ev.text());
                case TOOL_CALL -> cb.onToolCall().accept(toToolCallEvent(ev));
                case STEP, THOUGHT, ERROR, RESULT -> cb.onStatus().accept(ev.text());
            }
        } catch (RuntimeException _) {
            // Chat SSE closed mid-run — drop Rail A for this event; Rail B already fired.
        }
    }

    /** JCLAW-661: adapt a harness {@code tool_call} event to the chat SSE's
     *  {@link AgentRunner.ToolCallEvent} shape — name from the event text, the raw
     *  JSON frame (when the line was JSON) as arguments; no result payload. */
    private static AgentRunner.ToolCallEvent toToolCallEvent(HarnessEvent ev) {
        var arguments = ev.raw() == null ? "" : ev.raw().toString();
        return new AgentRunner.ToolCallEvent(null, ev.text(), "harness", arguments, "", null, null,
                List.of());
    }

    /**
     * JCLAW-662: persist one harness step as a Message row on the run's child
     * Conversation (short {@link Tx}) so the transcript survives a monitor
     * disconnect. Best-effort — a transcript-write failure is logged and
     * swallowed so it never aborts the stdout reader (whose VT touches the DB
     * and is therefore only ever force-killed, never interrupted).
     *
     * @return the id of the conversation the run was started from, or null when it has none
     */
    private static @Nullable Long persistHarnessStep(Long runId, int seq, HarnessEvent ev) {
        var startedFrom = new AtomicReference<@Nullable Long>();
        try {
            Tx.run(() -> {
                var run = (SubagentRun) SubagentRun.findById(runId);
                if (run == null) return;
                if (run.parentConversation != null) startedFrom.set(run.parentConversation.id);
                if (run.childConversation == null) return;
                var msg = new Message();
                msg.conversation = run.childConversation;
                msg.subagentRunId = runId;
                msg.role = MessageRole.ASSISTANT.value;
                msg.messageKind = SubagentSpawnTool.MESSAGE_KIND_CODINGRUN_STEP;
                msg.content = ev.text();
                msg.metadata = GsonHolder.GSON.toJson(
                        Map.of("seq", seq, "kind", ev.kind().wire), Map.class);
                msg.save();
                // An inline run writes into its parent's conversation, whose row the parent's turn can hold meanwhile.
                long into = run.childConversation.id;
                if (run.parentConversation != null && run.parentConversation.id == into) {
                    ConversationService.countLater(into);
                } else {
                    ConversationService.countRows(into, 1);
                }
            });
        } catch (RuntimeException e) {
            EventLogger.warn(SubagentSpawnTool.SUBAGENT_CHANNEL, null, null,
                    "Failed to persist coding-run step seq=%d for run %s: %s"
                            .formatted(seq, runId, e.getMessage()));
        }
        return startedFrom.get();
    }

    /**
     * Reads a process stream on a VT to its end, since a harness dies on a pipe closed while it writes, and keeps the
     * first {@link #ACP_MAX_OUTPUT_BYTES}. Once the stream runs past those, what was kept is ready without waiting for
     * the end: a program the harness leaves running can hold the stream open.
     */
    private static CompletableFuture<String> drainAsync(InputStream in) {
        var f = new CompletableFuture<String>();
        Thread.ofVirtual().start(() -> {
            try (in) {
                var kept = new String(in.readNBytes(ACP_MAX_OUTPUT_BYTES), StandardCharsets.UTF_8);
                f.complete(in.read() < 0 ? kept : kept + ACP_CUT_NOTE);
                in.transferTo(OutputStream.nullOutputStream());
            } catch (IOException _) {
                f.complete("");
            }
        });
        return f;
    }

    /**
     * JCLAW-499: if {@code runtime} requests the ACP harness, validate it and
     * register the configured command for {@code runId} (consumed by
     * {@link #executeChildRun}). Returns an error string to short-circuit the
     * spawn, or null to proceed (native or successfully-registered acp).
     *
     * <p>JCLAW-500 (Change 2): acp is a privileged per-agent capability. The
     * harness is an operator-configured external process that runs OUTSIDE
     * JClaw's tool gating and workspace confinement, so only the main agent
     * (always) and agents an operator has granted {@link Agent#acpAllowed} may
     * request it. The gate is on the SPAWNING agent, so a confined custom agent
     * cannot break out via acp — and a subagent of main is itself non-main, so
     * it cannot escalate either.
     */
    static @Nullable String acpRuntimeError(JsonObject args, Agent spawningAgent) {
        var runtime = SubagentSpawnArgs.optString(args, SubagentSpawnTool.ARG_RUNTIME);
        var folder = SubagentSpawnArgs.optString(args, SubagentSpawnTool.ARG_FOLDER);
        var editArg = args.get(SubagentSpawnTool.ARG_EDIT_JCLAW);
        if (editArg != null && !editArg.isJsonNull() && !(editArg instanceof JsonPrimitive p && p.isBoolean())) {
            return "Error: '" + SubagentSpawnTool.ARG_EDIT_JCLAW + "' must be true or false.";
        }
        var editsJclaw = asksToEditJclaw(args);
        if (runtime == null || runtime.isBlank() || "native".equalsIgnoreCase(runtime)) {
            return codingRunOnlyError(args, editsJclaw, folder);
        }
        if (!SubagentSpawnTool.RUNTIME_ACP.equalsIgnoreCase(runtime)) {
            return "Error: 'runtime' must be \"native\" (default) or \"acp\"" + SubagentSpawnTool.GOT_LITERAL + runtime + "').";
        }
        if (folder != null && !folder.isBlank()) {
            if (editsJclaw) {
                return "Error: a coding run that edits JClaw's own files works in JClaw's own folder, so leave 'folder' out.";
            }
            var rejection = CodingRunFolders.nameRejection(folder);
            if (rejection != null) return "Error: " + rejection;
        }
        var effortRejection = HarnessEffort.argRejection(SubagentSpawnArgs.optString(args, SubagentSpawnTool.ARG_EFFORT));
        if (effortRejection != null) return "Error: " + effortRejection;
        if (spawningAgent != null && !spawningAgent.isMain() && !spawningAgent.acpAllowed) {
            return "Error: runtime=\"acp\" is not permitted for agent '" + spawningAgent.name
                    + "'. The acp runtime launches an external harness outside JClaw's tool and "
                    + "workspace confinement, so it is restricted to the main agent and agents an "
                    + "operator has explicitly granted acp.";
        }
        if (resolveAcpCommand().isEmpty()) {
            return "Error: runtime=\"acp\" needs an external harness — the operator must configure '"
                    + SubagentSpawnTool.ACP_COMMAND_KEY + "' (e.g. \"claude -p\" or \"codex exec\").";
        }
        // JCLAW-659: reject an operator-misconfigured harness id / mode up front,
        // with a clear message, rather than silently falling back to defaults.
        var harness = ConfigService.get(SubagentSpawnTool.ACP_HARNESS_KEY, SubagentSpawnTool.DEFAULT_ACP_HARNESS);
        if (harness != null && !harness.isBlank()
                && !ACP_HARNESS_IDS.contains(harness.strip().toLowerCase(Locale.ROOT))) {
            return "Error: '" + SubagentSpawnTool.ACP_HARNESS_KEY + "' must be one of " + ACP_HARNESS_IDS
                    + SubagentSpawnTool.GOT_LITERAL + harness.strip() + "').";
        }
        var mode = ConfigService.get(SubagentSpawnTool.ACP_MODE_KEY, SubagentSpawnTool.DEFAULT_ACP_MODE);
        if (mode != null && !mode.isBlank()
                && !SubagentSpawnTool.ACP_MODES.contains(mode.strip().toLowerCase(Locale.ROOT))) {
            return "Error: '" + SubagentSpawnTool.ACP_MODE_KEY + "' must be one of " + SubagentSpawnTool.ACP_MODES
                    + SubagentSpawnTool.GOT_LITERAL + mode.strip() + "').";
        }
        return harnessModelError(args);
    }

    /** Refuses a native spawn that names an argument only a coding run has; {@code null} when it names none. */
    private static @Nullable String codingRunOnlyError(JsonObject args, boolean editsJclaw, @Nullable String folder) {
        if (editsJclaw) {
            return "Error: '" + SubagentSpawnTool.ARG_EDIT_JCLAW
                    + "' asks for a coding run that edits JClaw's own files, so it needs runtime=\"acp\".";
        }
        if (SubagentSpawnTool.notBlank(SubagentSpawnArgs.optString(args, SubagentSpawnTool.ARG_EFFORT))) {
            return "Error: 'effort' sets how hard a coding run thinks, so it needs runtime=\"acp\".";
        }
        return SubagentSpawnTool.notBlank(folder)
                ? "Error: 'folder' names a coding run's folder, so it needs runtime=\"acp\"." : null;
    }

    /**
     * Validate the model override an acp spawn would launch with — the spawn's own
     * {@code modelProvider}/{@code modelId} when it names a model, else the Settings default.
     * Refused up front, like a bad harness id: a provider JClaw has no endpoint for, a
     * provider without a model, or a harness that cannot take the override (see
     * {@link HarnessModelBinding#rejection}). Returns the error string, or {@code null}.
     */
    private static @Nullable String harnessModelError(JsonObject args) {
        var requested = requestedModel(args);
        var provider = requested.provider();
        var modelId = requested.modelId();
        if (modelId == null || modelId.isBlank()) {
            if (!SubagentSpawnTool.notBlank(provider)) return null;
            var source = requested.fromArgs()
                    ? "'" + SubagentSpawnTool.ARG_MODEL_PROVIDER + "' needs '" + SubagentSpawnTool.ARG_MODEL_ID + "'"
                    : "'" + SubagentSpawnTool.ACP_MODEL_PROVIDER_KEY + "' needs '" + SubagentSpawnTool.ACP_MODEL_ID_KEY + "'";
            return "Error: " + source + " — a provider alone does not name a model for the harness.";
        }
        var model = resolveHarnessModel(provider, modelId);
        if (model.hasEndpoint() && model.baseUrl() == null) {
            return "Error: model provider '" + provider + "' is not configured (Settings → LLM Providers), "
                    + "so the coding harness cannot be pointed at it.";
        }
        var harnessId = resolveHarnessId();
        var acpAvailable = AcpCapabilityCatalog.stdioAcpLaunchCommand(harnessId) != null;
        var rejection = HarnessModelBinding.rejection(harnessId, model, acpAvailable);
        return rejection == null ? null : "Error: " + rejection;
    }

    /** The override a spawn asks for: its own args when either names something, else the
     *  Settings default — the one precedence {@link #harnessModelError} and
     *  {@link #resolveAcpLaunch} share. */
    private record RequestedModel(@Nullable String provider, @Nullable String modelId, boolean fromArgs) {}

    private static RequestedModel requestedModel(JsonObject args) {
        var argProvider = SubagentSpawnArgs.optString(args, SubagentSpawnTool.ARG_MODEL_PROVIDER);
        var argModel = SubagentSpawnArgs.optString(args, SubagentSpawnTool.ARG_MODEL_ID);
        if (SubagentSpawnTool.notBlank(argModel) || SubagentSpawnTool.notBlank(argProvider)) {
            return new RequestedModel(argProvider, argModel, true);
        }
        return new RequestedModel(ConfigService.get(SubagentSpawnTool.ACP_MODEL_PROVIDER_KEY),
                ConfigService.get(SubagentSpawnTool.ACP_MODEL_ID_KEY), false);
    }

    /** The Settings-default override alone (no spawn args), or {@code null} when
     *  {@link SubagentSpawnTool#ACP_MODEL_ID_KEY} names no model. */
    static @Nullable HarnessModel settingsModel() {
        var modelId = ConfigService.get(SubagentSpawnTool.ACP_MODEL_ID_KEY);
        if (modelId == null || modelId.isBlank()) return null;
        return resolveHarnessModel(ConfigService.get(SubagentSpawnTool.ACP_MODEL_PROVIDER_KEY), modelId);
    }

    static boolean isAcpRuntime(JsonObject args) {
        return SubagentSpawnTool.RUNTIME_ACP.equalsIgnoreCase(SubagentSpawnArgs.optString(args, SubagentSpawnTool.ARG_RUNTIME));
    }

    /** JF-339: only a JSON {@code true} under {@code editJclaw} asks to edit JClaw's own files; nothing infers it. */
    static boolean asksToEditJclaw(JsonObject args) {
        return args.get(SubagentSpawnTool.ARG_EDIT_JCLAW) instanceof JsonPrimitive p && p.isBoolean() && p.getAsBoolean();
    }

    /** Operator-configured ACP harness command, whitespace-split. Empty when unset. */
    static List<String> resolveAcpCommand() {
        var configured = ConfigService.get(SubagentSpawnTool.ACP_COMMAND_KEY);
        if (configured == null || configured.isBlank()) return List.of();
        return List.of(configured.strip().split("\\s+"));
    }

    /** The launch a validated ({@link #acpRuntimeError} returned null) acp spawn registers:
     *  the harness command, the model override the same precedence resolved, the effort level
     *  the spawn asked for, and the folder it named, if any. */
    static AcpLaunch resolveAcpLaunch(JsonObject args) {
        var requested = requestedModel(args);
        var modelId = requested.modelId();
        var model = modelId == null || modelId.isBlank() ? null : resolveHarnessModel(requested.provider(), modelId);
        return new AcpLaunch(resolveAcpCommand(), model,
                HarnessEffort.resolve(SubagentSpawnArgs.optString(args, SubagentSpawnTool.ARG_EFFORT)),
                SubagentSpawnArgs.optString(args, SubagentSpawnTool.ARG_FOLDER), null);
    }

    /** A model-only override when {@code provider} is blank; otherwise the named JClaw
     *  provider's endpoint and key, left null when no such provider is configured. */
    private static HarnessModel resolveHarnessModel(@Nullable String provider, String modelId) {
        if (provider == null || provider.isBlank()) {
            return new HarnessModel(null, null, null, modelId.strip());
        }
        var name = provider.strip();
        var resolved = ProviderRegistry.get(name);
        if (resolved == null) return new HarnessModel(name, null, null, modelId.strip());
        return new HarnessModel(name, resolved.config().baseUrl(), resolved.config().apiKey(), modelId.strip());
    }

    /** JCLAW-659: configured harness id, normalized and falling back to
     *  {@link SubagentSpawnTool#DEFAULT_ACP_HARNESS} when unset or unrecognized. */
    static String resolveHarnessId() {
        var configured = ConfigService.get(SubagentSpawnTool.ACP_HARNESS_KEY, SubagentSpawnTool.DEFAULT_ACP_HARNESS);
        if (configured == null || configured.isBlank()) return SubagentSpawnTool.DEFAULT_ACP_HARNESS;
        var id = configured.strip().toLowerCase(Locale.ROOT);
        return ACP_HARNESS_IDS.contains(id) ? id : SubagentSpawnTool.DEFAULT_ACP_HARNESS;
    }

    /** JCLAW-659: configured acp mode, normalized and falling back to
     *  {@link SubagentSpawnTool#DEFAULT_ACP_MODE} when unset or unrecognized. */
    static String resolveAcpMode() {
        var configured = ConfigService.get(SubagentSpawnTool.ACP_MODE_KEY, SubagentSpawnTool.DEFAULT_ACP_MODE);
        if (configured == null || configured.isBlank()) return SubagentSpawnTool.DEFAULT_ACP_MODE;
        var mode = configured.strip().toLowerCase(Locale.ROOT);
        return SubagentSpawnTool.ACP_MODES.contains(mode) ? mode : SubagentSpawnTool.DEFAULT_ACP_MODE;
    }

    /** JCLAW-659: the {@link HarnessAdapter} for the configured harness, falling
     *  back to the {@link SubagentSpawnTool#DEFAULT_ACP_HARNESS} adapter; returns
     *  {@code null} only if neither is registered. */
    static @Nullable HarnessAdapter resolveAdapter() {
        var adapter = HARNESS_ADAPTERS.get(resolveHarnessId());
        if (adapter == null) {
            adapter = HARNESS_ADAPTERS.get(SubagentSpawnTool.DEFAULT_ACP_HARNESS);
        }
        return adapter;
    }

    /**
     * The state a sandboxed start would open to the configured harness now ({@link HarnessAdapter#sandboxAllowances}), as
     * {@link #executeChildRun} picks the start: none in batch mode, unless the harness speaks ACP here.
     */
    static List<String> stateOpenedAtStart() {
        return stateOpenedAtStart(() -> AcpCapabilityCatalog.stdioAcpLaunchCommand(resolveHarnessId()) != null);
    }

    /** {@code speaksAcp} is asked only in batch mode, where it decides: finding out starts a process. */
    private static List<String> stateOpenedAtStart(BooleanSupplier speaksAcp) {
        var adapter = resolveAdapter();
        if (adapter == null || adapter.sandboxAllowances().isEmpty()) return List.of();
        var opens = !SubagentSpawnTool.DEFAULT_ACP_MODE.equals(resolveAcpMode()) || speaksAcp.getAsBoolean();
        return opens ? adapter.sandboxAllowances() : List.of();
    }
}
