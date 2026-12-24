import agents.AgentRunner;
import agents.ToolRegistry;
import agents.TurnOutcome;
import agents.TurnOwnership;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import llm.routing.SubscriptionUsage;
import models.Agent;
import models.Conversation;
import models.Message;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.Tx;
import utils.CircuitBreakers;
import utils.HttpFactories;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * JF-728: the synthesis retry after an empty continuation asks the primary alone, then the agent's fallback. A primary
 * attempt that times out ends that call at once when the fallback covers the primary, as every other streamed call
 * does, and is retried as a 5xx is when nothing else can take the call, the fallback's own call included; in both
 * engines ({@link Engine}). A transport whose reads of either stub server's stalled replies time out at once
 * ({@link ReadTimeoutFixture#readsTimingOutWhere}) stands in for a provider silent past the streaming tier's 180 s.
 */
class SynthesisRetryTimeoutTest extends UnitTest {

    private static final String MODEL = "jf728-model";
    private static final String FALLBACK_MODEL = "jf728-fallback";
    private static final String OTHER_MODEL = "jf728-other-model";
    private static final String ROUND = "round " + MODEL;
    private static final String SYNTHESIS = "synthesis " + MODEL;
    private static final String FALLBACK_SYNTHESIS = "synthesis " + FALLBACK_MODEL;
    private static final String NOOP = "jf728_noop";
    private static final String ASK = "Run the tool, then answer.";
    private static final String NUDGE_START = "Synthesize the final response for me now";

    private interface Responder {
        void respond(HttpExchange exchange) throws Exception;
    }

    /** Released at teardown, so a stalled reply's server thread ends with the test. */
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<Long> conversations = new CopyOnWriteArrayList<>();
    private final ExecutorService serverThreads = Executors.newCachedThreadPool();
    private ScriptedServer primary;
    private ScriptedServer fallback;
    private String provider;
    private String fallbackProvider;

    @BeforeEach
    void setUp() throws IOException {
        ToolRegistryFixture.publishForTest(List.of(noopTool()));
        provider = "jf728-" + UUID.randomUUID().toString().substring(0, 8);
        fallbackProvider = provider + "-fb";
        primary = new ScriptedServer();
        fallback = new ScriptedServer();
        register(provider, MODEL, primary);
        register(fallbackProvider, FALLBACK_MODEL, fallback);
    }

    @AfterEach
    void tearDown() {
        try {
            release.countDown();
            primary.server.stop(0);
            fallback.server.stop(0);
            serverThreads.shutdownNow();
            for (var name : new String[] {provider, fallbackProvider}) {
                for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                    ConfigService.delete("provider." + name + suffix);
                }
                CircuitBreakers.remove(LlmResilience.breakerName(name));
                SubscriptionUsage.clearForTest(name);
            }
            ProviderRegistry.refresh();
            conversations.forEach(ConversationQueue::forgetForTest);
        } finally {
            ToolRegistryFixture.release();
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Engine.class)
    void aTimedOutSynthesisRetryOnThePrimaryGoesToACoveringFallbackAtOnce(Engine engine) {
        primary.script(json(toolCall()), json(reply("")), stalled(), stalled(), stalled(), stalled());
        fallback.script(json(reply("From the fallback.")));
        var convo = seedConversation(fallbackProvider, FALLBACK_MODEL);

        var answer = engine.run(convo, primary, fallback);

        assertEquals("From the fallback.", answer);
        assertEquals(List.of(ROUND, ROUND, SYNTHESIS), primary.calls(),
                "the primary's timed-out synthesis attempt is not retried");
        assertEquals(List.of(FALLBACK_SYNTHESIS), fallback.calls(), "the fallback is asked once");
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: From the fallback."),
                rows(convo.id));
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Engine.class)
    void aTimedOutSynthesisRetryWithNoFallbackIsRetriedAndTheFourthAttemptAnswers(Engine engine) {
        primary.script(json(toolCall()), json(reply("")), stalled(), stalled(), stalled(),
                json(reply("Synthesized on the fourth attempt.")));
        var convo = seedConversation(null, null);

        var answer = engine.run(convo, primary, fallback);

        assertEquals("Synthesized on the fourth attempt.", answer);
        assertEquals(List.of(ROUND, ROUND, SYNTHESIS, SYNTHESIS, SYNTHESIS, SYNTHESIS), primary.calls(),
                "with nowhere else to go, a timeout is retried as a 5xx is");
        assertEquals(List.of(), fallback.calls());
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Engine.class)
    void aTimedOutSynthesisRetryIsRetriedWhenTheFallbackIsThePrimaryItself(Engine engine) {
        primary.script(json(toolCall()), json(reply("")), stalled(), stalled(), stalled(),
                json(reply("Synthesized on the fourth attempt.")));
        // A fallback on the primary's own provider is the provider that just timed out.
        var convo = seedConversation(provider, OTHER_MODEL);

        var answer = engine.run(convo, primary, fallback);

        assertEquals("Synthesized on the fourth attempt.", answer);
        assertEquals(List.of(ROUND, ROUND, SYNTHESIS, SYNTHESIS, SYNTHESIS, SYNTHESIS), primary.calls(),
                "each retry goes to the primary's model, none to the fallback's on the same server");
        assertEquals(List.of(), fallback.calls());
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Engine.class)
    void aSynthesisRetryThatGetsA5xxIsRetriedOnThePrimaryBeforeACoveringFallbackIsAsked(Engine engine) {
        primary.script(json(toolCall()), json(reply("")), status(500, "down"),
                json(reply("Synthesized on the second attempt.")));
        fallback.script(json(reply("From the fallback.")));
        var convo = seedConversation(fallbackProvider, FALLBACK_MODEL);

        var answer = engine.run(convo, primary, fallback);

        assertEquals("Synthesized on the second attempt.", answer);
        assertEquals(List.of(ROUND, ROUND, SYNTHESIS, SYNTHESIS), primary.calls());
        assertEquals(List.of(), fallback.calls());
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Engine.class)
    void aSynthesisRetryWhosePrimaryFailsEveryAttemptWith5xxThenAsksTheFallbackOnce(Engine engine) {
        primary.script(json(toolCall()), json(reply("")), status(500, "down"), status(500, "down"),
                status(500, "down"), status(500, "down"));
        fallback.script(json(reply("From the fallback.")));
        var convo = seedConversation(fallbackProvider, FALLBACK_MODEL);

        var answer = engine.run(convo, primary, fallback);

        assertEquals("From the fallback.", answer);
        assertEquals(List.of(ROUND, ROUND, SYNTHESIS, SYNTHESIS, SYNTHESIS, SYNTHESIS), primary.calls());
        assertEquals(List.of(FALLBACK_SYNTHESIS), fallback.calls());
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Engine.class)
    void aCoveringFallbacksTimedOutSynthesisRetryIsRetriedAndItsSecondAttemptAnswers(Engine engine) {
        primary.script(json(toolCall()), json(reply("")), stalled());
        fallback.script(stalled(), json(reply("From the fallback on its second attempt.")));
        var convo = seedConversation(fallbackProvider, FALLBACK_MODEL);

        var answer = engine.run(convo, primary, fallback);

        assertEquals("From the fallback on its second attempt.", answer);
        assertEquals(List.of(ROUND, ROUND, SYNTHESIS), primary.calls());
        assertEquals(List.of(FALLBACK_SYNTHESIS, FALLBACK_SYNTHESIS), fallback.calls(),
                "the fallback has nowhere else to go, so its timeout is retried");
    }

    /** The turn each engine runs with no reader attached: a sync turn, and a streamed one (JF-203). */
    enum Engine {
        SYNC {
            @Override
            String turn(Conversation convo) {
                return AgentRunner.run(convo.agent, convo, ASK).response();
            }
        },
        NO_READER {
            @Override
            String turn(Conversation convo) {
                var outcome = AgentRunner.runStreamingOnCallerThread(convo.agent, convo, ASK, null,
                        new TurnOwnership.Acquire(new AtomicBoolean(), false), noCallbacks(), false, null);
                assertEquals(TurnOutcome.Status.REPLIED, outcome.status(), () -> "the turn failed: " + outcome);
                return outcome.reply();
            }
        };

        abstract String turn(Conversation convo);

        /** The turn's reply, its calls on a transport whose reads of each of {@code servers}' stalled replies time out. */
        String run(Conversation convo, ScriptedServer... servers) {
            var transport = ReadTimeoutFixture.readsTimingOutWhere(
                    (port, attempt) -> Arrays.stream(servers).anyMatch(s -> s.port() == port && s.stallsAt(attempt)),
                    () -> { }, Arrays.stream(servers).mapToInt(ScriptedServer::port).toArray());
            return HttpFactories.callWith(transport, () -> turn(convo));
        }
    }

    // --- helpers ---

    /** A chat endpoint answering each request with the next scripted reply, the last repeating, and keeping it. */
    private final class ScriptedServer {
        final HttpServer server;
        private final List<Responder> replies = new CopyOnWriteArrayList<>();
        private final List<String> bodies = new CopyOnWriteArrayList<>();

        ScriptedServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            // A stalled reply must not hold up the requests behind it.
            server.setExecutor(serverThreads);
            server.createContext("/chat/completions", exchange -> {
                try {
                    var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    int call;
                    synchronized (bodies) {
                        call = bodies.size();
                        bodies.add(body);
                    }
                    replies.get(Math.min(call, replies.size() - 1)).respond(exchange);
                } catch (Exception _) {
                    exchange.close();
                }
            });
            server.start();
        }

        void script(Responder... next) {
            replies.addAll(List.of(next));
        }

        int port() {
            return server.getAddress().getPort();
        }

        /** Whether the reply to this server's request {@code call}, counted from 0, is a stalled one. */
        boolean stallsAt(int call) {
            return replies.get(Math.min(call, replies.size() - 1)) instanceof Stalled;
        }

        /**
         * Each request as a turn's round or a synthesis retry, which alone carries the nudge as its last message, and the
         * model it asked.
         */
        List<String> calls() {
            return bodies.stream().map(body -> (lastUserText(body).startsWith(NUDGE_START) ? "synthesis " : "round ")
                    + JsonParser.parseString(body).getAsJsonObject().get("model").getAsString()).toList();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + port();
        }
    }

    private void register(String name, String model, ScriptedServer server) {
        ConfigService.set("provider." + name + ".baseUrl", server.baseUrl());
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
        ConfigService.set("provider." + name + ".models",
                "[{\"id\":\"" + model + "\",\"name\":\"Engine\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(name) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(name), "test precondition: the stub provider must register");
    }

    private Conversation seedConversation(String agentFallbackProvider, String agentFallbackModel) {
        var peer = "web-jf728-" + UUID.randomUUID();
        var convo = Tx.run(() -> {
            var agent = AgentService.create("jf728-" + UUID.randomUUID().toString().substring(0, 8), provider, MODEL,
                    null, null, false);
            agent.fallbackProvider = agentFallbackProvider;
            agent.fallbackModelId = agentFallbackModel;
            agent.save();
            return ConversationService.create(agent, "web", peer);
        });
        conversations.add(convo.id);
        return convo;
    }

    private static List<String> rows(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            var rendered = new ArrayList<String>();
            for (var m : messages) rendered.add(m.role + ": " + (m.content == null ? "" : m.content));
            return rendered;
        });
    }

    private static String lastUserText(String body) {
        var text = "";
        for (var element : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages")) {
            var message = element.getAsJsonObject();
            var content = message.get("content");
            if ("user".equals(message.get("role").getAsString()) && content.isJsonPrimitive()) {
                text = content.getAsString();
            }
        }
        return text;
    }

    private static AgentRunner.StreamingCallbacks noCallbacks() {
        return new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                () -> { });
    }

    private static ToolRegistry.Tool noopTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return NOOP; }
            @Override public String description() { return "Does nothing, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) { return "ok"; }
        };
    }

    private static Responder json(String completion) {
        return exchange -> LlmReplyFixture.send(exchange, completion);
    }

    private static Responder status(int code, String message) {
        return exchange -> {
            var bytes = ("{\"error\":{\"message\":\"" + message + "\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        };
    }

    private Responder stalled() {
        return new Stalled();
    }

    /**
     * A reply that sends nothing until the test ends, long after the read waiting for it timed out; a type of its own,
     * so {@link ScriptedServer#stallsAt} can tell the transport which reads to time out.
     */
    private final class Stalled implements Responder {
        @Override
        public void respond(HttpExchange exchange) throws Exception {
            release.await(60, TimeUnit.SECONDS);
            LlmReplyFixture.send(exchange, reply("Too late."));
        }
    }

    private static String reply(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content);
    }

    private static String toolCall() {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_noop","type":"function","function":{"name":"%s","arguments":"{}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""".formatted(NOOP);
    }
}
