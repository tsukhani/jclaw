import agents.ImageRetryStrategy;
import agents.MediaAccess;
import agents.MediaSwitches;
import agents.VisionAudioAssembler;
import agents.VisionAudioAssembler.ImageBearer;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ModelInfo;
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
import play.test.Fixtures;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.EventLogger;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * JCLAW-215 coverage for the image-caption fallback — the vision analog of
 * {@code TranscriptionPipelineTest}. Two layers:
 *
 * <ul>
 *   <li>{@code userMessageFor} capability routing: a vision-capable model gets
 *   an {@code image_url} part, a non-vision model gets the cached caption (or a
 *   "description unavailable" fallback) inside the text part.</li>
 *   <li>{@code applyCaptionsForCapability} orchestration: compute a missing
 *   caption via the configured backend (a mocked OpenAI-compat transport),
 *   persist it to {@link MessageAttachment#caption}, and rewrite the user
 *   message as text-with-caption.</li>
 * </ul>
 */
class CaptionPipelineTest extends TransactionalUnitTest {

    private Agent agent;
    private Conversation conversation;
    private Message message;
    private MockWebServer server;

    @BeforeEach
    void setUp() throws Exception {
        Fixtures.deleteDatabase();
        agent = new Agent();
        agent.name = "caption-agent-" + UUID.randomUUID().toString().substring(0, 6);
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
        message.content = "what's in this?";
        message.save();

        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.close();
        // Leave no provider selection bleeding into other tests in the lane.
        ConfigService.set("caption.provider", "");
        ConfigService.delete("caption.model");
    }

    // ── userMessageFor capability routing ────────────────────────────

    @Test
    void supportsVisionTrueEmitsImageUrlPart() throws Exception {
        persistImageAttachment("shot.png", "image/png", new byte[]{1, 2, 3, 4}, null);
        var fresh = Message.<Message>findById(message.id);

        var parts = (List<?>) VisionAudioAssembler.userMessageFor(fresh, true, true).content();
        assertNotNull(firstPartOfType(parts, "image_url"),
                "supportsVision=true → image_url part: " + parts);
    }

    @Test
    void supportsVisionFalseEmitsCaptionInTextPart() throws Exception {
        persistImageAttachment("shot.png", "image/png", new byte[]{1, 2, 3, 4}, "a dog beside a red bicycle");
        var fresh = Message.<Message>findById(message.id);

        var parts = (List<?>) VisionAudioAssembler.userMessageFor(fresh, true, false).content();
        assertNull(firstPartOfType(parts, "image_url"),
                "supportsVision=false must drop image_url: " + parts);
        var textPart = firstPartOfType(parts, "text");
        assertNotNull(textPart, "text part must exist when the image is downgraded");
        var text = (String) textPart.get("text");
        assertTrue(text.contains("Image description") && text.contains("a dog beside a red bicycle"),
                "text must carry the caption block: " + text);
        assertTrue(text.contains("cannot read the image contents"),
                "caption block must signal the image contents aren't directly readable (discourage readDocument): " + text);
        assertTrue(text.contains("treat this description as your own observation"),
                "caption block must steer the model to answer from the description rather than disclaim: " + text);
        assertTrue(text.contains("attachments/" + conversation.id + "/"),
                "caption block must include the workspace-relative path for file-management: " + text);
    }

    @Test
    void supportsVisionFalseFallsBackWhenCaptionMissing() throws Exception {
        // Caption backend failure / unconfigured = NULL caption → fallback note
        // carries the original filename so the LLM has SOME context.
        persistImageAttachment("diagram.png", "image/png", new byte[]{9, 8, 7}, null);
        var fresh = Message.<Message>findById(message.id);

        var parts = (List<?>) VisionAudioAssembler.userMessageFor(fresh, true, false).content();
        var text = (String) firstPartOfType(parts, "text").get("text");
        assertTrue(text.contains("diagram.png"),
                "fallback note must carry the original filename: " + text);
        assertTrue(text.contains("auto-description unavailable"),
                "fallback must signal no caption was produced: " + text);
        assertTrue(text.contains("cannot read the image contents"),
                "fallback must still signal the image contents aren't directly readable: " + text);
        assertTrue(text.contains("attachments/" + conversation.id + "/"),
                "fallback must include the workspace-relative path for file-management: " + text);
        assertNull(firstPartOfType(parts, "image_url"));
    }

    @Test
    void defaultOverloadStillEmitsImageUrl() throws Exception {
        // Back-compat: the no-supportsVision-arg overloads keep the pre-JCLAW-215
        // image_url behavior so existing callers/tests don't change shape.
        persistImageAttachment("shot.png", "image/png", new byte[]{1, 2}, null);
        var fresh = Message.<Message>findById(message.id);

        assertNotNull(firstPartOfType((List<?>) VisionAudioAssembler.userMessageFor(fresh).content(), "image_url"),
                "single-arg overload must preserve image_url");
        assertNotNull(firstPartOfType((List<?>) VisionAudioAssembler.userMessageFor(fresh, false).content(), "image_url"),
                "two-arg overload must preserve image_url");
    }

    // ── applyCaptionsForCapability orchestration ─────────────────────

    @Test
    void applyCaptionsComputesPersistsAndRewrites() throws Exception {
        var att = persistImageAttachment("photo.jpg", "image/jpeg", new byte[]{1, 2, 3, 4, 5}, null);
        ConfigService.set("provider.openrouter.baseUrl", server.url("/").toString());
        ConfigService.set("provider.openrouter.apiKey", "test-key");
        ConfigService.set("caption.provider", "openrouter");
        server.enqueue(new MockResponse.Builder()
                .code(200).addHeader("Content-Type", "application/json")
                .body(jsonBuf("{\"choices\":[{\"message\":{\"role\":\"assistant\","
                        + "\"content\":\"a scenic mountain lake\"}}]}"))
                .build());

        var fresh = Message.<Message>findById(message.id);
        var messages = new ArrayList<ChatMessage>();
        messages.add(ChatMessage.system("sys"));
        messages.add(VisionAudioAssembler.userMessageFor(fresh, true, true)); // optimistic image_url build
        var bearers = List.of(new ImageBearer(1, message.id, List.of(att.id)));

        var rewritten = VisionAudioAssembler.applyCaptionsForCapability(messages, bearers, false, true);

        // (1) caption computed via the mock and persisted to the row.
        var reloaded = MessageAttachment.<MessageAttachment>findById(att.id);
        assertEquals("a scenic mountain lake", reloaded.caption,
                "the generated caption must be persisted");

        // (2) the user message is rewritten to text-with-caption, no image_url.
        var parts = (List<?>) rewritten.get(1).content();
        assertNull(firstPartOfType(parts, "image_url"),
                "rewrite must drop image_url for a non-vision model: " + parts);
        var text = (String) firstPartOfType(parts, "text").get("text");
        assertTrue(text.contains("Image description") && text.contains("a scenic mountain lake"),
                "rewrite must inject the caption block: " + text);
        assertTrue(text.contains("attachments/" + message.conversation.id + "/"),
                "rewrite must include the workspace-relative path: " + text);
    }

    @Test
    void applyCaptionsNoOpWhenVisionSupported() throws Exception {
        var att = persistImageAttachment("photo.jpg", "image/jpeg", new byte[]{1, 2, 3}, null);
        ConfigService.set("caption.provider", "openrouter"); // configured, but must not be called

        var fresh = Message.<Message>findById(message.id);
        var messages = new ArrayList<ChatMessage>();
        messages.add(ChatMessage.system("sys"));
        messages.add(VisionAudioAssembler.userMessageFor(fresh, true, true));
        var bearers = List.of(new ImageBearer(1, message.id, List.of(att.id)));

        var result = VisionAudioAssembler.applyCaptionsForCapability(messages, bearers, true, true);

        assertSame(messages, result, "supportsVision=true must short-circuit (same list)");
        assertNull(MessageAttachment.<MessageAttachment>findById(att.id).caption,
                "no captioning when the model supports vision");
        assertEquals(0, server.getRequestCount(), "the caption backend must not be called");
    }

    // ── JF-1157: an agent's captions switch ─────────────────────────

    /** Captions off, on a model without vision: the agent cannot view pictures at all. */
    private static final MediaAccess CAPTIONS_OFF = new MediaAccess(new MediaSwitches(true, false, true, true, true, true), false, true, true);
    /** Captions off, on a model with vision: a picture sent as text is one it could not view this time. */
    private static final MediaAccess CAPTIONS_OFF_WITH_VISION = new MediaAccess(new MediaSwitches(true, false, true, true, true, true), true, true, true);
    private static final MediaAccess NO_VISION = new MediaAccess(MediaSwitches.ALL_ON, false, true, true);

    @Test
    void captionsOffSendsANoteInPlaceOfTheCaptionStoredOnThePicture() throws Exception {
        var att = persistImageAttachment("shot.png", "image/png", new byte[]{1, 2, 3, 4}, "a dog beside a red bicycle");
        var fresh = Message.<Message>findById(message.id);

        var sent = VisionAudioAssembler.userMessageFor(fresh, true, false, CAPTIONS_OFF);

        assertEquals(List.of(Map.of("type", "text", "text", "what's in this?" + pictureNote("shot.png", att))),
                sent.content());
    }

    @Test
    void captionsOffNeverSendsThePictureToTheCaptionModel() throws Exception {
        var att = persistImageAttachment("photo.jpg", "image/jpeg", new byte[]{1, 2, 3, 4, 5}, null);
        configureCaptionBackend();
        var fresh = Message.<Message>findById(message.id);
        var messages = new ArrayList<ChatMessage>();
        messages.add(ChatMessage.system("sys"));
        messages.add(VisionAudioAssembler.userMessageFor(fresh, true, true));
        var bearers = List.of(new ImageBearer(1, message.id, List.of(att.id)));

        var rewritten = VisionAudioAssembler.applyCaptionsForCapability(messages, bearers, false, true, CAPTIONS_OFF);

        assertEquals(List.of(Map.of("type", "text", "text", "what's in this?" + pictureNote("photo.jpg", att))),
                rewritten.get(1).content());
        assertEquals(0, server.getRequestCount(), "the caption model is never sent the picture");
        assertNull(MessageAttachment.<MessageAttachment>findById(att.id).caption);
    }

    @Test
    void aFallbackWithoutVisionForACaptionsOffAgentGetsTheNoteAndTheCaptionModelIsNeverAsked() throws Exception {
        var att = persistImageAttachment("photo.jpg", "image/jpeg", new byte[]{1, 2, 3, 4, 5}, null);
        configureCaptionBackend();
        var fresh = Message.<Message>findById(message.id);
        var request = List.of(ChatMessage.system("sys"), VisionAudioAssembler.userMessageFor(fresh, true, true));

        var sent = VisionAudioAssembler.forModel(request, new ModelInfo("text-only", "text-only", 1000, 100, false),
                CAPTIONS_OFF);

        assertEquals(List.of(Map.of("type", "text", "text", "what's in this?" + pictureNote("photo.jpg", att))),
                sent.get(1).content());
        assertEquals(0, server.getRequestCount(), "the caption model is never sent the picture");
    }

    @Test
    void captionsOnStillSendsTheFallbackTheCaption() throws Exception {
        var att = persistImageAttachment("photo.jpg", "image/jpeg", new byte[]{1, 2, 3, 4, 5}, null);
        configureCaptionBackend();
        var fresh = Message.<Message>findById(message.id);
        var request = List.of(ChatMessage.system("sys"), VisionAudioAssembler.userMessageFor(fresh, true, true));

        var sent = VisionAudioAssembler.forModel(request, new ModelInfo("text-only", "text-only", 1000, 100, false),
                MediaAccess.ALL);

        var text = (String) firstPartOfType((List<?>) sent.get(1).content(), "text").get("text");
        assertTrue(text.startsWith("what's in this?\n\n[Image description: a scenic mountain lake (auto-generated"),
                text);
        assertEquals(1, server.getRequestCount());
        assertEquals("a scenic mountain lake", MessageAttachment.<MessageAttachment>findById(att.id).caption);
    }

    @Test
    void captionsOffOnAModelWithVisionSendsAPictureItCouldNotTakeAsUnavailableAndNeverAsksTheCaptionModel()
            throws Exception {
        var att = persistImageAttachment("photo.jpg", "image/jpeg", new byte[]{1, 2, 3, 4, 5}, "a scenic mountain lake");
        configureCaptionBackend();
        var fresh = Message.<Message>findById(message.id);
        var messages = new ArrayList<ChatMessage>();
        messages.add(ChatMessage.system("sys"));
        messages.add(VisionAudioAssembler.userMessageFor(fresh, true, true));
        var bearers = List.of(new ImageBearer(1, message.id, List.of(att.id)));

        var rewritten = VisionAudioAssembler.applyCaptionsForCapability(messages, bearers, false, true,
                CAPTIONS_OFF_WITH_VISION);

        assertEquals(List.of(Map.of("type", "text", "text", "what's in this?" + unavailableNote("photo.jpg", att))),
                rewritten.get(1).content());
        assertEquals(0, server.getRequestCount(), "the caption model is never sent the picture");
    }

    @Test
    void withNoCaptionModelSetAnAgentWithoutVisionIsToldItCannotViewPictures() throws Exception {
        var att = persistImageAttachment("diagram.png", "image/png", new byte[]{9, 8, 7}, null);
        var fresh = Message.<Message>findById(message.id);

        var sent = VisionAudioAssembler.userMessageFor(fresh, true, false, NO_VISION);

        assertEquals(List.of(Map.of("type", "text", "text", "what's in this?" + pictureNote("diagram.png", att))),
                sent.content());
    }

    @Test
    void aCaptionTheSetCaptionModelDidNotMakeLeavesTheAgentFreeToAskAgain() throws Exception {
        var att = persistImageAttachment("diagram.png", "image/png", new byte[]{9, 8, 7}, null);
        ConfigService.set("caption.provider", "openrouter");
        var fresh = Message.<Message>findById(message.id);

        var sent = VisionAudioAssembler.userMessageFor(fresh, true, false, NO_VISION);

        assertEquals(List.of(Map.of("type", "text", "text", "what's in this?" + unavailableNote("diagram.png", att))),
                sent.content());
    }

    @Test
    void aCaptionModelThatAnswersWithNoTextLogsOneWarningAndTheAgentGetsTheUnavailableNote() throws Exception {
        var att = persistImageAttachment("diagram.png", "image/png", new byte[]{9, 8, 7}, null);
        var model = "vendor/caption-" + UUID.randomUUID();
        ConfigService.set("provider.openrouter.baseUrl", server.url("/").toString());
        ConfigService.set("provider.openrouter.apiKey", "test-key");
        ConfigService.set("caption.provider", "openrouter");
        ConfigService.set("caption.model", model);
        server.enqueue(new MockResponse.Builder()
                .code(200).addHeader("Content-Type", "application/json")
                .body(jsonBuf("{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"role\":\"assistant\","
                        + "\"content\":null,\"reasoning\":\"The user wants one sentence...\"}}]}"))
                .build());
        var messages = new ArrayList<ChatMessage>();
        messages.add(ChatMessage.system("sys"));
        messages.add(VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), true, true));
        var bearers = List.of(new ImageBearer(1, message.id, List.of(att.id)));
        var rewritten = new ArrayList<List<ChatMessage>>();

        var events = EventLogger.captureForTest(
                () -> rewritten.add(VisionAudioAssembler.applyCaptionsForCapability(messages, bearers, false, true)));

        assertEquals(List.of("openrouter captioning with " + model + " returned no text (finish reason length)"),
                events.stream().filter(e -> "caption".equals(e.category())).map(EventLogger.Captured::message).toList());
        assertNull(MessageAttachment.<MessageAttachment>findById(att.id).caption);
        assertEquals(List.of(Map.of("type", "text", "text", "what's in this?" + unavailableNote("diagram.png", att))),
                rewritten.getFirst().get(1).content());
    }

    private void configureCaptionBackend() {
        ConfigService.set("provider.openrouter.baseUrl", server.url("/").toString());
        ConfigService.set("provider.openrouter.apiKey", "test-key");
        ConfigService.set("caption.provider", "openrouter");
        server.enqueue(new MockResponse.Builder()
                .code(200).addHeader("Content-Type", "application/json")
                .body(jsonBuf("{\"choices\":[{\"message\":{\"role\":\"assistant\","
                        + "\"content\":\"a scenic mountain lake\"}}]}"))
                .build());
    }

    private static String pictureNote(String filename, MessageAttachment att) {
        return "\n\n[Image \"" + filename + "\": a picture was sent here, but you cannot view pictures, so you cannot "
                + "know what it shows; tell the sender you cannot view pictures rather than asking for it again. The file "
                + "is in your workspace at \"" + AttachmentService.workspaceRelativePath(att)
                + "\", which you can move/copy/send with the documents or filesystem tools]";
    }

    private static String unavailableNote(String filename, MessageAttachment att) {
        return "\n\n[Image: auto-description unavailable for \"" + filename + "\" — you cannot read the image contents "
                + "directly; the file is in your workspace at \"" + AttachmentService.workspaceRelativePath(att)
                + "\", which you can move/copy/send with the documents or filesystem tools]";
    }

    // ── isImageFormatRejection heuristic (JCLAW-216) ─────────────────

    @Test
    void isImageFormatRejectionDetectsKnownProviderShapes() {
        assertTrue(ImageRetryStrategy.isImageFormatRejection(
                new RuntimeException("HTTP 400 from openai: invalid_image_format")));
        assertTrue(ImageRetryStrategy.isImageFormatRejection(
                new RuntimeException("HTTP 400 from openrouter: image format not supported")));
        assertTrue(ImageRetryStrategy.isImageFormatRejection(
                new RuntimeException("HTTP 400 from acme: could not decode image")));
        assertTrue(ImageRetryStrategy.isImageFormatRejection(
                new RuntimeException("HTTP 400 from acme: image too large for this model")));
        assertTrue(ImageRetryStrategy.isImageFormatRejection(
                new RuntimeException("HTTP 422 from x: invalid image_url content part")));
    }

    @Test
    void isImageFormatRejectionIgnoresUnrelated400sAnd5xx() {
        // 400 with no image hints — unrelated client error.
        assertFalse(ImageRetryStrategy.isImageFormatRejection(
                new RuntimeException("HTTP 400 from openai: model not found")));
        // 5xx server error: not a client format rejection.
        assertFalse(ImageRetryStrategy.isImageFormatRejection(
                new RuntimeException("HTTP 500 from openai: internal error")));
        // Null / message-less.
        assertFalse(ImageRetryStrategy.isImageFormatRejection(null));
        assertFalse(ImageRetryStrategy.isImageFormatRejection(new RuntimeException()));
    }

    // ── helpers ──────────────────────────────────────────────────────

    private MessageAttachment persistImageAttachment(String filename, String mimeType,
                                                     byte[] bytes, String caption) throws Exception {
        var uuid = UUID.randomUUID().toString();
        var ext = filename.contains(".") ? filename.substring(filename.lastIndexOf('.') + 1) : "";
        var relPath = "attachments/" + conversation.id + "/" + uuid + (ext.isEmpty() ? "" : "." + ext);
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
        att.kind = MessageAttachment.KIND_IMAGE;
        att.caption = caption;
        att.save();
        return att;
    }

    private static Map<?, ?> firstPartOfType(List<?> parts, String type) {
        return parts.stream()
                .filter(p -> p instanceof Map && type.equals(((Map<?, ?>) p).get("type")))
                .map(p -> (Map<?, ?>) p)
                .findFirst().orElse(null);
    }

    private static Buffer jsonBuf(String s) {
        var b = new Buffer();
        b.writeUtf8(s);
        return b;
    }
}
