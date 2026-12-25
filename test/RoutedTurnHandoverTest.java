import agents.AgentRunner;
import agents.ToolRegistry;
import agents.TurnOutcome;
import agents.TurnOwnership;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmProvider;
import llm.LlmProvider.LlmException;
import llm.LlmResilience;
import llm.ProviderRegistry;
import llm.ProviderType;
import llm.routing.ModelRouter;
import llm.routing.RouterPolicy;
import llm.routing.SubscriptionUsage;
import llm.routing.TaskClass;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import utils.CircuitBreakers;
import utils.HttpFactories;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * JF-946: a routed turn whose model fails before it says anything is handed to the router's next model, and past that to
 * the agent's own fallback, in whichever round the failure comes. Each is asked with a request built for it, and the turn
 * stays with the one that answers. With nobody left to take it, the failure stands.
 */
class RoutedTurnHandoverTest extends UnitTest {

    private static final String MODEL = "handover-model";
    private static final String ASK = "hello there";
    private static final String REFUSAL = "{\"error\":{\"message\":\"this model uses extra usage only\"}}";

    /** A model of these tests: its output limit and the one reasoning effort it offers. */
    private enum Who {
        FIRST(4096, "low"), NEXT(3000, "medium"), OWN(2000, "high");

        private final int maxTokens;
        private final String effort;

        Who(int maxTokens, String effort) {
            this.maxTokens = maxTokens;
            this.effort = effort;
        }

        /** What a call to this model looks like in {@link #calls}. */
        String call() {
            return name() + " " + maxTokens + " " + effort;
        }
    }

    /** The three engines a turn runs on, and how each reports a turn its model failed. */
    private enum Engine {
        READ {
            @Override
            String ask(Conversation convo) {
                return streamed(convo, true);
            }
        },
        UNREAD {
            @Override
            String ask(Conversation convo) {
                return streamed(convo, false);
            }
        },
        SYNC {
            @Override
            String ask(Conversation convo) {
                return AgentRunner.run(convo.agent, convo, ASK).response();
            }
        };

        /** The turn's reply, or the failure it ended in. */
        abstract String ask(Conversation convo);

        private static String streamed(Conversation convo, boolean reader) {
            var outcome = outcome(convo, reader);
            var failure = outcome.failure();
            return failure == null ? outcome.reply() : "failed: " + failure.getMessage();
        }

        static TurnOutcome outcome(Conversation convo, boolean reader) {
            var callbacks = new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                    _ -> { }, () -> { });
            return AgentRunner.runStreamingOnCallerThread(convo.agent, convo, ASK, null,
                    new TurnOwnership.Acquire(new AtomicBoolean(), false), callbacks, reader, null);
        }

