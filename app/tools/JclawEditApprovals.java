package tools;

import agents.DangerousActionGate;
import agents.ToolContext;
import com.google.gson.JsonObject;
import mcp.McpElicitations;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import org.jspecify.annotations.Nullable;
import play.Play;
import services.AcpHarnessProbe;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.SubagentRegistry;
import services.Tx;
import services.WorkspaceFiles;
import utils.AppClock;
import utils.ChannelOriginTrust;
import utils.SandboxHiddenRoots;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * JF-339: a coding run that edits JClaw's own files ({@code subagent_spawn} with {@code editJclaw=true}) starts only
 * once the operator approves it in the web chat. Only a top-level turn of the operator's own web chat that someone
 * watches may ask, and only while its conversation has read no outside content, since outside text could have written
 * the request; the run is always confined ({@link HarnessSandbox#wrapJclawEdit}), so a host where no sandbox starts is
 * refused too, and so are Linux, whose sandbox has gaps, and JClaw in DEV mode, which would load the run's edits before
 * the operator read them (JF-832), and a folder that is not a git checkout, as a bundle install's, where git can show
 * the operator no diff of the run's changes (JF-1102). The request names the run's task, its harness and the folders
 * it may then write, and waits on its own tool call alone; a decline, no answer by its deadline, or the turn ending
 * starts nothing. It is this registry's own question, so {@code tool.approval.offChannelPolicy} and standing tool
 * grants never answer it.
 *
 * <p>Each request, and each refusal of an operator's turn elsewhere, leaves a record in the transcript
 * ({@link JclawEditRecords}). The waiting requests are in memory: a restart drops them with the calls behind them, and
 * {@code jobs.JclawEditRecordSweepJob} lapses their records at the next boot.
 */
public final class JclawEditApprovals {

    /** Bus event: a request is waiting. Payload: the {@link Request}'s fields. */
    public static final String BUS_ASKED = "codingrun.jclawedit";
    /** Bus event: a request is answered or gone. Payload: {@code id}, {@code conversationId}, {@code recordId}, {@code action}. */
    public static final String BUS_CLOSED = "codingrun.jclawedit.closed";
    public static final String APPROVE = "approve";
    public static final String DECLINE = "decline";
    /** The closing action of a request nobody answered in time. */
    public static final String LAPSE = "lapse";
    /** The closing action of a request whose turn ended first: Stop, or the chat closing. */
    public static final String CANCEL = "cancel";
    /** The closing action of a request approved after its conversation read outside content. */
    public static final String TAINTED = "tainted";

    /** What the operator is told when an approval comes after the conversation read outside content. */
    public static final String TAINTED_ANSWER = "This conversation has read outside content since the request was"
            + " raised, so JClaw did not start the run. Start a new conversation to ask again.";

    /** Folders in the checkout whose files something besides the run reads or runs, with what does. */
    private static final Map<String, String> USED_OUTSIDE = Map.of("conf", "JClaw reads it when it next starts");

    /**
     * {@link #USED_OUTSIDE}'s, plus what only a developer's fence lets the run write, which the strict one keeps
     * read-only or hides for that reason ({@link HarnessSandbox.JclawEditFence#READ_ONLY}).
     */
    private static final Map<String, String> USED_OUTSIDE_DEVELOPER = Map.of(
            "conf", USED_OUTSIDE.get("conf"),
            ".git", "Your own git commands here run the hooks and aliases its config names",
            ".githooks", "Git runs them at your own commits and pushes",
            ".claude", "Claude Code runs the hooks its settings name in your sessions here",
            "lib", "JClaw loads it when it next starts",
            "precompiled", "JClaw loads it when it next starts");

    /** What the developer's prompt says of the agents' workspaces, when they lie in the checkout. */
    private static final String WORKSPACES_USED_OUTSIDE = "Every agent's files, persona files included";

    private static final String APP_ORIGIN = "app";
    /** The origin a not-asked record gives a web-chat turn no one watches. */
    private static final String API_ORIGIN = "api";
    private static final int DEFAULT_WAIT_SECONDS = 300;
    /** How much of a task an audit line quotes; the request itself carries it whole. */
    private static final int LOGGED_TASK_CHARS = 500;
    private static final Pattern BREADTH = Pattern.compile("^breadth limit (\\d+) exceeded");

    private static final ScopedValue<Duration> WAIT_OVERRIDE = ScopedValue.newInstance();
    private static final ScopedValue<Play.Mode> MODE_OVERRIDE = ScopedValue.newInstance();
    private static final ScopedValue<Path> FOLDER_OVERRIDE = ScopedValue.newInstance();
    private static final ConcurrentHashMap<String, Waiting> WAITING = new ConcurrentHashMap<>();
    private static final AtomicLong ORDER = new AtomicLong();
    /** Each turn's requests, numbered in the order its calls raise them, under a key the records carry. */
    private static final Map<AtomicBoolean, Tally> TURNS = Collections.synchronizedMap(new WeakHashMap<>());

    private JclawEditApprovals() {}

    /** One top-level folder of the checkout the run may write, and what besides the run uses it, if anything. */
    public record Folder(String name, @Nullable String usedOutside) {}

    /**
     * A coding run waiting for the operator's approval to edit JClaw's own files, as the chat page shows it.
     *
     * @param recordId      the transcript record ({@link JclawEditRecords}), or null where it could not be written
     * @param toolCallId    the {@code subagent_spawn} call that waits on it
     * @param turn          one key for every request its turn raised
     * @param ordinal       its place among them, from 1
     * @param agent         the agent whose turn asks
     * @param harness       the coding harness the run starts ({@code subagent.acp.harness})
     * @param harnessName   that harness's name for people
     * @param command       the command that starts it ({@code subagent.acp.command})
     * @param checkout      the folder the run writes: JClaw's application folder
     * @param writable      the folders directly in {@code checkout} it may write, C-locale order, dot-folders last
     * @param readOnly      the entries the fence names in {@code checkout} that exist, which the run reads but never
     *                      writes, as relative paths, a folder's ending in {@code /}
     * @param ignoredReadOnly how many other paths git ignores in {@code checkout} that exist, which the run reads but
     *                      never writes: about 90 in a developer's checkout, so the prompt states them in one line
     *                      rather than listing them (the operator's ruling of 2026-12-08)
     * @param ignoredWritable the folders git ignores that the run writes in place, its test results, which that line
     *                      names
     * @param hidden        the folders inside {@code checkout} it may neither read nor write, as relative paths
     * @param hiddenOutside the folders outside {@code checkout} it may neither read nor write, as absolute paths
     * @param writableOutside what it writes outside {@code checkout}, as absolute paths
     * @param hiddenHome    the secrets in the home folder it may neither read nor write, relative to that folder
     * @param developer     whether the run works on JClaw as a developer does ({@link HarnessSandbox.JclawEditFence#developer}):
     *                      then {@code writableOutside} is empty, since it writes wherever the operator's account can
     *                      but in the hidden folders, and {@code hiddenHome} is empty
     */
    public record Request(String id, long conversationId, @Nullable Long recordId, @Nullable String toolCallId,
                          String turn, int ordinal, String agent, String task, String harness, String harnessName,
                          String command, String checkout, List<Folder> writable, List<String> readOnly,
                          int ignoredReadOnly, List<String> ignoredWritable, List<String> hidden,
                          List<String> hiddenOutside, List<String> writableOutside, List<String> hiddenHome,
                          boolean developer, String raisedAt, String expiresAt) {

        public Map<String, Object> toMap() {
            var out = new LinkedHashMap<String, Object>();
            out.put("id", id);
            out.put("conversationId", conversationId);
            out.put("recordId", recordId);
            out.put("toolCallId", toolCallId);
            out.put("turn", turn);
            out.put("ordinal", ordinal);
            out.put("agent", agent);
            out.put("task", task);
            out.put("harness", harness);
            out.put("harnessName", harnessName);
            out.put("command", command);
            out.put("checkout", checkout);
            out.put("writable", writable.stream().map(f -> {
                var folder = new LinkedHashMap<String, Object>();
                folder.put("name", f.name());
                folder.put("usedOutside", f.usedOutside());
                return folder;
            }).toList());
            out.put("readOnly", readOnly);
            out.put("ignoredReadOnly", ignoredReadOnly);
            out.put("ignoredWritable", ignoredWritable);
            out.put("hidden", hidden);
            out.put("hiddenOutside", hiddenOutside);
            out.put("writableOutside", writableOutside);
            out.put("hiddenHome", hiddenHome);
            out.put("developer", developer);
            out.put("raisedAt", raisedAt);
            out.put("expiresAt", expiresAt);
            return out;
        }
    }

    private record Answer(String action, Instant at) {}

    private record Waiting(Request request, long order, CompletableFuture<Answer> answer) {}

    private record Tally(String key, AtomicInteger raised) {}

    /** Where a request stands among its turn's. */
    private record Place(String turn, int ordinal) {}

    /** What became of the operator's answer to a request. */
    public sealed interface Outcome {
        /** The request is closed with {@code action}. */
        record Answered(String action) implements Outcome {}
        /** No request waits under that id: answered already, lapsed, or never asked. */
        record NotPending() implements Outcome {}
        /** The answer was refused; the request stays open. */
        record Refused(String message) implements Outcome {}
        /** An approval came after the conversation read outside content: the request is closed and nothing starts. */
        record Tainted(String message) implements Outcome {}
    }

    /** What {@link #ask} came to: a run the operator approved, or the tool's text when none may start. */
    public sealed interface Asked permits NotStarted, Approval {}

    /** No run starts; {@code text} is what the agent is told. */
    public record NotStarted(String text) implements Asked {}

    /**
     * A request the operator approved, which the spawn checks again and then reports on: {@link #started} once the
     * run's row exists, else {@link #failed}. Its record stays {@code pending} until one of them.
     */
    public static final class Approval implements Asked {
        private final Request request;
        private final HarnessSandbox.JclawEditFence fence;
        private final Instant answeredAt;
        private final AtomicBoolean ended = new AtomicBoolean();

        private Approval(Request request, HarnessSandbox.JclawEditFence fence, Instant answeredAt) {
            this.request = request;
            this.fence = fence;
            this.answeredAt = answeredAt;
        }

        /** The fence the request showed the operator, which the run keeps to ({@link HarnessSandbox.JclawEditFence#keeping}). */
        public HarnessSandbox.JclawEditFence fence() {
            return fence;
        }

        /**
         * The spawn's checks run again on {@code spawning}'s current state, since the turn's other calls ran while the
         * operator read the request. Null when the run may start, else the agent's text, with the record moved to
         * {@code start_failed} and the reason in the operator's words.
         */
        @Nullable String recheck(Agent spawning, JsonObject args) {
            var failure = startFailure(spawning, args);
            if (failure == null) return null;
            failed(failure.forOperator());
            EventLogger.warn(SubagentSpawnTool.SUBAGENT_CHANNEL, request.agent(), null,
                    "The operator approved a coding run that edits JClaw's own files, but it did not start: "
                            + failure.forAgent());
            return "Error: the operator approved the coding run that edits JClaw's own files, but it did not start: "
                    + failure.forAgent() + " No coding run started.";
        }

        /** The run's row is written as {@code runId}: the record turns {@code approved}. */
        void started(long runId) {
            if (!ended.compareAndSet(false, true)) return;
            var changes = new LinkedHashMap<String, Object>();
            changes.put(JclawEditRecords.FIELD_STATE, JclawEditRecords.APPROVED);
            changes.put(JclawEditRecords.FIELD_ANSWERED_AT, answeredAt.toString());
            changes.put(JclawEditRecords.FIELD_RUN_ID, runId);
            JclawEditRecords.update(request.conversationId(), request.recordId(), changes);
        }

        /** No run row was written: the record turns {@code start_failed}, {@code detail} in the operator's words. */
        void failed(String detail) {
            if (!ended.compareAndSet(false, true)) return;
            var changes = new LinkedHashMap<String, Object>();
            changes.put(JclawEditRecords.FIELD_STATE, JclawEditRecords.START_FAILED);
            changes.put(JclawEditRecords.FIELD_ANSWERED_AT, answeredAt.toString());
            changes.put(JclawEditRecords.FIELD_DETAIL, detail);
            JclawEditRecords.update(request.conversationId(), request.recordId(), changes);
        }

        /** The checks a spawn runs before raising a request, run again on approval, with the failure in both voices. */
        private static @Nullable Failure startFailure(Agent spawning, JsonObject args) {
            var name = spawning.name;
            Agent current = Tx.run(() -> Agent.<Agent>findById(spawning.id));
            if (current == null) return new Failure("agent '" + name + "' was deleted.", name + " was deleted");
            if (!current.isMain() && !current.acpAllowed) {
                return new Failure("agent '" + name + "' may no longer use runtime=\"acp\".",
                        name + " is no longer allowed to start coding runs");
            }
            if (SubagentAcpRunner.resolveAcpCommand().isEmpty()) {
                return new Failure("no harness command is set ('" + SubagentSpawnTool.ACP_COMMAND_KEY + "').",
                        "no coding harness is set up any more (Settings › Coding)");
            }
            var acpError = SubagentAcpRunner.acpRuntimeError(args, current);
            if (acpError != null) {
                return new Failure(acpError, "the coding harness settings in Settings › Coding are not valid any more");
            }
            var limit = Tx.run(() -> SubagentLimits.enforceRecursionLimits(current));
            if (limit != null) {
                var breadth = BREADTH.matcher(limit);
                if (breadth.find()) {
                    return new Failure(limit, "%s already had %s subagents running, the most Settings › Subagents allows at once"
                            .formatted(name, breadth.group(1)));
                }
                if (limit.startsWith("parent agent")) return new Failure(limit, name + " was deleted");
                return new Failure(limit, name + " is already as deep as Settings › Subagents allows subagents to go");
            }
            if (!inGitCheckout()) {
                return new Failure("JClaw's folder is no longer a git checkout, so git cannot show the operator what the"
                        + " run changed.", "JClaw's folder is no longer a Git checkout");
            }
            var unconfined = HarnessSandbox.jclawEditUnavailable(SubagentAcpRunner.resolveAcpCommand(),
                    SubagentAcpRunner.stateOpenedAtStart());
            if (unconfined == null) return null;
            return unconfined.noSandbox()
                    ? new Failure("its sandbox cannot start here: " + unconfined.reason() + ".",
                            "JClaw could not start the coding-run sandbox on this computer (Settings › Coding shows why)")
                    : new Failure("its sandbox cannot confine it: " + unconfined.reason() + ".", unconfined.reason());
        }
    }

    private record Failure(String forAgent, String forOperator) {}

    /**
     * Null when the turn on this thread may ask the operator to approve {@code spawning}'s edit of JClaw's own files,
     * else what the agent is told; nothing is asked or started then. A turn that is not the operator's (a subagent's,
     * a task's, a channel guest's) is told why and leaves no record. Linux ({@link HarnessSandbox#jclawEditOnLinux}),
     * JClaw's folder not being a git checkout, JClaw in DEV mode, the operator's own turn elsewhere than the web chat, a
     * conversation that read outside content, and a host where no sandbox starts or the one that does cannot confine
     * this run, each leave a {@code not_asked} record, in that order, so the operator sees why nothing was asked.
     */
    static @Nullable String refusalHere(Agent spawning, String task) {
        if (spawning.parentAgent != null || SubagentRegistry.inSubagentTurn()) return unasked(spawning, "it is a subagent's turn");
        var conversationId = ToolContext.conversationId();
        if (ToolContext.taskRunId() != null || ToolContext.noParentChat() || conversationId == null) {
            return unasked(spawning, "it is a task's run");
        }
        var conversation = Tx.run(() -> Conversation.<Conversation>findById(conversationId) instanceof Conversation c
                ? new Where(c.channelType, c.parentConversation != null) : null);
        if (conversation == null) return unasked(spawning, "its conversation is gone");
        if (conversation.child()) return unasked(spawning, "it is a subagent's turn");
        var origin = DangerousActionGate.effectiveOrigin(conversationId, conversation::channel);
        // A hosted app's bundle writes its turn's text, so the app is no operator; the record tells the one who built it.
        var app = APP_ORIGIN.equals(origin);
        if (!app && !DangerousActionGate.operatorTurn(conversationId)) {
            return unasked(spawning, "it is not the operator's own turn");
        }
        // The host's refusals come before the turn's, whose advice (the web chat, a new conversation) could not help
        // here; each before those whose advice would not help it: Linux first, which neither a git checkout nor a
        // production start changes, then the folder, which a production start, DEV mode's advice, does not.
        if (HarnessSandbox.jclawEditOnLinux()) {
            notAsked(conversationId, spawning, task, JclawEditRecords.LINUX, null, null);
            EventLogger.info(SubagentSpawnTool.SUBAGENT_CHANNEL, spawning.name, null,
                    "Refused a coding run that would edit JClaw's own files: JClaw does not run one on Linux");
            return "Error: JClaw does not run a coding run that edits its own files on Linux. Its sandbox there cannot"
                    + " stop the run from making a .git folder in JClaw's folder, or from creating a path the run may"
                    + " only read while that path does not exist yet, and a coding harness, or the Node.js it runs on,"
                    + " cannot start inside it when installed under the home folder. The operator was not asked, and no"
                    + " coding run started.";
        }
        if (!inGitCheckout()) {
            notAsked(conversationId, spawning, task, JclawEditRecords.NOT_GIT_CHECKOUT, null, null);
            EventLogger.info(SubagentSpawnTool.SUBAGENT_CHANNEL, spawning.name, null,
                    "Refused a coding run that would edit JClaw's own files: JClaw's folder is not a git checkout");
            return "Error: JClaw's folder is not a git checkout, as on an installed bundle, so git cannot show the"
                    + " operator what the run changed, and a bundle holds no source code to fix, only the files JClaw"
                    + " runs. JClaw runs a coding run that edits its own files only from a git checkout. The operator was"
                    + " not asked, and no coding run started.";
        }
        if (loadsEditedCode()) {
            notAsked(conversationId, spawning, task, JclawEditRecords.DEV_MODE, null, null);
            EventLogger.info(SubagentSpawnTool.SUBAGENT_CHANNEL, spawning.name, null,
                    "Refused a coding run that would edit JClaw's own files: JClaw runs in DEV mode");
            return "Error: JClaw is running in DEV mode, where it loads changed code at the next request, so the run's"
                    + " edits would run inside JClaw before the operator could read them. Starting JClaw in production"
                    + " mode (./jclaw.sh start, without --dev) allows the run. The operator was not asked, and no coding"
                    + " run started.";
        }
        var web = ChannelOriginTrust.WEB.equals(origin) || origin == null;
        if (app || !web || !McpElicitations.offeredHere()) {
            var from = notAskedOrigin(app, web, origin);
            notAsked(conversationId, spawning, task, JclawEditRecords.NOT_WEB_CHAT, from, null);
            return ("Not started: JClaw asks the operator to approve a run that edits its own files only in its web chat,"
                    + " and this turn came from %s. Tell the operator to ask for it in JClaw's web chat.")
                    .formatted(originName(from));
        }
        if (ConversationService.hasReadOutsideContent(conversationId)) {
            notAsked(conversationId, spawning, task, JclawEditRecords.OUTSIDE_CONTENT, null, null);
            return unasked(spawning, "this conversation has read outside content, which could have written the request");
        }
        var unconfined = HarnessSandbox.jclawEditUnavailable(SubagentAcpRunner.resolveAcpCommand(),
                SubagentAcpRunner.stateOpenedAtStart());
        if (unconfined != null) {
            var missing = unconfined.noSandbox();
            notAsked(conversationId, spawning, task,
                    missing ? JclawEditRecords.SANDBOX : JclawEditRecords.NOT_CONFINABLE, null, unconfined.reason());
            EventLogger.warn(SubagentSpawnTool.SUBAGENT_CHANNEL, spawning.name, null,
                    "Refused a coding run that would edit JClaw's own files: its sandbox "
                            + (missing ? "cannot start here: " : "cannot confine it: ") + unconfined.reason());
            return "Error: a coding run that edits JClaw's own files runs only in its sandbox, which cannot "
                    + (missing ? "start on this computer: " : "confine this one: ") + unconfined.reason()
                    + ". The operator was not asked, and no coding run started.";
        }
        return null;
    }

    private record Where(String channel, boolean child) {}

    /** The origin a {@code not_web_chat} record gives a turn: a hosted app, the API, or the turn's own channel. */
    private static String notAskedOrigin(boolean app, boolean web, @Nullable String origin) {
        if (app) return APP_ORIGIN;
        // A web-chat turn no one can stop, such as an /api/chat/send call's, is the API's.
        if (web) return API_ORIGIN;
        return Objects.requireNonNullElse(origin, API_ORIGIN);
    }

    private static String unasked(Agent spawning, String why) {
        EventLogger.info(SubagentSpawnTool.SUBAGENT_CHANNEL, spawning.name, null,
                "Refused a coding run that would edit JClaw's own files: this turn cannot ask the operator, since " + why);
        return "Error: editJclaw needs the operator's approval in the web chat, and this turn cannot ask for it: "
                + why + ". No coding run started.";
    }

    private static void notAsked(long conversationId, Agent spawning, String task, String reason,
                                 @Nullable String origin, @Nullable String detail) {
        var fields = baseFields(task, spawning.name, place(), ToolContext.toolCallId());
        fields.put(JclawEditRecords.FIELD_STATE, JclawEditRecords.NOT_ASKED);
        fields.put(JclawEditRecords.FIELD_REASON, reason);
        if (origin != null) fields.put("origin", origin);
        if (detail != null) fields.put(JclawEditRecords.FIELD_DETAIL, detail);
        fields.put("raisedAt", AppClock.now().toString());
        JclawEditRecords.insert(conversationId, fields);
    }

    private static LinkedHashMap<String, Object> baseFields(String task, String agent, Place place,
                                                            @Nullable String toolCallId) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("task", task);
        fields.put("agent", agent);
        var harness = SubagentAcpRunner.resolveHarnessId();
        fields.put("harness", harness);
        fields.put("harnessName", harnessName(harness, SubagentAcpRunner.resolveAcpCommand()));
        fields.put("turn", place.turn());
        fields.put("ordinal", place.ordinal());
        fields.put("toolCallId", toolCallId);
        return fields;
    }

    private static Place place() {
        var flag = ToolContext.turnCancel();
        if (flag == null) return new Place(UUID.randomUUID().toString(), 1);
        var tally = TURNS.computeIfAbsent(flag, _ -> new Tally(UUID.randomUUID().toString(), new AtomicInteger()));
        return new Place(tally.key(), tally.raised().incrementAndGet());
    }

    /**
     * Puts {@code spawning}'s request to run {@code task} on JClaw's own files to the operator in this turn's web chat,
     * once {@link #refusalHere} found it may, and blocks this tool call alone until they answer, the turn ends or the
     * deadline passes ({@code telegram.approval.timeout-seconds}, JClaw's one approval timeout).
     */
    static Asked ask(Agent spawning, String task) {
        var conversationId = Objects.requireNonNull(ToolContext.conversationId(),
                "a request is asked only on a web-chat turn, once refusalHere has passed it");
        var wait = WAIT_OVERRIDE.isBound() ? WAIT_OVERRIDE.get() : configuredWait();
        var stopped = "Error: the turn ended (Stop, or the chat closed) before the operator answered the request to"
                + " edit JClaw's own files, so no coding run started.";
        var turnCancel = ToolContext.turnCancel();
        if (ToolContext.cancelled() || (turnCancel != null && turnCancel.get())) return new NotStarted(stopped);

        // All of it before the record, so a fence or a read that fails leaves no request the operator could answer.
        var fence = HarnessSandbox.JclawEditFence.current();
        var checkout = fence.checkout();
        var command = String.join(" ", SubagentAcpRunner.resolveAcpCommand());
        var writable = writableFolders(fence);
        var readOnly = readOnlyNames(fence);
        var ignoredReadOnly = ignoredReadOnly(fence);
        var developer = fence.developer();
        var ignoredWritable = developer ? List.<String>of()
                : HarnessSandbox.JclawEditFence.TEST_RESULTS.stream().map(n -> n + "/").toList();
        var hiddenInside = fence.hiddenInside().stream().map(p -> checkout.relativize(p).toString()).toList();
        var hiddenOutside = fence.hiddenOutside().stream().map(Path::toString).toList();
        var writableOutside = developer ? List.<String>of() : HarnessSandbox.jclawEditWritableOutside(harnessAllowances());
        var hiddenHome = developer ? List.<String>of() : HarnessSandbox.homeSecrets();
        var place = place();
        var id = UUID.randomUUID().toString();
        var toolCallId = ToolContext.toolCallId();
        var raisedAt = AppClock.now();
        var expiresAt = raisedAt.plus(wait);
        var fields = baseFields(task, spawning.name, place, toolCallId);
        fields.put("requestId", id);
        fields.put(JclawEditRecords.FIELD_STATE, JclawEditRecords.PENDING);
        fields.put("raisedAt", raisedAt.toString());
        fields.put("deadline", expiresAt.toString());
        var recordId = JclawEditRecords.insert(conversationId, fields);

        var request = new Request(id, conversationId, recordId, toolCallId, place.turn(), place.ordinal(),
                spawning.name, task, String.valueOf(fields.get("harness")), String.valueOf(fields.get("harnessName")),
                command, checkout.toString(), writable, readOnly, ignoredReadOnly, ignoredWritable, hiddenInside,
                hiddenOutside, writableOutside, hiddenHome, developer, raisedAt.toString(), expiresAt.toString());
        var waiting = new Waiting(request, ORDER.incrementAndGet(), new CompletableFuture<>());
        // Logged before the request can be answered, so the question always precedes its answer.
        EventLogger.info(SubagentSpawnTool.SUBAGENT_CHANNEL, spawning.name, null,
                "Asked the operator to approve a %s coding run that edits JClaw's own files: %s"
                        .formatted(request.harness(), quoted(task)));
        WAITING.put(id, waiting);
        Answer answer;
        try {
            NotificationBus.publishDetached(BUS_ASKED, request.toMap());
            // The delay runs on the JDK's scheduler, so the wait below parks untimed (JDK-8373224).
            CompletableFuture.delayedExecutor(wait.toNanos(), TimeUnit.NANOSECONDS,
                            r -> Thread.ofVirtual().name("jclaw-edit-timeout").start(r))
                    .execute(() -> close(id, LAPSE, "no answer in time"));
            try (var _ = ToolContext.onCancel(() -> close(id, CANCEL, "the turn ended"))) {
                answer = waiting.answer().join();
            }
        } finally {
            WAITING.remove(id, waiting);
        }
        var changes = new LinkedHashMap<String, Object>();
        return switch (answer.action()) {
            case APPROVE -> new Approval(request, fence, answer.at());
            case DECLINE -> {
                changes.put(JclawEditRecords.FIELD_STATE, JclawEditRecords.DECLINED);
                changes.put(JclawEditRecords.FIELD_ANSWERED_AT, answer.at().toString());
                JclawEditRecords.update(conversationId, recordId, changes);
                yield new NotStarted("Error: the operator declined the coding run that would edit JClaw's own files,"
                        + " so none started.");
            }
            case LAPSE -> {
                changes.put(JclawEditRecords.FIELD_STATE, JclawEditRecords.LAPSED);
                changes.put(JclawEditRecords.FIELD_REASON, JclawEditRecords.DEADLINE);
                JclawEditRecords.update(conversationId, recordId, changes);
                yield new NotStarted(lapsed(wait));
            }
            case TAINTED -> {
                changes.put(JclawEditRecords.FIELD_STATE, JclawEditRecords.NOT_ASKED);
                changes.put(JclawEditRecords.FIELD_REASON, JclawEditRecords.OUTSIDE_CONTENT);
                changes.put(JclawEditRecords.FIELD_ANSWERED_AT, answer.at().toString());
                JclawEditRecords.update(conversationId, recordId, changes);
                yield new NotStarted("Error: the operator approved the coding run that edits JClaw's own files, but"
                        + " this conversation read outside content while the request waited, which could have"
                        + " written it, so no coding run started.");
            }
            default -> {
                changes.put(JclawEditRecords.FIELD_STATE, JclawEditRecords.LAPSED);
                changes.put(JclawEditRecords.FIELD_REASON, JclawEditRecords.STOPPED);
                JclawEditRecords.update(conversationId, recordId, changes);
                yield new NotStarted(stopped);
            }
        };
    }

    /** What the agent is told when a request goes unanswered for {@code wait}, public so a test can pin its wording. */
    public static String lapsed(Duration wait) {
        return ("Error: the operator did not answer the request to edit JClaw's own files within %s, so no coding run"
                + " started.").formatted(McpElicitations.spoken(wait));
    }

    private static Duration configuredWait() {
        var seconds = ConfigService.getInt(DangerousActionGate.APPROVAL_TIMEOUT_KEY, DEFAULT_WAIT_SECONDS);
        return Duration.ofSeconds(seconds > 0 ? seconds : DEFAULT_WAIT_SECONDS);
    }

    /**
     * Whether JClaw would load an approved run's edits without a restart, so that they ran inside it, with its secrets,
     * before the operator read the diff: Play's DEV mode, in which every reload of changed {@code app/} classes,
     * {@code conf/routes} and templates happens, at the next request. A precompiled start ({@code -Dprecompiled=true},
     * as {@code jclaw.sh start} and a bundle make) runs in PROD, which {@code Play.init} forces, where Play reloads none
     * of JClaw's code.
     */
    private static boolean loadsEditedCode() {
        return (MODE_OVERRIDE.isBound() ? MODE_OVERRIDE.get() : Play.mode).isDev();
    }

    /**
     * Whether JClaw's folder is a git checkout, where git shows the operator the run's changes as a diff, the review an
     * approval rests on. With no {@code .git}, as on a bundle install, the fence keeps only its fixed list
     * ({@link HarnessSandbox.JclawEditFence#around}), and there is no source to fix, only what JClaw runs.
     */
    private static boolean inGitCheckout() {
        return HarnessSandbox.JclawEditFence.isSourceCheckout(applicationFolder());
    }

    /** JClaw's application folder, which a request is about: its git check reads it, and the fence is built around it. */
    static Path applicationFolder() {
        return FOLDER_OVERRIDE.isBound() ? FOLDER_OVERRIDE.get() : Play.applicationPath.toPath();
    }

    /**
     * The state the harness the run would start declares ({@link HarnessAdapter#sandboxAllowances}), all of it, though
     * the one-shot batch mode starts it without: the prompt may name more than the run writes, never less.
     */
    private static List<String> harnessAllowances() {
        var adapter = SubagentAcpRunner.resolveAdapter();
        return adapter == null ? List.of() : adapter.sandboxAllowances();
    }

    /** What in the checkout {@code fence} names and keeps the run from changing that exists, relative to it, a folder's ending in {@code /}. */
    static List<String> readOnlyNames(HarnessSandbox.JclawEditFence fence) {
        var names = new ArrayList<String>();
        for (var p : fence.namedUnchanged()) {
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) continue;
            var name = fence.checkout().relativize(p).toString();
            names.add(Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) ? name + "/" : name);
        }
        return names;
    }

    /** How many paths git ignores in the checkout {@code fence} keeps the run from changing besides those it names, as exist. */
    static int ignoredReadOnly(HarnessSandbox.JclawEditFence fence) {
        return (int) fence.ignoredUnchanged().stream().filter(p -> Files.exists(p, LinkOption.NOFOLLOW_LINKS)).count();
    }

    /**
     * The real folders directly in the checkout that the run may write, symlinks left out since a write through one
     * lands where it points: C-locale order with the dot-folders last, the order the prompt lists them in.
     */
    public static List<Folder> writableFolders(HarnessSandbox.JclawEditFence fence) {
        var checkout = fence.checkout();
        var closed = new HashSet<Path>(fence.unchanged());
        closed.addAll(fence.hiddenInside());
        var names = new ArrayList<String>();
        try (var entries = Files.list(checkout)) {
            names.addAll(entries.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && !closed.contains(p))
                    .map(p -> p.getFileName().toString()).toList());
        } catch (IOException e) {
            EventLogger.warn(SubagentSpawnTool.SUBAGENT_CHANNEL, "Could not list " + checkout + ": " + e.getMessage());
        }
        names.sort(Comparator.<String, Boolean>comparing(n -> n.startsWith(".")).thenComparing(JclawEditApprovals::byBytes));
        if (!fence.developer()) return names.stream().map(n -> new Folder(n, USED_OUTSIDE.get(n))).toList();
        var workspaces = SandboxHiddenRoots.canonical(WorkspaceFiles.workspaceRoot());
        var workspacesName = checkout.equals(workspaces.getParent()) ? String.valueOf(workspaces.getFileName()) : null;
        return names.stream().map(n -> new Folder(n,
                n.equals(workspacesName) ? WORKSPACES_USED_OUTSIDE : USED_OUTSIDE_DEVELOPER.get(n))).toList();
    }

    private static int byBytes(String a, String b) {
        return Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /** The requests waiting in {@code conversationId}, oldest first. */
    public static List<Request> pendingFor(long conversationId) {
        return WAITING.values().stream()
                .filter(w -> w.request().conversationId() == conversationId)
                .sorted(Comparator.comparingLong(Waiting::order))
                .map(Waiting::request)
                .toList();
    }

    /** The records of the requests waiting in this process, which a sweep for a restart must leave alone. */
    public static Set<Long> liveRecordIds() {
        var live = new HashSet<Long>();
        for (var w : WAITING.values()) {
            if (w.request().recordId() != null) live.add(w.request().recordId());
        }
        return live;
    }

    /**
     * The operator's answer to the request {@code id}: {@link #APPROVE} or {@link #DECLINE}. An approval is checked
     * against the conversation once more: a call of the same turn may have read outside content while the request
     * waited, and then nothing starts.
     */
    public static Outcome resolve(String id, @Nullable String action) {
        var waiting = WAITING.get(id);
        if (waiting == null) return new Outcome.NotPending();
        if (!APPROVE.equals(action) && !DECLINE.equals(action)) {
            return new Outcome.Refused("Field 'action' must be approve or decline");
        }
        var taken = APPROVE.equals(action) ? APPROVE : DECLINE;
        if (taken.equals(APPROVE) && ConversationService.hasReadOutsideContent(waiting.request().conversationId())) {
            return close(id, TAINTED, "the conversation read outside content while it waited")
                    ? new Outcome.Tainted(TAINTED_ANSWER) : new Outcome.NotPending();
        }
        var why = taken.equals(APPROVE) ? "the operator approved" : "the operator declined";
        return close(id, taken, why) ? new Outcome.Answered(taken) : new Outcome.NotPending();
    }

    /**
     * Test seam: the wait before an unanswered request lapses is {@code wait} while {@code body} runs on this thread.
     * {@code CapabilityRulesTest} fails the build if anything in {@code app/} calls it.
     */
    public static <T> T callWithWaitForTest(Duration wait, Supplier<T> body) {
        if (wait.isZero() || wait.isNegative()) throw new IllegalArgumentException("wait must be positive: " + wait);
        return ScopedValue.where(WAIT_OVERRIDE, wait).call(body::get);
    }

    /**
     * Test seam: JClaw is taken to run in {@code mode} while {@code body} runs on this thread, in place of
     * {@code Play.mode}, which the test runner starts in DEV. {@code CapabilityRulesTest} fails the build if anything in
     * {@code app/} calls it.
     */
    public static <T> T callWithPlayModeForTest(Play.Mode mode, Supplier<T> body) {
        return ScopedValue.where(MODE_OVERRIDE, mode).call(body::get);
    }

    /**
     * Test seam: JClaw's folder is taken to be {@code folder} where a request to edit JClaw's own files, and the recheck
     * once it is approved, check that it is a git checkout and work out its fence, while {@code body} runs on this
     * thread, in place of {@code Play.applicationPath}, which is the test runner's checkout. What the fence hides stays
     * where JClaw keeps it. The launch is not covered: an approved run works in {@code Play.applicationPath}, so a test
     * must not let one start inside {@code body}, where its harness could write to the test runner's checkout.
     * {@code CapabilityRulesTest} fails the build if anything in {@code app/} calls it.
     */
    public static <T> T callWithApplicationFolderForTest(Path folder, Supplier<T> body) {
        return ScopedValue.where(FOLDER_OVERRIDE, folder).call(body::get);
    }

    /** Closes the request {@code id} with {@code action}; false when it was closed already. */
    private static boolean close(String id, String action, String why) {
        var waiting = WAITING.remove(id);
        if (waiting == null) return false;
        var request = waiting.request();
        EventLogger.info(SubagentSpawnTool.SUBAGENT_CHANNEL, request.agent(), null,
                "The coding run that would edit JClaw's own files: %s (%s): %s".formatted(action, why, quoted(request.task())));
        var answered = new Answer(action, AppClock.now());
        var closed = new LinkedHashMap<String, Object>();
        closed.put("id", id);
        closed.put("conversationId", request.conversationId());
        closed.put("recordId", request.recordId());
        closed.put("action", action);
        // Announced before the waiting call is released, so by the time it returns its close is queued for every client.
        try {
            NotificationBus.publishDetached(BUS_CLOSED, closed);
        } finally {
            waiting.answer().complete(answered);
        }
        return true;
    }

    /** The harness's name for people: the built-in harness's own, else the command's program. */
    static String harnessName(String harness, List<String> command) {
        var builtIn = AcpHarnessProbe.HARNESSES.stream().filter(h -> h.id().equals(harness)).findFirst().orElse(null);
        if (builtIn != null) return builtIn.displayName();
        if (command.isEmpty()) return harness;
        var program = command.getFirst();
        return program.substring(program.lastIndexOf('/') + 1);
    }

    private static String originName(String origin) {
        if (ChannelType.TELEGRAM.value.equals(origin)) return "Telegram";
        if (ChannelType.SLACK.value.equals(origin)) return "Slack";
        if (ChannelType.WHATSAPP.value.equals(origin)) return "WhatsApp";
        if (ChannelType.VOICE.value.equals(origin)) return "voice mode";
        if (APP_ORIGIN.equals(origin)) return "a hosted app";
        if (API_ORIGIN.equals(origin)) return "the API, where no one watches the turn";
        return origin;
    }

    private static String quoted(String task) {
        var line = task.strip().replaceAll("\\s+", " ");
        return "\"" + (line.length() > LOGGED_TASK_CHARS ? line.substring(0, LOGGED_TASK_CHARS) + "…" : line) + "\"";
    }
}
