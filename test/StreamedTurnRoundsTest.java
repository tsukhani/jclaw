import agents.AgentRunner;
import agents.RunCancelledException;
import agents.ToolContext;
import agents.ToolRegistry;
import agents.TurnOutcome;
import agents.TurnOwnership;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmProvider;
import llm.LlmResilience;
import llm.ProviderRegistry;
import llm.routing.ModelRouter;
import llm.routing.RouterPolicy;
import llm.routing.SubscriptionUsage;
import llm.routing.TaskClass;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.SubagentRegistry;
import services.Tx;
import services.transcription.PendingTranscripts;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * JF-698: a streamed turn keeps the sync loop's per-round rules. A call the provider refuses for its image or audio
 * format is sent again once per turn, with captions or transcripts, in whichever round the refusal comes; and each
 * round begins at the subagent checkpoint, which ends a killed run's turn there and sends the run's heartbeat.
 */
class StreamedTurnRoundsTest extends UnitTest {

    private static final String MODEL = "rounds-model";
    private static final String FALLBACK_MODEL = "rounds-fallback";
    private static final String HOOK_TOOL = "jf698_hook";
    private static final String ASK = "Look again, then answer.";
    private static final String PICTURE_QUESTION = "What is in this picture?";
    private static final String CAPTION = "A red bicycle leaning on a brick wall";
    private static final String TRANSCRIPT = "Meet me at the harbor at noon.";
    private static final String IMAGE_REFUSAL = "Invalid image: the image could not be decoded";
    private static final String AUDIO_REFUSAL = "invalid audio format, only mp3/flac/m4a/wav/ogg are supported";
    private static final String MEDIA_MODEL_CAPS = ",\"supportsVision\":true,\"supportsAudio\":true";
    /** What stands in for the seeded question's document on a turn offered no tool that opens files. */
    private static final String CANNOT_OPEN_DOCUMENT = "\n[Attached file: media.pdf — you have no tool that can open"
            + " files, so you cannot read it; tell the sender you cannot open files rather than asking for it again]";

    private interface Responder {
        void respond(HttpExchange exchange) throws Exception;
    }

