import agents.AgentRunner;
import agents.DangerousActionGate;
import agents.QueueDrainOrchestrator;
import agents.SkillLoader;
import agents.SystemPromptAssembler;
import agents.TaskRunSink;
import agents.ToolContext;
import agents.ToolRegistry;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.ProviderRegistry;
import memory.MemoryProvenance;
import memory.MemoryStoreFactory;
import models.Agent;
import models.AgentToolConfig;
import models.MemoryAuthorType;
import models.Task;
import models.TaskRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.Tx;
import tools.TaskTool;
import utils.CircuitBreakers;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JF-1060: main's memories and USER.md are the operator's, so a guest's turn of main is sent neither: no core
 * memory, no recalled memory but that chat's guest rows, and no USER.md or BOOTSTRAP.md. A fire of a task a guest
 * made is sent none of them either, and a subagent of main spawned on a guest's turn neither owner file. JF-1065: nor
 * is any of these turns offered a tool that reaches a file in main's workspace. Every other turn, and every other
 * agent's, is sent what it was before. Read off the request the model is sent, on each path a turn takes.
 */
class MainGuestTurnPromptTest extends TransactionalUnitTest {

    private static final String REPLY = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":10,"completion_tokens":5}}""";
    private static final String QUERY = "kayak";
    private static final String SPAWN_CALL = toolCall("subagent_spawn",
            "{\"task\":\"" + MainGuestTurnPromptTest.CHILD_TASK + "\",\"label\":\"jf1060\"}");
    private static final String READ_USER_MD = "{\"action\":\"readFile\",\"path\":\"USER.md\"}";
    private static final String READ_CALL = toolCall("filesystem", READ_USER_MD);
    /** The tools that reach a path in the workspace (JF-1065); printer is opt-in, so main holds the other three. */
    private static final Set<String> FILE_TOOLS = Set.of("filesystem", "documents", "printer", "app_install");
    private static final Set<String> MAINS_FILE_TOOLS = Set.of("app_install", "documents", "filesystem");
    /** Owner-only tools main holds (JF-148): offered only where the owner reads the reply alone. */
    private static final Set<String> OWNER_ONLY_TOOLS = Set.of("agent_spawn", "exec", "jclaw_api");

    private static final String OWNER_CORE = "The owner stores the kayak paddles in the hall cupboard";
    private static final String OWNER_FACT = "The owner keeps a kayak in the garage";
    private static final String AGENT_ROW = "The nightly digest mentions the kayak club";
    private static final String DERIVED_ROW = "The owner paddles the kayak on weekends";
    private static final String LEGACY_ROW = "An old note says the kayak roof rack is loose";
    private static final Set<String> OWNER_ROWS = Set.of(OWNER_FACT, AGENT_ROW, DERIVED_ROW, LEGACY_ROW);

    private static final String GROUP = "-100200";
    private static final String OWNER_DM = "4242";
    private static final String WHATSAPP = "15550001111";
    private static final String SLACK = "C123";
    private static final String GROUP_GUEST = "The group member rents a kayak on Sundays";
    private static final String WHATSAPP_GUEST = "The WhatsApp sender owns a red kayak";
    private static final String SLACK_GUEST = "The Slack user paddles a kayak at dawn";

    /** Each persona file's whole text, so a section in the prompt names its file. */
    private static final Map<String, String> PERSONA = Map.of(
            "SOUL.md", "PERSONA_SOUL_1060",
            "IDENTITY.md", "PERSONA_IDENTITY_1060",
            "USER.md", "PERSONA_USER_1060",
            "BOOTSTRAP.md", "PERSONA_BOOTSTRAP_1060",
            "AGENT.md", "PERSONA_AGENT_1060");
    private static final List<String> ALL_PERSONA = List.of(
            "SOUL.md", "IDENTITY.md", "USER.md", "BOOTSTRAP.md", "AGENT.md");
    private static final List<String> AGENT_PERSONA = List.of("SOUL.md", "IDENTITY.md", "AGENT.md");
    private static final String CHILD_TASK = "JF1060 child task: list the kayak club's opening hours";

