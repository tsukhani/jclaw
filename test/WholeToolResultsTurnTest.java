import agents.AgentRunner;
import agents.ResultRoom;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.Tx;
import services.compression.ContentHash;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * JF-1745: what each request of a turn carries of the tool results the model has already read. They stay whole while
 * the request is under the limit, which follows the model's window, and are shortened together once it passes.
 */
class WholeToolResultsTurnTest extends TransactionalUnitTest {

    private static final String MODEL = "test-model";
    private static final String ANSWER = "All three lists are read.";

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private String providerName;
    private String agentName;

    @BeforeEach
    void setup() {
        ToolRegistryFixture.canonicalForTest();
    }

    @AfterEach
    void teardown() {
        try {
            if (server != null) server.stop(0);
            ConfigService.delete(ResultRoom.PERCENT_KEY);
            if (providerName != null) {
                for (var field : List.of("baseUrl", "apiKey", "models")) {
                    ConfigService.delete("provider." + providerName + "." + field);
                }
                ProviderRegistry.refresh();
                CircuitBreakers.remove(LlmResilience.breakerName(providerName));
            }
            if (agentName != null) deleteDir(AgentService.workspacePath(agentName));
        } finally {
            ToolRegistryFixture.release();
        }
    }

    @Test
    void aSyncTurnSendsAReadResultWholeInEveryLaterRound() throws Exception {
        var convo = turnReadingThreeLists(1_000_000);

        runSync(convo);

        assertEquals(4, bodies.size());
        assertEquals(List.of(list("a"), list("b"), list("c")), results(bodies.get(3)));
    }

    @Test
    void aStreamedTurnSendsAReadResultWholeInEveryLaterRound() throws Exception {
        var convo = turnReadingThreeLists(1_000_000);

        assertEquals(ANSWER, runStreamed(convo));

        assertEquals(4, bodies.size());
        assertEquals(List.of(list("a"), list("b"), list("c")), results(bodies.get(3)));
    }

    @Test
    void zeroPercentShortensAResultInTheRoundAfterItWasRead() throws Exception {
        ConfigService.set(ResultRoom.PERCENT_KEY, "0");
        var convo = turnReadingThreeLists(1_000_000);

        runSync(convo);

        assertEquals(List.of(list("a")), results(bodies.get(1)), "not read yet");
        assertEquals(List.of(true, false), shortened(bodies.get(2), "a", "b"));
        assertEquals(List.of(true, true, false), shortened(bodies.get(3), "a", "b", "c"));
    }

    @Test
    void aModelWithNoKnownWindowShortensAResultInTheRoundAfterItWasRead() throws Exception {
        var convo = turnReadingThreeLists(0);

        runSync(convo);

        assertEquals(List.of(true, true, false), shortened(bodies.get(3), "a", "b", "c"));
    }

    @Test
    void aTurnPastItsLimitShortensEveryResultReadSoFarInOneRequest() throws Exception {
        ConfigService.set(ResultRoom.PERCENT_KEY, "5"); // room for two of the lists past the system prompt and tools, not three
        var convo = turnReadingThreeLists(1_000_000);

        runSync(convo);

        assertEquals(List.of(list("a"), list("b")), results(bodies.get(2)), "under the limit, both whole");
        assertEquals(List.of(true, true, false), shortened(bodies.get(3), "a", "b", "c"),
                "past it, both read results are shortened at once and the unread one is not");
    }

    // ─── harness ─────────────────────────────────────────────────────────────

    /** A JSON list of about 2,000 tokens: above the compression floor, under the first-view cap. */
    private static String list(String name) {
        return IntStream.range(0, 100)
                .mapToObj(i -> "{\"id\":" + i + ",\"title\":\"List " + name + " row " + i
                        + " with a fairly long descriptive title that repeats\"}")
                .collect(Collectors.joining(",", "[", "]"));
    }

