import agents.AgentRunner;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import llm.ProviderRegistry;
import models.Agent;
import models.Message;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import services.ConfigService;
import services.ConversationService;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A streamed turn on an {@code anthropic-compatible} provider (JF-1464), end to end through {@link AgentRunner}: a
 * round that thinks and calls a tool, then a round that answers. Round two must carry round one's reply exactly as the
 * API returned it, its signed thinking block included, and the turn's usage must count the cache reads and writes as
 * parts of the input.
 */
class AnthropicTurnTest extends TransactionalUnitTest {

    private HttpServer server;
    private final ConcurrentLinkedQueue<String> streams = new ConcurrentLinkedQueue<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private String provider;

    @BeforeEach
    void startEndpoint() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1/messages", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            var stream = streams.poll();
            var bytes = (stream == null ? "" : stream).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(stream == null ? 500 : 200, bytes.length);
            try (var os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        provider = "jf1464-turn-" + UUID.randomUUID().toString().substring(0, 8);
        ConfigService.set("provider." + provider + ".type", "anthropic-compatible");
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        ConfigService.set("provider." + provider + ".apiKey", "jf1464-test-key");
        ConfigService.set("provider." + provider + ".models", """
                [{"id":"claude-test","name":"Claude Test","contextWindow":200000,"maxTokens":4096,"supportsThinking":true}]""");
        ProviderRegistry.refreshNow();
    }

    @AfterEach
    void stopEndpoint() {
        server.stop(0);
        for (var row : ConfigService.entriesUnder("provider." + provider + ".")) ConfigService.delete(row.key());
        ProviderRegistry.refreshNow();
    }

    private static String sse(String... events) {
        var out = new StringBuilder();
        for (var event : events) {
            var type = JsonParser.parseString(event).getAsJsonObject().get("type").getAsString();
            out.append("event: ").append(type).append('\n').append("data: ").append(event).append("\n\n");
        }
        return out.toString();
    }

    private static final String ROUND_ONE_CONTENT = """
            [{"type":"thinking","thinking":"Probe first.","signature":"sig-r1"},
             {"type":"tool_use","id":"toolu_r1","name":"jf1464_probe","input":{"q":"x"}}]""";

    @Test
    void roundTwoCarriesRoundOneAsReturnedAndTheTurnCountsTheCache() throws Exception {
        streams.add(sse(
                """
                {"type":"message_start","message":{"id":"msg_r1","model":"claude-test","usage":{"input_tokens":50,"cache_creation_input_tokens":1000,"cache_read_input_tokens":0,"output_tokens":1}}}""",
                """
                {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
                """
                {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Probe first."}}""",
                """
                {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig-r1"}}""",
                """
                {"type":"content_block_stop","index":0}""",
                """
                {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_r1","name":"jf1464_probe","input":{}}}""",
                """
                {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\\"q\\":\\"x\\"}"}}""",
                """
                {"type":"content_block_stop","index":1}""",
                """
                {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":30}}""",
                """
                {"type":"message_stop"}"""));
        streams.add(sse(
                """
                {"type":"message_start","message":{"id":"msg_r2","model":"claude-test","usage":{"input_tokens":20,"cache_creation_input_tokens":0,"cache_read_input_tokens":1000,"output_tokens":1}}}""",
                """
                {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                """
                {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Done."}}""",
                """
                {"type":"content_block_stop","index":0}""",
                """
                {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}""",
                """
                {"type":"message_stop"}"""));

        var agent = new Agent();
        agent.name = "jf1464-agent-" + UUID.randomUUID().toString().substring(0, 8);
        agent.modelProvider = provider;
        agent.modelId = "claude-test";
        agent.enabled = true;
        agent.save();
        var convo = ConversationService.create(agent, "web", "u-jf1464");
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();

        var completed = new AtomicReference<String>();
        var failed = new AtomicReference<Exception>();
        var ended = new CountDownLatch(1);
        var turnThread = new AtomicReference<Thread>();
        Runnable end = () -> {
            turnThread.set(Thread.currentThread());
            ended.countDown();
        };
        AgentRunner.runStreaming(agent, convo.id, "web", convo.peerId, "probe it", new AtomicBoolean(false),
                new AgentRunner.StreamingCallbacks(_ -> {}, _ -> {}, _ -> {}, _ -> {}, _ -> {},
                        content -> { completed.set(content); end.run(); },
                        error -> { failed.set(error); end.run(); },
                        end),
                null);
        assertTrue(ended.await(60, TimeUnit.SECONDS), "the turn reached its terminal callback");
        assertTrue(turnThread.get().join(Duration.ofSeconds(30)), "the turn's thread ended");

        assertNull(failed.get());
        assertEquals("Done.", completed.get());
        assertEquals(2, bodies.size());
        var roundTwo = JsonParser.parseString(bodies.get(1)).getAsJsonObject().getAsJsonArray("messages").asList();
        var assistants = roundTwo.stream().map(JsonElement::getAsJsonObject)
                .filter(m -> "assistant".equals(m.get("role").getAsString())).toList();
        assertEquals(List.of(JsonParser.parseString(ROUND_ONE_CONTENT)), assistants.stream().map(m -> m.get("content")).toList());
        var results = roundTwo.getLast().getAsJsonObject().getAsJsonArray("content").asList().stream()
                .map(JsonElement::getAsJsonObject).filter(b -> "tool_result".equals(b.get("type").getAsString()))
                .map(b -> b.get("tool_use_id").getAsString()).toList();
        assertEquals(List.of("toolu_r1"), results);

        var usage = SeparateTx.run(() -> {
            Message reply = Message.find("conversation.id = ?1 and role = ?2 order by id desc", convo.id, "assistant").first();
            return JsonParser.parseString(reply.usageJson).getAsJsonObject();
        });
        assertEquals(List.of(1050 + 1020, 35, 1000, 1000), counts(usage));
    }

    /** prompt, completion, cached and cacheCreation, as the turn's usage stores them. */
    private static List<Integer> counts(JsonObject usage) {
        return List.of(usage.get("prompt").getAsInt(), usage.get("completion").getAsInt(),
                usage.get("cached").getAsInt(), usage.get("cacheCreation").getAsInt());
    }
}
