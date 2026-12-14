import agents.AgentRunner;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import controllers.ApiChatController;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.mvc.Http;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import utils.CircuitBreakers;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * JF-951's race through a real {@code POST /api/chat/stream} whose client drops its connection (JF-1046):
 * {@link UnqueuedChatUploadsTest} sets the cancel flag the drop sets instead, as a FunctionalTest request has no
 * connection to drop. The message goes to the test JVM's server over a socket of the test's own, which it then closes.
 *
 * <p>The fork's {@code SseStream} notices a drop only when a write fails, and before the turn saves its request the
 * stream writes only its heartbeat. So the turn is held at its save, the heartbeat comes every {@link #HEARTBEAT} in
 * place of 15 s, and the client closes after the first one: a later one fails and cancels the turn.
 */
class DroppedChatStreamUploadsTest extends FunctionalTest {

    private static final String MODEL = "jf1046-model";
    private static final String REPLY = "Read it.";
    private static final String DROP_NOTICED =
            "Chat stream closed by the client before the turn finished — canceling the turn";
    private static final Duration HEARTBEAT = Duration.ofMillis(250);
    /** Many heartbeats, so a loaded machine still notices the drop well inside it. */
    private static final Duration DROP_WAIT = Duration.ofSeconds(10);
    /** How long a held turn waits for the test, past {@link #DROP_WAIT}, so a failed test never wedges its thread. */
    private static final Duration HOLD_LIMIT = Duration.ofSeconds(30);

    private final List<Runnable> observers = new ArrayList<>();
    private final List<Path> uploads = new ArrayList<>();
    private final List<JsonObject> modelRequests = new CopyOnWriteArrayList<>();
    private HttpServer llmServer;
    private ExecutorService serverThreads;
    private String provider;
    private Agent agent;
    private Conversation convo;
    private String sessionCookie;

    @BeforeEach
    void setUp() throws Exception {
        observers.add(ApiChatController.heartbeatChatStreamsEveryForTest(HEARTBEAT));
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        var login = POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}");
        assertIsOk(login);
        sessionCookie = login.cookies.values().stream().map(c -> c.name + "=" + c.value)
                .collect(Collectors.joining("; "));

        provider = "jf1046-" + UUID.randomUUID().toString().substring(0, 8);
        // A real port: the turn runs on the server's threads, where no HttpFactories binding reaches.
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverThreads = Executors.newCachedThreadPool();
        llmServer.setExecutor(serverThreads);
        llmServer.createContext("/chat/completions", exchange -> {
            try {
                modelRequests.add(JsonParser.parseString(
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject());
                LlmReplyFixture.send(exchange, completion(REPLY));
            } catch (Exception _) {
                exchange.close();
            }
        });
        llmServer.start();
        var baseUrl = "http://127.0.0.1:" + llmServer.getAddress().getPort();
        Tx.run(() -> {
            ConfigService.set("provider." + provider + ".baseUrl", baseUrl);
            ConfigService.set("provider." + provider + ".apiKey", "sk-test");
            ConfigService.set("provider." + provider + ".models",
                    "[{\"id\":\"" + MODEL + "\",\"name\":\"Dropped stream\",\"contextWindow\":100000,\"maxTokens\":4096}]");
            return null;
        });
        // refresh() returns at once while another thread's refresh runs, and that one may predate this commit.
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) {
            ProviderRegistry.refresh();
            if (ProviderRegistry.get(provider) == null) Thread.sleep(20);
        }
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        agent = Tx.run(() -> {
            var created = AgentService.create(provider, provider, MODEL);
            created.enabled = true;
            created.save();
            return created;
        });
        convo = Tx.run(() -> ConversationService.create(Agent.findById(agent.id), "web", "admin"));
    }

    @AfterEach
    void tearDown() throws IOException {
        observers.forEach(Runnable::run);
        if (llmServer != null) llmServer.stop(0);
        if (serverThreads != null) serverThreads.shutdownNow();
        Tx.run(() -> {
            for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                ConfigService.delete("provider." + provider + suffix);
            }
            return null;
        });
        ProviderRegistry.refresh();
        CircuitBreakers.remove(LlmResilience.breakerName(provider));
        if (convo != null) ConversationQueue.forgetForTest(convo.id);
        if (agent != null) deleteTree(AgentService.workspacePath(agent.name));
        uploads.forEach(DroppedChatStreamUploadsTest::deleteTree);
    }

    @Test
    void aStopBetweenAChatStreamsDropAndItsSaveListsTheRequestAndQueueAgainSendsItWithItsUpload() throws Exception {
        var sent = upload("sent.txt");
        var beforeSave = heldBeforeItsRequestIsSaved();
        var settled = new CountDownLatch(1);
        observers.add(AgentRunner.observeUnsavedRequestsForTest(id -> {
            if (id.equals(convo.id)) settled.countDown();
        }));

        assertEquals(List.of(droppedEvent()), sendThenDrop("A", sent, beforeSave));
        var stop = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
        beforeSave.release();

        assertBody(stopped(), stop);
        assertTrue(settled.await(10, TimeUnit.SECONDS), "the stopped turn gave up its unsaved request");
        assertEquals(List.of(leaf(sent)), staged());
        var interrupted = interrupted();
        assertEquals(List.of(listed("A", "sent.txt")), interrupted.stream().map(this::withoutIdAndTime).toList());

        var requeue = POST("/api/conversations/" + convo.id + "/queue/interrupted/"
                + interrupted.getFirst().get("id").getAsLong() + "/requeue", "application/json", "{}");

        var started = new JsonObject();
        started.addProperty("result", "started");
        assertBody(started, requeue);
        awaitIdle();
        assertEquals(List.of(), staged());
        assertEquals(List.of(leaf(sent)), files(AgentService.acquireWorkspacePath(agent.name,
                "attachments/" + convo.id)));
        assertEquals(List.of(row("user", "A", sent), row("assistant", REPLY)), messages());
        assertEquals(List.of("A\n[Attached file: sent.txt — workspace:" + agent.name + "/attachments/" + convo.id + "/"
                + leaf(sent) + "]"), modelPrompts());
    }

    @Test
    void aChatStreamDroppedBeforeItsSaveDeletesItsUploadAndAStopAfterListsNothing() throws Exception {
        var sent = upload("sent.txt");
        var beforeSave = heldBeforeItsRequestIsSaved();
        var unsaved = new Hold();
        observers.add(AgentRunner.observeUnsavedRequestsForTest(id -> {
            if (id.equals(convo.id)) unsaved.hold();
        }));

        assertEquals(List.of(droppedEvent()), sendThenDrop("A", sent, beforeSave));
        beforeSave.release();
        unsaved.awaitReached();
        var stop = POST("/api/conversations/" + convo.id + "/stop", "application/json", "{}");
        unsaved.release();

        assertBody(stopped(), stop);
        awaitIdle();
        assertEquals(List.of(), interrupted());
        assertEquals(List.of(), staged());
        assertEquals(List.of(), messages());
        assertEquals(List.of(), modelPrompts());
    }

    // ── helpers ──

    /** Holds the turn's thread at a seam, the first time it gets there, until the test lets it go. */
    private final class Hold {
        private final AtomicBoolean taken = new AtomicBoolean();
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        Hold() {
            // A failed test still frees the turn's thread, so it writes nothing once the test has ended.
            observers.add(released::countDown);
        }

        void hold() {
            if (!taken.compareAndSet(false, true)) return;
            reached.countDown();
            try {
                released.await(HOLD_LIMIT.toSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }

        void awaitReached() throws InterruptedException {
            assertTrue(reached.await(10, TimeUnit.SECONDS), "the turn reached the seam");
        }

        void release() {
            released.countDown();
        }
    }

    /** Holds the conversation's first turn just before it saves its request's USER row. */
    private Hold heldBeforeItsRequestIsSaved() {
        var hold = new Hold();
        observers.add(AgentRunner.observeRequestSavesForTest(id -> {
            if (id.equals(convo.id)) hold.hold();
        }));
        return hold;
    }

    /**
     * Sends {@code text} with {@code file} on a chat stream of its own, as the chat page sends a message, reads the
     * stream's head and first heartbeat while its turn waits at {@code beforeSave}, closes the connection, and returns
     * once the server has logged the drop: what it logged about the stream meanwhile.
     */
    private List<EventLogger.Captured> sendThenDrop(String text, JsonObject file, Hold beforeSave) {
        var port = Integer.parseInt(Play.configuration.getProperty("http.port"));
        return EventLogger.captureMatchingForTest(e -> agent.name.equals(e.agentId()) && "llm".equals(e.category()),
                seen -> {
                    try (var socket = new Socket("127.0.0.1", port)) {
                        socket.setSoTimeout((int) DROP_WAIT.toMillis());
                        var body = send(text, file).getBytes(StandardCharsets.UTF_8);
                        var request = "POST /api/chat/stream HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                                + "Content-Type: application/json\r\nAccept: text/event-stream\r\n"
                                + "Cookie: " + sessionCookie + "\r\nContent-Length: " + body.length + "\r\n\r\n";
                        var out = socket.getOutputStream();
                        out.write(request.getBytes(StandardCharsets.US_ASCII));
                        out.write(body);
                        out.flush();
                        beforeSave.awaitReached();
                        var established = readThrough(socket.getInputStream(), ": keep-alive\n\n");
                        var head = established.substring(0, established.indexOf("\r\n\r\n"));
                        var lines = List.of(head.split("\r\n"));
                        assertEquals("HTTP/1.1 200 OK", lines.getFirst());
                        assertEquals(List.of("text/event-stream; charset=utf-8"), lines.stream()
                                .filter(l -> l.toLowerCase(Locale.ROOT).startsWith("content-type:"))
                                .map(l -> l.substring("content-type:".length()).trim()).toList());
                        assertEquals("e\r\n: keep-alive\n\n", established.substring(head.length() + 4));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                    var deadline = System.nanoTime() + DROP_WAIT.toNanos();
                    while (seen.isEmpty() && System.nanoTime() < deadline) {
                        try {
                            Thread.sleep(50);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(e);
                        }
                    }
                });
    }

    /** What the stream sent, from its status line through the first {@code marker}. */
    private static String readThrough(InputStream in, String marker) throws IOException {
        var read = new StringBuilder();
        int b;
        while (read.indexOf(marker) < 0 && (b = in.read()) != -1) read.append((char) b);
        return read.toString();
    }

    private EventLogger.Captured droppedEvent() {
        return new EventLogger.Captured("INFO", "llm", agent.name, "web", DROP_NOTICED, null);
    }

    /** A file staged through Chat's upload route, as the page stages one ahead of its send: the entry it sends back. */
    private JsonObject upload(String filename) throws IOException {
        var dir = Files.createTempDirectory("jf1046-upload");
        uploads.add(dir);
        var file = dir.resolve(filename);
        Files.writeString(file, "contents of " + filename);
        var params = new HashMap<String, String>();
        params.put("agentId", String.valueOf(agent.id));
        var files = new HashMap<String, File>();
        files.put("files", file.toFile());
        var response = POST("/api/chat/upload", params, files);
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("files").get(0)
                .getAsJsonObject();
    }

    private String send(String text, JsonObject file) {
        var attachments = new JsonArray();
        attachments.add(file);
        var body = new JsonObject();
        body.addProperty("agentId", agent.id);
        body.addProperty("conversationId", convo.id);
        body.addProperty("message", text);
        body.add("attachments", attachments);
        return body.toString();
    }

    /** The conversation's Interrupted entries, as the Queue panel reads them. */
    private List<JsonObject> interrupted() {
        var response = GET("/api/conversations/" + convo.id + "/queue");
        assertIsOk(response);
        var out = new ArrayList<JsonObject>();
        JsonParser.parseString(getContent(response)).getAsJsonObject().getAsJsonArray("interrupted")
                .forEach(e -> out.add(e.getAsJsonObject()));
        return out;
    }

    private JsonObject withoutIdAndTime(JsonObject entry) {
        var copy = entry.deepCopy();
        copy.remove("id");
        copy.remove("interruptedAt");
        return copy;
    }

    private static JsonObject listed(String text, String... names) {
        var attachmentNames = new JsonArray();
        for (var name : names) attachmentNames.add(name);
        var entry = new JsonObject();
        entry.addProperty("text", text);
        entry.add("attachmentNames", attachmentNames);
        entry.add("interruptedFor", JsonNull.INSTANCE);
        entry.add("markerMessageId", JsonNull.INSTANCE);
        return entry;
    }

    /** Each row Chat shows for the conversation: its role, its text, and the id and name of each file it carries. */
    private List<List<String>> messages() {
        var response = GET("/api/conversations/" + convo.id + "/messages");
        assertIsOk(response);
        var rows = new ArrayList<List<String>>();
        for (JsonElement element : JsonParser.parseString(getContent(response)).getAsJsonArray()) {
            var message = element.getAsJsonObject();
            var row = new ArrayList<String>();
            row.add(message.get("role").getAsString());
            row.add(message.get("content").getAsString());
            if (message.has("attachments")) {
                for (var a : message.getAsJsonArray("attachments")) {
                    row.add(a.getAsJsonObject().get("uuid").getAsString());
                    row.add(a.getAsJsonObject().get("originalFilename").getAsString());
                }
            }
            rows.add(row);
        }
        return rows;
    }

    private static List<String> row(String role, String content, JsonObject... files) {
        var row = new ArrayList<String>();
        row.add(role);
        row.add(content);
        for (var file : files) {
            row.add(file.get("attachmentId").getAsString());
            row.add(file.get("originalFilename").getAsString());
        }
        return row;
    }

    /** The first user message of each call the model got: the request that call answered. */
    private List<String> modelPrompts() {
        var prompts = new ArrayList<String>();
        for (var request : modelRequests) {
            for (var element : request.getAsJsonArray("messages")) {
                var message = element.getAsJsonObject();
                if (!"user".equals(message.get("role").getAsString())) continue;
                var content = message.get("content");
                prompts.add(content.isJsonArray()
                        ? content.getAsJsonArray().get(0).getAsJsonObject().get("text").getAsString()
                        : content.getAsString());
                break;
            }
        }
        return prompts;
    }

    private static String leaf(JsonObject file) {
        return file.get("attachmentId").getAsString() + ".txt";
    }

    /** What the agent's staging folder holds, by name. */
    private List<String> staged() {
        return files(AgentService.acquireWorkspacePath(agent.name, "attachments/staging"));
    }

    private static List<String> files(Path dir) {
        if (!Files.isDirectory(dir)) return List.of();
        try (var files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static JsonObject stopped() {
        var stopped = new JsonObject();
        stopped.addProperty("stopped", true);
        return stopped;
    }

    /** Until no turn holds the conversation, so its thread writes nothing once the test has ended. */
    private void awaitIdle() throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (ConversationQueue.isBusy(convo.id) && System.nanoTime() < deadline) Thread.sleep(20);
        assertFalse(ConversationQueue.isBusy(convo.id), "the turn released its conversation");
    }

    private static void assertBody(JsonObject expected, Http.Response response) {
        assertIsOk(response);
        assertEquals(expected, JsonParser.parseString(getContent(response)));
    }

    private static String completion(String content) {
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", content);
        var choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("message", message);
        choice.addProperty("finish_reason", "stop");
        var choices = new JsonArray();
        choices.add(choice);
        var usage = new JsonObject();
        usage.addProperty("prompt_tokens", 120);
        usage.addProperty("completion_tokens", 4);
        usage.addProperty("total_tokens", 124);
        var completion = new JsonObject();
        completion.add("choices", choices);
        completion.add("usage", usage);
        return completion.toString();
    }

    private static void deleteTree(Path root) {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
