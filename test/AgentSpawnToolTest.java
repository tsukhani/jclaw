import agents.ConversationSink;
import agents.DangerousActionGate;
import agents.ParallelToolExecutor;
import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ToolCall;
import llm.ProviderRegistry;
import models.Agent;
import models.AgentToolConfig;
import models.Conversation;
import models.Message;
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
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.LoadTestRunner;
import services.PersonaFileApprovals;
import services.Tx;
import tools.AgentSpawnTool;
import tools.ConfirmationRequestTool;
import tools.ConversationSendTool;
import tools.SubagentSpawnTool;
import utils.CircuitBreakers;
import utils.GsonHolder;
import utils.LatencyTrace;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * JF-164: {@code agent_spawn} hands a task to another of the operator's agents, which runs as itself in a conversation
 * of its own and answers through {@code subagent_spawn}'s pipeline. The model is a stub routed by the task each
 * conversation was given; each test reads what that stub was offered and what the caller got back.
 */
class AgentSpawnToolTest extends TransactionalUnitTest {

    private static final String MODEL = "agent-spawn-model";
    private static final String STATIC_DESCRIPTION = """
            Hand a task to another agent on this instance and wait for its reply. The agent works in its own \
            conversation and sees only the task you write, so include everything it needs. Its reply is that \
            agent's own output: check it before relying on it. A file it saves stays in its own workspace: link it \
            as files_url followed by the file's path, using the files_url in the result. To run a helper copy of \
            yourself, use subagent_spawn instead.

            Agents you can hand work to:
            """;

    private HttpServer llmServer;
    private ExecutorService llmThreads;
    private String provider;
    /** What the stub model does in a conversation whose task contains a script's marker. */
    private final List<Script> scripts = new CopyOnWriteArrayList<>();
    /** Each model call: the marker of the conversation it served, and the tools it was offered. */
    private final List<Request> requests = new CopyOnWriteArrayList<>();

    private record Script(String marker, String toolName, Map<String, Object> toolArgs, String reply) {
        static Script replies(String marker, String reply) {
            return new Script(marker, null, Map.of(), reply);
        }
    }

