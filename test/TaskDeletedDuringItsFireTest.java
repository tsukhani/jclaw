import agents.ToolImages;
import agents.ToolRegistry;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import llm.routing.SubscriptionUsage;
import models.Agent;
import models.Task;
import models.TaskRun;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.EventLogger;
import services.TaskExecutor;
import services.TaskWriteService;
import services.Tx;
import tools.TaskTool;
import utils.AppClock;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;
import java.util.regex.Pattern;

/**
 * JF-862: deleting a task while one of its fires is going stops that fire at its next check once the delete commits,
 * unless the fire deleted its own task, and no picture the fire saves after the delete stays in the agent's workspace,
 * even one its tool was already taking.
 */
class TaskDeletedDuringItsFireTest extends FunctionalTest {

    private static final String MODEL = "jf862-model";
    private static final String SNAP = "jf862_snap";
    private static final String SEND = "jf862_send";
    private static final String CLOSING = "Took two pictures.";
    private static final String NOT_SAVED = "[Tool image could not be read: it could not be saved in your workspace]";
    private static final long WAIT_SECONDS = 30;

    private final List<String> requests = new CopyOnWriteArrayList<>();
    /** The stub model's answer to its {@code n}th request, counting from 1. */
    private volatile IntFunction<String> script = n -> n <= 2 ? toolCall(n, SNAP, "{}") : reply(CLOSING);
    /** What the fire sent through {@link #SEND}, in order. */
    private final List<String> sent = new CopyOnWriteArrayList<>();
    /** What the tool was told of each picture it saved, in the order it saved them. */
    private final List<String> toolHeard = new CopyOnWriteArrayList<>();
    private final AtomicInteger snaps = new AtomicInteger();
    private final CountDownLatch snapping = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private HttpServer llmServer;
    private String provider;
    private Agent agent;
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
            LlmReplyFixture.send(exchange, script.apply(requests.size()));
        });
        llmServer.start();
        provider = "jf862-" + suffix();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models", "[{\"id\":\"" + MODEL + "\",\"name\":\"JF-862\","
                + "\"contextWindow\":100000,\"maxTokens\":4096,\"supportsVision\":true}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        ToolRegistryFixture.publishForTest(List.of(snapTool(), sendTool(), new TaskTool()));
        agent = Tx.run(() -> AgentService.create("jf862-" + suffix(), provider, MODEL));
    }

    @AfterEach
    void tearDown() throws IOException {
        released.countDown();
        try {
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
    void aPictureTheToolTakesAfterTheApiDeletedItsTaskIsNotKept() throws Exception {
        var task = task();
        var fire = fire(task);
        var run = runOnceTheToolIsTakingAPicture(task);

        assertIsOk(DELETE("/api/tasks/" + task));
        released.countDown();
        fire.finish();

        assertEquals(List.of(), filesIn(agent));
        assertEquals(List.of(NOT_SAVED, "screenshot not saved: its task run was deleted"), toolHeard);
        assertEquals(0L, (long) Tx.run(() -> TaskRun.count("id = ?1", run)));
    }

    @Test
    void theApiDeleteStopsTheFireAtItsNextCheckSoTheModelIsAskedNothingMore() throws Exception {
        var task = task();
        var fire = fire(task);
        var run = new AtomicReference<@Nullable Long>();

        var logged = EventLogger.captureMatchingForTest(e -> e.message().startsWith(cancelLine(run.get())), _ -> {
            try {
                run.set(runOnceTheToolIsTakingAPicture(task));
                assertIsOk(DELETE("/api/tasks/" + task));
                released.countDown();
                fire.finish();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });

        assertEquals(1, requests.size(), "a request after the delete");
        assertEquals(1, snaps.get(), "a picture taken after the delete");
        assertEquals(List.of(cancelLine(run.get()) + "canceled: its task was deleted"),
                logged.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void anOperatorsCancelOfTheRunIsLoggedAsTheOperatorsNotAsADelete() throws Exception {
        var task = task();
        var fire = fire(task);
        var run = new AtomicReference<@Nullable Long>();

        var logged = EventLogger.captureMatchingForTest(e -> e.message().startsWith(cancelLine(run.get())), _ -> {
            try {
                run.set(runOnceTheToolIsTakingAPicture(task));
                assertIsOk(POST("/api/task-runs/" + run.get() + "/cancel"));
                released.countDown();
                fire.finish();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });

        assertEquals(1, requests.size(), "a request after the cancel");
        assertEquals(List.of(cancelLine(run.get()) + "canceled by operator"),
                logged.stream().map(EventLogger.Captured::message).toList());
    }

    @Test
    void aFireThatDeletesItsOwnTaskGoesOnToItsNextStepsAndKeepsNoPictureItTakesAfter() throws Exception {
        released.countDown();
        var task = task();
        var name = Tx.run(() -> Task.<Task>findById(task).name);
        script = n -> switch (n) {
            case 1 -> toolCall(n, "task_manager", "{\"action\": \"deleteTask\", \"name\": \"" + name + "\"}");
            case 2 -> toolCall(n, SNAP, "{}");
            case 3 -> toolCall(n, SEND, "{\"text\": \"I deleted my task.\"}");
            default -> reply(CLOSING);
        };

        fire(task).finish();

        assertEquals(4, requests.size());
        assertEquals("Task '" + name + "' deleted.", lastMessage(requests.get(1)));
        assertEquals(List.of("I deleted my task."), sent);
        assertEquals(List.of(), filesIn(agent));
        assertEquals(List.of(NOT_SAVED, "screenshot not saved: its task run was deleted"), toolHeard);
        assertEquals(0L, (long) Tx.run(() -> Task.count("id = ?1", task)));
    }

    @Test
    void theTaskToolsDeleteStopsTheFireAndKeepsNoPictureItTakesAfter() throws Exception {
        var task = task();
        var fire = fire(task);
        runOnceTheToolIsTakingAPicture(task);
        var name = Tx.run(() -> Task.<Task>findById(task).name);

        var result = new TaskTool().execute("{\"action\": \"deleteTask\", \"name\": \"" + name + "\"}",
                Tx.run(() -> Agent.<Agent>findById(agent.id)));
        released.countDown();
        fire.finish();

        assertEquals("Task '" + name + "' deleted.", result);
        assertEquals(List.of(), filesIn(agent));
        assertEquals(List.of(NOT_SAVED, "screenshot not saved: its task run was deleted"), toolHeard);
        assertEquals(1, requests.size(), "a request after the delete");
        assertEquals(1, snaps.get(), "a picture taken after the delete");
    }

    @Test
    void aDeleteThatRollsBackLeavesTheFireToFinishAndKeepsEveryPictureItTakes() throws Exception {
        var task = task();
        var fire = fire(task);
        var run = runOnceTheToolIsTakingAPicture(task);

        var thrown = assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            TaskWriteService.deleteWithHistory(Task.findById(task));
            throw new IllegalStateException("rolled back");
        }));
        released.countDown();
        fire.finish();

        assertEquals("rolled back", thrown.getMessage());
        assertEquals(3, requests.size());
        assertEquals(2, snaps.get());
        var files = filesIn(agent);
        assertEquals(3, files.size(), files.toString());
        var tag = Pattern.quote("-t" + run);
        assertTrue(Pattern.matches(Pattern.quote(ToolImages.FOLDER + "/jf862-snap-") + "\\d{13}-\\d+" + tag + "\\.png",
                files.get(0)), files.toString());
        assertTrue(Pattern.matches(Pattern.quote(ToolImages.FOLDER + "/jf862-snap-") + "\\d{13}-\\d+" + tag + "\\.png",
                files.get(1)), files.toString());
        assertTrue(Pattern.matches(Pattern.quote(ToolImages.FOLDER + "/screenshot-") + "\\d{13}" + tag + "\\.png",
                files.get(2)), files.toString());
        assertEquals(3, toolHeard.size(), toolHeard.toString());
        assertEquals("screenshot saved", toolHeard.get(1));
        assertEquals(Set.of(ToolImages.fileLine(files.get(0)), ToolImages.fileLine(files.get(1))),
                Set.of(toolHeard.get(0), toolHeard.get(2)));
        assertEquals(List.of(TaskRun.Status.COMPLETED.name(), CLOSING), Tx.run(() -> {
            TaskRun closed = TaskRun.findById(run);
            return List.of(closed.status.name(), closed.outputSummary);
        }));
    }

    // --- helpers ---

    /**
     * Takes a picture as an MCP tool saves one and, the first time, a screenshot as the screenshot tools write one; the
     * first call waits until the test releases it, so the test can delete the task while the tool is at work.
     */
    private ToolRegistry.Tool snapTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return SNAP; }
            @Override public String description() { return "Takes a picture."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent caller) {
                var first = snaps.incrementAndGet() == 1;
                if (first) {
                    snapping.countDown();
                    awaitRelease();
                }
                toolHeard.addAll(ToolImages.save(caller, "jf862-snap", png, "image/png").lines());
                if (first) {
                    try {
                        ToolImages.write(caller.name, ToolImages.screenshotFile(), png);
                        toolHeard.add("screenshot saved");
                    } catch (IOException e) {
                        toolHeard.add("screenshot not saved: " + e.getMessage());
                    }
                }
                return "Took a picture.";
            }
        };
    }

    /** Records the text it is given, as a tool that sends a message would send it. */
    private ToolRegistry.Tool sendTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return SEND; }
            @Override public String description() { return "Sends a message."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of("text", Map.of("type", "string")),
                        "required", List.of("text"));
            }
            @Override public String execute(String argsJson, Agent caller) {
                sent.add(JsonParser.parseString(argsJson).getAsJsonObject().get("text").getAsString());
                return "Sent.";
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

    private Long task() {
        return Tx.run(() -> {
            var task = new Task();
            task.agent = Agent.findById(agent.id);
            task.name = "jf862-task-" + suffix();
            task.description = "Take two pictures.";
            task.type = Task.Type.IMMEDIATE;
            task.status = Task.Status.PENDING;
            task.scheduledAt = AppClock.now();
            task.save();
            return task.id;
        });
    }

    /** A fire of {@code taskId} on a thread of its own, as db-scheduler runs one. */
    private static Fire fire(Long taskId) {
        var task = Tx.run(() -> Task.<Task>findById(taskId));
        var failure = new AtomicReference<@Nullable Throwable>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                TaskExecutor.runTask(task);
            } catch (RuntimeException | Error e) {
                failure.set(e);
            }
        });
        return new Fire(thread, failure);
    }

    private record Fire(Thread thread, AtomicReference<@Nullable Throwable> failure) {
        void finish() throws InterruptedException {
            assertTrue(thread.join(java.time.Duration.ofSeconds(WAIT_SECONDS)), "the fire did not end");
            var thrown = failure.get();
            if (thrown != null) throw new AssertionError("the fire threw", thrown);
        }
    }

    /** The fire's run, once its tool has started on the first picture. */
    private Long runOnceTheToolIsTakingAPicture(Long taskId) throws InterruptedException {
        assertTrue(snapping.await(WAIT_SECONDS, TimeUnit.SECONDS), "the fire never called its tool");
        return Tx.run(() -> TaskRun.<TaskRun>find("task.id = ?1", taskId).<TaskRun>first().id);
    }

    private static String toolCall(int call, String tool, String argsJson) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_%d","type":"function","function":{"name":"%s","arguments":%s}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}"""
                .formatted(call, tool, new JsonPrimitive(argsJson));
    }

    /** The content of the last message in chat completion request {@code body}. */
    private static String lastMessage(String body) {
        var messages = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
        return messages.get(messages.size() - 1).getAsJsonObject().get("content").getAsString();
    }

    /** How the fire's log line on its cancel begins. */
    private static String cancelLine(@Nullable Long run) {
        return "TaskExecutor.runTask: task run " + run + " ";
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
