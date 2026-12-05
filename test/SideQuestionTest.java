import agents.AgentRunner;
import agents.CompactionGate;
import agents.DangerousActionGate;
import agents.SideQuestion;
import agents.SystemPromptAssembler;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmTypes.ChatMessage;
import models.Agent;
import models.Conversation;
import models.Message;
import models.SideAnswerUsage;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.SideThreads;
import services.Tx;
import slash.Commands;
import utils.ChannelErrorTemplates;
import utils.ErrorRendering;
import utils.LlmErrorTemplates;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * JF-213: {@code /btw} answers a side question in one call that offers no tools, on the conversation's model and over
 * what its next turn would send, and leaves the conversation, its queue and a running turn as they were. The model is
 * a loopback provider; the channel's sink is a recording one.
 */
class SideQuestionTest extends UnitTest {

    private static final String ASK = "What does step two do?";
    private static final String SIDE = "Step two moves the data.";
    private static final String NOT_OWNER = "Only the operator can use this command.";

    private final List<JsonObject> requests = new CopyOnWriteArrayList<>();
    private final List<Long> conversations = new ArrayList<>();
    /** The completion each call answers; null answers HTTP 400 with {@link #REFUSAL}. */
    private volatile Function<JsonObject, @Nullable String> answer = _ -> completion(SIDE);
    private HeldModel model;

    /** In the provider's error body, which is for the event log alone. */
    private static final String PROVIDER_DETAIL = "upstream-request-7f3a9c";
    private static final String REFUSAL = "{\"error\":{\"message\":\"model overloaded, request " + PROVIDER_DETAIL
            + "\",\"type\":\"invalid_request\"}}";

    @BeforeEach
    void setUp() throws IOException {
        ToolRegistryFixture.canonicalForTest();
        model = new HeldModel((_, exchange, request) -> {
            requests.add(request);
            var completion = answer.apply(request);
            if (completion != null) {
                LlmReplyFixture.send(exchange, completion);
                return;
            }
            var body = REFUSAL.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(400, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }

    @AfterEach
    void tearDown() {
        try {
            model.close();
            SideThreads.forget(conversations);
        } finally {
            ToolRegistryFixture.release();
        }
    }

    // --- the answer ---

    @Test
    void aSideQuestionIsAnsweredOnTheConversationsModelOverItsNextTurnsRequestWithNoToolsOffered() {
        var convo = seed("web", "Plan the migration in three steps.", "Step one backs up the database.");
        var nextTurn = wire(nextTurnMessages(convo));

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertFalse(result.saved(), "nothing is saved to the conversation");
        var exchange = result.sideAnswer();
        assertNotNull(exchange);
        assertEquals(ASK, exchange.question());
        assertEquals(SIDE, exchange.answer());
        assertEquals(List.of(exchange), SideThreads.of(convo.id));

        assertEquals(1, requests.size());
        var request = requests.getFirst();
        assertEquals(HeldModel.MODEL, request.get("model").getAsString());
        assertFalse(request.has("tools"), "no tool is offered: " + request);
        var expected = new ArrayList<>(nextTurn);
        expected.add("user " + SideQuestion.QUESTION_PREFIX + ASK);
        assertEquals(expected, wire(request.getAsJsonArray("messages")));
        assertEquals(List.of("user Plan the migration in three steps.", "assistant Step one backs up the database."),
                rows(convo.id));
    }

    @Test
    void aSideAnswersTokensAreSavedAgainstItsConversationAndTheModelThatAnsweredIt() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");

        btw(convo, ASK);

        var usage = usageRows(convo.id);
        assertEquals(1, usage.size());
        var recorded = JsonParser.parseString(usage.getFirst()).getAsJsonObject();
        assertEquals(120, recorded.get("prompt").getAsInt());
        assertEquals(4, recorded.get("completion").getAsInt());
        assertEquals(124, recorded.get("total").getAsInt());
        assertEquals(1, recorded.get("calls").getAsInt());
        assertEquals(model.provider, recorded.get("modelProvider").getAsString());
        assertEquals(HeldModel.MODEL, recorded.get("modelId").getAsString());
    }

    @Test
    void theNextSideQuestionSeesTheThreadsEarlierExchangesWhileTheConversationStillDoesNot() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        var first = btw(convo, ASK).sideAnswer();
        answer = _ -> completion("Right after the backup.");

        var second = btw(convo, "When does it run?").sideAnswer();

        var sent = wire(requests.get(1).getAsJsonArray("messages"));
        var expected = new ArrayList<>(wire(nextTurnMessages(convo)));
        expected.addAll(List.of("user " + SideQuestion.QUESTION_PREFIX + ASK, "assistant " + SIDE,
                "user " + SideQuestion.QUESTION_PREFIX + "When does it run?"));
        assertEquals(expected, sent);
        assertEquals(List.of(first, second), SideThreads.of(convo.id));
        assertEquals(List.of("user Plan the migration.", "assistant Step one backs up the database."), rows(convo.id));
    }

    @Test
    void aResetClearsTheThreadWithTheContextItAnsweredFrom() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        btw(convo, ASK);

        Commands.execute(Commands.Command.RESET, convo.agent, "web", convo.peerId, convo, null, true);
        btw(convo, "When does it run?");

        assertEquals(List.of("When does it run?"),
                SideThreads.of(convo.id).stream().map(SideThreads.Exchange::question).toList());
        var sent = wire(requests.get(1).getAsJsonArray("messages"));
        assertEquals(List.of("user " + SideQuestion.QUESTION_PREFIX + "When does it run?"),
                sent.stream().filter(m -> m.contains(SideQuestion.QUESTION_PREFIX) || m.contains(SIDE)).toList());
    }

