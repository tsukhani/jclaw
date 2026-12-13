import agents.AgentRunner;
import agents.BackgroundCompletion;
import agents.ToolContext;
import agents.ToolRegistry;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import memory.MemoryAutoCapture;
import memory.MemoryStoreFactory;
import models.Agent;
import models.AgentToolConfig;
import models.Conversation;
import models.Memory;
import models.MemoryAuthorType;
import models.Message;
import models.MessageRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.Tx;
import tools.MemoryTool;
import tools.SubagentSpawnTool;
import utils.CircuitBreakers;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * JF-76: what a turn's memories cite as their source is the USER row that turn saved, not whichever USER row is newest
 * by the time the memory is written. An inline subagent writes its task into its parent's conversation as a USER row
 * mid-turn, so the newest row can be the child's while the parent's turn still runs.
 */
class MemoryCaptureSourceTest extends UnitTest {

    private static final String MODEL = "capture-source-model";
    private static final String INLINE_CHILD = "jf76_inline_child";
    private static final String REQUEST = "Check the nginx configs, then remember where the router is.";
    private static final String CHILD_TASK = "Summarise the three nginx configs.";
    private static final String OPERATOR_FACT = "The user keeps the router upstairs";
    private static final String CHILD_FACT = "The staging nginx config reloads on deploy";
    private static final String ANNOUNCE = "Subagent completed (router check): the router is upstairs";
    private static final String ANNOUNCE_METADATA = """
            {"runId":7,"label":"router check","status":"COMPLETED","reply":"the router is upstairs",\
            "childConversationId":null,"yielded":true}""";

    private final List<String> script = new CopyOnWriteArrayList<>();
    private final List<Long> conversations = new CopyOnWriteArrayList<>();
    private HttpServer llmServer;
    private String provider;