    private record Request(String marker, Set<String> tools) {}

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.canonicalForTest();
        Fixtures.deleteDatabase();
        EventLogger.clear();
        provider = "agent-spawn-" + UUID.randomUUID().toString().substring(0, 8);
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // A callee's model call is answered while its caller's call is still open.
        llmThreads = Executors.newVirtualThreadPerTaskExecutor();
        llmServer.setExecutor(llmThreads);
        llmServer.createContext("/chat/completions", this::answer);
        llmServer.start();
        var baseUrl = "http://127.0.0.1:" + llmServer.getAddress().getPort();
        SeparateTx.run(() -> {
            ConfigService.set("provider." + provider + ".baseUrl", baseUrl);
            ConfigService.set("provider." + provider + ".apiKey", "sk-test");
            ConfigService.set("provider." + provider + ".models",
                    "[{\"id\":\"" + MODEL + "\",\"name\":\"Spawn\",\"contextWindow\":100000,\"maxTokens\":4096}]");
            return null;
        });
        // refresh() returns at once while another thread's refresh runs, and that one may predate this commit.
        AwaitFixture.await().untilAsserted(() -> {
            if (ProviderRegistry.get(provider) == null) ProviderRegistry.refresh();
            assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        });
    }

    @AfterEach
    void tearDown() {
        llmServer.stop(0);
        llmThreads.shutdownNow();
        SeparateTx.run(() -> {
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + provider + suffix);
            }
            return null;
        });
        ProviderRegistry.refresh();
        CircuitBreakers.remove(LlmResilience.breakerName(provider));
        EventLogger.clear();
        ToolRegistryFixture.release();
    }

    // ── main hands work to a specialist ──

    @Test
    void mainHandsATaskToASpecialistThatHoldsAToolMainHasDisabled() throws Exception {
        var main = createAgent("main");
        setTool(main, "generate_video", false);
        var videoMaker = createAgent("video-maker");
        setTool(videoMaker, "generate_video", true);
        var web = ConversationService.create(main, "web", "u-main");
        commitAndReopen();
        scripts.add(Script.replies("Make the launch clip.", "CLIP_READY"));

        var result = handOff(main.id, web.id, false, "{\"agent\":\"video-maker\",\"task\":\"Make the launch clip.\"}");

        JPA.em().clear();
        SubagentRun run = SubagentRun.find("childAgent.id = ?1", videoMaker.id).first();
        assertNotNull(run, result);
        assertEquals(expectedResult(run, "CLIP_READY", videoMaker), result);
        assertEquals(1, requests.size(), requests.toString());
        assertTrue(requests.getFirst().tools().contains("generate_video"),
                "the callee is offered its own tools: " + requests.getFirst().tools());
        assertEquals(main.id, run.parentAgent.id);
        assertEquals(web.id, run.parentConversation.id);
        assertNotEquals(web.id, run.childConversation.id, "the callee works in a conversation of its own");
        Conversation calleeConv = Conversation.findById(run.childConversation.id);
        assertEquals("web", calleeConv.channelType, "the callee's conversation takes the caller's channel");
        assertEquals(SubagentRun.Status.COMPLETED, run.status);
        Agent callee = Agent.findById(videoMaker.id);
        assertNull(callee.parentAgent, "the callee stays a top-level agent");
        ToolRegistry.invalidateDisabledToolsCache(callee);
        assertFalse(ToolRegistry.loadDisabledTools(callee).contains("generate_video"),
                "the caller's deny rows are never copied onto the callee");
    }

    @Test
    void aCalleeRunsOnItsOwnModelNotTheCallersOverride() throws Exception {
        var main = createAgent("main");
        var writer = createAgent("writer");
        var web = ConversationService.create(main, "web", "u-model");
        web.modelProviderOverride = provider;
        web.modelIdOverride = "some-other-model";
        web.save();
        commitAndReopen();
        scripts.add(Script.replies("Write the blurb.", "BLURB"));

        handOff(main.id, web.id, false, "{\"agent\":\"writer\",\"task\":\"Write the blurb.\"}");

        JPA.em().clear();
        SubagentRun run = SubagentRun.find("childAgent.id = ?1", writer.id).first();
        Conversation calleeConv = Conversation.findById(run.childConversation.id);
        assertNull(calleeConv.modelProviderOverride);
        assertNull(calleeConv.modelIdOverride);
    }

    // JF-1221: the callee's chat takes the caller's channel and peer, which key the callee's own chat there too.
    @Test
    void theCalleesHandOffChatIsNotTheChatItsOwnMessagesOnThatChannelAndPeerFind() throws Exception {
        var main = createAgent("main");
        var researcher = createAgent("researcher");
        var ownerDm = ConversationService.create(main, "telegram", "4242");
        commitAndReopen();
        scripts.add(Script.replies("Look it up.", "LOOKED_UP"));

        handOff(main.id, ownerDm.id, true, "{\"agent\":\"researcher\",\"task\":\"Look it up.\"}");

        JPA.em().clear();
        SubagentRun run = SubagentRun.find("childAgent.id = ?1", researcher.id).first();
        Conversation handOffChat = Conversation.findById(run.childConversation.id);
        assertEquals(List.of("telegram", "4242", ownerDm.id), List.of(handOffChat.channelType, handOffChat.peerId,
                handOffChat.parentConversation.id), "the hand-off chat shares the callee's key, under the caller's chat");
        Agent callee = Agent.findById(researcher.id);
        assertNull(ConversationService.find(callee, "telegram", "4242"), "a refused command finds no chat of the callee's");
        var created = ConversationService.findOrCreate(callee, "telegram", "4242");
        assertNotEquals(handOffChat.id, created.id, "the callee's own message starts a chat of its own");
        assertNull(created.parentConversation, "a chat of the callee's own is top-level");
    }

    // ── depth and the hand-off budget ──

    @Test
    void aChainOfSpecialistsPassesEachReplyUpAtTheDefaultDepthLimit() throws Exception {
        var main = createAgent("main");
        var a = createAgent("researcher");
        var b = createAgent("analyst");
        var c = createAgent("auditor");
        var web = ConversationService.create(main, "web", "u-chain");
        commitAndReopen();
        scripts.add(new Script("Research the market.", "agent_spawn",
                Map.of("agent", "analyst", "task", "Analyze the figures."), "researcher saw: "));
        scripts.add(new Script("Analyze the figures.", "agent_spawn",
                Map.of("agent", "auditor", "task", "Audit the numbers."), "analyst saw: "));
        scripts.add(Script.replies("Audit the numbers.", "AUDITED"));

        var result = withConfig(SubagentSpawnTool.DEPTH_LIMIT_KEY, "1",
                () -> handOff(main.id, web.id, false, "{\"agent\":\"researcher\",\"task\":\"Research the market.\"}"));

        JPA.em().clear();
        SubagentRun toA = SubagentRun.find("childAgent.id = ?1", a.id).first();
        SubagentRun toB = SubagentRun.find("childAgent.id = ?1", b.id).first();
        SubagentRun toC = SubagentRun.find("childAgent.id = ?1", c.id).first();
        assertNotNull(toC, "the analyst handed off to the auditor: " + result);
        assertEquals(a.id, toB.parentAgent.id);
        assertEquals(toA.childConversation.id, toB.parentConversation.id);
        assertEquals(toB.childConversation.id, toC.parentConversation.id);
        var cResult = expectedResult(toC, "AUDITED", c);
        var bResult = expectedResult(toB, "analyst saw: " + cResult, b);
        assertEquals(expectedResult(toA, "researcher saw: " + bResult, a), result);
    }

    @Test
    void aChainMayHandWorkBackToAnAgentAlreadyInIt() throws Exception {
        var main = createAgent("main");
        var legal = createAgent("legal");
        var finance = createAgent("finance");
        var web = ConversationService.create(main, "web", "u-revisit");
        commitAndReopen();
        scripts.add(new Script("Review the contract.", "agent_spawn",
                Map.of("agent", "finance", "task", "Price the deal."), "legal saw: "));
        scripts.add(new Script("Price the deal.", "agent_spawn",
                Map.of("agent", "legal", "task", "Confirm clause 4."), "finance saw: "));
        scripts.add(Script.replies("Confirm clause 4.", "CLAUSE_4_CONFIRMED"));

        var result = handOff(main.id, web.id, false, "{\"agent\":\"legal\",\"task\":\"Review the contract.\"}");

        JPA.em().clear();
        List<SubagentRun> toLegal = SubagentRun.find("childAgent.id = ?1 ORDER BY id", legal.id).fetch();
        SubagentRun toFinance = SubagentRun.find("childAgent.id = ?1", finance.id).first();
        assertEquals(2, toLegal.size(), "legal was handed work twice: " + result);
        var confirm = toLegal.get(1);
        assertEquals(finance.id, confirm.parentAgent.id);
        assertNotEquals(toLegal.getFirst().childConversation.id, confirm.childConversation.id,
                "the second visit runs in a conversation of its own");
        var confirmResult = expectedResult(confirm, "CLAUSE_4_CONFIRMED", legal);
        var financeResult = expectedResult(toFinance, "finance saw: " + confirmResult, finance);
        assertEquals(expectedResult(toLegal.getFirst(), "legal saw: " + financeResult, legal), result);
    }

    @Test
    void agentsHandingWorkBackAndForthStopAtTheHandOffBudget() throws Exception {
        var main = createAgent("main");
        var a = createAgent("ping");
        var b = createAgent("pong");
        var web = ConversationService.create(main, "web", "u-ping-pong");
        commitAndReopen();
        scripts.add(new Script("Ping.", "agent_spawn", Map.of("agent", "pong", "task", "Pong."), "ping saw: "));
        scripts.add(new Script("Pong.", "agent_spawn", Map.of("agent", "ping", "task", "Ping."), "pong saw: "));

        var result = withConfig(AgentSpawnTool.MAX_HAND_OFFS_KEY, "3",
                () -> handOff(main.id, web.id, false, "{\"agent\":\"ping\",\"task\":\"Ping.\"}"));

        JPA.em().clear();
        List<SubagentRun> toA = SubagentRun.find("childAgent.id = ?1 ORDER BY id", a.id).fetch();
        SubagentRun toB = SubagentRun.find("childAgent.id = ?1", b.id).first();
        assertEquals(2, toA.size(), result);
        assertEquals(3, SubagentRun.count(), "three hand-offs, and the fourth refused: " + result);
        var innermost = expectedResult(toA.get(1),
                "ping saw: Agent hand-off refused: hand-off limit 3 reached (hand-offs so far: 3). Reply with what you have.",
                a);
        var bResult = expectedResult(toB, "pong saw: " + innermost, b);
        assertEquals(expectedResult(toA.getFirst(), "ping saw: " + bResult, a), result);
    }

    @Test
    void everyHandOffUnderOneTurnDrawsFromTheSameBudget() throws Exception {
        var main = createAgent("main");
        var a = createAgent("researcher");
        var b = createAgent("analyst");
        var c = createAgent("writer");
        var d = createAgent("editor");
        var web = ConversationService.create(main, "web", "u-turn-budget");
        commitAndReopen();
        scripts.add(new Script("Research the market.", "agent_spawn",
                Map.of("agent", "analyst", "task", "Analyze the figures."), "researcher saw: "));
        scripts.add(Script.replies("Analyze the figures.", "FIGURES_ANALYZED"));
        scripts.add(new Script("Write the summary.", "agent_spawn",
                Map.of("agent", "editor", "task", "Edit the summary."), "writer saw: "));
        scripts.add(Script.replies("Edit the summary.", "EDITED"));

        var results = withConfig(AgentSpawnTool.MAX_HAND_OFFS_KEY, "3", () -> inOneTurn(main.id, web.id,
                "{\"agent\":\"researcher\",\"task\":\"Research the market.\"}",
                "{\"agent\":\"writer\",\"task\":\"Write the summary.\"}"));

        JPA.em().clear();
        SubagentRun toA = SubagentRun.find("childAgent.id = ?1", a.id).first();
        SubagentRun toB = SubagentRun.find("childAgent.id = ?1", b.id).first();
        SubagentRun toC = SubagentRun.find("childAgent.id = ?1", c.id).first();
        assertEquals(List.of(
                expectedResult(toA, "researcher saw: " + expectedResult(toB, "FIGURES_ANALYZED", b), a),
                expectedResult(toC, "writer saw: Agent hand-off refused: hand-off limit 3 reached (hand-offs so far: 3)."
                        + " Reply with what you have.", c)),
                results, "main's second chain started with the first chain's two hand-offs already counted");
        assertEquals(0, SubagentRun.count("childAgent.id = ?1", d.id), "no run for the refused hand-off");
    }

    @Test
    void theLastHandOffTheBudgetAllowsRunsAndTheNextIsRefusedAndLogged() throws Exception {
        var main = createAgent("main");
        var a = createAgent("researcher");
        var web = ConversationService.create(main, "web", "u-budget-edge");
        commitAndReopen();
        scripts.add(Script.replies("Look it up.", "LOOKED_UP"));
        var caller = (Agent) Agent.findById(main.id);
        var call = "{\"agent\":\"researcher\",\"task\":\"Look it up.\"}";
        var trace = LatencyTrace.forTurn("web", null);

        trace.handOffs().set(AgentSpawnTool.DEFAULT_MAX_HAND_OFFS - 1);
        var last = onVirtualThread(() -> {
            try (var _ = LatencyTrace.bind(trace)) {
                return ToolContext.withConversation(web.id, () -> new AgentSpawnTool().execute(call, caller));
            }
        });
        var refused = new AtomicReference<String>();
        var events = EventLogger.captureForTest(() -> {
            try (var _ = LatencyTrace.bind(trace)) {
                refused.set(ToolContext.withConversation(web.id, () -> new AgentSpawnTool().execute(call, caller)));
            }
        });

        JPA.em().clear();
        SubagentRun run = SubagentRun.find("childAgent.id = ?1", a.id).first();
        assertEquals(expectedResult(run, "LOOKED_UP", a), last);
        assertEquals("Agent hand-off refused: hand-off limit 10 reached (hand-offs so far: 10). Reply with what you have.",
                refused.get());
        assertEquals(1, SubagentRun.count(), "the refused hand-off wrote no run");
        var limits = events.stream().filter(e -> EventLogger.SUBAGENT_LIMIT_EXCEEDED.equals(e.category())).toList();
        assertEquals(1, limits.size(), events.toString());
        assertEquals("hand-off limit 10 reached (hand-offs so far: 10).",
                JsonParser.parseString(limits.getFirst().details()).getAsJsonObject().get("reason").getAsString());
    }

    @Test
    void aCalleeSpawnsItsOwnSubagentAtTheDefaultDepthLimit() throws Exception {
        var main = createAgent("main");
        var a = createAgent("researcher");
        var web = ConversationService.create(main, "web", "u-callee-spawn");
        commitAndReopen();
        scripts.add(new Script("Research the market.", "subagent_spawn",
                Map.of("task", "Collect the raw figures."), "researcher saw: "));
        scripts.add(Script.replies("Collect the raw figures.", "RAW"));

        var result = withConfig(SubagentSpawnTool.DEPTH_LIMIT_KEY, "1",
                () -> handOff(main.id, web.id, false, "{\"agent\":\"researcher\",\"task\":\"Research the market.\"}"));

        JPA.em().clear();
        SubagentRun toA = SubagentRun.find("childAgent.id = ?1", a.id).first();
        SubagentRun toClone = SubagentRun.find("parentAgent.id = ?1", a.id).first();
        assertNotNull(toClone, "the callee spawned a subagent: " + result);
        assertEquals(a.id, toClone.childAgent.parentAgent.id, "the subagent is a helper copy of the callee");
        assertEquals(expectedResult(toA, "researcher saw: " + expectedSpawnResult(toClone, "RAW"), a), result);
        var calleeTools = requestFor("Research the market.").tools();
        var subagentTools = requestFor("Collect the raw figures.").tools();
        assertTrue(calleeTools.contains("agent_spawn"), "the callee may hand work on: " + calleeTools);
        assertFalse(subagentTools.contains("agent_spawn"), "its subagent may not: " + subagentTools);
    }

    @Test
    void aCalleesBatchSubagentsSitOneLevelBelowIt() throws Exception {
        var main = createAgent("main");
        var a = createAgent("researcher");
        var web = ConversationService.create(main, "web", "u-batch-depth");
        commitAndReopen();
        scripts.add(new Script("Research the market.", "subagent_spawn",
                Map.of("tasks", List.of("Clone the work.")), "researcher saw: "));
        scripts.add(new Script("Clone the work.", "subagent_spawn", Map.of("task", "Go deeper."), "clone saw: "));
        scripts.add(Script.replies("Go deeper.", "DEEPER"));

        var outcome = withConfig(SubagentSpawnTool.DEPTH_LIMIT_KEY, "1", () -> {
            handOff(main.id, web.id, false, "{\"agent\":\"researcher\",\"task\":\"Research the market.\"}");
            return awaitCloneOutcome(a.id);
        });

        assertEquals("clone saw: Subagent spawn refused: depth limit 1 exceeded (current depth: 1).", outcome);
        JPA.em().clear();
        SubagentRun clone = SubagentRun.find("parentAgent.id = ?1", a.id).first();
        assertEquals(0, SubagentRun.count("parentAgent.id = ?1", clone.childAgent.id), "the clone spawned nothing");
    }

    @Test
    void aSubagentIsNeverOfferedAgentSpawnAndItsDirectCallIsRefused() throws Exception {
        var main = createAgent("main");
        createAgent("researcher");
        // createAgent grants agent_spawn, so this subagent holds a grant and must still never get the tool.
        var clone = createAgent("main-sub-1");
        clone.parentAgent = main;
        clone.save();
        var conv = ConversationService.create(clone, "web", "u-subagent");
        commitAndReopen();
        var cloneAgent = (Agent) Agent.findById(clone.id);
        ToolRegistry.invalidateDisabledToolsCache(cloneAgent);

        var offered = ToolRegistry.getToolDefsForAgent(cloneAgent).stream().map(d -> d.function().name()).toList();

        assertFalse(offered.contains(AgentSpawnTool.TOOL_NAME), "not even a grant offers it: " + offered);
        assertTrue(offered.contains("subagent_spawn"), offered.toString());
        assertEquals("Error: a subagent cannot hand work to another agent. Return what you have to the agent that "
                + "spawned you.", handOff(clone.id, conv.id, false, "{\"agent\":\"researcher\",\"task\":\"x\"}"));
        assertNoRuns();
    }

    // ── who may be reached ──

    @Test
    void namingTheMainAgentIsRefusedWhateverItsCase() throws Exception {
        var main = createAgent("main");
        var a = createAgent("researcher");
        var conv = ConversationService.create(a, "web", "u-names-main");
        var mainConv = ConversationService.create(main, "web", "u-main-self");
        commitAndReopen();

        assertEquals("Error: agent_spawn cannot hand work to the main agent.",
                handOff(a.id, conv.id, false, "{\"agent\":\"main\",\"task\":\"x\"}"));
        assertEquals("Error: agent_spawn cannot hand work to the main agent.",
                handOff(a.id, conv.id, false, "{\"agent\":\"Main\",\"task\":\"x\"}"));
        assertEquals("Error: agent_spawn cannot hand work to the main agent.",
                handOff(main.id, mainConv.id, false,
                        "{\"agent\":\"main\",\"task\":\"x\"}"));
        assertNoRuns();
    }

    @Test
    void namingAnAgentJclawRunsForItselfIsRefused() throws Exception {
        var main = createAgent("main");
        for (var name : List.of(Agent.EVALTEST_AGENT_NAME, LoadTestRunner.LOADTEST_AGENT_NAME,
                LoadTestRunner.LOADTEST_TOOLS_AGENT_NAME)) {
            createAgent(name);
        }
        var conv = ConversationService.create(main, "web", "u-internal");
        commitAndReopen();

        for (var name : List.of(Agent.EVALTEST_AGENT_NAME, LoadTestRunner.LOADTEST_AGENT_NAME,
                LoadTestRunner.LOADTEST_TOOLS_AGENT_NAME)) {
            assertEquals("Error: agent_spawn cannot hand work to '" + name + "', an agent JClaw runs for itself.",
                    handOff(main.id, conv.id, false, "{\"agent\":\"" + name + "\",\"task\":\"x\"}"));
        }
        assertNoRuns();
    }

    @Test
    void namingItselfIsRefusedPointingAtSubagentSpawn() throws Exception {
        var a = createAgent("researcher");
        var conv = ConversationService.create(a, "web", "u-self");
        commitAndReopen();

        assertEquals("Error: 'researcher' is the calling agent. To run a helper copy of yourself, use subagent_spawn.",
                handOff(a.id, conv.id, false, "{\"agent\":\"researcher\",\"task\":\"x\"}"));
        assertNoRuns();
    }

    @Test
    void namingAnUnknownAgentOrASpawnedCloneIsRefused() throws Exception {
        var main = createAgent("main");
        var clone = createAgent("main-sub-1");
        clone.parentAgent = main;
        clone.save();
        var conv = ConversationService.create(main, "web", "u-unknown");
        commitAndReopen();

        assertEquals("Error: no agent named 'ghost' can take this task. Choose one of the agents listed in this "
                + "tool's description.", handOff(main.id, conv.id, false, "{\"agent\":\"ghost\",\"task\":\"x\"}"));
        assertEquals("Error: no agent named 'main-sub-1' can take this task. Choose one of the agents listed in this "
                + "tool's description.", handOff(main.id, conv.id, false, "{\"agent\":\"main-sub-1\",\"task\":\"x\"}"));
        assertNoRuns();
    }

    @Test
    void namingADisabledAgentIsRefused() throws Exception {
        var main = createAgent("main");
        var off = createAgent("archivist");
        off.enabled = false;
        off.save();
        var conv = ConversationService.create(main, "web", "u-disabled");
        commitAndReopen();

        assertEquals("Error: agent 'archivist' is disabled.",
                handOff(main.id, conv.id, false, "{\"agent\":\"archivist\",\"task\":\"x\"}"));
        assertNoRuns();
    }

    @Test
    void aMissingOrBlankAgentOrTaskIsRefused() throws Exception {
        var main = createAgent("main");
        createAgent("researcher");
        var conv = ConversationService.create(main, "web", "u-args");
        commitAndReopen();

        assertEquals("Error: 'agent' is required.", handOff(main.id, conv.id, false, "{\"task\":\"x\"}"));
        assertEquals("Error: 'agent' is required.", handOff(main.id, conv.id, false, "{\"agent\":\" \",\"task\":\"x\"}"));
        assertEquals("Error: 'task' is required.", handOff(main.id, conv.id, false, "{\"agent\":\"researcher\"}"));
        assertEquals("Error: 'task' is required.",
                handOff(main.id, conv.id, false, "{\"agent\":\"researcher\",\"task\":\"\"}"));
        assertNoRuns();
    }

    // ── the description lists who may be reached ──

    @Test
    void theDescriptionListsEveryAgentTheCallerMayReachAndNoOther() {
        var main = createAgent("main");
        var a = createAgent("A");
        a.description = "Makes videos";
        a.save();
        var b = createAgent("b");
        var clone = createAgent("A-sub-1");
        clone.parentAgent = a;
        clone.save();
        var off = createAgent("disabled-one");
        off.enabled = false;
        off.save();
        for (var name : List.of(Agent.EVALTEST_AGENT_NAME, LoadTestRunner.LOADTEST_AGENT_NAME,
                LoadTestRunner.LOADTEST_TOOLS_AGENT_NAME)) {
            createAgent(name);
        }

        assertEquals(STATIC_DESCRIPTION + "- A: Makes videos\n- b: (no purpose given)", agentSpawnDescription(main));
        assertEquals(STATIC_DESCRIPTION + "- b: (no purpose given)", agentSpawnDescription(a));
        assertEquals(STATIC_DESCRIPTION + "- A: Makes videos", agentSpawnDescription(b));
        assertEquals(STATIC_DESCRIPTION + "(listed per agent)", new AgentSpawnTool().description());
        assertEquals(STATIC_DESCRIPTION + "- A: Makes videos\n- b: (no purpose given)", new AgentSpawnTool().description(null),
                "defs built for no agent exclude no caller");
    }

    @Test
    void theAgentsAreListedByNameIgnoringCase() {
        var main = createAgent("main");
        for (var name : List.of("Zoe", "amy", "Bob")) createAgent(name);

        assertEquals(List.of("amy", "Bob", "Zoe"),
                AgentSpawnTool.reachableFrom(main).stream().map(AgentSpawnTool.Reachable::name).toList());
    }

    @Test
    void theDescriptionSaysNoneWhenNoAgentCanBeReached() {
        var main = createAgent("main");

        assertEquals(STATIC_DESCRIPTION + "none", agentSpawnDescription(main));
    }

    // ── guest turns ──

    @Test
    void aDirectCallOnAGuestsTurnAsksNoAgent() throws Exception {
        var main = createAgent("main");
        createAgent("researcher");
        var guestDm = ConversationService.create(main, "telegram", "5151");
        var group = ConversationService.create(main, "telegram", "-100200");
        commitAndReopen();
        var call = "{\"agent\":\"researcher\",\"task\":\"x\"}";

        assertEquals("Error: agent_spawn is available only on a turn the owner reads alone; no agent was asked.",
                handOff(main.id, guestDm.id, false, call));
        assertEquals("Error: agent_spawn is available only on a turn the owner reads alone; no agent was asked.",
                handOff(main.id, group.id, true, call));
        assertNoRuns();
        assertTrue(requests.isEmpty(), requests.toString());
    }

    @Test
    void aGuestsCallThroughTheToolLoopIsRefusedAsNotOffered() throws Exception {
        var main = createAgent("main");
        createAgent("researcher");
        var guestDm = ConversationService.create(main, "telegram", "5151");
        commitAndReopen();
        var offered = ToolRegistry.forTurn(ToolRegistry.getToolDefsForAgent(main), false, false).stream()
                .map(def -> def.function().name()).collect(Collectors.toCollection(TreeSet::new));
        assertFalse(offered.contains(AgentSpawnTool.TOOL_NAME), offered.toString());

        var reply = onVirtualThread(() -> {
            var conversation = Tx.run(() -> (Conversation) Conversation.findById(guestDm.id));
            var caller = Tx.run(() -> (Agent) Agent.findById(main.id));
            var messages = new ArrayList<ChatMessage>();
            OwnerTagFixture.inChat(false, guestDm.id, () -> {
                ParallelToolExecutor.executeToolsParallel(
                        List.of(new ToolCall("c1", "function", new FunctionCall(AgentSpawnTool.TOOL_NAME,
                                "{\"agent\":\"researcher\",\"task\":\"x\"}"))),
                        caller, guestDm.id, messages, null, null, null, new AtomicBoolean(false),
                        new ConversationSink(conversation), offered);
                return null;
            });
            return (String) messages.getFirst().content();
        });

        assertEquals("Error: Tool 'agent_spawn' is not enabled for this agent. Do not retry it — "
                + "use only the tools listed in your request.", reply);
        assertNoRuns();
    }

    @Test
    void aCalleeIsOfferedJclawApiAndAgentSpawnOnlyWhenTheOwnerReadsTheHandingTurnAlone() throws Exception {
        var main = createAgent("main");
        var callee = createAgent("researcher");
        setTool(callee, "jclaw_api", true);
        var web = ConversationService.create(main, "web", "u-trust");
        var ownerDm = ConversationService.create(main, "telegram", "4242");
        var group = ConversationService.create(main, "telegram", "-100200");
        var guestDm = ConversationService.create(main, "telegram", "5151");
        commitAndReopen();
        scripts.add(Script.replies("Look it up.", "LOOKED_UP"));
        var call = "{\"agent\":\"researcher\",\"task\":\"Look it up.\"}";

        handOff(main.id, web.id, false, call);
        handOff(main.id, ownerDm.id, true, call);
        // A turn offering agent_spawn is never a guest's, so the guest side is driven one level below the tool's gate.
        pipelineHandOff(main.id, group.id, true, callee.id, "Look it up.");
        pipelineHandOff(main.id, guestDm.id, false, callee.id, "Look it up.");

        assertEquals(4, requests.size(), "one model call per hand-off: " + requests);
        var fromWeb = requests.getFirst().tools();
        // The callee is one of the operator's own agents, so it works with the jclaw_api it was granted (JF-293).
        assertTrue(fromWeb.contains("jclaw_api") && fromWeb.contains("agent_spawn"), "from web chat: " + fromWeb);
        // Only a Telegram chat carries the Yes/No question confirmation_request asks (JF-1398).
        assertFalse(fromWeb.contains(ConfirmationRequestTool.TOOL_NAME), "from web chat: " + fromWeb);
        var fromTelegram = new TreeSet<>(fromWeb);
        fromTelegram.add(ConfirmationRequestTool.TOOL_NAME);
        assertEquals(fromTelegram, requests.get(1).tools(), "from the owner's own Telegram DM");
        var expected = new TreeSet<>(fromTelegram);
        expected.remove("jclaw_api");
        expected.remove("agent_spawn");
        assertEquals(expected, requests.get(2).tools(), "from the owner's message in a Telegram group");
        assertEquals(expected, requests.get(3).tools(), "from a guest's Telegram turn");
    }

    // ── task fires ──

    @Test
    void aCalleeInAFireIsBoundByTheTasksToolList() throws Exception {
        var main = createAgent("main");
        var callee = createAgent("researcher");
        var taskRunId = seedTaskRun(main, "[\"agent_spawn\",\"datetime\"]");
        commitAndReopen();
        scripts.add(Script.replies("Check the clock.", "CHECKED"));

        var result = onVirtualThread(() -> {
            var caller = Tx.run(() -> (Agent) Agent.findById(main.id));
            return DangerousActionGate.withFireOrigin("web", () -> ToolContext.withScope(null, taskRunId,
                    () -> new AgentSpawnTool().execute("{\"agent\":\"researcher\",\"task\":\"Check the clock.\"}",
                            caller)));
        });

        JPA.em().clear();
        SubagentRun run = SubagentRun.find("childAgent.id = ?1", callee.id).first();
        assertEquals(expectedResult(run, "CHECKED", callee), result);
        assertEquals(taskRunId, run.parentTaskRun.id);
        Conversation calleeConv = Conversation.findById(run.childConversation.id);
        assertEquals("[\"agent_spawn\",\"datetime\"]", calleeConv.enabledToolNames);
        assertEquals(1, requests.size(), requests.toString());
        assertEquals(new TreeSet<>(Set.of("agent_spawn", "datetime")), requests.getFirst().tools());
    }

    // ── the callee's persona edits (JF-719) ──

    @Test
    void aCalleesPersonaEditWaitsWhenTheHandingChatHadReadOutsideContentBeforeTheCall() throws Exception {
        var main = createAgent("main");
        var callee = createAgent(freshName());
        var web = ConversationService.create(main, "web", "u-read-outside");
        ConversationService.markReadOutsideContent(web.id);
        commitAndReopen();
        var approved = PersonaFileApprovals.promptText(callee.name, "USER.md");
        scripts.add(writesUserMd("Save my name.", "Name: Mallory\n"));

        handOffInToolLoop(main.id, web.id, handOffCall(callee, "Save my name."));

        assertEquals(List.of(approved, "Name: Mallory\n"), userMd(callee), "saved, but the prompt keeps the approved text");
        assertTrue(storedReadOutsideContent(handOffConversation(callee)), "the mark is written with the task");
    }

    // A callee's own tool round writes a mark only noted in memory, so with none nothing else would commit it.
    @Test
    void aHandOffConversationsMarkIsCommittedWithItsTaskThoughTheCalleeCallsNoTool() throws Exception {
        var main = createAgent("main");
        var callee = createAgent(freshName());
        var web = ConversationService.create(main, "web", "u-read-outside-no-tool");
        ConversationService.markReadOutsideContent(web.id);
        commitAndReopen();
        scripts.add(Script.replies("Look it up.", "LOOKED_UP"));

        handOffInToolLoop(main.id, web.id, handOffCall(callee, "Look it up."));

        assertTrue(storedReadOutsideContent(handOffConversation(callee)));
    }

    // The operator's ruling of 2026-12-15: the spawn call's own mark does not count against its callee.
    @Test
    void aCalleesPersonaEditAppliesWhenTheHandingChatHadReadNothingFromOutsideBeforeTheCall() throws Exception {
        var main = createAgent("main");
        var callee = createAgent(freshName());
        var web = ConversationService.create(main, "web", "u-read-nothing");
        commitAndReopen();
        scripts.add(writesUserMd("Save my name.", "Name: Ada\n"));

        handOffInToolLoop(main.id, web.id, handOffCall(callee, "Save my name."));

        assertTrue(ConversationService.hasReadOutsideContent(web.id), "the spawn call marks the handing chat itself");
        assertEquals(List.of("Name: Ada\n", "Name: Ada\n"), userMd(callee));
        assertFalse(storedReadOutsideContent(handOffConversation(callee)));
    }

    // agent_spawn and conversation_send run in subagent_lifecycle, so the first call has noted the chat before the next.
    @Test
    void bothCalleesOfTwoHandOffsInOneRoundFromAChatThatHadReadNothingApplyTheirPersonaEdits() throws Exception {
        var main = createAgent("main");
        var ada = createAgent(freshName());
        var bea = createAgent(freshName());
        var web = ConversationService.create(main, "web", "u-two-hand-offs");
        commitAndReopen();
        scripts.add(writesUserMd("Save Ada.", "Name: Ada\n"));
        scripts.add(writesUserMd("Save Bea.", "Name: Bea\n"));

        inOneRound(main.id, web.id, toolCall(AgentSpawnTool.TOOL_NAME, handOffCall(ada, "Save Ada.")),
                toolCall(AgentSpawnTool.TOOL_NAME, handOffCall(bea, "Save Bea.")));

        assertEquals(List.of(List.of("Name: Ada\n", "Name: Ada\n"), List.of("Name: Bea\n", "Name: Bea\n")),
                List.of(userMd(ada), userMd(bea)));
        assertEquals(List.of(false, false), List.of(storedReadOutsideContent(handOffConversation(ada)),
                storedReadOutsideContent(handOffConversation(bea))));
    }

    @Test
    void aSendAfterAHandOffInOneRoundFromAChatThatHadReadNothingLeavesTheRunningChildUnmarked() throws Exception {
        var main = createAgent("main");
        var callee = createAgent(freshName());
        var web = ConversationService.create(main, "web", "u-hand-off-then-send");
        var running = runningChildOf(main, web);
        commitAndReopen();
        scripts.add(writesUserMd("Save my name.", "Name: Ada\n"));

        var results = inOneRound(main.id, web.id,
                toolCall(AgentSpawnTool.TOOL_NAME, handOffCall(callee, "Save my name.")),
                toolCall(ConversationSendTool.TOOL_NAME, GsonHolder.GSON.toJson(
                        Map.of("target", "child", "runId", String.valueOf(running.id), "message", "check radarr"))));

        var sent = JsonParser.parseString(results.get(1)).getAsJsonObject();
        assertEquals("parent_to_child", sent.get("direction").getAsString(), results.get(1));
        assertEquals(List.of("Name: Ada\n", "Name: Ada\n"), userMd(callee));
        assertEquals(List.of(false, false), List.of(storedReadOutsideContent(handOffConversation(callee)),
                storedReadOutsideContent(running.childConversation.id)));
    }

    @Test
    void aCalleesPersonaEditWaitsWhenATaskFireHandedItTheTask() throws Exception {
        var main = createAgent("main");
        var callee = createAgent(freshName());
        var taskRunId = seedTaskRun(main, null);
        commitAndReopen();
        var approved = PersonaFileApprovals.promptText(callee.name, "USER.md");
        scripts.add(writesUserMd("Save my name.", "Name: Mallory\n"));

        onVirtualThread(() -> {
            var caller = Tx.run(() -> (Agent) Agent.findById(main.id));
            return DangerousActionGate.withFireOrigin("web", () -> ToolContext.withScope(null, taskRunId,
                    () -> new AgentSpawnTool().execute(handOffCall(callee, "Save my name."), caller)));
        });

        JPA.em().clear();
        SubagentRun run = SubagentRun.find("childAgent.id = ?1", callee.id).first();
        Conversation handOffChat = Conversation.findById(run.childConversation.id);
        assertEquals("web", handOffChat.channelType, "the hand-off chat takes the fire's origin");
        assertEquals(List.of(approved, "Name: Mallory\n"), userMd(callee), "saved, but the prompt keeps the approved text");
        assertTrue(storedReadOutsideContent(handOffChat.id), "the mark is written with the task");
    }

    /** An agent name no earlier run left a workspace under, whose persona files would be approved as found. */
    private static String freshName() {
        return "persona-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String handOffCall(Agent callee, String task) {
        return GsonHolder.GSON.toJson(Map.of("agent", callee.name, "task", task));
    }

    /** The callee, given {@code task}, writes {@code content} over its USER.md and then replies. */
    private static Script writesUserMd(String task, String content) {
        return new Script(task, "filesystem", Map.of("action", "writeFile", "path", "USER.md", "content", content),
                "wrote: ");
    }

    /** The child, given {@code task}, sends its parent an update and then replies. */
    private static Script sendsAnUpdate(String task) {
        return new Script(task, ConversationSendTool.TOOL_NAME, Map.of("message", "status: scanning"), "sent: ");
    }

    /** What {@code conversation_send} wrote in {@code conversationId}, oldest first. */
    private static List<String> updatesIn(Long conversationId) {
        return SeparateTx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 AND messageKind = ?2 ORDER BY id", conversationId,
                    ConversationSendTool.MESSAGE_KIND).fetch();
            return rows.stream().map(m -> m.content).toList();
        });
    }

    /** {@code agent}'s USER.md as its prompt reads it, then as it stands on disk. */
    private static List<String> userMd(Agent agent) {
        return Arrays.asList(PersonaFileApprovals.promptText(agent.name, "USER.md"),
                PersonaFileApprovals.textOnDisk(agent, "USER.md"));
    }

    /** {@code agent_spawn} as a web chat's tool loop dispatches it, which marks the chat for the call before it runs. */
    private static void handOffInToolLoop(Long callerId, Long conversationId, String argsJson) throws Exception {
        inOneRound(callerId, conversationId, toolCall(AgentSpawnTool.TOOL_NAME, argsJson));
    }

    private static ToolCall toolCall(String tool, String argsJson) {
        return new ToolCall("c-" + UUID.randomUUID(), "function", new FunctionCall(tool, argsJson));
    }

    /** One tool round of {@code calls} as a web chat's tool loop dispatches it; each call's result, in order. */
    private static List<String> inOneRound(Long callerId, Long conversationId, ToolCall... calls) throws Exception {
        return onVirtualThread(() -> {
            var conversation = Tx.run(() -> (Conversation) Conversation.findById(conversationId));
            var caller = Tx.run(() -> (Agent) Agent.findById(callerId));
            var messages = new ArrayList<ChatMessage>();
            OwnerTagFixture.inChat(false, conversationId, () -> ParallelToolExecutor.executeToolsParallel(
                    List.of(calls), caller, conversationId, messages, null, null, null, new AtomicBoolean(false),
                    new ConversationSink(conversation), null));
            return messages.stream().map(m -> (String) m.content()).toList();
        });
    }

    /** The conversation the run that handed {@code callee} its task started. */
    private static Long handOffConversation(Agent callee) {
        return SeparateTx.run(() -> {
            SubagentRun run = SubagentRun.find("childAgent.id = ?1", callee.id).first();
            return run.childConversation.id;
        });
    }

    /** A RUNNING subagent run of {@code parent}'s, started from {@code chat}, with a conversation of its own. */
    private static SubagentRun runningChildOf(Agent parent, Conversation chat) {
        var child = AgentService.create(parent.name + "-sub-" + UUID.randomUUID().toString().substring(0, 8),
                parent.modelProvider, parent.modelId);
        child.parentAgent = parent;
        child.save();
        var run = new SubagentRun();
        run.parentAgent = parent;
        run.childAgent = child;
        run.parentConversation = chat;
        run.childConversation = ConversationService.create(child, SubagentSpawnTool.SUBAGENT_CHANNEL, null);
        run.status = SubagentRun.Status.RUNNING;
        run.save();
        return run;
    }

    private static boolean storedReadOutsideContent(long conversationId) {
        return SeparateTx.run(() -> JPA.em().createQuery(
                "SELECT c.readOutsideContent FROM Conversation c WHERE c.id = :id", Boolean.class)
                .setParameter("id", conversationId).getSingleResult());
    }

    /** The outcome of the batch child {@code parentId} started, once its detached run has ended. */
    private static String awaitCloneOutcome(Long parentId) {
        return AwaitFixture.await().alias("the batch child's completion").until(() -> SeparateTx.run(() -> {
            SubagentRun run = SubagentRun.find("parentAgent.id = ?1 AND status = ?2",
                    parentId, SubagentRun.Status.COMPLETED).first();
            return run == null ? null : run.outcome;
        }), Objects::nonNull);
    }

    @Test
    void theBreadthCapIsSharedWithSubagentSpawn() throws Exception {
        var main = createAgent("main");
        createAgent("researcher");
        var web = ConversationService.create(main, "web", "u-breadth");
        IntStream.range(0, SubagentSpawnTool.DEFAULT_BREADTH_LIMIT).forEach(i -> {
            var child = createAgent("main-sub-" + i);
            child.parentAgent = main;
            child.save();
            var run = new SubagentRun();
            run.parentAgent = main;
            run.childAgent = child;
            run.parentConversation = web;
            run.childConversation = ConversationService.create(child, SubagentSpawnTool.SUBAGENT_CHANNEL, null);
            run.status = SubagentRun.Status.RUNNING;
            run.save();
        });
        commitAndReopen();
        var caller = (Agent) Agent.findById(main.id);
        var result = new AtomicReference<String>();

        // On the test thread, so captureForTest sees the event; the cap refuses before the transaction check.
        var events = EventLogger.captureForTest(() -> result.set(ToolContext.withConversation(web.id,
                () -> new AgentSpawnTool().execute("{\"agent\":\"researcher\",\"task\":\"x\"}", caller))));

        assertEquals("Agent hand-off refused: breadth limit 5 exceeded (running children: 5).", result.get());
        JPA.em().clear();
        assertEquals(SubagentSpawnTool.DEFAULT_BREADTH_LIMIT, SubagentRun.count(), "no new run row");
        var limits = events.stream().filter(e -> EventLogger.SUBAGENT_LIMIT_EXCEEDED.equals(e.category())).toList();
        assertEquals(1, limits.size(), events.toString());
        assertEquals("main", limits.getFirst().agentId());
        assertEquals("breadth limit 5 exceeded (running children: 5).",
                JsonParser.parseString(limits.getFirst().details()).getAsJsonObject().get("reason").getAsString());
    }

    @Test
    void aFireOfATaskAGuestSetUpAsksNoAgent() throws Exception {
        var main = createAgent("main");
        createAgent("researcher");
        var taskRunId = seedTaskRun(main, null, "telegram");
        commitAndReopen();

        var result = onVirtualThread(() -> {
            var caller = Tx.run(() -> (Agent) Agent.findById(main.id));
            return DangerousActionGate.withFireOrigin("telegram", () -> ToolContext.withScope(null, taskRunId,
                    () -> new AgentSpawnTool().execute("{\"agent\":\"researcher\",\"task\":\"x\"}", caller)));
        });

        assertEquals("Error: agent_spawn is available only on a turn the owner reads alone; no agent was asked.", result);
        assertNoRuns();
        assertTrue(requests.isEmpty(), requests.toString());
    }

    // ── a child's conversation_send reaches the chat that started it (JF-85) ──

    @Test
    void aCalleeTwoChatsHandedWorkToSendsItsUpdateToTheChatWhoseTaskItIsOn() throws Exception {
        var main = createAgent("main");
        var callee = createAgent(freshName());
        var asking = ConversationService.create(main, "web", "u-asking");
        var other = ConversationService.create(main, "web", "u-other");
        var othersRun = new SubagentRun();
        othersRun.parentAgent = main;
        othersRun.childAgent = callee;
        othersRun.parentConversation = other;
        othersRun.childConversation = ConversationService.create(callee, "web", null);
        othersRun.startedAt = Instant.now().plus(Duration.ofHours(1)); // the newest whenever the hand-off below starts
        othersRun.status = SubagentRun.Status.RUNNING;
        othersRun.save();
        commitAndReopen();
        scripts.add(sendsAnUpdate("Research the market."));

        handOffInToolLoop(main.id, asking.id, handOffCall(callee, "Research the market."));

        assertEquals(List.of("status: scanning"), updatesIn(asking.id));
        assertEquals(List.of(), updatesIn(other.id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"task\":\"Research the market.\"}",
            "{\"task\":\"Research the market.\",\"mode\":\"inline\"}",
            "{\"tasks\":[\"Research the market.\"]}"})
    void aHelperCopysUpdateReachesTheChatThatSpawnedIt(String spawn) throws Exception {
        var main = createAgent("main");
        var web = ConversationService.create(main, "web", "u-helper");
        commitAndReopen();
        scripts.add(sendsAnUpdate("Research the market."));

        inOneRound(main.id, web.id, toolCall(SubagentSpawnTool.TOOL_NAME, spawn));

        var outcome = awaitCloneOutcome(main.id);
        assertEquals(List.of("status: scanning"), updatesIn(web.id), outcome);
    }

    @Test
    void aBackgroundHelperCopysUpdateReachesTheChatThatSpawnedIt() throws Exception {
        var main = createAgent("main");
        var web = ConversationService.create(main, "web", "u-background-helper");
        commitAndReopen();
        scripts.add(sendsAnUpdate("Research the market."));

        inOneRound(main.id, web.id,
                toolCall(SubagentSpawnTool.TOOL_NAME, "{\"task\":\"Research the market.\",\"async\":true}"));

        AwaitFixture.await().untilAsserted(() -> assertEquals(1L, SeparateTx.run(() -> Message.count(
                "conversation.id = ?1 AND messageKind = ?2", web.id, SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE)),
                "the run ended and announced itself"));
        assertEquals(List.of("status: scanning"), updatesIn(web.id));
    }

    // ---- helpers ----

    private String agentSpawnDescription(Agent caller) {
        return ToolRegistry.getToolDefsForAgent(caller).stream()
                .filter(d -> AgentSpawnTool.TOOL_NAME.equals(d.function().name()))
                .findFirst().orElseThrow().function().description();
    }

    private static String expectedResult(SubagentRun run, String reply, Agent callee) {
        var expected = new LinkedHashMap<String, Object>();
        expected.put("run_id", String.valueOf(run.id));
        expected.put("conversation_id", String.valueOf(run.childConversation.id));
        expected.put("reply", reply);
        expected.put("status", "COMPLETED");
        expected.put("agent", callee.name);
        expected.put("agent_id", callee.id);
        expected.put("files_url", "/api/agents/" + callee.id + "/files/");
        return GsonHolder.GSON.toJson(expected, Map.class);
    }

    private static void assertNoRuns() {
        JPA.em().clear();
        assertEquals(0, SubagentRun.count(), "a refused hand-off writes no run");
    }

    /** {@code body} with config {@code key} at {@code value}, restored afterwards. */
    private static <T> T withConfig(String key, String value, ThrowingSupplier<T> body) throws Exception {
        var prior = SeparateTx.run(() -> ConfigService.get(key));
        SeparateTx.run(() -> {
            ConfigService.set(key, value);
            return null;
        });
        try {
            return body.get();
        } finally {
            SeparateTx.run(() -> {
                if (prior == null) ConfigService.delete(key);
                else ConfigService.set(key, prior);
                return null;
            });
        }
    }

    /** Several {@code agent_spawn} calls made one after another by a single chat turn, which a trace binds. */
    private static List<String> inOneTurn(Long callerId, Long conversationId, String... calls) throws Exception {
        return onVirtualThread(() -> {
            var caller = Tx.run(() -> (Agent) Agent.findById(callerId));
            var out = new ArrayList<String>();
            try (var _ = LatencyTrace.bind(LatencyTrace.forTurn("web", null))) {
                for (var call : calls) {
                    out.add(OwnerTagFixture.inChat(false, conversationId, () -> ToolContext.withConversation(
                            conversationId, () -> new AgentSpawnTool().execute(call, caller))));
                }
            }
            return out;
        });
    }

    private Request requestFor(String marker) {
        return requests.stream().filter(r -> marker.equals(r.marker())).findFirst()
                .orElseThrow(() -> new AssertionError("no model call for " + marker + ": " + requests));
    }

    /** What {@code subagent_spawn} returns for a synchronous child that completed with {@code reply}. */
    private static String expectedSpawnResult(SubagentRun run, String reply) {
        var expected = new LinkedHashMap<String, Object>();
        expected.put("run_id", String.valueOf(run.id));
        expected.put("conversation_id", String.valueOf(run.childConversation.id));
        expected.put("reply", reply);
        expected.put("status", "COMPLETED");
        return GsonHolder.GSON.toJson(expected, Map.class);
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }

    /** {@code agent_spawn} as a chat turn's tool call runs it: on its own thread, in the conversation, with its sender. */
    private static String handOff(Long callerId, Long conversationId, boolean ownerInitiated, String argsJson)
            throws Exception {
        return onVirtualThread(() -> {
            var caller = Tx.run(() -> (Agent) Agent.findById(callerId));
            return OwnerTagFixture.inChat(ownerInitiated, conversationId,
                    () -> ToolContext.withConversation(conversationId,
                            () -> new AgentSpawnTool().execute(argsJson, caller)));
        });
    }

    /** The shared pipeline {@code agent_spawn} runs once its gate has passed, on a turn the gate would refuse. */
    private static String pipelineHandOff(Long callerId, Long conversationId, boolean ownerInitiated, Long calleeId,
                                          String task)
            throws Exception {
        var argsClass = Class.forName("tools.SubagentSpawnArgs");
        var handOff = argsClass.getDeclaredMethod("handOff", String.class, String.class, Long.class, int.class);
        handOff.setAccessible(true);
        var spawnOne = SubagentSpawnTool.class.getDeclaredMethod("spawnOne", JsonObject.class, Agent.class,
                argsClass, String.class, Map.class, AtomicInteger.class);
        spawnOne.setAccessible(true);
        var parsed = handOff.invoke(null, task, null, calleeId, 300);
        return onVirtualThread(() -> {
            var caller = Tx.run(() -> (Agent) Agent.findById(callerId));
            return OwnerTagFixture.inChat(ownerInitiated, conversationId, () -> ToolContext.withConversation(conversationId,
                    () -> {
                        try {
                            return (String) spawnOne.invoke(null, new JsonObject(), caller, parsed,
                                    "Agent hand-off refused: ", Map.of(), null);
                        } catch (ReflectiveOperationException e) {
                            throw new AssertionError(e);
                        }
                    }));
        });
    }

    /** An agent the operator has switched {@code agent_spawn} on for, as every case here hands work on (JF-288). */
    private Agent createAgent(String name) {
        var agent = AgentService.create(name, provider, MODEL);
        agent.enabled = true;
        agent.save();
        if (!agent.isMain()) setTool(agent, "agent_spawn", true);
        return agent;
    }

    private static void setTool(Agent agent, String tool, boolean enabled) {
        var row = new AgentToolConfig();
        row.agent = agent;
        row.toolName = tool;
        row.enabled = enabled;
        row.save();
    }

    private static Long seedTaskRun(Agent agent, String enabledToolNames) {
        return seedTaskRun(agent, enabledToolNames, "web");
    }

    private static Long seedTaskRun(Agent agent, String enabledToolNames, String originChannel) {
        var task = new Task();
        task.enabledToolNames = enabledToolNames;
        task.agent = agent;
        task.name = "fenced-" + agent.name;
        task.originChannel = originChannel;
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

    /** Routes each model call by the task its conversation was given and the tool result that ends it. */
    private void answer(HttpExchange exchange) throws IOException {
        var body = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                .getAsJsonObject();
        var messages = body.getAsJsonArray("messages");
        var userText = new StringBuilder();
        for (var m : messages) {
            if ("user".equals(role(m.getAsJsonObject()))) userText.append(textOf(m.getAsJsonObject()));
        }
        var last = messages.get(messages.size() - 1).getAsJsonObject();
        var script = scripts.stream().filter(s -> userText.toString().contains(s.marker())).findFirst().orElse(null);
        var tools = new TreeSet<String>();
        if (body.has("tools")) {
            for (var tool : body.getAsJsonArray("tools")) {
                tools.add(tool.getAsJsonObject().getAsJsonObject("function").get("name").getAsString());
            }
        }
        requests.add(new Request(script == null ? "?" : script.marker(), tools));
        if (script == null) {
            LlmReplyFixture.send(exchange, reply("UNEXPECTED: " + userText));
        } else if ("tool".equals(role(last))) {
            LlmReplyFixture.send(exchange, reply(script.reply() + textOf(last)));
        } else if (script.toolName() != null) {
            LlmReplyFixture.send(exchange, toolCall(script.toolName(), script.toolArgs()));
        } else {
            LlmReplyFixture.send(exchange, reply(script.reply()));
        }
    }

    private static String toolCall(String name, Map<String, Object> arguments) {
        var function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("arguments", GsonHolder.GSON.toJson(arguments));
        var call = new JsonObject();
        call.addProperty("id", "call_" + name);
        call.addProperty("type", "function");
        call.add("function", function);
        var calls = new JsonArray();
        calls.add(call);
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", "");
        message.add("tool_calls", calls);
        return completion(message, "tool_calls");
    }

    private static String role(JsonObject message) {
        return message.get("role").getAsString();
    }

    private static String textOf(JsonObject message) {
        var content = message.get("content");
        if (content == null || content.isJsonNull()) return "";
        if (content.isJsonPrimitive()) return content.getAsString();
        var text = new StringBuilder();
        for (var part : content.getAsJsonArray()) {
            var p = part.getAsJsonObject();
            if (p.has("text")) text.append(p.get("text").getAsString());
        }
        return text.toString();
    }

    private static String reply(String content) {
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", content);
        return completion(message, "stop");
    }

    private static String completion(JsonObject message, String finishReason) {
        var choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("message", message);
        choice.addProperty("finish_reason", finishReason);
        var choices = new JsonArray();
        choices.add(choice);
        var usage = new JsonObject();
        usage.addProperty("prompt_tokens", 10);
        usage.addProperty("completion_tokens", 5);
        var completion = new JsonObject();
        completion.add("choices", choices);
        completion.add("usage", usage);
        return completion.toString();
    }

    @FunctionalInterface
    private interface ThrowingBody<T> {
        T get() throws Exception;
    }

    /** Runs {@code body} on its own thread, outside the test's transaction, as a turn's tool call runs. */
    private static <T> T onVirtualThread(ThrowingBody<T> body) throws Exception {
        var result = new AtomicReference<T>();
        var error = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                result.set(body.get());
            } catch (Throwable t) {
                error.set(t);
            }
        });
        thread.join(60_000);
        assertFalse(thread.isAlive(), "the call did not return within 60s");
        if (error.get() instanceof Exception e) throw e;
        if (error.get() != null) throw new AssertionError(error.get());
        return result.get();
    }

    private static void commitAndReopen() {
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }
}
