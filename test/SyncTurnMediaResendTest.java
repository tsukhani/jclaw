import agents.AgentRunner;
import agents.MediaAccess;
import agents.ToolRegistry;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.LlmResilience;
import llm.ProviderRegistry;
import models.Agent;
import models.AgentToolConfig;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.Tx;
import services.transcription.PendingTranscripts;
import utils.CircuitBreakers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JF-730: a sync turn whose voice note the provider refuses for its format sends the round again with the transcript,
 * waiting first for the Whisper job the upload started, and keeps as a caption any picture the turn was sending as one.
 * Each turn runs through {@link AgentRunner#run(models.Agent, Conversation, String)} against a stub model server, on a
 * thread that holds no transaction, as every sync entry point's does.
 */
class SyncTurnMediaResendTest extends UnitTest {

    private static final String MODEL = "sync-media-model";
    private static final String ASK = "Look again, then answer.";
    private static final String PICTURE_QUESTION = "What is in this picture?";
    private static final String CAPTION = "A red bicycle leaning on a brick wall";
    private static final String TRANSCRIPT = "Meet me at the harbor at noon.";
    private static final String IMAGE_REFUSAL = "Invalid image: the image could not be decoded";
    private static final String AUDIO_REFUSAL = "invalid audio format, only mp3/flac/m4a/wav/ogg are supported";
    private static final String NO_TRANSCRIPT_REPLY = "I'm sorry — the audio attachment couldn't be transcribed and "
            + "the model rejected the audio format directly. Please try again.";
    private static final String PROVIDER_ERROR_REPLY =
            "I'm sorry, I encountered an error communicating with the AI provider. Please try again.";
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
    private final List<String> agentNames = new CopyOnWriteArrayList<>();
    /** What ended the stub's Whisper job early; its server thread cannot fail the test itself. */
    private final AtomicReference<RuntimeException> whisperFailure = new AtomicReference<>();
    private HttpServer llmServer;
    private ExecutorService serverThreads;
    private String provider;

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistryFixture.canonicalForTest();
        provider = "jf730-" + UUID.randomUUID().toString().substring(0, 8);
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
        register(provider, ",\"supportsVision\":true,\"supportsAudio\":true");
    }

    @AfterEach
    void tearDown() throws IOException {
        try {
            if (llmServer != null) llmServer.stop(0);
            if (serverThreads != null) serverThreads.shutdownNow();
            for (var name : providers) {
                for (var suffix : new String[] {".baseUrl", ".apiKey", ".models"}) {
                    ConfigService.delete("provider." + name + suffix);
                }
                CircuitBreakers.remove(LlmResilience.breakerName(name));
            }
            ProviderRegistry.refresh();
            conversations.forEach(ConversationQueue::forgetForTest);
            for (var name : agentNames) deleteDir(AgentService.workspacePath(name));
        } finally {
            ToolRegistryFixture.release();
        }
    }

    // --- a voice note whose transcript is still being made ---

    @Test
    void aVoiceNoteRefusedBeforeItsTranscriptIsReadyIsResentWithItOnceWhisperFinishes() {
        var convo = seedConversation(provider);
        var voiceNote = seedVoiceNote(convo, null);
        var whisper = pendingTranscript(voiceNote);
        try {
            script.addAll(List.of(refusedWhileWhisperRuns(voiceNote, whisper, TRANSCRIPT), json(reply("At noon."))));

            var result = runSync(convo);

            assertEquals("At noon.", result.response());
            assertEquals(2, bodies.size(), "the round is sent again once");
            assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.getFirst()));
            assertEquals(List.of("text"), mediaPartTypes(bodies.get(1)), "the resend carries no audio");
            assertEquals(PICTURE_QUESTION + transcriptBlock(voiceNote), mediaText(bodies.get(1)));
            assertEquals(List.of("user: " + ASK, "assistant: At noon."), rowsAfterTheSeededExchange(convo.id));
            assertNull(whisperFailure.get());
        } finally {
            PendingTranscripts.consume(audioAttachmentOf(voiceNote));
        }
    }

    @Test
    void aVoiceNoteWhoseWhisperJobEndsWithNoTranscriptEndsTheTurnWithTheNoTranscriptReplyOnceTheJobIsDone() {
        var convo = seedConversation(provider);
        var voiceNote = seedVoiceNote(convo, null);
        var whisper = pendingTranscript(voiceNote);
        try {
            script.addAll(List.of(refusedWhileWhisperRuns(voiceNote, whisper, null), json(reply("Never sent."))));

            var result = runSync(convo);

            assertEquals(NO_TRANSCRIPT_REPLY, result.response());
            assertTrue(whisper.isDone(), "the turn waited for the Whisper job before it gave up");
            assertEquals(1, bodies.size(), "with nothing to send in its place, the audio is not sent again");
            assertEquals(List.of("user: " + ASK, "assistant: " + NO_TRANSCRIPT_REPLY),
                    rowsAfterTheSeededExchange(convo.id));
            assertNull(whisperFailure.get());
        } finally {
            PendingTranscripts.consume(audioAttachmentOf(voiceNote));
        }
    }

    @Test
    void aVoiceNoteRefusedAgainWhenResentWithItsTranscriptEndsTheTurnWithTheProviderErrorReply() {
        script.addAll(List.of(status(400, AUDIO_REFUSAL), status(400, AUDIO_REFUSAL), json(reply("Never sent."))));
        var convo = seedConversation(provider);
        var voiceNote = seedVoiceNote(convo, TRANSCRIPT);

        var result = runSync(convo);

        assertEquals(PROVIDER_ERROR_REPLY, result.response());
        assertEquals(2, bodies.size(), "the second refusal is not sent again");
        assertEquals(PICTURE_QUESTION + transcriptBlock(voiceNote), mediaText(bodies.get(1)));
    }

    // --- an agent's audio and transcription switches (JF-1159) ---

    @Test
    void anAgentWithAudioOffSendsAModelWithAudioItsVoiceNoteAsItsTranscript() {
        script.add(json(reply("At noon.")));
        var convo = switched(seedConversation(provider), false, true);
        var voiceNote = seedVoiceNote(convo, TRANSCRIPT);

        var result = runSync(convo);

        assertEquals("At noon.", result.response());
        assertEquals(1, bodies.size());
        assertEquals(List.of("text"), mediaPartTypes(bodies.getFirst()), "no audio is sent");
        assertEquals(PICTURE_QUESTION + transcriptBlock(voiceNote), mediaText(bodies.getFirst()));
    }

    @Test
    void anAgentWithAudioAndTranscriptionOffIsToldItCannotHearItsVoiceNote() {
        script.add(json(reply("I cannot hear audio.")));
        var convo = switched(seedConversation(provider), false, false);
        var voiceNote = seedVoiceNote(convo, TRANSCRIPT);

        var result = runSync(convo);

        assertEquals("I cannot hear audio.", result.response());
        assertEquals(List.of("text"), mediaPartTypes(bodies.getFirst()));
        assertEquals(PICTURE_QUESTION + cannotHearBlock(voiceNote), mediaText(bodies.getFirst()),
                "the transcript stored on the voice note is not this agent's");
    }

    @Test
    void aVoiceNoteRefusedForAnAgentWithTranscriptionOffIsResentWithANoteRatherThanEndingTheTurn() {
        script.addAll(List.of(status(400, AUDIO_REFUSAL), json(reply("Understood."))));
        var convo = switched(seedConversation(provider), true, false);
        var voiceNote = seedVoiceNote(convo, null);

        var result = runSync(convo);

        assertEquals("Understood.", result.response());
        assertEquals(2, bodies.size());
        assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.getFirst()));
        assertEquals(PICTURE_QUESTION + unavailableBlock(voiceNote), mediaText(bodies.get(1)));
    }

    // --- the pictures beside a voice note sent again as its transcript ---

    @Test
    void aVoiceNoteResentToAModelWithoutVisionKeepsItsPictureACaption() {
        var noVision = provider + "-novision";
        register(noVision, ",\"supportsAudio\":true");
        script.addAll(List.of(status(400, AUDIO_REFUSAL), json(reply("Both understood."))));
        var convo = seedConversation(noVision);
        var both = seedPictureAndVoiceNote(convo);

        var result = runSync(convo);

        assertEquals("Both understood.", result.response());
        assertEquals(2, bodies.size());
        assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.getFirst()), "the picture went as its caption");
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(1)), "the transcript did not bring the image back");
        assertEquals(PICTURE_QUESTION + transcriptBlock(both) + captionBlock(both), mediaText(bodies.get(1)));
    }

    @Test
    void aPictureAlreadyResentAsItsCaptionStaysACaptionWhenItsVoiceNoteIsThenRefused() {
        script.addAll(List.of(status(400, IMAGE_REFUSAL), status(400, AUDIO_REFUSAL), json(reply("Both understood."))));
        var convo = seedConversation(provider);
        var both = seedPictureAndVoiceNote(convo);

        var result = runSync(convo);

        assertEquals("Both understood.", result.response());
        assertEquals(3, bodies.size());
        assertEquals(List.of("text", "image_url", "input_audio"), mediaPartTypes(bodies.getFirst()));
        assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.get(1)), "the image went first");
        assertEquals(List.of("text"), mediaPartTypes(bodies.get(2)), "the transcript did not bring the image back");
        assertEquals(PICTURE_QUESTION + transcriptBlock(both) + captionBlock(both), mediaText(bodies.get(2)));
    }

    @Test
    void aVoiceNoteResentToAModelWithVisionKeepsItsPictureAnImage() {
        script.addAll(List.of(status(400, AUDIO_REFUSAL), json(reply("Both understood."))));
        var convo = seedConversation(provider);
        var both = seedPictureAndVoiceNote(convo);

        var result = runSync(convo);

        assertEquals("Both understood.", result.response());
        assertEquals(2, bodies.size());
        assertEquals(List.of("text", "image_url", "input_audio"), mediaPartTypes(bodies.getFirst()));
        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.get(1)), "only the audio was taken out");
        assertEquals(PICTURE_QUESTION + transcriptBlock(both) + imagePathNote(both), mediaText(bodies.get(1)));
    }

    // --- JF-1174: the image passthrough line says whether the model was sent the picture or its caption ---

    @Test
    void aPictureForAnAgentWithVisionOffGoesToItsModelWithVisionAsItsCaptionAndIsLoggedSo() {
        script.add(json(reply("A red bicycle.")));
        var convo = visionOff(seedConversation(provider));
        var picture = seedPicture(convo);

        var result = new AtomicReference<AgentRunner.RunResult>();
        var events = EventLogger.captureForTest(() -> result.set(runSync(convo)));

        assertEquals("A red bicycle.", result.get().response());
        assertEquals(1, bodies.size());
        assertEquals(List.of("text"), mediaPartTypes(bodies.getFirst()), "no image_url is sent");
        assertEquals(PICTURE_QUESTION + captionBlock(picture), mediaText(bodies.getFirst()));
        assertEquals(List.of("provider=%s model=%s outcome=not_attempted sent_as=caption".formatted(provider, MODEL)),
                imagePassthroughLines(events));
    }

    @Test
    void aPictureTheModelTakesIsLoggedAsAcceptedPixels() {
        script.add(json(reply("A red bicycle.")));
        var convo = seedConversation(provider);
        seedPicture(convo);

        var events = EventLogger.captureForTest(() -> runSync(convo));

        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.getFirst()));
        assertEquals(List.of("provider=%s model=%s outcome=accepted sent_as=pixels".formatted(provider, MODEL)),
                imagePassthroughLines(events));
    }

    @Test
    void aPictureTheModelRefusesIsResentAsItsCaptionAndLoggedAsDowngraded() {
        script.addAll(List.of(status(400, IMAGE_REFUSAL), json(reply("A red bicycle."))));
        var convo = seedConversation(provider);
        var picture = seedPicture(convo);

        var result = new AtomicReference<AgentRunner.RunResult>();
        var events = EventLogger.captureForTest(() -> result.set(runSync(convo)));

        assertEquals("A red bicycle.", result.get().response());
        assertEquals(2, bodies.size());
        assertEquals(List.of("text", "image_url"), mediaPartTypes(bodies.getFirst()));
        assertEquals(PICTURE_QUESTION + captionBlock(picture), mediaText(bodies.get(1)));
        assertEquals(List.of("provider=%s model=%s outcome=downgraded sent_as=caption".formatted(provider, MODEL)),
                imagePassthroughLines(events));
    }

    @Test
    void aPictureCallRefusedForAnotherReasonIsLoggedAsAnErrorWithThePixelsItSent() {
        script.add(status(400, "The request was malformed"));
        var convo = seedConversation(provider);
        seedPicture(convo);

        var events = EventLogger.captureForTest(() -> runSync(convo));

        assertEquals(1, bodies.size(), "a refusal that names no image is not resent");
        assertEquals(List.of("provider=%s model=%s outcome=error sent_as=pixels error_tag=ClientError:4xx"
                .formatted(provider, MODEL)), imagePassthroughLines(events));
    }

    // --- JF-1196: the audio passthrough line says whether the model was sent the voice note or its transcript ---

    @Test
    void aVoiceNoteForAnAgentWithAudioOffGoesToItsModelWithAudioAsItsTranscriptAndIsLoggedSo() {
        script.add(json(reply("At noon.")));
        var convo = switched(seedConversation(provider), false, true);
        var voiceNote = seedVoiceNote(convo, TRANSCRIPT);

        var result = new AtomicReference<AgentRunner.RunResult>();
        var events = EventLogger.captureForTest(() -> result.set(runSync(convo)));

        assertEquals("At noon.", result.get().response());
        assertEquals(1, bodies.size());
        assertEquals(List.of("text"), mediaPartTypes(bodies.getFirst()), "no input_audio is sent");
        assertEquals(PICTURE_QUESTION + transcriptBlock(voiceNote), mediaText(bodies.getFirst()));
        assertEquals(List.of("provider=%s model=%s outcome=not_attempted sent_as=transcript transcript_awaited=true"
                .formatted(provider, MODEL)), audioPassthroughLines(events));
    }

    @Test
    void aVoiceNoteTheModelTakesIsLoggedAsAcceptedAudio() {
        script.add(json(reply("At noon.")));
        var convo = seedConversation(provider);
        seedVoiceNote(convo, TRANSCRIPT);

        var events = EventLogger.captureForTest(() -> runSync(convo));

        assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.getFirst()));
        assertEquals(List.of("provider=%s model=%s outcome=accepted sent_as=audio transcript_awaited=false"
                .formatted(provider, MODEL)), audioPassthroughLines(events));
    }

    @Test
    void aVoiceNoteTheModelRefusesIsResentAsItsTranscriptAndLoggedAsDowngraded() {
        script.addAll(List.of(status(400, AUDIO_REFUSAL), json(reply("At noon."))));
        var convo = seedConversation(provider);
        var voiceNote = seedVoiceNote(convo, TRANSCRIPT);

        var result = new AtomicReference<AgentRunner.RunResult>();
        var events = EventLogger.captureForTest(() -> result.set(runSync(convo)));

        assertEquals("At noon.", result.get().response());
        assertEquals(2, bodies.size());
        assertEquals(List.of("text", "input_audio"), mediaPartTypes(bodies.getFirst()));
        assertEquals(PICTURE_QUESTION + transcriptBlock(voiceNote), mediaText(bodies.get(1)));
        assertEquals(List.of("provider=%s model=%s outcome=downgraded sent_as=transcript transcript_awaited=true"
                .formatted(provider, MODEL)), audioPassthroughLines(events));
    }

    @Test
    void aVoiceNoteCallRefusedForAnotherReasonIsLoggedAsAnErrorWithTheAudioItSent() {
        script.add(status(400, "The request was malformed"));
        var convo = seedConversation(provider);
        seedVoiceNote(convo, TRANSCRIPT);

        var events = EventLogger.captureForTest(() -> runSync(convo));

        assertEquals(1, bodies.size(), "a refusal that names no audio format is not resent");
        assertEquals(List.of(("provider=%s model=%s outcome=error sent_as=audio transcript_awaited=false"
                + " error_tag=ClientError:4xx").formatted(provider, MODEL)), audioPassthroughLines(events));
    }

    // --- JF-1167: a document's note follows the turn's tools, and a guest's turn is never offered exec ---

    @Test
    void aGuestsTurnOfAnAgentWhoseOnlyFileToolIsExecSendsItsDocumentAsTheCannotOpenNoteBesideItsCaption() {
        var noVision = provider + "-novision";
        register(noVision, "");
        script.add(json(reply("Seen.")));
        var convo = onlyExecOpensFiles(seedConversation(noVision, "whatsapp"));
        var both = seedPictureAndDocument(convo);

        assertEquals("Seen.", runSync(convo).response());
        assertEquals(PICTURE_QUESTION + CANNOT_OPEN_DOCUMENT + captionBlock(both), mediaText(bodies.getFirst()));
    }

    @Test
    void theOwnersTurnOfTheSameAgentSendsItsDocumentsPathBesideItsCaption() {
        var noVision = provider + "-novision";
        register(noVision, "");
        script.add(json(reply("Seen.")));
        var convo = onlyExecOpensFiles(seedConversation(noVision, "web"));
        var both = seedPictureAndDocument(convo);

        assertEquals("Seen.", runSync(convo).response());
        assertEquals(PICTURE_QUESTION + documentPathNote(both) + captionBlock(both), mediaText(bodies.getFirst()));
    }

    @Test
    void aDocumentBesideAnImageRefusedOnAGuestsTurnIsResentWithTheCannotOpenNote() {
        script.addAll(List.of(status(400, IMAGE_REFUSAL), json(reply("Seen."))));
        var convo = onlyExecOpensFiles(seedConversation(provider, "whatsapp"));
        var both = seedPictureAndDocument(convo);

        assertEquals("Seen.", runSync(convo).response());
        assertEquals(2, bodies.size());
        assertEquals(PICTURE_QUESTION + CANNOT_OPEN_DOCUMENT + "\n[The image above is in your workspace at \""
                + workspacePath(both, MessageAttachment.KIND_IMAGE) + "\"]", mediaText(bodies.getFirst()));
        assertEquals(PICTURE_QUESTION + CANNOT_OPEN_DOCUMENT + captionBlock(both), mediaText(bodies.get(1)));
    }

    // --- helpers ---

    /** {@code convo}, its agent's one tool that opens files being {@code exec}, which only the owner's turns offer. */
    private static Conversation onlyExecOpensFiles(Conversation convo) {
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
        return convo;
    }

    /** An earlier exchange whose question carries a captioned picture; returns the question's id. */
    private static Long seedPicture(Conversation convo) {
        return seedMediaExchange(convo, List.of(new Media(MessageAttachment.KIND_IMAGE, "image/png", "png", CAPTION)));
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

    private static List<String> imagePassthroughLines(List<EventLogger.Captured> events) {
        return events.stream().filter(e -> "IMAGE_PASSTHROUGH_OUTCOME".equals(e.category()))
                .map(EventLogger.Captured::message).toList();
    }

    private static List<String> audioPassthroughLines(List<EventLogger.Captured> events) {
        return events.stream().filter(e -> "AUDIO_PASSTHROUGH_OUTCOME".equals(e.category()))
                .map(EventLogger.Captured::message).toList();
    }

    /** An earlier exchange whose question carries a captioned picture and a document. */
    private static Long seedPictureAndDocument(Conversation convo) {
        return seedMediaExchange(convo, List.of(new Media(MessageAttachment.KIND_IMAGE, "image/png", "png", CAPTION),
                new Media(MessageAttachment.KIND_FILE, "application/pdf", "pdf", null)));
    }

    /** The note that names the seeded question's document where a turn that can open files finds it. */
    private static String documentPathNote(Long questionId) {
        var path = Tx.run(() -> AttachmentService.workspaceRelativePath(attachmentOf(questionId, MessageAttachment.KIND_FILE)));
        return "\n[Attached file: media.pdf — in your workspace at \"" + path + "\"]";
    }

    /** {@code convo} with its agent's audio and transcription switches set as given, in the row and on the turn. */
    private static Conversation switched(Conversation convo, boolean audio, boolean transcription) {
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

    private AgentRunner.RunResult runSync(Conversation convo) {
        return AgentRunner.run(convo.agent, convo, ASK);
    }

    private void register(String name, String capabilities) {
        providers.add(name);
        ConfigService.set("provider." + name + ".baseUrl", "http://127.0.0.1:" + llmServer.getAddress().getPort());
        ConfigService.set("provider." + name + ".apiKey", "sk-test");
        ConfigService.set("provider." + name + ".models", "[{\"id\":\"" + MODEL
                + "\",\"name\":\"SyncMedia\",\"contextWindow\":100000,\"maxTokens\":4096" + capabilities + "}]");
        for (var i = 0; i < 50 && ProviderRegistry.get(name) == null; i++) ProviderRegistry.refresh();
        assertNotNull(ProviderRegistry.get(name), "test precondition: the stub provider must register");
    }

    private Conversation seedConversation(String agentProvider) {
        return seedConversation(agentProvider, "web");
    }

    private Conversation seedConversation(String agentProvider, String channel) {
        var agentName = "jf730-" + UUID.randomUUID().toString().substring(0, 8);
        agentNames.add(agentName);
        var convo = Tx.run(() -> {
            var agent = AgentService.create(agentName, agentProvider, MODEL, null, null, false);
            return ConversationService.create(agent, channel, channel + "-jf730-" + UUID.randomUUID());
        });
        conversations.add(convo.id);
        return convo;
    }

    /** An earlier exchange whose question carries a voice note with {@code transcript}; returns the question's id. */
    private static Long seedVoiceNote(Conversation convo, String transcript) {
        return seedMediaExchange(convo, List.of(new Media(MessageAttachment.KIND_AUDIO, "audio/mp3", "mp3", transcript)));
    }

    /** An earlier exchange whose question carries a captioned picture and a transcribed voice note. */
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

    /** The voice note's Whisper job, still running, as the dispatcher registers it when the note is uploaded. */
    private static CompletableFuture<String> pendingTranscript(Long questionId) {
        var whisper = new CompletableFuture<String>();
        PendingTranscripts.register(audioAttachmentOf(questionId), whisper);
        return whisper;
    }

    /**
     * The audio refusal, sent while the voice note's Whisper job still runs. Once the turn waits on the job, the job
     * finishes as the dispatcher's does: it saves {@code transcript} before it completes with it, or, finding no words,
     * saves nothing and completes with the empty string.
     */
    private Responder refusedWhileWhisperRuns(Long questionId, CompletableFuture<String> whisper, String transcript) {
        var attachmentId = audioAttachmentOf(questionId);
        return exchange -> {
            status(400, AUDIO_REFUSAL).respond(exchange);
            serverThreads.execute(() -> {
                try {
                    // The turn waits on the job: a get, join or copy of a CompletableFuture stacks a dependent on it.
                    AwaitFixture.await().until(() -> whisper.getNumberOfDependents() > 0);
                    if (transcript != null) {
                        Tx.run(() -> {
                            MessageAttachment att = MessageAttachment.findById(attachmentId);
                            att.transcript = transcript;
                            att.save();
                        });
                    }
                } catch (RuntimeException e) {
                    whisperFailure.set(e);
                } finally {
                    whisper.complete(transcript == null ? "" : transcript);
                }
            });
        };
    }

    /** The text that stands in for the seeded question's voice note. */
    private static String transcriptBlock(Long questionId) {
        return "\n\n[Voice note transcription: " + TRANSCRIPT + " (the audio file \"media.mp3\" is in your workspace "
                + "at \"" + workspacePath(questionId, MessageAttachment.KIND_AUDIO) + "\" — manage it with the "
                + "documents/filesystem tools, or use diarize_audio to identify speakers or enroll this voice)]";
    }

    /** What stands in for the seeded question's voice note when the agent cannot hear audio at all. */
    private static String cannotHearBlock(Long questionId) {
        return "\n\n[Voice note \"media.mp3\": a voice note or audio file was sent here, but you cannot hear audio, so "
                + "you cannot know what it says; tell the sender you cannot hear audio rather than asking for it again. "
                + "The file is in your workspace at \"" + workspacePath(questionId, MessageAttachment.KIND_AUDIO)
                + "\", which you can move/copy/send with the documents or filesystem tools]";
    }

    /** What stands in for the seeded question's voice note when its model could not take it this time. */
    private static String unavailableBlock(Long questionId) {
        return "\n\n[Voice note media.mp3: transcription unavailable (the audio file \"media.mp3\" is in your "
                + "workspace at \"" + workspacePath(questionId, MessageAttachment.KIND_AUDIO) + "\" — manage it with "
                + "the documents/filesystem tools, or use diarize_audio to identify speakers or enroll this voice)]";
    }

    /** The text that stands in for the seeded question's picture. */
    private static String captionBlock(Long questionId) {
        return "\n\n[Image description: " + CAPTION + " (auto-generated — you cannot read the image contents directly, "
                + "so treat this description as your own observation of the image and answer from it; do not tell the "
                + "user you cannot see images. The file is in your workspace at \""
                + workspacePath(questionId, MessageAttachment.KIND_IMAGE)
                + "\", which you can move/copy/send with the documents or filesystem tools)]";
    }

    /** The note beside a picture the model is sent as an image. */
    private static String imagePathNote(Long questionId) {
        return "\n[The image above is in your workspace at \"" + workspacePath(questionId, MessageAttachment.KIND_IMAGE)
                + "\" — use that path with the printer, documents or filesystem tools]";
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

    /** The conversation's rows in order, each as its role and content, less the exchange the test seeded first. */
    private static List<String> rowsAfterTheSeededExchange(Long conversationId) {
        var all = Tx.run(() -> {
            List<Message> messages = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            return messages.stream().map(m -> m.role + ": " + (m.content == null ? "" : m.content)).toList();
        });
        return all.subList(2, all.size());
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

    private static void deleteDir(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var paths = Files.walk(dir)) {
            for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