    private Conversation turnReadingThreeLists(int contextWindow) throws IOException {
        var replies = List.of(read("a"), read("b"), read("c"), answer());
        var next = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            LlmReplyFixture.send(exchange, replies.get(Math.min(next.getAndIncrement(), replies.size() - 1)));
        });
        server.start();
        providerName = "jf1745-" + System.nanoTime();
        ConfigService.set("provider." + providerName + ".baseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        ConfigService.set("provider." + providerName + ".apiKey", "sk-test");
        ConfigService.set("provider." + providerName + ".models", "[{\"id\":\"" + MODEL
                + "\",\"name\":\"Test\",\"contextWindow\":" + contextWindow + ",\"maxTokens\":4096}]");
        ProviderRegistry.refresh();
        agentName = "jf1745-agent-" + System.nanoTime();
        var agent = AgentService.create(agentName, providerName, MODEL);
        agent.compressionEnabled = true;
        agent.save();
        for (var name : List.of("a", "b", "c")) {
            var file = AgentService.workspacePath(agentName).resolve(name + ".json");
            Files.createDirectories(file.getParent());
            Files.writeString(file, list(name));
        }
        var convo = ConversationService.create(agent, "web", "jf1745-peer-" + System.nanoTime());
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return convo;
    }

    private static String read(String name) {
        var args = new JsonObject();
        args.addProperty("action", "readFile");
        args.addProperty("path", name + ".json");
        var function = new JsonObject();
        function.addProperty("name", "filesystem");
        function.addProperty("arguments", args.toString());
        var call = new JsonObject();
        call.addProperty("id", name);
        call.addProperty("type", "function");
        call.add("function", function);
        var calls = new JsonArray();
        calls.add(call);
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.add("tool_calls", calls);
        return completion(message, "tool_calls");
    }

    private static String answer() {
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", ANSWER);
        return completion(message, "stop");
    }

    private static String completion(JsonObject message, String finishReason) {
        var choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("message", message);
        choice.addProperty("finish_reason", finishReason);
        var choices = new JsonArray();
        choices.add(choice);
        var body = new JsonObject();
        body.addProperty("id", "cmpl-1");
        body.addProperty("model", MODEL);
        body.add("choices", choices);
        return body.toString();
    }

    /** The tool results a request carries, oldest first. */
    private static List<String> results(String body) {
        return JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages").asList().stream()
                .map(m -> m.getAsJsonObject()).filter(m -> "tool".equals(m.get("role").getAsString()))
                .map(m -> m.get("content").getAsString()).toList();
    }

    /** Whether each named list, in order, reached the model shortened under its own handle rather than whole. */
    private static List<Boolean> shortened(String body, String... names) {
        var sent = results(body);
        assertEquals(names.length, sent.size());
        return IntStream.range(0, names.length).mapToObj(i -> {
            if (list(names[i]).equals(sent.get(i))) return false;
            assertTrue(sent.get(i).endsWith("[compressed — call ccr_retrieve(\"" + ContentHash.handle(list(names[i]))
                    + "\") for the full original]"), "neither whole nor shortened: " + sent.get(i));
            return true;
        }).toList();
    }

    private static void runSync(Conversation convo) throws Exception {
        var agentId = convo.agent.id;
        var convoId = convo.id;
        var reply = new AtomicReference<String>();
        var error = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var agent = Tx.run(() -> (Agent) Agent.findById(agentId));
                var conversation = Tx.run(() -> (Conversation) Conversation.findById(convoId));
                reply.set(AgentRunner.run(agent, conversation, "Read the three lists.").response());
            } catch (Exception e) {
                error.set(e);
            }
        });
        thread.join(60_000);
        assertFalse(thread.isAlive(), "the turn must end within 60 s");
        if (error.get() != null) throw error.get();
        assertEquals(ANSWER, reply.get());
    }

    private static String runStreamed(Conversation convo) throws InterruptedException {
        var completed = new AtomicReference<String>();
        var ended = new CountDownLatch(1);
        var cb = new AgentRunner.StreamingCallbacks(_ -> {}, _ -> {}, _ -> {}, _ -> {}, _ -> {},
                content -> { completed.set(content); ended.countDown(); }, _ -> ended.countDown(), ended::countDown);
        AgentRunner.runStreaming(convo.agent, convo.id, convo.channelType, convo.peerId, "Read the three lists.",
                new AtomicBoolean(false), cb, null);
        assertTrue(ended.await(60, TimeUnit.SECONDS), "the turn must end within 60 s");
        return completed.get();
    }

    private static void deleteDir(Path dir) {
        if (!Files.exists(dir)) return;
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException _) {
            // a leftover workspace only affects a later run of this class, under a new agent name
        }
    }
}
