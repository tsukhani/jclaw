package agents;

import com.google.errorprone.annotations.MustBeClosed;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ToolCall;
import mcp.McpServerTool;
import models.Agent;
import models.MessageAttachment;
import org.jspecify.annotations.Nullable;
import services.AttachmentService;
import services.ConversationService;
import services.EventLogger;
import services.SubagentRegistry;
import services.TaskRunRegistry;
import utils.LatencyTrace;
import utils.VirtualThreads;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static utils.GsonHolder.GSON;

/**
 * Three-tier scheduler for a batch of tool calls. Extracted from
 * {@link AgentRunner} as part of JCLAW-299; the class owns the
 * {@code JCLAW-80 + JCLAW-81} dispatch policy plus the {@code JCLAW-281}
 * MCP per-action log expansion, which are coupled by the per-call
 * dispatch path.
 *
 * <h2>Scheduling model</h2>
 * <ul>
 *   <li><b>Parallel-safe tool</b> (opt-in via
 *   {@link ToolRegistry.Tool#parallelSafe()}): each call gets its own
 *   virtual thread — the pre-v0.7.13 behavior. Appropriate for stateless
 *   HTTP clients ({@code web_fetch}, {@code web_search}) and pure-compute
 *   helpers ({@code date_time}).</li>
 *   <li><b>Non-parallel-safe tool</b>: calls are grouped by
 *   {@link ToolRegistry.Tool#serializationGroup()} into a single virtual
 *   thread and run sequentially in declared order. The default group key
 *   is the tool's own name, so multiple calls to the same tool serialize.
 *   Tools that share DB or in-memory state with another tool override
 *   {@code serializationGroup()} to return a shared key — for instance
 *   {@code subagent_spawn} and {@code subagent_yield} both return
 *   {@code "subagent_lifecycle"} so yield can't read before spawn has
 *   committed its SubagentRun row, and the tools that take a workspace file
 *   share {@link ToolRegistry#WORKSPACE_GROUP} so {@code exec} sees what
 *   {@code filesystem} just wrote. The JCLAW-80 fix in spirit: the LLM's
 *   declared call order is the authoritative contract for stateful tools.</li>
 *   <li><b>Across serialization groups</b> (whether safe or unsafe):
 *   always parallel. Groups touch disjoint state by construction, so
 *   there's no correctness reason to serialize across them.</li>
 * </ul>
 *
 * <p>Single-tool batches skip the virtual-thread overhead and execute
 * inline on the caller. Results are always committed in the LLM's
 * declared order so {@code tool_call_id → tool_result} pairing matches
 * the pre-parallel history exactly. Cancellation is honored — in-flight
 * tools finish naturally (their results are discarded at commit time).
 */
public final class ParallelToolExecutor {

    private static final Gson gson = GSON;

    private ParallelToolExecutor() {}

