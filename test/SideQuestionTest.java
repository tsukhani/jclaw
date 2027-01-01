import agents.AgentRunner;
import agents.CompactionGate;
import agents.ContextWindowManager;
import agents.CurrentTimeInjector;
import agents.DangerousActionGate;
import agents.MediaAccess;
import agents.SideQuestion;
import agents.SystemPromptAssembler;
import agents.ToolRegistry;
import agents.ToolResultPruner;
import channels.ChannelStreamingSink;
import channels.SlackStreamingSink;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.FallbackTurn;
import llm.LlmTypes.ChatMessage;
import llm.ProviderRegistry;
import llm.TokenUsageEstimator;
import llm.routing.ModelRouter;
import llm.routing.RouterPolicy;
import llm.routing.TaskClass;
import models.Agent;
import models.AgentToolConfig;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.SideAnswerUsage;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import play.test.UnitTest;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.SideThreads;
import services.Tx;
import services.transcription.PendingTranscripts;
import slash.Commands;
import utils.ChannelErrorTemplates;
import utils.ErrorRendering;
import utils.LlmErrorTemplates;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * JF-213: {@code /btw} answers a side question in one call that offers no tools, on the conversation's model and over
 * what its next turn would send, and leaves the conversation, its queue and a running turn as they were. The model is
 * a loopback provider; the channel's sink is a recording one.
 */
class SideQuestionTest extends UnitTest {

    private static final String ASK = "What does step two do?";
    private static final String SIDE = "Step two moves the data.";
    private static final String NOT_OWNER = "Only the operator can use this command.";
    private static final String NOOP = "noop_check";
    private static final String NOOP_RESULT = "checked";
    private static final String FALLBACK_ANSWER = "Answered by the fallback.";
    private static final String PHOTO_QUESTION = "What is in this photo?";
    private static final String PICTURE_AND_NOTE = "What do this photo and this note say?";
    private static final String NOTE_QUESTION = "What does this note say?";
    private static final String CLIP_QUESTION = "What happens in this clip?";
    private static final String CONTRACT_QUESTION = "Read this contract.";
    private static final byte[] PHOTO = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
    private static final byte[] NOTE = {1, 2, 3, 4, 5};
    private static final byte[] CLIP = {0, 0, 0, 24, 'f', 't', 'y', 'p'};
    private static final String PHOTO_CAPTION = "A rack of servers with blue status lights.";
    private static final String NOTE_TRANSCRIPT = "The backup runs at midnight.";
    /** What ContextWindowManager keeps of a window for the reply, out of one over 8,192 tokens. */
    private static final int REPLY_RESERVE = 4096;
    /** How the system prompt ends once the trim leaves out the two oldest messages of a request offering no tools. */
    private static final String TWO_LEFT_OUT = """


            [2 earlier messages of this conversation are left out of this request to fit the model's context window. \
            They are still stored.]""";
    private static final String CLIP_SUMMARY = """
            Video summary (duration 00:00:04, 2 frames sampled):
            [00:00:00] A test pattern
            [00:00:02] A test pattern""";
    /** The maxTokens HeldModel lists every model with, which a short prompt in its window leaves the reply. */
    private static final int MODEL_MAX_TOKENS = 4096;
    /** A row a window of 30,000 tokens cannot take beside the rest of the request. */
    private static final String TOO_LONG_FOR_30K =
            "The backup copies every table to the archive before the move starts. ".repeat(3_000);
    /** 40,000 characters: over the 32,000 an earlier message is sent whole at when the model's window is unknown. */
    private static final String LONG_PASTE = "row1,".repeat(8_000);

    private final List<JsonObject> requests = new CopyOnWriteArrayList<>();
    private final List<Long> conversations = new ArrayList<>();
    /** The completion each call answers; null answers HTTP 400 with {@link #refusal}. */
    private volatile Function<JsonObject, @Nullable String> answer = _ -> completion(SIDE);
    private volatile String refusal = REFUSAL;
    private HeldModel model;

    /** In the provider's error body, which is for the event log alone. */
    private static final String PROVIDER_DETAIL = "upstream-request-7f3a9c";
    private static final String REFUSAL = "{\"error\":{\"message\":\"model overloaded, request " + PROVIDER_DETAIL
            + "\",\"type\":\"invalid_request\"}}";
    /** As a provider refuses a picture whose format a model with vision does not take. */
    private static final String IMAGE_REFUSAL = "{\"error\":{\"message\":\"Invalid image: the image could not be "
            + "decoded\",\"type\":\"invalid_request_error\"}}";
    /** As a provider refuses a voice note whose format a model with audio does not take. */
    private static final String AUDIO_REFUSAL = "{\"error\":{\"message\":\"Unsupported audio format: only wav is "
            + "accepted\",\"type\":\"invalid_request_error\"}}";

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
            var body = refusal.getBytes(StandardCharsets.UTF_8);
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
            try {
                Tx.run(() -> ConfigService.delete(RouterPolicy.modelsKey(TaskClass.CHAT)));
            } finally {
                ToolRegistryFixture.release();
            }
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

    // JF-1167: a document carries its next turn's label, though the side answer itself offers no tool (the operator's
    // decision of 2026-12-15), so the agent does not say it cannot open a file its next turn can. The picture beside it
    // goes as its description, which rebuilds the question with the side answer's own reading of the turn.

