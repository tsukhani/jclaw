package tools;

import agents.ToolAction;
import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Message;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import services.Tx;
import utils.GsonHolder;
import utils.JsonArgs;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JCLAW-274: read a subagent run's child conversation transcript.
 *
 * <p>Companion to {@link SubagentSpawnTool} / {@link SubagentYieldTool}.
 * The parent agent (or an operator using the slash command — see
 * {@code /subagent history} in {@link slash.Commands}) calls this tool with
 * a {@code runId} returned from a prior spawn; the tool validates the
 * caller owns the run, then returns the child conversation's full message
 * list (role, content, tool calls, tool results, timestamps, kind/metadata)
 * for inspection or programmatic post-processing.
 *
 * <p><b>Permission model.</b> The calling agent must equal the
 * {@link SubagentRun#parentAgent} — a subagent transcript is readable only by the
 * parent agent that spawned it. JClaw is single-operator: there is
 * no operator-role / RBAC / multi-user concept, so this parent-agent equality is the
 * gate (a tool call is always made by a concrete agent context). On a turn the owner
 * does not read alone ({@link ConversationToolReach#ownerTurn}), the run must also have
 * started from the conversation in progress, or for a task fire from that fire, since
 * the agent's runs include those it started for the operator (JF-1033).
 *
 * <p><b>Size + pagination.</b> The message <em>count</em> is bounded, not
 * per-message content: the child's messages already obey JClaw's other caps
 * ({@link SubagentSpawnTool#ANNOUNCE_REPLY_MAX_CHARS}, each tool's own return
 * size), so only the count can grow unboundedly. {@link #DEFAULT_LIMIT} is 50
 * (JCLAW-326) with a hard cap of {@link #MAX_LIMIT}; {@code beforeMessageId}
 * pages back through the rest.
 */
public class ConversationHistoryTool implements ToolRegistry.Tool {

    public static final String TOOL_NAME = "conversation_history";

    private static final String PARAM_RUN_ID = "runId";

    /** Default number of messages returned per call. JCLAW-326: 50 per AC. */
    static final int DEFAULT_LIMIT = 50;

    /** Hard ceiling on the messages-per-call parameter. A caller that
     *  explicitly asks for more will be clamped silently — the LLM has no
     *  business getting 10,000 rows in a single tool turn. */
    static final int MAX_LIMIT = 200;

    @Override
    public String name() { return TOOL_NAME; }

    @Override
    public String category() { return "System"; }

    @Override
    public String icon() { return "history"; }

    @Override
    public String shortDescription() {
        return "Read the full message list (role, content, tool calls/results, timestamps) for a subagent run's child conversation.";
    }

    @Override
    public List<ToolAction> actions() {
        return List.of(
                new ToolAction("history",
                        "Return the child conversation's transcript for a given subagent run id."));
    }

    @Override
    public String description() {
        return """
                Read the full message list for the child conversation of a previously-spawned \
                subagent run. Returns role, content, tool calls/results, message kind/metadata, \
                and timestamps for each message. Use this to inspect what the child actually did \
                (multi-turn reasoning, tool invocations, intermediate replies) after a \
                subagent_spawn or subagent_yield call has terminated. \
                Required: `runId` (the run id returned from subagent_spawn). \
                Optional: `limit` (1-200, default 50), `beforeMessageId` (cursor — return only \
                messages with id < this value; use to page back through long transcripts). \
                Permission: the calling agent must be the run's parent agent. In a chat others \
                read, such as a guest's or a group's, only a run started from that chat is \
                readable.""";
    }

    @Override
    public String summary() {
        return "Read the child conversation transcript for a subagent run id.";
    }

    @Override
    public Map<String, Object> parameters() {
        var props = new LinkedHashMap<String, Object>();
        props.put(PARAM_RUN_ID, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION,
                "Run id returned by a prior subagent_spawn call (required)."));
        props.put("limit", Map.of(SchemaKeys.TYPE, SchemaKeys.INTEGER,
                SchemaKeys.DESCRIPTION,
                "Maximum messages to return (1-" + MAX_LIMIT + ", default " + DEFAULT_LIMIT + ")."));
        props.put("beforeMessageId", Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                SchemaKeys.DESCRIPTION,
                "Pagination cursor: return only messages with id < this value. "
                        + "Use the smallest id from a previous page to walk back through history."));
        return Map.of(
                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                SchemaKeys.PROPERTIES, props,
                SchemaKeys.REQUIRED, List.of(PARAM_RUN_ID)
        );
    }

    /** Read-only — safe to interleave with other tool calls in the same turn. */
    @Override
    public boolean parallelSafe() { return true; }

    /** Subagent-lifecycle group: shared with {@link SubagentSpawnTool} and
     *  {@link SubagentYieldTool} so a same-turn {@code subagent_spawn} +
     *  {@code conversation_history} pair serializes. Without this, the model
     *  can emit both tool calls in one assistant message and history's
     *  findById would race spawn's SubagentRun INSERT commit — surfacing as
     *  "no SubagentRun found for runId X" for a row the same turn just
     *  created. {@link #parallelSafe()} stays {@code true} (this tool only
     *  reads); the group constraint is what serializes against the writers. */
    @Override
    public String serializationGroup() { return "subagent_lifecycle"; }

    @Override
    public String execute(String argsJson, Agent callingAgent) {
        var args = JsonParser.parseString(argsJson).getAsJsonObject();
        var parsed = parseArgs(args);
        if (parsed.error() != null) return parsed.error();

        final var runId = parsed.runId();
        final var limit = parsed.limit();
        final var beforeId = parsed.beforeMessageId();
        final var callingAgentId = callingAgent.id;
        var ownerTurn = ConversationToolReach.ownerTurn();
        var conversationId = ToolContext.conversationId();
        var taskRunId = ToolContext.taskRunId();
        return Tx.run(() -> {
            var run = (SubagentRun) SubagentRun.findById(runId);
            if (run == null) {
                return "Error: no SubagentRun found for runId " + runId + ".";
            }
            // Parent-ownership gate — the whole permission model (see class doc) is this equality.
            if (run.parentAgent == null || !callingAgentId.equals(run.parentAgent.id)) {
                return "Error: runId " + runId + " is not owned by the calling agent.";
            }
            if (!ownerTurn && !startedHere(run, conversationId, taskRunId)) {
                return "Error: others read this turn, so conversation_history reads only a run started from its "
                        + "conversation or task, and runId " + runId + " was not.";
            }
            var childConv = run.childConversation;
            if (childConv == null) {
                return "Error: runId " + runId + " has no child conversation (audit row is malformed).";
            }
            return renderHistoryJson(run, childConv, limit, beforeId);
        });
    }

    private static boolean startedHere(SubagentRun run, @Nullable Long conversationId, @Nullable Long taskRunId) {
        if (conversationId != null) {
            return run.parentConversation != null && conversationId.equals(run.parentConversation.id);
        }
        return taskRunId != null && run.parentTaskRun != null && taskRunId.equals(run.parentTaskRun.id);
    }

    /** Parsed-args bundle. {@code error} non-null short-circuits execute. */
    private record ParsedArgs(@Nullable String error, long runId, int limit, @Nullable Long beforeMessageId) {
        static ParsedArgs fail(String msg) { return new ParsedArgs(msg, 0L, 0, null); }
        static ParsedArgs ok(long runId, int limit, @Nullable Long beforeMessageId) {
            return new ParsedArgs(null, runId, limit, beforeMessageId);
        }
    }

    private static ParsedArgs parseArgs(JsonObject args) {
        var runIdStr = JsonArgs.optString(args, PARAM_RUN_ID);
        if (runIdStr == null || runIdStr.isBlank()) {
            return ParsedArgs.fail("Error: 'runId' is required.");
        }
        long runId;
        try {
            runId = Long.parseLong(runIdStr);
        } catch (NumberFormatException _) {
            return ParsedArgs.fail("Error: 'runId' must be a numeric run id (got '" + runIdStr + "').");
        }
        var requestedLimit = JsonArgs.optInt(args, "limit", DEFAULT_LIMIT);
        if (requestedLimit <= 0) requestedLimit = DEFAULT_LIMIT;
        if (requestedLimit > MAX_LIMIT) requestedLimit = MAX_LIMIT;

        var beforeStr = JsonArgs.optString(args, "beforeMessageId");
        Long beforeMessageId = null;
        if (beforeStr != null && !beforeStr.isBlank()) {
            try {
                beforeMessageId = Long.parseLong(beforeStr);
            } catch (NumberFormatException _) {
                return ParsedArgs.fail("Error: 'beforeMessageId' must be numeric (got '" + beforeStr + "').");
            }
        }
        return ParsedArgs.ok(runId, requestedLimit, beforeMessageId);
    }

    /** Build the JSON payload. Must be called inside an active Tx. */
    private static String renderHistoryJson(SubagentRun run, Conversation childConv,
                                             int limit, @Nullable Long beforeMessageId) {
        // Fetch one row beyond the requested limit so we can set {@code
        // has_more} truthfully without a second count query.
        int fetchLimit = limit + 1;
        // A background notice the child has not read yet is listed too: this is the transcript as its chat shows it,
        // by id, for the parent to inspect, not the child's own model input (JF-206).
        List<Message> rows;
        if (beforeMessageId != null) {
            rows = Message.find(
                    "conversation = ?1 AND id < ?2 ORDER BY id DESC",
                    childConv, beforeMessageId).fetch(fetchLimit);
        } else {
            rows = Message.find(
                    "conversation = ?1 ORDER BY id DESC",
                    childConv).fetch(fetchLimit);
        }
        boolean hasMore = rows.size() > limit;
        if (hasMore) rows = rows.subList(0, limit);
        // Caller expects chronological order (oldest first within the page);
        // we fetched DESC to make the pagination cursor cheap, so reverse
        // before serializing. {@code List.reversed()} returns a view; safe
        // here because {@code ordered} is read-only after this point.
        var ordered = new ArrayList<>(rows).reversed();

        var messages = new ArrayList<Map<String, Object>>(ordered.size());
        for (var msg : ordered) {
            var row = new LinkedHashMap<String, Object>();
            row.put("id", msg.id);
            row.put("role", msg.role);
            row.put("content", msg.content);
            row.put("tool_calls", msg.toolCalls);
            row.put("tool_results", msg.toolResults);
            row.put("tool_result_structured", msg.toolResultStructured);
            row.put("reasoning", msg.reasoning);
            row.put("message_kind", msg.messageKind);
            row.put("metadata", msg.metadata);
            row.put("usage_json", msg.usageJson);
            row.put("subagent_run_id", msg.subagentRunId);
            row.put("created_at", msg.createdAt != null ? msg.createdAt.toString() : null);
            messages.add(row);
        }
        var payload = new LinkedHashMap<String, Object>();
        payload.put("run_id", String.valueOf(run.id));
        payload.put("child_conversation_id", String.valueOf(childConv.id));
        payload.put("count", messages.size());
        payload.put("has_more", hasMore);
        payload.put("messages", messages);
        return GsonHolder.GSON.toJson(payload, Map.class);
    }
}