    /**
     * Pure compute: dispatch one tool call and return its result. No side
     * effects on shared state (message lists, image collector, DB). Safe
     * to call from multiple virtual threads concurrently.
     */
    @SuppressWarnings("java:S107") // the run's scope ids, its stop signals and where its status goes
    static ToolRegistry.ToolResult runToolCall(ToolCall toolCall, Agent agent,
                                               @Nullable Long conversationId,
                                               @Nullable Long requestId,
                                               @Nullable Long taskRunId,
                                               BooleanSupplier cancelled,
                                               @Nullable AtomicBoolean turnCancel,
                                               @Nullable Consumer<String> onStatus,
                                               @Nullable Set<String> offeredTools,
                                               @Nullable Boolean readOutsideBefore) {
        var rawName = toolCall.function().name();
        var rawArgs = toolCall.function().arguments();
        // JCLAW-281: when the model invokes a server-level mcp_<server> handle
        // with {tool, args}, expand the log line to the underlying action
        // form so operators see mcp_jira-confluence_create_issue <args> in
        // the events stream — same shape as the pre-281 per-action logs,
        // even though the wire-format tool name is just mcp_<server>.
        var display = expandMcpCallForLogging(rawName, rawArgs);
        var displayName = display.name();
        var displayArgs = display.args();
        if (onStatus != null) {
            onStatus.accept("Using tool: " + displayName);
            var callId = progressId(toolCall);
            if (callId != null) announce(onStatus, agent, callId, () -> TurnFrames.toolStarted(callId, toolCall));
        }
        EventLogger.info("tool", agent.name, null,
                "Executing tool '%s' (id: %s, args: %s)"
                        .formatted(displayName, toolCall.id(),
                                displayArgs.length() > 200
                                        ? displayArgs.substring(0, 200) + "..."
                                        : displayArgs));
        // JF-148: ahead of the gate, so a call for a tool the turn was not offered never asks the owner to approve it.
        var unoffered = ToolRegistry.notOfferedRefusal(rawName, offeredTools);
        if (unoffered != null) {
            logResult(agent, displayName, unoffered.text());
            return unoffered;
        }
        // JCLAW-382: the gate answers null, before any I/O, for a non-dangerous tool. It gets the raw
        // (wire-format) name so its dangerous() lookup matches the registered tool.
        var refused = DangerousActionGate.refusal(agent, conversationId, rawName, rawArgs, displayName);
        if (refused != null) {
            return ToolRegistry.ToolResult.text(refused);
        }
        // JCLAW-170: use the rich-output path so search-style tools can emit a
        // structured JSON payload alongside the LLM-visible text. Non-rich
        // tools fall through the default and return a text-only ToolResult.
        // JCLAW-462: expose the run scope (conversation id for chat, task-run
        // id for task fires) to tools that need it (ccr_retrieve) via
        // ToolContext, set on this tool's own VT.
        var scope = new ToolContext.Scope(conversationId, requestId, taskRunId, cancelled, turnCancel, toolCall.id(),
                readOutsideBefore, offeredTools);
        var result = ToolContext.withScope(scope, () -> {
            // JF-136: the model reads the whole conversation, so once outside text is in it, persona-file edits wait.
            // Only noted here: this may be a call's own thread, whose write would wait on the row the turn holds.
            // Asked in the call's own scope: whose turn it is decides which files the call can read (JF-1684).
            if (conversationId != null && ToolRegistry.readsOutsideContent(rawName, rawArgs, agent)) {
                ConversationService.noteReadOutsideContent(conversationId);
            }
            return ToolRegistry.executeRich(rawName, rawArgs, agent, offeredTools);
        });
        logResult(agent, displayName, result.text());
        return result;
    }

    private static void logResult(Agent agent, @Nullable String displayName, String text) {
        var resultPreview = text.length() > 200
                ? text.substring(0, 200) + "... (%d chars)".formatted(text.length()) : text;
        EventLogger.info("tool", agent.name, null,
                "Tool '%s' returned: %s".formatted(displayName, resultPreview));
    }

    private record McpCallDisplay(@Nullable String name, String args) {}

    /**
     * JCLAW-281: synthesize the human-friendly display name and args for a
     * tool call. For native tools this is a pass-through. For MCP
     * server-level handles ({@code mcp_<server>}) invoked with
     * {@code {tool, args}}, returns the per-action display form
     * ({@code mcp_<server>_<action>}, inner args) so operators can scan
     * the event log without manually unpacking the parameterized envelope.
     * A {@code {read}} call displays as {@code mcp_<server> read} with the quoted URI as its args.
     */
    private static McpCallDisplay expandMcpCallForLogging(@Nullable String rawName,
                                                          @Nullable String rawArgs) {
        if (rawName == null || !rawName.startsWith("mcp_")) {
            return new McpCallDisplay(rawName, rawArgs == null ? "" : rawArgs);
        }
        try {
            var parsed = JsonParser.parseString(
                    rawArgs == null || rawArgs.isBlank() ? "{}" : rawArgs);
            if (!parsed.isJsonObject()) return new McpCallDisplay(rawName, rawArgs == null ? "" : rawArgs);
            var obj = parsed.getAsJsonObject();
            // JSON-quoted, so a CR or LF in a model-chosen URI cannot forge a log line.
            if (McpServerTool.readArgument(obj) instanceof JsonElement read) {
                return new McpCallDisplay(rawName + " read", read.toString());
            }
            if (!obj.has("tool") || obj.get("tool").isJsonNull()) {
                // Discovery call (no tool field) — display as-is.
                return new McpCallDisplay(rawName, rawArgs == null ? "" : rawArgs);
            }
            var actionName = obj.get("tool").getAsString();
            var actionArgs = obj.has("args") && obj.get("args").isJsonObject()
                    ? obj.getAsJsonObject("args").toString()
                    : "{}";
            return new McpCallDisplay(rawName + "_" + actionName, actionArgs);
        } catch (RuntimeException _) {
            return new McpCallDisplay(rawName, rawArgs == null ? "" : rawArgs);
        }
    }

