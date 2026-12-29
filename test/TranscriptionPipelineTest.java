import agents.AudioRetryStrategy;
import agents.MediaAccess;
import agents.MediaSwitches;
import agents.ToolContext;
import agents.VisionAudioAssembler;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import okio.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationService;
import services.transcription.PendingTranscripts;
import tools.DiarizeAudioTool;

import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * JCLAW-165 coverage for the capability-aware {@code userMessageFor}
 * overload, the format-rejection heuristic, and the AUDIO_PASSTHROUGH_OUTCOME
 * structured-log path. Pure unit tests that exercise the assembly and
 * detection logic in isolation; the full async-dispatch + LLM round-trip
 * is covered indirectly by suite runs that touch the
 * pipeline end-to-end.
 */
class TranscriptionPipelineTest extends TransactionalUnitTest {

    /** Transcription off, on a model without audio: the agent cannot hear audio at all. */
    private static final MediaAccess TRANSCRIPTION_OFF =
            new MediaAccess(new MediaSwitches(true, true, true, false, true, true), true, false, true);
    /** Transcription off, on a model with audio: a voice note sent as text is one it could not take this time. */
    private static final MediaAccess TRANSCRIPTION_OFF_WITH_AUDIO =
            new MediaAccess(new MediaSwitches(true, true, true, false, true, true), true, true, true);
    private static final MediaAccess NO_AUDIO = new MediaAccess(MediaSwitches.ALL_ON, true, false, true);
    private static final List<String> ENGINE_KEYS =
            List.of("transcription.provider", "provider.openrouter.baseUrl", "provider.openrouter.apiKey",
                    "transcription.diarization.provider", "transcription.diarization.model");

    private Agent agent;
    private Conversation conversation;
    private Message message;
    private MockWebServer server;
    private final Map<String, String> priorConfig = new HashMap<>();

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        PendingTranscripts.clearForTest();
        agent = new Agent();
        agent.name = "transcription-agent-" + UUID.randomUUID().toString().substring(0, 6);
        agent.modelProvider = "openrouter";
        agent.modelId = "anthropic/claude-sonnet-4-5";
        agent.save();

        conversation = new Conversation();
        conversation.agent = agent;
        conversation.channelType = "web";
        conversation.peerId = "test-peer";
        conversation.save();