    // --- an answer that reaches for a tool ---

    @ParameterizedTest
    @ValueSource(strings = {
            "<tool_call>{\"name\": \"lookup\", \"arguments\": {}}</tool_call>",
            "<function_calls><invoke name=\"lookup\"></invoke></function_calls>",
            "<function=lookup>{}</function>",
            "[TOOL_CALLS][{\"name\": \"lookup\", \"arguments\": {}}]",
            "<|python_tag|>lookup.call(q=\"x\")",
            "<|tool_call|>lookup",
            "<|start|>assistant to=functions.lookup",
    })
    void aSideAnswerThatWritesOutAToolCallSaysThatNoToolRan(String written) {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        answer = _ -> completion("Let me check. " + written);

        var result = btw(convo, ASK);

        var kept = "Let me check. " + written + "\n\n" + SideQuestion.NOTHING_RAN_NOTE;
        assertEquals(Commands.SIDE_ANSWER_LABEL + kept, result.responseText());
        assertEquals(kept, SideThreads.of(convo.id).getFirst().answer());
        assertEquals(1, requests.size(), "nothing ran, so nothing went back to the model");
    }

    @Test
    void aSideAnswerCallingOneOfTheTurnsToolsByNameSaysThatNoToolRan() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        var tool = CompactionGate.nextTurnRequest(convo.agent, convo.id).tools().stream()
                .map(t -> t.function().name()).filter(n -> n.contains("_")).findFirst().orElseThrow();
        var asJson = "{\"name\": \"" + tool + "\", \"arguments\": {\"q\": \"step two\"}}";
        var asCall = "I would run " + tool + "(q=\"step two\") for that.";