    @Test
    void aSideAnswerKeepsTheDocumentPathItsNextTurnSendsThoughItOffersNoTool() {
        var convo = seed("web");
        var upload = seedPictureAndDocument(convo);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, btw(convo, ASK).responseText());
        assertFalse(requests.getFirst().has("tools"), "no tool is offered: " + requests.getFirst());
        assertEquals(CONTRACT_QUESTION + "\n" + AttachedFileNoteFixture.attachedFileNote("terms.pdf", upload.document())
                + captionBlock(upload.picture()), firstUserText(requests.getFirst()));
    }

    // JF-1169: the owner's inbound tag counts for the next turn's tools only once the command's chat proves it.
    @Test
    void anOwnersSideQuestionInTheirTelegramDmKeepsTheDocumentPathTheirNextTurnSends() throws Exception {
        var convo = seed("telegram");
        var upload = seedPictureAndDocument(convo);
        onlyExecOpensFiles(convo);

        onTelegram(convo, "/btw " + ASK);

        assertEquals(CONTRACT_QUESTION + "\n" + AttachedFileNoteFixture.attachedFileNote("terms.pdf", upload.document())
                + captionBlock(upload.picture()), firstUserText(requests.getFirst()));
    }

    @Test
    void aDocumentAloneKeepsTheLabelItsNextTurnsRequestWasBuiltWith() {
        var convo = seed("whatsapp");
        Tx.run(() -> {
            Conversation conversation = ConversationService.findById(convo.id);
            attach(ConversationService.appendUserMessage(conversation, CONTRACT_QUESTION), MessageAttachment.KIND_FILE,
                    "application/pdf", "terms.pdf", PHOTO);
            ConversationService.appendAssistantMessage(conversation, "Noted.", null);
        });
        onlyExecOpensFiles(convo);

        SideQuestion.ask(convo.agent, convo.id, ASK, "web");

        assertEquals(CONTRACT_QUESTION + "\n[Attached file: terms.pdf — you have no tool that can open files, so you"
                + " cannot read it; tell the sender you cannot open files rather than asking for it again]",
                firstUserText(requests.getFirst()));
    }

    @Test
    void anOperatorsSideQuestionOnAWhatsAppConversationCarriesTheCannotOpenNoteItsNextTurnSends() {
        var convo = seed("whatsapp");
        var upload = seedPictureAndDocument(convo);
        onlyExecOpensFiles(convo);

        // Only the operator asks one, from web chat; the next turn is a WhatsApp guest's, which is never offered exec.
        var outcome = SideQuestion.ask(convo.agent, convo.id, ASK, "web");

        assertEquals(SIDE, ((SideQuestion.Answered) outcome).exchange().answer());
        assertEquals(CONTRACT_QUESTION + "\n[Attached file: terms.pdf — you have no tool that can open files, so you"
                + " cannot read it; tell the sender you cannot open files rather than asking for it again]"
                + captionBlock(upload.picture()), firstUserText(requests.getFirst()));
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
    void aSideQuestionTheModelRefusesIsAnsweredByTheAgentsFallbackWhoseTokensAreSavedAgainstIt() throws IOException {
        try (var fallback = HeldModel.replying(_ -> completion("Answered by the fallback."))) {
            var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
            withFallback(convo, fallback.provider, HeldModel.OTHER_MODEL);
            answer = _ -> null;

            var result = btw(convo, ASK);

            assertEquals(Commands.SIDE_ANSWER_LABEL + "Answered by the fallback.", result.responseText());
            assertNull(result.sideFailure());
            assertEquals(List.of(result.sideAnswer()), SideThreads.of(convo.id));
            assertEquals(1, requests.size(), "the agent's model was asked once");
            assertEquals(1, fallback.calls.get(), "then its fallback, once");
            var recorded = JsonParser.parseString(usageRows(convo.id).getFirst()).getAsJsonObject();
            assertEquals(1, usageRows(convo.id).size());
            assertEquals(fallback.provider, recorded.get("modelProvider").getAsString());
            assertEquals(HeldModel.OTHER_MODEL, recorded.get("modelId").getAsString());
        }
    }

    @Test
    void anAgentWhoseProviderIsGoneHasItsSideQuestionAnsweredByItsFallback() {
        var convo = seedOn("no-such-provider-" + UUID.randomUUID().toString().substring(0, 8), "web",
                "Plan the migration.", "Step one backs up the database.");
        withFallback(convo, model.provider, HeldModel.OTHER_MODEL);

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(List.of(result.sideAnswer()), SideThreads.of(convo.id));
        assertEquals(List.of(HeldModel.OTHER_MODEL), requests.stream().map(r -> r.get("model").getAsString()).toList());
        var recorded = JsonParser.parseString(usageRows(convo.id).getFirst()).getAsJsonObject();
        assertEquals(model.provider, recorded.get("modelProvider").getAsString());
        assertEquals(HeldModel.OTHER_MODEL, recorded.get("modelId").getAsString());
    }

    @Test
    void aRouterAgentsSideQuestionGoesWholeToTheRoutersPickCappedAtThatModelsMaxTokens() {
        routeChatTo(model.provider, HeldModel.MODEL);
        var convo = seedAgentOn(ModelRouter.PROVIDER, ModelRouter.MODEL_ID, "web", "Plan the migration.",
                "Step one backs up the database.");
        var expected = new ArrayList<>(wire(nextTurnMessages(convo, HeldModel.MODEL)));
        expected.add("user " + SideQuestion.QUESTION_PREFIX + ASK);

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(1, requests.size());
        var request = requests.getFirst();
        assertEquals(HeldModel.MODEL, request.get("model").getAsString());
        assertEquals(expected, wire(request.getAsJsonArray("messages")));
        assertEquals(MODEL_MAX_TOKENS, request.get("max_tokens").getAsInt());
    }

    @Test
    void aRouterAgentsSideQuestionIsTrimmedToTheWindowOfTheRoutersPick() {
        model.listing(30_000);
        routeChatTo(model.provider, HeldModel.MODEL);
        var convo = seedAgentOn(ModelRouter.PROVIDER, ModelRouter.MODEL_ID, "web", "Plan the migration.",
                TOO_LONG_FOR_30K, "And after the backup?", "The data moves.");
        var nextTurnPrompt = wire(nextTurnMessages(convo, HeldModel.MODEL)).getFirst();

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(1, requests.size());
        var request = requests.getFirst();
        assertEquals(HeldModel.MODEL, request.get("model").getAsString());
        assertEquals(List.of(nextTurnPrompt + TWO_LEFT_OUT, "user And after the backup?", "assistant The data moves.",
                "user " + SideQuestion.QUESTION_PREFIX + ASK), wire(request.getAsJsonArray("messages")));
        assertEquals(MODEL_MAX_TOKENS, request.get("max_tokens").getAsInt());
    }

    @Test
    void anAgentWhoseProviderIsGoneHasItsSideQuestionTrimmedToItsFallbacksWindow() {
        model.listing(30_000);
        var convo = seedAgentOn("no-such-provider-" + UUID.randomUUID().toString().substring(0, 8), "gone-model",
                "web", "Plan the migration.", TOO_LONG_FOR_30K, "And after the backup?", "The data moves.");
        withFallback(convo, model.provider, HeldModel.MODEL);
        var nextTurnPrompt = wire(nextTurnMessages(convo, HeldModel.MODEL)).getFirst();

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(1, requests.size());
        var request = requests.getFirst();
        assertEquals(HeldModel.MODEL, request.get("model").getAsString());
        assertEquals(List.of(nextTurnPrompt + TWO_LEFT_OUT, "user And after the backup?", "assistant The data moves.",
                "user " + SideQuestion.QUESTION_PREFIX + ASK), wire(request.getAsJsonArray("messages")));
        assertEquals(MODEL_MAX_TOKENS, request.get("max_tokens").getAsInt());
    }

    // JF-949: the configured pair names no window here, so a history built for it shortens what the next turn sends whole.

    @Test
    void aRouterAgentsSideQuestionReadsALongEarlierMessageWholeAsItsNextTurnDoes() throws Exception {
        model.listing(200_000);
        routeChatTo(model.provider, HeldModel.MODEL);
        assertReadsALongEarlierMessageAsTheNextTurnDoes(seedAgentOn(ModelRouter.PROVIDER, ModelRouter.MODEL_ID,
                "telegram", LONG_PASTE, "Noted.", "And after the backup?", "The data moves."));
    }

    @Test
    void anAgentWhoseProviderIsGoneHasItsSideQuestionReadALongEarlierMessageWholeAsItsNextTurnDoes() throws Exception {
        model.listing(200_000);
        var convo = seedAgentOn("no-such-provider-" + UUID.randomUUID().toString().substring(0, 8), "gone-model",
                "telegram", LONG_PASTE, "Noted.", "And after the backup?", "The data moves.");
        withFallback(convo, model.provider, HeldModel.MODEL);
        assertReadsALongEarlierMessageAsTheNextTurnDoes(convo);
    }

    /** {@code convo}, seeded with {@link #LONG_PASTE} first, sends it whole to a side question and to the turn after. */
    private void assertReadsALongEarlierMessageAsTheNextTurnDoes(Conversation convo) throws InterruptedException {
        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(List.of(HeldModel.MODEL), models(requests));
        var side = wire(requests.getFirst().getAsJsonArray("messages"));
        assertEquals(List.of("user " + LONG_PASTE, "assistant Noted.", "user And after the backup?",
                "assistant The data moves.", "user " + SideQuestion.QUESTION_PREFIX + ASK), side.subList(1, side.size()));

        onTelegram(convo, "And after that?");

        var turn = wire(requests.get(1).getAsJsonArray("messages"));
        assertEquals("user And after that?", turn.get(side.size() - 1));
        assertEquals(turn.subList(0, side.size() - 1), side.subList(0, side.size() - 1),
                "the system prompt and the history, as the next turn sends them");
    }

    @Test
    void aRouterAgentsSideQuestionShortensAnEarlierMessageOnlyPastATenthOfTheWindowOfTheRoutersPick() {
        model.listing(200_000);
        routeChatTo(model.provider, HeldModel.MODEL);
        // A tenth of the window is 20,000 tokens, counted at four characters each.
        var atTheLimit = "row1,".repeat(16_000);
        var pastIt = atTheLimit + ".";
        var convo = seedAgentOn(ModelRouter.PROVIDER, ModelRouter.MODEL_ID, "web", atTheLimit, "Noted.", pastIt,
                "Noted too.", "And after the backup?", "The data moves.");

        btw(convo, ASK);

        var preview = ToolResultPruner.previewEarlierUserMessages(List.of(ChatMessage.user(pastIt),
                ChatMessage.assistant("Noted too."), ChatMessage.user("And after the backup?")), 80_000, null, null, true)
                .getFirst().content();
        assertNotEquals(pastIt, preview);
        var sent = wire(requests.getFirst().getAsJsonArray("messages"));
        assertEquals(List.of("user " + atTheLimit, "assistant Noted.", "user " + preview, "assistant Noted too.",
                "user And after the backup?", "assistant The data moves.", "user " + SideQuestion.QUESTION_PREFIX + ASK),
                sent.subList(1, sent.size()));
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

    @Test
    void aResetWhileASideQuestionIsAnsweredKeepsItsAnswerOutOfTheFreshThread() throws Exception {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        var asked = new AtomicReference<Commands.Result>();

        whileTheSideCallIsHeld(convo, asked,
                () -> Commands.execute(Commands.Command.RESET, convo.agent, "web", convo.peerId, convo, null, true));

        assertEquals(SideQuestion.RESET, asked.get().responseText());
        assertNull(asked.get().sideAnswer());
        assertEquals(List.of(), SideThreads.of(convo.id));
        assertEquals(1, usageRows(convo.id).size(), "the call was made, so its tokens count");
        answer = _ -> completion("Right after the backup.");
        btw(convo, "When does it run?");
        var sent = wire(requests.get(1).getAsJsonArray("messages"));
        assertEquals(List.of("user " + SideQuestion.QUESTION_PREFIX + "When does it run?"),
                sent.stream().filter(m -> m.contains(SideQuestion.QUESTION_PREFIX) || m.contains(SIDE)).toList());
    }

    @Test
    void aDismissWhileASideQuestionIsAnsweredStillKeepsItsAnswer() throws Exception {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        var earlier = btw(convo, "Which step is first?").sideAnswer();
        assertNotNull(earlier);
        var asked = new AtomicReference<Commands.Result>();

        whileTheSideCallIsHeld(convo, asked, () -> SideThreads.dismiss(convo.id));

        var kept = asked.get().sideAnswer();
        assertNotNull(kept);
        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, asked.get().responseText());
        assertEquals(List.of(kept), SideThreads.of(convo.id));
    }

    @Test
    void aDeleteWhileASideQuestionIsAnsweredLeavesNoThreadAndSaysTheConversationIsGone() throws Exception {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        var asked = new AtomicReference<Commands.Result>();

        whileTheSideCallIsHeld(convo, asked, () -> Tx.run(() -> ConversationService.deleteByIds(List.of(convo.id))));

        assertEquals(SideQuestion.GONE, asked.get().responseText());
        assertNull(asked.get().sideAnswer());
        assertEquals(List.of(), SideThreads.of(convo.id));
        assertEquals(List.of(), usageRows(convo.id));
    }

    // --- an answer that reaches for a tool ---

    @ParameterizedTest
    @ValueSource(strings = {
            "<tool_call>{\"name\": \"lookup\", \"arguments\": {}}</tool_call>",
            "<tool_use>{\"name\": \"lookup\", \"input\": {}}</tool_use>",
            "<function_calls><invoke name=\"lookup\"></invoke></function_calls>",
            "<invoke name=\"lookup\"></invoke>",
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

    @ParameterizedTest
    @ValueSource(strings = {"telegram", "slack", "whatsapp"})
    void aGuestsSideQuestionIsRefusedWithoutCallingTheModelOrKeepingAnything(String channelType) throws Exception {
        var convo = seed(channelType, "Plan the migration.", "Step one backs up the database.");
        var sink = new ChannelTurnStopTest.RecordingSink();
        var builtFor = new CopyOnWriteArrayList<@Nullable Long>();

        // No owner bound: a group guest, an owner-less Slack binding's user and any WhatsApp sender but its owner arrive so.
        onFreshThread(() -> AgentRunner.processInboundForAgentStreaming(convo.agent, channelType, convo.peerId,
                "/btw " + ASK, id -> {
                    builtFor.add(id);
                    return sink;
                }));
        var result = Commands.execute(Commands.Command.BTW, convo.agent, channelType, convo.peerId, convo, ASK, false);

        assertEquals(List.of("seal " + NOT_OWNER), sink.events());
        assertEquals(Collections.singletonList(null), builtFor,
                "the refusal's sink holds no conversation, so sealing it leaves a running turn's checkpoint alone");
        assertEquals(NOT_OWNER, result.responseText());
        assertFalse(result.saved());
        assertNull(result.sideAnswer());
        assertNull(result.sideFailure());
        assertEquals(List.of(), requests);
        assertEquals(List.of(), SideThreads.of(convo.id));
        assertEquals(List.of(), usageRows(convo.id));
        assertEquals(List.of("user Plan the migration.", "assistant Step one backs up the database."), rows(convo.id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"telegram", "slack", "whatsapp"})
    void aGuestWhoseFirstMessageIsASideQuestionIsRefusedWithoutTheTypingCueOrAConversation(String channelType)
            throws Exception {
        var agent = seed(channelType).agent;
        var peer = channelType + "-guest-" + UUID.randomUUID().toString().substring(0, 8);
        var sink = new CueRecordingSink();
        var builtFor = new CopyOnWriteArrayList<@Nullable Long>();

        onFreshThread(() -> AgentRunner.processInboundForAgentStreaming(agent, channelType, peer, "/btw " + ASK,
                id -> {
                    builtFor.add(id);
                    return sink;
                }));

        assertEquals(List.of("seal " + NOT_OWNER), sink.events());
        assertEquals(Collections.singletonList(null), builtFor);
        assertNull(Tx.run(() -> ConversationService.find(agent, channelType, peer)), "no conversation was started");
        assertEquals(List.of(), requests);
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
    void aStreamWithNoChoiceSaysTheModelReturnedNoAnswerAndKeepsOnlyItsTokens() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        // A stream with no content, no tool call and no finish reason, which the provider reads as no choice at all.
        answer = _ -> "{\"choices\":[],\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":0,\"total_tokens\":120}}";

        var result = btw(convo, ASK);

        assertEquals(SideQuestion.EMPTY, result.responseText());
        assertNull(result.sideAnswer());
        assertEquals(List.of(), SideThreads.of(convo.id));
        assertEquals(1, usageRows(convo.id).size(), "the call was made, so its tokens count");
    }

    @Test
    void aSideQuestionIsAskedAtTheConversationsThinkingLevelAndWithThinkingOffWhenItHasNone() {
        var thinking = seedAgentOn(model.provider, HeldModel.THINKING_MODEL, "web", "Plan the migration.",
                "Step one backs up the database.");
        conversationThinksAt(thinking, "high");
        var off = seedAgentOn(model.provider, HeldModel.THINKING_MODEL, "web", "Plan the migration.",
                "Step one backs up the database.");

        btw(thinking, ASK);
        btw(off, ASK);

        assertEquals(List.of("high", "none"), efforts(),
                "the level /think chose, then the explicit off a thinking model needs");
    }

    @Test
    void anAgentWhoseProviderIsGoneHasItsSideQuestionAskedAtTheEffortItsNextTurnReasonsAt() throws Exception {
        var convo = seedOnAMissingProvider("telegram", HeldModel.THINKING_MODEL);
        agentThinksAt(convo, "high");

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, btw(convo, ASK).responseText());
        onTelegram(convo, "And after that?");

        assertEquals(List.of(HeldModel.THINKING_MODEL, HeldModel.THINKING_MODEL), models(requests));
        assertEquals(List.of("high", "high"), efforts(), "the side question's, then the turn's");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "medium")
    void aSideQuestionAnsweredByAFallbackHasThinkingOffWhenTheAgentHasNoLevelTheFallbackOffers(@Nullable String level) {
        var convo = seedOnAMissingProvider("web", HeldModel.THINKING_MODEL);
        agentThinksAt(convo, level);

        btw(convo, ASK);

        assertEquals(List.of("none"), efforts(), "the explicit off a thinking model needs");
    }

    @Test
    void aSideQuestionAnsweredByAFallbackThatDoesNotThinkIsSentNoEffort() {
        var convo = seedOnAMissingProvider("web", HeldModel.MODEL);
        agentThinksAt(convo, "high");

        btw(convo, ASK);

        assertEquals(1, requests.size());
        assertFalse(requests.getFirst().has("reasoning_effort"));
    }

    @Test
    void aRouterAgentsSideQuestionIsAskedAtTheChatClassEffortWhateverTheAgentsOwnThinkingMode() {
        routeChatTo(model.provider, HeldModel.THINKING_MODEL);
        var unset = seedAgentOn(ModelRouter.PROVIDER, ModelRouter.MODEL_ID, "web", "Plan the migration.", "Done.");
        var high = seedAgentOn(ModelRouter.PROVIDER, ModelRouter.MODEL_ID, "web", "Plan the migration.", "Done.");
        agentThinksAt(high, "high");

        btw(unset, ASK);
        btw(high, ASK);

        assertEquals(List.of(HeldModel.THINKING_MODEL, HeldModel.THINKING_MODEL), models(requests));
        assertEquals(List.of("low", "low"), efforts());
    }

    @Test
    void aRouterAgentsSideQuestionIsAskedAtTheLowestLevelOfAPickWithoutTheChatClassEffort() {
        model.thinkingAt("medium", "high", "max");
        routeChatTo(model.provider, HeldModel.THINKING_MODEL);
        var convo = seedAgentOn(ModelRouter.PROVIDER, ModelRouter.MODEL_ID, "web", "Plan the migration.", "Done.");

        btw(convo, ASK);

        assertEquals(List.of("medium"), efforts());
    }

    @Test
    void aRouterAgentsSideQuestionToAPickThatDoesNotThinkIsSentNoEffort() {
        routeChatTo(model.provider, HeldModel.MODEL);
        var convo = seedAgentOn(ModelRouter.PROVIDER, ModelRouter.MODEL_ID, "web", "Plan the migration.", "Done.");

        btw(convo, ASK);

        assertEquals(List.of(HeldModel.MODEL), models(requests));
        assertFalse(requests.getFirst().has("reasoning_effort"));
    }

    @ParameterizedTest
    @CsvSource({"high, high", Conversation.THINKING_OFF + ", none", "medium, none"})
    void aThinkingLevelChosenInARouterAgentsConversationDecidesItsSideQuestionsEffort(String chosen, String sent) {
        routeChatTo(model.provider, HeldModel.THINKING_MODEL);
        var convo = seedAgentOn(ModelRouter.PROVIDER, ModelRouter.MODEL_ID, "web", "Plan the migration.", "Done.");
        conversationThinksAt(convo, chosen);

        btw(convo, ASK);

        assertEquals(List.of(sent), efforts());
    }

    @Test
    void aRouterAgentAnsweredByItsFallbackHasItsSideQuestionAskedAtTheAgentsThinkingMode() {
        // No model is listed for the router, so it has none to pick and the turn too runs on the agent's fallback.
        var convo = seedAgentOn(ModelRouter.PROVIDER, ModelRouter.MODEL_ID, "web", "Plan the migration.", "Done.");
        withFallback(convo, model.provider, HeldModel.THINKING_MODEL);
        agentThinksAt(convo, "high");

        btw(convo, ASK);

        assertEquals(List.of(HeldModel.THINKING_MODEL), models(requests));
        assertEquals(List.of("high"), efforts());
    }

    @Test
    void aConversationSwitchedToTheRouterHasItsSideQuestionAskedAtTheChatClassEffort() {
        routeChatTo(model.provider, HeldModel.THINKING_MODEL);
        var convo = seed("web", "Plan the migration.", "Done.");
        switchedTo(convo, ModelRouter.PROVIDER, ModelRouter.MODEL_ID);

        btw(convo, ASK);

        assertEquals(List.of(HeldModel.THINKING_MODEL), models(requests));
        assertEquals(List.of("low"), efforts());
    }

    @Test
    void aConversationSwitchedAwayFromTheRouterHasItsSideQuestionAskedAtTheAgentsThinkingMode() {
        var convo = seedAgentOn(ModelRouter.PROVIDER, ModelRouter.MODEL_ID, "web", "Plan the migration.", "Done.");
        agentThinksAt(convo, "high");
        switchedTo(convo, model.provider, HeldModel.THINKING_MODEL);

        btw(convo, ASK);

        assertEquals(List.of(HeldModel.THINKING_MODEL), models(requests));
        assertEquals(List.of("high"), efforts());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSideQuestionFailedOverToAFallbackThatDoesNotThinkIsSentNoEffort(boolean routed) throws IOException {
        var reachedTheFallback = new CopyOnWriteArrayList<JsonObject>();
        try (var fallback = recording(reachedTheFallback)) {
            var convo = seedThinkingOnAModelThatRefuses(routed);
            withFallback(convo, fallback.provider, HeldModel.OTHER_MODEL);

            var result = btw(convo, ASK);

            assertEquals(Commands.SIDE_ANSWER_LABEL + FALLBACK_ANSWER, result.responseText());
            assertEquals(List.of(routed ? "low" : "high"), efforts(), "the model that refused");
            assertEquals(List.of(HeldModel.OTHER_MODEL), models(reachedTheFallback));
            assertFalse(reachedTheFallback.getFirst().has("reasoning_effort"));
            assertEquals(MODEL_MAX_TOKENS, reachedTheFallback.getFirst().get("max_tokens").getAsInt());
        }
    }

    @ParameterizedTest
    @CsvSource(nullValues = "unset", value = {
            "true, unset, medium, high, medium",
            "true, high, low, high, high",
            "true, high, low, medium, none",
            "true, " + Conversation.THINKING_OFF + ", low, high, none",
            "false, unset, medium, high, high",
            "false, unset, low, medium, none"})
    void aSideQuestionFailedOverToAThinkingFallbackIsAskedAtTheEffortThatModelOffers(boolean routed,
            @Nullable String chosen, String lowest, String highest, String sent) throws IOException {
        var reachedTheFallback = new CopyOnWriteArrayList<JsonObject>();
        try (var fallback = recording(reachedTheFallback)) {
            fallback.thinkingAt(lowest, highest);
            var convo = seedThinkingOnAModelThatRefuses(routed);
            withFallback(convo, fallback.provider, HeldModel.THINKING_MODEL);
            if (chosen != null) conversationThinksAt(convo, chosen);

            var result = btw(convo, ASK);

            assertEquals(Commands.SIDE_ANSWER_LABEL + FALLBACK_ANSWER, result.responseText());
            assertEquals(1, requests.size(), "the agent's model was asked once");
            assertEquals(List.of(HeldModel.THINKING_MODEL), models(reachedTheFallback));
            assertEquals(List.of(sent), efforts(reachedTheFallback));
        }
    }

    // --- telling open pages, which re-read the thread and what the side answers cost ---

    @Test
    void anAnswerTellsEveryOpenPageOnce() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");

        var heard = heardFor(convo.id, () -> btw(convo, ASK));

        assertEquals(List.of(convo.id), heard);
    }

    @Test
    void anEmptyAnswerStillTellsEveryOpenPageThatItsTokensWereSaved() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        answer = _ -> completion("");

        var heard = heardFor(convo.id, () -> btw(convo, ASK));

        assertEquals(List.of(convo.id), heard);
        assertEquals(1, usageRows(convo.id).size());
    }

    @Test
    void aResetWhileASideQuestionIsAnsweredStillTellsEveryOpenPageThatItsTokensWereSaved() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        var asked = new AtomicReference<Commands.Result>();

        var heard = heardFor(convo.id, () -> {
            try {
                whileTheSideCallIsHeld(convo, asked,
                        () -> Commands.execute(Commands.Command.RESET, convo.agent, "web", convo.peerId, convo, null,
                                true));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        });

        assertEquals(SideQuestion.RESET, asked.get().responseText());
        assertEquals(List.of(convo.id), heard, "the reset found no thread to clear, so only the saved tokens tell");
        assertEquals(1, usageRows(convo.id).size());
    }

    @Test
    void aSideQuestionTheModelRefusesSavesNoTokensAndTellsNoPage() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        answer = _ -> null;

        var heard = heardFor(convo.id, () -> btw(convo, ASK));

        assertEquals(List.of(), heard);
        assertEquals(List.of(), usageRows(convo.id));
    }

    @Test
    void aSideQuestionOnADeletedConversationSaysSoAndCallsNothing() {
        var convo = seed("web", "Plan the migration.", "Step one backs up the database.");
        Tx.run(() -> ConversationService.deleteByIds(List.of(convo.id)));

        var result = btw(convo, ASK);

        assertEquals(SideQuestion.GONE, result.responseText());
        assertEquals(List.of(), requests);
    }

    @Test
    void aSideQuestionOnADeletedConversationOfAnAgentWithNoProviderSaysTheConversationIsGone() {
        var convo = seedOn("no-such-provider-" + UUID.randomUUID().toString().substring(0, 8), "web",
                "Plan the migration.", "Step one backs up the database.");
        Tx.run(() -> ConversationService.deleteByIds(List.of(convo.id)));

        assertEquals(SideQuestion.GONE, btw(convo, ASK).responseText());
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
    void aSideQuestionOnTelegramMidTurnIsAnsweredBesideTheTurnWhoseNextCallIsSentAsItWouldHaveBeen()
            throws Exception {
        var convo = seed("telegram", "Plan the migration.", "Step one backs up the database.");
        ToolRegistryFixture.publishForTest(List.of(noop(NOOP)));
        var turnCalled = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var turnCalls = new AtomicInteger();
        var turnReply = "Step two moves the data, then step three checks it.";
        // The turn's first call is held until the side question is answered, and asks for a tool, so its second
        // call is sent after the side exchange exists.
        answer = request -> {
            if (isSideQuestion(request)) return completion(SIDE);
            if (turnCalls.incrementAndGet() > 1) return completion(turnReply);
            turnCalled.countDown();
            await(release);
            return toolCall(NOOP);
        };
        var turnSink = new ChannelTurnStopTest.RecordingSink();
        var turnFailure = new AtomicReference<Throwable>();
        var turn = Thread.ofVirtual().start(() -> {
            try {
                asOperator(convo, () -> AgentRunner.processInboundForAgentStreaming(convo.agent, "telegram", convo.peerId,
                        "What comes after step one?", _ -> turnSink));
            } catch (Throwable t) {
                turnFailure.set(t);
            }
        });
        assertTrue(turnCalled.await(30, TimeUnit.SECONDS), "the turn never called the model");

        var sideSink = new ChannelTurnStopTest.RecordingSink();
        var builtFor = new CopyOnWriteArrayList<@Nullable Long>();
        try {
            onFreshThread(() -> asOperator(convo, () -> AgentRunner.processInboundForAgentStreaming(convo.agent, "telegram",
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
        var turnRequests = requests.stream().filter(r -> !isSideQuestion(r)).toList();
        assertEquals(2, turnRequests.size());
        var first = wire(turnRequests.getFirst().getAsJsonArray("messages"));
        var expected = new ArrayList<>(first);
        expected.addAll(List.of("assistant ", "tool " + NOOP_RESULT));
        assertEquals(expected, wire(turnRequests.get(1).getAsJsonArray("messages")));
        assertEquals(List.of("user Plan the migration.", "assistant Step one backs up the database.",
                "user What comes after step one?"), first.subList(first.size() - 4, first.size() - 1));
    }

    @Test
    void aSideQuestionAskedBetweenATurnsToolRoundsSeesTheSavedRoundAndNotTheReplyStillBeingWritten() throws Exception {
        var convo = seed("telegram", "Plan the migration.", "Step one backs up the database.");
        ToolRegistryFixture.publishForTest(List.of(noop(NOOP)));
        var secondCall = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var turnCalls = new AtomicInteger();
        var turnReply = "Step two moves the data.";
        // The turn's second call, sent once its tool round is saved, is held until the side question is answered.
        answer = request -> {
            if (isSideQuestion(request)) return completion(SIDE);
            if (turnCalls.incrementAndGet() == 1) return toolCall(NOOP);
            secondCall.countDown();
            await(release);
            return completion(turnReply);
        };
        var turnSink = new ChannelTurnStopTest.RecordingSink();
        var turn = Thread.ofVirtual().start(() -> asOperator(convo, () -> AgentRunner.processInboundForAgentStreaming(
                convo.agent, "telegram", convo.peerId, "What comes after step one?", _ -> turnSink)));
        assertTrue(secondCall.await(30, TimeUnit.SECONDS), "the turn never sent its second call");

        List<String> saved;
        try {
            saved = wire(nextTurnMessages(convo));
            onFreshThread(() -> asOperator(convo, () -> AgentRunner.processInboundForAgentStreaming(convo.agent, "telegram",
                    convo.peerId, "/btw " + ASK, _ -> new ChannelTurnStopTest.RecordingSink())));
        } finally {
            release.countDown();
        }
        turnSink.awaitEnd();
        turn.join(30_000);

        var side = requests.stream().filter(SideQuestionTest::isSideQuestion).toList();
        assertEquals(1, side.size());
        assertEquals(List.of("user What comes after step one?", "assistant ", "tool " + NOOP_RESULT),
                saved.subList(saved.size() - 3, saved.size()), "the round's call and its result, and nothing after");
        var expected = new ArrayList<>(saved.subList(0, saved.size() - 2));
        expected.addAll(List.of("assistant [ASSISTANT]\n[TOOL_CALLS] [" + NOOP_CALL + "]",
                "user [TOOL] " + NOOP_RESULT + "\n[TOOL_RESULT_ID] call_1",
                "user " + SideQuestion.QUESTION_PREFIX + ASK));
        assertEquals(expected, wire(side.getFirst().getAsJsonArray("messages")));
        assertFalse(side.getFirst().has("tools"), "no tool is offered");
        assertEquals("seal " + turnReply, turnSink.events().getLast());
    }

    @Test
    void aSideQuestionOnAToolRoundIsAnsweredByAModelThatRefusesToolBlocksSentWithoutTools() {
        var convo = seed("web", "Plan the migration.");
        Tx.run(() -> {
            Conversation conversation = ConversationService.findById(convo.id);
            ConversationService.appendAssistantMessage(conversation, "Checking the schema first.", SCHEMA_CALL);
            ConversationService.appendToolResult(conversation, "call_7", "3 tables");
            ConversationService.appendAssistantMessage(conversation, "Step one backs up the database.", null);
            return null;
        });
        answer = request -> sendsToolBlocksWithoutTools(request) ? null : completion(SIDE);
        var nextTurn = wire(nextTurnMessages(convo));

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(List.of("user Plan the migration.", "assistant Checking the schema first.", "tool 3 tables",
                "assistant Step one backs up the database."), nextTurn.subList(1, nextTurn.size()));
        assertEquals(1, requests.size());
        var request = requests.getFirst();
        assertFalse(request.has("tools"), "no tool is offered: " + request);
        assertEquals(List.of(nextTurn.getFirst(), "user Plan the migration.",
                "assistant [ASSISTANT] Checking the schema first.\n[TOOL_CALLS] [" + SCHEMA_CALL + "]",
                "user [TOOL] 3 tables\n[TOOL_RESULT_ID] call_7", "assistant Step one backs up the database.",
                "user " + SideQuestion.QUESTION_PREFIX + ASK), wire(request.getAsJsonArray("messages")));
    }

    // --- the conversation's uploads, as the model that answers takes them ---

    @Test
    void aSideQuestionOnAnImageIsAnsweredByATextOnlyModelFromItsDescription() {
        var convo = seed("telegram");
        var photo = Tx.run(() -> {
            Conversation conversation = ConversationService.findById(convo.id);
            var message = ConversationService.appendUserMessage(conversation, PHOTO_QUESTION);
            var path = captioned(attach(message, MessageAttachment.KIND_IMAGE, "image/png", "photo.png", PHOTO));
            ConversationService.appendAssistantMessage(conversation, "A rack of servers.", null);
            return path;
        });
        answer = request -> sendsMedia(request) ? null : completion(SIDE);

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(1, requests.size());
        var sent = requests.getFirst().getAsJsonArray("messages");
        assertEquals(List.of(userParts(PHOTO_QUESTION + captionBlock(photo)), message("assistant", "A rack of servers."),
                message("user", SideQuestion.QUESTION_PREFIX + ASK)), afterTheSystemPrompt(sent, convo));
    }

    @Test
    void anUploadBehindHistoryTheTrimLeavesOutIsStillSentAsTheModelTakesIt() {
        model.listing(30_000);
        var answerTooLongForTheWindow = "The backup copies every table to the archive before the move starts. "
                .repeat(3_000);
        var convo = seed("web", "Plan the migration.", answerTooLongForTheWindow);
        var upload = seedPictureAndNote(convo);
        var nextTurnPrompt = wire(nextTurnMessages(convo)).getFirst();
        answer = request -> sendsMedia(request) ? null : completion(SIDE);

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(1, requests.size());
        var sent = requests.getFirst().getAsJsonArray("messages");
        assertEquals(nextTurnPrompt + TWO_LEFT_OUT, wire(sent).getFirst());
        var rest = IntStream.range(1, sent.size()).mapToObj(i -> sent.get(i).getAsJsonObject()).toList();
        assertEquals(List.of(described(upload), message("assistant", "Noted."),
                message("user", SideQuestion.QUESTION_PREFIX + ASK)), rest);
    }

    @Test
    void anUploadTheTrimForTheRoutersPickLeavesOutIsNeitherCaptionedNorItsTranscriptAwaited() throws IOException {
        model.listing(30_000);
        routeChatTo(model.provider, HeldModel.MODEL);
        var convo = seedAgentOn(ModelRouter.PROVIDER, ModelRouter.MODEL_ID, "web");
        var note = Tx.run(() -> {
            Conversation conversation = ConversationService.findById(convo.id);
            var message = ConversationService.appendUserMessage(conversation, PICTURE_AND_NOTE);
            attach(message, MessageAttachment.KIND_IMAGE, "image/png", "photo.png", PHOTO);
            var voice = attach(message, MessageAttachment.KIND_AUDIO, "audio/mpeg", "note.mp3", NOTE);
            ConversationService.appendAssistantMessage(conversation, TOO_LONG_FOR_30K, null);
            ConversationService.appendUserMessage(conversation, "And after the backup?");
            ConversationService.appendAssistantMessage(conversation, "The data moves.", null);
            return voice.id;
        });
        var nextTurnPrompt = wire(nextTurnMessages(convo, HeldModel.MODEL)).getFirst();
        // Ready at once, and dropped from the map by whoever waits for it.
        PendingTranscripts.register(note, CompletableFuture.completedFuture(NOTE_TRANSCRIPT));

        try (var captioner = HeldModel.replying(_ -> completion(PHOTO_CAPTION))) {
            var result = captioningThrough(captioner, () -> btw(convo, ASK));

            assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
            assertEquals(0, captioner.calls.get(), "captions asked for");
            assertTrue(PendingTranscripts.lookup(note).isPresent(), "the voice note's transcript was awaited");
        } finally {
            PendingTranscripts.consume(note);
        }
        assertEquals(List.of(HeldModel.MODEL), models(requests));
        assertEquals(List.of(nextTurnPrompt + TWO_LEFT_OUT, "user And after the backup?", "assistant The data moves.",
                "user " + SideQuestion.QUESTION_PREFIX + ASK),
                wire(requests.getFirst().getAsJsonArray("messages")));
    }

    @Test
    void aModelWithVisionAndAudioGetsThePictureAndVoiceNoteAndItsFallbackWithNeitherGetsTheirDescriptions()
            throws IOException {
        var reachedTheFallback = new CopyOnWriteArrayList<JsonObject>();
        try (var fallback = recording(reachedTheFallback)) {
            model.listing(HeldModel.Capability.VISION, HeldModel.Capability.AUDIO);
            var convo = seed("web");
            var upload = seedPictureAndNote(convo);
            withFallback(convo, fallback.provider, HeldModel.OTHER_MODEL);
            answer = _ -> null;

            var result = btw(convo, ASK);

            assertEquals(Commands.SIDE_ANSWER_LABEL + FALLBACK_ANSWER, result.responseText());
            assertEquals(1, requests.size());
            assertEquals(HeldModel.MODEL, requests.getFirst().get("model").getAsString());
            assertEquals(List.of(userParts(PICTURE_AND_NOTE + imageNote(upload.picture()) + audioNote(upload.note()),
                            imagePart(PHOTO), audioPart(NOTE)), message("assistant", "Noted."),
                    message("user", SideQuestion.QUESTION_PREFIX + ASK)),
                    afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
            assertEquals(1, reachedTheFallback.size());
            assertEquals(HeldModel.OTHER_MODEL, reachedTheFallback.getFirst().get("model").getAsString());
            assertFalse(reachedTheFallback.getFirst().has("tools"));
            assertEquals(List.of(described(upload), message("assistant", "Noted."),
                    message("user", SideQuestion.QUESTION_PREFIX + ASK)),
                    afterTheSystemPrompt(reachedTheFallback.getFirst().getAsJsonArray("messages"), convo));
        }
    }

    @Test
    void aModelAndItsFallbackWithoutVisionOrAudioBothGetThePicturesDescriptionAndTheVoiceNotesTranscript()
            throws IOException {
        var reachedTheFallback = new CopyOnWriteArrayList<JsonObject>();
        try (var fallback = recording(reachedTheFallback)) {
            var convo = seed("web");
            var upload = seedPictureAndNote(convo);
            withFallback(convo, fallback.provider, HeldModel.OTHER_MODEL);
            answer = _ -> null;

            var result = btw(convo, ASK);

            assertEquals(Commands.SIDE_ANSWER_LABEL + FALLBACK_ANSWER, result.responseText());
            var expected = List.of(described(upload), message("assistant", "Noted."),
                    message("user", SideQuestion.QUESTION_PREFIX + ASK));
            assertEquals(1, requests.size());
            assertEquals(HeldModel.MODEL, requests.getFirst().get("model").getAsString());
            assertEquals(expected, afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
            assertEquals(1, reachedTheFallback.size());
            assertEquals(HeldModel.OTHER_MODEL, reachedTheFallback.getFirst().get("model").getAsString());
            assertEquals(expected,
                    afterTheSystemPrompt(reachedTheFallback.getFirst().getAsJsonArray("messages"), convo));
        }
    }

    @Test
    void aModelWithVideoWatchesTheClipAndItsFallbackWithoutVisionGetsItsSummary() throws IOException {
        var reachedTheFallback = new CopyOnWriteArrayList<JsonObject>();
        try (var fallback = recording(reachedTheFallback)) {
            model.listing(HeldModel.Capability.VISION, HeldModel.Capability.VIDEO);
            var convo = seed("web");
            var clip = seedClip(convo);
            withFallback(convo, fallback.provider, HeldModel.OTHER_MODEL);
            answer = _ -> null;

            var result = btw(convo, ASK);

            assertEquals(Commands.SIDE_ANSWER_LABEL + FALLBACK_ANSWER, result.responseText());
            assertEquals(1, requests.size());
            assertEquals(List.of(userParts(CLIP_QUESTION + videoNote(clip), videoPart(CLIP)),
                    message("assistant", "Noted."), message("user", SideQuestion.QUESTION_PREFIX + ASK)),
                    afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
            assertEquals(1, reachedTheFallback.size());
            assertEquals(List.of(message("user", CLIP_QUESTION + videoNote(clip) + "\n\n" + CLIP_SUMMARY),
                    message("assistant", "Noted."), message("user", SideQuestion.QUESTION_PREFIX + ASK)),
                    afterTheSystemPrompt(reachedTheFallback.getFirst().getAsJsonArray("messages"), convo));
        }
    }

    @Test
    void aClipTheAgentsOwnModelWouldWatchReachesAModelPickedWithoutVideoAsItsSummary() {
        model.listing(HeldModel.Capability.VISION, HeldModel.Capability.VIDEO);
        var convo = seed("web");
        var clip = seedClip(convo);
        Tx.run(() -> {
            Conversation conversation = ConversationService.findById(convo.id);
            conversation.modelProviderOverride = model.provider;
            conversation.modelIdOverride = HeldModel.OTHER_MODEL;
            conversation.save();
        });
        answer = request -> sendsMedia(request) ? null : completion(SIDE);

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(1, requests.size());
        assertEquals(HeldModel.OTHER_MODEL, requests.getFirst().get("model").getAsString());
        assertEquals(List.of(message("user", CLIP_QUESTION + videoNote(clip) + "\n\n" + CLIP_SUMMARY),
                message("assistant", "Noted."), message("user", SideQuestion.QUESTION_PREFIX + ASK)),
                afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
    }

    @Test
    void aModelPickedWithVideoWatchesAClipTheAgentsOwnModelWouldGetAsItsSummary() {
        model.listing(HeldModel.Capability.VIDEO);
        var convo = seedAgentOn(model.provider, HeldModel.OTHER_MODEL, "web");
        var clip = seedClip(convo);
        Tx.run(() -> {
            Conversation conversation = ConversationService.findById(convo.id);
            conversation.modelProviderOverride = model.provider;
            conversation.modelIdOverride = HeldModel.MODEL;
            conversation.save();
        });

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(1, requests.size());
        assertEquals(HeldModel.MODEL, requests.getFirst().get("model").getAsString());
        assertEquals(List.of(userParts(CLIP_QUESTION + videoNote(clip), videoPart(CLIP)),
                message("assistant", "Noted."), message("user", SideQuestion.QUESTION_PREFIX + ASK)),
                afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
    }

    @Test
    void aPictureAModelWithVisionRefusesIsSentAgainAsItsDescription() {
        model.listing(HeldModel.Capability.VISION);
        var convo = seed("web");
        var photo = seedPhoto(convo, PHOTO_CAPTION);
        refusal = IMAGE_REFUSAL;
        answer = request -> carries(request, "image_url") ? null : completion(SIDE);

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(List.of(HeldModel.MODEL, HeldModel.MODEL), models(requests));
        var question = message("user", SideQuestion.QUESTION_PREFIX + ASK);
        assertEquals(List.of(userParts(PHOTO_QUESTION + imageNote(photo), imagePart(PHOTO)),
                message("assistant", "Noted."), question),
                afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
        assertEquals(List.of(userParts(PHOTO_QUESTION + captionBlock(photo)), message("assistant", "Noted."),
                question), afterTheSystemPrompt(requests.get(1).getAsJsonArray("messages"), convo));
    }

    @Test
    void aVoiceNoteAModelWithAudioRefusesIsSentAgainAsItsTranscriptBesideThePicture() {
        model.listing(HeldModel.Capability.VISION, HeldModel.Capability.AUDIO);
        var convo = seed("web");
        var upload = seedPictureAndNote(convo);
        refusal = AUDIO_REFUSAL;
        answer = request -> carries(request, "input_audio") ? null : completion(SIDE);

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(List.of(HeldModel.MODEL, HeldModel.MODEL), models(requests));
        var question = message("user", SideQuestion.QUESTION_PREFIX + ASK);
        assertEquals(List.of(userParts(PICTURE_AND_NOTE + imageNote(upload.picture()) + audioNote(upload.note()),
                                imagePart(PHOTO), audioPart(NOTE)), message("assistant", "Noted."), question),
                afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
        assertEquals(List.of(userParts(PICTURE_AND_NOTE + transcriptBlock(upload.note()) + imageNote(upload.picture()),
                                imagePart(PHOTO)), message("assistant", "Noted."), question),
                afterTheSystemPrompt(requests.get(1).getAsJsonArray("messages"), convo));
    }

    @Test
    void aVoiceNoteRefusedWithNoTranscriptToSendInItsPlaceLeavesTheQuestionUnanswered() {
        model.listing(HeldModel.Capability.AUDIO);
        var convo = seed("web");
        seedNote(convo);
        refusal = AUDIO_REFUSAL;
        answer = request -> carries(request, "input_audio") ? null : completion(SIDE);

        var result = btw(convo, ASK);

        assertEquals(ErrorRendering.RICH.render(LlmErrorTemplates.forFailure(new LlmErrorTemplates.Failure(
                LlmErrorTemplates.Remedy.UNCLASSIFIED, model.provider, HeldModel.MODEL, null, null))),
                result.responseText());
        assertEquals(1, requests.size());
        assertEquals(List.of(), SideThreads.of(convo.id));
    }

    @Test
    void aPictureRefusedForAnotherReasonIsNotSentAgain() {
        model.listing(HeldModel.Capability.VISION);
        var convo = seed("web");
        seedPhoto(convo, PHOTO_CAPTION);
        answer = _ -> null;

        var result = btw(convo, ASK);

        assertEquals(ErrorRendering.RICH.render(LlmErrorTemplates.forFailure(new LlmErrorTemplates.Failure(
                LlmErrorTemplates.Remedy.UNCLASSIFIED, model.provider, HeldModel.MODEL, null, null))),
                result.responseText());
        assertEquals(1, requests.size());
        assertEquals(List.of(), usageRows(convo.id));
    }

    @Test
    void aPictureTheModelAndItsFallbackBothRefuseIsSentAgainAsItsDescriptionAndPricedOnTheModelThatAnswered()
            throws IOException {
        var reachedTheFallback = new CopyOnWriteArrayList<JsonObject>();
        try (var fallback = new HeldModel((_, exchange, request) -> {
            reachedTheFallback.add(request);
            if (!carries(request, "image_url")) {
                LlmReplyFixture.send(exchange, completion(FALLBACK_ANSWER));
                return;
            }
            var body = IMAGE_REFUSAL.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(400, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        })) {
            model.listing(HeldModel.Capability.VISION);
            fallback.listing(HeldModel.Capability.VISION);
            var convo = seed("web");
            var photo = seedPhoto(convo, PHOTO_CAPTION);
            withFallback(convo, fallback.provider, HeldModel.MODEL);
            refusal = IMAGE_REFUSAL;
            answer = request -> carries(request, "image_url") ? null : completion(SIDE);

            var result = btw(convo, ASK);

            assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
            var asPixels = List.of(userParts(PHOTO_QUESTION + imageNote(photo), imagePart(PHOTO)),
                    message("assistant", "Noted."), message("user", SideQuestion.QUESTION_PREFIX + ASK));
            assertEquals(2, requests.size());
            assertEquals(asPixels, afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
            assertEquals(List.of(userParts(PHOTO_QUESTION + captionBlock(photo)), message("assistant", "Noted."),
                    message("user", SideQuestion.QUESTION_PREFIX + ASK)),
                    afterTheSystemPrompt(requests.get(1).getAsJsonArray("messages"), convo));
            assertEquals(1, reachedTheFallback.size());
            assertEquals(asPixels,
                    afterTheSystemPrompt(reachedTheFallback.getFirst().getAsJsonArray("messages"), convo));
            var recorded = JsonParser.parseString(usageRows(convo.id).getFirst()).getAsJsonObject();
            assertEquals(model.provider, recorded.get("modelProvider").getAsString());
            assertEquals(HeldModel.MODEL, recorded.get("modelId").getAsString());
        }
    }

    // --- JF-1157: the agent's vision and captions switches ---

    @Test
    void anAgentWithVisionOffAndItsFallbackBothGetThePicturesDescriptionThoughBothModelsHaveVision()
            throws IOException {
        var reachedTheFallback = new CopyOnWriteArrayList<JsonObject>();
        try (var fallback = recording(reachedTheFallback)) {
            model.listing(HeldModel.Capability.VISION);
            fallback.listing(HeldModel.Capability.VISION);
            var convo = switched(seed("web"), false, true);
            var photo = seedPhoto(convo, PHOTO_CAPTION);
            withFallback(convo, fallback.provider, HeldModel.MODEL);
            answer = _ -> null;

            var result = btw(convo, ASK);

            assertEquals(Commands.SIDE_ANSWER_LABEL + FALLBACK_ANSWER, result.responseText());
            var expected = List.of(userParts(PHOTO_QUESTION + captionBlock(photo)), message("assistant", "Noted."),
                    message("user", SideQuestion.QUESTION_PREFIX + ASK));
            assertEquals(1, requests.size());
            assertEquals(expected, afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
            assertEquals(1, reachedTheFallback.size());
            assertEquals(expected,
                    afterTheSystemPrompt(reachedTheFallback.getFirst().getAsJsonArray("messages"), convo));
        }
    }

    @Test
    void anAgentWithCaptionsOffGetsANoteInPlaceOfTheDescriptionStoredOnThePicture() {
        var convo = switched(seed("web"), true, false);
        var photo = seedPhoto(convo, PHOTO_CAPTION);
        answer = _ -> completion(SIDE);

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(List.of(userParts(PHOTO_QUESTION + pictureNote(photo)), message("assistant", "Noted."),
                message("user", SideQuestion.QUESTION_PREFIX + ASK)),
                afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
    }

    @Test
    void aPictureAModelWithVisionRefusesIsSentAgainAsUnavailableForAnAgentWithCaptionsOff() {
        model.listing(HeldModel.Capability.VISION);
        var convo = switched(seed("web"), true, false);
        var photo = seedPhoto(convo, PHOTO_CAPTION);
        refusal = IMAGE_REFUSAL;
        answer = request -> carries(request, "image_url") ? null : completion(SIDE);

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(List.of(HeldModel.MODEL, HeldModel.MODEL), models(requests));
        var question = message("user", SideQuestion.QUESTION_PREFIX + ASK);
        assertEquals(List.of(userParts(PHOTO_QUESTION + imageNote(photo), imagePart(PHOTO)),
                message("assistant", "Noted."), question),
                afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
        assertEquals(List.of(userParts(PHOTO_QUESTION + unavailableNote(photo)), message("assistant", "Noted."),
                question), afterTheSystemPrompt(requests.get(1).getAsJsonArray("messages"), convo));
    }

    @Test
    void anAgentWithAudioOffGetsItsVoiceNoteAsItsTranscriptThoughTheModelHasAudio() {
        model.listing(HeldModel.Capability.VISION, HeldModel.Capability.AUDIO);
        var convo = audioSwitched(seed("web"), false, true);
        var upload = seedPictureAndNote(convo);
        answer = _ -> completion(SIDE);

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(List.of(userParts(PICTURE_AND_NOTE + transcriptBlock(upload.note()) + imageNote(upload.picture()),
                        imagePart(PHOTO)), message("assistant", "Noted."),
                message("user", SideQuestion.QUESTION_PREFIX + ASK)),
                afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
    }

    @Test
    void anAgentWithTranscriptionOffGetsANoteInPlaceOfTheTranscriptStoredOnItsVoiceNote() {
        model.listing(HeldModel.Capability.VISION);
        var convo = audioSwitched(seed("web"), true, false);
        var upload = seedPictureAndNote(convo);
        answer = _ -> completion(SIDE);

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(List.of(userParts(PICTURE_AND_NOTE + cannotHearNote(upload.note()) + imageNote(upload.picture()),
                        imagePart(PHOTO)), message("assistant", "Noted."),
                message("user", SideQuestion.QUESTION_PREFIX + ASK)),
                afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
    }

    /** {@code convo} with its agent's switches set, stored and on the instance the side question is given. */
    private static Conversation audioSwitched(Conversation convo, boolean audio, boolean transcription) {
        Tx.run(() -> {
            Agent agent = Agent.findById(convo.agent.id);
            agent.audioEnabled = audio;
            agent.transcriptionEnabled = transcription;
            agent.save();
        });
        convo.agent.audioEnabled = audio;
        convo.agent.transcriptionEnabled = transcription;
        return convo;
    }

    /** What a model is sent for a voice note when the agent cannot hear audio at all. */
    private static String cannotHearNote(String note) {
        return "\n\n[Voice note \"note.mp3\": a voice note or audio file was sent here, but you cannot hear audio, so "
                + "you cannot know what it says; tell the sender you cannot hear audio rather than asking for it again. "
                + "The file is in your workspace at \"" + note + "\", which you can move/copy/send with the documents or "
                + "filesystem tools]";
    }

    private static Conversation switched(Conversation convo, boolean vision, boolean captions) {
        Tx.run(() -> {
            Agent agent = Agent.findById(convo.agent.id);
            agent.visionEnabled = vision;
            agent.captionsEnabled = captions;
            agent.save();
        });
        convo.agent.visionEnabled = vision;
        convo.agent.captionsEnabled = captions;
        return convo;
    }

    /** What a model is sent for a picture when the agent cannot view pictures at all. */
    private static String pictureNote(String picture) {
        return "\n\n[Image \"photo.png\": a picture was sent here, but you cannot view pictures, so you cannot know what "
                + "it shows; tell the sender you cannot view pictures rather than asking for it again. The file is in "
                + "your workspace at \"" + picture + "\", which you can move/copy/send with the documents or filesystem "
                + "tools]";
    }

    /** What a model is sent for a picture it could not take this time, with no description to stand in for it. */
    private static String unavailableNote(String picture) {
        return "\n\n[Image: auto-description unavailable for \"photo.png\" — you cannot read the image contents "
                + "directly; the file is in your workspace at \"" + picture + "\", which you can move/copy/send with the "
                + "documents or filesystem tools]";
    }

    @Test
    void anUploadWhoseDescriptionNoLongerFitsTheWindowLeavesTheOldestMessagesOut() {
        var history = "The backup copies every table to the archive before the move starts. ".repeat(400);
        var caption = "A rack of servers with blue status lights and a label on every drive bay. ".repeat(400).strip();
        var convo = seed("web", "Plan the migration.", history);
        var photo = seedPhoto(convo, caption);
        var prompt = nextTurnMessages(convo).getFirst();
        // Wide enough for the history beside the picture, and too narrow for it beside the picture's description.
        var fits = tokens(prompt) + tokens(ChatMessage.assistant(history)) + tokens(ChatMessage.user(caption)) / 2;
        model.listing((int) Math.ceil(fits * ContextWindowManager.resolveSafetyMultiplier(model.provider,
                HeldModel.MODEL)) + REPLY_RESERVE);
        answer = request -> sendsMedia(request) ? null : completion(SIDE);

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(1, requests.size());
        var sent = requests.getFirst().getAsJsonArray("messages");
        assertEquals(wire(List.of(prompt)).getFirst() + TWO_LEFT_OUT, wire(sent).getFirst());
        var rest = IntStream.range(1, sent.size()).mapToObj(i -> sent.get(i).getAsJsonObject()).toList();
        assertEquals(List.of(userParts(PHOTO_QUESTION + captionBlock(caption, photo)), message("assistant", "Noted."),
                message("user", SideQuestion.QUESTION_PREFIX + ASK)), rest);
    }

    @Test
    void aModelItsProviderDoesNotListGetsThePictureAndVoiceNoteAsText() {
        var convo = seed("web");
        var upload = seedPictureAndNote(convo);
        Tx.run(() -> {
            Conversation conversation = ConversationService.findById(convo.id);
            conversation.modelProviderOverride = model.provider;
            conversation.modelIdOverride = "unlisted-model";
            conversation.save();
        });
        answer = request -> sendsMedia(request) ? null : completion(SIDE);

        var result = btw(convo, ASK);

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(List.of("unlisted-model"), models(requests));
        assertEquals(List.of(described(upload), message("assistant", "Noted."),
                message("user", SideQuestion.QUESTION_PREFIX + ASK)),
                afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
    }

    @Test
    void aVoiceNoteWithNoTranscriptReachesAModelWithoutAudioAsANoteSayingSo() {
        var convo = seed("web");
        var note = seedNote(convo);
        answer = request -> sendsMedia(request) ? null : completion(SIDE);

        // An engine is set, so the missing transcript is one it made no words of, not a voice note the agent cannot hear.
        var result = withSetting("transcription.provider", "openrouter", () -> btw(convo, ASK));

        assertEquals(Commands.SIDE_ANSWER_LABEL + SIDE, result.responseText());
        assertEquals(List.of(userParts(NOTE_QUESTION + "\n\n[Voice note note.mp3: transcription unavailable"
                        + audioFileNote(note) + "]"), message("assistant", "Noted."),
                message("user", SideQuestion.QUESTION_PREFIX + ASK)),
                afterTheSystemPrompt(requests.getFirst().getAsJsonArray("messages"), convo));
    }

    @Test
    void theTurnAfterASideQuestionSendsTheModelExactlyWhatItWouldHaveWithoutIt() throws Exception {
        var convo = seed("telegram", "Plan the migration.", "Step one backs up the database.");
        var firstReply = "Next, the data moves.";
        var secondReply = "Then the checks run.";
        var turnCalls = new AtomicInteger();
        answer = request -> completion(isSideQuestion(request) ? SIDE
                : turnCalls.incrementAndGet() == 1 ? firstReply : secondReply);

        onTelegram(convo, "What comes after step one?");
        onTelegram(convo, "/btw " + ASK);
        onTelegram(convo, "And after that?");

        var turnRequests = requests.stream().filter(r -> !isSideQuestion(r)).toList();
        assertEquals(2, turnRequests.size());
        var first = wire(turnRequests.getFirst().getAsJsonArray("messages"));
        var second = wire(turnRequests.get(1).getAsJsonArray("messages"));
        var expected = new ArrayList<>(first.subList(0, first.size() - 1));
        expected.addAll(List.of("assistant " + firstReply, "user And after that?"));
        assertEquals(expected, second.subList(0, second.size() - 1));
        // Each turn ends on the clock, which reads the minute it was sent in.
        assertTrue(first.getLast().startsWith("user \n" + CurrentTimeInjector.HEADING + "\n"), first.getLast());
        assertEquals(withoutTheMinute(first.getLast()), withoutTheMinute(second.getLast()));
        assertEquals(List.of(ASK), SideThreads.of(convo.id).stream().map(SideThreads.Exchange::question).toList(),
                "the exchange is still kept, apart from the conversation");
        assertEquals(List.of("user Plan the migration.", "assistant Step one backs up the database.",
                "user What comes after step one?", "assistant " + firstReply, "user And after that?",
                "assistant " + secondReply), rows(convo.id));
    }

    @Test
    void aSideQuestionOnSlackMidTurnLeavesTheTurnsStatusLineAlone() throws Exception {
        var convo = seed("slack", "Plan the migration.", "Step one backs up the database.");
        var turnCalled = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        answer = request -> {
            if (isSideQuestion(request)) return completion(SIDE);
            turnCalled.countDown();
            await(release);
            return completion("Step two moves the data.");
        };
        // Both sinks reply in one assistant thread, which has one status line.
        var slack = new RecordingSlacker();
        Function<Long, ChannelStreamingSink> thread = _ -> new SlackStreamingSink("C0BTW", "1700000000.000100",
                "U0OWNER", slack, 0);
        var turnFailure = new AtomicReference<Throwable>();
        var turn = Thread.ofVirtual().start(() -> {
            try {
                asOperator(convo, () -> AgentRunner.processInboundForAgentStreaming(convo.agent, "slack", convo.peerId,
                        "What comes after step one?", thread));
            } catch (Throwable t) {
                turnFailure.set(t);
            }
        });
        assertTrue(turnCalled.await(30, TimeUnit.SECONDS), "the turn never called the model");

        List<String> besideTheTurn;
        try {
            onFreshThread(() -> asOperator(convo, () -> AgentRunner.processInboundForAgentStreaming(convo.agent, "slack",
                    convo.peerId, "/btw " + ASK, thread)));
            besideTheTurn = slack.calls();
        } finally {
            release.countDown();
        }
        turn.join(30_000);
        assertNull(turnFailure.get());

        assertEquals(List.of("status is typing...", "post " + Commands.SIDE_ANSWER_LABEL + SIDE), besideTheTurn);
        // The turn's reply streams after the side answer, on its own thread, and only the turn's end clears the status.
        AwaitFixture.await().untilAsserted(() -> assertEquals(List.of("status is typing...",
                "post " + Commands.SIDE_ANSWER_LABEL + SIDE, "start Step two moves the data.", "end stream", "status "),
                slack.calls()));
    }

    // --- helpers ---

    private Conversation seed(String channelType, String... rows) {
        return seedOn(model.provider, channelType, rows);
    }

    private Conversation seedOn(String provider, String channelType, String... rows) {
        return seedAgentOn(provider, HeldModel.MODEL, channelType, rows);
    }

    private Conversation seedAgentOn(String provider, String modelId, String channelType, String... rows) {
        var convo = Tx.run(() -> {
            var agent = AgentService.create("btw-agent-" + UUID.randomUUID().toString().substring(0, 8), provider,
                    modelId);
            agent.enabled = true;
            agent.save();
            var conversation = ConversationService.create(agent, channelType,
                    channelType + "-peer-" + UUID.randomUUID().toString().substring(0, 8));
            IntStream.range(0, rows.length).forEach(i -> {
                if (i % 2 == 0) ConversationService.appendUserMessage(conversation, rows[i]);
                else ConversationService.appendAssistantMessage(conversation, rows[i], null);
            });
            return conversation;
        });
        conversations.add(convo.id);
        return convo;
    }

    /** The agent of {@code convo}, saved and as the test holds it, falls back to {@code provider}/{@code modelId}. */
    private static void withFallback(Conversation convo, String provider, String modelId) {
        convo.agent.fallbackProvider = provider;
        convo.agent.fallbackModelId = modelId;
        Tx.run(() -> {
            Agent agent = Agent.findById(convo.agent.id);
            agent.fallbackProvider = provider;
            agent.fallbackModelId = modelId;
            agent.save();
        });
    }

    /** The agent's provider is not configured, and it falls back to {@code fallbackModelId} of {@link #model}. */
    private Conversation seedOnAMissingProvider(String channelType, String fallbackModelId) {
        var convo = seedAgentOn("no-such-provider-" + UUID.randomUUID().toString().substring(0, 8), "gone-model",
                channelType, "Plan the migration.", "Step one backs up the database.");
        withFallback(convo, model.provider, fallbackModelId);
        return convo;
    }

    /** The thinking mode of {@code convo}'s agent, saved and as the test holds it; null leaves thinking off. */
    private static void agentThinksAt(Conversation convo, @Nullable String level) {
        convo.agent.thinkingMode = level;
        Tx.run(() -> {
            Agent agent = Agent.findById(convo.agent.id);
            agent.thinkingMode = level;
            agent.save();
        });
    }

    /** The level {@code /think} chose in {@code convo}, saved and as the test holds it. */
    private static void conversationThinksAt(Conversation convo, String level) {
        convo.thinkingModeOverride = level;
        Tx.run(() -> {
            Conversation row = Conversation.findById(convo.id);
            row.thinkingModeOverride = level;
            row.save();
        });
    }

    /** The model {@code /model} chose in {@code convo}. */
    private static void switchedTo(Conversation convo, String provider, String modelId) {
        Tx.run(() -> {
            Conversation row = Conversation.findById(convo.id);
            row.modelProviderOverride = provider;
            row.modelIdOverride = modelId;
            row.save();
        });
    }

    /** An agent at {@code high} on {@link HeldModel#THINKING_MODEL}, the router's pick when {@code routed}, which refuses. */
    private Conversation seedThinkingOnAModelThatRefuses(boolean routed) {
        if (routed) routeChatTo(model.provider, HeldModel.THINKING_MODEL);
        var convo = seedAgentOn(routed ? ModelRouter.PROVIDER : model.provider,
                routed ? ModelRouter.MODEL_ID : HeldModel.THINKING_MODEL, "web", "Plan the migration.", "Done.");
        agentThinksAt(convo, "high");
        answer = _ -> null;
        return convo;
    }

    /** The reasoning effort of each call {@link #model} received. */
    private List<String> efforts() {
        return efforts(requests);
    }

    private static List<String> efforts(List<JsonObject> requests) {
        return requests.stream().map(r -> r.get("reasoning_effort").getAsString()).toList();
    }

    /** The router sends each chat-class call outside a turn to {@code modelId}; {@link #tearDown} drops the policy. */
    private static void routeChatTo(String provider, String modelId) {
        Tx.run(() -> ConfigService.set(RouterPolicy.modelsKey(TaskClass.CHAT),
                "[{\"provider\":\"%s\",\"model\":\"%s\"}]".formatted(provider, modelId)));
    }

    /** {@code body} with {@code captioner} the model that describes a picture with no caption stored. */
    private static <T> T captioningThrough(HeldModel captioner, Supplier<T> body) {
        var baseUrl = ConfigService.get("provider." + captioner.provider + ".baseUrl");
        return withSetting("caption.provider", "openrouter", () -> withSetting("provider.openrouter.baseUrl", baseUrl,
                () -> withSetting("provider.openrouter.apiKey", "sk-test", body)));
    }

    /** {@code body} with the setting {@code key} at {@code value}, put back as it was afterwards. */
    private static <T> T withSetting(String key, String value, Supplier<T> body) {
        var prior = ConfigService.get(key);
        Tx.run(() -> ConfigService.set(key, value));
        try {
            return body.get();
        } finally {
            Tx.run(() -> {
                if (prior == null) ConfigService.delete(key);
                else ConfigService.set(key, prior);
            });
        }
    }

    /** Ask {@link #ASK} into {@code asked}, running {@code meanwhile} while the model holds its answer. */
    private void whileTheSideCallIsHeld(Conversation convo, AtomicReference<Commands.Result> asked, Runnable meanwhile)
            throws InterruptedException {
        var called = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var before = answer;
        answer = request -> {
            called.countDown();
            await(release);
            return before.apply(request);
        };
        var failure = new AtomicReference<Throwable>();
        var asking = Thread.ofVirtual().start(() -> {
            try {
                asked.set(btw(convo, ASK));
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        try {
            assertTrue(called.await(30, TimeUnit.SECONDS), "the side question never called the model");
            meanwhile.run();
        } finally {
            release.countDown();
        }
        asking.join(30_000);
        answer = before;
        if (failure.get() != null) throw new AssertionError(failure.get());
        assertNotNull(asked.get(), "the side question never returned");
    }

    private static Commands.Result btw(Conversation convo, @Nullable String question) {
        return Commands.execute(Commands.Command.BTW, convo.agent, convo.channelType, convo.peerId, convo, question,
                true);
    }

    private static List<ChatMessage> nextTurnMessages(Conversation convo) {
        return CompactionGate.nextTurnRequest(convo.agent, convo.id).messages();
    }

    /** As a turn sends them on {@code modelId} of {@link #model}, a router's pick or the agent's fallback. */
    private List<ChatMessage> nextTurnMessages(Conversation convo, String modelId) {
        return FallbackTurn.callOn(convo, ProviderRegistry.get(model.provider), modelId, () -> nextTurnMessages(convo));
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

    private static String toolCall(String tool) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_1","type":"function","function":{"name":"%s","arguments":"{}"}}]},
                "finish_reason":"tool_calls"}],
                "usage":{"prompt_tokens":120,"completion_tokens":5,"total_tokens":125}}""".formatted(tool);
    }

    /** The turn's call to {@link #NOOP} as {@link #toolCall} answers it, saved and sent again. */
    private static final String NOOP_CALL = "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\""
            + NOOP + "\",\"arguments\":\"{}\"}}";
    private static final String SCHEMA_CALL = "{\"id\":\"call_7\",\"type\":\"function\",\"function\":{\"name\":"
            + "\"schema_read\",\"arguments\":\"{\\\"table\\\":\\\"orders\\\"}\"}}";

    /** As Anthropic's API answers, through OpenRouter too: a tool call or result in the history needs its tools. */
    private static boolean sendsToolBlocksWithoutTools(JsonObject request) {
        if (request.has("tools")) return false;
        for (var element : request.getAsJsonArray("messages")) {
            var message = element.getAsJsonObject();
            if ("tool".equals(message.get("role").getAsString())) return true;
            if (message.get("tool_calls") instanceof JsonArray calls && !calls.isEmpty()) return true;
        }
        return false;
    }

    /** As a provider answers a model with neither vision nor audio. */
    private static boolean sendsMedia(JsonObject request) {
        for (var element : request.getAsJsonArray("messages")) {
            if (!(element.getAsJsonObject().get("content") instanceof JsonArray parts)) continue;
            for (var part : parts) {
                var type = part.getAsJsonObject().get("type").getAsString();
                if (!"text".equals(type)) return true;
            }
        }
        return false;
    }

    /** Whether {@code request} carries a content part of {@code type}, such as {@code image_url}. */
    private static boolean carries(JsonObject request, String type) {
        for (var element : request.getAsJsonArray("messages")) {
            if (!(element.getAsJsonObject().get("content") instanceof JsonArray parts)) continue;
            for (var part : parts) {
                if (type.equals(part.getAsJsonObject().get("type").getAsString())) return true;
            }
        }
        return false;
    }

    /** The model each request named, in order. */
    private static List<String> models(List<JsonObject> requests) {
        return requests.stream().map(r -> r.get("model").getAsString()).toList();
    }

    /** A model on a provider of its own that answers {@link #FALLBACK_ANSWER}, adding each request to {@code requests}. */
    private static HeldModel recording(List<JsonObject> requests) throws IOException {
        return new HeldModel((_, exchange, request) -> {
            requests.add(request);
            LlmReplyFixture.send(exchange, completion(FALLBACK_ANSWER));
        });
    }

    /** The workspace paths of a captioned photo and a PDF. */
    private record PictureAndDocument(String picture, String document) {}

    /** An earlier exchange whose question carries a captioned photo and a PDF. */
    private static PictureAndDocument seedPictureAndDocument(Conversation convo) {
        return Tx.run(() -> {
            Conversation conversation = ConversationService.findById(convo.id);
            var message = ConversationService.appendUserMessage(conversation, CONTRACT_QUESTION);
            var picture = captioned(attach(message, MessageAttachment.KIND_IMAGE, "image/png", "photo.png", PHOTO));
            var pdf = attach(message, MessageAttachment.KIND_FILE, "application/pdf", "terms.pdf", PHOTO);
            ConversationService.appendAssistantMessage(conversation, "Noted.", null);
            return new PictureAndDocument(picture, AttachmentService.workspaceRelativePath(pdf));
        });
    }

    /** {@code convo}'s agent with {@code exec} its one tool that opens files, which a WhatsApp guest's turn never has. */
    private static void onlyExecOpensFiles(Conversation convo) {
        Tx.run(() -> {
            Agent agent = Agent.findById(convo.agent.id);
            for (var tool : MediaAccess.FILE_TOOLS) {
                var row = AgentToolConfig.findByAgentAndTool(agent, tool);
                if (row == null) {
                    row = new AgentToolConfig();
                    row.agent = agent;
                    row.toolName = tool;
                }
                row.enabled = ToolRegistry.EXEC_TOOL.equals(tool);
                row.save();
            }
        });
        ToolRegistry.invalidateDisabledToolsCache(convo.agent);
    }

    /** The text of the first user message {@code request} sent. */
    private static String firstUserText(JsonObject request) {
        for (var element : request.getAsJsonArray("messages")) {
            var message = element.getAsJsonObject();
            if (!"user".equals(message.get("role").getAsString())) continue;
            var content = message.get("content");
            if (content.isJsonPrimitive()) return content.getAsString();
            return content.getAsJsonArray().get(0).getAsJsonObject().get("text").getAsString();
        }
        throw new AssertionError("the request sent no user message: " + request);
    }

    /** Workspace paths of an upload's photo and voice note. */
    private record PictureAndNote(String picture, String note) {}

    /** An earlier exchange whose question carries a captioned photo and a transcribed voice note, as uploads leave them. */
    private static PictureAndNote seedPictureAndNote(Conversation convo) {
        return Tx.run(() -> {
            Conversation conversation = ConversationService.findById(convo.id);
            var message = ConversationService.appendUserMessage(conversation, PICTURE_AND_NOTE);
            var picture = captioned(attach(message, MessageAttachment.KIND_IMAGE, "image/png", "photo.png", PHOTO));
            var note = attach(message, MessageAttachment.KIND_AUDIO, "audio/mpeg", "note.mp3", NOTE);
            note.transcript = NOTE_TRANSCRIPT;
            note.save();
            ConversationService.appendAssistantMessage(conversation, "Noted.", null);
            return new PictureAndNote(picture, AttachmentService.workspaceRelativePath(note));
        });
    }

    /** An earlier exchange whose question carries a photo with {@code caption} saved; the photo's workspace path. */
    private static String seedPhoto(Conversation convo, String caption) {
        return Tx.run(() -> {
            Conversation conversation = ConversationService.findById(convo.id);
            var message = ConversationService.appendUserMessage(conversation, PHOTO_QUESTION);
            var photo = attach(message, MessageAttachment.KIND_IMAGE, "image/png", "photo.png", PHOTO);
            photo.caption = caption;
            photo.save();
            ConversationService.appendAssistantMessage(conversation, "Noted.", null);
            return AttachmentService.workspaceRelativePath(photo);
        });
    }

    /** An earlier exchange whose question carries a voice note Whisper found no words in; the note's workspace path. */
    private static String seedNote(Conversation convo) {
        return Tx.run(() -> {
            Conversation conversation = ConversationService.findById(convo.id);
            var message = ConversationService.appendUserMessage(conversation, NOTE_QUESTION);
            var note = attach(message, MessageAttachment.KIND_AUDIO, "audio/mpeg", "note.mp3", NOTE);
            ConversationService.appendAssistantMessage(conversation, "Noted.", null);
            return AttachmentService.workspaceRelativePath(note);
        });
    }

    /**
     * An earlier exchange whose question carries a clip with its stored summary, as a summarized upload leaves it; the
     * clip's workspace path.
     */
    private static String seedClip(Conversation convo) {
        return Tx.run(() -> {
            Conversation conversation = ConversationService.findById(convo.id);
            var message = ConversationService.appendUserMessage(conversation, CLIP_QUESTION);
            var clip = attach(message, MessageAttachment.KIND_VIDEO, "video/mp4", "clip.mp4", CLIP);
            clip.videoSummary = CLIP_SUMMARY;
            clip.save();
            ConversationService.appendAssistantMessage(conversation, "Noted.", null);
            return AttachmentService.workspaceRelativePath(clip);
        });
    }

    /** {@code image} with {@link #PHOTO_CAPTION} saved as its caption; its path in the workspace. */
    private static String captioned(MessageAttachment image) {
        image.caption = PHOTO_CAPTION;
        image.save();
        return AttachmentService.workspaceRelativePath(image);
    }

    /** {@code messages} after the system prompt, which is checked to be the one the conversation's next turn sends. */
    private static List<JsonObject> afterTheSystemPrompt(JsonArray messages, Conversation convo) {
        assertEquals(wire(nextTurnMessages(convo)).getFirst(), wire(messages).getFirst());
        return IntStream.range(1, messages.size()).mapToObj(i -> messages.get(i).getAsJsonObject()).toList();
    }

    /** A message as the provider puts one with text content on the wire. */
    private static JsonObject message(String role, String content) {
        var message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", content);
        return message;
    }

    /** A user message of one text part and these media parts, as the provider puts it on the wire. */
    private static JsonObject userParts(String text, JsonObject... media) {
        var parts = new JsonArray();
        var textPart = new JsonObject();
        textPart.addProperty("type", "text");
        textPart.addProperty("text", text);
        parts.add(textPart);
        for (var part : media) parts.add(part);
        var message = new JsonObject();
        message.addProperty("role", "user");
        message.add("content", parts);
        return message;
    }

    private static JsonObject imagePart(byte[] png) {
        return urlPart("image_url", "data:image/png;base64," + Base64.getEncoder().encodeToString(png));
    }

    private static JsonObject videoPart(byte[] mp4) {
        return urlPart("video_url", "data:video/mp4;base64," + Base64.getEncoder().encodeToString(mp4));
    }

    private static JsonObject urlPart(String type, String url) {
        var inner = new JsonObject();
        inner.addProperty("url", url);
        var part = new JsonObject();
        part.addProperty("type", type);
        part.add(type, inner);
        return part;
    }

    private static JsonObject audioPart(byte[] mp3) {
        var inner = new JsonObject();
        inner.addProperty("data", Base64.getEncoder().encodeToString(mp3));
        inner.addProperty("format", "mp3");
        var part = new JsonObject();
        part.addProperty("type", "input_audio");
        part.add("input_audio", inner);
        return part;
    }

    /** {@code upload}'s question as a model with neither vision nor audio is sent it: the transcript, then the caption. */
    private static JsonObject described(PictureAndNote upload) {
        return userParts(PICTURE_AND_NOTE + transcriptBlock(upload.note()) + captionBlock(upload.picture()));
    }

    private static String transcriptBlock(String note) {
        return "\n\n[Voice note transcription: " + NOTE_TRANSCRIPT + audioFileNote(note) + "]";
    }

    private static String audioFileNote(String note) {
        return " (the audio file \"note.mp3\" is in your workspace at \"" + note + "\" — manage it with the "
                + "documents/filesystem tools, or use diarize_audio to identify speakers or enroll this voice)";
    }

    private static String captionBlock(String picture) {
        return captionBlock(PHOTO_CAPTION, picture);
    }

    private static String captionBlock(String caption, String picture) {
        return "\n\n[Image description: " + caption + " (auto-generated — you cannot read the image contents "
                + "directly, so treat this description as your own observation of the image and answer from it; do not "
                + "tell the user you cannot see images. The file is in your workspace at \"" + picture + "\", which you "
                + "can move/copy/send with the documents or filesystem tools)]";
    }

    /** What follows a question's text for each picture a model with vision is sent. */
    private static String imageNote(String picture) {
        return "\n[The image above is in your workspace at \"" + picture + "\" — use that path with the printer, "
                + "documents or filesystem tools]";
    }

    /** What follows a question's text for each voice note a model with audio is sent. */
    private static String audioNote(String note) {
        return "\n[The audio above is in your workspace at \"" + note + "\" — use that path with the documents, "
                + "filesystem or diarize_audio tools]";
    }

    /** What follows a question's text for each clip, whatever form a model is sent it in. */
    private static String videoNote(String clip) {
        return "\n[The video sent here is in your workspace at \"" + clip + "\" — use that path with the documents or "
                + "filesystem tools]";
    }

    private static int tokens(ChatMessage message) {
        return TokenUsageEstimator.estimateMessage(HeldModel.MODEL, message).tokens();
    }

    private static MessageAttachment attach(Message message, String kind, String mimeType, String filename,
                                            byte[] bytes) {
        var agentName = message.conversation.agent.name;
        var uuid = UUID.randomUUID().toString();
        var relPath = "attachments/" + message.conversation.id + "/" + uuid
                + filename.substring(filename.lastIndexOf('.'));
        try {
            var file = AgentService.acquireWorkspacePath(agentName, relPath);
            Files.createDirectories(file.getParent());
            Files.write(file, bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        var attachment = new MessageAttachment();
        attachment.message = message;
        attachment.uuid = uuid;
        attachment.originalFilename = filename;
        attachment.storagePath = agentName + "/" + relPath;
        attachment.mimeType = mimeType;
        attachment.sizeBytes = (long) bytes.length;
        attachment.kind = kind;
        attachment.save();
        return attachment;
    }

    private static ToolRegistry.Tool noop(String name) {
        return new ToolRegistry.Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "Does nothing, for the test."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                return NOOP_RESULT;
            }
        };
    }

    private static String withoutTheMinute(String clock) {
        return clock.replaceFirst("- Now: [^\n]*\n", "");
    }

    /** One message on the conversation's Telegram chat, as its owner sends it, to the end of its reply. */
    private static void onTelegram(Conversation convo, String text) throws InterruptedException {
        var sink = new ChannelTurnStopTest.RecordingSink();
        onFreshThread(() -> asOperator(convo, () -> AgentRunner.processInboundForAgentStreaming(convo.agent, "telegram",
                convo.peerId, text, _ -> sink)));
        sink.awaitEnd();
        AwaitFixture.awaitIdle(convo.id);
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

    /** Each {@code conversation.btw} event published for {@code conversationId} while {@code body} runs. */
    private static List<Object> heardFor(Long conversationId, Runnable body) {
        var heard = new CopyOnWriteArrayList<Object>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_BTW.equals(type) && conversationId.equals(data.get("conversationId"))) {
                heard.add(data.get("conversationId"));
            }
        });
        try {
            body.run();
        } finally {
            unsubscribe.run();
        }
        return List.copyOf(heard);
    }

    /** {@code body} as the owner's own message in {@code convo}'s chat runs. */
    private static void asOperator(Conversation convo, Runnable body) {
        DangerousActionGate.withOwnerInitiated(true, convo.channelType, convo.peerId, () -> {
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

    /** A channel's sink that records the typing cue too, which {@link ChannelTurnStopTest.RecordingSink} leaves out. */
    private static final class CueRecordingSink implements ChannelStreamingSink {
        private final List<String> events = new CopyOnWriteArrayList<>();

        List<String> events() {
            return List.copyOf(events);
        }

        @Override public void startTypingHeartbeat() {
            events.add("typing");
        }

        @Override public void update(String token) {
            events.add("update " + token);
        }

        @Override public void seal(String fullText) {
            events.add("seal " + fullText);
        }

        @Override public void errorFallback(Exception e) {
            events.add("error " + e.getMessage());
        }

        @Override public void cancel() {
            events.add("cancel");
        }

        @Override public boolean stop(@Nullable String notice) {
            events.add("stop " + notice);
            return notice != null;
        }
    }

    /** Slack, as {@link SlackStreamingSink} reaches it: each call that shows something in the thread, in order. */
    private static final class RecordingSlacker implements SlackStreamingSink.Slacker {
        private final List<String> calls = new CopyOnWriteArrayList<>();

        List<String> calls() {
            return List.copyOf(calls);
        }

        @Override public String startStream(String channelId, @Nullable String threadTs,
                                            @Nullable String recipientUserId, String initialMarkdown) {
            calls.add("start " + initialMarkdown);
            return "1700000000.000200";
        }

        @Override public @Nullable String appendStream(String channelId, String ts, String markdownDelta) {
            calls.add("append " + markdownDelta);
            return null;
        }

        @Override public boolean stopStream(String channelId, String ts) {
            calls.add("end stream");
            return true;
        }

        @Override public void setStatus(String channelId, @Nullable String threadTs, String status) {
            calls.add("status " + status);
        }

        @Override public boolean postFallback(String channelId, String text, @Nullable String threadTs) {
            calls.add("post " + text);
            return true;
        }

        @Override public String postMessage(String channelId, String text, @Nullable String threadTs) {
            calls.add("draft " + text);
            return "1700000000.000300";
        }

        @Override public boolean editMessage(String channelId, String ts, String text) {
            calls.add("edit " + text);
            return true;
        }

        @Override public boolean deleteMessage(String channelId, String ts) {
            calls.add("delete " + ts);
            return true;
        }

        @Override public boolean uploadFile(String peerId, @Nullable String threadTs, File file, String displayName,
                                            @Nullable String caption) {
            calls.add("upload " + displayName);
            return true;
        }
    }
}
