import agents.AgentRunner;
import agents.DangerousActionGate;
import agents.QueueDrainOrchestrator;
import agents.SystemPromptAssembler;
import agents.TaskRunSink;
import agents.ToolContext;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.ProviderRegistry;
import memory.MemoryProvenance;
import memory.MemoryStoreFactory;
import models.Agent;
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
 * memory, no recalled memory but that chat's guest rows, and no USER.md or BOOTSTRAP.md. Every other turn, and every
 * other agent's, is sent what it was before. Read off the request the model is sent, on each path a turn takes.
 */
class MainGuestTurnPromptTest extends TransactionalUnitTest {

    private static final String REPLY = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":10,"completion_tokens":5}}""";
    private static final String QUERY = "kayak";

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

    // Own provider name: breakers are keyed by provider in a process-global registry.
    private final String provider = "main-guest-" + UUID.randomUUID().toString().substring(0, 8);
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private HttpServer llmServer;
    private Long mainId;
    private Long otherId;

    /** One chat request as the model received it: the system prompt, then the trailing message recall rides in. */
    private record Request(String systemPrompt, String lastMessage) {}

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
            if (system.contains("## Your Role")) {
                requests.add(new Request(system, last != null && last.isJsonPrimitive() ? last.getAsString() : ""));
            }
            LlmReplyFixture.send(exchange, REPLY);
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

    // ── task fires of main are judged as before: their memories are never a guest's ──

    @Test
    void aFireOfATaskMadeInTheWebChatIsSentTheOwnersView() throws Exception {
        assertEquals(ownerView(), fireTask(newTask(mainId, "web")));
    }

    @Test
    void aFireOfATaskTheOwnerMadeInTheirTelegramDmIsSentTheOwnersView() throws Exception {
        var taskId = taskMadeOn(mainId, "telegram", OWNER_DM, true, "jf1060-owner-dm");

        assertEquals(ownerView(), fireTask(taskId));
    }

    // ── harness ──

    private Sent lastSent() {
        assertFalse(requests.isEmpty(), "the turn called the model");
        var request = requests.getLast();
        var system = request.systemPrompt();
        var persona = ALL_PERSONA.stream().filter(f -> system.contains(PERSONA.get(f)))
                .sorted(Comparator.comparingInt(f -> system.indexOf(PERSONA.get(f)))).toList();
        var recalled = new TreeSet<String>();
        for (var line : bullets(request.lastMessage(), SystemPromptAssembler.RECALL_HEADING)) {
            recalled.add(line.replaceFirst("^\\[[a-z]+] ", ""));
        }
        return new Sent(persona, bullets(system, SystemPromptAssembler.CORE_MEMORY_HEADING), recalled);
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
        onVirtualThread(() -> DangerousActionGate.withOwnerInitiated(ownerInitiated, () -> {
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
            onVirtualThread(() -> DangerousActionGate.withOwnerInitiated(ownerInitiated, () -> {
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
            reply.set(DangerousActionGate.withOwnerInitiated(ownerInitiated, () -> ToolContext.withConversation(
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
        assertEquals(before + 1, requests.size(), "the fire made one model call");
        return lastSent();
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
