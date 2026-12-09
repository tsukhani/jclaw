import agents.AgentRunner;
import agents.ToolImages;
import agents.ToolRegistry;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import llm.routing.SubscriptionUsage;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.Tx;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * JF-865: deleting a conversation does not stop the turn going on in it, so a tool at work when the delete commits
 * saves its pictures after the delete's sweep of the agent's {@code tool-images} folder has passed. None of them stays.
 */
class ConversationDeletedDuringItsTurnTest extends FunctionalTest {

    private static final String MODEL = "jf865-model";
    private static final String SNAP = "jf865_snap";
    private static final String ASK = "Take a picture.";
    private static final String CLOSING = "Took two pictures.";
    private static final String NOT_SAVED = "[Tool image could not be read: it could not be saved in your workspace]";
    private static final long WAIT_SECONDS = 30;

    private final List<String> requests = new CopyOnWriteArrayList<>();
    /** What the tool was told of each picture it saved, in the order it saved them. */
    private final List<String> toolHeard = new CopyOnWriteArrayList<>();
    private final CountDownLatch snapping = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private HttpServer llmServer;
    private String provider;
    private Agent agent;
    private Long conversation;
    private byte[] png;

    @BeforeEach
    void setUp() throws IOException {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", """
                {"username": "admin", "password": "changeme"}
                """));
        png = ToolImagesTest.png(4, 3);
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            LlmReplyFixture.send(exchange, requests.size() == 1 ? snapCall() : reply(CLOSING));
        });
        llmServer.start();
        provider = "jf865-" + suffix();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models", "[{\"id\":\"" + MODEL + "\",\"name\":\"JF-865\","
                + "\"contextWindow\":100000,\"maxTokens\":4096,\"supportsVision\":true}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        ToolRegistryFixture.publishForTest(List.of(snapTool()));
        agent = Tx.run(() -> AgentService.create("jf865-" + suffix(), provider, MODEL));
        conversation = Tx.run(() -> ConversationService.create(Agent.findById(agent.id), "web", "peer").id);
    }

    @AfterEach
    void tearDown() throws IOException {
        released.countDown();
        try {
            if (conversation != null) ConversationQueue.forgetForTest(conversation);
            if (llmServer != null) llmServer.stop(0);
            for (var key : new String[] {".baseUrl", ".apiKey", ".models"}) ConfigService.delete("provider." + provider + key);
            CircuitBreakers.remove(LlmResilience.breakerName(provider));
            SubscriptionUsage.clearForTest(provider);
            ProviderRegistry.refresh();
            if (agent != null) deleteTree(AgentService.workspacePath(agent.name));
        } finally {
            ToolRegistryFixture.release();
        }
    }

    @Test
    void aPictureTheToolTakesAfterTheApiDeletedItsConversationIsNotKept() throws Exception {
        var turn = turn();
        assertTrue(snapping.await(WAIT_SECONDS, TimeUnit.SECONDS), "the turn never called its tool");

        assertIsOk(DELETE("/api/conversations/" + conversation));
        released.countDown();
        var result = turn.finish();

        assertEquals(List.of(), filesIn(agent));
        assertEquals(List.of(NOT_SAVED, "screenshot not saved: its conversation was deleted"), toolHeard);
        assertEquals(0L, (long) Tx.run(() -> Conversation.count("id = ?1", conversation)));
        assertEquals(2, requests.size(), "the turn runs on past the delete and asks the model again");
        assertEquals(CLOSING, result.response());
    }

    @Test
    void aDeleteThatRollsBackLeavesTheTurnToFinishAndKeepsEveryPictureItTakes() throws Exception {
        var turn = turn();
        assertTrue(snapping.await(WAIT_SECONDS, TimeUnit.SECONDS), "the turn never called its tool");

        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            ConversationService.deleteByIds(List.of(conversation));
            throw new IllegalStateException("rolled back");
        }));
        released.countDown();
        var result = turn.finish();

        assertEquals("rolled back", thrown.getMessage());
        assertEquals(CLOSING, result.response());
        assertEquals(2, requests.size());
        var files = filesIn(agent);
        assertEquals(2, files.size(), files.toString());
        var tag = Pattern.quote("-c" + conversation);
        assertTrue(Pattern.matches(Pattern.quote(ToolImages.FOLDER + "/jf865-snap-") + "\\d{13}-\\d+" + tag + "\\.png",
                files.get(0)), files.toString());
        assertTrue(Pattern.matches(Pattern.quote(ToolImages.FOLDER + "/screenshot-") + "\\d{13}" + tag + "\\.png",
                files.get(1)), files.toString());
        assertEquals(List.of(ToolImages.fileLine(files.get(0)), "screenshot saved"), toolHeard);
        assertEquals(CLOSING, Tx.run(() -> Message.<Message>find("conversation.id = ?1 AND role = ?2 ORDER BY id DESC",
                conversation, MessageRole.ASSISTANT.value).<Message>first().content));
    }

    // --- helpers ---

    /**
     * Saves a picture as an MCP tool saves one, then writes a screenshot as the screenshot tools write one, once the
     * test releases it, so the test can delete the conversation while the tool is at work.
     */
    private ToolRegistry.Tool snapTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return SNAP; }
            @Override public String description() { return "Takes a picture."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent caller) {
                snapping.countDown();
                awaitRelease();
                toolHeard.addAll(ToolImages.save(caller, "jf865-snap", png, "image/png").lines());
                try {
                    ToolImages.write(caller.name, ToolImages.screenshotFile(), png);
                    toolHeard.add("screenshot saved");
                } catch (IOException e) {
                    toolHeard.add("screenshot not saved: " + e.getMessage());
                }
                return "Took a picture.";
            }
        };
    }

    private void awaitRelease() {
        try {
            if (!released.await(WAIT_SECONDS, TimeUnit.SECONDS)) throw new IllegalStateException("never released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** A turn on the conversation, on a thread of its own, as a chat request runs one. */
    private Turn turn() {
        var convo = Tx.run(() -> Conversation.<Conversation>findById(conversation));
        var owner = Tx.run(() -> Agent.<Agent>findById(agent.id));
        var result = new AtomicReference<AgentRunner.@Nullable RunResult>();
        var failure = new AtomicReference<@Nullable Throwable>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                result.set(AgentRunner.run(owner, convo, ASK));
            } catch (RuntimeException | Error e) {
                failure.set(e);
            }
        });
        return new Turn(thread, result, failure);
    }

    private record Turn(Thread thread, AtomicReference<AgentRunner.@Nullable RunResult> result,
                        AtomicReference<@Nullable Throwable> failure) {
        AgentRunner.RunResult finish() throws InterruptedException {
            assertTrue(thread.join(Duration.ofSeconds(WAIT_SECONDS)), "the turn did not end");
            var thrown = failure.get();
            if (thrown != null) throw new AssertionError("the turn threw", thrown);
            var done = result.get();
            assertNotNull(done, "the turn returned nothing");
            return done;
        }
    }

    private static String snapCall() {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_1","type":"function","function":{"name":"%s","arguments":"{}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""".formatted(SNAP);
    }

    private static String reply(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /** What is in the agent's tool-images folder, as paths in its workspace, sorted. */
    private static List<String> filesIn(Agent agent) throws IOException {
        var folder = AgentService.workspacePath(agent.name).resolve(ToolImages.FOLDER);
        if (!Files.isDirectory(folder)) return List.of();
        try (var files = Files.list(folder)) {
            return files.map(f -> ToolImages.FOLDER + "/" + f.getFileName()).sorted().toList();
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var paths = Files.walk(dir)) {
            for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
