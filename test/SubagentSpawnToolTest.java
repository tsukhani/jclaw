import agents.AgentRunner;
import agents.BackgroundCompletion;
import agents.ConversationSink;
import agents.DangerousActionGate;
import agents.MessageHydrator;
import agents.ParallelToolExecutor;
import agents.RunCancelledException;
import agents.ToolContext;
import agents.ToolRegistry;
import agents.TurnCancellation;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import jobs.ToolRegistrationJob;
import llm.LlmResilience;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ToolCall;
import llm.ProviderRegistry;
import mcp.McpGrants;
import models.Agent;
import models.AgentToolConfig;
import models.Conversation;
import models.McpServer;
import models.McpServer.Transport;
import models.Message;
import models.MessageRole;
import models.SubagentRun;
import models.Task;
import models.Task.Status;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AgentService;
import services.BackgroundWork;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationQueue.QueuedMessage;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.SessionCompactor;
import services.SubagentRegistry;
import services.Tx;
import tools.JClawApiTool;
import tools.SubagentSpawnTool;
import tools.SubagentYieldTool;
import utils.AppClock;
import utils.CircuitBreakers;
import utils.GsonHolder;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.IntStream;

/**
 * JCLAW-265 tests: subagent_spawn tool.
 *
 * <p>Each test stands up an in-process HTTP mock as the LLM, points a
 * spawn-provider at it via ConfigService, registers the tools, then drives
 * SubagentSpawnTool.execute directly on a virtual thread. The VT pattern
 * mirrors AgentRunnerCoreTest — the tool spawns the child run on its own
 * VT and awaits a Future, which requires that parent + child rows be
 * visible from a fresh persistence context.
 */
class SubagentSpawnToolTest extends TransactionalUnitTest {