    private final List<Responder> script = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> providers = new CopyOnWriteArrayList<>();
    private final List<Long> conversations = new CopyOnWriteArrayList<>();
    private volatile Runnable toolHook = () -> { };
    /** What ended the stub's Whisper job early; its server thread cannot fail the test itself. */
    private final AtomicReference<RuntimeException> whisperFailure = new AtomicReference<>();
    private HttpServer llmServer;
    private ExecutorService serverThreads;
    private String provider;
    private String fallbackProvider;

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.publishForTest(List.of(hookTool()));
        provider = "jf698-" + UUID.randomUUID().toString().substring(0, 8);
        fallbackProvider = provider + "-fb";
        llmServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverThreads = Executors.newCachedThreadPool();
        llmServer.setExecutor(serverThreads);
        llmServer.createContext("/chat/completions", exchange -> {
            try {
                var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int call;
                synchronized (bodies) {
                    call = bodies.size();
                    bodies.add(body);
                }
                script.get(Math.min(call, script.size() - 1)).respond(exchange);
            } catch (Exception _) {
                exchange.close();
            }
        });
        llmServer.start();
        register(provider, MODEL, MEDIA_MODEL_CAPS);
        register(fallbackProvider, FALLBACK_MODEL, "");
    }

    @AfterEach
    void tearDown() {
        try {
            if (llmServer != null) llmServer.stop(0);
            if (serverThreads != null) serverThreads.shutdownNow();
            for (var name : providers) {
                for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                    ConfigService.delete("provider." + name + suffix);
                }
                CircuitBreakers.remove(LlmResilience.breakerName(name));
                SubscriptionUsage.clearForTest(name);
            }
            for (var c : TaskClass.values()) ConfigService.delete(RouterPolicy.modelsKey(c));
            ProviderRegistry.refresh();
            conversations.forEach(ConversationQueue::forgetForTest);
        } finally {
            ToolRegistryFixture.release();
        }
    }

    // --- a refused media format, in any round ---

    @Test
    void anImageRefusedInALaterRoundIsResentOnceWithItsCaptionAndTheTurnGoesOn() {
        script.addAll(List.of(json(toolCall()), status(400, IMAGE_REFUSAL), json(reply("A red bicycle."))));
        var convo = seedConversation(provider);
        var picture = seedPicture(convo);

        var events = new ArrayList<EventLogger.Captured>();
        var outcome = captured(events, () -> runOnCallerThread(convo, true));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "A red bicycle.", false, List.of(), null,
                false), outcome);
        assertEquals(3, bodies.size());
        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.get(0)));
        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.get(1)), "round 2 first sent the image");
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(2)), "the resend carries no image");
        assertEquals(PICTURE_QUESTION + captionBlock(picture), mediaText(bodies.get(2)));
        assertEquals(List.of("Provider %s rejected the image format; retrying with captions".formatted(provider)),
                messagesStartingWith(events, "Provider "));
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: A red bicycle."),
                rowsAfterTheSeededExchange(convo.id));
        assertEquals(List.of("provider=%s model=%s outcome=accepted sent_as=pixels".formatted(provider, MODEL),
                        "provider=%s model=%s outcome=downgraded sent_as=caption".formatted(provider, MODEL)),
                imagePassthroughLines(events), "round 1 logs the pixels it sent; round 2 the caption it resent");
    }

    @Test
    void anImageRefusedInTheFirstRoundIsResentWithItsCaption() {
        script.addAll(List.of(status(400, IMAGE_REFUSAL), json(reply("A red bicycle."))));
        var convo = seedConversation(provider);
        var picture = seedPicture(convo);

        var events = new ArrayList<EventLogger.Captured>();
        var outcome = captured(events, () -> runOnCallerThread(convo, true));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "A red bicycle.", false, List.of(), null,
                false), outcome);
        assertEquals(2, bodies.size());
        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.get(0)));
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(1)));
        assertEquals(PICTURE_QUESTION + captionBlock(picture), mediaText(bodies.get(1)));
        assertEquals(List.of("user: " + ASK, "assistant: A red bicycle."), rowsAfterTheSeededExchange(convo.id));
        assertEquals(List.of("provider=%s model=%s outcome=downgraded sent_as=caption".formatted(provider, MODEL)),
                imagePassthroughLines(events));
    }

    // --- JF-1174: the image passthrough line says whether the model was sent the picture or its caption ---

    @Test
    void aPictureForAnAgentWithVisionOffGoesToItsModelWithVisionAsItsCaptionAndIsLoggedSo() {
        script.add(json(reply("A red bicycle.")));
        var convo = visionOff(seedConversation(provider));
        var picture = seedPicture(convo);

        var events = new ArrayList<EventLogger.Captured>();
        var outcome = captured(events, () -> runOnCallerThread(convo, true));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "A red bicycle.", false, List.of(), null,
                false), outcome);
        assertEquals(1, bodies.size());
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(0)), "no image_url is sent");
        assertEquals(PICTURE_QUESTION + captionBlock(picture), mediaText(bodies.get(0)));
        assertEquals(List.of("provider=%s model=%s outcome=not_attempted sent_as=caption".formatted(provider, MODEL)),
                imagePassthroughLines(events));
    }

    @Test
    void aPictureTheModelTakesIsLoggedAsAcceptedPixels() {
        script.add(json(reply("A red bicycle.")));
        var convo = seedConversation(provider);
        seedPicture(convo);

        var events = new ArrayList<EventLogger.Captured>();
        captured(events, () -> runOnCallerThread(convo, true));

        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.get(0)));
        assertEquals(List.of("provider=%s model=%s outcome=accepted sent_as=pixels".formatted(provider, MODEL)),
                imagePassthroughLines(events));
    }

    /** JF-1167: only the hook tool is published, so the turn opens no file, though its agent's settings would. */
    @Test
    void aDocumentBesideAnImageRefusedOnATurnWithNoToolThatOpensFilesIsResentWithTheCannotOpenNote() {
        script.addAll(List.of(status(400, IMAGE_REFUSAL), json(reply("A red bicycle."))));
        var convo = seedConversation(provider);
        var both = seedMediaExchange(convo, List.of(new Media(MessageAttachment.KIND_IMAGE, "image/png", "png", CAPTION),
                new Media(MessageAttachment.KIND_FILE, "application/pdf", "pdf", null)));

        var outcome = runOnCallerThread(convo, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "A red bicycle.", false, List.of(), null,
                false), outcome);
        assertEquals(2, bodies.size());
        assertEquals(PICTURE_QUESTION + CANNOT_OPEN_DOCUMENT + captionBlock(both), mediaText(bodies.get(1)));
    }

    @Test
    void aDocumentBesideAPictureSentAsItsCaptionCarriesTheCannotOpenNoteOfATurnWithNoToolThatOpensFiles() {
        script.add(json(reply("A red bicycle.")));
        var convo = seedConversation(fallbackProvider, FALLBACK_MODEL);
        var both = seedMediaExchange(convo, List.of(new Media(MessageAttachment.KIND_IMAGE, "image/png", "png", CAPTION),
                new Media(MessageAttachment.KIND_FILE, "application/pdf", "pdf", null)));

        var outcome = runOnCallerThread(convo, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "A red bicycle.", false, List.of(), null,
                false), outcome);
        assertEquals(PICTURE_QUESTION + CANNOT_OPEN_DOCUMENT + captionBlock(both), mediaText(bodies.get(0)));
    }

    @Test
    void aTurnResendsItsImagesAsCaptionsOnlyOnce() {
        script.addAll(List.of(status(400, IMAGE_REFUSAL), json(toolCall()), status(400, IMAGE_REFUSAL),
                json(reply("Never sent."))));
        var convo = seedConversation(provider);
        var picture = seedPicture(convo);

        var outcome = runOnCallerThread(convo, true);

        assertFailed(outcome, convo.id, IMAGE_REFUSAL);
        assertEquals(3, bodies.size(), "the second refusal is not sent again");
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(2)), "a later round keeps the captions");
        assertEquals(PICTURE_QUESTION + captionBlock(picture), mediaText(bodies.get(2)));
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok"), rowsAfterTheSeededExchange(convo.id));
    }

    @Test
    void anImageRefusedAgainWhenResentInTheSameRoundEndsTheTurnWithTheRefusal() {
        script.addAll(List.of(json(toolCall()), status(400, IMAGE_REFUSAL), status(400, IMAGE_REFUSAL),
                json(reply("Never sent."))));
        var convo = seedConversation(provider);
        seedPicture(convo);

        var outcome = runOnCallerThread(convo, true);

        assertFailed(outcome, convo.id, IMAGE_REFUSAL);
        assertEquals(3, bodies.size());
    }

    @Test
    void anImageRefusalOnAModelWithoutVisionIsNotResent() {
        var blind = provider + "-blind";
        register(blind, MODEL, "");
        script.addAll(List.of(status(400, IMAGE_REFUSAL), json(reply("Never sent."))));
        var convo = seedConversation(blind);
        seedPicture(convo);

        var events = new ArrayList<EventLogger.Captured>();
        var outcome = captured(events, () -> runOnCallerThread(convo, true));

        assertFailed(outcome, convo.id, IMAGE_REFUSAL);
        assertEquals(1, bodies.size(), "the model was sent the caption already");
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(0)));
        assertEquals(List.of("provider=%s model=%s outcome=error sent_as=caption error_tag=ClientError:4xx"
                .formatted(blind, MODEL)), imagePassthroughLines(events));
    }

    @Test
    void aPictureCallRefusedForAnotherReasonIsLoggedAsAnErrorWithThePixelsItSent() {
        var refusal = "The request was malformed";
        script.add(status(400, refusal));
        var convo = seedConversation(provider);
        seedPicture(convo);

        var events = new ArrayList<EventLogger.Captured>();
        var outcome = captured(events, () -> runOnCallerThread(convo, true));

        assertFailed(outcome, convo.id, refusal);
        assertEquals(1, bodies.size(), "a refusal that names no image is not resent");
        assertEquals(List.of("provider=%s model=%s outcome=error sent_as=pixels error_tag=ClientError:4xx"
                .formatted(provider, MODEL)), imagePassthroughLines(events));
    }

    // --- JF-1196: the audio passthrough line says whether the model was sent the voice note or its transcript ---

    @Test
    void aVoiceNoteForAnAgentWithAudioOffGoesToItsModelWithAudioAsItsTranscriptAndIsLoggedSo() {
        script.add(json(reply("At noon.")));
        var convo = audioOff(seedConversation(provider));
        var voiceNote = seedVoiceNote(convo, TRANSCRIPT);

        var events = new ArrayList<EventLogger.Captured>();
        var outcome = captured(events, () -> runOnCallerThread(convo, true));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "At noon.", false, List.of(), null, false),
                outcome);
        assertEquals(1, bodies.size());
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(0)), "no input_audio is sent");
        assertEquals(PICTURE_QUESTION + transcriptBlock(voiceNote), mediaText(bodies.get(0)));
        assertEquals(List.of("provider=%s model=%s outcome=not_attempted sent_as=transcript transcript_awaited=true"
                .formatted(provider, MODEL)), audioPassthroughLines(events));
    }

    @Test
    void aVoiceNoteTheModelTakesIsLoggedAsAcceptedAudio() {
        script.add(json(reply("At noon.")));
        var convo = seedConversation(provider);
        seedVoiceNote(convo, TRANSCRIPT);

        var events = new ArrayList<EventLogger.Captured>();
        captured(events, () -> runOnCallerThread(convo, true));

        assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.get(0)));
        assertEquals(List.of("provider=%s model=%s outcome=accepted sent_as=audio transcript_awaited=false"
                .formatted(provider, MODEL)), audioPassthroughLines(events));
    }

    @Test
    void aVoiceNoteTheModelRefusesIsResentAsItsTranscriptAndLoggedAsDowngraded() {
        script.addAll(List.of(status(400, AUDIO_REFUSAL), json(reply("At noon."))));
        var convo = seedConversation(provider);
        var voiceNote = seedVoiceNote(convo, TRANSCRIPT);

        var events = new ArrayList<EventLogger.Captured>();
        var outcome = captured(events, () -> runOnCallerThread(convo, true));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "At noon.", false, List.of(), null, false),
                outcome);
        assertEquals(2, bodies.size());
        assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.get(0)));
        assertEquals(PICTURE_QUESTION + transcriptBlock(voiceNote), mediaText(bodies.get(1)));
        assertEquals(List.of("provider=%s model=%s outcome=downgraded sent_as=transcript transcript_awaited=true"
                .formatted(provider, MODEL)), audioPassthroughLines(events));
    }

    @Test
    void aVoiceNoteCallRefusedForAnotherReasonIsLoggedAsAnErrorWithTheAudioItSent() {
        var refusal = "The request was malformed";
        script.add(status(400, refusal));
        var convo = seedConversation(provider);
        seedVoiceNote(convo, TRANSCRIPT);

        var events = new ArrayList<EventLogger.Captured>();
        var outcome = captured(events, () -> runOnCallerThread(convo, true));

        assertFailed(outcome, convo.id, refusal);
        assertEquals(1, bodies.size(), "a refusal that names no audio format is not resent");
        assertEquals(List.of(("provider=%s model=%s outcome=error sent_as=audio transcript_awaited=false"
                + " error_tag=ClientError:4xx").formatted(provider, MODEL)), audioPassthroughLines(events));
    }

    @Test
    void aRefusalThatNamesNoMediaFormatIsNotResent() {
        script.addAll(List.of(json(toolCall()), status(400, "bad request from the stub"), json(reply("Never sent."))));
        var convo = seedConversation(provider);
        seedPicture(convo);

        var outcome = runOnCallerThread(convo, true);

        assertFailed(outcome, convo.id, "bad request from the stub");
        assertEquals(2, bodies.size());
        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.get(1)));
    }

    @Test
    void anAudioFormatRefusedInALaterRoundIsResentOnceWithItsTranscriptAndTheTurnGoesOn() {
        script.addAll(List.of(json(toolCall()), status(400, AUDIO_REFUSAL), json(reply("At noon."))));
        var convo = seedConversation(provider);
        var voiceNote = seedVoiceNote(convo, TRANSCRIPT);

        var events = new ArrayList<EventLogger.Captured>();
        var outcome = captured(events, () -> runOnCallerThread(convo, true));

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "At noon.", false, List.of(), null, false),
                outcome);
        assertEquals(3, bodies.size());
        assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.get(1)), "round 2 first sent the audio");
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(2)), "the resend carries no audio");
        assertEquals(PICTURE_QUESTION + transcriptBlock(voiceNote), mediaText(bodies.get(2)));
        assertEquals(List.of("Provider %s rejected the audio format; retrying with a Whisper transcript"
                .formatted(provider)), messagesStartingWith(events, "Provider "));
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok", "assistant: At noon."),
                rowsAfterTheSeededExchange(convo.id));
    }

    @Test
    void anAudioFormatRefusedForAnAgentWithTranscriptionOffIsResentWithANoteAndTheTurnGoesOn() {
        script.addAll(List.of(json(toolCall()), status(400, AUDIO_REFUSAL), json(reply("Understood."))));
        var convo = transcriptionOff(seedConversation(provider));
        var voiceNote = seedVoiceNote(convo, TRANSCRIPT);

        var outcome = runOnCallerThread(convo, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Understood.", false, List.of(), null, false),
                outcome);
        assertEquals(3, bodies.size());
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(2)), "the resend carries no audio");
        assertEquals(PICTURE_QUESTION + unavailableBlock(voiceNote), mediaText(bodies.get(2)),
                "the transcript stored on the voice note is not this agent's");
    }

    @Test
    void anAudioFormatRefusedInALaterRoundWithNoTranscriptEndsTheTurnWithTheRefusal() {
        script.addAll(List.of(json(toolCall()), status(400, AUDIO_REFUSAL), json(reply("Never sent."))));
        var convo = seedConversation(provider);
        seedVoiceNote(convo, null);

        var events = new ArrayList<EventLogger.Captured>();
        var outcome = captured(events, () -> runOnCallerThread(convo, true));

        assertFailed(outcome, convo.id, AUDIO_REFUSAL);
        assertEquals(2, bodies.size(), "with nothing to send in its place, the audio is not sent again");
        assertEquals(List.of(
                        "provider=%s model=%s outcome=accepted sent_as=audio transcript_awaited=false"
                                .formatted(provider, MODEL),
                        ("provider=%s model=%s outcome=error sent_as=audio transcript_awaited=true"
                                + " error_tag=no_transcript_after_rejection").formatted(provider, MODEL)),
                audioPassthroughLines(events),
                "round 1 logs the audio it sent; round 2 logs why it did not send it again");
    }

    @Test
    void anImageThenAVoiceNoteRefusedOnOneMessageAreEachResentOnceAndTheCaptionStays() {
        script.addAll(List.of(json(toolCall()), status(400, IMAGE_REFUSAL), status(400, AUDIO_REFUSAL),
                json(reply("Both understood."))));
        var convo = seedConversation(provider);
        var both = seedPictureAndVoiceNote(convo);

        var outcome = runOnCallerThread(convo, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Both understood.", false, List.of(), null,
                false), outcome);
        assertEquals(4, bodies.size());
        assertEquals(List.of("text", "image_url", "input_audio"), mediaPartTypes(bodies.get(1)));
        assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.get(2)), "the image went first");
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(3)), "the transcript did not bring the image back");
        assertEquals(PICTURE_QUESTION + transcriptBlock(both) + captionBlock(both), mediaText(bodies.get(3)));
    }

    @Test
    void aVoiceNoteRefusedBeforeItsTranscriptIsReadyIsResentWithItOnceWhisperFinishes() {
        var convo = seedConversation(provider);
        var voiceNote = seedVoiceNote(convo, null);
        var whisper = pendingTranscript(voiceNote);
        try {
            script.addAll(List.of(refusedWhileWhisperRuns(voiceNote, whisper, () -> { }), json(reply("At noon."))));

            var outcome = runOnCallerThread(convo, true);

            assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "At noon.", false, List.of(), null,
                    false), outcome);
            assertEquals(2, bodies.size());
            assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.get(0)));
            assertEquals(List.of("text"), mediaPartTypes(bodies.get(1)));
            assertEquals(PICTURE_QUESTION + transcriptBlock(voiceNote), mediaText(bodies.get(1)));
            assertNull(whisperFailure.get());
        } finally {
            PendingTranscripts.consume(audioAttachmentOf(voiceNote));
        }
    }

    @Test
    void anAudioFormatRefusedAgainWhenResentWithItsTranscriptEndsTheTurnWithTheRefusal() {
        script.addAll(List.of(json(toolCall()), status(400, AUDIO_REFUSAL), status(400, AUDIO_REFUSAL),
                json(reply("Never sent."))));
        var convo = seedConversation(provider);
        var voiceNote = seedVoiceNote(convo, TRANSCRIPT);

        var outcome = runOnCallerThread(convo, true);

        assertFailed(outcome, convo.id, AUDIO_REFUSAL);
        assertEquals(3, bodies.size(), "the second refusal is not sent again");
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(2)));
        assertEquals(PICTURE_QUESTION + transcriptBlock(voiceNote), mediaText(bodies.get(2)));
        assertEquals(List.of("user: " + ASK, "assistant: ", "tool: ok"), rowsAfterTheSeededExchange(convo.id));
    }

    @Test
    void aTurnResendsItsVoiceNotesAsTranscriptsOnlyOnce() {
        script.addAll(List.of(status(400, AUDIO_REFUSAL), json(toolCall()), status(400, AUDIO_REFUSAL),
                json(reply("Never sent."))));
        var convo = seedConversation(provider);
        var voiceNote = seedVoiceNote(convo, TRANSCRIPT);

        var outcome = runOnCallerThread(convo, true);

        assertFailed(outcome, convo.id, AUDIO_REFUSAL);
        assertEquals(3, bodies.size(), "the second refusal is not sent again");
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(2)), "a later round keeps the transcript");
        assertEquals(PICTURE_QUESTION + transcriptBlock(voiceNote), mediaText(bodies.get(2)));
    }

    @Test
    void aVoiceNoteResentToAModelWithoutVisionKeepsItsPictureACaption() {
        var noVision = provider + "-novision";
        register(noVision, MODEL, ",\"supportsAudio\":true");
        script.addAll(List.of(status(400, AUDIO_REFUSAL), json(reply("Both understood."))));
        var convo = seedConversation(noVision);
        var both = seedPictureAndVoiceNote(convo);

        var outcome = runOnCallerThread(convo, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Both understood.", false, List.of(), null,
                false), outcome);
        assertEquals(2, bodies.size());
        assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.get(0)), "the picture went as its caption");
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(1)), "the transcript did not bring the image back");
        assertEquals(PICTURE_QUESTION + transcriptBlock(both) + captionBlock(both), mediaText(bodies.get(1)));
    }

    // --- the checkpoint at the top of each round ---

    @Test
    void aChildRunKilledBeforeItsFirstRoundEndsItsTurnWithoutCallingTheModel() {
        script.add(json(reply("Never sent.")));
        var convo = seedConversation(provider);
        var runId = seedRunningRunIn(convo);
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        try {
            SubagentRegistry.requestStop(runId);

            var outcome = SubagentRegistry.callAsRun(runId, () -> runOnCallerThread(convo, false));

            assertKilled(outcome, convo.id, runId);
            assertEquals(0, bodies.size());
            assertEquals(List.of("user: " + ASK), rows(convo.id));
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void aChildRunKilledDuringAToolRoundEndsItsTurnWhenTheNextRoundBegins() {
        script.addAll(List.of(json(toolCall()), json(reply("Never sent."))));
        var convo = seedConversation(provider);
        var runId = seedRunningRunIn(convo);
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        try {
            toolHook = () -> SubagentRegistry.requestStop(runId);

            var outcome = SubagentRegistry.callAsRun(runId, () -> runOnCallerThread(convo, false));

            assertKilled(outcome, convo.id, runId);
            assertEquals(1, bodies.size(), "no model call follows the killed round");
            assertEquals(List.of("user: " + ASK), rows(convo.id),
                    "a kill during the tools stops the turn's writes too, and leaves no stop marker");
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    /** The sync engine's rule the streamed turn keeps, for a session child, whose native turn runs on that engine. */
    @Test
    void aChildRunsSyncTurnKilledDuringAToolRoundLeavesNoStopMarker() {
        script.addAll(List.of(json(toolCall()), json(reply("Never sent."))));
        var convo = seedConversation(provider);
        var runId = seedRunningRunIn(convo);
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        try {
            // The kill reaches the turn's own flag off this thread; waiting for it here means the call's end finds it set.
            toolHook = () -> {
                var turnFlag = Objects.requireNonNull(ToolContext.turnCancel(), "test precondition: the turn's flag");
                SubagentRegistry.requestStop(runId);
                AwaitFixture.await().untilTrue(turnFlag);
            };

            var kill = assertThrows(RunCancelledException.class,
                    () -> SubagentRegistry.callAsRun(runId, () -> AgentRunner.run(convo.agent, convo, ASK)));

            assertEquals("Subagent run " + runId + " canceled by operator", kill.getMessage());
            assertEquals(1, bodies.size(), "no model call follows the killed round");
            assertEquals(List.of("user: " + ASK), rows(convo.id),
                    "a kill during the tools stops the turn's writes too, and leaves no stop marker");
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void eachRoundOfAChildTurnSendsTheRunsHeartbeatAsItBegins() {
        var convo = seedConversation(provider);
        var runId = seedRunningRunIn(convo);
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        try {
            var turnStart = new AtomicLong();
            var toolStart = new AtomicLong();
            var round1 = new AtomicReference<long[]>();
            var round2 = new AtomicReference<long[]>();
            toolHook = () -> toolStart.set(System.nanoTime());
            // Elapsed time first, idle time second: a heartbeat since the mark is then the only way idle reads less.
            script.add(exchange -> {
                round1.set(new long[] {System.nanoTime() - turnStart.get(), SubagentRegistry.nanosSinceActivity(runId)});
                LlmReplyFixture.send(exchange, toolCall());
            });
            script.add(exchange -> {
                round2.set(new long[] {System.nanoTime() - toolStart.get(), SubagentRegistry.nanosSinceActivity(runId)});
                LlmReplyFixture.send(exchange, reply("Done."));
            });
            turnStart.set(System.nanoTime());

            var outcome = SubagentRegistry.callAsRun(runId, () -> runOnCallerThread(convo, false));

            assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Done.", false, List.of(), null,
                    false), outcome);
            assertHeartbeatSince(round1.get(), "the turn began");
            assertHeartbeatSince(round2.get(), "the tool round began");
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void aChildRunKilledDuringACallCutOffAtTheOutputLimitIsNotSentAgain() {
        var convo = seedConversation(provider);
        var runId = seedRunningRunIn(convo);
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        try {
            script.add(exchange -> {
                SubagentRegistry.requestStop(runId);
                LlmReplyFixture.send(exchange, cutOffToolCall());
            });
            script.add(json(reply("Never sent.")));

            var outcome = SubagentRegistry.callAsRun(runId, () -> runOnCallerThread(convo, false));

            assertKilled(outcome, convo.id, runId);
            assertEquals(1, bodies.size());
            assertEquals(List.of("user: " + ASK), rows(convo.id));
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void aChildRunKilledDuringACallRefusedForItsImageIsNotSentAgain() {
        var convo = seedConversation(provider);
        seedPicture(convo);
        var runId = seedRunningRunIn(convo);
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        try {
            script.add(exchange -> {
                SubagentRegistry.requestStop(runId);
                status(400, IMAGE_REFUSAL).respond(exchange);
            });
            script.add(json(reply("Never sent.")));

            var outcome = SubagentRegistry.callAsRun(runId, () -> runOnCallerThread(convo, false));

            assertKilled(outcome, convo.id, runId);
            assertEquals(1, bodies.size());
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    @Test
    void aChildRunKilledWhileItsRefusedVoiceNoteWaitsForItsTranscriptIsNotSentAgain() {
        var convo = seedConversation(provider);
        var voiceNote = seedVoiceNote(convo, null);
        var whisper = pendingTranscript(voiceNote);
        var runId = seedRunningRunIn(convo);
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        try {
            Runnable kill = () -> SubagentRegistry.requestStop(runId);
            script.addAll(List.of(refusedWhileWhisperRuns(voiceNote, whisper, kill), json(reply("Never sent."))));

            var outcome = SubagentRegistry.callAsRun(runId, () -> runOnCallerThread(convo, false));

            assertKilled(outcome, convo.id, runId);
            assertEquals(1, bodies.size());
            assertNull(whisperFailure.get());
        } finally {
            SubagentRegistry.unregister(runId);
            PendingTranscripts.consume(audioAttachmentOf(voiceNote));
        }
    }

    @Test
    void anImageTheRoutersFirstModelRefusesIsResentToItWithItsCaptionBeforeTheRouterMovesOn() {
        routeEveryTaskClassToTheModelThenTheFallback();
        script.addAll(List.of(status(400, IMAGE_REFUSAL), status(400, "refused"), json(reply("A red bicycle."))));
        var convo = seedConversation(ModelRouter.PROVIDER, ModelRouter.MODEL_ID);
        var picture = seedPicture(convo);

        var outcome = runOnCallerThread(convo, false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "A red bicycle.", false, List.of(), null,
                false), outcome);
        assertEquals(List.of(MODEL, MODEL, FALLBACK_MODEL), models(),
                "the model that refused the image is sent its caption before the router's next model is asked");
        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.get(0)));
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(1)));
        assertEquals(PICTURE_QUESTION + captionBlock(picture), mediaText(bodies.get(1)));
        assertEquals(PICTURE_QUESTION + captionBlock(picture), mediaText(bodies.get(2)));
        assertEquals(List.of("user: " + ASK, "assistant: A red bicycle."), rowsAfterTheSeededExchange(convo.id));
    }

    @Test
    void anImageTheRoutersNextModelRefusesIsResentToItWithItsCaption() {
        routeEveryTaskClassToTheModelThenTheFallback();
        register(fallbackProvider, FALLBACK_MODEL, MEDIA_MODEL_CAPS);
        ProviderRegistry.refresh();
        script.addAll(List.of(status(400, "refused"), status(400, IMAGE_REFUSAL), json(reply("A red bicycle."))));
        var convo = seedConversation(ModelRouter.PROVIDER, ModelRouter.MODEL_ID);
        var picture = seedPicture(convo);

        var outcome = runOnCallerThread(convo, false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "A red bicycle.", false, List.of(), null,
                false), outcome);
        assertEquals(3, bodies.size());
        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.get(1)), "the next model gets the image");
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(2)));
        assertEquals(PICTURE_QUESTION + captionBlock(picture), mediaText(bodies.get(2)));
        assertEquals(List.of("user: " + ASK, "assistant: A red bicycle."), rowsAfterTheSeededExchange(convo.id));
    }

    @Test
    void aPictureTheRoutersNextModelWithoutAudioRefusesIsResentToItWithItsCaptionAndTheTranscriptNotTheAudio() {
        routeEveryTaskClassToTheModelThenTheFallback();
        register(fallbackProvider, FALLBACK_MODEL, ",\"supportsVision\":true");
        ProviderRegistry.refresh();
        script.addAll(List.of(status(400, "refused"), status(400, IMAGE_REFUSAL), json(reply("Both understood."))));
        var convo = seedConversation(ModelRouter.PROVIDER, ModelRouter.MODEL_ID);
        var both = seedPictureAndVoiceNote(convo);

        var outcome = runOnCallerThread(convo, false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Both understood.", false, List.of(), null,
                false), outcome);
        assertEquals(3, bodies.size());
        assertEquals(List.of("text", "image_url", "input_audio"), mediaPartTypes(bodies.get(0)));
        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.get(1)), "the next model takes no audio");
        assertEquals(PICTURE_QUESTION + transcriptBlock(both) + "\n[The image above is in your workspace at \""
                + workspacePath(both, MessageAttachment.KIND_IMAGE) + "\" — use that path with the printer, documents "
                + "or filesystem tools]", mediaText(bodies.get(1)));
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(2)), "the caption did not bring the audio back");
        assertEquals(PICTURE_QUESTION + transcriptBlock(both) + captionBlock(both), mediaText(bodies.get(2)));
    }

    @Test
    void aPictureTheAgentsFallbackRefusesTooIsThenResentToTheModelWithItsCaption() {
        script.addAll(List.of(status(400, IMAGE_REFUSAL), status(400, IMAGE_REFUSAL), json(reply("A red bicycle."))));
        var convo = withMediaFallback(seedConversation(provider));
        var picture = seedPicture(convo);

        var outcome = runOnCallerThread(convo, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "A red bicycle.", false, List.of(), null,
                false), outcome);
        assertEquals(List.of(MODEL, FALLBACK_MODEL, MODEL), models());
        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.get(0)));
        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.get(1)), "the fallback gets the picture itself");
        assertEquals(PICTURE_QUESTION + captionBlock(picture), mediaText(bodies.get(2)));
    }

    @Test
    void aVoiceNoteTheAgentsFallbackRefusesTooIsThenResentToTheModelAsItsTranscript() {
        script.addAll(List.of(status(400, AUDIO_REFUSAL), status(400, AUDIO_REFUSAL), json(reply("At noon."))));
        var convo = withMediaFallback(seedConversation(provider));
        var voiceNote = seedVoiceNote(convo, TRANSCRIPT);

        var outcome = runOnCallerThread(convo, true);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "At noon.", false, List.of(), null, false),
                outcome);
        assertEquals(List.of(MODEL, FALLBACK_MODEL, MODEL), models());
        assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.get(0)));
        assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.get(1)), "the fallback gets the voice note itself");
        assertEquals(PICTURE_QUESTION + transcriptBlock(voiceNote), mediaText(bodies.get(2)));
    }

    @Test
    void theAgentsFallbackWithNeitherAudioNorVisionGetsWhatTheRoutersNextModelWithVisionGotAsText() {
        routeEveryTaskClassToTheModelThenTheFallback();
        register(fallbackProvider, FALLBACK_MODEL, ",\"supportsVision\":true");
        var textOnly = provider + "-text";
        register(textOnly, MODEL, "");
        ProviderRegistry.refresh();
        script.addAll(List.of(status(400, "refused"), status(400, "refused"), json(reply("Both understood."))));
        var convo = seedConversation(ModelRouter.PROVIDER, ModelRouter.MODEL_ID);
        setFallback(convo, textOnly, MODEL);
        var both = seedPictureAndVoiceNote(convo);

        var outcome = runOnCallerThread(convo, false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "Both understood.", false, List.of(), null,
                false), outcome);
        assertEquals(3, bodies.size());
        assertEquals(List.of("text", "image_url", "input_audio"), mediaPartTypes(bodies.get(0)));
        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.get(1)), "the next model takes no audio");
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(2)), "the agent's fallback takes neither");
        assertEquals(PICTURE_QUESTION + transcriptBlock(both) + captionBlock(both), mediaText(bodies.get(2)));
    }

    @Test
    void anImageTheRoutersNextModelCannotSeeIsSentToItAsItsCaption() {
        routeEveryTaskClassToTheModelThenTheFallback();
        script.addAll(List.of(status(400, "refused"), json(reply("A red bicycle."))));
        var convo = seedConversation(ModelRouter.PROVIDER, ModelRouter.MODEL_ID);
        var picture = seedPicture(convo);

        var outcome = runOnCallerThread(convo, false);

        assertEquals(new TurnOutcome(TurnOutcome.Status.REPLIED, convo.id, "A red bicycle.", false, List.of(), null,
                false), outcome);
        assertEquals(2, bodies.size());
        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.get(0)), "the model with vision got the image");
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(1)));
        assertEquals(PICTURE_QUESTION + captionBlock(picture), mediaText(bodies.get(1)));
    }

    @Test
    void aRoutedChildRunKilledDuringAFailedFirstRoundIsNotHandedToTheRoutersNextModel() {
        routeEveryTaskClassToTheModelThenTheFallback();
        var convo = seedConversation(ModelRouter.PROVIDER, ModelRouter.MODEL_ID);
        var runId = seedRunningRunIn(convo);
        SubagentRegistry.register(runId, new CompletableFuture<Void>());
        try {
            script.add(exchange -> {
                SubagentRegistry.requestStop(runId);
                status(400, "refused").respond(exchange);
            });
            script.add(json(reply("From the next model.")));

            var outcome = SubagentRegistry.callAsRun(runId, () -> runOnCallerThread(convo, false));

            assertKilled(outcome, convo.id, runId);
            assertEquals(1, bodies.size(), "the next model is not asked");
        } finally {
            SubagentRegistry.unregister(runId);
        }
    }

    // --- helpers ---

    private void routeEveryTaskClassToTheModelThenTheFallback() {
        for (var c : TaskClass.values()) {
            ConfigService.set(RouterPolicy.modelsKey(c),
                    "[{\"provider\":\"%s\",\"model\":\"%s\"},{\"provider\":\"%s\",\"model\":\"%s\"}]"
                            .formatted(provider, MODEL, fallbackProvider, FALLBACK_MODEL));
        }
    }

    private static void assertKilled(TurnOutcome outcome, Long conversationId, Long runId) {
        var kill = assertInstanceOf(RunCancelledException.class, outcome.failure());
        assertEquals("Subagent run " + runId + " canceled by operator", kill.getMessage());
        assertEquals(new TurnOutcome(TurnOutcome.Status.STOPPED, conversationId, "", false, List.of(), kill, false),
                outcome);
    }

    /** A read turn that ended on the provider's refusal {@code message}, told through its error callback. */
    private static void assertFailed(TurnOutcome outcome, Long conversationId, String message) {
        var failure = assertInstanceOf(LlmProvider.LlmException.ClientError.class, outcome.failure());
        assertEquals("HTTP 400: {\"error\":{\"message\":\"" + message + "\"}}", failure.getMessage());
        assertEquals(new TurnOutcome(TurnOutcome.Status.FAILED, conversationId, "", false, List.of(), failure, false),
                outcome);
    }

    /** {@code sample} is the time since {@code mark} and the run's idle time, read in that order. */
    private static void assertHeartbeatSince(long[] sample, String mark) {
        assertNotNull(sample, "test precondition: the round's call was made");
        assertTrue(sample[1] >= 0 && sample[1] < sample[0],
                "the run's heartbeat came after %s: idle %d ns, %d ns since".formatted(mark, sample[1], sample[0]));
    }

    private TurnOutcome runOnCallerThread(Conversation convo, boolean reader) {
        return AgentRunner.runStreamingOnCallerThread(convo.agent, convo, ASK, null,
                new TurnOwnership.Acquire(new AtomicBoolean(), false), callbacks(), reader, null);
    }

    private static TurnOutcome captured(List<EventLogger.Captured> sink, Supplier<TurnOutcome> turn) {
        var outcome = new AtomicReference<TurnOutcome>();
        sink.addAll(EventLogger.captureForTest(() -> outcome.set(turn.get())));
        return outcome.get();
    }

    private static AgentRunner.StreamingCallbacks callbacks() {
        return new AgentRunner.StreamingCallbacks(_ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { }, _ -> { },
                _ -> { }, () -> { });
    }

    private void register(String name, String model, String capabilities) {
        providers.add(name);
        ConfigService.set("provider." + name + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
        ConfigService.set("provider." + name + ".models", "[{\"id\":\"" + model
                + "\",\"name\":\"Rounds\",\"contextWindow\":100000,\"maxTokens\":4096" + capabilities + "}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(name) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(name), "test precondition: the stub provider must register");
    }

    /** {@code convo}, its agent given a fallback whose model takes pictures and audio. */
    private Conversation withMediaFallback(Conversation convo) {
        register(fallbackProvider, FALLBACK_MODEL, MEDIA_MODEL_CAPS);
        ProviderRegistry.refresh();
        setFallback(convo, fallbackProvider, FALLBACK_MODEL);
        return convo;
    }

    private static void setFallback(Conversation convo, String fallback, String model) {
        convo.agent.fallbackProvider = fallback;
        convo.agent.fallbackModelId = model;
        Tx.run(() -> {
            Agent agent = Agent.findById(convo.agent.id);
            agent.fallbackProvider = fallback;
            agent.fallbackModelId = model;
            agent.save();
        });
    }

    private List<String> models() {
        return bodies.stream().map(body -> JsonParser.parseString(body).getAsJsonObject().get("model").getAsString())
                .toList();
    }

    private Conversation seedConversation(String agentProvider) {
        return seedConversation(agentProvider, MODEL);
    }

    private Conversation seedConversation(String agentProvider, String agentModel) {
        var convo = Tx.run(() -> {
            var agent = AgentService.create("jf698-" + UUID.randomUUID().toString().substring(0, 8), agentProvider,
                    agentModel, null, null, false);
            return ConversationService.create(agent, "web", "web-jf698-" + UUID.randomUUID());
        });
        conversations.add(convo.id);
        return convo;
    }

    /** A running subagent run whose child turn runs in {@code child}, as a session-mode child's does. */
    private Long seedRunningRunIn(Conversation child) {
        return Tx.run(() -> {
            Conversation childConversation = Conversation.findById(child.id);
            Agent childAgent = Agent.findById(child.agent.id);
            var parentAgent = AgentService.create(provider + "-parent-" + UUID.randomUUID().toString().substring(0, 6),
                    provider, MODEL, null, null, false);
            var run = new SubagentRun();
            run.parentAgent = parentAgent;
            run.childAgent = childAgent;
            run.parentConversation = ConversationService.create(parentAgent, "web", "jf698-parent-" + UUID.randomUUID());
            run.childConversation = childConversation;
            run.status = SubagentRun.Status.RUNNING;
            run.save();
            return run.id;
        });
    }

    /** An earlier exchange whose question carries a captioned picture; returns the question's id. */
    private static Long seedPicture(Conversation convo) {
        return seedMediaExchange(convo, List.of(new Media(MessageAttachment.KIND_IMAGE, "image/png", "png", CAPTION)));
    }

    /** An earlier exchange whose question carries a voice note with {@code transcript}; returns the question's id. */
    private static Long seedVoiceNote(Conversation convo, String transcript) {
        return seedMediaExchange(convo, List.of(new Media(MessageAttachment.KIND_AUDIO, "audio/mp3", "mp3", transcript)));
    }

    private static Long seedPictureAndVoiceNote(Conversation convo) {
        return seedMediaExchange(convo, List.of(new Media(MessageAttachment.KIND_IMAGE, "image/png", "png", CAPTION),
                new Media(MessageAttachment.KIND_AUDIO, "audio/mp3", "mp3", TRANSCRIPT)));
    }

    /** An attachment to seed: its kind and type, and its caption or transcript. */
    private record Media(String kind, String mimeType, String extension, String text) {}

    private static Long seedMediaExchange(Conversation convo, List<Media> media) {
        return Tx.run(() -> {
            Conversation managed = Conversation.findById(convo.id);
            var question = new Message();
            question.conversation = managed;
            question.role = MessageRole.USER.value;
            question.content = PICTURE_QUESTION;
            question.save();
            for (var m : media) {
                var uuid = UUID.randomUUID().toString();
                var relative = "attachments/" + convo.id + "/" + uuid + "." + m.extension();
                try {
                    var file = AgentService.acquireWorkspacePath(managed.agent.name, relative);
                    Files.createDirectories(file.getParent());
                    Files.write(file, new byte[] {0, 1, 2, 3, 4, 5, 6, 7});
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
                var att = new MessageAttachment();
                att.message = question;
                att.uuid = uuid;
                att.kind = m.kind();
                att.mimeType = m.mimeType();
                att.originalFilename = "media." + m.extension();
                att.storagePath = managed.agent.name + "/" + relative;
                att.sizeBytes = 8L;
                if (MessageAttachment.KIND_IMAGE.equals(m.kind())) att.caption = m.text();
                else att.transcript = m.text();
                att.save();
            }
            var answer = new Message();
            answer.conversation = managed;
            answer.role = MessageRole.ASSISTANT.value;
            answer.content = "Noted.";
            answer.save();
            return question.id;
        });
    }

    /** The text that stands in for the seeded question's voice note. */
    private static String transcriptBlock(Long questionId) {
        return "\n\n[Voice note transcription: " + TRANSCRIPT + " (the audio file \"media.mp3\" is in your workspace "
                + "at \"" + workspacePath(questionId, MessageAttachment.KIND_AUDIO) + "\" — manage it with the "
                + "documents/filesystem tools, or use diarize_audio to identify speakers or enroll this voice)]";
    }

    /** What stands in for the seeded question's voice note when its model could not take it this time. */
    private static String unavailableBlock(Long questionId) {
        return "\n\n[Voice note media.mp3: transcription unavailable (the audio file \"media.mp3\" is in your "
                + "workspace at \"" + workspacePath(questionId, MessageAttachment.KIND_AUDIO) + "\" — manage it with "
                + "the documents/filesystem tools, or use diarize_audio to identify speakers or enroll this voice)]";
    }

    private static Conversation transcriptionOff(Conversation convo) {
        Tx.run(() -> {
            Agent agent = Agent.findById(convo.agent.id);
            agent.transcriptionEnabled = false;
            agent.save();
        });
        convo.agent.transcriptionEnabled = false;
        return convo;
    }

    private static Conversation audioOff(Conversation convo) {
        Tx.run(() -> {
            Agent agent = Agent.findById(convo.agent.id);
            agent.audioEnabled = false;
            agent.save();
        });
        convo.agent.audioEnabled = false;
        return convo;
    }

    private static Conversation visionOff(Conversation convo) {
        Tx.run(() -> {
            Agent agent = Agent.findById(convo.agent.id);
            agent.visionEnabled = false;
            agent.save();
        });
        convo.agent.visionEnabled = false;
        return convo;
    }

    /** The text that stands in for the seeded question's picture. */
    private static String captionBlock(Long questionId) {
        return "\n\n[Image description: " + CAPTION + " (auto-generated — you cannot read the image contents directly, "
                + "so treat this description as your own observation of the image and answer from it; do not tell the "
                + "user you cannot see images. The file is in your workspace at \""
                + workspacePath(questionId, MessageAttachment.KIND_IMAGE)
                + "\", which you can move/copy/send with the documents or filesystem tools)]";
    }

    /** Where the seeded question's attachment of {@code kind} sits in its agent's workspace. */
    private static String workspacePath(Long questionId, String kind) {
        var stored = Tx.run(() -> attachmentOf(questionId, kind).storagePath);
        return stored.substring(stored.indexOf('/') + 1);
    }

    private static Long audioAttachmentOf(Long questionId) {
        return Tx.run(() -> attachmentOf(questionId, MessageAttachment.KIND_AUDIO).id);
    }

    private static MessageAttachment attachmentOf(Long questionId, String kind) {
        return MessageAttachment.find("message.id = ?1 AND kind = ?2", questionId, kind).first();
    }

    /** The voice note's Whisper job, still running, as the dispatcher registers it when the note is uploaded. */
    private static CompletableFuture<String> pendingTranscript(Long questionId) {
        var whisper = new CompletableFuture<String>();
        PendingTranscripts.register(audioAttachmentOf(questionId), whisper);
        return whisper;
    }

    /**
     * The audio refusal, sent while the voice note's Whisper job still runs; once the turn waits on the job, the job
     * finishes as the dispatcher's does, saving the transcript before it completes, after {@code meanwhile}.
     */
    private Responder refusedWhileWhisperRuns(Long questionId, CompletableFuture<String> whisper, Runnable meanwhile) {
        var attachmentId = audioAttachmentOf(questionId);
        return exchange -> {
            status(400, AUDIO_REFUSAL).respond(exchange);
            serverThreads.execute(() -> {
                try {
                    // The turn waits on the job: a get, join or copy of a CompletableFuture stacks a dependent on it.
                    AwaitFixture.await().until(() -> whisper.getNumberOfDependents() > 0);
                    meanwhile.run();
                    Tx.run(() -> {
                        MessageAttachment att = MessageAttachment.findById(attachmentId);
                        att.transcript = TRANSCRIPT;
                        att.save();
                    });
                } catch (RuntimeException e) {
                    whisperFailure.set(e);
                } finally {
                    whisper.complete(TRANSCRIPT);
                }
            });
        };
    }

    /** The first user message a request sent: the seeded question, which carries the media. */
    private static JsonObject seededQuestion(String body) {
        for (var element : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages")) {
            var message = element.getAsJsonObject();
            if ("user".equals(message.get("role").getAsString())) return message;
        }
        throw new AssertionError("the request sent no user message: " + body);
    }

    private static List<String> mediaPartTypes(String body) {
        var content = seededQuestion(body).get("content");
        if (!content.isJsonArray()) return List.of("plain");
        var types = new ArrayList<String>();
        for (var part : content.getAsJsonArray()) types.add(part.getAsJsonObject().get("type").getAsString());
        return types;
    }

    private static String mediaText(String body) {
        for (var part : seededQuestion(body).getAsJsonArray("content")) {
            var object = part.getAsJsonObject();
            if ("text".equals(object.get("type").getAsString())) return object.get("text").getAsString();
        }
        throw new AssertionError("the seeded question has no text part: " + body);
    }

    private static List<String> imagePassthroughLines(List<EventLogger.Captured> events) {
        return events.stream().filter(e -> "IMAGE_PASSTHROUGH_OUTCOME".equals(e.category()))
                .map(EventLogger.Captured::message).toList();
    }

    private static List<String> audioPassthroughLines(List<EventLogger.Captured> events) {
        return events.stream().filter(e -> "AUDIO_PASSTHROUGH_OUTCOME".equals(e.category()))
                .map(EventLogger.Captured::message).toList();
    }

    private static List<String> messagesStartingWith(List<EventLogger.Captured> events, String prefix) {
        return events.stream().map(EventLogger.Captured::message).filter(m -> m.startsWith(prefix)).toList();
    }

    /** The conversation's rows in order, each as its role and content. */
    private static List<String> rows(Long conversationId) {
        return Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            var rendered = new ArrayList<String>();
            for (var m : messages) rendered.add(m.role + ": " + (m.content == null ? "" : m.content));
            return rendered;
        });
    }

    /** {@link #rows} less the exchange {@link #seedMediaExchange} put first. */
    private static List<String> rowsAfterTheSeededExchange(Long conversationId) {
        var all = rows(conversationId);
        return all.subList(2, all.size());
    }

    private ToolRegistry.Tool hookTool() {
        return new ToolRegistry.Tool() {
            @Override public String name() { return HOOK_TOOL; }
            @Override public String description() { return "Runs the test's hook."; }
            @Override public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public String execute(String argsJson, Agent agent) {
                toolHook.run();
                return "ok";
            }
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

    private static String reply(String content) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                "usage":{"prompt_tokens":120,"completion_tokens":4,"total_tokens":124}}""".formatted(content);
    }

    private static String toolCall() {
        return toolCall("tool_calls");
    }

    /** A tool call the output limit cut off, its arguments incomplete. */
    private static String cutOffToolCall() {
        return toolCall("length");
    }

    private static String toolCall(String finishReason) {
        return """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                {"id":"call_hook","type":"function","function":{"name":"%s","arguments":"{}"}}]},
                "finish_reason":"%s"}],
                "usage":{"prompt_tokens":100,"completion_tokens":5,"total_tokens":105}}""".formatted(HOOK_TOOL,
                finishReason);
    }
}