        /** What {@link #ask} returns for a turn that ended in a provider's {@link #REFUSAL}. */
        String refused() {
            return this == SYNC
                    ? "I'm sorry, I encountered an error communicating with the AI provider. Please try again."
                    : "failed: HTTP 402: " + REFUSAL;
        }
    }

    private interface Responder {
        void respond(HttpExchange exchange) throws IOException;
    }

    private final Map<Who, Queue<Responder>> scripts = Arrays.stream(Who.values())
            .collect(Collectors.toMap(who -> who, _ -> new ConcurrentLinkedQueue<>()));
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final Map<Who, List<JsonObject>> bodies = new ConcurrentHashMap<>();
    private HttpServer server;
    private ExecutorService serverThreads;
    private String prefix;

    @BeforeEach
    void setUp() throws IOException {
        ToolRegistryFixture.publishForTest(List.of(lookupTool()));
        prefix = "jf946-" + UUID.randomUUID().toString().substring(0, 8);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverThreads = Executors.newCachedThreadPool();
        server.setExecutor(serverThreads);
        for (var who : Who.values()) {
            bodies.put(who, new CopyOnWriteArrayList<>());
            server.createContext("/" + who, exchange -> answer(who, exchange));
            register(who, "");
        }
        for (var taskClass : TaskClass.values()) {
            ConfigService.set(RouterPolicy.modelsKey(taskClass),
                    "[{\"provider\":\"%s\",\"model\":\"%s\"},{\"provider\":\"%s\",\"model\":\"%s\"}]"
                            .formatted(provider(Who.FIRST), MODEL, provider(Who.NEXT), MODEL));
        }
        server.start();
        refreshProviders();
    }

    @AfterEach
    void tearDown() {
        try {
            server.stop(0);
            serverThreads.shutdownNow();
            for (var taskClass : TaskClass.values()) ConfigService.delete(RouterPolicy.modelsKey(taskClass));
            for (var who : Who.values()) {
                for (var suffix : List.of(".baseUrl", ".apiKey", ".models", ProviderType.KEY_SUFFIX)) {
                    ConfigService.delete("provider." + provider(who) + suffix);
                }
                CircuitBreakers.remove(LlmResilience.breakerName(provider(who)));
                SubscriptionUsage.clearForTest(provider(who));
            }
            ProviderRegistry.refresh();
        } finally {
            ToolRegistryFixture.release();
        }
    }

    // --- who takes the turn ---

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aTurnBothOfTheRoutersModelsFailRunsOnTheAgentsOwnFallback(Engine engine) {
        scripts.get(Who.FIRST).add(refused());
        scripts.get(Who.NEXT).add(refused());
        var convo = seedConversation(Who.OWN, MODEL);

        assertEquals("from OWN", engine.ask(convo));

        assertEquals(List.of(Who.FIRST.call(), Who.NEXT.call(), Who.OWN.call()), calls);
        var usage = lastUsage(convo);
        assertEquals(provider(Who.OWN), usage.get("modelProvider").getAsString(), usage::toString);
        assertEquals(1, usage.get("calls").getAsInt(), usage::toString);
        assertFalse(usage.has("failover"), usage::toString);
        assertRouteEndedOn(Who.OWN, usage);
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aTurnBothOfTheRoutersModelsFailAfterAToolRoundRunsOnTheAgentsOwnFallbackToItsEnd(Engine engine) {
        scripts.get(Who.FIRST).addAll(List.of(toolCall(), refused()));
        scripts.get(Who.NEXT).add(refused());
        scripts.get(Who.OWN).add(toolCall());
        var convo = seedConversation(Who.OWN, MODEL);

        assertEquals("from OWN", engine.ask(convo));

        assertEquals(List.of(Who.FIRST.call(), Who.FIRST.call(), Who.NEXT.call(), Who.OWN.call(), Who.OWN.call()), calls);
        var usage = lastUsage(convo);
        assertEquals(provider(Who.FIRST), usage.get("modelProvider").getAsString(), usage::toString);
        assertEquals(1, usage.get("calls").getAsInt(), usage::toString);
        var failover = usage.getAsJsonObject("failover");
        assertEquals(provider(Who.OWN), failover.get("provider").getAsString(), usage::toString);
        assertEquals(2, failover.get("calls").getAsInt(), usage::toString);
        assertRouteEndedOn(Who.OWN, usage);
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aTurnTwoModelsAnsweredIsNotHandedToAThirdItsUsageRecordHasNoPartFor(Engine engine) {
        scripts.get(Who.FIRST).addAll(List.of(toolCall(), refused()));
        scripts.get(Who.NEXT).addAll(List.of(toolCall(), refused()));
        var convo = seedConversation(Who.OWN, MODEL);

        assertEquals(engine.refused(), engine.ask(convo));

        assertEquals(List.of(Who.FIRST.call(), Who.FIRST.call(), Who.NEXT.call(), Who.NEXT.call()), calls);
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aTurnTheRoutersNextModelFailsWithNoOtherFallbackEndsInItsFailure(Engine engine) {
        scripts.get(Who.FIRST).add(refused());
        scripts.get(Who.NEXT).add(refused());
        var convo = seedConversation(null, null);

        assertEquals(engine.refused(), engine.ask(convo));

        assertEquals(List.of(Who.FIRST.call(), Who.NEXT.call()), calls, "the first model is not asked again");
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void anAgentsFallbackOnTheProviderThatFailedIsNotAsked(Engine engine) {
        scripts.get(Who.FIRST).add(refused());
        scripts.get(Who.NEXT).add(refused());
        var convo = seedConversation(Who.NEXT, "another-model");

        assertEquals(engine.refused(), engine.ask(convo));

        assertEquals(List.of(Who.FIRST.call(), Who.NEXT.call()), calls);
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void anAgentsFallbackThatIsTheModelTheTurnBeganOnIsNotAskedAgain(Engine engine) {
        scripts.get(Who.FIRST).add(refused());
        scripts.get(Who.NEXT).add(refused());
        var convo = seedConversation(Who.FIRST, MODEL);

        assertEquals(engine.refused(), engine.ask(convo));

        assertEquals(List.of(Who.FIRST.call(), Who.NEXT.call()), calls);
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void eachHandoverIsLoggedWithTheFailureThatCausedIt(Engine engine) {
        scripts.get(Who.FIRST).add(refused());
        scripts.get(Who.NEXT).add(refused());
        var convo = seedConversation(Who.OWN, MODEL);

        var events = EventLogger.captureForTest(() -> assertEquals("from OWN", engine.ask(convo)));

        assertEquals(List.of(failingOver(Who.FIRST, Who.NEXT), failingOver(Who.NEXT, Who.OWN)), handoverWarnings(events));
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aCallThatTimesOutAfterAToolRoundIsHandedOnRatherThanRetried(Engine engine) {
        scripts.get(Who.FIRST).add(toolCall());

        assertHandedOnWhenCallTimesOut(engine, 1);
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aFirstCallThatTimesOutIsHandedOnRatherThanRetried(Engine engine) {
        assertHandedOnWhenCallTimesOut(engine, 0);
    }

    /** The turn's call number {@code stalled}, from 0, gets no answer and times out, and the next model's reply ends it. */
    private void assertHandedOnWhenCallTimesOut(Engine engine, int stalled) {
        var over = new CountDownLatch(1);
        scripts.get(Who.FIRST).add(_ -> {
            try {
                assertTrue(over.await(30, TimeUnit.SECONDS), "the turn ended");
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        var convo = seedConversation(null, null);
        var attempts = new AtomicInteger();
        var transport = ReadTimeoutFixture.readsTimingOutWhere((_, attempt) -> attempt == stalled,
                attempts::incrementAndGet, server.getAddress().getPort());
        try {
            assertEquals("from NEXT", HttpFactories.callWith(transport, () -> engine.ask(convo)));
        } finally {
            over.countDown();
        }

        assertEquals(stalled + 2, attempts.get(), "the first model's calls and the next one's");
        assertEquals(1, bodies.get(Who.NEXT).size());
    }

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aModelWithNothingToSayAfterItsToolRoundsHandsTheAnswerToTheNextOneWithReasoningOff(Engine engine) {
        scripts.get(Who.FIRST).addAll(List.of(toolCall(), reply(""), reply("")));
        var convo = seedConversation(null, null);

        assertEquals("from NEXT", engine.ask(convo));

        assertEquals(List.of("FIRST 4096 low", "FIRST 4096 low", "FIRST 4096 none", "NEXT 3000 none"), calls);
        assertRouteEndedOn(Who.NEXT, lastUsage(convo));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theFailureThatEndsAStreamedTurnCarriesWhatItLeftEachEarlierModelFor(boolean reader) {
        for (var who : Who.values()) scripts.get(who).add(refused());
        var convo = seedConversation(Who.OWN, MODEL);

        assertEquals(List.of(provider(Who.OWN), provider(Who.NEXT), provider(Who.FIRST)),
                providersOf(Engine.outcome(convo, reader).failure()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theFailureThatEndsAStreamedTurnAfterAToolRoundCarriesWhatItLeftItsFirstModelFor(boolean reader) {
        scripts.get(Who.FIRST).addAll(List.of(toolCall(), refused()));
        scripts.get(Who.NEXT).add(refused());
        var convo = seedConversation(null, null);

        assertEquals(List.of(provider(Who.NEXT), provider(Who.FIRST)),
                providersOf(Engine.outcome(convo, reader).failure()));
    }

    /** The provider of {@code failure} and of each failure it carries, one behind the other. */
    private static List<String> providersOf(@Nullable Throwable failure) {
        var providers = new ArrayList<String>();
        for (var next = failure; next != null; ) {
            providers.add(Objects.requireNonNull(assertInstanceOf(LlmException.class, next).failure()).provider());
            var carried = next.getSuppressed();
            assertTrue(carried.length <= 1, () -> Arrays.toString(carried));
            next = carried.length == 0 ? null : carried[0];
        }
        return providers;
    }

    // --- a request that cannot be built ---

    @ParameterizedTest
    @EnumSource(Engine.class)
    void aTurnWhoseNextModelCannotBeSentItsRequestEndsInTheFailureAndAsksNobodyElse(Engine engine) {
        scripts.get(Who.FIRST).addAll(List.of(toolCall(), refused()));
        var convo = seedConversation(Who.OWN, MODEL);

        var events = failingBuildsFor(Who.NEXT, () -> EventLogger.captureForTest(
                () -> assertEquals(engine.refused(), engine.ask(convo))));

        assertEquals(List.of(Who.FIRST.call(), Who.FIRST.call()), calls);
        assertEquals(List.of(failingOver(Who.FIRST, Who.NEXT), "The request for " + provider(Who.NEXT) + "/" + MODEL
                + " could not be built, so it is not asked: no history"), handoverWarnings(events));
    }

    /** {@code body} with every build of a request for {@code who} failing. */
    private <T> T failingBuildsFor(Who who, Supplier<T> body) {
        var removal = LlmProvider.Fallback.observeRequestBuildsForTest(fallback -> {
            if (fallback.provider().config().name().equals(provider(who))) throw new IllegalStateException("no history");
        });
        try {
            return body.get();
        } finally {
            removal.run();
        }
    }

    // --- an Anthropic model takes the turn over ---

    @ParameterizedTest
    @EnumSource(Engine.class)
    void anAnthropicModelThatTakesTheTurnOverInRoundOneIsSentItsRoundsBackAsItReturnedThem(Engine engine) {
        nextIsAnthropic();
        scripts.get(Who.FIRST).add(refused());
        scripts.get(Who.NEXT).addAll(List.of(anthropicToolCall(), anthropicReply()));

        assertEquals("from Anthropic", engine.ask(seedConversation(null, null)));

        var requests = bodies.get(Who.NEXT);
        assertEquals(2, requests.size());
        assertEquals(List.of(), assistantContents(requests.get(0)));
        assertEquals(List.of(json("""
                        [{"type":"thinking","thinking":"Look it up.","signature":"sig-1"},
                         {"type":"tool_use","id":"toolu_1","name":"lookup","input":{}}]""")),
                assistantContents(requests.get(1)));
    }

    /** The Messages API refuses a tool loop that holds the thinking of some of its rounds, not one that holds none. */
    @ParameterizedTest
    @EnumSource(Engine.class)
    void anAnthropicModelThatTakesTheTurnOverAfterAToolRoundIsSentNoRoundsThinking(Engine engine) {
        nextIsAnthropic();
        scripts.get(Who.FIRST).addAll(List.of(toolCall("call_first"), refused()));
        scripts.get(Who.NEXT).addAll(List.of(anthropicToolCall(), anthropicReply()));
        var convo = seedConversation(null, null);

        assertEquals("from Anthropic", engine.ask(convo));

        var requests = bodies.get(Who.NEXT);
        assertEquals(2, requests.size());
        assertEquals(List.of(3000, 3000), requests.stream().map(r -> r.get("max_tokens").getAsInt()).toList());
        assertEquals(List.of(json("""
                        [{"type":"tool_use","id":"call_first","name":"lookup","input":{}}]""")),
                assistantContents(requests.get(0)), "the first model's round");
        assertEquals(json("""
                        [{"type":"tool_use","id":"toolu_1","name":"lookup","input":{}}]"""),
                assistantContents(requests.get(1)).getLast());
    }

    // --- fixtures ---

    private void nextIsAnthropic() {
        ConfigService.set(ProviderType.key(provider(Who.NEXT)), ProviderType.ANTHROPIC_COMPATIBLE.value());
        refreshProviders();
    }

    private void assertRouteEndedOn(Who who, JsonObject usage) {
        var route = usage.getAsJsonObject("route");
        assertEquals(provider(who), route.get("provider").getAsString(), usage::toString);
        assertTrue(route.get("failover").getAsBoolean(), usage::toString);
    }

    private String failingOver(Who from, Who to) {
        return "Failing over from %s/%s to %s/%s: HTTP 402: %s".formatted(provider(from), MODEL, provider(to), MODEL, REFUSAL);
    }

    /** What the turn said of each model it was, or could not be, handed to. */
    private static List<String> handoverWarnings(List<EventLogger.Captured> events) {
        return events.stream().filter(e -> "router".equals(e.category()) && "WARN".equals(e.level()))
                .map(EventLogger.Captured::message)
                .filter(m -> m.startsWith("Failing over from ") || m.startsWith("The request for ")).toList();
    }

    private String provider(Who who) {
        return prefix + "-" + who.name().toLowerCase(Locale.ROOT);
    }

    /** A conversation of a router agent whose own fallback is {@code fallbackModel} on {@code fallback}'s provider, or none. */
    private Conversation seedConversation(@Nullable Who fallback, @Nullable String fallbackModel) {
        return Tx.run(() -> {
            var agent = AgentService.create(prefix + "-agent", ModelRouter.PROVIDER, ModelRouter.MODEL_ID, null, null, false);
            agent.fallbackProvider = fallback == null ? null : provider(fallback);
            agent.fallbackModelId = fallbackModel;
            agent.save();
            return ConversationService.create(agent, "web", prefix);
        });
    }

    private static JsonObject lastUsage(Conversation convo) {
        return Tx.run(() -> {
            Message reply = Message.find("conversation.id = ?1 AND role = ?2 ORDER BY id DESC", convo.id,
                    MessageRole.ASSISTANT.value).first();
            assertNotNull(reply, "the reply must be saved");
            return json(Objects.requireNonNull(reply.usageJson, "the reply must carry its usage record")).getAsJsonObject();
        });
    }

    private void register(Who who, String capabilities) {
        var key = "provider." + provider(who);
        ConfigService.set(key + ".baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/" + who);
        ConfigService.set(key + ".apiKey", "sk-test");
        ConfigService.set(key + ".models", """
                [{"id":"%s","name":"Handover","contextWindow":100000,"maxTokens":%d,"supportsThinking":true,\
                "thinkingLevels":["%s"]%s}]""".formatted(MODEL, who.maxTokens, who.effort, capabilities));
    }

    private void refreshProviders() {
        // A refresh another thread is already running returns at once, before this one's keys are read.
        AwaitFixture.await().untilAsserted(() -> {
            ProviderRegistry.refresh();
            for (var who : Who.values()) {
                assertEquals(who.maxTokens, Objects.requireNonNull(ProviderRegistry.get(provider(who))).config().models()
                        .getFirst().maxTokens());
            }
        });
    }

    private void answer(Who who, HttpExchange exchange) throws IOException {
        try (exchange) {
            var body = json(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            bodies.get(who).add(body);
            var effort = body.get("reasoning_effort");
            calls.add(who + " " + body.get("max_tokens") + " " + (effort == null ? "none sent" : effort.getAsString()));
            var scripted = scripts.get(who).poll();
            (scripted != null ? scripted : reply("from " + who)).respond(exchange);
        }
    }

    private static Responder refused() {
        return exchange -> send(exchange, 402, "application/json", REFUSAL);
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static Responder reply(String text) {
        return completion("{\"role\":\"assistant\",\"content\":\"" + text + "\"}", "stop");
    }

    private static Responder toolCall() {
        return toolCall("call_1");
    }

    private static Responder toolCall(String id) {
        return completion("""
                {"role":"assistant","content":null,"tool_calls":[{"id":"%s","type":"function",
                "function":{"name":"lookup","arguments":"{}"}}]}""".formatted(id), "tool_calls");
    }

    private static Responder completion(String message, String finishReason) {
        return exchange -> LlmReplyFixture.send(exchange, """
                {"id":"r","model":"%s","choices":[{"index":0,"message":%s,"finish_reason":"%s"}],
                "usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12}}"""
                .formatted(MODEL, message, finishReason));
    }

    /** A tool round as the Messages API streams it, its call after a thinking block. */
    private static Responder anthropicToolCall() {
        return anthropic("tool_use", """
                {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""", """
                {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Look it up."}}""", """
                {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig-1"}}""", """
                {"type":"content_block_stop","index":0}""", """
                {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_1","name":"lookup","input":{}}}""", """
                {"type":"content_block_stop","index":1}""");
    }

    private static Responder anthropicReply() {
        return anthropic("end_turn", """
                {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""", """
                {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"from Anthropic"}}""", """
                {"type":"content_block_stop","index":0}""");
    }

    private static Responder anthropic(String stopReason, String... blocks) {
        var start = """
                {"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","content":[],"model":"%s","stop_reason":null,"usage":{"input_tokens":10,"output_tokens":1}}}"""
                .formatted(MODEL);
        var end = """
                {"type":"message_delta","delta":{"stop_reason":"%s","stop_sequence":null},"usage":{"output_tokens":2}}"""
                .formatted(stopReason);
        var sse = Stream.of(Stream.of(start), Arrays.stream(blocks), Stream.of(end, "{\"type\":\"message_stop\"}"))
                .flatMap(events -> events)
                .map(event -> "event: " + json(event).getAsJsonObject().get("type").getAsString() + "\ndata: " + event + "\n\n")
                .collect(Collectors.joining());
        return exchange -> send(exchange, 200, "text/event-stream", sse);
    }

    /** What each assistant message of a Messages API request carries. */
    private static List<JsonElement> assistantContents(JsonObject request) {
        return request.getAsJsonArray("messages").asList().stream()
                .map(JsonElement::getAsJsonObject)
                .filter(m -> "assistant".equals(m.get("role").getAsString()))
                .map(m -> m.get("content"))
                .toList();
    }

    private static JsonElement json(String text) {
        return JsonParser.parseString(text);
    }

    private static ToolRegistry.Tool lookupTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return "lookup"; }
            @Override public String description() { return "Looks something up."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                return "found it";
            }
        };
    }
}
