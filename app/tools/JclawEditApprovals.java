package tools;

import agents.ToolContext;
import mcp.McpElicitations;
import mcp.McpViewTools;
import models.Agent;
import org.jspecify.annotations.Nullable;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.SubagentRegistry;
import utils.AppClock;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * JF-339: a coding run that edits JClaw's own files ({@code subagent_spawn} with {@code editJclaw=true}) starts only
 * once the operator approves it in the web chat. Only a turn of the operator's own web chat may ask, one no task, guest
 * or subagent runs and whose conversation has read no outside content, since outside text could have written the
 * request. The request names the run's task, its harness and the folders it may then write, and waits on its own tool
 * call alone; a decline, no answer within {@link #ANSWER_WAIT}, or the turn ending starts nothing. It is this registry's
 * own question, so {@code tool.approval.offChannelPolicy} and standing tool grants never answer it.
 *
 * <p>The registry is in memory: a restart drops a waiting request along with the call behind it.
 */
public final class JclawEditApprovals {

    public static final Duration ANSWER_WAIT = Duration.ofMinutes(5);
    /** Bus event: a request is waiting. Payload: the {@link Request}'s fields. */
    public static final String BUS_ASKED = "codingrun.jclawedit";
    /** Bus event: a request is answered or gone. Payload: {@code id}, {@code conversationId}, {@code action}. */
    public static final String BUS_CLOSED = "codingrun.jclawedit.closed";
    public static final String APPROVE = "approve";
    public static final String DECLINE = "decline";
    /** The closing action of a request nobody answered in time. */
    public static final String LAPSE = "lapse";
    /** The closing action of a request whose turn ended first: Stop, or the chat closing. */
    public static final String CANCEL = "cancel";

    /** How much of a task an audit line quotes; the request itself carries it whole. */
    private static final int LOGGED_TASK_CHARS = 500;

    private static final ScopedValue<Duration> WAIT_OVERRIDE = ScopedValue.newInstance();
    private static final ConcurrentHashMap<String, Waiting> WAITING = new ConcurrentHashMap<>();
    private static final AtomicLong ORDER = new AtomicLong();

    private JclawEditApprovals() {}

    /**
     * A coding run waiting for the operator's approval to edit JClaw's own files, as the chat page shows it.
     *
     * @param agent      the agent whose turn asks
     * @param harness    the coding harness the run starts ({@code subagent.acp.harness})
     * @param command    the command that starts it ({@code subagent.acp.command})
     * @param writable   the folders the run may write once approved: JClaw's checkout
     * @param exceptions the folders inside {@code writable} it may neither write nor read: JClaw's secret folders
     */
    public record Request(String id, long conversationId, String agent, String task, String harness, String command,
                          List<String> writable, List<String> exceptions, String expiresAt) {

        Map<String, Object> toBus() {
            var out = new LinkedHashMap<String, Object>();
            out.put("id", id);
            out.put("conversationId", conversationId);
            out.put("agent", agent);
            out.put("task", task);
            out.put("harness", harness);
            out.put("command", command);
            out.put("writable", writable);
            out.put("exceptions", exceptions);
            out.put("expiresAt", expiresAt);
            return out;
        }
    }

    private record Waiting(Request request, long order, CompletableFuture<String> action) {}

    /** What became of the operator's answer to a request. */
    public sealed interface Outcome {
        /** The request is closed with {@code action}. */
        record Answered(String action) implements Outcome {}
        /** No request waits under that id: answered already, lapsed, or never asked. */
        record NotPending() implements Outcome {}
        /** The answer was refused; the request stays open. */
        record Refused(String message) implements Outcome {}
    }

    /**
     * Null when the turn on this thread may ask the operator to approve {@code spawning}'s edit of JClaw's own files,
     * else what the agent is told; nothing is asked or started then.
     */
    static @Nullable String refusalHere(Agent spawning) {
        var why = whyUnasked(spawning);
        if (why == null) return null;
        EventLogger.info(SubagentSpawnTool.SUBAGENT_CHANNEL, spawning.name, null,
                "Refused a coding run that would edit JClaw's own files: this turn cannot ask the operator, since " + why);
        return "Error: editJclaw needs the operator's approval in the web chat, and this turn cannot ask for it: "
                + why + ". No coding run started.";
    }

    private static @Nullable String whyUnasked(Agent spawning) {
        if (spawning.parentAgent != null || SubagentRegistry.inSubagentTurn()) return "it is a subagent's turn";
        if (ToolContext.taskRunId() != null || ToolContext.noParentChat()) return "it is a task's run";
        if (!McpViewTools.webChatDispatchOrNot()) return "it is not a turn of the operator's own web chat";
        // The same turns an MCP server's form waits on: one whose Stop can end the wait, and not an /api/chat/send call's.
        if (!McpElicitations.offeredHere()) return "no one watches it, so no one could answer";
        var conversationId = ToolContext.conversationId();
        if (conversationId == null || ConversationService.hasReadOutsideContent(conversationId)) {
            return "this conversation has read outside content, which could have written the request";
        }
        return null;
    }

    /**
     * Puts {@code spawning}'s request to run {@code task} on JClaw's own files to the operator in this turn's web chat,
     * once {@link #refusalHere} found it may, and blocks this tool call alone until they answer, the turn ends or the
     * wait runs out. Null once they approve, else what the agent is told; nothing is started then.
     */
    static @Nullable String ask(Agent spawning, String task) {
        var conversationId = Objects.requireNonNull(ToolContext.conversationId(),
                "a request is asked only on a web-chat turn, once refusalHere has passed it");
        var wait = WAIT_OVERRIDE.orElse(ANSWER_WAIT);
        var stopped = "Error: the turn ended (Stop, or the chat closed) before the operator answered the request to"
                + " edit JClaw's own files, so no coding run started.";
        var turnCancel = ToolContext.turnCancel();
        if (ToolContext.cancelled() || (turnCancel != null && turnCancel.get())) return stopped;
        var fence = HarnessSandbox.JclawEditFence.current();
        var harness = SubagentAcpRunner.resolveHarnessId();
        var command = String.join(" ", SubagentAcpRunner.resolveAcpCommand());
        var id = UUID.randomUUID().toString();
        var request = new Request(id, conversationId, spawning.name, task, harness, command,
                List.of(fence.checkout().toString()), fence.exceptions().stream().map(Path::toString).toList(),
                AppClock.now().plus(wait).toString());
        var waiting = new Waiting(request, ORDER.incrementAndGet(), new CompletableFuture<>());
        // Logged before the request can be answered, so the question always precedes its answer.
        EventLogger.info(SubagentSpawnTool.SUBAGENT_CHANNEL, spawning.name, null,
                "Asked the operator to approve a %s coding run that edits JClaw's own files: %s"
                        .formatted(harness, quoted(task)));
        WAITING.put(id, waiting);
        try {
            NotificationBus.publishDetached(BUS_ASKED, request.toBus());
            // The delay runs on the JDK's scheduler, so the wait below parks untimed (JDK-8373224).
            CompletableFuture.delayedExecutor(wait.toNanos(), TimeUnit.NANOSECONDS,
                            r -> Thread.ofVirtual().name("jclaw-edit-timeout").start(r))
                    .execute(() -> close(id, LAPSE, "no answer in time"));
            String action;
            try (var _ = ToolContext.onCancel(() -> close(id, CANCEL, "the turn ended"))) {
                action = waiting.action().join();
            }
            return switch (action) {
                case APPROVE -> null;
                case DECLINE -> "Error: the operator declined the coding run that would edit JClaw's own files, so none"
                        + " started.";
                case LAPSE -> ("Error: the operator did not answer the request to edit JClaw's own files within %s, so"
                        + " no coding run started.").formatted(spoken(wait));
                default -> stopped;
            };
        } finally {
            WAITING.remove(id, waiting);
        }
    }

    /** The requests waiting in {@code conversationId}, oldest first. */
    public static List<Request> pendingFor(long conversationId) {
        return WAITING.values().stream()
                .filter(w -> w.request().conversationId() == conversationId)
                .sorted(Comparator.comparingLong(Waiting::order))
                .map(Waiting::request)
                .toList();
    }

    /** The operator's answer to the request {@code id}: {@link #APPROVE} or {@link #DECLINE}. */
    public static Outcome resolve(String id, @Nullable String action) {
        if (!WAITING.containsKey(id)) return new Outcome.NotPending();
        var taken = APPROVE.equals(action) ? APPROVE : DECLINE.equals(action) ? DECLINE : null;
        if (taken == null) return new Outcome.Refused("Field 'action' must be approve or decline");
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

    /** Closes the request {@code id} with {@code action}; false when it was closed already. */
    private static boolean close(String id, String action, String why) {
        var waiting = WAITING.remove(id);
        if (waiting == null) return false;
        var request = waiting.request();
        EventLogger.info(SubagentSpawnTool.SUBAGENT_CHANNEL, request.agent(), null,
                "The coding run that would edit JClaw's own files: %s (%s): %s".formatted(action, why, quoted(request.task())));
        waiting.action().complete(action);
        var closed = new LinkedHashMap<String, Object>();
        closed.put("id", id);
        closed.put("conversationId", request.conversationId());
        closed.put("action", action);
        NotificationBus.publishDetached(BUS_CLOSED, closed);
        return true;
    }

    private static String quoted(String task) {
        var line = task.strip().replaceAll("\\s+", " ");
        return "\"" + (line.length() > LOGGED_TASK_CHARS ? line.substring(0, LOGGED_TASK_CHARS) + "…" : line) + "\"";
    }

    /** {@code 5 minutes}, or milliseconds below a whole minute: {@code 200 ms}. */
    private static String spoken(Duration d) {
        if (d.toSeconds() >= 60 && d.toMillis() % 60_000 == 0) {
            var minutes = d.toMinutes();
            return minutes + (minutes == 1 ? " minute" : " minutes");
        }
        return d.toMillis() + " ms";
    }
}
