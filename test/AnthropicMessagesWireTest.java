import agents.CurrentTimeInjector;
import agents.SystemPromptAssembler;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import llm.AnthropicMessagesWire;
import llm.AnthropicProvider;
import llm.LlmProvider.LlmException;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ChatRequest;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ProviderConfig;
import llm.LlmTypes.ProviderContent;
import llm.LlmTypes.ToolCall;
import llm.LlmTypes.ToolDef;
import llm.LlmTypes.Usage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * {@link AnthropicMessagesWire} (JF-1464) against a local endpoint answering as the Messages API does: the request it
 * writes, the stream and the reply it reads, the thinking blocks it sends back, and the settings a model refuses. The
 * event and field shapes are the Claude API reference's, as read on 2026-12-25.
 */
class AnthropicMessagesWireTest extends UnitTest {

    private static final String KEY = "jf1464-test-key";
    private static final String MODEL = "claude-test";

    private record Answer(int status, String contentType, String body) {}

    private HttpServer server;
    private final ConcurrentLinkedQueue<Answer> answers = new ConcurrentLinkedQueue<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<Headers> headers = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startEndpoint() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1/messages", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            headers.add(exchange.getRequestHeaders());
            var answer = answers.poll();
            if (answer == null) answer = new Answer(500, "application/json", "{\"error\":\"no answer queued\"}");
            var bytes = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", answer.contentType());
            exchange.sendResponseHeaders(answer.status(), bytes.length);
            try (var os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stopEndpoint() {
        server.stop(0);
    }

    /** A provider minted per test, so no breaker or refusal memo one test leaves reaches another. */
    private AnthropicProvider provider(ModelInfo... models) {
        return new AnthropicProvider(new ProviderConfig("jf1464-" + UUID.randomUUID().toString().substring(0, 8),
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", KEY, List.of(models)));
    }

    private static ModelInfo thinker(String id) {
        return new ModelInfo(id, id, 200_000, 4_096, true, false, false, false, true, 3, 15, 0.3, 3.75, null, false);
    }

    private static ModelInfo alwaysThinks(String id) {
        return new ModelInfo(id, id, 200_000, 0, true, true, false, false, true, -1, -1, -1, -1,
                List.of("low", "high"), true);
    }

    private static String mintModel() {
        return "claude-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String sse(String... events) {
        var out = new StringBuilder();
        for (var event : events) {
            var type = JsonParser.parseString(event).getAsJsonObject().get("type").getAsString();
            out.append("event: ").append(type).append('\n').append("data: ").append(event).append("\n\n");
        }
        return out.toString();
    }

    private static JsonElement json(String text) {
        return JsonParser.parseString(text);
    }

    private static ChatRequest request(List<ChatMessage> messages, String thinking) {
        return new ChatRequest(MODEL, messages, null, false, null, thinking);
    }

    // ─── The stream ──────────────────────────────────────────────────────

    @Test
    void aStreamedReplyBecomesTheChunksTheOpenAiPathWouldGive() throws Exception {
        answers.add(new Answer(200, "text/event-stream", sse(
                """
                {"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","content":[],"model":"claude-test","stop_reason":null,"usage":{"input_tokens":25,"cache_creation_input_tokens":100,"cache_read_input_tokens":200,"output_tokens":1}}}""",
                """
                {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
                """
                {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Plan the lookup."}}""",
                """
                {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig-1"}}""",
                """
                {"type":"content_block_stop","index":0}""",
                """
                {"type":"ping"}""",
                """
                {"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
                """
                {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Let me "}}""",
                """
                {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"check."}}""",
                """
                {"type":"content_block_stop","index":1}""",
                """
                {"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"toolu_1","name":"lookup","input":{}}}""",
                """
                {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":""}}""",
                """
                {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\\"q\\":"}}""",
                """
                {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":" \\"x\\"}"}}""",
                """
                {"type":"content_block_stop","index":2}""",
                """
                {"type":"a_type_the_api_adds_later","detail":1}""",
                """
                {"type":"message_delta","delta":{"stop_reason":"tool_use","stop_sequence":null},"usage":{"output_tokens":40}}""",
                """
                {"type":"message_stop"}""")));
        var provider = provider(thinker(MODEL));
        var reasoning = new StringBuilder();
        var acc = provider.chatStreamAccumulate(MODEL, List.of(ChatMessage.user("look it up")), null,
                _ -> {}, reasoning::append, null, null, "web");
        acc.awaitCompletion();

        assertNull(acc.error());
        assertEquals("Let me check.", acc.content());
        assertEquals("Plan the lookup.", acc.reasoningText());
        assertEquals("Plan the lookup.", reasoning.toString());
        assertEquals(List.of(new ToolCall("toolu_1", "function", new FunctionCall("lookup", "{\"q\": \"x\"}"))),
                acc.toolCalls());
        assertEquals("tool_calls", acc.finishReason());
        assertEquals(new Usage(325, 40, 365, 0, 200, 100), acc.usage());
        assertEquals(provider.config().name(), acc.providerContent().provider());
        assertEquals(json("""
                [{"type":"thinking","thinking":"Plan the lookup.","signature":"sig-1"},
                 {"type":"text","text":"Let me check."},
                 {"type":"tool_use","id":"toolu_1","name":"lookup","input":{"q":"x"}}]"""),
                json(acc.providerContent().blocks()));
        assertEquals(true, json(bodies.getFirst()).getAsJsonObject().get("stream").getAsBoolean());
    }

    @Test
    void aToolThatTakesNothingIsCalledWithAnEmptyObject() throws Exception {
        answers.add(new Answer(200, "text/event-stream", sse(
                """
                {"type":"message_start","message":{"id":"msg_2","model":"claude-test","usage":{"input_tokens":5,"output_tokens":1}}}""",
                """
                {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_2","name":"now","input":{}}}""",
                """
                {"type":"content_block_stop","index":0}""",
                """
                {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":3}}""",
                """
                {"type":"message_stop"}""")));
        var acc = provider(thinker(MODEL)).chatStreamAccumulate(MODEL, List.of(ChatMessage.user("time?")), null,
                _ -> {}, _ -> {}, null, null, "web");
        acc.awaitCompletion();

        assertEquals(List.of(new ToolCall("toolu_2", "function", new FunctionCall("now", "{}"))), acc.toolCalls());
    }

    @Test
    void anErrorEventInTheStreamFailsItAsAServerFault() throws Exception {
        answers.add(new Answer(200, "text/event-stream", sse(
                """
                {"type":"message_start","message":{"id":"msg_3","model":"claude-test","usage":{"input_tokens":5,"output_tokens":1}}}""",
                """
                {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""")));
        var acc = provider(thinker(MODEL)).chatStreamAccumulate(MODEL, List.of(ChatMessage.user("hi")), null,
                _ -> {}, _ -> {}, null, null, "web");
        acc.awaitCompletion();

        assertInstanceOf(LlmException.ServerError.class, acc.error());
    }

    // ─── One reply at a time ─────────────────────────────────────────────

    @Test
    void aReplyCarriesItsTextToolCallsUsageAndContent() {
        answers.add(new Answer(200, "application/json", """
                {"id":"msg_4","type":"message","role":"assistant","model":"claude-test",
                 "content":[{"type":"thinking","thinking":"Hm.","signature":"sig-4"},{"type":"text","text":"Answer."},
                            {"type":"tool_use","id":"toolu_4","name":"lookup","input":{"q":"y"}}],
                 "stop_reason":"tool_use",
                 "usage":{"input_tokens":10,"cache_creation_input_tokens":0,"cache_read_input_tokens":90,"output_tokens":7}}"""));
        var provider = provider(thinker(MODEL));
        var response = provider.chat(MODEL, List.of(ChatMessage.user("hi")), null, null, null, "web");

        var message = response.choices().getFirst().message();
        assertEquals("Answer.", message.content());
        assertEquals(List.of(new ToolCall("toolu_4", "function", new FunctionCall("lookup", "{\"q\":\"y\"}"))),
                message.toolCalls());
        assertEquals("tool_calls", response.choices().getFirst().finishReason());
        assertEquals(new Usage(100, 7, 107, 0, 90, 0), response.usage());
        assertEquals(json("""
                [{"type":"thinking","thinking":"Hm.","signature":"sig-4"},{"type":"text","text":"Answer."},
                 {"type":"tool_use","id":"toolu_4","name":"lookup","input":{"q":"y"}}]"""),
                json(message.providerContent().blocks()));
    }

    /** {@code PATCH /api/config} reads a null as the key to clear, while an argument that is null is one left out. */
    @Test
    void aNullInACallsInputReachesTheToolButNotAnArgumentThatIsNull() {
        var input = "{\"method\":\"PATCH\",\"body\":{\"a\":null,\"b\":\"1\"}}";
        answers.add(new Answer(200, "application/json", """
                {"id":"msg_6","type":"message","role":"assistant","model":"claude-test",
                 "content":[{"type":"tool_use","id":"toolu_6","name":"jclaw_api","input":%s}],
                 "stop_reason":"tool_use","usage":{"input_tokens":1,"output_tokens":1}}""".formatted(input.replaceFirst("}$", ",\"charOffset\":null}"))));

        var response = provider(thinker(MODEL)).chat(MODEL, List.of(ChatMessage.user("hi")), null, null, null, "web");

        assertEquals(List.of(new ToolCall("toolu_6", "function", new FunctionCall("jclaw_api", input))),
                response.choices().getFirst().message().toolCalls());
    }

    /** The tool loop of a task, a subagent or a channel turn reads each reply this way. */
    @Test
    void aReplyReadOffItsStreamForTheSyncToolLoopCarriesItsContentToo() {
        answers.add(new Answer(200, "text/event-stream", sse(
                """
                {"type":"message_start","message":{"id":"msg_5","model":"claude-test","usage":{"input_tokens":5,"output_tokens":1}}}""",
                """
                {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"Hm.","signature":"sig-5"}}""",
                """
                {"type":"content_block_stop","index":0}""",
                """
                {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_5","name":"now","input":{}}}""",
                """
                {"type":"content_block_stop","index":1}""",
                """
                {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":3}}""",
                """
                {"type":"message_stop"}""")));
        var provider = provider(thinker(MODEL));

        var message = provider.chatStreamed(MODEL, List.of(ChatMessage.user("time?")), null, null, null, "web", false)
                .choices().getFirst().message();

        assertEquals(List.of(new ToolCall("toolu_5", "function", new FunctionCall("now", "{}"))), message.toolCalls());
        assertNotNull(message.providerContent());
        assertEquals(provider.config().name(), message.providerContent().provider());
        assertEquals(json("""
                [{"type":"thinking","thinking":"Hm.","signature":"sig-5"},
                 {"type":"tool_use","id":"toolu_5","name":"now","input":{}}]"""),
                json(message.providerContent().blocks()));
    }

    @Test
    void aRequestSendsTheKeyAsABearerTokenAndNamesTheApiVersion() {
        answers.add(new Answer(200, "application/json", """
                {"id":"msg_5","model":"claude-test","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn",
                 "usage":{"input_tokens":1,"output_tokens":1}}"""));
        provider(thinker(MODEL)).chat(MODEL, List.of(ChatMessage.user("hi")), null, null, null, "web");

        var sent = headers.getFirst();
        assertEquals("Bearer " + KEY, sent.getFirst("Authorization"));
        assertEquals(AnthropicProvider.API_VERSION, sent.getFirst("anthropic-version"));
        assertNull(sent.getFirst("x-api-key"));
    }

    @Test
    void anErrorThatEchoesTheKeyNeverShowsIt() {
        answers.add(new Answer(400, "application/json",
                "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"bad key " + KEY + "\"}}"));
        var provider = provider(thinker(MODEL));
        var failure = assertThrows(LlmException.ClientError.class,
                () -> provider.chat(MODEL, List.of(ChatMessage.user("hi")), null, null, null, "web"));

        assertFalse(failure.getMessage().contains(KEY), failure.getMessage());
        assertEquals(1, bodies.size(), "a 400 that is not about thinking is not asked again");
    }

    // ─── The request ─────────────────────────────────────────────────────

    @Test
    void theRequestTakesTheMessagesShapeWithItsCacheBreakpoints() {
        var call = new ToolCall("toolu_9", "function", new FunctionCall("lookup", "{\"q\":\"z\"}"));
        var messages = List.of(
                ChatMessage.system("STATIC" + SystemPromptAssembler.CACHE_BOUNDARY_MARKER + "DYNAMIC"),
                ChatMessage.user("hi"),
                ChatMessage.user(CurrentTimeInjector.HEADING + "\n2026-12-25 10:00"),
                ChatMessage.assistant("Looking.", List.of(call)),
                ChatMessage.toolResult("toolu_9", "lookup", "found it"),
                new ChatMessage("user", List.of(Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,QUJD"))),
                        null, null, null));
        var tools = List.of(ToolDef.of("lookup", "Look a thing up", Map.of("type", "object",
                "properties", Map.of("q", Map.of("type", "string")))));
        var provider = provider(thinker(MODEL));
        var body = new AnthropicMessagesWire(provider).serialize(new ChatRequest(MODEL, messages, tools, false, 1_000, null));

        assertEquals(json("""
                {"model":"claude-test","max_tokens":1000,
                 "system":[{"type":"text","text":"STATIC","cache_control":{"type":"ephemeral"}},{"type":"text","text":"DYNAMIC"}],
                 "messages":[
                   {"role":"user","content":[{"type":"text","text":"hi"},
                                             {"type":"text","text":"## Current Date and Time\\n2026-12-25 10:00"}]},
                   {"role":"assistant","content":[{"type":"text","text":"Looking."},
                                                  {"type":"tool_use","id":"toolu_9","name":"lookup","input":{"q":"z"}}]},
                   {"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_9","content":"found it"},
                                             {"type":"image","source":{"type":"base64","media_type":"image/png","data":"QUJD"},
                                              "cache_control":{"type":"ephemeral"}}]}],
                 "tools":[{"name":"lookup","description":"Look a thing up",
                           "input_schema":{"properties":{"q":{"type":"string"}},"type":"object"}}],
                 "thinking":{"type":"disabled"}}"""), json(body));
    }

    @Test
    void anAudioPartIsRefusedNamingIt() {
        var messages = List.of(new ChatMessage("user", List.of(Map.of("type", "input_audio",
                "input_audio", Map.of("data", "QUJD", "format", "wav"))), null, null, null));
        var wire = new AnthropicMessagesWire(provider(thinker(MODEL)));
        var refusal = assertThrows(LlmException.ClientError.class, () -> wire.serialize(request(messages, null)));
        assertEquals("the Anthropic Messages API takes text and images, not input_audio parts", refusal.getMessage());
    }

    @Test
    void aThinkingLevelAsksForAdaptiveThinkingAtThatEffort() {
        var wire = new AnthropicMessagesWire(provider(thinker(MODEL)));
        var body = json(wire.serialize(request(List.of(ChatMessage.user("hi")), "high"))).getAsJsonObject();
        assertEquals(json("{\"type\":\"adaptive\",\"display\":\"summarized\"}"), body.get("thinking"));
        assertEquals(json("{\"effort\":\"high\"}"), body.get("output_config"));

        assertEquals(json("{\"effort\":\"low\"}"),
                json(wire.serialize(request(List.of(ChatMessage.user("hi")), "minimal"))).getAsJsonObject().get("output_config"));
        assertEquals(json("{\"effort\":\"max\"}"),
                json(wire.serialize(request(List.of(ChatMessage.user("hi")), "ultra"))).getAsJsonObject().get("output_config"));
    }

    @Test
    void thinkingOffIsSaidOnlyToAModelTheCatalogSaysThinks() {
        var known = json(new AnthropicMessagesWire(provider(thinker(MODEL))).serialize(
                request(List.of(ChatMessage.user("hi")), null))).getAsJsonObject();
        assertEquals(json("{\"type\":\"disabled\"}"), known.get("thinking"));

        var unknown = json(new AnthropicMessagesWire(provider()).serialize(
                request(List.of(ChatMessage.user("hi")), null))).getAsJsonObject();
        assertFalse(unknown.has("thinking"), unknown.toString());
    }

    @Test
    void aModelThatAlwaysThinksIsAskedItsLowestLevelWhenThinkingIsOff() {
        var body = json(new AnthropicMessagesWire(provider(alwaysThinks(MODEL))).serialize(
                request(List.of(ChatMessage.user("hi")), null))).getAsJsonObject();
        assertEquals(json("{\"effort\":\"low\"}"), body.get("output_config"));
        assertEquals("adaptive", body.getAsJsonObject("thinking").get("type").getAsString());
    }

    @Test
    void theOutputCapIsTheRequestsElseTheModelsElseTheDefault() {
        var wire = new AnthropicMessagesWire(provider(thinker(MODEL)));
        var asked = new ChatRequest(MODEL, List.of(ChatMessage.user("hi")), null, false, 900, null);
        assertEquals(900, json(wire.serialize(asked)).getAsJsonObject().get("max_tokens").getAsInt());
        var zero = new ChatRequest(MODEL, List.of(ChatMessage.user("hi")), null, false, 0, null);
        assertEquals(4_096, json(wire.serialize(zero)).getAsJsonObject().get("max_tokens").getAsInt());

        var uncapped = new AnthropicMessagesWire(provider(alwaysThinks(MODEL)));
        assertEquals(32_000, json(uncapped.serialize(request(List.of(ChatMessage.user("hi")), null)))
                .getAsJsonObject().get("max_tokens").getAsInt());
    }

    // ─── The tool loop's thinking blocks ─────────────────────────────────

    private static final String ROUND_ONE = """
            [{"type":"thinking","thinking":"First.","signature":"sig-a"},{"type":"redacted_thinking","data":"opaque-a"},
             {"type":"tool_use","id":"toolu_a","name":"lookup","input":{"q":"a"}}]""";
    private static final String ROUND_TWO = """
            [{"type":"thinking","thinking":"Second.","signature":"sig-b"},
             {"type":"tool_use","id":"toolu_b","name":"lookup","input":{"q":"b"}}]""";

    private static ChatMessage round(String id, String query, ProviderContent content) {
        return ChatMessage.assistant("", List.of(new ToolCall(id, "function", new FunctionCall("lookup", "{\"q\":\"" + query + "\"}"))),
                content);
    }

    private static List<JsonElement> assistantContents(String body) {
        return json(body).getAsJsonObject().getAsJsonArray("messages").asList().stream()
                .map(JsonElement::getAsJsonObject)
                .filter(m -> "assistant".equals(m.get("role").getAsString()))
                .map(m -> (JsonElement) m.get("content"))
                .toList();
    }

    @Test
    void theToolLoopSendsEachRoundBackAsItsProviderReturnedIt() {
        var provider = provider(thinker(MODEL));
        var name = provider.config().name();
        var messages = List.of(ChatMessage.user("find a and b"),
                round("toolu_a", "a", new ProviderContent(name, ROUND_ONE)),
                ChatMessage.toolResult("toolu_a", "lookup", "A"),
                round("toolu_b", "b", new ProviderContent(name, ROUND_TWO)),
                ChatMessage.toolResult("toolu_b", "lookup", "B"));

        assertEquals(List.of(json(ROUND_ONE), json(ROUND_TWO)),
                assistantContents(new AnthropicMessagesWire(provider).serialize(request(messages, "high"))));
    }

    @Test
    void aLoopMissingOneRoundsContentSendsNoneOfItsThinking() {
        var provider = provider(thinker(MODEL));
        var messages = List.of(ChatMessage.user("find a and b"),
                round("toolu_a", "a", null),
                ChatMessage.toolResult("toolu_a", "lookup", "A"),
                round("toolu_b", "b", new ProviderContent(provider.config().name(), ROUND_TWO)),
                ChatMessage.toolResult("toolu_b", "lookup", "B"));

        assertEquals(List.of(
                        json("[{\"type\":\"tool_use\",\"id\":\"toolu_a\",\"name\":\"lookup\",\"input\":{\"q\":\"a\"}}]"),
                        json("[{\"type\":\"tool_use\",\"id\":\"toolu_b\",\"name\":\"lookup\",\"input\":{\"q\":\"b\"}}]")),
                assistantContents(new AnthropicMessagesWire(provider).serialize(request(messages, "high"))));
    }

    @Test
    void anotherProvidersContentIsRebuiltNotSent() {
        var provider = provider(thinker(MODEL));
        var messages = List.of(ChatMessage.user("find a"),
                round("toolu_a", "a", new ProviderContent("some-other-provider", ROUND_ONE)),
                ChatMessage.toolResult("toolu_a", "lookup", "A"));

        assertEquals(List.of(json("[{\"type\":\"tool_use\",\"id\":\"toolu_a\",\"name\":\"lookup\",\"input\":{\"q\":\"a\"}}]")),
                assistantContents(new AnthropicMessagesWire(provider).serialize(request(messages, "high"))));
    }

    @Test
    void aFinishedTurnGoesBackWithoutItsThinking() {
        var provider = provider(thinker(MODEL));
        var answered = new ChatMessage("assistant", "Done.", null, null, null,
                new ProviderContent(provider.config().name(),
                        "[{\"type\":\"thinking\",\"thinking\":\"Old.\",\"signature\":\"sig-old\"},{\"type\":\"text\",\"text\":\"Done.\"}]"));
        var messages = List.of(ChatMessage.user("first"), answered, ChatMessage.user("next"));

        assertEquals(List.of(json("[{\"type\":\"text\",\"text\":\"Done.\"}]")),
                assistantContents(new AnthropicMessagesWire(provider).serialize(request(messages, "high"))));
    }

    // ─── Settings a model refuses ────────────────────────────────────────

    private static final String OK_REPLY = """
            {"id":"msg_ok","model":"claude-test","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn",
             "usage":{"input_tokens":1,"output_tokens":1}}""";

    @Test
    void aModelThatRefusesAdaptiveThinkingIsAskedWithABudget() {
        var model = mintModel();
        answers.add(new Answer(400, "application/json", """
                {"type":"error","error":{"type":"invalid_request_error","message":"thinking.type: adaptive is not supported on this model"}}"""));
        answers.add(new Answer(200, "application/json", OK_REPLY));
        answers.add(new Answer(200, "application/json", OK_REPLY));
        var provider = provider(thinker(model));

        provider.chat(model, List.of(ChatMessage.user("hi")), null, 32_000, "high", "web");
        provider.chat(model, List.of(ChatMessage.user("again")), null, 32_000, "high", "web");

        assertEquals(3, bodies.size());
        assertEquals("adaptive", json(bodies.getFirst()).getAsJsonObject().getAsJsonObject("thinking").get("type").getAsString());
        assertEquals(json("{\"type\":\"enabled\",\"budget_tokens\":16384}"), json(bodies.get(1)).getAsJsonObject().get("thinking"));
        assertFalse(json(bodies.get(1)).getAsJsonObject().has("output_config"));
        assertEquals(json("{\"type\":\"enabled\",\"budget_tokens\":16384}"), json(bodies.get(2)).getAsJsonObject().get("thinking"),
                "the refusal is remembered for the rest of the run");
    }

    @Test
    void aModelThatRefusesThinkingOffIsAskedWithoutTheSetting() {
        var model = mintModel();
        answers.add(new Answer(400, "application/json", """
                {"type":"error","error":{"type":"invalid_request_error","message":"thinking type 'disabled' is not supported for this model"}}"""));
        answers.add(new Answer(200, "application/json", OK_REPLY));
        var provider = provider(thinker(model));

        provider.chat(model, List.of(ChatMessage.user("hi")), null, null, null, "web");

        assertEquals(2, bodies.size());
        assertEquals(json("{\"type\":\"disabled\"}"), json(bodies.getFirst()).getAsJsonObject().get("thinking"));
        assertFalse(json(bodies.get(1)).getAsJsonObject().has("thinking"));
    }
}