    /**
     * Execute a batch of tool calls under the three-tier scheduling model
     * documented at the class level. Results are committed to
     * {@code currentMessages} and persisted to the conversation in the
     * LLM's declared order; {@code imageCollector} (when non-null)
     * accumulates extracted image URLs for the synthesis-side download
     * suffix; {@code onToolCall} (when non-null) fires once per completed
     * call so the SSE chat UI can render a per-call row post-persist.
     *
     * @return the runs this batch's {@code subagent_yield} calls suspended the turn on, whether or not a stop let
     *         their results be saved (JF-219); empty when none did
     */
    // Visible (public) for ToolCallLoopRunnerEdgeCasesTest in the default package
    @SuppressWarnings("java:S107") // every parameter is required to schedule and surface tool results
    public static List<Long> executeToolsParallel(List<ToolCall> toolCalls,
                                      Agent agent, @Nullable Long conversationId,
                                      List<ChatMessage> currentMessages,
                                      @Nullable Consumer<String> onStatus,
                                      @Nullable Consumer<AgentRunner.ToolCallEvent> onToolCall,
                                      @Nullable List<String> imageCollector,
                                      @Nullable AtomicBoolean isCancelled,
                                      AgentExecutionSink sink,
                                      @Nullable Set<String> offeredTools) {
        return executeToolsParallel(toolCalls, agent, conversationId, currentMessages, onStatus, onToolCall,
                imageCollector, isCancelled, sink, offeredTools, null);
    }

    /**
     * {@link #executeToolsParallel(List, Agent, Long, List, Consumer, Consumer, List, AtomicBoolean,
     * AgentExecutionSink, Set)} that also hands the committed round to {@code toolImages}, the turn's store of the
     * images its tools returned for the model (JF-828).
     */
    @SuppressWarnings("java:S107") // every parameter is required to schedule and surface tool results
    static List<Long> executeToolsParallel(List<ToolCall> toolCalls,
                                           Agent agent, @Nullable Long conversationId,
                                           List<ChatMessage> currentMessages,
                                           @Nullable Consumer<String> onStatus,
                                           @Nullable Consumer<AgentRunner.ToolCallEvent> onToolCall,
                                           @Nullable List<String> imageCollector,
                                           @Nullable AtomicBoolean isCancelled,
                                           AgentExecutionSink sink,
                                           @Nullable Set<String> offeredTools,
                                           @Nullable ToolImages toolImages) {
        int n = toolCalls.size();
        if (n == 0) return List.of();

        // JCLAW-462: task fires carry no conversation id (stub Conversation,
        // null id); their tool turns persist to task_run_message via
        // TaskRunSink. Surface the task-run id so ccr_retrieve can scan that
        // schema. null for the chat path (ConversationSink).
        Long taskRunId = (sink instanceof TaskRunSink trs) ? trs.taskRunId() : null;
        // From this sink, not the newest USER row: an inline child saves its own task in the same conversation.
        var requestId = sink.requestId();
        // A subagent's stop flag is bound to the child's own thread, which the work-unit threads below do not inherit.
        var subagentRun = SubagentRegistry.currentRun();
        // An inline subagent's loop and a task fire's pass no turn flag; the run's stop flag or the fire's cancel
        // flag stands in, so a kill or a cancel stops the tool it is running (JCLAW-1573, JCLAW-1574).
        var fireCancel = isCancelled == null && subagentRun == null && taskRunId != null
                ? TaskRunRegistry.cancelFlag(taskRunId) : null;
        BooleanSupplier cancelled = () -> (isCancelled != null && isCancelled.get())
                || (subagentRun != null && subagentRun.stopRequested())
                || (fireCancel != null && fireCancel.get());
        @Nullable AtomicBoolean turnCancel;
        if (isCancelled != null) turnCancel = isCancelled;
        else if (subagentRun != null) turnCancel = subagentRun.stopFlag();
        else turnCancel = fireCancel;

        // JF-719: the model wrote every call of the round before it read any result, so text a call sends into another
        // conversation carries the mark as it stood before the round: read once here, ahead of any call's note.
        Boolean readOutsideBefore = conversationId == null ? null
                : ConversationService.hasReadOutsideContent(conversationId);

        ToolRegistry.ToolResult[] results = new ToolRegistry.ToolResult[n];

        try (var _ = forwardKill(subagentRun, isCancelled)) {
            if (n == 1) {
                if (turnCancel == null || !turnCancel.get()) {
                    results[0] = runToolCallSafely(toolCalls.getFirst(), agent, conversationId, requestId, taskRunId,
                            cancelled, turnCancel, onStatus, offeredTools, readOutsideBefore);
                }
            } else {
                dispatchMultiToolCalls(toolCalls, agent, conversationId, requestId, taskRunId, results, onStatus,
                        turnCancel, cancelled, offeredTools, readOutsideBefore);
            }
        }
        if (conversationId != null) {
            ConversationService.persistReadOutsideContent(conversationId);
        }

        var committed = commitToolResults(toolCalls, results, currentMessages, onToolCall, imageCollector, sink,
                roundText(currentMessages, toolCalls));
        if (committed && toolImages != null) toolImages.addRound(toolCalls, results);
        return yieldedRunIds(toolCalls, results);
    }

