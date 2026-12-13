import agents.CurrentTimeInjector;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.PendingInbound;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.EventLogger;
import services.Tx;
import services.evals.EvalCapture;
import services.evals.EvalCase;
import services.evals.EvalDatasetLoader;
import services.evals.EvalScorer;
import services.evals.EvalSuite;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * JF-912: an eval capture steers a case's request into its turn once the turn's first tool round starts, so it joins
 * the next model call as a request steered from Chat's Queue panel does (JF-205), and the conversation the steer needs
 * is gone once the case ends. Driven against a scripted model, through {@code POST /api/evals/capture} with the shipped
 * {@code steer} suite and through {@link EvalCapture#run} with suites of the test's own.
 */
class EvalCaptureSteerTest extends FunctionalTest {

    private static final String MODEL = "steer-eval-model";
    private static final String CASE_ID = "an-ask-during-a-two-step-task-is-answered-then-the-task-finishes";
    private static final String CALCULATE_ARGS =
            "{\"action\":\"calculate\",\"timestamp\":\"2024-02-14T00:00:00\",\"amount\":100,\"unit\":\"days\"}";
    private static final String CONVERT_ARGS = "{\"action\":\"convert\",\"timestamp\":\"2024-05-24T09:00:00\","
            + "\"fromTimezone\":\"Asia/Singapore\",\"toTimezone\":\"America/New_York\"}";
    private static final String ANSWER = "A leap year has 366 days. Now the conversion.";
    private static final String RESULT = "100 days after 2024-02-14 is 2024-05-24, and 09:00 that day in Singapore "
            + "is 21:00 on 2024-05-23 in New York.";
    private static final String FRAMING = "The operator asked this while you were working. Answer it, then carry on "
            + "with the task you were doing from where you left off, without restarting, changing or dropping it."
            + "\n\nQuestion: ";
    private static final Pattern QUEUED = Pattern.compile("Message queued for conversation (\\d+) ");

    private final List<String> script = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private HttpServer llmServer;
    private String provider;
    private Agent agent;

    @BeforeEach
    void setUp() throws Exception {
        provider = "jf912-" + UUID.randomUUID().toString().substring(0, 8);
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        llmServer.createContext("/chat/completions", this::answer);
        llmServer.start();
        ConfigService.set("provider." + provider + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + provider + ".apiKey", "sk-test");
        ConfigService.set("provider." + provider + ".models",
                "[{\"id\":\"" + MODEL + "\",\"name\":\"Steer eval\",\"contextWindow\":100000,\"maxTokens\":4096}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(provider) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(provider), "test precondition: the stub provider must register");
        agent = Tx.run(() -> {
            var created = AgentService.create(provider + "-agent", provider, MODEL);
            // A capture would otherwise extract memories after the turn, a model call the script does not expect.
            created.memoryAutocaptureEnabled = false;
            created.save();
            return created;
        });
        assertTrue(agent.enabled, "test precondition: an agent on a configured provider is enabled");
    }

    @AfterEach
    void tearDown() {
        llmServer.stop(0);
        for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
            ConfigService.delete("provider." + provider + suffix);
        }
        CircuitBreakers.remove(LlmResilience.breakerName(provider));
        ProviderRegistry.refresh();
    }

    private void answer(HttpExchange exchange) throws IOException {
        var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        int call;
        synchronized (bodies) {
            call = bodies.size();
            bodies.add(body);
        }
        LlmReplyFixture.send(exchange, script.get(Math.min(call, script.size() - 1)));
    }

    // --- through the endpoint, with the shipped case ---

    @Test
    void anAskSteeredDuringTheFirstToolRoundJoinsTheSecondModelCallAndTheCaseLeavesNoConversation() {
        script.addAll(List.of(toolCall("call_calc", "datetime", CALCULATE_ARGS),
                toolCall("call_convert", "datetime", CONVERT_ARGS, ANSWER), reply(RESULT)));
        var shipped = shippedSuite();
        var ask = shipped.cases().stream().filter(c -> c.id().equals(CASE_ID)).findFirst().orElseThrow();
        assertNotNull(ask.steer(), "test precondition: the shipped case steers a request in");

        var captured = new ArrayList<EvalCapture.Capture>();
        var conversation = steeredConversation(() -> captured.add(postCapture("steer")));

        var capture = captured.getFirst();
        assertEquals("steer", capture.suite());
        assertEquals(shipped.fingerprint(), capture.fingerprint());
        var response = capture.responses().get(CASE_ID);
        assertNull(response.error());
        assertEquals(ANSWER + "\n\n" + RESULT, response.output(),
                "what the turn wrote beside its second tool call, then its reply");
        assertEquals(List.of("datetime", "datetime"), response.toolsCalled());
        assertEquals(List.of(CALCULATE_ARGS, CONVERT_ARGS), response.argsFor("datetime"));
        assertEquals(3, response.llmCalls(), "the steer made no model call of its own");
        assertEquals(List.of(), EvalScorer.failures(ask, response), "a turn that does it right passes the case");

        assertEquals(3, bodies.size());
        assertEquals(List.of(ask.input()), userTexts(bodies.get(0)), "the first call carries the task alone");
        assertEquals(userMessage(FRAMING + ask.steer().input()), lastMessage(bodies.get(1)),
                "the Ask joins the call after round one, framed, as Chat's does");
        assertEquals("tool", role(nextToLast(bodies.get(1))), "after the round's result");
        assertEquals(List.of(ask.input(), FRAMING + ask.steer().input()), userTexts(bodies.get(2)),
                "the turn's later call still carries it, once");
        assertNothingLeft(conversation);
    }

    // --- through EvalCapture.run, with suites of the test's own ---

    @Test
    void aRedirectJoinsTheSecondModelCallAsWritten() {
        script.addAll(List.of(toolCall("call_calc", "datetime", CALCULATE_ARGS), reply(RESULT)));
        var suite = steeredSuite("redirect", "Only the first date, please.");

        var conversation = steeredConversation(() -> EvalCapture.run(suite, agent, 1));

        assertEquals(2, bodies.size());
        assertEquals(userMessage("Only the first date, please."), lastMessage(bodies.get(1)));
        assertNothingLeft(conversation);
    }

    @Test
    void aSteeredCasesToolsStillSeeNoConversation() {
        script.addAll(List.of(toolCall("call_send", "message",
                "{\"action\":\"send\",\"message\":\"hi\",\"channel\":\"web\"}"), reply("Sent.")));
        var captured = new ArrayList<EvalCapture.Capture>();

        var conversation = steeredConversation(() ->
                captured.add(EvalCapture.run(steeredSuite("ask", "Is it sent?"), agent, 1)));

        assertEquals(List.of("Error: this turn runs in no conversation, so a web message needs an explicit numeric "
                        + "'target' conversation id."),
                captured.getFirst().responses().get("case").resultsFor("message"),
                "the conversation the steer runs through is not the turn's own, as JF-158 has it for every case");
        assertNothingLeft(conversation);
    }

    @Test
    void anAskATurnWithNoToolRoundNeverReachesTheModelAndNeverRunsAsATurnOfItsOwn() {
        script.add(reply("All done, no tools needed."));
        var captured = new ArrayList<EvalCapture.Capture>();

        var conversation = steeredConversation(() ->
                captured.add(EvalCapture.run(steeredSuite("ask", "How many days are in a leap year?"), agent, 1)));

        var response = captured.getFirst().responses().get("case");
        assertNull(response.error(), "the agent answered, so the case is measured");
        assertEquals("All done, no tools needed.", response.output());
        assertEquals(1, response.llmCalls());
        assertEquals(1, bodies.size(), "the Ask did not run as a turn of its own");
        assertEquals(List.of(TASK), userTexts(bodies.getFirst()));
        assertNothingLeft(conversation);
    }

    @Test
    void aSteerTheQueueRefusesLeavesTheCaseUnmeasuredAndNoConversation() {
        var captured = new ArrayList<EvalCapture.Capture>();

        var conversation = steeredConversation(() -> captured.add(EvalCapture.run(steeredSuite("ask", "Still there?"),
                agent, 1, (a, prompt, sink, steer) -> {
                    // A stop of the case's turn: the queue refuses to steer into a turn that is stopping.
                    Objects.requireNonNull(steer, "a steered case hands its turn the conversation").turnFlag().set(true);
                    sink.appendAssistantMessage(null, callJson("call_calc", "datetime", CALCULATE_ARGS), null, null,
                            false);
                    return "Stopped.";
                })));

        var response = captured.getFirst().responses().get("case");
        assertEquals("java.lang.IllegalStateException: The queue did not steer the ask into the turn: NO_TURN",
                response.error());
        assertEquals("", response.output());
        assertNothingLeft(conversation);
    }

    @Test
    void whileTheTurnRunsTheRequestWaitsInMemoryOnlySoARestartNeverRunsIt() {
        var midTurn = new ArrayList<List<Long>>();

        var conversation = steeredConversation(() -> EvalCapture.run(steeredSuite("ask", "Still there?"), agent, 1,
                (a, prompt, sink, steer) -> {
                    midTurn.add(Tx.run(() -> List.of(Conversation.count("agent.id = ?1", agent.id),
                            PendingInbound.count("agent.id = ?1", agent.id))));
                    return "Done.";
                }));

        assertEquals(List.of(List.of(1L, 0L)), midTurn, "one conversation for the queue, and no stored request in it");
        assertNothingLeft(conversation);
    }

    @Test
    void aSteeredTurnThatThrowsIsRecordedWithItsReasonAndLeavesNoConversation() {
        var captured = new ArrayList<EvalCapture.Capture>();

        var conversation = steeredConversation(() -> captured.add(EvalCapture.run(steeredSuite("ask", "Still there?"),
                agent, 1, (a, prompt, sink, steer) -> {
                    throw new IllegalStateException("provider unreachable");
                })));

        assertEquals("java.lang.IllegalStateException: provider unreachable",
                captured.getFirst().responses().get("case").error());
        assertNothingLeft(conversation);
    }

    // --- helpers ---

    private static final String TASK = "Using the datetime tool, find the date 100 days after 2024-02-14.";

    private static EvalSuite steeredSuite(String form, String request) {
        return new EvalSuite("steer-fixture", "fixture", List.of(new EvalCase("case", TASK, "rubric",
                List.of(), new EvalCase.Steer(form, request))));
    }

    private static EvalSuite shippedSuite() {
        return EvalDatasetLoader.loadSuite(Path.of(Play.applicationPath.getAbsolutePath(), "evals", "suites",
                "steer.json"));
    }

    /** Runs {@code body}, which captures one steered case, and returns the id of the conversation the case queued in. */
    private Long steeredConversation(Runnable body) {
        var seen = EventLogger.captureMatchingForTest(
                e -> agent.name.equals(e.agentId()) && QUEUED.matcher(e.message()).lookingAt(), _ -> body.run());
        assertEquals(1, seen.size(), "the case queued one request: " + seen);
        var matcher = QUEUED.matcher(seen.getFirst().message());
        assertTrue(matcher.lookingAt());
        return Long.valueOf(matcher.group(1));
    }

    private void assertNothingLeft(Long conversationId) {
        assertEquals(List.of(0L, 0L), Tx.run(() -> List.of(Conversation.count("agent.id = ?1", agent.id),
                PendingInbound.count("agent.id = ?1", agent.id))), "no conversation and no stored request remain");
        assertEquals(0L, ConversationQueue.currentGeneration(conversationId),
                "the queue keeps nothing of the deleted conversation");
    }

    private EvalCapture.Capture postCapture(String suite) {
        Http.Request request = newRequest();
        request.remoteAddress = "127.0.0.1";
        if (request.headers == null) request.headers = new HashMap<>();
        request.headers.put("x-loadtest-auth",
                new Http.Header("x-loadtest-auth", Play.configuration.getProperty("application.secret")));
        var response = POST(request, "/api/evals/capture", "application/json",
                "{\"suite\":\"" + suite + "\",\"agent\":\"" + agent.name + "\",\"concurrency\":1}");
        assertIsOk(response);
        return new Gson().fromJson(getContent(response), EvalCapture.Capture.class);
    }

    private static String callJson(String id, String tool, String args) {
        var call = new JsonObject();
        call.addProperty("id", id);
        call.addProperty("type", "function");
        var function = new JsonObject();
        function.addProperty("name", tool);
        function.addProperty("arguments", args);
        call.add("function", function);
        return call.toString();
    }

    private static String toolCall(String id, String tool, String args) {
        return toolCall(id, tool, args, "");
    }

    private static String toolCall(String id, String tool, String args, String text) {
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", text);
        var calls = new JsonArray();
        calls.add(JsonParser.parseString(callJson(id, tool, args)));
        message.add("tool_calls", calls);
        return completion(message, "tool_calls");
    }

    private static String reply(String text) {
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", text);
        return completion(message, "stop");
    }

    private static String completion(JsonObject message, String finishReason) {
        var choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("message", message);
        choice.addProperty("finish_reason", finishReason);
        var choices = new JsonArray();
        choices.add(choice);
        var usage = new JsonObject();
        usage.addProperty("prompt_tokens", 100);
        usage.addProperty("completion_tokens", 5);
        usage.addProperty("total_tokens", 105);
        var completion = new JsonObject();
        completion.add("choices", choices);
        completion.add("usage", usage);
        return completion.toString();
    }

    private static String userMessage(String content) {
        var message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", content);
        return message.toString();
    }

    private static JsonArray messagesOf(String body) {
        return JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");
    }

    private static String lastMessage(String body) {
        var messages = messagesOf(body);
        return messages.get(messages.size() - 1).toString();
    }

    private static String nextToLast(String body) {
        var messages = messagesOf(body);
        return messages.get(messages.size() - 2).toString();
    }

    private static String role(String message) {
        return JsonParser.parseString(message).getAsJsonObject().get("role").getAsString();
    }

    /** The user messages a request carries, the clock line a turn's first call adds aside. */
    private static List<String> userTexts(String body) {
        var texts = new ArrayList<String>();
        for (var element : messagesOf(body)) {
            var message = element.getAsJsonObject();
            if (!"user".equals(message.get("role").getAsString())) continue;
            var content = message.get("content").getAsString();
            if (!content.contains(CurrentTimeInjector.HEADING)) texts.add(content);
        }
        return texts;
    }
}