    @BeforeEach
    void setUp() throws Exception {
        LuceneTestIndex.closedForTest();
        MemoryStoreFactory.reset();
        provider = "jf76-" + UUID.randomUUID().toString().substring(0, 8);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                LlmReplyFixture.send(exchange, script.get(Math.min(calls.getAndIncrement(), script.size() - 1)));
            } catch (Exception _) {
                exchange.close();
            }
        });
        llmServer.start();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"Capture source\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
    }

    @AfterEach
    void tearDown() {
        try {
            if (llmServer != null) llmServer.stop(0);
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + provider + suffix);
            }
            ProviderRegistry.refresh();
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
            conversations.forEach(ConversationQueue::forgetForTest);
        } finally {
            ToolRegistryFixture.release();
            LuceneTestIndex.release();
        }
    }

    @Test
    void aSyncTurnCitesTheRequestItsOwnSinkSavedThoughAnInlineChildSavedOneSince() {
        var parent = agent(null);
        var child = agent(parent);
        ToolRegistryFixture.publishForTest(List.of(inlineChild(child), new MemoryTool()));
        script.addAll(List.of(toolCall(INLINE_CHILD, "{}"), reply("Three configs, all fine."), reply("Done.")));
        var conv = conversation(parent);

        assertEquals("Done.", AgentRunner.run(parent, conv, REQUEST, null).response());

        assertEquals(List.of(REQUEST, CHILD_TASK), userRows(conv.id).stream().map(m -> m.content).toList(),
                "test precondition: the child's task is the newest USER row");
        var source = MemoryAutoCapture.captureSourceForTest(conv.id);
        assertNotNull(source, "the parent's turn requested a capture");
        var provenance = source.apply("m1");
        assertEquals(List.of(conv.id, userRows(conv.id).getFirst().id, MemoryAuthorType.HUMAN_TURN),
                java.util.Arrays.asList(provenance.sourceConversationId(), provenance.sourceMessageId(),
                        provenance.authorType()));
    }

    @Test
    void eachTurnsStoredMemoryCitesItsOwnRequestWhenAnInlineChildStoresOneInTheParentsTurn() {
        var parent = agent(null);
        var child = agent(parent);
        ToolRegistryFixture.publishForTest(List.of(inlineChild(child), new MemoryTool()));
        script.addAll(List.of(toolCall(INLINE_CHILD, "{}"), store(CHILD_FACT), reply("Three configs, all fine."),
                store(OPERATOR_FACT), reply("Done.")));
        var conv = conversation(parent);

        assertEquals("Done.", AgentRunner.run(parent, conv, REQUEST, null).response());

        var rows = userRows(conv.id);
        assertEquals(List.of(REQUEST, CHILD_TASK), rows.stream().map(m -> m.content).toList(),
                "test precondition: the child's task is the newest USER row when the parent stores");
        assertEquals(List.of(OPERATOR_FACT, "human:operator", MemoryAuthorType.HUMAN_TURN, rows.get(0).id),
                memoryOf(parent));
        assertEquals(List.of(CHILD_FACT, "process:subagent/" + child.id, MemoryAuthorType.AGENT_SYNTHESIZED,
                rows.get(1).id), memoryOf(child));
    }

    @Test
    void aWokenTurnsStoreCitesTheAnnounceItAnswersThoughAnInlineChildSavedARowSince() {
        var parent = agent(null);
        var child = agent(parent);
        ToolRegistryFixture.publishForTest(List.of(inlineChild(child), new MemoryTool()));
        script.addAll(List.of(toolCall(INLINE_CHILD, "{}"), reply("Three configs, all fine."), store(OPERATOR_FACT),
                reply("Read it.")));
        var conv = conversation(parent);
        var announce = Tx.run(() -> BackgroundCompletion.post(Conversation.findById(conv.id), ANNOUNCE,
                SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE, ANNOUNCE_METADATA).id);

        BackgroundCompletion.wake(parent, conv, announce, true);

        assertEquals("Read it.", lastReply(conv.id));
        assertEquals(List.of(ANNOUNCE, CHILD_TASK), userRows(conv.id).stream().map(m -> m.content).toList(),
                "test precondition: the child's task is the newest USER row when the parent stores");
        assertEquals(List.of(OPERATOR_FACT, announce), storedSourceOf(parent));
        // The woken turn's own text is empty: the announce it answers is the child's words, already saved.
        assertFalse(MemoryAutoCapture.captureRequestedForTest(conv.id));
    }

    @Test
    void aResumeWithNoNoticeCitesTheRowNewestAtItsStartThoughAnInlineChildSavedOneSince() {
        var parent = agent(null);
        var child = agent(parent);
        ToolRegistryFixture.publishForTest(List.of(inlineChild(child), new MemoryTool()));
        script.addAll(List.of(toolCall(INLINE_CHILD, "{}"), reply("Three configs, all fine."), store(OPERATOR_FACT),
                reply("Read it.")));
        var conv = conversation(parent);
        // Saved and not held, as a notice is once taken, or after a restart drops its wake.
        var announce = Tx.run(() -> {
            var row = ConversationService.appendMessage(Conversation.findById(conv.id), MessageRole.USER, ANNOUNCE,
                    null, null, null);
            row.messageKind = SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE;
            row.metadata = ANNOUNCE_METADATA;
            row.save();
            return row.id;
        });

        assertEquals("Read it.", AgentRunner.runYieldResume(parent, conv).response());

        assertEquals(List.of(ANNOUNCE, CHILD_TASK), userRows(conv.id).stream().map(m -> m.content).toList(),
                "test precondition: the child's task is the newest USER row when the parent stores");
        assertEquals(List.of(OPERATOR_FACT, announce), storedSourceOf(parent));
        assertFalse(MemoryAutoCapture.captureRequestedForTest(conv.id));
    }

    private Agent agent(Agent parent) {
        var name = "jf76-" + UUID.randomUUID().toString().substring(0, 8);
        var agent = Tx.run(() -> {
            var created = AgentService.create(name, provider, MODEL, null, null, false);
            if (parent != null) created.parentAgent = Agent.findById(parent.id);
            created.save();
            var grant = new AgentToolConfig();
            grant.agent = created;
            grant.toolName = "memory";
            grant.enabled = true;
            grant.save();
            return created;
        });
        ToolRegistry.invalidateDisabledToolsCache(agent);
        return agent;
    }

    private Conversation conversation(Agent agent) {
        var conv = Tx.run(() -> ConversationService.create(Agent.findById(agent.id), "web", "jf76-" + UUID.randomUUID()));
        conversations.add(conv.id);
        return conv;
    }

    /** Runs {@code child} inside its parent's conversation, as {@code subagent_spawn}'s inline mode does. */
    private static ToolRegistry.Tool inlineChild(Agent child) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return INLINE_CHILD; }
            @Override public String description() { return "Runs an inline subagent in this conversation"; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                var conv = Tx.run(() -> ConversationService.findById(ToolContext.conversationId()));
                return AgentRunner.runInParentConversation(child, conv, CHILD_TASK).response();
            }
        };
    }

    private static List<Message> userRows(Long conversationId) {
        return Tx.run(() -> {
            var rows = new ArrayList<Message>();
            for (Object o : Message.find("conversation.id = ?1 AND role = ?2 ORDER BY id", conversationId,
                    MessageRole.USER.value).fetch()) {
                rows.add((Message) o);
            }
            return rows;
        });
    }

    /** The one memory {@code agent} holds, as its text and source message. */
    private static List<Object> storedSourceOf(Agent agent) {
        var memory = memoryOf(agent);
        return java.util.Arrays.asList(memory.getFirst(), memory.getLast());
    }

    private static String lastReply(Long conversationId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 AND role = ?2 ORDER BY id DESC", conversationId,
                    MessageRole.ASSISTANT.value).fetch(1);
            return rows.getFirst().content;
        });
    }

    /** The one memory {@code agent} holds, as its text, actor, author type and source message. */
    private static List<Object> memoryOf(Agent agent) {
        return Tx.run(() -> {
            var memories = Memory.findByAgent(String.valueOf(agent.id));
            assertEquals(1, memories.size(), "one memory for " + agent.name);
            var m = memories.getFirst();
            return java.util.Arrays.asList(m.text, m.actor, m.authorType, m.sourceMessageId);
        });
    }

    private static String store(String fact) {
        return toolCall("memory", "{\\\"action\\\":\\\"store\\\",\\\"text\\\":\\\"" + fact + "\\\",\\\"category\\\":\\\"fact\\\"}");
    }

    private static String toolCall(String tool, String escapedArgs) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_%s","type":"function","function":{"name":"%s","arguments":"%s"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}"""
                .formatted(UUID.randomUUID().toString().substring(0, 8), tool, escapedArgs);
    }

    private static String reply(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content);
    }
}
