import agents.AgentExecutionSink;
import agents.AgentRunner;
import agents.ConversationSink;
import agents.DangerousActionGate;
import agents.ParallelToolExecutor;
import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import jakarta.persistence.EntityManager;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ToolCall;
import mcp.McpServerTool;
import models.Agent;
import models.Conversation;
import models.MessageAttachment;
import models.VideoGenerationJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.SubagentRegistry;
import services.Tx;
import tools.DocumentsTool;
import tools.FileSystemTools;
import tools.MemoryTool;
import tools.ShellExecTool;
import tools.SkillReadTool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Exercises {@link agents.ParallelToolExecutor#executeToolsParallel}'s scheduling model:
 * calls to different tools run on separate virtual threads (parallel),
 * while calls in the SAME serialization group run in declared order, bar a
 * run of read-only calls, which go at once (JCLAW-80 — same-tool calls
 * share backend state so concurrent execution produces nondeterministic
 * order under lock contention).
 */
class ParallelToolExecutionTest extends TransactionalUnitTest {

    private static final long TOOL_SLEEP_MS = 300;
    private static final String WORKSPACE_AGENT = "parallel-workspace-test";

    private AtomicInteger concurrentExecutions;
    private AtomicInteger peakConcurrency;
    /** Append-only record of the order in which sleep tools began executing,
     *  including the tool name and the sequence-within-tool so tests can assert
     *  same-tool ordering without racing on wall-clock timestamps. */
    private List<String> executionOrder;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        // JCLAW-894: install the canonical native set, so this class starts from a known
        // baseline rather than whatever an earlier class in this JVM last published.
        ToolRegistryFixture.canonicalForTest();
        concurrentExecutions = new AtomicInteger();
        peakConcurrency = new AtomicInteger();
        executionOrder = java.util.Collections.synchronizedList(new ArrayList<>());
        ToolRegistry.publish(List.of(
                sleepTool("slow_a", false),
                sleepTool("slow_b", false),
                sleepTool("slow_c", false),
                sleepTool("safe_x", true),
                sleepTool("safe_y", true),
                failingTool("missing_class", false, () -> new NoClassDefFoundError("org/example/Missing")),
                failingTool("too_deep", true, StackOverflowError::new),
                failingTool("boom", false, () -> new IllegalStateException("boom"))));
    }

    @AfterEach
    void restore() {
        // Restore the global tool registry FIRST so no other test sees the
        // sleep stubs published in setup().
        ToolRegistryFixture.release();
        // Defensive: drop the per-test state holders so any straggling
        // virtual-thread callback that captured the old reference can't
        // mutate "stale" state into the next test method's view. The
        // synchronizedList wrapper is the most likely culprit — clearing
        // it makes accidental cross-test pollution loud rather than silent.
        if (executionOrder != null) executionOrder.clear();
        executionOrder = null;
        concurrentExecutions = null;
        peakConcurrency = null;
    }

    private ToolRegistry.Tool sleepTool(String toolName, boolean parallelSafe) {
        return sleepTool(toolName, parallelSafe, null);
    }

    /** Variant that lets a test pin the {@link ToolRegistry.Tool#serializationGroup()}
     *  key, mirroring how {@code SubagentSpawnTool}/{@code SubagentYieldTool}
     *  override the default to opt into a shared serial queue. {@code null}
     *  preserves the default behavior (group = name when unsafe, no group when
     *  parallel-safe). */
    private ToolRegistry.Tool sleepTool(String toolName, boolean parallelSafe, String groupKey) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return toolName; }
            @Override public String description() { return "Sleeps for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public boolean parallelSafe() { return parallelSafe; }
            @Override public String serializationGroup() {
                return groupKey != null ? groupKey : ToolRegistry.Tool.super.serializationGroup();
            }
            @Override public String execute(String argsJson, Agent agent) {
                executionOrder.add(toolName + ":start");
                int nowRunning = concurrentExecutions.incrementAndGet();
                // Track the high-water mark so we can assert actual parallelism
                // rather than infer it from wall-clock alone.
                peakConcurrency.updateAndGet(p -> Math.max(p, nowRunning));
                try {
                    // The tool's work: the parallel and serial checks measure wall time against it, and it holds
                    // each call open long enough for peakConcurrency to see the calls overlap.
                    SimulatedDelay.of(TOOL_SLEEP_MS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                } finally {
                    concurrentExecutions.decrementAndGet();
                }
                return "ok-from-" + toolName;
            }
        };
    }

    /** A tool whose every call throws {@code failure}: an unchecked exception or an Error. */
    private static ToolRegistry.Tool failingTool(String toolName, boolean parallelSafe, Supplier<Throwable> failure) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return toolName; }
            @Override public String description() { return "Fails for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public boolean parallelSafe() { return parallelSafe; }
            @Override public String execute(String argsJson, Agent agent) {
                var thrown = failure.get();
                if (thrown instanceof RuntimeException e) throw e;
                throw (Error) thrown;
            }
        };
    }

    private static List<String> contents(List<ChatMessage> messages) {
        return messages.stream().map(m -> String.valueOf(m.content())).toList();
    }

    /** Create agent + conversation in the DB so the commit phase of
     *  executeToolsParallel has real rows to write to. */
    private long[] seedAgentAndConversation() {
        return seedAgentAndConversation("parallel-tool-test");
    }

    private long[] seedAgentAndConversation(String agentName) {
        return Tx.run(() -> {
            var agent = new Agent();
            agent.name = agentName;
            agent.modelProvider = "test";
            agent.modelId = "test";
            agent.save();
            var conv = ConversationService.create(agent, "web", "tester");
            return new long[]{agent.id, conv.id};
        });
    }

    private static void invokeParallel(List<ToolCall> calls, Agent agent, long convId,
                                        List<ChatMessage> messages, AtomicBoolean cancelled)
            throws Exception {
        // JCLAW-21 commit 1: trailing AgentExecutionSink parameter wires
        // per-tool-call assistant + tool-result writes through the sink
        // abstraction. Construct a ConversationSink from the test's persisted
        // conversation so the writes hit the same conversation_message rows the
        // pre-sink tests assert on.
        var conv = (Conversation) Tx.run(() -> ConversationService.findById(convId));
        invokeParallel(calls, agent, convId, messages, cancelled, new ConversationSink(conv));
    }

    private static void invokeParallel(List<ToolCall> calls, Agent agent, long convId,
                                        List<ChatMessage> messages, AtomicBoolean cancelled,
                                        AgentExecutionSink sink)
            throws Exception {
        // JCLAW-170: signature gained the onToolCall Consumer<ToolCallEvent>
        // parameter ahead of the image collector. We pass null here since
        // these tests exercise scheduling semantics, not the per-call event
        // stream — the production code tolerates null onToolCall.
        // JCLAW-299 Phase 2: executeToolsParallel lives on
        // agents.ParallelToolExecutor.
        // JCLAW-883: trailing Set is the turn's offered tool names, which the
        // dispatch guard checks against. null = unrestricted; these tests exercise
        // scheduling semantics, not the guard.
        var m = agents.ParallelToolExecutor.class.getDeclaredMethod("executeToolsParallel",
                List.class, Agent.class, Long.class, List.class,
                java.util.function.Consumer.class, java.util.function.Consumer.class,
                List.class, AtomicBoolean.class, AgentExecutionSink.class,
                Set.class);
        m.setAccessible(true);
        m.invoke(null, calls, agent, convId, messages, null, null, null, cancelled, sink, null);
    }

    // ─── JF-189: an Error from a tool fails its call, not the turn ──────────

    @Test
    void anErrorFromAToolAloneInItsRoundBecomesThatCallsErrorResult() {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var messages = new ArrayList<ChatMessage>();

        var events = EventLogger.captureForTest(() -> {
            try {
                invokeParallel(List.of(new ToolCall("c1", "function", new FunctionCall("missing_class", "{}"))),
                        agent, ids[1], messages, new AtomicBoolean(false));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertEquals(List.of("c1"), messages.stream().map(ChatMessage::toolCallId).toList());
        assertEquals(List.of("Error executing tool 'missing_class': java.lang.NoClassDefFoundError: org/example/Missing"),
                contents(messages));
        var errors = events.stream().filter(e -> e.level().equals("ERROR")).toList();
        assertEquals(1, errors.size(), events.toString());
        var error = errors.getFirst();
        assertEquals("tool", error.category());
        assertEquals(agent.name, error.agentId());
        assertEquals("Tool 'missing_class' threw java.lang.NoClassDefFoundError: org/example/Missing", error.message());
        var trace = error.details().lines().toList();
        assertEquals("java.lang.NoClassDefFoundError: org/example/Missing", trace.getFirst());
        assertTrue(trace.get(1).startsWith("\tat "), "the row carries the stack: " + trace.get(1));
    }

    @Test
    void anErrorFromAToolAmongOthersBecomesThatCallsErrorResultAndTheOthersRunAsUsual() {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var messages = new ArrayList<ChatMessage>();
        var calls = List.of(
                new ToolCall("u1", "function", new FunctionCall("slow_a", "{}")),
                new ToolCall("d1", "function", new FunctionCall("too_deep", "{}")),
                new ToolCall("s1", "function", new FunctionCall("safe_x", "{}")));

        var events = EventLogger.captureMatchingForTest(
                e -> e.level().equals("ERROR") && e.message().contains("'too_deep'"), _ -> {
            try {
                invokeParallel(calls, agent, ids[1], messages, new AtomicBoolean(false));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertEquals(List.of("u1", "d1", "s1"), messages.stream().map(ChatMessage::toolCallId).toList());
        assertEquals(List.of("ok-from-slow_a", "Error executing tool 'too_deep': java.lang.StackOverflowError", "ok-from-safe_x"),
                contents(messages));
        assertEquals(List.of("ERROR Tool 'too_deep' threw java.lang.StackOverflowError"),
                events.stream().map(e -> e.level() + " " + e.message()).toList());
    }

    @Test
    void anExceptionFromAToolStillBecomesItsErrorResult() throws Exception {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var messages = new ArrayList<ChatMessage>();

        invokeParallel(List.of(new ToolCall("c1", "function", new FunctionCall("boom", "{}"))),
                agent, ids[1], messages, new AtomicBoolean(false));

        assertEquals(List.of("Error executing tool 'boom': boom"), contents(messages));
    }

    /** A tool whose outside-content check throws, which runToolCall reaches before executeRich's own catch. */
    private static ToolRegistry.Tool outsideCheckThrows(String toolName, boolean parallelSafe) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return toolName; }
            @Override public String description() { return "Fails its outside-content check for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public boolean parallelSafe() { return parallelSafe; }
            @Override public boolean readsOutsideContent(String argsJson, Agent agent) {
                throw new IllegalStateException("bad args");
            }
            @Override public String execute(String argsJson, Agent agent) { return "ran " + toolName; }
        };
    }

    @Test
    void aCallThatThrowsBeforeItsToolRunsGetsAnErrorResultAndTheCallsAfterItStillRun() throws Exception {
        ToolRegistry.publish(List.of(outsideCheckThrows("check_throws", false),
                outsideCheckThrows("check_throws_safe", true), sleepTool("slow_b", false), sleepTool("safe_x", true)));
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var messages = new ArrayList<ChatMessage>();

        invokeParallel(List.of(
                        new ToolCall("c1", "function", new FunctionCall("check_throws", "{}")),
                        new ToolCall("c2", "function", new FunctionCall("check_throws", "{}")),
                        new ToolCall("c3", "function", new FunctionCall("slow_b", "{}")),
                        new ToolCall("c4", "function", new FunctionCall("check_throws_safe", "{}")),
                        new ToolCall("c5", "function", new FunctionCall("safe_x", "{}"))),
                agent, ids[1], messages, new AtomicBoolean(false));

        assertEquals(List.of("c1", "c2", "c3", "c4", "c5"), messages.stream().map(ChatMessage::toolCallId).toList());
        assertEquals(List.of("Error executing tool: bad args", "Error executing tool: bad args", "ok-from-slow_b",
                "Error executing tool: bad args", "ok-from-safe_x"), contents(messages));
    }

    @Test
    void differentToolsRunInParallel() throws Exception {
        // Three calls to three different tools — each lands in its own
        // tool-name group, so they run on separate virtual threads. Wall
        // clock should be near TOOL_SLEEP_MS (parallel) not 3× it.
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);

        var calls = List.of(
                new ToolCall("call-a", "function", new FunctionCall("slow_a", "{}")),
                new ToolCall("call-b", "function", new FunctionCall("slow_b", "{}")),
                new ToolCall("call-c", "function", new FunctionCall("slow_c", "{}")));
        var messages = new ArrayList<ChatMessage>();

        long t0 = System.nanoTime();
        invokeParallel(calls, agent, ids[1], messages, new AtomicBoolean(false));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        // Assert actual parallelism (not just wall-clock luck): peak
        // concurrent executions should reach 3.
        assertEquals(3, peakConcurrency.get(),
                "expected all 3 tools running concurrently, peak was " + peakConcurrency.get());

        // Wall clock should be closer to TOOL_SLEEP_MS than 3× that. Allow
        // 2× slack to absorb JVM warmup / scheduling jitter in CI.
        assertTrue(elapsedMs < TOOL_SLEEP_MS * 2,
                "expected <%dms, got %dms".formatted(TOOL_SLEEP_MS * 2, elapsedMs));

        // Order invariant: tool results appear in the same order as the
        // input tool calls — LLM history would break if they didn't.
        assertEquals(3, messages.size());
        assertEquals("call-a", messages.get(0).toolCallId());
        assertEquals("call-b", messages.get(1).toolCallId());
        assertEquals("call-c", messages.get(2).toolCallId());
    }

    @Test
    void sameToolCallsRunSequentiallyInDeclaredOrder() throws Exception {
        // JCLAW-80 regression: when the LLM emits multiple calls to the
        // SAME tool in one round, they must run on a single virtual thread
        // in declared order — not race for a shared-state lock. This
        // guarantees behavior is deterministic rather than depending on
        // thread scheduling or lock-acquisition fairness.
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);

        var calls = List.of(
                new ToolCall("nav",    "function", new FunctionCall("slow_a", "{}")),
                new ToolCall("click",  "function", new FunctionCall("slow_a", "{}")),
                new ToolCall("shot",   "function", new FunctionCall("slow_a", "{}")));
        var messages = new ArrayList<ChatMessage>();

        long t0 = System.nanoTime();
        invokeParallel(calls, agent, ids[1], messages, new AtomicBoolean(false));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        // Peak concurrency MUST be 1 — if parallelism leaked through we'd
        // see 3, which is exactly the old bug.
        assertEquals(1, peakConcurrency.get(),
                "same-tool calls must be sequential; peak was " + peakConcurrency.get());

        // Wall clock ≥ 3 × sleep confirms serial execution (minus trivial
        // bookkeeping). Small slack on the lower bound for scheduling.
        assertTrue(elapsedMs >= TOOL_SLEEP_MS * 3 - 50,
                "expected ≥%dms (3× sleep), got %dms".formatted(TOOL_SLEEP_MS * 3, elapsedMs));

        // Declared order preserved in results AND in the actual start order
        // recorded by the tool itself.
        assertEquals(3, messages.size());
        assertEquals("nav",   messages.get(0).toolCallId());
        assertEquals("click", messages.get(1).toolCallId());
        assertEquals("shot",  messages.get(2).toolCallId());
        assertEquals(List.of("slow_a:start", "slow_a:start", "slow_a:start"), executionOrder,
                "all three started by slow_a in order (one thread, serial)");
    }

    @Test
    void parallelSafeToolRunsAllCallsConcurrently() throws Exception {
        // JCLAW-81: a tool that overrides parallelSafe() → true opts out of
        // the same-tool-name group serialization. Three calls to one safe
        // tool run on three virtual threads → peak = 3, wall ≈ 1× sleep.
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);

        var calls = List.of(
                new ToolCall("x1", "function", new FunctionCall("safe_x", "{}")),
                new ToolCall("x2", "function", new FunctionCall("safe_x", "{}")),
                new ToolCall("x3", "function", new FunctionCall("safe_x", "{}")));
        var messages = new ArrayList<ChatMessage>();

        long t0 = System.nanoTime();
        invokeParallel(calls, agent, ids[1], messages, new AtomicBoolean(false));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertEquals(3, peakConcurrency.get(),
                "parallel-safe tool should run all 3 calls concurrently; peak was "
                        + peakConcurrency.get());
        assertTrue(elapsedMs < TOOL_SLEEP_MS * 2,
                "expected <%dms (parallel), got %dms".formatted(TOOL_SLEEP_MS * 2, elapsedMs));

        // Result order still preserved — parallel execution but in-order commit.
        assertEquals(List.of("x1", "x2", "x3"),
                messages.stream().map(ChatMessage::toolCallId).toList());
    }

    @Test
    void mixedSafeAndUnsafeCallsUsingRightStrategyPerGroup() throws Exception {
        // JCLAW-81: a batch that mixes parallel-safe tools with a same-tool
        // unsafe group should use per-call threads for the safe ones and a
        // single serial thread for the unsafe group. Two safe calls + two
        // unsafe-same-tool calls → 3 work units → peak = 3; the unsafe group
        // bounds wall time at ~2× sleep (two serial steps).
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);

        var calls = List.of(
                new ToolCall("u1", "function", new FunctionCall("slow_a", "{}")),
                new ToolCall("s1", "function", new FunctionCall("safe_x", "{}")),
                new ToolCall("u2", "function", new FunctionCall("slow_a", "{}")),
                new ToolCall("s2", "function", new FunctionCall("safe_y", "{}")));
        var messages = new ArrayList<ChatMessage>();

        long t0 = System.nanoTime();
        invokeParallel(calls, agent, ids[1], messages, new AtomicBoolean(false));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        // 3 work units: {slow_a-group}, safe_x, safe_y — all start concurrently.
        assertEquals(3, peakConcurrency.get(),
                "expected peak concurrency of 3 (slow_a group + 2 safe calls); got "
                        + peakConcurrency.get());

        // Wall time bounded by the slowest work unit: the slow_a group runs
        // 2 calls serially (~2× sleep), safe calls finish in 1× sleep.
        assertTrue(elapsedMs >= TOOL_SLEEP_MS * 2 - 50,
                "expected ≥%dms (slow_a serial group), got %dms"
                        .formatted(TOOL_SLEEP_MS * 2, elapsedMs));
        assertTrue(elapsedMs < TOOL_SLEEP_MS * 3,
                "expected <%dms (not fully serial), got %dms"
                        .formatted(TOOL_SLEEP_MS * 3, elapsedMs));

        // Declared order preserved in commit.
        assertEquals(List.of("u1", "s1", "u2", "s2"),
                messages.stream().map(ChatMessage::toolCallId).toList());
    }

    @Test
    void mixedCallsGroupByNameAndParallelizeAcrossGroups() throws Exception {
        // [a, b, a, b] → two groups (a × 2, b × 2). Each group runs on its
        // own virtual thread → 2 threads active at peak, not 4 (no
        // within-group parallelism) and not 1 (no accidental single-thread
        // serialization). Both groups finish in ~2 × TOOL_SLEEP_MS.
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);

        var calls = List.of(
                new ToolCall("a1", "function", new FunctionCall("slow_a", "{}")),
                new ToolCall("b1", "function", new FunctionCall("slow_b", "{}")),
                new ToolCall("a2", "function", new FunctionCall("slow_a", "{}")),
                new ToolCall("b2", "function", new FunctionCall("slow_b", "{}")));
        var messages = new ArrayList<ChatMessage>();

        long t0 = System.nanoTime();
        invokeParallel(calls, agent, ids[1], messages, new AtomicBoolean(false));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertEquals(2, peakConcurrency.get(),
                "expected 2 groups running in parallel, peak was " + peakConcurrency.get());

        // Two groups run in parallel, each sequential internally: ~2× sleep.
        // Lower bound: not faster than one group's serial time (2 × sleep).
        // Upper bound: not slower than fully serial (4 × sleep).
        assertTrue(elapsedMs >= TOOL_SLEEP_MS * 2 - 50,
                "groups should run in parallel but each is serial inside; got %dms".formatted(elapsedMs));
        assertTrue(elapsedMs < TOOL_SLEEP_MS * 4,
                "groups should parallelize, not run fully serial; got %dms".formatted(elapsedMs));

        // Commit order still matches declared order regardless of which
        // group finishes first.
        assertEquals(List.of("a1", "b1", "a2", "b2"),
                messages.stream().map(ChatMessage::toolCallId).toList());
    }

    @Test
    void singleToolSkipsParallelOverhead() throws Exception {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var ranOn = new AtomicReference<Thread>();
        ToolRegistry.publish(List.of(new ToolRegistry.Tool() {
            @Override public String name() { return "thread_probe"; }
            @Override public String description() { return "Records the thread it runs on, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent a) {
                ranOn.set(Thread.currentThread());
                return "ok";
            }
        }));
        var messages = new ArrayList<ChatMessage>();

        invokeParallel(List.of(new ToolCall("solo", "function", new FunctionCall("thread_probe", "{}"))),
                agent, ids[1], messages, new AtomicBoolean(false));

        assertSame(Thread.currentThread(), ranOn.get(), "a lone call runs on the caller's thread, not a work unit's");
        assertEquals(List.of("solo"), messages.stream().map(ChatMessage::toolCallId).toList());
    }

    @Test
    void differentlyNamedToolsWithSharedSerializationGroupRunSequentially() throws Exception {
        // Regression for the subagent_spawn + subagent_yield race:
        // two distinct unsafe tools that share state (e.g. one inserts the
        // SubagentRun row, the other reads it) must serialize even when
        // their names differ. Both opt into the shared "subagent_lifecycle"
        // group via {@link ToolRegistry.Tool#serializationGroup}.
        //
        // Before the fix, name-keyed grouping placed these in two separate
        // VTs running in parallel — yield's findById could fire before
        // spawn's INSERT committed and return null. After the fix, the
        // shared group key collapses them into one serial queue in
        // declared order: spawn finishes (commits the row) before yield
        // begins (reads it).
        ToolRegistry.publish(List.of(
                sleepTool("fake_spawn", false, "subagent_lifecycle"),
                sleepTool("fake_yield", false, "subagent_lifecycle"),
                // A separate unsafe tool with the default (name-keyed) group
                // must NOT be dragged into the shared queue — confirms the
                // grouping is by key, not by some global "all-unsafe" sink.
                sleepTool("unrelated_unsafe", false)));
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);

        var calls = List.of(
                new ToolCall("spawn", "function", new FunctionCall("fake_spawn", "{}")),
                new ToolCall("yield", "function", new FunctionCall("fake_yield", "{}")),
                new ToolCall("other", "function", new FunctionCall("unrelated_unsafe", "{}")));
        var messages = new ArrayList<ChatMessage>();

        long t0 = System.nanoTime();
        invokeParallel(calls, agent, ids[1], messages, new AtomicBoolean(false));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        // Shared-group pair runs on ONE VT; unrelated_unsafe runs on its own VT.
        // Peak concurrency therefore is 2, never 3 — if peak == 3, the shared
        // group was not honored and spawn/yield were racing again.
        assertEquals(2, peakConcurrency.get(),
                "expected peak concurrency of 2 (shared group + 1 unrelated VT); got "
                        + peakConcurrency.get());

        // Declared order inside the shared group is the load-bearing invariant:
        // fake_spawn:start MUST appear before fake_yield:start in the
        // execution-order log, regardless of VT scheduling. The unrelated tool
        // can interleave in any position relative to the pair.
        int spawnIdx = executionOrder.indexOf("fake_spawn:start");
        int yieldIdx = executionOrder.indexOf("fake_yield:start");
        assertTrue(spawnIdx >= 0 && yieldIdx >= 0,
                "both shared-group tools must record their start: " + executionOrder);
        assertTrue(spawnIdx < yieldIdx,
                "fake_spawn must start before fake_yield in the shared group; got "
                        + executionOrder);

        // Wall-clock floor: shared group runs 2 calls serially => >= 2x sleep.
        // Upper bound: unrelated_unsafe runs concurrently with the group, so
        // total stays below 3x sleep (fully serial would be 3x sleep).
        assertTrue(elapsedMs >= TOOL_SLEEP_MS * 2 - 50,
                "shared-group serialization should take >=%dms, got %dms"
                        .formatted(TOOL_SLEEP_MS * 2, elapsedMs));
        assertTrue(elapsedMs < TOOL_SLEEP_MS * 3,
                "unrelated_unsafe should still run in parallel with the shared group; got %dms"
                        .formatted(elapsedMs));

        // Commit-order invariant unchanged: results land in declared input order.
        assertEquals(List.of("spawn", "yield", "other"),
                messages.stream().map(ChatMessage::toolCallId).toList());
    }

    @Test
    void serializationGroupOverrideBeatsDefaultNameGrouping() throws Exception {
        // Boundary check: when two tools share a serializationGroup key and
        // a THIRD tool keeps the default (its own name as the key), the
        // override-pair serializes against each other but not against the
        // third tool.
        //
        // This pins the lookup contract in ToolRegistry.serializationGroupFor:
        // the override is honored even when one of the participating tools
        // hasn't opted in by name match. Without this, a future regression
        // that special-cased "share group only when both tools agree on the
        // override" would let yield race spawn again on the first turn after
        // a registry reload.
        ToolRegistry.publish(List.of(
                sleepTool("pair_alpha", false, "shared_state"),
                sleepTool("pair_beta",  false, "shared_state"),
                sleepTool("loner",      false))); // default group = "loner"
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);

        var calls = List.of(
                new ToolCall("p1", "function", new FunctionCall("pair_alpha", "{}")),
                new ToolCall("p2", "function", new FunctionCall("pair_beta",  "{}")),
                new ToolCall("p3", "function", new FunctionCall("pair_alpha", "{}")),
                new ToolCall("l1", "function", new FunctionCall("loner",      "{}")));
        var messages = new ArrayList<ChatMessage>();

        invokeParallel(calls, agent, ids[1], messages, new AtomicBoolean(false));

        // 4 calls, 2 work units: {shared_state group of 3} + {loner singleton}.
        // Peak == 2: the shared group's single VT + loner's own VT.
        assertEquals(2, peakConcurrency.get(),
                "shared_state group should run on ONE VT in parallel with loner; got peak "
                        + peakConcurrency.get());

        // Inside the shared group, the three calls run in declared order
        // (p1: pair_alpha, p2: pair_beta, p3: pair_alpha). The execution-order
        // log records the start of each — extract just the shared-group rows
        // and assert the order matches LLM-declared.
        var sharedGroupStarts = executionOrder.stream()
                .filter(s -> s.startsWith("pair_alpha:") || s.startsWith("pair_beta:"))
                .toList();
        assertEquals(List.of("pair_alpha:start", "pair_beta:start", "pair_alpha:start"),
                sharedGroupStarts,
                "shared-group calls must execute in declared order on one VT");

        assertEquals(List.of("p1", "p2", "p3", "l1"),
                messages.stream().map(ChatMessage::toolCallId).toList());
    }

    @Test
    void aCommandAndAFileAppendInOneMessageRunInDeclaredOrder() throws Exception {
        // exec sleeps before it appends, so a filesystem append scheduled beside it would land first.
        ShellSandboxDefaults.resetUnconfined();
        try {
            ConfigService.set("shell.allowlist", "echo,sleep");
            ToolRegistry.publish(List.of(new ShellExecTool(), new FileSystemTools()));
            // Committed: the gate reads the chat's origin on the serial tool thread.
            long[] ids = SeparateTx.run(() -> {
                var created = AgentService.create(WORKSPACE_AGENT, "test", "test");
                var conv = ConversationService.create(created, "web", "tester");
                return new long[]{created.id, conv.id};
            });
            var agent = (Agent) Agent.findById(ids[0]);
            var conv = (Conversation) Tx.run(() -> ConversationService.findById(ids[1]));
            var calls = List.of(
                    new ToolCall("run", "function", new FunctionCall("exec",
                            "{\"command\":\"sleep 0.5 && echo first >> order.txt\",\"why\":\"test\"}")),
                    new ToolCall("edit", "function", new FunctionCall("filesystem",
                            "{\"action\":\"appendFile\",\"path\":\"order.txt\",\"content\":\"second\\n\"}")));

            // The operator's web chat, so exec passes the approval gate.
            ParallelToolExecutor.executeToolsParallel(calls, agent, ids[1], new ArrayList<>(),
                    null, null, null, new AtomicBoolean(false), new ConversationSink(conv), null);

            assertEquals("first\nsecond\n",
                    Files.readString(AgentService.workspacePath(WORKSPACE_AGENT).resolve("order.txt")));
        } finally {
            ShellSandboxDefaults.reset();
            deleteDir(AgentService.workspacePath(WORKSPACE_AGENT));
        }
    }

    // ─── JF-369: reads in the workspace group run at once, writes keep their place ──────────

    /** A workspace-group tool whose call only reads when its arguments say so, recording each call's start and end. */
    private ToolRegistry.Tool workspaceStub(List<String> events) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return "ws_stub"; }
            @Override public String description() { return "Reads or writes for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String serializationGroup() { return ToolRegistry.WORKSPACE_GROUP; }
            @Override public boolean readsOnly(String argsJson) {
                return "read".equals(ToolRegistry.actionOf(argsJson));
            }
            @Override public String execute(String argsJson, Agent agent) {
                var label = com.google.gson.JsonParser.parseString(argsJson).getAsJsonObject().get("label").getAsString();
                events.add(label + ":start");
                int nowRunning = concurrentExecutions.incrementAndGet();
                peakConcurrency.updateAndGet(p -> Math.max(p, nowRunning));
                try {
                    // The tool's work: the reads' wall-time check measures against it, and it holds each call open
                    // long enough for peakConcurrency to see whether calls overlap.
                    SimulatedDelay.of(TOOL_SLEEP_MS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                } finally {
                    concurrentExecutions.decrementAndGet();
                    events.add(label + ":end");
                }
                return "done-" + label;
            }
        };
    }

    private static ToolCall workspaceCall(String action, String label) {
        return new ToolCall(label, "function", new FunctionCall("ws_stub",
                "{\"action\":\"%s\",\"label\":\"%s\"}".formatted(action, label)));
    }

    private List<ChatMessage> runWorkspaceCalls(List<String> events, ToolCall... calls) throws Exception {
        ToolRegistry.publish(List.of(workspaceStub(events)));
        long[] ids = seedAgentAndConversation();
        var messages = new ArrayList<ChatMessage>();
        invokeParallel(List.of(calls), (Agent) Agent.findById(ids[0]), ids[1], messages, new AtomicBoolean(false));
        return messages;
    }

    @Test
    void threeReadsInOneResponseRunAtTheSameTime() throws Exception {
        var events = Collections.synchronizedList(new ArrayList<String>());
        long t0 = System.nanoTime();
        var messages = runWorkspaceCalls(events,
                workspaceCall("read", "r1"), workspaceCall("read", "r2"), workspaceCall("read", "r3"));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertEquals(3, peakConcurrency.get(), "the three reads must overlap: " + events);
        assertTrue(elapsedMs < TOOL_SLEEP_MS * 2,
                "three %d ms reads took %d ms, where one after another takes %d".formatted(
                        TOOL_SLEEP_MS, elapsedMs, TOOL_SLEEP_MS * 3));
        assertEquals(List.of("r1", "r2", "r3"), messages.stream().map(ChatMessage::toolCallId).toList(),
                "results go back in declared order");
        assertEquals(List.of("done-r1", "done-r2", "done-r3"), contents(messages));
    }

    @Test
    void aWriteWaitsForTheReadsBeforeItAndHoldsBackTheReadsAfterIt() throws Exception {
        var events = Collections.synchronizedList(new ArrayList<String>());
        var messages = runWorkspaceCalls(events,
                workspaceCall("read", "r1"), workspaceCall("read", "r2"), workspaceCall("write", "w"),
                workspaceCall("read", "r3"), workspaceCall("read", "r4"));

        var writeStart = events.indexOf("w:start");
        assertTrue(writeStart > events.indexOf("r1:end") && writeStart > events.indexOf("r2:end"), events.toString());
        var writeEnd = events.indexOf("w:end");
        assertTrue(events.indexOf("r3:start") > writeEnd && events.indexOf("r4:start") > writeEnd, events.toString());
        assertEquals(2, peakConcurrency.get(), "two reads at a time, never the write beside one: " + events);
        assertEquals(List.of("r1", "r2", "w", "r3", "r4"), messages.stream().map(ChatMessage::toolCallId).toList());
    }

    @Test
    void aLoneReadBetweenWritesKeepsItsPlace() throws Exception {
        var events = Collections.synchronizedList(new ArrayList<String>());
        runWorkspaceCalls(events, workspaceCall("write", "w1"), workspaceCall("read", "r"), workspaceCall("write", "w2"));

        assertEquals(List.of("w1:start", "w1:end", "r:start", "r:end", "w2:start", "w2:end"), events);
        assertEquals(1, peakConcurrency.get());
    }

    @Test
    void aFileReadBeforeAWriteSeesTheOldTextAndOneAfterItTheNew() throws Exception {
        ToolRegistry.publish(List.of(new FileSystemTools()));
        try {
            long[] ids = Tx.run(() -> {
                var created = AgentService.create(WORKSPACE_AGENT, "test", "test");
                var conv = ConversationService.create(created, "web", "tester");
                return new long[]{created.id, conv.id};
            });
            Files.writeString(AgentService.workspacePath(WORKSPACE_AGENT).resolve("note.txt"), "old");
            var read = "{\"action\":\"readFile\",\"path\":\"note.txt\"}";
            var calls = List.of(
                    new ToolCall("before-1", "function", new FunctionCall("filesystem", read)),
                    new ToolCall("before-2", "function", new FunctionCall("filesystem", read)),
                    new ToolCall("write", "function", new FunctionCall("filesystem",
                            "{\"action\":\"writeFile\",\"path\":\"note.txt\",\"content\":\"new\"}")),
                    new ToolCall("after-1", "function", new FunctionCall("filesystem", read)),
                    new ToolCall("after-2", "function", new FunctionCall("filesystem", read)));
            var messages = new ArrayList<ChatMessage>();
            var agent = (Agent) Agent.findById(ids[0]);
            var conv = (Conversation) Tx.run(() -> ConversationService.findById(ids[1]));
            DangerousActionGate.withOwnerInitiated(true, conv, () -> {
                ParallelToolExecutor.executeToolsParallel(calls, agent, ids[1], messages,
                        null, null, null, new AtomicBoolean(false), new ConversationSink(conv), null);
                return null;
            });

            var byId = new java.util.LinkedHashMap<String, String>();
            for (var m : messages) byId.put(m.toolCallId(), String.valueOf(m.content()));
            assertEquals(List.of("before-1", "before-2", "write", "after-1", "after-2"), List.copyOf(byId.keySet()));
            assertTrue(byId.get("before-1").contains("old") && byId.get("before-2").contains("old"), byId.toString());
            assertTrue(byId.get("after-1").contains("new") && byId.get("after-2").contains("new"), byId.toString());
            assertFalse(byId.get("after-1").contains("old"), byId.toString());
        } finally {
            deleteDir(AgentService.workspacePath(WORKSPACE_AGENT));
        }
    }

    @Test
    void onlyActionsThatReadAreDeclaredReadOnly() {
        var fs = new FileSystemTools();
        assertTrue(fs.readsOnly("{\"action\":\"readFile\",\"path\":\"a\"}"));
        assertTrue(fs.readsOnly("{\"action\":\"listFiles\",\"path\":\".\"}"));
        for (var action : List.of("writeFile", "appendFile", "editFile", "editLines", "applyPatch")) {
            assertFalse(fs.readsOnly("{\"action\":\"%s\",\"path\":\"a\"}".formatted(action)), action);
        }
        assertFalse(fs.readsOnly("{\"path\":\"a\"}"), "no action");
        assertFalse(fs.readsOnly("not json"), "malformed arguments");
        var documents = new DocumentsTool();
        assertTrue(documents.readsOnly("{\"action\":\"readDocument\",\"path\":\"a.pdf\"}"));
        assertFalse(documents.readsOnly("{\"action\":\"writeDocument\",\"path\":\"a.pdf\"}"));
        assertTrue(new SkillReadTool().readsOnly("{}"));
        assertFalse(new ShellExecTool().readsOnly("{\"command\":\"cat a\"}"), "a command can do anything");
        assertFalse(ToolRegistry.readsOnly("no_such_tool", "{\"action\":\"readFile\"}"));
        assertFalse(ToolRegistry.readsOnly("filesystem", null));
    }

    private static void deleteDir(Path dir) {
        if (!Files.exists(dir)) return;
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException _) {
            // best effort: a leftover workspace only affects this class's next run
        }
    }

    @Test
    void aBatchStoppedBeforeItStartsRunsNoCall() throws Exception {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var messages = new ArrayList<ChatMessage>();

        // A serial group and a parallel-safe call each check the flag before starting: the sync loop dispatches a round
        // without checking it, and a parallel-safe call can be an MCP or jclaw_api write.
        invokeParallel(List.of(
                        new ToolCall("x", "function", new FunctionCall("slow_a", "{}")),
                        new ToolCall("s1", "function", new FunctionCall("safe_x", "{}")),
                        new ToolCall("y", "function", new FunctionCall("slow_b", "{}")),
                        new ToolCall("s2", "function", new FunctionCall("safe_y", "{}"))),
                agent, ids[1], messages, new AtomicBoolean(true));

        assertEquals(List.of(), executionOrder);
        assertEquals(List.of(), messages);
    }

    @Test
    void aSingleCallOfAStoppedTurnDoesNotRun() throws Exception {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var messages = new ArrayList<ChatMessage>();

        invokeParallel(List.of(new ToolCall("solo", "function", new FunctionCall("slow_a", "{}"))),
                agent, ids[1], messages, new AtomicBoolean(true));

        assertEquals(List.of(), executionOrder);
        assertEquals(List.of(), messages);
    }

    @Test
    void aStopDuringASerialGroupSkipsTheGroupsLaterCalls() throws Exception {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var cancelled = new AtomicBoolean();
        ToolRegistry.publish(List.of(sleepTool("slow_a", false), new ToolRegistry.Tool() {
            @Override public String name() { return "stop_turn"; }
            @Override public String description() { return "Stops the turn from inside slow_a's group, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String serializationGroup() { return "slow_a"; }
            @Override public String execute(String argsJson, Agent a) {
                executionOrder.add("stop_turn:start");
                cancelled.set(true);
                return "stopped";
            }
        }));
        var messages = new ArrayList<ChatMessage>();

        invokeParallel(List.of(
                        new ToolCall("stop", "function", new FunctionCall("stop_turn", "{}")),
                        new ToolCall("a1", "function", new FunctionCall("slow_a", "{}")),
                        new ToolCall("a2", "function", new FunctionCall("slow_a", "{}"))),
                agent, ids[1], messages, cancelled);

        assertEquals(List.of("stop_turn:start"), executionOrder);
        assertEquals(List.of("stopped"), contents(messages));
    }

    /** Records which JPA EntityManager each persisted write ran under. Play binds
     *  exactly one EntityManager per transaction, so the distinct count is the
     *  number of transactions the commit phase opened. */
    private static final class TxRecordingSink extends ConversationSink {
        private final Set<EntityManager> ems = Collections.newSetFromMap(new IdentityHashMap<>());
        private int writes;

        TxRecordingSink(Conversation conversation) {
            super(conversation);
        }

        @Override
        public void appendToolResult(String toolCallId, String result, String structuredJson) {
            ems.add(JPA.em());
            writes++;
            super.appendToolResult(toolCallId, result, structuredJson);
        }
    }

    @Test
    void toolRoundCommitsOnceForTheWholeBatch() throws Exception {
        // JCLAW-751: the commit phase runs where dispatch leaves it — a background
        // thread with no ambient transaction — so a Tx.run per tool call cost a
        // connection checkout, begin and commit per call. Three calls, one commit.
        var sinkRef = new AtomicReference<TxRecordingSink>();
        var failure = new AtomicReference<Throwable>();
        var messages = new ArrayList<ChatMessage>();
        var calls = List.of(
                new ToolCall("t1", "function", new FunctionCall("safe_x", "{}")),
                new ToolCall("t2", "function", new FunctionCall("safe_x", "{}")),
                new ToolCall("t3", "function", new FunctionCall("safe_x", "{}")));

        // The test method itself runs inside TransactionalUnitTest's transaction, which
        // would swallow the distinction (Tx.run joins an ambient one). Seed AND run on
        // a thread that has none, which is also the production shape. The unique agent
        // name keeps the committed row clear of the rows earlier classes left.
        var runner = Thread.ofPlatform().start(() -> {
            try {
                var ids = seedAgentAndConversation("one-tx-" + System.nanoTime());
                Agent agent = Tx.run(() -> Agent.findById(ids[0]));
                Conversation conv = Tx.run(() -> ConversationService.findById(ids[1]));
                var sink = new TxRecordingSink(conv);
                sinkRef.set(sink);
                invokeParallel(calls, agent, ids[1], messages, new AtomicBoolean(false), sink);
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        runner.join();
        if (failure.get() != null) throw new IllegalStateException(failure.get());

        assertEquals(3, messages.size());
        assertEquals(3, sinkRef.get().writes, "every call must still be persisted");
        assertEquals(1, sinkRef.get().ems.size(),
                "the whole round must commit in ONE transaction; saw " + sinkRef.get().ems.size());
    }

    @Test
    void aParallelBatchThatReadsOutsideTextWaitsOnNoLockTheTurnHolds() throws Exception {
        // The turn's own transaction holds the conversation row once it stores a message; each parallel call runs
        // on its own thread, outside that transaction.
        var ids = SeparateTx.run(() -> seedAgentAndConversation("outside-lock-" + System.nanoTime()));
        Agent agent = Tx.run(() -> Agent.findById(ids[0]));
        Conversation conv = Tx.run(() -> ConversationService.findById(ids[1]));
        ConversationService.appendUserMessage(conv, "Read the page.");
        JPA.em().flush();
        var messages = new ArrayList<ChatMessage>();

        invokeParallel(List.of(
                        new ToolCall("a", "function", new FunctionCall("safe_x", "{}")),
                        new ToolCall("b", "function", new FunctionCall("safe_y", "{}"))),
                agent, conv.id, messages, new AtomicBoolean(false), new ConversationSink(conv));

        assertEquals(List.of("ok-from-safe_x", "ok-from-safe_y"), messages.stream().map(ChatMessage::content).toList());
        assertTrue(ConversationService.hasReadOutsideContent(conv.id));
    }

    @Test
    void generatedAttachmentFramesCarryTheSameShapeAsAConversationReload() throws Exception {
        // JCLAW-1231: the live tool_call frame and the reload response each built the
        // per-attachment JSON themselves, and the frame's copy had lost `deleted`.
        var att = new models.MessageAttachment();
        att.uuid = "att-uuid";
        att.originalFilename = "render.png";
        att.mimeType = "image/png";
        att.sizeBytes = 1234L;
        att.kind = models.MessageAttachment.KIND_IMAGE;
        att.generated = true;

        var m = agents.ParallelToolExecutor.class.getDeclaredMethod(
                "generatedAttachmentsJson", List.class);
        m.setAccessible(true);
        var frame = com.google.gson.JsonParser.parseString((String) m.invoke(null, List.of(att)))
                .getAsJsonArray().get(0).getAsJsonObject();

        assertEquals(services.AttachmentService.toView(att).keySet(), frame.keySet(),
                "the streamed frame must carry the same keys the reload response does");
        assertFalse(frame.get("deleted").getAsBoolean(),
                "a freshly generated attachment is present, so the chip shows no deleted marker");
    }

    /** {@code expandMcpCallForLogging}'s display name and args, reached by reflection: the record is private. */
    private static List<Object> mcpDisplay(String name, String args) throws Exception {
        var m = agents.ParallelToolExecutor.class.getDeclaredMethod("expandMcpCallForLogging", String.class, String.class);
        m.setAccessible(true);
        var display = m.invoke(null, name, args);
        var displayName = display.getClass().getDeclaredMethod("name");
        var displayArgs = display.getClass().getDeclaredMethod("args");
        displayName.setAccessible(true);
        displayArgs.setAccessible(true);
        return List.of(displayName.invoke(display), displayArgs.invoke(display));
    }

    @Test
    void anMcpReadIsLoggedAsAReadOfItsQuotedUri() throws Exception {
        assertEquals(List.of("mcp_serpapi read", "\"x://a\""), mcpDisplay("mcp_serpapi", "{\"read\":\"x://a\"}"));
        assertEquals(List.of("mcp_serpapi read", "\"x://a\""), mcpDisplay("mcp_serpapi", "{\"tool\":\"search\",\"read\":\"x://a\"}"),
                "the read branch runs first, as it does in the handle");
        assertEquals(List.of("mcp_serpapi read", "\"x://a\\nINFO forged\""),
                mcpDisplay("mcp_serpapi", "{\"read\":\"x://a\\nINFO forged\"}"), "a newline stays escaped on one line");
        assertEquals(List.of("mcp_serpapi_search", "{\"q\":1}"), mcpDisplay("mcp_serpapi", "{\"tool\":\"search\",\"args\":{\"q\":1}}"));
        assertEquals(List.of("mcp_serpapi_search", "{\"q\":1}"),
                mcpDisplay("mcp_serpapi", "{\"tool\":\"search\",\"read\":\"\",\"args\":{\"q\":1}}"),
                "a blank read beside an action is the action");
        assertEquals(List.of("mcp_serpapi read", "\"\""), mcpDisplay("mcp_serpapi", "{\"read\":\"\"}"),
                "the handle refuses a blank read alone as a read, so the log names a read");
        assertEquals(List.of("mcp_serpapi read", "5"), mcpDisplay("mcp_serpapi", "{\"read\":5}"),
                "and a read that is not a string");
        assertEquals(List.of("mcp_x", "{\"tool\":"), mcpDisplay("mcp_x", "{\"tool\":"),
                "truncated arguments are logged as the model sent them");
    }

    @Test
    void aLoneMcpCallWithTruncatedArgumentsGetsTheMalformedArgumentsResult() {
        var server = new McpServerTool("trunc-" + System.nanoTime());
        ToolRegistry.publish(List.of(server));
        long[] ids = seedAgentAndConversation();
        var args = "{\"tool\":\"search\",\"args\":{\"q\":\"ab";

        assertEquals(List.of(malformedArgumentsResult(server.name(), args)),
                runRound(ids, call("t1", server.name(), args)));
    }

    // ─── JF-1321: a call whose arguments were cut off gets the registry's answer, alone or in a round ───

    private static final String TRUNCATED_FILE_READ = "{\"action\":\"readFile\",\"path\":\"notes/to";
    private static final String TRUNCATED_RECALL = "{\"action\":\"recall\",\"query\":\"what the operator sa";

    /** What the registry tells the model about a call whose arguments do not parse. */
    private static String malformedArgumentsResult(String toolName, String args) {
        var parseError = assertThrows(JsonSyntaxException.class, () -> JsonParser.parseString(args)).getMessage();
        return ("Error: Tool '%s' received malformed arguments (likely truncated by the model's output "
                + "token limit). Try breaking the task into smaller steps — for example, write large files in "
                + "multiple smaller operations instead of one big call. Parse error: %s")
                .formatted(toolName, parseError);
    }

    private static ToolCall call(String id, String tool, String args) {
        return new ToolCall(id, "function", new FunctionCall(tool, args));
    }

    /** Runs {@code calls} as one tool round of conversation {@code ids[1]}; returns the results the model reads. */
    private static List<String> runRound(long[] ids, ToolCall... calls) {
        var agent = (Agent) Agent.findById(ids[0]);
        var conv = (Conversation) Tx.run(() -> ConversationService.findById(ids[1]));
        var messages = new ArrayList<ChatMessage>();
        ParallelToolExecutor.executeToolsParallel(List.of(calls), agent, ids[1], messages, null, null, null,
                new AtomicBoolean(false), new ConversationSink(conv), null);
        return contents(messages);
    }

    /** {@code real}, recording its name in {@code ran} each time a call reaches it. */
    private static ToolRegistry.Tool recordingRuns(ToolRegistry.Tool real, List<String> ran) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return real.name(); }
            @Override public String description() { return real.description(); }
            @Override public Map<String, Object> parameters() { return real.parameters(); }
            @Override public String serializationGroup() { return real.serializationGroup(); }
            @Override public boolean readsOnly(String argsJson) { return real.readsOnly(argsJson); }
            @Override public boolean readsOutsideContent(String argsJson, Agent agent) {
                return real.readsOutsideContent(argsJson, agent);
            }
            @Override public String execute(String argsJson, Agent agent) {
                ran.add(real.name());
                return real.execute(argsJson, agent);
            }
            @Override public ToolRegistry.ToolResult executeRich(String argsJson, Agent agent) {
                ran.add(real.name());
                return real.executeRich(argsJson, agent);
            }
        };
    }

    @Test
    void aLoneFilesystemCallWithTruncatedArgumentsGetsTheMalformedArgumentsResult() {
        ToolRegistry.publish(List.of(new FileSystemTools()));
        long[] ids = seedAgentAndConversation();

        assertEquals(List.of(malformedArgumentsResult("filesystem", TRUNCATED_FILE_READ)),
                runRound(ids, call("f1", "filesystem", TRUNCATED_FILE_READ)));
        assertFalse(ConversationService.hasReadOutsideContent(ids[1]), "a call that never ran read nothing");
    }

    @Test
    void aLoneMemoryCallWithTruncatedArgumentsGetsTheMalformedArgumentsResult() {
        ToolRegistry.publish(List.of(new MemoryTool()));
        long[] ids = seedAgentAndConversation();

        assertEquals(List.of(malformedArgumentsResult("memory", TRUNCATED_RECALL)),
                runRound(ids, call("m1", "memory", TRUNCATED_RECALL)));
        assertFalse(ConversationService.hasReadOutsideContent(ids[1]), "a call that never ran read nothing");
    }

    @Test
    void callsWithTruncatedArgumentsInARoundOfTwoGetTheMalformedArgumentsResult() {
        ToolRegistry.publish(List.of(new FileSystemTools(), new MemoryTool()));
        long[] ids = seedAgentAndConversation();

        assertEquals(List.of(malformedArgumentsResult("filesystem", TRUNCATED_FILE_READ),
                        malformedArgumentsResult("memory", TRUNCATED_RECALL)),
                runRound(ids, call("f1", "filesystem", TRUNCATED_FILE_READ), call("m1", "memory", TRUNCATED_RECALL)));
        assertFalse(ConversationService.hasReadOutsideContent(ids[1]), "calls that never ran read nothing");
    }

    @Test
    void aLoneFilesystemCallWithEmptyArgumentsGetsTheEmptyArgumentsResult() {
        ToolRegistry.publish(List.of(new FileSystemTools()));
        long[] ids = seedAgentAndConversation();

        assertEquals(List.of("Error: Tool 'filesystem' received empty arguments. The model's response was likely "
                        + "truncated before the tool call completed. Try breaking the task into smaller steps — for "
                        + "example, write large files in multiple smaller operations instead of one big call."),
                runRound(ids, call("f1", "filesystem", "")));
        assertFalse(ConversationService.hasReadOutsideContent(ids[1]), "a call that never ran read nothing");
    }

    @Test
    void aCallWithTruncatedArgumentsNeverReachesItsTool() {
        var ran = Collections.synchronizedList(new ArrayList<String>());
        ToolRegistry.publish(List.of(recordingRuns(new FileSystemTools(), ran), recordingRuns(new MemoryTool(), ran)));
        long[] ids = seedAgentAndConversation();

        runRound(ids, call("f1", "filesystem", TRUNCATED_FILE_READ));
        runRound(ids, call("m1", "memory", TRUNCATED_RECALL));
        runRound(ids, call("f2", "filesystem", TRUNCATED_FILE_READ), call("m2", "memory", TRUNCATED_RECALL));
        runRound(ids, call("f3", "filesystem", ""));

        assertEquals(List.of(), ran);
        assertFalse(ConversationService.hasReadOutsideContent(ids[1]));
    }

    @Test
    void wellFormedFilesystemCallsStillRunAndOnlyTheReadMarksTheConversation() {
        var ran = Collections.synchronizedList(new ArrayList<String>());
        ToolRegistry.publish(List.of(recordingRuns(new FileSystemTools(), ran)));
        try {
            long[] ids = Tx.run(() -> {
                var created = AgentService.create(WORKSPACE_AGENT, "test", "test");
                var conv = ConversationService.create(created, "web", "tester");
                return new long[]{created.id, conv.id};
            });

            assertEquals(List.of("File written successfully: note.txt"), runRound(ids,
                    call("w", "filesystem", "{\"action\":\"writeFile\",\"path\":\"note.txt\",\"content\":\"kept\"}")));
            assertFalse(ConversationService.hasReadOutsideContent(ids[1]), "a write brings no text in");
            assertEquals(List.of("kept"),
                    runRound(ids, call("r", "filesystem", "{\"action\":\"readFile\",\"path\":\"note.txt\"}")));
            assertTrue(ConversationService.hasReadOutsideContent(ids[1]), "a read of a workspace file does");
            assertEquals(List.of("filesystem", "filesystem"), ran);
        } finally {
            deleteDir(AgentService.workspacePath(WORKSPACE_AGENT));
        }
    }

    @Test
    void wellFormedMemoryCallsStillRunAndOnlyARecallMarksTheConversation() {
        var ran = Collections.synchronizedList(new ArrayList<String>());
        ToolRegistry.publish(List.of(recordingRuns(new MemoryTool(), ran)));
        long[] ids = seedAgentAndConversation();

        assertEquals(List.of("Error: `text` is required for store."),
                runRound(ids, call("s", "memory", "{\"action\":\"store\",\"text\":\"\"}")));
        assertFalse(ConversationService.hasReadOutsideContent(ids[1]), "a store echoes no memory");
        assertEquals(List.of("Error: `query` is required for recall."),
                runRound(ids, call("r", "memory", "{\"action\":\"recall\",\"query\":\"\"}")));
        assertTrue(ConversationService.hasReadOutsideContent(ids[1]), "a recall can echo what a guest said");
        assertEquals(List.of("memory", "memory"), ran);
    }

    @Test
    void aCallWhoseArgumentsAreNotAnObjectGetsTheSameErrorAloneOrInARoundAndNeverRuns() {
        var ran = Collections.synchronizedList(new ArrayList<String>());
        ToolRegistry.publish(List.of(recordingRuns(new FileSystemTools(), ran), recordingRuns(new MemoryTool(), ran)));
        long[] ids = seedAgentAndConversation();
        var notAnObject = "Error executing tool: Not a JSON Object: []";

        assertEquals(List.of(notAnObject), runRound(ids, call("f1", "filesystem", "[]")));
        assertEquals(List.of(notAnObject), runRound(ids, call("m1", "memory", "[]")));
        assertEquals(List.of(notAnObject, notAnObject),
                runRound(ids, call("f2", "filesystem", "[]"), call("m2", "memory", "[]")));
        assertEquals(List.of(), ran);
        assertFalse(ConversationService.hasReadOutsideContent(ids[1]));
    }

    @Test
    void aLoneCallThatThrowsBeforeItsToolRunsGetsAnErrorResult() {
        ToolRegistry.publish(List.of(outsideCheckThrows("check_throws", false)));
        long[] ids = seedAgentAndConversation();

        assertEquals(List.of("Error executing tool: bad args"), runRound(ids, call("c1", "check_throws", "{}")));
        assertFalse(ConversationService.hasReadOutsideContent(ids[1]));
    }

    @Test
    void aVideoJobResultIsSavedAsAPlaceholderThatTheLiveFrameCarries() {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var conv = (Conversation) Tx.run(() -> ConversationService.findById(ids[1]));
        var job = new VideoGenerationJob();
        job.provider = "replicate";
        job.state = VideoGenerationJob.State.RUNNING;
        job.providerJobId = "pred-parallel";
        job.save();
        long jobId = job.id;
        ToolRegistry.publish(List.of(new ToolRegistry.Tool() {
            @Override public String name() { return "submit_video"; }
            @Override public String description() { return "Submits a video job, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolRegistry.ToolResult executeRich(String argsJson, Agent a) {
                return ToolRegistry.ToolResult.withVideoJob("submitted", jobId, null);
            }
            @Override public String execute(String argsJson, Agent a) { return "submitted"; }
        }));
        var frames = new ArrayList<AgentRunner.ToolCallEvent>();

        ParallelToolExecutor.executeToolsParallel(
                List.of(new ToolCall("v1", "function", new FunctionCall("submit_video", "{}"))),
                agent, ids[1], new ArrayList<>(), null, frames::add, null, new AtomicBoolean(false),
                new ConversationSink(conv), null);
        JPA.em().flush();
        JPA.em().clear();

        List<MessageAttachment> saved = MessageAttachment.find("message.conversation.id = ?1", ids[1]).fetch();
        assertEquals(List.of("assistant VIDEO 0 " + jobId), saved.stream()
                        .map(a -> a.message.role + " " + a.kind + " " + a.sizeBytes + " " + a.generationJobId).toList(),
                "one zero-byte placeholder linked to the job, on the assistant row that called the tool");
        var placeholder = saved.getFirst().uuid;
        assertEquals(List.of(List.of(placeholder + " VIDEO " + jobId)),
                frames.stream().map(f -> frameAttachments(f.generatedAttachmentsJson())).toList(),
                "the live frame carries the placeholder, which starts the chat's progress poll");
        assertEquals(List.of(List.of(placeholder)),
                frames.stream().map(AgentRunner.ToolCallEvent::generatedAttachmentUuids).toList());
        assertEquals(ids[1], ((VideoGenerationJob) VideoGenerationJob.findById(jobId)).conversation.id);
    }

    /** Each attachment of a frame's {@code generatedAttachmentsJson} as "uuid kind job", none when it carries none. */
    private static List<String> frameAttachments(String json) {
        if (json == null) return List.of();
        return JsonParser.parseString(json).getAsJsonArray().asList().stream()
                .map(JsonElement::getAsJsonObject)
                .map(o -> o.get("uuid").getAsString() + " " + o.get("kind").getAsString() + " "
                        + o.get("generationJobId").getAsLong())
                .toList();
    }

    // --- the turn's stop signal reaches the tool (JCLAW-1274) ---------------------------------

    /** Records what {@link ToolContext#cancelled()} reads before and after {@code stop} runs mid-call. */
    private static ToolRegistry.Tool stopWatcher(Runnable stop, List<String> seen) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return "stop_watch"; }
            @Override public String description() { return "Watches the stop signal for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                var before = ToolContext.cancelled();
                stop.run();
                seen.add(before + "->" + ToolContext.cancelled());
                return "ok";
            }
        };
    }

    private static final ToolCall WATCH = new ToolCall("watch", "function", new FunctionCall("stop_watch", "{}"));
    private static final ToolCall ALONGSIDE = new ToolCall("x1", "function", new FunctionCall("safe_x", "{}"));

    @Test
    void theStopFlagReachesASingleCall() throws Exception {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var cancelled = new AtomicBoolean();
        var seen = Collections.synchronizedList(new ArrayList<String>());
        ToolRegistry.publish(List.of(stopWatcher(() -> cancelled.set(true), seen)));

        invokeParallel(List.of(WATCH), agent, ids[1], new ArrayList<>(), cancelled);

        assertEquals(List.of("false->true"), seen);
    }

    @Test
    void theStopFlagReachesACallInAMultiCallBatch() throws Exception {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var cancelled = new AtomicBoolean();
        var seen = Collections.synchronizedList(new ArrayList<String>());
        ToolRegistry.publish(List.of(stopWatcher(() -> cancelled.set(true), seen), sleepTool("safe_x", true)));

        invokeParallel(List.of(WATCH, ALONGSIDE), agent, ids[1], new ArrayList<>(), cancelled);

        assertEquals(List.of("false->true"), seen);
    }

    @Test
    void aSubagentStopReachesACallOnAWorkUnitThread() throws Exception {
        // The run's scope is bound to the child's own thread; a multi-call batch runs each call on another.
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var runId = -ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        var seen = Collections.synchronizedList(new ArrayList<String>());
        ToolRegistry.publish(List.of(stopWatcher(() -> SubagentRegistry.requestStop(runId), seen),
                sleepTool("safe_x", true)));
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        try {
            SubagentRegistry.callAsRun(runId, () -> {
                invokeParallel(List.of(WATCH, ALONGSIDE), agent, ids[1], new ArrayList<>(), null);
                return null;
            });
        } finally {
            SubagentRegistry.unregister(runId);
        }

        assertEquals(List.of("false->true"), seen);
    }

    // JCLAW-1573: a killed or timed-out subagent's in-flight tool stops with it.
    private static final ToolCall CANCEL_WATCH = new ToolCall("cw", "function", new FunctionCall("cancel_watch", "{}"));

    /** Registers a cancel action and reports whether it ran within 5 s. */
    private static ToolRegistry.Tool cancelWatcher(java.util.concurrent.CountDownLatch started,
                                                   CompletableFuture<String> outcome) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return "cancel_watch"; }
            @Override public String description() { return "Waits for its turn to be stopped, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                var stopped = new java.util.concurrent.CountDownLatch(1);
                try (var _ = ToolContext.onCancel(stopped::countDown)) {
                    started.countDown();
                    outcome.complete(stopped.await(5, java.util.concurrent.TimeUnit.SECONDS) ? "stopped" : "never");
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return "ok";
            }
        };
    }

    @Test
    void stoppingASubagentStopsTheToolItIsRunning() throws Exception {
        assertEquals("stopped", stopASubagentMidTool(List.of(CANCEL_WATCH)));
    }

    @Test
    void stoppingASubagentStopsAToolItIsRunningInABatch() throws Exception {
        assertEquals("stopped", stopASubagentMidTool(List.of(CANCEL_WATCH, ALONGSIDE)));
    }

    @Test
    void stoppingASubagentStopsTheToolItIsRunningThoughItsTurnHoldsAFlagOfItsOwn() throws Exception {
        // A session child's turn takes its conversation, so it holds a turn flag too (JF-197).
        assertEquals("stopped", stopASubagentMidTool(List.of(CANCEL_WATCH), new AtomicBoolean()));
    }

    private String stopASubagentMidTool(List<ToolCall> calls) throws Exception {
        return stopASubagentMidTool(calls, null);
    }

    private String stopASubagentMidTool(List<ToolCall> calls, AtomicBoolean turnCancel) throws Exception {
        long[] ids = seedAgentAndConversation();
        // The loop runs on a thread of its own, which reads the conversation.
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var agent = (Agent) Agent.findById(ids[0]);
        var runId = -ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        var started = new java.util.concurrent.CountDownLatch(1);
        var outcome = new CompletableFuture<String>();
        ToolRegistry.publish(List.of(cancelWatcher(started, outcome), sleepTool("safe_x", true)));
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        var loop = Thread.ofVirtual().start(() -> {
            try {
                SubagentRegistry.callAsRun(runId, () -> {
                    invokeParallel(calls, agent, ids[1], new ArrayList<>(), turnCancel);
                    return null;
                });
            } catch (Exception e) {
                outcome.completeExceptionally(e);
            }
        });
        try {
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS), "the tool started");
            // The idle or ceiling timeout's stop; kill flips the same flag.
            SubagentRegistry.requestStop(runId);
            return outcome.get(10, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            SubagentRegistry.unregister(runId);
            loop.join(10_000);
        }
    }

    @Test
    void cancellingATaskRunStopsTheToolItIsRunning() throws Exception {
        long[] ids = seedAgentAndConversation();
        long taskRunId = seedTaskRun(ids[0]);
        // The loop and the sink read the rows on threads of their own.
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var agent = (Agent) Agent.findById(ids[0]);
        var run = (models.TaskRun) models.TaskRun.findById(taskRunId);
        var started = new java.util.concurrent.CountDownLatch(1);
        var outcome = new CompletableFuture<String>();
        ToolRegistry.publish(List.of(cancelWatcher(started, outcome)));
        services.TaskRunRegistry.register(taskRunId);
        var loop = Thread.ofVirtual().start(() -> {
            try {
                invokeParallel(List.of(CANCEL_WATCH), agent, ids[1], new ArrayList<>(), null, new agents.TaskRunSink(run));
            } catch (Exception e) {
                outcome.completeExceptionally(e);
            }
        });
        try {
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS), "the tool started");
            // The operator's cancel, the deadline's and shutdown's all go through here.
            assertTrue(services.TaskRunRegistry.requestCancel(taskRunId));
            assertEquals("stopped", outcome.get(10, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            services.TaskRunRegistry.unregister(taskRunId);
            loop.join(10_000);
        }
    }

    @Test
    void killingARunWhoseRowIsAlreadyTerminalStillStopsItsTool() throws Exception {
        long[] ids = seedAgentAndConversation();
        // A yield timeout leaves the row TIMEOUT while the run's thread is still inside a tool.
        long runId = Tx.run(() -> {
            var run = runningRun((Agent) Agent.findById(ids[0]), "terminal-row-child");
            run.status = models.SubagentRun.Status.TIMEOUT;
            run.save();
            return run.id;
        });
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var agent = (Agent) Agent.findById(ids[0]);
        var started = new java.util.concurrent.CountDownLatch(1);
        var outcome = new CompletableFuture<String>();
        ToolRegistry.publish(List.of(cancelWatcher(started, outcome)));
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        var loop = Thread.ofVirtual().start(() -> {
            try {
                SubagentRegistry.callAsRun(runId, () -> {
                    invokeParallel(List.of(CANCEL_WATCH), agent, ids[1], new ArrayList<>(), null);
                    return null;
                });
            } catch (Exception e) {
                outcome.completeExceptionally(e);
            }
        });
        try {
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS), "the tool started");
            assertFalse(SubagentRegistry.kill(runId, "killed by the test").killed(), "the row was already terminal");
            assertEquals("stopped", outcome.get(10, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            SubagentRegistry.unregister(runId);
            loop.join(10_000);
        }
    }

    private static long seedTaskRun(long agentId) {
        return Tx.run(() -> {
            var task = new models.Task();
            task.agent = (Agent) Agent.findById(agentId);
            task.name = "parallel-tool-fire";
            task.type = models.Task.Type.CRON;
            task.cronExpression = "*/30 * * * *";
            task.status = models.Task.Status.RUNNING;
            task.save();
            var run = new models.TaskRun();
            run.task = task;
            run.startedAt = java.time.Instant.now();
            run.status = models.TaskRun.Status.RUNNING;
            run.save();
            return run.id;
        });
    }

    @Test
    void killingASubagentKillsTheSyncChildItWaitsOn() throws Exception {
        long[] ids = seedAgentAndConversation();
        long[] runs = Tx.run(() -> {
            var parent = (Agent) Agent.findById(ids[0]);
            return new long[]{runningRun(parent, "kill-tree-child").id, runningRun(parent, "kill-tree-grandchild").id};
        });
        // kill reads and writes the rows on threads of its own.
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var agent = (Agent) Agent.findById(ids[0]);
        long child = runs[0];
        long grandchild = runs[1];
        var grandchildFuture = new CompletableFuture<AgentRunner.RunResult>();
        var waiting = new java.util.concurrent.CountDownLatch(1);
        ToolRegistry.publish(List.of(new ToolRegistry.Tool() {
            @Override public String name() { return "await_child"; }
            @Override public String description() { return "Waits on the grandchild, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent a) {
                waiting.countDown();
                return tools.SubagentSpawnTool.awaitFuture(grandchildFuture, 3600, 3600, grandchild).terminalStatus().name();
            }
        }));
        SubagentRegistry.register(child, new CompletableFuture<Void>());
        SubagentRegistry.register(grandchild, grandchildFuture);
        var loop = Thread.ofVirtual().start(() -> {
            try {
                SubagentRegistry.callAsRun(child, () -> {
                    invokeParallel(List.of(new ToolCall("ac", "function", new FunctionCall("await_child", "{}"))),
                            agent, ids[1], new ArrayList<>(), null);
                    return null;
                });
            } catch (Exception _) {
                // The assertions below report what matters.
            }
        });
        try {
            assertTrue(waiting.await(5, java.util.concurrent.TimeUnit.SECONDS), "the child is waiting on the grandchild");
            assertTrue(SubagentRegistry.kill(child, "killed by the test").killed());

            AwaitFixture.await().untilAsserted(() -> assertTrue(grandchildFuture.isCancelled(),
                    "killing the child kills the grandchild it waits on"));
            AwaitFixture.await().untilAsserted(() -> {
                JPA.em().clear();
                models.SubagentRun row = models.SubagentRun.findById(grandchild);
                assertEquals(models.SubagentRun.Status.KILLED, row.status);
            });
        } finally {
            SubagentRegistry.unregister(child);
            SubagentRegistry.unregister(grandchild);
            loop.join(10_000);
        }
    }

    private static models.SubagentRun runningRun(Agent parent, String childName) {
        var childAgent = new Agent();
        childAgent.name = childName;
        childAgent.modelProvider = "test";
        childAgent.modelId = "test";
        childAgent.parentAgent = parent;
        childAgent.save();
        var run = new models.SubagentRun();
        run.parentAgent = parent;
        run.childAgent = childAgent;
        run.childConversation = ConversationService.create(childAgent, "web", null);
        run.status = models.SubagentRun.Status.RUNNING;
        run.save();
        return run;
    }

    @Test
    void aCallOnAWorkUnitThreadRunsAsTheSubagentRun() throws Exception {
        // A subagent wait inside the call links its children to the run it finds bound (JCLAW-1564).
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var runId = -ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        var bound = Collections.synchronizedList(new ArrayList<Long>());
        ToolRegistry.publish(List.of(stopWatcher(() -> {
            var run = SubagentRegistry.currentRun();
            bound.add(run == null ? null : run.runId());
        }, new ArrayList<>()), sleepTool("safe_x", true)));
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        try {
            SubagentRegistry.callAsRun(runId, () -> {
                invokeParallel(List.of(WATCH, ALONGSIDE), agent, ids[1], new ArrayList<>(), null);
                return null;
            });
        } finally {
            SubagentRegistry.unregister(runId);
        }

        assertEquals(List.of(runId), bound);
    }

    // ─── JF-713: each call says when it starts and when it ends ──────────────

    /** An unsafe tool of its own group that returns what {@code body} gives, once it is through. */
    private static ToolRegistry.Tool scriptedTool(String toolName, Supplier<String> body) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return toolName; }
            @Override public String description() { return "Runs a script for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) { return body.get(); }
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("the latch was never released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aCallThatEndsWhileAnotherRunsSaysSoAtOnceAndTheRoundStillCommitsInDeclaredOrder() throws Exception {
        var firstStarted = new CountDownLatch(1);
        var secondEnded = new CountDownLatch(1);
        ToolRegistry.publish(List.of(
                scriptedTool("gate_first", () -> {
                    firstStarted.countDown();
                    await(secondEnded);
                    return "first-done";
                }),
                scriptedTool("quick_second", () -> {
                    await(firstStarted);
                    return "second-done";
                })));
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var conversation = (Conversation) ConversationService.findById(ids[1]);
        var secondsEnd = "{\"toolEnd\":{\"id\":\"c2\",\"resultText\":\"second-done\"}}";
        var statuses = Collections.synchronizedList(new ArrayList<String>());
        var frames = Collections.synchronizedList(new ArrayList<AgentRunner.ToolCallEvent>());
        var heardBySecondsEnd = new AtomicReference<List<String>>();
        var framesBySecondsEnd = new AtomicInteger(-1);
        Consumer<String> onStatus = status -> {
            statuses.add(status);
            if (status.equals(secondsEnd)) {
                heardBySecondsEnd.set(List.copyOf(statuses));
                framesBySecondsEnd.set(frames.size());
                secondEnded.countDown();
            }
        };
        var messages = new ArrayList<ChatMessage>();

        ParallelToolExecutor.executeToolsParallel(List.of(
                        new ToolCall("c1", "function", new FunctionCall("gate_first", "{\"why\":\"wait\"}")),
                        new ToolCall("c2", "function", new FunctionCall("quick_second", "{}"))),
                agent, ids[1], messages, onStatus, frames::add, null, new AtomicBoolean(false),
                new ConversationSink(conversation), null);

        var firstsStart = "{\"toolStart\":{\"id\":\"c1\",\"name\":\"gate_first\",\"icon\":\"wrench\","
                + "\"arguments\":\"{\\\"why\\\":\\\"wait\\\"}\"}}";
        var secondsStart = "{\"toolStart\":{\"id\":\"c2\",\"name\":\"quick_second\",\"icon\":\"wrench\","
                + "\"arguments\":\"{}\"}}";
        var heard = heardBySecondsEnd.get();
        assertNotNull(heard, "the second call never said it had ended: " + statuses);
        assertEquals(Set.of("Using tool: gate_first", firstsStart, "Using tool: quick_second", secondsStart),
                Set.copyOf(heard.subList(0, heard.size() - 1)), "both calls had started: " + heard);
        assertEquals(5, heard.size(), "and only the second had ended: " + heard);
        assertEquals(0, framesBySecondsEnd.get(), "no tool_call frame before the round's last call ends");
        assertEquals(List.of(heard.get(0), heard.get(1), heard.get(2), heard.get(3), secondsEnd,
                "{\"toolEnd\":{\"id\":\"c1\",\"resultText\":\"first-done\"}}"), statuses);
        assertEquals(List.of("c1", "c2"), frames.stream().map(AgentRunner.ToolCallEvent::id).toList(),
                "the round's results are still sent in the order the model declared the calls");
        assertEquals(List.of("c1", "c2"), messages.stream().map(ChatMessage::toolCallId).toList());
        assertEquals(List.of("first-done", "second-done"), contents(messages));
    }

    @Test
    void aCallsEndCarriesItsResultTextAndItsStructuredPayload() throws Exception {
        ToolRegistry.publish(List.of(new ToolRegistry.Tool() {
            @Override public String name() { return "rich_x"; }
            @Override public String description() { return "Returns a structured result for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String icon() { return "globe"; }
            @Override public String execute(String argsJson, Agent agent) { return "unused"; }
            @Override public ToolRegistry.ToolResult executeRich(String argsJson, Agent agent) {
                return new ToolRegistry.ToolResult("found 1", "{\"results\":[{\"title\":\"A\"}]}");
            }
        }));
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var conversation = (Conversation) ConversationService.findById(ids[1]);
        var statuses = new ArrayList<String>();

        ParallelToolExecutor.executeToolsParallel(
                List.of(new ToolCall("c1", "function", new FunctionCall("rich_x", "{}"))), agent, ids[1],
                new ArrayList<>(), statuses::add, null, null, new AtomicBoolean(false), new ConversationSink(conversation),
                null);

        assertEquals(List.of("Using tool: rich_x",
                "{\"toolStart\":{\"id\":\"c1\",\"name\":\"rich_x\",\"icon\":\"globe\",\"arguments\":\"{}\"}}",
                "{\"toolEnd\":{\"id\":\"c1\",\"resultText\":\"found 1\",\"resultStructured\":{\"results\":[{\"title\":\"A\"}]}}}"),
                statuses);
    }

    @Test
    void aCallThatThrowsSaysItEndedWithTheErrorResultItsRoundSaves() throws Exception {
        ToolRegistry.publish(List.of(outsideCheckThrows("check_throws", false)));
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var conversation = (Conversation) ConversationService.findById(ids[1]);
        var statuses = new ArrayList<String>();
        var messages = new ArrayList<ChatMessage>();

        ParallelToolExecutor.executeToolsParallel(
                List.of(new ToolCall("c1", "function", new FunctionCall("check_throws", "{}"))), agent, ids[1],
                messages, statuses::add, null, null, new AtomicBoolean(false), new ConversationSink(conversation), null);

        assertEquals(List.of("Error executing tool: bad args"), contents(messages));
        assertEquals(List.of("Using tool: check_throws",
                "{\"toolStart\":{\"id\":\"c1\",\"name\":\"check_throws\",\"icon\":\"wrench\",\"arguments\":\"{}\"}}",
                "{\"toolEnd\":{\"id\":\"c1\",\"resultText\":\"Error executing tool: bad args\"}}"), statuses);
    }

    @Test
    void aCallWithNoIdOnlySaysWhichToolItUses() throws Exception {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var conversation = (Conversation) ConversationService.findById(ids[1]);
        var statuses = new ArrayList<String>();

        ParallelToolExecutor.executeToolsParallel(
                List.of(new ToolCall(null, "function", new FunctionCall("safe_x", "{}"))), agent, ids[1],
                new ArrayList<>(), statuses::add, null, null, new AtomicBoolean(false), new ConversationSink(conversation),
                null);

        assertEquals(List.of("Using tool: safe_x"), statuses, "a page can match no start or end frame to a call with no id");
    }

    @Test
    void callsWithABlankIdOnlySayWhichToolsTheyUse() throws Exception {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var conversation = (Conversation) ConversationService.findById(ids[1]);
        var statuses = Collections.synchronizedList(new ArrayList<String>());
        var messages = new ArrayList<ChatMessage>();

        ParallelToolExecutor.executeToolsParallel(List.of(
                        new ToolCall("", "function", new FunctionCall("safe_x", "{}")),
                        new ToolCall("", "function", new FunctionCall("safe_y", "{}"))),
                agent, ids[1], messages, statuses::add, null, null, new AtomicBoolean(false),
                new ConversationSink(conversation), null);

        assertEquals(List.of("Using tool: safe_x", "Using tool: safe_y"), statuses.stream().sorted().toList(),
                "two calls sharing the id \"\" would merge into one on the page");
        assertEquals(List.of("ok-from-safe_x", "ok-from-safe_y"), contents(messages));
    }

    @Test
    void anEndWhoseStructuredResultIsNotJsonIsLoggedAndTheRoundStillSavesTheResult() throws Exception {
        var notJson = "{\"results\":";
        ToolRegistry.publish(List.of(new ToolRegistry.Tool() {
            @Override public String name() { return "broken_rich"; }
            @Override public String description() { return "Returns a structured result that is not JSON."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) { return "unused"; }
            @Override public ToolRegistry.ToolResult executeRich(String argsJson, Agent agent) {
                return new ToolRegistry.ToolResult("found 1", notJson);
            }
        }));
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var conversation = (Conversation) ConversationService.findById(ids[1]);
        var statuses = new ArrayList<String>();
        var messages = new ArrayList<ChatMessage>();
        var frames = new ArrayList<AgentRunner.ToolCallEvent>();
        var saved = new ArrayList<List<String>>();
        var sink = new ConversationSink(conversation) {
            @Override
            public void appendToolResult(String toolCallId, String result, String structuredJson) {
                saved.add(List.of(toolCallId, result, structuredJson));
                super.appendToolResult(toolCallId, result, structuredJson);
            }
        };

        var events = EventLogger.captureForTest(() -> {
            try {
                ParallelToolExecutor.executeToolsParallel(
                        List.of(new ToolCall("c1", "function", new FunctionCall("broken_rich", "{}"))), agent, ids[1],
                        messages, statuses::add, frames::add, null, new AtomicBoolean(false), sink, null);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertEquals(List.of("Using tool: broken_rich",
                "{\"toolStart\":{\"id\":\"c1\",\"name\":\"broken_rich\",\"icon\":\"wrench\",\"arguments\":\"{}\"}}"),
                statuses, "the end no frame could carry is left out");
        assertEquals(List.of("found 1"), contents(messages));
        assertEquals(List.of(List.of("c1", "found 1", notJson)), saved);
        assertEquals(List.of("found 1"), frames.stream().map(AgentRunner.ToolCallEvent::resultText).toList());
        var warnings = events.stream().filter(e -> e.level().equals("WARN")).toList();
        assertEquals(1, warnings.size(), events.toString());
        assertEquals("tool", warnings.getFirst().category());
        assertEquals(agent.name, warnings.getFirst().agentId());
        assertEquals("Tool call c1: a progress frame was not sent: com.google.gson.JsonSyntaxException: "
                + "java.io.EOFException: End of input at line 1 column 12 path $.results", warnings.getFirst().message());
    }

    @Test
    void aParallelCallWhoseEndCannotBeSentStillHasItsResultSavedInDeclaredOrder() {
        var agentName = "end-not-sent-" + ThreadLocalRandom.current().nextLong(Long.MAX_VALUE);
        long[] ids = seedAgentAndConversation(agentName);
        var agent = (Agent) Agent.findById(ids[0]);
        var conversation = (Conversation) ConversationService.findById(ids[1]);
        var messages = new ArrayList<ChatMessage>();
        var frames = Collections.synchronizedList(new ArrayList<AgentRunner.ToolCallEvent>());
        Consumer<String> onStatus = status -> {
            if (status.startsWith("{\"toolEnd\":{\"id\":\"c2\"")) throw new Error("the page went away");
        };

        var warnings = EventLogger.captureMatchingForTest(
                e -> agentName.equals(e.agentId()) && "WARN".equals(e.level()),
                _ -> ParallelToolExecutor.executeToolsParallel(List.of(
                                new ToolCall("c1", "function", new FunctionCall("safe_x", "{}")),
                                new ToolCall("c2", "function", new FunctionCall("safe_y", "{}"))),
                        agent, ids[1], messages, onStatus, frames::add, null, new AtomicBoolean(false),
                        new ConversationSink(conversation), null));

        assertEquals(List.of("c1", "c2"), messages.stream().map(ChatMessage::toolCallId).toList());
        assertEquals(List.of("ok-from-safe_x", "ok-from-safe_y"), contents(messages));
        assertEquals(List.of("c1", "c2"), frames.stream().map(AgentRunner.ToolCallEvent::id).toList());
        assertEquals(List.of("Tool call c2: a progress frame was not sent: java.lang.Error: the page went away"),
                warnings.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void aCallWhoseEndCannotBeSentStillHasItsResultSaved() {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var conversation = (Conversation) ConversationService.findById(ids[1]);
        var messages = new ArrayList<ChatMessage>();
        Consumer<String> onStatus = status -> {
            if (status.startsWith("{\"toolEnd\"")) throw new IllegalStateException("the stream is closed");
        };

        var events = EventLogger.captureForTest(() -> ParallelToolExecutor.executeToolsParallel(
                List.of(new ToolCall("c1", "function", new FunctionCall("safe_x", "{}"))), agent, ids[1], messages,
                onStatus, null, null, new AtomicBoolean(false), new ConversationSink(conversation), null));

        assertEquals(List.of("ok-from-safe_x"), contents(messages));
        assertEquals(List.of("Tool call c1: a progress frame was not sent: java.lang.IllegalStateException: "
                        + "the stream is closed"),
                events.stream().filter(e -> e.level().equals("WARN")).map(EventLogger.Captured::message).toList());
    }

    @Test
    void aCallWhoseStartCannotBeSentStillRunsAndSaysItEnded() {
        long[] ids = seedAgentAndConversation();
        var agent = (Agent) Agent.findById(ids[0]);
        var conversation = (Conversation) ConversationService.findById(ids[1]);
        var messages = new ArrayList<ChatMessage>();
        var statuses = new ArrayList<String>();
        Consumer<String> onStatus = status -> {
            statuses.add(status);
            if (status.startsWith("{\"toolStart\"")) throw new IllegalStateException("the stream is closed");
        };

        var events = EventLogger.captureForTest(() -> ParallelToolExecutor.executeToolsParallel(
                List.of(new ToolCall("c1", "function", new FunctionCall("safe_x", "{}"))), agent, ids[1], messages,
                onStatus, null, null, new AtomicBoolean(false), new ConversationSink(conversation), null));

        assertEquals(List.of("ok-from-safe_x"), contents(messages));
        assertEquals(List.of("Using tool: safe_x",
                "{\"toolStart\":{\"id\":\"c1\",\"name\":\"safe_x\",\"icon\":\"wrench\",\"arguments\":\"{}\"}}",
                "{\"toolEnd\":{\"id\":\"c1\",\"resultText\":\"ok-from-safe_x\"}}"), statuses);
        assertEquals(List.of("Tool call c1: a progress frame was not sent: java.lang.IllegalStateException: "
                        + "the stream is closed"),
                events.stream().filter(e -> e.level().equals("WARN")).map(EventLogger.Captured::message).toList());
    }
}