        answer = _ -> completion(asJson);
        var json = btw(convo, ASK);
        answer = _ -> completion(asCall);
        var call = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + asJson + "\n\n" + SideQuestion.NOTHING_RAN_NOTE, json.responseText());
        assertEquals(Commands.SIDE_ANSWER_LABEL + asCall + "\n\n" + SideQuestion.NOTHING_RAN_NOTE, call.responseText());
    }

    @Test
    void aSideAnswerThatCallsAToolOnTheWireSaysOnlyThatNoToolRan() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        answer = _ -> """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[{"id":"call_1",
                "type":"function","function":{"name":"web_search","arguments":"{\\"query\\":\\"step two\\"}"}}]},
                "finish_reason":"tool_calls"}],"usage":{"prompt_tokens":120,"completion_tokens":9,"total_tokens":129}}""";

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SideQuestion.NOTHING_RAN_NOTE, result.responseText());
        assertEquals(1, requests.size(), "nothing ran, so nothing went back to the model");
        assertEquals(List.of("user Plan the migration.", "assistant Step one backs up the database."), rows(convo.id));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "The exec tool can do that once the backup is done.",
            "Run exec(ls) after the backup.",
            "{\"name\": \"Ada\", \"arguments\": \"none\"}",
            "The function returns early when the table is empty.",
    })
    void aSideAnswerThatOnlyTalksAboutToolsIsKeptAsWritten(String text) {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        answer = _ -> completion(text);

        assertEquals(Commands.SIDE_ANSWER_LABEL + text, btw(convo, ASK).responseText());
    }

    // --- what answers no question ---

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void aSideQuestionWithNoQuestionSaysHowToAskOneAndCallsNothing(String question) {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");

        var result = btw(convo, question);

        assertEquals(Commands.BTW_USAGE, result.responseText());
        assertNull(result.sideAnswer());
        assertEquals(List.of(), requests);
    }

    @Test
    void aSideQuestionInAnEmptyNewChatAsksForAMessageFirstAndCallsNothing() {
        var convo = seed("web");

        var result = Commands.executeInNewChat(Commands.Command.BTW, convo.agent, "admin", ASK,
                Commands.Picks.NONE, true);

        assertEquals(Commands.BTW_NO_CONVERSATION, result.responseText());
        assertNull(result.conversation());
        assertNull(result.sideAnswer());
        assertEquals(List.of(), requests);
    }

    @Test
    void aGuestsSideQuestionIsRefusedWithoutCallingTheModelOrKeepingAnything() {
        var convo = seed("telegram", "Plan the migration.", "Step one backs up the database.");

        var result = Commands.execute(Commands.Command.BTW, convo.agent, "telegram", convo.peerId, convo, ASK, false);

        assertEquals(NOT_OWNER, result.responseText());
        assertNull(result.sideAnswer());
        assertEquals(List.of(), requests);
        assertEquals(List.of(), SideThreads.of(convo.id));
        assertEquals(List.of(), usageRows(convo.id));
    }

    @Test
    void aSideQuestionOnAnAgentWithNoProviderSaysSoAndKeepsNothing() {
        var convo = seedOn("no-such-provider-" + UUID.randomUUID().toString().substring(0, 8), "web",
                "Plan the migration.", "Step one backs up the database.");

        var result = btw(convo, ASK);

        assertEquals(SideQuestion.NO_PROVIDER, result.responseText());
        assertNull(result.sideFailure(), "a reason of its own has no failure template");
        assertEquals(List.of(), requests);
        assertEquals(List.of(), SideThreads.of(convo.id));
        assertEquals(List.of(), usageRows(convo.id));
    }

    @Test
    void aSideQuestionTheModelRefusesShowsTheWebChatTheTurnFailureTemplateAndKeepsNothing() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        answer = _ -> null;

        var result = new AtomicReference<Commands.Result>();
        var logged = EventLogger.captureForTest(() -> result.set(btw(convo, ASK)));

        var failure = new LlmErrorTemplates.Failure(LlmErrorTemplates.Remedy.UNCLASSIFIED, model.provider,
                HeldModel.MODEL, null, null);
        assertEquals(ErrorRendering.RICH.render(LlmErrorTemplates.forFailure(failure)), result.get().responseText());
        assertEquals(LlmErrorTemplates.forFailure(failure), result.get().sideFailure());
        assertFalse(result.get().responseText().contains(PROVIDER_DETAIL), result.get().responseText());
        assertEquals(List.of(new EventLogger.Captured("WARN", "llm", convo.agent.name, "web",
                        "Side question on conversation %d failed: HTTP 400: %s".formatted(convo.id, REFUSAL),
                        ErrorRendering.PLAIN.render(LlmErrorTemplates.forFailure(failure)))),
                sideQuestionFailures(logged));
        assertNull(result.get().sideAnswer());
        assertEquals(List.of(), SideThreads.of(convo.id));
        assertEquals(List.of(), usageRows(convo.id));
        assertEquals(List.of("user Plan the migration.", "assistant Step one backs up the database."), rows(convo.id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"telegram", "slack", "whatsapp"})
    void aSideQuestionTheModelRefusesShowsAChannelReaderOnlyThatItWentUnanswered(String channelType) {
        var convo = seed(channelType, "Plan the migration.", "Step one backs up the database.");
        answer = _ -> null;

        var result = new AtomicReference<Commands.Result>();
        var logged = EventLogger.captureForTest(() -> result.set(btw(convo, ASK)));

        assertEquals(ErrorRendering.PLAIN.render(ChannelErrorTemplates.forChannelReader()), result.get().responseText());
        assertEquals(ChannelErrorTemplates.forChannelReader(), result.get().sideFailure());
        assertEquals(List.of("Side question on conversation %d failed: HTTP 400: %s".formatted(convo.id, REFUSAL)),
                sideQuestionFailures(logged).stream().map(EventLogger.Captured::message).toList());
        assertNull(result.get().sideAnswer());
        assertEquals(List.of(), SideThreads.of(convo.id));
    }

    @Test
    void anEmptyAnswerSaysSoAndKeepsOnlyItsTokens() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        answer = _ -> completion("");

        var result = btw(convo, ASK);

        assertEquals(SideQuestion.EMPTY, result.responseText());
        assertNull(result.sideAnswer());
        assertEquals(List.of(), SideThreads.of(convo.id));
        assertEquals(1, usageRows(convo.id).size(), "the call was made, so its tokens count");
    }

    @Test
    void aSideQuestionOnADeletedConversationSaysSoAndCallsNothing() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        Tx.run(() -> ConversationService.deleteByIds(List.of(convo.id)));

        var result = btw(convo, ASK);

        assertEquals(SideQuestion.GONE, result.responseText());
        assertEquals(List.of(), requests);
    }

    // --- the thread's lifetime ---

    @Test
    void deletingTheConversationDropsItsThreadAndItsSideAnswersTokens() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        btw(convo, ASK);

        Tx.run(() -> ConversationService.deleteByIds(List.of(convo.id)));

        assertEquals(List.of(), SideThreads.of(convo.id));
        assertEquals(List.of(), usageRows(convo.id));
    }

    @Test
    void deletingTheAgentDropsTheThreadsOfItsConversations() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        btw(convo, ASK);

        Tx.run(() -> AgentService.delete(Agent.findById(convo.agent.id)));

        assertEquals(List.of(), SideThreads.of(convo.id));
        assertEquals(List.of(), usageRows(convo.id));
    }

    @Test
    void deletingTheAgentDropsTheThreadOfItsConversationsHandOffChildThatAnotherAgentOwns() {
        var parent = seed("web", "Plan the migration.", "I asked the planner.");
        var child = Tx.run(() -> {
            var callee = AgentService.create("btw-callee-" + UUID.randomUUID().toString().substring(0, 8),
                    model.provider, HeldModel.MODEL);
            callee.enabled = true;
            callee.save();
            var conversation = ConversationService.create(callee, "web", "admin");
            conversation.parentConversation = Conversation.findById(parent.id);
            conversation.save();
            ConversationService.appendUserMessage(conversation, "Plan the migration.");
            ConversationService.appendAssistantMessage(conversation, "Step one backs up the database.", null);
            return conversation;
        });
        conversations.add(child.id);
        btw(child, ASK);
        assertEquals(1, SideThreads.of(child.id).size());

        Tx.run(() -> AgentService.delete(Agent.findById(parent.agent.id)));

        assertNull(Tx.run(() -> ConversationService.findById(child.id)), "the database's cascade took the child");
        assertEquals(List.of(), SideThreads.of(child.id));
        assertEquals(List.of(), usageRows(child.id));
    }

    // --- beside a running turn ---

    @Test
    void aSideQuestionOnTelegramMidTurnIsAnsweredBesideTheTurnWhichEndsAsItWouldHave() throws Exception {
        var convo = seed("telegram", "Plan the migration.", "Step one backs up the database.");
        var turnCalled = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var turnReply = "Step two moves the data, then step three checks it.";
        answer = request -> {
            if (isSideQuestion(request)) return completion(SIDE);
            turnCalled.countDown();
            await(release);
            return completion(turnReply);
        };
        var turnSink = new ChannelTurnStopTest.RecordingSink();
        var turnFailure = new AtomicReference<Throwable>();
        var turn = Thread.ofVirtual().start(() -> {
            try {
                asOperator(() -> AgentRunner.processInboundForAgentStreaming(convo.agent, "telegram", convo.peerId,
                        "What comes after step one?", _ -> turnSink));
            } catch (Throwable t) {
                turnFailure.set(t);
            }
        });
        assertTrue(turnCalled.await(30, TimeUnit.SECONDS), "the turn never called the model");

        var sideSink = new ChannelTurnStopTest.RecordingSink();
        var builtFor = new CopyOnWriteArrayList<@Nullable Long>();
        try {
            onFreshThread(() -> asOperator(() -> AgentRunner.processInboundForAgentStreaming(convo.agent, "telegram",
                    convo.peerId, "/btw " + ASK, id -> {
                        builtFor.add(id);
                        return sideSink;
                    })));

            assertEquals(List.of("seal " + Commands.SIDE_ANSWER_LABEL + SIDE), sideSink.events());
            assertEquals(Collections.singletonList(null), builtFor,
                    "the side answer's sink holds no conversation, so sealing it leaves the turn's checkpoint alone");
            assertTrue(ConversationQueue.isBusy(convo.id), "the turn is still running");
        } finally {
            release.countDown();
        }
        turnSink.awaitEnd();
        turn.join(30_000);
        assertNull(turnFailure.get());

        assertEquals("seal " + turnReply, turnSink.events().getLast());
        assertEquals(List.of("user Plan the migration.", "assistant Step one backs up the database.",
                "user What comes after step one?", "assistant " + turnReply), rows(convo.id));
        var turnRequest = requests.stream().filter(r -> !isSideQuestion(r)).toList();
        assertEquals(1, turnRequest.size());
        assertEquals(List.of(), wire(turnRequest.getFirst().getAsJsonArray("messages")).stream()
                .filter(m -> m.contains(SideQuestion.QUESTION_PREFIX) || m.contains(SIDE)).toList());
    }

    // --- helpers ---

    private Conversation seed(String channelType, String... rows) {
        return seedOn(model.provider, channelType, rows);
    }

    private Conversation seedOn(String provider, String channelType, String... rows) {
        var convo = Tx.run(() -> {
            var agent = AgentService.create("btw-agent-" + UUID.randomUUID().toString().substring(0, 8), provider,
                    HeldModel.MODEL);
            agent.enabled = true;
            agent.save();
            var conversation = ConversationService.create(agent, channelType,
                    channelType + "-peer-" + UUID.randomUUID().toString().substring(0, 8));
            for (int i = 0; i < rows.length; i++) {
                if (i % 2 == 0) ConversationService.appendUserMessage(conversation, rows[i]);
                else ConversationService.appendAssistantMessage(conversation, rows[i], null);
            }
            return conversation;
        });
        conversations.add(convo.id);
        return convo;
    }

    private static Commands.Result btw(Conversation convo, @Nullable String question) {
        return Commands.execute(Commands.Command.BTW, convo.agent, convo.channelType, convo.peerId, convo, question,
                true);
    }

    private static List<ChatMessage> nextTurnMessages(Conversation convo) {
        return CompactionGate.nextTurnRequest(convo.agent, convo.id).messages();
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

    private static boolean isSideQuestion(JsonObject request) {
        var messages = request.getAsJsonArray("messages");
        var last = messages.get(messages.size() - 1).getAsJsonObject().get("content");
        return last != null && last.isJsonPrimitive() && last.getAsString().startsWith(SideQuestion.QUESTION_PREFIX);
    }

    /** Each message as its role and text, as the request carried them. */
    private static List<String> wire(JsonArray messages) {
        var out = new ArrayList<String>();
        for (var element : messages) {
            var message = element.getAsJsonObject();
            var content = message.get("content");
            out.add(message.get("role").getAsString() + " "
                    + (content == null || content.isJsonNull() ? "" : content.isJsonPrimitive()
                    ? content.getAsString() : content.toString()));
        }
        return out;
    }

    /** Each message as its role and text, as the provider puts it on the wire: without the cache boundary marker. */
    private static List<String> wire(List<ChatMessage> messages) {
        return messages.stream().map(m -> m.role() + " " + (m.content() == null ? ""
                : String.valueOf(m.content()).replace(SystemPromptAssembler.CACHE_BOUNDARY_MARKER, ""))).toList();
    }

    private static List<String> rows(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            return messages.stream().map(m -> m.role + " " + m.content).toList();
        });
    }

    private static List<EventLogger.Captured> sideQuestionFailures(List<EventLogger.Captured> logged) {
        return logged.stream().filter(e -> e.message().startsWith("Side question on conversation")).toList();
    }

    private static List<String> usageRows(Long conversationId) {
        return Tx.run(() -> {
            List<SideAnswerUsage> usage = SideAnswerUsage.find("conversation.id = ?1 ORDER BY id", conversationId)
                    .fetch();
            return usage.stream().map(u -> u.usageJson).toList();
        });
    }

    private static void asOperator(Runnable body) {
        DangerousActionGate.withOwnerInitiated(true, () -> {
            body.run();
            return null;
        });
    }

    private static void onFreshThread(Runnable body) throws InterruptedException {
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                body.run();
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "the call never returned");
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