    // Own provider name: breakers are keyed by provider in a process-global registry.
    private final String provider = "main-guest-" + UUID.randomUUID().toString().substring(0, 8);
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    /** When set, the next turn's first call is answered with one {@code subagent_spawn} of {@link #CHILD_TASK}. */
    private final AtomicBoolean spawnNext = new AtomicBoolean();
    /** When set, the next turn's first call is answered with one {@code filesystem} read of {@code USER.md}. */
    private final AtomicBoolean readNext = new AtomicBoolean();
    private HttpServer llmServer;
    private Long mainId;
    private Long otherId;

    /**
     * One chat request as the model received it: the system prompt, the trailing message recall rides in, and
     * whether it is a spawned child's, whose user message is {@link #CHILD_TASK}.
     */
    private record Request(String systemPrompt, String lastMessage, boolean child, Set<String> tools) {}

    /** What a turn was sent: its persona sections in order, its core memories and its recalled memories. */
    private record Sent(List<String> persona, List<String> core, Set<String> recalled) {}

    @BeforeEach
    void setup() throws Exception {
        LuceneTestIndex.closedForTest();
        Fixtures.deleteDatabase();
        MemoryStoreFactory.reset();
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            var body = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            var messages = body.getAsJsonObject().getAsJsonArray("messages");
            var system = messages.get(0).getAsJsonObject().get("content").getAsString();
            var last = messages.get(messages.size() - 1).getAsJsonObject().get("content");
            boolean child = false;
            for (var m : messages) {
                var message = m.getAsJsonObject();
                var content = message.get("content");
                child |= "user".equals(message.get("role").getAsString()) && content != null
                        && content.isJsonPrimitive() && content.getAsString().contains(CHILD_TASK);
            }
            if (!system.contains("## Your Role")) {
                LlmReplyFixture.send(exchange, REPLY);
                return;
            }
            var tools = new TreeSet<String>();
            var offered = body.getAsJsonObject().getAsJsonArray("tools");
            if (offered != null) {
                offered.forEach(t -> tools.add(t.getAsJsonObject().getAsJsonObject("function").get("name").getAsString()));
            }
            requests.add(new Request(system, last != null && last.isJsonPrimitive() ? last.getAsString() : "", child,
                    tools));
            LlmReplyFixture.send(exchange, child ? REPLY
                    : spawnNext.getAndSet(false) ? SPAWN_CALL
                    : readNext.getAndSet(false) ? READ_CALL
                    : REPLY);
        });
        llmServer.start();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"agent-model\",\"name\":\"Agent\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        ProviderRegistry.refresh();
        ToolRegistryFixture.canonicalForTest();

        mainId = seedAgent(Agent.MAIN_AGENT_NAME);
        otherId = seedAgent(provider + "-shop");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    @AfterEach
    void teardown() {
        SkillLoader.clearCache();
        ToolRegistryFixture.release();
        llmServer.stop(0);
        CircuitBreakers.remove(provider);
        for (var suffix : new String[] {"baseUrl", "apiKey", "models"}) {
            ConfigService.delete("provider." + provider + "." + suffix);
        }
        ProviderRegistry.refresh();
        LuceneTestIndex.release();
        for (var name : List.of(Agent.MAIN_AGENT_NAME, provider + "-shop")) {
            deleteRecursively(AgentService.workspacePath(name));
        }
    }

    /** An agent with marked persona files, the owner's memories of every kind, and one guest row in each guest chat. */
    private Long seedAgent(String name) {
        var agent = AgentService.create(name, provider, "agent-model");
        agent.enabled = true;
        agent.memoryAutocaptureEnabled = false;
        agent.save();
        PERSONA.forEach((file, text) -> AgentService.writeWorkspaceFile(name, file, text));
        var id = String.valueOf(agent.id);
        var store = MemoryStoreFactory.get();
        var owner = MemoryProvenance.extractor("m1");
        store.storeDeferred(id, OWNER_CORE, "core", 0.95, null, owner);
        var ownerFact = store.storeDeferred(id, OWNER_FACT, "fact", 0.6, null, owner);
        store.storeDeferred(id, AGENT_ROW, "fact", 0.6, null, new MemoryProvenance(null, null,
                MemoryProvenance.process("task-run/1"), MemoryAuthorType.AGENT_SYNTHESIZED, List.of()));
        store.storeDeferred(id, DERIVED_ROW, "fact", 0.6, null, new MemoryProvenance(null, null,
                MemoryProvenance.process("consolidation"), MemoryAuthorType.CONSOLIDATION_DERIVED,
                List.of(Long.valueOf(ownerFact))));
        store.storeDeferred(id, LEGACY_ROW, "fact", 0.6);
        guestRow(agent, "telegram", GROUP, GROUP_GUEST);
        guestRow(agent, "whatsapp", WHATSAPP, WHATSAPP_GUEST);
        guestRow(agent, "slack", SLACK, SLACK_GUEST);
        return agent.id;
    }

    private static void guestRow(Agent agent, String channel, String peer, String text) {
        var chat = ConversationService.create(agent, channel, peer);
        MemoryStoreFactory.get().storeDeferred(String.valueOf(agent.id), text, "fact", 0.6, null,
                new MemoryProvenance(chat.id, null, MemoryProvenance.guest(channel), MemoryAuthorType.GUEST_TURN,
                        List.of()));
    }

    private static Sent guestView(String guestRow) {
        return new Sent(AGENT_PERSONA, List.of(), Set.of(guestRow));
    }

    private static Sent ownerView(String... chatGuestRows) {
        var recalled = new TreeSet<>(OWNER_ROWS);
        recalled.addAll(List.of(chatGuestRows));
        return new Sent(ALL_PERSONA, List.of(OWNER_CORE), recalled);
    }

    // ── a guest's turn of main ──

    @Test
    void aNonOwnerInATelegramGroupIsSentNoCoreMemoryNoOwnerFileAndOnlyThatGroupsGuestMemories() throws Exception {
        assertEquals(guestView(GROUP_GUEST), streamedTurn(mainId, "telegram", GROUP, false));
    }

    @Test
    void aWhatsAppSenderIsSentNoCoreMemoryNoOwnerFileAndOnlyTheirOwnGuestMemories() throws Exception {
        assertEquals(guestView(WHATSAPP_GUEST), streamedTurn(mainId, "whatsapp", WHATSAPP, false));
    }

    @Test
    void aUserOfASlackBindingWithNoOwnerIsSentNoCoreMemoryNoOwnerFileAndOnlyTheirChatsGuestMemories()
            throws Exception {
        assertEquals(guestView(SLACK_GUEST), streamedTurn(mainId, "slack", SLACK, false));
    }

    @Test
    void aSyncTurnInATelegramGroupWithNoOwnerBoundIsSentOnlyTheGuestsView() throws Exception {
        // An unbound ownerInitiated is a guest: the sync path reads the turn's memories through its conversation.
        assertEquals(guestView(GROUP_GUEST), syncTurn(mainId, "telegram", GROUP));
    }

    @Test
    void aGuestsMessageDrainedFromTheQueueIsStillSentOnlyTheGuestsView() throws Exception {
        assertEquals(guestView(GROUP_GUEST), drainedTurn(mainId, GROUP, false));
    }

    // ── the owner's turns of main are sent what they were before ──

    @Test
    void theOwnersWebChatIsSentEveryFileTheCoreMemoriesAndTheOwnersRecall() throws Exception {
        assertEquals(ownerView(), syncTurn(mainId, "web", null));
    }

    @Test
    void theOwnersVoiceTurnIsSentTheOwnersView() throws Exception {
        assertEquals(ownerView(), streamedTurn(mainId, "voice", "admin", false));
    }

    @Test
    void theOwnersTelegramDmIsSentTheOwnersView() throws Exception {
        assertEquals(ownerView(), streamedTurn(mainId, "telegram", OWNER_DM, true));
    }

    @Test
    void theOwnersOwnMessageInAGroupIsSentTheOwnersViewWithThatGroupsGuestMemories() throws Exception {
        assertEquals(ownerView(GROUP_GUEST), streamedTurn(mainId, "telegram", GROUP, true));
    }

    @Test
    void theOwnersMessageDrainedFromTheQueueIsStillSentTheOwnersView() throws Exception {
        assertEquals(ownerView(GROUP_GUEST), drainedTurn(mainId, GROUP, true));
    }

    // ── another agent's guest turn is sent what it was before (JF-147 criterion 6) ──

    @Test
    void aGuestOfAnotherAgentIsStillSentItsOwnersFilesCoreMemoriesAndRecall() throws Exception {
        assertEquals(ownerView(WHATSAPP_GUEST), streamedTurn(otherId, "whatsapp", WHATSAPP, false));
        assertEquals(ownerView(GROUP_GUEST), streamedTurn(otherId, "telegram", GROUP, false));
    }

    @Test
    void thePromptBreakdownOfMainShowsTheOwnersSections() {
        // The Agents page asks with no chat and no sender bound, which is a guest's binding on a turn.
        var breakdown = SystemPromptAssembler.breakdown(Agent.findById(mainId), null, "telegram");

        var names = breakdown.sections().stream().map(SystemPromptAssembler.PromptBreakdown.Entry::name).toList();
        assertEquals(ALL_PERSONA, names.stream().filter(PERSONA::containsKey).toList());
        assertEquals(1, java.util.Collections.frequency(names, "Core Memories"), names.toString());
    }

    // ── a task fire of main is a guest's when it is not offered the owner-only tools (JF-148) ──

    @Test
    void aFireOfATaskMadeInTheWebChatIsSentTheOwnersView() throws Exception {
        assertEquals(ownerView(), fireTask(newTask(mainId, "web")));
    }

    @Test
    void aFireOfATaskTheOwnerMadeInTheirTelegramDmIsSentTheOwnersView() throws Exception {
        var taskId = taskMadeOn(mainId, "telegram", OWNER_DM, true, "jf1060-owner-dm");

        assertEquals(ownerView(), fireTask(taskId));
    }

    @Test
    void aFireOfATaskAGuestMadeInATelegramGroupIsSentNoOwnerFileNoCoreMemoryAndNoRecall() throws Exception {
        var taskId = taskMadeOn(mainId, "telegram", GROUP, false, "jf1060-guest-group");

        assertEquals(new Sent(AGENT_PERSONA, List.of(), Set.of()), fireTask(taskId));
    }

    @Test
    void aFireOfATaskWithNoRecordedOriginIsSentNoOwnerFileNoCoreMemoryAndNoRecall() throws Exception {
        assertEquals(new Sent(AGENT_PERSONA, List.of(), Set.of()), fireTask(newTask(mainId, null)));
    }

    // ── a subagent of main reads its root's persona files, judged by the turn that spawned it ──

    @Test
    void aSubagentMainSpawnsOnAGuestsGroupTurnIsSentNeitherOwnerFile() throws Exception {
        spawnNext.set(true);
        streamedTurn(mainId, "telegram", GROUP, false);

        assertEquals(AGENT_PERSONA, childPersona());
    }

    @Test
    void aSubagentMainSpawnsOnTheOwnersTurnIsSentEveryPersonaFile() throws Exception {
        spawnNext.set(true);
        syncTurn(mainId, "web", null);

        assertEquals(ALL_PERSONA, childPersona());
    }

    // ── JF-1065: main's workspace is the operator's, so a guest's turn of main reaches no file in it ──

    @Test
    void aGuestsTurnOfMainIsOfferedNoToolThatReachesTheWorkspace() throws Exception {
        streamedTurn(mainId, "telegram", GROUP, false);
        var group = fileToolsOffered();
        streamedTurn(mainId, "whatsapp", WHATSAPP, false);
        var whatsapp = fileToolsOffered();
        streamedTurn(mainId, "slack", SLACK, false);
        var slack = fileToolsOffered();

        assertEquals(List.of(Set.of(), Set.of(), Set.of()), List.of(group, whatsapp, slack),
                "a Telegram group member, a WhatsApp sender, a user of an ownerless Slack binding");
    }

    @Test
    void aGuestsMessageDrainedFromTheQueueIsOfferedNoFileTool() throws Exception {
        drainedTurn(mainId, GROUP, false);

        assertEquals(Set.of(), fileToolsOffered());
    }

    @Test
    void theOwnersTurnsOfMainAreOfferedMainsFileTools() throws Exception {
        syncTurn(mainId, "web", null);
        var web = fileToolsOffered();
        streamedTurn(mainId, "telegram", OWNER_DM, true);
        var dm = fileToolsOffered();
        streamedTurn(mainId, "telegram", GROUP, true);
        var ownMessageInGroup = fileToolsOffered();

        assertEquals(List.of(MAINS_FILE_TOOLS, MAINS_FILE_TOOLS, MAINS_FILE_TOOLS), List.of(web, dm, ownMessageInGroup));
    }

    @Test
    void aPrinterTheOperatorGrantedMainIsOfferedOnTheOwnersTurnAndNotOnAGuests() throws Exception {
        Tx.run(() -> {
            var grant = new AgentToolConfig();
            grant.agent = Agent.findById(mainId);
            grant.toolName = "printer";
            grant.enabled = true;
            grant.save();
        });
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        ToolRegistry.invalidateDisabledToolsCache(Tx.run(() -> (Agent) Agent.findById(mainId)));

        streamedTurn(mainId, "telegram", OWNER_DM, true);
        var owner = fileToolsOffered();
        streamedTurn(mainId, "telegram", GROUP, false);
        var guest = fileToolsOffered();

        assertEquals(List.of(FILE_TOOLS, Set.of()), List.of(owner, guest));
    }

    @Test
    void aGuestOfAnotherAgentIsStillOfferedItsFileTools() throws Exception {
        streamedTurn(otherId, "telegram", GROUP, false);

        assertEquals(MAINS_FILE_TOOLS, fileToolsOffered());
    }

    @Test
    void aGuestsPromptNamesNoFileToolAndLeavesOutASkillThatNeedsOnlyOne() throws Exception {
        skill(Agent.MAIN_AGENT_NAME, "jf1065-files", "filesystem");
        skill(Agent.MAIN_AGENT_NAME, "jf1065-web", "web_fetch");

        streamedTurn(mainId, "telegram", GROUP, false);
        var guest = requests.getLast().systemPrompt();
        streamedTurn(mainId, "telegram", OWNER_DM, true);
        var owner = requests.getLast().systemPrompt();

        assertEquals(List.of(List.of("jf1065-web"), List.of("jf1065-files", "jf1065-web")),
                List.of(testSkillsListed(guest), testSkillsListed(owner)), "the skills each prompt lists");
        assertEquals(List.of(Set.of(), MAINS_FILE_TOOLS), List.of(catalogFileTools(guest), catalogFileTools(owner)),
                "the file tools each prompt's Tool Catalog names");
    }

    @Test
    void aReadOfUserMdOnAGuestsTurnIsRefusedAndTheFileNeverReachesTheModel() throws Exception {
        readNext.set(true);
        streamedTurn(mainId, "telegram", GROUP, false);
        var guestTurn = List.copyOf(requests);
        requests.clear();
        readNext.set(true);
        streamedTurn(mainId, "telegram", OWNER_DM, true);
        var ownersRead = Tx.run(() -> ToolRegistry.execute("filesystem", READ_USER_MD, Agent.findById(mainId)));

        assertEquals(List.of(NOT_OFFERED, ownersRead), List.of(guestTurn.getLast().lastMessage(),
                requests.getLast().lastMessage()), "what each turn's read of USER.md returned to the model");
        assertEquals(List.of(), guestTurn.stream().filter(r -> r.systemPrompt().contains(PERSONA.get("USER.md"))
                || r.lastMessage().contains(PERSONA.get("USER.md"))).toList(), "no request of the guest's turn holds USER.md");
    }

    @Test
    void aFireOfATaskAGuestMadeIsOfferedNoFileToolAndTheOwnersIsOfferedMainsFileTools() throws Exception {
        var guestTask = taskMadeOn(mainId, "telegram", GROUP, false, "jf1065-guest-group");
        var ownerTask = taskMadeOn(mainId, "telegram", OWNER_DM, true, "jf1065-owner-dm");

        fireTask(guestTask);
        var guest = fileToolsOffered();
        fireTask(ownerTask);
        var owner = fileToolsOffered();

        assertEquals(List.of(Set.of(), MAINS_FILE_TOOLS), List.of(guest, owner));
    }

    @Test
    void aSubagentMainSpawnsOnAGuestsTurnIsOfferedNoFileToolAndOneOnTheOwnersTurnIsOfferedThem() throws Exception {
        spawnNext.set(true);
        streamedTurn(mainId, "telegram", GROUP, false);
        var guestsChild = fileToolsOf(onlyChild());
        requests.clear();
        spawnNext.set(true);
        syncTurn(mainId, "web", null);
        var ownersChild = fileToolsOf(onlyChild());

        assertEquals(List.of(Set.of(), MAINS_FILE_TOOLS), List.of(guestsChild, ownersChild));
    }

    // ── JF-1114: a subagent of main spawned inside a fire takes the fire's ruling, though its chat carries the
    // fire's untrusted origin ──

    @Test
    void aSubagentMainSpawnsInAFireOfATaskTheOwnerMadeInTheirTelegramDmReadsMainsFilesButIsOfferedNoOwnerOnlyTool()
            throws Exception {
        var taskId = taskMadeOn(mainId, "telegram", OWNER_DM, true, "jf1114-owner-dm");

        spawnNext.set(true);
        runFire(taskId);

        assertEquals(List.of(ALL_PERSONA, MAINS_FILE_TOOLS), List.of(childPersona(), fileToolsOf(onlyChild())));
        // The operator's ruling of 2026-12-15: these follow the child's own chat, which carries the fire's untrusted origin.
        assertEquals(List.of(OWNER_ONLY_TOOLS, Set.of()),
                List.of(ownerOnlyToolsOf(fireRequest()), ownerOnlyToolsOf(onlyChild())), "[the fire, its child]");
    }

    @Test
    void aSubagentMainSpawnsInAFireOfATaskAGuestMadeInATelegramGroupReadsNeitherOwnerFileNorAnyFileTool()
            throws Exception {
        var taskId = taskMadeOn(mainId, "telegram", GROUP, false, "jf1114-guest-group");

        spawnNext.set(true);
        runFire(taskId);

        assertEquals(List.of(AGENT_PERSONA, Set.of()), List.of(childPersona(), fileToolsOf(onlyChild())));
    }

    // ── harness ──

    private static final String NOT_OFFERED = "Error: Tool 'filesystem' is not enabled for this agent. Do not retry it — "
            + "use only the tools listed in your request.";

    /** The tools that reach the workspace among those the last request offered the model. */
    private Set<String> fileToolsOffered() {
        assertFalse(requests.isEmpty(), "the turn called the model");
        return fileToolsOf(requests.getLast());
    }

    private static Set<String> fileToolsOf(Request request) {
        var tools = new TreeSet<>(request.tools());
        tools.retainAll(FILE_TOOLS);
        return tools;
    }

    private static Set<String> ownerOnlyToolsOf(Request request) {
        var tools = new TreeSet<>(request.tools());
        tools.retainAll(OWNER_ONLY_TOOLS);
        return tools;
    }

    /** The fire's first request, the one answered with the spawn. */
    private Request fireRequest() {
        return requests.stream().filter(r -> !r.child()).findFirst().orElseThrow();
    }

    /** The file tools {@code system}'s Tool Catalog names, one row each. */
    private static Set<String> catalogFileTools(String system) {
        var named = new TreeSet<String>();
        for (var tool : FILE_TOOLS) {
            if (system.contains("| `" + tool + "` |")) named.add(tool);
        }
        return named;
    }

    /** This test's skills that {@code system} lists, in order. */
    private static List<String> testSkillsListed(String system) {
        var listed = new ArrayList<String>();
        var matcher = java.util.regex.Pattern.compile("<name>(jf1065-[a-z]+)</name>").matcher(system);
        while (matcher.find()) listed.add(matcher.group(1));
        return listed;
    }

    /** A skill in {@code agentName}'s workspace that declares {@code tool} as its one tool. */
    private static void skill(String agentName, String folder, String tool) throws Exception {
        var dir = AgentService.workspacePath(agentName).resolve("skills").resolve(folder);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), "---\nname: " + folder + "\ndescription: JF-1065 test skill\n"
                + "metadata:\n  jclaw-tools: " + tool + "\n---\n# " + folder + "\n");
        SkillLoader.clearCache();
    }

    private Sent lastSent() {
        assertFalse(requests.isEmpty(), "the turn called the model");
        var request = requests.getLast();
        var system = request.systemPrompt();
        var recalled = new TreeSet<String>();
        for (var line : bullets(request.lastMessage(), SystemPromptAssembler.RECALL_HEADING)) {
            recalled.add(line.replaceFirst("^\\[[a-z]+] ", ""));
        }
        return new Sent(personaOf(system), bullets(system, SystemPromptAssembler.CORE_MEMORY_HEADING), recalled);
    }

    /** The persona files {@code system} carries, in the order it carries them. */
    private static List<String> personaOf(String system) {
        return ALL_PERSONA.stream().filter(f -> system.contains(PERSONA.get(f)))
                .sorted(Comparator.comparingInt(f -> system.indexOf(PERSONA.get(f)))).toList();
    }

    /** The persona files of the one child turn the spawn ran. */
    private List<String> childPersona() {
        return personaOf(onlyChild().systemPrompt());
    }

    /** The one child turn's request the spawn ran. */
    private Request onlyChild() {
        var children = requests.stream().filter(Request::child).toList();
        assertEquals(1, children.size(), "the spawn ran one child turn among " + requests.size() + " calls");
        return children.getFirst();
    }

    /** A completion whose one choice calls {@code tool} with {@code arguments}. */
    private static String toolCall(String tool, String arguments) {
        var function = new JsonObject();
        function.addProperty("name", tool);
        function.addProperty("arguments", arguments);
        var call = new JsonObject();
        call.addProperty("id", "call_" + tool);
        call.addProperty("type", "function");
        call.add("function", function);
        var calls = new JsonArray();
        calls.add(call);
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", "");
        message.add("tool_calls", calls);
        var choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("message", message);
        choice.addProperty("finish_reason", "tool_calls");
        var choices = new JsonArray();
        choices.add(choice);
        var completion = new JsonObject();
        completion.add("choices", choices);
        return completion.toString();
    }

    /** The {@code - } lines of the block under {@code heading}, or none when the text has no such block. */
    private static List<String> bullets(String text, String heading) {
        int at = text.indexOf("\n" + heading + "\n");
        if (at < 0) return List.of();
        var out = new ArrayList<String>();
        boolean started = false;
        for (var line : text.substring(at + heading.length() + 2).split("\n", -1)) {
            if (line.startsWith("- ")) {
                out.add(line.substring(2));
                started = true;
            } else if (started) {
                break;
            }
        }
        return out;
    }

    private Long conversation(Long agentId, String channel, String peerId) {
        var id = Tx.run(() -> ConversationService.create((Agent) Agent.findById(agentId), channel, peerId).id);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return id;
    }

    /** A turn on the synchronous path, as the web chat's non-streaming send runs it. */
    private Sent syncTurn(Long agentId, String channel, String peerId) throws Exception {
        var conversationId = conversation(agentId, channel, peerId);
        onVirtualThread(() -> {
            var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
            var conversation = Tx.run(() -> ConversationService.findById(conversationId));
            AgentRunner.run(agent, conversation, QUERY);
        });
        return lastSent();
    }

    /** A turn on the streaming path, as a channel's inbound dispatch runs it for its sender. */
    private Sent streamedTurn(Long agentId, String channel, String peerId, boolean ownerInitiated) throws Exception {
        var conversationId = conversation(agentId, channel, peerId);
        onVirtualThread(() -> DangerousActionGate.withOwnerInitiated(ownerInitiated, channel, peerId, () -> {
            stream(agentId, conversationId, channel, peerId);
            return null;
        }));
        return lastSent();
    }

    private static void stream(Long agentId, Long conversationId, String channel, String peerId) {
        var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
        var done = new CountDownLatch(1);
        var failure = new AtomicReference<Exception>();
        var cb = new AgentRunner.StreamingCallbacks(
                _ -> {}, _ -> {}, _ -> {}, _ -> {}, _ -> {},
                _ -> done.countDown(),
                e -> { failure.set(e); done.countDown(); },
                done::countDown);
        AgentRunner.runStreaming(agent, conversationId, channel, peerId, QUERY, new AtomicBoolean(false), cb, null);
        try {
            assertTrue(done.await(30, TimeUnit.SECONDS), "the turn answers within 30s");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
        assertNull(failure.get(), "the turn did not fail");
    }

    /**
     * A Telegram message sent while another turn holds its conversation, so it is queued, then drained the way a
     * finishing turn drains it: on a thread that inherits nothing from the sender's.
     */
    private Sent drainedTurn(Long agentId, String peerId, boolean ownerInitiated) throws Exception {
        var conversationId = conversation(agentId, "telegram", peerId);
        var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
        long held = ConversationQueue.tryAcquireOwnership(conversationId,
                new ConversationQueue.QueuedMessage("running turn", "telegram", peerId, agent), null);
        assertNotEquals(ConversationQueue.NOT_ACQUIRED, held, "the running turn holds the conversation");
        try {
            onVirtualThread(() -> DangerousActionGate.withOwnerInitiated(ownerInitiated, "telegram", peerId, () -> {
                stream(agentId, conversationId, "telegram", peerId);
                return null;
            }));
            assertEquals(0, requests.size(), "the message was queued, not run");

            var drained = ConversationQueue.drain(conversationId, held);
            assertEquals(1, drained.size(), "the message waits behind the turn");
            QueueDrainOrchestrator.runOwned(conversationId, held, drained);
            awaitUntil(() -> requests.size() == 1, "the drained message ran one turn");
            return lastSent();
        } finally {
            awaitReleased(conversationId);
        }
    }

    /** A committed task with {@code origin} recorded and nothing else. */
    private Long newTask(Long agentId, String origin) {
        var taskId = Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(agentId);
            task.name = "jf1060-" + origin;
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.RUNNING;
            task.nextRunAt = Instant.now();
            task.originChannel = origin;
            task.save();
            return task.id;
        });
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return taskId;
    }

    /** A task the agent's task_manager created on a {@code channel} turn in {@code peerId}, the way a chat asks for one. */
    private Long taskMadeOn(Long agentId, String channel, String peerId, boolean ownerInitiated, String name)
            throws Exception {
        var conversationId = conversation(agentId, channel, peerId);
        var reply = new AtomicReference<String>();
        onVirtualThread(() -> {
            var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
            reply.set(DangerousActionGate.withOwnerInitiated(ownerInitiated, channel, peerId, () -> ToolContext.withConversation(
                    conversationId, () -> new TaskTool().execute("""
                            {"action":"createTask","name":"%s","description":"Summarize the day.","schedule":"30m"}"""
                            .formatted(name), agent))));
        });
        assertTrue(reply.get().startsWith("Task '"), "the task was created: " + reply.get());
        return Tx.run(() -> ((Task) Task.find("name = ?1", name).first()).id);
    }

    /** One fire of {@code taskId}, run the way TaskExecutor runs one, its prompt the recall query. */
    private Sent fireTask(Long taskId) throws Exception {
        var before = requests.size();
        runFire(taskId);
        assertEquals(before + 1, requests.size(), "the fire made one model call");
        return lastSent();
    }

    /** {@link #fireTask} for a fire that may make more than one model call, as one that spawns a subagent does. */
    private void runFire(Long taskId) throws Exception {
        var taskRunId = Tx.run(() -> {
            var run = new TaskRun();
            run.task = Task.findById(taskId);
            run.startedAt = Instant.now();
            run.save();
            return run.id;
        });
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        onVirtualThread(() -> {
            var run = Tx.run(() -> (TaskRun) TaskRun.findById(taskRunId));
            var agent = Tx.run(() -> (Agent) Agent.findById(mainId));
            AgentRunner.runForTask(agent, QUERY, new TaskRunSink(run), null, "jf1060-fire", null, null);
        });
    }

    private static void awaitUntil(java.util.function.BooleanSupplier condition, String what) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(20);
        assertTrue(condition.getAsBoolean(), what + " within 30s");
    }

    // The drained run releases the conversation once its own end finds nothing more queued.
    private static void awaitReleased(Long conversationId) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (ConversationQueue.isBusy(conversationId) && System.nanoTime() < deadline) Thread.sleep(20);
        ConversationQueue.releaseOwnership(conversationId);
    }

    // A turn and a fire run on their own threads with no ambient transaction; the test thread holds one.
    private static void onVirtualThread(ThrowingRunnable body) throws Exception {
        var error = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                body.run();
            } catch (Exception e) {
                error.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "the turn should complete within 30s");
        if (error.get() != null) throw error.get();
    }

    private static void deleteRecursively(Path root) {
        if (!Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (Exception _) {
                    // best-effort: a leftover workspace is rewritten by the next create
                }
            });
        } catch (Exception _) {
            // best-effort
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