    private static List<Long> yieldedRunIds(List<ToolCall> toolCalls, ToolRegistry.ToolResult[] results) {
        return IntStream.range(0, results.length).mapToObj(i -> {
            var result = results[i];
            return result == null ? null
                    : ToolCallLoopRunner.yieldedRunId(toolCalls.get(i).function().name(), result.text());
        }).filter(Objects::nonNull).toList();
    }

    /**
     * A session child's sync turn holds a flag of its own, which its tools register on (JF-197): while the batch runs,
     * a kill of the run cancels that flag too, so it still stops the tool the run is in.
     */
    @MustBeClosed
    private static TurnCancellation.Registration forwardKill(SubagentRegistry.@Nullable RunScope run,
                                                             @Nullable AtomicBoolean turnFlag) {
        if (run == null || turnFlag == null) return TurnCancellation.Registration.none();
        return TurnCancellation.register(run.stopFlag(), () -> TurnCancellation.cancel(turnFlag));
    }

    /**
     * Partition calls into work units and run them under the three-tier
     * scheduling model:
     * <ul>
     *   <li>parallel-safe tools → one work unit per CALL (each races freely)</li>
     *   <li>non-parallel-safe tools → one work unit per
     *       {@link ToolRegistry.Tool#serializationGroup() group key}
     *       (calls within it run sequentially in declared order)</li>
     * </ul>
     * Default group key is the tool's own name, so distinct tools still
     * parallelize. Tools that share state across names (e.g.
     * {@code subagent_spawn} + {@code subagent_yield} both return
     * {@code "subagent_lifecycle"}) merge into one serial queue.
     * LinkedHashMap preserves first-occurrence order so the unsafe groups,
     * like the safe singletons, see their declared positions.
     */
    @SuppressWarnings("java:S107") // scheduling state; collapses into DispatchContext once the latch is known
    private static void dispatchMultiToolCalls(List<ToolCall> toolCalls, Agent agent,
                                               @Nullable Long conversationId,
                                               @Nullable Long requestId,
                                               @Nullable Long taskRunId,
                                               ToolRegistry.ToolResult[] results,
                                               @Nullable Consumer<String> onStatus,
                                               @Nullable AtomicBoolean isCancelled,
                                               BooleanSupplier cancelled,
                                               @Nullable Set<String> offeredTools,
                                               @Nullable Boolean readOutsideBefore) {
        var unsafeGroups = new LinkedHashMap<String, List<Integer>>();
        var safeCalls = new ArrayList<Integer>();
        IntStream.range(0, toolCalls.size()).forEach(i -> {
            var call = toolCalls.get(i).function();
            var groupKey = ToolRegistry.serializationGroupFor(call.name(), call.arguments());
            if (groupKey == null) {
                safeCalls.add(i);
            } else {
                unsafeGroups.computeIfAbsent(groupKey, _ -> new ArrayList<>()).add(i);
            }
        });

        int workUnits = safeCalls.size() + unsafeGroups.size();
        var latch = new CountDownLatch(workUnits);
        var ctx = new DispatchContext(toolCalls, agent, conversationId, requestId, taskRunId, onStatus, isCancelled,
                cancelled, latch, offeredTools, readOutsideBefore);
        // JCLAW-882: the work-unit threads below inherit nothing, so an LLM call
        // a tool makes on its own (a subagent's bootstrap summary, a memory
        // rerank) would dispatch unbound and go uncounted. Hand each unit the
        // turn's binding so those calls bill the turn that caused them. Same
        // set-on-the-tool's-own-thread shape as ToolContext.withScope.
        var turnTrace = LatencyTrace.current();
        // Likewise the subagent run, so a wait inside a call links its children to it (JCLAW-1564).
        var subagentRun = SubagentRegistry.currentRun();

        // One virtual thread per parallel-safe call — full concurrency.
        for (int idx : safeCalls) {
            final int i = idx;
            Thread.ofVirtual().name("agent-tool-parallel").start(() -> {
                try (var _ = LatencyTrace.bind(turnTrace)) {
                    SubagentRegistry.runAs(subagentRun, () -> runSafeCall(ctx, results, i));
                }
            });
        }

        // One virtual thread per non-parallel-safe tool-name group —
        // calls within execute sequentially in declared order.
        for (var group : unsafeGroups.values()) {
            Thread.ofVirtual().name("agent-tool-serial").start(() -> {
                try (var _ = LatencyTrace.bind(turnTrace)) {
                    SubagentRegistry.runAs(subagentRun, () -> runSerialGroup(ctx, results, group));
                }
            });
        }

        try {
            latch.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Fixed environment for one multi-call dispatch phase: the batch under
     * execution plus the status callback, cancellation flag, the stop signal
     * each tool reads, the round's outside-content mark from before it began,
     * and completion latch. Threaded identically through every
     * work unit; the shared result sink and the per-unit selector ({@code int}
     * index or group) are passed separately.
     */
    private record DispatchContext(List<ToolCall> toolCalls, Agent agent,
                                   @Nullable Long conversationId, @Nullable Long requestId,
                                   @Nullable Long taskRunId, @Nullable Consumer<String> onStatus,
                                   @Nullable AtomicBoolean isCancelled, BooleanSupplier cancelled,
                                   CountDownLatch latch, @Nullable Set<String> offeredTools,
                                   @Nullable Boolean readOutsideBefore) {}

    /** Body of one parallel-safe work unit: dispatch a single call. */
    private static void runSafeCall(DispatchContext ctx, ToolRegistry.ToolResult[] results, int i) {
        try {
            if (ctx.isCancelled() instanceof AtomicBoolean stop && stop.get()) return;
            results[i] = runToolCallSafely(
                    ctx.toolCalls().get(i), ctx.agent(), ctx.conversationId(), ctx.requestId(), ctx.taskRunId(),
                    ctx.cancelled(), ctx.isCancelled(), ctx.onStatus(), ctx.offeredTools(), ctx.readOutsideBefore());
        } finally {
            ctx.latch().countDown();
        }
    }

    /**
     * Body of one serial work unit: dispatch calls in declared order, except that a run of two or more calls that only
     * read ({@link ToolRegistry#readsOnly}) goes at once (JF-369). Any other call is a barrier: it starts once the calls
     * before it have ended, and nothing after it starts before it ends, so a read sees every write declared ahead of it
     * and none declared after it (JF-126).
     */
    private static void runSerialGroup(DispatchContext ctx, ToolRegistry.ToolResult[] results, List<Integer> group) {
        try {
            int i = 0;
            while (i < group.size()) {
                if (ctx.isCancelled() instanceof AtomicBoolean stop && stop.get()) break;
                int end = i;
                while (end < group.size() && readsOnly(ctx, group.get(end))) end++;
                if (end - i >= 2) {
                    runReadsAtOnce(ctx, results, group.subList(i, end));
                    i = end;
                } else {
                    runInGroup(ctx, results, group.get(i));
                    i++;
                }
            }
        } finally {
            ctx.latch().countDown();
        }
    }

    private static boolean readsOnly(DispatchContext ctx, int idx) {
        var call = ctx.toolCalls().get(idx).function();
        return ToolRegistry.readsOnly(call.name(), call.arguments());
    }

    private static void runInGroup(DispatchContext ctx, ToolRegistry.ToolResult[] results, int idx) {
        if (ctx.isCancelled() instanceof AtomicBoolean stop && stop.get()) return;
        results[idx] = runToolCallSafely(
                ctx.toolCalls().get(idx), ctx.agent(), ctx.conversationId(), ctx.requestId(), ctx.taskRunId(),
                ctx.cancelled(), ctx.isCancelled(), ctx.onStatus(), ctx.offeredTools(), ctx.readOutsideBefore());
    }

    /** One virtual thread per read, carrying the group thread's turn and subagent bindings as each call's own does. */
    private static void runReadsAtOnce(DispatchContext ctx, ToolRegistry.ToolResult[] results, List<Integer> reads) {
        var turnTrace = LatencyTrace.current();
        var subagentRun = SubagentRegistry.currentRun();
        VirtualThreads.runAll("agent-tool-read", reads.stream().<Runnable>map(idx -> () -> {
            try (var _ = LatencyTrace.bind(turnTrace)) {
                SubagentRegistry.runAs(subagentRun, () -> runInGroup(ctx, results, idx));
            }
        }).toList());
    }

    /**
     * Dispatch one call, as {@link #runToolCallCaught} does, then send its end with the result its round saves
     * (JF-713).
     */
    @SuppressWarnings("java:S107") // runToolCall's call surface
    private static ToolRegistry.ToolResult runToolCallSafely(ToolCall tc, Agent agent,
                                                             @Nullable Long conversationId,
                                                             @Nullable Long requestId,
                                                             @Nullable Long taskRunId,
                                                             BooleanSupplier cancelled,
                                                             @Nullable AtomicBoolean turnCancel,
                                                             @Nullable Consumer<String> onStatus,
                                                             @Nullable Set<String> offeredTools,
                                                             @Nullable Boolean readOutsideBefore) {
        var result = runToolCallCaught(tc, agent, conversationId, requestId, taskRunId, cancelled, turnCancel, onStatus,
                offeredTools, readOutsideBefore);
        var callId = progressId(tc);
        if (onStatus != null && callId != null) {
            announce(onStatus, agent, callId, () -> TurnFrames.toolEnded(callId, result));
        }
        return result;
    }

    /**
     * The id a call's start and end name, or null to send neither: a page matches the two to its call by id, and a
     * blank one, which Ollama's native API gives every call when the daemon sends none, would merge a round's calls.
     */
    private static @Nullable String progressId(ToolCall call) {
        var id = call.id();
        return id == null || id.isBlank() ? null : id;
    }

    /**
     * Sends a call's start or end; one that cannot be built or sent is logged, and never costs the call its result: a
     * call's end goes out after {@link #runToolCallCaught}, so an Error escaping here would end a parallel call's
     * virtual thread with no result, and the commit would skip the call as canceled (JF-189).
     */
    private static void announce(Consumer<String> onStatus, Agent agent, String callId, Supplier<String> frame) {
        try {
            onStatus.accept(frame.get());
        } catch (@SuppressWarnings("java:S1181") Throwable t) {
            EventLogger.warn("tool", agent.name, null,
                    "Tool call %s: a progress frame was not sent: %s".formatted(callId, t));
        }
    }

    /**
     * Dispatch one call and convert anything it throws, an Error included, into an
     * {@code Error executing tool} {@link ToolRegistry.ToolResult}.
     */
    @SuppressWarnings("java:S107") // runToolCall's call surface
    private static ToolRegistry.ToolResult runToolCallCaught(ToolCall tc, Agent agent,
                                                             @Nullable Long conversationId,
                                                             @Nullable Long requestId,
                                                             @Nullable Long taskRunId,
                                                             BooleanSupplier cancelled,
                                                             @Nullable AtomicBoolean turnCancel,
                                                             @Nullable Consumer<String> onStatus,
                                                             @Nullable Set<String> offeredTools,
                                                             @Nullable Boolean readOutsideBefore) {
        try {
            return runToolCall(tc, agent, conversationId, requestId, taskRunId, cancelled, turnCancel, onStatus,
                    offeredTools, readOutsideBefore);
        } catch (Exception e) {
            EventLogger.error("tool", agent.name, null,
                    "Tool '%s' threw: %s"
                            .formatted(tc.function().name(), e.getMessage()));
            return ToolRegistry.ToolResult.text("Error executing tool: " + e.getMessage());
        } catch (@SuppressWarnings("java:S1181") Throwable t) {
            // A parallel call runs at a virtual-thread root: an Error escaping here ended it with no result, and the
            // commit skipped the call as canceled (JF-189).
            EventLogger.error("tool", agent.name, null, "Tool '%s' threw %s".formatted(tc.function().name(), t), t);
            return ToolRegistry.ToolResult.text("Error executing tool: " + t);
        }
    }

    /**
     * JCLAW-836: record the verdict for one tool result. Failures are logged at
     * INFO rather than WARN — a tool reporting an error is normal traffic the model
     * is expected to handle, and logging it as a warning would train operators to
     * ignore the category before the metric has said anything.
     *
     * <p>Never throws: a defect in verification must not cost the turn its tool
     * result, which would turn an observability feature into an outage.
     */
    private static void verifyAndCount(@Nullable String toolName, ToolRegistry.ToolResult result) {
        try {
            var verification = ToolResultVerifier.verify(toolName, result);
            if (verification.verdict() == ToolResultVerifier.Verdict.SKIPPED) return;
            LatencyTrace.countToolVerification(verification.failed());
            if (verification.failed()) {
                EventLogger.info("tool",
                        "Tool '%s' result flagged %s".formatted(toolName, verification.verdict()),
                        verification.reason());
            }
        } catch (RuntimeException e) {
            EventLogger.warn("tool", "Tool-result verification threw for '%s': %s".formatted(toolName, e));
        }
    }

    /**
     * What the model wrote alongside {@code toolCalls}, or null when it wrote nothing. Both loops append the round's
     * assistant message, its text and these calls, to {@code currentMessages} just before calling here; anything
     * else there means no text of this round's, so none is stored.
     */
    private static @Nullable String roundText(List<ChatMessage> currentMessages, List<ToolCall> toolCalls) {
        if (currentMessages.isEmpty()) return null;
        var round = currentMessages.getLast();
        if (!toolCalls.equals(round.toolCalls())) return null;
        var text = MessageHydrator.contentAsString(round.content());
        return text.isBlank() ? null : text;
    }

    /**
     * Commit phase: append to message history and persist to DB in
     * original order, preserving LLM tool_result ordering invariants.
     *
     * <p>The whole round persists in ONE transaction — dispatch runs on a
     * background virtual thread with no ambient one, so a {@code Tx.run} per
     * call cost a connection checkout, begin and commit per tool call. It goes through
     * {@link AgentExecutionSink#commit} so a stopped turn's round is dropped, not written.
     *
     * @return false when the sink dropped the round
     */
    private static boolean commitToolResults(List<ToolCall> toolCalls, ToolRegistry.ToolResult[] results,
                                          List<ChatMessage> currentMessages,
                                          @Nullable Consumer<AgentRunner.ToolCallEvent> onToolCall,
                                          @Nullable List<String> imageCollector, AgentExecutionSink sink,
                                          @Nullable String roundText) {
        var frames = new ArrayList<AgentRunner.ToolCallEvent>();
        var frameSink = onToolCall != null ? frames : null;
        boolean committed = sink.commit(() -> {
            var unstored = roundText;
            for (int i = 0; i < toolCalls.size(); i++) {
                var result = results[i];
                if (result == null) continue; // skipped due to cancellation
                commitOneResult(toolCalls.get(i), result, currentMessages, imageCollector, sink, frameSink, unstored);
                unstored = null;
            }
        });
        // JCLAW-170: surface the completed calls to the SSE stream so the
        // chat UI can render a per-call row with the structured result
        // payload (search-result chips, favicons). Fired post-commit so
        // a reload mid-turn would still see the same rows; a dropped round gets none.
        if (onToolCall != null && committed) frames.forEach(onToolCall);
        return committed;
    }

    /**
     * Persist one tool call's result inside the caller's transaction, appending its SSE frame to
     * {@code frameSink} when the caller wants frames ({@code null} skips the frame work entirely,
     * as the inline version did).
     */
    private static void commitOneResult(ToolCall tc, ToolRegistry.ToolResult result,
                                        List<ChatMessage> currentMessages,
                                        @Nullable List<String> imageCollector,
                                        AgentExecutionSink sink,
                                        @Nullable List<AgentRunner.ToolCallEvent> frameSink,
                                        @Nullable String roundText) {
        var text = result.text();
        var structured = result.structuredJson();
        // JCLAW-836 stage 1: judge the result, do not change it. The model still
        // receives exactly what the tool returned — including its errors, which it
        // needs in order to react — and the verdict becomes a per-turn metric so
        // the failure rate is a number before anything acts on it. This is the
        // single chokepoint for both the sync and streaming tool paths, and it
        // runs on the turn's thread, so the LatencyTrace binding is in scope.
        verifyAndCount(tc.function().name(), result);
        currentMessages.add(ChatMessage.toolResult(tc.id(), tc.function().name(), text));
        if (imageCollector != null) {
            MessageDeduplicator.extractImageUrls(text, imageCollector);
        }
        // JCLAW-228/562: a tool result may carry produced attachments (generate_image's image,
        // diarize_audio's per-speaker voice clips); the sink inlines them on the ONE assistant
        // turn that called the tool (empty list for every ordinary tool) and returns the
        // persisted rows so we can push them onto the live SSE tool_call frame.
        List<MessageAttachment> persisted;
        var videoJob = result.videoJob();
        // JCLAW-235: a generate_video result carries a submitted-job ref instead of bytes — the
        // sink creates a zero-byte placeholder linked to it; every other tool takes the
        // attachments path (no-op for ordinary calls).
        if (videoJob != null) {
            var placeholder = sink.appendVideoPlaceholder(null, gson.toJson(tc), videoJob, roundText);
            persisted = placeholder != null ? List.of(placeholder) : List.of();
        } else {
            persisted = sink.appendAssistantMessage(null, gson.toJson(tc), result.attachments(), roundText);
        }
        sink.appendToolResult(tc.id(), text, structured);
        // JCLAW-883: the sink already has the name (from the assistant turn
        // above) and the text; this is the third fact — whether a tool ran.
        sink.noteToolOutcome(tc.id(), result.outcome());
        if (frameSink != null) {
            frameSink.add(new AgentRunner.ToolCallEvent(
                    tc.id(),
                    tc.function().name(),
                    ToolRegistry.iconFor(tc.function().name()),
                    tc.function().arguments(),
                    text,
                    structured,
                    generatedAttachmentsJson(persisted),
                    persisted.stream().map(a -> a.uuid).toList()));
        }
    }

    /**
     * JCLAW-228/562: serialize the tool-produced attachments for the live SSE {@code tool_call}
     * frame as a JSON array, in the per-item shape {@link AttachmentService#toView} defines, so
     * the chat UI can render generated images / voice clips inline without waiting for a
     * reload. {@code null} when the call produced nothing.
     */
    private static @Nullable String generatedAttachmentsJson(@Nullable List<MessageAttachment> atts) {
        if (atts == null || atts.isEmpty()) return null;
        return gson.toJson(AttachmentService.toViews(atts));
    }

}