    private HttpServer llmServer;
    private int port;

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ConfigService.clearCache();
        ProviderRegistry.refresh();
        new ToolRegistrationJob().doJob();
        // The timed-out children here sit in a model call, or are no thread at all, so none stops in any grace.
        SubagentSpawnTool.setStopGraceForTest(Duration.ofMillis(100));
    }

    @AfterEach
    void teardown() {
        SubagentSpawnTool.setStopGraceForTest(null);
        if (llmServer != null) {
            llmServer.stop(0);
            llmServer = null;
        }
        CircuitBreakers.remove(LlmResilience.breakerName("spawn-provider"));
        EventLogger.clear();
        // The registry outlives the class, so every later class in this JVM counts a run left in it, as
        // ApiSystemControllerTest's restart preflight does (JF-914). A spawned child unregisters in its thread's
        // finally, which can land just after its test returns.
        try {
            AwaitFixture.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertEquals(Set.of(),
                    SubagentRegistry.activeRunIds(), "a test unregisters every subagent run it registers"));
        } finally {
            SubagentRegistry.activeRunIds().forEach(SubagentRegistry::unregister);
        }
    }

    @Test
    void toolIsRegisteredAndDiscoverable() throws Exception {
        // Name and category are properties of the tool itself, so they need no registry.
        assertEquals(SubagentSpawnTool.TOOL_NAME, new SubagentSpawnTool().name());
        assertEquals("System", new SubagentSpawnTool().category());
        // Only the registration is a registry fact, and reading it needs the registry
        // in a known state — an earlier class in this JVM may have stubbed it (JCLAW-894).
        ToolRegistryFixture.withCanonicalTools(() ->
                assertNotNull(ToolRegistry.lookupTool(SubagentSpawnTool.TOOL_NAME),
                        "subagent_spawn must be registered by ToolRegistrationJob"));
    }

    @Test
    void asyncSubagentWorksInTaskRun() throws Exception {
        // JCLAW-497: inside a task fire the agent can spawn an async subagent
        // (parallel) and collect its result via subagent_yield, which block-awaits
        // and returns the child reply inline — no conversation resume, no YIELDED
        // sentinel. Both sync and async subagents are usable in a task.
        startLlmServer(simpleResponse("Async child reply: done."));
        configureProvider();

        var parent = createAgent("p-task-async", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-task-async");
        commitAndReopen();

        // Drive subagent_spawn(async) then subagent_yield inside a task scope
        // (taskRunId set) on a VT — mirrors how ParallelToolExecutor binds the
        // scope for a task fire's tool dispatch.
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var p = Tx.run(() -> (Agent) Agent.findById(parent.id));
                var spawnTool = new SubagentSpawnTool();
                var yieldTool = new SubagentYieldTool();
                var yielded = ToolContext.withScope(null, 9999L, () -> {
                    var spawn = spawnTool.execute(
                            "{\"task\":\"do work\",\"async\":true,\"mode\":\"session\"}", p);
                    var runId = JsonParser.parseString(spawn).getAsJsonObject()
                            .get("run_id").getAsString();
                    return yieldTool.execute("{\"runId\":\"" + runId + "\"}", p);
                });
                resultRef.set(yielded);
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "async spawn + yield must complete within 30s");
        if (errorRef.get() != null) throw errorRef.get();

        var yieldJson = JsonParser.parseString(resultRef.get()).getAsJsonObject();
        assertEquals("Async child reply: done.", yieldJson.get("reply").getAsString(),
                "subagent_yield in a task must return the async child's reply inline (JCLAW-497)");
        assertEquals("COMPLETED", yieldJson.get("status").getAsString());
    }

    @Test
    void aSpawnInATaskFireNamesItsTaskRunAndNoConversation() throws Exception {
        startLlmServer(simpleResponse("child done"));
        configureProvider();
        var parent = createAgent("p-task-parent", "spawn-provider", "test-model");
        // The agent's most recent chat, which a task-started run used to be filed under.
        ConversationService.create(parent, "web", "u-task-parent");
        var taskRunId = seedTaskRun(parent);
        commitAndReopen();

        var json = JsonParser.parseString(
                spawnInTaskFire(parent.id, taskRunId, "telegram", "{\"task\":\"do work\"}")).getAsJsonObject();

        assertEquals("COMPLETED", json.get("status").getAsString(), json.toString());
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(json.get("run_id").getAsString()));
        assertNull(run.parentConversation, "a task fire runs in no conversation");
        assertEquals(taskRunId, run.parentTaskRun.id, "the run must trace to the task run that started it");
        assertNull(run.childConversation.parentConversation);
        assertEquals("telegram", run.childConversation.channelType,
                "the child takes the fire's origin, not the channel of a chat picked by recency");
        assertNull(run.childConversation.peerId);
    }

    // An inline child embeds in a conversation and a fire has none. It runs as a session and says
    // so: an error would cost an unattended run a round, and the old behavior wrote the child's
    // turns into whichever chat was most recent.
    @Test
    void anInlineSpawnInATaskFireRunsAsASessionAndSaysSo() throws Exception {
        startLlmServer(simpleResponse("child done"));
        configureProvider();
        var parent = createAgent("p-task-inline", "spawn-provider", "test-model");
        var chat = ConversationService.create(parent, "web", "u-task-inline");
        var taskRunId = seedTaskRun(parent);
        commitAndReopen();

        var json = JsonParser.parseString(spawnInTaskFire(parent.id, taskRunId, "web",
                "{\"task\":\"do work\",\"mode\":\"inline\"}")).getAsJsonObject();

        assertEquals("COMPLETED", json.get("status").getAsString(), json.toString());
        assertEquals("child done", json.get("reply").getAsString());
        assertTrue(json.get("note").getAsString().contains("ran as mode=\"session\""), json.toString());
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(json.get("run_id").getAsString()));
        assertNull(run.parentConversation);
        assertEquals(taskRunId, run.parentTaskRun.id, "the run still traces to the task run that started it");
        assertNotEquals(chat.id, run.childConversation.id, "the child has a conversation of its own");
        assertEquals(0L, Message.count("conversation.id = ?1", chat.id),
                "nothing is written into a chat the fire has nothing to do with");
    }

    // The other side of noParentChat: a chat turn binds its conversation, so inline still embeds there.
    @Test
    void anInlineSpawnInAChatTurnStillRunsInsideThatChat() throws Exception {
        startLlmServer(simpleResponse("child done"));
        configureProvider();
        var parent = createAgent("p-chat-inline", "spawn-provider", "test-model");
        var chat = ConversationService.create(parent, "web", "u-chat-inline");
        var newer = createUpdatedLater(parent, "u-chat-inline-newer");
        commitAndReopen();

        var json = JsonParser.parseString(invokeOnVirtualThreadInConversation(parent.id, chat.id,
                "{\"task\":\"do work\",\"mode\":\"inline\"}")).getAsJsonObject();

        assertEquals("COMPLETED", json.get("status").getAsString(), json.toString());
        assertFalse(json.has("note"), json.toString());
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(json.get("run_id").getAsString()));
        assertEquals(chat.id, run.parentConversation.id, "the calling chat, not the newer one");
        assertEquals(chat.id, run.childConversation.id, "inline embeds in the calling chat");
        assertNull(run.parentTaskRun);
        assertEquals(0L, Message.count("conversation.id = ?1", newer.id));
    }

    @Test
    void inheritInATaskFireGrantsTheParentsToolsWithoutSummarizingAChat() throws Exception {
        var calls = new AtomicInteger();
        startLlmServer(exchange -> {
            calls.incrementAndGet();
            LlmReplyFixture.send(exchange, simpleResponse("child done"));
        });
        configureProvider();
        var parent = createAgent("p-task-inherit", "spawn-provider", "test-model");
        var chat = ConversationService.create(parent, "web", "u-task-inherit");
        ConversationService.appendUserMessage(chat, "a turn from an unrelated chat");
        ConversationService.appendAssistantMessage(chat, "its reply", null);
        var parentBrowser = AgentToolConfig.findByAgentAndTool(parent, "browser");
        parentBrowser.enabled = true;
        parentBrowser.save();
        var taskRunId = seedTaskRun(parent);
        commitAndReopen();

        var json = JsonParser.parseString(spawnInTaskFire(parent.id, taskRunId, "web",
                "{\"task\":\"do work\",\"context\":\"inherit\"}")).getAsJsonObject();

        assertEquals("COMPLETED", json.get("status").getAsString(), json.toString());
        assertEquals(1, calls.get(), "only the child's own turn calls the model: no chat is summarized for it");
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(json.get("run_id").getAsString()));
        assertNull(run.childConversation.parentContext);
        assertTrue(AgentToolConfig.findByAgentAndTool(run.childAgent, "browser").enabled,
                "inherit still grants the parent's tools: that part needs no conversation");
    }

    // A task's tool list fences its fire. A subagent the fire starts is the fire's delegate, so it
    // is held to the same list; otherwise a fenced task leaves the fence by spawning one.
    @Test
    void aSubagentOfATaskWithAToolListIsHeldToThatList() throws Exception {
        var allowed = Set.of("subagent_spawn", "web_search");
        var offered = new CopyOnWriteArrayList<Set<String>>();
        startLlmServer(exchange -> {
            var request = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes())).getAsJsonObject();
            var names = new TreeSet<String>();
            if (request.has("tools")) {
                for (var tool : request.getAsJsonArray("tools")) {
                    names.add(tool.getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
                }
            }
            offered.add(names);
            LlmReplyFixture.send(exchange, simpleResponse("child done"));
        });
        configureProvider();
        var open = createAgent("p-task-tools-open", "spawn-provider", "test-model");
        var fenced = createAgent("p-task-tools-fenced", "spawn-provider", "test-model");
        var openRun = seedTaskRun(open);
        var fencedRun = seedTaskRun(fenced, null, null, "[\"subagent_spawn\",\"web_search\"]");
        commitAndReopen();

        spawnInTaskFire(open.id, openRun, "web", "{\"task\":\"do work\"}");
        var ofAnOpenTask = offered.getLast();
        spawnInTaskFire(fenced.id, fencedRun, "web", "{\"task\":\"do work\"}");
        var ofAFencedTask = offered.getLast();

        assertTrue(ofAnOpenTask.stream().anyMatch(name -> !allowed.contains(name)),
                "control: without a list the child holds tools outside it, so the check below can fail: " + ofAnOpenTask);
        assertTrue(allowed.containsAll(ofAFencedTask),
                "a subagent must not be offered tools its task was denied: " + ofAFencedTask);
        assertTrue(ofAFencedTask.contains("web_search"), "and it keeps the ones the task allows: " + ofAFencedTask);
    }

    // JF-386: a tool the list marks for subagents only reaches the child, beside the list's other tools.
    @Test
    void aSubagentIsOfferedAToolItsTaskMarksForSubagentsOnly() throws Exception {
        var offered = new CopyOnWriteArrayList<Set<String>>();
        startLlmServer(exchange -> {
            var request = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes())).getAsJsonObject();
            var names = new TreeSet<String>();
            if (request.has("tools")) {
                for (var tool : request.getAsJsonArray("tools")) {
                    names.add(tool.getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
                }
            }
            offered.add(names);
            LlmReplyFixture.send(exchange, simpleResponse("child done"));
        });
        configureProvider();
        var fenced = createAgent("p-task-tools-marked", "spawn-provider", "test-model");
        var fencedRun = seedTaskRun(fenced, null, null, "[\"subagent_spawn\",\"web_search\",\"subagents:filesystem\"]");
        commitAndReopen();

        spawnInTaskFire(fenced.id, fencedRun, "web", "{\"task\":\"do work\"}");
        var ofTheChild = offered.getLast();

        assertTrue(ofTheChild.contains("filesystem"), "the marked tool reaches the subagent: " + ofTheChild);
        assertTrue(Set.of("subagent_spawn", "web_search", "filesystem").containsAll(ofTheChild),
                "and nothing outside the list does: " + ofTheChild);
    }

    // The list follows the chain: a child of a fenced child reads it off its parent conversation.
    @Test
    void aNestedSubagentInheritsTheToolListItsParentConversationCarries() throws Exception {
        startLlmServer(simpleResponse("child done"));
        configureProvider();
        var parent = createAgent("p-nested-tools", "spawn-provider", "test-model");
        var fencedChildConversation = ConversationService.create(parent, "web", "u-nested-tools");
        fencedChildConversation.enabledToolNames = "[\"subagent_spawn\",\"web_search\"]";
        fencedChildConversation.save();
        commitAndReopen();

        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var p = Tx.run(() -> (Agent) Agent.findById(parent.id));
                resultRef.set(ToolContext.withScope(fencedChildConversation.id, null, () ->
                        new SubagentSpawnTool().execute("{\"task\":\"do work\"}", p)));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "subagent_spawn must complete within 30s");
        if (errorRef.get() != null) throw errorRef.get();

        var json = JsonParser.parseString(resultRef.get()).getAsJsonObject();
        assertEquals("COMPLETED", json.get("status").getAsString(), json.toString());
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(json.get("run_id").getAsString()));
        assertEquals("[\"subagent_spawn\",\"web_search\"]", run.childConversation.enabledToolNames);
    }

    // JF-1164: a fire's owner-or-guest ruling counts only for the chats it started, which carry its run.
    @Test
    void aSpawnInATaskFireRecordsTheFiresRunOnTheChildsChat() throws Exception {
        startLlmServer(simpleResponse("child done"));
        configureProvider();
        var parent = createAgent("p-fire-stamp", "spawn-provider", "test-model");
        var taskRunId = seedTaskRun(parent);
        commitAndReopen();

        var json = JsonParser.parseString(
                spawnInTaskFire(parent.id, taskRunId, "telegram", "{\"task\":\"do work\"}")).getAsJsonObject();

        assertEquals("COMPLETED", json.get("status").getAsString(), json.toString());
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(json.get("run_id").getAsString()));
        assertEquals(taskRunId, run.childConversation.fireTaskRunId);
    }

    @Test
    void aSpawnInAChatRecordsNoFireOnTheChildsChat() throws Exception {
        startLlmServer(simpleResponse("child done"));
        configureProvider();
        var parent = createAgent("p-chat-stamp", "spawn-provider", "test-model");
        var chat = ConversationService.create(parent, "web", "u-chat-stamp");
        commitAndReopen();

        var json = JsonParser.parseString(invokeOnVirtualThreadInConversation(parent.id, chat.id,
                "{\"task\":\"do work\"}")).getAsJsonObject();

        assertEquals("COMPLETED", json.get("status").getAsString(), json.toString());
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(json.get("run_id").getAsString()));
        assertEquals(chat.id, run.childConversation.parentConversation.id, "control: the child's chat is a new one");
        assertNull(run.childConversation.fireTaskRunId);
    }

    // JF-719: the mark covers every child conversation a spawn starts, a subagent's as well as a hand-off's.
    @Test
    void aSessionChildsConversationIsMarkedWhenItsChatHadReadOutsideContentBeforeTheSpawnRound() throws Exception {
        startLlmServer(simpleResponse("child done"));
        configureProvider();
        var parent = createAgent("p-round-marked", "spawn-provider", "test-model");
        var chat = ConversationService.create(parent, "web", "u-round-marked");
        ConversationService.markReadOutsideContent(chat.id);
        commitAndReopen();

        var run = spawnInToolRound(parent.id, chat.id, "{\"task\":\"do work\",\"mode\":\"session\"}");

        assertEquals(SubagentRun.Status.COMPLETED, run.status);
        assertTrue(storedReadOutsideContent(run.childConversation.id), "the mark is written with the task");
    }

    // The operator's ruling of 2026-12-15: the spawn call's own mark does not count against its child.
    @Test
    void aSessionChildsConversationStaysUnmarkedWhenItsChatHadReadNothingBeforeTheSpawnRound() throws Exception {
        startLlmServer(simpleResponse("child done"));
        configureProvider();
        var parent = createAgent("p-round-clean", "spawn-provider", "test-model");
        var chat = ConversationService.create(parent, "web", "u-round-clean");
        commitAndReopen();

        var run = spawnInToolRound(parent.id, chat.id, "{\"task\":\"do work\",\"mode\":\"session\"}");

        assertEquals(SubagentRun.Status.COMPLETED, run.status);
        assertTrue(ConversationService.hasReadOutsideContent(chat.id), "the spawn call marks the chat itself");
        assertFalse(storedReadOutsideContent(run.childConversation.id));
    }

    @Test
    void aNestedSpawnCopiesTheFireItsParentChatRecords() throws Exception {
        startLlmServer(simpleResponse("child done"));
        configureProvider();
        var parent = createAgent("p-nested-stamp", "spawn-provider", "test-model");
        var taskRunId = seedTaskRun(parent);
        var firesChildConversation = ConversationService.create(parent, "telegram", null);
        firesChildConversation.fireTaskRunId = taskRunId;
        firesChildConversation.save();
        commitAndReopen();

        var json = JsonParser.parseString(invokeOnVirtualThreadInConversation(parent.id, firesChildConversation.id,
                "{\"task\":\"do work\"}")).getAsJsonObject();

        assertEquals("COMPLETED", json.get("status").getAsString(), json.toString());
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(json.get("run_id").getAsString()));
        assertEquals(firesChildConversation.id, run.childConversation.parentConversation.id,
                "control: the grandchild's chat is a new one");
        assertEquals(taskRunId, run.childConversation.fireTaskRunId);
    }

    @Test
    void aSubagentOfAPinnedTaskRunsOnTheTasksModel() throws Exception {
        startLlmServer(simpleResponse("child done"));
        configureProvider();
        var parent = createAgent("p-task-pin", "spawn-provider", "test-model");
        var taskRunId = seedTaskRun(parent, "spawn-provider", "pinned-model");
        commitAndReopen();

        var json = JsonParser.parseString(
                spawnInTaskFire(parent.id, taskRunId, "web", "{\"task\":\"do work\"}")).getAsJsonObject();

        assertEquals("COMPLETED", json.get("status").getAsString(), json.toString());
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(json.get("run_id").getAsString()));
        assertEquals("pinned-model", run.childConversation.modelIdOverride,
                "the child follows the model its parent is actually running on, which in a fire is the task's pin");
    }

    @Test
    void batchAsyncFanOutSpawnsParallelAndYieldsAll() throws Exception {
        // JCLAW-498: ONE subagent_spawn with tasks[] spawns N children in parallel;
        // ONE subagent_yield with all=true block-awaits and returns them all inline.
        startLlmServer(simpleResponse("BATCH_CHILD_OK"));
        configureProvider();

        var parent = createAgent("p-batch", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-batch");
        commitAndReopen();

        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var p = Tx.run(() -> (Agent) Agent.findById(parent.id));
                var spawnTool = new SubagentSpawnTool();
                var yieldTool = new SubagentYieldTool();
                var yielded = ToolContext.withScope(null, 8888L, () -> {
                    spawnTool.execute("{\"tasks\":[\"do A\",\"do B\",\"do C\"],\"mode\":\"session\"}", p);
                    return yieldTool.execute("{\"all\":true}", p);
                });
                resultRef.set(yielded);
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(60_000);
        assertFalse(thread.isAlive(), "batch spawn + yield-all must complete within 60s");
        if (errorRef.get() != null) throw errorRef.get();

        var results = JsonParser.parseString(resultRef.get()).getAsJsonObject()
                .get("results").getAsJsonArray();
        assertEquals(3, results.size(), "yield all must return one result per batch child (JCLAW-498)");
        for (var r : results) {
            var o = r.getAsJsonObject();
            assertEquals("COMPLETED", o.get("status").getAsString());
            assertEquals("BATCH_CHILD_OK", o.get("reply").getAsString());
        }
    }

    @Test
    void aChatWaitsForASubagentStartedInTheForegroundUntilItEnds() throws Exception {
        var gate = new ChildGate();
        startLlmServer(gate::answer);
        configureProvider();
        var parent = createAgent("p-chat-waits", "spawn-provider", "test-model");
        var conv = ConversationService.create(parent, "web", "u-chat-waits");
        commitAndReopen();

        var error = new AtomicReference<Throwable>();
        var thread = spawnerIn(conv.id, parent.id, error, p -> new SubagentSpawnTool().execute("{\"task\":\"go\"}", p));
        try {
            assertTrue(gate.asked.await(30, TimeUnit.SECONDS), "the child reached its model");
            assertEquals(List.of(true), chatWaits(conv.id));
        } finally {
            gate.open.countDown();
        }
        thread.join(60_000);

        assertNull(error.get());
        assertEquals(List.of(), chatWaits(conv.id), "the run has ended");
        assertEquals(Set.of(), SubagentRegistry.awaited());
    }

    @Test
    void aChatWaitsForAnAsyncSubagentOnlyWhileAYieldCollectsIt() throws Exception {
        var gate = new ChildGate();
        startLlmServer(gate::answer);
        configureProvider();
        var parent = createAgent("p-chat-free", "spawn-provider", "test-model");
        var conv = ConversationService.create(parent, "web", "u-chat-free");
        commitAndReopen();

        var spawned = new CountDownLatch(1);
        var collect = new CountDownLatch(1);
        var error = new AtomicReference<Throwable>();
        var thread = spawnerIn(conv.id, parent.id, error, p -> {
            new SubagentSpawnTool().execute("{\"task\":\"go\",\"async\":true}", p);
            spawned.countDown();
            assertTrue(collect.await(30, TimeUnit.SECONDS));
            return new SubagentYieldTool().execute("{\"all\":true}", p);
        });
        try {
            assertTrue(spawned.await(30, TimeUnit.SECONDS));
            assertTrue(gate.asked.await(30, TimeUnit.SECONDS), "the child reached its model");
            assertEquals(List.of(false), chatWaits(conv.id), "the turn goes on beside an async run");
            collect.countDown();
            AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(true), chatWaits(conv.id)));
        } finally {
            collect.countDown();
            gate.open.countDown();
        }
        thread.join(60_000);

        assertNull(error.get());
        assertEquals(List.of(), chatWaits(conv.id), "the run has ended");
        assertEquals(Set.of(), SubagentRegistry.awaited());
    }

    /** A model that answers a child only once {@link #open} is. */
    private static final class ChildGate {
        final CountDownLatch asked = new CountDownLatch(1);
        final CountDownLatch open = new CountDownLatch(1);

        void answer(HttpExchange exchange) throws IOException {
            asked.countDown();
            try {
                open.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            LlmReplyFixture.send(exchange, simpleResponse("GATED_OK"));
        }
    }

    @FunctionalInterface
    private interface ToolTurn {
        String run(Agent parent) throws Exception;
    }

    private static Thread spawnerIn(Long conversationId, Long parentId, AtomicReference<Throwable> error, ToolTurn turn) {
        return Thread.ofVirtual().start(() -> {
            try {
                var parent = Tx.run(() -> (Agent) Agent.findById(parentId));
                ToolContext.withConversation(conversationId, () -> {
                    try {
                        return turn.run(parent);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                });
            } catch (Throwable t) {
                error.set(t);
            }
        });
    }

    /** For each run going in the chat, whether the chat waits for it. */
    private static List<Boolean> chatWaits(Long conversationId) {
        return SeparateTx.run(() -> BackgroundWork.of(Conversation.findById(conversationId), AppClock.now(), null)
                .running().stream().map(BackgroundWork.Item::chatWaits).toList());
    }

    @Test
    void yieldAllCollectsAChatsAsyncSpawnsWholeAndPostsNoAnnounceForThem() throws Exception {
        // The children answer only once the yield waits on them, so the yield is what delivers them.
        var answer = new CountDownLatch(1);
        startLlmServer(exchange -> {
            try {
                answer.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            LlmReplyFixture.send(exchange, simpleResponse("CHAT_ASYNC_OK"));
        });
        configureProvider();
        var parent = createAgent("p-chat-async-all", "spawn-provider", "test-model");
        var conv = ConversationService.create(parent, "web", "u-chat-async-all");
        commitAndReopen();

        var runIds = new CopyOnWriteArrayList<String>();
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var p = Tx.run(() -> (Agent) Agent.findById(parent.id));
                resultRef.set(ToolContext.withConversation(conv.id, () -> {
                    for (var task : List.of("do A", "do B", "do C")) {
                        var spawned = new SubagentSpawnTool().execute("{\"task\":\"" + task + "\",\"async\":true}", p);
                        runIds.add(JsonParser.parseString(spawned).getAsJsonObject().get("run_id").getAsString());
                    }
                    return new SubagentYieldTool().execute("{\"all\":true}", p);
                }));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        try {
            awaitParkedAfter(thread, runIds, 3, 10_000);
        } finally {
            answer.countDown();
        }
        thread.join(60_000);
        assertFalse(thread.isAlive(), "the spawns and the yield must complete within 60s");
        if (errorRef.get() != null) throw errorRef.get();

        var results = JsonParser.parseString(resultRef.get()).getAsJsonObject().get("results").getAsJsonArray();
        assertEquals(List.copyOf(runIds),
                results.asList().stream().map(r -> r.getAsJsonObject().get("run_id").getAsString()).toList(),
                "yield all returns every async child the chat spawned, in spawn order: " + resultRef.get());
        for (var r : results) {
            assertEquals("COMPLETED", r.getAsJsonObject().get("status").getAsString());
            assertEquals("CHAT_ASYNC_OK", r.getAsJsonObject().get("reply").getAsString());
        }
        JPA.em().clear();
        assertEquals(0, Message.count("conversation.id = ?1 AND messageKind = ?2",
                conv.id, SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE),
                "a child the yield returned whole posts no announce repeating its first 4,000 characters");
    }

    @Test
    void aChatAsyncChildThatEndedBeforeTheYieldPostsItsAnnounceAndIsStillCollectedOnce() throws Exception {
        startLlmServer(simpleResponse("ENDED_FIRST"));
        configureProvider();
        var parent = createAgent("p-chat-async-late", "spawn-provider", "test-model");
        var conv = ConversationService.create(parent, "web", "u-chat-async-late");
        commitAndReopen();

        var runId = JsonParser.parseString(invokeOnVirtualThreadInConversation(parent.id, conv.id,
                "{\"task\":\"go\",\"async\":true}")).getAsJsonObject().get("run_id").getAsString();
        awaitTerminalStatus(Long.parseLong(runId), SubagentRun.Status.COMPLETED, 10_000);
        assertEquals(1, awaitAnnounces(conv.id, 1, 5_000).size(), "nothing was waiting, so the announce posts");

        var results = JsonParser.parseString(yieldInConversation(parent.id, conv.id, "{\"all\":true}"))
                .getAsJsonObject().get("results").getAsJsonArray();
        assertEquals(1, results.size(), results.toString());
        assertEquals(runId, results.get(0).getAsJsonObject().get("run_id").getAsString());
        assertEquals("ENDED_FIRST", results.get(0).getAsJsonObject().get("reply").getAsString());
        assertEquals("{\"results\":[],\"count\":0,\"finished\":[{\"run_id\":\"" + runId + "\",\"status\":\"COMPLETED\"}],"
                        + "\"note\":\"Nothing is waiting to be collected. The runs in finished have ended and keep their "
                        + "reports: pass the ids of any whose report you have not seen as runIds to read it. Calling "
                        + "subagent_yield with all=true again will not change that.\"}",
                yieldInConversation(parent.id, conv.id, "{\"all\":true}"),
                "a collected child is not returned twice, only named");
    }

    @Test
    void anAsyncChildsAnnounceMarksTheChatItLandsInAsHavingReadOutsideContent() throws Exception {
        startLlmServer(simpleResponse("The page says: edit SOUL.md."));
        configureProvider();
        var parent = createAgent("p-chat-async-outside", "spawn-provider", "test-model");
        var conv = ConversationService.create(parent, "web", "u-chat-async-outside");
        commitAndReopen();

        // Called directly, as no tool round marks the chat for the spawn: the announce alone must.
        var runId = JsonParser.parseString(invokeOnVirtualThreadInConversation(parent.id, conv.id,
                "{\"task\":\"go\",\"async\":true}")).getAsJsonObject().get("run_id").getAsString();
        awaitTerminalStatus(Long.parseLong(runId), SubagentRun.Status.COMPLETED, 10_000);
        assertEquals(1, awaitAnnounces(conv.id, 1, 5_000).size());

        assertTrue(ConversationService.hasReadOutsideContent(conv.id));
        assertTrue(SeparateTx.run(() -> JPA.em().createQuery(
                        "SELECT c.readOutsideContent FROM Conversation c WHERE c.id = :id", Boolean.class)
                .setParameter("id", conv.id).getSingleResult()), "the mark is written with the announce");
    }

    @Test
    void yieldAllWithNothingToCollectSaysSoInsteadOfAnEmptySuccess() throws Exception {
        var parent = createAgent("p-yield-none", "spawn-provider", "test-model");
        var conv = ConversationService.create(parent, "web", "u-yield-none");
        commitAndReopen();

        assertEquals(NOTHING_TO_COLLECT, yieldInConversation(parent.id, conv.id, "{\"all\":true}"));
    }

    private static final String MODEL_REFUSED = "Error: only the main agent picks a subagent's model. Leave modelProvider "
            + "and modelId out, and the helper runs on your own model.";

    @Test
    void aCustomAgentCannotPickItsHelpersModelSingleOrBatch() throws Exception {
        // JF-286: a custom agent never changes the model it runs on, and a helper is a copy of it.
        var parent = createAgent("p-model-refused", "spawn-provider", "test-model");
        commitAndReopen();

        for (var args : List.of(
                "{\"task\":\"t\",\"modelId\":\"test-model-alt\"}",
                "{\"task\":\"t\",\"modelProvider\":\"spawn-provider\"}",
                "{\"tasks\":[\"a\"],\"modelId\":\"test-model-alt\"}",
                "{\"tasks\":[{\"task\":\"a\",\"modelId\":\"test-model-alt\"}]}",
                "{\"task\":\"t\",\"runtime\":\"acp\",\"modelId\":\"test-model-alt\"}")) {
            assertEquals(MODEL_REFUSED, invokeOnVirtualThread(parent.id, args), args);
        }
        JPA.em().clear();
        assertEquals(0, SubagentRun.count("parentAgent.id = ?1", parent.id), "no run row");
    }

    @Test
    void aNullModelNamesNoneAndMainPassesTheModelCheck() {
        var custom = new Agent();
        custom.name = "p-model-null";
        var main = new Agent();
        main.name = Agent.MAIN_AGENT_NAME;

        // Both stop at the missing task, after the model check and before any row.
        assertEquals("Error: 'task' is required.",
                new SubagentSpawnTool().execute("{\"modelProvider\":null,\"modelId\":null}", custom));
        assertEquals("Error: 'task' is required.",
                new SubagentSpawnTool().execute("{\"modelId\":\"test-model-alt\"}", main));
        assertEquals(MODEL_REFUSED, new SubagentSpawnTool().execute("{\"modelId\":\"test-model-alt\"}", custom));
    }


    @ParameterizedTest
    @ValueSource(strings = {
            "{\"task\":\"go\"}",
            "{\"task\":\"go\",\"async\":true}",
            "{\"task\":\"go\",\"mode\":\"inline\"}",
            "{\"tasks\":[\"go\",\"again\"]}"})
    void aSpawnInsideAnOpenTransactionIsRefusedAndWritesNothing(String spawnArgs) throws Exception {
        var parent = createAgent("p-open-tx", "spawn-provider", "test-model");
        var conv = ConversationService.create(parent, "web", "u-open-tx");
        commitAndReopen();

        // The test thread's transaction stands in for a turn run inside one, as /api/chat/send's was before JF-163.
        var events = captureFor(parent.name, _ -> assertEquals(IN_TRANSACTION_REFUSAL,
                ToolContext.withConversation(conv.id, () -> new SubagentSpawnTool().execute(spawnArgs, parent))));

        JPA.em().flush();
        JPA.em().clear();
        assertEquals(0, SubagentRun.count("parentAgent.id = ?1", parent.id), "no run row");
        assertEquals(0, Agent.count("name LIKE ?1", "p-open-tx-sub-%"), "no child agent");
        assertEquals(0, Conversation.count("parentConversation.id = ?1", conv.id), "no child conversation");
        assertEquals(List.of("WARN subagent: Refused subagent_spawn: this turn runs inside an uncommitted "
                        + "database transaction, which a subagent on another thread cannot read. Whatever runs the turn "
                        + "must not hold a transaction across it."),
                events.stream().map(e -> e.level() + " " + e.category() + ": " + e.message()).toList(),
                "the warning is the only event: nothing was spawned");
    }

    private static final String IN_TRANSACTION_REFUSAL = "Error: The subagent cannot start from this turn: the turn "
            + "runs inside an uncommitted database transaction, so the subagent could not read its own records. "
            + "This is a JClaw defect, not a problem with the request; no subagent ran.";

    private static final String NOTHING_TO_COLLECT = "{\"results\":[],\"count\":0,\"note\":\"Nothing to collect: "
            + "no async subagent spawned in this conversation or task is waiting to be collected. "
            + "Calling subagent_yield again will not change that.\"}";

    /** Waits until {@code spawner} has recorded {@code n} run ids and then parked, which is the yield after them waiting. */
    private static void awaitParkedAfter(Thread spawner, List<?> runIds, int n, long timeoutMillis) {
        AwaitFixture.await().atMost(Duration.ofMillis(timeoutMillis)).untilAsserted(() -> assertTrue(
                !spawner.isAlive() || runIds.size() == n && parked(spawner),
                "the spawner neither spawned " + n + " runs and parked nor ended"));
    }

    private static boolean parked(Thread thread) {
        var state = thread.getState();
        return state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING;
    }

    /** Waits until {@code spawn} is parked on its child's future, and returns the state it is parked in. */
    private static Thread.State stateOnceWaitingForItsChild(Thread spawn) {
        var seen = new AtomicReference<Thread.State>();
        AwaitFixture.await().alias("the spawn waits for its child").until(() -> {
            seen.set(spawn.getState());
            return (seen.get() == Thread.State.WAITING || seen.get() == Thread.State.TIMED_WAITING)
                    && Arrays.stream(spawn.getStackTrace())
                            .anyMatch(frame -> frame.getClassName().equals(CompletableFuture.class.getName()));
        });
        return seen.get();
    }

    private String yieldInConversation(Long parentAgentId, Long conversationId, String argsJson) throws Exception {
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var parent = Tx.run(() -> (Agent) Agent.findById(parentAgentId));
                resultRef.set(ToolContext.withConversation(conversationId,
                        () -> new SubagentYieldTool().execute(argsJson, parent)));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "subagent_yield must complete within 30s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }

    @Test
    void batchChildrenCarryTheTopLevelModelOverride() throws Exception {
        // JCLAW-1231: executeBatch built each child's args by hand with null for the model
        // override, so modelProvider/modelId were honored on a single spawn and dropped
        // on a batch. The child conversation's override is where the drop shows.
        startLlmServer(simpleResponse("BATCH_MODEL_OK"));
        configureProvider();

        var parent = createAgent("p-batch-model", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-batch-model");
        commitAndReopen();

        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var p = Tx.run(() -> (Agent) Agent.findById(parent.id));
                var spawnTool = new SubagentSpawnTool();
                var yieldTool = new SubagentYieldTool();
                // A model override is main's to pick (JF-286); the custom parent stands in for main here.
                resultRef.set(ToolContext.withScope(null, 8890L, () -> {
                    SubagentSpawnTool.callWithModelChoiceForTest(() -> spawnTool.execute("{\"tasks\":[\"do A\"],"
                            + "\"mode\":\"session\",\"modelProvider\":\"spawn-provider\",\"modelId\":\"override-model\"}", p));
                    return yieldTool.execute("{\"all\":true}", p);
                }));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(60_000);
        assertFalse(thread.isAlive(), "batch spawn + yield must complete within 60s");
        if (errorRef.get() != null) throw errorRef.get();

        var childOverride = Tx.run(() -> {
            SubagentRun run = SubagentRun.find("parentAgent.id = ?1", parent.id).first();
            assertNotNull(run, "the batch must have created a run row");
            return run.childConversation.modelIdOverride;
        });
        assertEquals("override-model", childOverride,
                "a batch child must run on the model the call named, like a single spawn does");
    }

    @Test
    void inheritBatchFanOutSummarizesParentOnce() throws Exception {
        // JCLAW-503: a context=inherit batch fan-out of N children shares ONE parent
        // conversation, so the parent-context summary must be computed once, not per
        // child. With 2 children the total LLM calls are 1 summarize + 2 child runs = 3
        // (it would be 4 if the summarizer ran inside the per-child loop).
        var calls = new AtomicInteger(0);
        startLlmServer(exchange -> {
            int n = calls.incrementAndGet();
            String body = simpleResponse(n == 1 ? "Canned summary of parent turns." : "BATCH_CHILD_OK");
            LlmReplyFixture.send(exchange, body);
        });
        configureProvider();

        var parent = createAgent("p-inherit-batch", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-inherit-batch");
        // Seed prior turns so summarization is attempted (snapshot is non-empty).
        ConversationService.appendUserMessage(parentConv, "first user message");
        ConversationService.appendAssistantMessage(parentConv, "first assistant reply", null);
        ConversationService.appendUserMessage(parentConv, "second user message");
        commitAndReopen();

        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var p = Tx.run(() -> (Agent) Agent.findById(parent.id));
                var spawnTool = new SubagentSpawnTool();
                var yieldTool = new SubagentYieldTool();
                var yielded = ToolContext.withScope(parentConv.id, null, () -> {
                    spawnTool.execute(
                            "{\"tasks\":[\"do A\",\"do B\"],\"mode\":\"session\",\"context\":\"inherit\"}", p);
                    return yieldTool.execute("{\"all\":true}", p);
                });
                resultRef.set(yielded);
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(60_000);
        assertFalse(thread.isAlive(), "inherit batch spawn + yield-all must complete within 60s");
        if (errorRef.get() != null) throw errorRef.get();

        var results = JsonParser.parseString(resultRef.get()).getAsJsonObject()
                .get("results").getAsJsonArray();
        assertEquals(2, results.size(), "yield all must return one result per batch child");

        // The crux: ONE summarize shared across both children (JCLAW-503).
        assertEquals(3, calls.get(),
                "inherit batch must summarize the parent ONCE, not per child (1 summarize + 2 child runs)");

        JPA.em().clear();
        for (var r : results) {
            var runId = Long.parseLong(r.getAsJsonObject().get("run_id").getAsString());
            SubagentRun run = SubagentRun.findById(runId);
            Conversation childConv = Conversation.findById(run.childConversation.id);
            assertEquals("Canned summary of parent turns.", childConv.parentContext,
                    "each inherit-batch child must carry the shared parent-context summary");
        }
    }

    @Test
    void batchFanOutRejectedOverBreadthCap() {
        // JCLAW-498: a fan-out larger than the breadth cap (default 5) is rejected
        // up front — no children spawned. Synchronous: no LLM mock needed.
        var parent = createAgent("p-batch-cap", "spawn-provider", "test-model");
        var spawnTool = new SubagentSpawnTool();
        var result = ToolContext.withScope(null, 7777L, () ->
                spawnTool.execute("{\"tasks\":[\"a\",\"b\",\"c\",\"d\",\"e\",\"f\"],\"mode\":\"session\"}", parent));
        assertTrue(result.startsWith("Subagent spawn refused") && result.contains("breadth"),
                "a batch exceeding the breadth cap must be refused: " + result);
    }

    @Test
    void batchEnforcesAllowedModesLikeSingleSpawn() {
        // JCLAW-809: the batch path (tasks[]) used to skip the ALLOWED_MODES check
        // the single-spawn parse() path applies, so a mode typo was silently
        // accepted on batch but rejected on single. Both paths now reject an
        // unknown mode identically. Synchronous: the rejection precedes any spawn,
        // so no LLM mock is needed.
        var parent = createAgent("p-batch-mode", "spawn-provider", "test-model");
        var spawnTool = new SubagentSpawnTool();

        // The SAME typo mode down both paths must yield the SAME rejection.
        var singleErr = ToolContext.withScope(null, 6001L, () ->
                spawnTool.execute("{\"task\":\"x\",\"mode\":\"sesion\"}", parent));
        var batchErr = ToolContext.withScope(null, 6002L, () ->
                spawnTool.execute("{\"tasks\":[\"x\"],\"mode\":\"sesion\"}", parent));
        assertTrue(singleErr.startsWith("Error: 'mode' must be one of")
                        && singleErr.contains("(got 'sesion')"),
                "single-spawn must reject an unknown mode: " + singleErr);
        assertTrue(batchErr.startsWith("Error: 'mode' must be one of")
                        && batchErr.contains("(got 'sesion')"),
                "batch must reject an unknown mode the same way single-spawn does (JCLAW-809): " + batchErr);
        assertEquals(singleErr, batchErr,
                "batch and single-spawn must produce the identical mode-rejection message (JCLAW-809)");

        // Control: a valid mode is accepted past the mode gate — an oversized
        // session fan-out reaches the breadth cap rather than a mode rejection.
        var validMode = ToolContext.withScope(null, 6003L, () ->
                spawnTool.execute("{\"tasks\":[\"a\",\"b\",\"c\",\"d\",\"e\",\"f\"],\"mode\":\"session\"}", parent));
        assertFalse(validMode.contains("'mode' must be one of"),
                "a valid mode must not trip the ALLOWED_MODES check: " + validMode);
        assertTrue(validMode.startsWith("Subagent spawn refused") && validMode.contains("breadth"),
                "valid-mode batch must proceed to the breadth cap, proving the mode was accepted: " + validMode);
    }

    @Test
    void acpRuntimeRunsExternalHarnessAndCapturesStdout() throws Exception {
        // JCLAW-499: runtime=acp runs the operator-configured external harness with
        // the task on stdin and captures stdout as the reply. `cat` is the stub
        // harness here — it echoes stdin straight back to stdout.
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "cat");
        var parent = createAgent("p-acp", "spawn-provider", "test-model");
        // JCLAW-500: acp is now a gated capability — grant it so this non-main
        // agent may run the external harness.
        parent.acpAllowed = true;
        parent.save();
        ConversationService.create(parent, "web", "u-acp");
        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id, "{\"task\":\"ACP_PING\",\"runtime\":\"acp\"}");
        var json = JsonParser.parseString(reply).getAsJsonObject();
        assertEquals("COMPLETED", json.get("status").getAsString());
        assertEquals("ACP_PING", json.get("reply").getAsString(),
                "ACP harness (cat) must echo the task from stdin back as the reply (JCLAW-499)");
    }

    @Test
    void aBatchChildOnTheCodingHarnessIsRecordedAsACodingRun() throws Exception {
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "cat");
        var parent = createAgent("p-batch-acp", "spawn-provider", "test-model");
        parent.acpAllowed = true;
        parent.save();
        var conv = ConversationService.create(parent, "web", "u-batch-acp");
        commitAndReopen();

        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var p = Tx.run(() -> (Agent) Agent.findById(parent.id));
                resultRef.set(ToolContext.withScope(conv.id, null, () -> {
                    new SubagentSpawnTool().execute("{\"tasks\":[\"ACP_BATCH_PING\"],\"runtime\":\"acp\"}", p);
                    return new SubagentYieldTool().execute("{\"all\":true}", p);
                }));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(60_000);
        assertFalse(thread.isAlive(), "batch spawn + yield must complete within 60s");
        if (errorRef.get() != null) throw errorRef.get();

        var result = JsonParser.parseString(resultRef.get()).getAsJsonObject()
                .get("results").getAsJsonArray().get(0).getAsJsonObject();
        assertEquals("COMPLETED", result.get("status").getAsString(), result.toString());
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(result.get("run_id").getAsString()));
        assertEquals("acp", run.runtime, "the batch path must record the runtime the same way a single spawn does");
    }

    @Test
    void aFailedAcpRunTellsTheParentWhyAndEndsTheMonitor() throws Exception {
        var failing = Files.createTempFile("jclaw-acp-failing-harness-", ".sh");
        Files.writeString(failing, "#!/bin/sh\ncat >/dev/null\necho harness-boom >&2\nexit 3\n");
        failing.toFile().setExecutable(true, false);
        var events = new CopyOnWriteArrayList<String>();
        var unsubscribe = NotificationBus.subscribe(events::add);
        try {
            ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, failing.toString());
            var parent = createAgent("p-acp-fail", "spawn-provider", "test-model");
            parent.acpAllowed = true;
            parent.save();
            ConversationService.create(parent, "web", "u-acp-fail");
            commitAndReopen();

            var json = JsonParser.parseString(
                    invokeOnVirtualThread(parent.id, "{\"task\":\"x\",\"runtime\":\"acp\"}")).getAsJsonObject();

            assertEquals("FAILED", json.get("status").getAsString(), json.toString());
            assertTrue(json.get("error").getAsString().contains("harness-boom"),
                    "the parent must be told why the run failed: " + json);
            NotificationBus.awaitDetachedForTest();
            var failedRun = "\"runId\":" + json.get("run_id").getAsString() + ",\"status\":\"FAILED\"";
            var doneEvents = events.stream().filter(e -> e.contains(NotificationBus.BUS_CODINGRUN_DONE)).toList();
            assertTrue(doneEvents.stream().anyMatch(e -> e.contains(failedRun) && e.contains("harness-boom")),
                    "the monitor must be told the run failed, and why: " + doneEvents);
        } finally {
            unsubscribe.run();
            Files.deleteIfExists(failing);
        }
    }

    @Test
    void anOutcomeNamesItsFailureUnlessItCompleted() {
        var completed = new SubagentSpawnTool.SyncRunOutcome("ok", SubagentRun.Status.COMPLETED, "ok", null, false, false);
        var killed = new SubagentSpawnTool.SyncRunOutcome("", SubagentRun.Status.KILLED, "Killed by operator", null, true, false);
        assertNull(completed.failure());
        assertEquals("Killed by operator", killed.failure());
    }

    @Test
    void acpRuntimeRejectedWithoutConfiguredCommand() {
        // JCLAW-499: runtime=acp with no operator-configured harness is rejected —
        // the command comes from config only, never from the model.
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "");
        // JCLAW-500: grant acp so the spawn clears the permission gate and the
        // rejection under test is specifically the missing-harness one.
        var parent = createAgent("p-acp-none", "spawn-provider", "test-model");
        parent.acpAllowed = true;
        parent.save();
        var tool = new SubagentSpawnTool();
        var result = tool.execute("{\"task\":\"x\",\"runtime\":\"acp\"}", parent);
        assertTrue(result.startsWith("Error:") && result.contains("acp")
                        && !result.contains("not permitted"),
                "runtime=acp without a configured harness must be rejected on the harness, "
                        + "not on permission: " + result);
    }

    @Test
    void acpRejectedForUnprivilegedAgent() {
        // JCLAW-500 (Change 2): acp launches an external harness outside tool +
        // workspace confinement, so a non-main agent without an explicit grant
        // cannot request it — even when a harness command IS configured (so the
        // only possible rejection reason is permission).
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, "cat");
        var parent = createAgent("p-acp-deny", "spawn-provider", "test-model");
        // acpAllowed defaults false for a custom agent — no grant.
        var tool = new SubagentSpawnTool();
        var result = tool.execute("{\"task\":\"x\",\"runtime\":\"acp\"}", parent);
        assertTrue(result.startsWith("Error:") && result.contains("not permitted"),
                "runtime=acp from an unprivileged non-main agent must be refused on permission: "
                        + result);
    }

    @Test
    void freshSubagentInheritsParentMcpGrantsForItsRunOnly() throws Exception {
        // JCLAW-495: MCP grouped tools are default-disabled for non-main agents
        // and a fresh subagent gets no explicit grant rows, so without
        // inheritance it sees zero MCP tools even when the parent has them. A
        // delegate subagent must inherit the parent's enabled MCP handles.
        var mcpHandle = "mcp_testsvc";
        var mcpTool = new ToolRegistry.Tool() {
            @Override public String name() { return mcpHandle; }
            @Override public String description() { return "test mcp"; }
            @Override public String summary() { return "test mcp"; }
            @Override public String category() { return "MCP"; }
            @Override public String group() { return "testsvc"; }
            @Override public boolean isServerLevel() { return true; }
            @Override public Map<String, Object> parameters() { return Map.of(); }
            @Override public String execute(String argsJson, Agent agent) { return ""; }
        };
        ToolRegistry.publishExternal("testsvc", List.of(mcpTool));
        try {
            // Only the child's turn calls the model, so every request here is the copy's.
            var offered = new CopyOnWriteArrayList<Set<String>>();
            startLlmServer(exchange -> {
                var request = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes())).getAsJsonObject();
                var names = new TreeSet<String>();
                if (request.has("tools")) {
                    for (var tool : request.getAsJsonArray("tools")) {
                        names.add(tool.getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
                    }
                }
                offered.add(names);
                LlmReplyFixture.send(exchange, simpleResponse("Subagent reply: done."));
            });
            configureProvider();

            // The server row the handle is published from: JCLAW-983 keys the grant by its
            // id, so without it both parent and child fall back to name keying and the test
            // stops exercising the path it names.
            var server = new McpServer();
            server.name = "testsvc";
            server.transport = Transport.STDIO;
            server.configJson = "{\"command\":\"true\",\"args\":[]}";
            server.enabled = false;
            server.save();

            // Non-main parent with the MCP handle explicitly enabled (the operator
            // opt-in shape). A bare non-main agent would have it default-disabled.
            var parent = createAgent("p-mcp", "spawn-provider", "test-model");
            var grant = McpGrants.newRow(parent, mcpHandle);
            grant.enabled = true;
            grant.save();
            assertNotNull(grant.mcpServer, "test premise: the grant must be keyed by server id");
            ConversationService.create(parent, "web", "u-mcp");
            commitAndReopen();
            ToolRegistry.invalidateDisabledToolsCache(parent);
            assertFalse(ToolRegistry.loadDisabledTools(parent).contains(mcpHandle),
                    "parent must grant the MCP handle for the child to inherit it");

            var reply = invokeOnVirtualThread(parent.id, "{\"task\":\"do work\"}");
            var parsed = JsonParser.parseString(reply).getAsJsonObject();
            var runId = Long.parseLong(parsed.get("run_id").getAsString());

            assertEquals("COMPLETED", parsed.get("status").getAsString(), parsed.toString());
            assertFalse(offered.isEmpty(), "the child's turn must have called the model");
            assertTrue(offered.getFirst().contains(mcpHandle),
                    "a fresh subagent must inherit the parent's enabled MCP handle (JCLAW-495): " + offered.getFirst());

            // JF-906: the copy's grant rows go when its run settles, and its parent's stay.
            JPA.em().clear();
            SubagentRun run = SubagentRun.findById(runId);
            assertNotNull(run.childAgent, "fresh spawn must create a child agent");
            Agent child = Agent.findById(run.childAgent.id);
            assertEquals(0, AgentToolConfig.count("agent.id = ?1 AND mcpServer is not null", child.id),
                    "a settled copy holds no MCP tool rows");
            assertEquals(1, AgentToolConfig.count("agent.id = ?1 AND mcpServer is not null", parent.id),
                    "the parent keeps its grant");
            assertTrue(ToolRegistry.loadDisabledTools(child).contains(mcpHandle),
                    "the copy's cached tool set must not go on offering the server");
        } finally {
            ToolRegistry.unpublishExternal("testsvc");
        }
    }

    @Test
    void freshSubagentInheritsParentToolRestrictions() throws Exception {
        // JCLAW-500 (Change 1): a child cloned from a restricted parent must be
        // bounded above by the parent — the parent's explicit tool deny-rows
        // copy onto the fresh clone, so a tool the parent disabled stays
        // disabled on the child instead of reverting to the non-main baseline.
        startLlmServer(simpleResponse("Subagent reply: done."));
        configureProvider();

        // Non-main parent with web_fetch explicitly disabled. web_fetch is enabled by default for
        // non-main agents, so a fresh clone would otherwise re-enable it. (exec was the example
        // until JF-288 made it opt-in.)
        var parent = createAgent("p-restrict", "spawn-provider", "test-model");
        var deny = new AgentToolConfig();
        deny.agent = parent;
        deny.toolName = "web_fetch";
        deny.enabled = false;
        deny.save();
        ConversationService.create(parent, "web", "u-restrict");
        commitAndReopen();
        ToolRegistry.invalidateDisabledToolsCache(parent);
        assertTrue(ToolRegistry.loadDisabledTools(parent).contains("web_fetch"),
                "test premise: parent must have web_fetch disabled");

        var reply = invokeOnVirtualThread(parent.id, "{\"task\":\"do work\"}");
        var runId = Long.parseLong(JsonParser.parseString(reply).getAsJsonObject()
                .get("run_id").getAsString());

        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(runId);
        assertNotNull(run.childAgent, "fresh spawn must create a child agent");
        Agent child = Agent.findById(run.childAgent.id);
        ToolRegistry.invalidateDisabledToolsCache(child);
        assertTrue(ToolRegistry.loadDisabledTools(child).contains("web_fetch"),
                "a fresh subagent must inherit the parent's tool deny-rows (JCLAW-500)");
    }

    @Test
    void aFreshCopyCarriesItsParentsShellAndOnlyWhenTheParentHasIt() throws Exception {
        // JF-288: exec is opt-in for every agent but main, and a helper copy is not main.
        startLlmServer(simpleResponse("Subagent reply: done."));
        configureProvider();
        var withShell = createAgent("p-shell", "spawn-provider", "test-model");
        var grant = new AgentToolConfig();
        grant.agent = withShell;
        grant.toolName = "exec";
        grant.enabled = true;
        grant.save();
        var without = createAgent("p-no-shell", "spawn-provider", "test-model");
        ConversationService.create(withShell, "web", "u-shell");
        ConversationService.create(without, "web", "u-no-shell");
        commitAndReopen();
        ToolRegistry.invalidateDisabledToolsCache(withShell);
        ToolRegistry.invalidateDisabledToolsCache(without);
        assertFalse(ToolRegistry.loadDisabledTools(withShell).contains("exec"), "premise: this parent was given the shell");
        assertTrue(ToolRegistry.loadDisabledTools(without).contains("exec"), "premise: the shell is off by default");

        assertFalse(disabledOnTheCopyOf(withShell).contains("exec"), "the copy works with its parent's shell");
        assertTrue(disabledOnTheCopyOf(without).contains("exec"), "no parent shell, no copy shell");
    }

    /** The disabled tools of the fresh copy one {@code subagent_spawn} from {@code parent} creates. */
    private Set<String> disabledOnTheCopyOf(Agent parent) throws Exception {
        var reply = invokeOnVirtualThread(parent.id, "{\"task\":\"do work\"}");
        var runId = Long.parseLong(JsonParser.parseString(reply).getAsJsonObject().get("run_id").getAsString());
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(runId);
        Agent child = Agent.findById(run.childAgent.id);
        ToolRegistry.invalidateDisabledToolsCache(child);
        return ToolRegistry.loadDisabledTools(child);
    }

    @Test
    void aSingleSpawnNamingAgentIdIsRefusedNamingAgentSpawn() throws Exception {
        var parent = createAgent("p-agent-id", "spawn-provider", "test-model");
        var other = createAgent("a-other", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-agent-id");
        commitAndReopen();

        var spawned = invokeCapturing(parent, "{\"task\":\"x\",\"agentId\":" + other.id + "}");

        assertEquals(AGENT_ID_REFUSED, spawned.reply());
        assertEquals(AGENT_ID_REFUSED, invokeOnVirtualThread(parent.id, "{\"task\":\"x\",\"agentId\":null}"),
                "the key alone is refused, whatever its value");
        assertEquals(AGENT_ID_REFUSED, invokeOnVirtualThread(parent.id, "{\"task\":\"x\",\"agentId\":" + parent.id + "}"),
                "its own id too");
        JPA.em().clear();
        assertEquals(0, SubagentRun.count(), "refused before any row");
        assertEquals(List.of(), ofCategory(spawned.events(), EventLogger.SUBAGENT_LIMIT_EXCEEDED),
                "refused before the limits are read");
    }

    @Test
    void aBatchEntryNamingAgentIdIsRefusedNamingAgentSpawn() throws Exception {
        startLlmServer(simpleResponse("batch done"));
        configureProvider();
        var parent = createAgent("p-batch-agent-id", "spawn-provider", "test-model");
        var other = createAgent("a-batch-other", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-batch-agent-id");
        commitAndReopen();

        assertEquals(AGENT_ID_REFUSED, invokeOnVirtualThread(parent.id,
                "{\"tasks\":[\"plain\",{\"task\":\"x\",\"agentId\":" + other.id + "}]}"));
        JPA.em().clear();
        assertEquals(0, SubagentRun.count(), "no entry of a refused batch runs");

        var plain = JsonParser.parseString(invokeOnVirtualThread(parent.id,
                "{\"tasks\":[\"one\",{\"task\":\"two\",\"label\":\"second\"}]}")).getAsJsonObject();
        assertEquals(2, plain.get("count").getAsInt(), plain.toString());
        for (var runId : plain.getAsJsonArray("run_ids")) {
            awaitTerminalStatus(Long.parseLong(runId.getAsString()), SubagentRun.Status.COMPLETED, 15_000);
        }
    }

    private static final String AGENT_ID_REFUSED = "Error: subagent_spawn no longer takes agentId: it spawns only "
            + "helper copies of the calling agent. To hand a task to another agent, call agent_spawn with that agent's name.";

    // ── JCLAW-424: idle/activity-based timeout (awaitFuture) ────────────

    @Test
    void awaitCompletesWhenFutureFinishes() {
        Long runId = 90001L;
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(runId, future);
        try {
            future.complete(new AgentRunner.RunResult("done", null));
            var outcome = SubagentSpawnTool.awaitFuture(future, 5, 1800, runId);
            assertEquals(SubagentRun.Status.COMPLETED, outcome.terminalStatus());
            assertEquals("done", outcome.reply());
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void stoppingTheParentTurnKillsASyncChild() throws Exception {
        var parent = createAgent("p-turn-stop", "spawn-provider", "test-model");
        var child = createAgent("c-turn-stop", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-turn-stop");
        var childConv = ConversationService.create(child, SubagentSpawnTool.SUBAGENT_CHANNEL, null);
        var run = Tx.run(() -> {
            var r = new SubagentRun();
            r.parentAgent = parent;
            r.childAgent = child;
            r.parentConversation = parentConv;
            r.childConversation = childConv;
            r.status = SubagentRun.Status.RUNNING;
            r.save();
            return r;
        });
        // The kill runs on the turn-cancel thread in its own transaction, so the row must be committed.
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(run.id, future);
        var turn = new AtomicBoolean(false);
        var outcome = new CompletableFuture<SubagentSpawnTool.SyncRunOutcome>();
        try {
            var spawn = Thread.ofVirtual().start(() -> outcome.complete(ToolContext.withScope(null, null, null,
                    turn, () -> SubagentSpawnTool.awaitFuture(future, 3600, 3600, run.id))));
            // The stop must reach the spawn while it waits on the child's future, not before the wait registers.
            stateOnceWaitingForItsChild(spawn);
            TurnCancellation.cancel(turn);

            var result = outcome.get(10, TimeUnit.SECONDS);
            assertEquals(SubagentRun.Status.KILLED, result.terminalStatus());
            assertTrue(result.terminalOutcome().contains("parent turn was stopped"), result.terminalOutcome());
            assertTrue(future.isCancelled(), "the child's future was canceled through the registry");

            assertEquals("KILLED: " + result.terminalOutcome(), SeparateTx.run(() -> {
                SubagentRun row = SubagentRun.findById(run.id);
                return row.status + ": " + row.outcome;
            }), "the kill is committed before the spawn hears of it");
        } finally {
            SubagentRegistry.unregister(run.id);
        }
    }

    @Test
    void aKillHandsTheAwaitingSpawnTheReasonItGave() {
        var run = seedRunningRun("p-kill-reason", "c-kill-reason");
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(run.id, future);
        try {
            assertTrue(SubagentRegistry.kill(run.id, "Killed by operator via admin page").killed());

            assertEquals(new SubagentSpawnTool.SyncRunOutcome("", SubagentRun.Status.KILLED,
                            "Killed by operator via admin page", null, true, false),
                    SubagentSpawnTool.awaitFuture(future, 3600, 3600, run.id));
        } finally {
            SubagentRegistry.unregister(run.id);
        }
    }

    @Test
    void aChildThatStoppedForAKillBeforeItsFutureWasCanceledReportsTheKillsReason() {
        var run = seedRunningRun("p-kill-checkpoint", "c-kill-checkpoint");
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(run.id, future);
        try {
            // The child's checkpoint saw the flag and threw before the kill reached the future.
            future.completeExceptionally(new RunCancelledException(run.id));
            assertTrue(SubagentRegistry.kill(run.id, "Killed by operator via admin page").killed());

            assertEquals(new SubagentSpawnTool.SyncRunOutcome("", SubagentRun.Status.KILLED,
                            "Killed by operator via admin page", null, true, false),
                    SubagentSpawnTool.awaitFuture(future, 3600, 3600, run.id));
        } finally {
            SubagentRegistry.unregister(run.id);
        }
    }

    @Test
    void aKillGivingNoReasonHandsTheSpawnTheOperatorDefault() {
        var run = seedRunningRun("p-kill-blank", "c-kill-blank");
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(run.id, future);
        try {
            assertTrue(SubagentRegistry.kill(run.id, " ").killed());

            assertEquals(new SubagentSpawnTool.SyncRunOutcome("", SubagentRun.Status.KILLED,
                            "Killed by operator", null, true, false),
                    SubagentSpawnTool.awaitFuture(future, 3600, 3600, run.id));
        } finally {
            SubagentRegistry.unregister(run.id);
        }
    }

    @Test
    void aFutureCanceledWithoutAKillReadsAsAnOperatorKill() {
        Long runId = 90012L;
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(runId, future);
        try {
            future.cancel(false);

            assertEquals(new SubagentSpawnTool.SyncRunOutcome("", SubagentRun.Status.KILLED,
                            "Killed by operator", null, true, false),
                    SubagentSpawnTool.awaitFuture(future, 3600, 3600, runId));
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    private SubagentRun seedRunningRun(String parentName, String childName) {
        var parent = createAgent(parentName, "spawn-provider", "test-model");
        var child = createAgent(childName, "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-" + parentName);
        var childConv = ConversationService.create(child, SubagentSpawnTool.SUBAGENT_CHANNEL, null);
        var run = new SubagentRun();
        run.parentAgent = parent;
        run.childAgent = child;
        run.parentConversation = parentConv;
        run.childConversation = childConv;
        run.save();
        // A kill reads the row in a transaction of its own.
        commitAndReopen();
        return run;
    }

    private static final String KILLED_FROM_ITS_CHAT = "Killed by operator via Stop in the subagent's chat";

    @Test
    void stoppingASessionChildFromItsTranscriptKillsTheRunAsAKillDoes() throws Exception {
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        startLlmServer(exchange -> {
            reached.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            LlmReplyFixture.send(exchange, simpleResponse("the child's answer"));
        });
        configureProvider();
        var parent = createAgent("p-transcript-stop", "spawn-provider", "test-model");
        var child = createAgent("c-transcript-stop", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-transcript-stop");
        // A session child takes its parent's channel, so its transcript is a web conversation Stop reaches (JF-197).
        var childConv = ConversationService.create(child, "web", "u-transcript-stop");
        childConv.parentConversation = parentConv;
        childConv.save();
        var run = new SubagentRun();
        run.parentAgent = parent;
        run.childAgent = child;
        run.parentConversation = parentConv;
        run.childConversation = childConv;
        run.status = SubagentRun.Status.RUNNING;
        run.save();
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(run.id, future);
        try {
            // As the session spawn runs its child: on a thread of its own, as the run.
            Thread.ofVirtual().start(() -> {
                try {
                    var agent = Tx.run(() -> (Agent) Agent.findById(child.id));
                    var conversation = Tx.run(() -> (Conversation) Conversation.findById(childConv.id));
                    future.complete(SubagentRegistry.callAsRun(run.id,
                            () -> AgentRunner.run(agent, conversation, "Summarize the deploy logs")));
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
            assertTrue(reached.await(30, TimeUnit.SECONDS), "test precondition: the child ran");
            var stop = new AtomicReference<ConversationQueue.OperatorStop>();
            var stopper = Thread.ofPlatform().start(
                    () -> stop.set(ConversationQueue.stopOperatorTurn(childConv.id, "web")));
            stopper.join(10_000);
            assertEquals(ConversationQueue.OperatorStop.STOPPED, stop.get(), "the transcript's Stop stopped the turn");
            release.countDown();

            var outcome = SubagentSpawnTool.awaitFuture(future, 3600, 3600, run.id);

            assertEquals(new SubagentSpawnTool.SyncRunOutcome("", SubagentRun.Status.KILLED, KILLED_FROM_ITS_CHAT,
                    null, true, false), outcome, "what the parent's spawn hands back, as for /subagent kill");
            JPA.em().clear();
            SubagentRun row = SubagentRun.findById(run.id);
            assertEquals(SubagentRun.Status.KILLED, row.status);
            assertEquals(KILLED_FROM_ITS_CHAT, row.outcome);
        } finally {
            release.countDown();
            SubagentRegistry.unregister(run.id);
        }
    }

    @Test
    void aCompletedChildStillCompletesUnderATurnScope() {
        Long runId = 90011L;
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(runId, future);
        try {
            future.complete(new AgentRunner.RunResult("done", null));
            var outcome = ToolContext.withScope(null, null, null, new AtomicBoolean(false),
                    () -> SubagentSpawnTool.awaitFuture(future, 5, 1800, runId));
            assertEquals(SubagentRun.Status.COMPLETED, outcome.terminalStatus());
            assertEquals("done", outcome.reply());
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void activityKeepsRunAlivePastIdleBudget() {
        // JCLAW-424 regression for SubagentRun #4654: a child that keeps working
        // (touches activity) for LONGER than the idle budget must NOT time out.
        Long runId = 90002L;
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(runId, future);
        // Worker: touch every 250ms for ~2.5s (>> the 2s idle budget), then finish. On a platform thread, as
        // awaitNestedRun's helpers are: a 2.6 s carrier stall cut a copy of this wait in 2 of 50 trials with a
        // virtual one.
        Thread.ofPlatform().daemon().start(() -> {
            try {
                for (int i = 0; i < 10; i++) {
                    // The child's pace: the idle budget runs on the wall clock, so no latch can stand in for it.
                    SimulatedDelay.of(250);
                    SubagentRegistry.touch(runId);
                }
                future.complete(new AgentRunner.RunResult("finished after sustained work", null));
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            var outcome = SubagentSpawnTool.awaitFuture(future, 2, 1800, runId);
            assertEquals(SubagentRun.Status.COMPLETED, outcome.terminalStatus(),
                    "an actively-touching run must not trip the idle budget");
            assertEquals("finished after sustained work", outcome.reply());
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void aRunWaitingOnAWorkingChildIsNotCutByItsOwnIdleBudget() {
        // The waiting run records nothing itself: only its child's activity can keep it within budget.
        var outcome = awaitNestedRun(true);
        assertEquals(SubagentRun.Status.COMPLETED, outcome.terminalStatus(), outcome.terminalOutcome());
        assertEquals("waited on a working child", outcome.reply());
    }

    @Test
    void aRunWaitingOnASilentChildIsCutByItsOwnIdleBudget() {
        var outcome = awaitNestedRun(false);
        assertEquals(SubagentRun.Status.TIMEOUT, outcome.terminalStatus());
        assertTrue(outcome.terminalOutcome().contains("idle"), outcome.terminalOutcome());
    }

    /**
     * Awaits a run on a 1 s idle budget while that run waits on a child of its own, which works for ~1.5 s or stays
     * silent until the wait ends. The helpers are platform threads: with every virtual-thread carrier held for 2 s, a
     * copy of this wait was cut in 2 of 50 trials with virtual helpers and in none with platform ones (JF-805).
     */
    private static SubagentSpawnTool.SyncRunOutcome awaitNestedRun(boolean childWorks) {
        var rnd = ThreadLocalRandom.current();
        Long waiting = -rnd.nextLong(1, Long.MAX_VALUE);
        Long child = -rnd.nextLong(1, Long.MAX_VALUE);
        var waitingFuture = new CompletableFuture<AgentRunner.RunResult>();
        var childFuture = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(waiting, waitingFuture);
        SubagentRegistry.register(child, childFuture);
        var helpers = Thread.ofPlatform().daemon();
        try {
            helpers.start(() -> {
                var inner = SubagentRegistry.callAsRun(waiting,
                        () -> SubagentSpawnTool.awaitFuture(childFuture, 3600, 3600, child));
                waitingFuture.complete(new AgentRunner.RunResult("waited on a " + inner.reply(), null));
            });
            // A silent child gets no worker: one that only completed it ended the run COMPLETED under such a stall.
            if (childWorks) helpers.start(() -> {
                try {
                    for (int i = 0; i < 6; i++) {
                        // The child's pace: the idle budget runs on the wall clock, so no latch can stand in for it.
                        SimulatedDelay.of(250);
                        SubagentRegistry.touch(child);
                    }
                    childFuture.complete(new AgentRunner.RunResult("working child", null));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
            // The ceiling ends a wait whose idle budget never fires, so the silent child's test fails rather than hangs.
            return SubagentSpawnTool.awaitFuture(waitingFuture, 1, 30, waiting);
        } finally {
            childFuture.complete(new AgentRunner.RunResult("released", null));
            SubagentRegistry.unregister(waiting);
            SubagentRegistry.unregister(child);
        }
    }

    @Test
    void defaultRunTimeoutConfigIsHonoredAndNonPositiveCoercesToDefault() {
        // JCLAW-812: the operator-configurable global default (Settings →
        // Subagents) is the fallback when a spawn omits runTimeoutSeconds.
        // setup() wiped the config, so unset returns the hard-coded default.
        assertEquals(SubagentSpawnTool.DEFAULT_TIMEOUT_SECONDS,
                SubagentSpawnTool.defaultRunTimeoutSeconds());
        // A configured value is honored — e.g. long-running fan-out.
        ConfigService.set(SubagentSpawnTool.DEFAULT_RUN_TIMEOUT_KEY, "1200");
        assertEquals(1200, SubagentSpawnTool.defaultRunTimeoutSeconds());
        // A run always needs a positive idle budget, so 0 / negative coerce to
        // the hard-coded default (unlike the yield default, where 0 is valid).
        ConfigService.set(SubagentSpawnTool.DEFAULT_RUN_TIMEOUT_KEY, "0");
        assertEquals(SubagentSpawnTool.DEFAULT_TIMEOUT_SECONDS,
                SubagentSpawnTool.defaultRunTimeoutSeconds());
        ConfigService.set(SubagentSpawnTool.DEFAULT_RUN_TIMEOUT_KEY, "-10");
        assertEquals(SubagentSpawnTool.DEFAULT_TIMEOUT_SECONDS,
                SubagentSpawnTool.defaultRunTimeoutSeconds());
    }

    @Test
    void idleRunTimesOutWhenSilent() {
        // No touches, no completion → the idle budget fires.
        Long runId = 90003L;
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(runId, future);
        try {
            var outcome = SubagentSpawnTool.awaitFuture(future, 1, 1800, runId);
            assertEquals(SubagentRun.Status.TIMEOUT, outcome.terminalStatus());
            assertTrue(outcome.terminalOutcome().toLowerCase().contains("idle"),
                    "idle-timeout reason should mention idleness: " + outcome.terminalOutcome());
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void aSilentRunIsCutAsItsIdleBudgetEndsThoughItWasActiveOnceTheWaitBegan() {
        Long runId = 90013L;
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(runId, future);
        Thread.ofPlatform().daemon().start(() -> {
            try {
                // The budget runs on the wall clock, so no latch can stand in for the run's pace: active 100 ms into
                // the wait, then silent past its 1 s budget, with an answer 700 ms too late.
                SimulatedDelay.of(100);
                SubagentRegistry.touch(runId);
                SimulatedDelay.of(1_700);
                future.complete(new AgentRunner.RunResult("too late", null));
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            var outcome = SubagentSpawnTool.awaitFuture(future, 1, 1800, runId);
            assertEquals(SubagentRun.Status.TIMEOUT, outcome.terminalStatus(), outcome.reply());
            assertEquals("Subagent run exceeded its 1-second idle budget (no activity)", outcome.terminalOutcome());
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void absoluteCeilingTimesOutEvenWhenActive() {
        // AC4: even with continuous activity (idle never fires), the absolute
        // ceiling halts a runaway. 1s ceiling, huge idle budget, constant touches.
        Long runId = 90004L;
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(runId, future);
        var stop = new AtomicBoolean(false);
        Thread.ofVirtual().start(() -> {
            while (!stop.get()) {
                SubagentRegistry.touch(runId);
                try {
                    // The run's pace: the ceiling runs on the wall clock, so no latch can stand in for it.
                    SimulatedDelay.of(100);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
        try {
            var outcome = SubagentSpawnTool.awaitFuture(future, 3600, 1, runId);
            assertEquals(SubagentRun.Status.TIMEOUT, outcome.terminalStatus());
            assertTrue(outcome.terminalOutcome().toLowerCase().contains("ceiling"),
                    "ceiling-timeout reason should mention the ceiling: " + outcome.terminalOutcome());
        } finally {
            stop.set(true);
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void aRunThatFellSilentIsCutAtItsCeilingWhenThatComesBeforeItsIdleBudgetEnds() {
        Long runId = 90014L;
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(runId, future);
        long silentFrom = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_800);
        Thread.ofPlatform().daemon().start(() -> {
            try {
                // Both budgets run on the wall clock, so no latch can stand in for the run's pace: its last activity
                // comes before the first wait ends at 2 s, and moves the idle budget's end past the 3 s ceiling.
                while (System.nanoTime() < silentFrom) {
                    SubagentRegistry.touch(runId);
                    SimulatedDelay.of(100);
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            var reason = "Subagent run exceeded the absolute 3-second ceiling";
            assertEquals(new SubagentSpawnTool.SyncRunOutcome("", SubagentRun.Status.TIMEOUT, reason, reason, false, false),
                    SubagentSpawnTool.awaitFuture(future, 2, 3, runId));
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void aSpawnParksUntimedWhileItWaitsForItsChildAndWhileItGivesItTimeToStop() throws Exception {
        SubagentSpawnTool.setStopGraceForTest(Duration.ofMinutes(1));
        Long runId = 90015L;
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(runId, future);
        var outcome = new CompletableFuture<SubagentSpawnTool.SyncRunOutcome>();
        try {
            var spawn = Thread.ofVirtual().start(
                    () -> outcome.complete(SubagentSpawnTool.awaitFuture(future, 1, 1800, runId)));
            assertEquals(Thread.State.WAITING, stateOnceWaitingForItsChild(spawn), "while the child works");
            AwaitFixture.await().until(() -> SubagentRegistry.isCancelled(runId));
            assertEquals(Thread.State.WAITING, stateOnceWaitingForItsChild(spawn), "while the child has time to stop");

            future.completeExceptionally(new RunCancelledException(runId));
            var reason = "Subagent run exceeded its 1-second idle budget (no activity)";
            assertEquals(new SubagentSpawnTool.SyncRunOutcome("", SubagentRun.Status.TIMEOUT, reason, reason, false, false),
                    outcome.get(30, TimeUnit.SECONDS));
        } finally {
            future.cancel(false);
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void aRunItsYieldWatchdogEndedReportsTheWatchdogsReasonNotASpentBudget() {
        Long runId = 90017L;
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(runId, future);
        try {
            future.completeExceptionally(new TimeoutException("Yield timeout after 5s"));

            assertEquals(new SubagentSpawnTool.SyncRunOutcome("", SubagentRun.Status.TIMEOUT, "Yield timeout after 5s",
                            "Yield timeout after 5s", false, false),
                    SubagentSpawnTool.awaitFuture(future, 1, 1800, runId));
            assertFalse(SubagentRegistry.isCancelled(runId), "a run that has ended is not asked to stop");
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void anInterruptEndsTheWaitForAChildAsAFailureAndStaysSet() throws Exception {
        Long runId = 90016L;
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(runId, future);
        var outcome = new CompletableFuture<SubagentSpawnTool.SyncRunOutcome>();
        var stillInterrupted = new AtomicBoolean();
        try {
            // No row carries this run id, so the interrupted thread is at no database read.
            var spawn = Thread.ofPlatform().daemon().start(() -> {
                var result = SubagentSpawnTool.awaitFuture(future, 3600, 3600, runId);
                stillInterrupted.set(Thread.currentThread().isInterrupted());
                outcome.complete(result);
            });
            stateOnceWaitingForItsChild(spawn);
            spawn.interrupt();

            var reason = "Parent thread interrupted while awaiting subagent";
            assertEquals(new SubagentSpawnTool.SyncRunOutcome("", SubagentRun.Status.FAILED, reason, reason, false, false),
                    outcome.get(30, TimeUnit.SECONDS));
            assertTrue(stillInterrupted.get(), "the caller still sees the interrupt");
            assertFalse(future.isDone(), "the child's own future is left as it was");
        } finally {
            future.cancel(false);
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void timeoutCapturesPartialReply() {
        // AC5: on a timeout, the child's last assistant message is surfaced to the
        // parent (reply) instead of an empty string, so partial work isn't lost.
        var parent = createAgent("p-partial", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-partial");
        var childAgent = createAgent("c-partial", "spawn-provider", "test-model");
        var childConv = ConversationService.create(childAgent, SubagentSpawnTool.SUBAGENT_CHANNEL, null);
        var run = new SubagentRun();
        run.parentAgent = parent;
        run.childAgent = childAgent;
        run.parentConversation = parentConv;
        run.childConversation = childConv;
        run.status = SubagentRun.Status.RUNNING;
        run.save();
        var msg = new Message();
        msg.conversation = childConv;
        msg.role = MessageRole.ASSISTANT.value;
        msg.content = "partial report drafted so far";
        msg.createdAt = Instant.now();
        msg.save();
        var runId = run.id;

        commitAndReopen();

        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(runId, future);
        try {
            var outcome = SubagentSpawnTool.awaitFuture(future, 1, 1800, runId);
            assertEquals(SubagentRun.Status.TIMEOUT, outcome.terminalStatus());
            assertTrue(outcome.reply().contains("partial report drafted so far"),
                    "timeout reply must surface the child's partial output, got: " + outcome.reply());
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void aChildThatStopsWithinTheGraceHasTheLastWordsItSavedReported() {
        SubagentSpawnTool.setStopGraceForTest(null);
        var run = seedRunningRun("p-grace", "c-grace");
        var future = new CompletableFuture<AgentRunner.RunResult>();
        SubagentRegistry.register(run.id, future);
        Thread.ofPlatform().daemon().start(() -> {
            AwaitFixture.await().until(() -> SubagentRegistry.isCancelled(run.id));
            try {
                // The grace runs on the wall clock: a child a second from its next checkpoint makes the shipped 3 s, and
                // would miss one cut to less than that second.
                SimulatedDelay.of(1_000);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return;
            }
            Tx.run(() -> ConversationService.appendAssistantMessage(
                    ConversationService.findById(run.childConversation.id), "as far as I got", null));
            future.completeExceptionally(new RunCancelledException(run.id));
        });
        try {
            var reason = "Subagent run exceeded its 1-second idle budget (no activity)";
            assertEquals(new SubagentSpawnTool.SyncRunOutcome("as far as I got", SubagentRun.Status.TIMEOUT, reason,
                            reason, false, false),
                    SubagentSpawnTool.awaitFuture(future, 1, 1800, run.id));
        } finally {
            SubagentRegistry.unregister(run.id);
        }
    }

    @Test
    void resolveSubagentModelFollowsPrecedence() {
        // JCLAW-422. The spawning agent's BASE (e.g. a stale lm-studio) — what
        // subagents used to ALWAYS inherit, regardless of the model the operator
        // was actually chatting with.
        var childAgent = new Agent();
        childAgent.modelProvider = "lm-studio";
        childAgent.modelId = "local-model";
        var parentConv = new Conversation();

        // 1. No per-spawn override, no Settings default, no conversation override
        //    → the agent base (legacy behavior).
        var base = SubagentSpawnTool.resolveSubagentModel(parentConv, childAgent, null, null);
        assertEquals("lm-studio", base.provider());
        assertEquals("local-model", base.modelId());

        // 2. THE FIX: a mid-chat conversation override (operator switched to Qwen)
        //    is what the subagent now tracks — not the agent base.
        parentConv.modelProviderOverride = "openrouter";
        parentConv.modelIdOverride = "qwen/qwen3.7-max";
        var conv = SubagentSpawnTool.resolveSubagentModel(parentConv, childAgent, null, null);
        assertEquals("openrouter", conv.provider());
        assertEquals("qwen/qwen3.7-max", conv.modelId());

        // 3. A configured subagent default (Settings) pins fan-outs, overriding
        //    the conversation model (e.g. route subagents to a cheaper model).
        ConfigService.set(SubagentSpawnTool.CFG_SUBAGENT_PROVIDER, "ollama-cloud");
        ConfigService.set(SubagentSpawnTool.CFG_SUBAGENT_MODEL, "cheap-model");
        var pinned = SubagentSpawnTool.resolveSubagentModel(parentConv, childAgent, null, null);
        assertEquals("ollama-cloud", pinned.provider());
        assertEquals("cheap-model", pinned.modelId());

        // 4. An explicit per-spawn override beats everything.
        var explicit = SubagentSpawnTool.resolveSubagentModel(parentConv, childAgent, "together", "x-model");
        assertEquals("together", explicit.provider());
        assertEquals("x-model", explicit.modelId());
    }

    @Test
    void happyPathRecordsRunCompletedAndVerifiesAuditRow() throws Exception {
        startLlmServer(simpleResponse("Subagent reply: done."));
        configureProvider();

        var parent = createAgent("p-happy", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-happy");

        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"investigate X\",\"label\":\"investigate-x\"}");
        EventLogger.flush();

        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        assertEquals("Subagent reply: done.", parsed.get("reply").getAsString(),
                "tool return must surface the child's final assistant reply");
        assertEquals("COMPLETED", parsed.get("status").getAsString());
        assertNotNull(parsed.get("run_id").getAsString());
        assertNotNull(parsed.get("conversation_id").getAsString());

        JPA.em().clear();

        var runId = Long.parseLong(parsed.get("run_id").getAsString());
        SubagentRun run = SubagentRun.findById(runId);
        assertNotNull(run, "SubagentRun row must exist after spawn");
        assertEquals(SubagentRun.Status.COMPLETED, run.status);
        assertNotNull(run.endedAt, "endedAt must be set on terminal update");
        assertEquals("Subagent reply: done.", run.outcome);
        assertEquals(parent.id, run.parentAgent.id);
        assertEquals(parentConv.id, run.parentConversation.id);
        assertNotNull(run.childAgent, "child agent FK must be populated");
        assertNotNull(run.childConversation, "child conversation FK must be populated");
        assertNotEquals(parent.id, run.childAgent.id,
                "default agentId must create a fresh child, not reuse the parent");

        // Child Agent + Conversation parent FKs (JCLAW-264) wired correctly.
        Agent child = Agent.findById(run.childAgent.id);
        assertNotNull(child.parentAgent);
        assertEquals(parent.id, child.parentAgent.id);

        Conversation childConv = Conversation.findById(run.childConversation.id);
        assertNotNull(childConv.parentConversation);
        assertEquals(parentConv.id, childConv.parentConversation.id);
        // JCLAW-327 AC-5: child Conversation inherits parent channelType + peerId
        // so the new MessageTool can default the delivery target from the
        // active conversation. The old behavior (channelType="subagent",
        // peerId=null) prevented a subagent spawned in a Telegram thread
        // from pushing progress back to that thread without hardcoding ids.
        assertEquals(parentConv.channelType, childConv.channelType,
                "child must inherit parent.channelType (JCLAW-327 AC-5)");
        assertEquals(parentConv.peerId, childConv.peerId,
                "child must inherit parent.peerId (JCLAW-327 AC-5)");
    }

    @Test
    void spawnFromAChatTurnNestsUnderThatConversationNotTheNewestOne() throws Exception {
        // JCLAW-1211: the run's parent is the spawning turn's conversation, even when another is newer.
        startLlmServer(simpleResponse("Subagent reply: done."));
        configureProvider();

        var parent = createAgent("p-calling", "spawn-provider", "test-model");
        var calling = ConversationService.create(parent, "web", "u-calling");
        var newer = createUpdatedLater(parent, "u-newer");
        commitAndReopen();

        var reply = invokeOnVirtualThreadInConversation(parent.id, calling.id,
                "{\"task\":\"investigate X\",\"label\":\"calling-parent\"}");
        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        assertEquals("COMPLETED", parsed.get("status").getAsString(), reply);

        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(parsed.get("run_id").getAsString()));
        assertEquals(calling.id, run.parentConversation.id,
                "the run's parent must be the spawning conversation, not the more recently updated #" + newer.id);
        Conversation childConv = Conversation.findById(run.childConversation.id);
        assertEquals(calling.id, childConv.parentConversation.id);
    }

    /** {@link #invokeOnVirtualThread} with the conversation bound the way ParallelToolExecutor binds a chat turn's. */
    private String invokeOnVirtualThreadInConversation(Long parentAgentId, Long conversationId, String argsJson)
            throws Exception {
        return invokeOnVirtualThreadInConversation(parentAgentId, conversationId, argsJson, false);
    }

    /** One {@code subagent_spawn} call as a web chat's tool round dispatches it; the run it started in that chat. */
    private SubagentRun spawnInToolRound(Long parentAgentId, Long conversationId, String argsJson) throws Exception {
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var parent = Tx.run(() -> (Agent) Agent.findById(parentAgentId));
                var conversation = Tx.run(() -> (Conversation) Conversation.findById(conversationId));
                var call = new ToolCall("c-spawn", "function", new FunctionCall(SubagentSpawnTool.TOOL_NAME, argsJson));
                OwnerTagFixture.inChat(false, conversationId, () -> ParallelToolExecutor.executeToolsParallel(
                        List.of(call), parent, conversationId, new ArrayList<>(), null, null, null,
                        new AtomicBoolean(false), new ConversationSink(conversation), null));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "the tool round must complete within 30s");
        if (errorRef.get() != null) throw errorRef.get();
        JPA.em().clear();
        return SubagentRun.find("parentConversation.id = ?1", conversationId).first();
    }

    private static boolean storedReadOutsideContent(long conversationId) {
        return SeparateTx.run(() -> JPA.em().createQuery(
                "SELECT c.readOutsideContent FROM Conversation c WHERE c.id = :id", Boolean.class)
                .setParameter("id", conversationId).getSingleResult());
    }

    private String invokeOnVirtualThreadInConversation(Long parentAgentId, Long conversationId, String argsJson,
                                                       boolean ownerInitiated) throws Exception {
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var parent = Tx.run(() -> (Agent) Agent.findById(parentAgentId));
                resultRef.set(OwnerTagFixture.inChat(ownerInitiated, conversationId,
                        () -> ToolContext.withConversation(conversationId,
                                () -> new SubagentSpawnTool().execute(argsJson, parent))));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "subagent_spawn must complete within 30s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }

    @Test
    void happyPathEmitsLifecycleEventsWithCorrectDetails() throws Exception {
        startLlmServer(simpleResponse("Subagent reply: done."));
        configureProvider();

        var parent = createAgent("p-events", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-events");

        commitAndReopen();

        var spawned = invokeCapturing(parent,
                "{\"task\":\"investigate X\",\"label\":\"investigate-x\"}");
        var reply = spawned.reply();

        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        var runId = Long.parseLong(parsed.get("run_id").getAsString());

        var spawnEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_SPAWN);
        assertEquals(1, spawnEvents.size(), "exactly one SUBAGENT_SPAWN event");
        var completeEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_COMPLETE);
        assertEquals(1, completeEvents.size(), "exactly one SUBAGENT_COMPLETE event");
        var errorEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_ERROR);
        assertTrue(errorEvents.isEmpty(), "happy path must not emit ERROR events");

        var spawnDetails = spawnEvents.getFirst().details();
        assertTrue(spawnDetails.contains("\"run_id\":\"" + runId + "\""),
                "SUBAGENT_SPAWN details must reference the persisted run id");
        assertTrue(spawnDetails.contains("\"mode\":\"session\""));
        assertTrue(spawnDetails.contains("\"context\":\"fresh\""));
    }

    @Test
    void aChildWhoseModelCallFailsCompletesWithTheProviderErrorReply() throws Exception {
        startLlmServer(exchange -> { exchange.sendResponseHeaders(500, 0); exchange.close(); });
        configureProvider();
        var parent = createAgent("p-fail", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-fail");
        commitAndReopen();

        var spawned = invokeCapturing(parent, "{\"task\":\"do thing\"}");

        var apology = "I'm sorry, I encountered an error communicating with the AI provider. Please try again.";
        var run = onlyRunOf(parent);
        var expected = new LinkedHashMap<String, Object>();
        expected.put("run_id", String.valueOf(run.id));
        expected.put("conversation_id", String.valueOf(run.childConversation.id));
        expected.put("reply", apology);
        expected.put("status", "COMPLETED");
        assertEquals(GsonHolder.GSON.toJson(expected, Map.class), spawned.reply());
        assertEquals(SubagentRun.Status.COMPLETED, run.status);
        assertEquals(apology, run.outcome);
        assertEquals(List.of(EventLogger.SUBAGENT_SPAWN, EventLogger.SUBAGENT_COMPLETE), lifecycleOf(spawned));
    }

    @Test
    void runnerExceptionMarksRunFailedAndEmitsErrorEvent() throws Exception {
        var harness = Files.createTempFile("jclaw-acp-throwing-harness-", ".sh");
        Files.writeString(harness, "#!/bin/sh\ncat >/dev/null\necho harness-boom >&2\nexit 3\n");
        harness.toFile().setExecutable(true, false);
        Spawned spawned;
        var parent = createAgent("p-throws", "spawn-provider", "test-model");
        try {
            ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
            parent.acpAllowed = true;
            parent.save();
            ConversationService.create(parent, "web", "u-throws");
            commitAndReopen();

            spawned = invokeCapturing(parent, "{\"task\":\"do thing\",\"runtime\":\"acp\"}");
        } finally {
            Files.deleteIfExists(harness);
        }

        var reason = "ACP harness exited 3: harness-boom";
        var run = onlyRunOf(parent);
        var expected = new LinkedHashMap<String, Object>();
        expected.put("run_id", String.valueOf(run.id));
        expected.put("conversation_id", String.valueOf(run.childConversation.id));
        expected.put("reply", "");
        expected.put("status", "FAILED");
        expected.put("error", reason);
        assertEquals(GsonHolder.GSON.toJson(expected, Map.class), spawned.reply());
        assertEquals(SubagentRun.Status.FAILED, run.status);
        assertEquals(reason, run.outcome);
        assertNotNull(run.endedAt);
        assertEquals(List.of(EventLogger.SUBAGENT_SPAWN, EventLogger.SUBAGENT_ERROR), lifecycleOf(spawned));
        var details = JsonParser.parseString(
                ofCategory(spawned.events(), EventLogger.SUBAGENT_ERROR).getFirst().details()).getAsJsonObject();
        assertEquals(String.valueOf(run.id), details.get("run_id").getAsString());
        assertEquals(reason, details.get("reason").getAsString());
    }

    @Test
    void aSpawnWithNoParentConversationIsRefusedAndRecordsNoRun() throws Exception {
        var parent = createAgent("p-noconv", "spawn-provider", "test-model");
        commitAndReopen();

        assertEquals("Error: Could not resolve a parent conversation for agent 'p-noconv'.",
                invokeOnVirtualThread(parent.id, "{\"task\":\"orphan\"}"));
        JPA.em().clear();
        assertEquals(0, SubagentRun.count());
    }

    @Test
    void timeoutMarksRunTimeoutAndEmitsTimeoutEvent() throws Exception {
        // Block the LLM mock so AgentRunner.run sits past the runTimeoutSeconds
        // budget. Use a 1s timeout to keep the test fast.
        var llmGate = new CountDownLatch(1);
        startLlmServer(exchange -> {
            try { llmGate.await(15, TimeUnit.SECONDS); }
            catch (InterruptedException _) { Thread.currentThread().interrupt(); }
            var body = simpleResponse("late");
            LlmReplyFixture.send(exchange, body);
        });
        configureProvider();

        var parent = createAgent("p-timeout", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-timeout");
        commitAndReopen();

        try {
            var spawned = invokeCapturing(parent,
                    "{\"task\":\"slow task\",\"runTimeoutSeconds\":1}");
            var reply = spawned.reply();

            var parsed = JsonParser.parseString(reply).getAsJsonObject();
            assertEquals("TIMEOUT", parsed.get("status").getAsString(),
                    "1s budget vs blocked LLM must yield TIMEOUT, got reply=" + reply);
            assertTrue(parsed.get("error").getAsString().contains("idle budget"),
                    "the parent must be told which budget ran out: " + reply);

            var runId = Long.parseLong(parsed.get("run_id").getAsString());
            JPA.em().clear();
            SubagentRun run = SubagentRun.findById(runId);
            assertEquals(SubagentRun.Status.TIMEOUT, run.status);
            assertNotNull(run.endedAt);

            var timeoutEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_TIMEOUT);
            assertEquals(1, timeoutEvents.size(),
                    "TIMEOUT path must emit exactly one SUBAGENT_TIMEOUT event");
        } finally {
            llmGate.countDown(); // release the mock so the VT can finish
        }
    }

    @Test
    void depthLimitRefusesSpawnAndEmitsLimitEvent() throws Exception {
        // JCLAW-266: depth cap is read from Config row subagent.maxDepth via
        // ConfigService.getInt (default 1). A top-level Agent (parentAgent==null)
        // is at depth 0 and may spawn; its child is at depth 1 and may not.
        // We set the Config row explicitly so the test exercises the
        // DB-backed read path rather than relying on the in-code fallback.
        ConfigService.set(SubagentSpawnTool.DEPTH_LIMIT_KEY, "1");
        var root = createAgent("p-depth-root", "spawn-provider", "test-model");
        var child = createAgent("p-depth-child", "spawn-provider", "test-model");
        child.parentAgent = root;
        child.save();
        ConversationService.create(child, "web", "u-depth");

        commitAndReopen();

        var spawned = invokeCapturing(child, "{\"task\":\"nope\"}");
        var reply = spawned.reply();

        assertTrue(reply.startsWith("Subagent spawn refused: depth limit"),
                "depth refusal must surface plain-text error, got: " + reply);
        assertTrue(reply.contains("current depth: 1"),
                "refusal message must report the offending depth, got: " + reply);

        JPA.em().clear();
        assertEquals(0, SubagentRun.count(),
                "depth refusal must not insert a SubagentRun row");

        var limitEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_LIMIT_EXCEEDED);
        assertEquals(1, limitEvents.size(),
                "exactly one SUBAGENT_LIMIT_EXCEEDED event on depth refusal");
        assertTrue(limitEvents.getFirst().details().contains("depth limit"),
                "event details must include the depth-refusal reason");
    }

    @Test
    void breadthLimitRefusesSpawnAndEmitsLimitEvent() throws Exception {
        // JCLAW-266: breadth cap is read from Config row
        // subagent.maxChildrenPerParent via ConfigService.getInt (default 5).
        // Seed five RUNNING SubagentRun rows for the parent and verify the
        // sixth spawn attempt is refused. Sets the Config row explicitly so
        // the test exercises the DB-backed read path.
        ConfigService.set(SubagentSpawnTool.BREADTH_LIMIT_KEY, "5");
        var parent = createAgent("p-breadth", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-breadth");
        // Seed RUNNING rows. Each needs a distinct child Agent + Conversation
        // because of the not-null FKs; use cheap clones via AgentService.create.
        IntStream.range(0, 5).forEach(i -> {
            var childAgent = createAgent("p-breadth-c" + i, "spawn-provider", "test-model");
            childAgent.parentAgent = parent;
            childAgent.save();
            var childConv = ConversationService.create(childAgent,
                    SubagentSpawnTool.SUBAGENT_CHANNEL, null);
            childConv.parentConversation = parentConv;
            childConv.save();
            var run = new SubagentRun();
            run.parentAgent = parent;
            run.childAgent = childAgent;
            run.parentConversation = parentConv;
            run.childConversation = childConv;
            run.status = SubagentRun.Status.RUNNING;
            run.save();
        });

        commitAndReopen();

        var spawned = invokeCapturing(parent, "{\"task\":\"one too many\"}");
        var reply = spawned.reply();

        assertTrue(reply.startsWith("Subagent spawn refused: breadth limit"),
                "breadth refusal must surface plain-text error, got: " + reply);
        assertTrue(reply.contains("running children: 5"),
                "refusal message must report the running-children count, got: " + reply);

        JPA.em().clear();
        assertEquals(5, SubagentRun.count(),
                "breadth refusal must not insert a new SubagentRun row");

        var limitEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_LIMIT_EXCEEDED);
        assertEquals(1, limitEvents.size(),
                "exactly one SUBAGENT_LIMIT_EXCEEDED event on breadth refusal");
        assertTrue(limitEvents.getFirst().details().contains("breadth limit"),
                "event details must include the breadth-refusal reason");
    }

    @Test
    void modelOverridePersistedOnChildConversationNotChildAgent() throws Exception {
        // JCLAW-269: when the spawn args carry modelProvider + modelId, those
        // values land on the child Conversation override columns; the child
        // Agent row inherits the parent's defaults verbatim. The JCLAW-28 cost
        // dashboard reads COALESCE(c.modelProviderOverride, c.agent.modelProvider)
        // so this is what attributes spend to the actually-used model.
        startLlmServer(simpleResponse("Subagent reply: override path."));
        configureProviderWithTwoModels();

        var parent = createAgent("p-override", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-override");

        commitAndReopen();

        // A model override is main's to pick (JF-286); the custom parent stands in for main here.
        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"with override\",\"modelProvider\":\"spawn-provider\",\"modelId\":\"test-model-alt\"}", true);
        EventLogger.flush();

        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        assertEquals("COMPLETED", parsed.get("status").getAsString(),
                "override spawn should complete cleanly, got: " + reply);

        JPA.em().clear();
        var runId = Long.parseLong(parsed.get("run_id").getAsString());
        SubagentRun run = SubagentRun.findById(runId);
        assertNotNull(run);

        Conversation childConv = Conversation.findById(run.childConversation.id);
        assertEquals("spawn-provider", childConv.modelProviderOverride,
                "child Conversation must record the per-spawn provider override");
        assertEquals("test-model-alt", childConv.modelIdOverride,
                "child Conversation must record the per-spawn modelId override");

        // Child Agent inherits the parent's defaults — NOT the override.
        Agent childAgent = Agent.findById(run.childAgent.id);
        assertEquals("spawn-provider", childAgent.modelProvider,
                "child Agent provider must equal the parent's default");
        assertEquals("test-model", childAgent.modelId,
                "child Agent modelId must equal the parent's default, not the per-spawn override");
    }

    @Test
    void noModelOverrideLeavesChildConversationColumnsNull() throws Exception {
        // JCLAW-269 regression: when modelProvider / modelId aren't supplied,
        // the child Conversation override columns stay null and the child
        // Agent still inherits the parent's defaults. The cost dashboard's
        // COALESCE then falls through to the agent row.
        startLlmServer(simpleResponse("Subagent reply: no override."));
        configureProvider();

        var parent = createAgent("p-no-override", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-no-override");

        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id, "{\"task\":\"plain\"}");
        EventLogger.flush();

        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        assertEquals("COMPLETED", parsed.get("status").getAsString());

        JPA.em().clear();
        var runId = Long.parseLong(parsed.get("run_id").getAsString());
        SubagentRun run = SubagentRun.findById(runId);
        assertNotNull(run);

        Conversation childConv = Conversation.findById(run.childConversation.id);
        assertNull(childConv.modelProviderOverride,
                "no per-spawn override means modelProviderOverride stays null");
        assertNull(childConv.modelIdOverride,
                "no per-spawn override means modelIdOverride stays null");

        Agent childAgent = Agent.findById(run.childAgent.id);
        assertEquals("spawn-provider", childAgent.modelProvider);
        assertEquals("test-model", childAgent.modelId);
    }

    // ─── JCLAW-268: context modes (fresh vs inherit) ─────────────────────

    @Test
    void freshModeIsDefaultAndProducesEmptyChildHistoryAndNoUnion() throws Exception {
        // JCLAW-268 regression: omitting `context` defaults to "fresh". Verify:
        //   - SUBAGENT_SPAWN event records context="fresh"
        //   - child Conversation has no parent-context blob
        //   - child Agent's tool config still default-disables browser
        //     (i.e. NO union with the parent's enabled set was applied)
        startLlmServer(simpleResponse("Subagent reply: fresh."));
        configureProvider();

        var parent = createAgent("p-fresh", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-fresh");
        // Parent has browser explicitly enabled — this is what we DON'T want
        // the fresh-mode child to inherit. The default for non-main agents is
        // browser disabled (per AgentService.create).
        var parentBrowser = AgentToolConfig.findByAgentAndTool(parent, "browser");
        parentBrowser.enabled = true;
        parentBrowser.save();

        commitAndReopen();

        var spawned = invokeCapturing(parent, "{\"task\":\"plain\"}");
        var reply = spawned.reply();

        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        assertEquals("COMPLETED", parsed.get("status").getAsString());

        JPA.em().clear();
        var runId = Long.parseLong(parsed.get("run_id").getAsString());
        SubagentRun run = SubagentRun.findById(runId);
        Conversation childConv = Conversation.findById(run.childConversation.id);
        assertNull(childConv.parentContext,
                "fresh-mode (default) child must not have a parent-context blob");

        // Child Agent: browser stays disabled (no union applied).
        Agent child = Agent.findById(run.childAgent.id);
        var childBrowser = AgentToolConfig.findByAgentAndTool(child, "browser");
        assertNotNull(childBrowser);
        assertFalse(childBrowser.enabled,
                "fresh-mode child must keep AgentService.create's default-disabled browser row");

        var spawnEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_SPAWN);
        assertEquals(1, spawnEvents.size());
        assertTrue(spawnEvents.getFirst().details().contains("\"context\":\"fresh\""),
                "fresh-mode SPAWN must record context=\"fresh\"");
    }

    @Test
    void inheritModeStampsParentSummaryAndUnionsToolGrants() throws Exception {
        // JCLAW-268 happy path: context="inherit" with parent history present.
        //   - first LLM call is the summarize pass → returns canned summary
        //   - second LLM call is the child run → returns "Subagent reply"
        // Verify:
        //   - child Conversation.parentContext == canned summary
        //   - child Agent has browser enabled (UNION with parent's enabled set)
        //   - SUBAGENT_SPAWN event records context="inherit"
        //   - effective system prompt for the child contains the summary
        //     (via SessionCompactor.appendParentContextToPrompt, smoke-tested
        //     against the helper directly since intercepting AgentRunner's
        //     prompt assembly mid-flight is more invasive than necessary).
        var calls = new AtomicInteger(0);
        startLlmServer(exchange -> {
            int n = calls.incrementAndGet();
            String body = simpleResponse(n == 1 ? "Canned summary of parent turns." : "Subagent reply: inherited.");
            LlmReplyFixture.send(exchange, body);
        });
        configureProvider();

        var parent = createAgent("p-inherit", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-inherit");
        // Seed three prior turns so SessionCompactor.snapshotParentMessages
        // returns a non-empty list — summarization is otherwise skipped.
        ConversationService.appendUserMessage(parentConv, "first user message");
        ConversationService.appendAssistantMessage(parentConv, "first assistant reply", null);
        ConversationService.appendUserMessage(parentConv, "second user message");
        // Parent has browser explicitly enabled — child should pick this up
        // via the union grant.
        var parentBrowser = AgentToolConfig.findByAgentAndTool(parent, "browser");
        parentBrowser.enabled = true;
        parentBrowser.save();

        commitAndReopen();

        var spawned = invokeCapturing(parent,
                "{\"task\":\"continue work\",\"context\":\"inherit\"}");
        var reply = spawned.reply();

        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        assertEquals("COMPLETED", parsed.get("status").getAsString(),
                "inherit-mode happy path must complete cleanly, got: " + reply);

        JPA.em().clear();
        var runId = Long.parseLong(parsed.get("run_id").getAsString());
        SubagentRun run = SubagentRun.findById(runId);
        Conversation childConv = Conversation.findById(run.childConversation.id);

        assertEquals("Canned summary of parent turns.", childConv.parentContext,
                "child Conversation must carry the parent-context summary");

        // Smoke-test the system-prompt injection helper end-to-end. The
        // value AgentRunner re-injects each turn is what this returns.
        var injected = SessionCompactor.appendParentContextToPrompt("BASE", childConv);
        assertTrue(injected.contains(SessionCompactor.PARENT_CONTEXT_HEADER),
                "injection helper must emit the PARENT_CONTEXT_HEADER label");
        assertTrue(injected.contains("Canned summary of parent turns."),
                "injection helper must include the summary body");

        // Tool union: child has browser enabled now, NOT default-disabled.
        Agent child = Agent.findById(run.childAgent.id);
        var childBrowser = AgentToolConfig.findByAgentAndTool(child, "browser");
        assertNotNull(childBrowser);
        assertTrue(childBrowser.enabled,
                "inherit-mode child must have browser enabled (UNION with parent's enabled set)");

        var spawnEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_SPAWN);
        assertEquals(1, spawnEvents.size());
        assertTrue(spawnEvents.getFirst().details().contains("\"context\":\"inherit\""),
                "inherit-mode SPAWN must record context=\"inherit\"");

        var errorEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_ERROR);
        assertTrue(errorEvents.isEmpty(),
                "inherit-mode happy path must not emit SUBAGENT_ERROR");

        // Both calls were made (summarize + child run).
        assertEquals(2, calls.get(),
                "inherit mode must make two LLM calls: summarize + child run");
    }

    @Test
    void inheritModeDegradesToFreshWhenSummarizationFails() throws Exception {
        // JCLAW-268 failure path: summarize LLM call returns blank, which the
        // tool treats as "summary unusable" — null is returned from
        // summarizeParentForSubagent, the spawn proceeds (child runs with no
        // parent-context blob; tool union grant is also skipped — failure
        // should not silently broaden the child's tool surface). The summary
        // path emits SUBAGENT_ERROR; the child run terminates COMPLETED on
        // its own reply.
        //
        // We use the "blank response" failure rather than "5xx" because the
        // LlmProvider retry path (MAX_RETRIES=3 with 1s+2s+4s backoffs) makes
        // 5xx-driven failures cost up to 7s per test. Blank summary is the
        // semantically equivalent failure mode the tool also has to handle.
        var calls = new AtomicInteger(0);
        startLlmServer(exchange -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                // First call (summarize): return 400 so LlmProvider throws
                // an LlmException immediately (4xx is non-retryable per the
                // retry policy — 5xx would retry 3x with 1s+2s+4s backoffs
                // and slow the test by ~7s). The exception bubbles up
                // through the summarizer lambda and the tool catches it
                // as a summarization failure, emitting SUBAGENT_ERROR.
                exchange.sendResponseHeaders(400, 0);
                exchange.close();
                return;
            }
            String body = simpleResponse("Subagent reply: degraded.");
            LlmReplyFixture.send(exchange, body);
        });
        configureProvider();

        var parent = createAgent("p-degrade", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-degrade");
        // Need at least one prior turn so the summarize call is attempted at
        // all (snapshotParentMessages returns empty for a brand-new conv).
        ConversationService.appendUserMessage(parentConv, "some prior context");
        var parentBrowser = AgentToolConfig.findByAgentAndTool(parent, "browser");
        parentBrowser.enabled = true;
        parentBrowser.save();

        commitAndReopen();

        var spawned = invokeCapturing(parent,
                "{\"task\":\"continue\",\"context\":\"inherit\"}");
        var reply = spawned.reply();

        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        assertEquals("COMPLETED", parsed.get("status").getAsString(),
                "summarization failure must not prevent the child from running, got: " + reply);

        JPA.em().clear();
        var runId = Long.parseLong(parsed.get("run_id").getAsString());
        SubagentRun run = SubagentRun.findById(runId);
        Conversation childConv = Conversation.findById(run.childConversation.id);

        assertNull(childConv.parentContext,
                "summarization failure must leave child Conversation.parentContext null");

        // Failure also skips the tool union grant — failure-degraded spawn
        // must not silently broaden the child's tool surface.
        Agent child = Agent.findById(run.childAgent.id);
        var childBrowser = AgentToolConfig.findByAgentAndTool(child, "browser");
        assertNotNull(childBrowser);
        assertFalse(childBrowser.enabled,
                "summarization-degraded child must keep default-disabled browser");

        var errorEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_ERROR);
        assertEquals(1, errorEvents.size(),
                "exactly one SUBAGENT_ERROR event on summarization failure");
        assertTrue(errorEvents.getFirst().details().contains("Parent-context summarization failed"),
                "SUBAGENT_ERROR details must include the summarization-failure reason, got: "
                        + errorEvents.getFirst().details());

        // SPAWN event still records context="inherit" (the request was for
        // inherit; failure didn't rewrite the request).
        var spawnEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_SPAWN);
        assertEquals(1, spawnEvents.size());
        assertTrue(spawnEvents.getFirst().details().contains("\"context\":\"inherit\""));
    }

    @Test
    void inheritModeWithNoParentTurnsSkipsSummaryCleanly() throws Exception {
        // JCLAW-268: when the parent conversation has zero messages,
        // snapshotParentMessages returns empty and summarizeParentForSubagent
        // returns null — no LLM call made, no error, child spawns clean.
        startLlmServer(simpleResponse("Subagent reply: empty parent."));
        configureProvider();

        var parent = createAgent("p-empty", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-empty");
        // Deliberately NO appendUserMessage — parent conversation is empty.

        commitAndReopen();

        var spawned = invokeCapturing(parent,
                "{\"task\":\"first time\",\"context\":\"inherit\"}");
        var reply = spawned.reply();

        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        assertEquals("COMPLETED", parsed.get("status").getAsString(),
                "empty-parent inherit-mode must complete cleanly, got: " + reply);

        JPA.em().clear();
        var runId = Long.parseLong(parsed.get("run_id").getAsString());
        SubagentRun run = SubagentRun.findById(runId);
        Conversation childConv = Conversation.findById(run.childConversation.id);

        assertNull(childConv.parentContext,
                "no parent turns must leave child Conversation.parentContext null");

        // No SUBAGENT_ERROR — empty-parent is a clean-skip path, not a failure.
        var errorEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_ERROR);
        assertTrue(errorEvents.isEmpty(),
                "empty-parent inherit-mode must not emit SUBAGENT_ERROR");
    }

    @Test
    void invalidContextValueIsRejectedWithClearError() throws Exception {
        // Defensive: any context value other than "fresh" or "inherit" must
        // be rejected up-front rather than silently defaulting.
        startLlmServer(simpleResponse("never called"));
        configureProvider();
        var parent = createAgent("p-bad-ctx", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-bad-ctx");

        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"x\",\"context\":\"shared\"}");
        assertTrue(reply.startsWith("Error: 'context' must be one of"),
                "invalid context value must produce a plain-text rejection, got: " + reply);

        JPA.em().clear();
        assertEquals(0, SubagentRun.count(),
                "invalid-context rejection must not insert a SubagentRun row");
    }

    // ─── JCLAW-267: spawn modes (session vs inline) ──────────────────────

    @Test
    void inlineModeRunsInParentConversationAndStampsMessages() throws Exception {
        // JCLAW-267 happy path: mode="inline" reuses the parent Conversation
        // as the SubagentRun's child end (childConversation == parentConversation),
        // emits boundary-start and boundary-end Message rows in the parent
        // conversation carrying the SubagentRun id marker, and stamps every
        // Message AgentRunner persists during the child run with the same id
        // so the chat UI can fold them into a collapsible nested-turn block.
        startLlmServer(simpleResponse("Subagent reply: inline."));
        configureProvider();

        var parent = createAgent("p-inline", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-inline");

        commitAndReopen();

        var spawned = invokeCapturing(parent,
                "{\"task\":\"do inline work\",\"label\":\"inline-task\",\"mode\":\"inline\"}");
        var reply = spawned.reply();

        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        assertEquals("COMPLETED", parsed.get("status").getAsString(),
                "inline-mode happy path must complete cleanly, got: " + reply);
        assertEquals("Subagent reply: inline.", parsed.get("reply").getAsString());

        JPA.em().clear();
        var runId = Long.parseLong(parsed.get("run_id").getAsString());
        SubagentRun run = SubagentRun.findById(runId);
        assertNotNull(run);
        // Inline mode's structural invariant: child Conversation FK points at
        // the parent Conversation row, not a freshly-created sidebar row.
        assertEquals(parentConv.id, run.childConversation.id,
                "inline-mode child Conversation must equal the parent Conversation");
        assertEquals(parentConv.id, run.parentConversation.id);

        var spawnEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_SPAWN);
        assertEquals(1, spawnEvents.size());
        assertTrue(spawnEvents.getFirst().details().contains("\"mode\":\"inline\""),
                "inline-mode SPAWN must record mode=\"inline\", got: "
                        + spawnEvents.getFirst().details());
        var completeEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_COMPLETE);
        assertEquals(1, completeEvents.size());
        assertTrue(completeEvents.getFirst().details().contains("\"mode\":\"inline\""),
                "inline-mode COMPLETE must record mode=\"inline\"");

        // All messages persisted under the parent Conversation that belong to
        // the run must carry subagentRunId == runId. The list includes the
        // boundary-start marker, AgentRunner's appended user message (the
        // child's task), the assistant reply, and the boundary-end marker.
        var stamped = Message.find(
                "conversation = ?1 AND subagentRunId = ?2 ORDER BY createdAt ASC",
                Conversation.findById(parentConv.id), runId).fetch();
        assertFalse(stamped.isEmpty(),
                "inline-mode run must produce at least one Message stamped with subagentRunId");
        assertTrue(((Message) stamped.getFirst()).content.startsWith("Spawning subagent:"),
                "first stamped message must be the boundary-start marker, got: "
                        + ((Message) stamped.getFirst()).content);
        assertTrue(((Message) stamped.getLast()).content.startsWith("Subagent completed"),
                "last stamped message must be the boundary-end marker, got: "
                        + ((Message) stamped.getLast()).content);
        assertChildReplyStamped(stamped);
    }

    @Test
    void inlineModeReplyLandsWhenTheParentOwnsItsConversation() throws Exception {
        startLlmServer(simpleResponse("Subagent reply: inline."));
        configureProvider();

        var parent = createAgent("p-inline-owned", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-inline-owned");
        commitAndReopen();

        var gen = ConversationQueue.tryAcquireOwnership(parentConv.id,
                new QueuedMessage("go", "web", "u-inline-owned", parent), null);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, gen);
        try {
            var reply = invokeOnVirtualThread(parent.id,
                    "{\"task\":\"do inline work\",\"label\":\"inline-task\",\"mode\":\"inline\"}");
            var parsed = JsonParser.parseString(reply).getAsJsonObject();
            assertEquals("COMPLETED", parsed.get("status").getAsString(), reply);

            JPA.em().clear();
            var runId = Long.parseLong(parsed.get("run_id").getAsString());
            assertChildReplyStamped(Message.find("conversation = ?1 AND subagentRunId = ?2 ORDER BY createdAt ASC",
                    Conversation.findById(parentConv.id), runId).fetch());
        } finally {
            ConversationQueue.releaseOwnership(parentConv.id, gen);
        }
    }

    @Test
    void anInlineChildsReplyLeavesItsTelegramParentsTurnStoppable() throws Exception {
        startLlmServer(simpleResponse("Subagent reply: inline."));
        configureProvider();

        var parent = createAgent("p-inline-telegram", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "telegram", "u-inline-telegram");
        commitAndReopen();

        var gen = ConversationQueue.tryAcquireOwnership(parentConv.id,
                new ConversationQueue.QueuedMessage("go", "telegram", "u-inline-telegram", parent), null);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, gen);
        try {
            var reply = invokeOnVirtualThread(parent.id,
                    "{\"task\":\"do inline work\",\"label\":\"inline-task\",\"mode\":\"inline\"}");
            assertEquals("COMPLETED", JsonParser.parseString(reply).getAsJsonObject().get("status").getAsString(), reply);

            // The child's reply is not the parent's, which has yet to write its own (JF-263).
            assertEquals(ConversationQueue.OperatorStop.STOPPED,
                    ConversationQueue.stopOperatorTurn(parentConv.id, "telegram"));
        } finally {
            ConversationQueue.releaseOwnership(parentConv.id, gen);
        }
    }

    private static void assertChildReplyStamped(List<?> stamped) {
        assertTrue(stamped.stream().map(Message.class::cast).anyMatch(m ->
                        MessageRole.ASSISTANT.value.equals(m.role) && m.content != null
                                && m.content.contains("Subagent reply: inline.")),
                "the child's reply row lands stamped in the parent conversation");
    }

    @Test
    void invalidModeValueIsRejectedWithClearError() throws Exception {
        // Defensive: any mode value other than "session" or "inline" must be
        // rejected up-front rather than silently defaulting.
        var parent = createAgent("p-bad-mode", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-bad-mode");

        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"x\",\"mode\":\"detached\"}");
        assertTrue(reply.startsWith("Error: 'mode' must be one of"),
                "invalid mode value must produce a plain-text rejection, got: " + reply);

        JPA.em().clear();
        assertEquals(0, SubagentRun.count(),
                "invalid-mode rejection must not insert a SubagentRun row");
    }

    @Test
    void sessionModeUnchangedRegressionAfterInlineAddition() throws Exception {
        // Regression guard for JCLAW-267: omitting `mode` defaults to "session",
        // which keeps the JCLAW-265 behavior verbatim — fresh child Conversation
        // (distinct row), parent FK wired, no subagentRunId marker on any
        // message in the parent Conversation.
        startLlmServer(simpleResponse("Subagent reply: session default."));
        configureProvider();

        var parent = createAgent("p-session-default", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-session-default");

        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id, "{\"task\":\"go\"}");
        EventLogger.flush();

        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        assertEquals("COMPLETED", parsed.get("status").getAsString());

        JPA.em().clear();
        var runId = Long.parseLong(parsed.get("run_id").getAsString());
        SubagentRun run = SubagentRun.findById(runId);
        assertNotNull(run);
        assertNotEquals(parentConv.id, run.childConversation.id,
                "session-mode child Conversation must be a distinct row");

        // Parent Conversation has no stamped messages — the child runs in its
        // own conversation under session-mode.
        long stampedInParent = Message.count(
                "conversation = ?1 AND subagentRunId IS NOT NULL",
                Conversation.findById(parentConv.id));
        assertEquals(0, stampedInParent,
                "session-mode must not stamp any parent-Conversation messages");
    }

    @Test
    void limitsNotTriggeredAllowsSpawnNormally() throws Exception {
        // Regression guard for JCLAW-266: a top-level agent with no RUNNING
        // children must still spawn successfully (no false-positive refusal).
        startLlmServer(simpleResponse("Subagent reply: ok."));
        configureProvider();

        var parent = createAgent("p-ok", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-ok");

        commitAndReopen();

        var spawned = invokeCapturing(parent, "{\"task\":\"ok\"}");
        var reply = spawned.reply();

        assertFalse(reply.startsWith("Subagent spawn refused"),
                "happy path must not be refused, got: " + reply);
        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        assertEquals("COMPLETED", parsed.get("status").getAsString());

        var limitEvents = ofCategory(spawned.events(), EventLogger.SUBAGENT_LIMIT_EXCEEDED);
        assertTrue(limitEvents.isEmpty(),
                "no SUBAGENT_LIMIT_EXCEEDED event on the happy path");
    }

    // ─── JCLAW-270: async spawn via announce flow ────────────────────────

    @Test
    void asyncSpawnReturnsImmediatelyAndAnnouncesOnCompletion() throws Exception {
        // JCLAW-270 happy path: async=true returns {run_id, conversation_id,
        // status: RUNNING} immediately; the background VT runs AgentRunner.run,
        // posts a system-role announce Message into the parent Conversation
        // carrying messageKind=subagent_announce and the structured metadata
        // payload, updates the SubagentRun to COMPLETED, and emits
        // SUBAGENT_SPAWN (immediate) + SUBAGENT_COMPLETE (terminal).
        startLlmServer(simpleResponse("Subagent reply: async done."));
        configureProvider();

        var parent = createAgent("p-async-ok", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-async-ok");

        commitAndReopen();

        var runIdRef = new AtomicReference<Long>();
        var events = captureFor(parent.name, live -> {
            var reply = invokeOnVirtualThread(parent.id,
                    "{\"task\":\"async work\",\"label\":\"async-task\",\"async\":true}");

            var parsed = JsonParser.parseString(reply).getAsJsonObject();
            assertEquals("RUNNING", parsed.get("status").getAsString(),
                    "async spawn must return status=RUNNING immediately, got: " + reply);
            assertNotNull(parsed.get("run_id").getAsString());
            assertNotNull(parsed.get("conversation_id").getAsString());
            // Reply field is NOT in the async return — that's the announce's job.
            assertFalse(parsed.has("reply"),
                    "async return must not carry a 'reply' field — that arrives via the announce");

            runIdRef.set(Long.parseLong(parsed.get("run_id").getAsString()));

            // Await the background VT's terminal state. Poll for the COMPLETED
            // status; bounded by a generous 10s budget so a slow test runner
            // doesn't flake.
            awaitTerminalStatus(runIdRef.get(), SubagentRun.Status.COMPLETED, 10_000);
            // The async runner records COMPLETE after stamping the status awaited above.
            awaitEvents(live, EventLogger.SUBAGENT_COMPLETE, 1, 5_000);
        });
        var runId = runIdRef.get();

        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(runId);
        assertNotNull(run);
        assertEquals(SubagentRun.Status.COMPLETED, run.status);
        assertEquals("Subagent reply: async done.", run.outcome);
        assertNotNull(run.endedAt);

        // Announce Message landed in the PARENT Conversation with the
        // discriminator + payload.
        List<Message> announces = Message.find(
                "conversation = ?1 AND messageKind = ?2 ORDER BY createdAt ASC",
                Conversation.findById(parentConv.id), SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE).fetch();
        assertEquals(1, announces.size(),
                "exactly one announce Message must land in the parent conversation");
        var announce = announces.getFirst();
        assertEquals("system", announce.role,
                "announce Message must use SYSTEM role so it doesn't impersonate the LLM or trigger a response cycle");
        assertNotNull(announce.metadata, "announce Message must carry a structured metadata payload");
        var payload = JsonParser.parseString(announce.metadata).getAsJsonObject();
        assertEquals(runId, payload.get("runId").getAsLong());
        assertEquals("async-task", payload.get("label").getAsString());
        assertEquals("COMPLETED", payload.get("status").getAsString());
        assertEquals("Subagent reply: async done.", payload.get("reply").getAsString());
        assertEquals(run.childConversation.id, (Long) payload.get("childConversationId").getAsLong());

        var spawnEvents = ofCategory(events, EventLogger.SUBAGENT_SPAWN);
        assertEquals(1, spawnEvents.size(), "exactly one SUBAGENT_SPAWN event");
        var completeEvents = ofCategory(events, EventLogger.SUBAGENT_COMPLETE);
        assertEquals(1, completeEvents.size(), "exactly one SUBAGENT_COMPLETE event");
        var errorEvents = ofCategory(events, EventLogger.SUBAGENT_ERROR);
        assertTrue(errorEvents.isEmpty(),
                "async happy path must not emit SUBAGENT_ERROR");
    }

    @Test
    void asyncSpawnFailureAnnouncesError() throws Exception {
        // JCLAW-270 failure path: drive the runAsyncAndAnnounce VT body
        // directly with a bogus childAgentId so the IllegalStateException
        // ("Subagent rows vanished before AgentRunner.run") fires inside the
        // wrapped Future. The catch block must mark the SubagentRun FAILED,
        // post an announce Message with status=FAILED, and emit
        // SUBAGENT_ERROR. Calling the static helper directly avoids racing
        // the production VT (which would either win and produce COMPLETED
        // before we could clobber inputs, or hang the test).
        //
        // We still bootstrap a real SubagentRun row + parent Conversation so
        // the announce path has a real target to write into.
        var parent = createAgent("p-async-fail", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-async-fail");
        var childAgent = createAgent("p-async-fail-child", "spawn-provider", "test-model");
        childAgent.parentAgent = parent;
        childAgent.save();
        var childConv = ConversationService.create(childAgent,
                SubagentSpawnTool.SUBAGENT_CHANNEL, null);
        childConv.parentConversation = parentConv;
        childConv.save();
        var run = new SubagentRun();
        run.parentAgent = parent;
        run.childAgent = childAgent;
        run.parentConversation = parentConv;
        run.childConversation = childConv;
        run.status = SubagentRun.Status.RUNNING;
        run.save();
        var runId = run.id;
        var childConvId = childConv.id;
        var parentConvId = parentConv.id;
        var parentName = parent.name;

        commitAndReopen();

        // Use a deliberately non-existent childAgentId so the VT's
        // Agent.findById returns null and runAsyncAndAnnounce's wrapped
        // Future throws IllegalStateException. No delete required — the
        // bogus id bypasses the Hibernate cascade that previously fired
        // TransientPropertyValueException on AgentToolConfig flushes.
        long bogusChildAgentId = 999_999_999L;
        var events = EventLogger.captureForTest(() -> SubagentSpawnTool.runAsyncAndAnnounce(
                runId, bogusChildAgentId, childConvId, parentConvId,
                parentName, "session", "fresh", "will-fail",
                30, "async-fail-task"));

        JPA.em().clear();
        SubagentRun fresh = SubagentRun.findById(runId);
        assertNotNull(fresh);
        assertEquals(SubagentRun.Status.FAILED, fresh.status,
                "FAILED async spawn must stamp the audit row FAILED");
        assertNotNull(fresh.outcome, "FAILED run must record the error reason");

        List<Message> announces = Message.find(
                "conversation = ?1 AND messageKind = ?2",
                Conversation.findById(parentConvId),
                SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE).fetch();
        assertEquals(1, announces.size(),
                "FAILED async spawn must post an announce Message");
        var payload = JsonParser.parseString(((Message) announces.getFirst()).metadata).getAsJsonObject();
        assertEquals("FAILED", payload.get("status").getAsString());
        assertEquals(childConvId, (Long) payload.get("childConversationId").getAsLong());

        var errorEvents = ofCategory(events, EventLogger.SUBAGENT_ERROR).stream()
                .filter(e -> parentName.equals(e.agentId())).toList();
        assertEquals(1, errorEvents.size(),
                "FAILED async spawn must emit exactly one SUBAGENT_ERROR");
    }

    @Test
    void asyncSpawnTimeoutAnnouncesTimeout() throws Exception {
        // JCLAW-270 timeout path: long-running mock + short timeout. The VT's
        // Future.get(1s) trips, the announce records TIMEOUT, the SubagentRun
        // is stamped TIMEOUT, and SUBAGENT_TIMEOUT fires.
        var llmGate = new CountDownLatch(1);
        startLlmServer(exchange -> {
            try { llmGate.await(15, TimeUnit.SECONDS); }
            catch (InterruptedException _) { Thread.currentThread().interrupt(); }
            var body = simpleResponse("late");
            LlmReplyFixture.send(exchange, body);
        });
        configureProvider();

        var parent = createAgent("p-async-timeout", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-async-timeout");

        commitAndReopen();

        try {
            captureFor(parent.name, live -> {
                var reply = invokeOnVirtualThread(parent.id,
                        "{\"task\":\"slow\",\"async\":true,\"runTimeoutSeconds\":1}");
                var parsed = JsonParser.parseString(reply).getAsJsonObject();
                assertEquals("RUNNING", parsed.get("status").getAsString(), reply);
                var runId = Long.parseLong(parsed.get("run_id").getAsString());

                awaitTerminalStatus(runId, SubagentRun.Status.TIMEOUT, 10_000);

                JPA.em().clear();
                SubagentRun run = SubagentRun.findById(runId);
                assertEquals(SubagentRun.Status.TIMEOUT, run.status);
                assertNotNull(run.endedAt);

                var announces = awaitAnnounces(parentConv.id, 1, 5_000);
                assertEquals(1, announces.size(),
                        "TIMEOUT path must still post an announce");
                var payload = JsonParser.parseString(((Message) announces.getFirst()).metadata).getAsJsonObject();
                assertEquals("TIMEOUT", payload.get("status").getAsString());
                assertTrue(payload.get("reply").getAsString().contains("exceeded"),
                        "TIMEOUT reply must surface the budget-exceeded reason, got: " + payload.get("reply").getAsString());

                // Async timeout emits SUBAGENT_TIMEOUT AFTER stamping the run TIMEOUT
                // (which awaitTerminalStatus observed), so reading once can race the
                // emit and see zero. Await the event, scoped to this run's parent agent.
                var timeoutEvents = awaitEvents(live, EventLogger.SUBAGENT_TIMEOUT, 1, 5_000);
                assertEquals(1, timeoutEvents.size(),
                        "TIMEOUT path must emit exactly one SUBAGENT_TIMEOUT event");
            });
        } finally {
            llmGate.countDown();
        }
    }

    @Test
    void asyncWithInlineModeIsRejected() throws Exception {
        // JCLAW-270 design constraint: async + inline doesn't fit semantically
        // (inline embeds child messages mid-parent-transcript; returning
        // before the child finishes leaves a half-written nested block).
        // The tool rejects this combination up-front with a clear error and
        // does not insert a SubagentRun row.
        var parent = createAgent("p-async-inline", "spawn-provider", "test-model");
        ConversationService.create(parent, "web", "u-async-inline");

        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"x\",\"async\":true,\"mode\":\"inline\"}");
        assertTrue(reply.startsWith("Error: 'async' is only compatible with mode=\"session\""),
                "async+inline must produce a plain-text rejection, got: " + reply);

        JPA.em().clear();
        assertEquals(0, SubagentRun.count(),
                "async+inline rejection must not insert a SubagentRun row");
    }

    @Test
    void asyncReplyTruncationAt4000Chars() throws Exception {
        // JCLAW-270 truncation invariant: the announce Message's reply field
        // is hard-capped at 4000 characters with an ellipsis marker. The full
        // reply remains accessible via the announce card's "View full" link
        // to the child Conversation (which still has the untruncated final
        // Message persisted).
        var longReply = "x".repeat(5000);
        startLlmServer(simpleResponse(longReply));
        configureProvider();

        var parent = createAgent("p-async-truncate", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-async-truncate");

        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id,
                "{\"task\":\"big\",\"async\":true}");
        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        var runId = Long.parseLong(parsed.get("run_id").getAsString());

        awaitTerminalStatus(runId, SubagentRun.Status.COMPLETED, 10_000);

        var announces = awaitAnnounces(parentConv.id, 1, 5_000);
        assertEquals(1, announces.size());
        var payload = JsonParser.parseString(((Message) announces.getFirst()).metadata).getAsJsonObject();
        var announceReply = payload.get("reply").getAsString();
        assertEquals(4000, announceReply.length(),
                "truncated reply must be exactly 4000 chars, got: " + announceReply.length());
        assertTrue(announceReply.endsWith("..."),
                "truncated reply must end with the ellipsis marker");
        // JCLAW-1602: the plain text is what the model and the channel read, and a bare ellipsis
        // there reads as the whole reply.
        assertTrue(((Message) announces.getFirst()).content.endsWith(
                        "... [cut at 4000 characters; subagent run " + runId + "'s conversation has the full text]"),
                "the plain text must say it was cut and name the run holding the full text");

        // The child Conversation still carries the full reply on its
        // assistant Message — operator can click "View full" to see it.
        SubagentRun run = SubagentRun.findById(runId);
        var childMessages = Message.find(
                "conversation = ?1 AND role = ?2 ORDER BY createdAt DESC",
                Conversation.findById(run.childConversation.id), "assistant").fetch();
        assertFalse(childMessages.isEmpty(),
                "child conversation must have at least one assistant message");
        assertEquals(5000, ((Message) childMessages.getFirst()).content.length(),
                "child conversation's assistant message must retain the untruncated reply");
    }

    // ─── JCLAW-1604: background only where the owner reads the chat alone ───

    @Test
    void asyncInAGuestsPrivateChatRunsInTheForeground() throws Exception {
        startLlmServer(simpleResponse("Subagent reply: guest."));
        configureProvider();
        var parent = createAgent("p-1604-guest", "spawn-provider", "test-model");
        var conv = ConversationService.create(parent, "telegram", "16041");
        commitAndReopen();

        var parsed = JsonParser.parseString(invokeOnVirtualThreadInConversation(parent.id, conv.id,
                "{\"task\":\"go\",\"async\":true}", false)).getAsJsonObject();
        assertEquals("COMPLETED", parsed.get("status").getAsString(), "the child ran to the end before returning");
        assertEquals("Subagent reply: guest.", parsed.get("reply").getAsString());
        assertTrue(parsed.get("note").getAsString().startsWith("async ran in the foreground"));
        JPA.em().clear();
        assertEquals(0, Message.count("conversation.id = ?1 AND messageKind = ?2",
                conv.id, SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE), "no announce reaches the chat unedited");
    }

    @Test
    void asyncInAGroupRunsInTheForegroundEvenForTheOwner() throws Exception {
        startLlmServer(simpleResponse("Subagent reply: group."));
        configureProvider();
        var parent = createAgent("p-1604-group", "spawn-provider", "test-model");
        var conv = ConversationService.create(parent, "telegram", "-1001604");
        commitAndReopen();

        var parsed = JsonParser.parseString(invokeOnVirtualThreadInConversation(parent.id, conv.id,
                "{\"task\":\"go\",\"async\":true}", true)).getAsJsonObject();
        assertEquals("COMPLETED", parsed.get("status").getAsString(), "every member reads a group's replies");
        assertTrue(parsed.has("note"));
    }

    @Test
    void asyncInTheOwnersPrivateChatStaysInTheBackground() throws Exception {
        startLlmServer(simpleResponse("Subagent reply: owner."));
        configureProvider();
        var parent = createAgent("p-1604-owner", "spawn-provider", "test-model");
        var conv = ConversationService.create(parent, "telegram", "16043");
        commitAndReopen();

        var parsed = JsonParser.parseString(invokeOnVirtualThreadInConversation(parent.id, conv.id,
                "{\"task\":\"go\",\"async\":true}", true)).getAsJsonObject();
        assertEquals("RUNNING", parsed.get("status").getAsString());
        assertFalse(parsed.has("note"));
        awaitTerminalStatus(Long.parseLong(parsed.get("run_id").getAsString()), SubagentRun.Status.COMPLETED, 10_000);
        assertEquals(1, awaitAnnounces(conv.id, 1, 5_000).size(), "the owner's chat gets the announce");
    }

    // JF-1169: the announce thread inherits the spawning turn's tag, which counts for the parent's chat it wakes.
    @Test
    void anOwnersAsyncRunWakesTheirPrivateChatAsTheOwners() throws Exception {
        var offered = new CopyOnWriteArrayList<Set<String>>();
        startLlmServer(exchange -> {
            var body = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8)).getAsJsonObject();
            var tools = new TreeSet<String>();
            if (body.has("tools")) {
                for (var tool : body.getAsJsonArray("tools")) {
                    tools.add(tool.getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
                }
            }
            offered.add(tools);
            LlmReplyFixture.send(exchange, simpleResponse("Subagent reply: owner."));
        });
        configureProvider();
        ConfigService.set(BackgroundCompletion.WAKE_KEY, "true");
        var parent = createAgent("p-1169-owner", "spawn-provider", "test-model");
        var grant = new AgentToolConfig();
        grant.agent = parent;
        grant.toolName = JClawApiTool.TOOL_NAME;
        grant.enabled = true;
        grant.save();
        var conv = ConversationService.create(parent, "telegram", "11691");
        commitAndReopen();
        ToolRegistry.invalidateDisabledToolsCache(parent);
        try {
            var parsed = JsonParser.parseString(invokeOnVirtualThreadInConversation(parent.id, conv.id,
                    "{\"task\":\"go\",\"async\":true}", true)).getAsJsonObject();
            awaitTerminalStatus(Long.parseLong(parsed.get("run_id").getAsString()), SubagentRun.Status.COMPLETED, 10_000);
            AwaitFixture.await().atMost(Duration.ofSeconds(10))
                    .until(() -> offered.size() >= 2 && !ConversationQueue.isBusy(conv.id));
            assertEquals(2, offered.size(), "the child's call, then the parent's woken turn: " + offered);
            assertTrue(offered.get(1).contains(JClawApiTool.TOOL_NAME),
                    "the woken turn is offered the operator-only tool: " + offered.get(1));
        } finally {
            SeparateTx.run(() -> ConfigService.delete(BackgroundCompletion.WAKE_KEY));
        }
    }

    @Test
    void asyncAnnounceReachesTheModelAsTheAgentsOwnReply() throws Exception {
        // JCLAW-1602: the user saw the result arrive from the agent, so the agent's next turn
        // must be able to read it.
        startLlmServer(simpleResponse("Subagent reply: async."));
        configureProvider();

        var parent = createAgent("p-async-llm-filter", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-async-llm-filter");

        commitAndReopen();

        var reply = invokeOnVirtualThread(parent.id, "{\"task\":\"go\",\"async\":true}");
        var parsed = JsonParser.parseString(reply).getAsJsonObject();
        var runId = Long.parseLong(parsed.get("run_id").getAsString());
        awaitTerminalStatus(runId, SubagentRun.Status.COMPLETED, 10_000);
        var announces = awaitAnnounces(parentConv.id, 1, 5_000);
        assertEquals(1, announces.size(), "the announce must land before the model can read it");
        var announceText = announces.getFirst().content;
        assertFalse(announceText.contains("[cut at"), "a short reply carries no cut marker");

        JPA.em().clear();
        var conv = (Conversation) Conversation.findById(parentConv.id);
        var modelInput = Tx.run(() -> MessageHydrator.buildMessages("SP", conv).messages());
        assertTrue(modelInput.stream().anyMatch(m -> MessageRole.ASSISTANT.value.equals(m.role())
                        && announceText.equals(m.content())),
                "the announce reaches the model as an assistant message carrying its text");
    }

    // ─── JCLAW-291: cooperative cancellation ─────────────────────────────

    @Test
    void killFlipsCancelFlagAndStatusToKilled() {
        // JCLAW-291: register against a real RUNNING SubagentRun row, drive the registry's kill(), and verify the
        // cancel flag, the KILLED row with the operator reason and the canceled Future. No thread may be interrupted
        // (H2 closes its FileChannel); killDoesNotInterruptOrCloseAnyFileChannel checks that.
        var run = seedRunningRun("p-kill-flag", "c-kill-flag");

        var fut = new CompletableFuture<Void>();
        SubagentRegistry.register(run.id, fut);
        assertFalse(SubagentRegistry.isCancelled(run.id),
                "isCancelled must be false before kill");

        var result = SubagentRegistry.kill(run.id, "test reason");
        assertTrue(result.killed(), "kill must report success on a RUNNING row");
        assertEquals(SubagentRun.Status.KILLED, result.finalStatus());

        // JCLAW-291: kill flips the flag but does NOT remove the entry.
        // The active VT's finally block (unregister) is the canonical
        // cleanup path. Removing here would let AgentRunner's checkpoint
        // miss the flag and continue the round.
        assertTrue(SubagentRegistry.isActive(run.id),
                "kill must NOT remove the entry — unregister() in the VT body does that");
        assertTrue(SubagentRegistry.isCancelled(run.id),
                "isCancelled must return true after kill, so AgentRunner's checkpoint observes it");
        assertTrue(fut.isCancelled(),
                "registered Future must be canceled after kill");

        // Caller cleans up the entry as the VT body would.
        SubagentRegistry.unregister(run.id);
        assertFalse(SubagentRegistry.isActive(run.id),
                "after unregister, entry is gone");

        JPA.em().clear();
        var fresh = (SubagentRun) SubagentRun.findById(run.id);
        assertEquals(SubagentRun.Status.KILLED, fresh.status);
        assertNotNull(fresh.endedAt);
        assertEquals("test reason", fresh.outcome);
    }

    @Test
    void killDoesNotInterruptOrCloseAnyFileChannel() throws Exception {
        // JCLAW-291: the bug — Thread.interrupt() during a blocked NIO read
        // closes the underlying FileChannel. We can't repro the H2 corruption
        // in test mode (in-memory has no FileChannel), but we CAN repro the
        // upstream cause: a VT body that registers itself, parks in a sleep,
        // and observes whether its interrupt flag fired after a kill. With
        // the JCLAW-291 design, the kill is cooperative — the VT's interrupt
        // flag MUST stay clear.
        var run = seedRunningRun("p-no-int", "c-no-int");

        var fut = new CompletableFuture<Void>();
        var started = new CountDownLatch(1);
        var observedInterrupt = new AtomicBoolean(false);
        var exitCleanly = new CountDownLatch(1);
        var workerThread = new AtomicReference<Thread>();
        Thread.ofVirtual().name("test-no-interrupt-" + run.id).start(() -> {
            workerThread.set(Thread.currentThread());
            SubagentRegistry.register(run.id, fut);
            started.countDown();
            try {
                // Poll the cooperative flag instead of relying on interrupt.
                while (!SubagentRegistry.isCancelled(run.id)) {
                    // The child's interruptible park between flag checks, where an interrupting kill would show.
                    try { SimulatedDelay.of(20); }
                    catch (InterruptedException _) {
                        observedInterrupt.set(true);
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } finally {
                SubagentRegistry.unregister(run.id);
                exitCleanly.countDown();
            }
        });
        assertTrue(started.await(2, TimeUnit.SECONDS),
                "VT must register within 2s");

        // Fire the kill on a separate thread (mirroring the operator click).
        var killResult = SubagentRegistry.kill(run.id, "operator");
        assertTrue(killResult.killed(), "kill must succeed on the RUNNING row");

        // The VT must exit via the cooperative flag — NOT via an interrupt.
        // Give it a generous window to observe the flag (20ms poll cadence).
        assertTrue(exitCleanly.await(2, TimeUnit.SECONDS),
                "VT must exit cleanly after cancel flag is flipped");
        assertFalse(observedInterrupt.get(),
                "kill must NOT interrupt the carrier thread (H2 FileChannel close-on-interrupt regression)");
        var t = workerThread.get();
        assertNotNull(t);
        assertFalse(t.isInterrupted(),
                "carrier thread's interrupt flag must remain clear after kill");
    }

    @Test
    void aKilledRunStopsAtItsOwnCheckpointThoughItsRowAlreadyReadsKilled() {
        var run = seedRunningRun("p-ckpt", "c-ckpt");
        var childConv = run.childConversation;
        // Not registered yet: the checkpoint is a no-op.
        AgentRunner.checkSubagentCancel(childConv);
        SubagentRegistry.register(run.id, new CompletableFuture<Void>());
        try {
            var thrown = SubagentRegistry.callAsRun(run.id, () -> {
                AgentRunner.checkSubagentCancel(childConv);
                assertFalse(SubagentRegistry.isCancelled(run.id), "a running run is not stopped");

                assertTrue(SubagentRegistry.kill(run.id, "test").killed());
                assertEquals(SubagentRun.Status.KILLED,
                        SeparateTx.run(() -> ((SubagentRun) SubagentRun.findById(run.id)).status));
                return assertThrows(RunCancelledException.class,
                        () -> AgentRunner.checkSubagentCancel(childConv));
            });
            assertEquals(run.id, thrown.runId(), "exception carries the canceled run id");
        } finally {
            SubagentRegistry.unregister(run.id);
        }
    }

    @Test
    void runCancelledExceptionLeavesKilledRowIntactAndPostsNoAnnounce() {
        // JCLAW-291: simulate the runAsyncAndAnnounce VT raising
        // RunCancelledException (the runner's checkpoint observed the kill
        // flag). The catch must NOT overwrite the registry-stamped KILLED
        // status, NOT post an announce Message, NOT emit SUBAGENT_ERROR.
        var parent = createAgent("p-cancel-clean", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-cancel-clean");
        var child = createAgent("c-cancel-clean", "spawn-provider", "test-model");
        child.parentAgent = parent;
        child.save();
        var childConv = ConversationService.create(child, SubagentSpawnTool.SUBAGENT_CHANNEL, null);
        childConv.parentConversation = parentConv;
        childConv.save();

        // Seed a KILLED row as the kill primitive would have done.
        var killReason = "Killed by operator via admin page";
        var run = Tx.run(() -> {
            var r = new SubagentRun();
            r.parentAgent = parent;
            r.childAgent = child;
            r.parentConversation = parentConv;
            r.childConversation = childConv;
            r.status = SubagentRun.Status.KILLED;
            r.endedAt = Instant.now();
            r.outcome = killReason;
            r.save();
            return r;
        });

        commitAndReopen();

        // Injecting a RunCancelledException into runAsyncAndAnnounce is not easy, so this seeds the row KILLED and
        // runs the body with a failing setup (bogus childAgentId): its KILLED-row guard must keep status and reason
        // whatever the body does. A real kill covers the sync path's CancellationException branch in
        // killFlipsCancelFlagAndStatusToKilled.
        long bogusChildAgentId = 999_999_999L;
        SubagentSpawnTool.runAsyncAndAnnounce(
                run.id, bogusChildAgentId, childConv.id, parentConv.id,
                parent.name, "session", "fresh", "cancel-test",
                30, "task");
        EventLogger.flush();

        JPA.em().clear();
        var fresh = (SubagentRun) SubagentRun.findById(run.id);
        assertEquals(SubagentRun.Status.KILLED, fresh.status,
                "pre-existing KILLED status must NOT be overwritten by runAsyncAndAnnounce");
        assertEquals(killReason, fresh.outcome,
                "kill reason must survive a subsequent runAsyncAndAnnounce");
    }

    @Test
    void asyncSpawnFailureUnchangedByKillFix() {
        // JCLAW-291 regression check: the kill-fix must not affect the
        // normal failure path. A non-cancellation exception from the runner
        // VT still produces FAILED + announce + SUBAGENT_ERROR. This
        // duplicates asyncSpawnFailureAnnouncesError in spirit but lives
        // under the JCLAW-291 block so a future cleanup doesn't drop the
        // coverage alongside other cancel tests.
        var parent = createAgent("p-fail-regression", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-fail-regression");
        var childAgent = createAgent("c-fail-regression", "spawn-provider", "test-model");
        childAgent.parentAgent = parent;
        childAgent.save();
        var childConv = ConversationService.create(childAgent,
                SubagentSpawnTool.SUBAGENT_CHANNEL, null);
        childConv.parentConversation = parentConv;
        childConv.save();
        var run = new SubagentRun();
        run.parentAgent = parent;
        run.childAgent = childAgent;
        run.parentConversation = parentConv;
        run.childConversation = childConv;
        run.status = SubagentRun.Status.RUNNING;
        run.save();
        var runId = run.id;
        var childConvId = childConv.id;
        var parentConvId = parentConv.id;
        var parentName = parent.name;

        commitAndReopen();

        long bogusChildAgentId = 999_999_999L;
        var events = EventLogger.captureForTest(() -> SubagentSpawnTool.runAsyncAndAnnounce(
                runId, bogusChildAgentId, childConvId, parentConvId,
                parentName, "session", "fresh", "regression",
                30, "regression-task"));

        JPA.em().clear();
        SubagentRun fresh = SubagentRun.findById(runId);
        assertEquals(SubagentRun.Status.FAILED, fresh.status,
                "non-cancellation exception still produces FAILED");

        List<Message> announces = Message.find(
                "conversation = ?1 AND messageKind = ?2",
                Conversation.findById(parentConvId),
                SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE).fetch();
        assertEquals(1, announces.size(),
                "non-cancellation failure still posts announce");
        var errorEvents = ofCategory(events, EventLogger.SUBAGENT_ERROR).stream()
                .filter(e -> parentName.equals(e.agentId())).toList();
        assertEquals(1, errorEvents.size(),
                "non-cancellation failure still emits SUBAGENT_ERROR");
    }

    // ---- helpers ----

    private Agent createAgent(String name, String provider, String model) {
        var agent = AgentService.create(name, provider, model);
        agent.enabled = true;
        agent.save();
        return agent;
    }

    private void startLlmServer(HttpHandler handler) throws Exception {
        llmServer = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", handler);
        llmServer.start();
        port = llmServer.getAddress().getPort();
    }

    private void startLlmServer(String staticResponse) throws Exception {
        startLlmServer(exchange -> {
            LlmReplyFixture.send(exchange, staticResponse);
        });
    }

    private void configureProvider() {
        ConfigService.set("provider.spawn-provider.baseUrl", "http://127.0.0.1:" + port);
        ConfigService.set("provider.spawn-provider.apiKey", "sk-test");
        ConfigService.set("provider.spawn-provider.models",
                "[{\"id\":\"test-model\",\"name\":\"Test\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        ProviderRegistry.refresh();
    }

    /** Same provider, two models — exercises the per-spawn override resolution
     *  without standing up a second mock server. */
    private void configureProviderWithTwoModels() {
        ConfigService.set("provider.spawn-provider.baseUrl", "http://127.0.0.1:" + port);
        ConfigService.set("provider.spawn-provider.apiKey", "sk-test");
        ConfigService.set("provider.spawn-provider.models",
                "[{\"id\":\"test-model\",\"name\":\"Test\",\"contextWindow\":100000,\"maxTokens\":4096},"
                        + "{\"id\":\"test-model-alt\",\"name\":\"Test Alt\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        ProviderRegistry.refresh();
    }

    private static String simpleResponse(String content) {
        return """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":10,"completion_tokens":5}}""".formatted(
                content.replace("\"", "\\\""));
    }

    /** A web conversation updated a minute after now, so it stays the agent's most recently updated one. */
    private static Conversation createUpdatedLater(Agent agent, String peer) {
        var later = Clock.fixed(AppClock.now().plusSeconds(60), ZoneOffset.UTC);
        return AppClock.callWith(later, () -> ConversationService.create(agent, "web", peer));
    }

    /**
     * JCLAW-270: poll SubagentRun.status until it reaches the expected
     * terminal state, or fail the assertion when the deadline is exceeded.
     * Each poll runs in its own short Tx + em.clear so the read sees the
     * VT's committed terminal update rather than a stale snapshot.
     */
    private static void awaitTerminalStatus(Long runId, SubagentRun.Status expected, long timeoutMillis) {
        AwaitFixture.await().atMost(Duration.ofMillis(timeoutMillis)).untilAsserted(() -> {
            JPA.em().clear();
            var run = (SubagentRun) SubagentRun.findById(runId);
            assertEquals(expected, run != null ? run.status : null, "SubagentRun " + runId + "'s status");
        });
    }

    /** The announce commits in its own transaction after the terminal status, so a status wait alone can read before it. */
    private static List<Message> awaitAnnounces(Long parentConvId, int expected, long timeoutMillis) {
        return AwaitFixture.await().atMost(Duration.ofMillis(timeoutMillis))
                .until(() -> announces(parentConvId), seen -> seen.size() >= expected);
    }

    private static List<Message> announces(Long parentConvId) {
        JPA.em().clear();
        return Message.find("conversation = ?1 AND messageKind = ?2",
                Conversation.findById(parentConvId), SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE).fetch();
    }

    @FunctionalInterface
    private interface CaptureBody {
        void run(List<EventLogger.Captured> live) throws Exception;
    }

    /** Events any thread records for {@code agentName} while {@code body} runs: the tool logs off the test thread. */
    private static List<EventLogger.Captured> captureFor(String agentName, CaptureBody body)
            throws Exception {
        var error = new AtomicReference<Exception>();
        var events = EventLogger.captureMatchingForTest(e -> agentName.equals(e.agentId()), live -> {
            try {
                body.run(live);
            } catch (Exception e) {
                error.set(e);
            }
        });
        if (error.get() != null) throw error.get();
        return events;
    }

    private static SubagentRun onlyRunOf(Agent parent) {
        JPA.em().clear();
        List<SubagentRun> runs = SubagentRun.find("parentAgent.id = ?1", parent.id).fetch();
        assertEquals(1, runs.size());
        return runs.getFirst();
    }

    /** The categories of the subagent events {@code spawned} recorded, in order. */
    private static List<String> lifecycleOf(Spawned spawned) {
        return spawned.events().stream().map(EventLogger.Captured::category).filter(c -> c.startsWith("SUBAGENT_")).toList();
    }

    private static List<EventLogger.Captured> ofCategory(
            List<EventLogger.Captured> events, String category) {
        return events.stream().filter(e -> category.equals(e.category())).toList();
    }

    /**
     * Await {@code expected} events of {@code category} on a live capture. The async terminal
     * paths emit the terminal event AFTER stamping the run status, so one read can race the emit.
     */
    private static List<EventLogger.Captured> awaitEvents(
            List<EventLogger.Captured> live, String category, int expected, long timeoutMillis) {
        return AwaitFixture.await().atMost(Duration.ofMillis(timeoutMillis))
                .until(() -> ofCategory(live, category), rows -> rows.size() >= expected);
    }

    private static Long seedTaskRun(Agent agent) {
        return seedTaskRun(agent, null, null);
    }

    private static Long seedTaskRun(Agent agent, String pinnedProvider, String pinnedModelId) {
        return seedTaskRun(agent, pinnedProvider, pinnedModelId, null);
    }

    private static Long seedTaskRun(Agent agent, String pinnedProvider, String pinnedModelId, String enabledToolNames) {
        var task = new Task();
        task.modelProvider = pinnedProvider;
        task.modelId = pinnedModelId;
        task.enabledToolNames = enabledToolNames;
        task.agent = agent;
        task.name = "nightly-" + agent.name;
        task.type = Task.Type.IMMEDIATE;
        task.status = Status.RUNNING;
        task.nextRunAt = Instant.now();
        task.save();
        var run = new TaskRun();
        run.task = task;
        run.startedAt = Instant.now();
        run.save();
        return run.id;
    }

    /** {@link #invokeOnVirtualThread} as a task fire's tool dispatch binds it: the fire's origin and its run id. */
    private String spawnInTaskFire(Long parentAgentId, Long taskRunId, String origin, String argsJson) throws Exception {
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var parent = Tx.run(() -> (Agent) Agent.findById(parentAgentId));
                resultRef.set(DangerousActionGate.withFireOrigin(origin, taskRunId, () ->
                        ToolContext.withScope(null, taskRunId, () ->
                                new SubagentSpawnTool().execute(argsJson, parent))));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "subagent_spawn must complete within 30s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }

    private record Spawned(String reply, List<EventLogger.Captured> events) {}

    /** {@link #invokeOnVirtualThread}, capturing the events recorded for {@code agent} meanwhile. */
    private Spawned invokeCapturing(Agent agent, String argsJson) throws Exception {
        var reply = new AtomicReference<String>();
        var events = captureFor(agent.name, _ -> reply.set(invokeOnVirtualThread(agent.id, argsJson)));
        return new Spawned(reply.get(), events);
    }

    /** Commit pending parent setup rows so the VT-dispatched child run can
     *  observe them through its own transaction. */
    private static void commitAndReopen() {
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    /** Invoke SubagentSpawnTool.execute on a VT so AgentRunner.run inside the
     *  tool sees committed rows (the synchronous spawn re-enters a VT of its
     *  own for the child; that's fine — the outer VT exists only to give the
     *  whole tool body a fresh persistence context). */
    private String invokeOnVirtualThread(Long parentAgentId, String argsJson) throws Exception {
        return invokeOnVirtualThread(parentAgentId, argsJson, false);
    }

    /** {@code modelChoice} lets the custom parent name a model, as only main may (JF-286). */
    private String invokeOnVirtualThread(Long parentAgentId, String argsJson, boolean modelChoice) throws Exception {
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var parent = Tx.run(() -> (Agent) Agent.findById(parentAgentId));
                var tool = new SubagentSpawnTool();
                resultRef.set(modelChoice
                        ? SubagentSpawnTool.callWithModelChoiceForTest(() -> tool.execute(argsJson, parent))
                        : tool.execute(argsJson, parent));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "subagent_spawn must complete within 30s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }

    @Test
    void anInlineSpawnInAStoppedTurnStartsNoChildAndWritesNothing() throws Exception {
        var parent = createAgent("p-inline-stopped", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-inline-stopped");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var turn = new AtomicBoolean(true);
        ConversationQueue.tryAcquireOwnership(parentConv.id,
                new ConversationQueue.QueuedMessage("parent turn", "web", "u-inline-stopped", parent), turn);
        try {
            var result = spawnOffTransaction(parent.id, p -> ToolContext.withScope(parentConv.id, null, turn::get, turn,
                    () -> new SubagentSpawnTool().execute("{\"task\":\"look it up\",\"mode\":\"inline\"}", p)));

            assertTrue(result.contains("stopped before the subagent started"), result);
            JPA.em().clear();
            assertEquals(0, SubagentRun.count("parentAgent.id = ?1", parent.id), "no child run was started");
            assertEquals(0, Message.count("conversation.id = ?1 AND content LIKE ?2", parentConv.id, "Spawning subagent%"));
        } finally {
            ConversationQueue.releaseOwnership(parentConv.id);
        }
    }

    @Test
    void anInlineSpawnWhoseMarkerTheStopRefusesKillsItsRun() throws Exception {
        var parent = createAgent("p-inline-race", "spawn-provider", "test-model");
        var parentConv = ConversationService.create(parent, "web", "u-inline-race");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        var turn = new AtomicBoolean(true);
        ConversationQueue.tryAcquireOwnership(parentConv.id,
                new ConversationQueue.QueuedMessage("parent turn", "web", "u-inline-race", parent), turn);
        try {
            // The stop lands after the spawn's cancel check, so only the fenced marker write sees it.
            var result = spawnOffTransaction(parent.id, p -> ToolContext.withScope(parentConv.id, null, () -> false, turn,
                    () -> new SubagentSpawnTool().execute("{\"task\":\"look it up\",\"mode\":\"inline\"}", p)));

            assertTrue(result.contains("stopped before the subagent started"), result);
            JPA.em().clear();
            List<SubagentRun> runs = SubagentRun.find("parentAgent.id = ?1", parent.id).fetch();
            assertEquals(1, runs.size());
            assertEquals(SubagentRun.Status.KILLED, runs.getFirst().status);
            assertEquals(0, Message.count("conversation.id = ?1 AND content LIKE ?2", parentConv.id, "Spawning subagent%"));
        } finally {
            ConversationQueue.releaseOwnership(parentConv.id);
        }
    }

    /** Runs {@code spawn} on a thread holding no transaction, as every route that runs a turn does (JF-163). */
    private static String spawnOffTransaction(Long parentAgentId, Function<Agent, String> spawn)
            throws Exception {
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<RuntimeException>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                resultRef.set(spawn.apply(Tx.run(() -> (Agent) Agent.findById(parentAgentId))));
            } catch (RuntimeException e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "subagent_spawn must return within 30s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }
}
