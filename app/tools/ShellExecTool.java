package tools;

import agents.DangerousActionGate;
import agents.ToolAction;
import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mcp.LoosenedServerPrograms;
import models.Agent;
import models.AgentSkillAllowedTool;
import models.AgentSkillConfig;
import org.jspecify.annotations.Nullable;
import services.BackgroundProcesses;
import services.ConfigService;
import services.EventLogger;
import services.SubagentRegistry;
import services.TaskRunRegistry;
import services.Tx;
import services.WorkspaceFiles;
import services.secrets.SecretGrant;
import services.secrets.SecretGrants;
import utils.ErrorTemplate;
import utils.SubprocessEnv;
import utils.ToolErrorTemplates;
import utils.WorkspacePathGuard;

import java.io.IOException;
import java.lang.ScopedValue.CallableOp;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Shell execution tool for agent-invoked commands.
 *
 * <h2>Security posture (JCLAW-146, JCLAW-1153, JF-165)</h2>
 *
 * <p><strong>The shell grammar is not gated.</strong> This tool invokes commands via
 * {@code /bin/sh -c}, which means the full shell grammar is available:
 * composition ({@code ;}, {@code &&}, {@code ||}), pipes ({@code |}), command
 * substitution ({@code $(...)}, backticks), redirection ({@code > < >>}),
 * subshells ({@code (cmd)}), and variable expansion. Only the <em>first token</em>
 * of the command is validated against {@link #DEFAULT_ALLOWLIST} /
 * {@code shell.allowlist}. A command like {@code echo hi; rm -rf foo} passes
 * the allowlist (first token is {@code echo}) and runs both the echo and the rm.
 *
 * <p>That is <strong>intentional</strong>, not a gap. The rationale:
 * <ul>
 *   <li>A hostile prompt that reaches this tool at all has already breached the
 *       prompt-injection perimeter — further per-token gating just moves the
 *       goalposts, not the defensive line. Legitimate shell composition
 *       ({@code cd build && make}, {@code git log | head}, shell-redirect into
 *       a file) is load-bearing for real agent workflows.</li>
 *   <li>Containment happens at layers <em>below</em> this one:
 *       (1) the {@code resolveWorkdir} path-containment check, which confines
 *       the working directory to the agent's workspace unless
 *       {@code agent.main.shell.allowGlobalPaths=true} is explicitly set for
 *       the main agent; (2) the environment-variable filter that strips
 *       sensitive keys before handing the map to {@link ProcessBuilder}; and
 *       (3) the OS sandbox below, which bounds where the command can write.</li>
 *   <li>The {@link #validateAllowlist(String, Agent)} check exists for <em>UX
 *       guardrails</em> — catching accidental LLM misfires on obvious bad
 *       commands ({@code rm -rf /}) — not as a
 *       metacharacter-hardened sandbox.</li>
 * </ul>
 *
 * <p>Regression tests in {@code ShellExecToolTest} pin this posture —
 * {@code commandCompositionRunsBothCommands} specifically asserts that
 * {@code echo hi; echo world} executes both statements, so any future attempt
 * to harden the allowlist into per-token gating will fail loudly.
 *
 * <h3>The OS sandbox</h3>
 *
 * <p>{@link #confinement} decides each run from the root of the agent's parent chain. Every agent
 * except {@code main} and its copies always runs through {@link HarnessSandbox#wrapCustomAgentShell}:
 * writes are limited to its resolved workspace and the folders the operator lets it change
 * ({@link AgentFolders}, on the operator's own turn only) and, on macOS, the home folder is unreadable except
 * these, the home directories on JClaw's own PATH and those {@code shell.sandbox.homeReads} lists (on
 * Linux bwrap already hides it). With the network allowed it still reaches no local service through a socket
 * file outside its workspace and its own temp folder, such as a container runtime's control socket. Where no
 * sandbox can start, its command is refused with {@link ToolErrorTemplates#shellSandboxUnavailable} and nothing
 * runs. Where its workspace is a link to a folder hidden from it or to another agent's workspace, or to one that holds
 * either, the refusal is {@link ToolErrorTemplates#shellWorkspaceLinked}, as it is for {@code main} under
 * {@code shell.sandbox}.
 *
 * <p>A signal from such a run reaches only the processes of that run: not the operator's, not JClaw, not
 * another agent's. Each run is a sandbox of its own, so it does not reach what an earlier run of the same
 * agent left in the background either. {@link #stopBackground} is how the agent stops that: a call with
 * {@code stop} set to the pid, which {@link BackgroundProcesses} ends from outside the sandbox when the
 * process is one that agent's own commands left running, and refuses otherwise.
 *
 * <p>{@code main} follows JCLAW-1153's tri-state {@code shell.sandbox} — {@code false} (shipped
 * default) | {@code true} (confine every run) | {@code untrusted} (confine only runs whose origin channel
 * is not the operator's own web chat or voice mode) — through the same macOS Seatbelt / Linux bwrap
 * profile builders the coding harness uses, granting writes to the workspace root and the profile's temp
 * and /dev folders only. With the key on and no usable mechanism, the launch throws
 * {@link HarnessSandbox.SandboxUnavailableException} and the run aborts rather than falling back to an
 * unconfined process.
 *
 * <p>On a Mac no command opens or controls another app, unless the operator turned {@link #MAC_AUTOMATION_KEY} on and
 * asked for this one, and it is {@code main}'s and runs in its fence (JF-1683). What controls an app runs outside the
 * fence, so it can read what the fence hides.
 *
 * <p>The sandbox bounds <em>reach</em>, not grammar. {@code echo hi; rm -rf ~/Documents}
 * still passes the allowlist and still runs both statements; the {@code rm} fails on every path
 * outside the workspace. {@code shell.sandbox.network=deny} also takes a confined run's network, so a
 * command that can read the workspace cannot send it anywhere.
 *
 * <h3>The configuration to avoid: {@code exec} alongside a web-reading tool</h3>
 *
 * <p>Grant one agent both {@code exec} and any tool that pulls in text the operator did not
 * write — {@code web_fetch}, {@code web_search}, {@code browser}, or an MCP
 * server that reads issues, pages or email — and a single turn can ingest
 * attacker-controlled instructions and reach a shell. No operator mistake is required for that;
 * enabling two individually reasonable tools is enough.
 *
 * <p>There is no in-process fix, which is precisely why this is documented rather than
 * gated: any guard that could distinguish "content the model read" from "instruction the
 * operator gave" would be the prompt-injection solution itself. The mitigations are
 * operator-side: keep {@code exec} on agents that do not read the open web (a build agent and a
 * research agent, not one agent doing both), turn on {@code shell.sandbox} for {@code main}, or run the
 * whole process inside an external sandbox (firejail, a container) so the blast radius is bounded no
 * matter what reaches the shell. Only the last bounds a tool other than {@code exec}.
 */
public class ShellExecTool implements ToolRegistry.Tool {

    public static final String DEFAULT_ALLOWLIST = "git,npm,npx,pnpm,node,python,python3,pip,ls,cat,head,tail,grep,find,wc,sort,uniq,diff,mkdir,cp,mv,echo,curl,wget,jq,tar,zip,unzip,test,pwd,which,whoami,uname,date,file,stat,env,printenv,awk,sed,tr,cut,tee,xargs,touch,cmp,sleep";

    private static final String PARAM_COMMAND = "command";
    private static final String PARAM_WHY = "why";
    private static final String PARAM_WORKDIR = "workdir";
    private static final String PARAM_TIMEOUT = "timeout";
    private static final String PARAM_BACKGROUND = "background";
    private static final String PARAM_STOP = "stop";

    private static final String SHELL_STOP_NOT_RUNNING = "shell_stop_not_running";
    private static final String SHELL_STOP_INVALID = "shell_stop_invalid";
    private static final String SHELL_STOP_WITH_COMMAND = "shell_stop_with_command";

    /** The longest command line a refused stop quotes for one of the agent's running processes. */
    private static final int STOP_LISTING_COMMAND_CHARS = 80;

    /**
     * Field names of the JSON envelope {@link #execute} returns as its result text.
     * Named because they are a CONTRACT, not incidental strings: two writers
     * ({@code executeCommand} and {@code buildTerminalImageEarlyReturn}) must agree
     * with one reader ({@link #postConditionFailure}), and a typo in any of them
     * fails silently — the post-condition would just stop finding the key and score
     * every failed command a clean pass, which is the defect JCLAW-836 stage 1.5
     * existed to close.
     */
    private static final String FIELD_EXIT_CODE = "exitCode";
    private static final String FIELD_OUTPUT = "output";
    private static final String FIELD_DURATION_MS = "durationMs";
    private static final String FIELD_TRUNCATED = "truncated";
    private static final String FIELD_TIMED_OUT = "timedOut";
    private static final String FIELD_STOPPED = "stopped";
    private static final String FIELD_ERROR = "error";

    /** Whether the Main Agent's commands may open and control Mac apps when the operator asks; off unless set (JF-1683). */
    public static final String MAC_AUTOMATION_KEY = "shell.macAutomation";

    /** The commands {@link #MAC_AUTOMATION_KEY} is about, which it lets past the allowlist. */
    private static final Set<String> MAC_AUTOMATION_COMMANDS =
            Set.of("open", "osascript", "automator", "shortcuts", "screencapture");

    /**
     * How a command that was kept from another app says so, measured on macOS 27.3: {@code osascript} for an app that is
     * not running, for one that is, and in the full sandbox, then {@code open}, which names an app it was given by name, and
     * {@code automator}.
     */
    private static final Pattern MAC_APPS_REFUSAL = Pattern.compile(
            "execution error: .*\\((?:-54|-600|-10004)\\)|_LSOpenURLs\\w*\\(\\) failed .*with error -54|Sandboxed applications cannot use Automator");

    /** Atomically cached parsed allowlist: invalidated when the raw config string changes. */
    private record AllowlistCache(String raw, Set<String> set) {}
    private static final AtomicReference<AllowlistCache> cachedAllowlist =
            new AtomicReference<>(new AllowlistCache("", Set.of()));

    private static Set<String> parsedAllowlist() {
        var raw = ConfigService.get("shell.allowlist", DEFAULT_ALLOWLIST);
        // Seeded non-null at construction and only ever set to a fresh cache.
        var current = Objects.requireNonNull(cachedAllowlist.get());
        if (raw.equals(current.raw())) return current.set();
        var newSet = Arrays.stream(raw.split(","))
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        cachedAllowlist.set(new AllowlistCache(raw, newSet));
        return newSet;
    }

    @Override
    public String name() { return "exec"; }

    @Override
    public String serializationGroup() { return ToolRegistry.WORKSPACE_GROUP; }

    @Override
    public String category() { return "System"; }

    /** JCLAW-382: shell execution is the prototypical sensitive, irreversible
     *  action — it runs arbitrary commands at the Play process's OS
     *  privileges (see the security-posture Javadoc above). When the agent is
     *  Telegram-bound, {@link agents.DangerousActionGate} surfaces an
     *  approve/deny prompt before each {@code exec} runs. */
    @Override
    public boolean dangerous() { return true; }

    @Override
    public String icon() { return "terminal"; }

    @Override
    public String shortDescription() {
        return "Execute shell commands on the host system with allowlist-based security controls.";
    }

    @Override
    public List<ToolAction> actions() {
        return List.of(
                new ToolAction("exec", "Run a shell command; validated against the permitted binary allowlist before execution")
        );
    }

    private static final String DESCRIPTION_HEAD = """
            Execute a shell command on the host system. Commands are validated against an \
            allowlist of permitted binaries. Working directory defaults to the agent workspace. \
            Returns exit code, output, and execution metadata. A command still in the foreground when \
            its timeout passes is killed, so start a server or a long build with "background": true \
            rather than appending &: the call returns at once, and the command keeps writing its \
            output to a file the result names with its pid, which you can read later.\s""";

    private static final String DESCRIPTION_TAIL =
            " Bind a server you start to 127.0.0.1 unless the user asks for another address.";

    @Override
    public String description() {
        return DESCRIPTION_HEAD + "The operator, or you through jclaw_api (POST /api/processes/{pid}/stop), can stop it."
                + DESCRIPTION_TAIL;
    }

    /** A custom agent's {@code kill} reaches nothing an earlier command left, so it alone is sent to {@code stop}. */
    @Override
    public String description(@Nullable Agent caller) {
        if (caller == null || mainRooted(caller)) return description();
        return DESCRIPTION_HEAD + "To stop it, call exec with \"stop\" set to that pid and no command: each of your"
                + " commands runs in a sandbox of its own, so kill and pkill in a later command cannot reach it."
                + " The operator can stop it too." + DESCRIPTION_TAIL;
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                SchemaKeys.PROPERTIES, Map.of(
                        PARAM_COMMAND, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                                SchemaKeys.DESCRIPTION, "Shell command to execute; required unless 'stop' is given"),
                        PARAM_WHY, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                                SchemaKeys.DESCRIPTION, "One sentence: why you are running this command / what it "
                                        + "accomplishes. Shown to the operator in the run log and in any approval prompt."),
                        PARAM_WORKDIR, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                                SchemaKeys.DESCRIPTION, "Working directory (relative to workspace, or absolute where the operator allows it)"),
                        PARAM_TIMEOUT, Map.of(SchemaKeys.TYPE, SchemaKeys.INTEGER,
                                SchemaKeys.DESCRIPTION, "Timeout in seconds (default: 120, max: 600); not applied to a background command"),
                        PARAM_BACKGROUND, Map.of(SchemaKeys.TYPE, SchemaKeys.BOOLEAN,
                                SchemaKeys.DESCRIPTION, "Run the command in the background and return at once with its output "
                                        + "file and pid, for a server or a long build. Do not also append &."),
                        PARAM_STOP, Map.of(SchemaKeys.TYPE, SchemaKeys.INTEGER,
                                SchemaKeys.DESCRIPTION, "Instead of a command: the pid of a background process an earlier "
                                        + "call of yours left running, as its result named it. Stops that process and "
                                        + "every process it started."),
                        "env", Map.of(SchemaKeys.TYPE, SchemaKeys.OBJECT,
                                SchemaKeys.DESCRIPTION, "Additional environment variables as key-value pairs",
                                SchemaKeys.ADDITIONAL_PROPERTIES, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING))
                ),
                // Not the command: a stop sends none, and execute still refuses a call with neither.
                SchemaKeys.REQUIRED, List.of(PARAM_WHY)
        );
    }

    /**
     * JCLAW-836 stage 1.5: a failed command is invisible to the generic checks.
     * {@link #execute} returns its envelope as the result text — non-blank, not
     * prefixed {@code "Error"} — so {@code exit 1} scored a clean pass until this
     * existed.
     *
     * <p>Deliberately NOT {@code exitCode != 0}. {@link #buildTerminalImageEarlyReturn}
     * reports {@code exitCode -1} on a SUCCESS path: a terminal image was detected
     * mid-stream and the process is intentionally still running so the user can
     * interact with it (scanning a QR code, say). {@code timedOut} is what separates
     * that from a process we killed, which is why it is checked first and why a bare
     * {@code -1} passes.
     */
    @Override
    public Optional<String> postConditionFailure(ToolRegistry.ToolResult result) {
        JsonObject envelope;
        try {
            var parsed = JsonParser.parseString(result.text());
            if (!parsed.isJsonObject()) return Optional.empty();
            envelope = parsed.getAsJsonObject();
        } catch (RuntimeException _) {
            // The prose early-returns (allowlist refusal, bad workdir) are not JSON.
            // Those all use the "Error:" convention, so the generic check already
            // ruled on them before this method was reached.
            return Optional.empty();
        }
        if (!envelope.has(FIELD_EXIT_CODE)) return Optional.empty();
        if (envelope.has(FIELD_TIMED_OUT) && envelope.get(FIELD_TIMED_OUT).getAsBoolean()) {
            return Optional.of("command timed out");
        }
        int exitCode = envelope.get(FIELD_EXIT_CODE).getAsInt();
        return exitCode > 0 ? Optional.of("command exited " + exitCode) : Optional.empty();
    }

    /**
     * No {@code executeRich} override (JCLAW-1132): this tool's result text already IS a JSON
     * envelope, so a failure's {@link ErrorTemplate} goes inside it rather than into a
     * {@code structuredJson} copy the model would never see.
     */
    @Override
    public String execute(String argsJson, Agent agent) {
        long startTime = System.currentTimeMillis();
        var args = JsonParser.parseString(argsJson).getAsJsonObject();

        var command = args.has(PARAM_COMMAND) && !args.get(PARAM_COMMAND).isJsonNull()
                ? args.get(PARAM_COMMAND).getAsString().strip() : "";
        // JClaw operator audit trail: the schema marks `why` required so the model
        // articulates intent, but execution never hard-fails on a missing rationale
        // (keeps existing programmatic callers working). It rides in the tool-call
        // arguments (persisted + shown in the UI) and the approval prompt regardless.
        var why = args.has(PARAM_WHY) && !args.get(PARAM_WHY).isJsonNull()
                ? args.get(PARAM_WHY).getAsString().strip() : "";
        if (args.has(PARAM_STOP) && !args.get(PARAM_STOP).isJsonNull()) {
            return stopBackground(args.get(PARAM_STOP), command, why, agent);
        }
        if (command.isEmpty()) {
            return ToolErrorTemplates.render(ToolErrorTemplates.shellEmptyCommand());
        }

        // Allowlist validation (bypass only for the main agent — identity-checked by name, not config)
        boolean bypassAllowlist = agent.isMain() && "true".equals(
                ConfigService.get("agent." + agent.name + ".shell.bypassAllowlist", "false"));
        if (!bypassAllowlist) {
            var allowlistError = validateAllowlist(command, agent);
            if (allowlistError != null) allowlistError = besideMacAutomation(allowlistError, command, agent);
            if (allowlistError != null) return ToolErrorTemplates.render(allowlistError);
        }

        // Working directory resolution (allowGlobalPaths only for the main agent)
        boolean agentAllowGlobal = agent.isMain() && "true".equals(
                ConfigService.get("agent." + agent.name + ".shell.allowGlobalPaths", "false"));
        // Followed wherever a link leads: executeCommand judges the folder for the shell and refuses with its own reason.
        var workspace = WorkspaceFiles.followedWorkspacePath(agent.name).toAbsolutePath().normalize();
        Path workdir;
        try {
            var opened = workdirInOpenFolder(args, agent);
            workdir = opened != null ? opened : resolveWorkdir(args, workspace, agentAllowGlobal, agent.name);
        } catch (IllegalArgumentException e) {
            return ToolErrorTemplates.render(
                    ToolErrorTemplates.shellWorkdirRefused(Objects.toString(e.getMessage())));
        }

        var defaultTimeout = ConfigService.getInt("shell.defaultTimeoutSeconds", 120);
        var maxTimeout = ConfigService.getInt("shell.maxTimeoutSeconds", 600);
        var timeout = defaultTimeout;
        if (args.has(PARAM_TIMEOUT)) {
            timeout = Math.min(args.get(PARAM_TIMEOUT).getAsInt(), maxTimeout);
            if (timeout <= 0) timeout = defaultTimeout;
        }
        boolean background = args.has(PARAM_BACKGROUND) && !args.get(PARAM_BACKGROUND).isJsonNull()
                && args.get(PARAM_BACKGROUND).getAsBoolean();

        var maxOutputBytes = ConfigService.getInt("shell.maxOutputBytes", 102_400);

        var env = buildEnvironment(args);

        // Operator audit line: exec runs are dangerous()=true, so record each one
        // (command + the model's rationale) in the structured event log, not only
        // in the conversation's tool-call record.
        EventLogger.info("tool", agent.name, "exec", "exec: %s%s".formatted(
                command.length() > 200 ? command.substring(0, 200) + "…" : command,
                why.isEmpty() ? "" : " — why: " + why));

        var settings = SecretGrants.settingsFor(agent, command, workdir);
        if (!settings.isEmpty()) {
            var withSettings = new LinkedHashMap<String, String>(env);
            withSettings.putAll(settings);
            env = withSettings;
        }
        try (var grant = SecretGrants.forCommand(agent, command, workdir, background)) {
            return executeCommand(command, workdir, workspace, timeout, maxOutputBytes, env, startTime, agent, background,
                    grant);
        }
    }

    /**
     * Stops background process {@code stop} for {@code agent}, from this JVM and so from outside any sandbox:
     * the one way a custom agent ends what an earlier run of its own left, since its shell signals nothing
     * outside the run it is in. Only a process {@link BackgroundProcesses} finds among those the agent's own
     * commands left running is stopped. Any other pid, another agent's process included, is answered as a
     * pid that names nothing, with the pids the agent can stop.
     *
     * @throws WorkspaceFiles.WorkspaceRefusedException where the agent's shell is confined and its workspace is refused
     */
    private static String stopBackground(JsonElement stop, String command, String why, Agent agent) {
        if (!command.isEmpty()) {
            return ToolErrorTemplates.render(new ErrorTemplate(SHELL_STOP_WITH_COMMAND,
                    "'stop' and 'command' cannot be sent in one call.",
                    "A call either runs a command or stops a background process. Nothing was run and nothing was stopped.",
                    "Send the stop on its own, then the command in a second call."));
        }
        long pid;
        try {
            if (!stop.isJsonPrimitive()) throw new NumberFormatException();
            pid = stop.getAsBigDecimal().longValueExact();
        } catch (NumberFormatException | ArithmeticException _) {
            var given = stop.toString();
            return ToolErrorTemplates.render(new ErrorTemplate(SHELL_STOP_INVALID,
                    "'stop' must be the pid of a background process, as a whole number.",
                    "The 'stop' argument was %s.".formatted(given.length() > STOP_LISTING_COMMAND_CHARS
                            ? given.substring(0, STOP_LISTING_COMMAND_CHARS) + "…" : given),
                    "Re-send with 'stop' set to the pid an earlier result named, and no 'command'."));
        }
        // BackgroundProcesses follows a link to another agent's commands, so a stop is refused where a run would be.
        if (confinement(agent, HarnessSandbox.nativeToolTrustedOrigin()) != Confinement.FENCE) {
            WorkspaceFiles.workspacePath(agent.name);
        }
        EventLogger.info("tool", agent.name, "exec", "exec: stop background process %d%s".formatted(
                pid, why.isEmpty() ? "" : " — why: " + why));
        if (BackgroundProcesses.stop(agent, pid)) {
            return "Stopped background process %d and every process it started.".formatted(pid);
        }
        var running = BackgroundProcesses.list(List.of(agent)).stream()
                .map(entry -> entry.label(STOP_LISTING_COMMAND_CHARS)).collect(Collectors.joining(", "));
        var scope = "exec stops only a process this agent's own commands left running, by the pid their result named. ";
        return ToolErrorTemplates.render(new ErrorTemplate(SHELL_STOP_NOT_RUNNING,
                "No background process %d of this agent's is running.".formatted(pid),
                scope + (running.isEmpty() ? "None is running now, so it may have exited already."
                        : "Running now: " + running + "."),
                running.isEmpty() ? null : "Re-send with 'stop' set to one of those pids."));
    }

    /**
     * Back-compat overload retained for tests and external callers that don't
     * need per-agent skill-allowlist contributions. Production use should go
     * through {@link #validateAllowlist(String, Agent)} so the agent's enabled
     * skills can contribute commands.
     */
    public @Nullable ErrorTemplate validateAllowlist(String command) {
        return validateAllowlist(command, null);
    }

    /**
     * Validate a command against the effective allowlist for this agent:
     * {@code global shell.allowlist ∪ commands from every enabled skill's
     * AgentSkillAllowedTool rows}. Matches by either the raw first token
     * (supports path-literal entries like {@code "./skills/foo/wacli"}) or
     * the path basename (so {@code "wacli"} covers {@code wacli},
     * {@code ./wacli}, or {@code ./path/to/wacli}). When {@code agent} is
     * null, only the global allowlist is consulted.
     */
    public @Nullable ErrorTemplate validateAllowlist(String command, @Nullable Agent agent) {
        var firstToken = extractFirstToken(command);
        if (firstToken.isEmpty()) {
            return ToolErrorTemplates.shellEmptyCommand();
        }

        var effective = effectiveAllowlistFor(agent);
        var basename = commandBasename(firstToken);
        if (effective.isEmpty()
                || (!effective.contains(firstToken) && (basename.isEmpty() || !effective.contains(basename)))) {
            return ToolErrorTemplates.shellNotAllowed(firstToken, String.join(", ", effective));
        }
        return null;
    }

    /**
     * Compute the effective allowlist for this agent: the union of the global
     * {@code shell.allowlist} with every command granted by the agent's enabled
     * skills. "Enabled" follows the {@link AgentSkillConfig} convention where
     * absence of a row means enabled-by-default; only rows where
     * {@code enabled=false} exclude a skill's contribution.
     *
     * <p>The per-agent portion involves JPA reads and is wrapped in
     * {@link services.Tx#run(play.libs.F.Function0)}. Tool execution runs on
     * a path that deliberately has no active EntityManager — LLM HTTP calls
     * span minutes and we don't want a DB connection held across them — so
     * any DB touch from inside a tool needs its own short transaction. Uncached
     * by design: the global portion is already cached in
     * {@link #parsedAllowlist()}; the per-agent portion is a bounded JPA query
     * (tens of rows in realistic setups). If this surfaces as a hot-path cost,
     * add a per-agent cache with explicit invalidation hooks in
     * {@code SkillPromotionService}.
     */
    public static Set<String> effectiveAllowlistFor(@Nullable Agent agent) {
        var global = parsedAllowlist();
        if (agent == null) return global;

        return Tx.run(() -> {
            // Re-fetch the agent inside the transaction. The caller may have
            // obtained the entity from a different (already-committed) Tx.run
            // block, which detached it — findByAgent on a detached entity is
            // legal but safer to re-attach. Explicit Agent type required:
            // Model.findById() declares JPABase as the return type, and var
            // would infer JPABase here, failing the downstream signature match.
            Agent managed = Agent.findById(agent.id);
            if (managed == null) return global;

            // Build disabled-skill filter from AgentSkillConfig. Absent config row
            // means enabled-by-default, matching SkillLoader's existing semantics.
            var disabledSkills = AgentSkillConfig.findByAgent(managed).stream()
                    .filter(c -> !c.enabled).map(c -> c.skillName).collect(Collectors.toUnmodifiableSet());

            var union = new HashSet<>(global);
            union.addAll(AgentSkillAllowedTool.findShellGrantsByAgent(managed).stream()
                    .filter(row -> !disabledSkills.contains(row.skillName)).map(row -> row.toolName).toList());
            return Collections.unmodifiableSet(union);
        });
    }

    /**
     * Extract the final path segment of a command token: {@code "./a/b/wacli"}
     * → {@code "wacli"}, {@code "/usr/bin/grep"} → {@code "grep"}, plain
     * {@code "ls"} → {@code "ls"}. Returns an empty string for tokens that
     * resolve to no filename (e.g. {@code "/"}). Defensive against malformed
     * input: any exception from {@code Path.of} (invalid path syntax on the
     * platform) is treated as "no basename," forcing the exact-token check.
     */
    static String commandBasename(String token) {
        if (token == null || token.isEmpty()) return "";
        try {
            var name = Path.of(token).getFileName();
            return name == null ? "" : name.toString();
        } catch (Exception _) {
            return "";
        }
    }

    static String extractFirstToken(String command) {
        var trimmed = command.strip();
        var idx = -1;
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i))) {
                idx = i;
                break;
            }
        }
        return idx == -1 ? trimmed : trimmed.substring(0, idx);
    }

    /** The working folder a call names in full inside a folder open to {@code agent} ({@link AgentFolders}), or null. */
    private static @Nullable Path workdirInOpenFolder(JsonObject args, Agent agent) {
        if (!args.has(PARAM_WORKDIR)) return null;
        var resolved = AgentFolders.resolve(agent, args.get(PARAM_WORKDIR).getAsString().strip(), false);
        return resolved == null ? null : resolved.target();
    }

    public Path resolveWorkdir(JsonObject args, Path workspace, boolean allowGlobal, String agentName) {

        if (!args.has(PARAM_WORKDIR) || args.get(PARAM_WORKDIR).getAsString().isBlank()) {
            if (!Files.isDirectory(workspace)) {
                try { Files.createDirectories(workspace); } catch (IOException _) { /* best-effort; a real failure surfaces at first write */ }
            }
            return workspace;
        }

        var workdirStr = args.get(PARAM_WORKDIR).getAsString().strip();
        var workdirPath = Path.of(workdirStr);

        if (workdirPath.isAbsolute()) {
            if (!allowGlobal) {
                throw new IllegalArgumentException(
                        ("Working directory must be within the agent workspace or a folder the operator opened to the "
                                + "agent. Any other absolute path requires agent.%s.shell.allowGlobalPaths=true, which is "
                                + "only honored for the main agent.")
                                .formatted(agentName));
            }
            return workdirPath;
        }

        // Relative path — resolve within workspace via the canonical helper.
        // acquireContained does lexical + canonical (realpath) validation plus
        // a double-resolve, so a symlink inside the workspace pointing outside
        // is rejected here as well, not just textual `..` traversal.
        try {
            return WorkspacePathGuard.acquireContained(workspace, workdirStr);
        } catch (SecurityException _) {
            throw new IllegalArgumentException(
                    "Working directory must be within the agent workspace.");
        }
    }

    public Map<String, String> buildEnvironment(JsonObject args) {
        // Start with the shared secret-filtered host environment (JCLAW-779).
        var env = SubprocessEnv.filteredHostEnv();

        if (args.has("env") && args.get("env").isJsonObject()) {
            var customEnv = args.getAsJsonObject("env");
            for (var key : customEnv.keySet()) {
                if (!isSensitiveEnvVar(key)) {
                    env.put(key, customEnv.get(key).getAsString());
                }
            }
        }

        return env;
    }

    public static boolean isSensitiveEnvVar(String name) {
        return SubprocessEnv.isSensitive(name);
    }

    /** The call's result: the exit code, the output with any kill note, and the remedy when the run failed. */
    @SuppressWarnings("java:S107") // one call's whole environment, resolved by execute
    private static String resultEnvelope(String command, Process process, String output, long durationMs, boolean truncated,
                                  boolean timedOut, boolean stopped, int timeoutSec, boolean background,
                                  @Nullable ErrorTemplate keptFromApps) {
        boolean wasStopped = stopped && !timedOut;
        int exitCode = timedOut || wasStopped ? -1 : process.exitValue();
        var result = new JsonObject();
        result.addProperty(FIELD_EXIT_CODE, exitCode);
        result.addProperty(FIELD_OUTPUT, output + killNote(timedOut, wasStopped, timeoutSec));
        result.addProperty(FIELD_DURATION_MS, durationMs);
        result.addProperty(FIELD_TRUNCATED, truncated);
        result.addProperty(FIELD_TIMED_OUT, timedOut);
        result.addProperty(FIELD_STOPPED, wasStopped);
        if (background) result.addProperty(PARAM_BACKGROUND, true);

        // Inside the envelope, not replacing it — the model needs the output as well as the remedy.
        var failure = wasStopped ? ToolErrorTemplates.shellStopped(command)
                : failureTemplate(command, exitCode, output, timedOut, timeoutSec, keptFromApps);
        if (failure != null) result.add(FIELD_ERROR, ToolErrorTemplates.asJsonObject(failure));
        return result.toString();
    }

    private static String executeCommand(String command, Path workdir, Path workspace, int timeoutSec,
                                  int maxOutputBytes, Map<String, String> env, long startTime,
                                  Agent agent, boolean background, @Nullable SecretGrant grant) {
        Path output = null;
        FileChannel outputChannel = null;
        boolean keepOutput = false;
        var trustedOrigin = HarnessSandbox.nativeToolTrustedOrigin();
        var confinement = confinement(agent, trustedOrigin);
        var folders = confinement == Confinement.CUSTOM_AGENT ? AgentFolders.open(agent) : List.<AgentFolders.Folder>of();
        try {
            // Ahead of the output file, which would otherwise be made in the folder a refused command may not reach.
            if (confinement != Confinement.FENCE) {
                HarnessSandbox.refuseLinkedWorkspace(workspace.toFile(), WorkspaceFiles.workspacePathAsNamed(agent.name),
                        confinement == Confinement.CUSTOM_AGENT);
            }
            output = newOutputFile(workspace, ToolContext.conversationId());
            // CREATE_NEW never follows a link: this descriptor is the file just made, and the call
            // reads and empties it through the descriptor alone, never by path again.
            outputChannel = FileChannel.open(output, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.READ, StandardOpenOption.WRITE);
            // By inode, before any command runs: a file anyone later moves or links into the folder is never recorded.
            BackgroundProcesses.recordOutputFile(output);
            // A background command runs as a subshell the shell does not wait for, so the call returns at once.
            var script = background ? "(\n" + command + "\n) &\n" : command;
            var environment = withGrantEnvironment(env, grant);
            var outputFile = output;
            var process = ScopedValue.where(OPEN_FOLDERS, folders).call(() -> startProcess(script, workdir, workspace,
                    environment, outputFile, confinement, trustedOrigin));
            var sentinel = new Sentinel(process);
            var timedOut = startWatchdog(process, timeoutSec);

            var stopped = new AtomicBoolean(false);
            OutputTail tail;
            try (var _ = ToolContext.onCancel(() -> {
                stopped.set(true);
                BackgroundProcesses.terminate(process.toHandle());
            })) {
                tail = readProcessOutput(process, outputChannel, maxOutputBytes);
            }
            if (tail.imageSeen()) {
                keepOutput = true;
                var seen = tail.result();
                var seenOutput = grant == null ? seen.output().toString() : grant.mask(seen.output().toString());
                return buildTerminalImageEarlyReturn(seenOutput, agent, timeoutSec, startTime, seen.truncated());
            }

            // Ensure process is fully dead before collecting exit code.
            awaitExit(process);

            // Most launchers pass fd 3 on; one that closes inherited descriptors is caught only by its &.
            boolean leftRunning = sentinel.stillHeld(SENTINEL_GRACE_FOR_TEST.orElse(SENTINEL_GRACE).toMillis())
                    || BACKGROUND_OPERATOR.matcher(unquoted(command)).find();
            var readResult = finalOutput(tail, sentinel, maxOutputBytes);
            if (leftRunning) keepOutput = true;
            appendBackgroundNote(readResult.output(), output, leftRunning, background);

            long durationMs = System.currentTimeMillis() - startTime;
            var processedOutput = shownOutput(readResult.output().toString(), command, workdir, agent, background, grant);
            return resultEnvelope(command, process, processedOutput, durationMs, readResult.truncated(), timedOut.get(),
                    stopped.get(), timeoutSec, background, keptFromApps(command, confinement, processedOutput));

        } catch (IOException e) {
            return ToolErrorTemplates.render(
                    ToolErrorTemplates.shellSpawnFailed(command, Objects.toString(e.getMessage())));
        } catch (HarnessSandbox.SandboxUnavailableException e) {
            return sandboxRefusal(command, confinement, e);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return ToolErrorTemplates.render(ToolErrorTemplates.shellInterrupted(command));
        } finally {
            closeQuietly(outputChannel);
            // A process the command left behind unforeseen keeps writing to the deleted file without failing.
            if (!keepOutput && output != null) deleteOutput(output);
        }
    }

    private static Map<String, String> withGrantEnvironment(Map<String, String> env, @Nullable SecretGrant grant) {
        if (grant == null) return env;
        var runEnv = new LinkedHashMap<>(env);
        runEnv.putAll(grant.environment());
        return runEnv;
    }

    private static AtomicBoolean startWatchdog(Process process, int timeoutSec) {
        // isAlive() is false after the read either way, so this flag is what tells a watchdog
        // kill, which marks the result "timed out", from a normal exit.
        var timedOut = new AtomicBoolean(false);
        Thread.ofVirtual().name("shell-exec-watchdog").start(() -> {
            try {
                if (!process.waitFor(Duration.ofSeconds(timeoutSec))) {
                    timedOut.set(true);
                    BackgroundProcesses.terminate(process.toHandle());
                }
            } catch (InterruptedException _) { Thread.currentThread().interrupt(); }
        });
        return timedOut;
    }

    private static void awaitExit(Process process) throws InterruptedException {
        if (!process.waitFor(Duration.ofSeconds(1))) {
            process.destroyForcibly();
            process.waitFor(Duration.ofSeconds(1));
        }
    }

    /** After the shell has exited: its whole output, with any redirect failure and the truncation note. */
    private static ReadResult finalOutput(OutputTail tail, Sentinel sentinel, int maxOutputBytes) throws IOException {
        // What the grace second brought: a background command's first output, such as a port already in use.
        tail.readAvailable();
        var readResult = tail.result();
        var out = readResult.output();
        out.append(sentinel.redirectFailure());
        if (readResult.truncated()) {
            out.append("\n[Output truncated at %dKB. Total output: %d bytes]"
                    .formatted(maxOutputBytes / 1024, readResult.totalRead()));
        }
        return readResult;
    }

    private static String shownOutput(String out, String command, Path workdir, Agent agent, boolean background,
                                      @Nullable SecretGrant grant) {
        var processedOutput = TerminalImageRenderer.replaceTerminalImagesInOutput(out, agent);
        if (grant != null) processedOutput = grant.mask(processedOutput);
        if (background && SecretGrants.namesSecrets(agent, command, workdir)) {
            processedOutput += "\n[A background command is given no skill secrets: run it in the foreground to use them.]";
        }
        return processedOutput;
    }

    /**
     * A fenced or custom agent's run that cannot be confined is refused, told to retry where only a process the fence's
     * scan waits on holds it up, and which folder to change where a loosened server's cannot be protected; one under
     * {@code shell.sandbox} keeps its abort. Any run whose workspace leads through a link to a folder it may not open, or
     * whose sandbox cannot cover a folder of JClaw's own, is told what to change, and one whose workspace a link replaced as
     * it started to send the command again.
     */
    private static String sandboxRefusal(String command, Confinement confinement,
                                             HarnessSandbox.SandboxUnavailableException e) {
        var reason = Objects.toString(e.getMessage());
        return ToolErrorTemplates.render(switch (e) {
            case HarnessSandbox.LinkedWorkspaceException _ -> ToolErrorTemplates.shellWorkspaceLinked(command, reason);
            case HarnessSandbox.WorkspaceReplacedException _ -> ToolErrorTemplates.shellWorkspaceReplaced(command, reason);
            case HarnessSandbox.OwnFolderException _ -> ToolErrorTemplates.shellOwnFolderUncovered(command, reason);
            case HarnessSandbox.SandboxUnavailableException _ when confinement == Confinement.KEY -> throw e;
            case HarnessSandbox.FenceHeldUpException _ -> ToolErrorTemplates.shellFenceHeldUp(command, reason);
            case HarnessSandbox.ProgramLockException _ -> ToolErrorTemplates.shellServerFilesUnprotected(command, reason);
            default -> ToolErrorTemplates.shellSandboxUnavailable(command, reason);
        });
    }

    public enum Confinement {
        /**
         * A main-rooted agent while {@code shell.sandbox} does not apply: it reaches everything but JClaw's own
         * files, {@link HarnessSandbox.MainFence} (JF-325).
         */
        FENCE,
        /** A main-rooted agent under {@code shell.sandbox}. */
        KEY,
        /** Any other agent, whatever {@code shell.sandbox} says. */
        CUSTOM_AGENT
    }

    /**
     * The confinement of {@code agent}'s {@code exec}. An agent is main-rooted only when its parent chain
     * ends at a parentless {@code main}; a chain the walk gives up on counts as custom, so it fails closed.
     */
    public static Confinement confinement(Agent agent, boolean trustedOrigin) {
        if (!mainRooted(agent)) return Confinement.CUSTOM_AGENT;
        return HarnessSandbox.confines(HarnessSandbox.SHELL_SANDBOX_KEY, trustedOrigin)
                ? Confinement.KEY : Confinement.FENCE;
    }

    /** Whether a run may open and control Mac apps, or what keeps it from them. */
    private enum MacApps { OPEN, SWITCHED_OFF, SANDBOXED, NOT_THE_OPERATOR, CUSTOM_AGENT }

    private static MacApps macApps(Confinement confinement) {
        if (confinement == Confinement.CUSTOM_AGENT) return MacApps.CUSTOM_AGENT;
        if (!DangerousActionGate.onOperatorsTurn()) return MacApps.NOT_THE_OPERATOR;
        if (confinement == Confinement.KEY) return MacApps.SANDBOXED;
        return macAutomationOn() ? MacApps.OPEN : MacApps.SWITCHED_OFF;
    }

    private static boolean macAutomationOn() {
        return HarnessSandbox.onMac() && ConfigService.getBoolean(MAC_AUTOMATION_KEY, false);
    }

    /**
     * The allowlist's {@code refusal} of {@code command}, but for a Mac automation command that only
     * {@link #MAC_AUTOMATION_KEY} decides on: null while it is on, and what turns it on while it is off.
     */
    private static @Nullable ErrorTemplate besideMacAutomation(ErrorTemplate refusal, String command, Agent agent) {
        if (!HarnessSandbox.onMac() || !MAC_AUTOMATION_COMMANDS.contains(commandBasename(extractFirstToken(command)))) {
            return refusal;
        }
        var apps = macApps(confinement(agent, HarnessSandbox.nativeToolTrustedOrigin()));
        return switch (apps) {
            case OPEN -> null;
            case SWITCHED_OFF -> macAppsClosed(command, apps);
            case SANDBOXED, NOT_THE_OPERATOR, CUSTOM_AGENT -> refusal;
        };
    }

    /** What to say of {@code output} when it shows macOS or the sandbox kept the command from another app, else null. */
    private static @Nullable ErrorTemplate keptFromApps(String command, Confinement confinement, String output) {
        if (!HarnessSandbox.onMac() || !MAC_APPS_REFUSAL.matcher(output).find()) return null;
        var apps = macApps(confinement);
        return apps == MacApps.OPEN ? null : macAppsClosed(command, apps);
    }

    private static ErrorTemplate macAppsClosed(String command, MacApps apps) {
        var again = "Do not send it again.";
        return switch (apps) {
            case SWITCHED_OFF -> ToolErrorTemplates.shellMacAppsClosed(command,
                    "The operator has not let your commands open or control Mac apps.",
                    again + " Tell the operator they can turn on macAutomation in Settings, Shell Execution.");
            case SANDBOXED -> ToolErrorTemplates.shellMacAppsClosed(command,
                    "The sandbox setting confines this command, and a confined command opens and controls no other app.",
                    again + " Tell the operator that sandbox in Settings, Shell Execution, is what stops it.");
            case NOT_THE_OPERATOR -> ToolErrorTemplates.shellMacAppsClosed(command,
                    "Only the operator can have a command open or control Mac apps.", again);
            case CUSTOM_AGENT -> ToolErrorTemplates.shellMacAppsClosed(command,
                    "Only the Main Agent's commands can open or control Mac apps.", again);
            case OPEN -> throw new IllegalArgumentException("nothing keeps this command from Mac apps");
        };
    }

    private static boolean mainRooted(Agent agent) {
        var root = WorkspaceFiles.workspaceOwner(agent);
        return root.parentAgent == null && root.isMain();
    }

    /** Names the file and pids of what a command left running, or says a background command has already exited. */
    private static void appendBackgroundNote(StringBuilder out, Path output, boolean leftRunning, boolean background) {
        if (leftRunning) {
            var pids = BackgroundProcesses.pidsHolding(output);
            out.append("\n[Anything this command left running in the background keeps writing its output to ")
                    .append(output);
            if (!pids.isEmpty()) {
                out.append(pids.size() == 1 ? "; pid " : "; pids ")
                        .append(pids.stream().map(String::valueOf).collect(Collectors.joining(", ")));
            }
            out.append(lifetimeNote()).append(']');
        } else if (background) {
            out.append("\n[The background command exited within a second; its output is above]");
        }
    }

    private static String lifetimeNote() {
        long hours = ConfigService.getLong(BackgroundProcesses.LIFETIME_KEY, BackgroundProcesses.DEFAULT_LIFETIME_HOURS);
        return hours > 0 ? "; JClaw stops it after %d hours".formatted(hours) : "";
    }

    private static String killNote(boolean timedOut, boolean stopped, int timeoutSec) {
        if (timedOut) return "\n[Process killed: timeout after %d seconds]".formatted(timeoutSec);
        return stopped ? "\n[Process killed: turn stopped]" : "";
    }


    /**
     * A negative exit is {@link #buildTerminalImageEarlyReturn}'s deliberate
     * still-running marker unless the watchdog killed the process, so only a timeout or a
     * positive status is a failure — the same split {@link #postConditionFailure} makes.
     */
    private static @Nullable ErrorTemplate failureTemplate(String command, int exitCode, String output,
                                                           boolean timedOut, int timeoutSec,
                                                           @Nullable ErrorTemplate keptFromApps) {
        if (timedOut) return ToolErrorTemplates.shellTimedOut(command, timeoutSec);
        // A command the check ahead of it did not start printed nothing of its own before the check's reason.
        if (exitCode == LockedMountCheck.EXIT_STATUS && output.stripLeading().startsWith(LockedMountCheck.REFUSAL)) {
            return ToolErrorTemplates.shellSandboxDisturbed(command);
        }
        if (exitCode <= 0) return null;
        return keptFromApps != null ? keptFromApps : ToolErrorTemplates.shellExitNonZero(command, exitCode);
    }

    /**
     * The folders open to a custom agent's run beside its workspace. Not a parameter of {@link #startProcess}, which has
     * seven, and whose signature the list of process spawners in {@code archunit_store/} names.
     */
    private static final ScopedValue<List<AgentFolders.Folder>> OPEN_FOLDERS = ScopedValue.newInstance();

    /**
     * JCLAW-1153: under {@code shell.sandbox} or a custom agent's sandbox,
     * {@code workspace}, with the folders the operator opened to that agent, is the write grant,
     * not {@code workdir} — the main agent's {@code allowGlobalPaths} can point {@code workdir} anywhere, and granting
     * writes to wherever the model asked to run would make the confinement
     * self-defeating. A
     * {@link HarnessSandbox.SandboxUnavailableException} from the wrap is left to
     * propagate: the run must abort, never launch unconfined.
     */
    private static Process startProcess(String command, Path workdir, Path workspace, Map<String, String> env,
                                        Path output, Confinement confinement, boolean trustedOrigin)
            throws IOException {
        // The shell opens its own output file, inside any sandbox, so a link planted at that path leads
        // only where the command could already write; a JVM-side redirect would follow it unconfined.
        // Append mode lets the JVM empty the file mid-write. The pipe, kept on fd 3 and written by no
        // one after a redirect failure, reaches EOF only once every process the command started is gone.
        // fd 4 holds the output file itself, which is how BackgroundProcesses finds those processes later,
        // whatever they did with their own output. The read waits for the go-ahead the Sentinel writes to stdin, on
        // the same line so the command's errors keep the line numbers they always had. After it the command's own input
        // is empty: on a pipe left open "shortcuts run" waits for its end, and "rg" searches a pipe, not the folder.
        var script = "read -r _; exec 3>&1 " + BackgroundProcesses.HELD_FD + "<\"$" + OUTPUT_ENV + "\" >>\"$"
                + OUTPUT_ENV + "\" 2>&1 </dev/null\n" + command;
        var shell = List.of("/bin/sh", "-c", script);
        var environment = new LinkedHashMap<>(env);
        var programs = LoosenedServerPrograms.current();
        // The fence leaves the home folder writable, so a fenced command keeps the operator's caches unless a loosened
        // server's start runs from them (JF-731).
        if (confinement != Confinement.FENCE) {
            environment.putAll(confinedCaches(workspace));
        } else if (programs.ownCaches()) {
            environment.putAll(fencedRunnerFiles(workspace));
        }
        if (confinement == Confinement.CUSTOM_AGENT) environment.putAll(customAgentConfig(workspace));
        environment.put(OUTPUT_ENV, output.toString());
        // Wrapped with the whole environment: the process a sandbox starts with gets only part of it.
        List<String> argv;
        Map<String, String> started;
        if (confinement == Confinement.FENCE) {
            var fenced = HarnessSandbox.wrapMainFence(shell, WorkspaceFiles.workspaceRoot().toFile(), environment,
                    programs, macAutomationOn() && macApps(confinement) == MacApps.OPEN);
            argv = fenced.argv();
            started = fenced.environment();
        } else {
            var confined = confinement == Confinement.CUSTOM_AGENT
                    ? HarnessSandbox.wrapCustomAgentShell(shell, workspace.toFile(), environment, programs, OPEN_FOLDERS.get())
                    : HarnessSandbox.wrapKeyConfinedShell(shell, workspace.toFile(), trustedOrigin, environment, programs);
            argv = confined.argv();
            started = confined.env();
        }
        var pb = new ProcessBuilder(argv);
        pb.directory(workdir.toFile());
        pb.redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().putAll(started);
        return pb.start();
    }

    /**
     * Where a custom agent's tools look for configuration. On macOS the home folder is unreadable to it, and a
     * denied read fails with EPERM, which git treats as fatal where a missing file it ignores: even
     * {@code git --version} dies on {@code ~/.gitconfig}. So git is told it has no global config, and the
     * XDG config directory (git's ignore file, among others) is the workspace's, where nothing is denied.
     */
    private static Map<String, String> customAgentConfig(Path workspace) {
        return Map.of(
                "GIT_CONFIG_GLOBAL", "/dev/null",
                "XDG_CONFIG_HOME", workspace.resolve(".config").toString());
    }

    /**
     * What a fenced process's runners write instead while a loosened stdio MCP server's start runs from the operator's
     * caches, which its fence then locks (JF-731): {@link #confinedCaches}, and the tools and Pythons uv keeps in its
     * data folder, which is locked with them.
     */
    public static Map<String, String> fencedRunnerFiles(Path workspace) {
        var files = new LinkedHashMap<>(confinedCaches(workspace));
        var uvData = workspace.resolve(".local/share/uv");
        files.put("UV_TOOL_DIR", uvData.resolve("tools").toString());
        files.put("UV_PYTHON_INSTALL_DIR", uvData.resolve("python").toString());
        return files;
    }

    /**
     * Package caches for a confined run. The sandbox refuses writes to {@code ~/.cache} and
     * {@code ~/.npm}, and bwrap gives {@code /tmp} a fresh tmpfs per run, so the workspace is the
     * one writable place a cache outlives the run.
     */
    public static Map<String, String> confinedCaches(Path workspace) {
        var cache = workspace.resolve(".cache");
        return Map.of(
                "XDG_CACHE_HOME", cache.toString(),
                "UV_CACHE_DIR", cache.resolve("uv").toString(),
                "npm_config_cache", cache.resolve("npm").toString(),
                "PIP_CACHE_DIR", cache.resolve("pip").toString());
    }

    /**
     * Watches the pipe the command's processes inherit on fd 3. EOF means every one of them has exited;
     * none writes to it, so a process still holding it never meets a closed pipe. The text it does carry
     * is the shell's own, from before its redirect: nothing, unless that redirect failed.
     *
     * <p>The watch holds the stream's monitor, so the JDK reaper thread that would drain and close the pipe once
     * the shell exits blocks in {@code processExited} until EOF: one platform thread per process left running,
     * which is what keeps the pipe alive. The shell waits on stdin until the monitor is held: a shell that exited
     * before this thread first ran had its pipe closed, read as EOF, though its background job still held it (JF-1376).
     */
    private static final class Sentinel {
        private final CompletableFuture<Boolean> released = new CompletableFuture<>();
        private final StringBuilder text = new StringBuilder();

        /** Starts the watch, then lets the shell run the command. */
        Sentinel(Process process) {
            var watching = new CompletableFuture<Void>();
            Thread.ofVirtual().name("shell-exec-sentinel").start(() -> {
                var buf = new byte[4096];
                int n;
                try (var in = process.getInputStream()) {
                    // The same monitor processExited takes, held from before the shell may run to EOF.
                    synchronized (in) {
                        watching.complete(null);
                        while ((n = in.read(buf)) != -1) {
                            synchronized (text) {
                                if (text.length() < 4096) text.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                            }
                        }
                    }
                } catch (IOException _) {
                    // A closed pipe is as good as EOF here.
                }
                released.complete(true);
            });
            watching.join();
            try {
                var go = process.getOutputStream();
                go.write('\n');
                go.flush();
            } catch (IOException _) {
                // The shell has already exited, as when its sandbox refused to start; the exit is reported as usual.
            }
        }

        /** After the shell has exited: whether something it started still holds fd 3, waiting at most {@code graceMs}. */
        boolean stillHeld(long graceMs) {
            // completeOnTimeout runs on the JDK's delay scheduler, so this virtual thread parks untimed (JDK-8373224).
            return !released.copy().completeOnTimeout(false, graceMs, TimeUnit.MILLISECONDS).join();
        }

        String redirectFailure() {
            synchronized (text) {
                return text.toString().isBlank() ? "" : "\n" + text.toString().strip();
            }
        }
    }

    /** How long after the shell exits a process it started may take to let go of fd 3 before it counts as left running. */
    private static final Duration SENTINEL_GRACE = Duration.ofSeconds(1);
    private static final ScopedValue<Duration> SENTINEL_GRACE_FOR_TEST = ScopedValue.newInstance();

    /**
     * Test seam: a command this thread runs inside {@code body} counts as having left something running once {@code grace}
     * has passed after its shell exits, in place of {@link #SENTINEL_GRACE}, for a test that starts a background process
     * only as a fixture. {@code CapabilityRulesTest} fails the build if anything in {@code app/} calls it.
     */
    public static <T, X extends Throwable> T callWithSentinelGraceForTest(Duration grace, CallableOp<T, X> body)
            throws X {
        return ScopedValue.where(SENTINEL_GRACE_FOR_TEST, grace).call(body);
    }

    /** The output read so far. */
    private record ReadResult(StringBuilder output, long totalRead, boolean truncated) {}

    /** Environment variable naming the command's output file, for the shell's own redirect. */
    private static final String OUTPUT_ENV = "JCLAW_EXEC_OUTPUT";

    /** How often a running command's output file is read, for the terminal-image early return. */
    private static final long OUTPUT_POLL_MS = 50;

    /** How often a running command is recorded as activity of the run and the task fire around it. */
    private static final long ACTIVITY_EVERY_NANOS = TimeUnit.SECONDS.toNanos(1);

    /** A shell {@code &} that sends a job to the background, as opposed to {@code &&}, {@code 2>&1} or {@code &>}. */
    private static final Pattern BACKGROUND_OPERATOR = Pattern.compile("(?<![&>|<])&(?![&>])");

    /**
     * A single- or double-quoted string, blanked before that check: {@code curl 'http://h/?a=1&b=2'} backgrounds nothing.
     * Possessive, since a backtracking group recurses once per character and a long quoted argument overflows the stack.
     */
    private static final Pattern QUOTED = Pattern.compile("\"(?:\\\\.|[^\"\\\\])*+\"|'[^']*+'");

    private static String unquoted(String command) {
        return QUOTED.matcher(command).replaceAll(" ");
    }

    // A platform thread keeps the timed polling of running commands off the virtual-thread scheduler (JDK-8373224).
    private static final ScheduledExecutorService OUTPUT_POLLER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                var t = new Thread(r, "shell-exec-output-poller");
                t.setDaemon(true);
                return t;
            });


    /**
     * A fresh output file name in the workspace's {@link BackgroundProcesses#OUTPUT_DIR}, naming the
     * conversation so deleting it can stop what the command left running. The folder must be a plain one
     * inside the workspace: the JVM works in it unconfined, so a link standing in for it would carry those
     * operations wherever the agent pointed it.
     */
    private static Path newOutputFile(Path workspace, @Nullable Long conversationId) throws IOException {
        Files.createDirectories(workspace);
        var dir = workspace.resolve(BackgroundProcesses.OUTPUT_DIR);
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(dir);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                || !dir.toRealPath().equals(workspace.toRealPath().resolve(BackgroundProcesses.OUTPUT_DIR))) {
            throw new IOException(BackgroundProcesses.OUTPUT_DIR + " in the workspace must be a plain folder, which"
                    + " exec keeps command output in; remove whatever has taken its place");
        }
        return dir.resolve((conversationId == null ? "" : "c" + conversationId + "-") + UUID.randomUUID() + ".log");
    }

    private static void closeQuietly(@Nullable FileChannel channel) {
        if (channel == null) return;
        try {
            channel.close();
        } catch (IOException _) {
            // The descriptor is released either way; there is nothing to recover.
        }
    }

    private static void deleteOutput(Path output) {
        try {
            Files.deleteIfExists(output);
            BackgroundProcesses.forgetOutputFile(output);
        } catch (IOException e) {
            EventLogger.warn("tool", null, "exec", "Could not delete exec output %s: %s".formatted(output, e.getMessage()));
        }
    }

    /**
     * Reads the command's output file until the shell exits or terminal-image (QR-code) block art
     * appears. Output goes to a file, not a pipe: a process the command leaves in the background
     * inherits it, and on a pipe the JDK closes the read end once the shell has exited, so that
     * process's next write fails (JCLAW-1563). The read ends at the shell's exit, with the watchdog
     * bounding the run, never at an idle cut-off: an earlier 5 s one truncated slow commands (npm
     * install, long builds) that paused between writes.
     */
    private static OutputTail readProcessOutput(Process process, FileChannel channel, int maxOutputBytes) throws IOException {
        var tail = new OutputTail(channel, maxOutputBytes);
        var imageSeen = new CompletableFuture<Void>();
        // Read on the tool's thread: the poller's is bound to neither.
        var run = SubagentRegistry.currentRun();
        var taskRunId = ToolContext.taskRunId();
        var lastActivity = new AtomicLong(System.nanoTime());
        var poll = OUTPUT_POLLER.scheduleWithFixedDelay(() -> {
            try {
                if (tail.readAvailable()) imageSeen.complete(null);
                // A running command is activity: the idle budgets that cut a subagent run (300 s) or a task fire
                // (600 s) see only checkpoints, and since JCLAW-1573 the cut kills the command with the run.
                long now = System.nanoTime();
                if (now - lastActivity.get() >= ACTIVITY_EVERY_NANOS) {
                    lastActivity.set(now);
                    if (run != null) SubagentRegistry.touch(run.runId());
                    TaskRunRegistry.touch(taskRunId);
                }
            } catch (IOException | RuntimeException e) {
                imageSeen.completeExceptionally(e);
            }
        }, OUTPUT_POLL_MS, OUTPUT_POLL_MS, TimeUnit.MILLISECONDS);
        try {
            CompletableFuture.anyOf(process.onExit(), imageSeen).join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof IOException io) throw io;
            throw e;
        } finally {
            poll.cancel(false);
        }
        tail.readAvailable();
        return tail;
    }

    /** One command's output file, read as it grows, with UTF-8 decoded across reads. */
    private static final class OutputTail {
        private final FileChannel channel;
        private final int maxOutputBytes;
        private final ByteBuffer bytes = ByteBuffer.allocate(8192);
        private final CharBuffer chars = CharBuffer.allocate(8192);
        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        private final StringBuilder out = new StringBuilder();
        private final TerminalImageScanner imageScan = new TerminalImageScanner();
        private long position;
        private long totalRead;
        private boolean truncated;
        private boolean imageSeen;

        OutputTail(FileChannel channel, int maxOutputBytes) {
            this.channel = channel;
            this.maxOutputBytes = maxOutputBytes;
        }

        /** Reads what the file has gained since the last call; true once terminal-image block art has appeared. */
        synchronized boolean readAvailable() throws IOException {
            if (imageSeen) return true;
            long size = channel.size();
            if (size < position) {
                restart();
            } else if (truncated && size > BackgroundProcesses.OUTPUT_FILE_CAP_BYTES) {
                totalRead += size - position;
                channel.truncate(0);
                restart();
            }
            int n;
            while ((n = channel.read(bytes, position)) > 0) {
                position += n;
                totalRead += n;
                bytes.flip();
                chars.clear();
                decoder.decode(bytes, chars, false);
                bytes.compact();
                chars.flip();
                int before = out.length();
                truncated = appendBounded(out, chars.array(), chars.remaining(), maxOutputBytes, truncated);
                if (imageScan.acceptAppended(out, before)) {
                    imageSeen = true;
                    return true;
                }
            }
            return false;
        }

        /**
         * Append {@code n} chars from {@code cbuf} to {@code out} respecting the
         * {@code maxOutputBytes} cap. Returns the new truncated flag.
         */
        private static boolean appendBounded(StringBuilder out, char[] cbuf, int n,
                                             int maxOutputBytes, boolean truncated) {
            if (truncated) return true;
            int remaining = maxOutputBytes - out.length();
            if (remaining <= 0) return true;
            if (n > remaining) {
                out.append(cbuf, 0, remaining);
                return true;
            }
            out.append(cbuf, 0, n);
            return false;
        }

        /** The file was emptied: read it again from the start. */
        private void restart() {
            position = 0;
            bytes.clear();
            decoder.reset();
        }

        synchronized boolean imageSeen() {
            return imageSeen;
        }

        synchronized ReadResult result() {
            return new ReadResult(new StringBuilder(out), totalRead, truncated);
        }
    }

    /**
     * Incremental terminal-image (QR block-art) detector. Equivalent to
     * re-scanning the entire accumulated buffer for {@code >= 5} consecutive
     * block-art lines after each chunk, but it inspects only the newly-appended
     * chars and carries the consecutive-block-art-line run across chunks —
     * avoiding the quadratic {@code out.toString()} + full rescan (JCLAW-404).
     *
     * <p>Parity with the full-buffer scan is preserved by mirroring its two
     * line-counting cases:
     * <ul>
     *   <li><strong>Newline-terminated lines</strong> bump or reset the run as
     *       they complete (the {@code charAt(i) == '\n'} branch).</li>
     *   <li>The <strong>final unterminated tail</strong> is evaluated
     *       provisionally without being consumed (mirroring the {@code i == len}
     *       branch the full scan applies on every call), so a 5th block-art line
     *       that is still mid-line triggers detection at the same moment.</li>
     * </ul>
     * Block-art-ness of each line is decided by {@link TerminalImageRenderer#isBlockArtLine}, the
     * same predicate the full scan used.
     */
    private static final class TerminalImageScanner {
        /** Completed consecutive block-art lines seen so far. */
        private int blockRun;
        /** The current not-yet-newline-terminated line, accumulated across chunks. */
        private final StringBuilder lineBuf = new StringBuilder();

        /**
         * Feed the chars appended to {@code out} since offset {@code from}.
         * Returns {@code true} as soon as {@code >= 5} consecutive block-art
         * lines have been observed.
         */
        boolean acceptAppended(StringBuilder out, int from) {
            int len = out.length();
            for (int i = from; i < len; i++) {
                char ch = out.charAt(i);
                if (ch == '\n') {
                    if (TerminalImageRenderer.isBlockArtLine(lineBuf.toString())) {
                        if (++blockRun >= TerminalImageRenderer.MIN_BLOCK_ART_LINES) return true;
                    } else {
                        blockRun = 0;
                    }
                    lineBuf.setLength(0);
                } else {
                    lineBuf.append(ch);
                }
            }
            // Provisional check on the unterminated tail — mirrors the full
            // scan's i==len branch, which counts the trailing segment on every
            // invocation. The run is left unconsumed so the same line isn't
            // double-counted when its newline finally arrives.
            return blockRun + (TerminalImageRenderer.isBlockArtLine(lineBuf.toString()) ? 1 : 0)
                    >= TerminalImageRenderer.MIN_BLOCK_ART_LINES;
        }
    }

    /**
     * Build the early-return envelope when a terminal image is detected
     * mid-stream. The watchdog thread already babysits the process for the
     * full timeout. We just return; the process stays alive so the user can
     * interact (e.g., scan QR code).
     */
    private static String buildTerminalImageEarlyReturn(String rawOutput, Agent agent,
                                                  int timeoutSec, long startTime, boolean truncated) {
        var processedOutput = TerminalImageRenderer.replaceTerminalImagesInOutput(rawOutput, agent);
        long durationMs = System.currentTimeMillis() - startTime;

        var result = new JsonObject();
        result.addProperty(FIELD_EXIT_CODE, -1);
        result.addProperty(FIELD_OUTPUT, processedOutput
                + "\n[Process still running in background — waiting for user interaction. Will timeout after %d seconds."
                        .formatted(timeoutSec)
                + " The image above is already visible to the user in the chat. Do NOT try to read or fetch it.]");
        result.addProperty(FIELD_DURATION_MS, durationMs);
        result.addProperty(FIELD_TRUNCATED, truncated);
        result.addProperty(FIELD_TIMED_OUT, false);
        result.addProperty(FIELD_STOPPED, false);
        return result.toString();
    }

}
