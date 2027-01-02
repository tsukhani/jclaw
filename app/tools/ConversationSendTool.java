package tools;

import agents.ToolAction;
import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Message;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import services.ConversationService;
import services.ConversationTurnStream;
import services.SubagentRegistry;
import services.Tx;
import utils.GsonHolder;
import utils.JsonArgs;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * JCLAW-326: bidirectional parent↔child message send for the
 * {@code conversation_send} AC. One tool, two directions, dispatched by the
 * {@code target} param (and inferred from the caller's role when omitted).
 *
 * <p><b>Direction.</b> The caller's run is the one its turn executes
 * ({@link SubagentRegistry#currentRun}), never one found by its agent: an agent
 * the operator hands work to can be the child of several running runs at once,
 * and in its own chat it is the child of none (JF-85). In a running child's turn
 * {@code target} defaults to {@code "parent"}, unless {@code runId} names another
 * run; otherwise it defaults to {@code "child"} and {@code runId} becomes
 * required. The caller can override either default by passing {@code target}
 * explicitly.
 *
 * <p><b>Parent→child.</b> Appends a USER-role message to the named child's
 * conversation, stamped with {@code messageKind="subagent_send"} +
 * metadata carrying the source agent id. The child sees the message on its
 * next turn via the standard
 * {@link ConversationService#loadRecentMessages} path; fire-and-forget,
 * does not block the parent's tool-call loop.
 *
 * <p><b>Child→parent.</b> Appends a USER-role message to the parent
 * conversation of the run the child's turn executes. Same
 * {@code messageKind="subagent_send"} stamp with a {@code source: "child"}
 * discriminator. The parent's LLM sees the message on its next turn (or
 * when it next runs after a queue trigger). Does <em>not</em> wake or
 * interrupt the parent — the AC's "doesn't block" semantics map to the
 * Radarr-monitor use case: emit-and-continue, the parent picks up the
 * message naturally.
 *
 * <p><b>Why USER role for both directions.</b>
 * {@link agents.MessageHydrator} hands the LLM a USER row as the user's input and a
 * SYSTEM announce as its own reply. For conversation_send the calling agent's
 * intent is to deliver content the other side should see, so USER is the
 * right role for both legs.
 *
 * <p><b>Turns others read.</b> On a turn the owner does not read alone, a send to a
 * child reaches only a run within {@link ConversationToolReach.RunReach}, and a send to
 * the parent goes only from the conversation of the run it is for: an agent the operator
 * handed work to can be answering a guest's chat at the same time.
 *
 * <p><b>{@code payloadType}.</b> Accepted and stored in metadata, but the
 * message {@code content} is the raw string verbatim — no transcoding. The
 * field exists so the AC's contract is honored without lying about
 * rendering; future stories may render JSON / markdown payloads
 * differently in the chat UI.
 */
public class ConversationSendTool implements ToolRegistry.Tool {

    public static final String TOOL_NAME = "conversation_send";

    /** {@link Message#messageKind} discriminator the chat UI keys off to
     *  render conversation_send rows distinctly from organic user input. */
    public static final String MESSAGE_KIND = "subagent_send";

    private static final String PARAM_TARGET = "target";
    private static final String PARAM_RUN_ID = "runId";
    private static final String PARAM_MESSAGE = "message";
    private static final String PARAM_PAYLOAD_TYPE = "payloadType";

    private static final String TARGET_PARENT = "parent";
    private static final String TARGET_CHILD = "child";

    /** The metadata {@code source} of the row a parent's send writes in its child's conversation. */
    public static final String SOURCE_PARENT = TARGET_PARENT;
    private static final Set<String> ALLOWED_TARGETS = Set.of(TARGET_PARENT, TARGET_CHILD);

    private static final String DEFAULT_PAYLOAD_TYPE = "text";
    private static final List<String> ALLOWED_PAYLOAD_TYPES = List.of("text", "json", "markdown");

    private static final String ERR_RUN_ID = "Error: runId ";
    private static final String NOT_A_RUNS_TURN = "Error: target=\"parent\" works only in a running subagent's own "
            + "turn, and this turn is not one.";

    @Override
    public String name() { return TOOL_NAME; }

    @Override
    public String category() { return "System"; }

    @Override
    public String icon() { return "chat-bubble"; }

    @Override
    public String shortDescription() {
        return "Send a message between a parent agent and one of its running subagents.";
    }

    @Override
    public List<ToolAction> actions() {
        return List.of(
                new ToolAction("send",
                        "Append a message to a parent or child conversation; fire-and-forget."));
    }

    @Override
    public String description() {
        return """
                Send a message between this agent and a related subagent run, without blocking. \
                Use this from a PARENT to nudge a running child (target="child" + the runId from \
                subagent_spawn) — the message is appended to the child's conversation as user input \
                and the child sees it on its next turn. Use this from a CHILD to push a status \
                update back to its parent (target="parent" — no runId needed, it goes to the parent of \
                the run you are working on). The parent sees the message on its \
                next turn; it is not woken or interrupted. \
                Required: `message` (the text to deliver). \
                Optional: `target` (parent|child; defaults to "parent" in a running child's turn \
                unless `runId` names another run, "child" otherwise), `runId` (required when target="child"), \
                `payloadType` (text|json|markdown; recorded in metadata, content is delivered \
                verbatim). In a chat others read, such as a guest's or a group's, target="child" \
                reaches only a run started from that chat.""";
    }

    @Override
    public String summary() {
        return "Send a fire-and-forget message between parent and subagent.";
    }

    @Override
    public Map<String, Object> parameters() {
        var props = new LinkedHashMap<String, Object>();
        props.put(PARAM_TARGET, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.ENUM, List.of(TARGET_PARENT, TARGET_CHILD),
                SchemaKeys.DESCRIPTION,
                "Delivery direction. \"parent\" appends to the parent conversation of "
                        + "this child's active run; \"child\" appends to the named child's "
                        + "conversation (runId required). When omitted, \"parent\" in a "
                        + "running child's turn unless runId names another run, \"child\" "
                        + "otherwise."));
        props.put(PARAM_RUN_ID, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION,
                "Run id of the target child (required when target=\"child\"; ignored "
                        + "when target=\"parent\")."));
        props.put(PARAM_MESSAGE, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION, "The message content to deliver (required)."));
        props.put(PARAM_PAYLOAD_TYPE, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.ENUM, ALLOWED_PAYLOAD_TYPES,
                SchemaKeys.DESCRIPTION,
                "Hint about the message's structure (recorded in metadata, content "
                        + "is still delivered verbatim). Defaults to \"text\"."));
        return Map.of(
                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                SchemaKeys.PROPERTIES, props,
                SchemaKeys.REQUIRED, List.of(PARAM_MESSAGE)
        );
    }

    /** Mutates Message + Conversation rows on a target the caller may share
     *  with concurrent runs; keep serial within a turn to avoid interleaved
     *  appends. */
    @Override
    public boolean parallelSafe() { return false; }

    /** Subagent-lifecycle group: shared with {@link SubagentSpawnTool} so a
     *  same-turn {@code subagent_spawn} + {@code conversation_send} pair
     *  serializes. Without this, send's SubagentRun lookup races spawn's
     *  INSERT commit — surfacing as "no SubagentRun found for runId X" for a
     *  row the same turn just created. */
    @Override
    public String serializationGroup() { return "subagent_lifecycle"; }

    @Override
    public String execute(String argsJson, Agent callingAgent) {
        var args = JsonParser.parseString(argsJson).getAsJsonObject();
        var message = JsonArgs.optString(args, PARAM_MESSAGE);
        if (message == null || message.isBlank()) {
            return "Error: 'message' is required.";
        }
        var explicitTarget = JsonArgs.optString(args, PARAM_TARGET);
        if (explicitTarget != null && !explicitTarget.isBlank()
                && !ALLOWED_TARGETS.contains(explicitTarget.toLowerCase(Locale.ROOT))) {
            return "Error: 'target' must be one of " + ALLOWED_TARGETS
                    + " (got '" + explicitTarget + "').";
        }
        var payloadType = JsonArgs.optString(args, PARAM_PAYLOAD_TYPE);
        if (payloadType == null || payloadType.isBlank()) {
            payloadType = DEFAULT_PAYLOAD_TYPE;
        } else if (!ALLOWED_PAYLOAD_TYPES.contains(payloadType.toLowerCase(Locale.ROOT))) {
            return "Error: 'payloadType' must be one of " + ALLOWED_PAYLOAD_TYPES
                    + " (got '" + payloadType + "').";
        }
        var runIdStr = JsonArgs.optString(args, PARAM_RUN_ID);
        Long explicitRunId = null;
        if (runIdStr != null && !runIdStr.isBlank()) {
            try {
                explicitRunId = Long.parseLong(runIdStr);
            } catch (NumberFormatException _) {
                return "Error: 'runId' must be numeric (got '" + runIdStr + "').";
            }
        }
        final var finalMessage = message;
        final var finalPayloadType = payloadType.toLowerCase(Locale.ROOT);
        final var finalExplicitTarget = explicitTarget != null ? explicitTarget.toLowerCase(Locale.ROOT) : null;
        final var finalExplicitRunId = explicitRunId;
        final var callingAgentId = callingAgent.id;
        var runs = ConversationToolReach.RunReach.ofTurn();
        var conversationId = ToolContext.conversationId();
        return Tx.run(() -> dispatch(callingAgentId, finalExplicitTarget, finalExplicitRunId,
                finalMessage, finalPayloadType, runs, conversationId));
    }

    /** Resolve target direction + invoke the appropriate writer. Must run
     *  inside an active Tx. */
    private static String dispatch(Long callingAgentId, @Nullable String explicitTarget, @Nullable Long explicitRunId,
                                    String message, String payloadType, ConversationToolReach.RunReach runs,
                                    @Nullable Long conversationId) {
        var callerAsChildRun = callerAsChildRun(callingAgentId);
        var target = explicitTarget != null ? explicitTarget : defaultTarget(callerAsChildRun, explicitRunId);
        if (TARGET_PARENT.equals(target)) {
            if (callerAsChildRun == null) return NOT_A_RUNS_TURN;
            if (!runs.ownerTurn() && !runsIn(callerAsChildRun, conversationId)) {
                return "Error: others read this turn, so conversation_send reaches a parent only from the conversation "
                        + "of the run it is in, and this turn is not in runId " + callerAsChildRun.id + "'s.";
            }
            return sendToParent(callerAsChildRun, callingAgentId, message, payloadType);
        }
        // target == "child"
        if (explicitRunId == null) {
            return "Error: target=\"child\" requires 'runId'.";
        }
        return sendToChild(explicitRunId, callingAgentId, message, payloadType, runs);
    }

    private static boolean runsIn(SubagentRun run, @Nullable Long conversationId) {
        return conversationId != null && run.childConversation != null
                && conversationId.equals(run.childConversation.id);
    }

    private static String defaultTarget(@Nullable SubagentRun callerAsChildRun, @Nullable Long runId) {
        boolean toParent = callerAsChildRun != null && (runId == null || runId.equals(callerAsChildRun.id));
        return toParent ? TARGET_PARENT : TARGET_CHILD;
    }

    /** The run this turn executes as {@code callingAgentId}, or null when it executes none or one that has ended. */
    private static @Nullable SubagentRun callerAsChildRun(Long callingAgentId) {
        var bound = SubagentRegistry.currentRun();
        if (bound == null) return null;
        var run = (SubagentRun) SubagentRun.findById(bound.runId());
        boolean callersOwn = run != null && run.status == SubagentRun.Status.RUNNING
                && callingAgentId.equals(run.childAgent.id);
        return callersOwn ? run : null;
    }

    /** Parent→child: append USER message to the child conversation. */
    private static String sendToChild(Long runId, Long callingAgentId,
                                       String message, String payloadType, ConversationToolReach.RunReach runs) {
        var run = (SubagentRun) SubagentRun.findById(runId);
        if (run == null) {
            return "Error: no SubagentRun found for runId " + runId + ".";
        }
        if (run.parentAgent == null || !callingAgentId.equals(run.parentAgent.id)) {
            return ERR_RUN_ID + runId + " is not owned by the calling agent.";
        }
        if (!runs.reaches(runId)) {
            return "Error: others read this turn, so conversation_send reaches only a run started from its "
                    + "conversation or task, and runId " + runId + " was not.";
        }
        if (run.status != SubagentRun.Status.RUNNING) {
            return "Error: cannot send to child of runId " + runId + " — run is "
                    + run.status.name().toLowerCase() + ", not RUNNING.";
        }
        var childConv = run.childConversation;
        if (childConv == null) {
            return ERR_RUN_ID + runId + " has no child conversation (audit row is malformed).";
        }
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("source", SOURCE_PARENT);
        metadata.put(PARAM_RUN_ID, run.id);
        metadata.put("parentAgentId", run.parentAgent.id);
        if (!DEFAULT_PAYLOAD_TYPE.equals(payloadType)) metadata.put(PARAM_PAYLOAD_TYPE, payloadType);
        var msg = stampAsSubagentSend(childConv, message, metadata);
        // Committed with the text, as a spawn's task marks the conversation it starts (JF-719).
        if (ToolContext.readOutsideBeforeCall()) ConversationService.markReadOutsideContent(childConv.id);
        var payload = new LinkedHashMap<String, Object>();
        payload.put("action", "sent");
        payload.put("direction", "parent_to_child");
        payload.put(PARAM_RUN_ID, String.valueOf(run.id));
        payload.put("childConversationId", String.valueOf(childConv.id));
        payload.put("messageId", String.valueOf(msg.id));
        return GsonHolder.GSON.toJson(payload, Map.class);
    }

    /** Child→parent: append USER message to the parent conversation. */
    private static String sendToParent(SubagentRun run, Long callingAgentId,
                                        String message, String payloadType) {
        var parentConv = run.parentConversation;
        if (parentConv == null) {
            return ERR_RUN_ID + run.id + " was started by a task fire and has no parent conversation to send to.";
        }
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("source", TARGET_CHILD);
        metadata.put(PARAM_RUN_ID, run.id);
        metadata.put("childAgentId", callingAgentId);
        if (!DEFAULT_PAYLOAD_TYPE.equals(payloadType)) metadata.put(PARAM_PAYLOAD_TYPE, payloadType);
        var msg = stampAsSubagentSend(parentConv, message, metadata);
        // Committed with the text, since the spawn call's own mark is written only once its tool round ends.
        ConversationService.markReadOutsideContent(parentConv.id);
        var payload = new LinkedHashMap<String, Object>();
        payload.put("action", "sent");
        payload.put("direction", "child_to_parent");
        payload.put(PARAM_RUN_ID, String.valueOf(run.id));
        payload.put("parentConversationId", String.valueOf(parentConv.id));
        payload.put("messageId", String.valueOf(msg.id));
        return GsonHolder.GSON.toJson(payload, Map.class);
    }

    /** Append a USER-role message of {@link #MESSAGE_KIND} and tell the conversation's open views. */
    private static Message stampAsSubagentSend(Conversation conv, String message,
                                                Map<String, Object> metadata) {
        var msg = ConversationService.appendUserMessage(conv, message, null, null,
                new Message.Kind(MESSAGE_KIND, GsonHolder.GSON.toJson(metadata, Map.class)));
        // The row is the other side's, so no turn's frames there carry it.
        ConversationTurnStream.rowsSaved(conv.id);
        return msg;
    }
}