        message = new Message();
        message.conversation = conversation;
        message.role = MessageRole.USER.value;
        message.content = "what did I say?";
        message.save();
        for (var key : ENGINE_KEYS) priorConfig.put(key, ConfigService.get(key));
        ConfigService.set("transcription.provider", "");
    }

    @AfterEach
    void tearDown() {
        PendingTranscripts.clearForTest();
        priorConfig.forEach((key, prior) -> {
            if (prior == null) ConfigService.delete(key);
            else ConfigService.set(key, prior);
        });
        if (server != null) server.close();
    }

    // ── the agent's transcription switch (JF-1159) ───────────────────

    @Test
    void transcriptionOffSendsANoteInPlaceOfTheTranscriptStoredOnTheVoiceNote() throws Exception {
        var att = persistAudioAttachment("clip.mp3", "audio/mpeg", new byte[]{1, 2, 3}, "hello, this is a voice note");
        ConfigService.set("transcription.provider", "openrouter");

        var sent = VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), false, true,
                TRANSCRIPTION_OFF);

        assertEquals(List.of(Map.of("type", "text", "text", "what did I say?" + cannotHearNote("clip.mp3", att))),
                sent.content());
    }

    @Test
    void withNoTranscriptionEngineSetAnAgentWithoutAudioIsToldItCannotHearAudio() throws Exception {
        var att = persistAudioAttachment("recording.ogg", "audio/ogg", new byte[]{9, 8, 7}, null);

        var sent = VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), false, true, NO_AUDIO);

        assertEquals(List.of(Map.of("type", "text", "text", "what did I say?" + cannotHearNote("recording.ogg", att))),
                sent.content());
    }

    @Test
    void aTranscriptTheSetEngineDidNotMakeLeavesTheAgentFreeToAskAgain() throws Exception {
        var att = persistAudioAttachment("recording.ogg", "audio/ogg", new byte[]{9, 8, 7}, null);
        ConfigService.set("transcription.provider", "openrouter");

        var sent = VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), false, true, NO_AUDIO);

        assertEquals(List.of(Map.of("type", "text", "text", "what did I say?" + unavailableNote("recording.ogg", att))),
                sent.content());
    }

    @Test
    void transcriptionOffOnAModelThatHearsAudioSendsAVoiceNoteItCouldNotTakeAsUnavailable() throws Exception {
        var att = persistAudioAttachment("clip.mp3", "audio/mpeg", new byte[]{1, 2, 3}, "hello, this is a voice note");

        var sent = VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), false, true,
                TRANSCRIPTION_OFF_WITH_AUDIO);

        assertEquals(List.of(Map.of("type", "text", "text", "what did I say?" + unavailableNote("clip.mp3", att))),
                sent.content());
    }

    @Test
    void anAgentWithTranscriptionOffNeverSendsItsUploadedVoiceNoteToTheTranscriptionEngine() throws Exception {
        configureTranscriptionEngine();
        agent.transcriptionEnabled = false;
        agent.save();

        var att = uploadVoiceNote();

        assertTrue(PendingTranscripts.lookup(att.id).isEmpty(), "no transcription is started");
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void anAgentWithTranscriptionOnSendsItsUploadedVoiceNoteToTheTranscriptionEngine() throws Exception {
        configureTranscriptionEngine();

        var att = uploadVoiceNote();

        assertEquals("hello there", PendingTranscripts.lookup(att.id).orElseThrow().get(10, TimeUnit.SECONDS));
        assertEquals(1, server.getRequestCount());
    }

    // ── userMessageFor capability routing ────────────────────────────

    @Test
    void userMessageForSupportsAudioTrueEmitsInputAudioPart() throws Exception {
        // Audio-capable model still gets the native input_audio part.
        // Default overload (single-arg) routes here too — back-compat
        // with all pre-JCLAW-165 callers.
        persistAudioAttachment("clip.mp3", "audio/mpeg", new byte[]{1, 2, 3, 4, 5}, null);
        var fresh = Message.<Message>findById(message.id);

        var chatMsg = VisionAudioAssembler.userMessageFor(fresh, true);
        assertTrue(chatMsg.content() instanceof List);
        var parts = (List<?>) chatMsg.content();
        assertNotNull(firstPartOfType(parts, "input_audio"),
                "supportsAudio=true → input_audio part: " + parts);
        assertNull(firstPartOfType(parts, "text") == null ? null
                : firstPartOfType(parts, "text").get("text").toString().contains("transcription") ? "found-transcript" : null,
                "supportsAudio=true must NOT inject transcript blocks");
    }

    @Test
    void userMessageForSupportsAudioFalseEmitsTranscriptInTextPart() throws Exception {
        // Text-only model: persisted transcript becomes a [Voice note transcription:]
        // block inside the text part. No input_audio part is emitted.
        persistAudioAttachment("clip.mp3", "audio/mpeg", new byte[]{1, 2, 3},
                "hello, this is a voice note");
        var fresh = Message.<Message>findById(message.id);

        var chatMsg = VisionAudioAssembler.userMessageFor(fresh, false);
        var parts = (List<?>) chatMsg.content();

        assertNull(firstPartOfType(parts, "input_audio"),
                "supportsAudio=false must drop input_audio: " + parts);
        var textPart = firstPartOfType(parts, "text");
        assertNotNull(textPart, "text part must exist when audio is downgraded");
        var text = (String) textPart.get("text");
        assertTrue(text.contains("[Voice note transcription:"),
                "text must contain the transcription block: " + text);
        assertTrue(text.contains("hello, this is a voice note"),
                "actual transcript must be in the text: " + text);
        assertTrue(text.contains("is in your workspace at \"attachments/"),
                "transcription block must carry the workspace path (JCLAW-561): " + text);
    }

    @Test
    void userMessageForSupportsAudioFalseFallsBackWhenTranscriptMissing() throws Exception {
        // Whisper failure = NULL transcript → fallback note carries the
        // user's original filename so the LLM has SOME context about what
        // the voice note was, even if it can't read the contents.
        persistAudioAttachment("recording.ogg", "audio/ogg", new byte[]{9, 8, 7}, null);
        var fresh = Message.<Message>findById(message.id);

        var chatMsg = VisionAudioAssembler.userMessageFor(fresh, false);
        var parts = (List<?>) chatMsg.content();

        var textPart = firstPartOfType(parts, "text");
        assertNotNull(textPart);
        var text = (String) textPart.get("text");
        assertTrue(text.contains("[Voice note recording.ogg: transcription unavailable"),
                "fallback note must carry the original filename: " + text);
        assertTrue(text.contains("is in your workspace at \"attachments/"),
                "fallback note must carry the workspace path (JCLAW-561): " + text);
        assertFalse(text.contains("[Voice note transcription:"),
                "no transcription block when transcript is missing: " + text);
    }

    @Test
    void userMessageForDefaultOverloadStillEmitsInputAudio() throws Exception {
        // Back-compat: the no-supportsAudio-arg overload (existing callers
        // like buildMessages-inside-Tx and VisionAudioAssemblyTest) keeps
        // pre-JCLAW-165 behavior. Without this guarantee the streaming
        // path's tests would change shape uninvitedly.
        persistAudioAttachment("clip.mp3", "audio/mpeg", new byte[]{1, 2}, null);
        var fresh = Message.<Message>findById(message.id);

        var chatMsg = VisionAudioAssembler.userMessageFor(fresh);
        var parts = (List<?>) chatMsg.content();
        assertNotNull(firstPartOfType(parts, "input_audio"),
                "default overload must preserve input_audio behavior");
    }

    // ── isAudioFormatRejection heuristic ─────────────────────────────

    @Test
    void isAudioFormatRejectionDetectsKnownProviderShapes() {
        // OpenAI-style unsupported_format
        assertTrue(AudioRetryStrategy.isAudioFormatRejection(
                new RuntimeException("HTTP 400 from openai: unsupported_format webm")));
        // Gemini-style invalid_argument
        assertTrue(AudioRetryStrategy.isAudioFormatRejection(
                new RuntimeException("HTTP 400 from openrouter: invalid_argument: audio format not supported")));
        // Generic format not-supported
        assertTrue(AudioRetryStrategy.isAudioFormatRejection(
                new RuntimeException("HTTP 400 from acme: the format is not supported by this model")));
        // Audio + format combo
        assertTrue(AudioRetryStrategy.isAudioFormatRejection(
                new RuntimeException("HTTP 400 from acme: audio format mismatch")));
    }

    @Test
    void isAudioFormatRejectionIgnoresUnrelated400s() {
        // 400 with no audio/format hints — unrelated client error.
        assertFalse(AudioRetryStrategy.isAudioFormatRejection(
                new RuntimeException("HTTP 400 from openai: model not found")));
        // 500-class server error: not a client format rejection.
        assertFalse(AudioRetryStrategy.isAudioFormatRejection(
                new RuntimeException("HTTP 500 from openai: internal error")));
        // Null / non-LlmException-shaped
        assertFalse(AudioRetryStrategy.isAudioFormatRejection(null));
        assertFalse(AudioRetryStrategy.isAudioFormatRejection(new RuntimeException()));
    }

    // ── PendingTranscripts state ─────────────────────────────────────

    @Test
    void pendingTranscriptsRoundTripWithCompletedFuture() {
        var future = CompletableFuture.completedFuture("transcript text");
        PendingTranscripts.register(42L, future);

        var lookup = PendingTranscripts.lookup(42L);
        assertTrue(lookup.isPresent(), "registered future must be retrievable");
        assertSame(future, lookup.orElseThrow(), "exact reference must round-trip");
        assertEquals("transcript text", lookup.orElseThrow().getNow(""),
                "completed future returns its value");
    }

    @Test
    void pendingTranscriptsLookupReturnsEmptyForUnknownAttachment() {
        assertTrue(PendingTranscripts.lookup(99999L).isEmpty(),
                "unknown attachment id returns empty");
        assertTrue(PendingTranscripts.lookup(null).isEmpty(),
                "null attachment id is gracefully empty");
    }

    @Test
    void aSpeakerTranscriptIsAskedForAtTheProvidersAddressWhetherOrNotItEndsInASlash() throws Exception {
        persistAudioAttachment("clip.mp3", "audio/mpeg", new byte[]{1, 2, 3}, null);
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        server = new MockWebServer();
        server.start();
        ConfigService.set("transcription.diarization.provider", "openrouter");
        ConfigService.set("transcription.diarization.model", "hears");
        for (var end : List.of("", "/", "//")) {
            server.enqueue(new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                    .body("{\"choices\":[{\"message\":{\"content\":\"Speaker 1: hello\"}}]}").build());
            ConfigService.set("provider.openrouter.baseUrl", server.url("/v1") + end);

            assertEquals("Diarized transcript of clip.mp3 (via openrouter hears):\n\nSpeaker 1: hello",
                    ToolContext.withConversation(conversation.id, () -> new DiarizeAudioTool().execute("{}", agent)));
            assertEquals("/v1/chat/completions", Objects.requireNonNull(server.takeRequest(5, TimeUnit.SECONDS)).getTarget(),
                    "after '" + end + "'");
        }
    }

    // ── helpers ──────────────────────────────────────────────────────

    private void configureTranscriptionEngine() throws Exception {
        server = new MockWebServer();
        server.start();
        ConfigService.set("provider.openrouter.baseUrl", server.url("/v1").toString());
        ConfigService.set("provider.openrouter.apiKey", "test-key");
        ConfigService.set("transcription.provider", "openrouter");
        var body = new Buffer();
        body.writeUtf8("{\"text\":\"hello there\"}");
        server.enqueue(new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
                .body(body).build());
    }

    /** A voice note sent in {@link #conversation} as an upload is, through the staging folder, and committed. */
    private MessageAttachment uploadVoiceNote() throws Exception {
        var staging = AgentService.acquireWorkspacePath(agent.name, "attachments/staging");
        Files.createDirectories(staging);
        var uuid = UUID.randomUUID().toString();
        var bytes = new byte[128];
        bytes[0] = 'I';
        bytes[1] = 'D';
        bytes[2] = '3';
        bytes[3] = 0x03;
        bytes[10] = (byte) 0xFF;
        bytes[11] = (byte) 0xFB;
        bytes[12] = (byte) 0x90;
        Files.write(staging.resolve(uuid + ".mp3"), bytes);
        var sent = ConversationService.appendUserMessage(conversation, "listen",
                List.of(new AttachmentService.Input(uuid, "clip.mp3", "audio/mpeg", bytes.length, "AUDIO")));
        // The engine is asked once the append commits.
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
        return MessageAttachment.find("message.id = ?1", sent.id).first();
    }

    /** What a model is sent for a voice note when the agent cannot hear audio at all. */
    private static String cannotHearNote(String filename, MessageAttachment att) {
        return "\n\n[Voice note \"" + filename + "\": a voice note or audio file was sent here, but you cannot hear "
                + "audio, so you cannot know what it says; tell the sender you cannot hear audio rather than asking for "
                + "it again. The file is in your workspace at \"" + AttachmentService.workspaceRelativePath(att)
                + "\", which you can move/copy/send with the documents or filesystem tools]";
    }

    /** What a model is sent for a voice note it could not take this time, with no transcript to stand in for it. */
    private static String unavailableNote(String filename, MessageAttachment att) {
        return "\n\n[Voice note " + filename + ": transcription unavailable (the audio file \"" + filename + "\" is in "
                + "your workspace at \"" + AttachmentService.workspaceRelativePath(att) + "\" — manage it with the "
                + "documents/filesystem tools, or use diarize_audio to identify speakers or enroll this voice)]";
    }

    private MessageAttachment persistAudioAttachment(String filename, String mimeType,
                                                      byte[] bytes, String transcript) throws Exception {
        var uuid = UUID.randomUUID().toString();
        var ext = filename.contains(".")
                ? filename.substring(filename.lastIndexOf('.') + 1)
                : "";
        var relPath = "attachments/" + conversation.id + "/" + uuid
                + (ext.isEmpty() ? "" : "." + ext);
        var full = AgentService.acquireWorkspacePath(agent.name, relPath);
        Files.createDirectories(full.getParent());
        Files.write(full, bytes);

        var att = new MessageAttachment();
        att.message = message;
        att.uuid = uuid;
        att.originalFilename = filename;
        att.storagePath = agent.name + "/" + relPath;
        att.mimeType = mimeType;
        att.sizeBytes = (long) bytes.length;
        att.kind = MessageAttachment.KIND_AUDIO;
        att.transcript = transcript;
        att.save();
        return att;
    }

    private static Map<?, ?> firstPartOfType(List<?> parts, String type) {
        return parts.stream()
                .filter(p -> p instanceof Map<?, ?> map && type.equals(map.get("type")))
                .findFirst()
                .map(p -> (Map<?, ?>) p).orElse(null);
    }
}
